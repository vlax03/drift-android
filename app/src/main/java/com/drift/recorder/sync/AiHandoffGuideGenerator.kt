package com.drift.recorder.sync

import com.drift.recorder.data.ActionItemEntity
import com.drift.recorder.data.MeetingSummaryEntity
import com.drift.recorder.data.RecordingEntity
import com.drift.recorder.data.SegmentEntity
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

data class DriveMasterFileIds(
    val meetingsCsvId: String = "",
    val actionItemsCsvId: String = "",
    val fieldReportTxtId: String = "",
    val guideFileId: String = ""
)

data class AiHandoffContext(
    val accountEmail: String,
    val folderId: String,
    val folderPath: String,
    val masterFileIds: DriveMasterFileIds = DriveMasterFileIds(),
    val recordings: List<RecordingEntity> = emptyList(),
    val summariesById: Map<String, MeetingSummaryEntity> = emptyMap(),
    val actionsByRecordingId: Map<String, List<ActionItemEntity>> = emptyMap(),
    val segmentsByRecordingId: Map<String, List<SegmentEntity>> = emptyMap(),
    val syncedAtMs: Long = System.currentTimeMillis()
)

/**
 * Builds the in-memory Markdown instruction manual (`00_DRIFT_AI_INSTRUCTIONS.md`) uploaded
 * straight to the user's connected Google Drive folder on initial setup and every sync.
 *
 * Never writes anything to local device storage and never includes OAuth tokens or secrets.
 */
object AiHandoffGuideGenerator {

    const val FILE_NAME = "00_DRIFT_AI_INSTRUCTIONS.md"
    const val MIME_TYPE = "text/markdown"
    const val MAX_INDEXED_MEETINGS = 50

    fun buildFolderUrl(folderId: String): String {
        val clean = folderId.trim()
        return if (clean.isEmpty() || clean.equals(GoogleDriveApiClient.ROOT_FOLDER_ID, ignoreCase = true)) {
            "https://drive.google.com/drive/my-drive"
        } else {
            "https://drive.google.com/drive/folders/$clean"
        }
    }

    fun buildFileUrl(fileId: String): String? {
        val clean = fileId.trim()
        return if (clean.isEmpty()) null else "https://drive.google.com/file/d/$clean/view"
    }

    fun generate(ctx: AiHandoffContext): String {
        val folderIdClean = ctx.folderId.trim().ifBlank { GoogleDriveApiClient.ROOT_FOLDER_ID }
        val isRoot = folderIdClean.equals(GoogleDriveApiClient.ROOT_FOLDER_ID, ignoreCase = true)
        val folderPathDisplay = ctx.folderPath.trim().ifBlank { GoogleDriveApiClient.ROOT_FOLDER_NAME }
        val folderUrl = buildFolderUrl(folderIdClean)

        val isoUtcFmt = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }
        val dateSlugFmt = SimpleDateFormat("yyyy-MM-dd", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }

        val sortedRecs = ctx.recordings.sortedByDescending { it.createdAtMs }
        val transcribedCount = sortedRecs.count { ctx.segmentsByRecordingId[it.id].orEmpty().isNotEmpty() }
        val allActions = ctx.actionsByRecordingId.values.flatten()
        val openActionCount = allActions.count { !it.completed }
        val doneActionCount = allActions.count { it.completed }

        val activeTags = sortedRecs
            .mapNotNull { it.tagLabel?.trim()?.takeIf(String::isNotEmpty) }
            .distinct()
            .sorted()

        val knownPeople = LinkedHashSet<String>()
        sortedRecs.forEach { rec ->
            ctx.summariesById[rec.id]?.participantsCsv
                ?.split(",")
                ?.map { it.trim() }
                ?.filter { it.isNotEmpty() }
                ?.forEach { knownPeople.add(it) }
            ctx.segmentsByRecordingId[rec.id].orEmpty()
                .map { it.speakerLabel.trim() }
                .filter { it.isNotEmpty() }
                .forEach { knownPeople.add(it) }
        }

