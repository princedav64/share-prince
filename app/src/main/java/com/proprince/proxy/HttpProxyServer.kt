package com.proprince.proxy

import android.util.Base64
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.ThreadFactory
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class HttpProxyServer(
    private val port: Int,
    private val authEnabled: Boolean,
    private val username: String,
    private val password: String
) {

    private val running = AtomicBoolean(false)
    private var serverSocket: ServerSocket? = null
    private var executor: ExecutorService? = null

    private val expectedAuthHeader: String? = if (authEnabled && username.isNotEmpty()) {
        val token = Base64.encodeToString("$username:$password".toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
        "Basic $token"
    } else {
        null
    }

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
            Thread(runnable, "HttpProxy-${threadCounter.getAndIncrement()}").apply {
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
        try {
            val clientIn = BufferedInputStream(clientSocket.getInputStream(), HEADER_BUFFER_SIZE)
            val clientOut = clientSocket.getOutputStream()

            val requestLine = readLine(clientIn) ?: return
            if (requestLine.isBlank()) return

            val parts = requestLine.split(" ")
            if (parts.size < 3) return

            val method = parts[0].uppercase()
            val target = parts[1]
            val version = parts[2]

            val headers = mutableListOf<String>()
            while (true) {
                val line = readLine(clientIn) ?: break
                if (line.isEmpty()) break
                headers.add(line)
            }

            if (expectedAuthHeader != null) {
                val provided = headers
                    .firstOrNull { it.startsWith("Proxy-Authorization:", ignoreCase = true) }
                    ?.substringAfter(":")
                    ?.trim()
                if (provided != expectedAuthHeader) {
                    writeAuthRequired(clientOut)
                    return
                }
            }

            if (method == "CONNECT") {
                handleConnectTunnel(target, clientSocket, clientIn, clientOut)
            } else {
                handleHttpRequest(method, target, version, headers, clientSocket, clientIn, clientOut)
            }
        } catch (_: Exception) {
        } finally {
            TrafficStats.decConnections()
            closeQuietly(clientSocket)
        }
    }

    private fun handleConnectTunnel(
        target: String,
        clientSocket: Socket,
        clientIn: InputStream,
        clientOut: OutputStream
    ) {
        val (host, remotePort) = parseHostPort(target, 443)
        if (host.isEmpty() || remotePort !in 1..65535) {
            writeError(clientOut, "400 Bad Request")
            return
        }

        TrafficStats.addLog("HTTPS $host:$remotePort")

        val remoteSocket = Socket()
        try {
            tuneSocket(remoteSocket, TUNNEL_IDLE_TIMEOUT_MS)
            remoteSocket.connect(InetSocketAddress(host, remotePort), CONNECT_TIMEOUT_MS)
            tuneSocket(remoteSocket, TUNNEL_IDLE_TIMEOUT_MS)
            try {
                clientSocket.soTimeout = TUNNEL_IDLE_TIMEOUT_MS
            } catch (_: Exception) {
            }

            clientOut.write(CONNECT_OK_BYTES)
            clientOut.flush()

            val remoteIn = remoteSocket.getInputStream()
            val remoteOut = remoteSocket.getOutputStream()

            val pool = executor
            if (pool == null || pool.isShutdown) return

            val upstreamTask = pool.submit {
                try {
                    pipe(clientIn, remoteOut, isUpload = true)
                } catch (_: Exception) {
                } finally {
                    try {
                        remoteSocket.shutdownOutput()
                    } catch (_: Exception) {
                    }
                }
            }

            try {
                pipe(remoteIn, clientOut, isUpload = false)
            } catch (_: Exception) {
            } finally {
                closeQuietly(remoteSocket)
                closeQuietly(clientSocket)
                upstreamTask.cancel(true)
            }
        } catch (_: Exception) {
            writeError(clientOut, "502 Bad Gateway")
        } finally {
            closeQuietly(remoteSocket)
        }
    }

    private fun handleHttpRequest(
        method: String,
        target: String,
        version: String,
        headers: List<String>,
        clientSocket: Socket,
        clientIn: InputStream,
        clientOut: OutputStream
    ) {
        val uri = try {
            URI(target)
        } catch (_: Exception) {
            writeError(clientOut, "400 Bad Request")
            return
        }

        var host = uri.host
        var remotePort = if (uri.port != -1) uri.port else 80

        if (host.isNullOrBlank()) {
            val hostHeader = headers.firstOrNull { it.startsWith("Host:", ignoreCase = true) }
                ?.substringAfter(":")?.trim()
            if (hostHeader.isNullOrBlank()) {
                writeError(clientOut, "400 Bad Request")
                return
            }
            val parsed = parseHostPort(hostHeader, 80)
            host = parsed.first
            remotePort = parsed.second
        }

        TrafficStats.addLog("HTTP $host:$remotePort")

        val rawPath = uri.rawPath.orEmpty().ifEmpty { "/" }
        val pathAndQuery = if (!uri.rawQuery.isNullOrEmpty()) "$rawPath?${uri.rawQuery}" else rawPath

        val remoteSocket = Socket()
        try {
            tuneSocket(remoteSocket, TUNNEL_IDLE_TIMEOUT_MS)
            remoteSocket.connect(InetSocketAddress(host, remotePort), CONNECT_TIMEOUT_MS)
            tuneSocket(remoteSocket, TUNNEL_IDLE_TIMEOUT_MS)
            try {
                clientSocket.soTimeout = TUNNEL_IDLE_TIMEOUT_MS
            } catch (_: Exception) {
            }

            val remoteOut = remoteSocket.getOutputStream()
            val remoteIn = remoteSocket.getInputStream()

            val requestBuilder = StringBuilder(512)
            requestBuilder.append("$method $pathAndQuery $version\r\n")

            var hasHostHeader = false
            var contentLength = -1L
            var isChunked = false

            for (header in headers) {
                val lower = header.lowercase()
                if (lower.startsWith("proxy-connection:") ||
                    lower.startsWith("proxy-authorization:") ||
                    lower.startsWith("connection:")
                ) {
                    continue
                }
                if (lower.startsWith("host:")) {
                    hasHostHeader = true
                }
                if (lower.startsWith("content-length:")) {
                    contentLength = header.substringAfter(":").trim().toLongOrNull() ?: -1L
                }
                if (lower.startsWith("transfer-encoding:") && lower.contains("chunked")) {
                    isChunked = true
                }
                requestBuilder.append(header).append("\r\n")
            }

            if (!hasHostHeader) {
                val hostVal = if (remotePort == 80) host else "$host:$remotePort"
                requestBuilder.append("Host: $hostVal\r\n")
            }
            requestBuilder.append("Connection: close\r\n\r\n")

            val reqBytes = requestBuilder.toString().toByteArray(Charsets.ISO_8859_1)
            remoteOut.write(reqBytes)
            remoteOut.flush()
            TrafficStats.addTx(reqBytes.size.toLong())

            if (contentLength > 0) {
                copyExact(clientIn, remoteOut, contentLength)
            } else if (isChunked) {
                val pool = executor
                pool?.execute {
                    try {
                        pipe(clientIn, remoteOut, isUpload = true)
                    } catch (_: Exception) {
                    }
                }
            }

            pipe(remoteIn, clientOut, isUpload = false)
        } catch (_: Exception) {
            writeError(clientOut, "502 Bad Gateway")
        } finally {
            closeQuietly(remoteSocket)
        }
    }

    private fun parseHostPort(authority: String, defaultPort: Int): Pair<String, Int> {
        val trimmed = authority.trim()
        if (trimmed.startsWith("[")) {
            val closeIdx = trimmed.indexOf(']')
            if (closeIdx > 0) {
                val host = trimmed.substring(1, closeIdx)
                val portStr = trimmed.substring(closeIdx + 1).removePrefix(":")
                val port = portStr.toIntOrNull() ?: defaultPort
                return host to port
            }
        }
        val colonIdx = trimmed.lastIndexOf(':')
        return if (colonIdx > 0) {
            val host = trimmed.substring(0, colonIdx)
            val port = trimmed.substring(colonIdx + 1).toIntOrNull() ?: defaultPort
            host to port
        } else {
            trimmed to defaultPort
        }
    }

    private fun readLine(input: InputStream): String? {
        val buffer = ByteArrayOutputStream(128)
        var prev = -1
        var count = 0
        while (count < MAX_HEADER_LINE_BYTES) {
            val b = input.read()
            if (b == -1) {
                return if (buffer.size() == 0) null else buffer.toString(Charsets.ISO_8859_1.name())
            }
            if (b == '\n'.code) {
                val bytes = buffer.toByteArray()
                val length = if (prev == '\r'.code && bytes.isNotEmpty()) bytes.size - 1 else bytes.size
                return String(bytes, 0, length, Charsets.ISO_8859_1)
            }
            buffer.write(b)
            prev = b
            count++
        }
        return buffer.toString(Charsets.ISO_8859_1.name())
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

    private fun copyExact(input: InputStream, output: OutputStream, totalBytes: Long) {
        val buffer = ByteArray(COPY_BUFFER_SIZE)
        var remaining = totalBytes
        while (remaining > 0 && running.get()) {
            val toRead = minOf(buffer.size.toLong(), remaining).toInt()
            val read = input.read(buffer, 0, toRead)
            if (read == -1) break
            output.write(buffer, 0, read)
            TrafficStats.addTx(read.toLong())
            remaining -= read
        }
    }

    private fun writeAuthRequired(output: OutputStream) {
        try {
            val response = "HTTP/1.1 407 Proxy Authentication Required\r\n" +
                "Proxy-Authenticate: Basic realm=\"Pro Prince\"\r\n" +
                "Connection: close\r\n" +
                "Content-Length: 0\r\n\r\n"
            output.write(response.toByteArray(Charsets.ISO_8859_1))
            output.flush()
        } catch (_: Exception) {
        }
    }

    private fun writeError(output: OutputStream, status: String) {
        try {
            val response = "HTTP/1.1 $status\r\nConnection: close\r\nContent-Length: 0\r\n\r\n"
            output.write(response.toByteArray(Charsets.ISO_8859_1))
            output.flush()
        } catch (_: Exception) {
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
        private const val HEADER_BUFFER_SIZE = 8192
        private const val ACCEPT_BACKLOG = 256
        private const val CONNECT_TIMEOUT_MS = 15_000
        private const val HANDSHAKE_TIMEOUT_MS = 20_000
        private const val TUNNEL_IDLE_TIMEOUT_MS = 120_000
        private const val MAX_HEADER_LINE_BYTES = 16 * 1024
        private val CONNECT_OK_BYTES =
            "HTTP/1.1 200 Connection Established\r\n\r\n".toByteArray(Charsets.ISO_8859_1)
    }
}
