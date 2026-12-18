package dev.zhcode.app.guard

import dev.zhcode.app.lane.LaneStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RouteProofGateTest {
    private val proofAtSeconds = 1_800_000_000L
    private val proofAtMs = proofAtSeconds * 1_000L
    private val expected = "2001:db8::1"

    private fun lane(
        ok: Boolean = true,
        mode: String = "warp",
        paused: Boolean = false,
        active: Long = 1L,
        tunnelVerified: Boolean = true,
        proofAt: Long = proofAtSeconds,
        proofSource: String? = expected,
    ) = LaneStatus(
        ok = ok,
        mode = mode,
        strict = false,
        uptimeSeconds = 1L,
        connections = 0L,
        paused = paused,
        active = active,
        errors = 0L,
        hostStage = "",
        downloadedBytes = 0L,
        downloadTotal = 0L,
        tunnelVerified = tunnelVerified,
        proofAt = proofAt,
        proofSource = proofSource,
    )

    @Test fun idleRequiresHealthyUnpausedLaneWithNoOtherConnections() {
        assertTrue(RouteProofGate.isIdle(lane()))
        assertTrue(RouteProofGate.isIdle(lane(active = 0L)))
        assertFalse(RouteProofGate.isIdle(null))
        assertFalse(RouteProofGate.isIdle(lane(ok = false)))
        assertFalse(RouteProofGate.isIdle(lane(paused = true)))
        assertFalse(RouteProofGate.isIdle(lane(active = 2L)))
    }

    @Test fun verifiedSourceRequiresFreshWarpProofBoundToExpectedAddress() {
        assertEquals(expected, RouteProofGate.verifiedSource(lane(), "2001:0DB8::0001", proofAtMs))
        // Proof age is inclusive up to 120 s, and exactly-now is not future.
        assertEquals(expected, RouteProofGate.verifiedSource(lane(), expected, proofAtMs + 120_000L))
        assertNull(RouteProofGate.verifiedSource(lane(), expected, proofAtMs + 120_001L))
        assertNull(RouteProofGate.verifiedSource(lane(), expected, proofAtMs - 1L))

        assertNull(RouteProofGate.verifiedSource(lane(mode = "direct"), expected, proofAtMs))
        assertNull(RouteProofGate.verifiedSource(lane(tunnelVerified = false), expected, proofAtMs))
        assertNull(RouteProofGate.verifiedSource(lane(ok = false), expected, proofAtMs))
        assertNull(RouteProofGate.verifiedSource(lane(proofAt = 0L), expected, proofAtMs))
        assertNull(RouteProofGate.verifiedSource(lane(proofSource = null), expected, proofAtMs))
        assertNull(RouteProofGate.verifiedSource(lane(proofSource = "not-ip"), expected, proofAtMs))
        assertNull(RouteProofGate.verifiedSource(lane(proofSource = "2001:db8::2"), expected, proofAtMs))
        assertNull(RouteProofGate.verifiedSource(lane(), "not-ip", proofAtMs))
        assertNull(RouteProofGate.verifiedSource(lane(), null, proofAtMs))
        assertNull(RouteProofGate.verifiedSource(null, expected, proofAtMs))
    }

    @Test fun resumableSourceAlsoRequiresIdleUnpausedLane() {
        assertEquals(expected, RouteProofGate.resumableSource(lane(), expected, proofAtMs))
        assertNull(RouteProofGate.resumableSource(lane(paused = true), expected, proofAtMs))
        assertNull(RouteProofGate.resumableSource(lane(active = 2L), expected, proofAtMs))
        assertNull(RouteProofGate.resumableSource(lane(ok = false), expected, proofAtMs))
        assertNull(RouteProofGate.resumableSource(null, expected, proofAtMs))
    }
}
