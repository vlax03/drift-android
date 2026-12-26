package com.drift.recorder.sync

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.content.FileProvider
import com.drift.recorder.ai.LocalMeetingSummarizer
import com.drift.recorder.data.ActionItemEntity
import com.drift.recorder.data.InputValidator
import com.drift.recorder.data.MeetingSummaryEntity
import com.drift.recorder.data.RecordingEntity
import com.drift.recorder.data.SegmentEntity
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Formats transcripts, local summaries, and action-item tables as nicely structured `.txt` files
 * (for email attachments or archiving), shareable Markdown/text, Google Sheets-ready CSV,
 * or AI prompt packs for Claude/ChatGPT/Gemini.
 */
object TranscriptExporter {

    private const val MAJOR_DIVIDER = "========================================================================"
    private const val MINOR_DIVIDER = "------------------------------------------------------------------------"

    fun formatAsText(
        recording: RecordingEntity,
        segments: List<SegmentEntity>,
        summary: MeetingSummaryEntity? = null,
        actionItems: List<ActionItemEntity> = emptyList()
    ): String = formatStructuredTxt(recording, segments, summary, actionItems)

    /**
     * Produces a clean, structured plain-text meeting dossier suitable for email `.txt`
     * attachments, note apps, or pasting into other platforms.
     */
    fun formatStructuredTxt(
        recording: RecordingEntity,
        segments: List<SegmentEntity>,
        summary: MeetingSummaryEntity? = null,
        actionItems: List<ActionItemEntity> = emptyList()
    ): String {
        val dateFmt = SimpleDateFormat("EEE, MMM d, yyyy 'at' h:mm a", Locale.US)
        val timeFmt = SimpleDateFormat("HH:mm:ss", Locale.US)
        val participants = summary?.participantsCsv?.takeIf { it.isNotBlank() }
            ?: segments.map { it.speakerLabel.trim() }.filter { it.isNotEmpty() }.distinct().joinToString(", ")
        val effectiveDurationMs = recording.speechDurationMs.takeIf { it > 0L } ?: recording.durationMs

        val sb = StringBuilder()
        sb.appendLine(MAJOR_DIVIDER)
        sb.appendLine(recording.title.uppercase(Locale.US))
        sb.appendLine(MAJOR_DIVIDER)
        sb.appendLine("Date:         ${dateFmt.format(Date(recording.createdAtMs))}")
        sb.appendLine("Duration:     ${formatDuration(effectiveDurationMs)}")
        if (!recording.tagLabel.isNullOrBlank()) {
            sb.appendLine("Tag:          ${recording.tagLabel}")
        }
        if (participants.isNotBlank()) {
            sb.appendLine("Participants: $participants")
        }
        sb.appendLine("Audio Source: ${recording.inputSource}")

        if (summary != null) {
            sb.appendLine()
            sb.appendLine("WHAT WAS DISCUSSED")
            sb.appendLine(MINOR_DIVIDER)
            sb.appendLine(summary.overview.trim())

            val keyPoints = LocalMeetingSummarizer.parseStringList(summary.keyPointsJson)
            if (keyPoints.isNotEmpty()) {
                sb.appendLine()
                sb.appendLine("KEY DISCUSSION POINTS")
                sb.appendLine(MINOR_DIVIDER)
                keyPoints.forEach { pt -> sb.appendLine("  * $pt") }
            }

            val decisions = LocalMeetingSummarizer.parseStringList(summary.decisionsJson)
            if (decisions.isNotEmpty()) {
                sb.appendLine()
                sb.appendLine("DECISIONS & AGREEMENTS")
                sb.appendLine(MINOR_DIVIDER)
                decisions.forEach { dec -> sb.appendLine("  * $dec") }
            }
        }

        sb.appendLine()
        sb.appendLine("ACTION ITEMS & DEADLINES (BY PARTY)")
        sb.appendLine(MINOR_DIVIDER)
        if (actionItems.isEmpty()) {
            sb.appendLine("  (No explicit action items recorded)")
        } else {
            val grouped = actionItems.groupBy { it.owner.ifBlank { "Unassigned" } }
            grouped.forEach { (owner, items) ->
                sb.appendLine("  [$owner]")
                items.forEach { item ->
                    val status = if (item.completed) "[x]" else "[ ]"
                    val due = if (item.deadline.isNotBlank()) "  -- Due: ${item.deadline}" else ""
                    sb.appendLine("    $status ${item.task}$due")
                }
            }
        }

        if (segments.isNotEmpty()) {
            sb.appendLine()
            sb.appendLine("FULL TRANSCRIPT")
            sb.appendLine(MINOR_DIVIDER)
            segments.forEach { seg ->
                val wallMs = if (seg.wallClockMs > 0L) seg.wallClockMs else (recording.createdAtMs + seg.timestampMs)
                val overlapTag = if (seg.isOverlapping) " [OVERLAP]" else ""
                sb.appendLine("[${timeFmt.format(Date(wallMs))}] ${seg.speakerLabel}$overlapTag:")
                sb.appendLine("  ${seg.originalText}")
            }
        }

        sb.appendLine()
        sb.appendLine(MAJOR_DIVIDER)
        sb.appendLine("Generated locally by Drift (100% on-device)")
        return sb.toString().trimEnd() + "\n"
    }

