package com.drift.recorder.sync

import android.content.Context
import android.content.Intent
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
 * Formats transcripts, local summaries, and action-item tables as shareable Markdown/text,
 * Google Sheets-ready CSV, or AI prompt packs for Claude/ChatGPT/Gemini.
 */
object TranscriptExporter {

    fun formatAsText(
        recording: RecordingEntity,
        segments: List<SegmentEntity>,
        summary: MeetingSummaryEntity? = null,
        actionItems: List<ActionItemEntity> = emptyList()
    ): String {
        val dateFmt = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US)
        val timeFmt = SimpleDateFormat("HH:mm:ss", Locale.US)
        val sb = StringBuilder()
        sb.appendLine(recording.title)
        if (!recording.tagLabel.isNullOrBlank()) {
            sb.appendLine("Tag: ${recording.tagLabel}")
        }
        sb.appendLine("Recorded: ${dateFmt.format(Date(recording.createdAtMs))} · Source: ${recording.inputSource}")
        if (summary != null) {
            if (summary.participantsCsv.isNotBlank()) {
                sb.appendLine("Participants: ${summary.participantsCsv}")
            }
            sb.appendLine()
            sb.appendLine("SUMMARY")
            sb.appendLine(summary.overview)
            val decisions = LocalMeetingSummarizer.parseStringList(summary.decisionsJson)
            if (decisions.isNotEmpty()) {
                sb.appendLine()
                sb.appendLine("DECISIONS")
                decisions.forEach { sb.appendLine("- $it") }
            }
        }
        if (actionItems.isNotEmpty()) {
            sb.appendLine()
            sb.appendLine("ACTION ITEMS")
            actionItems.forEach { item ->
                val box = if (item.completed) "[x]" else "[ ]"
                val due = if (item.deadline.isNotBlank()) " (Due: ${item.deadline})" else ""
                sb.appendLine("$box ${item.owner}: ${item.task}$due")
            }
        }
        if (segments.isNotEmpty()) {
            sb.appendLine()
            sb.appendLine("TRANSCRIPT")
            segments.forEach { seg ->
                val wallMs = if (seg.wallClockMs > 0L) seg.wallClockMs else (recording.createdAtMs + seg.timestampMs)
                sb.appendLine("[${timeFmt.format(Date(wallMs))}] ${seg.speakerLabel}: ${seg.originalText}")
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
        sb.appendLine(formatAsText(recording, segments, summary, actionItems))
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

    fun shareText(
        context: Context,
        recording: RecordingEntity,
        segments: List<SegmentEntity>,
        summary: MeetingSummaryEntity? = null,
        actionItems: List<ActionItemEntity> = emptyList()
    ) {
        val body = formatAsText(recording, segments, summary, actionItems)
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

    fun shareCsvFile(context: Context, recording: RecordingEntity, segments: List<SegmentEntity>) {
        shareCsvContent(
            context = context,
            fileBaseName = recording.title,
            subject = "${recording.title} (Ledger CSV)",
            csvContent = formatAsCsv(recording, segments),
            chooserTitle = "Export CSV for Google Sheets"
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
