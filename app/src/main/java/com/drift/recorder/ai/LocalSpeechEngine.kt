package com.drift.recorder.ai

import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineMoonshineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.SileroVadModelConfig
import com.k2fsa.sherpa.onnx.SpeakerEmbeddingExtractor
import com.k2fsa.sherpa.onnx.SpeakerEmbeddingExtractorConfig
import com.k2fsa.sherpa.onnx.SpeakerEmbeddingManager
import com.k2fsa.sherpa.onnx.Vad
import com.k2fsa.sherpa.onnx.VadModelConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

data class PendingUtterance(
    val timestampMs: Long,
    val wallClockMs: Long,
    val samples: FloatArray
)

data class TranscriptChunk(
    val timestampMs: Long,
    val wallClockMs: Long,
    val speakerLabel: String,
    val originalText: String
)

/**
 * English-only local speech engine built on sherpa-onnx:
 * - Silero VAD (~640 KB, 1 thread): low-power speech detection & silence skipping
 * - Moonshine v2 Base EN quantized (~135 MB, 3 threads): high-accuracy local English STT
 * - NeMo SpeakerNet EN (~23 MB, 2 threads): per-utterance on-device speaker clustering
 *
 * VAD can be initialized independently during all-day Charge-Only capture so Moonshine
 * and SpeakerNet consume zero RAM and battery until the phone is plugged in.
 */
class LocalSpeechEngine(private val modelsDir: File) {

    private var vad: Vad? = null
    private var recognizer: OfflineRecognizer? = null
    private var speakerExtractor: SpeakerEmbeddingExtractor? = null
    private var speakerManager: SpeakerEmbeddingManager? = null
    private var speakerCount: Int = 0
    private var lastSpeakerLabel: String = "Speaker 1"

    suspend fun initializeVadOnly() = withContext(Dispatchers.Default) {
        if (vad != null) return@withContext
        val vadPath = File(modelsDir, "silero_vad.onnx").absolutePath
        val vadConfig = VadModelConfig(
            sileroVadModelConfig = SileroVadModelConfig(
                model = vadPath,
                threshold = 0.5f,
                minSilenceDuration = 0.45f,
                minSpeechDuration = 0.25f,
                windowSize = 512,
                maxSpeechDuration = 12.0f
            ),
            sampleRate = 16000,
            numThreads = 1,
            provider = "cpu"
        )
        vad = Vad(assetManager = null, config = vadConfig)
    }

    suspend fun initializeRecognition(enableSpeakerId: Boolean) = withContext(Dispatchers.Default) {
        initializeVadOnly()

        if (recognizer == null) {
            val moonshineDir = File(modelsDir, "moonshine")
            val sttConfig = OfflineRecognizerConfig(
                modelConfig = OfflineModelConfig(
                    moonshine = OfflineMoonshineModelConfig(
                        encoder = File(moonshineDir, "encoder_model.ort").absolutePath,
                        mergedDecoder = File(moonshineDir, "decoder_model_merged.ort").absolutePath
                    ),
                    tokens = File(moonshineDir, "tokens.txt").absolutePath,
                    numThreads = 3,
                    provider = "cpu"
                )
            )
            recognizer = OfflineRecognizer(assetManager = null, config = sttConfig)
        }

        if (enableSpeakerId && speakerExtractor == null) {
            val speakerFile = File(modelsDir, "speaker_en.onnx")
            if (speakerFile.exists() && speakerFile.length() > 0L) {
                runCatching {
                    val extractor = SpeakerEmbeddingExtractor(
                        assetManager = null,
                        config = SpeakerEmbeddingExtractorConfig(
                            model = speakerFile.absolutePath,
                            numThreads = 2,
                            provider = "cpu"
                        )
                    )
                    speakerExtractor = extractor
                    speakerManager = SpeakerEmbeddingManager(dim = extractor.dim())
                    speakerCount = 0
                    lastSpeakerLabel = "Speaker 1"
                }
            }
        }
    }

    fun resetSessionState() {
        vad?.reset()
        speakerExtractor?.let { ext ->
            speakerManager?.release()
            speakerManager = SpeakerEmbeddingManager(dim = ext.dim())
        }
        speakerCount = 0
        lastSpeakerLabel = "Speaker 1"
    }

