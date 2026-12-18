package dev.zhcode.app.engine

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.withContext
import java.io.IOException
import java.net.HttpURLConnection
import java.net.Proxy
import java.net.URL
import java.util.Locale

/** Loopback-only SSE stream of engine events, authenticated with the device token. */
object EngineEventStream {
    suspend fun watch(
        token: String,
        onOpen: () -> Unit = {},
        onFrame: (SseFrame) -> Unit,
    ): Unit = withContext(Dispatchers.IO) {
        require(token.isNotEmpty()) { "Missing device token" }
        val url = EngineEndpoint.ORIGIN + "/api/event"
        require(EngineEndpoint.isLocal(url)) { "Engine events are loopback only" }
        val connection = (URL(url).openConnection(Proxy.NO_PROXY) as HttpURLConnection).apply {
            connectTimeout = 3_000
            readTimeout = 90_000
            instanceFollowRedirects = false
            useCaches = false
            requestMethod = "GET"
            setRequestProperty("Authorization", EngineClient.authorization(token))
            setRequestProperty("Accept", "text/event-stream")
            setRequestProperty("Cache-Control", "no-cache")
        }
        // Closing the socket from the completion handler interrupts a blocked
        // SSE read promptly when the service scope is cancelled.
        val closeOnCancel = coroutineContext[Job]?.invokeOnCompletion { connection.disconnect() }
        try {
            val code = connection.responseCode
            if (code != 200) {
                runCatching { connection.errorStream?.use { it.readBounded(2_048) } }
                throw IOException("Engine event stream returned HTTP $code")
            }
            val contentType = connection.contentType?.lowercase(Locale.ROOT).orEmpty()
            if (!contentType.startsWith("text/event-stream")) {
                throw IOException("Engine event stream returned an unexpected content type")
            }
            onOpen()
            val parser = SseParser(onFrame = onFrame)
            connection.inputStream.use { input ->
                val buffer = ByteArray(8_192)
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    if (count > 0) parser.feed(buffer, 0, count)
                }
                parser.finish()
            }
        } finally {
            closeOnCancel?.dispose()
            connection.disconnect()
        }
    }
}
