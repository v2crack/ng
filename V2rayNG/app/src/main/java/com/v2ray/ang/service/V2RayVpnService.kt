package com.v2ray.ang.service

import android.annotation.SuppressLint
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.ProxyInfo
import android.net.VpnService
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.ParcelFileDescriptor
import android.os.StrictMode
import androidx.annotation.RequiresApi
import com.v2ray.ang.AppConfig
import com.v2ray.ang.AppConfig.LOOPBACK
import com.v2ray.ang.BuildConfig
import com.v2ray.ang.contracts.ServiceControl
import com.v2ray.ang.contracts.Tun2SocksControl
import com.v2ray.ang.handler.MmkvManager
import com.v2ray.ang.handler.NotificationManager
import com.v2ray.ang.handler.SettingsManager
import com.v2ray.ang.handler.V2RayServiceManager
import com.v2ray.ang.util.LogUtil
import com.v2ray.ang.util.MyContextWrapper
import com.v2ray.ang.util.Utils

@SuppressLint("VpnServicePolicy")
class V2RayVpnService : VpnService(), ServiceControl {
    private var localByeDpi: ByeDpiLocalProxy? = null
    private var preparingByeDpi = false
    private var splitMatchers = emptyList<String>()

    private lateinit var mInterface: ParcelFileDescriptor
    @Volatile private var isRunning = false
    private var stopping = false
    private var stopTimedOut = false
    private var destroyed = false
    private var stopCompleted = false
    private var coreStarted = false
    private val mainHandler = Handler(Looper.getMainLooper())
    private var tun2SocksService: Tun2SocksControl? = null
    private var stopFinished: (() -> Unit)? = null

