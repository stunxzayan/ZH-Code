package dev.zhcode.app.guard

import org.json.JSONObject

interface PolicyPersistence {
    fun load(): String?
    fun save(raw: String?)
}

/** Persists the bounded guard policy state so service restarts cannot reset hop counts. */
class GuardStateStore(private val persistence: PolicyPersistence) {
    @Synchronized
    fun load(): GuardState {
        val raw = persistence.load()?.takeIf { it.isNotBlank() } ?: return GuardState()
        return runCatching {
            val root = JSONObject(raw)
            GuardState(
                freeHopsSpent = root.optInt("free_hops_spent", 0).coerceIn(0, 100),
                freeRebuildsSpent = root.optInt("free_rebuilds_spent", 0).coerceIn(0, 100),
                failedHops = root.optInt("failed_hops", 0).coerceIn(0, 100),
                lastHopMs = root.optLong("last_hop_ms", 0L).coerceAtLeast(0L),
                lastOkHopMs = root.optLong("last_ok_hop_ms", 0L).coerceAtLeast(0L),
                pauseUntilMs = root.optLong("pause_until_ms", 0L).coerceAtLeast(0L),
                accountWideUntilMs = root.optLong("account_wide_until_ms", 0L).coerceAtLeast(0L),
                rungsTaken = root.optInt("rungs_taken", 0).coerceIn(0, 100),
                windowResetAtMs = root.optLong("window_reset_at_ms", 0L).coerceAtLeast(0L),
            )
        }.getOrElse { GuardState() }
    }

    @Synchronized
    fun save(state: GuardState) {
        val root = JSONObject()
            .put("free_hops_spent", state.freeHopsSpent.coerceAtLeast(0))
            .put("free_rebuilds_spent", state.freeRebuildsSpent.coerceAtLeast(0))
            .put("failed_hops", state.failedHops.coerceAtLeast(0))
            .put("last_hop_ms", state.lastHopMs.coerceAtLeast(0L))
            .put("last_ok_hop_ms", state.lastOkHopMs.coerceAtLeast(0L))
            .put("pause_until_ms", state.pauseUntilMs.coerceAtLeast(0L))
            .put("account_wide_until_ms", state.accountWideUntilMs.coerceAtLeast(0L))
            .put("rungs_taken", state.rungsTaken.coerceAtLeast(0))
            .put("window_reset_at_ms", state.windowResetAtMs.coerceAtLeast(0L))
        persistence.save(root.toString())
    }
}
