package com.player.streameraudio.data.update

import android.content.Context
import android.os.Build
import com.player.streameraudio.BuildConfig
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import javax.inject.Inject
import javax.inject.Singleton

data class DirectUpdate(
    val versionName: String,
    val apk: GitHubApk
)

data class GitHubApk(val url: HttpUrl, val size: Long, val sha256: String?)

sealed interface DirectUpdateResult {
    data class Available(val update: DirectUpdate) : DirectUpdateResult
    data object UpToDate : DirectUpdateResult
}

@Singleton
class GitHubUpdateChecker @Inject constructor(
    @ApplicationContext private val context: Context,
    private val client: OkHttpClient
) {
    fun isInstalledFromGooglePlay(): Boolean {
        val installer = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            context.packageManager.getInstallSourceInfo(context.packageName).installingPackageName
        } else {
            @Suppress("DEPRECATION")
            context.packageManager.getInstallerPackageName(context.packageName)
        }
        return installer == GOOGLE_PLAY_PACKAGE
    }

    fun check(): DirectUpdateResult {
        val request = Request.Builder()
            .url(LATEST_RELEASE_URL)
            .header("Accept", "application/vnd.github+json")
            .header("X-GitHub-Api-Version", "2022-11-28")
            .header("User-Agent", "StreamerAudio/${BuildConfig.VERSION_NAME}")
            .build()

        client.newCall(request).execute().use { response ->
            check(response.isSuccessful) { "Update check failed (${response.code})" }
            return readGitHubRelease(response.body.string(), BuildConfig.VERSION_NAME)
        }
    }

    private companion object {
        const val GOOGLE_PLAY_PACKAGE = "com.android.vending"
        const val LATEST_RELEASE_URL =
            "https://api.github.com/repos/satpal123/StreamerAudio/releases/latest"
    }
}

internal fun readGitHubRelease(content: String, currentVersion: String): DirectUpdateResult {
    val release = Json.parseToJsonElement(content) as? JsonObject ?: error("Invalid GitHub release")
    val tag = release.getValue("tag_name").jsonPrimitive.content
    val version = tag.removePrefix("v").removePrefix("V")
    if (!VersionComparator.isNewer(version, currentVersion)) return DirectUpdateResult.UpToDate

    val apk = (release["assets"] as? JsonArray)?.firstNotNullOfOrNull { asset ->
        val entry = asset as? JsonObject ?: return@firstNotNullOfOrNull null
        val name = entry["name"]?.jsonPrimitive?.content ?: return@firstNotNullOfOrNull null
        val url = entry["browser_download_url"]?.jsonPrimitive?.content?.toHttpUrlOrNull()
            ?: return@firstNotNullOfOrNull null
        val size = entry["size"]?.jsonPrimitive?.longOrNull ?: return@firstNotNullOfOrNull null
        val path = listOf("satpal123", "StreamerAudio", "releases", "download", tag, name)
        if (!name.endsWith(".apk", ignoreCase = true) || !url.isHttps || url.host != "github.com" ||
            url.port != 443 || url.pathSegments != path || size !in 1..MAX_APK_BYTES
        ) return@firstNotNullOfOrNull null

        val digest = entry["digest"]?.jsonPrimitive?.content
            ?.takeIf { it.matches(SHA256_DIGEST) }?.substringAfter(':')
        GitHubApk(url, size, digest)
    } ?: error("This release does not have an APK available")
    return DirectUpdateResult.Available(DirectUpdate(version, apk))
}

private const val MAX_APK_BYTES = 100L * 1024 * 1024
private val SHA256_DIGEST = Regex("sha256:[a-fA-F0-9]{64}")

object VersionComparator {
    fun isNewer(candidate: String, current: String): Boolean {
        val candidateParts = numericParts(candidate)
        val currentParts = numericParts(current)
        val count = maxOf(candidateParts.size, currentParts.size)
        for (index in 0 until count) {
            val left = candidateParts.getOrElse(index) { 0 }
            val right = currentParts.getOrElse(index) { 0 }
            if (left != right) return left > right
        }
        return false
    }

    private fun numericParts(value: String): List<Int> = value
        .substringBefore('-')
        .removePrefix("v")
        .removePrefix("V")
        .split('.')
        .map { part -> part.takeWhile(Char::isDigit).toIntOrNull() ?: 0 }
}
