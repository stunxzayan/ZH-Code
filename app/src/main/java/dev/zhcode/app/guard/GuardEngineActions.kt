package dev.zhcode.app.guard

import dev.zhcode.app.engine.EngineClient
import dev.zhcode.app.engine.EngineRequestException
import kotlinx.coroutines.CancellationException
import org.json.JSONObject

enum class ResumeOutcome { RESUMED, DROP, RETRY }

/** Loopback engine calls used by the guard; every path is validated before use. */
object GuardEngineActions {
    private const val MAX_PROMPT_RESPONSE = PromptHistory.MAX_RESPONSE_CHARS + 4096
    private const val MAX_INBOX_RESPONSE = 1_048_576

    suspend fun latestPrompt(token: String, sessionId: String): String? {
        require(HELD_SESSION_ID.matches(sessionId)) { "Invalid session id" }
        val response = EngineClient.request(
            token,
            "/api/session/$sessionId/message?type=user&order=desc&limit=8",
            limit = MAX_PROMPT_RESPONSE,
            readTimeoutMs = 8_000,
        )
        return PromptHistory.latestTextPrompt(response.toString())
    }

    suspend fun activeSessions(token: String): Set<String> {
        val response = EngineClient.request(token, "/api/session/active", readTimeoutMs = 5_000)
        return parseActiveSessions(response)
    }

    /**
     * Fail closed on an unexpected active-session document: a malformed entry
     * must not be mistaken for "session is idle" and trigger a replay.
     */
    internal fun parseActiveSessions(response: JSONObject): Set<String> {
        val data = response.optJSONObject("data")
            ?: throw IllegalStateException("Unexpected active session response")
        val sessions = mutableSetOf<String>()
        val keys = data.keys()
        while (keys.hasNext()) {
            val sessionId = keys.next()
            if (!HELD_SESSION_ID.matches(sessionId)) {
                throw IllegalStateException("Unexpected active session id")
            }
            val value = data.optJSONObject(sessionId)
                ?: throw IllegalStateException("Unexpected active session entry")
            if (value.opt("type") as? String != "running") {
                throw IllegalStateException("Unexpected active session state")
            }
            sessions.add(sessionId)
        }
        return sessions
    }

    suspend fun resume(token: String, held: HeldPrompt): ResumeOutcome {
        require(HELD_SESSION_ID.matches(held.sessionId)) { "Invalid session id" }
        val body = JSONObject()
            .put("text", held.prompt)
            .put("resume", true)
            .toString()
            .toByteArray(Charsets.UTF_8)
        return try {
            val response = EngineClient.request(
                token,
                "/api/session/${held.sessionId}/prompt",
                "POST",
                body,
                limit = MAX_INBOX_RESPONSE,
                readTimeoutMs = 15_000,
            )
            if (admitted(response, held.sessionId)) ResumeOutcome.RESUMED else ResumeOutcome.RETRY
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: EngineRequestException) {
            outcomeForStatus(error.code)
        } catch (_: Exception) {
            ResumeOutcome.RETRY
        }
    }

    /** A 200 response is only trusted when it matches Session.Inbox.User. */
    internal fun admitted(response: JSONObject, sessionId: String): Boolean {
        val data = response.optJSONObject("data") ?: return false
        if (data.opt("type") as? String != "user") return false
        if (data.opt("sessionID") as? String != sessionId) return false
        val id = data.opt("id") as? String ?: return false
        if (!MESSAGE_ID.matches(id)) return false
        val time = data.optJSONObject("time") ?: return false
        val created = time.opt("created") as? Number ?: return false
        if (created.toDouble() <= 0.0) return false
        val payload = data.optJSONObject("payload") ?: return false
        val text = payload.opt("text") as? String ?: return false
        if (text.isBlank() || text.length > ResumeQueue.MAX_PROMPT_CHARS) return false
        if (payload.has("files") && payload.optJSONArray("files") == null) return false
        if (payload.has("agents") && payload.optJSONArray("agents") == null) return false
        if (payload.has("skills") && payload.optJSONArray("skills") == null) return false
        if (payload.has("metadata") && payload.optJSONObject("metadata") == null) return false
        val delivery = data.opt("delivery") as? String ?: return false
        if (delivery !in DELIVERIES) return false
        return true
    }

    internal fun outcomeForStatus(code: Int): ResumeOutcome = when {
        code in PERMANENT_FAILURES -> ResumeOutcome.DROP
        code in 400..499 && code !in RETRYABLE_4XX -> ResumeOutcome.DROP
        else -> ResumeOutcome.RETRY
    }

    private val PERMANENT_FAILURES = setOf(400, 404, 409)
    private val RETRYABLE_4XX = setOf(401, 403, 408, 425, 429)
    private val DELIVERIES = setOf("steer", "queue")
    private val MESSAGE_ID = Regex("^msg_[A-Za-z0-9_-]{1,256}$")
}