    /**destroy
     * Unfortunately registerDefaultNetworkCallback is going to return our VPN interface: https://android.googlesource.com/platform/frameworks/base/+/dda156ab0c5d66ad82bdcf76cda07cbc0a9c8a2e
     *
     * This makes doing a requestNetwork with REQUEST necessary so that we don't get ALL possible networks that
     * satisfies default network capabilities but only THE default network. Unfortunately we need to have
     * android.permission.CHANGE_NETWORK_STATE to be able to call requestNetwork.
     *
     * Source: https://android.googlesource.com/platform/frameworks/base/+/2df4c7d/services/core/java/com/android/server/ConnectivityService.java#887
     */
    @delegate:RequiresApi(Build.VERSION_CODES.P)
    private val defaultNetworkRequest by lazy {
        NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_RESTRICTED)
            .build()
    }

    private val connectivity by lazy { getSystemService(CONNECTIVITY_SERVICE) as ConnectivityManager }
    private val networkLock = Any()
    private var underlyingNetwork: Network? = null

    @delegate:RequiresApi(Build.VERSION_CODES.P)
    private val defaultNetworkCallback by lazy {
        object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                synchronized(networkLock) {
                    underlyingNetwork = network
                    setUnderlyingNetworks(arrayOf(network))
                }
            }

            override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
                synchronized(networkLock) {
                    if (underlyingNetwork == network) setUnderlyingNetworks(arrayOf(network))
                }
            }

            override fun onLost(network: Network) {
                synchronized(networkLock) {
                    if (underlyingNetwork == network) {
                        underlyingNetwork = null
                        setUnderlyingNetworks(null)
                    }
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        LogUtil.i(AppConfig.TAG, "StartCore-VPN: Service created")
        val policy = StrictMode.ThreadPolicy.Builder().permitAll().build()
        StrictMode.setThreadPolicy(policy)
        if (!V2RayServiceManager.claimVpnOwner(this)) {
            LogUtil.w(AppConfig.TAG, "StartCore-VPN: Previous service still owns lifecycle")
            stopSelf()
        }
    }

    override fun onRevoke() {
        LogUtil.w(AppConfig.TAG, "StartCore-VPN: Permission revoked")
        stopAllService()
    }

//    override fun onLowMemory() {
//        stopV2Ray()
//        super.onLowMemory()
//    }

    override fun onDestroy() {
        super.onDestroy()
        LogUtil.i(AppConfig.TAG, "StartCore-VPN: Service destroyed")
        destroyed = true

        if (!V2RayServiceManager.isVpnOwner(this)) return
        // Also release ownership after setup failures that never established a TUN.
        if (!stopping) stopAllService()
        if (stopCompleted) {
            V2RayServiceManager.releaseVpnOwner(this)
            finishRestart()
        }
    }

    private fun finishRestart() {
        val restart = stopFinished
        stopFinished = null
        restart?.invoke()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        LogUtil.i(AppConfig.TAG, "StartCore-VPN: Service command received")
        if (!V2RayServiceManager.isVpnOwner(this)) {
            com.v2ray.ang.util.MessageUtil.sendMsg2UI(this, AppConfig.MSG_STATE_START_FAILURE, "")
            stopSelf(startId)
            return START_NOT_STICKY
        }
        // Re-delivered start commands must not replace a live TUN under the core/HEV worker.
        if (stopping) {
            if (!stopTimedOut) stopFinished = { V2RayServiceManager.startVService(applicationContext) }
            return START_NOT_STICKY
        }
        if (isRunning || preparingByeDpi) return START_STICKY
        // Enter the foreground before TUN/core setup. A slow or failing native
        // start must not leave Android waiting for startForeground() - that ends
        // with ForegroundServiceDidNotStartInTimeException instead of a clean
        // "start failed" toast.
        val profile = MmkvManager.getSelectServer()?.let { MmkvManager.decodeServerConfig(it) }
        NotificationManager.showNotification(profile)
        if (MmkvManager.decodeSettingsBool(com.v2ray.ang.handler.ByeDpiSplitRouting.ENABLED)) {
            preparingByeDpi = true
            Thread({
                val result = runCatching {
                    check(Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q)
                    check(!V2RayServiceManager.isAwgProfileSelected())
                    val routing = com.v2ray.ang.handler.ByeDpiSplitRouting
                    val matchers = routing.matchers(
                        MmkvManager.decodeSettingsString(routing.DOMAINS) ?: routing.DEFAULT_DOMAINS,
                        MmkvManager.decodeSettingsString(routing.REGEX_DOMAINS).orEmpty(),
                    )
                    matchers to ByeDpiLocalProxy.start(applicationContext)
                }
                mainHandler.post {
                    preparingByeDpi = false
                    val prepared = result.getOrNull()
                    if (stopping || destroyed) {
                        prepared?.second?.close()
                    } else if (prepared != null) {
                        splitMatchers = prepared.first
                        localByeDpi = prepared.second
                        startTunnel()
                    } else {
                        result.exceptionOrNull()?.let { LogUtil.e(AppConfig.TAG, "Unable to prepare ByeDPI split routing", it) }
                        com.v2ray.ang.util.MessageUtil.sendMsg2UI(this, AppConfig.MSG_STATE_START_FAILURE, "")
                        stopAllService()
                    }
                }
                result.getOrNull()?.second?.awaitExit()
            }, "vpn-byedpi-prepare").start()
            return START_NOT_STICKY
        }
        return startTunnel()
    }

    private fun startTunnel(): Int {
        if (!setupVpnService()) return START_NOT_STICKY
        if (!V2RayServiceManager.isAwgProfileSelected()) {
            try {
                runTun2socks()
            } catch (e: Exception) {
                LogUtil.e(AppConfig.TAG, "StartCore-VPN: Failed to start tunnel", e)
                stopAllService()
                return START_NOT_STICKY
            }
        }
        startService()
        return if (isRunning) START_STICKY else START_NOT_STICKY
    }

    override fun getService(): Service {
        return this
    }

    override fun startService() {
        if (!::mInterface.isInitialized) {
            LogUtil.e(AppConfig.TAG, "StartCore-VPN: Interface not initialized")
            return
        }
        val transform = localByeDpi?.let { proxy ->
            { raw: String ->
                com.v2ray.ang.handler.ByeDpiSplitRouting.apply(raw, splitMatchers, proxy.port, proxy.user, proxy.password)
            }
        }
        if (!V2RayServiceManager.startCoreLoop(mInterface, transform)) {
            LogUtil.e(AppConfig.TAG, "StartCore-VPN: Failed to start core loop")
            stopAllService()
            return
        }
        coreStarted = true
    }

    override fun stopService() {
        stopAllService()
    }

    /** Schedule restart only after the current native teardown really completed. */
    fun restartAfterStop() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post { restartAfterStop() }
            return
        }
        stopFinished = { V2RayServiceManager.startVService(applicationContext) }
        stopAllService()
    }

    override fun vpnProtect(socket: Int): Boolean {
        return protect(socket)
    }

    override fun attachBaseContext(newBase: Context?) {
        val context = newBase?.let {
            MyContextWrapper.wrap(newBase, SettingsManager.getLocale())
        }
        super.attachBaseContext(context)
    }

    /**
     * Sets up the VPN service.
     * Prepares the VPN and configures it if preparation is successful.
     */
    private fun setupVpnService(): Boolean {
        val prepare = prepare(this)
        if (prepare != null) {
            LogUtil.e(AppConfig.TAG, "StartCore-VPN: Permission not granted")
            stopSelf()
            return false
        }

        if (!configureVpnService()) {
            LogUtil.e(AppConfig.TAG, "StartCore-VPN: Configuration failed")
            stopSelf()
            return false
        }

        // AMNEZIAWG: the TUN fd goes to the embedded amneziawg-go engine, no
        // tun2socks layer in between.
        if (V2RayServiceManager.isAwgProfileSelected()) {
            LogUtil.i(AppConfig.TAG, "StartCore-VPN: AWG profile, skipping tun2socks")
        }
        return true
    }

    /**
     * Configures the VPN service.
     * @return True if the VPN service was configured successfully, false otherwise.
     */
    private fun configureVpnService(): Boolean {
        val builder = Builder()

        // Configure network settings (addresses, routing and DNS)
        configureNetworkSettings(builder)

        // Configure app-specific settings (session name and per-app proxy)
        configurePerAppProxy(builder)

        // Close the old interface since the parameters have been changed
        try {
            if (::mInterface.isInitialized) {
                mInterface.close()
            }
        } catch (e: Exception) {
            LogUtil.w(AppConfig.TAG, "Failed to close old interface", e)
        }

        // Configure platform-specific features
        configurePlatformFeatures(builder)

        // Create a new interface using the builder and save the parameters
        try {
            mInterface = builder.establish()!!
            isRunning = true
            return true
        } catch (e: Exception) {
            LogUtil.e(AppConfig.TAG, "Failed to establish VPN interface", e)
            stopAllService()
        }
        return false
    }

    /**
     * Configures the basic network settings for the VPN.
     * This includes IP addresses, routing rules, and DNS servers.
     *
     * @param builder The VPN Builder to configure
     */
    private fun configureNetworkSettings(builder: Builder) {
        val vpnConfig = SettingsManager.getCurrentVpnInterfaceAddressConfig()
        val bypassLan = SettingsManager.routingRulesetsBypassLan()

        // AWG profiles carry their own tunnel address and MTU.
        val awgProfile =
            if (V2RayServiceManager.isAwgProfileSelected()) {
                MmkvManager.getSelectServer()?.let { MmkvManager.decodeServerConfig(it) }
            } else {
                null
            }

        // Configure IPv4 settings
        if (awgProfile != null) {
            builder.setMtu(awgProfile.mtu ?: SettingsManager.getVpnMtu())
        } else {
            builder.setMtu(SettingsManager.getVpnMtu())
        }

        var awgAddedV4 = false
        var awgAddedV6 = false
        awgProfile?.localAddress?.split(",")?.forEach { entry ->
            val cidr = entry.trim()
            if (cidr.isEmpty()) return@forEach
            val idx = cidr.indexOf('/')
            val address = if (idx > 0) cidr.substring(0, idx) else cidr
            val prefix = if (idx > 0) cidr.substring(idx + 1).toIntOrNull() ?: return@forEach else 32
            if (address.contains(":")) {
                awgAddedV6 = true
                builder.addAddress(address, prefix)
            } else {
                awgAddedV4 = true
                builder.addAddress(address, prefix)
            }
        }
        if (!awgAddedV4) {
            // establish() rejects a builder with no address: profiles that define
            // no v4 address of their own fall back to the shared tunnel address.
            builder.addAddress(vpnConfig.ipv4Client, 30)
        }

        // Configure routing rules
        if (bypassLan) {
            AppConfig.ROUTED_IP_LIST.forEach {
                val addr = it.split('/')
                builder.addRoute(addr[0], addr[1].toInt())
            }
        } else {
            builder.addRoute("0.0.0.0", 0)
        }

        // Configure IPv6 if enabled
        if (MmkvManager.decodeSettingsBool(AppConfig.PREF_IPV6_ENABLED) == true) {
            // An AWG tunnel only carries IPv6 if its config defines a v6 address;
            // adding the shared synthetic one would just break packets.
            if (awgProfile == null || awgAddedV6) {
                if (awgProfile == null) {
                    builder.addAddress(vpnConfig.ipv6Client, 126)
                }
                if (bypassLan) {
                    builder.addRoute("2000::", 3) // Currently only 1/8 of total IPv6 is in use
                    builder.addRoute("fc00::", 18) // Xray-core default FakeIPv6 Pool
                } else {
                    builder.addRoute("::", 0)
                }
            }
        }

        // Configure DNS servers. An AmneziaWG config carries its own resolvers;
        // private Amnezia networks often have no route to 1.1.1.1.
        val awgDnsServers = awgProfile?.awgDns
            ?.split(",")
            ?.map { it.trim() }
            ?.filter { it.isNotEmpty() && Utils.isPureIpAddress(it) }
            .orEmpty()
        val dnsServers = awgDnsServers.ifEmpty { SettingsManager.getVpnDnsServers() }
        dnsServers.forEach {
            if (Utils.isPureIpAddress(it)) {
                builder.addDnsServer(it)
            }
        }

        builder.setSession(V2RayServiceManager.getRunningServerName())
    }

    /**
     * Configures platform-specific VPN features for different Android versions.
     *
     * @param builder The VPN Builder to configure
     */
    private fun configurePlatformFeatures(builder: Builder) {
        // Android P (API 28) and above: Configure network callbacks
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            try {
                connectivity.requestNetwork(defaultNetworkRequest, defaultNetworkCallback)
            } catch (e: Exception) {
                LogUtil.e(AppConfig.TAG, "StartCore-VPN: Failed to request network", e)
            }
        }

        // Android Q (API 29) and above: Configure metering and HTTP proxy
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            builder.setMetered(false)
            if (MmkvManager.decodeSettingsBool(AppConfig.PREF_APPEND_HTTP_PROXY)) {
                builder.setHttpProxy(ProxyInfo.buildDirectProxy(LOOPBACK, SettingsManager.getHttpPort()))
            }
        }
    }

    /**
     * Configures per-app proxy rules for the VPN builder.
     *
     * - If per-app proxy is not enabled, disallow the VPN service's own package.
     * - If no apps are selected, disallow the VPN service's own package.
     * - If bypass mode is enabled, disallow all selected apps (including self).
     * - If proxy mode is enabled, only allow the selected apps (excluding self).
     *
     * @param builder The VPN Builder to configure.
     */
    private fun configurePerAppProxy(builder: Builder) {
        val selfPackageName = BuildConfig.APPLICATION_ID

        // If per-app proxy is not enabled, disallow the VPN service's own package and return
        if (MmkvManager.decodeSettingsBool(AppConfig.PREF_PER_APP_PROXY) == false) {
            builder.addDisallowedApplication(selfPackageName)
            return
        }

        // If no apps are selected, disallow the VPN service's own package and return
        val apps = MmkvManager.decodeSettingsStringSet(AppConfig.PREF_PER_APP_PROXY_SET)
        if (apps.isNullOrEmpty()) {
            builder.addDisallowedApplication(selfPackageName)
            return
        }

        val bypassApps = MmkvManager.decodeSettingsBool(AppConfig.PREF_BYPASS_APPS)
        // Handle the VPN service's own package according to the mode
        if (bypassApps) apps.add(selfPackageName) else apps.remove(selfPackageName)
        if (apps.isEmpty()) {
            builder.addDisallowedApplication(selfPackageName)
            return
        }

        apps.forEach {
            try {
                if (bypassApps) {
                    // In bypass mode, disallow the selected apps
                    builder.addDisallowedApplication(it)
                } else {
                    // In proxy mode, only allow the selected apps
                    builder.addAllowedApplication(it)
                }
            } catch (e: PackageManager.NameNotFoundException) {
                LogUtil.e(AppConfig.TAG, "StartCore-VPN: Failed to configure app", e)
            }
        }
    }

    /**
     * Runs the tun2socks process.
     * Starts the tun2socks process with the appropriate parameters.
     */
    private fun runTun2socks() {
        if (SettingsManager.isUsingHevTun()) {
            tun2SocksService = TProxyService(
                context = applicationContext,
                vpnInterface = mInterface,
                isRunningProvider = { isRunning },
                restartCallback = { runTun2socks() }
            )
        } else {
            tun2SocksService = null
        }

        tun2SocksService?.startTun2Socks()
    }

    private fun stopAllService() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post { stopAllService() }
            return
        }
        if (stopping) return
        val stopCore = V2RayServiceManager.beginVpnStop(this) ?: return
        stopping = true
        isRunning = false
        NotificationManager.stopSpeedNotification(null)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            try {
                connectivity.unregisterNetworkCallback(defaultNetworkCallback)
            } catch (e: Exception) {
                LogUtil.w(AppConfig.TAG, "StartCore-VPN: Failed to unregister callback", e)
            }
        }
        val tunnel = tun2SocksService
        tun2SocksService = null
        val byeDpi = localByeDpi
        localByeDpi = null
        try {
            if (::mInterface.isInitialized) mInterface.close()
        } catch (e: Exception) {
            LogUtil.e(AppConfig.TAG, "StartCore-VPN: Failed to close interface", e)
        }

        // Never wait for JNI on the Android main thread. A stalled native stop cannot
        // be interrupted; after a timeout only the dedicated daemon process is killed.
        val watchdog = Runnable {
            if (!V2RayServiceManager.isVpnOwner(this) || stopCompleted) return@Runnable
            LogUtil.e(AppConfig.TAG, "StartCore-VPN: Native teardown timed out")
            stopTimedOut = true
            stopFinished = null
            stopSelf()
            val name = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) android.app.Application.getProcessName() else {
                val manager = getSystemService(Context.ACTIVITY_SERVICE) as android.app.ActivityManager
                manager.runningAppProcesses?.firstOrNull { it.pid == Process.myPid() }?.processName
            }
            if (name == "$packageName:RunSoLibV2RayDaemon") {
                Process.killProcess(Process.myPid())
            } else {
                LogUtil.e(AppConfig.TAG, "StartCore-VPN: Refusing to kill non-daemon process: $name")
            }
        }
        mainHandler.postDelayed(watchdog, 8000L)
        Thread({
            var tunnelStopped = true
            try {
                if (tunnel is TProxyService) tunnel.stopTun2SocksChecked() else tunnel?.stopTun2Socks()
            } catch (e: Throwable) {
                tunnelStopped = false
                LogUtil.e(AppConfig.TAG, "StartCore-VPN: Tunnel stop failed", e)
            }
            val coreStopped = stopCore()
            byeDpi?.close()
            mainHandler.post {
                if (stopTimedOut || !V2RayServiceManager.isVpnOwner(this)) return@post
                val succeeded = tunnelStopped && coreStopped
                if (!succeeded) {
                    LogUtil.e(AppConfig.TAG, "StartCore-VPN: Teardown failed; waiting for watchdog")
                    return@post
                }
                mainHandler.removeCallbacks(watchdog)
                V2RayServiceManager.finishVpnStop(this, coreStarted)
                stopCompleted = true
                stopSelf()
                if (destroyed) {
                    V2RayServiceManager.releaseVpnOwner(this)
                    finishRestart()
                }
            }
        }, "vpn-native-stop").start()
    }
}

