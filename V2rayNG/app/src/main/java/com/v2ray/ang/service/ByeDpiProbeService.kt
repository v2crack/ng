package com.v2ray.ang.service

import android.app.Service
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.SystemClock
import android.util.Log
import com.v2ray.ang.handler.ByeDpiArguments
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.Locale
import java.util.concurrent.Executors
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLException
import javax.net.ssl.SSLSocket

internal object ByeDpiProbeProtocol {
    const val PROBE = 1
    const val RESULT = 2
    const val TOKEN = "token"
    const val HOST = "host"
    const val ARGUMENTS = "arguments"
    const val DELAY = "delay"
    const val FAILURE = "failure"
}

/**
 * Measures one ByeDPI strategy by giving it real traffic and nothing else.
 *
 * The native proxy is a SOCKS5 server; it needs neither the VPN nor HEV. This process starts
 * `libbyedpi.so` on loopback, connects through it and completes a TLS handshake with certificate
 * and host name verification. The handshake exercises exactly what a DPI strategy rewrites - the
 * ClientHello - so success proves the strategy carried a real connection, and the elapsed time is
 * a real round trip rather than a synthetic delay.
 *
 * Limits a saved strategy cannot lift: the listener is bound to 127.0.0.1 by this service (the
 * strategy's own `--ip`/`--port`/`--no-udp` are rejected before argv), and a probe refuses to run
 * while any VPN is up, because those packets never reach the path the strategy exists to fix.
 */
class ByeDpiProbeService : Service() {
    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor { runnable -> Thread(runnable, "byedpi-probe") }
    private var busy = false // main looper only

    private val messenger = Messenger(Handler(Looper.getMainLooper()) { message ->
        if (message.what != ByeDpiProbeProtocol.PROBE) return@Handler false
        val reply = message.replyTo ?: return@Handler true
        val token = message.data.getString(ByeDpiProbeProtocol.TOKEN) ?: return@Handler true
        val host = message.data.getString(ByeDpiProbeProtocol.HOST)
        val arguments = message.data.getStringArrayList(ByeDpiProbeProtocol.ARGUMENTS)?.toList()
        if (busy || host == null || arguments == null) {
            send(reply, token, null, if (busy) "busy" else "internal")
            return@Handler true
        }
        busy = true
        worker.execute {
            val outcome = try {
                measure(host, arguments)
            } catch (_: Exception) {
                null to "internal"
            }
            main.post {
                busy = false
                send(reply, token, outcome.first, outcome.second)
            }
        }
        true
    })

    override fun onBind(intent: Intent?): IBinder = messenger.binder

    override fun onUnbind(intent: Intent?): Boolean {
        // Native threads need not answer cancellation. This process hosts a single probe, so
        // terminate it rather than risk a proxy left running behind a detached binder.
        android.os.Process.killProcess(android.os.Process.myPid())
        return false
    }

    override fun onDestroy() {
        worker.shutdownNow()
        super.onDestroy()
    }

    private fun send(reply: Messenger, token: String, delay: Long?, failure: String?) {
        try {
            reply.send(Message.obtain(null, ByeDpiProbeProtocol.RESULT).apply {
                data = Bundle().apply {
                    putString(ByeDpiProbeProtocol.TOKEN, token)
                    if (delay != null) putLong(ByeDpiProbeProtocol.DELAY, delay)
                    if (failure != null) putString(ByeDpiProbeProtocol.FAILURE, failure)
                }
            })
        } catch (_: Exception) { /* Client disconnected. */ }
    }

