package com.drift.recorder.ai

import android.content.Context
import android.os.PowerManager
import com.drift.recorder.audio.CaptureService
import com.drift.recorder.data.DriftLog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.Locale

enum class ModelTransferKind {
    NONE,
    PREPARING_STANDARD,
    DOWNLOADING_HEAVY,
    REMOVING_HEAVY,
    DOWNLOADING_SUMMARY,
    REMOVING_SUMMARY
}

data class ModelManagerState(
    val standardReady: Boolean = false,
    val heavyReady: Boolean = false,
    val summaryReady: Boolean = false,
    val transferKind: ModelTransferKind = ModelTransferKind.NONE,
    val progress: Float = 0f,
    val bytesTransferred: Long = 0L,
    val totalBytes: Long = 0L,
    val completedFiles: Int = 0,
    val totalFiles: Int = 0,
    val currentFileName: String = "",
    val statusText: String? = null,
    val errorMessage: String? = null
) {
    val isBusy: Boolean
        get() = transferKind != ModelTransferKind.NONE

    val isPreparingStandard: Boolean
        get() = transferKind == ModelTransferKind.PREPARING_STANDARD

    val isDownloadingHeavy: Boolean
        get() = transferKind == ModelTransferKind.DOWNLOADING_HEAVY

    val isRemovingHeavy: Boolean
        get() = transferKind == ModelTransferKind.REMOVING_HEAVY

    val isDownloadingSummary: Boolean
        get() = transferKind == ModelTransferKind.DOWNLOADING_SUMMARY

    val isRemovingSummary: Boolean
        get() = transferKind == ModelTransferKind.REMOVING_SUMMARY
}

/**
 * Process-wide singleton managing Standard, Heavy ASR, and On-Device AI Summary LLM model
 * transfers with strict mutual exclusion against recording, transcription, and summarization.
 *
 * - Runs in an application-scoped coroutine so ~1 GB downloads survive screen rotation or
 *   Activity recreation without corrupting files.
 * - Serializes all disk mutations via [transferMutex] and cleans up `.tmp` files on error/cancel.
 * - Exposes [state] so the entire app UI, [CaptureService], and [ChargingTranscriptionWorker]
 *   lock down cleanly while a model transfer is active.
 */
class ModelManager private constructor(context: Context) {

    private val appContext = context.applicationContext
    val downloader = ModelDownloader(appContext)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val transferMutex = Mutex()

    @Volatile
    private var activeJob: Job? = null

    private val _state = MutableStateFlow(
        ModelManagerState(
            standardReady = downloader.areModelsReady(),
            heavyReady = downloader.isHeavyModelReady(),
            summaryReady = downloader.isSummaryModelReady()
        )
    )
    val state: StateFlow<ModelManagerState> = _state.asStateFlow()

    val isBusy: Boolean
        get() = _state.value.isBusy

    fun refreshReadyFlags() {
        if (isBusy) return
        _state.update {
            it.copy(
                standardReady = downloader.areModelsReady(),
                heavyReady = downloader.isHeavyModelReady(),
                summaryReady = downloader.isSummaryModelReady()
            )
        }
    }

