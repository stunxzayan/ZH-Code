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
