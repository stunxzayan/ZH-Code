package dev.zhcode.app.update

import org.json.JSONObject
import java.net.URI
import java.util.Locale

/** Validated update metadata published as `latest.json` on a GitHub release. */
data class UpdateInfo(
    val versionCode: Long,
    val versionName: String,
    val apkUrl: String,
    val sha256: String,
    val sizeBytes: Long,
    val notes: String,
)

data class UpdateCheck(val info: UpdateInfo, val newer: Boolean)

/**
 * Strict parser for the signed-feed metadata. The URL, hash and size are
 * validated before any download starts; nothing here trusts a redirect or an
 * arbitrary host.
 */
object UpdateManifest {
    const val SCHEMA = 1
    const val PACKAGE = "dev.zhcode.app"
    const val REPO = "stunxzayan/ZH-Code"
    const val MAX_BYTES = 65_536
    const val MAX_APK_BYTES = 256L * 1024 * 1024
    const val MIN_APK_BYTES = 1L * 1024 * 1024
    const val MAX_NOTES_CHARS = 4_000

    private val VERSION_NAME = Regex(
        "[0-9]{1,4}(?:\\.[0-9]{1,4}){1,3}(?:-[A-Za-z0-9.-]{1,32})?(?:\\+[A-Za-z0-9.-]{1,32})?",
    )
    private val SHA256 = Regex("[0-9a-f]{64}")
    private val TAG = Regex("[A-Za-z0-9][A-Za-z0-9._+-]{0,63}")
    private val APK_FILE = Regex("zh-code(?:-[A-Za-z0-9][A-Za-z0-9._+-]{0,63})?\\.apk")
    private val CONTROL = Regex("[\\u0000-\\u0008\\u000B\\u000C\\u000E-\\u001F\\u007F]")
    private val URL_PATH_CHARS = Regex("[A-Za-z0-9/._+-]+")

    fun parse(raw: String, currentVersionCode: Long): UpdateCheck? {
        if (raw.length > MAX_BYTES || currentVersionCode < 0L) return null
        val root = runCatching { JSONObject(raw) }.getOrNull() ?: return null
        if (root.optInt("schema", -1) != SCHEMA) return null
        if (root.optString("package") != PACKAGE) return null

        val rawCode = root.opt("version_code") as? Number ?: return null
        val code = rawCode.toLong()
        if (code <= 0L || code > Int.MAX_VALUE.toLong() || rawCode.toDouble() != code.toDouble()) return null

        val name = root.optString("version_name")
        if (!VERSION_NAME.matches(name)) return null

        val apkUrl = validateApkUrl(root.optString("apk_url")) ?: return null
        val sha = root.optString("sha256").lowercase(Locale.ROOT)
        if (!SHA256.matches(sha)) return null

        val rawSize = root.opt("size_bytes") as? Number ?: return null
        val size = rawSize.toLong()
        if (size !in MIN_APK_BYTES..MAX_APK_BYTES || rawSize.toDouble() != size.toDouble()) return null

        val notesValue = root.opt("notes")
        val notes = when (notesValue) {
            null -> ""
            is String -> notesValue
            else -> return null
        }
        if (notes.length > MAX_NOTES_CHARS || CONTROL.containsMatchIn(notes)) return null

        val info = UpdateInfo(
            versionCode = code,
            versionName = name,
            apkUrl = apkUrl,
            sha256 = sha,
            sizeBytes = size,
            notes = notes,
        )
        return UpdateCheck(info, newer = code > currentVersionCode)
    }

    fun validateApkUrl(raw: String): String? {
        if (raw.length !in 1..500) return null
        val uri = runCatching { URI(raw) }.getOrNull() ?: return null
        if (uri.scheme != "https" || uri.host != "github.com" || uri.port != -1) return null
        if (uri.rawUserInfo != null || uri.rawQuery != null || uri.rawFragment != null) return null
        val path = uri.rawPath ?: return null
        if (!URL_PATH_CHARS.matches(path)) return null
        val prefix = "/$REPO/releases/download/"
        if (!path.startsWith(prefix)) return null
        val parts = path.removePrefix(prefix).split('/')
        if (parts.size != 2) return null
        val tag = parts[0]
        val file = parts[1]
        if (!TAG.matches(tag) || tag == "." || tag == ".." || tag.contains("..")) return null
        if (!APK_FILE.matches(file)) return null
        return raw
    }
}
