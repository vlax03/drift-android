package com.drift.recorder.ai

import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineTransducerModelConfig
import com.k2fsa.sherpa.onnx.SileroVadModelConfig
import com.k2fsa.sherpa.onnx.SpeakerEmbeddingExtractor
import com.k2fsa.sherpa.onnx.SpeakerEmbeddingExtractorConfig
import com.k2fsa.sherpa.onnx.Vad
import com.k2fsa.sherpa.onnx.VadModelConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.sqrt

data class PendingUtterance(
    val timestampMs: Long,
    val wallClockMs: Long,
    val samples: FloatArray
)

data class TranscriptChunk(
    val timestampMs: Long,
    val wallClockMs: Long,
    val speakerLabel: String,
    val originalText: String,
    val isOverlapping: Boolean = false
)

/**
 * Pure-Kotlin L2-normalized running-centroid speaker tracker for live streaming capture.
 * Fixes over-splitting (e.g., 2 speakers becoming 5) by:
 * - Averaging normalized embeddings per speaker cluster over time instead of freezing utterance #1
 * - Requiring >= 1.5s of audio before creating a new speaker cluster
 * - Respecting an optional expectedSpeakers cap
 */
class LiveSpeakerTracker(
    private val matchThreshold: Float = 0.40f,
    private val minSamplesForNewSpeaker: Int = 24_000, // 1.5s at 16 kHz
    var expectedSpeakers: Int = -1
) {
    private data class Cluster(
        val label: String,
        var centroid: FloatArray,
        var count: Int
    )

    private val clusters = mutableListOf<Cluster>()
    private var lastLabel: String = "Speaker 1"

    fun reset(expected: Int = expectedSpeakers) {
        clusters.clear()
        lastLabel = "Speaker 1"
        expectedSpeakers = expected
    }

    fun assign(rawEmbedding: FloatArray, sampleCount: Int): String {
        val norm = normalize(rawEmbedding) ?: return lastLabel

        if (clusters.isEmpty()) {
            clusters += Cluster("Speaker 1", norm, 1)
            lastLabel = "Speaker 1"
            return lastLabel
        }

        var bestIdx = -1
        var bestSim = -1f
        for (i in clusters.indices) {
            val sim = dot(clusters[i].centroid, norm)
            if (sim > bestSim) {
                bestSim = sim
                bestIdx = i
            }
        }

        val capped = expectedSpeakers > 0 && clusters.size >= expectedSpeakers
        val tooShortToSpawn = sampleCount < minSamplesForNewSpeaker

        val label = if (bestSim >= matchThreshold || capped || tooShortToSpawn) {
            val target = clusters[bestIdx]
            // Only update centroid with reasonably confident or long utterances so crosstalk doesn't drift it
            if (bestSim >= matchThreshold - 0.05f && sampleCount >= 16_000) {
                val updated = FloatArray(target.centroid.size) { k ->
                    (target.centroid[k] * target.count + norm[k]) / (target.count + 1)
                }
                normalize(updated)?.let {
                    target.centroid = it
                    target.count += 1
                }
            }
            target.label
        } else {
            val nextLabel = "Speaker ${clusters.size + 1}"
            clusters += Cluster(nextLabel, norm, 1)
            nextLabel
        }

        lastLabel = label
        return label
    }

    fun speakerCount(): Int = clusters.size

    private fun normalize(v: FloatArray): FloatArray? {
        if (v.isEmpty()) return null
        var sumSq = 0.0
        for (x in v) sumSq += x * x
        val norm = sqrt(sumSq).toFloat()
        if (norm <= 1e-6f) return null
        return FloatArray(v.size) { v[it] / norm }
    }

    private fun dot(a: FloatArray, b: FloatArray): Float {
        val n = minOf(a.size, b.size)
        var s = 0f
        for (i in 0 until n) s += a[i] * b[i]
        return s
    }
}

/**
 * English-only local speech engine built on sherpa-onnx:
 * - Silero VAD (~640 KB, 1 thread): low-power speech detection & silence skipping
 * - Moonshine v2 Base EN quantized (~135 MB, 3 threads): high-accuracy local English STT
 * - 3D-Speaker ERes2Net EN (~26 MB, 2 threads): live centroid speaker tracking
 *
 * Offline / charging transcription and post-live refinement use ConversationDiarizer
 * (Pyannote Segmentation 3.0 + ERes2Net global clustering + VoxLock overlap isolation).
 */
class LocalSpeechEngine(private val modelsDir: File) {

