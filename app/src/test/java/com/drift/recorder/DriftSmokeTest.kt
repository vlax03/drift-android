package com.drift.recorder

import androidx.work.NetworkType
import com.drift.recorder.ai.ChargingTranscriptionWorker
import com.drift.recorder.ai.ConversationDiarizer
import com.drift.recorder.ai.LiveSpeakerTracker
import com.drift.recorder.ai.SpeakerTurn
import com.drift.recorder.ai.TranscriptValidator
import com.drift.recorder.audio.CaptureService
import com.drift.recorder.audio.EncryptedPcmPlayer
import com.drift.recorder.audio.SilenceTrimmer
import com.drift.recorder.audio.WavVirtualStream
import com.drift.recorder.data.DriftSettings
import com.drift.recorder.data.InputValidator
import com.drift.recorder.data.RecordingEntity
import com.drift.recorder.data.SegmentEntity
import com.drift.recorder.sync.CloudSyncWorker
import com.drift.recorder.sync.TranscriptExporter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.channels.SeekableByteChannel

class DriftSmokeTest {
    @Test
    fun pcmByteOffsetAlignsToTwoBytesPerSampleAt16kHz() {
        val bytesPerMs = 32L
        val offset = (1250L * bytesPerMs) and -2L
        assertEquals(40_000L, offset)
        assertEquals(0L, offset % 2L)
    }

    @Test
    fun semverToVersionCodeFormula() {
        val versionCode = 1 * 10000 + 2 * 100 + 3
        assertEquals(10203, versionCode)
    }

    @Test
    fun validatorAcceptsHealthyMultiSpeakerTranscript() {
        val segments = listOf(
            SegmentEntity(1, "rec-1", 0L, 1_000L, "Speaker 1", "Hey everyone, let us review the schedule for Friday."),
            SegmentEntity(2, "rec-1", 4_000L, 5_000L, "Speaker 2", "Sounds good, I will handle the audio hardware check.")
        )
        val result = TranscriptValidator.validate(segments, speechDurationMs = 12_000L)
        assertTrue(result.isValid)
        assertTrue(result.summary.contains("2 speakers"))
    }

    @Test
    fun validatorRejectsEmptyTranscriptForSubstantialSpeech() {
        val result = TranscriptValidator.validate(emptyList(), speechDurationMs = 8_000L)
        assertFalse(result.isValid)
        assertEquals("EMPTY_TRANSCRIPT_FOR_SPEECH", result.failureReason)
    }

    @Test
    fun validatorDetectsRepetitionHallucinationLoop() {
        val badSegments = listOf(
            SegmentEntity(1, "rec-2", 0L, 1_000L, "Speaker 1", "the the the the the the the the the the")
        )
        val result = TranscriptValidator.validate(badSegments, speechDurationMs = 6_000L)
        assertFalse(result.isValid)
        assertEquals("REPETITION_LOOP_DETECTED", result.failureReason)
    }

    @Test
    fun liveSpeakerTrackerKeepsTwoSpeakersAsTwoSpeakers() {
        val tracker = LiveSpeakerTracker(matchThreshold = 0.40f, minSamplesForNewSpeaker = 24_000)
        // Speaker A variations (all cosine-similar >= 0.70)
        val spkA1 = floatArrayOf(1.0f, 0.1f, 0.0f, 0.0f)
        val spkA2 = floatArrayOf(0.85f, 0.35f, 0.1f, 0.0f)
        // Speaker B variations (orthogonal to A)
        val spkB1 = floatArrayOf(0.0f, 0.0f, 1.0f, 0.1f)
        val spkB2 = floatArrayOf(0.05f, 0.0f, 0.85f, 0.4f)
        // Short noisy cross-talk utterance (< 1.5s) should NOT spawn Speaker 3
        val noisyOverlap = floatArrayOf(0.5f, 0.5f, 0.5f, 0.5f)

        assertEquals("Speaker 1", tracker.assign(spkA1, 32_000))
        assertEquals("Speaker 1", tracker.assign(spkA2, 32_000))
        assertEquals("Speaker 2", tracker.assign(spkB1, 32_000))
        assertEquals("Speaker 2", tracker.assign(spkB2, 32_000))
        tracker.assign(noisyOverlap, 10_000) // < 1.5s
        assertEquals(2, tracker.speakerCount())
    }

    @Test
    fun diarizerMergesAdjacentTurnsMarksOverlapAndExtractsCleanSoloReference() {
        val raw = listOf(
            SpeakerTurn(0.0f, 2.0f, speakerId = 5),
            SpeakerTurn(2.3f, 4.5f, speakerId = 5), // small 0.3s gap -> merges with previous
            SpeakerTurn(3.8f, 8.0f, speakerId = 2)  // overlaps 3.8..4.5 (0.7s) with speaker 5
        )
        val merged = ConversationDiarizer.mergeAdjacentSameSpeakerTurns(raw)
        assertEquals(2, merged.size)
        // Chronological remap: first speaker becomes 0, second becomes 1
        assertEquals(0, merged[0].speakerId)
        assertEquals(1, merged[1].speakerId)

        val marked = ConversationDiarizer.markOverlappingTurns(merged, minOverlapSec = 0.25f)
        assertTrue(marked[0].hasOverlap)
        assertTrue(marked[1].hasOverlap)

        // Total audio 9s at 16kHz; Speaker 0 has clean solo 0.0..3.7s (3.7s >= 3.2s)
        val audio = FloatArray(9 * 16_000) { 0.1f }
        val ref0 = ConversationDiarizer.extractCleanSpeakerReference(
            audio = audio,
            sampleRate = 16_000,
            turns = marked,
            targetSpeakerId = 0,
            minSec = 3.2f
        )
        assertNotNull(ref0)
        assertTrue(ref0!!.size >= (3.2f * 16_000).toInt())

        // Speaker 1 has clean solo 4.6..8.0s (3.4s >= 3.2s)
        val ref1 = ConversationDiarizer.extractCleanSpeakerReference(
            audio = audio,
            sampleRate = 16_000,
            turns = marked,
            targetSpeakerId = 1,
            minSec = 3.2f
        )
        assertNotNull(ref1)

        // Non-existent speaker returns null
        assertNull(
            ConversationDiarizer.extractCleanSpeakerReference(audio, 16_000, marked, targetSpeakerId = 9)
        )
    }

    @Test
    fun wavWriterProducesValid44ByteRiffHeader() {
        val tmp = File.createTempFile("drift-wav-test", ".wav")
        try {
            val samples = FloatArray(1600) { 0.25f }
            ConversationDiarizer.writeWav16kMono(tmp, samples)
            assertEquals(44L + 1600L * 2L, tmp.length())
            val bytes = tmp.readBytes()
            assertEquals("RIFF", String(bytes, 0, 4, Charsets.US_ASCII))
            assertEquals("WAVE", String(bytes, 8, 4, Charsets.US_ASCII))
        } finally {
            tmp.delete()
        }
    }