    /**
     * Combines multiple filtered meetings into a single structured `.txt` dossier with a top-level
     * Master Action Items & Deadlines rollup followed by each meeting's complete structured report.
     */
    fun formatBatchStructuredTxt(
        recordings: List<RecordingEntity>,
        summariesById: Map<String, MeetingSummaryEntity>,
        actionsByRecordingId: Map<String, List<ActionItemEntity>>,
        segmentsByRecordingId: Map<String, List<SegmentEntity>>
    ): String {
        val dateFmt = SimpleDateFormat("yyyy-MM-dd", Locale.US)
        val generatedFmt = SimpleDateFormat("EEE, MMM d, yyyy 'at' h:mm a", Locale.US)
        val sb = StringBuilder()

        sb.appendLine(MAJOR_DIVIDER)
        sb.appendLine("DRIFT FIELD MEETINGS REPORT (${recordings.size} MEETING${if (recordings.size == 1) "" else "S"})")
        sb.appendLine("Generated: ${generatedFmt.format(Date())}")
        sb.appendLine(MAJOR_DIVIDER)

        // Master Action Items rollup across all included meetings
        val allActions = recordings.flatMap { rec ->
            actionsByRecordingId[rec.id].orEmpty().map { rec to it }
        }
        sb.appendLine()
        sb.appendLine("MASTER ACTION ITEMS & DEADLINES")
        sb.appendLine(MINOR_DIVIDER)
        if (allActions.isEmpty()) {
            sb.appendLine("  (No action items across selected meetings)")
        } else {
            val byOwner = allActions.groupBy { (_, item) -> item.owner.ifBlank { "Unassigned" } }
            byOwner.forEach { (owner, pairs) ->
                sb.appendLine("  [$owner]")
                pairs.forEach { (rec, item) ->
                    val status = if (item.completed) "[x]" else "[ ]"
                    val due = if (item.deadline.isNotBlank()) "  -- Due: ${item.deadline}" else ""
                    val meetingRef = "${dateFmt.format(Date(rec.createdAtMs))} ${rec.title}"
                    sb.appendLine("    $status ${item.task}$due  ($meetingRef)")
                }
            }
        }

        recordings.forEachIndexed { idx, rec ->
            sb.appendLine()
            sb.appendLine()
            sb.appendLine("MEETING ${idx + 1} OF ${recordings.size}")
            sb.append(
                formatStructuredTxt(
                    recording = rec,
                    segments = segmentsByRecordingId[rec.id].orEmpty(),
                    summary = summariesById[rec.id],
                    actionItems = actionsByRecordingId[rec.id].orEmpty()
                )
            )
        }

        return sb.toString().trimEnd() + "\n"
    }

