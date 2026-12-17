package dev.zhcode.app.vpn

import com.wireguard.crypto.Key
import com.wireguard.crypto.KeyPair
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.util.Base64
import java.util.Collections
import java.util.Locale

class WarpClientTest {
    @Test fun registerSendsBoundedRequestAndBuildsIdentity() = runBlocking {
        val peer = KeyPair()
        val peerHex = peer.publicKey.toHex()
        val endpoint = JSONObject()
            .put("v4", "162.159.192.9:0")
            .put("host", "engage.cloudflareclient.com:2408")
            .put("ports", JSONArray().put(2408).put(500).put(1701).put(4500))
        val response = registrationJson(
            id = "reg_12345678-abcd",
            token = "token_ABC123456789",
            v6 = "2606:4700:110:8d49:d705:5073:7bde:838b",
            v4 = "172.16.0.2",
            keyField = "public_key",
            peerKey = peer.publicKey.toBase64(),
            endpoint = endpoint,
        )
        FakeHttpServer { FakeResponse(200, response) }.use { server ->
            val identity = WarpClient.register(server.baseUrl)
            assertEquals("reg_12345678-abcd", identity.id)
            assertEquals("token_ABC123456789", identity.token)
            assertEquals("2606:4700:110:8d49:d705:5073:7bde:838b", identity.ipv6)
            assertEquals("172.16.0.2", identity.ipv4)
            assertEquals(peerHex, identity.peerPublicKeyHex)
            assertEquals("162.159.192.9:2408", identity.endpoint)
            assertEquals(listOf(2408, 500, 1701, 4500), identity.ports)
            assertTrue(identity.createdAtMs > 0L)
            assertTrue(identity.privateKeyHex.matches(Regex("[0-9a-f]{64}")))

            val request = server.requests().single()
            assertEquals("POST", request.method)
            assertEquals("/reg", request.path)
            assertEquals("application/json", request.headers["content-type"])
            assertEquals("application/json", request.headers["accept"])
            assertEquals("okhttp/3.12.1", request.headers["user-agent"])
            val sent = JSONObject(request.body.toString(Charsets.UTF_8))
            assertEquals("PC", sent.getString("model"))
            assertEquals("en_US", sent.getString("locale"))
            assertTrue(sent.getString("serial_number").startsWith("zh-code-"))
            assertTrue(sent.getString("tos").matches(
                Regex("\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}\\.\\d{3}Z"),
            ))
            assertEquals("", sent.getString("install_id"))
            assertEquals("", sent.getString("fcm_token"))
            val sentPublic = sent.getString("key")
            assertEquals(32, Base64.getDecoder().decode(sentPublic).size)
            // The stored private key must derive exactly the public key sent to Cloudflare.
            assertEquals(sentPublic, KeyPair(Key.fromHex(identity.privateKeyHex)).publicKey.toBase64())
            server.assertNoFailure()
        }
    }

    @Test fun deleteUsesBearerTokenAndTreatsGoneAsSuccess() = runBlocking {
        val identity = sampleIdentity()
        FakeHttpServer { FakeResponse(204, "") }.use { server ->
            assertTrue(WarpClient.delete(identity, server.baseUrl))
            val request = server.requests().single()
            assertEquals("DELETE", request.method)
            assertEquals("/reg/${identity.id}", request.path)
            assertEquals("Bearer ${identity.token}", request.headers["authorization"])
            assertEquals("application/json", request.headers["content-type"])
            assertEquals("application/json", request.headers["accept"])
            assertEquals("okhttp/3.12.1", request.headers["user-agent"])
            server.assertNoFailure()
        }
        FakeHttpServer { FakeResponse(404, """{"success":false,"errors":[{"code":1}]}""") }.use { server ->
            assertTrue(WarpClient.delete(identity, server.baseUrl))
            server.assertNoFailure()
        }
        FakeHttpServer { FakeResponse(401, """{"success":false,"errors":[{"code":1012}]}""") }.use { server ->
            assertFalse(WarpClient.delete(identity, server.baseUrl))
            server.assertNoFailure()
        }
    }

    @Test fun registrationHttpErrorIsBoundedAndReported() = runBlocking {
        FakeHttpServer { FakeResponse(429, """{"success":false,"errors":[{"message":"rate limited"}]}""") }.use { server ->
            val error = assertThrows(IllegalStateException::class.java) {
                runBlocking { WarpClient.register(server.baseUrl) }
            }
            assertTrue(error.message!!.contains("HTTP 429"))
            assertTrue(error.message!!.contains("rate limited"))
            server.assertNoFailure()
        }
    }

