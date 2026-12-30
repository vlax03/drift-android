package com.drift.recorder.ai

import com.drift.recorder.data.DriftLog
import com.drift.recorder.data.SegmentEntity
import com.k2fsa.sherpa.onnx.FastClusteringConfig
import com.k2fsa.sherpa.onnx.OfflineSpeakerDiarization
import com.k2fsa.sherpa.onnx.OfflineSpeakerDiarizationConfig
import com.k2fsa.sherpa.onnx.OfflineSpeakerSegmentationModelConfig
import com.k2fsa.sherpa.onnx.OfflineSpeakerSegmentationPyannoteModelConfig
import com.k2fsa.sherpa.onnx.OfflineSpeechDenoiser
import com.k2fsa.sherpa.onnx.OfflineSpeechDenoiserConfig
import com.k2fsa.sherpa.onnx.OfflineSpeechDenoiserModelConfig
import com.k2fsa.sherpa.onnx.OfflineSpeechDenoiserVoxLockModelConfig
import com.k2fsa.sherpa.onnx.SileroVadModelConfig
import com.k2fsa.sherpa.onnx.SpeakerEmbeddingExtractor
import com.k2fsa.sherpa.onnx.SpeakerEmbeddingExtractorConfig
import com.k2fsa.sherpa.onnx.Vad
import com.k2fsa.sherpa.onnx.VadModelConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.max
import kotlin.math.min

data class SpeakerTurn(
    val startSec: Float,
    val endSec: Float,
    val speakerId: Int,
    val hasOverlap: Boolean = false
)

/**
 * High-accuracy offline conversation diarizer and cross-talk separator:
 *
 * 1. Pyannote Segmentation 3.0 + 3D-Speaker ERes2Net EN + Global FastClustering:
 *    - Excludes overlapped frames before computing voiceprints (prevents 2 speakers becoming 5).
 *    - Clusters with complete-linkage cosine distance (0.68 threshold, or exact numClusters when
 *      the user sets Expected Speakers = 2/3/4).
 *    - Aligns local speaker IDs across 3-minute windows via [LiveSpeakerTracker] so Speaker 1
 *      stays consistent across multi-hour recordings.
 * 2. Energy-aware Long-Turn Splitting (`<= 18s` max):
 *    - Prevents multi-minute monologues from being passed as a single clip to Parakeet TDT 0.6B's
 *      quadratic self-attention encoder (which previously caused OOM kills or hangs on long clips).
 * 3. VoxLock Target-Speaker Voice Isolation (for overlapping speech):
 *    - Extracts >= 3.2s of clean non-overlapping solo speech per speaker as a voice reference.
 *    - Only materializes isolated arrays for overlapping turns; non-overlapping turns are sliced
 *      on-the-fly during ASR decoding so peak RAM stays minimal.
 * 4. NVIDIA Parakeet TDT 0.6B v2 (Standard INT8 or Heavy FP16 when device RAM permits):
 *    - Memory-safe sequential execution: Diarizer -> Aligner -> VoxLock -> Parakeet so large
 *      ONNX graphs never overlap in RAM.
 */
