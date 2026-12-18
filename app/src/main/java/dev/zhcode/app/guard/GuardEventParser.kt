package dev.zhcode.app.guard

import dev.zhcode.app.engine.SseFrame
import org.json.JSONObject

/** A provider wall found in one engine event frame. */
data class GuardWallEvent(
    val wall: Wall,
    val eventType: String,
    val eventId: String? = null,
    val sessionId: String? = null,
    val assistantMessageId: String? = null,
    val createdAtMs: Long? = null,
)

/** Extracts wall/limit events from the engine's real 2.4.1 SSE event shapes. */
object GuardEventParser {
    private const val MAX_JSON_CHARS = 1_048_576
    private val EVENT_TYPES = setOf(
        "session.step.failed",
        "session.execution.failed",
        "session.retry.scheduled",
        "session.compaction.failed",
        "session.error",
        "message.error",
        "session.step.ended",
    )
    private val TARGET_TYPE = Regex(
        "\"type\"\\s*:\\s*\"(?:session\\.(?:step\\.failed|execution\\.failed|retry\\.scheduled|compaction\\.failed|error|step\\.ended)|message\\.error)\"",
    )
    private val SESSION_ID = Regex("ses[A-Za-z0-9_-]{1,128}")
    private val MESSAGE_ID = Regex("msg[A-Za-z0-9_-]{1,128}")
    private val EVENT_ID = Regex("[A-Za-z0-9_-]{1,128}")

    fun parseFrame(frame: SseFrame): GuardWallEvent? {
        if (frame.data.length > MAX_JSON_CHARS) return null
        val fallback = frame.event?.takeIf { it in EVENT_TYPES }
        if (fallback == null && !TARGET_TYPE.containsMatchIn(frame.data)) return null
        return parseData(frame.data, fallback)
    }

    fun parseData(raw: String, fallbackType: String? = null): GuardWallEvent? {
        if (raw.isBlank() || raw.length > MAX_JSON_CHARS) return null
        val root = runCatching { JSONObject(raw) }.getOrNull() ?: return null
        val eventType = (root.opt("type") as? String) ?: fallbackType
        if (eventType == null || eventType !in EVENT_TYPES) return null
        val data = root.optJSONObject("data")
        val properties = root.optJSONObject("properties")
        val propertiesData = properties?.optJSONObject("data")
        val error = firstError(
            data?.opt("error"),
            root.opt("error"),
            properties?.opt("error"),
            propertiesData?.opt("error"),
        )
        val errorObject = error as? JSONObject
        if (eventType == "session.step.ended") {
            val finish = stringAt(data, "finish").orEmpty()
            if (finish != "error" && error == null) return null
        }
        val payload: Any = error
            ?: data
            ?: propertiesData
            ?: properties
            ?: root
        val status = statusFrom(errorObject)
            ?: statusFrom(data)
            ?: statusFrom(propertiesData)
            ?: statusFrom(root)
        val wall = WallParser.classifyResponse(payload, status) ?: return null
        val sessionId = sessionFrom(data) ?: sessionFrom(root) ?: sessionFrom(properties)
            ?: root.optJSONObject("durable")?.let { stringAt(it, "aggregateID") }
                ?.takeIf { SESSION_ID.matches(it) }
        val assistantMessageId = (
            stringAt(data, "assistantMessageID")
                ?: stringAt(propertiesData, "assistantMessageID")
                ?: stringAt(root, "assistantMessageID")
            )?.takeIf { MESSAGE_ID.matches(it) }
        val eventId = stringAt(root, "id")?.takeIf { EVENT_ID.matches(it) }
        val created = root.optLong("created", 0L).takeIf { it > 0L }
        return GuardWallEvent(
            wall = wall,
            eventType = eventType,
            eventId = eventId,
            sessionId = sessionId,
            assistantMessageId = assistantMessageId,
            createdAtMs = created,
        )
    }

    private fun firstError(vararg values: Any?): Any? = values.firstOrNull { value ->
        value is JSONObject || (value is String && value.isNotBlank())
    }

    private fun stringAt(value: JSONObject?, key: String): String? = value?.opt(key) as? String

    private fun sessionFrom(value: JSONObject?): String? {
        if (value == null) return null
        val properties = value.optJSONObject("properties")
        val candidates = listOf(
            value,
            value.optJSONObject("data"),
            properties,
            properties?.optJSONObject("data"),
        )
        for (candidate in candidates) {
            if (candidate == null) continue
            val raw = stringAt(candidate, "sessionID")?.takeIf { it.isNotBlank() }
                ?: stringAt(candidate, "sessionId")
                ?: continue
            if (SESSION_ID.matches(raw)) return raw
        }
        return null
    }

    private fun statusFrom(value: JSONObject?): Int? {
        if (value == null || !value.has("status")) return null
        val status = value.optInt("status", -1)
        return status.takeIf { it in 100..599 }
    }
}