    @Test fun peerEndpointFallsBackFromZeroPortAndValidatesHost() {
        val peerKey = KeyPair().publicKey
        val privateHex = "ab".repeat(32)
        val hostEndpoint = JSONObject()
            .put("host", "engage.cloudflareclient.com:0")
            .put("ports", JSONArray().put(2408).put(500))
        val parsedHost = WarpClient.parseRegistration(
            registrationJson(
                id = "reg_12345678-host",
                token = "token_host_123456",
                v6 = "2606:4700:110::1",
                v4 = null,
                keyField = "public_key",
                peerKey = peerKey.toBase64(),
                endpoint = hostEndpoint,
            ),
            privateHex,
        )
        assertEquals("engage.cloudflareclient.com:2408", parsedHost.endpoint)
        assertEquals(listOf(2408, 500), parsedHost.ports)
        assertNull(parsedHost.ipv4)

        val customHost = JSONObject()
            .put("host", "Edge.Example.com:500")
            .put("ports", JSONArray().put(500))
        val parsedCustom = WarpClient.parseRegistration(
            registrationJson(
                id = "reg_12345678-custom",
                token = "token_custom_123456",
                v6 = "2606:4700:110::2",
                v4 = "172.16.0.3",
                keyField = "public_key_hex",
                peerKey = peerKey.toHex(),
                endpoint = customHost,
            ),
            privateHex,
        )
        assertEquals("edge.example.com:500", parsedCustom.endpoint)
        assertEquals(peerKey.toHex(), parsedCustom.peerPublicKeyHex)

        // Advertised ports without 2408 select the first valid advertised port.
        val alternate = JSONObject()
            .put("v4", "162.159.192.10:0")
            .put("ports", JSONArray().put(500).put(1701))
        val parsedAlternate = WarpClient.parseRegistration(
            registrationJson(
                id = "reg_12345678-port",
                token = "token_port_123456",
                v6 = "2606:4700:110::3",
                v4 = "172.16.0.4",
                keyField = "public_key",
                peerKey = peerKey.toBase64(),
                endpoint = alternate,
            ),
            privateHex,
        )
        assertEquals("162.159.192.10:500", parsedAlternate.endpoint)
    }