    @Test
    fun cloudSyncAndQueueConstraintsHonorPowerAndWifiToggles() {
        val wifiAndCharge = CloudSyncWorker.buildConstraints(
            DriftSettings(syncRequireCharging = true, syncWifiOnly = true)
        )
        assertTrue(wifiAndCharge.requiresCharging())
        assertEquals(NetworkType.UNMETERED, wifiAndCharge.requiredNetworkType)

        val cellularOnBattery = CloudSyncWorker.buildConstraints(
            DriftSettings(syncRequireCharging = false, syncWifiOnly = false)
        )
        assertFalse(cellularOnBattery.requiresCharging())
        assertEquals(NetworkType.CONNECTED, cellularOnBattery.requiredNetworkType)

        val queueWifiCharge = ChargingTranscriptionWorker.buildQueueConstraints(
            DriftSettings(transcribeOnlyWhenCharging = true, transcribeOnlyOnWifi = true)
        )
        assertTrue(queueWifiCharge.requiresCharging())
        assertEquals(NetworkType.UNMETERED, queueWifiCharge.requiredNetworkType)
    }

    @Test
    fun csvExporterAndWebhookValidationWorkCorrectly() {
        val rec = RecordingEntity(
            id = "rec-3",
            title = "Standup",
            createdAtMs = 1_700_000_000_000L,
            durationMs = 10_000L,
            speechDurationMs = 8_000L,
            inputSource = "BT HEADSET",
            tagLabel = "Client Sync",
            tagColorHex = "#3B82F6"
        )
        val segs = listOf(
            SegmentEntity(1, "rec-3", 500L, 1_700_000_000_500L, "Alex", "He said \"ship it\" today.")
        )
        val csv = TranscriptExporter.formatAsCsv(rec, segs)
        assertTrue(csv.startsWith("Date,Time,Recording,Tag,Input,Speaker,Transcript"))
        assertTrue(csv.contains("\"Client Sync\""))
        assertTrue(csv.contains("\"Alex\""))
        assertTrue(csv.contains("\"He said \"\"ship it\"\" today.\""))

        assertFalse(CloudSyncWorker.isValidWebhookUrl("http://insecure.example.com"))
        assertTrue(CloudSyncWorker.isValidWebhookUrl("https://script.google.com/macros/s/abc/exec"))
        assertTrue(CloudSyncWorker.isResponseAccepted("{\"ok\":true}"))
        assertFalse(CloudSyncWorker.isResponseAccepted("{\"ok\":false,\"error\":\"unauthorized\"}"))
    }

    @Test
    fun inputValidatorSanitizesTitlesTagsSpeakersColorsAndWebhooks() {
        assertEquals("Weekly Sync", InputValidator.sanitizeTitle("  Weekly\n\tSync  ", "Fallback"))
        assertEquals("Fallback", InputValidator.sanitizeTitle("   \n  ", "Fallback"))
        assertEquals(InputValidator.MAX_TITLE_LENGTH, InputValidator.sanitizeTitle("A".repeat(120), "F").length)
        assertNotNull(InputValidator.validateTitleError("   "))
        assertNotNull(InputValidator.validateTitleError("A".repeat(InputValidator.MAX_TITLE_LENGTH + 1)))
        assertNull(InputValidator.validateTitleError("Client Call"))

        assertNull(InputValidator.sanitizeTag("   "))
        assertEquals("Alex", InputValidator.sanitizeTag("  Alex\r\n "))
        assertEquals(InputValidator.MAX_TAG_LENGTH, InputValidator.sanitizeTag("T".repeat(60))!!.length)
        assertNotNull(InputValidator.validateTagError("T".repeat(InputValidator.MAX_TAG_LENGTH + 1)))
        assertNull(InputValidator.validateTagError("Standup"))

        assertEquals("Speaker 1", InputValidator.sanitizeSpeakerName("  ", "Speaker 1"))
        assertNotNull(InputValidator.validateSpeakerError(""))

        assertEquals("#10B981", InputValidator.normalizeTagColorHex("#10b981"))
        assertEquals(InputValidator.DEFAULT_TAG_COLOR_HEX, InputValidator.normalizeTagColorHex("not-a-color"))
        assertEquals(InputValidator.DEFAULT_TAG_COLOR_HEX, InputValidator.normalizeTagColorHex("#12345"))

        // Strict HTTPS webhook checks
        assertTrue(InputValidator.isValidHttpsWebhookUrl("https://script.google.com/macros/s/abc123/exec"))
        assertFalse(InputValidator.isValidHttpsWebhookUrl("http://script.google.com/macros/s/abc123/exec"))
        assertFalse(InputValidator.isValidHttpsWebhookUrl("https://localhost/hook"))
        assertFalse(InputValidator.isValidHttpsWebhookUrl("https://user:pass@script.google.com/exec"))
        assertFalse(InputValidator.isValidHttpsWebhookUrl("https://bad host.com/exec"))
        assertFalse(InputValidator.isValidHttpsWebhookUrl("https:///missing-host"))
        assertNull(InputValidator.validateWebhookError(""))
        assertNotNull(InputValidator.validateWebhookError("http://bad.example.com"))
    }

    @Test
    fun csvExporterNeutralizesSpreadsheetFormulaInjectionAndLongFilenames() {
        assertEquals("\"'=SUM(A1:A2)\"", TranscriptExporter.csvEscape("=SUM(A1:A2)"))
        assertEquals("\"'+1+2\"", TranscriptExporter.csvEscape("+1+2"))
        assertEquals("\"'-cmd\"", TranscriptExporter.csvEscape("-cmd"))
        assertEquals("\"'@HYPERLINK\"", TranscriptExporter.csvEscape("@HYPERLINK"))
        assertEquals("\"Normal text\"", TranscriptExporter.csvEscape("Normal text"))

        val longSafe = InputValidator.safeExportFilename("...///${"A".repeat(120)}///...")
        assertTrue(longSafe.length <= 64)
        assertFalse(longSafe.startsWith("."))
        assertEquals("drift_transcript", InputValidator.safeExportFilename("...///"))
    }

    @Test
    fun pcmStreamAlignmentPreservesSamplesAcrossOddByteChunkBoundaries() {
        // Three 16-bit little-endian samples: 16384 (0.5f), -16384 (-0.5f), 8192 (0.25f)
        val raw = byteArrayOf(
            0x00, 0x40,       // +16384
            0x00, 0xC0.toByte(), // -16384
            0x00, 0x20        // +8192
        )
        // Split across odd-length reads: 3 bytes then 3 bytes
        val (firstFloats, carry1) = ChargingTranscriptionWorker.pcmBytesToFloatsAligned(
            bytes = raw.copyOfRange(0, 3),
            length = 3,
            carryByte = null
        )
        assertEquals(1, firstFloats.size)
        assertEquals(0.5f, firstFloats[0], 0.001f)
        assertNotNull(carry1)

        val (secondFloats, carry2) = ChargingTranscriptionWorker.pcmBytesToFloatsAligned(
            bytes = raw.copyOfRange(3, 6),
            length = 3,
            carryByte = carry1
        )
        assertEquals(2, secondFloats.size)
        assertEquals(-0.5f, secondFloats[0], 0.001f)
        assertEquals(0.25f, secondFloats[1], 0.001f)
        assertNull(carry2)
    }

    @Test
    fun transcriptValidatorCatchesOddAlignedBigramLoopsAndNegativeDuration() {
        // Odd-aligned bigram loop: "okay" (idx 0) followed by 5x "thank you" (idx 1..10)
        val oddLoop = listOf(
            SegmentEntity(1, "rec-loop", 0L, 1_000L, "Speaker 1", "okay thank you thank you thank you thank you thank you")
        )
        val res = TranscriptValidator.validate(oddLoop, speechDurationMs = 8_000L)
        assertFalse(res.isValid)
        assertEquals("REPETITION_LOOP_DETECTED", res.failureReason)

        // Negative speechDurationMs should not crash or misreport
        val negRes = TranscriptValidator.validate(emptyList(), speechDurationMs = -5_000L)
        assertTrue(negRes.isValid)
    }

