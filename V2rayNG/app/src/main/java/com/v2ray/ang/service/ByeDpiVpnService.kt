package com.v2ray.ang.service

import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.v2ray.ang.AppConfig
import com.v2ray.ang.BuildConfig
import com.v2ray.ang.R
import com.v2ray.ang.handler.ByeDpiArguments
import com.v2ray.ang.handler.MmkvManager
import com.v2ray.ang.handler.SettingsManager
import com.v2ray.ang.ui.MainActivity
import com.v2ray.ang.util.MessageUtil
import com.v2ray.ang.util.Utils
import java.io.File
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.SystemClock
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/** Experimental standalone VPN in a dedicated process. The app UID bypasses the VPN so
 * the native proxy can reach the network. UDP and DNS are not yet validated. */
@SuppressLint("VpnServicePolicy")
class ByeDpiVpnService : VpnService() {
    companion object {
        const val ACTION_START = "com.v2ray.ang.action.BYEDPI_START"
        const val EXTRA_ARGUMENTS = "byedpi.arguments"
        const val EXTRA_NAME = "byedpi.name"
        private const val CHANNEL = "byedpi_vpn"
        private const val NOTIFICATION_ID = 23187
    }

    private val worker = Executors.newSingleThreadExecutor()
    private val stopping = AtomicBoolean(false)
    @Volatile private var running = false
    private var started = false
    @Volatile private var proxy: Process? = null
    @Volatile private var tun: ParcelFileDescriptor? = null
    private val hevStarted = AtomicBoolean(false)
    private val startupFinished = java.util.concurrent.CountDownLatch(1)
    private var socketFile: File? = null
    // Stable mapping is persisted in app-private storage. The previous experimental
    // 198.19/16 pool is retired so old cached addresses cannot map to new names.
    private val syntheticNetwork = "198.18.0.0"
    private val syntheticDnsAddress = "198.19.255.254"

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.getIntExtra("key", 0)) {
                AppConfig.MSG_REGISTER_CLIENT -> if (running && !stopping.get()) {
                    MessageUtil.sendMsg2UI(this@ByeDpiVpnService, AppConfig.MSG_STATE_RUNNING, "byedpi")
                }
                AppConfig.MSG_STATE_STOP -> requestStop(false)
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        ContextCompat.registerReceiver(this, receiver, IntentFilter(AppConfig.BROADCAST_ACTION_SERVICE), ContextCompat.RECEIVER_NOT_EXPORTED)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action != ACTION_START || started) {
            if (!started) stopSelf(startId)
            return START_NOT_STICKY
        }
        started = true
        startForeground(NOTIFICATION_ID, notification(intent.getStringExtra(EXTRA_NAME)))
        val args = intent.getStringArrayListExtra(EXTRA_ARGUMENTS)?.toList()
        worker.execute {
            try {
                require(args != null && ByeDpiArguments.parse(ByeDpiArguments.format(args)) == args)
                // Until the CLI contract is final, do not allow an argv option to override
                // either service-owned switch, including getopt_long abbreviations.
                val owned = listOf("--listen-unix", "--no-udp")
                require(args.none { arg ->
                    val option = arg.substringBefore('=')
                    option.startsWith("--") && option.length > 2 && owned.any { it.startsWith(option) }
                })
                // The isolated HEV binary is built against Android API 29.
                check(Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) { "ByeDPI requires Android 10 or later" }
                check(!stopping.get() && prepare(this) == null)
                val dir = File(filesDir, "bd-" + java.util.UUID.randomUUID().toString().replace("-", ""))
                check(dir.mkdir())
                socketFile = File(dir, "s")
                check(dir.setReadable(false, false) && dir.setWritable(false, false) &&
                    dir.setExecutable(false, false) && dir.setReadable(true, true) &&
                    dir.setWritable(true, true) && dir.setExecutable(true, true))
                val socket = checkNotNull(socketFile)
                check(socket.absolutePath.toByteArray(Charsets.UTF_8).size < 108)
                val binary = File(applicationInfo.nativeLibraryDir, "libbyedpi.so")
                // A strategy saved from ByeByeDPI may carry its SNI and domain-list placeholders.
                // There is no single site under test here, so a plausible decoy name is used, and
                // lists are expanded into the inline host string upstream expects.
                val argv = ByeDpiArguments.expandLists(this, ByeDpiArguments.substituteSni(args, null))
                val process = ProcessBuilder(listOf(binary.absolutePath, "--listen-unix", socket.absolutePath, "--no-udp") + argv)
                    .redirectErrorStream(true).redirectOutput(File("/dev/null")).start()
                proxy = process
                if (stopping.get()) {
                    terminate(process)
                    error("Stopped during proxy launch")
                }
                awaitSocks(process, socket)
                check(!stopping.get())
                val descriptor = configureVpn().establish() ?: error("VPN establish failed")
                tun = descriptor
                check(!stopping.get() && isAlive(process))
                val config = writeHevConfig(dir, socket)
                check(ByeDpiHevNative.start(config.absolutePath, descriptor.fd) == 0)
                hevStarted.set(true)
                val deadline = SystemClock.elapsedRealtime() + 5000
                while (!stopping.get() && isAlive(process) && SystemClock.elapsedRealtime() < deadline) {
                    when (ByeDpiHevNative.state()) {
                        ByeDpiHevNative.RUNNING -> break
                        ByeDpiHevNative.STARTING -> Thread.sleep(50)
                        else -> error("HEV failed to start")
                    }
                }
                synchronized(this) {
                    check(!stopping.get() && isAlive(process) && ByeDpiHevNative.state() == ByeDpiHevNative.RUNNING)
                    running = true
                    MessageUtil.sendMsg2UI(this, AppConfig.MSG_STATE_START_SUCCESS, "byedpi")
                }
                Thread({
                    try {
                        var diagnosticTicks = 0
                        while (!stopping.get()) {
                            if (!isAlive(process) || ByeDpiHevNative.state() != ByeDpiHevNative.RUNNING) {
                                requestStop(true)
                                break
                            }
                            if (BuildConfig.DEBUG && packageName.endsWith(".byedpidev") && ++diagnosticTicks >= 20) {
                                diagnosticTicks = 0
                                android.util.Log.i(AppConfig.TAG, "ByeDPI HEV counters " + ByeDpiHevNative.diagnosticCounters().joinToString(","))
                            }
                            Thread.sleep(250)
                        }
                    } catch (_: Exception) { requestStop(true) }
                    catch (_: LinkageError) { requestStop(true) }
                }, "byedpi-watchdog").start()
            } catch (e: Exception) {
                // Avoid logging user strategy arguments or provider data.
                android.util.Log.e(AppConfig.TAG, "ByeDPI startup failed (${e.javaClass.simpleName})")
                requestStop(true)
            } catch (e: LinkageError) {
                android.util.Log.e(AppConfig.TAG, "ByeDPI native library unavailable (${e.javaClass.simpleName})")
                requestStop(true)
            } finally {
                startupFinished.countDown()
            }
        }
        return START_NOT_STICKY
    }

    private fun isAlive(process: Process): Boolean = try {
        process.exitValue()
        false
    } catch (_: IllegalThreadStateException) {
        true
    }

    private fun terminate(process: Process) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) process.destroyForcibly()
        else process.destroy()
    }

    private fun awaitSocks(process: Process, path: File) {
        val deadline = SystemClock.elapsedRealtime() + 5000
        while (!stopping.get() && isAlive(process) && SystemClock.elapsedRealtime() < deadline) {
            try {
                LocalSocket().use { socket ->
                    socket.connect(LocalSocketAddress(path.absolutePath, LocalSocketAddress.Namespace.FILESYSTEM))
                    val peer = socket.peerCredentials
                    check(peer.uid == android.os.Process.myUid())
                    // Android's Process API does not expose the child PID on all
                    // supported runtimes; private directory permissions plus UID gate
                    // exclude unrelated app UIDs. Same-UID processes remain trusted.
                    socket.soTimeout = 250
                    socket.outputStream.write(byteArrayOf(5, 1, 0))
                    val input = socket.inputStream
                    if (input.read() == 5 && input.read() == 0 && isAlive(process)) return
                }
            } catch (_: Exception) { }
            Thread.sleep(50)
        }
        error("SOCKS listener unavailable")
    }

    // Experimental contract with the dedicated HEV build; no TCP fallback.
    private fun writeHevConfig(dir: File, socket: File): File {
        val vpnConfig = SettingsManager.getCurrentVpnInterfaceAddressConfig()
        val quotedPath = socket.absolutePath.replace("'", "''")
        val content = buildString {
            appendLine("tunnel:")
            appendLine("  mtu: ${SettingsManager.getVpnMtu()}")
            appendLine("  ipv4: ${vpnConfig.ipv4Client}")
            if (MmkvManager.decodeSettingsBool(AppConfig.PREF_IPV6_ENABLED)) {
                appendLine("  ipv6: '${vpnConfig.ipv6Client}'")
            }
            appendLine("socks5:")
            appendLine("  unix-path: '$quotedPath'")
            // Answer IPv4 DNS locally with temporary addresses; TCP sessions recover
            // the original name before the SOCKS request. Other UDP is rejected.
            appendLine("mapdns:")
            appendLine("  address: $syntheticDnsAddress")
            appendLine("  port: 53")
            appendLine("  network: $syntheticNetwork")
            appendLine("  netmask: 255.255.0.0")
            appendLine("  cache-size: 65534")
            val registry = File(filesDir, "byedpi-dns-registry-v1").absolutePath.replace("'", "''")
            appendLine("  registry-path: '$registry'")
            appendLine("misc:")
            appendLine("  log-level: warn")
        }
        return File(dir, "hev.yaml").apply { writeText(content) }
    }

    private fun configureVpn(): Builder {
        val config = SettingsManager.getCurrentVpnInterfaceAddressConfig()
        // Do not replace another VPN connection after an asynchronous readiness wait.
        check(prepare(this) == null) { "VPN permission was revoked" }
        val builder = Builder().setSession("ByeDPI").setMtu(SettingsManager.getVpnMtu())
            .addAddress(config.ipv4Client, 30)
        // The selected Xray profile must not decide routes in independent ByeDPI mode.
        val bypassLan = MmkvManager.decodeSettingsString(AppConfig.PREF_VPN_BYPASS_LAN) == "1"
        // The DNS endpoint must stay routed through TUN even when LAN bypass is enabled.
        builder.addRoute(syntheticDnsAddress, 32)
        // Retire old fake addresses even when LAN bypass is enabled.
        builder.addRoute("198.19.0.0", 16)
        if (bypassLan) AppConfig.ROUTED_IP_LIST.forEach {
            val parts = it.split('/')
            builder.addRoute(parts[0], parts[1].toInt())
        } else builder.addRoute("0.0.0.0", 0)
        if (MmkvManager.decodeSettingsBool(AppConfig.PREF_IPV6_ENABLED)) {
            builder.addAddress(config.ipv6Client, 126)
            if (bypassLan) {
                builder.addRoute("2000::", 3)
                builder.addRoute("fc00::", 18)
            } else builder.addRoute("::", 0)
        }
        // Local synthetic DNS avoids forwarding DNS packets through SOCKS UDP.
        // The proxy resolves names using the system resolver outside this VPN.
        builder.addDnsServer(syntheticDnsAddress)
        configureApps(builder)
        return builder
    }

    private fun configureApps(builder: Builder) {
        val apps = MmkvManager.decodeSettingsStringSet(AppConfig.PREF_PER_APP_PROXY_SET)?.toMutableSet() ?: mutableSetOf()
        val enabled = MmkvManager.decodeSettingsBool(AppConfig.PREF_PER_APP_PROXY)
        val bypass = MmkvManager.decodeSettingsBool(AppConfig.PREF_BYPASS_APPS)
        if (!enabled || apps.isEmpty() || bypass) {
            if (!enabled) apps.clear()
            apps.add(packageName)
            apps.forEach { try { builder.addDisallowedApplication(it) } catch (_: PackageManager.NameNotFoundException) { } }
        } else {
            apps.remove(packageName)
            // An empty allowlist would accidentally route all apps, including our native proxy.
            require(apps.isNotEmpty())
            var count = 0
            apps.forEach { try { builder.addAllowedApplication(it); count++ } catch (_: PackageManager.NameNotFoundException) { } }
            require(count > 0)
        }
    }

    @Synchronized private fun requestStop(failure: Boolean) {
        if (!stopping.compareAndSet(false, true)) return
        running = false
        // Never queue stop behind startup or call a possibly blocking native stop on main.
        Thread({
            try {
                if (!startupFinished.await(6, java.util.concurrent.TimeUnit.SECONDS)) {
                    try { tun?.close() } catch (_: Exception) { }
                    proxy?.let { terminate(it) }
                    MessageUtil.sendMsg2UI(this, AppConfig.MSG_STATE_START_FAILURE, "")
                    return@Thread
                }
                try { tun?.close() } catch (_: Exception) { }
                tun = null
                val child = proxy
                if (child != null) {
                    child.destroy()
                    val deadline = SystemClock.elapsedRealtime() + 1000
                    while (isAlive(child) && SystemClock.elapsedRealtime() < deadline) Thread.sleep(50)
                    if (isAlive(child) && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        child.destroyForcibly()
                        val killDeadline = SystemClock.elapsedRealtime() + 1000
                        while (isAlive(child) && SystemClock.elapsedRealtime() < killDeadline) Thread.sleep(50)
                    }
                }
                var stopFailed = child != null && isAlive(child)
                if (hevStarted.get()) {
                    val nativeStopFailed = AtomicBoolean(false)
                    val nativeStop = Thread({
                        try { ByeDpiHevNative.stop() }
                        catch (_: Exception) { nativeStopFailed.set(true) }
                        catch (_: LinkageError) { nativeStopFailed.set(true) }
                    }, "byedpi-native-stop")
                    nativeStop.start()
                    nativeStop.join(2000)
                    val deadline = SystemClock.elapsedRealtime() + 2000
                    while (!nativeStop.isAlive && !nativeStopFailed.get() &&
                        ByeDpiHevNative.state() == ByeDpiHevNative.STOPPING &&
                        SystemClock.elapsedRealtime() < deadline) Thread.sleep(50)
                    stopFailed = stopFailed || nativeStop.isAlive || nativeStopFailed.get() ||
                        ByeDpiHevNative.state() != ByeDpiHevNative.STOPPED
                }
                socketFile?.let { socket ->
                    socket.delete()
                    File(socket.parentFile, "hev.yaml").delete()
                    socket.parentFile?.delete()
                }
                MessageUtil.sendMsg2UI(this, if (failure || stopFailed) AppConfig.MSG_STATE_START_FAILURE else AppConfig.MSG_STATE_STOP_SUCCESS, "")
                stopSelf()
            } finally {
                // HEV is single-use and native shutdown may hang. This service has a dedicated process.
                android.os.Process.killProcess(android.os.Process.myPid())
            }
        }, "byedpi-stop").start()
    }

    override fun onRevoke() { requestStop(false) }

    override fun onDestroy() {
        try { unregisterReceiver(receiver) } catch (_: IllegalArgumentException) { }
        requestStop(false)
        worker.shutdown()
        super.onDestroy()
    }

    private fun notification(name: String?): android.app.Notification {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel(CHANNEL, "ByeDPI VPN", NotificationManager.IMPORTANCE_LOW))
        }
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val stop = Intent(AppConfig.BROADCAST_ACTION_SERVICE).setPackage(packageName).putExtra("key", AppConfig.MSG_STATE_STOP)
        val stopIntent = PendingIntent.getBroadcast(this, 0, stop, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        return NotificationCompat.Builder(this, CHANNEL).setSmallIcon(R.drawable.ic_stat_name)
            .setContentTitle("ByeDPI VPN").setContentText(name?.take(128) ?: "ByeDPI")
            .setContentIntent(open).setOngoing(true).addAction(0, getString(android.R.string.cancel), stopIntent).build()
    }
}
