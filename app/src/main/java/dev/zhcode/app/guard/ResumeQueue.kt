package dev.zhcode.app.guard

import org.json.JSONArray
import org.json.JSONObject

internal val HELD_SESSION_ID = Regex("ses[A-Za-z0-9_-]{1,128}")
internal val HELD_WALL_TYPE = Regex("[a-z]{1,16}")

data class HeldPrompt(
    val sessionId: String,
    val prompt: String,
    val wallType: String,
    val heldAtMs: Long,
    val assistantMessageId: String? = null,
    val address: String? = null,
) {
    internal fun toJson(): JSONObject = JSONObject().apply {
        put("session_id", sessionId)
        put("prompt", prompt)
        put("wall_type", wallType)
        put("held_at_ms", heldAtMs)
        if (assistantMessageId != null) put("assistant_message_id", assistantMessageId)
        if (address != null) put("address", address)
    }

    companion object {
        internal fun fromJson(value: JSONObject): HeldPrompt? = runCatching {
            val sessionId = value.opt("session_id") as? String
                ?: error("Invalid held session id")
            val prompt = value.opt("prompt") as? String
                ?: error("Invalid held prompt")
            val wallType = value.opt("wall_type") as? String
                ?: error("Invalid held wall type")
            require(HELD_SESSION_ID.matches(sessionId)) { "Invalid held session id" }
            require(prompt.isNotBlank() && prompt.length <= ResumeQueue.MAX_PROMPT_CHARS) { "Invalid held prompt" }
            require(HELD_WALL_TYPE.matches(wallType)) { "Invalid held wall type" }
            val rawHeldAt = value.opt("held_at_ms") as? Number
                ?: error("Invalid held time")
            val heldAtMs = rawHeldAt.toLong()
            require(heldAtMs > 0L && rawHeldAt.toDouble() == heldAtMs.toDouble()) { "Invalid held time" }
            val rawAddress = value.opt("address")
            val address = when (rawAddress) {
                null, JSONObject.NULL -> null
                is String -> requireNotNull(Ipv6Text.normalize(rawAddress)) { "Invalid held address" }
                else -> error("Invalid held address")
            }
            val assistantMessageId = when (val rawAssistant = value.opt("assistant_message_id")) {
                null, JSONObject.NULL -> null
                is String -> rawAssistant.takeIf { it.isNotBlank() }
                else -> error("Invalid held assistant message id")
            }
            HeldPrompt(
                sessionId = sessionId,
                prompt = prompt,
                wallType = wallType,
                heldAtMs = heldAtMs,
                assistantMessageId = assistantMessageId,
                address = address,
            )
        }.getOrNull()
    }
}

/** Encrypted persistence boundary for held prompts and the last proven hop. */
interface ResumePersistence {
    fun load(): String?
    fun save(raw: String?)
}

/**
 * Encrypted, bounded queue of failed prompts waiting for a proven new address.
 *
 * Unlike the reference implementation, a prompt is only resumable when the
 * route proof is newer than the hold and the proven tunnel address differs
 * from the address that hit the wall. Re-verifying the same address is not a
 * hop and cannot replay a walled prompt.
 */
