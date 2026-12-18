package dev.zhcode.app.guard

import org.json.JSONArray
import org.json.JSONObject

/** One persisted wall observation used to suppress duplicate events. */
data class WallClaim(val key: String, val atMs: Long)

interface LedgerPersistence {
    fun load(): String?
    fun save(raw: String?)
}

/**
 * Bounded, encrypted ledger of processed wall events. Engine retries can emit
 * several events for one failed step (`retry.scheduled`, `step.failed`,
 * `execution.failed`); the ledger keeps policy counters honest across them and
 * across service restarts.
 */
class WallLedger(
    private val persistence: LedgerPersistence,
    private val maxEntries: Int = MAX_ENTRIES,
    private val dedupeWindowMs: Long = REWALL_MS,
    private val maxAgeMs: Long = MAX_AGE_MS,
) {
    init {
        require(maxEntries in 1..256) { "Invalid ledger size" }
        require(dedupeWindowMs in 1_000..3_600_000L) { "Invalid ledger dedupe window" }
        require(maxAgeMs in dedupeWindowMs..86_400_000L) { "Invalid ledger age" }
    }

    private fun read(): List<WallClaim> {
        val raw = persistence.load()?.takeIf { it.isNotBlank() } ?: return emptyList()
        val root = runCatching { JSONObject(raw) }.getOrNull() ?: return emptyList()
        val array = root.optJSONArray("claims") ?: return emptyList()
        return (0 until minOf(array.length(), maxEntries * 2))
            .mapNotNull { index ->
                val item = array.optJSONObject(index) ?: return@mapNotNull null
                val key = item.opt("key") as? String ?: return@mapNotNull null
                val at = item.optLong("at", 0L)
                if (key.isBlank() || key.length > MAX_KEY_CHARS || at <= 0L) null
                else WallClaim(key, at)
            }
            .takeLast(maxEntries)
    }

    private fun write(claims: List<WallClaim>) {
        if (claims.isEmpty()) {
            persistence.save(null)
            return
        }
        val array = JSONArray()
        claims.takeLast(maxEntries).forEach { claim ->
            array.put(JSONObject().put("key", claim.key).put("at", claim.atMs))
        }
        persistence.save(JSONObject().put("claims", array).toString())
    }

    private fun keyFor(event: GuardWallEvent): String {
        val kind = event.wall.kind.wire
        return when {
            // One provider wall can arrive as retry.scheduled, step.failed and
            // execution.failed (which has no assistantMessageID). Dedupe by
            // session + wall kind so those variants count as one wall.
            event.sessionId != null -> "s:${event.sessionId}|k:$kind"
            event.eventId != null -> "e:${event.eventId}|k:$kind"
            else -> "m:$kind:${event.wall.message.take(80)}"
        }
    }

    @Synchronized
    fun claim(event: GuardWallEvent, nowMs: Long): Boolean {
        require(nowMs > 0L) { "Invalid wall time" }
        val key = keyFor(event)
        require(key.length <= MAX_KEY_CHARS) { "Wall key too long" }
        val cutoff = nowMs - maxAgeMs
        val existing = read().filter { it.atMs in (cutoff + 1)..nowMs }
        if (existing.any { it.key == key && nowMs - it.atMs < dedupeWindowMs }) return false
        write((existing + WallClaim(key, nowMs)).takeLast(maxEntries))
        return true
    }

    @Synchronized
    fun size(nowMs: Long): Int {
        val cutoff = nowMs - maxAgeMs
        return read().count { it.atMs in (cutoff + 1)..nowMs }
    }

    @Synchronized
    fun clear() = write(emptyList())

    companion object {
        const val MAX_ENTRIES = 64
        const val MAX_AGE_MS = 30 * 60_000L
        private const val MAX_KEY_CHARS = 512
    }
}
