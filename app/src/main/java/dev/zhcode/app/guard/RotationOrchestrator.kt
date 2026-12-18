package dev.zhcode.app.guard

import dev.zhcode.app.lane.LaneStatus
import dev.zhcode.app.vpn.WarpConfig
import dev.zhcode.app.vpn.WarpIdentity
import kotlinx.coroutines.CancellationException

/** Tunnel, WARP and Termux operations used for one automatic rotation. */
interface RotationIo {
    suspend fun registerFresh(): WarpIdentity
    suspend fun expectedIpv6(): String?
    suspend fun disconnect()
    suspend fun importConfig(text: String)
    suspend fun connect()
    suspend fun invalidateProof()
    suspend fun requestVerify(ipv6: String): Boolean
}

sealed class RotationOutcome {
    data class Started(
        val identity: WarpIdentity,
        val expectedIpv6: String,
        val startedAtMs: Long,
    ) : RotationOutcome()

    data class Failed(val reason: String) : RotationOutcome()
}

/**
 * Pure proof gate for an in-flight hop. A hop only counts as successful after
 * the lane reports a fresh verified WARP proof for the new tunnel address that
 * was checked after rotation began.
 */
object HopProof {
    const val TIMEOUT_MS = 45_000L
    private const val EPOCH_SLOP_MS = 1_000L

    fun proven(lane: LaneStatus?, expectedIpv6: String?, startedAtMs: Long, nowMs: Long): Boolean {
        if (startedAtMs <= 0L) return false
        val expected = Ipv6Text.normalize(expectedIpv6) ?: return false
        val source = RouteProofGate.verifiedSource(lane, expected, nowMs) ?: return false
        if (source != expected) return false
        val proofAtMs = (lane?.proofAt ?: 0L) * 1_000L
        return proofAtMs + EPOCH_SLOP_MS >= startedAtMs
    }

    fun timedOut(startedAtMs: Long, nowMs: Long): Boolean =
        startedAtMs > 0L && nowMs - startedAtMs >= TIMEOUT_MS
}

/**
 * Executes one fail-closed WARP hop: stop the tunnel, invalidate the old route
 * proof, register a fresh identity, install its encrypted config, reconnect and
 * request a fresh route proof. Success is never assumed here; the caller must
 * wait for [HopProof.proven] before counting the hop as working.
 */
class RotationOrchestrator(
    private val io: RotationIo,
    private val buildConfig: (WarpIdentity) -> String = { WarpConfig.build(it) },
    private val nowMs: () -> Long = System::currentTimeMillis,
) {
    suspend fun rotate(): RotationOutcome {
        val oldExpected = try {
            io.expectedIpv6()?.let(Ipv6Text::normalize)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        }

        try {
            io.disconnect()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            return RotationOutcome.Failed("Could not disconnect the tunnel: ${detail(error)}")
        }

        try {
            io.invalidateProof()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            reconnectBestEffort()
            return RotationOutcome.Failed("Could not invalidate the old route proof: ${detail(error)}")
        }

        val identity = try {
            io.registerFresh()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            reconnectBestEffort()
            return RotationOutcome.Failed("WARP registration failed: ${detail(error)}")
        }

        val expected = Ipv6Text.normalize(identity.ipv6)
        val config = try {
            requireNotNull(expected) { "New WARP identity has no IPv6 address" }
            buildConfig(identity)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            // The identity store now holds the new identity while the stored
            // tunnel config is still the old one. Do not reconnect the old
            // config: its keys are already queued for retirement.
            return RotationOutcome.Failed(
                "Could not build the new tunnel config: ${detail(error)}; tunnel left disconnected",
            )
        }

        var installed = false
        try {
            io.importConfig(config)
            installed = true
            io.connect()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            // If the new config reached disk, a retry reconnect uses the new
            // keys. If import failed, leave the tunnel down instead of
            // reconnecting old keys that are queued for authenticated deletion.
            if (installed) reconnectBestEffort()
            return RotationOutcome.Failed(
                "Could not switch to the new tunnel: ${detail(error)}; tunnel left disconnected",
            )
        }

        val startedAtMs = nowMs()
        if (oldExpected != null && expected == oldExpected) {
            return RotationOutcome.Failed("New WARP identity reused the old IPv6 address; route unchanged")
        }
        val verifyRequested = try {
            io.requestVerify(expected)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            false
        }
        if (!verifyRequested) {
            return RotationOutcome.Failed("Termux refused the route probe for the new address")
        }
        return RotationOutcome.Started(identity, expected, startedAtMs)
    }

    private suspend fun reconnectBestEffort() {
        try {
            io.connect()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // The tunnel remains down; the caller reports the original failure.
        }
    }

    private fun detail(error: Exception): String =
        error.message?.takeIf { it.isNotBlank() }?.take(160) ?: error.javaClass.simpleName
}
