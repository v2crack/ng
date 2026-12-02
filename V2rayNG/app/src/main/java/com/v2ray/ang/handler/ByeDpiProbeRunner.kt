package com.v2ray.ang.handler

import android.content.Context
import com.v2ray.ang.service.ByeDpiProbeClient
import com.v2ray.ang.service.ByeDpiProbeResult
import com.v2ray.ang.service.ByeDpiProbeUnavailableException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Runs saved strategies one after another against a single site and publishes progress.
 *
 * The order is the saved order, and results are published as they arrive: a strategy that hangs
 * must not hide the fact that the previous ones already answered.
 */
object ByeDpiProbeRunner {
    data class State(
        val host: String? = null,
        val done: Int = 0,
        val total: Int = 0,
        val running: Boolean = false,
        val results: Map<String, ByeDpiProbeResult> = emptyMap()
    )

    private val gate = Mutex()
    private val mutable = MutableStateFlow(State())
    val state: StateFlow<State> = mutable.asStateFlow()

    suspend fun run(context: Context, host: String, strategies: List<ByeDpiStrategy>) {
        if (strategies.isEmpty()) return
        gate.withLock {
            mutable.value = State(host = host, total = strategies.size, running = true)
            val results = LinkedHashMap<String, ByeDpiProbeResult>()
            try {
                for (strategy in strategies) {
                    currentCoroutineContext().ensureActive()
                    val result = try {
                        ByeDpiProbeClient.probe(context, host, strategy.arguments)
                    } catch (e: ByeDpiProbeUnavailableException) {
                        // The probe infrastructure itself is broken, so the remaining strategies
                        // cannot be measured either: stop instead of reporting invented failures.
                        strategies.drop(results.size).forEach { results[it.id] = ByeDpiProbeResult.Failure("unavailable") }
                        mutable.value = State(host, strategies.size, strategies.size, true, results.toMap())
                        break
                    }
                    results[strategy.id] = result
                    mutable.value = State(host, results.size, strategies.size, true, results.toMap())
                }
            } finally {
                mutable.value = mutable.value.copy(running = false)
            }
        }
    }

    /** Clears the previous run, e.g. when the user opens the site picker again. */
    fun reset() {
        mutable.value = State()
    }

    fun isRunning(): Boolean = mutable.value.running
}
