package com.drift.recorder.ai

import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineTransducerModelConfig
import com.k2fsa.sherpa.onnx.SileroVadModelConfig
import com.k2fsa.sherpa.onnx.Vad
import com.k2fsa.sherpa.onnx.VadModelConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.sqrt

/**
 * Pure-Kotlin L2-normalized running-centroid speaker tracker.
 * Used both for consistent cross-window speaker ID alignment on long recordings and unit tests.
 */
class LiveSpeakerTracker(
    private val matchThreshold: Float = 0.40f,
    private val minSamplesForNewSpeaker: Int = 24_000, // 1.5s at 16 kHz
    var expectedSpeakers: Int = -1
) {
    private data class Cluster(
        val id: Int,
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

    fun restoreClusters(centroids: List<Pair<Int, FloatArray>>, counts: List<Int>) {
        clusters.clear()
        centroids.forEachIndexed { idx, (id, vec) ->
            val norm = normalize(vec) ?: return@forEachIndexed
            val count = counts.getOrElse(idx) { 1 }.coerceAtLeast(1)
            clusters += Cluster(id = id, label = "Speaker ${id + 1}", centroid = norm, count = count)
        }
        lastLabel = clusters.firstOrNull()?.label ?: "Speaker 1"
    }

    fun snapshotClusters(): Pair<List<Pair<Int, FloatArray>>, List<Int>> {
        val centroids = clusters.map { it.id to it.centroid.copyOf() }
        val counts = clusters.map { it.count }
        return centroids to counts
    }

    fun assign(rawEmbedding: FloatArray, sampleCount: Int): String {
        val id = assignId(rawEmbedding, sampleCount)
        val label = "Speaker ${id + 1}"
        lastLabel = label
        return label
    }

    /**
     * Assigns a consistent 0-based global speaker ID to [rawEmbedding], updating its running
     * centroid when matched confidently.
     */
    fun assignId(rawEmbedding: FloatArray, sampleCount: Int): Int {
        val norm = normalize(rawEmbedding) ?: return (clusters.firstOrNull()?.id ?: 0)

        if (clusters.isEmpty()) {
            clusters += Cluster(id = 0, label = "Speaker 1", centroid = norm, count = 1)
            return 0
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

        return if (bestSim >= matchThreshold || capped || tooShortToSpawn) {
            val target = clusters[bestIdx]
            if (bestSim >= matchThreshold - 0.05f && sampleCount >= 16_000) {
                val updated = FloatArray(target.centroid.size) { k ->
                    (target.centroid[k] * target.count + norm[k]) / (target.count + 1)
                }
                normalize(updated)?.let {
                    target.centroid = it
                    target.count += 1
                }
            }
            target.id
        } else {
            val nextId = clusters.size
            clusters += Cluster(id = nextId, label = "Speaker ${nextId + 1}", centroid = norm, count = 1)
            nextId
        }
    }

    /**
     * Matches a batch of local speaker embeddings from a diarization window onto global speaker
     * IDs using greedy highest-cosine-similarity matching so two distinct local speakers in the
     * same window are never collapsed into the same global speaker ID.
     */
    fun alignWindowSpeakers(localEmbeddings: Map<Int, Pair<FloatArray, Int>>): Map<Int, Int> {
        if (localEmbeddings.isEmpty()) return emptyMap()

        val normalizedLocals = localEmbeddings.mapNotNull { (localId, pair) ->
            normalize(pair.first)?.let { Triple(localId, it, pair.second) }
        }
        if (normalizedLocals.isEmpty()) {
            return localEmbeddings.keys.associateWith { it }
        }

        // First window with no existing global clusters: seed directly in chronological order
        if (clusters.isEmpty()) {
            val mapping = linkedMapOf<Int, Int>()
            normalizedLocals.sortedBy { it.first }.forEach { (localId, norm, _) ->
                val globalId = clusters.size
                clusters += Cluster(globalId, "Speaker ${globalId + 1}", norm, 1)
                mapping[localId] = globalId
            }
            return mapping
        }

        // Score all (localId, globalClusterIdx) pairs and assign greedily from highest similarity down
        data class PairScore(val localId: Int, val globalIdx: Int, val sim: Float, val norm: FloatArray, val samples: Int)
        val allPairs = mutableListOf<PairScore>()
        for ((localId, norm, samples) in normalizedLocals) {
            for (gIdx in clusters.indices) {
                allPairs += PairScore(localId, gIdx, dot(clusters[gIdx].centroid, norm), norm, samples)
            }
        }
        allPairs.sortByDescending { it.sim }

        val mapping = linkedMapOf<Int, Int>()
        val usedGlobals = mutableSetOf<Int>()

        for (candidate in allPairs) {
            if (candidate.localId in mapping || candidate.globalIdx in usedGlobals) continue
            if (candidate.sim >= matchThreshold) {
                val target = clusters[candidate.globalIdx]
                val updated = FloatArray(target.centroid.size) { k ->
                    (target.centroid[k] * target.count + candidate.norm[k]) / (target.count + 1)
                }
                normalize(updated)?.let {
                    target.centroid = it
                    target.count += 1
                }
                mapping[candidate.localId] = target.id
                usedGlobals += candidate.globalIdx
            }
        }

        // Any unmatched local speakers either spawn a new global speaker or map to best remaining cluster if capped
        for ((localId, norm, samples) in normalizedLocals.sortedBy { it.first }) {
            if (localId in mapping) continue
            val capped = expectedSpeakers > 0 && clusters.size >= expectedSpeakers
            val tooShort = samples < minSamplesForNewSpeaker
            if (capped || tooShort) {
                val bestGlobal = clusters.indices
                    .filterNot { it in usedGlobals }
                    .maxByOrNull { dot(clusters[it].centroid, norm) }
                    ?: clusters.indices.maxByOrNull { dot(clusters[it].centroid, norm) }
                    ?: 0
                mapping[localId] = clusters[bestGlobal].id
                usedGlobals += bestGlobal
            } else {
                val newId = clusters.size
                clusters += Cluster(newId, "Speaker ${newId + 1}", norm, 1)
                mapping[localId] = newId
                usedGlobals += (clusters.size - 1)
            }
        }

        return mapping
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
 * Lightweight Silero VAD wrapper used during active recording ONLY when silence trimming is
 * enabled, plus shared Parakeet TDT 0.6B recognizer factory used by [ConversationDiarizer].
 */
class LocalSpeechEngine(private val modelsDir: File) {

    private var vad: Vad? = null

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
            sampleRate = 16_000,
            numThreads = 1,
            provider = "cpu"
        )
        vad = Vad(assetManager = null, config = vadConfig)
    }

    fun resetSessionState() {
        vad?.reset()
    }

    /**
     * Feeds a 32 ms (512-sample) 16 kHz audio frame to Silero VAD and returns whether speech is
     * currently active, draining any queued VAD segments so internal buffers stay bounded.
     */
    fun detectSpeechFrame(samples: FloatArray): Boolean {
        val activeVad = vad ?: return true
        activeVad.acceptWaveform(samples)
        val isSpeaking = activeVad.isSpeechDetected()
        while (!activeVad.empty()) {
            activeVad.pop()
        }
        return isSpeaking
    }

    fun release() {
        vad?.release()
        vad = null
    }

    companion object {
        /**
         * Creates a sherpa-onnx Parakeet TDT 0.6B v2 [OfflineRecognizer] (FP16 Heavy if requested,
         * present, and sufficient RAM is available; otherwise Standard INT8).
         */
        fun createParakeetRecognizer(
            modelsDir: File,
            useHeavyAsrModel: Boolean,
            hasAvailableRamForHeavy: Boolean = true
        ): OfflineRecognizer {
            val parakeetDir = File(modelsDir, "parakeet")
            val fp16Dir = File(modelsDir, "parakeet_fp16")
            val wantFp16 = useHeavyAsrModel &&
                hasAvailableRamForHeavy &&
                File(fp16Dir, "encoder.fp16.onnx").exists() &&
                File(fp16Dir, "decoder.fp16.onnx").exists() &&
                File(fp16Dir, "joiner.fp16.onnx").exists()

            if (wantFp16) {
                try {
                    return buildParakeetRecognizer(parakeetDir, fp16Dir, useFp16 = true)
                } catch (_: Throwable) {
                    // Graceful fallback to Standard INT8 if device RAM is too tight for FP16
                }
            }
            return buildParakeetRecognizer(parakeetDir, fp16Dir, useFp16 = false)
        }

        private fun buildParakeetRecognizer(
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
    }
}
