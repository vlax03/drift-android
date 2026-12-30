package com.drift.recorder.ai

import com.drift.recorder.data.SegmentEntity

data class ValidationResult(
    val isValid: Boolean,
    val summary: String,
    val failureReason: String? = null
)

/**
 * Fast, lightweight, deterministic transcript validator (<5 ms).
 * Gates safe deletion of the original encrypted audio file so storage can be reclaimed
 * without risking data loss from aborted jobs or neural ASR hallucination loops.
 */
object TranscriptValidator {

    fun validate(
        segments: List<SegmentEntity>,
        speechDurationMs: Long
    ): ValidationResult {
        val safeSpeechMs = speechDurationMs.coerceAtLeast(0L)
        val validTexts = segments
            .map { it.originalText.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("[Switched to ") }

        val words = validTexts.flatMap { tokenizeWords(it) }
        val speakers = segments.map { it.speakerLabel }.distinct().size.coerceAtLeast(1)

        // Short clips (< 2s of detected speech) may be background taps/coughs -> safe to finalize
        if (safeSpeechMs < 2_000L) {
            return ValidationResult(
                isValid = true,
                summary = if (words.isEmpty()) {
                    "Verified: no speech content (<2s)"
                } else {
                    "Verified: ${validTexts.size} seg, ${words.size} words"
                }
            )
        }

        // Non-trivial speech produced zero words -> keep audio for retry
        if (validTexts.isEmpty() || words.isEmpty()) {
            return ValidationResult(
                isValid = false,
                summary = "Validation failed: empty transcript for ${safeSpeechMs / 1000}s of speech",
                failureReason = "EMPTY_TRANSCRIPT_FOR_SPEECH"
            )
        }

        // Guard against partial/truncated decode on longer speech recordings
        if (safeSpeechMs >= 15_000L) {
            val minExpectedWords = (safeSpeechMs / 8_000L).toInt().coerceAtLeast(2)
            if (words.size < minExpectedWords) {
                return ValidationResult(
                    isValid = false,
                    summary = "Validation failed: only ${words.size} words for ${safeSpeechMs / 1000}s of speech",
                    failureReason = "LOW_WORD_COVERAGE"
                )
            }
        }

        // Guard against neural ASR hallucination loops ("the the the..." or repeated phrases)
        val hallucinatedCount = validTexts.count { isRepetitionLoop(it) }
        if (hallucinatedCount > 0 && hallucinatedCount * 2 >= validTexts.size) {
            return ValidationResult(
                isValid = false,
                summary = "Validation failed: repetitive ASR hallucination detected",
                failureReason = "REPETITION_LOOP_DETECTED"
            )
        }

        // Reject corrupted control-character output
        val hasCorruption = validTexts.any { text ->
            text.any { ch -> ch.code < 32 && ch != '\n' && ch != '\t' }
        }
        if (hasCorruption) {
            return ValidationResult(
                isValid = false,
                summary = "Validation failed: malformed characters in transcript",
                failureReason = "MALFORMED_TEXT"
            )
        }

        return ValidationResult(
            isValid = true,
            summary = "Verified: ${validTexts.size} segments · ${words.size} words · $speakers ${if (speakers == 1) "speaker" else "speakers"}"
        )
    }

    internal fun isRepetitionLoop(text: String): Boolean {
        val tokens = tokenizeWords(text)
        if (tokens.size < 8) return false

        // 1. Single token repeated 6+ times in a row
        var run = 1
        for (i in 1 until tokens.size) {
            if (tokens[i] == tokens[i - 1]) {
                run += 1
                if (run >= 6) return true
            } else {
                run = 1
            }
        }

        // 2. Dominant single word taking >= 65% of a long utterance
        val maxFreq = tokens.groupingBy { it }.eachCount().values.maxOrNull() ?: 0
        if (tokens.size >= 12 && maxFreq.toFloat() / tokens.size >= 0.65f) {
            return true
        }

        // 3. Repeated 2-word bigram loop (>= 5 consecutive repeats) at either even or odd offset
        if (tokens.size >= 10) {
            for (offset in 0..1) {
                var bigramRun = 1
                var i = offset + 2
                while (i < tokens.size - 1) {
                    if (tokens[i] == tokens[i - 2] && tokens[i + 1] == tokens[i - 1]) {
                        bigramRun += 1
                        if (bigramRun >= 5) return true
                    } else {
                        bigramRun = 1
                    }
                    i += 2
                }
            }
        }

        return false
    }

    private val WORD_SPLIT_REGEX = Regex("[^a-z0-9']+")

    private fun tokenizeWords(text: String): List<String> =
        text.lowercase()
            .split(WORD_SPLIT_REGEX)
            .filter { it.isNotEmpty() }
}
