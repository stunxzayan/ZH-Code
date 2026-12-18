package dev.zhcode.app.update

import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.nio.file.Files
import java.security.MessageDigest
import java.util.Collections
import java.util.Locale

class UpdateClientTest {
    private val apkBytes = ("ZH-Code update payload ").repeat(200).toByteArray()
    private val apkSha = sha256(apkBytes)
    private val productionApkUrl =
        "https://github.com/${UpdateManifest.REPO}/releases/download/v0.3.0/zh-code-0.3.0.apk"

    private fun manifestJson(
        code: Int = 3,
        name: String = "0.3.0",
        sha: String = apkSha,
        size: Long = 2_000_000L,
    ): String = JSONObject()
        .put("schema", 1)
        .put("package", UpdateManifest.PACKAGE)
        .put("version_code", code)
        .put("version_name", name)
        .put("apk_url", productionApkUrl)
        .put("sha256", sha)
        .put("size_bytes", size)
        .put("notes", "Update notes")
        .toString()

    private fun info(
        sha: String = apkSha,
        size: Long = apkBytes.size.toLong(),
        apkUrl: String = productionApkUrl,
    ) = UpdateInfo(
        versionCode = 3L,
        versionName = "0.3.0",
        apkUrl = apkUrl,
        sha256 = sha,
        sizeBytes = size,
        notes = "",
    )

    @Test fun checksManifestFromLoopbackTestServer() = runBlocking {
        FakeServer { request ->
            when (request.path) {
                "/latest.json" -> Response(200, manifestJson().toByteArray())
                else -> Response(404, "missing".toByteArray())
            }
        }.use { server ->
            val check = UpdateClient.check(2L, server.url("/latest.json"))
            assertTrue(check.newer)
            assertEquals(3L, check.info.versionCode)
            assertEquals("0.3.0", check.info.versionName)
            assertEquals(productionApkUrl, check.info.apkUrl)
            assertEquals(apkSha, check.info.sha256)
            assertEquals(2_000_000L, check.info.sizeBytes)
            assertEquals("Update notes", check.info.notes)
            assertFalse(UpdateClient.check(3L, server.url("/latest.json")).newer)
            assertEquals(listOf("/latest.json", "/latest.json"), server.paths())
            assertEquals("zh-code-updater/1", server.requests().first().headers["user-agent"])
            server.assertNoFailure()
        }
    }

    @Test fun rejectsUntrustedManifestUrlsAndHttpErrors() {
        assertThrows(IllegalArgumentException::class.java) {
            runBlocking { UpdateClient.check(2L, "https://evil.example/latest.json") }
        }
        assertThrows(IllegalArgumentException::class.java) {
            runBlocking { UpdateClient.check(2L, "http://github.com/latest.json") }
        }
        FakeServer { request ->
            when (request.path) {
                "/missing" -> Response(404, "missing".toByteArray())
                "/bad" -> Response(200, "not-json".toByteArray())
                "/large" -> Response(200, "x".repeat(UpdateManifest.MAX_BYTES + 10).toByteArray())
                else -> Response(200, manifestJson().toByteArray())
            }
        }.use { server ->
            val notFound = assertThrows(IllegalStateException::class.java) {
                runBlocking { UpdateClient.check(2L, server.url("/missing")) }
            }
            assertTrue(notFound.message!!.contains("HTTP 404"))
            val bad = assertThrows(IllegalStateException::class.java) {
                runBlocking { UpdateClient.check(2L, server.url("/bad")) }
            }
            assertTrue(bad.message!!.contains("invalid"))
            assertThrows(Exception::class.java) {
                runBlocking { UpdateClient.check(2L, server.url("/large")) }
            }
            server.assertNoFailure()
        }
    }

