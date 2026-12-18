package dev.zhcode.app.guard

import org.json.JSONObject

/**
 * Reads the newest user message from an engine message page. Only plain text
 * prompts are eligible for automatic replay; attachments, agent/skill choices
 * and metadata are never reconstructed or guessed.
 */
object PromptHistory {
    const val MAX_RESPONSE_CHARS = 2 * 1024 * 1024
    private const val MAX_SCAN = 32

    fun latestTextPrompt(raw: String): String? {
        if (raw.isBlank() || raw.length > MAX_RESPONSE_CHARS) return null
        val root = runCatching { JSONObject(raw) }.getOrNull() ?: return null
        val data = root.optJSONArray("data") ?: return null
        for (index in 0 until minOf(data.length(), MAX_SCAN)) {
            val message = data.optJSONObject(index) ?: return null
            val type = message.opt("type") as? String ?: return null
            if (type != "user") continue
            if (hasAttachments(message)) return null
            val text = message.opt("text") as? String ?: return null
            if (text.isBlank() || text.length > ResumeQueue.MAX_PROMPT_CHARS) return null
            return text
        }
        return null
    }

    private fun hasAttachments(message: JSONObject): Boolean {
        for (key in ATTACHMENT_KEYS) {
            if (!message.has(key)) continue
            // Any present key must be an empty array to prove there is no
            // attachment. Missing, non-array, null and non-empty all fail closed.
            val entries = message.optJSONArray(key) ?: return true
            if (entries.length() > 0) return true
        }
        return false
    }

    private val ATTACHMENT_KEYS = listOf("files", "agents", "skills")
}
