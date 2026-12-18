package dev.zhcode.app.update

import dev.zhcode.app.engine.readBounded
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.net.HttpURLConnection
import java.net.Proxy
import java.net.URI
import java.net.URL
import java.security.MessageDigest
import java.util.Locale

/**
 * Fetches the pinned GitHub release manifest and downloads the referenced APK
 * only after size and SHA-256 verification. Production requests are restricted
 * to the ZH Code repository and GitHub's release asset hosts; plain HTTP is
 * accepted only for a loopback test server.
 */
object UpdateClient {
    const val MANIFEST_URL =
        "https://github.com/${UpdateManifest.REPO}/releases/latest/download/latest.json"

    private const val MAX_REDIRECTS = 5
    private const val MAX_MANIFEST_BYTES = UpdateManifest.MAX_BYTES
    private const val TIMEOUT_CONNECT_MS = 10_000
    private const val TIMEOUT_READ_MS = 30_000
    private const val USER_AGENT = "zh-code-updater/1"
    private val RELEASE_HOSTS = setOf(
        "github.com",
        "objects.githubusercontent.com",
        "release-assets.githubusercontent.com",
        "github-releases.githubusercontent.com",
    )

    suspend fun check(
        currentVersionCode: Long,
        manifestUrl: String = MANIFEST_URL,
    ): UpdateCheck = withContext(Dispatchers.IO) {
        validateManifestUrl(manifestUrl)
        val raw = fetchText(manifestUrl, MAX_MANIFEST_BYTES)
        UpdateManifest.parse(raw, currentVersionCode)
            ?: throw IllegalStateException("Update manifest is invalid")
    }

