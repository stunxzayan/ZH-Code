package dev.zhcode.app.engine

import android.content.Context
import java.security.SecureRandom

object DeviceIdentity {
    @Synchronized
    fun token(context: Context): String {
        val preferences = context.getSharedPreferences("device_identity", Context.MODE_PRIVATE)
        preferences.getString("token", null)?.let { if (it.matches(Regex("[a-f0-9]{64}"))) return it }
        val bytes = ByteArray(32).also { SecureRandom().nextBytes(it) }
        val token = bytes.joinToString("") { "%02x".format(it.toInt() and 255) }
        check(preferences.edit().putString("token", token).commit()) { "Could not save device identity" }
        return token
    }
}
