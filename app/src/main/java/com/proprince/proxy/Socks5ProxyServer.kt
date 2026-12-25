package com.proprince.proxy

import java.io.DataInputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.ThreadFactory
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class Socks5ProxyServer(
    private val port: Int,
    private val authEnabled: Boolean,
    private val username: String,
    private val password: String
) {

    private val running = AtomicBoolean(false)
    private var serverSocket: ServerSocket? = null
    private var executor: ExecutorService? = null

    fun start() {
        if (!running.compareAndSet(false, true)) return

        val socket = ServerSocket().apply {
            reuseAddress = true
            try {
                receiveBufferSize = SOCKET_BUFFER_SIZE
            } catch (_: Exception) {
            }
            bind(InetSocketAddress(InetAddress.getByName("0.0.0.0"), port), ACCEPT_BACKLOG)
        }
        serverSocket = socket

        val threadCounter = AtomicInteger(1)
        val pool = Executors.newCachedThreadPool(ThreadFactory { runnable ->
            Thread(runnable, "Socks5Proxy-${threadCounter.getAndIncrement()}").apply {
                isDaemon = true
            }
        })
        executor = pool

        pool.execute {
            while (running.get()) {
                try {
                    val client = socket.accept()
                    tuneSocket(client, HANDSHAKE_TIMEOUT_MS)
                    pool.execute { handleClient(client) }
                } catch (_: Exception) {
                    if (!running.get()) break
                }
            }
        }
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        try {
            serverSocket?.close()
        } catch (_: Exception) {
        }
        serverSocket = null
        executor?.shutdownNow()
        executor = null
    }

    private fun tuneSocket(socket: Socket, timeoutMs: Int) {
        try {
            socket.tcpNoDelay = true
        } catch (_: Exception) {
        }
        try {
            socket.sendBufferSize = SOCKET_BUFFER_SIZE
        } catch (_: Exception) {
        }
        try {
            socket.receiveBufferSize = SOCKET_BUFFER_SIZE
        } catch (_: Exception) {
        }
        try {
            socket.keepAlive = true
        } catch (_: Exception) {
        }
        try {
            socket.soTimeout = timeoutMs
        } catch (_: Exception) {
        }
    }

    private fun handleClient(clientSocket: Socket) {
        TrafficStats.incConnections()
        var remoteSocket: Socket? = null
        try {
            val rawClientIn = clientSocket.getInputStream()
            val input = DataInputStream(rawClientIn)
            val output = clientSocket.getOutputStream()

            // 1. Greeting
            val version = input.readUnsignedByte()
            if (version != 0x05) return

            val nMethods = input.readUnsignedByte()
            val methods = ByteArray(nMethods)
            input.readFully(methods)

            val requireAuth = authEnabled && username.isNotEmpty()
            if (requireAuth) {
                if (!methods.contains(0x02.toByte())) {
                    output.write(byteArrayOf(0x05, 0xFF.toByte()))
                    output.flush()
                    return
                }
                output.write(byteArrayOf(0x05, 0x02))
                output.flush()

                // RFC 1929 Username/Password subnegotiation
                val authVer = input.readUnsignedByte()
                if (authVer != 0x01) return
                val uLen = input.readUnsignedByte()
                val uBytes = ByteArray(uLen)
                input.readFully(uBytes)
                val pLen = input.readUnsignedByte()
                val pBytes = ByteArray(pLen)
                input.readFully(pBytes)

                val providedUser = String(uBytes, Charsets.UTF_8)
                val providedPass = String(pBytes, Charsets.UTF_8)
                if (providedUser != username || providedPass != password) {
                    output.write(byteArrayOf(0x01, 0x01))
                    output.flush()
                    return
                }
                output.write(byteArrayOf(0x01, 0x00))
                output.flush()
            } else {
                if (!methods.contains(0x00.toByte())) {
                    output.write(byteArrayOf(0x05, 0xFF.toByte()))
                    output.flush()
                    return
                }
                output.write(byteArrayOf(0x05, 0x00))
                output.flush()
            }

            // 2. Request
            val reqVer = input.readUnsignedByte()
            val cmd = input.readUnsignedByte()
            input.readUnsignedByte() // RSV
            val atyp = input.readUnsignedByte()

            if (reqVer != 0x05 || cmd != 0x01) {
                sendReply(output, 0x07) // Command not supported
                return
            }

            val targetHost = when (atyp) {
                0x01 -> {
                    val addr = ByteArray(4)
                    input.readFully(addr)
                    InetAddress.getByAddress(addr).hostAddress ?: return
                }
                0x03 -> {
                    val len = input.readUnsignedByte()
                    val domain = ByteArray(len)
                    input.readFully(domain)
                    String(domain, Charsets.UTF_8)
                }
                0x04 -> {
                    val addr = ByteArray(16)
                    input.readFully(addr)
                    InetAddress.getByAddress(addr).hostAddress ?: return
                }
                else -> {
                    sendReply(output, 0x08) // Address type not supported
                    return
                }
            }

            val targetPort = input.readUnsignedShort()
            TrafficStats.addLog("SOCKS5 $targetHost:$targetPort")

            val remote = Socket()
            remoteSocket = remote
            tuneSocket(remote, TUNNEL_IDLE_TIMEOUT_MS)
            remote.connect(InetSocketAddress(targetHost, targetPort), CONNECT_TIMEOUT_MS)
            tuneSocket(remote, TUNNEL_IDLE_TIMEOUT_MS)
            try {
                clientSocket.soTimeout = TUNNEL_IDLE_TIMEOUT_MS
            } catch (_: Exception) {
            }

            sendReply(output, 0x00) // Succeeded

            val remoteIn = remote.getInputStream()
            val remoteOut = remote.getOutputStream()

            val pool = executor
            if (pool == null || pool.isShutdown) return

            val upstreamTask = pool.submit {
                try {
                    pipe(rawClientIn, remoteOut, isUpload = true)
                } catch (_: Exception) {
                } finally {
                    try {
                        remote.shutdownOutput()
                    } catch (_: Exception) {
                    }
                }
            }

            try {
                pipe(remoteIn, output, isUpload = false)
            } catch (_: Exception) {
            } finally {
                closeQuietly(remote)
                closeQuietly(clientSocket)
                upstreamTask.cancel(true)
            }
        } catch (_: Exception) {
        } finally {
            TrafficStats.decConnections()
            closeQuietly(remoteSocket)
            closeQuietly(clientSocket)
        }
    }

    private fun sendReply(output: OutputStream, status: Int) {
        try {
            output.write(byteArrayOf(0x05, status.toByte(), 0x00, 0x01, 0, 0, 0, 0, 0, 0))
            output.flush()
        } catch (_: Exception) {
        }
    }

    private fun pipe(input: InputStream, output: OutputStream, isUpload: Boolean) {
        val buffer = ByteArray(COPY_BUFFER_SIZE)
        while (running.get()) {
            val read = input.read(buffer)
            if (read == -1) break
            output.write(buffer, 0, read)
            if (isUpload) {
                TrafficStats.addTx(read.toLong())
            } else {
                TrafficStats.addRx(read.toLong())
            }
        }
    }

    private fun closeQuietly(socket: Socket?) {
        try {
            socket?.close()
        } catch (_: Exception) {
        }
    }

    companion object {
        private const val COPY_BUFFER_SIZE = 65536
        private const val SOCKET_BUFFER_SIZE = 262144
        private const val ACCEPT_BACKLOG = 256
        private const val CONNECT_TIMEOUT_MS = 15_000
        private const val HANDSHAKE_TIMEOUT_MS = 20_000
        private const val TUNNEL_IDLE_TIMEOUT_MS = 120_000
    }
}
