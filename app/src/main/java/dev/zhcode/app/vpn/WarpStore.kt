package dev.zhcode.app.vpn

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

data class WarpStoreData(
    val current: WarpIdentity? = null,
    val pendingDelete: List<WarpIdentity> = emptyList(),
)

/** Storage boundary for the encrypted WARP identity store. */
interface WarpPersistence {
    fun load(): WarpStoreData
    fun save(value: WarpStoreData)
}

/** Encrypted persistence for the active WARP identity and retirements awaiting cleanup. */
class WarpStore(context: Context) : WarpPersistence {
    private val file = SecureConfig(context, "warp.enc", "zh-warp")

    override fun load(): WarpStoreData {
        val raw = runCatching { file.loadOrNull() }.getOrNull() ?: return WarpStoreData()
        return runCatching {
            val root = JSONObject(raw)
            val current = root.optJSONObject("current")?.let { WarpIdentity.fromJson(it) }
            val pendingArray = root.optJSONArray("pending_delete")
            val pending = if (pendingArray == null) emptyList() else
                (0 until minOf(pendingArray.length(), MAX_PENDING))
                    .mapNotNull { index ->
                        pendingArray.optJSONObject(index)?.let { item ->
                            runCatching { WarpIdentity.fromJson(item) }.getOrNull()
                        }
                    }
                    .distinctBy { it.id }
                    .take(MAX_PENDING)
            WarpStoreData(current, pending)
        }.getOrElse { WarpStoreData() }
    }

    override fun save(value: WarpStoreData) {
        val root = JSONObject()
        value.current?.let { root.put("current", it.toJson()) }
        val pending = JSONArray()
        value.pendingDelete.distinctBy { it.id }.takeLast(MAX_PENDING).forEach { pending.put(it.toJson()) }
        root.put("pending_delete", pending)
        file.save(root.toString())
    }

    companion object {
        const val MAX_PENDING = 8
    }
}