    @Test
    fun diarizerFiltersDegenerateTurnsAndGuardsEmptyReferenceAudio() {
        val dirtyTurns = listOf(
            SpeakerTurn(Float.NaN, 2.0f, 0),
            SpeakerTurn(3.0f, 3.0f, 0),
            SpeakerTurn(5.0f, 2.0f, 1),
            SpeakerTurn(-1.0f, 2.5f, 3)
        )
        val cleaned = ConversationDiarizer.mergeAdjacentSameSpeakerTurns(dirtyTurns)
        assertEquals(1, cleaned.size)
        assertEquals(0.0f, cleaned[0].startSec, 0.001f)
        assertEquals(2.5f, cleaned[0].endSec, 0.001f)
        assertEquals(0, cleaned[0].speakerId)

        assertNull(
            ConversationDiarizer.extractCleanSpeakerReference(
                audio = FloatArray(0),
                sampleRate = 16_000,
                turns = cleaned,
                targetSpeakerId = 0
            )
        )
    }

    @Test
    fun silenceTrimmerRemovesDeadAirAndPreservesSpeechBursts() {
        // Simulate 20 seconds (625 frames @ 32 ms = 512 samples/frame @ 16 kHz):
        // [0..3s) speech, [3..13s) 10s silence, [13..16s) speech, [16..20s) 4s silence
        val frameBytes = ByteArray(1024) { 0x12 }
        val totalFrames = 625
        val speechRanges = listOf(0 until 94, 406 until 500) // ~3s + ~3s = ~6s speech, ~14s silence

        val trimmed = SilenceTrimmer(trimEnabled = true)
        val untrimmed = SilenceTrimmer(trimEnabled = false)
        val timeline = mutableListOf<Pair<Long, Long>>()
        var trimmedBytesWritten = 0L
        var untrimmedBytesWritten = 0L

        for (i in 0 until totalFrames) {
            val isSpeech = speechRanges.any { i in it }
            val rms = if (isSpeech) 0.12f else 0.0005f
            val wallMs = 1_700_000_000_000L + i * 32L

            trimmed.processFrame(
                frameBytes = frameBytes,
                frameByteLen = frameBytes.size,
                rms = rms,
                vadSpeech = isSpeech,
                wallNowMs = wallMs,
                onTimelineEntry = { off, wall -> timeline += off to wall },
                onWriteBytes = { _, len -> trimmedBytesWritten += len }
            )
            untrimmed.processFrame(
                frameBytes = frameBytes,
                frameByteLen = frameBytes.size,
                rms = rms,
                vadSpeech = isSpeech,
                wallNowMs = wallMs,
                onTimelineEntry = { _, _ -> },
                onWriteBytes = { _, len -> untrimmedBytesWritten += len }
            )
        }

        // Untrimmed writes all 20s (0% reduction)
        assertEquals(20_000L, untrimmed.inputDurationMs)
        assertEquals(20_000L, untrimmed.savedDurationMs)
        assertEquals(0, untrimmed.reductionPercent)
        assertEquals(totalFrames * 1024L, untrimmedBytesWritten)

        // Trimmed keeps both 3s speech bursts + 256ms pre-roll (burst 2) + 2x 96ms hangover (~6.45s saved, >65% reduced!)
        assertEquals(20_000L, trimmed.inputDurationMs)
        assertTrue("Expected >= 60% silence reduction, got ${trimmed.reductionPercent}%", trimmed.reductionPercent >= 60)
        assertTrue("Expected trimmed saved audio < 7500ms, got ${trimmed.savedDurationMs}ms", trimmed.savedDurationMs in 6_000L..7_500L)
        assertTrue("Expected > 12s silence removed, got ${trimmed.trimmedDurationMs}ms", trimmed.trimmedDurationMs >= 12_500L)
        assertTrue(trimmedBytesWritten < untrimmedBytesWritten / 2)
        // Two distinct speech bursts produce 2 timeline anchors
        assertEquals(2, timeline.size)
    }

    @Test
    fun silenceTrimmerRmsFloorOverridesStickyVadOnDeadAir() {
        val frameBytes = ByteArray(1024)
        val trimmer = SilenceTrimmer(trimEnabled = true)

        // Simulate 5 seconds (156 frames) of near-zero dead air where VAD stays stuck `true`
        for (i in 0 until 156) {
            trimmer.processFrame(
                frameBytes = frameBytes,
                frameByteLen = frameBytes.size,
                rms = 0.0004f,
                vadSpeech = true,
                wallNowMs = 1_000L + i * 32L,
                onTimelineEntry = { _, _ -> },
                onWriteBytes = { _, _ -> }
            )
        }

        // RMS floor override should cut dead air off after 256ms + 96ms hangover -> >90% trimmed
        assertTrue("Expected >= 90% reduction on sticky VAD dead air, got ${trimmer.reductionPercent}%", trimmer.reductionPercent >= 90)
        assertTrue("Saved audio should be < 500ms, got ${trimmer.savedDurationMs}ms", trimmer.savedDurationMs < 500L)
    }

    @Test
    fun silenceTrimmerCapturesShortWordViaEnergyFallbackAndDropsPureSilence() {
        val frameBytes = ByteArray(1024)

        // 1. Pure silence (15 seconds = 468 frames) -> 0 bytes written, 100% trimmed
        val pureSilence = SilenceTrimmer(trimEnabled = true)
        for (i in 0 until 468) {
            pureSilence.processFrame(
                frameBytes = frameBytes,
                frameByteLen = frameBytes.size,
                rms = 0.0002f,
                vadSpeech = false,
                wallNowMs = i * 32L,
                onTimelineEntry = { _, _ -> },
                onWriteBytes = { _, _ -> }
            )
        }
        assertEquals(0L, pureSilence.savedDurationMs)
        assertEquals(100, pureSilence.reductionPercent)

        // 2. Short 160ms crisp word (5 frames, rms = 0.08f) before VAD triggers -> still preserved
        val shortWord = SilenceTrimmer(trimEnabled = true)
        for (i in 0 until 20) {
            val loud = i in 10 until 15
            shortWord.processFrame(
                frameBytes = frameBytes,
                frameByteLen = frameBytes.size,
                rms = if (loud) 0.08f else 0.0002f,
                vadSpeech = false,
                wallNowMs = i * 32L,
                onTimelineEntry = { _, _ -> },
                onWriteBytes = { _, _ -> }
            )
        }
        assertTrue("Short word should be preserved (>150ms), got ${shortWord.savedDurationMs}ms", shortWord.savedDurationMs >= 160L)
    }

