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
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

internal class PingInfrastructureException(message: String) : Exception(message)

/** Bindings persist across requests; each process slot runs at most one probe at a time. */
internal object PingProbeClient {
    private val classes = arrayOf(
        PingProbe0Service::class.java, PingProbe1Service::class.java,
        PingProbe2Service::class.java, PingProbe3Service::class.java,
        PingProbe4Service::class.java, PingProbe5Service::class.java,
        PingProbe6Service::class.java, PingProbe7Service::class.java,
        PingProbe8Service::class.java, PingProbe9Service::class.java,
        PingProbe10Service::class.java, PingProbe11Service::class.java
    )
    val maxConcurrentProbes: Int get() = classes.size
    private val slots = Channel<Int>(classes.size).apply { classes.indices.forEach { trySend(it) } }
    private val main = Handler(Looper.getMainLooper())
    private val sessions = arrayOfNulls<Session>(classes.size) // main looper only

    suspend fun withSlot(context: Context, block: suspend (suspend (String) -> Long) -> Unit) {
        // Capacity timeout aborts the batch as an infrastructure error, never a server result.
        val slot = withTimeoutOrNull(10_000L) { slots.receive() }
            ?: throw PingInfrastructureException("No probe process available")
        try {
                block { guid ->
                withTimeoutOrNull(60_000L) {
                    withContext(Dispatchers.Main.immediate) {
                        val session = sessions[slot] ?: Session(context.applicationContext, slot).also { sessions[slot] = it }
                        session.request(guid)
                    }
                } ?: throw PingInfrastructureException("Probe request timed out")
            }
        } finally {
            withContext(NonCancellable) {
                val cleanup = withContext(Dispatchers.Main.immediate) {
                    val session = sessions[slot]
                    if (session == null) {
                        slots.trySend(slot)
                        null
                    } else {
                        val death = session.stop()
                        death.invokeOnCompletion {
                            main.post {
                                if (sessions[slot] === session) {
                                    sessions[slot] = null
                                    slots.trySend(slot)
                                }
                            }
                        }
                        death
                    }
                }
                if (cleanup != null && withTimeoutOrNull(5_000L) { cleanup.await(); true } != true) {
                    throw PingInfrastructureException("Probe process cleanup unconfirmed; slot quarantined")
                }
            }
        }
    }

    /** All binding and request state is confined to the main looper. */
    private class Session(private val context: Context, private val slot: Int) {
        private val dead = CompletableDeferred<Unit>()
        private var bound = false
        private var remote: Messenger? = null
        private var stopped = false
        private var broken = false
        private var terminalBinding = false
        private var pending: CancellableContinuation<Long>? = null
        private var token: String? = null
        private var guid: String? = null
        private val reply = Messenger(Handler(Looper.getMainLooper()) { message ->
            if (message.what == PingProtocol.RESULT && message.data.getString(PingProtocol.TOKEN) == token) {
                val continuation = pending
                pending = null
                token = null
                guid = null
                if (continuation != null && continuation.isActive) {
                    when {
                        message.data.getBoolean(PingProtocol.INFRASTRUCTURE_FAILURE, false) ->
                            continuation.resumeWithException(PingInfrastructureException("Probe preparation failed"))
                        !message.data.containsKey(PingProtocol.DELAY) ->
                            continuation.resumeWithException(PingInfrastructureException("Invalid probe response"))
                        else -> continuation.resume(message.data.getLong(PingProtocol.DELAY))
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
                    if (stopped) stopConnected() else sendPending()
                } catch (_: Exception) {
                    if (!binder.isBinderAlive) dead.complete(Unit)
                    fail("Unable to communicate with probe process")
                    if (stopped) stopConnected()
                }
            }
            override fun onServiceDisconnected(name: ComponentName) { fail("Probe service disconnected") }
            override fun onBindingDied(name: ComponentName) {
                terminalBinding = true
                fail("Probe binding died")
                if (stopped) unbind()
            }
            override fun onNullBinding(name: ComponentName) {
                terminalBinding = true
                fail("Probe service returned null binding")
                // No binder exists to prove process death; keep this slot quarantined.
                if (stopped) unbind()
            }
        }

        suspend fun request(profile: String): Long = suspendCancellableCoroutine { continuation ->
            if (stopped || broken || dead.isCompleted) {
                continuation.resumeWithException(PingInfrastructureException("Probe process unavailable"))
                return@suspendCancellableCoroutine
            }
            pending = continuation
            token = UUID.randomUUID().toString()
            guid = profile
            continuation.invokeOnCancellation { main.post { if (pending === continuation) pending = null } }
            if (remote != null) {
                try { sendPending() } catch (_: Exception) { fail("Unable to send probe request") }
            } else if (!bound) {
                try {
                    bound = context.bindService(Intent(context, classes[slot]), connection, Context.BIND_AUTO_CREATE)
                    if (!bound) {
                        dead.complete(Unit)
                        fail("Unable to bind probe service")
                    }
                } catch (_: Exception) {
                    dead.complete(Unit)
                    fail("Unable to bind probe service")
                }
            }
        }

        private fun sendPending() {
            val request = Message.obtain(null, PingProtocol.PROBE)
            request.replyTo = reply
            request.data = Bundle().apply {
                putString(PingProtocol.GUID, guid)
                putString(PingProtocol.TOKEN, token)
            }
            remote!!.send(request)
        }

        private fun fail(message: String) {
            broken = true
            val continuation = pending
            pending = null
            if (continuation != null && continuation.isActive) {
                continuation.resumeWithException(PingInfrastructureException(message))
            }
        }

        private fun died() {
            dead.complete(Unit)
            fail("Probe process died")
        }

        private fun unbind() {
            if (bound) {
                bound = false
                try { context.unbindService(connection) } catch (_: Exception) { }
            }
        }

        private fun stopConnected() {
            try { remote?.send(Message.obtain(null, PingProtocol.STOP)) } catch (_: Exception) { }
            unbind()
        }

        fun stop(): CompletableDeferred<Unit> {
            if (stopped) return dead
            stopped = true
            if (remote != null) {
                stopConnected()
            } else if (!bound) {
                dead.complete(Unit)
            } else if (terminalBinding) {
                unbind()
            }
            // A pending binding remains bound until its callback delivers a Binder; otherwise
            // there is no way to observe the old process dying before this slot is reused.
            return dead
        }
    }
}
