package dev.zhcode.app.vpn

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TunnelKeeperTest {
    @Test fun disconnectedTunnelIsDownRegardlessOfOldHandshake() {
        val health = TunnelKeeper.evaluate(false, 90_000L, 10_000L, 200_000L)
        assertEquals(TunnelHandshake.DOWN, health.state)
        assertEquals("Tunnel disconnected", health.label)
    }

    @Test fun recentHandshakeIsFresh() {
        val health = TunnelKeeper.evaluate(true, 100_000L, 10_000L, 235_000L)
        assertEquals(TunnelHandshake.FRESH, health.state)
        assertEquals(135_000L, health.ageMs)
        assertEquals("Handshake 135s ago", health.label)
    }

    @Test fun oldHandshakeIsStale() {
        val health = TunnelKeeper.evaluate(true, 100_000L, 10_000L, 235_001L)
        assertEquals(TunnelHandshake.STALE, health.state)
        assertEquals("No handshake for 135s", health.label)
    }

    @Test fun missingHandshakeWaitsThenReportsNever() {
        val waiting = TunnelKeeper.evaluate(true, 0L, 10_000L, 189_999L)
        assertEquals(TunnelHandshake.HANDSHAKING, waiting.state)
        val never = TunnelKeeper.evaluate(true, 0L, 10_000L, 190_000L)
        assertEquals(TunnelHandshake.NEVER, never.state)
        assertEquals(180_000L, never.ageMs)
    }

    @Test fun unknownConnectTimeStillHandshakingAndFutureClockIsClamped() {
        val unknown = TunnelKeeper.evaluate(true, 0L, 0L, 9_999_999L)
        assertEquals(TunnelHandshake.HANDSHAKING, unknown.state)
        assertEquals(0L, unknown.ageMs)
        val future = TunnelKeeper.evaluate(true, 500_000L, 10_000L, 400_000L)
        assertEquals(TunnelHandshake.FRESH, future.state)
        assertEquals(0L, future.ageMs)
    }

    @Test fun keeperOnlyRepairsStaleOrMissingHandshakeWhenIdle() {
        val policy = TunnelKeeperPolicy()
        val stale = TunnelHealth(TunnelHandshake.STALE, 200_000L, "No handshake for 200s")
        val never = TunnelHealth(TunnelHandshake.NEVER, 200_000L, "No handshake since the tunnel connected")
        val handshaking = TunnelHealth(TunnelHandshake.HANDSHAKING, 10_000L, "Waiting for the first handshake")

        assertEquals(KeeperAction.NONE, policy.decide(stale, eligible = false, nowMs = 1_000L).action)
        assertEquals(KeeperAction.RECONNECT, policy.decide(stale, eligible = true, nowMs = 1_000L).action)
        assertEquals(KeeperAction.NONE, policy.decide(handshaking, eligible = true, nowMs = 1_000L).action)
        assertEquals(KeeperAction.RECONNECT, policy.decide(never, eligible = true, nowMs = 1_000L).action)
        assertEquals(0, policy.attempts)
    }

    @Test fun keeperBackoffIsBoundedAndResetsOnlyOnFreshHandshake() {
        val policy = TunnelKeeperPolicy()
        val stale = TunnelHealth(TunnelHandshake.STALE, 200_000L, "No handshake for 200s")
        assertEquals(KeeperAction.RECONNECT, policy.decide(stale, true, 10_000L).action)
        policy.recordAttempt(10_000L, recoveryFailed = true)
        assertEquals(1, policy.attempts)
        assertTrue(policy.recoveryPending)
        assertEquals(70_000L, policy.nextAttemptAtMs)
        assertEquals(KeeperAction.NONE, policy.decide(stale, true, 69_999L).action)
        assertEquals(KeeperAction.RECONNECT, policy.decide(stale, true, 70_000L).action)

        policy.recordAttempt(70_000L, recoveryFailed = false)
        assertFalse(policy.recoveryPending)
        assertEquals(2, policy.attempts)
        assertEquals(190_000L, policy.nextAttemptAtMs)
        policy.recordAttempt(190_000L, recoveryFailed = false)
        assertEquals(3, policy.attempts)
        assertEquals(790_000L, policy.nextAttemptAtMs)
        policy.recordAttempt(790_000L, recoveryFailed = false)
        assertEquals(3, policy.attempts)
        assertEquals(1_390_000L, policy.nextAttemptAtMs)

        val fresh = TunnelHealth(TunnelHandshake.FRESH, 5_000L, "Handshake 5s ago")
        assertEquals(KeeperAction.NONE, policy.decide(fresh, true, 800_000L).action)
        assertEquals(0, policy.attempts)
        assertEquals(0L, policy.nextAttemptAtMs)
        assertFalse(policy.recoveryPending)
    }

    @Test fun keeperRetriesFailedConnectOnlyWhileRecoveryPendingAndEligible() {
        val policy = TunnelKeeperPolicy()
        val down = TunnelHealth(TunnelHandshake.DOWN, 0L, "Tunnel disconnected")
        assertEquals(KeeperAction.NONE, policy.decide(down, true, 5_000L).action)
        assertFalse(policy.recoveryPending)

        val stale = TunnelHealth(TunnelHandshake.STALE, 200_000L, "No handshake for 200s")
        policy.recordAttempt(10_000L, recoveryFailed = true)
        assertTrue(policy.recoveryPending)
        assertEquals(KeeperAction.NONE, policy.decide(down, eligible = false, nowMs = 80_000L).action)
        assertEquals(KeeperAction.NONE, policy.decide(down, eligible = true, nowMs = 69_999L).action)
        assertEquals(KeeperAction.RECONNECT, policy.decide(down, eligible = true, nowMs = 70_000L).action)

        policy.recordAttempt(70_000L, recoveryFailed = false)
        assertFalse(policy.recoveryPending)
        assertEquals(KeeperAction.NONE, policy.decide(down, eligible = true, nowMs = 500_000L).action)
        assertEquals(KeeperAction.NONE, policy.decide(stale, eligible = true, nowMs = 100_000L).action)
        assertEquals(KeeperAction.RECONNECT, policy.decide(stale, eligible = true, nowMs = 190_000L).action)
    }
}
