package com.drift.recorder.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.drift.recorder.audio.CaptureState
import kotlin.math.PI
import kotlin.math.sin

object DriftColors {
    val CanvasWhite = Color(0xFFFFFFFF)
    val InkBlack = Color(0xFF0A0A0A)
    val IceWash = Color(0xFFDFF0FF)
    val AcousticBlue = Color(0xFF7CC4FA)
    val BlueInk = Color(0xFF2B6CB0)
    val Hairline = Color(0xFFE6E6E6)
}

@Composable
fun CaptureScreen(
    state: CaptureState,
    modelsReady: Boolean,
    isPreparingModels: Boolean,
    modelStatusText: String?,
    modelProgress: Float,
    useHeavyAsrModel: Boolean,
    heavyModelReady: Boolean,
    lowRamForHeavy: Boolean,
    isDownloadingHeavy: Boolean,
    heavyProgress: Float,
    heavyStatusText: String?,
    onPrepareStandardModels: () -> Unit,
    onSelectHeavyModel: (Boolean) -> Unit,
    onDownloadHeavyModel: () -> Unit,
    onRemoveHeavyModel: () -> Unit,
    onStartOrTogglePause: () -> Unit,
    onFinishSession: () -> Unit
) {
    val listState = rememberLazyListState()
    var showModelHelp by remember { mutableStateOf(false) }

    LaunchedEffect(state.chunks.size) {
        if (state.chunks.isNotEmpty()) {
            listState.animateScrollToItem(state.chunks.lastIndex)
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(DriftColors.CanvasWhite)
            .padding(horizontal = 28.dp, vertical = 18.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        // Minimalist homepage STD / HEAVY model switcher & Heavy model notice (hidden during active capture)
        AnimatedVisibility(visible = !state.hasActiveSession) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 8.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = "MODEL",
                            color = DriftColors.InkBlack,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold,
                            letterSpacing = 1.4.sp
                        )
                        Spacer(Modifier.width(6.dp))
                        Box(
                            modifier = Modifier
                                .size(18.dp)
                                .background(
                                    color = if (showModelHelp) DriftColors.BlueInk else DriftColors.IceWash,
                                    shape = CircleShape
                                )
                                .clickable { showModelHelp = !showModelHelp },
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = "?",
                                color = if (showModelHelp) DriftColors.CanvasWhite else DriftColors.BlueInk,
                                fontSize = 10.sp,
                                fontWeight = FontWeight.Bold
                            )
                        }
                    }

                    // Minimal segmented STD | HEAVY toggle pill
                    Surface(
                        color = DriftColors.IceWash.copy(alpha = 0.7f),
                        shape = CircleShape
                    ) {
                        Row(
                            modifier = Modifier.padding(2.dp),
                            horizontalArrangement = Arrangement.spacedBy(2.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            listOf(false to "STD", true to "HEAVY").forEach { (heavy, label) ->
                                val selected = useHeavyAsrModel == heavy
                                Surface(
                                    color = if (selected) DriftColors.InkBlack else Color.Transparent,
                                    shape = CircleShape,
                                    modifier = Modifier.clickable { onSelectHeavyModel(heavy) }
                                ) {
                                    Text(
                                        text = label,
                                        color = if (selected) DriftColors.CanvasWhite else DriftColors.BlueInk,
                                        fontSize = 11.sp,
                                        fontWeight = FontWeight.Bold,
                                        letterSpacing = 0.6.sp,
                                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 5.dp)
                                    )
                                }
                            }
                        }
                    }
                }

                AnimatedVisibility(visible = showModelHelp) {
                    Surface(
                        color = DriftColors.IceWash.copy(alpha = 0.7f),
                        shape = RoundedCornerShape(8.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 6.dp)
                    ) {
                        Text(
                            text = "STD is built into Drift and ready offline (~800 MB RAM). HEAVY uses full-precision Parakeet FP16 (~1.2 GB download, >1 GB RAM) for maximum transcription accuracy.",
                            color = DriftColors.InkBlack.copy(alpha = 0.8f),
                            fontSize = 12.sp,
                            lineHeight = 17.sp,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)
                        )
                    }
                }

                // Contextual 1-line Heavy model notice / download / remove strip
                Spacer(Modifier.height(6.dp))
                when {
                    !useHeavyAsrModel && !heavyModelReady -> {
                        Text(
                            text = "Heavy model (>1 GB RAM) available for higher accuracy · switch to HEAVY",
                            color = DriftColors.InkBlack.copy(alpha = 0.48f),
                            fontSize = 11.sp,
                            modifier = Modifier.clickable { onSelectHeavyModel(true) }
                        )
                    }
                    useHeavyAsrModel && !heavyModelReady -> {
                        if (isDownloadingHeavy) {
                            Text(
                                text = heavyStatusText ?: "Downloading Heavy FP16 model...",
                                color = DriftColors.BlueInk,
                                fontSize = 11.sp
                            )
                            Spacer(Modifier.height(4.dp))
                            LinearProgressIndicator(
                                progress = { heavyProgress },
                                color = DriftColors.BlueInk,
                                trackColor = DriftColors.IceWash,
                                modifier = Modifier.fillMaxWidth()
                            )
                        } else {
                            if (lowRamForHeavy) {
                                Text(
                                    text = "Phone RAM is tight for FP16 — auto-falls back to STD if needed.",
                                    color = DriftColors.BlueInk,
                                    fontSize = 11.sp,
                                    modifier = Modifier.padding(bottom = 4.dp)
                                )
                            }
                            if (!heavyStatusText.isNullOrBlank()) {
                                Text(
                                    text = heavyStatusText,
                                    color = DriftColors.BlueInk,
                                    fontSize = 11.sp,
                                    modifier = Modifier.padding(bottom = 4.dp)
                                )
                            }
                            OutlinedButton(
                                onClick = onDownloadHeavyModel,
                                border = BorderStroke(1.dp, DriftColors.InkBlack),
                                shape = RoundedCornerShape(20.dp),
                                contentPadding = PaddingValues(horizontal = 14.dp, vertical = 0.dp),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(36.dp)
                            ) {
                                Text(
                                    text = "DOWNLOAD HEAVY MODEL (~1.2 GB)",
                                    color = DriftColors.InkBlack,
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    letterSpacing = 0.8.sp
                                )
                            }
                        }
                    }
                    heavyModelReady -> {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = if (useHeavyAsrModel) "Heavy FP16 active" else "Standard active · Heavy ready",
                                color = DriftColors.InkBlack.copy(alpha = 0.55f),
                                fontSize = 11.sp
                            )
                            Text(
                                text = "REMOVE HEAVY",
                                color = DriftColors.BlueInk,
                                fontSize = 10.sp,
                                fontWeight = FontWeight.SemiBold,
                                letterSpacing = 0.6.sp,
                                modifier = Modifier.clickable(enabled = !isDownloadingHeavy) {
                                    onRemoveHeavyModel()
                                }
                            )
                        }
                    }
                }
            }
        }

        Spacer(Modifier.height(14.dp))

        Text(
            text = formatElapsed(state.elapsedMs),
            color = DriftColors.InkBlack,
            fontSize = 52.sp,
            fontFamily = FontFamily.Monospace,
            fontWeight = FontWeight.Light,
            letterSpacing = (-1.5).sp
        )

        if (state.hasActiveSession && (state.isPausedByUser || state.isPausedByFocus)) {
            Spacer(Modifier.height(6.dp))
            Text(
                text = "PAUSED",
                color = DriftColors.BlueInk,
                fontSize = 11.sp,
                letterSpacing = 1.6.sp,
                fontWeight = FontWeight.SemiBold
            )
        }

        Spacer(Modifier.height(20.dp))

        AcousticHorizonWave(
            amplitude = state.rmsAmplitude,
            isActive = state.isRecording && !state.isPausedByUser && !state.isPausedByFocus,
            modifier = Modifier
                .fillMaxWidth()
                .height(180.dp)
        )

        if (!modelsReady) {
            Spacer(Modifier.height(12.dp))
            Surface(
                color = DriftColors.IceWash,
                shape = RoundedCornerShape(10.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(14.dp)) {
                    Text(
                        text = modelStatusText ?: "Preparing built-in Standard model...",
                        color = DriftColors.InkBlack,
                        fontSize = 13.sp,
                        lineHeight = 18.sp
                    )
                    if (isPreparingModels) {
                        Spacer(Modifier.height(8.dp))
                        LinearProgressIndicator(
                            progress = { modelProgress },
                            color = DriftColors.BlueInk,
                            trackColor = DriftColors.CanvasWhite,
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                }
            }
        } else if (!state.statusNote.isNullOrBlank()) {
            Spacer(Modifier.height(8.dp))
            Text(
                text = state.statusNote,
                color = DriftColors.BlueInk,
                fontSize = 12.sp
            )
        }

        if (state.chunks.isNotEmpty()) {
            Spacer(Modifier.height(16.dp))
            HorizontalDivider(color = DriftColors.Hairline, thickness = 1.dp)
            LazyColumn(
                state = listState,
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .padding(vertical = 16.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                items(state.chunks) { chunk ->
                    Column(modifier = Modifier.fillMaxWidth()) {
                        Text(
                            text = chunk.speakerLabel.uppercase(),
                            color = DriftColors.BlueInk,
                            fontSize = 10.sp,
                            fontWeight = FontWeight.Bold,
                            letterSpacing = 0.9.sp
                        )
                        Spacer(Modifier.height(2.dp))
                        Text(
                            text = chunk.originalText,
                            color = DriftColors.InkBlack,
                            fontSize = 15.sp,
                            lineHeight = 22.sp
                        )
                    }
                }
            }
        } else {
            Spacer(Modifier.weight(1f))
        }

        if (!state.hasActiveSession) {
            Button(
                onClick = { if (!modelsReady && !isPreparingModels) onPrepareStandardModels() else onStartOrTogglePause() },
                enabled = !isPreparingModels,
                colors = ButtonDefaults.buttonColors(
                    containerColor = DriftColors.InkBlack,
                    contentColor = DriftColors.CanvasWhite
                ),
                shape = RoundedCornerShape(32.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(56.dp)
            ) {
                Box(
                    modifier = Modifier
                        .size(8.dp)
                        .background(color = DriftColors.AcousticBlue, shape = CircleShape)
                )
                Spacer(Modifier.width(10.dp))
                Text(
                    text = when {
                        isPreparingModels -> "PREPARING..."
                        !modelsReady -> "RETRY SETUP"
                        else -> "RECORD"
                    },
                    fontSize = 13.sp,
                    letterSpacing = 1.6.sp,
                    fontWeight = FontWeight.SemiBold
                )
            }
        } else {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Button(
                    onClick = onStartOrTogglePause,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = if (state.isPausedByUser) DriftColors.InkBlack else DriftColors.IceWash,
                        contentColor = if (state.isPausedByUser) DriftColors.CanvasWhite else DriftColors.InkBlack
                    ),
                    shape = RoundedCornerShape(32.dp),
                    modifier = Modifier
                        .weight(1f)
                        .height(54.dp)
                ) {
                    Text(
                        text = if (state.isPausedByUser) "RESUME" else "PAUSE",
                        fontSize = 13.sp,
                        letterSpacing = 1.4.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                }

                OutlinedButton(
                    onClick = onFinishSession,
                    border = BorderStroke(1.2.dp, DriftColors.InkBlack),
                    shape = RoundedCornerShape(32.dp),
                    modifier = Modifier
                        .weight(1f)
                        .height(54.dp)
                ) {
                    Text(
                        text = "SAVE",
                        color = DriftColors.InkBlack,
                        fontSize = 13.sp,
                        letterSpacing = 1.4.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                }
            }
        }
    }
}

@Composable
fun AcousticHorizonWave(
    amplitude: Float,
    isActive: Boolean,
    modifier: Modifier = Modifier
) {
    val smoothedAmp by animateFloatAsState(
        targetValue = if (isActive) amplitude.coerceIn(0.02f, 1f) else 0f,
        animationSpec = tween(durationMillis = 90),
        label = "rms"
    )

    var phase by remember { mutableFloatStateOf(0f) }
    LaunchedEffect(isActive) {
        while (isActive) {
            withFrameNanos { phase += 0.14f }
        }
    }

    Canvas(modifier = modifier) {
        val midY = size.height / 2f
        val center = Offset(size.width / 2f, midY)

        val baseRadius = 26.dp.toPx()
        for (ring in 1..3) {
            drawCircle(
                color = DriftColors.IceWash.copy(alpha = (0.75f / ring)),
                radius = baseRadius + (ring * 24.dp.toPx() * (0.4f + smoothedAmp)),
                center = center
            )
        }

        drawCircle(
            color = DriftColors.AcousticBlue.copy(alpha = 0.45f + smoothedAmp * 0.4f),
            radius = baseRadius * (0.75f + smoothedAmp * 0.25f),
            center = center
        )

        for (layer in 0..2) {
            val path = Path()
            val maxWaveHeight = size.height * 0.34f * smoothedAmp * (1f - layer * 0.22f)
            val freq = 2.5f + layer * 0.8f
            val steps = 120

            for (i in 0..steps) {
                val fraction = i / steps.toFloat()
                val x = fraction * size.width
                val envelope = sin(fraction * PI).toFloat()
                val y = midY + sin((fraction * freq * 2 * PI) + phase + layer).toFloat() * maxWaveHeight * envelope
                if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
            }

            drawPath(
                path = path,
                color = DriftColors.AcousticBlue.copy(alpha = 0.9f - layer * 0.28f),
                style = Stroke(width = (2.2f - layer * 0.5f).dp.toPx(), cap = StrokeCap.Round)
            )
        }
    }
}

private fun formatElapsed(ms: Long): String {
    val totalSec = (ms / 1000L).coerceAtLeast(0L)
    val mins = totalSec / 60
    val secs = totalSec % 60
    return "%02d:%02d".format(mins, secs)
}