    @Test fun parseRejectsInjectedOrIncompleteRegistration() {
        val peerKey = KeyPair().publicKey.toBase64()
        val goodEndpoint = JSONObject().put("v4", "162.159.192.9:0").put("ports", JSONArray().put(2408))
        val privateHex = "cd".repeat(32)

        fun parse(
            id: String = "reg_12345678-abcd",
            token: String = "token_ABC123456789",
            v6: String = "2606:4700:110::1",
            v4: String? = "172.16.0.2",
            keyField: String = "public_key",
            key: String = peerKey,
            endpoint: JSONObject = goodEndpoint,
            raw: String? = null,
        ): WarpIdentity = WarpClient.parseRegistration(
            raw ?: registrationJson(id, token, v6, v4, keyField, key, endpoint),
            privateHex,
        )

        assertThrows(Exception::class.java) { parse(raw = "not json") }
        assertThrows(IllegalArgumentException::class.java) { parse(id = "short") }
        assertThrows(IllegalArgumentException::class.java) { parse(id = "../escape/abcd") }
        assertThrows(IllegalArgumentException::class.java) { parse(token = "short") }
        assertThrows(IllegalArgumentException::class.java) { parse(token = "bad token with spaces") }
        assertThrows(IllegalArgumentException::class.java) { parse(v6 = "2606:4700:110::1\n[Peer]") }
        assertThrows(IllegalArgumentException::class.java) { parse(v6 = "172.16.0.2") }
        assertThrows(IllegalArgumentException::class.java) { parse(v4 = "172.16.0.2\n[Peer]") }
        assertThrows(IllegalArgumentException::class.java) { parse(v4 = "999.999.999.999") }
        assertThrows(IllegalArgumentException::class.java) { parse(keyField = "public_key", key = "not-a-key") }
        assertThrows(IllegalArgumentException::class.java) {
            parse(keyField = "public_key", key = Base64.getEncoder().encodeToString(ByteArray(31)))
        }
        assertThrows(IllegalArgumentException::class.java) {
            parse(raw = registrationJson(
                "reg_12345678-abcd", "token_ABC123456789", "2606:4700:110::1", "172.16.0.2",
                "public_key", peerKey, JSONObject().put("v4", "162.159.192.9:0\nEvil").put("ports", JSONArray().put(2408)),
            ))
        }
        assertThrows(IllegalArgumentException::class.java) {
            parse(raw = registrationJson(
                "reg_12345678-abcd", "token_ABC123456789", "2606:4700:110::1", "172.16.0.2",
                "public_key", peerKey, JSONObject().put("host", "engage.cloudflareclient.com:99999"),
            ))
        }
        assertThrows(IllegalArgumentException::class.java) {
            parse(raw = registrationJson(
                "reg_12345678-abcd", "token_ABC123456789", "2606:4700:110::1", "172.16.0.2",
                "public_key", peerKey, JSONObject().put("ports", JSONArray().put(2408)),
            ))
        }
        assertThrows(IllegalArgumentException::class.java) {
            parse(
                raw = JSONObject().put("id", "reg_12345678-abcd").put("token", "token_ABC123456789").toString(),
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            parse(raw = " ".repeat(70_000))
        }
    }

    @Test fun clientRefusesNonPinnedEndpointsAndInvalidIdentity() {
        for (base in listOf(
            "http://api.cloudflareclient.com/v0a2302",
            "https://evil.example/v0a2302",
            "https://api.cloudflareclient.com/v0a2302/extra",
            "https://api.cloudflareclient.com/v0a2302?x=1",
            "file:///tmp/warp",
            "",
        )) {
            assertThrows(IllegalArgumentException::class.java) {
                runBlocking { WarpClient.register(base) }
            }
        }
        assertThrows(IllegalArgumentException::class.java) {
            runBlocking {
                WarpClient.delete(sampleIdentity().copy(id = "../escape"), "http://127.0.0.1:1")
            }
        }
        assertThrows(IllegalArgumentException::class.java) {
            runBlocking {
                WarpClient.delete(sampleIdentity().copy(token = "bad token"), "http://127.0.0.1:1")
            }
        }
    }

    private fun sampleIdentity() = WarpIdentity(
        id = "reg_12345678-abcd",
        token = "token_ABC123456789",
        privateKeyHex = "11".repeat(32),
        peerPublicKeyHex = "22".repeat(32),
        endpoint = "162.159.192.9:2408",
        ipv6 = "2606:4700:110::1",
        ipv4 = "172.16.0.2",
        createdAtMs = 1_000L,
        ports = listOf(2408, 500),
    )

    private fun registrationJson(
        id: String,
        token: String,
        v6: String,
        v4: String?,
        keyField: String,
        peerKey: String,
        endpoint: JSONObject,
    ): String {
        val addresses = JSONObject().put("v6", v6)
        if (v4 != null) addresses.put("v4", v4)
        val peer = JSONObject().put(keyField, peerKey).put("endpoint", endpoint)
        val config = JSONObject()
            .put("interface", JSONObject().put("addresses", addresses))
            .put("peers", JSONArray().put(peer))
        return JSONObject().put("id", id).put("token", token).put("config", config).toString()
    }

    private data class RecordedRequest(
        val method: String,
        val path: String,
        val headers: Map<String, String>,
        val body: ByteArray,
    )

    private data class FakeResponse(
        val code: Int,
        val body: String = "",
        val contentType: String = "application/json",
    )

    private class FakeHttpServer(
        private val responder: (RecordedRequest) -> FakeResponse,
    ) : Closeable {
        private val socket = ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))
        private val recorded = Collections.synchronizedList(mutableListOf<RecordedRequest>())
        @Volatile private var closed = false
        @Volatile private var failure: Throwable? = null
        val baseUrl: String = "http://127.0.0.1:${socket.localPort}"
        private val thread = Thread({ serve() }, "warp-test-server").apply {
            isDaemon = true
            start()
        }

        fun requests(): List<RecordedRequest> = synchronized(recorded) { recorded.toList() }

        fun assertNoFailure() {
            failure?.let { throw AssertionError("Fake server failed", it) }
        }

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
            val length = headers["content-length"]?.toIntOrNull() ?: 0
            require(length in 0..1_048_576) { "Unreasonable request body size: $length" }
            val body = ByteArray(length)
            var read = 0
            while (read < length) {
                val count = input.read(body, read, length - read)
                if (count < 0) break
                read += count
            }
            val request = RecordedRequest(parts[0], parts[1], headers, body.copyOf(read))
            recorded.add(request)
            val response = responder(request)
            val payload = response.body.toByteArray(Charsets.UTF_8)
            val head = buildString {
                append("HTTP/1.1 ").append(response.code).append(' ').append(reason(response.code)).append("\r\n")
                append("Content-Type: ").append(response.contentType).append("\r\n")
                append("Content-Length: ").append(payload.size).append("\r\n")
                append("Connection: close\r\n\r\n")
            }.toByteArray(Charsets.UTF_8)
            val output = client.getOutputStream()
            output.write(head)
            output.write(payload)
            output.flush()
        }

        private fun reason(code: Int): String = when (code) {
            200 -> "OK"
            204 -> "No Content"
            401 -> "Unauthorized"
            404 -> "Not Found"
            429 -> "Too Many Requests"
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
