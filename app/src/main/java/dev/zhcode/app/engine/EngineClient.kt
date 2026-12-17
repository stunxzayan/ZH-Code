package dev.zhcode.app.engine

import java.util.Base64
import java.net.HttpURLConnection
import java.net.Proxy
import java.net.URL
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

object EngineClient {
    fun authorization(token: String): String = "Basic " + Base64.getEncoder().encodeToString("opencode:$token".toByteArray())

    suspend fun request(token: String, path: String, method: String = "GET", body: ByteArray? = null,
                        limit: Int = 2 * 1024 * 1024): JSONObject = withContext(Dispatchers.IO) {
        require(path.startsWith("/api/") && EngineEndpoint.isLocal(EngineEndpoint.ORIGIN + path))
        val connection = (URL(EngineEndpoint.ORIGIN + path).openConnection(Proxy.NO_PROXY) as HttpURLConnection).apply {
            connectTimeout = 3000
            readTimeout = 30_000
            instanceFollowRedirects = false
            requestMethod = method
            setRequestProperty("Authorization", authorization(token))
            setRequestProperty("Accept", "application/json")
            if (body != null) {
                doOutput = true
                setRequestProperty("Content-Type", "application/json")
                setFixedLengthStreamingMode(body.size)
            }
        }
        try {
            if (body != null) connection.outputStream.use { it.write(body) }
            val code = connection.responseCode
            check(code in 200..299) {
                when (code) {
                    401, 403 -> "The engine rejected the device token."
                    409 -> "This session already exists. The existing session was kept."
                    else -> "The engine returned HTTP $code."
                }
            }
            JSONObject(connection.inputStream.use { it.readBounded(limit).toString(Charsets.UTF_8) })
        } finally { connection.disconnect() }
    }

    suspend fun browserUrl(token: String): String {
        val code = request(token, "/api/pair", "POST", "{}".toByteArray()).getString("code")
        require(code.matches(Regex("[A-Za-z0-9_-]{4,256}"))) { "Unexpected pairing response" }
        return "${EngineEndpoint.ORIGIN}/auth/connect/$code"
    }

    suspend fun health(token: String): EngineHealth = withContext(Dispatchers.IO) {
        try {
            val connection = (URL("${EngineEndpoint.ORIGIN}/api/info").openConnection(Proxy.NO_PROXY) as HttpURLConnection).apply {
                connectTimeout = 1500
                readTimeout = 2500
                instanceFollowRedirects = false
                setRequestProperty("Authorization", authorization(token))
            }
            try {
                val code = connection.responseCode
                val body = if (code == 200) connection.inputStream.use { it.readBounded(65536).toString(Charsets.UTF_8) } else ""
                engineHealth(code, body)
            } finally { connection.disconnect() }
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { EngineHealth.UNAVAILABLE }
    }
}
