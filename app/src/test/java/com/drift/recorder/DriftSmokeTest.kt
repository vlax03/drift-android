package com.drift.recorder

import androidx.work.NetworkType
import com.drift.recorder.ai.TranscriptValidator
import com.drift.recorder.data.DriftSettings
import com.drift.recorder.data.RecordingEntity
import com.drift.recorder.data.SegmentEntity
import com.drift.recorder.sync.CloudSyncWorker
import com.drift.recorder.sync.TranscriptExporter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DriftSmokeTest {
    @Test
    fun pcmByteOffsetAlignsToTwoBytesPerSampleAt16kHz() {
        val bytesPerMs = 32L // 16,000 samples/sec * 2 bytes / 1000 ms
        val offset = (1250L * bytesPerMs) and -2L
        assertEquals(40_000L, offset)
        assertEquals(0L, offset % 2L)
    }

    @Test
    fun semverToVersionCodeFormula() {
        val major = 1
        val minor = 2
        val patch = 3
        val versionCode = major * 10000 + minor * 100 + patch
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
    fun validatorAllowsVeryShortSilentClipForCleanup() {
        val result = TranscriptValidator.validate(emptyList(), speechDurationMs = 900L)
        assertTrue(result.isValid)
    }

    @Test
    fun cloudSyncConstraintsHonorPowerAndNetworkToggles() {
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
    }

    @Test
    fun csvExporterEscapesQuotesAndIncludesSpeakers() {
        val rec = RecordingEntity("rec-3", "Standup", 1_700_000_000_000L, 10_000L, 8_000L, "BT HEADSET")
        val segs = listOf(
            SegmentEntity(1, "rec-3", 500L, 1_700_000_000_500L, "Alex", "He said \"ship it\" today.")
        )
        val csv = TranscriptExporter.formatAsCsv(rec, segs)
        assertTrue(csv.startsWith("Date,Time,Recording,Input,Speaker,Transcript"))
        assertTrue(csv.contains("\"Alex\""))
        assertTrue(csv.contains("\"He said \"\"ship it\"\" today.\""))
    }

    @Test
    fun cloudSyncRejectsInvalidUrlsAndAppsScriptAuthFailure() {
        assertFalse(CloudSyncWorker.isValidWebhookUrl(""))
        assertFalse(CloudSyncWorker.isValidWebhookUrl("http://insecure.example.com"))
        assertTrue(CloudSyncWorker.isValidWebhookUrl("https://script.google.com/macros/s/abc/exec"))

        assertTrue(CloudSyncWorker.isResponseAccepted("{\"ok\":true}"))
        assertFalse(CloudSyncWorker.isResponseAccepted("{\"ok\":false,\"error\":\"unauthorized\"}"))
        assertTrue(CloudSyncWorker.isResponseAccepted("OK"))
    }
}
