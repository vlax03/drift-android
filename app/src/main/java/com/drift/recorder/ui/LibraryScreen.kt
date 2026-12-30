package com.drift.recorder.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.CloudDone
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Email
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material.icons.filled.SkipPrevious
import androidx.compose.material.icons.filled.TableChart
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.drift.recorder.ai.LocalLlmSummarizer
import com.drift.recorder.ai.LocalMeetingSummarizer
import com.drift.recorder.ai.SummarizationProgressState
import com.drift.recorder.ai.TranscriptionProgressState
import com.drift.recorder.audio.PlaybackState
import com.drift.recorder.data.ActionItemEntity
import com.drift.recorder.data.InputValidator
import com.drift.recorder.data.MeetingSummaryEntity
import com.drift.recorder.data.RecordingEntity
import com.drift.recorder.data.RecordingSpeakerRow
import com.drift.recorder.data.SegmentEntity
import com.drift.recorder.data.SyncStatus
import com.drift.recorder.data.TranscriptionStatus
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs

private data class TagSwatch(val name: String, val hex: String)

private val TagPalette = listOf(
    TagSwatch("Sky", "#3B82F6"),
    TagSwatch("Emerald", "#10B981"),
    TagSwatch("Amber", "#F59E0B"),
    TagSwatch("Rose", "#F43F5E"),
    TagSwatch("Violet", "#8B5CF6"),
    TagSwatch("Slate", "#64748B")
)

private enum class DateRangeFilter(val label: String, val days: Int?) {
    ALL("ALL DATES", null),
    WEEK("7D", 7),
    MONTH("30D", 30)
}

private fun parseTagColor(hex: String?): Color {
    if (hex.isNullOrBlank()) return DriftColors.AcousticBlue
    return runCatching { Color(android.graphics.Color.parseColor(hex)) }
        .getOrDefault(DriftColors.AcousticBlue)
}