        val sb = StringBuilder()
        sb.appendLine("# Drift Workspace — AI Assistant Instructions")
        sb.appendLine()
        sb.appendLine("> **Purpose:** Pass this file to any AI assistant or agent (ChatGPT, Claude, Gemini, Antigravity, Cursor, or a custom agent). It acts as a ready-to-use project manual explaining where the user's Drift meeting transcripts live in Google Drive, how to connect and read them, and how to turn them into clean deliverables.")
        sb.appendLine()

        // 1. Workspace metadata
        sb.appendLine("## 1. Connected Google Drive Workspace")
        sb.appendLine()
        if (ctx.accountEmail.isNotBlank()) {
            sb.appendLine("- **Google Account:** `${ctx.accountEmail.trim()}`")
        }
        sb.appendLine("- **Folder Path:** `$folderPathDisplay`")
        sb.appendLine("- **Drive Folder ID:** `$folderIdClean`${if (isRoot) " *(My Drive root)*" else ""}")
        sb.appendLine("- **Drive Folder URL:** $folderUrl")
        sb.appendLine("- **Last Synced (UTC):** `${isoUtcFmt.format(Date(ctx.syncedAtMs))}`")
        sb.appendLine("- **Synced Library Snapshot:** ${sortedRecs.size} recording${if (sortedRecs.size == 1) "" else "s"} ($transcribedCount transcribed) · $openActionCount open action item${if (openActionCount == 1) "" else "s"} ($doneActionCount completed)")
        if (activeTags.isNotEmpty()) {
            sb.appendLine("- **Tags in Use:** ${activeTags.joinToString(", ")}")
        }
        if (knownPeople.isNotEmpty()) {
            sb.appendLine("- **Speakers / Participants Seen:** ${knownPeople.take(25).joinToString(", ")}${if (knownPeople.size > 25) ", ..." else ""}")
        }

        val masterLinks = listOfNotNull(
            ctx.masterFileIds.meetingsCsvId.takeIf { it.isNotBlank() }?.let {
                Triple("Drift_Meetings.csv", it, buildFileUrl(it)!!)
            },
            ctx.masterFileIds.actionItemsCsvId.takeIf { it.isNotBlank() }?.let {
                Triple("Drift_Action_Items.csv", it, buildFileUrl(it)!!)
            },
            ctx.masterFileIds.fieldReportTxtId.takeIf { it.isNotBlank() }?.let {
                Triple("Drift_Field_Report.txt", it, buildFileUrl(it)!!)
            }
        )
        if (masterLinks.isNotEmpty()) {
            sb.appendLine()
            sb.appendLine("### Direct Links to Master Files")
            masterLinks.forEach { (name, id, url) ->
                sb.appendLine("- **`$name`** — ID: `$id` — $url")
            }
        }
        sb.appendLine()

        // 2. How to connect and read
        sb.appendLine("## 2. How to Connect & Read This Data")
        sb.appendLine()
        sb.appendLine("### A. ChatGPT, Claude, or Gemini (with Google Drive connected)")
        sb.appendLine("1. Use your built-in Google Drive connector (or ask the user to enable Google Drive access for this chat/project).")
        sb.appendLine("2. Open the folder at `$folderPathDisplay` (Folder ID `$folderIdClean`, URL: $folderUrl) or open the direct master file links above.")
        sb.appendLine("3. **Read efficiently:** Start with `Drift_Meetings.csv` and `Drift_Action_Items.csv` to understand all meetings and tasks, then open individual `<YYYY-MM-DD>_<Title>.txt` files only for the meetings relevant to the user's question.")
        sb.appendLine()
        sb.appendLine("### B. AI Agents with Drive API, MCP, or `gdrive` CLI")
        val escapedFolderId = GoogleDriveApiClient.escapeDriveQueryLiteral(folderIdClean)
        sb.appendLine("- **List files in this folder (Drive API v3 query):**")
        sb.appendLine("  ```text")
        sb.appendLine("  '$escapedFolderId' in parents and trashed = false")
        sb.appendLine("  ```")
        sb.appendLine("- **Fast fetch:** If the direct File IDs are listed in Section 1, fetch `Drift_Meetings.csv` and `Drift_Action_Items.csv` directly by ID first before listing or downloading individual transcript files.")
        sb.appendLine("- **Recommended read order (saves context window):**")
        sb.appendLine("  1. `Drift_Meetings.csv` — find the right dates, titles, tags, and participants.")
        sb.appendLine("  2. `Drift_Action_Items.csv` — inspect open and completed tasks by person and due date.")
        sb.appendLine("  3. `<YYYY-MM-DD>_<Title>.txt` — read the complete speaker-labeled transcript for the specific meeting(s) needed.")
        sb.appendLine()
        sb.appendLine("### C. Local Desktop Mirror (Google Drive for Desktop)")
        sb.appendLine("- If the user mirrors Google Drive locally, look under their local Google Drive mount at `$folderPathDisplay`.")
        sb.appendLine()
        sb.appendLine("### D. If You Do NOT Have Live Google Drive Access")
        sb.appendLine("- Politely let the user know you cannot access Google Drive directly from this chat, and ask them to upload either:")
        sb.appendLine("  - `Drift_Field_Report.txt` (all meetings + master action items in a single file), **or**")
        sb.appendLine("  - The specific `<YYYY-MM-DD>_<Title>.txt` file listed in Section 4 below.")
        sb.appendLine()