    fun prepareStandardModels() {
        if (isBusy || downloader.areModelsReady()) {
            refreshReadyFlags()
            return
        }
        if (CaptureService.isSessionActive) {
            DriftLog.w(LOG_CAT, "Blocked standard model setup: active capture session")
            _state.update {
                it.copy(errorMessage = "Finish your active recording before preparing models.")
            }
            return
        }

        val bundled = downloader.hasBundledStandardModels()
        activeJob = scope.launch {
            transferMutex.withLock {
                if (downloader.areModelsReady()) {
                    _state.update {
                        it.copy(
                            standardReady = true,
                            transferKind = ModelTransferKind.NONE,
                            statusText = null,
                            errorMessage = null
                        )
                    }
                    return@withLock
                }

                val startMs = System.currentTimeMillis()
                val freeMb = downloader.availableStorageMb()
                DriftLog.i(LOG_CAT, "Standard model setup start: bundled=$bundled freeStorageMb=$freeMb")
                val wakeLock = acquireDownloadWakeLock()
                _state.update {
                    it.copy(
                        transferKind = ModelTransferKind.PREPARING_STANDARD,
                        progress = 0f,
                        bytesTransferred = 0L,
                        totalBytes = 0L,
                        completedFiles = 0,
                        totalFiles = downloader.requiredAssets.size,
                        currentFileName = "",
                        statusText = if (bundled) "Preparing built-in Standard model..." else "Downloading Standard model...",
                        errorMessage = null
                    )
                }

                try {
                    downloader.ensureStandardModelsReadyDetailed { p ->
                        val overall = ((p.completedFiles + p.fileProgress) / p.totalFiles.coerceAtLeast(1).toFloat())
                            .coerceIn(0f, 1f)
                        _state.update {
                            it.copy(
                                progress = overall,
                                bytesTransferred = p.bytesTransferred,
                                totalBytes = p.totalBytes,
                                completedFiles = p.completedFiles,
                                totalFiles = p.totalFiles,
                                currentFileName = p.fileName,
                                statusText = if (bundled) {
                                    "Preparing ${p.fileName} (${p.completedFiles}/${p.totalFiles})"
                                } else {
                                    "Downloading ${p.fileName} (${p.completedFiles}/${p.totalFiles})"
                                }
                            )
                        }
                    }
                    val ready = downloader.areModelsReady()
                    DriftLog.i(LOG_CAT, "Standard model setup finished: ready=$ready elapsedMs=${System.currentTimeMillis() - startMs}")
                    _state.update {
                        it.copy(
                            standardReady = ready,
                            heavyReady = downloader.isHeavyModelReady(),
                            transferKind = ModelTransferKind.NONE,
                            progress = 1f,
                            statusText = null,
                            errorMessage = null
                        )
                    }
                } catch (ce: CancellationException) {
                    DriftLog.w(LOG_CAT, "Standard model setup cancelled; cleaning temp files")
                    downloader.cleanupTempFilesForAssets(downloader.requiredAssets)
                    _state.update {
                        it.copy(
                            standardReady = downloader.areModelsReady(),
                            transferKind = ModelTransferKind.NONE,
                            progress = 0f,
                            statusText = null,
                            errorMessage = "Model setup cancelled"
                        )
                    }
                    throw ce
                } catch (e: Throwable) {
                    DriftLog.e(LOG_CAT, "Standard model setup failed", e)
                    downloader.cleanupTempFilesForAssets(downloader.requiredAssets)
                    _state.update {
                        it.copy(
                            standardReady = downloader.areModelsReady(),
                            transferKind = ModelTransferKind.NONE,
                            progress = 0f,
                            statusText = null,
                            errorMessage = "Setup failed: ${e.message ?: "unknown error"}"
                        )
                    }
                } finally {
                    releaseWakeLock(wakeLock)
                    activeJob = null
                }
            }
        }
    }

