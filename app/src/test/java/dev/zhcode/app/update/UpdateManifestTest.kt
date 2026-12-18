package dev.zhcode.app.update

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdateManifestTest {
    private val goodSha = "ab".repeat(32)
    private val goodUrl =
        "https://github.com/${UpdateManifest.REPO}/releases/download/v0.3.0/zh-code-0.3.0.apk"

    private fun manifest(): JSONObject = JSONObject()
        .put("schema", 1)
        .put("package", UpdateManifest.PACKAGE)
        .put("version_code", 3)
        .put("version_name", "0.3.0")
        .put("apk_url", goodUrl)
        .put("sha256", goodSha)
        .put("size_bytes", 2_000_000)
        .put("notes", "Faster hops and safer updates.")

    @Test fun parsesValidManifestAndComputesNewer() {
        val check = UpdateManifest.parse(manifest().toString(), currentVersionCode = 2)
        assertNotNull(check)
        check!!
        assertTrue(check.newer)
        assertEquals(3L, check.info.versionCode)
        assertEquals("0.3.0", check.info.versionName)
        assertEquals(goodUrl, check.info.apkUrl)
        assertEquals(goodSha, check.info.sha256)
        assertEquals(2_000_000L, check.info.sizeBytes)
        assertEquals("Faster hops and safer updates.", check.info.notes)

        assertFalse(UpdateManifest.parse(manifest().toString(), currentVersionCode = 3)!!.newer)
        assertFalse(UpdateManifest.parse(manifest().toString(), currentVersionCode = 4)!!.newer)

        val minimal = JSONObject(manifest().toString()).apply { remove("notes") }
        assertEquals("", UpdateManifest.parse(minimal.toString(), 2)!!.info.notes)
        val upper = JSONObject(manifest().toString()).put("sha256", goodSha.uppercase())
        assertEquals(goodSha, UpdateManifest.parse(upper.toString(), 2)!!.info.sha256)
    }

    @Test fun rejectsMalformedFieldsAndUnsafeMetadata() {
        val cases = listOf<JSONObject.() -> Unit>(
            { put("schema", 2) },
            { put("package", "com.zapp.net") },
            { put("version_code", 0) },
            { put("version_code", 3.5) },
            { put("version_code", "3") },
            { put("version_name", "latest") },
            { put("version_name", "1") },
            { put("apk_url", goodUrl.replace("https://", "http://")) },
            { put("apk_url", goodUrl.replace("github.com", "evil.example")) },
            { put("apk_url", goodUrl.replace("stunxzayan/ZH-Code", "stunxzayan/Other")) },
            { put("apk_url", goodUrl.replace("zh-code-0.3.0.apk", "zh-code-0.3.0.apk/extra")) },
            { put("apk_url", goodUrl.replace("zh-code-0.3.0.apk", "zh-code-0.3.0.apk?x=1")) },
            { put("apk_url", goodUrl.replace("zh-code-0.3.0.apk", "zh-code-0.3.0.apk#x")) },
            { put("apk_url", goodUrl.replace("zh-code-0.3.0.apk", "zh-code-0.3.0.txt")) },
            { put("apk_url", goodUrl.replace("v0.3.0", "..")) },
            { put("apk_url", goodUrl.replace("zh-code-0.3.0.apk", "tool.apk")) },
            { put("sha256", "ab".repeat(31)) },
            { put("sha256", "zz".repeat(32)) },
            { put("size_bytes", UpdateManifest.MIN_APK_BYTES - 1) },
            { put("size_bytes", UpdateManifest.MAX_APK_BYTES + 1) },
            { put("size_bytes", 2_000_000.5) },
            { put("notes", 123) },
            { put("notes", "x".repeat(UpdateManifest.MAX_NOTES_CHARS + 1)) },
            { put("notes", "line\u0000injected") },
        )
        for (mutate in cases) {
            val value = manifest().apply(mutate)
            assertNull("accepted unsafe manifest: $value", UpdateManifest.parse(value.toString(), 2))
        }
        assertNull(UpdateManifest.parse("not json", 2))
        assertNull(UpdateManifest.parse(" ".repeat(UpdateManifest.MAX_BYTES + 1), 2))
        assertNull(UpdateManifest.parse(manifest().toString(), -1))
        assertNull(UpdateManifest.parse("[]", 2))
    }

    @Test fun validatesOnlyPinnedReleaseAssetUrls() {
        assertEquals(goodUrl, UpdateManifest.validateApkUrl(goodUrl))
        assertEquals(
            "https://github.com/stunxzayan/ZH-Code/releases/download/v1.2.3-beta+4/zh-code-1.2.3-beta+4.apk",
            UpdateManifest.validateApkUrl(
                "https://github.com/stunxzayan/ZH-Code/releases/download/v1.2.3-beta+4/zh-code-1.2.3-beta+4.apk",
            ),
        )
        for (bad in listOf(
            "",
            goodUrl.replace("github.com", "github.com.evil.example"),
            goodUrl.replace("https://github.com", "https://user@github.com"),
            goodUrl.replace("https://github.com", "https://github.com:443"),
            goodUrl.replace("download/", "download/../"),
            goodUrl.replace("releases/download", "releases/latest/download"),
            "https://github.com/stunxzayan/ZH-Code/releases/download//zh-code.apk",
            "https://github.com/stunxzayan/ZH-Code/releases/download/v0.3.0/zh%2Dcode.apk",
        )) {
            assertNull("accepted unsafe URL: $bad", UpdateManifest.validateApkUrl(bad))
        }
    }
}
