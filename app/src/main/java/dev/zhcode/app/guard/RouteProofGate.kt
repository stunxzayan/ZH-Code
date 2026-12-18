package dev.zhcode.app.guard

import dev.zhcode.app.lane.LaneStatus

/**
 * Pure admission gate for proof-driven resume. A route proof is only usable
 * when the lane is healthy, in WARP mode, and carries a fresh verified proof
 * whose bound tunnel source matches the imported tunnel's IPv6 address.
 */
object RouteProofGate {
    const val MAX_PROOF_AGE_MS = 120_000L
    private const val MAX_EPOCH_SECONDS = 9_999_999_999L

    /** The status request itself is counted by the lane, so 0 means idle. */
    fun isIdle(lane: LaneStatus?): Boolean =
        lane != null && lane.ok && !lane.paused && lane.busyConnections == 0L

    fun verifiedSource(lane: LaneStatus?, expectedIpv6: String?, nowMs: Long): String? {
        if (lane == null || !lane.ok || lane.mode != "warp" || !lane.tunnelVerified) return null
        if (lane.proofAt !in 1..MAX_EPOCH_SECONDS) return null
        val proofAtMs = lane.proofAt * 1_000L
        if (proofAtMs > nowMs || nowMs - proofAtMs > MAX_PROOF_AGE_MS) return null
        val expected = Ipv6Text.normalize(expectedIpv6) ?: return null
        val source = Ipv6Text.normalize(lane.proofSource) ?: return null
        return expected.takeIf { it == source }
    }

    /** Additionally requires the lane to be idle, unpaused and healthy. */
    fun resumableSource(lane: LaneStatus?, expectedIpv6: String?, nowMs: Long): String? {
        if (!isIdle(lane)) return null
        return verifiedSource(lane, expectedIpv6, nowMs)
    }
}
