package dev.zhcode.app.lane

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.Proxy
import kotlinx.coroutines.CancellationException
import dev.zhcode.app.engine.readBounded
import dev.zhcode.app.guard.Ipv6Text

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
    val proofAt: Long = 0L,
    val proofSource: String? = null,
) {
    /** The status request itself is accepted before the snapshot is built. */
    val busyConnections: Long get() = (active - 1L).coerceAtLeast(0L)

    companion object {
        private const val MAX_EPOCH_SECONDS = 9_999_999_999L

        fun parse(raw: String): LaneStatus? = runCatching {
            val json = JSONObject(raw)
            require(json.optString("name") == "zh_lane")
            val mode = json.optString("mode", "unknown")
            val rawProofAt = json.opt("proof_at") as? Number
            val proofAt = rawProofAt?.toLong()
                ?.takeIf { it in 1L..MAX_EPOCH_SECONDS && rawProofAt.toDouble() == it.toDouble() } ?: 0L
            val proofSource = (json.opt("proof_source") as? String)
                ?.let(Ipv6Text::normalize)
            val verified = json.optBoolean("tunnel_verified", false) &&
                mode == "warp" && proofAt > 0L && proofSource != null
            LaneStatus(
                ok = json.optBoolean("ok", false),
                mode = mode,
                strict = json.optBoolean("strict", false),
                uptimeSeconds = json.optLong("uptime_s", 0L),
                connections = json.optLong("connections", 0L),
                paused = json.optBoolean("paused", false),
                active = json.optLong("active", 0L),
                errors = json.optLong("errors", 0L),
                hostStage = json.optString("host_stage", ""),
                downloadedBytes = json.optLong("downloaded_bytes", 0L),
                downloadTotal = json.optLong("download_total", 0L),
                tunnelVerified = verified,
                proofAt = if (verified) proofAt else 0L,
                proofSource = if (verified) proofSource else null,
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