    /**
     * Fast path executed on the capture or batch reader thread.
     * Returns whether speech is active and any completed utterances.
     */
    fun acceptAudioForVad(
        samples: FloatArray,
        audioOffsetMs: Long,
        wallClockMs: Long
    ): Pair<Boolean, List<PendingUtterance>> {
        val activeVad = vad ?: return false to emptyList()
        activeVad.acceptWaveform(samples)
        val isSpeaking = activeVad.isSpeechDetected()

        val utterances = mutableListOf<PendingUtterance>()
        while (!activeVad.empty()) {
            val seg = activeVad.front()
            activeVad.pop()
            if (seg.samples.isNotEmpty()) {
                val durationMs = (seg.samples.size * 1000L) / 16_000L
                val startOffsetMs = (audioOffsetMs - durationMs).coerceAtLeast(0L)
                val startWallMs = (wallClockMs - durationMs).coerceAtLeast(0L)
                utterances += PendingUtterance(
                    timestampMs = startOffsetMs,
                    wallClockMs = startWallMs,
                    samples = seg.samples.copyOf()
                )
            }
        }
        return isSpeaking to utterances
    }

    /** Flushes any trailing speech buffered inside VAD at end of stream or stop. */
    fun flushVad(audioOffsetMs: Long, wallClockMs: Long): List<PendingUtterance> {
        val activeVad = vad ?: return emptyList()
        activeVad.flush()
        val utterances = mutableListOf<PendingUtterance>()
        while (!activeVad.empty()) {
            val seg = activeVad.front()
            activeVad.pop()
            if (seg.samples.isNotEmpty()) {
                val durationMs = (seg.samples.size * 1000L) / 16_000L
                val startOffsetMs = (audioOffsetMs - durationMs).coerceAtLeast(0L)
                val startWallMs = (wallClockMs - durationMs).coerceAtLeast(0L)
                utterances += PendingUtterance(
                    timestampMs = startOffsetMs,
                    wallClockMs = startWallMs,
                    samples = seg.samples.copyOf()
                )
            }
        }
        return utterances
    }

    suspend fun transcribeUtterance(
        utterance: PendingUtterance,
        enableSpeakerId: Boolean
    ): TranscriptChunk? = withContext(Dispatchers.Default) {
        val activeStt = recognizer ?: return@withContext null

        val stream = activeStt.createStream()
        val text = try {
            stream.acceptWaveform(utterance.samples, sampleRate = 16000)
            activeStt.decode(stream)
            activeStt.getResult(stream).text.trim()
        } finally {
            stream.release()
        }

        if (text.isEmpty()) return@withContext null

        val speaker = if (enableSpeakerId) identifySpeaker(utterance.samples) else "Speaker 1"
        TranscriptChunk(
            timestampMs = utterance.timestampMs,
            wallClockMs = utterance.wallClockMs,
            speakerLabel = speaker,
            originalText = text
        )
    }

    private fun identifySpeaker(samples: FloatArray): String {
        val ext = speakerExtractor ?: return "Speaker 1"
        val mgr = speakerManager ?: return "Speaker 1"

        // Very short utterances (< 0.75s) carry weak voiceprint signal; inherit recent speaker
        if (samples.size < 12_000 && speakerCount > 0) {
            return lastSpeakerLabel
        }

        val stream = ext.createStream()
        val embedding = try {
            stream.acceptWaveform(samples, sampleRate = 16000)
            stream.inputFinished()
            if (!ext.isReady(stream)) return lastSpeakerLabel
            ext.compute(stream)
        } finally {
            stream.release()
        }

        if (embedding.isEmpty()) return lastSpeakerLabel

        val matched = mgr.search(embedding, threshold = 0.52f)
        val label = if (matched.isNotBlank()) {
            matched
        } else {
            speakerCount += 1
            val nextLabel = "Speaker $speakerCount"
            mgr.add(nextLabel, embedding)
            nextLabel
        }
        lastSpeakerLabel = label
        return label
    }

    /** Frees Moonshine + SpeakerNet RAM after charging batch transcription finishes. */
    fun releaseRecognitionOnly() {
        recognizer?.release()
        speakerExtractor?.release()
        speakerManager?.release()
        recognizer = null
        speakerExtractor = null
        speakerManager = null
    }

    fun release() {
        vad?.release()
        vad = null
        releaseRecognitionOnly()
    }
}