    @Test fun downloadsVerifiesHashAndCleansTempFile() = runBlocking {
        FakeServer { request ->
            when (request.path) {
                "/apk" -> Response(200, apkBytes)
                "/redirect" -> Response(302, ByteArray(0), location = "/apk")
                else -> Response(404, ByteArray(0))
            }
        }.use { server ->
            val dir = Files.createTempDirectory("zh-update-download").toFile()
            try {
                val destination = File(dir, "zh-code-3.apk")
                val result = UpdateClient.download(info(), destination, server.url("/apk"))
                assertEquals(destination, result)
                assertArrayEquals(apkBytes, destination.readBytes())
                assertFalse(File(dir, "zh-code-3.apk.part").exists())

                val redirected = File(dir, "zh-code-redirect.apk")
                UpdateClient.download(info(), redirected, server.url("/redirect"))
                assertArrayEquals(apkBytes, redirected.readBytes())
                assertEquals(listOf("/apk", "/redirect", "/apk"), server.paths())
                server.assertNoFailure()
            } finally {
                dir.deleteRecursively()
            }
        }
    }

    @Test fun downloadRejectsCorruptionSizeMismatchAndForeignRedirects() = runBlocking {
        FakeServer { request ->
            when (request.path) {
                "/apk" -> Response(200, apkBytes)
                "/foreign" -> Response(302, ByteArray(0), location = "http://evil.example/apk")
                "/github" -> Response(
                    302,
                    ByteArray(0),
                    location = "https://github.com/other/repo/releases/download/v1/a.apk",
                )
                else -> Response(404, ByteArray(0))
            }
        }.use { server ->
            val dir = Files.createTempDirectory("zh-update-reject").toFile()
            try {
                val destination = File(dir, "update.apk")
                val wrongHash = info(sha = "00".repeat(32))
                val hashError = assertThrows(IllegalStateException::class.java) {
                    runBlocking { UpdateClient.download(wrongHash, destination, server.url("/apk")) }
                }
                assertTrue(hashError.message!!.contains("SHA-256"))
                assertFalse(destination.exists())
                assertFalse(File(dir, "update.apk.part").exists())

                val tooSmall = info(size = apkBytes.size - 1L)
                val overflow = assertThrows(IllegalStateException::class.java) {
                    runBlocking { UpdateClient.download(tooSmall, destination, server.url("/apk")) }
                }
                assertTrue(overflow.message!!.contains("exceeded"))
                assertFalse(destination.exists())

                val tooLarge = info(size = apkBytes.size + 1L)
                val short = assertThrows(IllegalStateException::class.java) {
                    runBlocking { UpdateClient.download(tooLarge, destination, server.url("/apk")) }
                }
                assertTrue(short.message!!.contains("size mismatch"))
                assertFalse(destination.exists())

                val foreign = assertThrows(IllegalStateException::class.java) {
                    runBlocking { UpdateClient.download(info(), destination, server.url("/foreign")) }
                }
                assertTrue(foreign.message!!.contains("untrusted"))
                val wrongRepo = assertThrows(IllegalStateException::class.java) {
                    runBlocking { UpdateClient.download(info(), destination, server.url("/github")) }
                }
                assertTrue(wrongRepo.message!!.contains("outside"))

                val untrustedSource = assertThrows(IllegalArgumentException::class.java) {
                    runBlocking {
                        UpdateClient.download(
                            info(),
                            destination,
                            "https://github.com/stunxzayan/ZH-Code/releases/download/v9/other.apk",
                        )
                    }
                }
                assertTrue(untrustedSource.message!!.contains("manifest"))
                assertFalse(destination.exists())
                assertFalse(File(dir, "update.apk.part").exists())
                server.assertNoFailure()
            } finally {
                dir.deleteRecursively()
            }
        }
    }

