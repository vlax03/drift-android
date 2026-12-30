package com.drift.recorder

import com.drift.recorder.ai.ChargingTranscriptionWorker
import com.drift.recorder.ai.ConversationDiarizer
import com.drift.recorder.ai.LiveSpeakerTracker
import com.drift.recorder.ai.LocalMeetingSummarizer
import com.drift.recorder.ai.ModelDownloader
import com.drift.recorder.ai.ModelManager
import com.drift.recorder.ai.ModelManagerState
import com.drift.recorder.ai.ModelTransferKind
import com.drift.recorder.ai.SpeakerTurn
import com.drift.recorder.ai.TranscriptionProgressTracker
import com.drift.recorder.data.DriftLog
import com.drift.recorder.data.RecordingEntity
import com.drift.recorder.data.SegmentEntity
import com.drift.recorder.data.SyncStatus
import com.drift.recorder.security.CryptoAudioStore
import com.drift.recorder.security.TranscriptionCheckpoint
import com.drift.recorder.sync.GoogleDriveApiClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class DriftReliabilityTest {

    @Test
    fun splitLongTurnsHandlesOneHourMonologueWithoutGapsOrOversizedClips() {
        val oneHourSec = 3_600f
        val monologue = listOf(SpeakerTurn(0f, oneHourSec, speakerId = 2, hasOverlap = true))
        val chunks = ConversationDiarizer.splitLongTurns(monologue, maxTurnSec = 18.0f)

        assertTrue("Expected >= 200 chunks for 1-hour monologue, got ${chunks.size}", chunks.size >= 200)
        assertEquals(0f, chunks.first().startSec, 0.001f)
        assertEquals(oneHourSec, chunks.last().endSec, 0.001f)

        for (i in chunks.indices) {
            val c = chunks[i]
            val dur = c.endSec - c.startSec
            assertTrue("Chunk $i duration $dur exceeded 18s cap", dur <= 18.01f)
            assertTrue("Chunk $i duration $dur too small", dur > 0.15f)
            assertEquals(2, c.speakerId)
            assertTrue("Overlap flag must be preserved", c.hasOverlap)
            if (i > 0) {
                assertEquals("Gap/overlap between chunk ${i - 1} and $i", chunks[i - 1].endSec, c.startSec, 0.001f)
            }
        }
    }

    @Test
    fun splitLongTurnsPreservesShortTurnsAndSplitsMixedMultiSpeakerConversation() {
        val mixed = listOf(
            SpeakerTurn(0f, 4.2f, speakerId = 0, hasOverlap = false),
            SpeakerTurn(4.5f, 49.5f, speakerId = 1, hasOverlap = true), // 45s -> split into 3 chunks
            SpeakerTurn(50.0f, 61.0f, speakerId = 0, hasOverlap = false)
        )
        val result = ConversationDiarizer.splitLongTurns(mixed, maxTurnSec = 18.0f)

        assertEquals(5, result.size)
        assertEquals(mixed[0], result[0])
        assertEquals(1, result[1].speakerId)
        assertEquals(1, result[2].speakerId)
        assertEquals(1, result[3].speakerId)
        assertTrue(result[1].hasOverlap && result[2].hasOverlap && result[3].hasOverlap)
        assertEquals(4.5f, result[1].startSec, 0.001f)
        assertEquals(49.5f, result[3].endSec, 0.001f)
        assertEquals(mixed[2], result[4])
    }

    @Test
    fun splitLongTurnsFiltersDegenerateAndNaNInputsSafely() {
        val dirty = listOf(
            SpeakerTurn(Float.NaN, 10f, 0),
            SpeakerTurn(0f, Float.POSITIVE_INFINITY, 0),
            SpeakerTurn(5f, 5f, 0),
            SpeakerTurn(12f, 4f, 1),
            SpeakerTurn(1f, 3f, 2)
        )
        val result = ConversationDiarizer.splitLongTurns(dirty)
        assertEquals(1, result.size)
        assertEquals(1f, result[0].startSec, 0.001f)
        assertEquals(3f, result[0].endSec, 0.001f)
        assertEquals(2, result[0].speakerId)
    }

    @Test
    fun splitLongTurnsFindsMultipleQuietPauseValleysAcrossLongRecording() {
        val sr = 16_000
        val totalSec = 52
        // Place quiet 600 ms pauses around 13s, 27s, and 41s inside loud speech
        val audio = FloatArray(totalSec * sr) { idx ->
            val sec = idx.toFloat() / sr
            val inPause = (sec in 12.7f..13.3f) || (sec in 26.7f..27.3f) || (sec in 40.7f..41.3f)
            if (inPause) 0.0004f else 0.40f
        }
        val chunks = ConversationDiarizer.splitLongTurns(
            turns = listOf(SpeakerTurn(0f, totalSec.toFloat(), speakerId = 0)),
            samples = audio,
            sampleRate = sr,
            maxTurnSec = 18.0f,
            minChunkSec = 8.0f
        )

        assertEquals("Expected 4 chunks split at 3 pause valleys", 4, chunks.size)
        assertTrue("Split 1 expected near 13.0s, got ${chunks[0].endSec}", chunks[0].endSec in 12.6f..13.4f)
        assertTrue("Split 2 expected near 27.0s, got ${chunks[1].endSec}", chunks[1].endSec in 26.6f..27.4f)
        assertTrue("Split 3 expected near 41.0s, got ${chunks[2].endSec}", chunks[2].endSec in 40.6f..41.4f)
        assertEquals(totalSec.toFloat(), chunks[3].endSec, 0.001f)
    }

    @Test
    fun crossWindowAlignmentTracksThreeSpeakersRotatingAcrossFourWindows() {
        val tracker = LiveSpeakerTracker(matchThreshold = 0.40f, expectedSpeakers = 3)

        val spkA = floatArrayOf(1.0f, 0.05f, 0.0f, 0.0f)
        val spkB = floatArrayOf(0.0f, 1.0f, 0.05f, 0.0f)
        val spkC = floatArrayOf(0.0f, 0.0f, 1.0f, 0.05f)

        // Window 1: A=0, B=1, C=2
        val m1 = tracker.alignWindowSpeakers(mapOf(0 to (spkA to 48_000), 1 to (spkB to 48_000), 2 to (spkC to 48_000)))
        assertEquals(mapOf(0 to 0, 1 to 1, 2 to 2), m1)

        // Window 2: C leads (local 0), A is local 1, B is local 2
        val m2 = tracker.alignWindowSpeakers(
            mapOf(
                0 to (floatArrayOf(0.02f, 0.0f, 0.98f, 0.12f) to 48_000),
                1 to (floatArrayOf(0.96f, 0.10f, 0.02f, 0.0f) to 48_000),
                2 to (floatArrayOf(0.05f, 0.97f, 0.08f, 0.0f) to 48_000)
            )
        )
        assertEquals(2, m2[0])
        assertEquals(0, m2[1])
        assertEquals(1, m2[2])

        // Window 3: Only B (local 0) and C (local 1) speak
        val m3 = tracker.alignWindowSpeakers(
            mapOf(
                0 to (floatArrayOf(0.0f, 0.95f, 0.12f, 0.0f) to 40_000),
                1 to (floatArrayOf(0.0f, 0.04f, 0.96f, 0.10f) to 40_000)
            )
        )
        assertEquals(1, m3[0])
        assertEquals(2, m3[1])

        // Window 4: Only A (local 0) speaks
        val m4 = tracker.alignWindowSpeakers(mapOf(0 to (floatArrayOf(0.95f, 0.12f, 0.0f, 0.0f) to 40_000)))
        assertEquals(0, m4[0])
        assertEquals(3, tracker.speakerCount())
    }

    @Test
    fun crossWindowAlignmentEnforcesExpectedSpeakersCapAndRejectsShortNoise() {
        val tracker = LiveSpeakerTracker(
            matchThreshold = 0.45f,
            minSamplesForNewSpeaker = 24_000,
            expectedSpeakers = 2
        )
        tracker.alignWindowSpeakers(
            mapOf(
                0 to (floatArrayOf(1f, 0f, 0f, 0f) to 48_000),
                1 to (floatArrayOf(0f, 1f, 0f, 0f) to 48_000)
            )
        )
        // Orthogonal 3rd voice in Window 2 must NOT create a 3rd speaker when capped at 2
        val cappedMap = tracker.alignWindowSpeakers(
            mapOf(0 to (floatArrayOf(0.2f, 0.1f, 0.95f, 0f) to 48_000))
        )
        assertEquals(2, tracker.speakerCount())
        assertTrue(cappedMap[0] in listOf(0, 1))

        // Uncapped tracker must still reject short noisy bursts (< 1.5s) from creating new speakers
        val uncapped = LiveSpeakerTracker(matchThreshold = 0.45f, minSamplesForNewSpeaker = 24_000, expectedSpeakers = -1)
        uncapped.alignWindowSpeakers(mapOf(0 to (floatArrayOf(1f, 0f, 0f, 0f) to 48_000)))
        uncapped.alignWindowSpeakers(mapOf(0 to (floatArrayOf(0f, 0f, 1f, 0f) to 12_000))) // 0.75s < 1.5s
        assertEquals(1, uncapped.speakerCount())
    }

    @Test
    fun checkpointJsonRoundTripPreservesSamplesCentroidsAndHandlesCorruptInput() {
        val original = TranscriptionCheckpoint(
            completedSamples = 5_760_000L, // 6 minutes at 16 kHz
            speakerCentroids = listOf(
                0 to floatArrayOf(0.8f, 0.6f, 0.0f),
                1 to floatArrayOf(0.0f, 0.2f, 0.98f)
            ),
            speakerCounts = listOf(4, 2)
        )

        val json = CryptoAudioStore.encodeCheckpointJson(original)
        val decoded = CryptoAudioStore.decodeCheckpointJson(json)
        assertNotNull(decoded)
        assertEquals(5_760_000L, decoded!!.completedSamples)
        assertEquals(2, decoded.speakerCentroids.size)
        assertEquals(0, decoded.speakerCentroids[0].first)
        assertEquals(0.8f, decoded.speakerCentroids[0].second[0], 0.001f)
        assertEquals(0.6f, decoded.speakerCentroids[0].second[1], 0.001f)
        assertEquals(1, decoded.speakerCentroids[1].first)
        assertEquals(0.98f, decoded.speakerCentroids[1].second[2], 0.001f)
        assertEquals(listOf(4, 2), decoded.speakerCounts)

        // Degenerate/corrupt checkpoints safely return null instead of crashing
        assertNull(CryptoAudioStore.decodeCheckpointJson(""))
        assertNull(CryptoAudioStore.decodeCheckpointJson("{not valid json"))
        assertNull(CryptoAudioStore.decodeCheckpointJson("""{"completedSamples":0,"speakers":[]}"""))
        assertNull(CryptoAudioStore.decodeCheckpointJson("""{"completedSamples":-10,"speakers":[]}"""))
    }

    @Test
    fun modelDownloaderManifestDetectsTruncationCorruptionAndUpgradeHashChanges() {
        val entries = listOf(
            Triple("parakeet_fp16/encoder.fp16.onnx", 1_190_000_000L, "abc123"),
            Triple("parakeet_fp16/decoder.fp16.onnx", 20_500_000L, "def456")
        )
        val serialized = ModelDownloader.formatManifestContent(entries)
        val parsed = ModelDownloader.parseManifestContent(serialized)
        assertEquals(2, parsed.size)
        assertEquals(1_190_000_000L to "abc123", parsed["parakeet_fp16/encoder.fp16.onnx"])

        // Exact size + matching SHA-256 -> consistent
        assertTrue(
            ModelDownloader.isAssetConsistent(
                exists = true,
                actualLength = 1_190_000_000L,
                expectedSha256 = "ABC123",
                manifestEntry = parsed["parakeet_fp16/encoder.fp16.onnx"]
            )
        )
        // Truncated/corrupted file size -> NOT consistent (forces re-download)
        assertFalse(
            ModelDownloader.isAssetConsistent(
                exists = true,
                actualLength = 500_000_000L,
                expectedSha256 = "abc123",
                manifestEntry = parsed["parakeet_fp16/encoder.fp16.onnx"]
            )
        )
        // Missing or zero-byte file -> NOT consistent
        assertFalse(ModelDownloader.isAssetConsistent(exists = false, actualLength = 0L, expectedSha256 = "abc123", manifestEntry = parsed["parakeet_fp16/encoder.fp16.onnx"]))
        assertFalse(ModelDownloader.isAssetConsistent(exists = true, actualLength = 0L, expectedSha256 = "abc123", manifestEntry = null))
        // Upgraded model SHA-256 in app vs older manifest -> NOT consistent
        assertFalse(
            ModelDownloader.isAssetConsistent(
                exists = true,
                actualLength = 1_190_000_000L,
                expectedSha256 = "new_hash_v4",
                manifestEntry = parsed["parakeet_fp16/encoder.fp16.onnx"]
            )
        )
        // Pre-manifest existing install (manifestEntry == null, file exists & non-empty) -> backwards compatible
        assertTrue(
            ModelDownloader.isAssetConsistent(
                exists = true,
                actualLength = 1_190_000_000L,
                expectedSha256 = "abc123",
                manifestEntry = null
            )
        )
    }

    @Test
    fun modelManagerStateFlagsAndByteFormattingCoverAllTransferKinds() {
        val idle = ModelManagerState(standardReady = true, heavyReady = false)
        assertFalse(idle.isBusy)
        assertFalse(idle.isPreparingStandard)
        assertFalse(idle.isDownloadingHeavy)
        assertFalse(idle.isRemovingHeavy)

        val std = idle.copy(transferKind = ModelTransferKind.PREPARING_STANDARD)
        assertTrue(std.isBusy && std.isPreparingStandard)

        val heavy = idle.copy(transferKind = ModelTransferKind.DOWNLOADING_HEAVY)
        assertTrue(heavy.isBusy && heavy.isDownloadingHeavy)

        val remove = idle.copy(transferKind = ModelTransferKind.REMOVING_HEAVY)
        assertTrue(remove.isBusy && remove.isRemovingHeavy)

        assertEquals("0 B", ModelManager.formatBytes(-50L))
        assertEquals("512 B", ModelManager.formatBytes(512L))
        assertEquals("10 KB", ModelManager.formatBytes(10_240L))
        assertEquals("25.0 MB", ModelManager.formatBytes(25L * 1_048_576L))
        assertEquals("1.22 GB", ModelManager.formatBytes((1.22 * 1_073_741_824.0).toLong()))
        assertEquals("", ModelManager.formatTransferSize(0L, 0L))
        assertEquals("10.0 MB / 1.00 GB", ModelManager.formatTransferSize(10L * 1_048_576L, 1_073_741_824L))
    }

    @Test
    fun transcriptionProgressTrackerClampsProgressIsolatesRecordingsAndClearsCleanly() {
        TranscriptionProgressTracker.onFinish()
        assertFalse(TranscriptionProgressTracker.isRunning)

        TranscriptionProgressTracker.onStart("rec-a", "Meeting A", totalWindows = 0)
        assertEquals(1, TranscriptionProgressTracker.state.value.totalWindows)
        assertTrue(TranscriptionProgressTracker.isRecordingActive("rec-a"))

        // Clamping extreme progress values
        TranscriptionProgressTracker.onProgress("rec-a", "Over", 1.8f, currentWindow = 0, totalWindows = 0)
        assertEquals(1f, TranscriptionProgressTracker.state.value.progress, 0.001f)
        assertEquals(1, TranscriptionProgressTracker.state.value.currentWindow)
        assertEquals(1, TranscriptionProgressTracker.state.value.totalWindows)

        TranscriptionProgressTracker.onProgress("rec-a", "Under", -0.5f)
        assertEquals(0f, TranscriptionProgressTracker.state.value.progress, 0.001f)

        // Finishing wrong ID does not disrupt active recording
        TranscriptionProgressTracker.onFinish("rec-other")
        assertTrue(TranscriptionProgressTracker.isRunning)
        assertTrue(TranscriptionProgressTracker.isRecordingActive("rec-a"))

        TranscriptionProgressTracker.onFinish("rec-a")
        assertFalse(TranscriptionProgressTracker.isRunning)
        assertNull(TranscriptionProgressTracker.state.value.activeRecordingId)
    }

    @Test
    fun pcmStreamAlignmentSurvivesRandomOddChunkSizesAcrossStream() {
        val totalSamples = 5_000
        val expectedShorts = ShortArray(totalSamples) { i -> ((i * 73) % 60_000 - 30_000).toShort() }
        val rawBytes = ByteArray(totalSamples * 2)
        ByteBuffer.wrap(rawBytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().put(expectedShorts)

        val reconstructed = ArrayList<Float>(totalSamples)
        var offset = 0
        var carry: Byte? = null
        val chunkSizes = intArrayOf(1, 3, 5, 2, 7, 1, 11, 4, 13, 17, 1, 0, 9)
        var step = 0

        while (offset < rawBytes.size) {
            val len = minOf(chunkSizes[step % chunkSizes.size], rawBytes.size - offset)
            val slice = rawBytes.copyOfRange(offset, offset + len)
            val (floats, nextCarry) = ChargingTranscriptionWorker.pcmBytesToFloatsAligned(slice, len, carry)
            carry = nextCarry
            floats.forEach { reconstructed += it }
            offset += len
            step++
        }

        assertNull("Expected no leftover trailing byte for even PCM stream", carry)
        assertEquals(totalSamples, reconstructed.size)
        for (i in 0 until totalSamples) {
            assertEquals("Mismatch at sample $i", expectedShorts[i] / 32768f, reconstructed[i], 0.0001f)
        }
    }

    @Test
    fun driftLogRingBufferCapsSizeFormatsTimestampsAndIsThreadSafe() {
        DriftLog.clear()
        assertEquals(0, DriftLog.entryCount())
        assertEquals("abcdef12", DriftLog.shortId("abcdef1234567890"))
        assertEquals("none", DriftLog.shortId(null))
        assertEquals("none", DriftLog.shortId("   "))

        val threads = 4
        val perThread = 100
        val pool = Executors.newFixedThreadPool(threads)
        val latch = CountDownLatch(threads)
        for (t in 0 until threads) {
            pool.execute {
                for (i in 0 until perThread) {
                    DriftLog.i("Test$t", "event=$i")
                }
                latch.countDown()
            }
        }
        assertTrue(latch.await(5, TimeUnit.SECONDS))
        pool.shutdown()

        assertEquals(DriftLog.MAX_ENTRIES, DriftLog.entryCount())
        val dump = DriftLog.dumpText()
        assertTrue(dump.startsWith("=== Drift Diagnostics Log (${DriftLog.MAX_ENTRIES} events) ==="))
        assertTrue(dump.contains("[I/Test"))
        DriftLog.clear()
    }

    @Test
    fun googleDriveIncrementalSyncDecisionSkipsOnlySyncedUnlessForced() {
        assertFalse(GoogleDriveApiClient.shouldUploadMeetingFiles(SyncStatus.SYNCED, forceFullSync = false))
        assertTrue(GoogleDriveApiClient.shouldUploadMeetingFiles(SyncStatus.SYNCED, forceFullSync = true))
        assertTrue(GoogleDriveApiClient.shouldUploadMeetingFiles(SyncStatus.NOT_SYNCED, forceFullSync = false))
        assertTrue(GoogleDriveApiClient.shouldUploadMeetingFiles(SyncStatus.PENDING_SYNC, forceFullSync = false))
        assertTrue(GoogleDriveApiClient.shouldUploadMeetingFiles(SyncStatus.SYNC_FAILED, forceFullSync = false))
    }

    @Test
    fun oneHourMeetingSummarizesFastAndExtractsCappedDecisionsAndActionItems() {
        val meetingMs = ZonedDateTime.of(2026, 12, 30, 9, 0, 0, 0, ZoneOffset.UTC)
            .toInstant().toEpochMilli()
        val rec = RecordingEntity(
            id = "rec-60min",
            title = "Quarterly Field Operations Review",
            createdAtMs = meetingMs,
            durationMs = 3_600_000L,
            speechDurationMs = 3_420_000L,
            inputSource = "BT HEADSET"
        )
        val speakers = listOf("Alex", "Jordan", "Sam", "Taylor")
        val segments = (0 until 300).map { idx ->
            val spk = speakers[idx % speakers.size]
            val text = when (idx) {
                5 -> "We agreed to standardize on the modular pump assembly for all regional sites."
                40 -> "We decided to shift phase two concrete pouring to January 15."
                80 -> "I'll send the revised structural budget by Friday."
                140 -> "Jordan, can you coordinate the fire marshal inspection next Monday?"
                210 -> "Let's finalize the vendor delivery schedule in 3 days."
                275 -> "We confirmed the safety training signoff is required before site entry."
                else -> "Update $idx covering site logistics, material lead times, crew staffing, and milestone tracking."
            }
            SegmentEntity(
                id = (idx + 1).toLong(),
                recordingId = rec.id,
                timestampMs = idx * 12_000L,
                wallClockMs = meetingMs + idx * 12_000L,
                speakerLabel = spk,
                originalText = text
            )
        }

        val startMs = System.currentTimeMillis()
        val result = LocalMeetingSummarizer.summarize(rec, segments, ZoneOffset.UTC)
        val elapsedMs = System.currentTimeMillis() - startMs

        assertTrue("Expected 1-hour meeting summary to complete in <1500ms, took ${elapsedMs}ms", elapsedMs < 1_500L)
        assertEquals(4, result.participants.size)
        assertTrue(result.summary.overview.isNotBlank())
        assertTrue("Decisions should be capped at 5", result.decisions.size in 1..5)
        assertTrue("Action items should be capped at 15", result.actionItems.size in 3..15)
        assertTrue(result.actionItems.any { it.owner == "Alex" && it.task.contains("budget", ignoreCase = true) })
        assertTrue(result.actionItems.any { it.owner == "Jordan" && it.task.contains("inspection", ignoreCase = true) })
    }
}
