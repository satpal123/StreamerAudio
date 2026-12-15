package com.player.streameraudio.data.update

import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.pm.PackageInfoCompat
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import kotlin.coroutines.resumeWithException

class GitHubApkDownloader @Inject constructor(
    @ApplicationContext private val context: Context,
    client: OkHttpClient
) {
    private val client = client.newBuilder()
        .followSslRedirects(false)
        .callTimeout(2, TimeUnit.MINUTES)
        .build()
    private val directory = File(context.cacheDir, "app-updates")
    private val downloadedApk = File(directory, "update.apk")

    suspend fun readyApk(): File? = withContext(Dispatchers.IO) {
        downloadedApk.takeIf { isCompatibleUpdate(it) }
    }

    suspend fun download(apk: GitHubApk, onProgress: (Int) -> Unit): File = suspendCancellableCoroutine { result ->
        val call = client.newCall(Request.Builder().url(apk.url).build())
        result.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                result.resumeWithException(e)
            }

            override fun onResponse(call: Call, response: Response) {
                result.resumeWith(runCatching {
                    response.use { saveApk(it, apk, onProgress) }
                })
            }
        })
    }

    private fun saveApk(response: Response, apk: GitHubApk, onProgress: (Int) -> Unit): File {
        check(response.isSuccessful && response.request.url.isHttps) { "APK download failed" }
        directory.mkdirs()
        val partial = File.createTempFile("partial-", ".apk", directory)
        try {
            val digest = MessageDigest.getInstance("SHA-256")
            var bytesDownloaded = 0L
            var percent = -1
            response.body.byteStream().use { input ->
                partial.outputStream().use { output ->
                    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                    var count = input.read(buffer)
                    while (count != -1) {
                        bytesDownloaded += count
                        check(bytesDownloaded <= apk.size) { "Unexpected APK size" }
                        output.write(buffer, 0, count)
                        digest.update(buffer, 0, count)
                        val currentPercent = (bytesDownloaded * 100 / apk.size).toInt()
                        if (currentPercent != percent) {
                            percent = currentPercent
                            onProgress(percent)
                        }
                        count = input.read(buffer)
                    }
                }
            }
            check(bytesDownloaded == apk.size) { "Incomplete APK download" }
            if (apk.sha256 != null) {
                val actualHash = digest.digest().joinToString("") { "%02x".format(it) }
                check(actualHash.equals(apk.sha256, ignoreCase = true)) { "APK checksum mismatch" }
            }
            check(isCompatibleUpdate(partial)) { "The APK cannot update this installation" }
            Files.move(partial.toPath(), downloadedApk.toPath(), StandardCopyOption.REPLACE_EXISTING)
            return downloadedApk
        } finally {
            partial.delete()
        }
    }

    @Suppress("DEPRECATION")
    private fun isCompatibleUpdate(apk: File): Boolean {
        if (!apk.isFile) return false
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            PackageManager.GET_SIGNING_CERTIFICATES
        } else {
            PackageManager.GET_SIGNATURES
        }
        val packages = context.packageManager
        val candidate = packages.getPackageArchiveInfo(apk.absolutePath, flags) ?: return false
        if (candidate.packageName != context.packageName) return false
        val installed = packages.getPackageInfo(context.packageName, flags)
        val currentSigners = signingCertificates(installed)
        return PackageInfoCompat.getLongVersionCode(candidate) > PackageInfoCompat.getLongVersionCode(installed) &&
            currentSigners.isNotEmpty() && signingCertificates(candidate) == currentSigners
    }

    @Suppress("DEPRECATION")
    private fun signingCertificates(info: PackageInfo) = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
        info.signingInfo?.apkContentsSigners.orEmpty().toSet()
    } else {
        info.signatures.orEmpty().toSet()
    }
}
