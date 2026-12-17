package dev.zhcode.app.vpn

import com.wireguard.crypto.Key
import org.json.JSONArray
import org.json.JSONObject
import java.net.Inet6Address
import java.net.InetAddress
import java.util.Base64
import java.util.Locale

internal val HEX_KEY = Regex("[0-9a-fA-F]{64}")
internal val REGISTRATION_ID = Regex("[A-Za-z0-9_-]{8,128}")
internal val BEARER_TOKEN = Regex("[A-Za-z0-9._~+/=-]{8,512}")
private val IPV6_LITERAL = Regex("[0-9a-f:]{2,45}")
private val IPV4_LITERAL = Regex("\\d{1,3}(\\.\\d{1,3}){3}")
private val DNS_LABEL = Regex("[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?")

private fun rejectControl(raw: String, what: String) {
    require(raw.none { it == '\n' || it == '\r' || it == '\u0000' }) { "Invalid WARP $what" }
}

internal fun normalizeIpv6(raw: String): String {
    rejectControl(raw, "IPv6 address")
    val value = raw.trim().lowercase(Locale.ROOT)
    require(value.length in 2..45 && IPV6_LITERAL.matches(value) && value.contains(":")) {
        "Invalid WARP IPv6 address"
    }
    val parsed = runCatching { InetAddress.getByName(value) }.getOrNull()
    require(parsed is Inet6Address) { "Invalid WARP IPv6 address" }
    return value
}

internal fun normalizeIpv4(raw: String): String {
    rejectControl(raw, "IPv4 address")
    val value = raw.trim()
    require(IPV4_LITERAL.matches(value)) { "Invalid WARP IPv4 address" }
    val parts = value.split('.')
    require(parts.all { part ->
        val number = part.toIntOrNull() ?: return@all false
        number in 0..255 && (part == "0" || !part.startsWith("0"))
    }) { "Invalid WARP IPv4 address" }
    return parts.joinToString(".") { it.toInt().toString() }
}

internal fun normalizeEndpoint(raw: String): String {
    rejectControl(raw, "endpoint")
    val value = raw.trim()
    val separator = value.lastIndexOf(':')
    require(separator in 1 until value.length - 1) { "Invalid WARP endpoint" }
    val host = value.substring(0, separator)
    val port = value.substring(separator + 1).toIntOrNull()?.takeIf { it in 1..65535 }
        ?: throw IllegalArgumentException("Invalid WARP endpoint port")
    runCatching { normalizeIpv4(host) }.getOrNull()?.let { return "$it:$port" }
    // An all-numeric dotted value that failed IPv4 validation must not be
    // reinterpreted as a hostname (e.g. 999.999.999.999).
    require(!host.all { it.isDigit() || it == '.' }) { "Invalid WARP endpoint host" }
    val labels = host.split('.')
    require(host.length <= 253 && labels.all { it.length <= 63 && DNS_LABEL.matches(it) }) {
        "Invalid WARP endpoint host"
    }
    return "${host.lowercase(Locale.ROOT)}:$port"
}

internal fun normalizePeerKey(raw: String): String {
    rejectControl(raw, "peer key")
    val value = raw.trim()
    if (value.matches(HEX_KEY)) return value.lowercase(Locale.ROOT)
    val decoded = try {
        Base64.getDecoder().decode(value)
    } catch (error: IllegalArgumentException) {
        throw IllegalArgumentException("WARP peer key is not valid base64 or hex", error)
    }
    require(decoded.size == 32) { "WARP peer key must be 32 bytes" }
    return decoded.joinToString("") { String.format(Locale.ROOT, "%02x", it.toInt() and 0xff) }
}

/** One Cloudflare WARP registration. The token authenticates retirement of the identity. */
data class WarpIdentity(
    val id: String,
    val token: String,
    val privateKeyHex: String,
    val peerPublicKeyHex: String,
    val endpoint: String,
    val ipv6: String,
    val ipv4: String? = null,
    val createdAtMs: Long = 0L,
    val ports: List<Int> = emptyList(),
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("token", token)
        put("private_key_hex", privateKeyHex)
        put("peer_public_key_hex", peerPublicKeyHex)
        put("endpoint", endpoint)
        put("ipv6", ipv6)
        if (ipv4 != null) put("ipv4", ipv4)
        put("created_at_ms", createdAtMs)
        val array = JSONArray()
        ports.forEach { array.put(it) }
        put("ports", array)
    }

    companion object {
        internal fun fromJson(value: JSONObject): WarpIdentity {
            val id = value.optString("id").trim()
            val token = value.optString("token").trim()
            val privateKey = value.optString("private_key_hex").trim()
            val peerKey = value.optString("peer_public_key_hex").trim()
            require(REGISTRATION_ID.matches(id)) { "Saved WARP identity has an invalid id" }
            require(BEARER_TOKEN.matches(token)) { "Saved WARP identity has an invalid token" }
            require(HEX_KEY.matches(privateKey)) { "Saved WARP identity has an invalid key" }
            require(HEX_KEY.matches(peerKey)) { "Saved WARP identity has an invalid peer key" }
            val rawIpv4 = if (value.isNull("ipv4")) "" else value.optString("ipv4")
            val ipv4Value = rawIpv4.takeIf { it.isNotBlank() }?.let(::normalizeIpv4)
            val rawPorts = value.optJSONArray("ports")
            val ports = if (rawPorts == null) emptyList() else (0 until minOf(rawPorts.length(), 16))
                .mapNotNull { index ->
                    rawPorts.optInt(index, -1).let { port -> if (port in 1..65535) port else null }
                }
                .distinct()
            return WarpIdentity(
                id = id,
                token = token,
                privateKeyHex = privateKey.lowercase(Locale.ROOT),
                peerPublicKeyHex = peerKey.lowercase(Locale.ROOT),
                endpoint = normalizeEndpoint(value.optString("endpoint")),
                ipv6 = normalizeIpv6(value.optString("ipv6")),
                ipv4 = ipv4Value,
                createdAtMs = value.optLong("created_at_ms", 0L),
                ports = ports,
            )
        }
    }
}

/** Builds a wg-quick config with only WARP's IPv6/IPv4 interface and peer. */
object WarpConfig {
    fun build(identity: WarpIdentity): String {
        require(HEX_KEY.matches(identity.privateKeyHex)) { "WARP private key is invalid" }
        require(HEX_KEY.matches(identity.peerPublicKeyHex)) { "WARP peer key is invalid" }
        val ipv6 = normalizeIpv6(identity.ipv6)
        val ipv4 = identity.ipv4?.takeIf { it.isNotBlank() }?.let(::normalizeIpv4)
        val endpoint = normalizeEndpoint(identity.endpoint)
        val privateKey = Key.fromHex(identity.privateKeyHex).toBase64()
        val peerKey = Key.fromHex(identity.peerPublicKeyHex).toBase64()
        val addresses = listOfNotNull("$ipv6/128", ipv4?.let { "$it/32" }).joinToString(", ")
        val dns = if (ipv4 != null) "2606:4700:4700::1111, 1.1.1.1" else "2606:4700:4700::1111"
        return listOf(
            "[Interface]",
            "PrivateKey = $privateKey",
            "Address = $addresses",
            "DNS = $dns",
            "MTU = 1280",
            "",
            "[Peer]",
            "PublicKey = $peerKey",
            "Endpoint = $endpoint",
            "AllowedIPs = ::/0, 0.0.0.0/0",
            "PersistentKeepalive = 25",
            "",
        ).joinToString("\n")
    }
}
