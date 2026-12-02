package com.v2ray.ang.service

import android.content.Context
import android.net.LocalSocket
import android.net.LocalSocketAddress
import com.v2ray.ang.handler.ByeDpiArguments
import com.v2ray.ang.handler.ByeDpiStrategyStore
import java.io.Closeable
import java.io.DataInputStream
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore

/** Exposes the private ByeDPI Unix socket to Xray as an authenticated loopback SOCKS endpoint. */
internal class ByeDpiLocalProxy private constructor(
    private val directory: File,
    private val process: Process,
    private val listener: ServerSocket,
) : Closeable {
    val port: Int get() = listener.localPort
    val user = "xray"
    val password: String = UUID.randomUUID().toString()
    private val executor = Executors.newCachedThreadPool()
    private val slots = Semaphore(32)
    private val sockets = mutableSetOf<Closeable>()
    private var closed = false

    private fun track(socket: Closeable): Boolean = synchronized(sockets) {
        if (closed) {
            socket.close()
            false
        } else sockets.add(socket)
    }

    private fun forget(socket: Closeable) {
        synchronized(sockets) { sockets.remove(socket) }
    }

    private fun serve() {
        executor.execute {
            try {
                while (true) {
                    val client = listener.accept()
                    if (!slots.tryAcquire()) {
                        client.close()
                        continue
                    }
                    try {
                        if (track(client)) executor.execute { relay(client) }
                        else slots.release()
                    } catch (_: Exception) {
                        forget(client)
                        client.close()
                        slots.release()
                    }
                }
            } catch (_: java.io.IOException) {
                // Shutting down the listener unblocks accept.
            }
        }
    }

    private fun relay(client: Socket) {
        try {
            client.use {
                client.soTimeout = 3000
                val input = DataInputStream(client.getInputStream())
                val output = client.getOutputStream()
                if (input.readUnsignedByte() != 5) return
                val methods = ByteArray(input.readUnsignedByte()).also(input::readFully)
                if (2.toByte() !in methods) {
                    output.write(byteArrayOf(5, -1))
                    return
                }
                output.write(byteArrayOf(5, 2))
                if (input.readUnsignedByte() != 1) return
                val name = ByteArray(input.readUnsignedByte()).also(input::readFully)
                val pass = ByteArray(input.readUnsignedByte()).also(input::readFully)
                if (!MessageDigest.isEqual(name, user.toByteArray()) ||
                    !MessageDigest.isEqual(pass, password.toByteArray())
                ) {
                    output.write(byteArrayOf(1, 1))
                    return
                }

                val backend = openBackend(directory)
                if (!track(backend)) return
                try {
                    backend.use {
                        client.soTimeout = 0
                        backend.soTimeout = 0
                        output.write(byteArrayOf(1, 0))
                        val upstream = executor.submit {
                            try {
                                input.copyTo(backend.outputStream)
                                backend.shutdownOutput()
                            } catch (_: Exception) {
                                runCatching { backend.close() }
                            }
                        }
                        try {
                            backend.inputStream.copyTo(output)
                            client.shutdownOutput()
                        } finally {
                            // Close the peer on EOF or error to release the other pump.
                            client.close()
                            upstream.cancel(true)
                        }
                    }
                } finally {
                    forget(backend)
                }
            }
        } catch (_: Exception) {
            // Every relay owns its sockets. A failed handshake or connection leaves others running.
        } finally {
            forget(client)
            slots.release()
        }
    }

    /** Must run on the thread that spawned ByeDPI. Its Linux parent-death signal tracks that thread. */
    fun awaitExit() {
        val exitCode = process.waitFor()
        val stopped = synchronized(sockets) { closed }
        if (!stopped) {
            com.v2ray.ang.util.LogUtil.w(com.v2ray.ang.AppConfig.TAG, "ByeDPI local proxy exited ($exitCode)")
            close()
        }
    }

    override fun close() {
        synchronized(sockets) {
            if (closed) return
            closed = true
            sockets.forEach { runCatching { it.close() } }
            sockets.clear()
        }
        runCatching { listener.close() }
        executor.shutdownNow()
        process.destroy()
        directory.deleteRecursively()
    }

    companion object {
        fun start(context: Context): ByeDpiLocalProxy {
            val directory = File(context.cacheDir, "bdx-${UUID.randomUUID().toString().take(8)}")
            check(directory.mkdir())
            var process: Process? = null
            var listener: ServerSocket? = null
            try {
                val path = File(directory, "s").absolutePath
                check(path.toByteArray().size < 108)
                val binary = File(context.applicationInfo.nativeLibraryDir, "libbyedpi.so")
                val strategy = ByeDpiStrategyStore.selected()?.arguments.orEmpty()
                require(strategy.isEmpty() || ByeDpiArguments.parse(ByeDpiArguments.format(strategy)) == strategy)
                val args = ByeDpiArguments.expandLists(context, ByeDpiArguments.substituteSni(strategy, null))
                val child = ProcessBuilder(listOf(binary.absolutePath, "--listen-unix", path, "--no-udp") + args)
                    .redirectErrorStream(true).redirectOutput(File("/dev/null")).start()
                process = child
                var ready = false
                repeat(40) {
                    if (!ready) {
                        check(child.isAlive) { "ByeDPI exited during launch" }
                        ready = runCatching { openBackend(directory).close() }.isSuccess
                        if (!ready) Thread.sleep(50)
                    }
                }
                check(ready) { "ByeDPI SOCKS endpoint unavailable" }
                val endpoint = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
                listener = endpoint
                return ByeDpiLocalProxy(directory, child, endpoint).also { it.serve() }
            } catch (e: Exception) {
                listener?.close()
                process?.destroy()
                directory.deleteRecursively()
                throw e
            }
        }

        private fun openBackend(directory: File): LocalSocket {
            val socket = LocalSocket()
            try {
                socket.connect(LocalSocketAddress(File(directory, "s").absolutePath, LocalSocketAddress.Namespace.FILESYSTEM))
                check(socket.peerCredentials.uid == android.os.Process.myUid())
                socket.soTimeout = 1000
                socket.outputStream.write(byteArrayOf(5, 1, 0))
                check(socket.inputStream.read() == 5 && socket.inputStream.read() == 0)
                return socket
            } catch (e: Exception) {
                socket.close()
                throw e
            }
        }
    }
}
