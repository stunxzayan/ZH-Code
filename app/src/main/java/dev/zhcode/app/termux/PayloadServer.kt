package dev.zhcode.app.termux

import android.content.Context
import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketTimeoutException
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicBoolean

/** A short-lived, unguessable, loopback-only handoff. Never serves arbitrary paths. */
class PayloadServer(context: Context) : AutoCloseable {
    private val bytes = context.assets.open("host/zh-host.tar.gz").use { it.readBytes() }
    val sha256: String = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it.toInt() and 255) }
    private val nonce = ByteArray(32).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it.toInt() and 255) }
    private val path = "/$nonce/host.tar.gz"
    private val socket = ServerSocket(0, 4, InetAddress.getByName("127.0.0.1")).apply { soTimeout = 1000 }
    private val running = AtomicBoolean(true)
    val url = "http://127.0.0.1:${socket.localPort}$path"

    init {
        Thread({
            val deadline = System.nanoTime() + 180_000_000_000L
            try {
                while (running.get() && System.nanoTime() < deadline) {
                    try {
                        socket.accept().use { client ->
                            client.soTimeout = 2000
                            val input = client.getInputStream()
                            val request = StringBuilder()
                            while (request.length < 8192 && !request.endsWith("\r\n\r\n")) {
                                val value = input.read()
                                if (value < 0) break
                                request.append(value.toChar())
                            }
                            val accepted = request.endsWith("\r\n\r\n") && request.toString().substringBefore("\r\n") == "GET $path HTTP/1.1"
                            val body = if (accepted) bytes else ByteArray(0)
                            client.getOutputStream().apply {
                                write("HTTP/1.1 ${if (accepted) "200 OK" else "404 Not Found"}\r\nContent-Type: application/gzip\r\nContent-Length: ${body.size}\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n".toByteArray())
                                write(body)
                                flush()
                            }
                        }
                    } catch (_: SocketTimeoutException) { /* Expiration is checked on every iteration. */ }
                    catch (_: Exception) { if (!running.get()) break }
                }
            } finally { close() }
        }, "zh-payload").apply { isDaemon = true; start() }
    }

    fun command(token: String): String {
        require(token.matches(Regex("[a-f0-9]{64}")))
        return """
            set -eu
            umask 077
            ZH_SETUP=${'$'}(mktemp -d "${'$'}HOME/.zh-setup.XXXXXX")
            trap 'rm -rf "${'$'}ZH_SETUP"' EXIT
            curl --fail --noproxy '*' --max-time 60 '$url' -o "${'$'}ZH_SETUP/host.tar.gz"
            printf '%s  %s\n' '$sha256' "${'$'}ZH_SETUP/host.tar.gz" | sha256sum -c -
            tar -xzf "${'$'}ZH_SETUP/host.tar.gz" -C "${'$'}ZH_SETUP"
            sh "${'$'}ZH_SETUP/host/install.sh"
            OPENCODE_SERVER_PASSWORD='$token' sh "${'$'}HOME/.zh/serve.sh"
        """.trimIndent()
    }

    override fun close() { running.set(false); runCatching { socket.close() } }
}