    /**
     * Downloads the Heavy FP16 ASR model (~1.22 GB) while locking down recording, playback,
     * and background transcription to guarantee file integrity.
     */
    fun startHeavyModelDownload(onBlocked: ((String) -> Unit)? = null) {
        if (isBusy) return
        if (CaptureService.isSessionActive) {
            DriftLog.w(LOG_CAT, "Blocked heavy model download: active capture session")
            val msg = "Stop and save your active recording before downloading the Heavy model."
            _state.update { it.copy(errorMessage = msg) }
            onBlocked?.invoke(msg)
            return
        }
        if (AiPipelineGate.isAnyAiStageActive) {
            DriftLog.w(LOG_CAT, "Blocked heavy model download: active AI stage running")
            val msg = "Wait for active transcription or summarization to finish before downloading the Heavy model."
            _state.update { it.copy(errorMessage = msg) }
            onBlocked?.invoke(msg)
            return
        }

        // Cancel any queued (idle) WorkManager transcription so it cannot start mid-download
        ChargingTranscriptionWorker.cancelPendingWork(appContext)

        activeJob = scope.launch {
            transferMutex.withLock {
                if (downloader.isHeavyModelReady()) {
                    _state.update {
                        it.copy(
                            heavyReady = true,
                            transferKind = ModelTransferKind.NONE,
                            statusText = null,
                            errorMessage = null
                        )
                    }
                    return@withLock
                }

                val startMs = System.currentTimeMillis()
                val freeMb = downloader.availableStorageMb()
                val ramOk = downloader.hasRecommendedRamForHeavyModel(appContext)
                DriftLog.i(LOG_CAT, "Heavy FP16 download start: freeStorageMb=$freeMb recommendedRam=$ramOk")
                val wakeLock = acquireDownloadWakeLock()
                _state.update {
                    it.copy(
                        transferKind = ModelTransferKind.DOWNLOADING_HEAVY,
                        progress = 0f,
                        bytesTransferred = 0L,
                        totalBytes = 0L,
                        completedFiles = 0,
                        totalFiles = downloader.heavyAsrAssets.size,
                        currentFileName = "",
                        statusText = "Starting Heavy FP16 model download...",
                        errorMessage = null
                    )
                }

                try {
                    downloader.downloadHeavyModelDetailed { p ->
                        val overall = ((p.completedFiles + p.fileProgress) / p.totalFiles.coerceAtLeast(1).toFloat())
                            .coerceIn(0f, 1f)
                        _state.update {
                            it.copy(
                                progress = overall,
                                bytesTransferred = p.bytesTransferred,
                                totalBytes = p.totalBytes,
                                completedFiles = p.completedFiles,
                                totalFiles = p.totalFiles,
                                currentFileName = p.fileName,
                                statusText = "Downloading ${p.fileName} (${p.completedFiles}/${p.totalFiles})"
                            )
                        }
                    }
                    val ready = downloader.isHeavyModelReady()
                    DriftLog.i(LOG_CAT, "Heavy FP16 download finished: ready=$ready elapsedMs=${System.currentTimeMillis() - startMs}")
                    _state.update {
                        it.copy(
                            standardReady = downloader.areModelsReady(),
                            heavyReady = ready,
                            summaryReady = downloader.isSummaryModelReady(),
                            transferKind = ModelTransferKind.NONE,
                            progress = 1f,
                            statusText = null,
                            errorMessage = null
                        )
                    }
                } catch (ce: CancellationException) {
                    DriftLog.w(LOG_CAT, "Heavy FP16 download cancelled by user; cleaning temp files")
                    downloader.cleanupTempFilesForAssets(downloader.heavyAsrAssets)
                    _state.update {
                        it.copy(
                            heavyReady = downloader.isHeavyModelReady(),
                            transferKind = ModelTransferKind.NONE,
                            progress = 0f,
                            bytesTransferred = 0L,
                            totalBytes = 0L,
                            statusText = null,
                            errorMessage = "Heavy model download cancelled"
                        )
                    }
                    throw ce
                } catch (e: Throwable) {
                    DriftLog.e(LOG_CAT, "Heavy FP16 download failed", e)
                    downloader.cleanupTempFilesForAssets(downloader.heavyAsrAssets)
                    _state.update {
                        it.copy(
                            heavyReady = downloader.isHeavyModelReady(),
                            transferKind = ModelTransferKind.NONE,
                            progress = 0f,
                            bytesTransferred = 0L,
                            totalBytes = 0L,
                            statusText = null,
                            errorMessage = "Download failed: ${e.message ?: "check internet & storage"}"
                        )
                    }
                } finally {
                    releaseWakeLock(wakeLock)
                    activeJob = null
                }
            }
        }
    }

    /**
     * Safely removes Heavy FP16 weights only when no transcription is actively reading them.
     */
    fun removeHeavyModel(onRemoved: () -> Unit = {}) {
        if (isBusy) return
        if (AiPipelineGate.isAnyAiStageActive) {
            DriftLog.w(LOG_CAT, "Blocked heavy model removal: active AI stage running")
            _state.update {
                it.copy(errorMessage = "Wait for active transcription or summarization to finish before removing the Heavy model.")
            }
            return
        }

        activeJob = scope.launch {
            transferMutex.withLock {
                _state.update {
                    it.copy(
                        transferKind = ModelTransferKind.REMOVING_HEAVY,
                        statusText = "Removing Heavy model files...",
                        errorMessage = null
                    )
                }
                try {
                    val freedBytes = downloader.deleteHeavyModel()
                    DriftLog.i(LOG_CAT, "Heavy FP16 model removed: freed=${formatBytes(freedBytes)}")
                    onRemoved()
                } finally {
                    _state.update {
                        it.copy(
                            heavyReady = downloader.isHeavyModelReady(),
                            transferKind = ModelTransferKind.NONE,
                            progress = 0f,
                            bytesTransferred = 0L,
                            totalBytes = 0L,
                            statusText = null
                        )
                    }
                    activeJob = null
                }
            }
        }
    }

