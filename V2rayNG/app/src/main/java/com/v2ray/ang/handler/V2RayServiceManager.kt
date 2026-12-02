package com.v2ray.ang.handler

import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.ParcelFileDescriptor
import android.util.Log
import androidx.core.content.ContextCompat
import com.v2ray.ang.AppConfig
import com.v2ray.ang.R
import com.v2ray.ang.enums.EConfigType
import com.v2ray.ang.dto.ProfileItem
import com.v2ray.ang.extension.toast
import com.v2ray.ang.contracts.ServiceControl
import com.v2ray.ang.service.V2RayProxyOnlyService
import com.v2ray.ang.service.V2RayVpnService
import com.v2ray.ang.util.MessageUtil
import com.v2ray.ang.util.Utils
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.util.concurrent.locks.ReentrantLock
import com.v2ray.ang.fmt.AmneziaWgFmt
import com.v2ray.ang.util.LogUtil
import libv2ray.AwgCallbackHandler
import libv2ray.AwgController
import libv2ray.CoreCallbackHandler
import libv2ray.CoreController
import libv2ray.Libv2ray
import java.lang.ref.SoftReference
import java.util.concurrent.atomic.AtomicLong

object V2RayServiceManager {

    private val mMsgReceive = ReceiveMessageHandler()
    private var currentConfig: ProfileItem? = null

    // Protects measureV2rayDelay from concurrent calls that cause
    // "io: read/write on closed pipe" errors in the Xray core.
    private val measureDelayLock = ReentrantLock()

    private var _coreController: CoreController? = null
    private val coreController: CoreController
        get() {
            if (_coreController == null) {
                // Ensure core env is initialized before creating controller
                serviceControl?.get()?.getService()?.let { ctx ->
                    V2RayNativeManager.initCoreEnv(ctx)
                }
                _coreController = V2RayNativeManager.newCoreController(CoreCallback(serviceControl))
            }
            return _coreController!!
        }

    /**
     * Second engine for AMNEZIAWG profiles: the embedded amneziawg-go device,
     * which consumes the VpnService TUN directly instead of going through Xray.
     */
    private var _awgController: AwgController? = null
    private val awgController: AwgController
        get() {
            if (_awgController == null) {
                _awgController = Libv2ray.newAwgController(AwgCallback())
            }
            return _awgController!!
        }

    // The awg engine exposes cumulative counters while xray counters reset on read;
    // these track the previous read so queryStats returns per-interval deltas either way.
    private val lastAwgUplink = AtomicLong()
    private val lastAwgDownlink = AtomicLong()

    /** True when the selected profile must be served by the AWG engine. */
    fun isAwgProfileSelected(): Boolean =
        MmkvManager.getSelectServer()?.let {
            MmkvManager.decodeServerConfig(it)?.configType == EConfigType.AMNEZIAWG
        } == true

    /** True when the AWG engine itself is currently running. */
    fun isAwgRunning(): Boolean = try {
        _awgController?.isRunning == true
    } catch (e: Exception) {
        LogUtil.e(AppConfig.TAG, "Failed to query AWG engine state", e)
        false
    }

    // Held until a VPN instance is destroyed AND its native teardown succeeds.
    // Android can create another service instance while the old JNI stop is blocked.
    private val vpnLifecycleLock = Any()
    private var vpnOwner: V2RayVpnService? = null
    private var vpnTearingDown = false

    var serviceControl: SoftReference<ServiceControl>? = null
        set(value) {
            synchronized(vpnLifecycleLock) {
                if (vpnOwner != null && value?.get() !== vpnOwner) {
                    Log.w(AppConfig.TAG, "Ignoring service replacement while VPN owns lifecycle")
                    return
                }
                field = value
                V2RayNativeManager.initCoreEnv(value?.get()?.getService())
                _coreController = null
            }
        }

