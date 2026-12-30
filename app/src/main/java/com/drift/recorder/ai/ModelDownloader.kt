package com.drift.recorder.ai

import android.app.ActivityManager
import android.content.Context
import android.os.StatFs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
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

data class ModelTransferProgress(
    val completedFiles: Int,
    val totalFiles: Int,
    val fileProgress: Float,
    val fileName: String,
    val bytesTransferred: Long = 0L,
    val totalBytes: Long = 0L
)

class ModelDownloader(context: Context) {

    private val appContext = context.applicationContext
    val modelsDir = File(appContext.filesDir, "models_v3").apply { mkdirs() }

    val requiredAssets: List<ModelAsset> = STANDARD_ASSETS

    /**
     * Optional Heavy FP16 tier (~1.22 GB disk, ~1.6 GB RAM): full-precision Parakeet TDT 0.6B v2
     * weights with zero INT8 quantization loss for maximum transcription accuracy.
     */
    val heavyAsrAssets: List<ModelAsset> = HEAVY_ASR_ASSETS

    /**
     * Optional On-Device AI Summary LLM (~977 MB disk, ~1.1 GB peak RAM): Qwen3 1.7B INT4
     * LiteRT-LM bundle for coherent abstractive meeting summaries, decisions, and action items.
     */
    val summaryLlmAssets: List<ModelAsset> = SUMMARY_LLM_ASSETS

    private val standardManifestFile = File(modelsDir, STANDARD_MANIFEST_NAME)
    private val heavyManifestFile = File(modelsDir, HEAVY_MANIFEST_NAME)
    private val summaryManifestFile = File(modelsDir, SUMMARY_MANIFEST_NAME)

    fun areModelsReady(): Boolean = verifyAssetSuite(requiredAssets, standardManifestFile)

    fun isHeavyModelReady(): Boolean {
        val heavyDir = File(modelsDir, "parakeet_fp16")
        val hasInFlightTmp = heavyDir.exists() &&
            heavyDir.listFiles()?.any { it.isFile && it.name.endsWith(".tmp") } == true
        if (hasInFlightTmp) return false
        return verifyAssetSuite(heavyAsrAssets, heavyManifestFile)
    }

    fun summaryLlmFile(): File = File(modelsDir, SUMMARY_LLM_RELATIVE_PATH)

    fun isSummaryModelReady(): Boolean {
        val llmDir = File(modelsDir, "llm")
        val hasInFlightTmp = llmDir.exists() &&
            llmDir.listFiles()?.any { it.isFile && it.name.endsWith(".tmp") } == true
        if (hasInFlightTmp) return false
        return verifyAssetSuite(summaryLlmAssets, summaryManifestFile)
    }

    fun deleteHeavyModel(): Long {
        val dir = File(modelsDir, "parakeet_fp16")
        var bytes = 0L
        if (dir.exists()) {
            bytes = dir.walkBottomUp().filter { it.isFile }.sumOf { it.length() }
            runCatching { dir.deleteRecursively() }
        }
        runCatching { if (heavyManifestFile.exists()) heavyManifestFile.delete() }
        return bytes
    }

    fun deleteSummaryModel(): Long {
        val dir = File(modelsDir, "llm")
        var bytes = 0L
        if (dir.exists()) {
            bytes = dir.walkBottomUp().filter { it.isFile }.sumOf { it.length() }
            runCatching { dir.deleteRecursively() }
        }
        runCatching { if (summaryManifestFile.exists()) summaryManifestFile.delete() }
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

    fun hasRecommendedRamForSummaryModel(context: Context): Boolean = runCatching {
        val am = context.getSystemService(ActivityManager::class.java) ?: return@runCatching true
        val info = ActivityManager.MemoryInfo()
        am.getMemoryInfo(info)
        info.totalMem >= MIN_RECOMMENDED_SUMMARY_RAM_BYTES
    }.getOrDefault(true)

    /**
     * Checks live available device memory immediately before loading FP16 ONNX weights so
     * transcription can fall back to Standard INT8 cleanly instead of hitting the Linux LMK
     * killer (SIGKILL) on tight-RAM devices.
     */
    fun hasAvailableRamForHeavyModel(context: Context): Boolean = runCatching {
        val am = context.getSystemService(ActivityManager::class.java) ?: return@runCatching true
        val info = ActivityManager.MemoryInfo()
        am.getMemoryInfo(info)
        !info.lowMemory &&
            info.totalMem >= MIN_RECOMMENDED_HEAVY_RAM_BYTES &&
            info.availMem >= MIN_AVAILABLE_HEAVY_RAM_BYTES
    }.getOrDefault(false)

    /**
     * Checks live available device RAM right before loading the LiteRT-LM summary model
     * (after ASR weights have already been freed) so low-RAM devices fall back gracefully
     * instead of triggering an OOM / LMK kill.
     */
    fun hasAvailableRamForSummaryModel(context: Context): Boolean = runCatching {
        val am = context.getSystemService(ActivityManager::class.java) ?: return@runCatching true
        val info = ActivityManager.MemoryInfo()
        am.getMemoryInfo(info)
        !info.lowMemory &&
            info.totalMem >= MIN_RECOMMENDED_SUMMARY_RAM_BYTES &&
            info.availMem >= MIN_AVAILABLE_SUMMARY_RAM_BYTES
    }.getOrDefault(false)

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
        ensureStandardModelsReadyDetailed { p ->
            onProgress(p.completedFiles, p.totalFiles, p.fileProgress, p.fileName)
        }
    }

