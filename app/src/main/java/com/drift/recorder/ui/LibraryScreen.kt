package com.drift.recorder.ui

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
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material.icons.filled.SkipPrevious
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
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
    onTogglePlay: () -> Unit,
    onSeek: (Long) -> Unit
) {
    var showSearch by remember { mutableStateOf(false) }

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
                placeholder = { Text("Search transcripts...", fontSize = 14.sp) },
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
                .weight(0.42f)
        ) {
            items(recordings, key = { it.id }) { item ->
                val isSelected = selectedRecording?.id == item.id
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { onSelectRecording(item) }
                        .padding(vertical = 14.dp),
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
                    Text(
                        text = item.title,
                        color = DriftColors.InkBlack,
                        fontSize = 15.sp,
                        fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal,
                        modifier = Modifier.weight(1f)
                    )
                    Text(
                        text = formatMs(item.durationMs),
                        color = DriftColors.InkBlack.copy(alpha = 0.65f),
                        fontFamily = FontFamily.Monospace,
                        fontSize = 13.sp
                    )
                    Spacer(Modifier.width(6.dp))
                    IconButton(
                        onClick = { onDeleteRecording(item) },
                        modifier = Modifier.size(28.dp)
                    ) {
                        Icon(
                            Icons.Default.DeleteOutline,
                            contentDescription = "Delete",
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
                    .weight(0.58f),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = "Select a recording to play & search",
                    color = DriftColors.InkBlack.copy(alpha = 0.5f),
                    fontSize = 14.sp
                )
            }
        } else {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(0.58f)
                    .padding(top = 14.dp)
            ) {
                Text(
                    text = selectedRecording.title,
                    color = DriftColors.InkBlack,
                    fontSize = 17.sp,
                    fontWeight = FontWeight.SemiBold
                )

                Spacer(Modifier.height(10.dp))

                MinimalWaveformScrubber(
                    progress = if (playback.durationMs > 0) {
                        (playback.positionMs.toFloat() / playback.durationMs).coerceIn(0f, 1f)
                    } else 0f,
                    seed = selectedRecording.id.hashCode(),
                    onScrubFraction = { frac -> onSeek((frac * playback.durationMs).toLong()) },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(44.dp)
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End
                ) {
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
                        .padding(vertical = 4.dp),
                    horizontalArrangement = Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    IconButton(onClick = { onSeek((playback.positionMs - 10_000L).coerceAtLeast(0L)) }) {
                        Icon(Icons.Default.SkipPrevious, contentDescription = "Back 10s", tint = DriftColors.InkBlack)
                    }
                    Spacer(Modifier.width(12.dp))
                    IconButton(onClick = onTogglePlay) {
                        Icon(
                            imageVector = if (playback.isPlaying) Icons.Default.Pause else Icons.Default.PlayArrow,
                            contentDescription = "Play/Pause",
                            tint = DriftColors.InkBlack,
                            modifier = Modifier.size(32.dp)
                        )
                    }
                    Spacer(Modifier.width(12.dp))
                    IconButton(onClick = { onSeek(playback.positionMs + 10_000L) }) {
                        Icon(Icons.Default.SkipNext, contentDescription = "Forward 10s", tint = DriftColors.InkBlack)
                    }
                }

                val activeIndex = segments.indexOfLast { it.timestampMs <= playback.positionMs }

                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    itemsIndexed(segments, key = { _, seg -> seg.id }) { idx, seg ->
                        val isHighlighted = idx == activeIndex && playback.activeRecordingId == selectedRecording.id

                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .background(
                                    color = if (isHighlighted) DriftColors.IceWash else DriftColors.CanvasWhite,
                                    shape = RoundedCornerShape(6.dp)
                                )
                                .clickable { onSeek(seg.timestampMs) }
                                .padding(horizontal = 10.dp, vertical = 8.dp)
                        ) {
                            Text(
                                text = seg.originalText,
                                color = DriftColors.InkBlack,
                                fontSize = 14.sp,
                                lineHeight = 20.sp
                            )
                            if (!seg.translatedText.isNullOrBlank()) {
                                Spacer(Modifier.height(2.dp))
                                Text(
                                    text = seg.translatedText,
                                    color = DriftColors.BlueInk,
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