    fun claimVpnOwner(owner: V2RayVpnService): Boolean = synchronized(vpnLifecycleLock) {
        if (vpnOwner != null) return@synchronized false
        // Do not replace a live proxy controller either.
        if (serviceControl?.get() !is V2RayVpnService &&
            (_coreController?.isRunning == true || isAwgRunning())) return@synchronized false
        vpnOwner = owner
        vpnTearingDown = false
        serviceControl = SoftReference(owner)
        true
    }

    fun isVpnOwner(owner: V2RayVpnService): Boolean = synchronized(vpnLifecycleLock) {
        vpnOwner === owner
    }

    /** Capture exactly the controllers belonging to this owner before the worker starts. */
    fun beginVpnStop(owner: V2RayVpnService): (() -> Boolean)? = synchronized(vpnLifecycleLock) {
        if (vpnOwner !== owner || vpnTearingDown) return@synchronized null
        vpnTearingDown = true
        val core = _coreController
        val awg = _awgController
        val stop: () -> Boolean = {
            try {
                if (awg?.isRunning == true) awg.stopLoop()
                if (core?.isRunning == true) core.stopLoop()
                awg?.isRunning != true && core?.isRunning != true
            } catch (e: Throwable) {
                Log.e(AppConfig.TAG, "Failed to stop core loop", e)
                false
            }
        }
        stop
    }

    fun releaseVpnOwner(owner: V2RayVpnService) = synchronized(vpnLifecycleLock) {
        if (vpnOwner === owner) {
            vpnOwner = null
            vpnTearingDown = false
            if (serviceControl?.get() === owner) serviceControl = null
        }
    }

    /**
     * Starts the V2Ray service from a toggle action.
     * @param context The context from which the service is started.
     * @return True if the service was started successfully, false otherwise.
     */
    fun startVServiceFromToggle(context: Context): Boolean {
        if (MmkvManager.getSelectServer().isNullOrEmpty()) {
            context.toast(R.string.app_tile_first_use)
            return false
        }
        startContextService(context)
        return true
    }

    /**
     * Starts the V2Ray service.
     * @param context The context from which the service is started.
     * @param guid The GUID of the server configuration to use (optional).
     */
    fun startVService(context: Context, guid: String? = null) {
        if (guid != null) {
            MmkvManager.setSelectServer(guid)
        }
        startContextService(context)
    }

    /**
     * Stops the V2Ray service.
     * @param context The context from which the service is stopped.
     */
    fun stopVService(context: Context) {
        //context.toast(R.string.toast_services_stop)
        MessageUtil.sendMsg2Service(context, AppConfig.MSG_STATE_STOP, "")
    }

    /**
     * Checks if the V2Ray service is running.
     * @return True if the service is running, false otherwise.
     */
    fun isRunning(): Boolean = if (isAwgRunning()) true else coreController.isRunning

    /**
     * Gets the name of the currently running server.
     * @return The name of the running server.
     */
    fun getRunningServerName() = currentConfig?.remarks.orEmpty()

    /**
     * Starts the context service for V2Ray.
     * Chooses between VPN service or Proxy-only service based on user settings.
     * @param context The context from which the service is started.
     */
    private fun startContextService(context: Context) {
        synchronized(vpnLifecycleLock) {
            if (vpnTearingDown) {
                MessageUtil.sendMsg2UI(context, AppConfig.MSG_STATE_START_FAILURE, "")
                return
            }
        }
        V2RayNativeManager.initCoreEnv(context)
        // Covers both engines: a running AWG tunnel must not be restarted by a second tap.
        if (isRunning()) {
            return
        }
        val guid = MmkvManager.getSelectServer() ?: return
        val config = MmkvManager.decodeServerConfig(guid) ?: return
        // Xray-core has no `ssh` or `qwdtt` outbound; fail early with a clear
        // message instead of starting a core that rejects its own config.
        if (config.configType == EConfigType.SSH || config.configType == EConfigType.QWDTT) {
            context.toast(R.string.toast_protocol_not_supported)
            return
        }
        if (config.configType != EConfigType.CUSTOM
            && config.configType != EConfigType.POLICYGROUP
            && !Utils.isValidUrl(config.server)
            && !Utils.isPureIpAddress(config.server.orEmpty())
        ) return

        // The AWG engine has no userspace stack of its own: it needs the VpnService TUN.
        if (config.configType == EConfigType.AMNEZIAWG && !SettingsManager.isVpnMode()) {
            context.toast(R.string.toast_awg_requires_vpn_mode)
            return
        }
//        val result = V2rayConfigUtil.getV2rayConfig(context, guid)
//        if (!result.status) return

        if (MmkvManager.decodeSettingsBool(AppConfig.PREF_PROXY_SHARING)) {
            context.toast(R.string.toast_warning_pref_proxysharing_short)
        } else {
            context.toast(R.string.toast_services_start)
        }
        val intent = if (SettingsManager.isVpnMode()) {
            Intent(context.applicationContext, V2RayVpnService::class.java)
        } else {
            Intent(context.applicationContext, V2RayProxyOnlyService::class.java)
        }
        ContextCompat.startForegroundService(context, intent)
    }

