package com.v2ray.ang.service

import android.content.Context
import android.os.SystemClock
import android.util.Log
import com.v2ray.ang.AppConfig
import com.v2ray.ang.dto.TestServiceEvent
import com.v2ray.ang.handler.SettingsManager
import com.v2ray.ang.util.MessageUtil
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/** A bounded worker queue, not one coroutine (and queued native call) per profile. */
class RealPingWorkerService(
    private val context: Context,
    guids: List<String>,
    private val requestId: String = "",
    private val onFinish: (status: String) -> Unit = {}
) {
    private val guids = guids.distinct()
    // Each worker owns one native process; queue only as many as there are slots.
    private val threadCount = SettingsManager.getPingThreads().coerceIn(1, PingProbeClient.maxConcurrentProbes)
    private val dispatcher = Executors.newFixedThreadPool(threadCount).asCoroutineDispatcher()
    private val next = AtomicInteger(0)
    private val remaining = AtomicInteger(this.guids.size)
    private val progressLock = Any()
    private var startedAt = 0L
    @Volatile private var failed = false
    private val job: Job = CoroutineScope(Dispatchers.Main.immediate).launch(start = CoroutineStart.LAZY) {
        startedAt = SystemClock.elapsedRealtime()
        Log.i(AppConfig.TAG, "RealPing batch started count=${this@RealPingWorkerService.guids.size} workers=$threadCount")
        try {
        withContext(dispatcher) {
            coroutineScope {
                repeat(minOf(threadCount, this@RealPingWorkerService.guids.size)) {
                    launch {
                        PingProbeClient.withSlot(context) { measure ->
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            val index = next.getAndIncrement()
                            if (index >= this@RealPingWorkerService.guids.size) break
                            val guid = this@RealPingWorkerService.guids[index]
                            val result = try {
                                measure(guid)
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: PingInfrastructureException) {
                                throw e
                            } catch (e: Exception) {
                                throw PingInfrastructureException("Probe infrastructure failed")
                            }
                            currentCoroutineContext().ensureActive()
                            // Keep progress monotonically decreasing even if workers finish together.
                            synchronized(progressLock) {
                                MessageUtil.sendMsg2UI(context, AppConfig.MSG_MEASURE_CONFIG_SUCCESS,
                                    TestServiceEvent(requestId, guid = guid, delay = result))
                                MessageUtil.sendMsg2UI(context, AppConfig.MSG_MEASURE_CONFIG_NOTIFY,
                                    TestServiceEvent(requestId, remaining = remaining.decrementAndGet()))
                            }
                        }
                        }
                    }
                }
            }
        }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            failed = true
            Log.w(AppConfig.TAG, "RealPing batch failed: ${e.javaClass.simpleName}")
        }
    }.also { batch ->
        // Completion handlers also run if cancellation happens before the lazy body starts.
        batch.invokeOnCompletion { cause ->
            dispatcher.close()
            if (startedAt != 0L) {
                Log.i(AppConfig.TAG, "RealPing batch finished completed=${this.guids.size - remaining.get()} total=${this.guids.size} elapsedMs=${SystemClock.elapsedRealtime() - startedAt} cancelled=${cause != null}")
            }
            onFinish(if (cause == null && !failed) "0" else "-1")
        }
    }

    fun start() { job.start() }
    fun cancel() { job.cancel() }
    suspend fun join() { job.join() }

}