    @Test
    fun encryptedPlayerChannelReadRetriesZeroByteTinkReads() {
        val payload = byteArrayOf(0x01, 0x02, 0x03, 0x04)
        var callCount = 0
        val fakeChannel = object : SeekableByteChannel {
            private var open = true
            private var pos = 0L
            override fun read(dst: ByteBuffer): Int {
                callCount += 1
                // Simulate Tink returning 0 on first 2 calls (header/segment load), then payload, then EOF
                if (callCount <= 2) return 0
                if (pos >= payload.size) return -1
                dst.put(payload)
                pos = payload.size.toLong()
                return payload.size
            }
            override fun write(src: ByteBuffer): Int = throw UnsupportedOperationException()
            override fun position(): Long = pos
            override fun position(newPosition: Long): SeekableByteChannel { pos = newPosition; return this }
            override fun size(): Long = payload.size.toLong()
            override fun truncate(size: Long): SeekableByteChannel = throw UnsupportedOperationException()
            override fun isOpen(): Boolean = open
            override fun close() { open = false }
        }

        val buf = ByteBuffer.allocate(16)
        val firstRead = EncryptedPcmPlayer.readChannelWithZeroRetry(fakeChannel, buf)
        assertEquals(4, firstRead)
        assertEquals(3, callCount)

        val eofRead = EncryptedPcmPlayer.readChannelWithZeroRetry(fakeChannel, buf)
        assertEquals(-1, eofRead)
    }

    @Test
    fun wavVirtualStreamServesHeaderSpanningReadsAndRandomSeeks() {
        val pcm = ByteArray(100) { i -> (i + 1).toByte() }
        var transientZerosLeft = 2
        val fakePcmChannel = object : SeekableByteChannel {
            private var open = true
            private var pos = 0L
            override fun read(dst: ByteBuffer): Int {
                if (transientZerosLeft > 0) {
                    transientZerosLeft -= 1
                    return 0
                }
                if (pos >= pcm.size) return -1
                val count = minOf(dst.remaining(), pcm.size - pos.toInt())
                dst.put(pcm, pos.toInt(), count)
                pos += count
                return count
            }
            override fun write(src: ByteBuffer): Int = throw UnsupportedOperationException()
            override fun position(): Long = pos
            override fun position(newPosition: Long): SeekableByteChannel { pos = newPosition; return this }
            override fun size(): Long = pcm.size.toLong()
            override fun truncate(size: Long): SeekableByteChannel = throw UnsupportedOperationException()
            override fun isOpen(): Boolean = open
            override fun close() { open = false }
        }

        WavVirtualStream(fakePcmChannel, pcm.size.toLong()).use { stream ->
            assertEquals(144L, stream.totalSize)

            // 1. Read WAV magic header
            val hdr = ByteArray(12)
            assertEquals(12, stream.readAt(0L, hdr, 0, 12))
            assertEquals("RIFF", String(hdr, 0, 4, Charsets.US_ASCII))
            assertEquals("WAVE", String(hdr, 8, 4, Charsets.US_ASCII))

            // 2. Read spanning header boundary [36..54) -> 8 bytes header ("data" + size) + 10 bytes PCM
            val span = ByteArray(18)
            assertEquals(18, stream.readAt(36L, span, 0, 18))
            assertEquals("data", String(span, 0, 4, Charsets.US_ASCII))
            assertEquals(1.toByte(), span[8])
            assertEquals(10.toByte(), span[17])

            // 3. Random seek into middle of PCM [94..104) -> pcm[50..60)
            val mid = ByteArray(10)
            assertEquals(10, stream.readAt(94L, mid, 0, 10))
            assertEquals(51.toByte(), mid[0])
            assertEquals(60.toByte(), mid[9])

            // 4. EOF returns -1
            assertEquals(-1, stream.readAt(144L, mid, 0, 10))
        }
    }

    @Test
    fun headphoneButtonActionTogglesPauseAndResumeWithDebounce() {
        // Idle -> START
        assertEquals(
            CaptureService.HeadphoneAction.START,
            CaptureService.resolveHeadphoneButtonAction(
                hasActiveSession = false,
                isPausedByUser = false,
                lastToggleMs = 0L,
                nowMs = 1_000L
            )
        )
        // Actively recording + headphone press (even if headset sent KEYCODE_MEDIA_PLAY!) -> PAUSE
        assertEquals(
            CaptureService.HeadphoneAction.PAUSE,
            CaptureService.resolveHeadphoneButtonAction(
                hasActiveSession = true,
                isPausedByUser = false,
                lastToggleMs = 1_000L,
                nowMs = 2_000L
            )
        )
        // Rapid duplicate callback within 450 ms -> debounced (null)
        assertNull(
            CaptureService.resolveHeadphoneButtonAction(
                hasActiveSession = true,
                isPausedByUser = true,
                lastToggleMs = 2_000L,
                nowMs = 2_200L
            )
        )
        // Paused + next headphone press -> RESUME
        assertEquals(
            CaptureService.HeadphoneAction.RESUME,
            CaptureService.resolveHeadphoneButtonAction(
                hasActiveSession = true,
                isPausedByUser = true,
                lastToggleMs = 2_000L,
                nowMs = 2_600L
            )
        )
    }

    @Test
    fun defaultSettingsAutoTranscribeOnBatteryAndCellular() {
        val defaults = DriftSettings()
        assertTrue(defaults.autoTranscribeAfterCapture)
        assertTrue(defaults.autoSummarizeAfterTranscript)
        assertFalse(defaults.transcribeOnlyWhenCharging)
        assertFalse(defaults.transcribeOnlyOnWifi)

        val constraints = ChargingTranscriptionWorker.buildQueueConstraints(defaults)
        assertFalse(constraints.requiresCharging())
        assertEquals(NetworkType.NOT_REQUIRED, constraints.requiredNetworkType)
    }

    @Test
    fun localMeetingSummarizerExtractsOverviewDecisionsActionItemsByPartyAndDeadlines() {
        // Anchor date: Thursday, Dec 24, 2026 12:00 UTC
        val meetingMs = java.time.ZonedDateTime.of(
            2026, 12, 24, 12, 0, 0, 0, java.time.ZoneOffset.UTC
        ).toInstant().toEpochMilli()

        val rec = RecordingEntity(
            id = "rec-field-1",
            title = "North Warehouse Site Walk",
            createdAtMs = meetingMs,
            durationMs = 180_000L,
            speechDurationMs = 150_000L,
            inputSource = "PHONE MIC",
            tagLabel = "Client"
        )
        val segments = listOf(
            SegmentEntity(
                1, rec.id, 1_000L, meetingMs + 1_000L, "Alex",
                "Thanks for meeting onsite today. We agreed to move forward with the north warehouse retrofit for 45 thousand dollars."
            ),
            SegmentEntity(
                2, rec.id, 15_000L, meetingMs + 15_000L, "Alex",
                "I'll send the revised quote by Friday. Can you schedule the safety inspection for next Monday?"
            ),
            SegmentEntity(
                3, rec.id, 30_000L, meetingMs + 30_000L, "Jordan",
                "Sure, I will email the permit drawings tomorrow by 3pm. Let's review the final contractor bids in 3 days."
            )
        )

        val result = com.drift.recorder.ai.LocalMeetingSummarizer.summarize(
            recording = rec,
            segments = segments,
            zoneId = java.time.ZoneOffset.UTC
        )

        assertEquals(listOf("Alex", "Jordan"), result.participants)
        assertTrue(result.summary.overview.contains("Alex"))
        assertTrue(result.summary.overview.contains("Jordan"))
        assertTrue("Expected at least 1 decision", result.decisions.isNotEmpty())
        assertTrue(result.decisions.any { it.contains("retrofit", ignoreCase = true) })

        // Verify party attribution + resolved ISO deadlines
        assertTrue("Expected >= 3 action items, got ${result.actionItems}", result.actionItems.size >= 3)

        val quoteItem = result.actionItems.firstOrNull { it.task.contains("quote", ignoreCase = true) }
        assertNotNull("Expected revised quote action item", quoteItem)
        assertEquals("Alex", quoteItem!!.owner)
        assertEquals("2026-12-25", quoteItem.deadlineIso)

        val inspectItem = result.actionItems.firstOrNull { it.task.contains("inspection", ignoreCase = true) }
        assertNotNull("Expected safety inspection delegation item", inspectItem)
        assertEquals("Jordan", inspectItem!!.owner)
        assertEquals("2026-12-28", inspectItem.deadlineIso)

        val permitItem = result.actionItems.firstOrNull { it.task.contains("permit", ignoreCase = true) }
        assertNotNull("Expected permit drawings action item", permitItem)
        assertEquals("Jordan", permitItem!!.owner)
        assertEquals("2026-12-25", permitItem.deadlineIso)
        assertTrue(permitItem.deadline.contains("3PM", ignoreCase = true))
    }

