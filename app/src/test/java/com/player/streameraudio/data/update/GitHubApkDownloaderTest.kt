package com.player.streameraudio.data.update

import android.content.Context
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class GitHubApkDownloaderTest {
    @get:Rule val temporaryFolder = TemporaryFolder()

    @Test
    fun `incomplete transfer reports failure and removes the partial APK`() = runTest {
        val context = mockk<Context>()
        every { context.cacheDir } returns temporaryFolder.root
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            Response.Builder()
                .request(chain.request())
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .body("partial".toResponseBody())
                .build()
        }.build()
        val apk = GitHubApk("https://github.com/fixture.apk".toHttpUrl(), size = 14, sha256 = null)
        val progress = mutableListOf<Int>()

        val result = runCatching { GitHubApkDownloader(context, client).download(apk, progress::add) }

        assertEquals("Incomplete APK download", result.exceptionOrNull()?.message)
        assertEquals(listOf(50), progress)
        assertTrue(File(temporaryFolder.root, "app-updates").listFiles().orEmpty().isEmpty())
    }
}