        // 3. Folder layout & exact schemas
        sb.appendLine("## 3. Folder Contents & Exact File Formats")
        sb.appendLine()
        sb.appendLine("| File | Purpose | Format / Exact Columns |")
        sb.appendLine("| --- | --- | --- |")
        sb.appendLine("| `$FILE_NAME` | This AI instruction manual (refreshed automatically on every sync) | Markdown (`text/markdown`) |")
        sb.appendLine("| `Drift_Meetings.csv` | Master index of all synced meetings | `Date, Time, Title, Tag, Participants, Summary, Decisions, Action Items` |")
        sb.appendLine("| `Drift_Action_Items.csv` | Master tracker of all action items & deadlines | `Date, Meeting, Tag, Party, Action Item, Deadline, Due ISO, Status` (`Open` / `Done`) |")
        sb.appendLine("| `Drift_Field_Report.txt` | All-in-one combined report of every meeting + master action item rollup | Structured plain text (`MASTER ACTION ITEMS & DEADLINES` followed by each meeting) |")
        sb.appendLine("| `<YYYY-MM-DD>_<Title>.txt` | Complete dossier for one transcribed meeting | Header (`Date`, `Duration`, `Tag`, `Participants`, `Audio Source`), `WHAT WAS DISCUSSED`, `KEY DISCUSSION POINTS`, `DECISIONS & AGREEMENTS`, `ACTION ITEMS & DEADLINES (BY PARTY)`, and `FULL TRANSCRIPT` (`[HH:mm:ss] Speaker [OVERLAP]:`) |")
        sb.appendLine("| `<YYYY-MM-DD>_<Title>.csv` | Line-by-line transcript table for one meeting | `Date, Time, Recording, Tag, Input, Speaker, Transcript` (plus `Summary, Action Items` on row 1 when summarized) |")
        sb.appendLine()
        sb.appendLine("**CSV Parsing Notes:**")
        sb.appendLine("- Inside `Drift_Meetings.csv`, multiple `Decisions` or `Action Items` in one cell are separated by ` | `.")
        sb.appendLine("- For spreadsheet safety, Drift prefixes cell values that begin with `=`, `+`, `-`, or `@` with a single leading apostrophe (`'`). Strip that leading `'` when quoting or displaying text to the user.")
        sb.appendLine()