    private var vad: Vad? = null
    private var recognizer: OfflineRecognizer? = null
    private var loadedHeavyModel: Boolean = false
    private var speakerExtractor: SpeakerEmbeddingExtractor? = null
    private val liveSpeakerTracker = LiveSpeakerTracker()

    suspend fun initializeVadOnly() = withContext(Dispatchers.Default) {
        if (vad != null) return@withContext
        val vadPath = File(modelsDir, "silero_vad.onnx").absolutePath
        val vadConfig = VadModelConfig(
            sileroVadModelConfig = SileroVadModelConfig(
                model = vadPath,
                threshold = 0.5f,
                minSilenceDuration = 0.25f,
                minSpeechDuration = 0.15f,
                windowSize = 512,
                maxSpeechDuration = 12.0f
            ),
            sampleRate = 16000,
            numThreads = 1,
            provider = "cpu"
        )
        vad = Vad(assetManager = null, config = vadConfig)
    }

    suspend fun initializeRecognition(
        enableSpeakerId: Boolean,
        useHeavyAsrModel: Boolean = false
    ) = withContext(Dispatchers.Default) {
        initializeVadOnly()

        val parakeetDir = File(modelsDir, "parakeet")
        val fp16Dir = File(modelsDir, "parakeet_fp16")
        val wantFp16 = useHeavyAsrModel &&
            File(fp16Dir, "encoder.fp16.onnx").exists() &&
            File(fp16Dir, "decoder.fp16.onnx").exists() &&
            File(fp16Dir, "joiner.fp16.onnx").exists()

        if (recognizer != null && loadedHeavyModel != wantFp16) {
            recognizer?.release()
            recognizer = null
        }

        if (recognizer == null) {
            val loaded = if (wantFp16) {
                try {
                    buildRecognizer(parakeetDir, fp16Dir, useFp16 = true) to true
                } catch (_: Throwable) {
                    // Graceful fallback to Standard INT8 if device RAM is too tight for FP16
                    buildRecognizer(parakeetDir, fp16Dir, useFp16 = false) to false
                }
            } else {
                buildRecognizer(parakeetDir, fp16Dir, useFp16 = false) to false
            }
            recognizer = loaded.first
            loadedHeavyModel = loaded.second
        }

        if (enableSpeakerId && speakerExtractor == null) {
            val speakerFile = File(modelsDir, "speaker_en_eres2net.onnx")
            if (speakerFile.exists() && speakerFile.length() > 0L) {
                runCatching {
                    speakerExtractor = SpeakerEmbeddingExtractor(
                        assetManager = null,
                        config = SpeakerEmbeddingExtractorConfig(
                            model = speakerFile.absolutePath,
                            numThreads = 2,
                            provider = "cpu"
                        )
                    )
                }
            }
        }
    }

    fun resetSessionState(expectedSpeakers: Int = -1) {
        vad?.reset()
        liveSpeakerTracker.reset(expectedSpeakers)
    }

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
        val stream = ext.createStream()
        val embedding = try {
            stream.acceptWaveform(samples, sampleRate = 16000)
            stream.inputFinished()
            if (!ext.isReady(stream)) return "Speaker 1"
            ext.compute(stream)
        } finally {
            stream.release()
        }
        return liveSpeakerTracker.assign(embedding, samples.size)
    }

    private fun buildRecognizer(
        parakeetDir: File,
        fp16Dir: File,
        useFp16: Boolean
    ): OfflineRecognizer = OfflineRecognizer(
        assetManager = null,
        config = OfflineRecognizerConfig(
            modelConfig = OfflineModelConfig(
                transducer = OfflineTransducerModelConfig(
                    encoder = if (useFp16) File(fp16Dir, "encoder.fp16.onnx").absolutePath else File(parakeetDir, "encoder.int8.onnx").absolutePath,
                    decoder = if (useFp16) File(fp16Dir, "decoder.fp16.onnx").absolutePath else File(parakeetDir, "decoder.int8.onnx").absolutePath,
                    joiner = if (useFp16) File(fp16Dir, "joiner.fp16.onnx").absolutePath else File(parakeetDir, "joiner.int8.onnx").absolutePath
                ),
                tokens = File(parakeetDir, "tokens.txt").absolutePath,
                modelType = "nemo_transducer",
                numThreads = 3,
                provider = "cpu"
            )
        )
    )

    fun releaseRecognitionOnly() {
        recognizer?.release()
        speakerExtractor?.release()
        recognizer = null
        loadedHeavyModel = false
        speakerExtractor = null
    }

    fun release() {
        vad?.release()
        vad = null
        releaseRecognitionOnly()
    }
}
