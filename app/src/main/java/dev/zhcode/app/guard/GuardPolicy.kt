package dev.zhcode.app.guard

import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.util.Locale

const val COOLDOWN_MS = 75_000L
const val BACKOFF_MS = 120_000L
const val ROTATION_RETRY_MS = 120_000L
const val REWALL_MS = 180_000L
const val HANDSHAKE_GRACE_MS = 15_000L

const val FAILED_HOPS_MAX = 5
const val FREE_WALL_HOPS_MAX = 2
const val FREE_WALL_REBUILDS_MAX = 2
const val FREE_WALL_PAUSE_CAP_MS = 300_000L
val FREE_WALL_LADDER_MS = longArrayOf(15_000L, 60_000L, 120_000L, 180_000L, 300_000L)
const val FREE_LIMIT_MAX_WAIT_MS = 10_800_000L
const val ACCOUNT_WIDE_RETRY_MS = 600_000L

enum class GuardAction(val wire: String) {
    IDLE("idle"),
    HOP("hop"),
    WAIT("wait"),
    PAUSE("pause"),
}

data class GuardDecision(
    val action: GuardAction,
    val reason: String,
    val untilMs: Long = 0L,
)

data class GuardState(
    var freeHopsSpent: Int = 0,
    var freeRebuildsSpent: Int = 0,
    var failedHops: Int = 0,
    var lastHopMs: Long = 0L,
    var lastOkHopMs: Long = 0L,
    var pauseUntilMs: Long = 0L,
    var accountWideUntilMs: Long = 0L,
    var rungsTaken: Int = 0,
    var windowResetAtMs: Long = 0L,
)