class ConversationDiarizer(
    private val modelsDir: File,
    private val cacheDir: File
) {

    suspend fun diarizeAndTranscribe(
        sessionId: String,
        samples: FloatArray,
        baseAudioOffsetMs: Long,
        createdAtMs: Long,
        timeline: List<Pair<Long, Long>>,
        expectedSpeakers: Int,
        enableSpeakerId: Boolean,
        isolateOverlappingSpeech: Boolean,
        useHeavyAsrModel: Boolean = false,
        hasAvailableRamForHeavy: Boolean = true,
        speakerTracker: LiveSpeakerTracker? = null,
        alignSpeakersAcrossWindows: Boolean = false,
        onProgress: (stage: String, fraction: Float) -> Unit = { _, _ -> },
        isCancelled: () -> Boolean
    ): Pair<Boolean, List<SegmentEntity>> = withContext(Dispatchers.Default) {
        if (samples.isEmpty()) return@withContext true to emptyList()
        if (isCancelled()) return@withContext false to emptyList()

        val sid = DriftLog.shortId(sessionId)
        val audioSec = samples.size / SAMPLE_RATE.toFloat()
        val t0 = System.currentTimeMillis()

        // Stage 1: Pyannote 3.0 + 3D-Speaker ERes2Net diarization
        onProgress("Identifying speakers...", 0.05f)
        val rawTurns: List<SpeakerTurn> = if (enableSpeakerId) {
            runPyannoteDiarization(samples, expectedSpeakers)
        } else {
            emptyList()
        }
        val tDiar = System.currentTimeMillis()
        if (isCancelled()) return@withContext false to emptyList()

        // Fallback to Silero VAD turns if Pyannote produced nothing (e.g. very short clip) or speakerId off
        val usedVadFallback = rawTurns.isEmpty()
        val mergedTurns = if (!usedVadFallback) {
            markOverlappingTurns(mergeAdjacentSameSpeakerTurns(rawTurns))
        } else {
            buildVadFallbackTurns(samples)
        }
        if (mergedTurns.isEmpty()) {
            DriftLog.i("Diarizer", "rec=$sid audio=%.1fs produced 0 speech turns (vadFallback=$usedVadFallback)".format(audioSec))
            return@withContext true to emptyList()
        }

        // Optional Stage 1b: Align local window speaker IDs against global centroids on multi-window files
        val alignedTurns = if (enableSpeakerId && alignSpeakersAcrossWindows && speakerTracker != null && !usedVadFallback) {
            onProgress("Matching speakers...", 0.25f)
            alignTurnsToGlobalSpeakers(samples, mergedTurns, speakerTracker, isCancelled)
                ?: return@withContext false to emptyList()
        } else {
            mergedTurns
        }
        if (isCancelled()) return@withContext false to emptyList()

        // CRITICAL: Split any single long turn (>18s) at natural low-energy pauses so neither
        // VoxLock nor Parakeet TDT's O(T^2) Conformer encoder ever receives a multi-minute clip.
        val maxPreSplitSec = alignedTurns.maxOfOrNull { it.endSec - it.startSec } ?: 0f
        val turns = splitLongTurns(
            turns = alignedTurns,
            samples = samples,
            sampleRate = SAMPLE_RATE,
            maxTurnSec = MAX_ASR_TURN_SEC
        )
        if (turns.isEmpty()) return@withContext true to emptyList()
        val maxPostSplitSec = turns.maxOfOrNull { it.endSec - it.startSec } ?: 0f
        val overlapCount = turns.count { it.hasOverlap }
        DriftLog.i(
            "Diarizer",
            "rec=$sid audio=%.1fs raw=${rawTurns.size} merged=${mergedTurns.size} split=${turns.size} maxTurn=%.1fs->%.1fs overlaps=$overlapCount vadFallback=$usedVadFallback diarMs=${tDiar - t0}"
                .format(audioSec, maxPreSplitSec, maxPostSplitSec)
        )

        // Stage 2: Isolate ONLY overlapping turns via VoxLock (non-overlapping turns slice on-the-fly)
        val tVoxStart = System.currentTimeMillis()
        onProgress("Preparing audio segments...", 0.32f)
        val isolatedOverlapClips = prepareOverlappingClips(
            samples = samples,
            turns = turns,
            isolateOverlappingSpeech = isolateOverlappingSpeech && enableSpeakerId,
            onProgress = { frac -> onProgress("Isolating overlapping voices...", 0.32f + frac * 0.13f) },
            isCancelled = isCancelled
        ) ?: return@withContext false to emptyList()
        if (isolatedOverlapClips.isNotEmpty()) {
            DriftLog.i("Diarizer", "rec=$sid voxlock isolated=${isolatedOverlapClips.size} turns in ${System.currentTimeMillis() - tVoxStart}ms")
        }
        if (isCancelled()) return@withContext false to emptyList()

        // Stage 3: Transcribe every clean / voice-isolated clip with Parakeet TDT 0.6B v2
        val tAsrStart = System.currentTimeMillis()
        val fp16Selected = useHeavyAsrModel && hasAvailableRamForHeavy
        if (useHeavyAsrModel && !hasAvailableRamForHeavy) {
            DriftLog.w("Diarizer", "rec=$sid FP16 requested but available RAM is low; falling back to Standard INT8")
        }
        onProgress("Loading speech model...", 0.45f)
        val recognizer = LocalSpeechEngine.createParakeetRecognizer(
            modelsDir = modelsDir,
            useHeavyAsrModel = useHeavyAsrModel,
            hasAvailableRamForHeavy = hasAvailableRamForHeavy
        )
        val tModelLoaded = System.currentTimeMillis()

        val segments = mutableListOf<SegmentEntity>()
        try {
            val totalTurns = turns.size.coerceAtLeast(1)
            turns.forEachIndexed { idx, turn ->
                if (isCancelled()) return@withContext false to emptyList()

                val isolated = isolatedOverlapClips[idx]
                val clipSamples: FloatArray
                val clipRate: Int
                if (isolated != null) {
                    clipSamples = isolated.first
                    clipRate = isolated.second
                } else {
                    clipSamples = sliceTurn(samples, turn, padSec = 0.12f)
                    clipRate = SAMPLE_RATE
                }
                if (clipSamples.isEmpty()) return@forEachIndexed

                val stream = recognizer.createStream()
                val text = try {
                    stream.acceptWaveform(clipSamples, sampleRate = clipRate)
                    recognizer.decode(stream)
                    recognizer.getResult(stream).text.trim()
                } finally {
                    stream.release()
                }

                // Release isolated buffer immediately once decoded
                isolatedOverlapClips.remove(idx)

                val progressFrac = 0.45f + ((idx + 1).toFloat() / totalTurns) * 0.55f
                onProgress("Transcribing ${idx + 1}/$totalTurns...", progressFrac)

                if (text.isEmpty()) return@forEachIndexed

                val audioOffsetMs = baseAudioOffsetMs + (turn.startSec * 1000f).toLong()
                val wallClockMs = resolveWallClock(audioOffsetMs, createdAtMs, timeline)
                segments += SegmentEntity(
                    recordingId = sessionId,
                    timestampMs = audioOffsetMs,
                    wallClockMs = wallClockMs,
                    speakerLabel = "Speaker ${turn.speakerId + 1}",
                    originalText = text,
                    isOverlapping = turn.hasOverlap
                )
            }
        } finally {
            recognizer.release()
        }

        DriftLog.i(
            "Diarizer",
            "rec=$sid asrDone segs=${segments.size}/${turns.size} fp16=$fp16Selected loadMs=${tModelLoaded - tAsrStart} decodeMs=${System.currentTimeMillis() - tModelLoaded} totalMs=${System.currentTimeMillis() - t0}"
        )
        true to segments
    }

    private fun runPyannoteDiarization(
        samples: FloatArray,
        expectedSpeakers: Int
    ): List<SpeakerTurn> {
        val segFile = File(modelsDir, "pyannote_segmentation.int8.onnx")
        val embFile = File(modelsDir, "speaker_en_eres2net.onnx")
        if (!segFile.exists() || !embFile.exists()) return emptyList()

        val config = OfflineSpeakerDiarizationConfig(
            segmentation = OfflineSpeakerSegmentationModelConfig(
                pyannote = OfflineSpeakerSegmentationPyannoteModelConfig(
                    model = segFile.absolutePath,
                    // 0.25f (2.5s stride over 10s window = 75% overlap): 2.5x faster than 0.1f on
                    // long recordings while preserving accurate speaker boundaries.
                    windowShiftRatio = 0.25f
                ),
                numThreads = 2,
                provider = "cpu"
            ),
            embedding = SpeakerEmbeddingExtractorConfig(
                model = embFile.absolutePath,
                numThreads = 2,
                provider = "cpu"
            ),
            clustering = FastClusteringConfig(
                numClusters = if (expectedSpeakers > 0) expectedSpeakers else -1,
                // Complete-linkage cosine distance (1 - cos_sim): 0.68 prevents splitting 2 speakers into 5
                threshold = 0.68f,
                computeConfidence = false
            ),
            minDurationOn = 0.30f,
            minDurationOff = 0.45f
        )

        return runCatching {
            val diarizer = OfflineSpeakerDiarization(assetManager = null, config = config)
            try {
                diarizer.process(samples).map { seg ->
                    SpeakerTurn(
                        startSec = seg.start.coerceAtLeast(0f),
                        endSec = seg.end.coerceAtLeast(seg.start),
                        speakerId = seg.speaker.coerceAtLeast(0)
                    )
                }
            } finally {
                diarizer.release()
            }
        }.getOrDefault(emptyList())
    }

    /**
     * Extracts one representative embedding per local speaker in this window and matches them
     * against [speakerTracker] so Speaker 1/2/3 remain consistent across all windows of a long
     * recording. Releases the native extractor before returning.
     */
    private fun alignTurnsToGlobalSpeakers(
        samples: FloatArray,
        turns: List<SpeakerTurn>,
        speakerTracker: LiveSpeakerTracker,
        isCancelled: () -> Boolean
    ): List<SpeakerTurn>? {
        val embFile = File(modelsDir, "speaker_en_eres2net.onnx")
        if (!embFile.exists() || embFile.length() <= 0L) return turns

        val localSpeakerIds = turns.map { it.speakerId }.distinct()
        val localEmbeddings = linkedMapOf<Int, Pair<FloatArray, Int>>()

        val extractor = runCatching {
            SpeakerEmbeddingExtractor(
                assetManager = null,
                config = SpeakerEmbeddingExtractorConfig(
                    model = embFile.absolutePath,
                    numThreads = 2,
                    provider = "cpu"
                )
            )
        }.getOrNull() ?: return turns

        try {
            for (localId in localSpeakerIds) {
                if (isCancelled()) return null
                // Prefer clean solo speech (min 1.0s), else fall back to longest turn for this speaker
                val refAudio = extractCleanSpeakerReference(
                    audio = samples,
                    sampleRate = SAMPLE_RATE,
                    turns = turns,
                    targetSpeakerId = localId,
                    minSec = 1.0f,
                    maxSec = 6.0f
                ) ?: turns.filter { it.speakerId == localId }
                    .maxByOrNull { it.endSec - it.startSec }
                    ?.let { longest ->
                        val cappedTurn = if (longest.endSec - longest.startSec > 6.0f) {
                            longest.copy(endSec = longest.startSec + 6.0f)
                        } else longest
                        sliceTurn(samples, cappedTurn, padSec = 0f)
                    }
                if (refAudio == null || refAudio.size < 8_000) continue

                val stream = extractor.createStream()
                val emb = try {
                    stream.acceptWaveform(refAudio, sampleRate = SAMPLE_RATE)
                    stream.inputFinished()
                    if (extractor.isReady(stream)) extractor.compute(stream) else null
                } finally {
                    stream.release()
                }
                if (emb != null && emb.isNotEmpty()) {
                    localEmbeddings[localId] = emb to refAudio.size
                }
            }
        } finally {
            runCatching { extractor.release() }
        }

        if (localEmbeddings.isEmpty()) return turns
        val idMap = speakerTracker.alignWindowSpeakers(localEmbeddings)
        return turns.map { t -> t.copy(speakerId = idMap[t.speakerId] ?: t.speakerId) }
    }

    private fun buildVadFallbackTurns(samples: FloatArray): List<SpeakerTurn> {
        return runCatching {
            val vadPath = File(modelsDir, "silero_vad.onnx").absolutePath
            val vad = Vad(
                assetManager = null,
                config = VadModelConfig(
                    sileroVadModelConfig = SileroVadModelConfig(
                        model = vadPath,
                        threshold = 0.5f,
                        minSilenceDuration = 0.45f,
                        minSpeechDuration = 0.25f,
                        windowSize = 512,
                        maxSpeechDuration = 12.0f
                    ),
                    sampleRate = SAMPLE_RATE,
                    numThreads = 1,
                    provider = "cpu"
                )
            )
            try {
                val turns = mutableListOf<SpeakerTurn>()
                var offset = 0
                val step = 512
                while (offset < samples.size) {
                    val end = min(offset + step, samples.size)
                    vad.acceptWaveform(samples.copyOfRange(offset, end))
                    offset = end
                    while (!vad.empty()) {
                        val seg = vad.front()
                        vad.pop()
                        val startSec = seg.start.toFloat() / SAMPLE_RATE
                        val endSec = (seg.start + seg.samples.size).toFloat() / SAMPLE_RATE
                        turns += SpeakerTurn(startSec, endSec, speakerId = 0)
                    }
                }
                vad.flush()
                while (!vad.empty()) {
                    val seg = vad.front()
                    vad.pop()
                    val startSec = seg.start.toFloat() / SAMPLE_RATE
                    val endSec = (seg.start + seg.samples.size).toFloat() / SAMPLE_RATE
                    turns += SpeakerTurn(startSec, endSec, speakerId = 0)
                }
                turns
            } finally {
                vad.release()
            }
        }.getOrDefault(emptyList())
    }

    /**
     * Runs VoxLock voice isolation ONLY on overlapping turns, returning a sparse map of
     * `turnIndex -> (isolatedSamples, sampleRate)`. Non-overlapping turns are NOT copied here,
     * keeping peak memory overhead near zero.
     */
    private fun prepareOverlappingClips(
        samples: FloatArray,
        turns: List<SpeakerTurn>,
        isolateOverlappingSpeech: Boolean,
        onProgress: (Float) -> Unit,
        isCancelled: () -> Boolean
    ): MutableMap<Int, Pair<FloatArray, Int>>? {
        val isolatedMap = hashMapOf<Int, Pair<FloatArray, Int>>()
        if (!isolateOverlappingSpeech) return isolatedMap

        val enrollFile = File(modelsDir, "voxlock/enroll.onnx")
        val chunkFile = File(modelsDir, "voxlock/chunk_int8.onnx")
        if (!enrollFile.exists() || enrollFile.length() <= 0L ||
            !chunkFile.exists() || chunkFile.length() <= 0L
        ) {
            return isolatedMap
        }

        val overlappingBySpeaker = linkedMapOf<Int, MutableList<Int>>()
        turns.forEachIndexed { idx, turn ->
            if (turn.hasOverlap) {
                overlappingBySpeaker.getOrPut(turn.speakerId) { mutableListOf() }.add(idx)
            }
        }
        if (overlappingBySpeaker.isEmpty()) return isolatedMap

        val totalOverlapTurns = overlappingBySpeaker.values.sumOf { it.size }.coerceAtLeast(1)
        var doneTurns = 0

        val tmpDir = File(cacheDir, "voxlock_tmp").apply { mkdirs() }
        try {
            for ((speakerId, turnIndices) in overlappingBySpeaker) {
                if (isCancelled()) return null

                val refSamples = extractCleanSpeakerReference(
                    audio = samples,
                    sampleRate = SAMPLE_RATE,
                    turns = turns,
                    targetSpeakerId = speakerId
                )
                if (refSamples == null) {
                    doneTurns += turnIndices.size
                    onProgress(doneTurns.toFloat() / totalOverlapTurns)
                    continue
                }

                val refWav = File(tmpDir, "spk_${speakerId}_ref.wav")
                writeWav16kMono(refWav, refSamples)

                var denoiser: OfflineSpeechDenoiser? = null
                try {
                    denoiser = runCatching {
                        OfflineSpeechDenoiser(
                            assetManager = null,
                            config = OfflineSpeechDenoiserConfig(
                                model = OfflineSpeechDenoiserModelConfig(
                                    voxlock = OfflineSpeechDenoiserVoxLockModelConfig(
                                        enrollModel = enrollFile.absolutePath,
                                        chunkModel = chunkFile.absolutePath,
                                        voiceSample = refWav.absolutePath
                                    ),
                                    numThreads = 2,
                                    provider = "cpu"
                                )
                            )
                        )
                    }.getOrNull()

                    for (idx in turnIndices) {
                        if (isCancelled()) return null
                        val rawClip = sliceTurn(samples, turns[idx], padSec = 0.15f)
                        val isolated = if (denoiser != null && rawClip.isNotEmpty()) {
                            runCatching { denoiser.run(rawClip, SAMPLE_RATE) }.getOrNull()
                        } else null

                        if (isolated != null && isolated.samples.isNotEmpty()) {
                            isolatedMap[idx] = isolated.samples to isolated.sampleRate
                        }
                        doneTurns += 1
                        onProgress(doneTurns.toFloat() / totalOverlapTurns)
                    }
                } finally {
                    runCatching { denoiser?.release() }
                    runCatching { refWav.delete() }
                }
            }
        } finally {
            runCatching { tmpDir.deleteRecursively() }
        }

        return isolatedMap
    }

    private fun sliceTurn(samples: FloatArray, turn: SpeakerTurn, padSec: Float): FloatArray {
        val startIdx = ((turn.startSec - padSec) * SAMPLE_RATE).toInt().coerceIn(0, samples.size)
        val endIdx = ((turn.endSec + padSec) * SAMPLE_RATE).toInt().coerceIn(startIdx, samples.size)
        return if (endIdx > startIdx) samples.copyOfRange(startIdx, endIdx) else FloatArray(0)
    }

    private fun resolveWallClock(
        audioOffsetMs: Long,
        createdAtMs: Long,
        timeline: List<Pair<Long, Long>>
    ): Long {
        if (timeline.isEmpty()) return createdAtMs + audioOffsetMs
        val entry = timeline.lastOrNull { it.first <= audioOffsetMs } ?: timeline.first()
        val delta = (audioOffsetMs - entry.first).coerceAtLeast(0L)
        return entry.second + delta
    }

    companion object {
        const val SAMPLE_RATE = 16_000
        const val MAX_ASR_TURN_SEC = 18.0f

        /**
         * Splits any single [SpeakerTurn] longer than [maxTurnSec] into bounded sub-turns so
         * Parakeet TDT's O(T^2) Conformer encoder and VoxLock never receive multi-minute clips.
         *
         * When [samples] are provided, searches for the lowest-energy 200 ms pause valley between
         * `minChunkSec` and `maxTurnSec` so splits land cleanly between words/sentences.
         */
        fun splitLongTurns(
            turns: List<SpeakerTurn>,
            samples: FloatArray = FloatArray(0),
            sampleRate: Int = SAMPLE_RATE,
            maxTurnSec: Float = MAX_ASR_TURN_SEC,
            minChunkSec: Float = 8.0f
        ): List<SpeakerTurn> {
            val safeMax = maxTurnSec.coerceAtLeast(2.0f)
            val safeMin = minChunkSec.coerceIn(1.0f, safeMax * 0.75f)
            val result = ArrayList<SpeakerTurn>(turns.size)

            for (turn in turns) {
                if (!turn.startSec.isFinite() || !turn.endSec.isFinite() || turn.endSec <= turn.startSec) {
                    continue
                }
                if (turn.endSec - turn.startSec <= safeMax) {
                    result += turn
                    continue
                }

                var cursor = turn.startSec
                while (turn.endSec - cursor > safeMax) {
                    val searchStart = cursor + safeMin
                    val searchEnd = min(cursor + safeMax, turn.endSec - 1.0f)
                    val splitAt = if (samples.isNotEmpty() && sampleRate > 0 && searchEnd > searchStart) {
                        findLowestEnergySplitSec(samples, sampleRate, searchStart, searchEnd)
                    } else {
                        cursor + safeMax
                    }
                    val clampedSplit = splitAt.coerceIn(cursor + 1.0f, min(cursor + safeMax, turn.endSec))
                    result += turn.copy(startSec = cursor, endSec = clampedSplit)
                    cursor = clampedSplit
                }
                if (turn.endSec - cursor > 0.15f) {
                    result += turn.copy(startSec = cursor, endSec = turn.endSec)
                }
            }
            return result
        }

        private fun findLowestEnergySplitSec(
            samples: FloatArray,
            sampleRate: Int,
            searchStartSec: Float,
            searchEndSec: Float
        ): Float {
            val startIdx = (searchStartSec * sampleRate).toInt().coerceIn(0, samples.size)
            val endIdx = (searchEndSec * sampleRate).toInt().coerceIn(startIdx, samples.size)
            val winSamples = (0.20f * sampleRate).toInt().coerceAtLeast(160) // 200 ms valley window
            val stepSamples = (0.05f * sampleRate).toInt().coerceAtLeast(80) // 50 ms step
            if (endIdx - startIdx <= winSamples) return searchEndSec

            var bestPos = endIdx
            var bestEnergy = Double.MAX_VALUE
            var i = startIdx
            while (i + winSamples <= endIdx) {
                var sumSq = 0.0
                // Stride by 4 samples for fast RMS envelope estimate
                var j = i
                val limit = i + winSamples
                while (j < limit) {
                    val v = samples[j].toDouble()
                    sumSq += v * v
                    j += 4
                }
                if (sumSq < bestEnergy) {
                    bestEnergy = sumSq
                    bestPos = i + winSamples / 2
                }
                i += stepSamples
            }
            return bestPos.toFloat() / sampleRate.toFloat()
        }

        /**
         * Remaps speaker IDs chronologically (first speaker heard = Speaker 1), filters out
         * degenerate/NaN/zero-length turns, and merges consecutive turns from the same speaker
         * separated by <= maxGapSec when no other speaker intervenes.
         */
        fun mergeAdjacentSameSpeakerTurns(
            raw: List<SpeakerTurn>,
            maxGapSec: Float = 0.65f,
            maxTurnSec: Float = 14.0f
        ): List<SpeakerTurn> {
            val valid = raw.filter {
                it.startSec.isFinite() && it.endSec.isFinite() && it.endSec > it.startSec
            }.map {
                it.copy(
                    startSec = it.startSec.coerceAtLeast(0f),
                    endSec = it.endSec.coerceAtLeast(0f),
                    speakerId = it.speakerId.coerceAtLeast(0)
                )
            }.filter { it.endSec > it.startSec }

            if (valid.isEmpty()) return emptyList()
            val sorted = valid.sortedWith(compareBy<SpeakerTurn> { it.startSec }.thenBy { it.endSec })

            val remap = linkedMapOf<Int, Int>()
            val normalized = sorted.map { turn ->
                val cleanId = remap.getOrPut(turn.speakerId) { remap.size }
                turn.copy(speakerId = cleanId)
            }

            val merged = mutableListOf<SpeakerTurn>()
            for (turn in normalized) {
                val prev = merged.lastOrNull()
                val sameSpeaker = prev != null && prev.speakerId == turn.speakerId
                val smallGap = prev != null && (turn.startSec - prev.endSec) <= maxGapSec
                val withinMaxLen = prev != null && (max(prev.endSec, turn.endSec) - prev.startSec) <= maxTurnSec

                if (sameSpeaker && smallGap && withinMaxLen) {
                    merged[merged.lastIndex] = prev!!.copy(
                        endSec = max(prev.endSec, turn.endSec)
                    )
                } else {
                    merged += turn
                }
            }
            return merged
        }

        /**
         * Flags turns that overlap with a different speaker by at least minOverlapSec.
         */
        fun markOverlappingTurns(
            turns: List<SpeakerTurn>,
            minOverlapSec: Float = 0.25f
        ): List<SpeakerTurn> {
            return turns.mapIndexed { i, a ->
                val overlaps = turns.indices.any { j ->
                    if (i == j) return@any false
                    val b = turns[j]
                    if (a.speakerId == b.speakerId) return@any false
                    val overlap = min(a.endSec, b.endSec) - max(a.startSec, b.startSec)
                    overlap >= minOverlapSec
                }
                a.copy(hasOverlap = overlaps)
            }
        }

        /**
         * Collects strictly non-overlapping solo speech belonging to targetSpeakerId for VoxLock
         * voice enrollment or speaker embedding alignment. Returns null if fewer than minSec
         * seconds of clean solo speech exist.
         */
        fun extractCleanSpeakerReference(
            audio: FloatArray,
            sampleRate: Int,
            turns: List<SpeakerTurn>,
            targetSpeakerId: Int,
            minSec: Float = 3.2f,
            maxSec: Float = 8.0f
        ): FloatArray? {
            if (audio.isEmpty() || sampleRate <= 0 || minSec <= 0f || maxSec < minSec) return null
            val targetTurns = turns.filter { it.speakerId == targetSpeakerId && it.endSec > it.startSec }
            if (targetTurns.isEmpty()) return null
            val otherTurns = turns.filter { it.speakerId != targetSpeakerId }

            // Subtract all other speakers' spans (with 100ms guard margin) from each target turn
            val cleanSpans = mutableListOf<Pair<Float, Float>>()
            for (t in targetTurns) {
                var pieces = listOf(t.startSec to t.endSec)
                for (o in otherTurns) {
                    val oStart = (o.startSec - 0.10f).coerceAtLeast(0f)
                    val oEnd = o.endSec + 0.10f
                    val nextPieces = mutableListOf<Pair<Float, Float>>()
                    for ((ps, pe) in pieces) {
                        if (oEnd <= ps || oStart >= pe) {
                            nextPieces += ps to pe
                        } else {
                            if (oStart > ps) nextPieces += ps to oStart
                            if (oEnd < pe) nextPieces += oEnd to pe
                        }
                    }
                    pieces = nextPieces
                }
                cleanSpans += pieces.filter { (s, e) -> (e - s) >= 0.45f }
            }

            // Sort longest clean spans first so enrollment uses the clearest uninterrupted voice
            cleanSpans.sortByDescending { (s, e) -> e - s }

            val maxSamples = (maxSec * sampleRate).toInt()
            val minSamples = (minSec * sampleRate).toInt()
            val collected = ArrayList<FloatArray>()
            var total = 0

            for ((s, e) in cleanSpans) {
                if (total >= maxSamples) break
                val startIdx = (s * sampleRate).toInt().coerceIn(0, audio.size)
                val endIdx = (e * sampleRate).toInt().coerceIn(startIdx, audio.size)
                val take = min(endIdx - startIdx, maxSamples - total)
                if (take > 0) {
                    collected += audio.copyOfRange(startIdx, startIdx + take)
                    total += take
                }
            }

            if (total < minSamples) return null

            val combined = FloatArray(total)
            var pos = 0
            for (chunk in collected) {
                chunk.copyInto(combined, destinationOffset = pos)
                pos += chunk.size
            }
            return combined
        }

        /** Writes a standard 16 kHz mono 16-bit PCM WAV file for VoxLock voice enrollment. */
        fun writeWav16kMono(file: File, samples: FloatArray) {
            val dataBytes = samples.size * 2
            val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
                put("RIFF".toByteArray(Charsets.US_ASCII))
                putInt(36 + dataBytes)
                put("WAVE".toByteArray(Charsets.US_ASCII))
                put("fmt ".toByteArray(Charsets.US_ASCII))
                putInt(16) // PCM chunk size
                putShort(1) // PCM format
                putShort(1) // Mono
                putInt(SAMPLE_RATE)
                putInt(SAMPLE_RATE * 2) // Byte rate
                putShort(2) // Block align
                putShort(16) // Bits per sample
                put("data".toByteArray(Charsets.US_ASCII))
                putInt(dataBytes)
            }.array()

            val pcm = ByteBuffer.allocate(dataBytes).order(ByteOrder.LITTLE_ENDIAN)
            for (s in samples) {
                val v = (s.coerceIn(-1f, 1f) * Short.MAX_VALUE).toInt().toShort()
                pcm.putShort(v)
            }

            FileOutputStream(file).use { out ->
                out.write(header)
                out.write(pcm.array())
            }
        }
    }
}
