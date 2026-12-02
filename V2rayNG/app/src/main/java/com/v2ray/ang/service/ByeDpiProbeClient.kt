package com.v2ray.ang.service

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** Deliberately distinct from a strategy result: the strategy was never exercised. */
internal class ByeDpiProbeUnavailableException(message: String) : Exception(message)

/** Outcome of one strategy against one site, in the units the UI shows. */
sealed class ByeDpiProbeResult {
    data class Latency(val milliseconds: Long) : ByeDpiProbeResult()
    /** [code] is a machine-readable reason; the UI owns the wording. */
    data class Failure(val code: String) : ByeDpiProbeResult()
}

/**
 * Runs one strategy probe at a time in a dedicated process.
 *
 * Serial by design: every probe starts a native proxy, and parallel children would compete for
 * the same radio and the same desync caches, turning a per-strategy number into a queue artifact.
 */
internal object ByeDpiProbeClient {
    private const val REQUEST_TIMEOUT = 45_000L
    private val main = Handler(Looper.getMainLooper())

    suspend fun probe(context: Context, host: String, arguments: List<String>): ByeDpiProbeResult {
        val outcome = withTimeoutOrNull(REQUEST_TIMEOUT) {
            withContext(Dispatchers.Main.immediate) {
                val session = Session(context.applicationContext)
                try {
                    session.request(host, arguments)
                } finally {
                    // The process is killed by onUnbind; wait for that before the next probe
                    // starts, or two native proxies could briefly overlap.
                    withContext(NonCancellable) { session.stop().awaitOrGiveUp() }
                }
            }
        } ?: throw ByeDpiProbeUnavailableException("Probe request timed out")
        return outcome
    }

    private suspend fun CompletableDeferred<Unit>.awaitOrGiveUp() {
        withTimeoutOrNull(5_000L) { await() }
    }

    private class Session(private val context: Context) {
        private val dead = CompletableDeferred<Unit>()
        private var bound = false
        private var remote: Messenger? = null
        private var stopped = false
        private var pending: kotlinx.coroutines.CancellableContinuation<ByeDpiProbeResult>? = null
        private var token: String? = null
        private var terminalBinding = false

        private val reply = Messenger(Handler(Looper.getMainLooper()) { message ->
            if (message.what == ByeDpiProbeProtocol.RESULT && message.data.getString(ByeDpiProbeProtocol.TOKEN) == token) {
                val continuation = pending
                pending = null
                token = null
                if (continuation != null && continuation.isActive) {
                    val failure = message.data.getString(ByeDpiProbeProtocol.FAILURE)
                    val delay = message.data.getLong(ByeDpiProbeProtocol.DELAY, -1L)
                    when {
                        failure != null -> continuation.resume(ByeDpiProbeResult.Failure(failure))
                        delay > 0L -> continuation.resume(ByeDpiProbeResult.Latency(delay))
                        else -> continuation.resumeWithException(
                            ByeDpiProbeUnavailableException("Invalid probe response")
                        )
                    }
                }
            }
            true
        })

        private val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, binder: IBinder) {
                remote = Messenger(binder)
                try {
                    binder.linkToDeath({ main.post { died() } }, 0)
                    if (stopped) unbindNow() else sendPending()
                } catch (_: Exception) {
                    if (!binder.isBinderAlive) dead.complete(Unit)
                    fail("Unable to talk to the probe process")
                    if (stopped) unbindNow()
                }
            }
            override fun onServiceDisconnected(name: ComponentName) { fail("Probe process disconnected") }
            override fun onBindingDied(name: ComponentName) {
                terminalBinding = true
                fail("Probe binding died")
                dead.complete(Unit)
                if (stopped) unbindNow()
            }
            override fun onNullBinding(name: ComponentName) {
                terminalBinding = true
                fail("Probe process returned no binder")
                // No binder exists to prove process death, so the slot stays unusable.
                if (stopped) unbindNow()
            }
        }

        suspend fun request(host: String, arguments: List<String>): ByeDpiProbeResult =
            suspendCancellableCoroutine { continuation ->
                if (stopped || dead.isCompleted) {
                    continuation.resumeWithException(ByeDpiProbeUnavailableException("Probe process unavailable"))
                    return@suspendCancellableCoroutine
                }
                pending = continuation
                token = UUID.randomUUID().toString()
                hostName = host
                argv = arguments
                continuation.invokeOnCancellation { main.post { if (pending === continuation) pending = null } }
                if (remote != null) {
                    try { sendPending() } catch (_: Exception) { fail("Unable to send probe request") }
                } else if (!bound) {
                    try {
                        bound = context.bindService(
                            Intent(context, ByeDpiProbeService::class.java), connection, Context.BIND_AUTO_CREATE
                        )
                        if (!bound) {
                            dead.complete(Unit)
                            fail("Unable to bind probe process")
                        }
                    } catch (_: Exception) {
                        dead.complete(Unit)
                        fail("Unable to bind probe process")
                    }
                }
            }

        private var hostName: String? = null
        private var argv: List<String> = emptyList()

        private fun sendPending() {
            val request = Message.obtain(null, ByeDpiProbeProtocol.PROBE)
            request.replyTo = reply
            request.data = Bundle().apply {
                putString(ByeDpiProbeProtocol.TOKEN, token)
                putString(ByeDpiProbeProtocol.HOST, hostName)
                putStringArrayList(ByeDpiProbeProtocol.ARGUMENTS, ArrayList(argv))
            }
            remote!!.send(request)
        }

        private fun fail(message: String) {
            val continuation = pending
            pending = null
            if (continuation != null && continuation.isActive) {
                continuation.resumeWithException(ByeDpiProbeUnavailableException(message))
            }
        }

        private fun died() {
            dead.complete(Unit)
            fail("Probe process died")
        }

        private fun unbindNow() {
            if (bound) {
                bound = false
                try { context.unbindService(connection) } catch (_: Exception) { }
            }
        }

        fun stop(): CompletableDeferred<Unit> {
            if (stopped) return dead
            stopped = true
            if (remote != null) unbindNow() else if (!bound || terminalBinding) {
                unbindNow()
                dead.complete(Unit)
            }
            // A pending bind stays until its callback arrives: otherwise nothing would prove the
            // old process died before this client is used again.
            return dead
        }
    }
}
