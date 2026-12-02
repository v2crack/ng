package com.v2ray.ang.service

import android.app.Service
import android.content.Intent
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.ParcelFileDescriptor

/** Keep HEV's native threads/signal handlers outside the Go/Xray process. */
class HevTunnelService : Service() {
    companion object {
        internal const val EXTRA_TUN = "hev.tun"
        internal const val EXTRA_SOCKS_PORT = "hev.socks.port"
        internal const val START = 1
        internal const val READY = 2
        internal const val FAILED = 3
    }

    private var descriptor: ParcelFileDescriptor? = null
    private var tunnel: TProxyService? = null
    private val messenger = Messenger(Handler(Looper.getMainLooper()) { message ->
        if (message.what == START) {
            val started = startTunnel(message)
            try { message.replyTo?.send(Message.obtain(null, if (started) READY else FAILED)) }
            catch (_: Exception) { stopTunnel() }
            true
        } else false
    })

    override fun onBind(intent: Intent): IBinder = messenger.binder

    @Suppress("DEPRECATION")
    private fun startTunnel(message: Message): Boolean {
        val fd = message.data.getParcelable<ParcelFileDescriptor>(EXTRA_TUN) ?: return false
        if (tunnel != null) {
            fd.close()
            return true
        }
        descriptor = fd
        return try {
            val port = message.data.getInt(EXTRA_SOCKS_PORT)
            require(port in 1..65535)
            val worker = TProxyService(this, fd, { tunnel != null }, {}, socksPortOverride = port)
            tunnel = worker
            worker.startTun2Socks()
            true
        } catch (_: Exception) {
            // Avoid configuration/credential-bearing exceptions in cross-process diagnostics.
            stopTunnel()
            false
        }
    }

    override fun onUnbind(intent: Intent?): Boolean {
        stopTunnel()
        return false
    }

    override fun onDestroy() {
        stopTunnel()
        super.onDestroy()
    }

    private fun stopTunnel() {
        val worker = tunnel
        tunnel = null
        try {
            worker?.stopTun2Socks()
        } finally {
            try { descriptor?.close() } catch (_: Exception) { }
            descriptor = null
        }
    }
}
