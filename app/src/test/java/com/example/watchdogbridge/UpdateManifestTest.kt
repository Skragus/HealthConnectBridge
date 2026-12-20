package com.example.watchdogbridge

import com.example.watchdogbridge.update.UpdateManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class UpdateManifestTest {
    private val release = """
        {
          "tag_name": "v3.0.1",
          "html_url": "https://github.com/Skragus/HealthConnectBridge/releases/tag/v3.0.1",
          "body": "Fixes update verification.",
          "assets": [
            {"name": "healthconnectbridge.apk", "browser_download_url": "https://example.test/healthconnectbridge.apk"},
            {"name": "update.json", "browser_download_url": "https://example.test/update.json"}
          ]
        }
    """.trimIndent()

    private val manifest = """
        {
          "packageName": "com.example.watchdogbridge",
          "versionCode": 4,
          "versionName": "3.0.1",
          "apk": "healthconnectbridge.apk",
          "sha256": "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
          "notes": "internal notes"
        }
    """.trimIndent()

    @Test
    fun parsesReleaseAndManifest() {
        val info = UpdateManager.parseReleaseJson(release, manifest)
        assertEquals("com.example.watchdogbridge", info.packageName)
        assertEquals(4, info.versionCode)
        assertEquals("3.0.1", info.versionName)
        assertEquals("Fixes update verification.", info.notes)
        assertEquals("https://example.test/healthconnectbridge.apk", info.apkUrl)
        assertEquals("a".repeat(64), info.sha256)
    }

    @Test
    fun rejectsReleaseWithoutManifestOrApk() {
        val noManifest = release.replace("update.json", "other.json")
        assertThrows(IOException::class.java) { UpdateManager.parseReleaseJson(noManifest, manifest) }
        val noApk = release.replace("healthconnectbridge.apk", "other.apk")
        assertThrows(IOException::class.java) { UpdateManager.parseReleaseJson(noApk, manifest) }
    }
}