    fun formatEmailBodyPreview(
        recording: RecordingEntity,
        summary: MeetingSummaryEntity?,
        actionItems: List<ActionItemEntity>
    ): String {
        val dateFmt = SimpleDateFormat("EEE, MMM d, yyyy 'at' h:mm a", Locale.US)
        val sb = StringBuilder()
        sb.appendLine("Attached is the structured .txt meeting report & full transcript for:")
        sb.appendLine("${recording.title} (${dateFmt.format(Date(recording.createdAtMs))})")
        if (!recording.tagLabel.isNullOrBlank()) {
            sb.appendLine("Tag: ${recording.tagLabel}")
        }
        if (summary != null && summary.participantsCsv.isNotBlank()) {
            sb.appendLine("Participants: ${summary.participantsCsv}")
        }
        if (summary != null && summary.overview.isNotBlank()) {
            sb.appendLine()
            sb.appendLine("Summary:")
            sb.appendLine(summary.overview.trim())
        }
        if (actionItems.isNotEmpty()) {
            sb.appendLine()
            sb.appendLine("Action Items:")
            actionItems.forEach { item ->
                val box = if (item.completed) "[x]" else "[ ]"
                val due = if (item.deadline.isNotBlank()) " (Due: ${item.deadline})" else ""
                sb.appendLine("$box ${item.owner}: ${item.task}$due")
            }
        }
        return sb.toString().trim()
    }

