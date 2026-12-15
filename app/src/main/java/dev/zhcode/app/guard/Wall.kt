package dev.zhcode.app.guard

/** How a provider limit behaves, and therefore what the guard should do. */
enum class WallKind(val addressScoped: Boolean) {
    FREE(true),
    GO(false),
    BUDGET(false),
    WORKSPACE(false),
    CHATGPT(false),
    RATE(false),
    OTHER(false),
}

data class Wall(
    val kind: WallKind,
    val message: String,
    val status: Int? = null,
    val retryAfterMs: Long? = null,
    val perModel: Boolean = false,
) {
    /** Only a free-tier limit is expected to follow the egress /64. */
    val accountWide: Boolean
        get() = kind == WallKind.FREE && (retryAfterMs ?: 0L) >= ACCOUNT_WIDE_RETRY_MS

    companion object {
        const val ACCOUNT_WIDE_RETRY_MS = 600_000L
        const val FREE_LIMIT_MAX_WAIT_MS = 10_800_000L
    }
}

/**
 * Classifies provider errors. Mirrors guard/zh_guard.py; keep the two in sync.
 */
object WallParser {
    private data class Rule(val needle: String, val kind: WallKind, val perModel: Boolean = false)

    private val rules = listOf(
        Rule("free usage limit reached", WallKind.FREE),
        Rule("freeusagelimiterror", WallKind.FREE),
        Rule("gousagelimiterror", WallKind.GO),
        Rule("workspace usage limit reached", WallKind.WORKSPACE),
        Rule("you've reached the spend limit for this model", WallKind.BUDGET, perModel = true),
        Rule("budgetlimiterror", WallKind.BUDGET),
        Rule("ratelimiterror", WallKind.RATE),
        Rule("rate limit", WallKind.RATE),
        Rule("requires more credits", WallKind.OTHER),
        Rule("can only afford", WallKind.OTHER),
        Rule("settings/credits", WallKind.OTHER),
    )

    private val hintWords = listOf("usage limit", "rate limit", "quota", "spend limit", "credits")

    fun classify(text: String?, status: Int? = null, retryAfterMs: Long? = null): Wall? {
        if (text.isNullOrBlank()) return null
        val lowered = text.lowercase()
        val hit = rules.firstOrNull { lowered.contains(it.needle) }
        if (hit != null) {
            return Wall(hit.kind, text.take(300), status, retryAfterMs, hit.perModel)
        }
        if (hintWords.any { lowered.contains(it) }) {
            return Wall(WallKind.OTHER, text.take(300), status, retryAfterMs)
        }
        return null
    }
}
