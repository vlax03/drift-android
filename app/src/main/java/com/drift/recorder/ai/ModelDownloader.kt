package com.drift.recorder.ai

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

data class ModelAsset(
    val relativePath: String,
    val url: String,
    val expectedSha256: String
)

class ModelDownloader(context: Context) {

    val modelsDir = File(context.filesDir, "models_v2").apply { mkdirs() }

    val requiredAssets = listOf(
        ModelAsset(
            relativePath = "silero_vad.onnx",
            url = "https://github.com/vlax03/drift-android/releases/download/models-v2/silero_vad.onnx",
            expectedSha256 = "9e2449e1087496d8d4caba907f23e0bd3f78d91fa552479bb9c23ac09cbb1fd6"
        ),
        ModelAsset(
            relativePath = "moonshine/encoder_model.ort",
            url = "https://github.com/vlax03/drift-android/releases/download/models-v2/encoder_model.ort",
            expectedSha256 = "7c66495948d0d08ec1af454cd4b5514862ae6511e94712a60e6d83eaec8dc8cf"
        ),
        ModelAsset(
            relativePath = "moonshine/decoder_model_merged.ort",
            url = "https://github.com/vlax03/drift-android/releases/download/models-v2/decoder_model_merged.ort",
            expectedSha256 = "d9d7b333af34bc552580576ddcf248a1c6c839e0d3b43b09afb9376ed009899d"
        ),
        ModelAsset(
            relativePath = "moonshine/tokens.txt",
            url = "https://github.com/vlax03/drift-android/releases/download/models-v2/tokens.txt",
            expectedSha256 = "2870d843e14c1e187bf1913a521562a63b53933814bd7f2145120468f494a049"
        ),
        ModelAsset(
            relativePath = "speaker_en.onnx",
            url = "https://github.com/vlax03/drift-android/releases/download/models-v2/speaker_en.onnx",
            expectedSha256 = "d204dc8aac0014b8543f05fc8e310510c7022bc65b6452c203ec205ef7a66b23"
        )
    )

    fun areModelsReady(): Boolean = requiredAssets.all {
        val f = File(modelsDir, it.relativePath)
        f.exists() && f.length() > 0L
    }

    suspend fun downloadMissingModels(
        onProgress: (completedFiles: Int, totalFiles: Int, fileProgress: Float, fileName: String) -> Unit
    ) = withContext(Dispatchers.IO) {
        requiredAssets.forEachIndexed { index, asset ->
            val target = File(modelsDir, asset.relativePath)
            if (target.exists() && target.length() > 0L) {
                withContext(Dispatchers.Main) {
                    onProgress(index + 1, requiredAssets.size, 1f, target.name)
                }
                return@forEachIndexed
            }

            target.parentFile?.mkdirs()
            val temp = File(target.parentFile, "${target.name}.tmp")
            val digest = MessageDigest.getInstance("SHA-256")

            val conn = (URL(asset.url).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = true
                connectTimeout = 15_000
                readTimeout = 60_000
                setRequestProperty("User-Agent", "Drift-Android")
            }

            try {
                val status = conn.responseCode
                check(status in 200..299) {
                    "HTTP $status downloading ${asset.relativePath}"
                }
                val totalBytes = conn.contentLengthLong.coerceAtLeast(1L)
                var downloaded = 0L
                val buf = ByteArray(16_384)
                var lastUiUpdateMs = 0L

                conn.inputStream.use { input ->
                    temp.outputStream().use { out ->
                        while (true) {
                            val n = input.read(buf)
                            if (n <= 0) break
                            out.write(buf, 0, n)
                            digest.update(buf, 0, n)
                            downloaded += n
                            val now = System.currentTimeMillis()
                            if (now - lastUiUpdateMs >= 80L || downloaded >= totalBytes) {
                                lastUiUpdateMs = now
                                val frac = (downloaded.toFloat() / totalBytes).coerceIn(0f, 1f)
                                withContext(Dispatchers.Main) {
                                    onProgress(index, requiredAssets.size, frac, target.name)
                                }
                            }
                        }
                    }
                }

                val actualHash = digest.digest().joinToString("") { "%02x".format(it) }
                check(actualHash.equals(asset.expectedSha256, ignoreCase = true)) {
                    "Checksum mismatch for ${asset.relativePath}"
                }
                if (target.exists()) target.delete()
                check(temp.renameTo(target)) {
                    "Failed to save ${asset.relativePath}"
                }
                withContext(Dispatchers.Main) {
                    onProgress(index + 1, requiredAssets.size, 1f, target.name)
                }
            } catch (e: Exception) {
                temp.delete()
                throw e
            } finally {
                conn.disconnect()
            }
        }

        // Remove legacy v0.1 models directory (~120 MB) if upgrading from an earlier build
        val legacyDir = File(modelsDir.parentFile, "models")
        if (legacyDir.exists() && legacyDir.isDirectory) {
            runCatching { legacyDir.deleteRecursively() }
        }
    }
}