@Composable
fun LibraryScreen(
    recordings: List<RecordingEntity>,
    recordingSpeakers: List<RecordingSpeakerRow>,
    expandedRecordingId: String?,
    expandedSegments: List<SegmentEntity>,
    expandedSummary: MeetingSummaryEntity?,
    expandedActionItems: List<ActionItemEntity>,
    playback: PlaybackState,
    transcriptionProgress: TranscriptionProgressState,
    summarizationProgress: SummarizationProgressState,
    summaryModelReady: Boolean,
    isModelTransferBusy: Boolean,
    searchQuery: String,
    onSearchChange: (String) -> Unit,
    onToggleExpandRecording: (RecordingEntity) -> Unit,
    onCollapseExpanded: () -> Unit,
    onDeleteRecording: (RecordingEntity) -> Unit,
    onDeleteAudioOnly: (RecordingEntity) -> Unit,
    onTogglePlay: (RecordingEntity) -> Unit,
    onSeek: (RecordingEntity, Long) -> Unit,
    onTranscribeRecording: (RecordingEntity, Boolean) -> Unit,
    onCancelTranscription: () -> Unit,
    onSummarizeRecording: (RecordingEntity) -> Unit,
    onDownloadSummaryModel: () -> Unit,
    onToggleActionItem: (recordingId: String, itemId: Long, completed: Boolean) -> Unit,
    onRenameSpeaker: (recordingId: String, oldLabel: String, newLabel: String) -> Unit,
    onUpdateTitleAndTag: (recordingId: String, title: String, tagLabel: String?, tagColorHex: String?) -> Unit,
    onShareCsv: (RecordingEntity, List<SegmentEntity>, MeetingSummaryEntity?, List<ActionItemEntity>) -> Unit,
    onShareAiPromptPack: (RecordingEntity, List<SegmentEntity>, MeetingSummaryEntity?, List<ActionItemEntity>) -> Unit,
    onEmailMeeting: (RecordingEntity, List<SegmentEntity>, MeetingSummaryEntity?, List<ActionItemEntity>) -> Unit,
    onExportFilteredBatchCsv: (List<RecordingEntity>) -> Unit,
    onEmailFilteredBatch: (List<RecordingEntity>) -> Unit
) {
    var showSearch by remember { mutableStateOf(false) }
    var selectedTagFilter by remember { mutableStateOf<String?>(null) }
    var selectedPersonFilter by remember { mutableStateOf<String?>(null) }
    var selectedDateFilter by remember { mutableStateOf(DateRangeFilter.ALL) }
    var showSummaryPane by remember(expandedRecordingId) { mutableStateOf(true) }
    var renameTarget by remember { mutableStateOf<Pair<String, String>?>(null) }
    var renameInput by remember { mutableStateOf("") }
    var editTarget by remember { mutableStateOf<RecordingEntity?>(null) }
    var editTitleInput by remember { mutableStateOf("") }
    var editTagInput by remember { mutableStateOf("") }
    var editTagColorHex by remember { mutableStateOf(TagPalette.first().hex) }
    var confirmAudioDelete by remember { mutableStateOf<RecordingEntity?>(null) }
    var confirmFullDelete by remember { mutableStateOf<RecordingEntity?>(null) }
    val clockFmt = remember { SimpleDateFormat("HH:mm:ss", Locale.US) }

    val availableTags = remember(recordings) {
        val seen = LinkedHashMap<String, Pair<String, String?>>()
        for (rec in recordings) {
            val label = rec.tagLabel?.trim().orEmpty()
            if (label.isNotEmpty()) {
                val key = label.lowercase(Locale.US)
                if (!seen.containsKey(key)) {
                    seen[key] = label to rec.tagColorHex
                }
            }
        }
        seen.values.sortedBy { it.first.lowercase(Locale.US) }
    }

    val speakersByRecording = remember(recordingSpeakers) {
        recordingSpeakers.groupBy({ it.recordingId }, { it.speakerLabel })
    }

    val availablePeople = remember(recordingSpeakers) {
        recordingSpeakers.map { it.speakerLabel.trim() }
            .filter { it.isNotEmpty() }
            .distinctBy { it.lowercase(Locale.US) }
            .sortedWith(
                compareBy<String> { it.startsWith("Speaker ", ignoreCase = true) }
                    .thenBy { it.lowercase(Locale.US) }
            )
    }

    val activeTagFilter = remember(selectedTagFilter, availableTags) {
        val current = selectedTagFilter ?: return@remember null
        if (availableTags.any { it.first.equals(current, ignoreCase = true) }) current else null
    }

    val activePersonFilter = remember(selectedPersonFilter, availablePeople) {
        val current = selectedPersonFilter ?: return@remember null
        if (availablePeople.any { it.equals(current, ignoreCase = true) }) current else null
    }

    val displayedRecordings = remember(
        recordings,
        activeTagFilter,
        activePersonFilter,
        selectedDateFilter,
        speakersByRecording
    ) {
        val cutoffMs = selectedDateFilter.days?.let { days ->
            System.currentTimeMillis() - days * 24L * 60L * 60L * 1000L
        }
        recordings.filter { rec ->
            val tagOk = activeTagFilter == null || rec.tagLabel?.trim().equals(activeTagFilter, ignoreCase = true)
            val personOk = activePersonFilter == null ||
                speakersByRecording[rec.id].orEmpty().any { it.equals(activePersonFilter, ignoreCase = true) }
            val dateOk = cutoffMs == null || rec.createdAtMs >= cutoffMs
            tagOk && personOk && dateOk
        }
    }

    // If a filter or search hides the currently expanded recording, collapse it & stop hidden audio
    LaunchedEffect(displayedRecordings, expandedRecordingId) {
        if (expandedRecordingId != null && displayedRecordings.none { it.id == expandedRecordingId }) {
            onCollapseExpanded()
        }
    }

    renameTarget?.let { (recordingId, oldLabel) ->
        val speakerErr = InputValidator.validateSpeakerError(renameInput)
        AlertDialog(
            onDismissRequest = { renameTarget = null },
            containerColor = DriftColors.CanvasWhite,
            title = {
                Text(
                    text = "Rename $oldLabel",
                    color = DriftColors.InkBlack,
                    fontSize = 16.sp,
                    fontWeight = FontWeight.SemiBold
                )
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    OutlinedTextField(
                        value = renameInput,
                        onValueChange = { if (it.length <= InputValidator.MAX_SPEAKER_LENGTH + 5) renameInput = it },
                        singleLine = true,
                        isError = speakerErr != null,
                        placeholder = { Text("Name") },
                        supportingText = speakerErr?.let { err -> { Text(err, fontSize = 11.sp) } }
                    )
                }
            },
            confirmButton = {
                TextButton(
                    enabled = speakerErr == null,
                    onClick = {
                        val cleaned = InputValidator.sanitizeSpeakerName(renameInput, oldLabel)
                        if (cleaned != oldLabel) {
                            onRenameSpeaker(recordingId, oldLabel, cleaned)
                        }
                        renameTarget = null
                    }
                ) {
                    Text(
                        text = "SAVE",
                        color = if (speakerErr == null) DriftColors.BlueInk else DriftColors.InkBlack.copy(alpha = 0.35f),
                        fontWeight = FontWeight.Bold
                    )
                }
            },
            dismissButton = {
                TextButton(onClick = { renameTarget = null }) {
                    Text("CANCEL", color = DriftColors.InkBlack)
                }
            }
        )
    }

    editTarget?.let { rec ->
        val titleErr = InputValidator.validateTitleError(editTitleInput)
        val tagErr = InputValidator.validateTagError(editTagInput)
        val canSave = titleErr == null && tagErr == null

        AlertDialog(
            onDismissRequest = { editTarget = null },
            containerColor = DriftColors.CanvasWhite,
            title = {
                Text(
                    text = "Edit capture",
                    color = DriftColors.InkBlack,
                    fontSize = 16.sp,
                    fontWeight = FontWeight.SemiBold
                )
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedTextField(
                        value = editTitleInput,
                        onValueChange = { if (it.length <= InputValidator.MAX_TITLE_LENGTH + 10) editTitleInput = it },
                        label = { Text("Title", fontSize = 12.sp) },
                        singleLine = true,
                        isError = titleErr != null,
                        supportingText = titleErr?.let { err -> { Text(err, fontSize = 11.sp) } },
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedBorderColor = DriftColors.InkBlack,
                            unfocusedBorderColor = DriftColors.Hairline,
                            focusedTextColor = DriftColors.InkBlack,
                            unfocusedTextColor = DriftColors.InkBlack
                        ),
                        modifier = Modifier.fillMaxWidth()
                    )

                    OutlinedTextField(
                        value = editTagInput,
                        onValueChange = { if (it.length <= InputValidator.MAX_TAG_LENGTH + 8) editTagInput = it },
                        label = { Text("Tag (optional)", fontSize = 12.sp) },
                        placeholder = { Text("e.g. Alex, Standup, Client", fontSize = 13.sp) },
                        singleLine = true,
                        isError = tagErr != null,
                        supportingText = tagErr?.let { err -> { Text(err, fontSize = 11.sp) } },
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedBorderColor = DriftColors.InkBlack,
                            unfocusedBorderColor = DriftColors.Hairline,
                            focusedTextColor = DriftColors.InkBlack,
                            unfocusedTextColor = DriftColors.InkBlack
                        ),
                        modifier = Modifier.fillMaxWidth()
                    )

                    if (availableTags.isNotEmpty()) {
                        LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            items(availableTags, key = { it.first }) { (label, hex) ->
                                val tagColor = parseTagColor(hex)
                                val selected = editTagInput.trim().equals(label, ignoreCase = true)
                                Surface(
                                    color = if (selected) DriftColors.InkBlack else DriftColors.CanvasWhite,
                                    shape = RoundedCornerShape(14.dp),
                                    border = BorderStroke(
                                        1.dp,
                                        if (selected) DriftColors.InkBlack else DriftColors.Hairline
                                    ),
                                    modifier = Modifier.clickable {
                                        editTagInput = label
                                        if (!hex.isNullOrBlank()) editTagColorHex = hex
                                    }
                                ) {
                                    Row(
                                        modifier = Modifier.padding(horizontal = 9.dp, vertical = 5.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(5.dp)
                                    ) {
                                        Box(
                                            modifier = Modifier
                                                .size(7.dp)
                                                .background(tagColor, CircleShape)
                                        )
                                        Text(
                                            text = label,
                                            color = if (selected) DriftColors.CanvasWhite else DriftColors.InkBlack,
                                            fontSize = 11.sp,
                                            fontWeight = FontWeight.Medium
                                        )
                                    }
                                }
                            }
                        }
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        TagPalette.forEach { swatch ->
                            val swatchColor = parseTagColor(swatch.hex)
                            val isSelected = editTagColorHex.equals(swatch.hex, ignoreCase = true)
                            Box(
                                modifier = Modifier
                                    .size(26.dp)
                                    .border(
                                        width = if (isSelected) 2.dp else 0.dp,
                                        color = if (isSelected) DriftColors.InkBlack else Color.Transparent,
                                        shape = CircleShape
                                    )
                                    .padding(3.dp)
                                    .background(swatchColor, CircleShape)
                                    .clickable { editTagColorHex = swatch.hex }
                            )
                        }
                        if (editTagInput.isNotBlank()) {
                            Spacer(Modifier.weight(1f))
                            Text(
                                text = "CLEAR TAG",
                                color = DriftColors.InkBlack.copy(alpha = 0.55f),
                                fontSize = 10.sp,
                                fontWeight = FontWeight.SemiBold,
                                modifier = Modifier.clickable { editTagInput = "" }
                            )
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(
                    enabled = canSave,
                    onClick = {
                        val cleanedTitle = InputValidator.sanitizeTitle(editTitleInput, rec.title)
                        val cleanedTag = InputValidator.sanitizeTag(editTagInput)
                        val cleanedColor = if (cleanedTag != null) {
                            InputValidator.normalizeTagColorHex(editTagColorHex)
                        } else null
                        onUpdateTitleAndTag(rec.id, cleanedTitle, cleanedTag, cleanedColor)
                        editTarget = null
                    }
                ) {
                    Text(
                        text = "SAVE",
                        color = if (canSave) DriftColors.BlueInk else DriftColors.InkBlack.copy(alpha = 0.35f),
                        fontWeight = FontWeight.Bold
                    )
                }
            },
            dismissButton = {
                TextButton(onClick = { editTarget = null }) {
                    Text("CANCEL", color = DriftColors.InkBlack)
                }
            }
        )
    }

    confirmAudioDelete?.let { rec ->
        AlertDialog(
            onDismissRequest = { confirmAudioDelete = null },
            containerColor = DriftColors.CanvasWhite,
            title = {
                Text(
                    text = "Delete audio only?",
                    color = DriftColors.InkBlack,
                    fontSize = 16.sp,
                    fontWeight = FontWeight.SemiBold
                )
            },
            text = {
                Text(
                    text = "Removes the audio file for \"${rec.title}\" and keeps its transcript.",
                    color = DriftColors.InkBlack.copy(alpha = 0.7f),
                    fontSize = 13.sp
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        onDeleteAudioOnly(rec)
                        confirmAudioDelete = null
                    }
                ) {
                    Text("DELETE AUDIO", color = DriftColors.BlueInk, fontWeight = FontWeight.Bold)
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmAudioDelete = null }) {
                    Text("CANCEL", color = DriftColors.InkBlack)
                }
            }
        )
    }

    confirmFullDelete?.let { rec ->
        AlertDialog(
            onDismissRequest = { confirmFullDelete = null },
            containerColor = DriftColors.CanvasWhite,
            title = {
                Text(
                    text = "Delete recording?",
                    color = DriftColors.InkBlack,
                    fontSize = 16.sp,
                    fontWeight = FontWeight.SemiBold
                )
            },
            text = {
                Text(
                    text = "Permanently deletes \"${rec.title}\" and its transcript.",
                    color = DriftColors.InkBlack.copy(alpha = 0.7f),
                    fontSize = 13.sp
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        onDeleteRecording(rec)
                        confirmFullDelete = null
                    }
                ) {
                    Text("DELETE", color = DriftColors.BlueInk, fontWeight = FontWeight.Bold)
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmFullDelete = null }) {
                    Text("CANCEL", color = DriftColors.InkBlack)
                }
            }
        )
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(DriftColors.CanvasWhite)
            .padding(horizontal = 24.dp, vertical = 16.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = "LIBRARY",
                color = DriftColors.InkBlack,
                fontSize = 16.sp,
                fontWeight = FontWeight.Bold,
                letterSpacing = 1.6.sp
            )
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (displayedRecordings.isNotEmpty()) {
                    IconButton(onClick = { onEmailFilteredBatch(displayedRecordings) }) {
                        Icon(
                            Icons.Default.Email,
                            contentDescription = "Email filtered meetings (.txt)",
                            tint = DriftColors.BlueInk,
                            modifier = Modifier.size(20.dp)
                        )
                    }
                    IconButton(onClick = { onExportFilteredBatchCsv(displayedRecordings) }) {
                        Icon(
                            Icons.Default.TableChart,
                            contentDescription = "Export filtered meetings CSV",
                            tint = DriftColors.BlueInk,
                            modifier = Modifier.size(20.dp)
                        )
                    }
                }
                IconButton(
                    onClick = {
                        showSearch = !showSearch
                        if (!showSearch) onSearchChange("")
                    }
                ) {
                    Icon(Icons.Default.Search, contentDescription = "Search", tint = DriftColors.InkBlack)
                }
            }
        }

        AnimatedVisibility(visible = showSearch) {
            OutlinedTextField(
                value = searchQuery,
                onValueChange = onSearchChange,
                placeholder = { Text("Search person, summary, task, or transcript...", fontSize = 13.sp) },
                singleLine = true,
                colors = OutlinedTextFieldDefaults.colors(
                    focusedBorderColor = DriftColors.InkBlack,
                    unfocusedBorderColor = DriftColors.Hairline,
                    focusedTextColor = DriftColors.InkBlack,
                    unfocusedTextColor = DriftColors.InkBlack
                ),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 10.dp)
            )
        }

        // Combined Date + Tag filter strip
        if (recordings.isNotEmpty()) {
            LazyRow(
                horizontalArrangement = Arrangement.spacedBy(7.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 8.dp)
            ) {
                items(DateRangeFilter.entries, key = { "date-${it.name}" }) { df ->
                    val selected = selectedDateFilter == df
                    Surface(
                        color = if (selected) DriftColors.InkBlack else DriftColors.CanvasWhite,
                        shape = RoundedCornerShape(16.dp),
                        border = BorderStroke(1.dp, if (selected) DriftColors.InkBlack else DriftColors.Hairline),
                        modifier = Modifier.clickable { selectedDateFilter = df }
                    ) {
                        Text(
                            text = df.label,
                            color = if (selected) DriftColors.CanvasWhite else DriftColors.InkBlack,
                            fontSize = 10.sp,
                            fontWeight = FontWeight.SemiBold,
                            letterSpacing = 0.6.sp,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp)
                        )
                    }
                }

                items(availableTags, key = { "tag-${it.first}" }) { (label, hex) ->
                    val isSelected = activeTagFilter.equals(label, ignoreCase = true)
                    val dotColor = parseTagColor(hex)
                    Surface(
                        color = if (isSelected) DriftColors.InkBlack else DriftColors.CanvasWhite,
                        shape = RoundedCornerShape(16.dp),
                        border = BorderStroke(1.dp, if (isSelected) DriftColors.InkBlack else DriftColors.Hairline),
                        modifier = Modifier.clickable {
                            selectedTagFilter = if (isSelected) null else label
                        }
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(7.dp)
                                    .background(dotColor, CircleShape)
                            )
                            Text(
                                text = label,
                                color = if (isSelected) DriftColors.CanvasWhite else DriftColors.InkBlack,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Medium
                            )
                        }
                    }
                }
            }
        }

        // People / Speaker filter strip
        if (availablePeople.isNotEmpty()) {
            LazyRow(
                horizontalArrangement = Arrangement.spacedBy(7.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 10.dp)
            ) {
                items(availablePeople, key = { "person-$it" }) { person ->
                    val isSelected = activePersonFilter.equals(person, ignoreCase = true)
                    Surface(
                        color = if (isSelected) DriftColors.BlueInk else DriftColors.IceWash.copy(alpha = 0.65f),
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier.clickable {
                            selectedPersonFilter = if (isSelected) null else person
                        }
                    ) {
                        Text(
                            text = person,
                            color = if (isSelected) DriftColors.CanvasWhite else DriftColors.BlueInk,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
                        )
                    }
                }
            }
        }

        if (displayedRecordings.isEmpty()) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = when {
                        activePersonFilter != null -> "No captures with \"$activePersonFilter\""
                        activeTagFilter != null -> "No captures tagged \"$activeTagFilter\""
                        selectedDateFilter != DateRangeFilter.ALL -> "No captures in ${selectedDateFilter.label}"
                        else -> "No captures yet"
                    },
                    color = DriftColors.InkBlack.copy(alpha = 0.4f),
                    fontSize = 14.sp
                )
            }
        } else {
            LazyColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
            ) {
                items(displayedRecordings, key = { it.id }) { item ->
                    val isExpanded = expandedRecordingId == item.id
                    val isThisPlaying = playback.activeRecordingId == item.id
                    val isActivelyTranscribing = transcriptionProgress.activeRecordingId == item.id &&
                        transcriptionProgress.isRunning
                    val activePct = if (isActivelyTranscribing) {
                        (transcriptionProgress.progress * 100f).toInt().coerceIn(0, 100)
                    } else null
                    val itemDuration = if (isThisPlaying && playback.durationMs > 0L) {
                        playback.durationMs
                    } else {
                        item.speechDurationMs.takeIf { it > 0L } ?: item.durationMs
                    }
                    val itemPosition = if (isThisPlaying) playback.positionMs else 0L

                    Column(modifier = Modifier.fillMaxWidth()) {
                        // Tap header to expand or collapse inline
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { onToggleExpandRecording(item) }
                                .padding(vertical = 14.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(7.dp)
                                    .background(
                                        when {
                                            item.transcriptionStatus == TranscriptionStatus.VERIFIED -> DriftColors.AcousticBlue
                                            isActivelyTranscribing -> DriftColors.BlueInk
                                            else -> DriftColors.Hairline
                                        },
                                        CircleShape
                                    )
                            )
                            Spacer(Modifier.width(12.dp))

                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = item.title,
                                    color = DriftColors.InkBlack,
                                    fontSize = 15.sp,
                                    fontWeight = if (isExpanded) FontWeight.SemiBold else FontWeight.Normal,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Row(
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    modifier = Modifier.padding(top = 2.dp)
                                ) {
                                    if (!item.tagLabel.isNullOrBlank()) {
                                        val tagColor = parseTagColor(item.tagColorHex)
                                        Surface(
                                            color = tagColor.copy(alpha = 0.14f),
                                            shape = RoundedCornerShape(10.dp)
                                        ) {
                                            Row(
                                                modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp),
                                                verticalAlignment = Alignment.CenterVertically,
                                                horizontalArrangement = Arrangement.spacedBy(4.dp)
                                            ) {
                                                Box(
                                                    modifier = Modifier
                                                        .size(6.dp)
                                                        .background(tagColor, CircleShape)
                                                )
                                                Text(
                                                    text = item.tagLabel,
                                                    color = DriftColors.InkBlack,
                                                    fontSize = 10.sp,
                                                    fontWeight = FontWeight.Medium,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis
                                                )
                                            }
                                        }
                                    }
                                    Text(
                                        text = compactStatus(item, isActivelyTranscribing, activePct),
                                        color = if (isActivelyTranscribing) {
                                            DriftColors.BlueInk
                                        } else {
                                            DriftColors.InkBlack.copy(alpha = 0.5f)
                                        },
                                        fontSize = 11.sp
                                    )
                                    if (item.syncStatus == SyncStatus.SYNCED) {
                                        Icon(
                                            Icons.Default.CloudDone,
                                            contentDescription = "Synced",
                                            tint = DriftColors.BlueInk,
                                            modifier = Modifier.size(12.dp)
                                        )
                                    }
                                }
                            }

                            Spacer(Modifier.width(8.dp))
                            Text(
                                text = formatMs(item.speechDurationMs.takeIf { it > 0L } ?: item.durationMs),
                                color = DriftColors.InkBlack.copy(alpha = 0.55f),
                                fontFamily = FontFamily.Monospace,
                                fontSize = 12.sp
                            )
                            Spacer(Modifier.width(6.dp))
                            Icon(
                                imageVector = if (isExpanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                                contentDescription = if (isExpanded) "Collapse" else "Expand",
                                tint = DriftColors.InkBlack.copy(alpha = 0.55f),
                                modifier = Modifier.size(20.dp)
                            )
                        }

                        // Expanded inline audio + transcript drawer
                        AnimatedVisibility(visible = isExpanded) {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(bottom = 16.dp)
                            ) {
                                // Audio file block
                                if (!item.audioDeleted) {
                                    Surface(
                                        color = DriftColors.IceWash.copy(alpha = 0.45f),
                                        shape = RoundedCornerShape(10.dp),
                                        modifier = Modifier.fillMaxWidth()
                                    ) {
                                        Column(modifier = Modifier.padding(12.dp)) {
                                            MinimalWaveformScrubber(
                                                progress = if (itemDuration > 0L) {
                                                    (itemPosition.toFloat() / itemDuration).coerceIn(0f, 1f)
                                                } else 0f,
                                                seed = item.id.hashCode(),
                                                onScrubFraction = { frac ->
                                                    onSeek(item, (frac * itemDuration).toLong())
                                                },
                                                modifier = Modifier
                                                    .fillMaxWidth()
                                                    .height(34.dp)
                                            )
                                            Spacer(Modifier.height(4.dp))
                                            Row(
                                                modifier = Modifier.fillMaxWidth(),
                                                horizontalArrangement = Arrangement.SpaceBetween,
                                                verticalAlignment = Alignment.CenterVertically
                                            ) {
                                                Row(verticalAlignment = Alignment.CenterVertically) {
                                                    IconButton(
                                                        onClick = { onSeek(item, (itemPosition - 10_000L).coerceAtLeast(0L)) },
                                                        modifier = Modifier.size(30.dp)
                                                    ) {
                                                        Icon(
                                                            Icons.Default.SkipPrevious,
                                                            contentDescription = "Back 10s",
                                                            tint = DriftColors.InkBlack,
                                                            modifier = Modifier.size(18.dp)
                                                        )
                                                    }
                                                    IconButton(
                                                        onClick = { onTogglePlay(item) },
                                                        modifier = Modifier.size(34.dp)
                                                    ) {
                                                        Icon(
                                                            imageVector = if (isThisPlaying && playback.isPlaying) {
                                                                Icons.Default.Pause
                                                            } else {
                                                                Icons.Default.PlayArrow
                                                            },
                                                            contentDescription = "Play/Pause",
                                                            tint = DriftColors.InkBlack,
                                                            modifier = Modifier.size(22.dp)
                                                        )
                                                    }
                                                    IconButton(
                                                        onClick = { onSeek(item, itemPosition + 10_000L) },
                                                        modifier = Modifier.size(30.dp)
                                                    ) {
                                                        Icon(
                                                            Icons.Default.SkipNext,
                                                            contentDescription = "Forward 10s",
                                                            tint = DriftColors.InkBlack,
                                                            modifier = Modifier.size(18.dp)
                                                        )
                                                    }
                                                }

                                                Row(
                                                    verticalAlignment = Alignment.CenterVertically,
                                                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                                                ) {
                                                    Text(
                                                        text = "${formatMs(itemPosition)} / ${formatMs(itemDuration)}",
                                                        color = DriftColors.InkBlack.copy(alpha = 0.65f),
                                                        fontFamily = FontFamily.Monospace,
                                                        fontSize = 11.sp
                                                    )
                                                    if (expandedSegments.isNotEmpty() &&
                                                        item.transcriptionStatus == TranscriptionStatus.VERIFIED &&
                                                        !isActivelyTranscribing
                                                    ) {
                                                        Text(
                                                            text = "DROP AUDIO",
                                                            color = DriftColors.BlueInk,
                                                            fontSize = 10.sp,
                                                            fontWeight = FontWeight.SemiBold,
                                                            letterSpacing = 0.5.sp,
                                                            modifier = Modifier.clickable { confirmAudioDelete = item }
                                                        )
                                                    }
                                                }
                                            }
                                            if (isThisPlaying && !playback.errorMessage.isNullOrBlank()) {
                                                Spacer(Modifier.height(4.dp))
                                                Text(
                                                    text = playback.errorMessage,
                                                    color = DriftColors.BlueInk,
                                                    fontSize = 11.sp
                                                )
                                            }
                                        }
                                    }

                                    Spacer(Modifier.height(10.dp))
                                }

                                // Live transcription progress banner (shown even as partial windows stream in)
                                if (isActivelyTranscribing) {
                                    Surface(
                                        color = DriftColors.IceWash.copy(alpha = 0.65f),
                                        shape = RoundedCornerShape(10.dp),
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(bottom = 10.dp)
                                    ) {
                                        Column(
                                            modifier = Modifier.padding(12.dp),
                                            verticalArrangement = Arrangement.spacedBy(6.dp)
                                        ) {
                                            Row(
                                                modifier = Modifier.fillMaxWidth(),
                                                horizontalArrangement = Arrangement.SpaceBetween,
                                                verticalAlignment = Alignment.CenterVertically
                                            ) {
                                                Text(
                                                    text = transcriptionProgress.stage.ifBlank { "Transcribing locally..." },
                                                    color = DriftColors.InkBlack,
                                                    fontSize = 12.sp,
                                                    fontWeight = FontWeight.Medium,
                                                    modifier = Modifier.weight(1f)
                                                )
                                                Spacer(Modifier.width(8.dp))
                                                Text(
                                                    text = "${activePct ?: 0}%",
                                                    color = DriftColors.BlueInk,
                                                    fontFamily = FontFamily.Monospace,
                                                    fontSize = 11.sp,
                                                    fontWeight = FontWeight.Bold
                                                )
                                            }
                                            LinearProgressIndicator(
                                                progress = { transcriptionProgress.progress.coerceIn(0f, 1f) },
                                                color = DriftColors.BlueInk,
                                                trackColor = DriftColors.CanvasWhite,
                                                modifier = Modifier.fillMaxWidth()
                                            )
                                            Row(
                                                modifier = Modifier.fillMaxWidth(),
                                                horizontalArrangement = Arrangement.End
                                            ) {
                                                Text(
                                                    text = "PAUSE / CANCEL",
                                                    color = DriftColors.InkBlack.copy(alpha = 0.7f),
                                                    fontSize = 10.sp,
                                                    fontWeight = FontWeight.Bold,
                                                    letterSpacing = 0.7.sp,
                                                    modifier = Modifier
                                                        .clickable { onCancelTranscription() }
                                                        .padding(vertical = 2.dp, horizontal = 4.dp)
                                                )
                                            }
                                        }
                                    }
                                }

                                // Dedicated full-width mobile-friendly action toolbar
                                val isFinalizedTranscript = expandedSegments.isNotEmpty() &&
                                    !isActivelyTranscribing &&
                                    item.transcriptionStatus != TranscriptionStatus.PENDING_CHARGE &&
                                    item.transcriptionStatus != TranscriptionStatus.TRANSCRIBING
                                if (isFinalizedTranscript) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        MobileActionIconButton(
                                            icon = Icons.Default.Edit,
                                            contentDescription = "Edit title and tag",
                                            tint = DriftColors.InkBlack,
                                            onClick = {
                                                editTitleInput = item.title
                                                editTagInput = item.tagLabel.orEmpty()
                                                editTagColorHex = item.tagColorHex ?: TagPalette.first().hex
                                                editTarget = item
                                            }
                                        )
                                        MobileActionIconButton(
                                            icon = Icons.Default.Email,
                                            contentDescription = "Email meeting (.txt)",
                                            tint = DriftColors.BlueInk,
                                            highlighted = true,
                                            onClick = {
                                                onEmailMeeting(item, expandedSegments, expandedSummary, expandedActionItems)
                                            }
                                        )
                                        MobileActionIconButton(
                                            icon = Icons.Default.AutoAwesome,
                                            contentDescription = "Send prompt pack to Claude / ChatGPT / Gemini",
                                            tint = DriftColors.BlueInk,
                                            highlighted = true,
                                            onClick = {
                                                onShareAiPromptPack(item, expandedSegments, expandedSummary, expandedActionItems)
                                            }
                                        )
                                        MobileActionIconButton(
                                            icon = Icons.Default.Share,
                                            contentDescription = "Share CSV",
                                            tint = DriftColors.InkBlack,
                                            onClick = {
                                                onShareCsv(item, expandedSegments, expandedSummary, expandedActionItems)
                                            }
                                        )
                                        MobileActionIconButton(
                                            icon = Icons.Default.DeleteOutline,
                                            contentDescription = "Delete recording",
                                            tint = DriftColors.InkBlack.copy(alpha = 0.55f),
                                            onClick = { confirmFullDelete = item }
                                        )
                                    }
                                } else {
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        if (!item.audioDeleted) {
                                            val isStaleOrPartial = expandedSegments.isNotEmpty() ||
                                                item.transcriptionStatus == TranscriptionStatus.TRANSCRIBING
                                            Button(
                                                onClick = { onTranscribeRecording(item, false) },
                                                enabled = !isActivelyTranscribing,
                                                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 0.dp),
                                                colors = ButtonDefaults.buttonColors(
                                                    containerColor = DriftColors.InkBlack,
                                                    contentColor = DriftColors.CanvasWhite
                                                ),
                                                shape = RoundedCornerShape(22.dp),
                                                modifier = Modifier
                                                    .weight(1f)
                                                    .height(42.dp)
                                            ) {
                                                Text(
                                                    text = when {
                                                        isActivelyTranscribing -> "TRANSCRIBING ${activePct ?: 0}%..."
                                                        isStaleOrPartial -> "RESUME TRANSCRIPTION"
                                                        else -> "TRANSCRIBE"
                                                    },
                                                    fontSize = 11.sp,
                                                    fontWeight = FontWeight.SemiBold,
                                                    letterSpacing = 0.8.sp
                                                )
                                            }
                                        } else {
                                            Spacer(Modifier.weight(1f))
                                        }
                                        MobileActionIconButton(
                                            icon = Icons.Default.Edit,
                                            contentDescription = "Edit title and tag",
                                            tint = DriftColors.InkBlack,
                                            onClick = {
                                                editTitleInput = item.title
                                                editTagInput = item.tagLabel.orEmpty()
                                                editTagColorHex = item.tagColorHex ?: TagPalette.first().hex
                                                editTarget = item
                                            }
                                        )
                                        MobileActionIconButton(
                                            icon = Icons.Default.DeleteOutline,
                                            contentDescription = "Delete recording",
                                            tint = DriftColors.InkBlack.copy(alpha = 0.55f),
                                            onClick = { confirmFullDelete = item }
                                        )
                                    }
                                }

                                // Summary & Transcript inline
                                Spacer(Modifier.height(12.dp))
                                if (expandedSegments.isEmpty()) {
                                    Text(
                                        text = when {
                                            isActivelyTranscribing -> transcriptionProgress.stage.ifBlank { "Transcribing locally..." }
                                            !item.validationSummary.isNullOrBlank() -> item.validationSummary
                                            item.transcriptionStatus == TranscriptionStatus.TRANSCRIBING -> "Previous run interrupted — tap Resume Transcription"
                                            item.transcriptionStatus == TranscriptionStatus.PENDING_CHARGE -> "Queued for local transcription..."
                                            else -> "No transcript yet"
                                        },
                                        color = DriftColors.InkBlack.copy(alpha = 0.5f),
                                        fontSize = 13.sp,
                                        modifier = Modifier.padding(vertical = 6.dp)
                                    )
                                } else {
                                    // Segmented SUMMARY | TRANSCRIPT toggle + contextual Refresh / Re-Transcribe
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(bottom = 10.dp),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Surface(
                                            color = DriftColors.IceWash.copy(alpha = 0.7f),
                                            shape = CircleShape
                                        ) {
                                            Row(
                                                modifier = Modifier.padding(3.dp),
                                                horizontalArrangement = Arrangement.spacedBy(2.dp)
                                            ) {
                                                val openActions = expandedActionItems.count { !it.completed }
                                                val summaryLabel = if (openActions > 0) "SUMMARY ($openActions)" else "SUMMARY"
                                                listOf(true to summaryLabel, false to "TRANSCRIPT").forEach { (isSum, lbl) ->
                                                    val sel = showSummaryPane == isSum
                                                    Surface(
                                                        color = if (sel) DriftColors.InkBlack else Color.Transparent,
                                                        shape = CircleShape,
                                                        modifier = Modifier.clickable { showSummaryPane = isSum }
                                                    ) {
                                                        Text(
                                                            text = lbl,
                                                            color = if (sel) DriftColors.CanvasWhite else DriftColors.BlueInk,
                                                            fontSize = 11.sp,
                                                            fontWeight = FontWeight.Bold,
                                                            letterSpacing = 0.6.sp,
                                                            modifier = Modifier.padding(horizontal = 13.dp, vertical = 7.dp)
                                                        )
                                                    }
                                                }
                                            }
                                        }

                                        val isSummarizingThis = summarizationProgress.activeRecordingId == item.id
                                        val isAnyAiBusy = isActivelyTranscribing ||
                                            transcriptionProgress.isRunning ||
                                            summarizationProgress.isRunning ||
                                            isModelTransferBusy

                                        if (showSummaryPane) {
                                            Text(
                                                text = when {
                                                    isSummarizingThis -> "SUMMARIZING..."
                                                    expandedSummary != null -> "REFRESH"
                                                    else -> "SUMMARIZE"
                                                },
                                                color = if (isAnyAiBusy) {
                                                    DriftColors.InkBlack.copy(alpha = 0.4f)
                                                } else {
                                                    DriftColors.BlueInk
                                                },
                                                fontSize = 11.sp,
                                                fontWeight = FontWeight.Bold,
                                                letterSpacing = 0.7.sp,
                                                modifier = Modifier
                                                    .clickable(enabled = !isAnyAiBusy) { onSummarizeRecording(item) }
                                                    .padding(horizontal = 8.dp, vertical = 6.dp)
                                            )
                                        } else if (!item.audioDeleted) {
                                            Text(
                                                text = if (isActivelyTranscribing) "WORKING..." else "RE-TRANSCRIBE",
                                                color = if (isAnyAiBusy) {
                                                    DriftColors.InkBlack.copy(alpha = 0.4f)
                                                } else {
                                                    DriftColors.BlueInk
                                                },
                                                fontSize = 11.sp,
                                                fontWeight = FontWeight.Bold,
                                                letterSpacing = 0.6.sp,
                                                modifier = Modifier
                                                    .clickable(enabled = !isAnyAiBusy) {
                                                        onTranscribeRecording(item, true)
                                                    }
                                                    .padding(horizontal = 8.dp, vertical = 6.dp)
                                            )
                                        }
                                    }

                                    if (showSummaryPane) {
                                        val isSummarizingThis = summarizationProgress.activeRecordingId == item.id
                                        val isAnyAiBusy = isActivelyTranscribing ||
                                            transcriptionProgress.isRunning ||
                                            summarizationProgress.isRunning ||
                                            isModelTransferBusy

                                        if (isSummarizingThis && !isActivelyTranscribing) {
                                            Surface(
                                                color = DriftColors.IceWash.copy(alpha = 0.6f),
                                                shape = RoundedCornerShape(10.dp),
                                                modifier = Modifier
                                                    .fillMaxWidth()
                                                    .padding(bottom = 10.dp)
                                            ) {
                                                Column(
                                                    modifier = Modifier.padding(12.dp),
                                                    verticalArrangement = Arrangement.spacedBy(6.dp)
                                                ) {
                                                    Text(
                                                        text = summarizationProgress.stage.ifBlank { "Generating AI summary..." },
                                                        color = DriftColors.InkBlack,
                                                        fontSize = 12.sp,
                                                        fontWeight = FontWeight.Medium
                                                    )
                                                    LinearProgressIndicator(
                                                        progress = { summarizationProgress.progress.coerceIn(0.05f, 1f) },
                                                        color = DriftColors.BlueInk,
                                                        trackColor = DriftColors.CanvasWhite,
                                                        modifier = Modifier.fillMaxWidth()
                                                    )
                                                }
                                            }
                                        }

                                        if (!summaryModelReady && !isActivelyTranscribing) {
                                            Surface(
                                                color = DriftColors.CanvasWhite,
                                                shape = RoundedCornerShape(10.dp),
                                                border = BorderStroke(1.dp, DriftColors.Hairline),
                                                modifier = Modifier
                                                    .fillMaxWidth()
                                                    .padding(bottom = 10.dp)
                                            ) {
                                                Column(
                                                    modifier = Modifier.padding(11.dp),
                                                    verticalArrangement = Arrangement.spacedBy(6.dp)
                                                ) {
                                                    Text(
                                                        text = "UPGRADE TO ON-DEVICE AI SUMMARIES",
                                                        color = DriftColors.BlueInk,
                                                        fontSize = 10.sp,
                                                        fontWeight = FontWeight.Bold,
                                                        letterSpacing = 0.8.sp
                                                    )
                                                    Text(
                                                        text = "Download the offline Qwen3 1.7B model (~977 MB) for coherent summaries, key takeaways, and smarter action-item detection. Runs sequentially after transcription so RAM stays safe.",
                                                        color = DriftColors.InkBlack.copy(alpha = 0.72f),
                                                        fontSize = 11.sp,
                                                        lineHeight = 16.sp
                                                    )
                                                    OutlinedButton(
                                                        onClick = onDownloadSummaryModel,
                                                        enabled = !isAnyAiBusy,
                                                        border = BorderStroke(1.dp, DriftColors.InkBlack),
                                                        shape = RoundedCornerShape(18.dp),
                                                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 0.dp),
                                                        modifier = Modifier
                                                            .fillMaxWidth()
                                                            .height(34.dp)
                                                    ) {
                                                        Text(
                                                            text = "DOWNLOAD AI SUMMARY MODEL (~977 MB)",
                                                            color = DriftColors.InkBlack,
                                                            fontSize = 10.sp,
                                                            fontWeight = FontWeight.Bold,
                                                            letterSpacing = 0.7.sp
                                                        )
                                                    }
                                                }
                                            }
                                        }

                                        if (expandedSummary == null) {
                                            OutlinedButton(
                                                onClick = { onSummarizeRecording(item) },
                                                enabled = !isAnyAiBusy,
                                                border = BorderStroke(1.dp, DriftColors.InkBlack),
                                                shape = RoundedCornerShape(20.dp),
                                                modifier = Modifier.fillMaxWidth()
                                            ) {
                                                Text(
                                                    text = if (summaryModelReady) {
                                                        "GENERATE AI SUMMARY & ACTION ITEMS"
                                                    } else {
                                                        "GENERATE QUICK SUMMARY & ACTION ITEMS"
                                                    },
                                                    color = DriftColors.InkBlack,
                                                    fontSize = 11.sp,
                                                    fontWeight = FontWeight.SemiBold,
                                                    letterSpacing = 0.8.sp
                                                )
                                            }
                                        } else {
                                            val keyPoints = remember(expandedSummary.keyPointsJson) {
                                                LocalMeetingSummarizer.parseStringList(expandedSummary.keyPointsJson)
                                            }
                                            val decisions = remember(expandedSummary.decisionsJson) {
                                                LocalMeetingSummarizer.parseStringList(expandedSummary.decisionsJson)
                                            }
                                            val isAiSummary = remember(expandedSummary.engineLabel) {
                                                LocalLlmSummarizer.isAiSummaryEngine(expandedSummary.engineLabel)
                                            }
                                            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                                Surface(
                                                    color = DriftColors.IceWash.copy(alpha = 0.35f),
                                                    shape = RoundedCornerShape(10.dp),
                                                    modifier = Modifier.fillMaxWidth()
                                                ) {
                                                    Column(
                                                        modifier = Modifier.padding(12.dp),
                                                        verticalArrangement = Arrangement.spacedBy(6.dp)
                                                    ) {
                                                        Row(
                                                            modifier = Modifier.fillMaxWidth(),
                                                            horizontalArrangement = Arrangement.SpaceBetween,
                                                            verticalAlignment = Alignment.CenterVertically
                                                        ) {
                                                            Text(
                                                                text = "WHAT WAS DISCUSSED",
                                                                color = DriftColors.BlueInk,
                                                                fontSize = 10.sp,
                                                                fontWeight = FontWeight.Bold,
                                                                letterSpacing = 0.9.sp
                                                            )
                                                            Surface(
                                                                color = if (isAiSummary) DriftColors.InkBlack else DriftColors.CanvasWhite,
                                                                shape = RoundedCornerShape(6.dp),
                                                                border = if (isAiSummary) null else BorderStroke(0.8.dp, DriftColors.Hairline)
                                                            ) {
                                                                Text(
                                                                    text = if (isAiSummary) "AI SUMMARY" else "QUICK DRAFT",
                                                                    color = if (isAiSummary) DriftColors.CanvasWhite else DriftColors.InkBlack.copy(alpha = 0.55f),
                                                                    fontSize = 9.sp,
                                                                    fontWeight = FontWeight.Bold,
                                                                    letterSpacing = 0.6.sp,
                                                                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                                                                )
                                                            }
                                                        }
                                                        Text(
                                                            text = expandedSummary.overview,
                                                            color = DriftColors.InkBlack,
                                                            fontSize = 13.sp,
                                                            lineHeight = 19.sp
                                                        )
                                                        if (keyPoints.isNotEmpty()) {
                                                            Spacer(Modifier.height(2.dp))
                                                            Text(
                                                                text = "KEY POINTS",
                                                                color = DriftColors.BlueInk,
                                                                fontSize = 10.sp,
                                                                fontWeight = FontWeight.Bold,
                                                                letterSpacing = 0.9.sp
                                                            )
                                                            keyPoints.forEach { point ->
                                                                Text(
                                                                    text = "• $point",
                                                                    color = DriftColors.InkBlack.copy(alpha = 0.88f),
                                                                    fontSize = 12.sp,
                                                                    lineHeight = 17.sp
                                                                )
                                                            }
                                                        }
                                                        if (decisions.isNotEmpty()) {
                                                            Spacer(Modifier.height(2.dp))
                                                            Text(
                                                                text = "DECISIONS",
                                                                color = DriftColors.BlueInk,
                                                                fontSize = 10.sp,
                                                                fontWeight = FontWeight.Bold,
                                                                letterSpacing = 0.9.sp
                                                            )
                                                            decisions.forEach { dec ->
                                                                Text(
                                                                    text = "• $dec",
                                                                    color = DriftColors.InkBlack.copy(alpha = 0.85f),
                                                                    fontSize = 12.sp,
                                                                    lineHeight = 17.sp
                                                                )
                                                            }
                                                        }
                                                    }
                                                }

                                                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                                    Text(
                                                        text = "ACTION ITEMS & DEADLINES",
                                                        color = DriftColors.BlueInk,
                                                        fontSize = 10.sp,
                                                        fontWeight = FontWeight.Bold,
                                                        letterSpacing = 0.9.sp
                                                    )
                                                    if (expandedActionItems.isEmpty()) {
                                                        Text(
                                                            text = "No explicit action items detected in this transcript.",
                                                            color = DriftColors.InkBlack.copy(alpha = 0.5f),
                                                            fontSize = 12.sp
                                                        )
                                                    } else {
                                                        expandedActionItems.forEach { act ->
                                                            Surface(
                                                                color = DriftColors.CanvasWhite,
                                                                shape = RoundedCornerShape(8.dp),
                                                                border = BorderStroke(1.dp, DriftColors.Hairline),
                                                                modifier = Modifier
                                                                    .fillMaxWidth()
                                                                    .clickable(enabled = !item.audioDeleted) {
                                                                        onSeek(item, act.sourceTimestampMs)
                                                                    }
                                                            ) {
                                                                Row(
                                                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp),
                                                                    verticalAlignment = Alignment.CenterVertically
                                                                ) {
                                                                    Checkbox(
                                                                        checked = act.completed,
                                                                        onCheckedChange = { done ->
                                                                            onToggleActionItem(item.id, act.id, done)
                                                                        },
                                                                        colors = CheckboxDefaults.colors(
                                                                            checkedColor = DriftColors.InkBlack,
                                                                            uncheckedColor = DriftColors.InkBlack.copy(alpha = 0.45f)
                                                                        ),
                                                                        modifier = Modifier.size(28.dp)
                                                                    )
                                                                    Spacer(Modifier.width(6.dp))
                                                                    Column(modifier = Modifier.weight(1f)) {
                                                                        Row(
                                                                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                                                                            verticalAlignment = Alignment.CenterVertically
                                                                        ) {
                                                                            Surface(
                                                                                color = DriftColors.IceWash,
                                                                                shape = RoundedCornerShape(6.dp)
                                                                            ) {
                                                                                Text(
                                                                                    text = act.owner.uppercase(),
                                                                                    color = DriftColors.BlueInk,
                                                                                    fontSize = 9.sp,
                                                                                    fontWeight = FontWeight.Bold,
                                                                                    letterSpacing = 0.5.sp,
                                                                                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                                                                                )
                                                                            }
                                                                            if (act.deadline.isNotBlank()) {
                                                                                Text(
                                                                                    text = act.deadline,
                                                                                    color = DriftColors.InkBlack.copy(alpha = 0.65f),
                                                                                    fontFamily = FontFamily.Monospace,
                                                                                    fontSize = 10.sp,
                                                                                    fontWeight = FontWeight.SemiBold
                                                                                )
                                                                            }
                                                                        }
                                                                        Spacer(Modifier.height(3.dp))
                                                                        Text(
                                                                            text = act.task,
                                                                            color = if (act.completed) {
                                                                                DriftColors.InkBlack.copy(alpha = 0.45f)
                                                                            } else {
                                                                                DriftColors.InkBlack
                                                                            },
                                                                            textDecoration = if (act.completed) {
                                                                                TextDecoration.LineThrough
                                                                            } else {
                                                                                TextDecoration.None
                                                                            },
                                                                            fontSize = 13.sp,
                                                                            lineHeight = 18.sp
                                                                        )
                                                                    }
                                                                }
                                                            }
                                                        }
                                                    }
                                                }
                                            }
                                        }
                                    } else {
                                        val activeIndex = expandedSegments.indexOfLast { it.timestampMs <= itemPosition }
                                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                            expandedSegments.forEachIndexed { idx, seg ->
                                                val highlighted = !item.audioDeleted && isThisPlaying && idx == activeIndex
                                                val wallMs = if (seg.wallClockMs > 0L) {
                                                    seg.wallClockMs
                                                } else {
                                                    item.createdAtMs + seg.timestampMs
                                                }
                                                Column(
                                                    modifier = Modifier
                                                        .fillMaxWidth()
                                                        .background(
                                                            color = if (highlighted) DriftColors.IceWash else DriftColors.CanvasWhite,
                                                            shape = RoundedCornerShape(6.dp)
                                                        )
                                                        .clickable(enabled = !item.audioDeleted) {
                                                            onSeek(item, seg.timestampMs)
                                                        }
                                                        .padding(horizontal = 8.dp, vertical = 6.dp)
                                                ) {
                                                    Row(
                                                        modifier = Modifier.fillMaxWidth(),
                                                        horizontalArrangement = Arrangement.SpaceBetween,
                                                        verticalAlignment = Alignment.CenterVertically
                                                    ) {
                                                        Row(
                                                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                                                            verticalAlignment = Alignment.CenterVertically
                                                        ) {
                                                            Text(
                                                                text = seg.speakerLabel.uppercase(),
                                                                color = DriftColors.BlueInk,
                                                                fontSize = 10.sp,
                                                                fontWeight = FontWeight.Bold,
                                                                letterSpacing = 0.7.sp,
                                                                modifier = Modifier.clickable {
                                                                    renameInput = seg.speakerLabel
                                                                    renameTarget = item.id to seg.speakerLabel
                                                                }
                                                            )
                                                            if (seg.isOverlapping) {
                                                                Text(
                                                                    text = "OVERLAP",
                                                                    color = DriftColors.AcousticBlue,
                                                                    fontSize = 9.sp,
                                                                    fontWeight = FontWeight.Bold
                                                                )
                                                            }
                                                        }
                                                        Text(
                                                            text = clockFmt.format(Date(wallMs)),
                                                            color = DriftColors.InkBlack.copy(alpha = 0.4f),
                                                            fontFamily = FontFamily.Monospace,
                                                            fontSize = 10.sp
                                                        )
                                                    }
                                                    Spacer(Modifier.height(2.dp))
                                                    Text(
                                                        text = seg.originalText,
                                                        color = DriftColors.InkBlack,
                                                        fontSize = 14.sp,
                                                        lineHeight = 20.sp
                                                    )
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }

                        HorizontalDivider(color = DriftColors.Hairline, thickness = 1.dp)
                    }
                }
            }
        }
    }
}