    @Test fun reverifyBeforeInstallRejectsChangedFile() {
        val dir = Files.createTempDirectory("zh-update-verify").toFile()
        try {
            val file = File(dir, "zh-code-3.apk")
            file.writeBytes(apkBytes)
            assertEquals(file, UpdateClient.verifyDownloaded(info(), file))

            val tampered = apkBytes.copyOf().also { it[it.size / 2] = (it[it.size / 2] + 1).toByte() }
            file.writeBytes(tampered)
            val hashError = assertThrows(IllegalStateException::class.java) {
                UpdateClient.verifyDownloaded(info(), file)
            }
            assertTrue(hashError.message!!.contains("SHA-256"))

            file.writeBytes(apkBytes.copyOf(apkBytes.size - 1))
            val sizeError = assertThrows(IllegalStateException::class.java) {
                UpdateClient.verifyDownloaded(info(), file)
            }
            assertTrue(sizeError.message!!.contains("size mismatch"))

            assertThrows(IllegalStateException::class.java) {
                UpdateClient.verifyDownloaded(info(), File(dir, "missing.apk"))
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun downloadRejectsHttpErrorAndLeavesNoPartialFile() = runBlocking {
        FakeServer { Response(500, "failed".toByteArray()) }.use { server ->
            val dir = Files.createTempDirectory("zh-update-http").toFile()
            try {
                val destination = File(dir, "update.apk")
                val error = assertThrows(IllegalStateException::class.java) {
                    runBlocking { UpdateClient.download(info(), destination, server.url("/apk")) }
                }
                assertTrue(error.message!!.contains("HTTP 500"))
                assertFalse(destination.exists())
                assertFalse(File(dir, "update.apk.part").exists())
                server.assertNoFailure()
            } finally {
                dir.deleteRecursively()
            }
        }
    }

    private fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256")
        .digest(bytes)
        .joinToString("") { String.format(Locale.ROOT, "%02x", it.toInt() and 0xff) }

    private data class Request(val path: String, val headers: Map<String, String>)

    private data class Response(
        val code: Int,
        val body: ByteArray,
        val location: String? = null,
    )

    private class FakeServer(private val responder: (Request) -> Response) : Closeable {
        private val socket = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        private val recorded = Collections.synchronizedList(mutableListOf<Request>())
        @Volatile private var closed = false
        @Volatile private var failure: Throwable? = null
        private val thread = Thread({ serve() }, "update-test-server").apply {
            isDaemon = true
            start()
        }

        fun url(path: String): String = "http://127.0.0.1:${socket.localPort}$path"
        fun requests(): List<Request> = synchronized(recorded) { recorded.toList() }
        fun paths(): List<String> = requests().map { it.path }
        fun assertNoFailure() { failure?.let { throw AssertionError("Fake server failed", it) } }

        private fun serve() {
            while (!closed) {
                val client = try {
                    socket.accept()
                } catch (_: SocketException) {
                    break
                }
                try {
                    client.use { handle(it) }
                } catch (error: Throwable) {
                    failure = error
                }
            }
        }

        private fun handle(client: Socket) {
            client.soTimeout = 5_000
            val input = client.getInputStream()
            val requestLine = readLine(input) ?: return
            val parts = requestLine.split(' ', limit = 3)
            require(parts.size >= 2) { "Malformed request line: $requestLine" }
            val headers = linkedMapOf<String, String>()
            while (true) {
                val line = readLine(input) ?: break
                if (line.isEmpty()) break
                val separator = line.indexOf(':')
                if (separator > 0) {
                    headers[line.substring(0, separator).trim().lowercase(Locale.ROOT)] =
                        line.substring(separator + 1).trim()
                }
            }
            val request = Request(parts[1], headers)
            recorded.add(request)
            val response = responder(request)
            val head = buildString {
                append("HTTP/1.1 ").append(response.code).append(' ').append(reason(response.code)).append("\r\n")
                append("Content-Type: application/octet-stream\r\n")
                append("Content-Length: ").append(response.body.size).append("\r\n")
                if (response.location != null) append("Location: ").append(response.location).append("\r\n")
                append("Connection: close\r\n\r\n")
            }.toByteArray(Charsets.UTF_8)
            val output = client.getOutputStream()
            output.write(head)
            output.write(response.body)
            output.flush()
        }

        private fun reason(code: Int): String = when (code) {
            200 -> "OK"
            302 -> "Found"
            404 -> "Not Found"
            500 -> "Internal Server Error"
            else -> "Status"
        }

        private fun readLine(input: InputStream): String? {
            val output = ByteArrayOutputStream()
            while (true) {
                val byte = input.read()
                if (byte < 0) {
                    return if (output.size() == 0) null else output.toString(Charsets.UTF_8.name())
                }
                if (byte == '\n'.code) {
                    val bytes = output.toByteArray()
                    val length = if (bytes.isNotEmpty() && bytes.last() == '\r'.code.toByte()) bytes.size - 1 else bytes.size
                    return String(bytes, 0, length, Charsets.UTF_8)
                }
                output.write(byte)
                require(output.size() <= 16_384) { "Header line too long" }
            }
        }

        override fun close() {
            closed = true
            runCatching { socket.close() }
            thread.join(2_000)
        }
    }
}
