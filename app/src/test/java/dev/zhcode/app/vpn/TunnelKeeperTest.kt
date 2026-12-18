package dev.zhcode.app.vpn

import org.junit.Assert.assertEquals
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
}
