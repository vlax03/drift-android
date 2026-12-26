package com.drift.recorder.sync

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import androidx.core.content.FileProvider
import com.drift.recorder.data.DriftDatabase
import com.drift.recorder.data.InputValidator
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class AutoExportResult(
    val ok: Boolean,
    val message: String
)

/**
 * Frictionless, $0 Google Workspace & Laptop sync using native Android capabilities:
 *
 * 1. **1-Tap Save to Google Drive:** Launches the Google Drive app's native "Save to Drive"
 *    sheet directly using the Google account already signed into the phone (zero Apps Script,
 *    zero OAuth Console setup, zero secrets). CSV files open directly in Google Sheets on desktop.
 *
 * 2. **Auto-Export Sync Folder (Android SAF):** User picks a folder once via Android's native
 *    folder picker (`OpenDocumentTree`), and Drift automatically keeps `Drift_Meetings.csv`,
 *    `Drift_Action_Items.csv`, and `Drift_Field_Report.txt` up to date after every recording.
 */
object GoogleDriveExporter {

    private const val GOOGLE_DRIVE_PACKAGE = "com.google.android.apps.docs"

    fun isGoogleDriveInstalled(context: Context): Boolean = runCatching {
        context.packageManager.getPackageInfo(GOOGLE_DRIVE_PACKAGE, 0)
        true
    }.getOrDefault(false)

    /**
     * Saves all meetings as a Google Sheets-ready CSV directly into Google Drive in 1 tap.
     */
    suspend fun saveMeetingsCsvToDrive(context: Context) {
        val (csv, count) = withContext(Dispatchers.IO) {
            val dao = DriftDatabase.get(context).dao()
            val recs = dao.getAllRecordingsOnce()
            val sums = dao.getAllSummariesOnce().associateBy { it.recordingId }
            val acts = dao.getAllActionItemsOnce().groupBy { it.recordingId }
            TranscriptExporter.formatMeetingsSummaryCsv(recs, sums, acts) to recs.size
        }
        val dateSlug = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
        withContext(Dispatchers.Main) {
            saveFileToGoogleDrive(
                context = context,
                fileName = "Drift_Meetings_$dateSlug.csv",
                mimeType = "text/csv",
                subject = "Drift Meetings ($count) · Google Sheets CSV",
                content = csv
            )
        }
    }

    /**
     * Saves all action items (Party, Task, Deadline, ISO Due Date, Status) as a Google Sheets-ready
     * CSV directly into Google Drive in 1 tap.
     */
    suspend fun saveActionItemsCsvToDrive(context: Context) {
        val (csv, count) = withContext(Dispatchers.IO) {
            val dao = DriftDatabase.get(context).dao()
            val recsById = dao.getAllRecordingsOnce().associateBy { it.id }
            val acts = dao.getAllActionItemsOnce()
            TranscriptExporter.formatActionItemsCsv(recsById, acts) to acts.size
        }
        val dateSlug = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
        withContext(Dispatchers.Main) {
            saveFileToGoogleDrive(
                context = context,
                fileName = "Drift_Action_Items_$dateSlug.csv",
                mimeType = "text/csv",
                subject = "Drift Action Items ($count) · Google Sheets CSV",
                content = csv
            )
        }
    }

    /**
     * Saves the complete structured `.txt` field dossier directly into Google Drive in 1 tap.
     */
    suspend fun saveStructuredReportToDrive(context: Context) {
        val (txt, count) = withContext(Dispatchers.IO) {
            val dao = DriftDatabase.get(context).dao()
            val recs = dao.getAllRecordingsOnce()
            val sums = dao.getAllSummariesOnce().associateBy { it.recordingId }
            val acts = dao.getAllActionItemsOnce().groupBy { it.recordingId }
            val segs = recs.associate { it.id to dao.getSegmentsOnce(it.id) }
            TranscriptExporter.formatBatchStructuredTxt(recs, sums, acts, segs) to recs.size
        }
        val dateSlug = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
        withContext(Dispatchers.Main) {
            saveFileToGoogleDrive(
                context = context,
                fileName = "Drift_Field_Report_$dateSlug.txt",
                mimeType = "text/plain",
                subject = "Drift Field Report ($count meetings)",
                content = txt
            )
        }
    }

