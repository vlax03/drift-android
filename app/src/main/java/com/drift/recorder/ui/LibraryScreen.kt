package com.drift.recorder.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CloudDone
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.GraphicEq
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
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.drift.recorder.audio.PlaybackState
import com.drift.recorder.data.RecordingEntity
import com.drift.recorder.data.SegmentEntity
import com.drift.recorder.data.SyncStatus
import com.drift.recorder.data.TranscriptionStatus
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs

@Composable
fun LibraryScreen(
    recordings: List<RecordingEntity>,
    selectedRecording: RecordingEntity?,
    segments: List<SegmentEntity>,
    playback: PlaybackState,
    searchQuery: String,
    onSearchChange: (String) -> Unit,
    onSelectRecording: (RecordingEntity) -> Unit,
    onDeleteRecording: (RecordingEntity) -> Unit,
    onDeleteAudioOnly: (RecordingEntity) -> Unit,
    onTogglePlay: () -> Unit,
    onSeek: (Long) -> Unit,
    onTranscribeRecording: (RecordingEntity) -> Unit,
    onRenameSpeaker: (recordingId: String, oldLabel: String, newLabel: String) -> Unit,
    onShareText: (RecordingEntity, List<SegmentEntity>) -> Unit,
    onExportCsv: (RecordingEntity, List<SegmentEntity>) -> Unit
) {
    var showSearch by remember { mutableStateOf(false) }
    var renameTarget by remember { mutableStateOf<Pair<String, String>?>(null) }
    var renameInput by remember { mutableStateOf("") }
    var confirmAudioDelete by remember { mutableStateOf<RecordingEntity?>(null) }

    renameTarget?.let { (recordingId, oldLabel) ->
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
                OutlinedTextField(
                    value = renameInput,
                    onValueChange = { renameInput = it },
                    singleLine = true,
                    placeholder = { Text("Enter name (e.g. Alex)") }
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        val cleaned = renameInput.trim()
                        if (cleaned.isNotEmpty() && cleaned != oldLabel) {
                            onRenameSpeaker(recordingId, oldLabel, cleaned)
                        }
                        renameTarget = null
                    }
                ) {
                    Text("SAVE", color = DriftColors.BlueInk, fontWeight = FontWeight.Bold)
                }
            },
            dismissButton = {
                TextButton(onClick = { renameTarget = null }) {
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
                    text = "Delete audio file only?",
                    color = DriftColors.InkBlack,
                    fontSize = 16.sp,
                    fontWeight = FontWeight.SemiBold
                )
            },
            text = {
                Text(
                    text = "This removes the encrypted audio for \"${rec.title}\" to free storage while keeping the full searchable transcript.",
                    color = DriftColors.InkBlack.copy(alpha = 0.75f),
                    fontSize = 13.sp,
                    lineHeight = 19.sp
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
                    Text("KEEP AUDIO", color = DriftColors.InkBlack)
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
                text = "RECORDINGS",
                color = DriftColors.InkBlack,
                fontSize = 18.sp,
                fontWeight = FontWeight.Bold,
                letterSpacing = 1.4.sp
            )
            IconButton(onClick = { showSearch = !showSearch }) {
                Icon(Icons.Default.Search, contentDescription = "Search", tint = DriftColors.InkBlack)
            }
        }

        if (showSearch) {
            OutlinedTextField(
                value = searchQuery,
                onValueChange = onSearchChange,
                placeholder = { Text("Search transcripts or speakers...", fontSize = 14.sp) },
                singleLine = true,
                colors = OutlinedTextFieldDefaults.colors(
                    focusedBorderColor = DriftColors.InkBlack,
                    unfocusedBorderColor = DriftColors.Hairline,
                    focusedTextColor = DriftColors.InkBlack,
                    unfocusedTextColor = DriftColors.InkBlack
                ),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 12.dp)
            )
        }

        LazyColumn(
            modifier = Modifier
                .fillMaxWidth()
                .weight(0.38f)
        ) {
            items(recordings, key = { it.id }) { item ->
                val isSelected = selectedRecording?.id == item.id
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { onSelectRecording(item) }
                        .padding(vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    if (isSelected) {
                        Box(
                            modifier = Modifier
                                .size(7.dp)
                                .background(DriftColors.AcousticBlue, CircleShape)
                        )
                        Spacer(Modifier.width(10.dp))
                    }
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = item.title,
                            color = DriftColors.InkBlack,
                            fontSize = 15.sp,
                            fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal
                        )
                        Spacer(Modifier.height(2.dp))
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = statusBadge(item),
                                color = DriftColors.BlueInk,
                                fontSize = 10.sp,
                                fontWeight = FontWeight.Bold,
                                letterSpacing = 0.6.sp
                            )
                            if (item.syncStatus == SyncStatus.SYNCED) {
                                Icon(
                                    Icons.Default.CloudDone,
                                    contentDescription = "Synced",
                                    tint = DriftColors.BlueInk,
                                    modifier = Modifier.size(13.dp)
                                )
                            }
                        }
                    }

                    if (!item.audioDeleted && item.transcriptionStatus != TranscriptionStatus.TRANSCRIBING) {
                        IconButton(
                            onClick = { onTranscribeRecording(item) },
                            modifier = Modifier.size(30.dp)
                        ) {
                            Icon(
                                Icons.Default.GraphicEq,
                                contentDescription = "Transcribe this recording",
                                tint = DriftColors.BlueInk,
                                modifier = Modifier.size(18.dp)
                            )
                        }
                    }

                    Text(
                        text = formatMs(item.durationMs),
                        color = DriftColors.InkBlack.copy(alpha = 0.65f),
                        fontFamily = FontFamily.Monospace,
                        fontSize = 12.sp
                    )
                    Spacer(Modifier.width(4.dp))
                    IconButton(
                        onClick = { onDeleteRecording(item) },
                        modifier = Modifier.size(28.dp)
                    ) {
                        Icon(
                            Icons.Default.DeleteOutline,
                            contentDescription = "Delete recording",
                            tint = DriftColors.InkBlack.copy(alpha = 0.45f),
                            modifier = Modifier.size(18.dp)
                        )
                    }
                }
                HorizontalDivider(color = DriftColors.Hairline, thickness = 1.dp)
            }
        }

        HorizontalDivider(color = DriftColors.InkBlack, thickness = 1.dp)

        if (selectedRecording == null) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(0.62f),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = "Select a recording to play, transcribe, rename speakers, or export",
                    color = DriftColors.InkBlack.copy(alpha = 0.5f),
                    fontSize = 13.sp
                )
            }
        } else {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(0.62f)
                    .padding(top = 12.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = selectedRecording.title,
                            color = DriftColors.InkBlack,
                            fontSize = 16.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                        if (!selectedRecording.validationSummary.isNullOrBlank()) {
                            Text(
                                text = selectedRecording.validationSummary,
                                color = DriftColors.BlueInk,
                                fontSize = 11.sp
                            )
                        }
                    }
                    Row {
                        IconButton(
                            onClick = { onShareText(selectedRecording, segments) },
                            enabled = segments.isNotEmpty()
                        ) {
                            Icon(Icons.Default.Share, contentDescription = "Share Text", tint = DriftColors.InkBlack)
                        }
                        IconButton(
                            onClick = { onExportCsv(selectedRecording, segments) },
                            enabled = segments.isNotEmpty()
                        ) {
                            Icon(Icons.Default.TableChart, contentDescription = "Export CSV", tint = DriftColors.InkBlack)
                        }
                    }
                }

                if (!selectedRecording.audioDeleted) {
                    Spacer(Modifier.height(6.dp))
                    MinimalWaveformScrubber(
                        progress = if (playback.durationMs > 0) {
                            (playback.positionMs.toFloat() / playback.durationMs).coerceIn(0f, 1f)
                        } else 0f,
                        seed = selectedRecording.id.hashCode(),
                        onScrubFraction = { frac -> onSeek((frac * playback.durationMs).toLong()) },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(36.dp)
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            IconButton(
                                onClick = { onSeek((playback.positionMs - 10_000L).coerceAtLeast(0L)) },
                                modifier = Modifier.size(32.dp)
                            ) {
                                Icon(Icons.Default.SkipPrevious, contentDescription = "Back 10s", tint = DriftColors.InkBlack)
                            }
                            IconButton(
                                onClick = onTogglePlay,
                                modifier = Modifier.size(34.dp)
                            ) {
                                Icon(
                                    imageVector = if (playback.isPlaying) Icons.Default.Pause else Icons.Default.PlayArrow,
                                    contentDescription = "Play/Pause",
                                    tint = DriftColors.InkBlack
                                )
                            }
                            IconButton(
                                onClick = { onSeek(playback.positionMs + 10_000L) },
                                modifier = Modifier.size(32.dp)
                            ) {
                                Icon(Icons.Default.SkipNext, contentDescription = "Forward 10s", tint = DriftColors.InkBlack)
                            }
                        }

                        Text(
                            text = "${formatMs(playback.positionMs)} / ${formatMs(playback.durationMs)}",
                            color = DriftColors.InkBlack.copy(alpha = 0.6f),
                            fontFamily = FontFamily.Monospace,
                            fontSize = 11.sp
                        )
                    }

                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 6.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        val isBusy = selectedRecording.transcriptionStatus == TranscriptionStatus.TRANSCRIBING
                        Button(
                            onClick = { onTranscribeRecording(selectedRecording) },
                            enabled = !isBusy,
                            colors = ButtonDefaults.buttonColors(
                                containerColor = DriftColors.InkBlack,
                                contentColor = DriftColors.CanvasWhite
                            ),
                            shape = RoundedCornerShape(20.dp),
                            modifier = Modifier
                                .weight(1f)
                                .height(38.dp)
                        ) {
                            Text(
                                text = when {
                                    isBusy -> "TRANSCRIBING..."
                                    segments.isNotEmpty() -> "RE-TRANSCRIBE"
                                    else -> "TRANSCRIBE FILE"
                                },
                                fontSize = 11.sp,
                                fontWeight = FontWeight.SemiBold,
                                letterSpacing = 0.8.sp
                            )
                        }

                        if (segments.isNotEmpty() && !isBusy) {
                            OutlinedButton(
                                onClick = { confirmAudioDelete = selectedRecording },
                                border = BorderStroke(1.dp, DriftColors.Hairline),
                                shape = RoundedCornerShape(20.dp),
                                modifier = Modifier.height(38.dp)
                            ) {
                                Text(
                                    text = "DELETE AUDIO",
                                    color = DriftColors.InkBlack,
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.Medium
                                )
                            }
                        }
                    }
                } else {
                    Surface(
                        color = DriftColors.IceWash,
                        shape = RoundedCornerShape(8.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 6.dp)
                    ) {
                        Text(
                            text = "Audio removed (${formatBytes(selectedRecording.audioBytesFreed)} freed) · Transcript preserved · Tap any speaker to rename",
                            color = DriftColors.InkBlack,
                            fontSize = 11.sp,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)
                        )
                    }
                }

                val activeIndex = segments.indexOfLast { it.timestampMs <= playback.positionMs }
                val clockFmt = remember { SimpleDateFormat("HH:mm:ss", Locale.US) }

                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    itemsIndexed(segments, key = { _, seg -> seg.id }) { idx, seg ->
                        val isHighlighted = !selectedRecording.audioDeleted &&
                            idx == activeIndex &&
                            playback.activeRecordingId == selectedRecording.id
                        val wallMs = if (seg.wallClockMs > 0L) seg.wallClockMs else (selectedRecording.createdAtMs + seg.timestampMs)

                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .background(
                                    color = if (isHighlighted) DriftColors.IceWash else DriftColors.CanvasWhite,
                                    shape = RoundedCornerShape(6.dp)
                                )
                                .clickable(enabled = !selectedRecording.audioDeleted) { onSeek(seg.timestampMs) }
                                .padding(horizontal = 10.dp, vertical = 8.dp)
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
                                        fontSize = 11.sp,
                                        fontWeight = FontWeight.Bold,
                                        letterSpacing = 0.7.sp,
                                        modifier = Modifier.clickable {
                                            renameInput = seg.speakerLabel
                                            renameTarget = selectedRecording.id to seg.speakerLabel
                                        }
                                    )
                                    if (seg.isOverlapping) {
                                        Surface(
                                            color = DriftColors.IceWash,
                                            shape = CircleShape
                                        ) {
                                            Text(
                                                text = "OVERLAP · ISOLATED",
                                                color = DriftColors.BlueInk,
                                                fontSize = 9.sp,
                                                fontWeight = FontWeight.SemiBold,
                                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                                            )
                                        }
                                    }
                                }
                                Text(
                                    text = clockFmt.format(Date(wallMs)),
                                    color = DriftColors.InkBlack.copy(alpha = 0.45f),
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = 10.sp
                                )
                            }
                            Spacer(Modifier.height(3.dp))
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

private fun statusBadge(item: RecordingEntity): String = when (item.transcriptionStatus) {
    TranscriptionStatus.PENDING_CHARGE -> "AUDIO SAVED · READY TO TRANSCRIBE"
    TranscriptionStatus.TRANSCRIBING -> "DIARIZING & TRANSCRIBING..."
    TranscriptionStatus.NEEDS_REVIEW -> "NEEDS REVIEW · AUDIO KEPT"
    TranscriptionStatus.VERIFIED -> if (item.audioDeleted) {
        "VERIFIED · TEXT ONLY (${formatBytes(item.audioBytesFreed)} FREED)"
    } else {
        "VERIFIED · AUDIO KEPT"
    }
    else -> "RECORDING"
}

private fun formatBytes(bytes: Long): String {
    if (bytes < 1024L * 1024L) return "${(bytes / 1024L).coerceAtLeast(1L)} KB"
    return "%.1f MB".format(bytes / (1024.0 * 1024.0))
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

private fun formatMs(ms: Long): String {
    val totalSec = (ms / 1000L).coerceAtLeast(0L)
    return "%02d:%02d".format(totalSec / 60, totalSec % 60)
}