    suspend fun ensureStandardModelsReadyDetailed(
        onProgress: (ModelTransferProgress) -> Unit
    ) {
        if (areModelsReady()) return
        if (hasBundledStandardModels()) {
            unpackBundledStandardModels(onProgress)
        } else {
            downloadMissingModelsDetailed(onProgress)
        }
    }

    private suspend fun unpackBundledStandardModels(
        onProgress: (ModelTransferProgress) -> Unit
    ) = withContext(Dispatchers.IO) {
        cleanupTempFilesForAssets(requiredAssets)
        val freeMb = availableStorageMb()
        check(freeMb >= MIN_REQUIRED_STD_STORAGE_MB) {
            "Need at least $MIN_REQUIRED_STD_STORAGE_MB MB free storage to unpack models (only $freeMb MB available)"
        }

        val verifiedManifest = readManifest(standardManifestFile)
        requiredAssets.forEachIndexed { index, asset ->
            currentCoroutineContext().ensureActive()
            val target = File(modelsDir, asset.relativePath)
            if (isAssetPresentAndConsistent(target, asset, verifiedManifest)) {
                withContext(Dispatchers.Main) {
                    onProgress(ModelTransferProgress(index + 1, requiredAssets.size, 1f, target.name))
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
                            currentCoroutineContext().ensureActive()
                            val n = input.read(buf)
                            if (n <= 0) break
                            out.write(buf, 0, n)
                            copied += n
                            val now = System.currentTimeMillis()
                            if (now - lastUiUpdateMs >= 80L || copied >= totalBytes) {
                                lastUiUpdateMs = now
                                val frac = (copied.toFloat() / totalBytes).coerceIn(0f, 1f)
                                withContext(Dispatchers.Main) {
                                    onProgress(
                                        ModelTransferProgress(
                                            completedFiles = index,
                                            totalFiles = requiredAssets.size,
                                            fileProgress = frac,
                                            fileName = target.name,
                                            bytesTransferred = copied,
                                            totalBytes = totalBytes
                                        )
                                    )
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
                    onProgress(
                        ModelTransferProgress(
                            completedFiles = index + 1,
                            totalFiles = requiredAssets.size,
                            fileProgress = 1f,
                            fileName = target.name,
                            bytesTransferred = copied,
                            totalBytes = totalBytes
                        )
                    )
                }
            } catch (e: Throwable) {
                runCatching { temp.delete() }
                throw e
            }
        }

        writeManifest(requiredAssets, standardManifestFile)
        cleanupLegacyModelDirs()
    }

    suspend fun downloadMissingModels(
        onProgress: (completedFiles: Int, totalFiles: Int, fileProgress: Float, fileName: String) -> Unit
    ) {
        downloadMissingModelsDetailed { p ->
            onProgress(p.completedFiles, p.totalFiles, p.fileProgress, p.fileName)
        }
    }

    suspend fun downloadMissingModelsDetailed(
        onProgress: (ModelTransferProgress) -> Unit
    ) {
        if (!areModelsReady()) {
            cleanupTempFilesForAssets(requiredAssets)
            val freeMb = availableStorageMb()
            check(freeMb >= MIN_REQUIRED_STD_STORAGE_MB) {
                "Need at least $MIN_REQUIRED_STD_STORAGE_MB MB free storage (only $freeMb MB available)"
            }
        }
        downloadAssetList(requiredAssets, standardManifestFile, onProgress)
        writeManifest(requiredAssets, standardManifestFile)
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
        downloadHeavyModelDetailed { p ->
            onProgress(p.completedFiles, p.totalFiles, p.fileProgress, p.fileName)
        }
    }

    suspend fun downloadHeavyModelDetailed(
        onProgress: (ModelTransferProgress) -> Unit
    ) {
        if (!isHeavyModelReady()) {
            cleanupTempFilesForAssets(heavyAsrAssets)
            val freeMb = availableStorageMb()
            check(freeMb >= MIN_REQUIRED_HEAVY_STORAGE_MB) {
                "Need at least $MIN_REQUIRED_HEAVY_STORAGE_MB MB free storage (only $freeMb MB available)"
            }
        }
        downloadAssetList(heavyAsrAssets, heavyManifestFile, onProgress)
        writeManifest(heavyAsrAssets, heavyManifestFile)
    }

    suspend fun downloadSummaryModelDetailed(
        onProgress: (ModelTransferProgress) -> Unit
    ) {
        if (!isSummaryModelReady()) {
            cleanupTempFilesForAssets(summaryLlmAssets)
            val freeMb = availableStorageMb()
            check(freeMb >= MIN_REQUIRED_SUMMARY_STORAGE_MB) {
                "Need at least $MIN_REQUIRED_SUMMARY_STORAGE_MB MB free storage (only $freeMb MB available)"
            }
        }
        downloadAssetList(summaryLlmAssets, summaryManifestFile, onProgress)
        writeManifest(summaryLlmAssets, summaryManifestFile)
    }

    fun cleanupTempFilesForAssets(assets: List<ModelAsset>) {
        assets.forEach { asset ->
            val target = File(modelsDir, asset.relativePath)
            val temp = File(target.parentFile, "${target.name}.tmp")
            if (temp.exists()) {
                runCatching { temp.delete() }
            }
        }
    }

    private fun verifyAssetSuite(assets: List<ModelAsset>, manifestFile: File): Boolean {
        val manifest = readManifest(manifestFile)
        return assets.all { asset ->
            val f = File(modelsDir, asset.relativePath)
            val ok = isAssetPresentAndConsistent(f, asset, manifest)
            if (!ok && f.exists()) {
                com.drift.recorder.data.DriftLog.w(
                    "ModelDownload",
                    "Asset failed integrity check: ${asset.relativePath} actualBytes=${f.length()} expected=${manifest[asset.relativePath]?.first}"
                )
            }
            ok
        }
    }

    private fun isAssetPresentAndConsistent(
        target: File,
        asset: ModelAsset,
        manifest: Map<String, Pair<Long, String>>
    ): Boolean = isAssetConsistent(
        exists = target.exists(),
        actualLength = if (target.exists()) target.length() else 0L,
        expectedSha256 = asset.expectedSha256,
        manifestEntry = manifest[asset.relativePath]
    )

    private fun readManifest(manifestFile: File): Map<String, Pair<Long, String>> {
        if (!manifestFile.exists()) return emptyMap()
        return runCatching { parseManifestContent(manifestFile.readText()) }.getOrDefault(emptyMap())
    }

    private fun writeManifest(assets: List<ModelAsset>, manifestFile: File) {
        runCatching {
            val entries = assets.map { asset ->
                val f = File(modelsDir, asset.relativePath)
                Triple(asset.relativePath, f.length(), asset.expectedSha256)
            }
            val content = formatManifestContent(entries)
            val tmp = File(manifestFile.parentFile, "${manifestFile.name}.tmp")
            tmp.writeText(content)
            if (manifestFile.exists()) manifestFile.delete()
            tmp.renameTo(manifestFile)
        }
    }

    companion object {
        const val MIN_REQUIRED_STD_STORAGE_MB = 950L
        const val MIN_REQUIRED_HEAVY_STORAGE_MB = 1500L
        const val MIN_REQUIRED_SUMMARY_STORAGE_MB = 1200L
        // FP16 Parakeet 0.6B needs ~1.6 GB native RAM; 6 GB+ total & >=1.8 GB available avoids LMK SIGKILL
        const val MIN_RECOMMENDED_HEAVY_RAM_BYTES = 5_500_000_000L
        const val MIN_AVAILABLE_HEAVY_RAM_BYTES = 1_800_000_000L
        // Qwen3 1.7B INT4 via LiteRT-LM uses ~0.9-1.1 GB peak RSS on GPU/CPU; keep >=1.4 GB live headroom
        const val MIN_RECOMMENDED_SUMMARY_RAM_BYTES = 5_500_000_000L
        const val MIN_AVAILABLE_SUMMARY_RAM_BYTES = 1_400_000_000L
        const val SUMMARY_LLM_RELATIVE_PATH = "llm/qwen3_1.7b_q4.litertlm"
        const val SUMMARY_LLM_DISPLAY_NAME = "Qwen3 1.7B"
        private const val STANDARD_MANIFEST_NAME = "standard.verified"
        private const val HEAVY_MANIFEST_NAME = "heavy.verified"
        private const val SUMMARY_MANIFEST_NAME = "summary_llm.verified"

        val STANDARD_ASSETS: List<ModelAsset> = listOf(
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

        val HEAVY_ASR_ASSETS: List<ModelAsset> = listOf(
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

        /**
         * Apache-2.0 ungated Qwen3 1.7B dynamic INT4 LiteRT-LM bundle pinned to commit 87603f0
         * (4096-token context, updated LlmMetadata for litertlm-android 0.18+, GPU & CPU ready).
         */
        val SUMMARY_LLM_ASSETS: List<ModelAsset> = listOf(
            ModelAsset(
                relativePath = SUMMARY_LLM_RELATIVE_PATH,
                url = "https://huggingface.co/litert-community/Qwen3-1.7B/resolve/87603f0ff3fe74b9b77ed0477edb773b4b596f32/Qwen3-1.7B_dynamic_wi4b32_afp32.litertlm",
                expectedSha256 = "2a72330b504a6596d53a2c00923c57173b10f1b83e6a541213ffec08d1fc5de8"
            )
        )

        internal fun formatManifestContent(entries: List<Triple<String, Long, String>>): String =
            entries.joinToString("\n") { (path, size, sha) -> "$path=$size:$sha" }

        internal fun parseManifestContent(content: String): Map<String, Pair<Long, String>> = buildMap {
            content.lineSequence().forEach { line ->
                val eq = line.indexOf('=')
                if (eq <= 0) return@forEach
                val path = line.substring(0, eq).trim()
                val parts = line.substring(eq + 1).split(':')
                if (parts.size == 2) {
                    val size = parts[0].toLongOrNull() ?: return@forEach
                    val sha = parts[1].trim()
                    if (path.isNotEmpty() && size > 0L && sha.isNotEmpty()) {
                        put(path, size to sha)
                    }
                }
            }
        }

        internal fun isAssetConsistent(
            exists: Boolean,
            actualLength: Long,
            expectedSha256: String,
            manifestEntry: Pair<Long, String>?
        ): Boolean {
            if (!exists || actualLength <= 0L) return false
            if (manifestEntry == null) return true // Backwards-compatible with pre-manifest installs
            val (expectedSize, recordedHash) = manifestEntry
            return actualLength == expectedSize &&
                recordedHash.equals(expectedSha256, ignoreCase = true)
        }
    }

    private suspend fun downloadAssetList(
        assets: List<ModelAsset>,
        manifestFile: File,
        onProgress: (ModelTransferProgress) -> Unit
    ) = withContext(Dispatchers.IO) {
        val manifest = readManifest(manifestFile)
        assets.forEachIndexed { index, asset ->
            currentCoroutineContext().ensureActive()
            val target = File(modelsDir, asset.relativePath)
            if (isAssetPresentAndConsistent(target, asset, manifest)) {
                withContext(Dispatchers.Main) {
                    onProgress(
                        ModelTransferProgress(
                            completedFiles = index + 1,
                            totalFiles = assets.size,
                            fileProgress = 1f,
                            fileName = target.name,
                            bytesTransferred = target.length(),
                            totalBytes = target.length()
                        )
                    )
                }
                return@forEachIndexed
            }

            target.parentFile?.mkdirs()
            val temp = File(target.parentFile, "${target.name}.tmp")
            val digest = MessageDigest.getInstance("SHA-256")

            val conn = (URL(asset.url).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = true
                connectTimeout = 20_000
                readTimeout = 60_000
                setRequestProperty("User-Agent", "Drift-Android")
            }

            try {
                currentCoroutineContext().ensureActive()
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
                            currentCoroutineContext().ensureActive()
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
                                    onProgress(
                                        ModelTransferProgress(
                                            completedFiles = index,
                                            totalFiles = assets.size,
                                            fileProgress = frac,
                                            fileName = target.name,
                                            bytesTransferred = downloaded,
                                            totalBytes = totalBytes
                                        )
                                    )
                                }
                            }
                        }
                        out.fd.sync()
                    }
                }

                currentCoroutineContext().ensureActive()
                val actualHash = digest.digest().joinToString("") { "%02x".format(it) }
                check(actualHash.equals(asset.expectedSha256, ignoreCase = true)) {
                    "Checksum mismatch for ${asset.relativePath}"
                }
                if (target.exists()) target.delete()
                check(temp.renameTo(target)) {
                    "Failed to save ${asset.relativePath}"
                }
                withContext(Dispatchers.Main) {
                    onProgress(
                        ModelTransferProgress(
                            completedFiles = index + 1,
                            totalFiles = assets.size,
                            fileProgress = 1f,
                            fileName = target.name,
                            bytesTransferred = downloaded,
                            totalBytes = totalBytes
                        )
                    )
                }
            } catch (e: Throwable) {
                runCatching { temp.delete() }
                throw e
            } finally {
                conn.disconnect()
            }
        }
    }
}