    /**
     * Downloads [info] to [destination] and returns the verified file. The
     * temporary `.part` file is removed on any mismatch or cancellation, so a
     * partial or corrupted APK is never left for the installer.
     */
    suspend fun download(
        info: UpdateInfo,
        destination: File,
        sourceUrl: String = info.apkUrl,
    ): File = withContext(Dispatchers.IO) {
        validateDownloadSource(info, sourceUrl)
        val parent = destination.absoluteFile.parentFile
            ?: throw IllegalArgumentException("Update destination has no parent directory")
        if (!parent.exists() && !parent.mkdirs()) {
            throw IllegalStateException("Could not create the update cache directory")
        }
        require(parent.isDirectory) { "Update destination is not a directory" }
        val temporary = File(parent, destination.name + ".part")
        temporary.delete()

        var connection: HttpURLConnection? = null
        try {
            connection = openFollowing(sourceUrl)
            val code = connection.responseCode
            if (code != 200) {
                runCatching {
                    connection.errorStream?.use { it.readBounded(2_048) }
                }
                throw IllegalStateException("Update download failed (HTTP $code)")
            }
            val digest = MessageDigest.getInstance("SHA-256")
            var total = 0L
            connection.inputStream.use { input ->
                temporary.outputStream().use { output ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        total += count
                        if (total > info.sizeBytes || total > UpdateManifest.MAX_APK_BYTES) {
                            throw IllegalStateException("Update download exceeded the expected size")
                        }
                        digest.update(buffer, 0, count)
                        output.write(buffer, 0, count)
                    }
                }
            }
            if (total != info.sizeBytes) {
                throw IllegalStateException(
                    "Update download size mismatch (expected ${info.sizeBytes}, received $total)",
                )
            }
            val actual = hex(digest)
            if (actual != info.sha256) {
                throw IllegalStateException("Update SHA-256 mismatch")
            }
            destination.delete()
            if (!temporary.renameTo(destination)) {
                throw IllegalStateException("Could not finalize the downloaded update")
            }
            destination
        } catch (cancelled: CancellationException) {
            temporary.delete()
            throw cancelled
        } catch (error: Exception) {
            temporary.delete()
            throw error
        } finally {
            connection?.disconnect()
        }
    }

    /**
     * Re-verifies an already-downloaded update file against the manifest's
     * exact size and SHA-256 immediately before handing it to the installer.
     * The cache file is app-private, but a truncated or replaced file must
     * still fail closed.
     */
    fun verifyDownloaded(info: UpdateInfo, file: File): File {
        if (!file.isFile) throw IllegalStateException("Update file is missing")
        if (file.length() != info.sizeBytes) throw IllegalStateException("Update file size mismatch")
        val digest = MessageDigest.getInstance("SHA-256")
        var total = 0L
        file.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                total += count
                if (total > info.sizeBytes) throw IllegalStateException("Update file size mismatch")
                digest.update(buffer, 0, count)
            }
        }
        if (total != info.sizeBytes) throw IllegalStateException("Update file size mismatch")
        if (hex(digest) != info.sha256) throw IllegalStateException("Update SHA-256 mismatch")
        return file
    }

    private fun hex(digest: MessageDigest): String =
        digest.digest().joinToString("") { byte ->
            String.format(Locale.ROOT, "%02x", byte.toInt() and 0xff)
        }

    private fun validateManifestUrl(raw: String) {
        if (raw == MANIFEST_URL) return
        val uri = parse(raw) ?: throw IllegalArgumentException("Invalid update manifest URL")
        if (!isLoopback(uri)) throw IllegalArgumentException("Update manifest must use the pinned GitHub release URL")
    }

    private fun validateDownloadSource(info: UpdateInfo, sourceUrl: String) {
        if (sourceUrl == info.apkUrl && UpdateManifest.validateApkUrl(sourceUrl) != null) return
        val uri = parse(sourceUrl) ?: throw IllegalArgumentException("Invalid update download URL")
        if (!isLoopback(uri)) {
            throw IllegalArgumentException("Update download must use the manifest GitHub release URL")
        }
    }

    private fun fetchText(initial: String, limit: Int): String {
        val connection = openFollowing(initial)
        return try {
            val code = connection.responseCode
            if (code != 200) {
                runCatching { connection.errorStream?.use { it.readBounded(2_048) } }
                throw IllegalStateException("Update manifest request failed (HTTP $code)")
            }
            connection.inputStream.use { it.readBounded(limit).toString(Charsets.UTF_8) }
        } finally {
            connection.disconnect()
        }
    }

    private fun openFollowing(initial: String): HttpURLConnection {
        var current = initial
        for (step in 0..MAX_REDIRECTS) {
            val connection = open(current)
            val code = try {
                connection.responseCode
            } catch (error: Exception) {
                connection.disconnect()
                throw error
            }
            if (code !in REDIRECT_CODES) return connection
            val location = connection.getHeaderField("Location")
            connection.disconnect()
            if (location.isNullOrBlank() || step == MAX_REDIRECTS) {
                throw IllegalStateException("Update request redirected too many times")
            }
            val next = runCatching { URI(current).resolve(location.trim()).toString() }.getOrNull()
                ?: throw IllegalStateException("Update request returned an invalid redirect")
            validateRedirect(next)
            current = next
        }
        throw IllegalStateException("Update request redirected too many times")
    }

    private fun open(raw: String): HttpURLConnection {
        val uri = parse(raw) ?: throw IllegalArgumentException("Invalid update URL")
        val connection = URL(uri.toString()).openConnection(Proxy.NO_PROXY) as HttpURLConnection
        connection.requestMethod = "GET"
        connection.instanceFollowRedirects = false
        connection.connectTimeout = TIMEOUT_CONNECT_MS
        connection.readTimeout = TIMEOUT_READ_MS
        connection.useCaches = false
        connection.setRequestProperty("Accept", "application/json, application/octet-stream")
        connection.setRequestProperty("User-Agent", USER_AGENT)
        return connection
    }

    private fun validateRedirect(raw: String) {
        val uri = parse(raw) ?: throw IllegalStateException("Update request redirected to an invalid URL")
        if (isLoopback(uri)) return
        if (uri.scheme != "https" || uri.port != -1 || uri.rawUserInfo != null || uri.rawFragment != null) {
            throw IllegalStateException("Update request redirected to an untrusted scheme or host")
        }
        val host = uri.host?.lowercase(Locale.ROOT)
        if (host !in RELEASE_HOSTS) {
            throw IllegalStateException("Update request redirected to an untrusted host")
        }
        if (host == "github.com") {
            val path = uri.rawPath ?: throw IllegalStateException("Update redirect has no path")
            if (!path.startsWith("/${UpdateManifest.REPO}/releases/")) {
                throw IllegalStateException("Update request redirected outside the ZH Code releases")
            }
        }
    }

    private fun parse(raw: String): URI? = runCatching { URI(raw) }.getOrNull()

    private fun isLoopback(uri: URI): Boolean =
        uri.scheme == "http" &&
            uri.host == "127.0.0.1" &&
            uri.port in 1..65_535 &&
            uri.rawUserInfo == null &&
            uri.rawFragment == null &&
            uri.rawQuery == null &&
            (uri.rawPath ?: "/").startsWith("/")

    private val REDIRECT_CODES = setOf(301, 302, 303, 307, 308)
}
