package com.player.streameraudio.data.update

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class GitHubReleaseTest {
    private val tag = "v2.2.2"
    private val apkName = "StreamerAudio-v2.2.2-11-fixture-release.apk"
    private val apkUrl = "https://github.com/satpal123/StreamerAudio/releases/download/$tag/$apkName"
    private val digest = "a".repeat(64)

    @Test
    fun `new GitHub release supplies the APK size and published checksum`() {
        val update = readGitHubRelease(release(), "2.2.1") as DirectUpdateResult.Available
        assertEquals("2.2.2", update.update.versionName)
        assertEquals(apkUrl, update.update.apk.url.toString())
        assertEquals(3000000L, update.update.apk.size)
        assertEquals(digest, update.update.apk.sha256)
    }

    @Test
    fun `release without an APK does not open a browser or download HTML`() {
        val release = """{"tag_name":"$tag","html_url":"https://github.com/satpal123/StreamerAudio/releases/tag/$tag","assets":[]}"""
        assertThrows(IllegalStateException::class.java) { readGitHubRelease(release, "2.2.1") }
        assertEquals(DirectUpdateResult.UpToDate, readGitHubRelease(release, "2.2.2"))
    }

    @Test
    fun `asset from a different repository is rejected`() {
        assertThrows(IllegalStateException::class.java) {
            readGitHubRelease(release(url = apkUrl.replace("satpal123", "other-owner")), "2.2.1")
        }
    }

    private fun release(url: String = apkUrl): String = """
        {
          "tag_name": "$tag",
          "assets": [{"name": "$apkName", "browser_download_url": "$url", "digest": "sha256:$digest", "size": 3000000}]
        }
    """.trimIndent()
}