class ResumeQueue(
    private val persistence: ResumePersistence,
    private val maxEntries: Int = MAX_HELD,
    private val maxAgeMs: Long = MAX_AGE_MS,
) {
    data class Snapshot(
        val held: List<HeldPrompt>,
        val lastProvenAtMs: Long,
        val lastProvenAddress: String? = null,
    )

    init {
        require(maxEntries in 1..64) { "Invalid held prompt limit" }
        require(maxAgeMs in 60_000..86_400_000L) { "Invalid held prompt age" }
    }

    private fun read(): Snapshot {
        val raw = persistence.load()?.takeIf { it.isNotBlank() } ?: return Snapshot(emptyList(), 0L)
        val root = runCatching { JSONObject(raw) }.getOrNull() ?: return Snapshot(emptyList(), 0L)
        val lastProven = when (val rawLast = root.opt("last_proven_at_ms")) {
            null, JSONObject.NULL -> 0L
            is Number -> rawLast.toLong().takeIf {
                it >= 0L && rawLast.toDouble() == it.toDouble()
            } ?: 0L
            else -> 0L
        }
        val rawAddress = root.opt("last_proven_address") as? String
        val lastAddress = rawAddress?.takeIf { it.isNotBlank() }?.let(Ipv6Text::normalize)
        val array = root.optJSONArray("held") ?: JSONArray()
        val items = (0 until minOf(array.length(), maxEntries * 2))
            .mapNotNull { index -> array.optJSONObject(index)?.let(HeldPrompt::fromJson) }
            .distinctBy { it.sessionId }
            .takeLast(maxEntries)
        return Snapshot(items, lastProven, lastAddress)
    }

    private fun write(snapshot: Snapshot) {
        if (snapshot.held.isEmpty() && snapshot.lastProvenAtMs <= 0L) {
            persistence.save(null)
            return
        }
        val array = JSONArray()
        snapshot.held.forEach { array.put(it.toJson()) }
        val root = JSONObject()
            .put("held", array)
            .put("last_proven_at_ms", snapshot.lastProvenAtMs)
        snapshot.lastProvenAddress?.let { root.put("last_proven_address", it) }
        persistence.save(root.toString())
    }

    private fun fresh(items: List<HeldPrompt>, nowMs: Long): List<HeldPrompt> {
        val cutoff = nowMs - maxAgeMs
        return items.filter { it.heldAtMs in (cutoff + 1)..nowMs }
    }

    @Synchronized
    fun hold(
        sessionId: String,
        prompt: String,
        wallType: String,
        nowMs: Long,
        assistantMessageId: String? = null,
        address: String,
    ): Boolean {
        require(HELD_SESSION_ID.matches(sessionId)) { "Invalid session id for held prompt" }
        require(prompt.isNotBlank() && prompt.length <= MAX_PROMPT_CHARS) { "Invalid held prompt" }
        require(HELD_WALL_TYPE.matches(wallType)) { "Invalid wall type for held prompt" }
        require(nowMs > 0L) { "Invalid hold time" }
        val canonical = requireNotNull(Ipv6Text.normalize(address)) { "Invalid held address" }
        val snapshot = read()
        val kept = fresh(snapshot.held, nowMs).filter { it.sessionId != sessionId }.toMutableList()
        kept.add(
            HeldPrompt(
                sessionId = sessionId,
                prompt = prompt,
                wallType = wallType,
                heldAtMs = nowMs,
                assistantMessageId = assistantMessageId?.takeIf { it.isNotBlank() },
                address = canonical,
            ),
        )
        while (kept.size > maxEntries) kept.removeAt(0)
        write(snapshot.copy(held = kept))
        return true
    }

    @Synchronized
    fun markProven(atMs: Long, address: String): Boolean {
        require(atMs > 0L) { "Invalid proof time" }
        val canonical = Ipv6Text.normalize(address) ?: return false
        val snapshot = read()
        if (atMs < snapshot.lastProvenAtMs) return false
        if (atMs == snapshot.lastProvenAtMs && canonical == snapshot.lastProvenAddress) return false
        write(snapshot.copy(lastProvenAtMs = atMs, lastProvenAddress = canonical))
        return true
    }

    @Synchronized
    fun resumable(nowMs: Long): List<HeldPrompt> {
        val snapshot = read()
        val provenAddress = snapshot.lastProvenAddress ?: return emptyList()
        return fresh(snapshot.held, nowMs)
            .filter { held ->
                val heldAddress = held.address ?: return@filter false
                held.heldAtMs < snapshot.lastProvenAtMs && heldAddress != provenAddress
            }
            .sortedBy { it.heldAtMs }
    }

    @Synchronized
    fun markResumed(sessionIds: Collection<String>, nowMs: Long) {
        if (sessionIds.isEmpty()) return
        require(nowMs > 0L) { "Invalid resume time" }
        val snapshot = read()
        val keep = fresh(snapshot.held, nowMs).filter { it.sessionId !in sessionIds }
        write(snapshot.copy(held = keep))
    }

    @Synchronized
    fun count(nowMs: Long): Int = fresh(read().held, nowMs).size

    @Synchronized
    fun snapshot(nowMs: Long): Snapshot = read().let { it.copy(held = fresh(it.held, nowMs)) }

    companion object {
        const val MAX_HELD = 8
        const val MAX_PROMPT_CHARS = 65_536
        const val MAX_AGE_MS = 30 * 60_000L
    }
}
