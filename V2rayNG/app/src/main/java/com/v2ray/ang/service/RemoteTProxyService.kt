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
import android.os.ParcelFileDescriptor
import com.v2ray.ang.contracts.Tun2SocksControl
import com.v2ray.ang.handler.SettingsManager

/** VPN-owned binding; the native HEV library is loaded only by HevTunnelService. */
class RemoteTProxyService(
    private val context: Context,
    private val vpnInterface: ParcelFileDescriptor,
    private val isRunningProvider: () -> Boolean,
    // Kept source-compatible with the former in-process worker's constructor.
    private val restartCallback: () -> Unit,
    private val failureCallback: () -> Unit = {}
) : Tun2SocksControl {
    private var connection: ServiceConnection? = null
    private var replies: Messenger? = null

    override fun startTun2Socks() {
        if (connection != null) return
        val callback = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, service: IBinder) {
                if (connection !== this) return
                if (!isRunningProvider()) {
                    stopTun2Socks()
                    return
                }
                val expected = this
                val receiver = Messenger(Handler(Looper.getMainLooper()) { reply ->
                    if (connection === expected && reply.what == HevTunnelService.FAILED) failed(expected)
                    true
                })
                replies = receiver
                try {
                    // FDs cannot be carried by bindService Intents; send via Binder after binding.
                    ParcelFileDescriptor.dup(vpnInterface.fileDescriptor).use { duplicate ->
                        val request = Message.obtain(null, HevTunnelService.START).apply {
                            replyTo = receiver
                            data = Bundle().apply {
                                putParcelable(HevTunnelService.EXTRA_TUN, duplicate)
                                putInt(HevTunnelService.EXTRA_SOCKS_PORT, SettingsManager.getSocksPort())
                            }
                        }
                        Messenger(service).send(request)
                    }
                } catch (_: Exception) { failed(expected) }
            }

            override fun onServiceDisconnected(name: ComponentName) = failed(this)
            override fun onBindingDied(name: ComponentName) = failed(this)
            override fun onNullBinding(name: ComponentName) = failed(this)
        }
        connection = callback
        try {
            if (!context.bindService(Intent(context, HevTunnelService::class.java), callback, Context.BIND_AUTO_CREATE)) {
                connection = null
                throw IllegalStateException("Unable to bind isolated tunnel worker")
            }
        } catch (error: Exception) {
            if (connection === callback) connection = null
            throw error
        }
    }

    override fun stopTun2Socks() {
        val previous = connection ?: return
        connection = null
        replies = null
        try { context.unbindService(previous) } catch (_: IllegalArgumentException) { }
    }

    private fun failed(callback: ServiceConnection) {
        if (connection !== callback) return
        stopTun2Socks()
        // Fail closed instead of reconnecting forever on invalid native configuration.
        if (isRunningProvider()) failureCallback()
    }
}
