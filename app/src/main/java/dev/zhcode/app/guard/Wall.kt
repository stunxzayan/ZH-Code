package dev.zhcode.app.guard

import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.util.Locale

/** How a provider limit behaves, and therefore what the guard should do. */
enum class WallKind(val wire: String, val addressScoped: Boolean) {
    FREE("free", true),
    GO("go", false),
    BUDGET("budget", false),
    WORKSPACE("workspace", false),
    CHATGPT("chatgpt", false),
    RATE("rate", false),
    OTHER("other", false),
}

data class Wall(
    val kind: WallKind,
    val message: String,
    val status: Int? = null,
    val retryAfterMs: Long? = null,
    val perModel: Boolean = false,
) {
    /** Only a free-tier limit is expected to follow the egress /64. */
    val addressScoped: Boolean
        get() = kind.addressScoped

    /** A stated free-limit retry of at least 10 minutes is account-wide. */
    val accountWide: Boolean
        get() = kind == WallKind.FREE && retryAfterMs != null && retryAfterMs >= ACCOUNT_WIDE_RETRY_MS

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
        Rule("chatgpt", WallKind.CHATGPT),
    )

    private val hintWords = listOf("usage limit", "rate limit", "quota", "spend limit", "credits")
    private const val MAX_JSON_CHARS = 1_048_576
    private const val MAX_DEPTH = 24

    fun classify(text: String?, status: Int? = null, retryAfterMs: Long? = null): Wall? {
        if (text.isNullOrBlank()) return null
        val lowered = text.lowercase(Locale.ROOT)
        val hit = rules.firstOrNull { lowered.contains(it.needle) }
        if (hit != null) {
            return Wall(hit.kind, text.take(300), status, retryAfterMs, hit.perModel)
        }
        if (hintWords.any { lowered.contains(it) }) {
            return Wall(WallKind.OTHER, text.take(300), status, retryAfterMs)
        }
        return null
    }

    /**
     * Classifies a decoded error payload, accepting nested JSON object/list
     * shapes. Spidering is bounded so malformed local engine events cannot
     * recurse without limit.
     */
    fun classifyResponse(payload: Any?, status: Int? = null): Wall? {
        if (payload is String) return classify(payload, status)
        if (payload !is JSONObject && payload !is JSONArray && payload !is Map<*, *> && payload !is List<*>) {
            return null
        }
        val retry = retryAfterFrom(payload, 0)
        val texts = mutableListOf<String>()
        collectStrings(payload, texts, 0)
        if (texts.isEmpty()) return null
        return classify(texts.joinToString("\n"), status, retry)
    }

    /** Parses one JSON event or error body and classifies its text fields. */
    fun classifyJson(raw: String, status: Int? = null): Wall? {
        if (raw.isBlank() || raw.length > MAX_JSON_CHARS) return null
        val parsed = try {
            JSONTokener(raw.trim()).nextValue()
        } catch (_: Exception) {
            return null
        }
        return classifyResponse(parsed, status)
    }

    private fun retryAfterFrom(node: Any?, depth: Int): Long? {
        if (node == null || depth > MAX_DEPTH) return null
        return when (node) {
            is JSONArray -> {
                for (index in 0 until node.length()) {
                    retryAfterFrom(node.opt(index), depth + 1)?.let { return it }
                }
                null
            }
            is JSONObject -> {
                fromMap(node.keys().asSequence().associateWith { node.opt(it) }, depth)
            }
            is Map<*, *> -> fromMap(node, depth)
            is List<*> -> {
                for (item in node) {
                    retryAfterFrom(item, depth + 1)?.let { return it }
                }
                null
            }
            else -> null
        }
    }

    private fun fromMap(values: Map<*, *>, depth: Int): Long? {
        val byKey = values.entries.associate { it.key?.toString() to it.value }
        for (key in listOf("retryAfterMs", "retry_after_ms", "retryAfter", "retry_after")) {
            val raw = byKey[key]
            if (raw is Number) {
                var value = raw.toLong()
                if (key == "retryAfter" || key == "retry_after") {
                    if (value in 1 until 86_400L) value *= 1_000L
                }
                if (value > 0) return value
            }
        }
        for (value in values.values) {
            retryAfterFrom(value, depth + 1)?.let { return it }
        }
        return null
    }

    private fun collectStrings(node: Any?, output: MutableList<String>, depth: Int) {
        if (node == null || depth > MAX_DEPTH) return
        when (node) {
            is String -> output.add(node)
            is JSONObject -> {
                val keys = node.keys()
                while (keys.hasNext()) collectStrings(node.opt(keys.next()), output, depth + 1)
            }
            is JSONArray -> {
                for (index in 0 until node.length()) collectStrings(node.opt(index), output, depth + 1)
            }
            is Map<*, *> -> {
                for (value in node.values) collectStrings(value, output, depth + 1)
            }
            is List<*> -> {
                for (value in node) collectStrings(value, output, depth + 1)
            }
        }
    }
}