/** Pure rotation policy. Mirrors guard/zh_guard.py (executable specification). */
class GuardPolicy(
    var state: GuardState = GuardState(),
) {
    fun rotationWaitMs(mode: String = "warp"): Long {
        val base = if (mode in ADDRESS_MODES) COOLDOWN_MS else BACKOFF_MS
        if (state.failedHops >= FAILED_HOPS_MAX) return maxOf(base, BACKOFF_MS)
        if (state.failedHops > 0) return maxOf(base, ROTATION_RETRY_MS)
        return base
    }

    fun paused(nowMs: Long): Boolean = state.pauseUntilMs > nowMs

    fun windowExpired(nowMs: Long): Boolean =
        state.windowResetAtMs > 0L && nowMs >= state.windowResetAtMs

    /** Apply a free-window reset when the stored deadline has passed. */
    fun poll(nowMs: Long): Boolean {
        if (!windowExpired(nowMs)) return false
        onNewFreeWindow()
        return true
    }

    fun onWall(wall: Wall, nowMs: Long): GuardDecision {
        if (windowExpired(nowMs)) onNewFreeWindow()
        if (paused(nowMs)) {
            return GuardDecision(
                GuardAction.WAIT,
                "paused for ${ceilS(state.pauseUntilMs - nowMs)}s more",
                state.pauseUntilMs,
            )
        }

        if (wall.kind == WallKind.FREE) {
            state.windowResetAtMs = freeLimitDeadlineMs(wall, nowMs)
            if (wall.accountWide) {
                state.accountWideUntilMs = freeLimitDeadlineMs(wall, nowMs)
                if (state.freeHopsSpent >= FREE_WALL_HOPS_MAX) {
                    val wait = minOf(state.accountWideUntilMs, nowMs + freeWallLadderMs(state.rungsTaken))
                    state.rungsTaken += 1
                    state.pauseUntilMs = wait
                    return GuardDecision(
                        GuardAction.PAUSE,
                        "free limit is account-wide and $FREE_WALL_HOPS_MAX fresh addresses already hit it - " +
                            "paused ${ceilS(wait - nowMs)}s",
                        wait,
                    )
                }
                if (!cooldownReady(nowMs)) {
                    val until = state.lastHopMs + rotationWaitMs()
                    return GuardDecision(GuardAction.WAIT, "wall noted - waiting out rotation cooldown", until)
                }
                state.freeHopsSpent += 1
                state.lastHopMs = nowMs
                return GuardDecision(
                    GuardAction.HOP,
                    "account-wide free limit, but trying fresh address ${state.freeHopsSpent} of $FREE_WALL_HOPS_MAX",
                )
            }

            if (state.freeHopsSpent >= FREE_WALL_HOPS_MAX) {
                var wait = nowMs + freeWallLadderMs(state.rungsTaken)
                if (state.accountWideUntilMs != 0L) wait = minOf(wait, state.accountWideUntilMs)
                state.rungsTaken += 1
                state.pauseUntilMs = wait
                return GuardDecision(
                    GuardAction.PAUSE,
                    "free limit: ${state.freeHopsSpent} hops already spent - " +
                        "waiting ${ceilS(wait - nowMs)}s (request size, not address)",
                    wait,
                )
            }
            if (!cooldownReady(nowMs)) {
                val until = state.lastHopMs + rotationWaitMs()
                return GuardDecision(GuardAction.WAIT, "wall noted - waiting out rotation cooldown", until)
            }

            state.freeHopsSpent += 1
            state.lastHopMs = nowMs
            return GuardDecision(
                GuardAction.HOP,
                "free limit on this address - hopping ${state.freeHopsSpent} of $FREE_WALL_HOPS_MAX",
            )
        }

        if (!wall.addressScoped) {
            return GuardDecision(
                GuardAction.PAUSE,
                "${wall.kind.wire} limit is not address-scoped - rotation would not help",
                0L,
            )
        }

        if (!cooldownReady(nowMs)) {
            val until = state.lastHopMs + rotationWaitMs()
            return GuardDecision(GuardAction.WAIT, "wall noted - waiting out rotation cooldown", until)
        }

        state.lastHopMs = nowMs
        return GuardDecision(GuardAction.HOP, "${wall.kind.wire} limit is address-scoped - rotating")
    }

    private fun cooldownReady(nowMs: Long): Boolean {
        if (state.lastHopMs == 0L) return true
        return nowMs - state.lastHopMs >= rotationWaitMs()
    }

    fun onHopOk(nowMs: Long) {
        state.failedHops = 0
        state.lastOkHopMs = nowMs
    }

    fun onHopFailed() {
        state.failedHops += 1
        if (state.failedHops >= FAILED_HOPS_MAX) {
            state.pauseUntilMs = state.lastHopMs + BACKOFF_MS
        }
    }

    fun onNewFreeWindow() {
        state.freeHopsSpent = 0
        state.freeRebuildsSpent = 0
        state.rungsTaken = 0
        state.accountWideUntilMs = 0L
        state.windowResetAtMs = 0L
        state.pauseUntilMs = 0L
    }

    companion object {
        private val ADDRESS_MODES = setOf("warp", "custom", "tor")
    }
}

fun msUntilUtcMidnight(nowMs: Long): Long {
    val now = Instant.ofEpochMilli(nowMs).atZone(ZoneOffset.UTC)
    val next = now.toLocalDate().plusDays(1).atStartOfDay(ZoneOffset.UTC)
    return maxOf(Duration.between(now, next).toMillis(), 60_000L)
}

fun freeLimitDeadlineMs(wall: Wall, nowMs: Long): Long {
    val retry = wall.retryAfterMs
    if (retry != null && retry > 0) {
        val wait = minOf(maxOf(retry, HANDSHAKE_GRACE_MS), FREE_LIMIT_MAX_WAIT_MS)
        return nowMs + wait
    }
    return nowMs + msUntilUtcMidnight(nowMs)
}

fun freeWallLadderMs(rungsTaken: Int): Long {
    val index = rungsTaken.coerceAtLeast(0).coerceAtMost(FREE_WALL_LADDER_MS.lastIndex)
    return minOf(FREE_WALL_LADDER_MS[index], FREE_WALL_PAUSE_CAP_MS)
}

fun ceilS(ms: Long): Long = (ms + 999L) / 1000L

fun waitText(ms: Long): String {
    val bounded = maxOf(ms, 0L)
    if (bounded < 60_000L) return "${ceilS(bounded)}s"
    return "${bounded / 60_000L}m${String.format(Locale.ROOT, "%02d", (bounded % 60_000L) / 1000L)}s"
}
