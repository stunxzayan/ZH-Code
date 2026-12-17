package dev.zhcode.app.engine

import java.net.URI

object EngineEndpoint {
    const val VERSION = "2.4.1"
    const val PORT = 4097
    const val ORIGIN = "http://127.0.0.1:4097"

    fun isLocal(url: String): Boolean = runCatching {
        val uri = URI(url)
        uri.scheme == "http" && uri.host == "127.0.0.1" && uri.port == PORT && uri.rawUserInfo == null
    }.getOrDefault(false)
}

enum class EngineHealth(val label: String) {
    READY("Connected"), UNAUTHORIZED("Device token rejected"),
    UNAVAILABLE("Not connected"), INCOMPATIBLE("Unexpected server response"),
}

fun engineHealth(code: Int, body: String): EngineHealth = when (code) {
    401, 403 -> EngineHealth.UNAUTHORIZED
    200 -> {
        val json = runCatching { org.json.JSONObject(body) }.getOrNull()
        if (json?.optString("version") == EngineEndpoint.VERSION) EngineHealth.READY else EngineHealth.INCOMPATIBLE
    }
    else -> EngineHealth.INCOMPATIBLE
}
