package com.drift.recorder.sync

import android.content.Context
import android.content.Intent
import androidx.core.content.FileProvider
import com.drift.recorder.data.InputValidator
import com.drift.recorder.data.RecordingEntity
import com.drift.recorder.data.SegmentEntity
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Formats transcripts as shareable plain text or Google Sheets-ready CSV and hands them
 * to Android's native Share Sheet via FileProvider.
 */
object TranscriptExporter {

    fun formatAsText(recording: RecordingEntity, segments: List<SegmentEntity>): String {
        val dateFmt = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US)
        val timeFmt = SimpleDateFormat("HH:mm:ss", Locale.US)
        val sb = StringBuilder()
        sb.appendLine(recording.title)
        if (!recording.tagLabel.isNullOrBlank()) {
            sb.appendLine("Tag: ${recording.tagLabel}")
        }
        sb.appendLine("Recorded: ${dateFmt.format(Date(recording.createdAtMs))} · Source: ${recording.inputSource}")
        if (!recording.validationSummary.isNullOrBlank()) {
            sb.appendLine(recording.validationSummary)
        }
        sb.appendLine()
        segments.forEach { seg ->
            val wallMs = if (seg.wallClockMs > 0L) seg.wallClockMs else (recording.createdAtMs + seg.timestampMs)
            sb.appendLine("[${timeFmt.format(Date(wallMs))}] ${seg.speakerLabel}: ${seg.originalText}")
        }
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

    fun shareText(context: Context, recording: RecordingEntity, segments: List<SegmentEntity>) {
        val body = formatAsText(recording, segments)
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, recording.title)
            putExtra(Intent.EXTRA_TEXT, body)
        }
        runCatching {
            context.startActivity(Intent.createChooser(intent, "Share transcript"))
        }
    }

    fun shareCsvFile(context: Context, recording: RecordingEntity, segments: List<SegmentEntity>) {
        runCatching {
            val exportDir = File(context.cacheDir, "exports").apply { mkdirs() }
            val safeName = InputValidator.safeExportFilename(recording.title)
            val file = File(exportDir, "$safeName.csv")
            file.writeText(formatAsCsv(recording, segments))

            val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = "text/csv"
                putExtra(Intent.EXTRA_SUBJECT, "${recording.title} (Ledger CSV)")
                putExtra(Intent.EXTRA_STREAM, uri)
                clipData = android.content.ClipData.newRawUri(file.name, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            context.startActivity(Intent.createChooser(intent, "Export CSV for Google Sheets"))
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
