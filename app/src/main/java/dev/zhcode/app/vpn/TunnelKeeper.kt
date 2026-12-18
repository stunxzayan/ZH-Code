package dev.zhcode.app.vpn

/** Tunnel counters plus the last WireGuard handshake observed by the backend. */
data class TunnelSnapshot(
    val up: Boolean = false,
    val received: Long = 0,
    val sent: Long = 0,
    val lastHandshakeAtMs: Long = 0L,
    val connectedAtMs: Long = 0L,
)

enum class TunnelHandshake { DOWN, HANDSHAKING, FRESH, STALE, NEVER }

data class TunnelHealth(val state: TunnelHandshake, val ageMs: Long, val label: String)

enum class KeeperAction { NONE, RECONNECT }

data class KeeperDecision(val action: KeeperAction, val reason: String)

/**
 * Bounded keeper policy for a stale or missing WireGuard handshake. It only
 * asks for a same-identity reconnect, never a WARP registration or proof-based
 * hop, and backs off exponentially up to a fixed ceiling. A failed reconnect
 * may be retried from the down state; a plain user disconnect is never
 * auto-connected because recovery is only pending after a keeper attempt.
 */
class TunnelKeeperPolicy(
    private val baseBackoffMs: Long = 60_000L,
    private val maxBackoffMs: Long = 600_000L,
    private val maxAttempts: Int = 3,
) {
    var attempts: Int = 0
        private set
    var recoveryPending: Boolean = false
        private set
    var nextAttemptAtMs: Long = 0L
        private set

    fun decide(health: TunnelHealth, eligible: Boolean, nowMs: Long): KeeperDecision {
        if (health.state == TunnelHandshake.FRESH) {
            attempts = 0
            recoveryPending = false
            nextAttemptAtMs = 0L
            return KeeperDecision(KeeperAction.NONE, "Handshake fresh")
        }
        if (health.state == TunnelHandshake.DOWN) {
            if (recoveryPending && eligible && nowMs >= nextAttemptAtMs) {
                return KeeperDecision(KeeperAction.RECONNECT, "Retrying tunnel connect after a failed repair")
            }
            return KeeperDecision(KeeperAction.NONE, health.label)
        }
        if (health.state != TunnelHandshake.STALE && health.state != TunnelHandshake.NEVER) {
            return KeeperDecision(KeeperAction.NONE, health.label)
        }
        if (!eligible) return KeeperDecision(KeeperAction.NONE, "${health.label} · waiting for an idle route")
        if (nowMs < nextAttemptAtMs) return KeeperDecision(KeeperAction.NONE, health.label)
        return KeeperDecision(KeeperAction.RECONNECT, "${health.label} · repairing the tunnel connection")
    }

    fun recordAttempt(nowMs: Long, recoveryFailed: Boolean) {
        attempts = (attempts + 1).coerceAtMost(maxAttempts.coerceAtLeast(1))
        val delay = when {
            attempts <= 1 -> baseBackoffMs
            attempts >= maxAttempts -> maxBackoffMs
            else -> minOf(baseBackoffMs shl (attempts - 1), maxBackoffMs)
        }
        nextAttemptAtMs = nowMs + maxOf(delay, 0L)
        recoveryPending = recoveryFailed
    }
}

/**
 * Read-only keeper classification. A live handshake is evidence that the
 * tunnel peer is exchanging keys; it is not route proof on its own. The guard
 * still requires a fresh, socket-bound WARP trace before counting a hop or
 * resuming a held prompt.
 */
object TunnelKeeper {
    const val STALE_MS = 135_000L
    const val NO_HANDSHAKE_MS = 180_000L

    fun evaluate(up: Boolean, lastHandshakeAtMs: Long, connectedAtMs: Long, nowMs: Long): TunnelHealth {
        if (!up) return TunnelHealth(TunnelHandshake.DOWN, 0L, "Tunnel disconnected")
        if (lastHandshakeAtMs > 0L) {
            val age = (nowMs - lastHandshakeAtMs).coerceAtLeast(0L)
            return if (age <= STALE_MS) {
                TunnelHealth(TunnelHandshake.FRESH, age, "Handshake ${age / 1_000}s ago")
            } else {
                TunnelHealth(TunnelHandshake.STALE, age, "No handshake for ${age / 1_000}s")
            }
        }
        val connectedFor = if (connectedAtMs > 0L) (nowMs - connectedAtMs).coerceAtLeast(0L) else 0L
        return if (connectedAtMs > 0L && connectedFor >= NO_HANDSHAKE_MS) {
            TunnelHealth(TunnelHandshake.NEVER, connectedFor, "No handshake since the tunnel connected")
        } else {
            TunnelHealth(TunnelHandshake.HANDSHAKING, connectedFor, "Waiting for the first handshake")
        }
    }
}
