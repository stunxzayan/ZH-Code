package dev.zhcode.app.vpn

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** WireGuard keys and registration tokens stay in app-private storage, encrypted by Android Keystore. */
class SecureConfig(
    context: Context,
    fileName: String = "tunnel.enc",
    private val alias: String = "zh-tunnel",
) {
    init {
        require(fileName.matches(Regex("[a-z0-9._-]{1,40}"))) { "Invalid secure file name" }
        require(alias.matches(Regex("[a-z0-9._-]{1,40}"))) { "Invalid secure key alias" }
    }
    private val file = AtomicFile(File(context.filesDir, fileName))
    fun exists() = file.baseFile.exists()
    fun delete() { file.delete() }
    fun loadOrNull(): String? = if (exists()) load() else null
    private fun key(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(alias, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
        }.generateKey()
    }
    fun save(value: String) {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, key()) }
        val output = file.startWrite()
        try {
            output.write(cipher.iv.size)
            output.write(cipher.iv)
            output.write(cipher.doFinal(value.toByteArray()))
            file.finishWrite(output)
        } catch (error: Exception) { file.failWrite(output); throw error }
    }
    fun load(): String = file.openRead().use { input ->
        val size = input.read()
        require(size == 12) { "Invalid encrypted tunnel config" }
        val iv = ByteArray(size)
        java.io.DataInputStream(input).readFully(iv)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, iv)) }
        cipher.doFinal(input.readBytes()).toString(Charsets.UTF_8)
    }
}
