package dev.zhcode.app.guard

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class GuardStateStoreTest {
    private class MemoryStore(var raw: String? = null) : PolicyPersistence {
        override fun load(): String? = raw
        override fun save(raw: String?) {
            this.raw = raw
        }
    }

    @Test fun roundTripsEveryPolicyField() {
        val persistence = MemoryStore()
        val store = GuardStateStore(persistence)
        assertEquals(GuardState(), store.load())
        assertNull(persistence.raw)

        val state = GuardState(
            freeHopsSpent = 2,
            freeRebuildsSpent = 1,
            failedHops = 3,
            lastHopMs = 1_000L,
            lastOkHopMs = 2_000L,
            pauseUntilMs = 3_000L,
            accountWideUntilMs = 4_000L,
            rungsTaken = 2,
            windowResetAtMs = 5_000L,
        )
        store.save(state)
        assertNotNull(persistence.raw)
        assertEquals(state, store.load())
    }

    @Test fun malformedDocumentFallsBackToDefault() {
        val persistence = MemoryStore("not json")
        assertEquals(GuardState(), GuardStateStore(persistence).load())
        persistence.raw = "[1,2,3]"
        assertEquals(GuardState(), GuardStateStore(persistence).load())
        persistence.raw = ""
        assertEquals(GuardState(), GuardStateStore(persistence).load())
    }

    @Test fun loadedCountersAreClampedAndNegativeTimesBecomeZero() {
        val persistence = MemoryStore(
            """
            {"free_hops_spent":-4,"free_rebuilds_spent":999,"failed_hops":7,
             "last_hop_ms":-10,"last_ok_hop_ms":20,"pause_until_ms":-30,
             "account_wide_until_ms":40,"rungs_taken":500,"window_reset_at_ms":-50}
            """.trimIndent(),
        )
        val state = GuardStateStore(persistence).load()
        assertEquals(0, state.freeHopsSpent)
        assertEquals(100, state.freeRebuildsSpent)
        assertEquals(7, state.failedHops)
        assertEquals(0L, state.lastHopMs)
        assertEquals(20L, state.lastOkHopMs)
        assertEquals(0L, state.pauseUntilMs)
        assertEquals(40L, state.accountWideUntilMs)
        assertEquals(100, state.rungsTaken)
        assertEquals(0L, state.windowResetAtMs)
    }

    @Test fun saveClampsNegativeValues() {
        val persistence = MemoryStore()
        val store = GuardStateStore(persistence)
        store.save(
            GuardState(
                freeHopsSpent = -1,
                freeRebuildsSpent = -2,
                failedHops = -3,
                lastHopMs = -4,
                lastOkHopMs = -5,
                pauseUntilMs = -6,
                accountWideUntilMs = -7,
                rungsTaken = -8,
                windowResetAtMs = -9,
            ),
        )
        assertEquals(GuardState(), store.load())
    }
}
