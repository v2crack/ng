package com.v2ray.ang.handler

import java.net.HttpURLConnection
import java.util.concurrent.CancellationException

/** Cancellation for an interactive subscription refresh, including a pending HTTP request. */
class SubscriptionUpdateCancellation {
    @Volatile private var cancelled = false
    private var connection: HttpURLConnection? = null

    fun check() {
        if (cancelled) throw CancellationException("Subscription update cancelled")
    }

    @Synchronized fun attach(value: HttpURLConnection) {
        check()
        connection = value
    }

    @Synchronized fun detach(value: HttpURLConnection) {
        if (connection === value) connection = null
    }

    fun cancel() {
        val pending = synchronized(this) {
            cancelled = true
            connection.also { connection = null }
        }
        // Some Android HTTP implementations wait for socket I/O in disconnect().
        if (pending != null) Thread { pending.disconnect() }.start()
    }
}
