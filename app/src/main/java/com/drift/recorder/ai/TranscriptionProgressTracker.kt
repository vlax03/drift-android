package com.drift.recorder.ai

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class TranscriptionProgressState(
    val activeRecordingId: String? = null,
    val recordingTitle: String = "",
    val stage: String = "",
    val progress: Float = 0f,
    val currentWindow: Int = 0,
    val totalWindows: Int = 0,
    val startedAtMs: Long = 0L
) {
    val isRunning: Boolean
        get() = !activeRecordingId.isNullOrBlank()
}

/**
 * Process-wide live state tracker for background transcription.
 *
 * Allows:
 * - LibraryScreen to distinguish an actively-running worker from a stale/interrupted DB
 *   `TRANSCRIBING` row left behind after an OS kill (so the user is never locked out of Retry).
 * - LibraryScreen to display live percentage + stage progress and a Cancel button.
 * - ModelManager to prevent deleting/modifying ONNX weights while native inference is running.
 */
object TranscriptionProgressTracker {

    private val _state = MutableStateFlow(TranscriptionProgressState())
    val state: StateFlow<TranscriptionProgressState> = _state.asStateFlow()

    val isRunning: Boolean
        get() = _state.value.isRunning

    fun isRecordingActive(recordingId: String): Boolean =
        _state.value.activeRecordingId == recordingId

    fun onStart(recordingId: String, title: String, totalWindows: Int = 1) {
        _state.value = TranscriptionProgressState(
            activeRecordingId = recordingId,
            recordingTitle = title,
            stage = "Preparing audio...",
            progress = 0.02f,
            currentWindow = 1,
            totalWindows = totalWindows.coerceAtLeast(1),
            startedAtMs = System.currentTimeMillis()
        )
    }

    fun onProgress(
        recordingId: String,
        stage: String,
        progress: Float,
        currentWindow: Int = _state.value.currentWindow,
        totalWindows: Int = _state.value.totalWindows
    ) {
        val current = _state.value
        if (current.activeRecordingId != recordingId) return
        _state.value = current.copy(
            stage = stage,
            progress = progress.coerceIn(0f, 1f),
            currentWindow = currentWindow.coerceAtLeast(1),
            totalWindows = totalWindows.coerceAtLeast(1)
        )
    }

    fun onFinish(recordingId: String? = null) {
        if (recordingId == null || _state.value.activeRecordingId == recordingId) {
            _state.value = TranscriptionProgressState()
        }
    }
}
