package dev.zhcode.app.vpn

import com.wireguard.crypto.Key
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class WarpConfigTest {
    private fun identity(
        ipv4: String? = "172.16.0.2",
        endpoint: String = "162.159.192.9:2408",
        privateKeyHex: String = "11".repeat(32),
        peerPublicKeyHex: String = "22".repeat(32),
        ipv6: String = "2606:4700:110:8d49:d705:5073:7bde:838b",
    ) = WarpIdentity(
        id = "reg_12345678-abcd",
        token = "token_ABC123456789",
        privateKeyHex = privateKeyHex,
        peerPublicKeyHex = peerPublicKeyHex,
        endpoint = endpoint,
        ipv6 = ipv6,
        ipv4 = ipv4,
        createdAtMs = 1_234L,
        ports = listOf(2408, 500),
    )

    @Test fun buildsParseableWgQuickConfigWithWarpDefaults() {
        val value = identity()
        val text = WarpConfig.build(value)
        assertTrue(text.startsWith("[Interface]\n"))
        assertTrue(text.contains("PrivateKey = ${Key.fromHex(value.privateKeyHex).toBase64()}\n"))
        assertTrue(text.contains("Address = ${value.ipv6}/128, ${value.ipv4}/32\n"))
        assertTrue(text.contains("DNS = 2606:4700:4700::1111, 1.1.1.1\n"))
        assertTrue(text.contains("MTU = 1280\n"))
        assertTrue(text.contains("[Peer]\n"))
        assertTrue(text.contains("PublicKey = ${Key.fromHex(value.peerPublicKeyHex).toBase64()}\n"))
        assertTrue(text.contains("Endpoint = ${value.endpoint}\n"))
        assertTrue(text.contains("AllowedIPs = ::/0, 0.0.0.0/0\n"))
        assertTrue(text.contains("PersistentKeepalive = 25\n"))

        val derived = com.wireguard.crypto.KeyPair(Key.fromHex(value.privateKeyHex))
        assertTrue(text.contains("PrivateKey = ${derived.privateKey.toBase64()}\n"))
        assertEquals(value.peerPublicKeyHex, Key.fromBase64(Key.fromHex(value.peerPublicKeyHex).toBase64()).toHex())
    }

    @Test fun omitsIpv4ResourcesWhenRegistrationHasNoIpv4() {
        val value = identity(ipv4 = null)
        val text = WarpConfig.build(value)
        assertTrue(text.contains("Address = ${value.ipv6}/128\n"))
        assertFalse(text.contains("/32"))
        assertFalse(text.contains("1.1.1.1"))
        assertTrue(text.contains("DNS = 2606:4700:4700::1111\n"))
    }

    @Test fun rejectsConfigInjectionAndMalformedAddresses() {
        for (bad in listOf(
            identity(endpoint = "engage.cloudflareclient.com:2408\n[Peer]\nAllowedIPs = 0.0.0.0/0"),
            identity(endpoint = "999.999.999.999:2408"),
            identity(endpoint = "evil..example:2408"),
            identity(endpoint = "-bad.example:2408"),
            identity(endpoint = "engage.cloudflareclient.com:0"),
            identity(endpoint = "engage.cloudflareclient.com:70000"),
            identity(ipv6 = "2606:4700:110::1\n[Peer]"),
            identity(ipv6 = "not-an-ipv6"),
            identity(ipv4 = "172.16.0.2\n"),
            identity(endpoint = "engage.cloudflareclient.com:2408\n"),
            identity(ipv6 = "2606:4700:110::1\n"),
            identity(privateKeyHex = "11".repeat(32) + "\n"),
            identity(ipv4 = "999.999.999.999"),
            identity(privateKeyHex = "zz".repeat(32)),
            identity(peerPublicKeyHex = "00".repeat(31)),
        )) {
            assertThrows(IllegalArgumentException::class.java) { WarpConfig.build(bad) }
        }
    }

    @Test fun identityRoundTripsThroughJsonAndRejectsTampering() {
        val value = identity()
        assertEquals(value, WarpIdentity.fromJson(value.toJson()))
        assertNull(identity(ipv4 = null).let { WarpIdentity.fromJson(it.toJson()).ipv4 })

        val base = value.toJson()
        for (mutated in listOf(
            JSONObject(base.toString()).put("id", "../escape"),
            JSONObject(base.toString()).put("token", "bad token"),
            JSONObject(base.toString()).put("private_key_hex", "short"),
            JSONObject(base.toString()).put("peer_public_key_hex", "zz".repeat(32)),
            JSONObject(base.toString()).put("endpoint", "evil.test:2408\n[Peer]"),
            JSONObject(base.toString()).put("ipv6", "not ipv6"),
            JSONObject(base.toString()).put("ipv4", "172.16.0.2\n[Peer]"),
        )) {
            assertThrows(IllegalArgumentException::class.java) { WarpIdentity.fromJson(mutated) }
        }
    }

    @Test fun endpointNormalizationHandlesIpv4AndHostnames() {
        assertEquals("162.159.192.9:2408", normalizeEndpoint(" 162.159.192.9:2408 "))
        assertEquals("engage.cloudflareclient.com:2408", normalizeEndpoint("Engage.CloudflareClient.com:2408"))
        assertThrows(IllegalArgumentException::class.java) { normalizeEndpoint("0162.159.192.9:2408") }
        assertThrows(IllegalArgumentException::class.java) { normalizeEndpoint("162.159.192.9") }
        assertThrows(IllegalArgumentException::class.java) { normalizeEndpoint("host:0") }
    }
}
