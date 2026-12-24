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

    val modelsDir = File(context.filesDir, "models").apply { mkdirs() }

    // Replace vlax03/drift-android and SHA-256 placeholders using scripts/pack-models.sh
    val requiredAssets = listOf(
        ModelAsset(
            relativePath = "silero_vad.onnx",
            url = "https://github.com/vlax03/drift-android/releases/download/models-v1/silero_vad.onnx",
            expectedSha256 = "9e2449e1087496d8d4caba907f23e0bd3f78d91fa552479bb9c23ac09cbb1fd6"
        ),
        ModelAsset(
            relativePath = "moonshine/preprocess.onnx",
            url = "https://github.com/vlax03/drift-android/releases/download/models-v1/preprocess.onnx",
            expectedSha256 = "f33addce61a143460fe753b5ee5b7db255e5140b5b779c065b94f6c83ff0bf4e"
        ),
        ModelAsset(
            relativePath = "moonshine/encode.int8.onnx",
            url = "https://github.com/vlax03/drift-android/releases/download/models-v1/encode.int8.onnx",
            expectedSha256 = "8774dfba578de027ec6595c2c654a0836434489bc963a0db124a7f181f571acb"
        ),
        ModelAsset(
            relativePath = "moonshine/uncached_decode.int8.onnx",
            url = "https://github.com/vlax03/drift-android/releases/download/models-v1/uncached_decode.int8.onnx",
            expectedSha256 = "216737000dd5881a17aa043f6bbd286add33e4c3b0ae257153e2ec15438bdc41"
        ),
        ModelAsset(
            relativePath = "moonshine/cached_decode.int8.onnx",
            url = "https://github.com/vlax03/drift-android/releases/download/models-v1/cached_decode.int8.onnx",
            expectedSha256 = "2aff28bba6a03d8dcf5c9feac45462629bae37317442299f28115ad09da773f6"
        ),
        ModelAsset(
            relativePath = "moonshine/tokens.txt",
            url = "https://github.com/vlax03/drift-android/releases/download/models-v1/tokens.txt",
            expectedSha256 = "1165c2aeb9f72f457a83be2d459a09054f27490acd9b41bd43794dfd25e296ea"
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
    }
}
