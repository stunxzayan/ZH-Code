package dev.zhcode.app.guard

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GuardRuntimeTest {
    private class MemoryStore(var raw: String? = null) :
        ResumePersistence, LedgerPersistence, PolicyPersistence {
        override fun load(): String? = raw
        override fun save(raw: String?) {
            this.raw = raw
        }
    }

    private fun wallEvent(
        sessionId: String? = "ses_1",
        eventId: String? = null,
        kind: WallKind = WallKind.FREE,
        eventType: String = "session.step.failed",
        message: String = "wall",
    ) = GuardWallEvent(
        wall = Wall(kind, message),
        eventType = eventType,
        eventId = eventId,
        sessionId = sessionId,
    )

    private fun runtime(
        ledgerStore: MemoryStore = MemoryStore(),
        resumeStore: MemoryStore = MemoryStore(),
        stateStore: MemoryStore = MemoryStore(),
        policy: GuardPolicy = GuardPolicy(),
    ) = GuardRuntime(
        WallLedger(ledgerStore),
        ResumeQueue(resumeStore),
        GuardStateStore(stateStore),
        policy,
    )

    @Test fun wallIsClaimedOncePerKindAndPolicyStateIsPersisted() {
        val stateStore = MemoryStore()
        val runtime = runtime(stateStore = stateStore)
        val now = 1_000_000L
        val free = wallEvent(eventId = "evt_1")
        val first = runtime.onWall(free, now)!!
        assertEquals(GuardAction.HOP, first.decision.action)
        assertEquals(1, runtime.state().freeHopsSpent)
        assertNotNull(stateStore.raw)

        // Retry/step/execution variants of the same session+kind are deduped.
        val duplicate = runtime.onWall(
            free.copy(eventType = "session.execution.failed", eventId = "evt_2"),
            now + 1_000L,
        )
        assertEquals(null, duplicate)
        assertEquals(1, runtime.state().freeHopsSpent)

        // A different kind in the same session is a real new wall.
        val budget = runtime.onWall(
            wallEvent(kind = WallKind.BUDGET, eventType = "session.error", message = "budget"),
            now + 10_000L,
        )!!
        assertEquals(GuardAction.PAUSE, budget.decision.action)
        assertEquals(runtime.state(), GuardStateStore(stateStore).load())
    }

    @Test fun holdRequiresFreeEventValidSessionAndCanonicalAddress() {
        val runtime = runtime()
        val free = wallEvent()
        assertFalse(runtime.hold(wallEvent(kind = WallKind.BUDGET), "prompt", "2001:db8::1", 10_000L))
        assertFalse(runtime.hold(free.copy(sessionId = null), "prompt", "2001:db8::1", 10_000L))
        assertFalse(runtime.hold(free.copy(sessionId = "bad"), "prompt", "2001:db8::1", 10_000L))
        assertFalse(runtime.hold(free, " ", "2001:db8::1", 10_000L))
        assertFalse(runtime.hold(free, "prompt", null, 10_000L))
        assertFalse(runtime.hold(free, "prompt", "not-an-ipv6", 10_000L))
        assertFalse(runtime.hold(free, "prompt", "2001:db8::1", 0L))
        assertFalse(runtime.hold(free, "x".repeat(ResumeQueue.MAX_PROMPT_CHARS + 1), "2001:db8::1", 10_000L))

        assertTrue(runtime.hold(free, "fix it", "2001:0DB8::0001", 10_000L))
        val held = runtime.snapshot(20_000L).held.single()
        assertEquals("2001:db8::1", held.address)
        assertEquals("fix it", held.prompt)
        assertTrue(runtime.resumable(20_000L).isEmpty())

        assertFalse(runtime.markProven(20_000L, "bad"))
        assertTrue(runtime.markProven(20_000L, "2001:db8::2"))
        assertEquals("ses_1", runtime.resumable(20_000L).single().sessionId)
        runtime.markResumed(listOf("ses_1"), 20_001L)
        assertTrue(runtime.resumable(20_001L).isEmpty())
    }

    @Test fun tickResetsExpiredWindowAndPersistsState() {
        val stateStore = MemoryStore()
        val initial = GuardState(
            freeHopsSpent = 2,
            freeRebuildsSpent = 1,
            failedHops = 3,
            lastHopMs = 4_000L,
            rungsTaken = 2,
            windowResetAtMs = 5_000L,
            pauseUntilMs = 6_000L,
            accountWideUntilMs = 6_000L,
        )
        val runtime = runtime(stateStore = stateStore, policy = GuardPolicy(initial))
        assertFalse(runtime.tick(4_999L))
        assertEquals(2, runtime.state().freeHopsSpent)
        assertTrue(runtime.tick(5_000L))
        val state = runtime.state()
        assertEquals(0, state.freeHopsSpent)
        assertEquals(0, state.freeRebuildsSpent)
        assertEquals(0, state.rungsTaken)
        assertEquals(0L, state.windowResetAtMs)
        assertEquals(0L, state.pauseUntilMs)
        assertEquals(0L, state.accountWideUntilMs)
        assertEquals(3, state.failedHops)
        assertFalse(runtime.tick(5_000L))
        assertEquals(state, GuardStateStore(stateStore).load())
    }

    @Test fun hopSuccessClearsFailuresAndFailingHopsPauseAtBound() {
        val stateStore = MemoryStore()
        val runtime = runtime(stateStore = stateStore, policy = GuardPolicy(GuardState(failedHops = 4, lastHopMs = 20_000L)))
        runtime.markHopOk(30_000L)
        assertEquals(0, runtime.state().failedHops)
        assertEquals(30_000L, runtime.state().lastOkHopMs)
        assertEquals(runtime.state(), GuardStateStore(stateStore).load())

        runtime.markHopFailed()
        assertEquals(1, runtime.state().failedHops)
        assertEquals(0L, runtime.state().pauseUntilMs)
        runtime.markHopFailed()
        runtime.markHopFailed()
        runtime.markHopFailed()
        assertEquals(4, runtime.state().failedHops)
        assertEquals(0L, runtime.state().pauseUntilMs)
        runtime.markHopFailed()
        assertEquals(5, runtime.state().failedHops)
        assertEquals(20_000L + BACKOFF_MS, runtime.state().pauseUntilMs)
        assertEquals(runtime.state(), GuardStateStore(stateStore).load())
    }

    @Test fun wallAfterStoredWindowDeadlineStartsFreshWindow() {
        val stateStore = MemoryStore()
        val initial = GuardState(freeHopsSpent = 2, windowResetAtMs = 5_000L, pauseUntilMs = 6_000L)
        val runtime = runtime(stateStore = stateStore, policy = GuardPolicy(initial))
        val outcome = runtime.onWall(wallEvent(), 6_000L)!!
        assertEquals(GuardAction.HOP, outcome.decision.action)
        val state = runtime.state()
        assertEquals(1, state.freeHopsSpent)
        assertTrue(state.windowResetAtMs > 6_000L)
        assertEquals(0L, state.pauseUntilMs)
    }
}
