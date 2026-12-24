package com.drift.recorder.update

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.core.content.FileProvider
import com.drift.recorder.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

data class ReleaseInfo(
    val versionCode: Int,
    val versionName: String,
    val apkUrl: String,
    val sha256: String,
    val notes: String
)

class AppUpdater(private val context: Context) {

    // Replace drift-android.pages.dev with a custom domain if configured later
    private val manifestUrl = "https://drift-android.pages.dev/version.json"

    suspend fun checkForUpdate(): ReleaseInfo? = withContext(Dispatchers.IO) {
        runCatching {
            val conn = (URL(manifestUrl).openConnection() as HttpURLConnection).apply {
                connectTimeout = 10_000
                readTimeout = 10_000
                useCaches = false
            }
            val jsonText = try {
                check(conn.responseCode in 200..299) { "HTTP ${conn.responseCode}" }
                conn.inputStream.bufferedReader().use { it.readText() }
            } finally {
                conn.disconnect()
            }
            val obj = JSONObject(jsonText)
            val remoteCode = obj.getInt("versionCode")
            if (remoteCode > BuildConfig.VERSION_CODE) {
                ReleaseInfo(
                    versionCode = remoteCode,
                    versionName = obj.getString("versionName"),
                    apkUrl = obj.getString("apkUrl"),
                    sha256 = obj.getString("sha256"),
                    notes = obj.optString("notes", "")
                )
            } else null
        }.getOrNull()
    }

    suspend fun downloadAndVerifyApk(
        release: ReleaseInfo,
        onProgress: (Float) -> Unit
    ): File = withContext(Dispatchers.IO) {
        val updatesDir = File(context.cacheDir, "updates").apply { mkdirs() }
        val apkFile = File(updatesDir, "drift-${release.versionName}.apk")
        val tempFile = File(updatesDir, "drift.apk.tmp")
        val digest = MessageDigest.getInstance("SHA-256")

        val conn = (URL(release.apkUrl).openConnection() as HttpURLConnection).apply {
            instanceFollowRedirects = true
            connectTimeout = 15_000
            readTimeout = 30_000
            setRequestProperty("User-Agent", "Drift-Android")
        }

        try {
            check(conn.responseCode in 200..299) { "HTTP ${conn.responseCode} downloading update" }
            val total = conn.contentLengthLong.coerceAtLeast(1L)
            var readTotal = 0L
            val buf = ByteArray(16_384)
            var lastUiUpdateMs = 0L

            conn.inputStream.use { input ->
                tempFile.outputStream().use { out ->
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        out.write(buf, 0, n)
                        digest.update(buf, 0, n)
                        readTotal += n
                        val now = System.currentTimeMillis()
                        if (now - lastUiUpdateMs >= 80L || readTotal >= total) {
                            lastUiUpdateMs = now
                            val frac = (readTotal.toFloat() / total).coerceIn(0f, 1f)
                            withContext(Dispatchers.Main) { onProgress(frac) }
                        }
                    }
                }
            }

            val actualHash = digest.digest().joinToString("") { "%02x".format(it) }
            check(actualHash.equals(release.sha256, ignoreCase = true)) {
                "APK integrity check failed"
            }

            if (apkFile.exists()) apkFile.delete()
            check(tempFile.renameTo(apkFile)) { "Failed to save update APK" }
            apkFile
        } catch (e: Exception) {
            tempFile.delete()
            throw e
        } finally {
            conn.disconnect()
        }
    }

    fun triggerInstall(apkFile: File) {
        if (!context.packageManager.canRequestPackageInstalls()) {
            val settingsIntent = Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:${context.packageName}")
            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(settingsIntent)
            return
        }

        val apkUri = FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            apkFile
        )

        val installIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(apkUri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(installIntent)
    }
}
