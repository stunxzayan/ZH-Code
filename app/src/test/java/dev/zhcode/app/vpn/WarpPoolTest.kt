package dev.zhcode.app.vpn

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WarpPoolTest {
    @Test fun addressBookNormalizesPrefixAndBlocksSameSubnet() {
        val now = 1_000_000L
        val burns = WarpAddressBook.record(emptyList(), "2606:4700:0110:0002::0001", now)
        assertEquals("2606:4700:110:2", WarpAddressBook.prefix64("2606:4700:110:2::99"))
        assertEquals("2606:4700:110:2::1", burns.single().ipv6)
        assertEquals("2606:4700:110:2", burns.single().prefix64)
        assertEquals(now, burns.single().atMs)

        assertTrue(WarpAddressBook.isBlocked(burns, "2606:4700:110:2::99", now))
        assertTrue(WarpAddressBook.isBlocked(burns, "2606:4700:110:2::1", now))
        assertFalse(WarpAddressBook.isBlocked(burns, "2606:4700:110:3::99", now))
        assertTrue(WarpAddressBook.isBlocked(burns, "not-an-address", now))
        assertTrue(WarpAddressBook.isBlocked(burns, "2606:4700:110:2::1", now + WarpAddressBook.BURN_MS - 1))
        assertFalse(WarpAddressBook.isBlocked(burns, "2606:4700:110:2::1", now + WarpAddressBook.BURN_MS))
    }

    @Test fun addressBookBoundsAndPrunesBurns() {
        var burns = emptyList<WarpBurn>()
        for (index in 0 until WarpAddressBook.MAX_BURNS + 5) {
            burns = WarpAddressBook.record(
                burns,
                "2606:4700:110:${(index + 1).toString(16)}::1",
                index.toLong(),
            )
        }
        assertEquals(WarpAddressBook.MAX_BURNS, burns.size)
        assertFalse(burns.any { it.prefix64 == "2606:4700:110:1" })
        assertTrue(burns.any { it.prefix64 == "2606:4700:110:c9" })

        val later = 10_000L + WarpAddressBook.BURN_MS
        val fresh = WarpAddressBook.record(burns, "2606:4700:110:ff::1", later)
        assertEquals(1, fresh.size)
        assertEquals("2606:4700:110:ff", fresh.single().prefix64)
    }

    @Test fun addressBookRefreshesDuplicateEntryInsteadOfGrowing() {
        val first = WarpAddressBook.record(emptyList(), "2606:4700:110:5::1", 100L)
        val same = WarpAddressBook.record(first, "2606:4700:110:5::1", 200L)
        assertEquals(1, same.size)
        assertEquals(200L, same.single().atMs)
        val sibling = WarpAddressBook.record(same, "2606:4700:110:5::2", 300L)
        assertEquals(2, sibling.size)
    }

    @Test fun storeCodecRoundTripsIdentityPoolAndBurnBook() {
        val current = identity("reg_cur_0000", 0)
        val retired = identity("reg_old_0009", 9)
        val spare = identity("reg_spare_0001", 1)
        val burns = WarpAddressBook.record(
            WarpAddressBook.record(emptyList(), current.ipv6, 5_000L),
            retired.ipv6,
            6_000L,
        )
        val original = WarpStoreData(
            current = current,
            pendingDelete = listOf(retired),
            spares = listOf(spare),
            burns = burns,
        )
        val decoded = WarpStoreCodec.decode(WarpStoreCodec.encode(original))
        assertEquals(original, decoded)
    }

    @Test fun storeCodecRejectsMalformedEntriesAndBoundsCollections() {
        assertEquals(WarpStoreData(), WarpStoreCodec.decode("not json"))
        assertEquals(WarpStoreData(), WarpStoreCodec.decode("{}"))

        val spares = (1..WarpStore.MAX_SPARES + 3).joinToString(",") { index ->
            identity("reg_spare_000${index % 10}", index % 10).toJson().toString()
        }
        val burns = listOf(
            """{"ipv6":"2606:4700:110:1::1","prefix64":"2606:4700:110:1","at_ms":5}""",
            """{"ipv6":"2606:4700:110:2::1","prefix64":"2606:4700:110:9","at_ms":5}""",
            """{"ipv6":"2606:4700:110:3::1","prefix64":"2606:4700:110:3","at_ms":-1}""",
            """{"ipv6":"2606:4700:110:4::1","prefix64":"2606:4700:110:4","at_ms":"5"}""",
        ).joinToString(",")
        val decoded = WarpStoreCodec.decode(
            """{"current":null,"pending_delete":[{"id":"bad"}],"spares":[$spares],"burns":[$burns]}""",
        )
        assertTrue(decoded.spares.size <= WarpStore.MAX_SPARES)
        assertTrue(decoded.spares.isNotEmpty())
        assertEquals(1, decoded.burns.size)
        assertEquals("2606:4700:110:1", decoded.burns.single().prefix64)
    }

    private fun identity(id: String, n: Int) = WarpIdentity(
        id = id,
        token = "token_ABC123456789",
        privateKeyHex = "11".repeat(32),
        peerPublicKeyHex = "22".repeat(32),
        endpoint = "engage.cloudflareclient.com:2408",
        ipv6 = "2606:4700:110:$n::1",
        ipv4 = "172.16.0.$n",
        createdAtMs = n.toLong(),
        ports = listOf(2408),
    )
}
