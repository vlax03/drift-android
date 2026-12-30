package com.drift.recorder.ai

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

data class SummarizationProgressState(
    val activeRecordingId: String? = null,
    val stage: String = "",
    val progress: Float = 0f,
    val startedAtMs: Long = 0L
) {
    val isRunning: Boolean
        get() = !activeRecordingId.isNullOrBlank()
}

/**
 * Process-wide live state tracker for on-device summarization (both automatic Stage 2 after
 * transcription and manual REFRESH taps from Library).
 */
object SummarizationProgressTracker {

    private val _state = MutableStateFlow(SummarizationProgressState())
    val state: StateFlow<SummarizationProgressState> = _state.asStateFlow()

    val isRunning: Boolean
        get() = _state.value.isRunning

    fun isRecordingActive(recordingId: String): Boolean =
        _state.value.activeRecordingId == recordingId

    fun onStart(recordingId: String, stage: String = "Preparing summary...") {
        _state.value = SummarizationProgressState(
            activeRecordingId = recordingId,
            stage = stage,
            progress = 0.05f,
            startedAtMs = System.currentTimeMillis()
        )
    }

    fun onProgress(recordingId: String, stage: String, progress: Float) {
        val current = _state.value
        if (current.activeRecordingId != recordingId) return
        _state.value = current.copy(
            stage = stage,
            progress = progress.coerceIn(0f, 1f)
        )
    }

    fun onFinish(recordingId: String? = null) {
        if (recordingId == null || _state.value.activeRecordingId == recordingId) {
            _state.value = SummarizationProgressState()
        }
    }
}

/**
 * Enforces strict sequential execution across heavy native AI stages so ASR/diarization models
 * (~800 MB - 1.6 GB) and the on-device LiteRT-LM LLM (~950 MB - 1.2 GB) NEVER overlap in RAM
 * and background cloud/Drive syncs never collide with active AI processing.
 */
object AiPipelineGate {

    private val stageMutex = Mutex()

    val isAnyAiStageActive: Boolean
        get() = stageMutex.isLocked ||
            TranscriptionProgressTracker.isRunning ||
            SummarizationProgressTracker.isRunning

    /**
     * Runs a heavy AI stage (transcription or LLM summarization) exclusively.
     */
    suspend fun <T> withExclusiveAiStage(block: suspend () -> T): T =
        stageMutex.withLock { block() }

    /**
     * Non-blocking attempt for UI-triggered actions (e.g., manual summary refresh): returns null
     * immediately instead of piling up duplicate queued jobs when another AI stage is active.
     */
    suspend fun <T> tryWithExclusiveAiStage(block: suspend () -> T): T? {
        if (!stageMutex.tryLock()) return null
        return try {
            block()
        } finally {
            stageMutex.unlock()
        }
    }

    /**
     * Returns true when background cloud/Drive sync should defer (`Result.retry()`) so syncing
     * waits until transcription, summarization, and model transfers have completely finished.
     */
    fun shouldDeferBackgroundSync(isModelTransferBusy: Boolean): Boolean =
        isModelTransferBusy || isAnyAiStageActive
}
