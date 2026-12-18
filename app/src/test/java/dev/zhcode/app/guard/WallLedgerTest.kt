package dev.zhcode.app.guard

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class WallLedgerTest {
    private class MemoryPersistence(var raw: String? = null) : LedgerPersistence {
        override fun load(): String? = raw
        override fun save(raw: String?) {
            this.raw = raw
        }
    }

    private fun event(
        sessionId: String? = "ses_1",
        eventId: String? = null,
        kind: WallKind = WallKind.FREE,
        eventType: String = "session.step.failed",
        message: String = "free",
    ) = GuardWallEvent(
        wall = Wall(kind, message),
        eventType = eventType,
        eventId = eventId,
        sessionId = sessionId,
    )

    @Test fun dedupesOneWallBySessionAndKindWithinRewallWindow() {
        val ledger = WallLedger(MemoryPersistence())
        val now = 1_000_000L
        assertTrue(ledger.claim(event(eventType = "session.retry.scheduled"), now))
        assertFalse(ledger.claim(event(eventType = "session.step.failed"), now + 1_000L))
        assertFalse(ledger.claim(event(eventType = "session.execution.failed", eventId = "evt_9"), now + 10_000L))

        // A different wall kind in the same session is a distinct wall.
        assertTrue(ledger.claim(event(kind = WallKind.BUDGET, message = "budget"), now + 10_000L))
        // A different session is distinct.
        assertTrue(ledger.claim(event(sessionId = "ses_2"), now + 10_000L))

        // Exactly REWALL_MS after the first free wall counts again.
        assertTrue(ledger.claim(event(), now + REWALL_MS))
        assertFalse(ledger.claim(event(), now + REWALL_MS + 1L))
    }

    @Test fun usesEventIdAndBoundedMessageFallbackWithoutSession() {
        val ledger = WallLedger(MemoryPersistence())
        val now = 2_000_000L
        assertTrue(ledger.claim(event(sessionId = null, eventId = "evt_1"), now))
        assertFalse(ledger.claim(event(sessionId = null, eventId = "evt_1"), now + 1L))
        assertTrue(ledger.claim(event(sessionId = null, eventId = "evt_2"), now + 1L))

        val withoutIds = event(sessionId = null, eventId = null, message = "free ".repeat(100))
        assertTrue(ledger.claim(withoutIds, now + 2L))
        assertFalse(ledger.claim(withoutIds, now + 3L))
        assertEquals(3, ledger.size(now + 3L))
    }

    @Test fun malformedPersistenceIsIgnoredAndOldClaimsExpire() {
        val persistence = MemoryPersistence(
            """
            {"claims":[
              {"key":"","at":100},
              {"key":"ses_x","at":-1},
              {"key":"valid","at":"not-a-number"},
              {"key":"old","at":1},
              {"key":"bad","at":1},
              "garbage",
              42
            ]}
            """.trimIndent(),
        )
        val ledger = WallLedger(persistence, maxEntries = 8, dedupeWindowMs = 5_000L, maxAgeMs = 10_000L)
        assertEquals(0, ledger.size(20_000L))

        persistence.raw = "not json"
        assertEquals(0, ledger.size(20_000L))
        assertTrue(ledger.claim(event(sessionId = "ses_3"), 20_000L))
        assertEquals(1, ledger.size(20_000L))
        assertEquals(1, ledger.size(29_999L))
        assertEquals(0, ledger.size(30_001L))

        ledger.clear()
        assertEquals(0, ledger.size(20_000L))
        assertNull(persistence.raw)
    }

    @Test fun invalidLimitsAndTimesAreRejected() {
        val persistence = MemoryPersistence()
        assertThrows(IllegalArgumentException::class.java) { WallLedger(persistence, maxEntries = 0) }
        assertThrows(IllegalArgumentException::class.java) { WallLedger(persistence, maxEntries = 257) }
        assertThrows(IllegalArgumentException::class.java) { WallLedger(persistence, dedupeWindowMs = 999L) }
        assertThrows(IllegalArgumentException::class.java) {
            WallLedger(persistence, dedupeWindowMs = 10_000L, maxAgeMs = 5_000L)
        }
        val ledger = WallLedger(persistence)
        assertThrows(IllegalArgumentException::class.java) { ledger.claim(event(), 0L) }
    }
}
