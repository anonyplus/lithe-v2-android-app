package com.homeinfra.airplay2caster

import com.homeinfra.airplay2caster.update.AppUpdater
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AppUpdaterTest {
    @Test
    fun comparesSemanticVersionsCorrectly() {
        assertTrue(AppUpdater.isNewerVersion("v1.3.2", "1.3.1"))
        assertTrue(AppUpdater.isNewerVersion("1.4.0", "v1.3.9"))
        assertTrue(AppUpdater.isNewerVersion("2.0.0", "1.9.9"))
        assertFalse(AppUpdater.isNewerVersion("v1.3.1", "1.3.1"))
        assertFalse(AppUpdater.isNewerVersion("v1.3.0", "1.3.1"))
    }

    @Test
    fun parsesReleaseAssetOnlyWhenNewerAndHttpsApkPresent() {
        val sampleJson = """
            {
              "tag_name": "v1.3.2",
              "draft": false,
              "prerelease": false,
              "body": "Fixes and in-app updater",
              "assets": [
                {
                  "name": "lithe-v2-android-app-v1.3.2-universal.apk",
                  "size": 63151584,
                  "browser_download_url": "https://github.com/anonyplus/lithe-v2-android-app/releases/download/v1.3.2/lithe-v2-android-app-v1.3.2-universal.apk"
                }
              ]
            }
        """.trimIndent()

        val newer = AppUpdater.parseLatestRelease(sampleJson, "1.3.1")
        assertNotNull(newer)
        assertEquals("1.3.2", newer!!.versionName)
        assertEquals("lithe-v2-android-app-v1.3.2-universal.apk", newer.apkName)
        assertEquals(63151584L, newer.sizeBytes)

        assertNull(AppUpdater.parseLatestRelease(sampleJson, "1.3.2"))

        val insecureUrlJson = sampleJson.replace("https://", "http://")
        assertNull(AppUpdater.parseLatestRelease(insecureUrlJson, "1.3.1"))

        val noApkJson = """{"tag_name":"v1.3.2","assets":[{"name":"notes.txt","browser_download_url":"https://example.com/notes.txt"}]}"""
        assertNull(AppUpdater.parseLatestRelease(noApkJson, "1.3.1"))
    }
}
