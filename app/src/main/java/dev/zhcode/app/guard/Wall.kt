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
        Rule("provider.free-limit", WallKind.FREE),
        Rule("free usage limit reached", WallKind.FREE),
        Rule("freeusagelimiterror", WallKind.FREE),
        Rule("provider.go-limit", WallKind.GO),
        Rule("gousagelimiterror", WallKind.GO),
        Rule("provider.workspace-limit", WallKind.WORKSPACE),
        Rule("workspace usage limit reached", WallKind.WORKSPACE),
        Rule("provider.model-budget-limit", WallKind.BUDGET, perModel = true),
        Rule("you've reached the spend limit for this model", WallKind.BUDGET, perModel = true),
        Rule("provider.budget-limit", WallKind.BUDGET),
        Rule("budgetlimiterror", WallKind.BUDGET),
        Rule("provider.rate-limit", WallKind.RATE),
        Rule("ratelimiterror", WallKind.RATE),
        Rule("rate limit", WallKind.RATE),
        Rule("provider.chatgpt-limit", WallKind.CHATGPT),
        Rule("provider.quota", WallKind.OTHER),
        Rule("requires more credits", WallKind.OTHER),
        Rule("can only afford", WallKind.OTHER),
        Rule("settings/credits", WallKind.OTHER),
        Rule("chatgpt", WallKind.CHATGPT),
    )

    private val hintWords = listOf("usage limit", "rate limit", "quota", "spend limit", "credits")
    private val coverageModels = Regex("\"coverage\"\\s*:\\s*\"models\"")
    private const val MAX_JSON_CHARS = 1_048_576
    private const val MAX_DEPTH = 24

    fun classify(text: String?, status: Int? = null, retryAfterMs: Long? = null): Wall? {
        if (text.isNullOrBlank()) return null
        val lowered = text.lowercase(Locale.ROOT)
        val hit = rules.firstOrNull { lowered.contains(it.needle) }
        if (hit != null) {
            val perModel = hit.perModel ||
                (hit.kind == WallKind.BUDGET && coverageModels.containsMatchIn(lowered))
            return Wall(hit.kind, text.take(300), status, retryAfterMs, perModel)
        }
        if (hintWords.any { lowered.contains(it) }) {
            return Wall(WallKind.OTHER, text.take(300), status, retryAfterMs)
        }
        return null
    }

    /**
     * Classifies a decoded error payload, accepting nested JSON object/list
     * shapes. The reference app checks a structured `response.body` string
     * before the typed error because provider adapters sometimes wrap a
     * `FreeUsageLimitError`/`BudgetLimitError`/`GoUsageLimitError` body inside
     * a generic `provider.quota` error. Spidering is bounded so malformed
     * local engine events cannot recurse without limit.
     */
    fun classifyResponse(payload: Any?, status: Int? = null): Wall? {
        if (payload is String) return classify(payload, status)
        if (payload !is JSONObject && payload !is JSONArray && payload !is Map<*, *> && payload !is List<*>) {
            return null
        }
        val retry = retryAfterFrom(payload, 0)
        bodyWall(payload, status, retry)?.let { return it }
        typedWall(payload, status, retry)?.let { return it }
        val texts = mutableListOf<String>()
        collectStrings(payload, texts, 0)
        if (texts.isEmpty()) return null
        return classify(texts.joinToString("\n"), status, retry)
    }

    /** Provider-adapter error bodies take precedence over the wrapper type. */
    private fun bodyWall(payload: Any?, status: Int?, retry: Long?): Wall? {
        val bodies = mutableListOf<String>()
        collectKeyStrings(payload, "body", bodies, 0)
        if (bodies.isEmpty()) return null
        val body = bodies.joinToString("\n")
        val lowered = body.lowercase(Locale.ROOT)
        val message = messageFrom(payload)?.takeIf { it.isNotBlank() } ?: body
        return when {
            lowered.contains("freeusagelimiterror") ->
                Wall(WallKind.FREE, message.take(300), status, retry)
            lowered.contains("budgetlimiterror") ->
                Wall(
                    WallKind.BUDGET,
                    message.take(300),
                    status,
                    retry,
                    coverageModels.containsMatchIn(lowered),
                )
            lowered.contains("gousagelimiterror") ->
                Wall(WallKind.GO, message.take(300), status, retry)
            else -> null
        }
    }

    /** Typed engine errors, mirroring the reference app's switch. */
    private fun typedWall(payload: Any?, status: Int?, retry: Long?): Wall? {
        val types = mutableListOf<String>()
        collectKeyStrings(payload, "type", types, 0)
        if (types.isEmpty()) return null
        val message = messageFrom(payload).orEmpty()
        for (type in types) {
            when (type) {
                "provider.free-limit" -> return Wall(WallKind.FREE, message.ifBlank { type }.take(300), status, retry)
                "provider.go-limit" -> return Wall(WallKind.GO, message.ifBlank { type }.take(300), status, retry)
                "provider.budget-limit" -> return Wall(WallKind.BUDGET, message.ifBlank { type }.take(300), status, retry)
                "provider.model-budget-limit" -> return Wall(
                    WallKind.BUDGET,
                    message.ifBlank { type }.take(300),
                    status,
                    retry,
                    perModel = true,
                )
                "provider.rate-limit" -> return Wall(WallKind.RATE, message.ifBlank { type }.take(300), status, retry)
                "provider.chatgpt-limit" -> return Wall(WallKind.CHATGPT, message.ifBlank { type }.take(300), status, retry)
                "provider.workspace-limit" -> return Wall(
                    WallKind.WORKSPACE,
                    message.ifBlank { type }.take(300),
                    status,
                    retry,
                )
                "provider.quota" -> {
                    // A generic quota wrapper is a wall, but it is not proven
                    // address-scoped. Narrow it when the message carries a
                    // recognizable limit, otherwise pause without rotating.
                    return narrowByText(message, status, retry)
                        ?: Wall(WallKind.OTHER, message.ifBlank { type }.take(300), status, retry)
                }
            }
        }
        return null
    }

    private fun narrowByText(message: String, status: Int?, retry: Long?): Wall? {
        if (message.isBlank()) return null
        val lowered = message.lowercase(Locale.ROOT)
        return when {
            lowered.contains("free usage limit reached") || lowered.contains("freeusagelimiterror") ->
                Wall(WallKind.FREE, message.take(300), status, retry)
            lowered.contains("workspace usage limit reached") || lowered.contains("budgetlimiterror") ->
                Wall(WallKind.BUDGET, message.take(300), status, retry)
            lowered.contains("you've reached the spend limit for this model") ->
                Wall(WallKind.BUDGET, message.take(300), status, retry, perModel = true)
            lowered.contains("gousagelimiterror") ->
                Wall(WallKind.GO, message.take(300), status, retry)
            lowered.contains("requires more credits") ||
                lowered.contains("can only afford") ||
                lowered.contains("settings/credits") ->
                Wall(WallKind.OTHER, message.take(300), status, retry)
            else -> null
        }
    }

    private fun messageFrom(payload: Any?): String? {
        val messages = mutableListOf<String>()
        collectKeyStrings(payload, "message", messages, 0)
        return messages.firstOrNull { it.isNotBlank() }
    }

    private fun collectKeyStrings(node: Any?, key: String, output: MutableList<String>, depth: Int) {
        if (node == null || depth > MAX_DEPTH) return
        when (node) {
            is JSONObject -> {
                val keys = node.keys()
                while (keys.hasNext()) {
                    val name = keys.next()
                    val value = node.opt(name)
                    if (name == key && value is String) output.add(value)
                    else collectKeyStrings(value, key, output, depth + 1)
                }
            }
            is JSONArray -> {
                for (index in 0 until node.length()) {
                    collectKeyStrings(node.opt(index), key, output, depth + 1)
                }
            }
            is Map<*, *> -> {
                for ((name, value) in node) {
                    if (name?.toString() == key && value is String) output.add(value)
                    else collectKeyStrings(value, key, output, depth + 1)
                }
            }
            is List<*> -> {
                for (value in node) collectKeyStrings(value, key, output, depth + 1)
            }
        }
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
