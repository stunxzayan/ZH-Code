package dev.zhcode.app.lane

import org.junit.Assert.assertEquals
import org.junit.Test

class LaneKeeperTest {
    @Test fun healthyLaneNeverRestarts() {
        val policy = LaneKeeperPolicy()
        policy.observe(true, 10_000L)
        val decision = policy.decide(true, engineReady = true, eligible = true, nowMs = 10_000L)
        assertEquals(LaneKeeperAction.NONE, decision.action)
        assertEquals("Lane healthy", decision.reason)
        assertEquals(0, policy.attempts)
    }

    @Test fun outageMustBeConfirmedBeforeRestart() {
        val policy = LaneKeeperPolicy(confirmMs = 10_000L)
        policy.observe(false, 1_000L)
        assertEquals(
            LaneKeeperAction.NONE,
            policy.decide(false, engineReady = true, eligible = true, nowMs = 1_000L).action,
        )
        assertEquals(
            LaneKeeperAction.NONE,
            policy.decide(false, engineReady = true, eligible = true, nowMs = 10_999L).action,
        )
        val ready = policy.decide(false, engineReady = true, eligible = true, nowMs = 11_000L)
        assertEquals(LaneKeeperAction.RESTART, ready.action)
        assertEquals("Lane unavailable; restarting the Termux lane", ready.reason)
    }

    @Test fun noRestartWhileEngineNotReadyOrRouteBusy() {
        val policy = LaneKeeperPolicy(confirmMs = 5_000L)
        policy.observe(false, 0L)
        assertEquals(
            LaneKeeperAction.NONE,
            policy.decide(false, engineReady = false, eligible = true, nowMs = 60_000L).action,
        )
        assertEquals(
            LaneKeeperAction.NONE,
            policy.decide(false, engineReady = true, eligible = false, nowMs = 60_000L).action,
        )
        assertEquals(
            LaneKeeperAction.RESTART,
            policy.decide(false, engineReady = true, eligible = true, nowMs = 60_000L).action,
        )
    }

    @Test fun restartBackoffIsBoundedAndResetsAfterStableHealth() {
        val policy = LaneKeeperPolicy(confirmMs = 5_000L, baseBackoffMs = 30_000L, maxBackoffMs = 120_000L, stableMs = 30_000L)
        policy.observe(false, 0L)
        assertEquals(LaneKeeperAction.RESTART, policy.decide(false, true, true, 5_000L).action)
        policy.recordAttempt(5_000L)
        assertEquals(1, policy.attempts)
        assertEquals(5_000L, policy.lastAttemptAtMs)
        assertEquals(35_000L, policy.nextAttemptAtMs)
        assertEquals(LaneKeeperAction.NONE, policy.decide(false, true, true, 34_999L).action)
        assertEquals(LaneKeeperAction.RESTART, policy.decide(false, true, true, 35_000L).action)

        policy.recordAttempt(35_000L)
        assertEquals(2, policy.attempts)
        assertEquals(95_000L, policy.nextAttemptAtMs)
        policy.recordAttempt(95_000L)
        assertEquals(3, policy.attempts)
        assertEquals(215_000L, policy.nextAttemptAtMs)
        policy.recordAttempt(215_000L)
        assertEquals(4, policy.attempts)
        assertEquals(335_000L, policy.nextAttemptAtMs)
        policy.recordAttempt(335_000L)
        assertEquals(5, policy.attempts)
        assertEquals(455_000L, policy.nextAttemptAtMs)

        // A short healthy blip does not reset backoff.
        policy.observe(true, 460_000L)
        policy.observe(true, 470_000L)
        assertEquals(5, policy.attempts)
        assertEquals(455_000L, policy.nextAttemptAtMs)

        // Stable health for 30 s resets attempts and backoff.
        policy.observe(true, 500_000L)
        assertEquals(0, policy.attempts)
        assertEquals(0L, policy.nextAttemptAtMs)

        // An outage after reset requires a fresh confirmation window.
        policy.observe(false, 600_000L)
        assertEquals(LaneKeeperAction.NONE, policy.decide(false, true, true, 604_999L).action)
        assertEquals(LaneKeeperAction.RESTART, policy.decide(false, true, true, 605_000L).action)
    }

    @Test fun observeResetsUnhealthyWindowWhenLaneRecovers() {
        val policy = LaneKeeperPolicy(confirmMs = 10_000L)
        policy.observe(false, 0L)
        policy.observe(true, 4_000L)
        assertEquals(LaneKeeperAction.NONE, policy.decide(true, true, true, 4_000L).action)
        policy.observe(false, 12_000L)
        assertEquals(LaneKeeperAction.NONE, policy.decide(false, true, true, 21_999L).action)
        assertEquals(LaneKeeperAction.RESTART, policy.decide(false, true, true, 22_000L).action)
    }
}
