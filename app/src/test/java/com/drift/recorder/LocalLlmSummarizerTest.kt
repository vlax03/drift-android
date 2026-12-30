package com.drift.recorder

import com.drift.recorder.ai.AiPipelineGate
import com.drift.recorder.ai.LocalLlmSummarizer
import com.drift.recorder.ai.ModelManagerState
import com.drift.recorder.ai.ModelTransferKind
import com.drift.recorder.ai.SummarizationProgressTracker
import com.drift.recorder.ai.TranscriptionProgressTracker
import com.drift.recorder.data.RecordingEntity
import com.drift.recorder.data.SegmentEntity
import com.drift.recorder.data.TranscriptionStatus
import com.drift.recorder.sync.GoogleDriveApiClient
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneOffset
import java.time.ZonedDateTime

class LocalLlmSummarizerTest {

    @Test
    fun parsesCoherentSummaryWithThinkTagsAndMarkdownFences() {
        val raw = """
            <think>
            Let me carefully synthesize what the speakers discussed about RF cloning.
            </think>
            ```json
            {
              "overview": "The speakers discussed how legacy fixed-code radio signals work and evaluated using a handheld RF transceiver device to capture and clone those signals during security testing.",
              "key_points": [
                "Reviewed fixed-code 433 MHz radio signal transmission mechanics",
                "Compared handheld RF devices capable of capturing and replaying raw signals",
                "Noted that rolling-code receivers require additional analysis beyond simple replay"
              ],
              "decisions": [
                "Test signal capture on the lab bench receiver before field trials"
              ],
              "action_items": [
                {
                  "owner": "Speaker 1",
                  "task": "Order a spare 433 MHz test receiver module for bench testing",
                  "deadline": "by Friday"
                },
                {
                  "owner": "Speaker 2",
                  "task": "Document frequency range and firmware setup steps",
                  "deadline": "tomorrow"
                }
              ]
            }
            ```
        """.trimIndent()

        val parsed = LocalLlmSummarizer.parseLlmSummaryResponse(raw)
        assertNotNull(parsed)
        assertTrue(parsed!!.overview.contains("radio signals", ignoreCase = true))
        assertFalse(parsed.overview.contains("<think>"))
        assertEquals(3, parsed.keyPoints.size)
        assertEquals(1, parsed.decisions.size)
        assertEquals(2, parsed.actionItems.size)

        val meetingMs = ZonedDateTime.of(2026, 12, 24, 14, 0, 0, 0, ZoneOffset.UTC)
            .toInstant().toEpochMilli()
        val rec = RecordingEntity(
            id = "rec-rf-1",
            title = "RF Testing Chat",
            createdAtMs = meetingMs,
            durationMs = 120_000L,
            speechDurationMs = 100_000L,
            inputSource = "PHONE MIC"
        )
        val segs = listOf(
            SegmentEntity(1, rec.id, 5_000L, meetingMs + 5_000L, "Speaker 1", "We looked at how the 433 megahertz radio signal can be captured with a handheld device."),
            SegmentEntity(2, rec.id, 42_000L, meetingMs + 42_000L, "Speaker 1", "Let's order a spare 433 megahertz test receiver module for bench testing by Friday."),
            SegmentEntity(3, rec.id, 88_000L, meetingMs + 88_000L, "Speaker 2", "I'll write up the frequency range and firmware setup steps tomorrow.")
        )

        val result = LocalLlmSummarizer.buildLocalSummaryResult(
            recording = rec,
            segments = segs,
            participants = listOf("Speaker 1", "Speaker 2"),
            meetingDate = LocalDate.of(2026, 12, 24),
            parsed = parsed
        )

        assertEquals(LocalLlmSummarizer.ENGINE_LABEL_LLM, result.summary.engineLabel)
        assertTrue(LocalLlmSummarizer.isAiSummaryEngine(result.summary.engineLabel))
        assertFalse(LocalLlmSummarizer.isAiSummaryEngine("Local On-Device"))
        assertEquals(2, result.actionItems.size)

        val orderItem = result.actionItems[0]
        assertEquals("Speaker 1", orderItem.owner)
        assertEquals("2026-12-25", orderItem.deadlineIso)
        assertEquals(42_000L, orderItem.sourceTimestampMs)

        val docItem = result.actionItems[1]
        assertEquals("Speaker 2", docItem.owner)
        assertEquals("2026-12-25", docItem.deadlineIso)
        assertEquals(88_000L, docItem.sourceTimestampMs)
    }

