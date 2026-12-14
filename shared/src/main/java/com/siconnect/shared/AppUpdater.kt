package com.siconnect.shared

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

enum class AppVariant {
    SENDER_STANDARD,
    SENDER_REMOTE,
    RECEIVER
}

data class UpdateInfo(
    val versionCode: Int,
    val versionName: String,
    val changelog: String,
    val apkUrl: String
)

/**
 * Lightweight zero-dependency OTA self-updater backed by GitHub Releases `version.json`.
 * Works on both Android phones (:sender) and Android TV / TV Box (:receiver).
 */
object AppUpdater {
    private const val CONNECT_TIMEOUT_MS = 10_000
    private const val READ_TIMEOUT_MS = 20_000
    private const val MAX_REDIRECTS = 6

    suspend fun checkForUpdate(
        currentVersionCode: Int,
        variant: AppVariant,
        manifestUrl: String = SiConnectConfig.UPDATE_MANIFEST_URL
    ): UpdateInfo? = withContext(Dispatchers.IO) {
        val sep = if (manifestUrl.contains("?")) "&" else "?"
        val uncachedUrl = "$manifestUrl${sep}t=${System.currentTimeMillis()}"
        val conn = openFollowingRedirects(uncachedUrl)
        try {
            val code = conn.responseCode
            if (code !in 200..299) {
                throw IOException("HTTP $code")
            }
            val body = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            val json = JSONObject(body)
            val remoteCode = json.optInt("versionCode", 0)
            val remoteName = json.optString("versionName", "1.0.$remoteCode")
            val changelog = json.optString("changelog", "Cải thiện hiệu năng và sửa lỗi.")
            val apkUrl = when (variant) {
                AppVariant.SENDER_STANDARD -> json.optString("senderUrl", "")
                AppVariant.SENDER_REMOTE -> json.optString("senderRemoteUrl", "")
                AppVariant.RECEIVER -> json.optString("receiverUrl", "")
            }.trim()

            if (remoteCode > currentVersionCode && apkUrl.isNotBlank()) {
                UpdateInfo(
                    versionCode = remoteCode,
                    versionName = remoteName,
                    changelog = changelog,
                    apkUrl = apkUrl
                )
            } else {
                null
            }
        } finally {
            conn.disconnect()
        }
    }

    suspend fun downloadApk(
        context: Context,
        apkUrl: String,
        fileName: String,
        onProgress: (percent: Int) -> Unit
    ): File = withContext(Dispatchers.IO) {
        val updatesDir = File(context.cacheDir, "updates").apply { mkdirs() }
        // Clean up stale APK files to save TV Box storage
        updatesDir.listFiles()?.forEach { old ->
            try {
                old.delete()
            } catch (_: Exception) {
            }
        }

        val partFile = File(updatesDir, "$fileName.part")
        val targetFile = File(updatesDir, fileName)

        val conn = openFollowingRedirects(apkUrl)
        try {
            val code = conn.responseCode
            if (code !in 200..299) {
                throw IOException("Lỗi tải APK (HTTP $code)")
            }
            val totalBytes = conn.contentLengthLong
            var downloaded = 0L
            var lastReported = -1

            conn.inputStream.use { input ->
                FileOutputStream(partFile).use { output ->
                    val buffer = ByteArray(16 * 1024)
                    while (true) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        output.write(buffer, 0, n)
                        downloaded += n
                        if (totalBytes > 0L) {
                            val pct = ((downloaded * 100L) / totalBytes).toInt().coerceIn(0, 100)
                            if (pct != lastReported) {
                                lastReported = pct
                                onProgress(pct)
                            }
                        }
                    }
                    output.flush()
                }
            }

            if (targetFile.exists()) targetFile.delete()
            if (!partFile.renameTo(targetFile)) {
                throw IOException("Không thể lưu tệp APK đã tải")
            }
            onProgress(100)
            targetFile
        } catch (e: Exception) {
            partFile.delete()
            throw e
        } finally {
            conn.disconnect()
        }
    }

    fun canInstallPackages(context: Context): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            context.packageManager.canRequestPackageInstalls()
        } else {
            true
        }
    }

    fun createInstallPermissionIntent(context: Context): Intent? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:${context.packageName}")
            )
        } else {
            null
        }
    }

    fun launchApkInstaller(context: Context, apkFile: File) {
        val authority = "${context.packageName}.fileprovider"
        val uri = FileProvider.getUriForFile(context, authority, apkFile)
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(intent)
    }

    private fun openFollowingRedirects(initialUrl: String): HttpURLConnection {
        var currentUrl = initialUrl
        repeat(MAX_REDIRECTS) {
            val conn = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = false
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                requestMethod = "GET"
                setRequestProperty("User-Agent", "SiConnect-Updater")
                setRequestProperty("Cache-Control", "no-cache")
            }
            val code = conn.responseCode
            if (code == HttpURLConnection.HTTP_MOVED_PERM ||
                code == HttpURLConnection.HTTP_MOVED_TEMP ||
                code == HttpURLConnection.HTTP_SEE_OTHER ||
                code == 307 ||
                code == 308
            ) {
                val location = conn.getHeaderField("Location")
                conn.disconnect()
                if (location.isNullOrBlank()) {
                    throw IOException("Redirect without Location header")
                }
                currentUrl = URL(URL(currentUrl), location).toString()
            } else {
                return conn
            }
        }
        throw IOException("Too many redirects while fetching $initialUrl")
    }
}
