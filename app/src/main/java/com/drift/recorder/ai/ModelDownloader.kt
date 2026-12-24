package com.drift.recorder.ai

import android.app.ActivityManager
import android.content.Context
import android.os.StatFs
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

    private val appContext = context.applicationContext
    val modelsDir = File(appContext.filesDir, "models_v3").apply { mkdirs() }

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

    /**
     * Optional Heavy FP16 tier (~1.22 GB disk, ~1.6 GB RAM): full-precision Parakeet TDT 0.6B v2
     * weights with zero INT8 quantization loss for maximum transcription accuracy.
     */
    val heavyAsrAssets = listOf(
        ModelAsset(
            relativePath = "parakeet_fp16/encoder.fp16.onnx",
            url = "https://github.com/vlax03/drift-android/releases/download/models-v3-heavy/encoder.fp16.onnx",
            expectedSha256 = "bb1cc16e8223472b36bd637e2f77725d62b9895eaf609fec6cc91183e2753e38"
        ),
        ModelAsset(
            relativePath = "parakeet_fp16/decoder.fp16.onnx",
            url = "https://github.com/vlax03/drift-android/releases/download/models-v3-heavy/decoder.fp16.onnx",
            expectedSha256 = "45b04b71eb29dddeeb560e13a515291615bc541f8f5e9e336004956c0ce1a538"
        ),
        ModelAsset(
            relativePath = "parakeet_fp16/joiner.fp16.onnx",
            url = "https://github.com/vlax03/drift-android/releases/download/models-v3-heavy/joiner.fp16.onnx",
            expectedSha256 = "5d9d840eff9a3f3724ebce6d84c52038ee4664a08955c5a69d277f2d9733f9b1"
        )
    )

    fun areModelsReady(): Boolean = requiredAssets.all {
        val f = File(modelsDir, it.relativePath)
        f.exists() && f.length() > 0L
    }

    fun isHeavyModelReady(): Boolean = heavyAsrAssets.all {
        val f = File(modelsDir, it.relativePath)
        f.exists() && f.length() > 0L
    }

    fun deleteHeavyModel(): Long {
        val dir = File(modelsDir, "parakeet_fp16")
        if (!dir.exists()) return 0L
        val bytes = dir.walkBottomUp().filter { it.isFile }.sumOf { it.length() }
        runCatching { dir.deleteRecursively() }
        return bytes
    }

    fun availableStorageMb(): Long = runCatching {
        val stat = StatFs(modelsDir.path)
        (stat.availableBlocksLong * stat.blockSizeLong) / (1024L * 1024L)
    }.getOrDefault(Long.MAX_VALUE)

    fun hasRecommendedRamForHeavyModel(context: Context): Boolean = runCatching {
        val am = context.getSystemService(ActivityManager::class.java) ?: return@runCatching true
        val info = ActivityManager.MemoryInfo()
        am.getMemoryInfo(info)
        info.totalMem >= MIN_RECOMMENDED_HEAVY_RAM_BYTES
    }.getOrDefault(true)

    fun hasBundledStandardModels(): Boolean = runCatching {
        appContext.assets.open("models_v3/silero_vad.onnx").use { }
        appContext.assets.open("models_v3/parakeet/encoder.int8.onnx").use { }
        true
    }.getOrDefault(false)

    /**
     * Ensures the Standard offline model suite is ready on disk:
     * - If bundled inside the APK (`assets/models_v3/`), extracts locally in ~2-3 seconds with
     *   zero internet connection needed.
     * - Otherwise falls back to verified HTTPS download from GitHub Releases.
     */
    suspend fun ensureStandardModelsReady(
        onProgress: (completedFiles: Int, totalFiles: Int, fileProgress: Float, fileName: String) -> Unit
    ) {
        if (areModelsReady()) return
        if (hasBundledStandardModels()) {
            unpackBundledStandardModels(onProgress)
        } else {
            downloadMissingModels(onProgress)
        }
    }

    private suspend fun unpackBundledStandardModels(
        onProgress: (completedFiles: Int, totalFiles: Int, fileProgress: Float, fileName: String) -> Unit
    ) = withContext(Dispatchers.IO) {
        cleanupTempFiles()
        val freeMb = availableStorageMb()
        check(freeMb >= MIN_REQUIRED_STD_STORAGE_MB) {
            "Need at least $MIN_REQUIRED_STD_STORAGE_MB MB free storage to unpack models (only $freeMb MB available)"
        }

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
            val assetPath = "models_v3/${asset.relativePath}"
            val totalBytes = runCatching {
                appContext.assets.openFd(assetPath).use { it.length }
            }.getOrDefault(1L).coerceAtLeast(1L)

            try {
                var copied = 0L
                val buf = ByteArray(131_072)
                var lastUiUpdateMs = 0L

                appContext.assets.open(assetPath).use { input ->
                    temp.outputStream().use { out ->
                        while (true) {
                            val n = input.read(buf)
                            if (n <= 0) break
                            out.write(buf, 0, n)
                            copied += n
                            val now = System.currentTimeMillis()
                            if (now - lastUiUpdateMs >= 80L || copied >= totalBytes) {
                                lastUiUpdateMs = now
                                val frac = (copied.toFloat() / totalBytes).coerceIn(0f, 1f)
                                withContext(Dispatchers.Main) {
                                    onProgress(index, requiredAssets.size, frac, target.name)
                                }
                            }
                        }
                    }
                }

                if (target.exists()) target.delete()
                check(temp.renameTo(target)) {
                    "Failed to unpack ${asset.relativePath}"
                }
                withContext(Dispatchers.Main) {
                    onProgress(index + 1, requiredAssets.size, 1f, target.name)
                }
            } catch (e: Exception) {
                temp.delete()
                throw e
            }
        }

        cleanupLegacyModelDirs()
    }

    suspend fun downloadMissingModels(
        onProgress: (completedFiles: Int, totalFiles: Int, fileProgress: Float, fileName: String) -> Unit
    ) {
        if (!areModelsReady()) {
            cleanupTempFiles()
            val freeMb = availableStorageMb()
            check(freeMb >= MIN_REQUIRED_STD_STORAGE_MB) {
                "Need at least $MIN_REQUIRED_STD_STORAGE_MB MB free storage (only $freeMb MB available)"
            }
        }
        downloadAssetList(requiredAssets, onProgress)
        cleanupLegacyModelDirs()
    }

    private fun cleanupLegacyModelDirs() {
        // Reclaim storage from legacy v0.1 / v0.2 model directories on upgrade
        listOf("models", "models_v2").forEach { legacy ->
            val legacyDir = File(modelsDir.parentFile, legacy)
            if (legacyDir.exists() && legacyDir.isDirectory) {
                runCatching { legacyDir.deleteRecursively() }
            }
        }
    }

    suspend fun downloadHeavyModel(
        onProgress: (completedFiles: Int, totalFiles: Int, fileProgress: Float, fileName: String) -> Unit
    ) {
        if (!isHeavyModelReady()) {
            cleanupTempFiles()
            val freeMb = availableStorageMb()
            check(freeMb >= MIN_REQUIRED_HEAVY_STORAGE_MB) {
                "Need at least $MIN_REQUIRED_HEAVY_STORAGE_MB MB free storage (only $freeMb MB available)"
            }
        }
        downloadAssetList(heavyAsrAssets, onProgress)
    }

    private fun cleanupTempFiles() {
        runCatching {
            modelsDir.walkBottomUp()
                .filter { it.isFile && it.name.endsWith(".tmp") }
                .forEach { it.delete() }
        }
    }

    companion object {
        const val MIN_REQUIRED_STD_STORAGE_MB = 950L
        const val MIN_REQUIRED_HEAVY_STORAGE_MB = 1500L
        const val MIN_RECOMMENDED_HEAVY_RAM_BYTES = 3_500_000_000L
    }

    private suspend fun downloadAssetList(
        assets: List<ModelAsset>,
        onProgress: (completedFiles: Int, totalFiles: Int, fileProgress: Float, fileName: String) -> Unit
    ) = withContext(Dispatchers.IO) {
        assets.forEachIndexed { index, asset ->
            val target = File(modelsDir, asset.relativePath)
            if (target.exists() && target.length() > 0L) {
                withContext(Dispatchers.Main) {
                    onProgress(index + 1, assets.size, 1f, target.name)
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
                                    onProgress(index, assets.size, frac, target.name)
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
                    onProgress(index + 1, assets.size, 1f, target.name)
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