    /** @return delay of the first working attempt, or a failure code when every attempt failed. */
    private fun measure(host: String, arguments: List<String>): Pair<Long?, String?> {
        if (hasVpn()) return null to "vpn"
        // A saved strategy is untrusted input at probe time too, not only when it was edited.
        if (ByeDpiArguments.parse(ByeDpiArguments.format(arguments)) != arguments) return null to "internal"
        val name = host.trim().lowercase(Locale.ROOT)
        if (!validHost(name)) return null to "host"
        // ByeByeDPI substitutes its SNI placeholder with the site under test; without this a
        // pasted strategy would send the literal "{sni}" as the fake host name. Domain lists are
        // expanded the same way, into the inline host string upstream expects.
        val argv = try {
            ByeDpiArguments.expandLists(this, ByeDpiArguments.substituteSni(arguments, name))
        } catch (_: IllegalArgumentException) {
            // A list that no longer resolves is a property of the saved strategy, not a failure of
            // the probe, so it gets its own reason instead of the generic internal error.
            return null to "list"
        }
        val binary = File(applicationInfo.nativeLibraryDir, "libbyedpi.so")
        if (!binary.isFile) return null to "start"
        var failure = "start"
        // Each attempt gets a fresh proxy: desync caches are keyed by remote address, so reusing
        // one child would report the cached decision instead of exercising the strategy again.
        repeat(ATTEMPTS) { attempt ->
            val port = freePort()
            if (port == null) {
                failure = "start"
                return@repeat
            }
            val process = try {
                ProcessBuilder(
                    listOf(binary.absolutePath, "--ip", LOOPBACK, "--port", port.toString(), "--no-udp") + argv
                ).redirectErrorStream(true).redirectOutput(File("/dev/null")).start()
            } catch (_: Exception) {
                return null to "start"
            }
            try {
                if (!awaitListener(process, port)) {
                    failure = "start"
                    return@repeat
                }
                val (delay, error) = exchange(port, name)
                if (error == null && delay != null) {
                    Log.i(TAG, "strategy ok host=$name attempt=${attempt + 1} delay=${delay}ms")
                    return delay to null
                }
                failure = error ?: "internal"
                Log.i(TAG, "strategy failed host=$name attempt=${attempt + 1} reason=$failure")
                // A rejected argv or a refused domain name is deterministic: repeating it only
                // makes the whole run slower without ever producing a different answer.
                if (failure in TERMINAL) return null to failure
            } finally {
                terminate(process)
            }
        }
        return null to failure
    }

    /** One SOCKS5 CONNECT with a domain name, then a verified TLS handshake on top of it. */
    private fun exchange(port: Int, host: String): Pair<Long?, String?> {
        val name = host.toByteArray(Charsets.US_ASCII)
        val socket = Socket()
        try {
            socket.connect(InetSocketAddress(LOOPBACK, port), CONNECT_TIMEOUT)
            socket.soTimeout = IO_TIMEOUT
            val started = SystemClock.elapsedRealtime()
            val out = socket.getOutputStream()
            val input = socket.inputStream
            out.write(byteArrayOf(5, 1, 0))
            out.flush()
            val greeting = ByteArray(2)
            readFully(input, greeting)
            if (greeting[0] != 5.toByte() || greeting[1] != 0.toByte()) return null to "socks"
            // ATYP 3 keeps the domain in the request, as the tunnel path sends it: the native
            // proxy resolves the name itself, outside any tun, so a blocked DNS answer shows up
            // here instead of being hidden by an earlier lookup.
            out.write(
                byteArrayOf(5, 1, 0, 3, name.size.toByte()) + name +
                    byteArrayOf((443 shr 8).toByte(), (443 and 0xff).toByte())
            )
            out.flush()
            val head = ByteArray(4)
            readFully(input, head)
            if (head[0] != 5.toByte()) return null to "socks"
            if (head[1] != 0.toByte()) return null to if (head[1] == 8.toByte()) "domain" else "socks"
            // The bound address is irrelevant here, but it must be consumed before TLS starts.
            val boundLength = when (head[3].toInt()) {
                1 -> 4 + 2
                4 -> 16 + 2
                3 -> readLengthByte(input) + 2
                else -> return null to "socks"
            }
            readFully(input, ByteArray(boundLength))
            val ssl = verifiedTls(socket, host)
            ssl.startHandshake()
            val delay = SystemClock.elapsedRealtime() - started
            try { ssl.close() } catch (_: Exception) { }
            return delay.coerceAtLeast(1L) to null
        } catch (_: SocketTimeoutException) {
            return null to "timeout"
        } catch (_: SSLException) {
            return null to "tls"
        } catch (_: IOException) {
            return null to "socks"
        } finally {
            try { socket.close() } catch (_: Exception) { }
        }
    }

