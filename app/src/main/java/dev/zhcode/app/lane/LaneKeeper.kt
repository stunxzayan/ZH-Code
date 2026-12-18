package dev.zhcode.app.lane

enum class LaneKeeperAction { NONE, RESTART }

data class LaneKeeperDecision(val action: LaneKeeperAction, val reason: String)

/**
 * Bounded watchdog policy for the Termux egress lane. The guard only asks
 * Termux to run the idempotent `up.sh` launcher after the lane status probe
 * has failed for a confirmation window, and only while the engine is ready
 * and no route mutation is in flight. Attempts back off exponentially and
 * reset after the lane has stayed healthy for a stable period. It never
 * scans for or kills processes; `up.sh` takes its own lock and refuses to
 * start a second lane on the same port.
 */
class LaneKeeperPolicy(
    private val confirmMs: Long = 10_000L,
    private val baseBackoffMs: Long = 30_000L,
    private val maxBackoffMs: Long = 120_000L,
    private val stableMs: Long = 30_000L,
) {
    var attempts: Int = 0
        private set
    var nextAttemptAtMs: Long = 0L
        private set
    var lastAttemptAtMs: Long = 0L
        private set
    private var unhealthySinceMs: Long? = null
    private var healthySinceMs: Long? = null

    fun observe(healthy: Boolean, nowMs: Long) {
        if (healthy) {
            unhealthySinceMs = null
            val since = healthySinceMs ?: nowMs.also { healthySinceMs = it }
            if (nowMs - since >= stableMs) {
                attempts = 0
                nextAttemptAtMs = 0L
            }
        } else {
            healthySinceMs = null
            if (unhealthySinceMs == null) unhealthySinceMs = nowMs
        }
    }

    fun decide(
        healthy: Boolean,
        engineReady: Boolean,
        eligible: Boolean,
        nowMs: Long,
    ): LaneKeeperDecision {
        if (healthy) return LaneKeeperDecision(LaneKeeperAction.NONE, "Lane healthy")
        if (!engineReady) {
            return LaneKeeperDecision(LaneKeeperAction.NONE, "Lane unavailable; engine is not ready")
        }
        if (!eligible) {
            return LaneKeeperDecision(
                LaneKeeperAction.NONE,
                "Lane unavailable; another route change is in progress",
            )
        }
        val since = unhealthySinceMs
        if (since == null || nowMs - since < confirmMs) {
            return LaneKeeperDecision(LaneKeeperAction.NONE, "Lane unavailable; confirming outage")
        }
        if (nowMs < nextAttemptAtMs) {
            return LaneKeeperDecision(LaneKeeperAction.NONE, "Lane unavailable; restart backoff")
        }
        return LaneKeeperDecision(LaneKeeperAction.RESTART, "Lane unavailable; restarting the Termux lane")
    }

    fun recordAttempt(nowMs: Long) {
        attempts = (attempts + 1).coerceAtMost(16)
        val exponent = (attempts - 1).coerceIn(0, 4)
        val delay = minOf(maxOf(baseBackoffMs, 0L) shl exponent, maxOf(maxBackoffMs, 0L))
        nextAttemptAtMs = nowMs + delay
        lastAttemptAtMs = nowMs
    }
}