    @Test
    fun filtersPlaceholderActionItemsAndSupportsEmptyActionLists() {
        val raw = """
            {
              "overview": "A casual technical conversation explaining how key-fob radio frequencies operate and why rolling codes prevent simple signal cloning.",
              "key_points": [
                "Explained basic radio frequency capture concepts",
                "Highlighted rolling-code security protections"
              ],
              "decisions": ["None"],
              "action_items": [
                {"owner": "Speaker 1", "task": "None", "deadline": "N/A"},
                {"owner": "Speaker 1", "task": "No action items mentioned", "deadline": ""}
              ]
            }
        """.trimIndent()

        val parsed = LocalLlmSummarizer.parseLlmSummaryResponse(raw)
        assertNotNull(parsed)
        assertTrue("Placeholder decision 'None' must be filtered", parsed!!.decisions.isEmpty())

        val rec = RecordingEntity(
            id = "rec-rf-2",
            title = "RF Overview",
            createdAtMs = 1_798_113_600_000L,
            durationMs = 60_000L,
            inputSource = "PHONE MIC"
        )
        val result = LocalLlmSummarizer.buildLocalSummaryResult(
            recording = rec,
            segments = listOf(SegmentEntity(1, rec.id, 1_000L, 1_798_113_601_000L, "Speaker 1", "Just chatting about RF.")),
            participants = listOf("Speaker 1"),
            meetingDate = LocalDate.of(2026, 12, 24),
            parsed = parsed
        )
        assertTrue("Placeholder action items must be filtered out", result.actionItems.isEmpty())
    }

    @Test
    fun chunksLongTranscriptsSafelyWithinContextLimitsAndPreservesBounds() {
        val segments = (0 until 250).map { i ->
            SegmentEntity(
                id = (i + 1).toLong(),
                recordingId = "rec-long",
                timestampMs = i * 10_000L,
                wallClockMs = 1_798_113_600_000L + i * 10_000L,
                speakerLabel = if (i % 2 == 0) "Alex" else "Jordan",
                originalText = "Segment $i discussing hardware antenna tuning, radio frequency range, power calibration, and test milestones."
            )
        }

        val chunks = LocalLlmSummarizer.chunkTranscriptSegments(
            segments = segments,
            maxChunkChars = 2_000,
            maxChunks = 8
        )
        assertTrue("Expected multiple chunks for long transcript", chunks.size in 2..8)
        chunks.forEach { chunk ->
            assertTrue("Chunk length ${chunk.length} exceeded cap", chunk.length <= 2_000)
        }
        assertTrue("First chunk must contain opening segment", chunks.first().contains("Segment 0"))
        assertTrue("Last chunk must contain closing segment", chunks.last().contains("Segment 249"))
    }

    @Test
    fun pipelineGatePreventsOverlapAndDefersSyncUntilAllStagesComplete() = runBlocking {
        TranscriptionProgressTracker.onFinish()
        SummarizationProgressTracker.onFinish()
        assertFalse(AiPipelineGate.isAnyAiStageActive)
        assertFalse(AiPipelineGate.shouldDeferBackgroundSync(isModelTransferBusy = false))
        assertTrue(AiPipelineGate.shouldDeferBackgroundSync(isModelTransferBusy = true))

        // While exclusive stage is held, a concurrent tryWithExclusiveAiStage must NOT pile up
        val concurrentResult = AiPipelineGate.withExclusiveAiStage {
            assertTrue(AiPipelineGate.isAnyAiStageActive)
            assertTrue(AiPipelineGate.shouldDeferBackgroundSync(isModelTransferBusy = false))
            AiPipelineGate.tryWithExclusiveAiStage { "should-not-run" }
        }
        assertNull("Concurrent AI stage should be skipped rather than piling up", concurrentResult)
        assertFalse(AiPipelineGate.isAnyAiStageActive)

        // SummarizationProgressTracker alone also defers Drive/Cloud sync
        SummarizationProgressTracker.onStart("rec-1", "Writing summary...")
        assertTrue(SummarizationProgressTracker.isRecordingActive("rec-1"))
        assertTrue(AiPipelineGate.shouldDeferBackgroundSync(isModelTransferBusy = false))
        SummarizationProgressTracker.onFinish("rec-1")
        assertFalse(AiPipelineGate.shouldDeferBackgroundSync(isModelTransferBusy = false))

        // Drive upload only includes VERIFIED recordings (never in-progress RECORDING/TRANSCRIBING/PENDING_CHARGE)
        assertTrue(GoogleDriveApiClient.isRecordingReadyForDriveUpload(TranscriptionStatus.VERIFIED))
        assertFalse(GoogleDriveApiClient.isRecordingReadyForDriveUpload(TranscriptionStatus.RECORDING))
        assertFalse(GoogleDriveApiClient.isRecordingReadyForDriveUpload(TranscriptionStatus.PENDING_CHARGE))
        assertFalse(GoogleDriveApiClient.isRecordingReadyForDriveUpload(TranscriptionStatus.TRANSCRIBING))
        assertFalse(GoogleDriveApiClient.isRecordingReadyForDriveUpload(TranscriptionStatus.NEEDS_REVIEW))

        // ModelManagerState summary transfer flags
        val dl = ModelManagerState(transferKind = ModelTransferKind.DOWNLOADING_SUMMARY)
        assertTrue(dl.isBusy && dl.isDownloadingSummary)
        val rm = ModelManagerState(transferKind = ModelTransferKind.REMOVING_SUMMARY)
        assertTrue(rm.isBusy && rm.isRemovingSummary)
    }
}
