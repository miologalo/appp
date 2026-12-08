package com.sadi.proxybot

import android.util.Base64
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets
import kotlin.concurrent.thread

data class ProxyConfig(
    val protocol: String,
    val host: String,
    val port: Int,
    val user: String? = null,
    val pass: String? = null
)

class LocalProxyBridge(private val localPort: Int = 8899) {
    private var serverSocket: ServerSocket? = null
    @Volatile var isRunning = false
    private var config: ProxyConfig? = null

    fun start(proxyConfig: ProxyConfig) {
        stop()
        config = proxyConfig
        isRunning = true
        thread(isDaemon = true) {
            try {
                serverSocket = ServerSocket(localPort)
                while (isRunning) {
                    val client = serverSocket?.accept() ?: break
                    thread(isDaemon = true) { handleClient(client) }
                }
            } catch (_: Exception) {}
        }
    }

    fun stop() {
        isRunning = false
        try { serverSocket?.close() } catch (_: Exception) {}
        serverSocket = null
    }

    private fun handleClient(client: Socket) {
        val cfg = config ?: return
        try {
            val clientIn = client.getInputStream()
            val clientOut = client.getOutputStream()
            val firstLine = readLine(clientIn) ?: return
            val parts = firstLine.split(" ")
            if (parts.size < 3) return

            val method = parts[0]
            val target = parts[1]

            if (cfg.protocol.equals("SOCKS5", ignoreCase = true)) {
                handleSocks5Forward(client, clientIn, clientOut, method, target, cfg)
            } else {
                handleHttpForward(client, clientIn, clientOut, firstLine, cfg)
            }
        } catch (_: Exception) {
            try { client.close() } catch (_: Exception) {}
        }
    }

    private fun handleHttpForward(
        client: Socket, clientIn: InputStream, clientOut: OutputStream,
        firstLine: String, cfg: ProxyConfig
    ) {
        val upstream = Socket()
        upstream.connect(InetSocketAddress(cfg.host, cfg.port), 10000)
        val upIn = upstream.getInputStream()
        val upOut = upstream.getOutputStream()

        val authHeader = if (!cfg.user.isNullOrEmpty()) {
            val token = Base64.encodeToString("${cfg.user}:${cfg.pass}".toByteArray(), Base64.NO_WRAP)
            "Proxy-Authorization: Basic $token\r\n"
        } else ""

        upOut.write("$firstLine\r\n".toByteArray())
        if (authHeader.isNotEmpty()) upOut.write(authHeader.toByteArray())
        // Send the request line + auth to the upstream immediately, before
        // waiting on the rest of the client headers.
        upOut.flush()

        while (true) {
            val line = readLine(clientIn) ?: break
            if (line.isEmpty()) {
                upOut.write("\r\n".toByteArray())
                break
            }
            // Proxy-Authorization is ours (added above); Proxy-Connection is
            // hop-by-hop for the immediate proxy only — never forward either.
            if (line.startsWith("Proxy-Authorization:", ignoreCase = true)) continue
            if (line.startsWith("Proxy-Connection:", ignoreCase = true)) continue
            upOut.write("$line\r\n".toByteArray())
        }
        upOut.flush()
        pipeBidirectional(client, clientIn, clientOut, upstream, upIn, upOut)
    }

    private fun handleSocks5Forward(
        client: Socket, clientIn: InputStream, clientOut: OutputStream,
        method: String, target: String, cfg: ProxyConfig
    ) {
        val cleanTarget = target.removePrefix("http://").removePrefix("https://").substringBefore("/")
        val hostPort = cleanTarget.split(":")
        val destHost = hostPort[0]
        val destPort = hostPort.getOrNull(1)?.toIntOrNull() ?: if (method == "CONNECT") 443 else 80

        val upstream = Socket()
        upstream.connect(InetSocketAddress(cfg.host, cfg.port), 10000)
        val upIn = upstream.getInputStream()
        val upOut = upstream.getOutputStream()

        val hasAuth = !cfg.user.isNullOrEmpty()
        if (hasAuth) upOut.write(byteArrayOf(0x05, 0x02, 0x00, 0x02))
        else upOut.write(byteArrayOf(0x05, 0x01, 0x00))
        upOut.flush()

        val ver = upIn.read()
        val authMethod = upIn.read()
        if (ver != 5) { upstream.close(); return }

        if (authMethod == 0x02 && hasAuth) {
            val uBytes = cfg.user!!.toByteArray(StandardCharsets.UTF_8)
            val pBytes = (cfg.pass ?: "").toByteArray(StandardCharsets.UTF_8)
            upOut.write(byteArrayOf(0x01, uBytes.size.toByte()) + uBytes + byteArrayOf(pBytes.size.toByte()) + pBytes)
            upOut.flush()
            upIn.read()
            if (upIn.read() != 0x00) { upstream.close(); return }
        }

        val hostBytes = destHost.toByteArray(StandardCharsets.UTF_8)
        val req = byteArrayOf(0x05, 0x01, 0x00, 0x03, hostBytes.size.toByte()) +
                hostBytes + byteArrayOf((destPort shr 8).toByte(), (destPort and 0xFF).toByte())
        upOut.write(req)
        upOut.flush()

        val respHead = ByteArray(4)
        upIn.read(respHead)
        if (respHead[1] != 0x00.toByte()) { upstream.close(); return }
        when (respHead[3].toInt()) {
            1 -> upIn.read(ByteArray(6))
            3 -> { val len = upIn.read(); upIn.read(ByteArray(len + 2)) }
            4 -> upIn.read(ByteArray(18))
        }

        if (method == "CONNECT") {
            clientOut.write("HTTP/1.1 200 Connection Established\r\n\r\n".toByteArray())
            clientOut.flush()
        } else {
            val path = "/" + target.removePrefix("http://").substringAfter("/", "")
            upOut.write("$method $path HTTP/1.1\r\n".toByteArray())
        }
        pipeBidirectional(client, clientIn, clientOut, upstream, upIn, upOut)
    }

    private fun pipeBidirectional(
        c: Socket, cIn: InputStream, cOut: OutputStream,
        u: Socket, uIn: InputStream, uOut: OutputStream
    ) {
        thread(isDaemon = true) {
            try { cIn.copyTo(uOut) } catch (_: Exception) {} finally {
                try { c.close() } catch (_: Exception) {}
                try { u.close() } catch (_: Exception) {}
            }
        }
        try { uIn.copyTo(cOut) } catch (_: Exception) {} finally {
            try { c.close() } catch (_: Exception) {}
            try { u.close() } catch (_: Exception) {}
        }
    }

    private fun readLine(input: InputStream): String? {
        val sb = StringBuilder()
        while (true) {
            val b = input.read()
            if (b == -1) return if (sb.isEmpty()) null else sb.toString()
            if (b == '\n'.code) break
            if (b != '\r'.code) sb.append(b.toChar())
        }
        return sb.toString()
    }
}
