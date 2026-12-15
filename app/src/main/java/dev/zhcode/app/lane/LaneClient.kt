package dev.zhcode.app.lane

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/** Snapshot of the Termux-side lane status document (`GET /__zh/status`). */
data class LaneStatus(
    val ok: Boolean,
    val mode: String,
    val strict: Boolean,
    val uptimeSeconds: Long,
    val connections: Long,
) {
    companion object {
        fun parse(raw: String): LaneStatus? = runCatching {
            val json = JSONObject(raw)
            LaneStatus(
                ok = json.optBoolean("ok", false),
                mode = json.optString("mode", "unknown"),
                strict = json.optBoolean("strict", false),
                uptimeSeconds = json.optLong("uptime_s", 0L),
                connections = json.optLong("connections", 0L),
            )
        }.getOrNull()
    }
}

/** Reads the lane and the local engine over loopback only. */
object LaneClient {
    const val LANE_PORT = 41988
    const val ENGINE_PORT = 4096

    suspend fun laneStatus(port: Int = LANE_PORT): LaneStatus? = withContext(Dispatchers.IO) {
        runCatching {
            val conn = (URL("http://127.0.0.1:$port/__zh/status").openConnection() as HttpURLConnection).apply {
                connectTimeout = 1500
                readTimeout = 2500
            }
            try {
                if (conn.responseCode != 200) return@runCatching null
                LaneStatus.parse(conn.inputStream.bufferedReader().use { it.readText() })
            } finally {
                conn.disconnect()
            }
        }.getOrNull()
    }

    suspend fun engineAnswers(port: Int = ENGINE_PORT): Boolean = withContext(Dispatchers.IO) {
        runCatching {
            val conn = (URL("http://127.0.0.1:$port/api/agent").openConnection() as HttpURLConnection).apply {
                connectTimeout = 1500
                readTimeout = 3000
            }
            try {
                val code = conn.responseCode
                code == 200 || code == 401 || code == 403
            } finally {
                conn.disconnect()
            }
        }.getOrDefault(false)
    }
}
