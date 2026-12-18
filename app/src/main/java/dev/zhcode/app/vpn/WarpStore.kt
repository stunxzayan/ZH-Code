package dev.zhcode.app.vpn

import android.content.Context

/** Encrypted persistence for the active WARP identity, spare pool and retirements. */
class WarpStore(context: Context) : WarpPersistence {
    private val file = SecureConfig(context, "warp.enc", "zh-warp")

    override fun load(): WarpStoreData {
        val raw = runCatching { file.loadOrNull() }.getOrNull() ?: return WarpStoreData()
        return runCatching { WarpStoreCodec.decode(raw) }.getOrElse { WarpStoreData() }
    }

    override fun save(value: WarpStoreData) {
        file.save(WarpStoreCodec.encode(value))
    }

    companion object {
        const val MAX_PENDING = 8
        const val MAX_SPARES = 2
    }
}
