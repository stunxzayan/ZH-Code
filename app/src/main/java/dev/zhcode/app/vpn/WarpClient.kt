package dev.zhcode.app.vpn

import com.wireguard.crypto.KeyPair
import dev.zhcode.app.engine.readBounded
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.Proxy
import java.net.URI
import java.net.URL
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale

/** Minimal Cloudflare WARP registration client with bounded, authenticated cleanup. */
object WarpClient {
    const val DEFAULT_BASE = "https://api.cloudflareclient.com/v0a2302"
    private const val MAX_RESPONSE = 65_536
    private const val ERROR_LIMIT = 4_096
    private const val USER_AGENT = "okhttp/3.12.1"
    private val TOS_FORMAT = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'").withZone(ZoneOffset.UTC)

    suspend fun register(base: String = DEFAULT_BASE): WarpIdentity = withContext(Dispatchers.IO) {
        val url = endpointUrl(base, "/reg")
        val pair = KeyPair()
        val body = JSONObject().apply {
            put("key", pair.getPublicKey().toBase64())
            put("install_id", "")
            put("fcm_token", "")
            put("tos", TOS_FORMAT.format(Instant.now()))
            put("model", "PC")
            put("serial_number", "zh-code-" + System.currentTimeMillis())
            put("locale", "en_US")
        }.toString().toByteArray(Charsets.UTF_8)
        val raw = request(url, "POST", body, mapOf("Content-Type" to "application/json"))
        parseRegistration(raw.toString(Charsets.UTF_8), pair.getPrivateKey().toHex())
    }

    suspend fun delete(identity: WarpIdentity, base: String = DEFAULT_BASE): Boolean =
        withContext(Dispatchers.IO) {
            require(REGISTRATION_ID.matches(identity.id)) { "Invalid WARP registration id" }
            require(BEARER_TOKEN.matches(identity.token)) { "Invalid WARP registration token" }
            val url = endpointUrl(base, "/reg/${identity.id}")
            val connection = open(
                url,
                "DELETE",
                mapOf(
                    "Authorization" to "Bearer ${identity.token}",
                    "Content-Type" to "application/json",
                ),
            )
            try {
                val code = connection.responseCode
                if (code !in 200..299 && code != 404) {
                    runCatching { connection.errorStream?.use { it.readBounded(ERROR_LIMIT) } }
                }
                code in 200..299 || code == 404
            } finally {
                connection.disconnect()
            }
        }

    internal fun parseRegistration(raw: String, privateKeyHex: String): WarpIdentity {
        require(raw.length <= MAX_RESPONSE) { "WARP registration response is too large" }
        val privateHex = privateKeyHex.trim().lowercase(Locale.ROOT)
        require(HEX_KEY.matches(privateHex)) { "Generated WARP private key is invalid" }
        val root = JSONObject(raw)
        val rawId = rawString(root, "id")
        val rawToken = rawString(root, "token")
        require(rawId.none { it == '\n' || it == '\r' || it == '\u0000' }) {
            "WARP registration returned an invalid id"
        }
        require(rawToken.none { it == '\n' || it == '\r' || it == '\u0000' }) {
            "WARP registration did not return a usable token"
        }
        val id = rawId.trim()
        require(REGISTRATION_ID.matches(id)) { "WARP registration returned an invalid id" }
        val token = rawToken.trim()
        require(BEARER_TOKEN.matches(token)) { "WARP registration did not return a usable token" }
        val config = root.optJSONObject("config")
            ?: throw IllegalArgumentException("WARP registration has no config")
        val addresses = config.optJSONObject("interface")?.optJSONObject("addresses")
            ?: throw IllegalArgumentException("WARP registration has no interface addresses")
        val ipv6 = normalizeIpv6(rawString(addresses, "v6"))
        val rawV4Address = rawString(addresses, "v4")
        val ipv4 = rawV4Address.takeIf { it.isNotBlank() }?.let(::normalizeIpv4)
        val peers = config.optJSONArray("peers")
            ?: throw IllegalArgumentException("WARP registration has no peers")
        require(peers.length() in 1..16) { "WARP registration returned an invalid peer list" }
        val peer = peers.optJSONObject(0)
            ?: throw IllegalArgumentException("WARP registration has no peer")
        val peerKey = rawString(peer, "public_key_hex").takeIf { it.isNotBlank() }
            ?: rawString(peer, "public_key").takeIf { it.isNotBlank() }
            ?: throw IllegalArgumentException("WARP registration has no peer public key")
        val endpoint = peer.optJSONObject("endpoint")
            ?: throw IllegalArgumentException("WARP registration has no peer endpoint")
        val parsed = parseEndpoint(endpoint)
        return WarpIdentity(
            id = id,
            token = token,
            privateKeyHex = privateHex,
            peerPublicKeyHex = normalizePeerKey(peerKey),
            endpoint = parsed.first,
            ipv6 = ipv6,
            ipv4 = ipv4,
            createdAtMs = System.currentTimeMillis(),
            ports = parsed.second,
        )
    }

