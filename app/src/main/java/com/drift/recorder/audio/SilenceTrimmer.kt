package com.drift.recorder.audio

import java.util.ArrayDeque

/**
 * Pure-Kotlin, deterministic silence-trimming state machine for 16 kHz 16-bit mono PCM (32 ms frames).
 *
 * Works alongside Silero VAD to strip dead air cleanly without clipping word starts or tails:
 * - Pre-roll ring buffer (default 8 frames = 256 ms) captures word onsets cleanly.
 * - Compact hangover (default 3 frames = 96 ms) stacks gently on Silero's 250 ms min_silence_duration
 *   (~346 ms total natural breath tail instead of >1.15 s).
 * - Dead-air RMS floor override: if RMS stays below [silenceRmsFloor] for [silenceOverrideFrames]
 *   consecutive frames (~256 ms), closes the speech gate even if VAD lags on steady room hiss.
 * - Energy onset fallback: if RMS >= [speechEnergyFallbackRms] on a short sharp word before VAD's
 *   min_speech_duration triggers, opens the gate immediately so short replies ("yes", "no") aren't lost.
 */
class SilenceTrimmer(
    private val trimEnabled: Boolean,
    private val preRollMaxFrames: Int = DEFAULT_PRE_ROLL_FRAMES,
    private val hangoverMaxFrames: Int = DEFAULT_HANGOVER_FRAMES,
    private val silenceRmsFloor: Float = DEFAULT_SILENCE_RMS_FLOOR,
    private val silenceOverrideFrames: Int = DEFAULT_SILENCE_OVERRIDE_FRAMES,
    private val speechEnergyFallbackRms: Float = DEFAULT_SPEECH_ENERGY_FALLBACK_RMS,
    private val sampleRate: Int = 16_000
) {
    private val preRoll = ArrayDeque<ByteArray>(preRollMaxFrames)
    private var hangoverFrames = 0
    private var consecutiveDeadAirFrames = 0
    private var inSpeechBurst = false

    var inputSamples: Long = 0L
        private set
    var writtenSamples: Long = 0L
        private set

    val inputDurationMs: Long
        get() = (inputSamples * 1000L) / sampleRate

    val savedDurationMs: Long
        get() = (writtenSamples * 1000L) / sampleRate

    val trimmedDurationMs: Long
        get() = (inputDurationMs - savedDurationMs).coerceAtLeast(0L)

    val reductionPercent: Int
        get() = if (inputSamples <= 0L) 0
        else (((inputSamples - writtenSamples) * 100L) / inputSamples).toInt().coerceIn(0, 100)

    fun resetBurstState() {
        preRoll.clear()
        hangoverFrames = 0
        consecutiveDeadAirFrames = 0
        inSpeechBurst = false
    }

    /**
     * Processes one PCM frame (16-bit little-endian mono) and invokes:
     * - [onTimelineEntry] at the start of each speech burst `(audioOffsetMs, wallClockMs)`
     * - [onWriteBytes] for each byte slice that should be persisted to encrypted storage
     *
     * Returns `true` if audio bytes were written for this frame, `false` if trimmed as silence.
     */
    fun processFrame(
        frameBytes: ByteArray,
        frameByteLen: Int,
        rms: Float,
        vadSpeech: Boolean,
        wallNowMs: Long,
        onTimelineEntry: (audioOffsetMs: Long, wallClockMs: Long) -> Unit,
        onWriteBytes: (bytes: ByteArray, length: Int) -> Unit
    ): Boolean {
        val sampleCount = (frameByteLen / 2).coerceAtLeast(0)
        if (sampleCount == 0) return false
        val alignedByteLen = sampleCount * 2
        inputSamples += sampleCount

        if (!trimEnabled) {
            if (writtenSamples == 0L) {
                onTimelineEntry(0L, wallNowMs)
            }
            onWriteBytes(frameBytes, alignedByteLen)
            writtenSamples += sampleCount
            return true
        }

        if (rms < silenceRmsFloor) {
            consecutiveDeadAirFrames += 1
        } else {
            consecutiveDeadAirFrames = 0
        }

        val effectiveSpeech = when {
            consecutiveDeadAirFrames >= silenceOverrideFrames -> false
            vadSpeech -> true
            rms >= speechEnergyFallbackRms -> true
            else -> false
        }

        if (effectiveSpeech) {
            if (!inSpeechBurst) {
                inSpeechBurst = true
                val preRollBytes = preRoll.sumOf { it.size }
                val preRollMs = (preRollBytes * 1000L) / (sampleRate * 2L)
                val audioOffsetMs = (writtenSamples * 1000L) / sampleRate
                onTimelineEntry(audioOffsetMs, (wallNowMs - preRollMs).coerceAtLeast(0L))
                while (preRoll.isNotEmpty()) {
                    val prev = preRoll.removeFirst()
                    onWriteBytes(prev, prev.size)
                    writtenSamples += (prev.size / 2)
                }
            }
            hangoverFrames = hangoverMaxFrames
            onWriteBytes(frameBytes, alignedByteLen)
            writtenSamples += sampleCount
            return true
        }

        if (hangoverFrames > 0) {
            hangoverFrames -= 1
            onWriteBytes(frameBytes, alignedByteLen)
            writtenSamples += sampleCount
            if (hangoverFrames == 0) {
                inSpeechBurst = false
            }
            return true
        }

        // Dead air / silence skipped from disk; keep rolling pre-roll ring in RAM
        if (preRollMaxFrames > 0) {
            if (preRoll.size >= preRollMaxFrames) preRoll.removeFirst()
            preRoll.addLast(frameBytes.copyOf(alignedByteLen))
        }
        return false
    }

    companion object {
        const val DEFAULT_PRE_ROLL_FRAMES = 8       // 256 ms pre-roll at 32 ms/frame
        const val DEFAULT_HANGOVER_FRAMES = 3       // 96 ms tail after VAD closes
        const val DEFAULT_SILENCE_RMS_FLOOR = 0.0008f
        const val DEFAULT_SILENCE_OVERRIDE_FRAMES = 8 // 256 ms of dead air overrides sticky VAD
        const val DEFAULT_SPEECH_ENERGY_FALLBACK_RMS = 0.018f
    }
}
