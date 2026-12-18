package dev.zhcode.app.engine

import org.json.JSONObject

data class SessionSummary(val id: String, val title: String)
data class SessionPage(val sessions: List<SessionSummary>, val next: String?)

object SessionTransfer {
    const val MAX_BYTES = 32 * 1024 * 1024
    fun validate(raw: String): JSONObject {
        val root = JSONObject(raw)
        val data = root.optJSONObject("data") ?: root
        val info = data.getJSONObject("info")
        require(info.getString("id").matches(Regex("ses[A-Za-z0-9_-]+"))) { "Invalid session identifier" }
        data.getJSONArray("messages")
        // Only transcript fields cross the import boundary, not arbitrary engine options.
        return JSONObject().put("info", info).put("messages", data.getJSONArray("messages"))
    }

    suspend fun list(token: String, cursor: String?): SessionPage {
        val path = "/api/session?limit=20" + if (cursor == null) "" else "&cursor=${java.net.URLEncoder.encode(cursor, "UTF-8")}"
        val response = EngineClient.request(token, path)
        val sessions = response.getJSONArray("data")
        val items = (0 until sessions.length()).map { index ->
            sessions.getJSONObject(index).let { SessionSummary(it.getString("id"), it.optString("title", "Untitled session")) }
        }
        val next = response.optJSONObject("cursor")?.opt("next") as? String
        return SessionPage(items, next)
    }
}