    /**
     * Downloads the optional On-Device AI Summary LLM (Qwen3 1.7B INT4, ~977 MB) while locking
     * down recording, playback, transcription, and summarization to protect file integrity.
     */
    fun startSummaryModelDownload(onBlocked: ((String) -> Unit)? = null) {
        if (isBusy) return
        if (CaptureService.isSessionActive) {
            DriftLog.w(LOG_CAT, "Blocked summary model download: active capture session")
            val msg = "Stop and save your active recording before downloading the AI Summary model."
            _state.update { it.copy(errorMessage = msg) }
            onBlocked?.invoke(msg)
            return
        }
        if (AiPipelineGate.isAnyAiStageActive) {
            DriftLog.w(LOG_CAT, "Blocked summary model download: active AI stage running")
            val msg = "Wait for active transcription or summarization to finish before downloading the AI Summary model."
            _state.update { it.copy(errorMessage = msg) }
            onBlocked?.invoke(msg)
            return
        }

        ChargingTranscriptionWorker.cancelPendingWork(appContext)

        activeJob = scope.launch {
            transferMutex.withLock {
                if (downloader.isSummaryModelReady()) {
                    _state.update {
                        it.copy(
                            summaryReady = true,
                            transferKind = ModelTransferKind.NONE,
                            statusText = null,
                            errorMessage = null
                        )
                    }
                    return@withLock
                }

                val startMs = System.currentTimeMillis()
                val freeMb = downloader.availableStorageMb()
                val ramOk = downloader.hasRecommendedRamForSummaryModel(appContext)
                DriftLog.i(LOG_CAT, "AI Summary LLM download start: freeStorageMb=$freeMb recommendedRam=$ramOk")
                val wakeLock = acquireDownloadWakeLock()
                _state.update {
                    it.copy(
                        transferKind = ModelTransferKind.DOWNLOADING_SUMMARY,
                        progress = 0f,
                        bytesTransferred = 0L,
                        totalBytes = 0L,
                        completedFiles = 0,
                        totalFiles = downloader.summaryLlmAssets.size,
                        currentFileName = "",
                        statusText = "Starting ${ModelDownloader.SUMMARY_LLM_DISPLAY_NAME} AI summary model download...",
                        errorMessage = null
                    )
                }

                try {
                    downloader.downloadSummaryModelDetailed { p ->
                        val overall = ((p.completedFiles + p.fileProgress) / p.totalFiles.coerceAtLeast(1).toFloat())
                            .coerceIn(0f, 1f)
                        _state.update {
                            it.copy(
                                progress = overall,
                                bytesTransferred = p.bytesTransferred,
                                totalBytes = p.totalBytes,
                                completedFiles = p.completedFiles,
                                totalFiles = p.totalFiles,
                                currentFileName = p.fileName,
                                statusText = "Downloading ${ModelDownloader.SUMMARY_LLM_DISPLAY_NAME} (${p.completedFiles}/${p.totalFiles})"
                            )
                        }
                    }
                    val ready = downloader.isSummaryModelReady()
                    DriftLog.i(LOG_CAT, "AI Summary LLM download finished: ready=$ready elapsedMs=${System.currentTimeMillis() - startMs}")
                    _state.update {
                        it.copy(
                            standardReady = downloader.areModelsReady(),
                            heavyReady = downloader.isHeavyModelReady(),
                            summaryReady = ready,
                            transferKind = ModelTransferKind.NONE,
                            progress = 1f,
                            statusText = null,
                            errorMessage = null
                        )
                    }
                } catch (ce: CancellationException) {
                    DriftLog.w(LOG_CAT, "AI Summary LLM download cancelled by user; cleaning temp files")
                    downloader.cleanupTempFilesForAssets(downloader.summaryLlmAssets)
                    _state.update {
                        it.copy(
                            summaryReady = downloader.isSummaryModelReady(),
                            transferKind = ModelTransferKind.NONE,
                            progress = 0f,
                            bytesTransferred = 0L,
                            totalBytes = 0L,
                            statusText = null,
                            errorMessage = "AI Summary model download cancelled"
                        )
                    }
                    throw ce
                } catch (e: Throwable) {
                    DriftLog.e(LOG_CAT, "AI Summary LLM download failed", e)
                    downloader.cleanupTempFilesForAssets(downloader.summaryLlmAssets)
                    _state.update {
                        it.copy(
                            summaryReady = downloader.isSummaryModelReady(),
                            transferKind = ModelTransferKind.NONE,
                            progress = 0f,
                            bytesTransferred = 0L,
                            totalBytes = 0L,
                            statusText = null,
                            errorMessage = "Download failed: ${e.message ?: "check internet & storage"}"
                        )
                    }
                } finally {
                    releaseWakeLock(wakeLock)
                    activeJob = null
                }
            }
        }
    }