    /**
     * Refer to the official documentation for [registerReceiver](https://developer.android.com/reference/androidx/core/content/ContextCompat#registerReceiver(android.content.Context,android.content.BroadcastReceiver,android.content.IntentFilter,int):
     * `registerReceiver(Context, BroadcastReceiver, IntentFilter, int)`.
     * Starts the V2Ray core service.
     */
    fun startCoreLoop(vpnInterface: ParcelFileDescriptor?, transform: ((String) -> String)? = null): Boolean {
        synchronized(vpnLifecycleLock) {
            if (vpnTearingDown || (vpnInterface == null && vpnOwner != null)) return false
        }
        V2RayNativeManager.initCoreEnv(getService())
        if (coreController.isRunning) {
            return false
        }

        val service = getService() ?: return false
        val guid = MmkvManager.getSelectServer() ?: return false
        val config = MmkvManager.decodeServerConfig(guid) ?: return false

        // AMNEZIAWG profiles bypass Xray entirely: the embedded amneziawg-go device
        // consumes the VpnService TUN directly.
        if (config.configType == EConfigType.AMNEZIAWG) {
            return startAwgLoop(config, vpnInterface)
        }

        val result = V2rayConfigManager.getV2rayConfig(service, guid)
        if (!result.status)
            return false

        try {
            val mFilter = IntentFilter(AppConfig.BROADCAST_ACTION_SERVICE)
            mFilter.addAction(Intent.ACTION_SCREEN_ON)
            mFilter.addAction(Intent.ACTION_SCREEN_OFF)
            mFilter.addAction(Intent.ACTION_USER_PRESENT)
            ContextCompat.registerReceiver(service, mMsgReceive, mFilter, Utils.receiverFlags())
        } catch (e: Exception) {
            Log.e(AppConfig.TAG, "Failed to register broadcast receiver", e)
            return false
        }

        currentConfig = config
        var tunFd = vpnInterface?.fd ?: 0
        if (SettingsManager.isUsingHevTun()) {
            tunFd = 0
        }

        try {
            NotificationManager.showNotification(currentConfig)
            val coreConfig = transform?.invoke(result.content) ?: result.content
            V2RayNativeManager.validateConfigAssets(coreConfig)
            coreController.startLoop(coreConfig, tunFd)
        } catch (e: Exception) {
            Log.e(AppConfig.TAG, "Failed to start Core loop", e)
            return false
        }

        if (coreController.isRunning == false) {
            MessageUtil.sendMsg2UI(service, AppConfig.MSG_STATE_START_FAILURE, "")
            NotificationManager.cancelNotification()
            return false
        }

        try {
            MessageUtil.sendMsg2UI(service, AppConfig.MSG_STATE_START_SUCCESS, "")
            //NotificationManager.showNotification(currentConfig)
            NotificationManager.startSpeedNotification(currentConfig)

        } catch (e: Exception) {
            Log.e(AppConfig.TAG, "Failed to startup service", e)
            return false
        }
        return true
    }

