package dev.zhcode.app.engine

import java.util.Base64
import java.net.HttpURLConnection
import java.net.Proxy
import java.net.URL
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

class EngineRequestException(val code: Int, message: String) : Exception(message)

object EngineClient {
    fun authorization(token: String): String = "Basic " + Base64.getEncoder().encodeToString("opencode:$token".toByteArray())

    suspend fun request(token: String, path: String, method: String = "GET", body: ByteArray? = null,
                        limit: Int = 2 * 1024 * 1024, readTimeoutMs: Int = 30_000): JSONObject = withContext(Dispatchers.IO) {
        require(path.startsWith("/api/") && EngineEndpoint.isLocal(EngineEndpoint.ORIGIN + path))
        require(readTimeoutMs in 1_000..120_000) { "Invalid engine read timeout" }
        require(limit in 1..32 * 1024 * 1024) { "Invalid engine response limit" }
        val connection = (URL(EngineEndpoint.ORIGIN + path).openConnection(Proxy.NO_PROXY) as HttpURLConnection).apply {
            connectTimeout = 3000
            readTimeout = readTimeoutMs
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
            if (code !in 200..299) {
                runCatching { connection.errorStream?.use { it.readBounded(2_048) } }
                val message = when (code) {
                    401, 403 -> "The engine rejected the device token."
                    409 -> "This session already exists. The existing session was kept."
                    else -> "The engine returned HTTP $code."
                }
                throw EngineRequestException(code, message)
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
