package com.v2ray.ang.handler

import android.content.Context
import com.v2ray.ang.AppConfig
import com.v2ray.ang.util.LogUtil
import com.v2ray.ang.util.Utils
import go.Seq
import libv2ray.CoreCallbackHandler
import libv2ray.CoreController
import libv2ray.Libv2ray
import java.util.concurrent.atomic.AtomicBoolean

/**
 * V2Ray Native Library Manager
 *
 * Thread-safe singleton wrapper for Libv2ray native methods.
 * Provides initialization protection and unified API for V2Ray core operations.
 */
object V2RayNativeManager {
    private val initialized = AtomicBoolean(false)
    private var appContext: Context? = null

    /**
     * Initialize V2Ray core environment.
     * This method is thread-safe and ensures initialization happens only once.
     * Subsequent calls will be ignored silently.
     *
     */
    @Synchronized
    fun initCoreEnv(context: Context?) {
        if (!initialized.get()) {
            val application = context?.applicationContext
                ?: throw IllegalStateException("Core initialization requires an application context")
            try {
                Seq.setContext(application)
                // Finish asset installation before native config loading can reference GeoIP/GeoSite.
                SettingsManager.initAssets(application, application.assets)
                val assetPath = Utils.userAssetPath(application)
                appContext = application
                val deviceId = Utils.getDeviceIdForXUDPBaseKey()
                Libv2ray.initCoreEnv(assetPath, deviceId)
                initialized.set(true)
                LogUtil.i(AppConfig.TAG, "V2Ray core environment initialized successfully")
            } catch (e: Exception) {
                LogUtil.e(AppConfig.TAG, "Failed to initialize V2Ray core environment", e)
                initialized.set(false)
                throw e
            }
        } else {
            LogUtil.d(AppConfig.TAG, "V2Ray core environment already initialized, skipping")
        }
    }


    /** Fail safely before the bundled native geo loader can panic on a missing asset. */
    fun validateConfigAssets(config: String) {
        val context = appContext ?: throw IllegalStateException("Core environment is not initialized")
        GeoAssetPreflight.requireAvailable(config) { name ->
            val file = java.io.File(Utils.userAssetPath(context), name)
            if (file.exists()) {
                file.isFile && file.canRead() && file.length() > 0
            } else {
                try {
                    context.assets.open(java.io.File(name).name).use { it.read() != -1 }
                } catch (_: Exception) {
                    false
                }
            }
        }
    }

    /**
     * Get V2Ray core version.
     *
     * @return Version string of the V2Ray core
     */
    fun getLibVersion(): String {
        return try {
            Libv2ray.checkVersionX()
        } catch (e: Exception) {
            LogUtil.e(AppConfig.TAG, "Failed to check V2Ray version", e)
            "Unknown"
        }
    }

    /**
     * Measure outbound connection delay.
     *
     * @param config The configuration JSON string
     * @param testUrl The URL to test against
     * @return Delay in milliseconds, or -1 if test failed
     */
    fun measureOutboundDelay(config: String, testUrl: String): Long {
        return try {
            validateConfigAssets(config)
            Libv2ray.measureOutboundDelay(config, testUrl)
        } catch (e: Exception) {
            LogUtil.e(AppConfig.TAG, "Failed to measure outbound delay", e)
            -1L
        }
    }

    /**
     * Create a new core controller instance.
     *
     * @param handler The callback handler for core events
     * @return A new CoreController instance
     */
    fun newCoreController(handler: CoreCallbackHandler): CoreController {
        return try {
            Libv2ray.newCoreController(handler)
        } catch (e: Exception) {
            LogUtil.e(AppConfig.TAG, "Failed to create core controller", e)
            throw e
        }
    }
}