    /**
     * Starts the embedded AmneziaWG engine on the VpnService TUN.
     * Mirrors the success/failure reporting of [startCoreLoop] so the UI, the
     * quick tile and the widgets need no changes.
     */
    private fun startAwgLoop(config: ProfileItem, vpnInterface: ParcelFileDescriptor?): Boolean {
        val service = getService() ?: return false
        if (vpnInterface == null) {
            LogUtil.e(AppConfig.TAG, "StartCore-AWG: no VPN interface for AWG engine")
            return false
        }
        val controller = try {
            awgController.also {
                if (it.isRunning) return false
            }
        } catch (e: Exception) {
            LogUtil.e(AppConfig.TAG, "StartCore-AWG: optional AWG engine is unavailable", e)
            MessageUtil.sendMsg2UI(service, AppConfig.MSG_STATE_START_FAILURE, "")
            return false
        }

        val awgJson = AmneziaWgFmt.toAwgJson(config)
        if (awgJson == null) {
            LogUtil.e(AppConfig.TAG, "StartCore-AWG: profile is incomplete for AWG")
            MessageUtil.sendMsg2UI(service, AppConfig.MSG_STATE_START_FAILURE, "")
            return false
        }

        try {
            val mFilter = IntentFilter(AppConfig.BROADCAST_ACTION_SERVICE)
            mFilter.addAction(Intent.ACTION_SCREEN_ON)
            mFilter.addAction(Intent.ACTION_SCREEN_OFF)
            mFilter.addAction(Intent.ACTION_USER_PRESENT)
            ContextCompat.registerReceiver(service, mMsgReceive, mFilter, Utils.receiverFlags())
        } catch (e: Exception) {
            Log.e(AppConfig.TAG, "Failed to register broadcast receiver", e)
            return false
        }

        currentConfig = config
        lastAwgUplink.set(0)
        lastAwgDownlink.set(0)

        return try {
            NotificationManager.showNotification(currentConfig)
            // The VpnService keeps mInterface and closes it on stop. Hand the
            // AWG engine its own duplicate so the fd is not closed twice.
            val dup = ParcelFileDescriptor.dup(vpnInterface.fileDescriptor)
            try {
                controller.startLoop(awgJson, dup.detachFd())
            } catch (e: Exception) {
                dup.close()
                throw e
            }

            if (!controller.isRunning) {
                MessageUtil.sendMsg2UI(service, AppConfig.MSG_STATE_START_FAILURE, "")
                NotificationManager.cancelNotification()
                return false
            }

            MessageUtil.sendMsg2UI(service, AppConfig.MSG_STATE_START_SUCCESS, "")
            NotificationManager.startSpeedNotification(currentConfig)
            true
        } catch (e: Exception) {
            LogUtil.e(AppConfig.TAG, "Failed to start AWG engine", e)
            MessageUtil.sendMsg2UI(service, AppConfig.MSG_STATE_START_FAILURE, "")
            NotificationManager.cancelNotification()
            false
        }
    }

    /**
     * Stops the V2Ray core service.
     * Unregisters broadcast receivers, stops notifications, and shuts down plugins.
     * @return True if the core was stopped successfully, false otherwise.
     */
    fun stopCoreLoop(): Boolean {
        // A rejected or stale proxy service must never stop a VPN owner's core.
        synchronized(vpnLifecycleLock) { if (vpnOwner != null) return false }
        val service = getService() ?: return false

        if (isAwgRunning()) {
            val controller = awgController
            CoroutineScope(Dispatchers.IO).launch {
                try {
                    controller.stopLoop()
                } catch (e: Exception) {
                    Log.e(AppConfig.TAG, "Failed to stop AWG loop", e)
                }
            }
        } else if (coreController.isRunning) {
            // Capture the instance: a new service may reset the controller before this runs.
            val controller = coreController
            CoroutineScope(Dispatchers.IO).launch {
                try {
                    controller.stopLoop()
                } catch (e: Exception) {
                    Log.e(AppConfig.TAG, "Failed to stop V2Ray loop", e)
                }
            }
        }

        MessageUtil.sendMsg2UI(service, AppConfig.MSG_STATE_STOP_SUCCESS, "")
        NotificationManager.cancelNotification()

        try {
            service.unregisterReceiver(mMsgReceive)
        } catch (e: Exception) {
            Log.e(AppConfig.TAG, "Failed to unregister broadcast receiver", e)
        }

        return true
    }

