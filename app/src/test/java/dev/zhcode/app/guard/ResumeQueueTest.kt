package dev.zhcode.app.guard

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ResumeQueueTest {
    private class MemoryPersistence(var raw: String? = null) : ResumePersistence {
        override fun load(): String? = raw
        override fun save(raw: String?) {
            this.raw = raw
        }
    }

    @Test fun resumableRequiresNewerProofAndDifferentCanonicalAddress() {
        val persistence = MemoryPersistence()
        val queue = ResumeQueue(persistence)
        assertTrue(queue.hold("ses_1", "fix the bug", "free", 10_000L, address = "2001:db8::1"))
        assertTrue(queue.resumable(20_000L).isEmpty())

        // Proof at or before the hold time is not newer than the wall.
        assertTrue(queue.markProven(9_999L, "2001:db8::2"))
        assertTrue(queue.resumable(20_000L).isEmpty())
        assertTrue(queue.markProven(10_000L, "2001:db8::2"))
        assertTrue(queue.resumable(20_000L).isEmpty())

        // Re-verifying the address that hit the wall is not a hop.
        assertTrue(queue.markProven(10_001L, "2001:0DB8::0001"))
        assertTrue(queue.resumable(20_000L).isEmpty())
        assertEquals("2001:db8::1", queue.snapshot(20_000L).lastProvenAddress)

        // A newer proof for a different address releases exactly that prompt.
        assertTrue(queue.markProven(10_002L, "2001:db8::2"))
        val ready = queue.resumable(20_000L)
        assertEquals(1, ready.size)
        assertEquals("ses_1", ready[0].sessionId)
        assertEquals("fix the bug", ready[0].prompt)
        assertEquals("2001:db8::1", ready[0].address)

        queue.markResumed(listOf("ses_1"), 20_001L)
        assertTrue(queue.resumable(20_001L).isEmpty())

        // Older proofs never overwrite a newer proof.
        assertFalse(queue.markProven(10_001L, "2001:db8::3"))
        assertEquals("2001:db8::2", queue.snapshot(20_001L).lastProvenAddress)
    }

    @Test fun heldEntriesWithoutValidAddressAreNeverResumable() {
        val persistence = MemoryPersistence(
            """
            {"last_proven_at_ms":20000,"last_proven_address":"2001:db8::2",
             "held":[{"session_id":"ses_1","prompt":"hello","wall_type":"free","held_at_ms":10000},
                     {"session_id":"ses_2","prompt":"hello","wall_type":"free","held_at_ms":10000,
                      "address":"not-an-ipv6"}]}
            """.trimIndent(),
        )
        val queue = ResumeQueue(persistence)
        assertTrue(queue.resumable(30_000L).isEmpty())
        assertEquals(1, queue.count(30_000L))
        // Legacy entries without an address are kept but never resumable;
        // malformed entries with an invalid address are discarded.
        val held = queue.snapshot(30_000L).held
        assertEquals(1, held.size)
        assertNull(held.single().address)
    }

    @Test fun heldEntriesWithMalformedFieldTypesAreDiscarded() {
        val persistence = MemoryPersistence(
            """
            {"last_proven_at_ms":20000,"last_proven_address":"2001:db8::2","held":[
              {"session_id":42,"prompt":"p","wall_type":"free","held_at_ms":10000,"address":"2001:db8::1"},
              {"session_id":"ses_1","prompt":42,"wall_type":"free","held_at_ms":10000,"address":"2001:db8::1"},
              {"session_id":"ses_2","prompt":"p","wall_type":42,"held_at_ms":10000,"address":"2001:db8::1"},
              {"session_id":"ses_3","prompt":"p","wall_type":"free","held_at_ms":"10000","address":"2001:db8::1"},
              {"session_id":"ses_4","prompt":"p","wall_type":"free","held_at_ms":10000.5,"address":"2001:db8::1"},
              {"session_id":"ses_5","prompt":"p","wall_type":"free","held_at_ms":10000,"address":42},
              {"session_id":"ses_6","prompt":"p","wall_type":"free","held_at_ms":10000,"address":" "},
              {"session_id":"ses_7","prompt":"p","wall_type":"free","held_at_ms":10000,"address":"2001:db8::1","assistant_message_id":42},
              {"session_id":"ses_ok","prompt":"kept","wall_type":"free","held_at_ms":10000,"address":"2001:db8::1"}
            ]}
            """.trimIndent(),
        )
        val queue = ResumeQueue(persistence)
        val held = queue.snapshot(30000L).held
        assertEquals(listOf("ses_ok"), held.map { it.sessionId })
        assertEquals("2001:db8::1", held.single().address)
        assertTrue(queue.resumable(30000L).single().sessionId == "ses_ok")
    }

    @Test fun malformedPersistenceAndProofAddressFailClosed() {
        val persistence = MemoryPersistence("not json")
        val queue = ResumeQueue(persistence)
        assertTrue(queue.hold("ses_1", "hello", "free", 10_000L, address = "2001:db8::1"))
        assertTrue(queue.markProven(20_000L, "2001:db8::2"))

        persistence.raw = """{"last_proven_at_ms":30000,"last_proven_address":"bad"}"""
        assertTrue(queue.resumable(40_000L).isEmpty())
        assertFalse(queue.markProven(40_000L, "bad"))
        assertTrue(queue.snapshot(40_000L).held.isEmpty())
    }

    @Test fun boundsEntriesAndDropsExpiredHeldPrompts() {
        val persistence = MemoryPersistence()
        val queue = ResumeQueue(persistence, maxEntries = 2, maxAgeMs = 60_000L)
        assertTrue(queue.hold("ses_1", "one", "free", 1_000L, address = "2001:db8::1"))
        assertTrue(queue.hold("ses_2", "two", "free", 2_000L, address = "2001:db8::1"))
        assertTrue(queue.hold("ses_3", "three", "free", 3_000L, address = "2001:db8::1"))
        assertEquals(listOf("ses_2", "ses_3"), queue.snapshot(4_000L).held.map { it.sessionId })

        // At 62_000 the cutoff is 2_000, so the ses_2 entry is expired.
        assertEquals(listOf("ses_3"), queue.snapshot(62_999L).held.map { it.sessionId })
        assertTrue(queue.snapshot(63_001L).held.isEmpty())
        assertTrue(queue.markProven(70_000L, "2001:db8::2"))
        assertTrue(queue.resumable(70_000L).isEmpty())

        // Same-session hold replaces the prior entry.
        assertTrue(queue.hold("ses_4", "a", "free", 80_000L, address = "2001:db8::3"))
        assertTrue(queue.hold("ses_4", "b", "free", 81_000L, address = "2001:db8::3"))
        assertEquals(listOf("ses_4"), queue.snapshot(82_000L).held.map { it.sessionId })
        assertEquals("b", queue.snapshot(82_000L).held.single().prompt)
    }

    @Test fun invalidInputsAreRejected() {
        val persistence = MemoryPersistence()
        val queue = ResumeQueue(persistence)
        assertThrows(IllegalArgumentException::class.java) {
            queue.hold("bad", "prompt", "free", 10_000L, address = "2001:db8::1")
        }
        assertThrows(IllegalArgumentException::class.java) {
            queue.hold("ses_1", " ", "free", 10_000L, address = "2001:db8::1")
        }
        assertThrows(IllegalArgumentException::class.java) {
            queue.hold("ses_1", "prompt", "FREE", 10_000L, address = "2001:db8::1")
        }
        assertThrows(IllegalArgumentException::class.java) {
            queue.hold("ses_1", "prompt", "free", 0L, address = "2001:db8::1")
        }
        assertThrows(IllegalArgumentException::class.java) {
            queue.hold("ses_1", "prompt", "free", 10_000L, address = "not-ip")
        }
        assertThrows(IllegalArgumentException::class.java) { queue.markProven(0L, "2001:db8::1") }
        assertThrows(IllegalArgumentException::class.java) { ResumeQueue(persistence, maxEntries = 0) }
        assertThrows(IllegalArgumentException::class.java) { ResumeQueue(persistence, maxEntries = 65) }
        assertThrows(IllegalArgumentException::class.java) { ResumeQueue(persistence, maxAgeMs = 1_000L) }

        queue.markResumed(emptyList(), 10_000L)
        assertNull(persistence.raw)
        assertNull(queue.snapshot(10_000L).lastProvenAddress)
    }
}
