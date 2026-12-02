package com.v2ray.ang.service

import android.app.Service
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.Process
import com.v2ray.ang.enums.EConfigType
import com.v2ray.ang.handler.MmkvManager
import com.v2ray.ang.handler.SettingsManager
import com.v2ray.ang.handler.V2RayNativeManager
import com.v2ray.ang.handler.V2rayConfigManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

internal object PingProtocol {
    const val PROBE = 1
    const val RESULT = 2
    const val STOP = 3
    const val GUID = "guid"
    const val TOKEN = "token"
    const val DELAY = "delay"
    const val INFRASTRUCTURE_FAILURE = "infrastructure_failure"
}

/** One native probe at a time in this process, never in the VPN or coordinator. */
abstract class PingProbeService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val main = Handler(Looper.getMainLooper())
    private var active: Job? = null // accessed only by the service main looper
    private val messenger = Messenger(Handler(Looper.getMainLooper()) { message ->
        if (message.what == PingProtocol.STOP) {
            Process.killProcess(Process.myPid())
            return@Handler true
        }
        if (message.what != PingProtocol.PROBE) return@Handler false
        val reply = message.replyTo ?: return@Handler true
        val guid = message.data.getString(PingProtocol.GUID) ?: return@Handler true
        val token = message.data.getString(PingProtocol.TOKEN) ?: return@Handler true
        if (active != null) {
            sendResult(reply, token, infrastructureFailure = true)
        } else {
            active = scope.launch {
                val result = try { probe(guid) } catch (_: Exception) { null }
                main.post {
                    active = null
                    sendResult(reply, token, result, infrastructureFailure = result == null)
                }
            }
        }
        true
    })

    override fun onBind(intent: Intent?): IBinder = messenger.binder

    override fun onUnbind(intent: Intent?): Boolean {
        // Native calls need not respond to coroutine cancellation. This process hosts only
        // this slot, so terminate it rather than leave a cancelled core running indefinitely.
        Process.killProcess(Process.myPid())
        return false
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private fun sendResult(reply: Messenger, token: String, delay: Long? = null, infrastructureFailure: Boolean = false) {
        try {
            val result = Message.obtain(null, PingProtocol.RESULT)
            result.data = Bundle().apply {
                putString(PingProtocol.TOKEN, token)
                putBoolean(PingProtocol.INFRASTRUCTURE_FAILURE, infrastructureFailure)
                if (delay != null) putLong(PingProtocol.DELAY, delay)
            }
            reply.send(result)
        } catch (_: Exception) { /* Client disconnected. */ }
    }

    private suspend fun probe(guid: String): Long {
        val profile = MmkvManager.decodeServerConfig(guid) ?: throw IllegalStateException("Profile unavailable")
        if (profile.configType == EConfigType.AMNEZIAWG) {
            throw IllegalStateException("Unsupported profile type")
        }
        // Match b7: one outbound measurement per profile, using only the configured URL.
        // Each worker has its own process so native global DNS state is not shared.
        V2RayNativeManager.initCoreEnv(applicationContext)
        val config = V2rayConfigManager.getV2rayConfig4Speedtest(this, guid)
        if (!config.status) return -1L
        V2RayNativeManager.validateConfigAssets(config.content)
        // CUSTOM profiles may depend on their DNS, routing rules and balancers. The lightweight
        // outbound probe removes those components, so run their complete configuration instead.
        val delay = if (profile.configType == EConfigType.CUSTOM) {
            CustomRealPing.measure(config.content)
        } else {
            V2RayNativeManager.measureOutboundDelay(config.content, SettingsManager.getDelayTestUrl())
        }
        return if (delay >= 0L) delay.coerceAtLeast(1L) else -1L
    }
}

class PingProbe0Service : PingProbeService()
class PingProbe1Service : PingProbeService()
class PingProbe2Service : PingProbeService()
class PingProbe3Service : PingProbeService()
class PingProbe4Service : PingProbeService()
class PingProbe5Service : PingProbeService()
class PingProbe6Service : PingProbeService()
class PingProbe7Service : PingProbeService()
class PingProbe8Service : PingProbeService()
class PingProbe9Service : PingProbeService()
class PingProbe10Service : PingProbeService()
class PingProbe11Service : PingProbeService()