    /** Finish a VPN stop only after both native components returned. */
    fun finishVpnStop(service: Service, succeeded: Boolean) {
        NotificationManager.cancelNotification()
        try {
            service.unregisterReceiver(mMsgReceive)
        } catch (e: Exception) {
            Log.e(AppConfig.TAG, "Failed to unregister broadcast receiver", e)
        }
        MessageUtil.sendMsg2UI(
            service,
            if (succeeded) AppConfig.MSG_STATE_STOP_SUCCESS else AppConfig.MSG_STATE_START_FAILURE,
            ""
        )
    }

    /** Queries traffic counters from the running engine. */
    fun queryStats(tag: String, link: String): Long {
        if (isAwgRunning()) {
            val total = awgController.queryStats(link)
            val last = if (link == AppConfig.UPLINK) lastAwgUplink else lastAwgDownlink
            return (total - last.getAndSet(total)).coerceAtLeast(0)
        }
        return coreController.queryStats(tag, link)
    }

    /**
     * Measures the connection delay for the current V2Ray configuration.
     * Tests with primary URL first, then falls back to alternative URL if needed.
     * Also fetches remote IP information if the delay test was successful.
     */
    private fun measureV2rayDelay() {
        if (isRunning() == false) {
            return
        }

        CoroutineScope(Dispatchers.IO).launch {
            if (!measureDelayLock.tryLock()) {
                Log.w(AppConfig.TAG, "measureV2rayDelay: another measurement in progress, skipping")
                return@launch
            }
            try {
                val service = getService() ?: return@launch
                var time = -1L
                var errorStr = ""

                if (isAwgRunning()) {
                    // This app is excluded from the VPN. A direct endpoint TCP handshake
                    // cannot establish that the AWG tunnel carries application traffic.
                    errorStr = "Connection testing is not supported for the running AWG tunnel"
                } else {
                    // measureDelay probes through the existing core instance, including
                    // CUSTOM routing, balancers and DNS. Never replace a failed proxy
                    // transaction with a successful TCP handshake to the server endpoint.
                    for (alternative in listOf(false, true)) {
                        try {
                            time = coreController.measureDelay(SettingsManager.getDelayTestUrl(alternative))
                            if (time >= 0) break
                            errorStr = "Proxy HTTP probe failed"
                        } catch (_: Exception) {
                            // Core errors can contain provider endpoints or credentials.
                            errorStr = "Proxy HTTP probe failed"
                        }
                    }
                }

                val result = if (time >= 0) {
                    service.getString(R.string.connection_test_available, time)
                } else {
                    service.getString(R.string.connection_test_error, errorStr)
                }
                Log.d(AppConfig.TAG, "measureV2rayDelay: result time=$time, errorStr=$errorStr")
                MessageUtil.sendMsg2UI(
                    service,
                    if (time >= 0) AppConfig.MSG_MEASURE_DELAY_SUCCESS else AppConfig.MSG_MEASURE_DELAY_FAILURE,
                    result
                )

                // Only fetch IP info if the delay test was successful
                if (time >= 0) {
                    SpeedtestManager.getRemoteIPInfo()?.let { ip ->
                        MessageUtil.sendMsg2UI(service, AppConfig.MSG_MEASURE_DELAY_SUCCESS, "$result\n$ip")
                    }
                }
            } finally {
                measureDelayLock.unlock()
            }
        }
    }

    /**
     * Gets the current service instance.
     * @return The current service instance, or null if not available.
     */
    private fun getService(): Service? {
        return serviceControl?.get()?.getService()
    }