    /**
     * Safely removes the On-Device AI Summary LLM weights when no AI stage is actively using them.
     */
    fun removeSummaryModel(onRemoved: () -> Unit = {}) {
        if (isBusy) return
        if (AiPipelineGate.isAnyAiStageActive) {
            DriftLog.w(LOG_CAT, "Blocked summary model removal: active AI stage running")
            _state.update {
                it.copy(errorMessage = "Wait for active transcription or summarization to finish before removing the AI Summary model.")
            }
            return
        }

        activeJob = scope.launch {
            transferMutex.withLock {
                _state.update {
                    it.copy(
                        transferKind = ModelTransferKind.REMOVING_SUMMARY,
                        statusText = "Removing AI Summary model files...",
                        errorMessage = null
                    )
                }
                try {
                    val freedBytes = downloader.deleteSummaryModel()
                    DriftLog.i(LOG_CAT, "AI Summary LLM removed: freed=${formatBytes(freedBytes)}")
                    onRemoved()
                } finally {
                    _state.update {
                        it.copy(
                            summaryReady = downloader.isSummaryModelReady(),
                            transferKind = ModelTransferKind.NONE,
                            progress = 0f,
                            bytesTransferred = 0L,
                            totalBytes = 0L,
                            statusText = null
                        )
                    }
                    activeJob = null
                }
            }
        }
    }

    fun cancelActiveTransfer() {
        val job = activeJob
        if (job != null && job.isActive) {
            DriftLog.i(LOG_CAT, "Cancel requested for transferKind=${_state.value.transferKind}")
            _state.update { it.copy(statusText = "Cancelling download and cleaning up...") }
            job.cancel()
        }
    }

    fun clearError() {
        _state.update { it.copy(errorMessage = null) }
    }

    private fun acquireDownloadWakeLock(): PowerManager.WakeLock? = runCatching {
        val pm = appContext.getSystemService(PowerManager::class.java)
        pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Drift::ModelDownloadWakeLock")?.apply {
            acquire(30 * 60 * 1000L) // 30-minute safety cap
        }
    }.getOrNull()

    private fun releaseWakeLock(wl: PowerManager.WakeLock?) {
        runCatching { if (wl?.isHeld == true) wl.release() }
    }

    companion object {
        private const val LOG_CAT = "ModelManager"

        @Volatile
        private var instance: ModelManager? = null

        fun get(context: Context): ModelManager =
            instance ?: synchronized(this) {
                instance ?: ModelManager(context.applicationContext).also { instance = it }
            }

        fun formatTransferSize(bytesDownloaded: Long, totalBytes: Long): String {
            if (totalBytes <= 1L && bytesDownloaded <= 0L) return ""
            val dl = formatBytes(bytesDownloaded)
            return if (totalBytes > 1L) "$dl / ${formatBytes(totalBytes)}" else dl
        }

        fun formatBytes(bytes: Long): String {
            val safe = bytes.coerceAtLeast(0L)
            return when {
                safe >= 1_073_741_824L -> String.format(Locale.US, "%.2f GB", safe / 1_073_741_824.0)
                safe >= 1_048_576L -> String.format(Locale.US, "%.1f MB", safe / 1_048_576.0)
                safe >= 1_024L -> String.format(Locale.US, "%d KB", safe / 1_024L)
                else -> "$safe B"
            }
        }
    }
}
