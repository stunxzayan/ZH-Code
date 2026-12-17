package dev.zhcode.app.lane

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.Proxy
import kotlinx.coroutines.CancellationException
import dev.zhcode.app.engine.readBounded

/** Snapshot of the Termux-side lane status document (`GET /__zh/status`). */
data class LaneStatus(
    val ok: Boolean,
    val mode: String,
    val strict: Boolean,
    val uptimeSeconds: Long,
    val connections: Long,
    val paused: Boolean,
    val active: Long,
    val errors: Long,
    val hostStage: String,
    val downloadedBytes: Long,
    val downloadTotal: Long,
    val tunnelVerified: Boolean,
) {
    companion object {
        fun parse(raw: String): LaneStatus? = runCatching {
            val json = JSONObject(raw)
            require(json.optString("name") == "zh_lane")
            LaneStatus(
                ok = json.optBoolean("ok", false),
                mode = json.optString("mode", "unknown"),
                strict = json.optBoolean("strict", false),
                uptimeSeconds = json.optLong("uptime_s", 0L),
                connections = json.optLong("connections", 0L),
                paused = json.optBoolean("paused", false),
                active = json.optLong("active", 0L),
                errors = json.optLong("errors", 0L),
                hostStage = json.optString("host_stage", ""),
                downloadedBytes = json.optLong("downloaded_bytes", 0L),
                downloadTotal = json.optLong("download_total", 0L),
                tunnelVerified = json.optBoolean("tunnel_verified", false),
            )
        }.getOrNull()
    }
}

/** Reads the lane and the local engine over loopback only. */
object LaneClient {
    const val LANE_PORT = 41989

    suspend fun laneStatus(port: Int = LANE_PORT): LaneStatus? = withContext(Dispatchers.IO) {
        runCatching {
            val conn = (URL("http://127.0.0.1:$port/__zh/status").openConnection(Proxy.NO_PROXY) as HttpURLConnection).apply {
                connectTimeout = 1500
                readTimeout = 2500
                instanceFollowRedirects = false
            }
            try {
                if (conn.responseCode != 200) return@runCatching null
                LaneStatus.parse(conn.inputStream.use { it.readBounded(16384).toString(Charsets.UTF_8) })
            } finally {
                conn.disconnect()
            }
        }.getOrElse { if (it is CancellationException) throw it; null }
    }
}