    /**
     * Receives AWG engine diagnostics. The engine is part of the same
     * libv2ray.aar, so the bindings are referenced directly: a missing AWG
     * core is a build error, not a runtime reflection fallback.
     */
    private class AwgCallback : AwgCallbackHandler {
        override fun onEmitStatus(level: Int, msg: String?): Long {
            if (msg != null) {
                // Direct Log calls: engine diagnostics must remain visible
                // regardless of the app's own log-level preference.
                if (level > 0) {
                    Log.w(AppConfig.TAG, "AWG: $msg")
                } else {
                    Log.i(AppConfig.TAG, "AWG: $msg")
                }
            }
            return 0L
        }
    }

    /**
     * Core callback handler implementation for handling V2Ray core events.
     * Handles startup, shutdown, socket protection, and status emission.
     */
    private class CoreCallback(private val owner: SoftReference<ServiceControl>?) : CoreCallbackHandler {
        /**
         * Called when V2Ray core starts up.
         * @return 0 for success, any other value for failure.
         */
        override fun startup(): Long {
            return 0
        }

        /**
         * Called when V2Ray core shuts down.
         * @return 0 for success, any other value for failure.
         */
        override fun shutdown(): Long {
            val originalOwner = owner?.get() ?: return -1
            if (serviceControl?.get() !== originalOwner) return 0
            return try {
                originalOwner.stopService()
                0
            } catch (e: Exception) {
                Log.e(AppConfig.TAG, "Failed to stop service in callback", e)
                -1
            }
        }

        /**
         * Called when V2Ray core emits status information.
         * @param l Status code.
         * @param s Status message.
         * @return Always returns 0.
         */
        override fun onEmitStatus(l: Long, s: String?): Long {
            return 0
        }
    }

    /**
     * Broadcast receiver for handling messages sent to the service.
     * Handles registration, service control, and screen events.
     */
    private class ReceiveMessageHandler : BroadcastReceiver() {
        /**
         * Handles received broadcast messages.
         * Processes service control messages and screen state changes.
         * @param ctx The context in which the receiver is running.
         * @param intent The intent being received.
         */
        override fun onReceive(ctx: Context?, intent: Intent?) {
            val serviceControl = serviceControl?.get() ?: return
            when (intent?.getIntExtra("key", 0)) {
                AppConfig.MSG_REGISTER_CLIENT -> {
                    if (isRunning()) {
                        MessageUtil.sendMsg2UI(serviceControl.getService(), AppConfig.MSG_STATE_RUNNING, "")
                    } else {
                        MessageUtil.sendMsg2UI(serviceControl.getService(), AppConfig.MSG_STATE_NOT_RUNNING, "")
                    }
                }

                AppConfig.MSG_UNREGISTER_CLIENT -> {
                    // nothing to do
                }

                AppConfig.MSG_STATE_START -> {
                    // nothing to do
                }

                AppConfig.MSG_STATE_STOP -> {
                    Log.i(AppConfig.TAG, "Stop Service")
                    serviceControl.stopService()
                }

                AppConfig.MSG_STATE_RESTART -> {
                    Log.i(AppConfig.TAG, "Restart Service")
                    val service = serviceControl.getService()
                    if (service is V2RayVpnService) {
                        service.restartAfterStop()
                    } else {
                        serviceControl.stopService()
                        android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({ startVService(service) }, 500L)
                    }
                }

                AppConfig.MSG_MEASURE_DELAY -> {
                    measureV2rayDelay()
                }
            }

            when (intent?.action) {
                Intent.ACTION_SCREEN_OFF -> {
                    Log.i(AppConfig.TAG, "SCREEN_OFF, stop querying stats")
                    NotificationManager.stopSpeedNotification(currentConfig)
                }

                Intent.ACTION_SCREEN_ON -> {
                    Log.i(AppConfig.TAG, "SCREEN_ON, start querying stats")
                    NotificationManager.startSpeedNotification(currentConfig)
                }
            }
        }
    }
}