private fun compactStatus(
    item: RecordingEntity,
    isActivelyTranscribing: Boolean = false,
    activePct: Int? = null
): String {
    val base = when {
        isActivelyTranscribing -> if (activePct != null) "Transcribing $activePct%" else "Transcribing..."
        item.transcriptionStatus == TranscriptionStatus.TRANSCRIBING -> "Interrupted · Tap to resume"
        item.transcriptionStatus == TranscriptionStatus.PENDING_CHARGE -> "Audio"
        item.transcriptionStatus == TranscriptionStatus.NEEDS_REVIEW -> "Review"
        item.transcriptionStatus == TranscriptionStatus.VERIFIED -> if (item.audioDeleted) "Text" else "Transcribed"
        else -> "Recording"
    }
    if (!item.audioDeleted &&
        item.transcriptionStatus != TranscriptionStatus.RECORDING &&
        item.speechDurationMs > 0L &&
        item.durationMs > item.speechDurationMs + 1_500L
    ) {
        val trimmedSec = (item.durationMs - item.speechDurationMs) / 1000L
        return "$base · ${trimmedSec}s trimmed"
    }
    return base
}

@Composable
private fun MinimalWaveformScrubber(
    progress: Float,
    seed: Int,
    onScrubFraction: (Float) -> Unit,
    modifier: Modifier = Modifier
) {
    val latestOnScrub by rememberUpdatedState(onScrubFraction)

    Canvas(
        modifier = modifier.pointerInput(seed) {
            detectTapGestures { offset ->
                latestOnScrub((offset.x / size.width).coerceIn(0f, 1f))
            }
        }
    ) {
        val barCount = 56
        val spacing = size.width / barCount
        val midY = size.height / 2f
        val playheadX = progress * size.width

        for (i in 0 until barCount) {
            val x = i * spacing + spacing / 2f
            val pseudo = ((abs(seed * 31 + i * 17) % 100) / 100f).coerceIn(0.18f, 0.95f)
            val halfH = (size.height * 0.44f) * pseudo

            drawLine(
                color = if (x <= playheadX) DriftColors.AcousticBlue else DriftColors.IceWash,
                start = Offset(x, midY - halfH),
                end = Offset(x, midY + halfH),
                strokeWidth = 2.dp.toPx(),
                cap = StrokeCap.Round
            )
        }

        drawLine(
            color = DriftColors.InkBlack,
            start = Offset(playheadX, 2.dp.toPx()),
            end = Offset(playheadX, size.height - 2.dp.toPx()),
            strokeWidth = 1.8.dp.toPx(),
            cap = StrokeCap.Round
        )
    }
}

@Composable
private fun MobileActionIconButton(
    icon: ImageVector,
    contentDescription: String,
    tint: Color,
    highlighted: Boolean = false,
    onClick: () -> Unit
) {
    Surface(
        color = if (highlighted) DriftColors.IceWash.copy(alpha = 0.55f) else DriftColors.CanvasWhite,
        shape = RoundedCornerShape(12.dp),
        border = BorderStroke(
            width = 1.dp,
            color = if (highlighted) DriftColors.AcousticBlue.copy(alpha = 0.5f) else DriftColors.Hairline
        ),
        modifier = Modifier
            .size(48.dp)
            .clickable(onClick = onClick)
    ) {
        Box(contentAlignment = Alignment.Center) {
            Icon(
                imageVector = icon,
                contentDescription = contentDescription,
                tint = tint,
                modifier = Modifier.size(23.dp)
            )
        }
    }
}

private fun formatMs(ms: Long): String {
    val totalSec = (ms / 1000L).coerceAtLeast(0L)
    return "%02d:%02d".format(totalSec / 60, totalSec % 60)
}
