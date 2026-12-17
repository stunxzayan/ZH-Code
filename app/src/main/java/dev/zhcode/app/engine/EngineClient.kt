package dev.zhcode.app.engine

import android.util.Base64
import java.net.HttpURLConnection
import java.net.Proxy
import java.net.URL
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

object EngineClient {
    fun authorization(token: String): String = "Basic " + Base64.encodeToString("opencode:$token".toByteArray(), Base64.NO_WRAP)

    suspend fun health(token: String): EngineHealth = withContext(Dispatchers.IO) {
        try {
            val connection = (URL("${EngineEndpoint.ORIGIN}/api/info").openConnection(Proxy.NO_PROXY) as HttpURLConnection).apply {
                connectTimeout = 1500
                readTimeout = 2500
                instanceFollowRedirects = false
                setRequestProperty("Authorization", authorization(token))
            }
            try {
                when (connection.responseCode) {
                    401, 403 -> EngineHealth.UNAUTHORIZED
                    200 -> {
                        val body = connection.inputStream.use { it.readBounded(65536).toString(Charsets.UTF_8) }
                        val json = runCatching { JSONObject(body) }.getOrNull()
                        if (json != null && json.has("version")) EngineHealth.READY else EngineHealth.INCOMPATIBLE
                    }
                    else -> EngineHealth.INCOMPATIBLE
                }
            } finally { connection.disconnect() }
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { EngineHealth.UNAVAILABLE }
    }
}