    fun formatSummaryMarkdown(
        recording: RecordingEntity,
        summary: MeetingSummaryEntity?,
        actionItems: List<ActionItemEntity>
    ): String {
        val dateFmt = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US)
        val sb = StringBuilder()
        sb.appendLine("# ${recording.title}")
        sb.appendLine("- **Date:** ${dateFmt.format(Date(recording.createdAtMs))}")
        if (!recording.tagLabel.isNullOrBlank()) {
            sb.appendLine("- **Tag:** ${recording.tagLabel}")
        }
        if (summary != null && summary.participantsCsv.isNotBlank()) {
            sb.appendLine("- **Participants:** ${summary.participantsCsv}")
        }
        sb.appendLine()
        if (summary != null) {
            sb.appendLine("## Overview")
            sb.appendLine(summary.overview)
            sb.appendLine()
            val keyPoints = LocalMeetingSummarizer.parseStringList(summary.keyPointsJson)
            if (keyPoints.isNotEmpty()) {
                sb.appendLine("## Key Discussion Points")
                keyPoints.forEach { sb.appendLine("- $it") }
                sb.appendLine()
            }
            val decisions = LocalMeetingSummarizer.parseStringList(summary.decisionsJson)
            if (decisions.isNotEmpty()) {
                sb.appendLine("## Decisions")
                decisions.forEach { sb.appendLine("- $it") }
                sb.appendLine()
            }
        }
        if (actionItems.isNotEmpty()) {
            sb.appendLine("## Action Items & Deadlines")
            sb.appendLine("| Party / Owner | Action Item | Deadline | Status |")
            sb.appendLine("| --- | --- | --- | --- |")
            actionItems.forEach { item ->
                val status = if (item.completed) "Done" else "Open"
                val due = item.deadline.ifBlank { "—" }
                sb.appendLine("| ${item.owner} | ${item.task.replace("|", "/")} | $due | $status |")
            }
        }
        return sb.toString().trim()
    }

    fun formatAiPromptPack(
        recording: RecordingEntity,
        segments: List<SegmentEntity>,
        summary: MeetingSummaryEntity? = null,
        actionItems: List<ActionItemEntity> = emptyList()
    ): String {
        val sb = StringBuilder()
        sb.appendLine("Please review this in-person meeting transcript and generate:")
        sb.appendLine("1. A clear executive summary of what was discussed")
        sb.appendLine("2. A clean table of Action Items grouped by Party/Owner with Deadlines")
        sb.appendLine("3. Key notes to save to each person's profile")
        sb.appendLine()
        sb.appendLine("---")
        sb.appendLine(formatStructuredTxt(recording, segments, summary, actionItems))
        return sb.toString().trim()
    }

    fun formatAsCsv(recording: RecordingEntity, segments: List<SegmentEntity>): String {
        val dateFmt = SimpleDateFormat("yyyy-MM-dd", Locale.US)
        val timeFmt = SimpleDateFormat("HH:mm:ss", Locale.US)
        val sb = StringBuilder()
        sb.appendLine("Date,Time,Recording,Tag,Input,Speaker,Transcript")
        segments.forEach { seg ->
            val wallMs = if (seg.wallClockMs > 0L) seg.wallClockMs else (recording.createdAtMs + seg.timestampMs)
            val d = Date(wallMs)
            sb.append(csvEscape(dateFmt.format(d))).append(',')
            sb.append(csvEscape(timeFmt.format(d))).append(',')
            sb.append(csvEscape(recording.title)).append(',')
            sb.append(csvEscape(recording.tagLabel ?: "")).append(',')
            sb.append(csvEscape(recording.inputSource)).append(',')
            sb.append(csvEscape(seg.speakerLabel)).append(',')
            sb.appendLine(csvEscape(seg.originalText))
        }
        return sb.toString()
    }

    fun formatActionItemsCsv(
        recordingsById: Map<String, RecordingEntity>,
        actionItems: List<ActionItemEntity>
    ): String {
        val dateFmt = SimpleDateFormat("yyyy-MM-dd", Locale.US)
        val sb = StringBuilder()
        sb.appendLine("Date,Meeting,Tag,Party,Action Item,Deadline,Due ISO,Status")
        actionItems.forEach { item ->
            val rec = recordingsById[item.recordingId]
            val dateStr = rec?.let { dateFmt.format(Date(it.createdAtMs)) } ?: ""
            sb.append(csvEscape(dateStr)).append(',')
            sb.append(csvEscape(rec?.title ?: item.recordingId)).append(',')
            sb.append(csvEscape(rec?.tagLabel ?: "")).append(',')
            sb.append(csvEscape(item.owner)).append(',')
            sb.append(csvEscape(item.task)).append(',')
            sb.append(csvEscape(item.deadline)).append(',')
            sb.append(csvEscape(item.deadlineIso ?: "")).append(',')
            sb.appendLine(csvEscape(if (item.completed) "Done" else "Open"))
        }
        return sb.toString()
    }

    fun formatMeetingsSummaryCsv(
        recordings: List<RecordingEntity>,
        summariesById: Map<String, MeetingSummaryEntity>,
        actionsByRecordingId: Map<String, List<ActionItemEntity>>
    ): String {
        val dateFmt = SimpleDateFormat("yyyy-MM-dd", Locale.US)
        val timeFmt = SimpleDateFormat("HH:mm", Locale.US)
        val sb = StringBuilder()
        sb.appendLine("Date,Time,Title,Tag,Participants,Summary,Decisions,Action Items")
        recordings.forEach { rec ->
            val sum = summariesById[rec.id]
            val actions = actionsByRecordingId[rec.id].orEmpty()
            val decisions = LocalMeetingSummarizer.parseStringList(sum?.decisionsJson).joinToString(" | ")
            val actionsStr = actions.joinToString(" | ") { a ->
                val due = if (a.deadline.isNotBlank()) " [${a.deadline}]" else ""
                "${a.owner}: ${a.task}$due"
            }
            val d = Date(rec.createdAtMs)
            sb.append(csvEscape(dateFmt.format(d))).append(',')
            sb.append(csvEscape(timeFmt.format(d))).append(',')
            sb.append(csvEscape(rec.title)).append(',')
            sb.append(csvEscape(rec.tagLabel ?: "")).append(',')
            sb.append(csvEscape(sum?.participantsCsv ?: "")).append(',')
            sb.append(csvEscape(sum?.overview ?: "")).append(',')
            sb.append(csvEscape(decisions)).append(',')
            sb.appendLine(csvEscape(actionsStr))
        }
        return sb.toString()
    }

    fun emailSingleMeeting(
        context: Context,
        recording: RecordingEntity,
        segments: List<SegmentEntity>,
        summary: MeetingSummaryEntity? = null,
        actionItems: List<ActionItemEntity> = emptyList()
    ) {
        val dateSlug = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date(recording.createdAtMs))
        val txtContent = formatStructuredTxt(recording, segments, summary, actionItems)
        val bodyPreview = formatEmailBodyPreview(recording, summary, actionItems)
        sendEmailWithTxtAttachment(
            context = context,
            fileBaseName = "${recording.title}_$dateSlug",
            subject = "Drift Meeting: ${recording.title} ($dateSlug)",
            emailBody = bodyPreview,
            txtContent = txtContent,
            chooserTitle = "Email meeting (.txt)"
        )
    }

    fun emailFilteredBatch(
        context: Context,
        recordings: List<RecordingEntity>,
        summariesById: Map<String, MeetingSummaryEntity>,
        actionsByRecordingId: Map<String, List<ActionItemEntity>>,
        segmentsByRecordingId: Map<String, List<SegmentEntity>>
    ) {
        if (recordings.isEmpty()) return
        val dateSlug = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
        val txtContent = formatBatchStructuredTxt(
            recordings = recordings,
            summariesById = summariesById,
            actionsByRecordingId = actionsByRecordingId,
            segmentsByRecordingId = segmentsByRecordingId
        )
        val openActionCount = recordings.sumOf { rec ->
            actionsByRecordingId[rec.id].orEmpty().count { !it.completed }
        }
        val body = buildString {
            appendLine("Attached is your structured Drift report (.txt) covering ${recordings.size} meeting${if (recordings.size == 1) "" else "s"}.")
            if (openActionCount > 0) {
                appendLine("Open action items included: $openActionCount")
            }
            appendLine()
            recordings.take(10).forEach { rec ->
                val d = SimpleDateFormat("MMM d", Locale.US).format(Date(rec.createdAtMs))
                appendLine("• $d — ${rec.title}")
            }
            if (recordings.size > 10) {
                appendLine("...and ${recordings.size - 10} more in the attached .txt file.")
            }
        }.trim()

        sendEmailWithTxtAttachment(
            context = context,
            fileBaseName = "drift_meetings_$dateSlug",
            subject = "Drift Field Report (${recordings.size} meeting${if (recordings.size == 1) "" else "s"} · $dateSlug)",
            emailBody = body,
            txtContent = txtContent,
            chooserTitle = "Email meetings report (.txt)"
        )
    }

    /**
     * Writes a `.txt` attachment inside FileProvider's `exports/` directory and launches an
     * email composer (`mailto:` selector so email apps open directly, falling back cleanly to
     * the standard share sheet if no email client is installed).
     */
    fun sendEmailWithTxtAttachment(
        context: Context,
        fileBaseName: String,
        subject: String,
        emailBody: String,
        txtContent: String,
        chooserTitle: String = "Send via Email"
    ) {
        runCatching {
            val exportDir = File(context.cacheDir, "exports").apply { mkdirs() }
            val safeName = InputValidator.safeExportFilename(fileBaseName)
            val file = File(exportDir, "$safeName.txt")
            file.writeText(txtContent, Charsets.UTF_8)

            val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)

            val emailIntent = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_SUBJECT, subject)
                putExtra(Intent.EXTRA_TEXT, emailBody)
                putExtra(Intent.EXTRA_STREAM, uri)
                clipData = android.content.ClipData.newRawUri(file.name, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                selector = Intent(Intent.ACTION_SENDTO, Uri.parse("mailto:"))
            }

            if (emailIntent.resolveActivity(context.packageManager) != null) {
                context.startActivity(Intent.createChooser(emailIntent, chooserTitle))
            } else {
                val fallback = Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_SUBJECT, subject)
                    putExtra(Intent.EXTRA_TEXT, emailBody)
                    putExtra(Intent.EXTRA_STREAM, uri)
                    clipData = android.content.ClipData.newRawUri(file.name, uri)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                context.startActivity(Intent.createChooser(fallback, chooserTitle))
            }
        }
    }

    fun shareText(
        context: Context,
        recording: RecordingEntity,
        segments: List<SegmentEntity>,
        summary: MeetingSummaryEntity? = null,
        actionItems: List<ActionItemEntity> = emptyList()
    ) {
        val body = formatStructuredTxt(recording, segments, summary, actionItems)
        sharePlainText(context, recording.title, body, "Share meeting summary & transcript")
    }

    fun shareSummaryMarkdown(
        context: Context,
        recording: RecordingEntity,
        summary: MeetingSummaryEntity?,
        actionItems: List<ActionItemEntity>
    ) {
        val body = formatSummaryMarkdown(recording, summary, actionItems)
        sharePlainText(context, "${recording.title} (Summary)", body, "Share meeting summary")
    }

    fun shareAiPromptPack(
        context: Context,
        recording: RecordingEntity,
        segments: List<SegmentEntity>,
        summary: MeetingSummaryEntity? = null,
        actionItems: List<ActionItemEntity> = emptyList()
    ) {
        val body = formatAiPromptPack(recording, segments, summary, actionItems)
        sharePlainText(context, "${recording.title} (AI Prompt Pack)", body, "Send to Claude / ChatGPT / Gemini")
    }

    fun sharePlainText(context: Context, subject: String, body: String, chooserTitle: String) {
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, subject)
            putExtra(Intent.EXTRA_TEXT, body)
        }
        runCatching {
            context.startActivity(Intent.createChooser(intent, chooserTitle))
        }
    }

    fun formatRichMeetingCsv(
        recording: RecordingEntity,
        segments: List<SegmentEntity>,
        summary: MeetingSummaryEntity? = null,
        actionItems: List<ActionItemEntity> = emptyList()
    ): String {
        val dateFmt = SimpleDateFormat("yyyy-MM-dd", Locale.US)
        val timeFmt = SimpleDateFormat("HH:mm:ss", Locale.US)
        val sb = StringBuilder()
        sb.appendLine("Date,Time,Recording,Tag,Input,Speaker,Transcript,Summary,Action Items")
        val overview = summary?.overview.orEmpty()
        val actionsStr = actionItems.joinToString(" | ") { a ->
            val due = if (a.deadline.isNotBlank()) " [${a.deadline}]" else ""
            val box = if (a.completed) "[x] " else "[ ] "
            "$box${a.owner}: ${a.task}$due"
        }
        segments.forEachIndexed { idx, seg ->
            val wallMs = if (seg.wallClockMs > 0L) seg.wallClockMs else (recording.createdAtMs + seg.timestampMs)
            val d = Date(wallMs)
            sb.append(csvEscape(dateFmt.format(d))).append(',')
            sb.append(csvEscape(timeFmt.format(d))).append(',')
            sb.append(csvEscape(recording.title)).append(',')
            sb.append(csvEscape(recording.tagLabel ?: "")).append(',')
            sb.append(csvEscape(recording.inputSource)).append(',')
            sb.append(csvEscape(seg.speakerLabel)).append(',')
            sb.append(csvEscape(seg.originalText)).append(',')
            sb.append(csvEscape(if (idx == 0) overview else "")).append(',')
            sb.appendLine(csvEscape(if (idx == 0) actionsStr else ""))
        }
        return sb.toString()
    }

    fun shareCsvFile(
        context: Context,
        recording: RecordingEntity,
        segments: List<SegmentEntity>,
        summary: MeetingSummaryEntity? = null,
        actionItems: List<ActionItemEntity> = emptyList()
    ) {
        val csv = if (summary != null || actionItems.isNotEmpty()) {
            formatRichMeetingCsv(recording, segments, summary, actionItems)
        } else {
            formatAsCsv(recording, segments)
        }
        shareCsvContent(
            context = context,
            fileBaseName = recording.title,
            subject = "${recording.title} (CSV)",
            csvContent = csv,
            chooserTitle = "Share CSV"
        )
    }

    fun shareCsvContent(
        context: Context,
        fileBaseName: String,
        subject: String,
        csvContent: String,
        chooserTitle: String
    ) {
        runCatching {
            val exportDir = File(context.cacheDir, "exports").apply { mkdirs() }
            val safeName = InputValidator.safeExportFilename(fileBaseName)
            val file = File(exportDir, "$safeName.csv")
            file.writeText(csvContent)

            val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = "text/csv"
                putExtra(Intent.EXTRA_SUBJECT, subject)
                putExtra(Intent.EXTRA_STREAM, uri)
                clipData = android.content.ClipData.newRawUri(file.name, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            context.startActivity(Intent.createChooser(intent, chooserTitle))
        }
    }

    private fun formatDuration(ms: Long): String {
        val totalSec = (ms / 1000L).coerceAtLeast(0L)
        val hours = totalSec / 3600L
        val mins = (totalSec % 3600L) / 60L
        val secs = totalSec % 60L
        return if (hours > 0L) "%dh %02dm %02ds".format(hours, mins, secs)
        else "%dm %02ds".format(mins, secs)
    }

    internal fun csvEscape(value: String): String {
        val neutralized = if (value.isNotEmpty() && value[0] in charArrayOf('=', '+', '-', '@', '\t', '\r')) {
            "'$value"
        } else {
            value
        }
        val escaped = neutralized.replace("\"", "\"\"")
        return "\"$escaped\""
    }
}