    @Test
    fun deadlineParserResolvesRelativeAndExplicitDates() {
        val anchor = java.time.LocalDate.of(2026, 12, 24) // Thursday

        val iso = com.drift.recorder.ai.LocalMeetingSummarizer.extractDeadline("Submit report by 2027-01-10", anchor)
        assertEquals("2027-01-10", iso?.isoDate)

        val monthDay = com.drift.recorder.ai.LocalMeetingSummarizer.extractDeadline("Send invoice by Jan 15th", anchor)
        assertEquals("2027-01-15", monthDay?.isoDate)

        val eow = com.drift.recorder.ai.LocalMeetingSummarizer.extractDeadline("Finish review by EOW", anchor)
        assertEquals("2026-12-25", eow?.isoDate)

        val inDays = com.drift.recorder.ai.LocalMeetingSummarizer.extractDeadline("Follow up in 5 days", anchor)
        assertEquals("2026-12-29", inDays?.isoDate)
    }

    @Test
    fun googleWorkspaceHubPayloadScriptAndLaptopBridgeExportStructuredData() {
        val meetingMs = 1_798_113_600_000L
        val rec = RecordingEntity(
            id = "rec-sync-1",
            title = "Client Kickoff",
            createdAtMs = meetingMs,
            durationMs = 60_000L,
            speechDurationMs = 50_000L,
            inputSource = "BT HEADSET",
            tagLabel = "Field"
        )
        val segs = listOf(
            SegmentEntity(1, rec.id, 0L, meetingMs, "Alex", "I'll send the proposal tomorrow.")
        )
        val sumResult = com.drift.recorder.ai.LocalMeetingSummarizer.summarize(rec, segs, java.time.ZoneOffset.UTC)

        val payload = CloudSyncWorker.buildSyncPayload(
            recording = rec,
            segments = segs,
            secret = "top-secret",
            summary = sumResult.summary,
            actionItems = sumResult.actionItems
        )
        assertEquals("Client Kickoff", payload.getString("title"))
        assertTrue(payload.getString("summaryOverview").isNotBlank())
        assertEquals(1, payload.getJSONArray("actionItems").length())
        assertEquals("Alex", payload.getJSONArray("actionItems").getJSONObject(0).getString("owner"))

        val script = com.drift.recorder.sync.GoogleWorkspaceSetup.buildAppsScript("my\"secret")
        assertTrue(script.contains("""const SHARED_SECRET = "my\"secret";"""))
        assertTrue(script.contains("Action_Items"))
        assertTrue(script.contains("Drift_Master_Brief.md"))
        assertTrue(script.contains("""data.action === "ping""""))

        val bridgeJson = com.drift.recorder.sync.LaptopBridgeServer.buildExportJson(
            recordings = listOf(rec),
            summariesById = mapOf(rec.id to sumResult.summary),
            actionsByRec = mapOf(rec.id to sumResult.actionItems),
            segmentsByRec = mapOf(rec.id to segs)
        )
        assertTrue(bridgeJson.contains("Client Kickoff"))
        assertTrue(bridgeJson.contains("actionItems"))
        assertTrue(com.drift.recorder.sync.LaptopBridgeServer.constantTimeEquals("123456", "123456"))
        assertFalse(com.drift.recorder.sync.LaptopBridgeServer.constantTimeEquals("123456", "123457"))

        val (path, query) = com.drift.recorder.sync.LaptopBridgeServer.parsePathAndQuery("/api/data.json?pin=654321")
        assertEquals("/api/data.json", path)
        assertEquals("654321", query["pin"])

        val md = TranscriptExporter.formatSummaryMarkdown(rec, sumResult.summary, sumResult.actionItems)
        assertTrue(md.contains("## Action Items & Deadlines"))
        assertTrue(md.contains("| Alex |"))

        val batchCsv = TranscriptExporter.formatMeetingsSummaryCsv(
            recordings = listOf(rec),
            summariesById = mapOf(rec.id to sumResult.summary),
            actionsByRecordingId = mapOf(rec.id to sumResult.actionItems)
        )
        assertTrue(batchCsv.startsWith("Date,Time,Title,Tag,Participants,Summary,Decisions,Action Items"))
        assertTrue(batchCsv.contains("\"Client Kickoff\""))
    }

    @Test
    fun structuredTxtEmailFormatterProducesCleanSingleAndBatchDossiers() {
        val meetingMs = java.time.ZonedDateTime.of(
            2026, 12, 24, 15, 30, 0, 0, java.time.ZoneOffset.UTC
        ).toInstant().toEpochMilli()

        val rec = RecordingEntity(
            id = "rec-email-1",
            title = "Site Inspection Review",
            createdAtMs = meetingMs,
            durationMs = 125_000L,
            speechDurationMs = 95_000L,
            inputSource = "PHONE MIC",
            tagLabel = "Field"
        )
        val segs = listOf(
            SegmentEntity(1, rec.id, 1_000L, meetingMs + 1_000L, "Alex", "We agreed to replace the east gate valve."),
            SegmentEntity(2, rec.id, 10_000L, meetingMs + 10_000L, "Alex", "I'll send the updated estimate by Friday. Can you confirm the site access pass tomorrow?")
        )
        val sumResult = com.drift.recorder.ai.LocalMeetingSummarizer.summarize(rec, segs, java.time.ZoneOffset.UTC)

        val singleTxt = TranscriptExporter.formatStructuredTxt(rec, segs, sumResult.summary, sumResult.actionItems)
        assertTrue(singleTxt.contains("SITE INSPECTION REVIEW"))
        assertTrue(singleTxt.contains("WHAT WAS DISCUSSED"))
        assertTrue(singleTxt.contains("DECISIONS & AGREEMENTS"))
        assertTrue(singleTxt.contains("ACTION ITEMS & DEADLINES (BY PARTY)"))
        assertTrue(singleTxt.contains("[Alex]"))
        assertTrue(singleTxt.contains("FULL TRANSCRIPT"))
        assertTrue(singleTxt.contains("Generated locally by Drift"))

        val emailBody = TranscriptExporter.formatEmailBodyPreview(rec, sumResult.summary, sumResult.actionItems)
        assertTrue(emailBody.contains("Attached is the structured .txt meeting report"))
        assertTrue(emailBody.contains("Action Items:"))

        val batchTxt = TranscriptExporter.formatBatchStructuredTxt(
            recordings = listOf(rec),
            summariesById = mapOf(rec.id to sumResult.summary),
            actionsByRecordingId = mapOf(rec.id to sumResult.actionItems),
            segmentsByRecordingId = mapOf(rec.id to segs)
        )
        assertTrue(batchTxt.contains("DRIFT FIELD MEETINGS REPORT (1 MEETING)"))
        assertTrue(batchTxt.contains("MASTER ACTION ITEMS & DEADLINES"))
        assertTrue(batchTxt.contains("MEETING 1 OF 1"))
    }

    @Test
    fun trimSilenceDefaultsOffAndRichMeetingCsvIncludesSummaryAndActionItems() {
        val defaults = DriftSettings()
        assertFalse("Silence trimming must be OFF by default", defaults.trimSilenceDuringCapture)
        assertEquals("", defaults.autoExportFolderUri)

        // Verify SilenceTrimmer(trimEnabled = false) preserves 100% of frames even on pure silence
        val frameBytes = ByteArray(1024)
        val untrimmed = SilenceTrimmer(trimEnabled = false)
        var bytesWritten = 0L
        for (i in 0 until 100) {
            untrimmed.processFrame(
                frameBytes = frameBytes,
                frameByteLen = frameBytes.size,
                rms = 0.0001f,
                vadSpeech = false,
                wallNowMs = i * 32L,
                onTimelineEntry = { _, _ -> },
                onWriteBytes = { _, len -> bytesWritten += len }
            )
        }
        assertEquals(100L * 1024L, bytesWritten)
        assertEquals(0, untrimmed.reductionPercent)
        assertEquals(0L, untrimmed.trimmedDurationMs)

        // Verify rich CSV share format includes Summary & Action Items columns
        val meetingMs = java.time.ZonedDateTime.of(
            2026, 12, 24, 15, 30, 0, 0, java.time.ZoneOffset.UTC
        ).toInstant().toEpochMilli()
        val rec = RecordingEntity(
            id = "rec-csv-1",
            title = "Field Check-In",
            createdAtMs = meetingMs,
            durationMs = 60_000L,
            speechDurationMs = 60_000L,
            inputSource = "PHONE MIC",
            tagLabel = "Client"
        )
        val segs = listOf(
            SegmentEntity(1, rec.id, 0L, meetingMs, "Alex", "I'll send the updated contract tomorrow."),
            SegmentEntity(2, rec.id, 5_000L, meetingMs + 5_000L, "Jordan", "Sounds good, thanks.")
        )
        val sumResult = com.drift.recorder.ai.LocalMeetingSummarizer.summarize(rec, segs, java.time.ZoneOffset.UTC)
        val richCsv = TranscriptExporter.formatRichMeetingCsv(rec, segs, sumResult.summary, sumResult.actionItems)
        val lines = richCsv.trim().lines()
        assertEquals("Date,Time,Recording,Tag,Input,Speaker,Transcript,Summary,Action Items", lines.first())
        assertEquals(3, lines.size) // header + 2 segments
        assertTrue(lines[1].contains("\"Alex\""))
        assertTrue(lines[1].contains("contract"))
        assertTrue(lines[1].contains("[ ] Alex:"))
        assertTrue(lines[2].endsWith("\"\",\"\""))
    }

    @Test
    fun googleDriveApiClientFormattingAndWorkerConstraintsWorkCorrectly() {
        assertEquals(
            "https://www.googleapis.com/auth/drive.file",
            com.drift.recorder.sync.GoogleDriveApiClient.DRIVE_SCOPE
        )
        val disconnected = DriftSettings()
        assertFalse(disconnected.isDriveConnected)
        assertFalse(disconnected.isDriveLocationReady)

        val accountOnly = DriftSettings(driveAccountEmail = "field@example.com")
        assertTrue(accountOnly.isDriveConnected)
        assertFalse(accountOnly.isDriveLocationReady)

        val ready = accountOnly.copy(
            driveFolderId = "folder-123",
            driveFolderPath = "My Drive / Field Projects"
        )
        assertTrue(ready.isDriveLocationReady)

        // Default Drive sync works on cellular or Wi-Fi; Wi-Fi-only toggle enforces UNMETERED
        val cellularConstraints = com.drift.recorder.sync.GoogleDriveSyncWorker.buildConstraints(ready)
        assertEquals(NetworkType.CONNECTED, cellularConstraints.requiredNetworkType)
        val wifiConstraints = com.drift.recorder.sync.GoogleDriveSyncWorker.buildConstraints(
            ready.copy(driveSyncWifiOnly = true)
        )
        assertEquals(NetworkType.UNMETERED, wifiConstraints.requiredNetworkType)

        // Drive query literal escaping handles quotes & backslashes safely
        assertEquals("Alex\\'s\\\\Folder", com.drift.recorder.sync.GoogleDriveApiClient.escapeDriveQueryLiteral("Alex's\\Folder"))
        assertEquals("2026-12-26_Site_Walk", com.drift.recorder.sync.GoogleDriveApiClient.buildMeetingFileBaseName("2026-12-26", "Site Walk"))

        // Multipart upload body contains metadata + content boundaries
        val body = String(
            com.drift.recorder.sync.GoogleDriveApiClient.buildMultipartBody(
                metadataJson = """{"name":"Drift_Meetings.csv"}""",
                mimeType = "text/csv",
                contentBytes = "a,b\n1,2\n".toByteArray(Charsets.UTF_8),
                boundary = "test_boundary"
            ),
            Charsets.UTF_8
        )
        assertTrue(body.contains("--test_boundary\r\nContent-Type: application/json; charset=UTF-8\r\n\r\n{\"name\":\"Drift_Meetings.csv\"}"))
        assertTrue(body.contains("--test_boundary\r\nContent-Type: text/csv\r\n\r\na,b\n1,2\n\r\n--test_boundary--"))
    }

    @Test
    fun googleDriveAuthErrorClassificationAndScopeChecksWorkCorrectly() {
        // Code 8 (UNREGISTERED_ON_API_CONSOLE) and code 10 (DEVELOPER_ERROR) trigger OAuth setup hint
        val unregistered = com.drift.recorder.sync.GoogleDriveApiClient.classifyAuthError(
            statusCode = 8,
            rawMessage = "8: UNREGISTERED_ON_API_CONSOLE"
        )
        assertTrue(unregistered.needsOAuthSetupHint)
        assertTrue(unregistered.userMessage.contains("UNREGISTERED_ON_API_CONSOLE"))

        val devErr = com.drift.recorder.sync.GoogleDriveApiClient.classifyAuthError(
            statusCode = 10,
            rawMessage = "10: DEVELOPER_ERROR"
        )
        assertTrue(devErr.needsOAuthSetupHint)

        // Code 16 with "Account reauth failed" (Play Services missing/mismatched SHA-1) triggers setup hint
        val reauthFailed = com.drift.recorder.sync.GoogleDriveApiClient.classifyAuthError(
            statusCode = 16,
            rawMessage = "16: Account reauth failed.",
            elapsedMs = 400L
        )
        assertTrue(reauthFailed.needsOAuthSetupHint)
        assertTrue(reauthFailed.userMessage.contains("Account reauth failed"))

        // Code 16 genuine user cancel after viewing consent screen (> 1.5s) does NOT show setup hint
        val userCancel = com.drift.recorder.sync.GoogleDriveApiClient.classifyAuthError(
            statusCode = 16,
            rawMessage = "16: CANCELED",
            elapsedMs = 4_000L
        )
        assertFalse(userCancel.needsOAuthSetupHint)
        assertTrue(userCancel.userMessage.contains("cancelled", ignoreCase = true))

        // Null-data RESULT_CANCELED returning instantly (< 1.5s) flags OAuth setup mismatch
        val instantNullCancel = com.drift.recorder.sync.GoogleDriveApiClient.classifyCancelledResolutionWithoutData(
            elapsedMs = 250L
        )
        assertTrue(instantNullCancel.needsOAuthSetupHint)

        val slowNullCancel = com.drift.recorder.sync.GoogleDriveApiClient.classifyCancelledResolutionWithoutData(
            elapsedMs = 5_000L
        )
        assertFalse(slowNullCancel.needsOAuthSetupHint)

        // Network error code 7 is classified as network error, not OAuth config error
        val netErr = com.drift.recorder.sync.GoogleDriveApiClient.classifyAuthError(
            statusCode = 7,
            rawMessage = "7: NETWORK_ERROR"
        )
        assertFalse(netErr.needsOAuthSetupHint)
        assertTrue(netErr.userMessage.contains("network", ignoreCase = true))

        // Granted scope check detects unchecked Drive file permission on granular consent screen
        assertTrue(
            com.drift.recorder.sync.GoogleDriveApiClient.hasRequiredDriveScope(
                listOf("https://www.googleapis.com/auth/drive.file")
            )
        )
        assertFalse(
            com.drift.recorder.sync.GoogleDriveApiClient.hasRequiredDriveScope(
                listOf("email", "profile")
            )
        )
        assertTrue(com.drift.recorder.sync.GoogleDriveApiClient.hasRequiredDriveScope(emptyList()))
    }

    @Test
    fun aiHandoffGuideGeneratorCoversInitialEmptySetupAndPopulatedLibrary() {
        val gen = com.drift.recorder.sync.AiHandoffGuideGenerator

        // Folder & file URL helpers handle root, blank, and normal IDs
        assertEquals("https://drive.google.com/drive/my-drive", gen.buildFolderUrl("root"))
        assertEquals("https://drive.google.com/drive/my-drive", gen.buildFolderUrl("  "))
        assertEquals("https://drive.google.com/drive/folders/abc123", gen.buildFolderUrl("abc123"))
        assertNull(gen.buildFileUrl("  "))
        assertEquals("https://drive.google.com/file/d/file999/view", gen.buildFileUrl("file999"))
        assertEquals("Q1 \\| Plan Review", gen.escapeMdCell("Q1 | Plan\nReview"))

        // 1. Initial setup with 0 recordings still produces a complete manual
        val emptyGuide = gen.generate(
            com.drift.recorder.sync.AiHandoffContext(
                accountEmail = "user@example.com",
                folderId = "folder_abc",
                folderPath = "My Drive / Drift",
                masterFileIds = com.drift.recorder.sync.DriveMasterFileIds(
                    meetingsCsvId = "id_meetings",
                    actionItemsCsvId = "id_actions",
                    fieldReportTxtId = "id_report"
                ),
                syncedAtMs = 1_798_300_000_000L
            )
        )
        assertTrue(emptyGuide.contains("# Drift Workspace — AI Assistant Instructions"))
        assertTrue(emptyGuide.contains("user@example.com"))
        assertTrue(emptyGuide.contains("folder_abc"))
        assertTrue(emptyGuide.contains("https://drive.google.com/drive/folders/folder_abc"))
        assertTrue(emptyGuide.contains("https://drive.google.com/file/d/id_meetings/view"))
        assertTrue(emptyGuide.contains("'folder_abc' in parents and trashed = false"))
        assertTrue(emptyGuide.contains("Drift_Meetings.csv"))
        assertTrue(emptyGuide.contains("Drift_Action_Items.csv"))
        assertTrue(emptyGuide.contains("Drift_Field_Report.txt"))
        assertTrue(emptyGuide.contains("No recordings have been synced to this folder yet"))
        assertTrue(emptyGuide.contains("AI_Outputs/"))

        // 2. Populated library includes sorted index, participants, tags, and action item counts
        val olderMs = java.time.ZonedDateTime.of(2026, 12, 20, 10, 0, 0, 0, java.time.ZoneOffset.UTC)
            .toInstant().toEpochMilli()
        val newerMs = java.time.ZonedDateTime.of(2026, 12, 26, 15, 0, 0, 0, java.time.ZoneOffset.UTC)
            .toInstant().toEpochMilli()

        val recOlder = RecordingEntity(
            id = "rec-old",
            title = "Budget | Q1",
            createdAtMs = olderMs,
            durationMs = 60_000L,
            speechDurationMs = 55_000L,
            inputSource = "PHONE MIC",
            tagLabel = "Finance"
        )
        val recNewer = RecordingEntity(
            id = "rec-new",
            title = "Site Walkthrough",
            createdAtMs = newerMs,
            durationMs = 120_000L,
            speechDurationMs = 110_000L,
            inputSource = "BT HEADSET",
            tagLabel = "Client"
        )
        val segsNew = listOf(
            SegmentEntity(1, recNewer.id, 0L, newerMs, "Alex", "I'll send the quote tomorrow.")
        )
        val sumNew = com.drift.recorder.ai.LocalMeetingSummarizer.summarize(recNewer, segsNew, java.time.ZoneOffset.UTC)

        val populatedGuide = gen.generate(
            com.drift.recorder.sync.AiHandoffContext(
                accountEmail = "user@example.com",
                folderId = "folder_abc",
                folderPath = "My Drive / Drift",
                recordings = listOf(recOlder, recNewer),
                summariesById = mapOf(recNewer.id to sumNew.summary),
                actionsByRecordingId = mapOf(recNewer.id to sumNew.actionItems),
                segmentsByRecordingId = mapOf(recOlder.id to emptyList(), recNewer.id to segsNew),
                syncedAtMs = newerMs
            )
        )
        assertTrue(populatedGuide.contains("2 recordings (1 transcribed)"))
        assertTrue(populatedGuide.contains("Client, Finance"))
        assertTrue(populatedGuide.contains("`2026-12-26_Site_Walkthrough.txt`"))
        assertTrue(populatedGuide.contains("Budget \\| Q1"))
        assertTrue(populatedGuide.contains("_(not yet transcribed)_"))
        // Newer recording appears before older recording in the index table
        assertTrue(populatedGuide.indexOf("Site Walkthrough") < populatedGuide.indexOf("Budget \\| Q1"))
    }

    @Test
    fun diarizerSplitsSevenMinuteMonologueAtNaturalPausesUnderMaxAsrLimit() {
        // 1. A 7-minute (420s) uninterrupted turn must be split into chunks <= 18s
        val monologue = listOf(SpeakerTurn(0f, 420f, speakerId = 0, hasOverlap = false))
        val split = ConversationDiarizer.splitLongTurns(monologue, maxTurnSec = 18.0f)
        assertTrue("Expected at least 23 chunks for 7-min monologue, got ${split.size}", split.size >= 23)
        assertEquals(0f, split.first().startSec, 0.001f)
        assertEquals(420f, split.last().endSec, 0.001f)
        for (i in split.indices) {
            val dur = split[i].endSec - split[i].startSec
            assertTrue("Chunk $i exceeded 18s cap: $dur", dur <= 18.01f)
            assertTrue("Chunk $i too tiny: $dur", dur > 0.15f)
            assertEquals(0, split[i].speakerId)
            if (i > 0) {
                assertEquals(split[i - 1].endSec, split[i].startSec, 0.001f)
            }
        }

        // 2. Energy-aware split lands inside a quiet pause valley (~13.5s..14.5s) of a 26s turn
        val sr = 16_000
        val audio = FloatArray(26 * sr) { idx ->
            val sec = idx.toFloat() / sr
            if (sec in 13.5f..14.5f) 0.0005f else 0.35f
        }
        val energySplit = ConversationDiarizer.splitLongTurns(
            turns = listOf(SpeakerTurn(0f, 26f, speakerId = 1)),
            samples = audio,
            sampleRate = sr,
            maxTurnSec = 18.0f,
            minChunkSec = 8.0f
        )
        assertEquals(2, energySplit.size)
        assertTrue(
            "Expected split inside quiet valley 13.4..14.6s, got ${energySplit[0].endSec}",
            energySplit[0].endSec in 13.4f..14.6f
        )
    }

    @Test
    fun crossWindowSpeakerAlignmentPreservesSpeakerIdsAcrossWindowsAndCheckpointRestore() {
        val tracker = LiveSpeakerTracker(matchThreshold = 0.40f, expectedSpeakers = 2)
        val alexEmb1 = floatArrayOf(1.0f, 0.1f, 0.0f, 0.0f)
        val jordanEmb1 = floatArrayOf(0.0f, 0.0f, 1.0f, 0.1f)

        // Window 1: Alex is local 0, Jordan is local 1
        val win1Map = tracker.alignWindowSpeakers(
            mapOf(
                0 to (alexEmb1 to 48_000),
                1 to (jordanEmb1 to 48_000)
            )
        )
        assertEquals(0, win1Map[0])
        assertEquals(1, win1Map[1])

        // Simulate checkpoint save & restore into a brand new tracker instance
        val (centroids, counts) = tracker.snapshotClusters()
        val restored = LiveSpeakerTracker(matchThreshold = 0.40f, expectedSpeakers = 2)
        restored.restoreClusters(centroids, counts)

        // Window 2: Jordan speaks first (local 0), Alex speaks second (local 1)
        val jordanEmb2 = floatArrayOf(0.05f, 0.0f, 0.95f, 0.25f)
        val alexEmb2 = floatArrayOf(0.92f, 0.28f, 0.05f, 0.0f)
        val win2Map = restored.alignWindowSpeakers(
            mapOf(
                0 to (jordanEmb2 to 48_000),
                1 to (alexEmb2 to 48_000)
            )
        )
        assertEquals(1, win2Map[0]) // Jordan stays global Speaker 2 (id=1)
        assertEquals(0, win2Map[1]) // Alex stays global Speaker 1 (id=0)
        assertEquals(2, restored.speakerCount())
    }

    @Test
    fun windowedTranscriptionCountModelLockStateAndProgressTrackerWorkCorrectly() {
        // 3-minute window partitioning for short & long recordings
        val winSamples = ChargingTranscriptionWorker.WINDOW_MAX_SAMPLES
        assertEquals(1, ChargingTranscriptionWorker.computeWindowCount(0L, winSamples))
        assertEquals(1, ChargingTranscriptionWorker.computeWindowCount(60L * 16_000L, winSamples))
        assertEquals(3, ChargingTranscriptionWorker.computeWindowCount(7L * 60L * 16_000L, winSamples))
        assertEquals(3, ChargingTranscriptionWorker.computeWindowCount(9L * 60L * 16_000L, winSamples))
        assertEquals(4, ChargingTranscriptionWorker.computeWindowCount((9L * 60L + 1L) * 16_000L, winSamples))

        // ModelManagerState lock flags and human-readable byte sizing
        assertFalse(com.drift.recorder.ai.ModelManagerState().isBusy)
        assertTrue(
            com.drift.recorder.ai.ModelManagerState(
                transferKind = com.drift.recorder.ai.ModelTransferKind.DOWNLOADING_HEAVY
            ).isBusy
        )
        assertTrue(
            com.drift.recorder.ai.ModelManagerState(
                transferKind = com.drift.recorder.ai.ModelTransferKind.PREPARING_STANDARD
            ).isBusy
        )
        assertTrue(
            com.drift.recorder.ai.ModelManager.formatTransferSize(524_288_000L, 1_310_720_000L)
                .contains("GB")
        )

        // TranscriptionProgressTracker isolates active recording and cleans up cleanly
        val tracker = com.drift.recorder.ai.TranscriptionProgressTracker
        tracker.onFinish()
        assertFalse(tracker.isRunning)
        tracker.onStart("rec-7min", "Long Meeting", totalWindows = 3)
        assertTrue(tracker.isRunning)
        assertTrue(tracker.isRecordingActive("rec-7min"))
        assertFalse(tracker.isRecordingActive("other-rec"))
        tracker.onProgress("other-rec", "Should Ignore", 0.9f)
        assertEquals("Preparing audio...", tracker.state.value.stage)
        tracker.onProgress("rec-7min", "Part 2/3 · Transcribing 5/10...", 0.55f, currentWindow = 2, totalWindows = 3)
        assertEquals(0.55f, tracker.state.value.progress, 0.001f)
        assertEquals(2, tracker.state.value.currentWindow)
        tracker.onFinish("rec-7min")
        assertFalse(tracker.isRunning)
    }

    @Test
    fun longSevenMinuteRecordingSummarizesCleanly() {
        val meetingMs = java.time.ZonedDateTime.of(
            2026, 12, 30, 10, 0, 0, 0, java.time.ZoneOffset.UTC
        ).toInstant().toEpochMilli()
        val rec = RecordingEntity(
            id = "rec-7min-sum",
            title = "Seven Minute Field Walk",
            createdAtMs = meetingMs,
            durationMs = 420_000L,
            speechDurationMs = 410_000L,
            inputSource = "PHONE MIC"
        )
        val segments = (0 until 35).map { idx ->
            val speaker = if (idx % 2 == 0) "Speaker 1" else "Speaker 2"
            val text = when (idx) {
                0 -> "We agreed to expand the loading dock canopy by twelve feet for the Q1 rollout."
                10 -> "I'll send the revised electrical layout by Friday."
                25 -> "Can you schedule the municipal permit review for next Monday?"
                else -> "Segment $idx reviewing structural beam spacing, concrete footing depth, and delivery schedules."
            }
            SegmentEntity(
                id = (idx + 1).toLong(),
                recordingId = rec.id,
                timestampMs = idx * 12_000L,
                wallClockMs = meetingMs + idx * 12_000L,
                speakerLabel = speaker,
                originalText = text
            )
        }

        val summary = com.drift.recorder.ai.LocalMeetingSummarizer.summarize(
            recording = rec,
            segments = segments,
            zoneId = java.time.ZoneOffset.UTC
        )
        assertTrue(summary.summary.overview.isNotBlank())
        assertTrue(summary.decisions.any { it.contains("loading dock canopy", ignoreCase = true) })
        assertTrue(summary.actionItems.any { it.task.contains("electrical layout", ignoreCase = true) })
        assertTrue(summary.actionItems.any { it.task.contains("permit review", ignoreCase = true) })
    }
}
