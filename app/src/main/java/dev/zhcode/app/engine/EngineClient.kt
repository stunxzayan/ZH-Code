package dev.zhcode.app.engine

import java.util.Base64
import java.net.HttpURLConnection
import java.net.Proxy
import java.net.URL
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

object EngineClient {
    fun authorization(token: String): String = "Basic " + Base64.getEncoder().encodeToString("opencode:$token".toByteArray())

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
