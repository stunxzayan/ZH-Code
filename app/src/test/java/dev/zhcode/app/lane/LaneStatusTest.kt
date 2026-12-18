package dev.zhcode.app.lane

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LaneStatusTest {
    private fun lane(
        name: String = "zh_lane",
        mode: String = "warp",
        ok: Boolean = true,
        paused: Boolean = false,
        active: Long = 1L,
        verified: Boolean = true,
        proofAt: Any? = 1_700_000_000L,
        proofSource: Any? = "2001:0DB8::0001",
    ): String {
        val json = JSONObject()
            .put("ok", ok)
            .put("name", name)
            .put("mode", mode)
            .put("strict", false)
            .put("uptime_s", 10L)
            .put("connections", 0L)
            .put("paused", paused)
            .put("active", active)
            .put("errors", 0L)
            .put("host_stage", "ready")
            .put("downloaded_bytes", 0L)
            .put("download_total", 0L)
            .put("tunnel_verified", verified)
        if (proofAt != null) json.put("proof_at", proofAt)
        if (proofSource != null) json.put("proof_source", proofSource)
        return json.toString()
    }

    @Test fun parsesAndCanonicalizesVerifiedWarpProof() {
        val status = LaneStatus.parse(lane())!!
        assertTrue(status.ok)
        assertFalse(status.paused)
        assertTrue(status.tunnelVerified)
        assertEquals(1_700_000_000L, status.proofAt)
        assertEquals("2001:db8::1", status.proofSource)
        assertEquals(0L, status.busyConnections)
    }

    @Test fun invalidOrIncompleteProofResetsBothProofFields() {
        val invalidCases = listOf(
            lane(mode = "direct"),
            lane(mode = "custom"),
            lane(verified = false),
            lane(proofAt = 0L),
            lane(proofAt = -5L),
            lane(proofAt = "1700000000"),
            lane(proofAt = 1.5),
            lane(proofAt = 9_999_999_999L + 1L),
            lane(proofAt = null),
            lane(proofSource = null),
            lane(proofSource = "not-an-ipv6"),
            lane(proofSource = 42),
        )
        for (raw in invalidCases) {
            val status = LaneStatus.parse(raw)!!
            assertFalse(raw, status.tunnelVerified)
            assertEquals(raw, 0L, status.proofAt)
            assertNull(raw, status.proofSource)
        }
    }

    @Test fun busyConnectionsIgnoreTheStatusRequestItself() {
        assertEquals(0L, LaneStatus.parse(lane(active = 0L))!!.busyConnections)
        assertEquals(0L, LaneStatus.parse(lane(active = 1L))!!.busyConnections)
        assertEquals(3L, LaneStatus.parse(lane(active = 4L))!!.busyConnections)
        val paused = LaneStatus.parse(lane(paused = true))!!
        assertTrue(paused.paused)
        assertFalse(LaneStatus.parse(lane(ok = false))!!.ok)
    }

    @Test fun parsesBoundedPerHostTotals() {
        val hosts = JSONObject()
            .put("opencode.ai", JSONObject().put("connections", 3L).put("errors", 1L)
                .put("bytes_up", 100L).put("bytes_down", 900L))
            .put("bad/host", JSONObject().put("connections", 99L))
            .put("broken", JSONObject().put("connections", -1L))
            .put("fractional", JSONObject().put("connections", 1.5))
            .put("_other", JSONObject().put("connections", 2L).put("errors", 0L)
                .put("bytes_up", 1L).put("bytes_down", 2L))
        val status = LaneStatus.parse(JSONObject(lane()).put("hosts", hosts).toString())!!
        assertEquals(2, status.hosts.size)
        val opencode = status.hosts.first { it.host == "opencode.ai" }
        assertEquals(3L, opencode.connections)
        assertEquals(1L, opencode.errors)
        assertEquals(100L, opencode.bytesUp)
        assertEquals(900L, opencode.bytesDown)
        assertEquals(2L, status.hosts.first { it.host == "_other" }.connections)
        assertEquals(emptyList<LaneHostTotals>(), LaneStatus.parse(lane())!!.hosts)
    }

    @Test fun rejectsForeignOrMalformedDocuments() {
        assertNull(LaneStatus.parse("not json"))
        assertNull(LaneStatus.parse("{}"))
        assertNull(LaneStatus.parse(lane(name = "other_lane")))
    }
}
