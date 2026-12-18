package dev.zhcode.app.guard

import android.content.Context
import dev.zhcode.app.vpn.SecureConfig

/** One Android-Keystore encrypted text file usable by any guard store boundary. */
class EncryptedTextStore(
    context: Context,
    fileName: String,
    alias: String,
) : ResumePersistence, LedgerPersistence, PolicyPersistence {
    private val file = SecureConfig(context, fileName, alias)

    override fun load(): String? = runCatching { file.loadOrNull() }.getOrNull()

    override fun save(raw: String?) {
        if (raw == null) file.delete() else file.save(raw)
    }
}