    private fun parseEndpoint(endpoint: JSONObject): Pair<String, List<Int>> {
        val ports = mutableListOf<Int>()
        val array = endpoint.optJSONArray("ports")
        if (array != null) {
            for (index in 0 until minOf(array.length(), 16)) {
                val port = array.optInt(index, -1)
                if (port in 1..65535 && port !in ports) ports.add(port)
            }
        }
        val preferredPort = if (2408 in ports) 2408 else ports.firstOrNull() ?: 2408

        val rawV4 = rawString(endpoint, "v4").trim()
        if (rawV4.isNotEmpty()) {
            val separator = rawV4.indexOf(':')
            val host = if (separator >= 0) rawV4.substring(0, separator) else rawV4
            if (separator >= 0) {
                val suffix = rawV4.substring(separator + 1)
                val port = suffix.takeIf { it.isNotEmpty() && it.all { char -> char.isDigit() } }?.toIntOrNull()
                require(port != null && port in 0..65535) {
                    "WARP registration returned an invalid v4 endpoint"
                }
            }
            return "${normalizeIpv4(host)}:$preferredPort" to ports
        }

        val rawHost = rawString(endpoint, "host").trim()
        if (rawHost.isNotEmpty()) {
            val separator = rawHost.lastIndexOf(':')
            val hostName: String
            val portText: String?
            if (separator > 0) {
                hostName = rawHost.substring(0, separator)
                portText = rawHost.substring(separator + 1)
            } else {
                hostName = rawHost
                portText = null
            }
            val chosenPort = when {
                portText == null || portText == "0" -> preferredPort
                else -> portText.toIntOrNull()?.takeIf { it in 1..65535 }
                    ?: throw IllegalArgumentException("WARP registration returned an invalid host endpoint port")
            }
            return normalizeEndpoint("$hostName:$chosenPort") to ports
        }
        throw IllegalArgumentException("WARP registration has no usable peer endpoint")
    }

    private fun rawString(value: JSONObject, name: String): String =
        if (!value.has(name) || value.isNull(name)) "" else value.optString(name)

    private fun request(url: URL, method: String, body: ByteArray?, headers: Map<String, String>): ByteArray {
        val connection = open(url, method, headers)
        try {
            if (body != null) {
                connection.doOutput = true
                connection.setFixedLengthStreamingMode(body.size)
                connection.outputStream.use { it.write(body) }
            }
            val code = connection.responseCode
            if (code !in 200..299) {
                val detail = runCatching {
                    connection.errorStream?.use { it.readBounded(ERROR_LIMIT).toString(Charsets.UTF_8) }
                }.getOrNull()?.trim()?.take(160).orEmpty()
                throw IllegalStateException("WARP registration failed (HTTP $code)" + if (detail.isEmpty()) "" else ": $detail")
            }
            return connection.inputStream.use { it.readBounded(MAX_RESPONSE) }
        } finally {
            connection.disconnect()
        }
    }

    private fun endpointUrl(base: String, path: String): URL {
        val clean = base.trim().trimEnd('/')
        require(clean.isNotEmpty() && clean.length <= 200) { "Invalid WARP endpoint URL" }
        val url = URI(clean + path).toURL()
        val pinnedProduction = clean == DEFAULT_BASE &&
            url.protocol == "https" && url.host == "api.cloudflareclient.com" && url.path == "/v0a2302$path"
        val loopbackTest = url.protocol == "http" && url.host == "127.0.0.1" && url.port in 1..65535
        require(pinnedProduction || loopbackTest) {
            "WARP registration requires the pinned HTTPS endpoint or a loopback test server"
        }
        require(url.userInfo == null && url.query == null && url.ref == null) { "Unexpected WARP endpoint URL" }
        return url
    }

    private fun open(url: URL, method: String, headers: Map<String, String>): HttpURLConnection {
        val connection = url.openConnection(Proxy.NO_PROXY) as HttpURLConnection
        connection.requestMethod = method
        connection.instanceFollowRedirects = false
        connection.connectTimeout = 10_000
        connection.readTimeout = 20_000
        connection.useCaches = false
        connection.setRequestProperty("Accept", "application/json")
        connection.setRequestProperty("User-Agent", USER_AGENT)
        headers.forEach { (key, value) -> connection.setRequestProperty(key, value) }
        return connection
    }
}
