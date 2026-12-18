package dev.zhcode.app.engine

import org.junit.Assert.assertEquals
import org.junit.Test

class EngineKeeperTest {
    @Test fun readyEngineNeverRestarts() {
        val policy = EngineKeeperPolicy()
        policy.observe(EngineHealth.READY, 0L)
        val decision = policy.decide(EngineHealth.READY, 60_000L)
        assertEquals(EngineKeeperAction.NONE, decision.action)
        assertEquals("Engine ready", decision.reason)
        assertEquals(0, policy.attempts)
    }

    @Test fun unreachableEngineNeedsConfirmationBeforeStart() {
        val policy = EngineKeeperPolicy(confirmMs = 15_000L)
        policy.observe(EngineHealth.UNAVAILABLE, 1_000L)
        assertEquals(
            EngineKeeperAction.NONE,
            policy.decide(EngineHealth.UNAVAILABLE, 1_000L).action,
        )
        assertEquals(
            EngineKeeperAction.NONE,
            policy.decide(EngineHealth.UNAVAILABLE, 15_999L).action,
        )
        val ready = policy.decide(EngineHealth.UNAVAILABLE, 16_000L)
        assertEquals(EngineKeeperAction.START_HOST, ready.action)
        assertEquals("Engine unavailable; starting the Termux host", ready.reason)
    }

    @Test fun tokenRejectionAndWrongServerNeverTriggerRestart() {
        val policy = EngineKeeperPolicy(confirmMs = 1_000L)
        policy.observe(EngineHealth.UNAVAILABLE, 0L)
        policy.observe(EngineHealth.UNAUTHORIZED, 500L)
        assertEquals(
            EngineKeeperAction.NONE,
            policy.decide(EngineHealth.UNAUTHORIZED, 60_000L).action,
        )
        policy.observe(EngineHealth.INCOMPATIBLE, 1_000L)
        assertEquals(
            EngineKeeperAction.NONE,
            policy.decide(EngineHealth.INCOMPATIBLE, 60_000L).action,
        )
        // Returning to UNAVAILABLE starts a fresh confirmation window.
        policy.observe(EngineHealth.UNAVAILABLE, 70_000L)
        assertEquals(
            EngineKeeperAction.NONE,
            policy.decide(EngineHealth.UNAVAILABLE, 70_999L).action,
        )
        assertEquals(
            EngineKeeperAction.START_HOST,
            policy.decide(EngineHealth.UNAVAILABLE, 71_000L).action,
        )
    }

    @Test fun restartBackoffIsBoundedAndResetsAfterStableReady() {
        val policy = EngineKeeperPolicy(
            confirmMs = 5_000L,
            baseBackoffMs = 30_000L,
            maxBackoffMs = 300_000L,
            stableMs = 30_000L,
        )
        policy.observe(EngineHealth.UNAVAILABLE, 0L)
        assertEquals(EngineKeeperAction.START_HOST, policy.decide(EngineHealth.UNAVAILABLE, 5_000L).action)
        policy.recordAttempt(5_000L)
        assertEquals(1, policy.attempts)
        assertEquals(5_000L, policy.lastAttemptAtMs)
        assertEquals(35_000L, policy.nextAttemptAtMs)
        assertEquals(
            EngineKeeperAction.NONE,
            policy.decide(EngineHealth.UNAVAILABLE, 34_999L).action,
        )
        assertEquals(
            EngineKeeperAction.START_HOST,
            policy.decide(EngineHealth.UNAVAILABLE, 35_000L).action,
        )

        policy.recordAttempt(35_000L)
        assertEquals(95_000L, policy.nextAttemptAtMs)
        policy.recordAttempt(95_000L)
        assertEquals(215_000L, policy.nextAttemptAtMs)
        policy.recordAttempt(215_000L)
        assertEquals(455_000L, policy.nextAttemptAtMs)
        policy.recordAttempt(455_000L)
        assertEquals(755_000L, policy.nextAttemptAtMs)
        policy.recordAttempt(755_000L)
        assertEquals(1_055_000L, policy.nextAttemptAtMs)

        // Brief READY does not reset attempts; 30 s of stable READY does.
        policy.observe(EngineHealth.READY, 1_060_000L)
        policy.observe(EngineHealth.READY, 1_070_000L)
        assertEquals(6, policy.attempts)
        assertEquals(1_055_000L, policy.nextAttemptAtMs)
        policy.observe(EngineHealth.READY, 1_090_000L)
        assertEquals(0, policy.attempts)
        assertEquals(0L, policy.nextAttemptAtMs)

        // A new outage needs a fresh confirmation window.
        policy.observe(EngineHealth.UNAVAILABLE, 1_200_000L)
        assertEquals(
            EngineKeeperAction.NONE,
            policy.decide(EngineHealth.UNAVAILABLE, 1_204_999L).action,
        )
        assertEquals(
            EngineKeeperAction.START_HOST,
            policy.decide(EngineHealth.UNAVAILABLE, 1_205_000L).action,
        )
    }

    @Test fun recoveryClearsOutageConfirmation() {
        val policy = EngineKeeperPolicy(confirmMs = 10_000L)
        policy.observe(EngineHealth.UNAVAILABLE, 0L)
        policy.observe(EngineHealth.READY, 4_000L)
        assertEquals(EngineKeeperAction.NONE, policy.decide(EngineHealth.READY, 4_000L).action)
        policy.observe(EngineHealth.UNAVAILABLE, 12_000L)
        assertEquals(
            EngineKeeperAction.NONE,
            policy.decide(EngineHealth.UNAVAILABLE, 21_999L).action,
        )
        assertEquals(
            EngineKeeperAction.START_HOST,
            policy.decide(EngineHealth.UNAVAILABLE, 22_000L).action,
        )
    }
}
