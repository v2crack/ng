package com.v2ray.ang.service

import android.os.SystemClock
import kotlinx.coroutines.delay
import com.v2ray.ang.handler.SettingsManager
import com.v2ray.ang.handler.V2RayNativeManager
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import libv2ray.CoreCallbackHandler
import java.net.InetAddress
import java.net.ServerSocket

/** Full-config probe: unlike measureOutboundDelay, retains Xray app components. */
internal object CustomRealPing {
    // All probes live in :TestService and use tunFd=0. Serialize native controller creation
    // and startup (logger registration / environment writes), not the network measurements.
    // A small independent cap prevents provider observatories from exhausting the phone.
    private val startupGate = Mutex()
    private val slots = Semaphore(4)
    private val callback = object : CoreCallbackHandler {
        override fun startup() = 0L
        override fun shutdown() = 0L
        override fun onEmitStatus(l: Long, s: String?) = 0L
    }

    suspend fun measure(raw: String): Long = slots.withPermit {
        currentCoroutineContext().ensureActive()
        val core = startupGate.withLock { V2RayNativeManager.newCoreController(callback) }
        try {
            // Closing the reservation is unavoidable: Xray must bind the listener itself.
            // A rare bind race fails this profile, not the batch or a different application's port.
            val port = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }
            val config = CustomProbeConfig.prepare(raw, port)
            V2RayNativeManager.validateConfigAssets(config)
            currentCoroutineContext().ensureActive()
            startupGate.withLock { core.startLoop(config, 0) }
            currentCoroutineContext().ensureActive()
            // measureDelay uses THIS complete core instance (DNS/routing/balancers included).
            // Android HttpURLConnection's SOCKS support varies and may fail before any dial.
            // Observatory-backed balancers may initially select their fail-closed fallback.
            // Keep this SAME instance alive while its first observation pass becomes available.
            // Bound retry scheduling, not native execution: measureDelay cannot be interrupted.
            val needsWarmup = CustomProbeConfig.needsBalancerWarmup(raw)
            val deadline = SystemClock.elapsedRealtime() + if (needsWarmup) 8_000L else 0L
            val urls = listOf(SettingsManager.getDelayTestUrl(), SettingsManager.getDelayTestUrl(true))
            var attempt = 0
            var result = -1L
            while (true) {
                currentCoroutineContext().ensureActive()
                result = try { core.measureDelay(urls[attempt % urls.size]) } catch (_: Exception) { -1L }
                currentCoroutineContext().ensureActive()
                if (result >= 0L) break
                // A plain proxy needs only primary + alternative URL, not repeated warmup.
                if (!needsWarmup) {
                    if (++attempt >= urls.size) break
                    continue
                }
                val remaining = deadline - SystemClock.elapsedRealtime()
                if (remaining <= 0L) break
                delay(minOf(250L, remaining))
                if (SystemClock.elapsedRealtime() >= deadline) break
                attempt++
            }
            if (result >= 0) result.coerceAtLeast(1L) else -1L
        } finally {
            try { core.stopLoop() } catch (_: Exception) { }
        }
    }
}
