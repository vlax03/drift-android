package com.drift.recorder.ai

import com.drift.recorder.data.SegmentEntity
import com.k2fsa.sherpa.onnx.FastClusteringConfig
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineSpeakerDiarization
import com.k2fsa.sherpa.onnx.OfflineSpeakerDiarizationConfig
import com.k2fsa.sherpa.onnx.OfflineSpeakerSegmentationModelConfig
import com.k2fsa.sherpa.onnx.OfflineSpeakerSegmentationPyannoteModelConfig
import com.k2fsa.sherpa.onnx.OfflineSpeechDenoiser
import com.k2fsa.sherpa.onnx.OfflineSpeechDenoiserConfig
import com.k2fsa.sherpa.onnx.OfflineSpeechDenoiserModelConfig
import com.k2fsa.sherpa.onnx.OfflineSpeechDenoiserVoxLockModelConfig
import com.k2fsa.sherpa.onnx.OfflineTransducerModelConfig
import com.k2fsa.sherpa.onnx.SpeakerEmbeddingExtractorConfig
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
 *    - Clusters globally across the recording with complete-linkage cosine distance (0.68 threshold,
 *      or exact numClusters when the user sets Expected Speakers = 2/3/4).
 * 2. VoxLock Target-Speaker Voice Isolation (for overlapping speech):
 *    - Extracts >= 3.2s of clean non-overlapping solo speech per speaker as a voice reference.
 *    - When two speakers talk over each other, runs VoxLock separately for each speaker to strip
 *      out the interfering voice before transcription.
 * 3. NVIDIA Parakeet TDT 0.6B v2 INT8:
 *    - Top-ranked local English ASR with full punctuation/capitalization and virtually zero
 *      repetition hallucination loops.
 * 4. Memory-safe sequential execution:
 *    - Releases Diarizer -> releases VoxLock -> loads Parakeet -> releases Parakeet
 *      so models never overlap in RAM.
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
        isCancelled: () -> Boolean
    ): Pair<Boolean, List<SegmentEntity>> = withContext(Dispatchers.Default) {
        if (samples.isEmpty()) return@withContext true to emptyList()
        if (isCancelled()) return@withContext false to emptyList()

        // Stage 1: Pyannote 3.0 + 3D-Speaker ERes2Net global diarization
        val rawTurns: List<SpeakerTurn> = if (enableSpeakerId) {
            runPyannoteDiarization(samples, expectedSpeakers)
        } else {
            emptyList()
        }
        if (isCancelled()) return@withContext false to emptyList()

        // Fallback to Silero VAD turns if Pyannote produced nothing (e.g. very short clip) or speakerId off
        val turns = if (rawTurns.isNotEmpty()) {
            markOverlappingTurns(mergeAdjacentSameSpeakerTurns(rawTurns))
        } else {
            buildVadFallbackTurns(samples)
        }
        if (turns.isEmpty()) return@withContext true to emptyList()

        // Stage 2: Extract audio slice per turn; isolate overlapping turns with VoxLock
        val preparedClips = prepareTurnClips(
            samples = samples,
            turns = turns,
            isolateOverlappingSpeech = isolateOverlappingSpeech && enableSpeakerId,
            isCancelled = isCancelled
        ) ?: return@withContext false to emptyList()

        // Stage 3: Transcribe every clean / voice-isolated clip with Parakeet TDT 0.6B v2 (FP16 or INT8)
        val parakeetDir = File(modelsDir, "parakeet")
        val fp16Dir = File(modelsDir, "parakeet_fp16")
        val wantFp16 = useHeavyAsrModel &&
            File(fp16Dir, "encoder.fp16.onnx").exists() &&
            File(fp16Dir, "decoder.fp16.onnx").exists() &&
            File(fp16Dir, "joiner.fp16.onnx").exists()

        val recognizer = createParakeetRecognizer(parakeetDir, fp16Dir, wantFp16)

        val segments = mutableListOf<SegmentEntity>()
        try {
            for (clip in preparedClips) {
                if (isCancelled()) return@withContext false to emptyList()
                val stream = recognizer.createStream()
                val text = try {
                    stream.acceptWaveform(clip.samples, sampleRate = clip.sampleRate)
                    recognizer.decode(stream)
                    recognizer.getResult(stream).text.trim()
                } finally {
                    stream.release()
                }

                if (text.isEmpty()) continue

                val audioOffsetMs = baseAudioOffsetMs + (clip.turn.startSec * 1000f).toLong()
                val wallClockMs = resolveWallClock(audioOffsetMs, createdAtMs, timeline)
                segments += SegmentEntity(
                    recordingId = sessionId,
                    timestampMs = audioOffsetMs,
                    wallClockMs = wallClockMs,
                    speakerLabel = "Speaker ${clip.turn.speakerId + 1}",
                    originalText = text,
                    isOverlapping = clip.turn.hasOverlap
                )
            }
        } finally {
            recognizer.release()
        }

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
                    windowShiftRatio = 0.1f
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

    private fun buildVadFallbackTurns(samples: FloatArray): List<SpeakerTurn> {
        val engine = LocalSpeechEngine(modelsDir)
        return runCatching {
            val vadPath = File(modelsDir, "silero_vad.onnx").absolutePath
            val vad = com.k2fsa.sherpa.onnx.Vad(
                assetManager = null,
                config = com.k2fsa.sherpa.onnx.VadModelConfig(
                    sileroVadModelConfig = com.k2fsa.sherpa.onnx.SileroVadModelConfig(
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
        }.also { engine.release() }.getOrDefault(emptyList())
    }

    private data class PreparedClip(
        val turn: SpeakerTurn,
        val samples: FloatArray,
        val sampleRate: Int
    )

    private fun prepareTurnClips(
        samples: FloatArray,
        turns: List<SpeakerTurn>,
        isolateOverlappingSpeech: Boolean,
        isCancelled: () -> Boolean
    ): List<PreparedClip>? {
        val enrollFile = File(modelsDir, "voxlock/enroll.onnx")
        val chunkFile = File(modelsDir, "voxlock/chunk_int8.onnx")
        val canUseVoxLock = isolateOverlappingSpeech &&
            enrollFile.exists() && enrollFile.length() > 0L &&
            chunkFile.exists() && chunkFile.length() > 0L

        val result = arrayOfNulls<PreparedClip>(turns.size)

        // First slice all non-overlapping turns directly (fast, zero denoiser overhead)
        val overlappingBySpeaker = mutableMapOf<Int, MutableList<Int>>()
        turns.forEachIndexed { idx, turn ->
            if (turn.hasOverlap && canUseVoxLock) {
                overlappingBySpeaker.getOrPut(turn.speakerId) { mutableListOf() }.add(idx)
            } else {
                result[idx] = PreparedClip(
                    turn = turn,
                    samples = sliceTurn(samples, turn, padSec = 0.12f),
                    sampleRate = SAMPLE_RATE
                )
            }
        }

        // For each speaker involved in cross-talk, load VoxLock with that speaker's clean solo
        // voiceprint, isolate their overlapping turns, then immediately release VoxLock RAM.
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
                    // Not enough clean solo speech (>=3.2s) to enroll this speaker -> fallback to raw slice
                    for (idx in turnIndices) {
                        result[idx] = PreparedClip(
                            turn = turns[idx],
                            samples = sliceTurn(samples, turns[idx], padSec = 0.12f),
                            sampleRate = SAMPLE_RATE
                        )
                    }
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
                        val turn = turns[idx]
                        val rawClip = sliceTurn(samples, turn, padSec = 0.15f)
                        val isolated = if (denoiser != null && rawClip.isNotEmpty()) {
                            runCatching { denoiser.run(rawClip, SAMPLE_RATE) }.getOrNull()
                        } else null

                        result[idx] = if (isolated != null && isolated.samples.isNotEmpty()) {
                            PreparedClip(turn, isolated.samples, isolated.sampleRate)
                        } else {
                            PreparedClip(turn, rawClip, SAMPLE_RATE)
                        }
                    }
                } finally {
                    runCatching { denoiser?.release() }
                    runCatching { refWav.delete() }
                }
            }
        } finally {
            runCatching { tmpDir.deleteRecursively() }
        }

        return result.filterNotNull()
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

    private fun createParakeetRecognizer(
        parakeetDir: File,
        fp16Dir: File,
        wantFp16: Boolean
    ): OfflineRecognizer {
        if (wantFp16) {
            try {
                return buildParakeetRecognizer(parakeetDir, fp16Dir, useFp16 = true)
            } catch (_: Throwable) {
                // Gracefully fall back to Standard INT8 if device RAM is too tight for FP16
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

    companion object {
        const val SAMPLE_RATE = 16_000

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
         * voice enrollment. Returns null if fewer than minSec seconds of clean solo speech exist.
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