        // 4. Live synced meetings inventory
        sb.appendLine("## 4. Synced Meetings Index")
        sb.appendLine()
        if (sortedRecs.isEmpty()) {
            sb.appendLine("_No recordings have been synced to this folder yet. As soon as the user records and transcribes a conversation in Drift, it will appear in this folder and in this index automatically._")
        } else {
            sb.appendLine("| Date | Title | Tag | Participants | Transcript File |")
            sb.appendLine("| --- | --- | --- | --- | --- |")
            val indexed = sortedRecs.take(MAX_INDEXED_MEETINGS)
            indexed.forEach { rec ->
                val dateSlug = dateSlugFmt.format(Date(rec.createdAtMs))
                val segs = ctx.segmentsByRecordingId[rec.id].orEmpty()
                val sum = ctx.summariesById[rec.id]
                val participants = sum?.participantsCsv?.takeIf { it.isNotBlank() }
                    ?: segs.map { it.speakerLabel.trim() }.filter { it.isNotEmpty() }.distinct().joinToString(", ")
                val fileCell = if (segs.isNotEmpty()) {
                    "`${GoogleDriveApiClient.buildMeetingFileBaseName(dateSlug, rec.title)}.txt`"
                } else {
                    "_(not yet transcribed)_"
                }
                sb.appendLine(
                    "| $dateSlug | ${escapeMdCell(rec.title)} | ${escapeMdCell(rec.tagLabel.orEmpty().ifBlank { "—" })} | ${escapeMdCell(participants.ifBlank { "—" })} | $fileCell |"
                )
            }
            if (sortedRecs.size > MAX_INDEXED_MEETINGS) {
                val remaining = sortedRecs.size - MAX_INDEXED_MEETINGS
                sb.appendLine()
                sb.appendLine("_...and $remaining older recording${if (remaining == 1) "" else "s"} listed in `Drift_Meetings.csv`._")
            }
        }
        sb.appendLine()

        // 5. Guidelines & rules
        sb.appendLine("## 5. Guidelines for Interpreting & Processing Drift Data")
        sb.appendLine()
        sb.appendLine("1. **Treat `FULL TRANSCRIPT` as ground truth:** Drift generates `WHAT WAS DISCUSSED`, `DECISIONS`, and `ACTION ITEMS` locally on the user's phone as a fast offline draft. Always verify details against the full transcript when creating polished summaries, catching missed tasks, or resolving unclear deadlines.")
        sb.appendLine("2. **Handle on-device speech-to-text artifacts carefully:** Audio is transcribed 100% offline on the phone, so occasional homophones, domain jargon typos, or punctuation slips can happen. Clean up obvious transcription glitches for readability, but **flag uncertain names, prices, dates, or commitments** instead of guessing.")
        sb.appendLine("3. **Respect speaker labels and overlaps:** Generic names like `Speaker 1` or `Speaker 2` mean the user has not renamed voices in Drift yet. Only map them to real names if explicitly supported by conversation context, and clearly mark inferred names. Lines tagged `[OVERLAP]` mean two people spoke at the same time.")
        sb.appendLine("4. **Do NOT overwrite Drift's synced files:** Drift automatically overwrites `$FILE_NAME`, `Drift_Meetings.csv`, `Drift_Action_Items.csv`, `Drift_Field_Report.txt`, and `<YYYY-MM-DD>_<Title>.*` on every sync. If you create new documents (follow-up emails, polished briefs, reports, CRM exports), save them as separate files or inside a subfolder such as `AI_Outputs/`.")
        sb.appendLine()

        // 6. Starter workflows
        sb.appendLine("## 6. Useful Workflows to Offer the User")
        sb.appendLine()
        sb.appendLine("When the user shares this file without a specific prompt, confirm you understand the workspace and offer quick next steps such as:")
        sb.appendLine("- **Executive Recap:** Turn one or more transcripts into a clean summary with key decisions and open questions.")
        sb.appendLine("- **Action Item Audit:** Pull all open tasks across meetings, grouped by person and sorted by due date.")
        sb.appendLine("- **Follow-Up Email / Message:** Draft a ready-to-send email or chat recap from a specific meeting.")
        sb.appendLine("- **Transcript Cleanup:** Convert a raw spoken transcript into a polished, readable document with clear headings.")
        sb.appendLine("- **Person / Client Dossier:** Cross-reference every meeting mentioning a specific person, client, or tag.")
        sb.appendLine()
        sb.appendLine("---")
        sb.appendLine("_Generated automatically by Drift (100% on-device audio & transcription; synced to Google Drive with zero credentials stored in this file)._")

        return sb.toString().trimEnd() + "\n"
    }

    internal fun escapeMdCell(value: String): String =
        value
            .replace("\r\n", " ")
            .replace("\n", " ")
            .replace("\r", " ")
            .replace("|", "\\|")
            .trim()
}
