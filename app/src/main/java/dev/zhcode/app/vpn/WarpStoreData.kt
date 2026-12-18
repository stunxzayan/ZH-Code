package dev.zhcode.app.vpn

import org.json.JSONArray
import org.json.JSONObject

data class WarpStoreData(
    val current: WarpIdentity? = null,
    val pendingDelete: List<WarpIdentity> = emptyList(),
    val spares: List<WarpIdentity> = emptyList(),
    val burns: List<WarpBurn> = emptyList(),
)

/** Storage boundary for the encrypted WARP identity store. */
interface WarpPersistence {
    fun load(): WarpStoreData
    fun save(value: WarpStoreData)
}

/** JSON layout for the encrypted WARP identity, spare pool and burn book. */
internal object WarpStoreCodec {
    fun encode(value: WarpStoreData): String {
        val root = JSONObject()
        value.current?.let { root.put("current", it.toJson()) }
        val pending = JSONArray()
        value.pendingDelete.distinctBy { it.id }.takeLast(WarpStore.MAX_PENDING).forEach { pending.put(it.toJson()) }
        root.put("pending_delete", pending)
        val spares = JSONArray()
        value.spares.distinctBy { it.id }.takeLast(WarpStore.MAX_SPARES).forEach { spares.put(it.toJson()) }
        root.put("spares", spares)
        val burns = JSONArray()
        value.burns.takeLast(WarpAddressBook.MAX_BURNS).forEach { burn ->
            burns.put(
                JSONObject()
                    .put("ipv6", burn.ipv6)
                    .put("prefix64", burn.prefix64)
                    .put("at_ms", burn.atMs),
            )
        }
        root.put("burns", burns)
        return root.toString()
    }

    fun decode(raw: String): WarpStoreData {
        val root = runCatching { JSONObject(raw) }.getOrNull() ?: return WarpStoreData()
        val current = root.optJSONObject("current")?.let { item ->
            runCatching { WarpIdentity.fromJson(item) }.getOrNull()
        }
        val pending = identities(root.optJSONArray("pending_delete"), WarpStore.MAX_PENDING * 4)
            .takeLast(WarpStore.MAX_PENDING)
        val spares = identities(root.optJSONArray("spares"), WarpStore.MAX_SPARES * 4)
            .distinctBy { it.id }
            .takeLast(WarpStore.MAX_SPARES)
        val burns = burns(root.optJSONArray("burns"))
        return WarpStoreData(current, pending, spares, burns)
    }

    private fun identities(array: JSONArray?, scanLimit: Int): List<WarpIdentity> {
        if (array == null) return emptyList()
        val count = minOf(array.length(), scanLimit)
        return (0 until count).mapNotNull { index ->
            array.optJSONObject(index)?.let { item ->
                runCatching { WarpIdentity.fromJson(item) }.getOrNull()
            }
        }.distinctBy { it.id }
    }

    private fun burns(array: JSONArray?): List<WarpBurn> {
        if (array == null) return emptyList()
        val count = minOf(array.length(), WarpAddressBook.MAX_BURNS * 2)
        return (0 until count).mapNotNull { index ->
            val item = array.optJSONObject(index) ?: return@mapNotNull null
            val ipv6 = WarpAddressBook.normalize(item.optString("ipv6")) ?: return@mapNotNull null
            val prefix = WarpAddressBook.prefix64(ipv6) ?: return@mapNotNull null
            if (item.optString("prefix64") != prefix) return@mapNotNull null
            val rawAt = item.opt("at_ms") as? Number ?: return@mapNotNull null
            val atMs = rawAt.toLong()
            if (rawAt.toDouble() != atMs.toDouble() || atMs < 0L) return@mapNotNull null
            WarpBurn(ipv6, prefix, atMs)
        }.takeLast(WarpAddressBook.MAX_BURNS)
    }
}