    /**
     * TLS against system CAs only; the certificate must match the requested name.
     *
     * The app's network security config also trusts user certificates, which is what a debugging
     * proxy installs. A measurement must not accept that: a strategy that only reaches a local
     * interceptor would otherwise be reported as a working connection to the real site.
     */
    private fun verifiedTls(socket: Socket, host: String): SSLSocket {
        val context = SSLContext.getInstance("TLS")
        val trust = javax.net.ssl.TrustManagerFactory.getInstance(
            javax.net.ssl.TrustManagerFactory.getDefaultAlgorithm()
        ).apply { init(null as java.security.KeyStore?) }.trustManagers
        context.init(null, trust, null)
        val ssl = context.socketFactory.createSocket(socket, host, 443, true) as SSLSocket
        ssl.soTimeout = IO_TIMEOUT
        ssl.sslParameters = ssl.sslParameters.also { it.endpointIdentificationAlgorithm = "HTTPS" }
        return ssl
    }

    private fun readLengthByte(input: InputStream): Int {
        val length = ByteArray(1)
        readFully(input, length)
        return length[0].toInt() and 0xff
    }

    private fun readFully(input: InputStream, buffer: ByteArray) {
        var offset = 0
        while (offset < buffer.size) {
            val read = input.read(buffer, offset, buffer.size - offset)
            if (read < 0) throw IOException("Unexpected end of stream")
            offset += read
        }
    }

    private fun validHost(host: String): Boolean =
        host.length in 1..253 && host.contains('.') && host.split('.').all {
            it.length in 1..63 && it.first().isLetterOrDigit() && it.last().isLetterOrDigit() &&
                it.all { c -> c.isLetterOrDigit() || c == '-' }
        }

    private fun freePort(): Int? = try {
        // Closed immediately; the proxy binds it right after. A lost race fails the attempt.
        ServerSocket(0, 1, InetAddress.getByName(LOOPBACK)).use { it.localPort }
    } catch (_: Exception) {
        null
    }

    private fun awaitListener(process: Process, port: Int): Boolean {
        val deadline = SystemClock.elapsedRealtime() + START_TIMEOUT
        while (SystemClock.elapsedRealtime() < deadline) {
            if (!process.isAlive) return false
            try {
                Socket().use { it.connect(InetSocketAddress(LOOPBACK, port), 200) }
                return true
            } catch (_: Exception) { }
            Thread.sleep(25)
        }
        return false
    }

    private fun terminate(process: Process) {
        try {
            process.destroy()
            if (!process.waitFor(500, java.util.concurrent.TimeUnit.MILLISECONDS)) {
                process.destroyForcibly()
                process.waitFor(500, java.util.concurrent.TimeUnit.MILLISECONDS)
            }
        } catch (_: Exception) { }
    }

    private fun hasVpn(): Boolean = try {
        val manager = getSystemService(ConnectivityManager::class.java)
        manager.allNetworks.any {
            manager.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
        }
    } catch (_: Exception) {
        // An unreadable network state must never be reported as a working strategy.
        true
    }

    private companion object {
        const val TAG = "ByeDpiProbe"
        const val LOOPBACK = "127.0.0.1"
        const val ATTEMPTS = 2
        const val CONNECT_TIMEOUT = 3_000
        const val START_TIMEOUT = 3_000L
        // Long enough for a slow mobile round trip, short enough that a strategy which black-holes
        // the connection does not stall the whole run.
        const val IO_TIMEOUT = 6_000

        /** Failures that another identical attempt cannot change. */
        val TERMINAL = setOf("start", "host", "domain")
    }
}
