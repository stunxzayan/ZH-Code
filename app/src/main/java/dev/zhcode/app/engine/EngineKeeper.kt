package dev.zhcode.app.engine

enum class EngineKeeperAction { NONE, START_HOST }

data class EngineKeeperDecision(val action: EngineKeeperAction, val reason: String)

/**
 * Bounded watchdog policy for the Termux engine host. Only an unreachable
 * engine (`UNAVAILABLE`) after a confirmation window asks Termux to run the
 * idempotent `serve.sh`; a token rejection or an incompatible server on the
 * port is never auto-restarted because `serve.sh` fails closed on exactly
 * those conflicts and never kills another process. Attempts back off
 * exponentially and reset only after the engine has stayed READY.
 */
class EngineKeeperPolicy(
    private val confirmMs: Long = 15_000L,
    private val baseBackoffMs: Long = 30_000L,
    private val maxBackoffMs: Long = 300_000L,
    private val stableMs: Long = 30_000L,
) {
    var attempts: Int = 0
        private set
    var nextAttemptAtMs: Long = 0L
        private set
    var lastAttemptAtMs: Long = 0L
        private set
    private var unavailableSinceMs: Long? = null
    private var readySinceMs: Long? = null

    fun observe(health: EngineHealth, nowMs: Long) {
        if (health == EngineHealth.READY) {
            unavailableSinceMs = null
            val since = readySinceMs ?: nowMs.also { readySinceMs = it }
            if (nowMs - since >= stableMs) {
                attempts = 0
                nextAttemptAtMs = 0L
            }
        } else {
            readySinceMs = null
            if (health == EngineHealth.UNAVAILABLE) {
                if (unavailableSinceMs == null) unavailableSinceMs = nowMs
            } else {
                unavailableSinceMs = null
            }
        }
    }

    fun decide(health: EngineHealth, nowMs: Long): EngineKeeperDecision {
        when (health) {
            EngineHealth.READY ->
                return EngineKeeperDecision(EngineKeeperAction.NONE, "Engine ready")
            EngineHealth.UNAUTHORIZED ->
                return EngineKeeperDecision(
                    EngineKeeperAction.NONE,
                    "Engine rejected the device token; not restarting",
                )
            EngineHealth.INCOMPATIBLE ->
                return EngineKeeperDecision(
                    EngineKeeperAction.NONE,
                    "Unexpected server on the engine port; not restarting",
                )
            EngineHealth.UNAVAILABLE -> Unit
        }
        val since = unavailableSinceMs
            ?: return EngineKeeperDecision(EngineKeeperAction.NONE, "Engine unavailable; confirming outage")
        if (nowMs - since < confirmMs) {
            return EngineKeeperDecision(EngineKeeperAction.NONE, "Engine unavailable; confirming outage")
        }
        if (nowMs < nextAttemptAtMs) {
            return EngineKeeperDecision(EngineKeeperAction.NONE, "Engine unavailable; restart backoff")
        }
        return EngineKeeperDecision(EngineKeeperAction.START_HOST, "Engine unavailable; starting the Termux host")
    }

    fun recordAttempt(nowMs: Long) {
        attempts = (attempts + 1).coerceAtMost(16)
        val exponent = (attempts - 1).coerceIn(0, 4)
        val delay = minOf(maxOf(baseBackoffMs, 0L) shl exponent, maxOf(maxBackoffMs, 0L))
        nextAttemptAtMs = nowMs + delay
        lastAttemptAtMs = nowMs
    }
}