    fun saveFileToGoogleDrive(
        context: Context,
        fileName: String,
        mimeType: String,
        subject: String,
        content: String
    ) {
        runCatching {
            val exportDir = File(context.cacheDir, "exports").apply { mkdirs() }
            val base = fileName.substringBeforeLast('.')
            val ext = fileName.substringAfterLast('.', "csv")
            val safeName = InputValidator.safeExportFilename(base)
            val file = File(exportDir, "$safeName.$ext")
            file.writeText(content, Charsets.UTF_8)

            val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)

            if (isGoogleDriveInstalled(context)) {
                val driveIntent = Intent(Intent.ACTION_SEND).apply {
                    type = mimeType
                    setPackage(GOOGLE_DRIVE_PACKAGE)
                    putExtra(Intent.EXTRA_SUBJECT, subject)
                    putExtra(Intent.EXTRA_STREAM, uri)
                    clipData = android.content.ClipData.newRawUri(file.name, uri)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                if (driveIntent.resolveActivity(context.packageManager) != null) {
                    context.startActivity(driveIntent)
                    return
                }
            }

            // Fallback to Android share sheet (user can pick Drive, OneDrive, Files, etc.)
            val fallback = Intent(Intent.ACTION_SEND).apply {
                type = mimeType
                putExtra(Intent.EXTRA_SUBJECT, subject)
                putExtra(Intent.EXTRA_STREAM, uri)
                clipData = android.content.ClipData.newRawUri(file.name, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            context.startActivity(Intent.createChooser(fallback, "Save to Google Drive"))
        }
    }

    /**
     * Writes updated `Drift_Meetings.csv`, `Drift_Action_Items.csv`, and `Drift_Field_Report.txt`
     * into the user's chosen SAF folder (e.g. a phone folder synced to Google Drive / laptop).
     */
    suspend fun syncToAutoExportFolder(context: Context, treeUriString: String): AutoExportResult =
        withContext(Dispatchers.IO) {
            if (treeUriString.isBlank()) {
                return@withContext AutoExportResult(false, "No export folder selected")
            }
            runCatching {
                val treeUri = Uri.parse(treeUriString)
                val dao = DriftDatabase.get(context).dao()
                val recs = dao.getAllRecordingsOnce()
                val sums = dao.getAllSummariesOnce().associateBy { it.recordingId }
                val allActs = dao.getAllActionItemsOnce()
                val actsByRec = allActs.groupBy { it.recordingId }
                val segsByRec = recs.associate { it.id to dao.getSegmentsOnce(it.id) }

                val meetingsCsv = TranscriptExporter.formatMeetingsSummaryCsv(recs, sums, actsByRec)
                val actionsCsv = TranscriptExporter.formatActionItemsCsv(recs.associateBy { it.id }, allActs)
                val reportTxt = TranscriptExporter.formatBatchStructuredTxt(recs, sums, actsByRec, segsByRec)

                upsertFileInTree(context, treeUri, "Drift_Meetings.csv", "text/csv", meetingsCsv)
                upsertFileInTree(context, treeUri, "Drift_Action_Items.csv", "text/csv", actionsCsv)
                upsertFileInTree(context, treeUri, "Drift_Field_Report.txt", "text/plain", reportTxt)

                AutoExportResult(true, "Synced ${recs.size} meeting${if (recs.size == 1) "" else "s"} to folder")
            }.getOrElse { err ->
                AutoExportResult(false, "Folder sync failed: ${err.message ?: "re-select folder"}")
            }
        }

    fun readableFolderName(treeUri: Uri): String {
        val raw = runCatching { DocumentsContract.getTreeDocumentId(treeUri) }
            .getOrDefault(treeUri.lastPathSegment ?: "Selected folder")
        return raw.substringAfter(':').ifBlank { raw }
    }

    private fun upsertFileInTree(
        context: Context,
        treeUri: Uri,
        displayName: String,
        mimeType: String,
        content: String
    ) {
        val resolver = context.contentResolver
        val treeDocId = DocumentsContract.getTreeDocumentId(treeUri)
        val parentDocUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, treeDocId)
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, treeDocId)

        var existingUri: Uri? = null
        resolver.query(
            childrenUri,
            arrayOf(
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME
            ),
            null,
            null,
            null
        )?.use { cursor ->
            val idIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
            val nameIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
            while (cursor.moveToNext()) {
                if (idIdx >= 0 && nameIdx >= 0 && cursor.getString(nameIdx) == displayName) {
                    existingUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, cursor.getString(idIdx))
                    break
                }
            }
        }

        val targetUri = existingUri
            ?: DocumentsContract.createDocument(resolver, parentDocUri, mimeType, displayName)
            ?: error("Could not create $displayName")

        resolver.openOutputStream(targetUri, "wt")?.use { out ->
            out.write(content.toByteArray(Charsets.UTF_8))
        } ?: error("Could not write $displayName")
    }
}
