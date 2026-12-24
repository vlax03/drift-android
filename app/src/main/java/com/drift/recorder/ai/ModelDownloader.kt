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

    val modelsDir = File(context.filesDir, "models_v3").apply { mkdirs() }

    val requiredAssets = listOf(
        ModelAsset(
            relativePath = "silero_vad.onnx",
            url = "https://github.com/vlax03/drift-android/releases/download/models-v3/silero_vad.onnx",
            expectedSha256 = "9e2449e1087496d8d4caba907f23e0bd3f78d91fa552479bb9c23ac09cbb1fd6"
        ),
        ModelAsset(
            relativePath = "parakeet/encoder.int8.onnx",
            url = "https://github.com/vlax03/drift-android/releases/download/models-v3/encoder.int8.onnx",
            expectedSha256 = "928beda4b0aeebed5f577a60d7047a798228073fc3d32782ed3e7526f5760353"
        ),
        ModelAsset(
            relativePath = "parakeet/decoder.int8.onnx",
            url = "https://github.com/vlax03/drift-android/releases/download/models-v3/decoder.int8.onnx",
            expectedSha256 = "4d097bae3bac5c96018d5293ba39f1b657296102b142affda40378f38b020f41"
        ),
        ModelAsset(
            relativePath = "parakeet/joiner.int8.onnx",
            url = "https://github.com/vlax03/drift-android/releases/download/models-v3/joiner.int8.onnx",
            expectedSha256 = "77a29f3e5ac7d37074e0af465391b80f314015d5b97f0f90c6c7767f1d56f428"
        ),
        ModelAsset(
            relativePath = "parakeet/tokens.txt",
            url = "https://github.com/vlax03/drift-android/releases/download/models-v3/tokens.txt",
            expectedSha256 = "ec182b70dd42113aff6c5372c75cac58c952443eb22322f57bbd7f53977d497d"
        ),
        ModelAsset(
            relativePath = "pyannote_segmentation.int8.onnx",
            url = "https://github.com/vlax03/drift-android/releases/download/models-v3/pyannote_segmentation.int8.onnx",
            expectedSha256 = "d582f4b4c6b48205de7e0643c57df0df5615a3c176189be3fc461e9d18827b5d"
        ),
        ModelAsset(
            relativePath = "speaker_en_eres2net.onnx",
            url = "https://github.com/vlax03/drift-android/releases/download/models-v3/speaker_en_eres2net.onnx",
            expectedSha256 = "c4947caf150b8502fdd75bbe4089b971ab1ec42e90ee3ba547faca2cde44d9ee"
        ),
        ModelAsset(
            relativePath = "voxlock/enroll.onnx",
            url = "https://github.com/vlax03/drift-android/releases/download/models-v3/enroll.onnx",
            expectedSha256 = "5d06048c156bb8cd422d29848e6d38fb26a7b39f6f7fd92eccf2a6ed1ce003c6"
        ),
        ModelAsset(
            relativePath = "voxlock/chunk_int8.onnx",
            url = "https://github.com/vlax03/drift-android/releases/download/models-v3/chunk_int8.onnx",
            expectedSha256 = "df61a9d0062b0adbcf1182302b1eb8b815f15ac47ea4923e8e164c1aff64121d"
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
                connectTimeout = 20_000
                readTimeout = 120_000
                setRequestProperty("User-Agent", "Drift-Android")
            }

            try {
                val status = conn.responseCode
                check(status in 200..299) {
                    "HTTP $status downloading ${asset.relativePath}"
                }
                val totalBytes = conn.contentLengthLong.coerceAtLeast(1L)
                var downloaded = 0L
                val buf = ByteArray(65_536)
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

        // Reclaim storage from legacy v0.1 / v0.2 model directories on upgrade
        listOf("models", "models_v2").forEach { legacy ->
            val legacyDir = File(modelsDir.parentFile, legacy)
            if (legacyDir.exists() && legacyDir.isDirectory) {
                runCatching { legacyDir.deleteRecursively() }
            }
        }
    }
}
