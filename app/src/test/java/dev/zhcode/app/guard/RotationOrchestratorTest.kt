package dev.zhcode.app.guard

import dev.zhcode.app.lane.LaneStatus
import dev.zhcode.app.vpn.WarpIdentity
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class RotationOrchestratorTest {
    private class FakeIo(
        var oldIpv6: String? = "2606:4700:110:8d49:d705:5073:7bde:838c",
        initialFresh: WarpIdentity? = null,
        var disconnectError: Exception? = null,
        var invalidateError: Exception? = null,
        var registerError: Exception? = null,
        var importError: Exception? = null,
        var connectError: Exception? = null,
        var verifyResult: Boolean = true,
    ) : RotationIo {
        var fresh: WarpIdentity = initialFresh
            ?: identity("2606:4700:110:8d49:d705:5073:7bde:838b")
        val calls = mutableListOf<String>()
        var imported: String? = null
        var verifyIpc: String? = null

        override suspend fun registerFresh(): WarpIdentity {
            calls += "register"
            registerError?.let { throw it }
            return fresh
        }

        override suspend fun expectedIpv6(): String? {
            calls += "expected"
            return oldIpv6
        }

        override suspend fun disconnect() {
            calls += "disconnect"
            disconnectError?.let { throw it }
        }

        override suspend fun importConfig(text: String) {
            calls += "import"
            importError?.let { throw it }
            imported = text
        }

        override suspend fun connect() {
            calls += "connect"
            connectError?.let { throw it }
        }

        override suspend fun invalidateProof() {
            calls += "invalidate"
            invalidateError?.let { throw it }
        }

        override suspend fun requestVerify(ipv6: String): Boolean {
            calls += "verify"
            verifyIpc = ipv6
            return verifyResult
        }
    }

    companion object {
        private fun identity(ipv6: String) = WarpIdentity(
            id = "reg_12345678-abcd",
            token = "token_ABC123456789",
            privateKeyHex = "11".repeat(32),
            peerPublicKeyHex = "22".repeat(32),
            endpoint = "engage.cloudflareclient.com:2408",
            ipv6 = ipv6,
            ipv4 = "172.16.0.2",
            createdAtMs = 1_234L,
            ports = listOf(2408),
        )
    }

    private fun orchestrator(
        io: RotationIo,
        build: (WarpIdentity) -> String = { "config:${it.id}:${it.ipv6}" },
        now: () -> Long = { 50_000L },
    ) = RotationOrchestrator(io, build, now)

    @Test fun rotatesInOrderAndStartsAwaitingProof() = runBlocking {
        val io = FakeIo()
        val outcome = orchestrator(io).rotate()
        assertTrue(outcome is RotationOutcome.Started)
        val started = outcome as RotationOutcome.Started
        assertEquals("2606:4700:110:8d49:d705:5073:7bde:838b", started.expectedIpv6)
        assertEquals(50_000L, started.startedAtMs)
        assertEquals(io.fresh, started.identity)
        assertEquals(listOf("expected", "disconnect", "invalidate", "register", "import", "connect", "verify"), io.calls)
        assertEquals("config:${io.fresh.id}:${io.fresh.ipv6}", io.imported)
        assertEquals(started.expectedIpv6, io.verifyIpc)
    }

    @Test fun disconnectFailureDoesNotTouchIdentityOrProof() = runBlocking {
        val io = FakeIo(disconnectError = IOException("vpn busy"))
        val outcome = orchestrator(io).rotate()
        assertTrue(outcome is RotationOutcome.Failed)
        assertTrue((outcome as RotationOutcome.Failed).reason.contains("disconnect"))
        assertEquals(listOf("expected", "disconnect"), io.calls)
    }

    @Test fun invalidateFailureReconnectsOldTunnelWithoutRegistering() = runBlocking {
        val io = FakeIo(invalidateError = IOException("termux denied"))
        val outcome = orchestrator(io).rotate()
        assertTrue((outcome as RotationOutcome.Failed).reason.contains("invalidate"))
        assertEquals(listOf("expected", "disconnect", "invalidate", "connect"), io.calls)
        assertEquals(null, io.imported)
    }

    @Test fun registrationFailureReconnectsOldTunnel() = runBlocking {
        val io = FakeIo(registerError = IOException("offline"))
        val outcome = orchestrator(io).rotate()
        assertTrue((outcome as RotationOutcome.Failed).reason.contains("registration"))
        assertEquals(listOf("expected", "disconnect", "invalidate", "register", "connect"), io.calls)
    }

    @Test fun configBuildFailureReconnectsOldTunnelAndNeverImports() = runBlocking {
        val io = FakeIo()
        val outcome = orchestrator(io, build = { throw IllegalArgumentException("bad key") }).rotate()
        assertTrue((outcome as RotationOutcome.Failed).reason.contains("config"))
        assertEquals(listOf("expected", "disconnect", "invalidate", "register", "connect"), io.calls)
        assertEquals(null, io.imported)
    }

    @Test fun importFailureReconnectsAndFails() = runBlocking {
        val io = FakeIo(importError = IOException("disk"))
        val outcome = orchestrator(io).rotate()
        assertTrue((outcome as RotationOutcome.Failed).reason.contains("switch"))
        assertEquals(listOf("expected", "disconnect", "invalidate", "register", "import", "connect"), io.calls)
    }

    @Test fun connectFailureReconnectsAndFails() = runBlocking {
        val io = FakeIo(connectError = IOException("backend down"))
        val outcome = orchestrator(io).rotate()
        assertTrue((outcome as RotationOutcome.Failed).reason.contains("switch"))
        assertEquals(listOf("expected", "disconnect", "invalidate", "register", "import", "connect", "connect"), io.calls)
    }

    @Test fun reusedIpv6DoesNotCountAsHopButNewConfigStaysInstalled() = runBlocking {
        val same = identity("2606:4700:110:8d49:d705:5073:7bde:838c")
        val io = FakeIo(initialFresh = same)
        val outcome = orchestrator(io).rotate()
        assertTrue((outcome as RotationOutcome.Failed).reason.contains("reused"))
        assertEquals(listOf("expected", "disconnect", "invalidate", "register", "import", "connect"), io.calls)
        assertEquals("config:${same.id}:${same.ipv6}", io.imported)
    }

    @Test fun verifyRelayFailureFailsHopAfterConfigIsLive() = runBlocking {
        val io = FakeIo(verifyResult = false)
        val outcome = orchestrator(io).rotate()
        assertTrue((outcome as RotationOutcome.Failed).reason.contains("route probe"))
        assertEquals(listOf("expected", "disconnect", "invalidate", "register", "import", "connect", "verify"), io.calls)
    }

    private val startedAt = 1_800_000_000_000L
    private val proofAtSeconds = startedAt / 1_000L

    private fun lane(
        ok: Boolean = true,
        mode: String = "warp",
        tunnelVerified: Boolean = true,
        proofAt: Long = proofAtSeconds,
        proofSource: String? = "2606:4700:110:8d49:d705:5073:7bde:838b",
    ) = LaneStatus(
        ok = ok,
        mode = mode,
        strict = false,
        uptimeSeconds = 1L,
        connections = 0L,
        paused = false,
        active = 1L,
        errors = 0L,
        hostStage = "",
        downloadedBytes = 0L,
        downloadTotal = 0L,
        tunnelVerified = tunnelVerified,
        proofAt = proofAt,
        proofSource = proofSource,
    )

    @Test fun hopProofRequiresFreshMatchingVerifiedProofAfterRotationStart() {
        val expected = "2606:4700:110:8d49:d705:5073:7bde:838b"
        assertTrue(HopProof.proven(lane(), expected, startedAt, startedAt + 5_000L))
        // One second of epoch-second truncation is tolerated.
        assertTrue(HopProof.proven(lane(proofAt = proofAtSeconds - 1), expected, startedAt, startedAt + 5_000L))
        assertFalse(HopProof.proven(lane(proofAt = proofAtSeconds - 2), expected, startedAt, startedAt + 5_000L))
        assertFalse(HopProof.proven(lane(), expected, 0L, startedAt + 5_000L))
        assertFalse(HopProof.proven(null, expected, startedAt, startedAt + 5_000L))
        assertFalse(HopProof.proven(lane(mode = "direct"), expected, startedAt, startedAt + 5_000L))
        assertFalse(HopProof.proven(lane(tunnelVerified = false), expected, startedAt, startedAt + 5_000L))
        assertFalse(HopProof.proven(lane(ok = false), expected, startedAt, startedAt + 5_000L))
        assertFalse(HopProof.proven(lane(proofSource = "2606:4700:110:8d49:d705:5073:7bde:838c"), expected, startedAt, startedAt + 5_000L))
        assertFalse(HopProof.proven(lane(), "not-ip", startedAt, startedAt + 5_000L))
        assertFalse(HopProof.proven(lane(), expected, startedAt, startedAt + 120_001L))
    }

    @Test fun hopProofTimeoutIsBounded() {
        assertFalse(HopProof.timedOut(0L, 100_000L))
        assertFalse(HopProof.timedOut(1_000L, 1_000L + HopProof.TIMEOUT_MS - 1))
        assertTrue(HopProof.timedOut(1_000L, 1_000L + HopProof.TIMEOUT_MS))
    }
}
