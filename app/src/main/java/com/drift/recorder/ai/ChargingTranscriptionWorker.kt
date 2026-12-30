package com.drift.recorder.ai

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.drift.recorder.audio.CaptureService
import com.drift.recorder.data.DriftDatabase
import com.drift.recorder.data.DriftLog
import com.drift.recorder.data.DriftSettings
import com.drift.recorder.data.DriftSettingsStore
import com.drift.recorder.data.RecordingEntity
import com.drift.recorder.data.SegmentEntity
import com.drift.recorder.data.SyncStatus
import com.drift.recorder.data.TranscriptionStatus
import com.drift.recorder.security.CryptoAudioStore
import com.drift.recorder.security.TranscriptionCheckpoint
import com.drift.recorder.sync.SyncCoordinator
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.InputStream
import java.util.concurrent.TimeUnit

/**
 * Resilient, resumable background transcription worker supporting both:
 * - Automatic queue execution after recording finishes (respecting charging / Wi-Fi settings)
 * - Single-recording transcription or re-transcription triggered from the Library tab
 *
 * Processes long recordings (7 min -> 2+ hours) in memory-safe 3-minute windows (~11 MB audio
 * buffer reused in place) with:
 * - Automatic long-turn splitting (<=18s) so Parakeet TDT's Conformer never OOMs or hangs
 * - Cross-window speaker embedding alignment so Speaker 1/2/3 stay consistent across windows
 * - Atomic window-level checkpointing so interruptions resume seamlessly instead of restarting
 * - Live progress updates via [TranscriptionProgressTracker] and foreground notification
 * - Automatic on-device summarization immediately upon completion
 */
class ChargingTranscriptionWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result = workerMutex.withLock {
        val modelManager = ModelManager.get(applicationContext)
        // Never collide with an active Standard/Heavy model download or removal
        if (modelManager.isBusy) {
            DriftLog.w(LOG_CAT, "Worker deferred: model transfer in progress (${modelManager.state.value.transferKind})")
            return@withLock Result.retry()
        }

        val downloader = modelManager.downloader
        if (!downloader.areModelsReady()) {
            DriftLog.w(LOG_CAT, "Worker deferred: standard models not ready")
            return@withLock Result.retry()
        }

        val db = DriftDatabase.get(applicationContext)
        val dao = db.dao()
        val cryptoStore = CryptoAudioStore.get(applicationContext)

        val targetId = inputData.getString(KEY_RECORDING_ID)
        val forceRestart = inputData.getBoolean(KEY_FORCE_RESTART, false)
        val diarizer = ConversationDiarizer(downloader.modelsDir, applicationContext.cacheDir)
        val processedIds = mutableSetOf<String>()
        var currentRecordingId: String? = null
        val wakeLock = acquireTranscriptionWakeLock()

        DriftLog.i(LOG_CAT, "Worker started: target=${DriftLog.shortId(targetId)} forceRestart=$forceRestart attempt=$runAttemptCount")

        var shouldTriggerSync = false
        val workResult: Result = AiPipelineGate.withExclusiveAiStage {
            try {
                while (!isStopped && !modelManager.isBusy) {
                    val settings = DriftSettingsStore.get(applicationContext).current
                    val targets: List<RecordingEntity> = if (!targetId.isNullOrBlank()) {
                        if (targetId in processedIds) emptyList()
                        else listOfNotNull(dao.getRecordingById(targetId))
                    } else {
                        dao.getPendingTranscriptions().filterNot { it.id in processedIds }
                    }

                    if (targets.isEmpty()) break

                    runCatching {
                        setForeground(
                            buildForegroundInfo(
                                if (targets.size == 1) "Transcribing ${targets[0].title}..."
                                else "Preparing local transcription (${targets.size} queued)..."
                            )
                        )
                    }.onFailure { err ->
                        DriftLog.w(LOG_CAT, "setForeground unavailable (running without FGS)", err)
                    }

                    targets.forEachIndexed { idx, rec ->
                        if (isStopped || modelManager.isBusy) {
                            DriftLog.w(LOG_CAT, "Worker paused before rec=${DriftLog.shortId(rec.id)} isStopped=$isStopped modelBusy=${modelManager.isBusy}")
                            TranscriptionProgressTracker.onFinish()
                            return@withExclusiveAiStage Result.retry()
                        }
                        processedIds += rec.id
                        val recStartMs = System.currentTimeMillis()
                        val rid = DriftLog.shortId(rec.id)

                        if (!cryptoStore.hasAudioFile(rec.id)) {
                            DriftLog.w(LOG_CAT, "rec=$rid missing encrypted audio file; marking NEEDS_REVIEW")
                            cryptoStore.deleteTranscriptionCheckpoint(rec.id)
                            dao.updateTranscriptionResult(
                                id = rec.id,
                                status = TranscriptionStatus.NEEDS_REVIEW,
                                summary = "Audio file missing before transcription",
                                audioDeleted = true,
                                audioBytesFreed = 0L,
                                syncStatus = SyncStatus.NOT_SYNCED
                            )
                            return@forEachIndexed
                        }

                        currentRecordingId = rec.id
                        val totalPcmBytes = cryptoStore.getDecryptedPcmByteSize(rec.id)
                        val totalExpectedSamples = (totalPcmBytes / 2L).coerceAtLeast(0L)
                        val totalWindows = computeWindowCount(totalExpectedSamples, WINDOW_MAX_SAMPLES)
                        DriftLog.i(
                            LOG_CAT,
                            "rec=$rid start pcmBytes=$totalPcmBytes durSec=${totalExpectedSamples / SAMPLE_RATE} windows=$totalWindows heavyPref=${settings.useHeavyAsrModel}"
                        )

                        TranscriptionProgressTracker.onStart(rec.id, rec.title, totalWindows)
                        dao.updateStatus(rec.id, TranscriptionStatus.TRANSCRIBING)
                        runCatching {
                            setForeground(
                                buildForegroundInfo(
                                    "Transcribing ${idx + 1}/${targets.size}: ${rec.title}"
                                )
                            )
                        }

                        val timeline = cryptoStore.readTimelineIndex(rec.id)
                        val shouldRestartFresh = forceRestart && rec.id == targetId
                        // Stage 1: Transcribe & diarize (releases all ONNX models before returning)
                        val runOutcome = processEncryptedRecordingWithCheckpoints(
                            recording = rec,
                            totalExpectedSamples = totalExpectedSamples,
                            totalWindows = totalWindows,
                            forceFreshStart = shouldRestartFresh,
                            timeline = timeline,
                            cryptoStore = cryptoStore,
                            dao = dao,
                            diarizer = diarizer,
                            downloader = downloader,
                            settings = settings,
                            wakeLock = wakeLock,
                            modelManager = modelManager
                        )

                        if (!runOutcome.completedFully || isStopped || modelManager.isBusy) {
                            // Completed windows are already checkpointed in Room + .ckpt; mark resumable
                            val progressNote = if (runOutcome.processedSamples > 0L && totalExpectedSamples > 0L) {
                                val doneMs = (runOutcome.processedSamples * 1000L) / SAMPLE_RATE
                                val totalMs = (totalExpectedSamples * 1000L) / SAMPLE_RATE
                                "Paused at ${formatMinSec(doneMs)} / ${formatMinSec(totalMs)} — will resume"
                            } else {
                                rec.validationSummary
                            }
                            DriftLog.w(
                                LOG_CAT,
                                "rec=$rid interrupted processedSamples=${runOutcome.processedSamples}/$totalExpectedSamples isStopped=$isStopped modelBusy=${modelManager.isBusy}"
                            )
                            dao.updateStatusWithSummary(rec.id, TranscriptionStatus.PENDING_CHARGE, progressNote)
                            TranscriptionProgressTracker.onFinish(rec.id)
                            currentRecordingId = null
                            return@withExclusiveAiStage Result.retry()
                        }

                        // All ASR windows complete & native ONNX sessions released -> clear checkpoint
                        cryptoStore.deleteTranscriptionCheckpoint(rec.id)

                        val persisted = dao.getSegmentsOnce(rec.id)
                        if (runOutcome.processedSamples == 0L) {
                            DriftLog.i(LOG_CAT, "rec=$rid had 0 audio samples; marked VERIFIED")
                            dao.updateTranscriptionResult(
                                id = rec.id,
                                status = TranscriptionStatus.VERIFIED,
                                summary = "No speech audio captured",
                                audioDeleted = false,
                                audioBytesFreed = 0L,
                                syncStatus = SyncStatus.NOT_SYNCED
                            )
                            TranscriptionProgressTracker.onFinish(rec.id)
                            currentRecordingId = null
                            return@forEachIndexed
                        }

                        val effectiveSpeechMs = if (rec.speechDurationMs > 0L) {
                            rec.speechDurationMs
                        } else {
                            (runOutcome.processedSamples * 1000L) / SAMPLE_RATE
                        }
                        val validation = TranscriptValidator.validate(persisted, effectiveSpeechMs)

                        // Stage 2: Summarization starts ONLY AFTER Stage 1 ASR is 100% done and
                        // native speech models are released so ASR + LLM never overlap in RAM.
                        if (settings.autoSummarizeAfterTranscript && persisted.isNotEmpty() && !isStopped && !modelManager.isBusy) {
                            System.gc()
                            refreshWakeLock(wakeLock)
                            SummarizationProgressTracker.onStart(rec.id, "Preparing AI summary...")
                            TranscriptionProgressTracker.onProgress(
                                recordingId = rec.id,
                                stage = "Stage 2/2 · Summarizing locally...",
                                progress = 0.90f,
                                currentWindow = totalWindows,
                                totalWindows = totalWindows
                            )
                            runCatching {
                                setForeground(buildForegroundInfo("Summarizing locally: ${rec.title}"))
                            }
                            val sumStartMs = System.currentTimeMillis()
                            try {
                                runCatching {
                                    val summaryResult = LocalLlmSummarizer.summarizeBestAvailable(
                                        context = applicationContext,
                                        recording = rec,
                                        segments = persisted,
                                        settings = settings,
                                        onProgress = { stage, frac ->
                                            SummarizationProgressTracker.onProgress(rec.id, stage, frac)
                                            val combined = 0.90f + frac.coerceIn(0f, 1f) * 0.09f
                                            TranscriptionProgressTracker.onProgress(
                                                recordingId = rec.id,
                                                stage = "Stage 2/2 · $stage",
                                                progress = combined,
                                                currentWindow = totalWindows,
                                                totalWindows = totalWindows
                                            )
                                            updateNotification("${rec.title} · $stage")
                                        },
                                        isCancelled = { isStopped || modelManager.isBusy }
                                    )
                                    dao.upsertSummary(summaryResult.summary)
                                    dao.deleteActionItemsForRecording(rec.id)
                                    if (summaryResult.actionItems.isNotEmpty()) {
                                        dao.insertActionItems(summaryResult.actionItems)
                                    }
                                    DriftLog.i(
                                        LOG_CAT,
                                        "rec=$rid summarized engine=${summaryResult.summary.engineLabel} points=${summaryResult.keyPoints.size} decisions=${summaryResult.decisions.size} actions=${summaryResult.actionItems.size} in ${System.currentTimeMillis() - sumStartMs}ms"
                                    )
                                }.onFailure { err ->
                                    DriftLog.w(LOG_CAT, "rec=$rid local summarization failed", err)
                                }
                            } finally {
                                SummarizationProgressTracker.onFinish(rec.id)
                                System.gc()
                            }
                        }

                        if (validation.isValid) {
                            val freedBytes = if (settings.autoDeleteAudioAfterValidation) {
                                cryptoStore.deleteRecording(rec.id)
                            } else {
                                0L
                            }
                            val overlapCount = persisted.count { it.isOverlapping }
                            val summaryWithOverlap = if (overlapCount > 0) {
                                "${validation.summary} · $overlapCount overlap${if (overlapCount == 1) "" else "s"} isolated"
                            } else {
                                validation.summary
                            }
                            // Mark PENDING_SYNC only after BOTH transcription & summary have completed
                            dao.updateTranscriptionResult(
                                id = rec.id,
                                status = TranscriptionStatus.VERIFIED,
                                summary = summaryWithOverlap,
                                audioDeleted = freedBytes > 0L,
                                audioBytesFreed = freedBytes,
                                syncStatus = SyncStatus.PENDING_SYNC
                            )
                            shouldTriggerSync = true
                            DriftLog.i(
                                LOG_CAT,
                                "rec=$rid VERIFIED segs=${persisted.size} overlaps=$overlapCount totalElapsedMs=${System.currentTimeMillis() - recStartMs}"
                            )
                        } else {
                            dao.updateTranscriptionResult(
                                id = rec.id,
                                status = TranscriptionStatus.NEEDS_REVIEW,
                                summary = validation.summary,
                                audioDeleted = false,
                                audioBytesFreed = 0L,
                                syncStatus = SyncStatus.NOT_SYNCED
                            )
                            DriftLog.w(
                                LOG_CAT,
                                "rec=$rid NEEDS_REVIEW reason=${validation.failureReason} segs=${persisted.size} totalElapsedMs=${System.currentTimeMillis() - recStartMs}"
                            )
                        }
                        TranscriptionProgressTracker.onFinish(rec.id)
                        currentRecordingId = null
                    }

                    if (!targetId.isNullOrBlank()) break
                }
                Result.success()
            } catch (ce: CancellationException) {
                DriftLog.w(LOG_CAT, "Worker cancelled during rec=${DriftLog.shortId(currentRecordingId)}")
                currentRecordingId?.let { id ->
                    runCatching { dao.updateStatus(id, TranscriptionStatus.PENDING_CHARGE) }
                }
                SummarizationProgressTracker.onFinish()
                TranscriptionProgressTracker.onFinish()
                throw ce
            } catch (err: Throwable) {
                DriftLog.e(LOG_CAT, "Worker failed for rec=${DriftLog.shortId(currentRecordingId)}", err)
                currentRecordingId?.let { id ->
                    val reason = err.message?.take(100)?.let { "Interrupted ($it) — retrying" }
                        ?: "Interrupted — retrying"
                    runCatching { dao.updateStatusWithSummary(id, TranscriptionStatus.PENDING_CHARGE, reason) }
                }
                SummarizationProgressTracker.onFinish()
                TranscriptionProgressTracker.onFinish()
                Result.retry()
            } finally {
                SummarizationProgressTracker.onFinish()
                TranscriptionProgressTracker.onFinish()
                releaseWakeLock(wakeLock)
            }
        }

        // Stage 3: Trigger ONE unified cloud/Drive sync ONLY AFTER the exclusive AI lock has
        // been released and both transcription + summarization have completely finished.
        if (workResult == Result.success()) {
            val finalSettings = DriftSettingsStore.get(applicationContext).current
            if (shouldTriggerSync) {
                DriftLog.i(LOG_CAT, "Stage 3: transcription & summary complete; triggering single cloud/Drive sync")
                SyncCoordinator.triggerAllEnabledSyncs(applicationContext, finalSettings)
            }

            // If we ran a single-recording job, re-enqueue any other pending recordings so nothing is stranded
            if (!targetId.isNullOrBlank() && finalSettings.autoTranscribeAfterCapture && !modelManager.isBusy) {
                val remaining = dao.getPendingTranscriptions()
                if (remaining.isNotEmpty()) {
                    DriftLog.i(LOG_CAT, "Re-scheduling ${remaining.size} remaining pending recording(s)")
                    scheduleQueue(applicationContext, finalSettings, replaceExisting = false)
                }
            }
        }

        return@withLock workResult
    }

    private data class WindowedRunOutcome(
        val completedFully: Boolean,
        val processedSamples: Long
    )

    /**
     * Streams decrypted 16 kHz PCM into a single pre-allocated 3-minute FloatArray buffer
     * (~11 MB peak RAM, zero double-copy) with strict 2-byte PCM alignment carry-over.
     *
     * Persists each completed window's segments to Room + updates the atomic `.ckpt` file so
     * long recordings (7 min -> 2+ hours) stream results live and resume seamlessly if Android
     * stops the worker mid-file.
     */
    private suspend fun processEncryptedRecordingWithCheckpoints(
        recording: RecordingEntity,
        totalExpectedSamples: Long,
        totalWindows: Int,
        forceFreshStart: Boolean,
        timeline: List<Pair<Long, Long>>,
        cryptoStore: CryptoAudioStore,
        dao: com.drift.recorder.data.DriftDao,
        diarizer: ConversationDiarizer,
        downloader: ModelDownloader,
        settings: DriftSettings,
        wakeLock: PowerManager.WakeLock?,
        modelManager: ModelManager
    ): WindowedRunOutcome {
        val existingCheckpoint = if (forceFreshStart) null else cryptoStore.readTranscriptionCheckpoint(recording.id)
        val resumeSamples = existingCheckpoint?.completedSamples
            ?.takeIf { it > 0L && (totalExpectedSamples <= 0L || it < totalExpectedSamples) }
            ?: 0L

        val speakerTracker = LiveSpeakerTracker(expectedSpeakers = settings.expectedSpeakers)
        val rid = DriftLog.shortId(recording.id)
        if (resumeSamples > 0L && existingCheckpoint != null) {
            speakerTracker.restoreClusters(existingCheckpoint.speakerCentroids, existingCheckpoint.speakerCounts)
            DriftLog.i(LOG_CAT, "rec=$rid resuming from checkpoint samples=$resumeSamples (${resumeSamples / SAMPLE_RATE}s) speakers=${speakerTracker.speakerCount()}")
        } else {
            // Fresh start: clear any previous segments & stale checkpoint
            dao.deleteSegmentsForRecording(recording.id)
            cryptoStore.deleteTranscriptionCheckpoint(recording.id)
        }

        val alignAcrossWindows = totalWindows > 1
        val readBuf = ByteArray(16_384)
        // Single reusable float buffer (~11 MB) eliminates ArrayList + merged doubling spike
        val windowBuf = FloatArray(WINDOW_MAX_SAMPLES)
        var totalSamplesProcessed = resumeSamples
        var carryByte: Byte? = null
        var windowIndex = (resumeSamples / WINDOW_MAX_SAMPLES).toInt()

        cryptoStore.openDecryptedInput(recording.id).use { input ->
            if (resumeSamples > 0L) {
                val bytesToSkip = resumeSamples * 2L
                val skippedOk = skipExactly(input, bytesToSkip) { isStopped || modelManager.isBusy }
                if (!skippedOk) {
                    return WindowedRunOutcome(completedFully = false, processedSamples = totalSamplesProcessed)
                }
            }

            var eof = false
            while (!eof) {
                if (isStopped || modelManager.isBusy) {
                    return WindowedRunOutcome(completedFully = false, processedSamples = totalSamplesProcessed)
                }

                // Refresh WakeLock per 3-minute window so multi-hour files never lose CPU
                refreshWakeLock(wakeLock)

                var windowSamples = 0
                while (windowSamples < WINDOW_MAX_SAMPLES) {
                    if (isStopped || modelManager.isBusy) {
                        return WindowedRunOutcome(completedFully = false, processedSamples = totalSamplesProcessed)
                    }
                    val maxBytesToRead = minOf(readBuf.size, (WINDOW_MAX_SAMPLES - windowSamples) * 2)
                    val n = input.read(readBuf, 0, maxBytesToRead)
                    if (n <= 0) {
                        eof = true
                        break
                    }
                    val (floats, nextCarry) = pcmBytesToFloatsAligned(readBuf, n, carryByte)
                    carryByte = nextCarry
                    if (floats.isEmpty()) continue

                    val copyLen = minOf(floats.size, WINDOW_MAX_SAMPLES - windowSamples)
                    floats.copyInto(windowBuf, destinationOffset = windowSamples, startIndex = 0, endIndex = copyLen)
                    windowSamples += copyLen
                }

                if (windowSamples == 0) break

                val currentWinNum = (windowIndex + 1).coerceAtMost(totalWindows)
                val samplesForWindow = if (windowSamples == WINDOW_MAX_SAMPLES) {
                    windowBuf
                } else {
                    windowBuf.copyOf(windowSamples)
                }

                val baseOffsetMs = (totalSamplesProcessed * 1000L) / SAMPLE_RATE
                val allowFp16 = settings.useHeavyAsrModel &&
                    downloader.hasAvailableRamForHeavyModel(applicationContext)

                runCatching {
                    val startPct = ((windowIndex.toFloat() / totalWindows.coerceAtLeast(1)) * 100f).toInt()
                    setForeground(
                        buildForegroundInfo("${recording.title} ($startPct%) · Part $currentWinNum/$totalWindows")
                    )
                }

                var lastNotifMs = 0L
                val (ok, segs) = diarizer.diarizeAndTranscribe(
                    sessionId = recording.id,
                    samples = samplesForWindow,
                    baseAudioOffsetMs = baseOffsetMs,
                    createdAtMs = recording.createdAtMs,
                    timeline = timeline,
                    expectedSpeakers = settings.expectedSpeakers,
                    enableSpeakerId = settings.speakerIdEnabled,
                    isolateOverlappingSpeech = settings.isolateOverlappingSpeech,
                    useHeavyAsrModel = settings.useHeavyAsrModel,
                    hasAvailableRamForHeavy = allowFp16,
                    speakerTracker = speakerTracker,
                    alignSpeakersAcrossWindows = alignAcrossWindows,
                    onProgress = { stage, winFrac ->
                        val overallFrac = (
                            (windowIndex.toFloat() + winFrac.coerceIn(0f, 1f)) /
                                totalWindows.coerceAtLeast(1).toFloat()
                            ).coerceIn(0.02f, 0.96f)
                        val stageLabel = if (totalWindows > 1) {
                            "Part $currentWinNum/$totalWindows · $stage"
                        } else {
                            stage
                        }
                        TranscriptionProgressTracker.onProgress(
                            recordingId = recording.id,
                            stage = stageLabel,
                            progress = overallFrac,
                            currentWindow = currentWinNum,
                            totalWindows = totalWindows
                        )
                        val nowMs = System.currentTimeMillis()
                        if (nowMs - lastNotifMs >= 600L) {
                            lastNotifMs = nowMs
                            val pct = (overallFrac * 100).toInt()
                            updateNotification("${recording.title} ($pct%) · $stageLabel")
                        }
                    },
                    isCancelled = { isStopped || modelManager.isBusy }
                )

                if (!ok) {
                    return WindowedRunOutcome(completedFully = false, processedSamples = totalSamplesProcessed)
                }

                if (segs.isNotEmpty()) {
                    dao.insertSegments(segs)
                }
                totalSamplesProcessed += windowSamples
                windowIndex += 1

                // Atomically persist checkpoint after each completed window
                if (!eof) {
                    val (centroids, counts) = speakerTracker.snapshotClusters()
                    cryptoStore.writeTranscriptionCheckpoint(
                        recording.id,
                        TranscriptionCheckpoint(
                            completedSamples = totalSamplesProcessed,
                            speakerCentroids = centroids,
                            speakerCounts = counts
                        )
                    )
                    DriftLog.i(
                        LOG_CAT,
                        "rec=$rid checkpoint saved part=$currentWinNum/$totalWindows processedSec=${totalSamplesProcessed / SAMPLE_RATE} segsAdded=${segs.size} speakers=${speakerTracker.speakerCount()}"
                    )
                }
            }
        }

        return WindowedRunOutcome(completedFully = true, processedSamples = totalSamplesProcessed)
    }

    private fun skipExactly(input: InputStream, bytesToSkip: Long, isCancelled: () -> Boolean): Boolean {
        var remaining = bytesToSkip
        val discard = ByteArray(16_384)
        while (remaining > 0L) {
            if (isCancelled()) return false
            val toRead = minOf(discard.size.toLong(), remaining).toInt()
            val n = input.read(discard, 0, toRead)
            if (n <= 0) break
            remaining -= n
        }
        return true
    }

    private fun acquireTranscriptionWakeLock(): PowerManager.WakeLock? = runCatching {
        val pm = applicationContext.getSystemService(PowerManager::class.java)
        pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Drift::TranscriptionWakeLock")?.apply {
            setReferenceCounted(false)
            acquire(WAKELOCK_WINDOW_MS)
        }
    }.getOrNull()

    private fun refreshWakeLock(wl: PowerManager.WakeLock?) {
        runCatching { wl?.acquire(WAKELOCK_WINDOW_MS) }
    }

    private fun releaseWakeLock(wl: PowerManager.WakeLock?) {
        runCatching { if (wl?.isHeld == true) wl.release() }
    }

    private fun buildNotification(status: String): android.app.Notification {
        val channelId = "drift_transcribe_channel"
        val nm = applicationContext.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(channelId, "Drift Transcription", NotificationManager.IMPORTANCE_LOW)
        )
        return NotificationCompat.Builder(applicationContext, channelId)
            .setContentTitle("Drift Transcription")
            .setContentText(status)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setOngoing(true)
            .build()
    }

    private fun updateNotification(status: String) {
        runCatching {
            val nm = applicationContext.getSystemService(NotificationManager::class.java)
            nm.notify(102, buildNotification(status))
        }
    }

    private fun buildForegroundInfo(status: String): ForegroundInfo {
        val notification = buildNotification(status)
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ForegroundInfo(102, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            ForegroundInfo(102, notification)
        }
    }

    companion object {
        private const val LOG_CAT = "Transcribe"
        private const val WORK_QUEUE = "drift_transcribe_queue"
        const val KEY_RECORDING_ID = "recording_id"
        const val KEY_FORCE_RESTART = "force_restart"
        const val SAMPLE_RATE = 16_000
        // 3-minute windows keep peak audio RAM ~11 MB and checkpoint every ~3 min of speech
        const val WINDOW_MAX_SAMPLES = 3 * 60 * SAMPLE_RATE
        private const val WAKELOCK_WINDOW_MS = 15 * 60 * 1000L
        private val workerMutex = Mutex()
        private val recoveryMutex = Mutex()

        internal fun computeWindowCount(totalSamples: Long, windowMaxSamples: Int = WINDOW_MAX_SAMPLES): Int {
            if (totalSamples <= 0L || windowMaxSamples <= 0) return 1
            return ((totalSamples + windowMaxSamples - 1L) / windowMaxSamples).toInt().coerceAtLeast(1)
        }

        private fun formatMinSec(ms: Long): String {
            val sec = (ms / 1000L).coerceAtLeast(0L)
            return "%d:%02d".format(sec / 60L, sec % 60L)
        }

        /**
         * Converts little-endian 16-bit PCM bytes into normalized [-1, 1] floats while carrying
         * over any trailing odd byte across InputStream.read() chunk boundaries so 16-bit sample
         * alignment can never drift.
         */
        fun pcmBytesToFloatsAligned(
            bytes: ByteArray,
            length: Int,
            carryByte: Byte?
        ): Pair<FloatArray, Byte?> {
            val safeLen = length.coerceIn(0, bytes.size)
            val totalBytes = safeLen + if (carryByte != null) 1 else 0
            if (totalBytes < 2) {
                val nextCarry = when {
                    carryByte != null -> carryByte
                    safeLen == 1 -> bytes[0]
                    else -> null
                }
                return FloatArray(0) to nextCarry
            }

            val sampleCount = totalBytes / 2
            val floats = FloatArray(sampleCount)
            var srcIdx = 0
            var outIdx = 0

            if (carryByte != null) {
                val lo = carryByte.toInt() and 0xFF
                val hi = bytes[0].toInt()
                val sample = ((hi shl 8) or lo).toShort()
                floats[outIdx++] = sample / 32768f
                srcIdx = 1
            }

            while (outIdx < sampleCount) {
                val lo = bytes[srcIdx].toInt() and 0xFF
                val hi = bytes[srcIdx + 1].toInt()
                val sample = ((hi shl 8) or lo).toShort()
                floats[outIdx++] = sample / 32768f
                srcIdx += 2
            }

            val nextCarry = if (srcIdx < safeLen) bytes[srcIdx] else null
            return floats to nextCarry
        }

        fun buildQueueConstraints(settings: DriftSettings): Constraints =
            Constraints.Builder()
                .setRequiresCharging(settings.transcribeOnlyWhenCharging)
                .setRequiredNetworkType(
                    if (settings.transcribeOnlyOnWifi) NetworkType.UNMETERED else NetworkType.NOT_REQUIRED
                )
                .build()

        /**
         * Recovers any zombie `TRANSCRIBING` or `RECORDING` database rows left behind by an OS
         * process kill / OOM / crash, and re-enqueues transcription when auto-transcribe is ON.
         */
        suspend fun recoverInterruptedSessions(context: Context): Int = recoveryMutex.withLock {
            val appContext = context.applicationContext
            val dao = DriftDatabase.get(appContext).dao()
            val cryptoStore = CryptoAudioStore.get(appContext)
            var recoveredCount = 0

            // 1. Recover orphaned TRANSCRIBING rows if no worker is actively running them
            if (!workerMutex.isLocked && !TranscriptionProgressTracker.isRunning) {
                val stuck = dao.getStuckTranscribingRecordings()
                for (rec in stuck) {
                    if (cryptoStore.hasAudioFile(rec.id)) {
                        val ckpt = cryptoStore.readTranscriptionCheckpoint(rec.id)
                        val note = if (ckpt != null && ckpt.completedSamples > 0L) {
                            "Interrupted — ready to resume from ${formatMinSec((ckpt.completedSamples * 1000L) / SAMPLE_RATE)}"
                        } else {
                            "Previous run interrupted — ready to retry"
                        }
                        dao.updateStatusWithSummary(rec.id, TranscriptionStatus.PENDING_CHARGE, note)
                        DriftLog.i("Recovery", "Healed stuck TRANSCRIBING rec=${DriftLog.shortId(rec.id)} resumeSamples=${ckpt?.completedSamples ?: 0L}")
                        recoveredCount++
                    } else {
                        dao.updateTranscriptionResult(
                            id = rec.id,
                            status = TranscriptionStatus.NEEDS_REVIEW,
                            summary = "Audio file missing",
                            audioDeleted = true,
                            audioBytesFreed = 0L,
                            syncStatus = SyncStatus.NOT_SYNCED
                        )
                    }
                }
            }

            // 2. Recover orphaned RECORDING rows if CaptureService is not actively recording
            if (!CaptureService.isSessionActive) {
                val orphaned = dao.getOrphanedActiveRecordings()
                for (rec in orphaned) {
                    if (cryptoStore.hasAudioFile(rec.id)) {
                        val pcmBytes = cryptoStore.getDecryptedPcmByteSize(rec.id)
                        val estMs = (pcmBytes / 32L).coerceAtLeast(rec.durationMs)
                        dao.finalizeCapture(
                            id = rec.id,
                            durationMs = estMs,
                            speechDurationMs = estMs,
                            status = TranscriptionStatus.PENDING_CHARGE
                        )
                        DriftLog.i("Recovery", "Finalized orphaned RECORDING rec=${DriftLog.shortId(rec.id)} estMs=$estMs")
                        recoveredCount++
                    } else {
                        dao.deleteRecording(rec.id)
                    }
                }
            }

            // 3. Re-enqueue immediately (replacing any stale long-backoff job from an older version)
            // if recordings were healed OR pending items exist while no worker is actively running.
            if (!workerMutex.isLocked && !TranscriptionProgressTracker.isRunning) {
                val modelManager = ModelManager.get(appContext)
                val settings = DriftSettingsStore.get(appContext).current
                val pending = dao.getPendingTranscriptions()
                val hasPending = recoveredCount > 0 || pending.isNotEmpty()
                if (hasPending && !modelManager.isBusy && modelManager.downloader.areModelsReady() && settings.autoTranscribeAfterCapture) {
                    DriftLog.i("Recovery", "Flushing & re-scheduling transcription queue (healed=$recoveredCount pending=${pending.size})")
                    scheduleQueue(appContext, settings, replaceExisting = true)
                }
            }
            return@withLock recoveredCount
        }

        /**
         * Enqueues background local transcription obeying the user's current power and Wi-Fi
         * preferences (by default: runs immediately on battery and cellular/offline).
         */
        fun scheduleQueue(
            context: Context,
            settings: DriftSettings = DriftSettingsStore.get(context).current,
            replaceExisting: Boolean = false
        ) {
            if (ModelManager.get(context).isBusy) return
            val request = OneTimeWorkRequestBuilder<ChargingTranscriptionWorker>()
                .setConstraints(buildQueueConstraints(settings))
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
                .build()

            WorkManager.getInstance(context.applicationContext).enqueueUniqueWork(
                WORK_QUEUE,
                if (replaceExisting) ExistingWorkPolicy.REPLACE else ExistingWorkPolicy.KEEP,
                request
            )
        }

        /** Backward-compatible alias for [scheduleQueue]. */
        fun scheduleWhenCharging(
            context: Context,
            settings: DriftSettings = DriftSettingsStore.get(context).current
        ) = scheduleQueue(context, settings, replaceExisting = false)

        /** Runs all pending transcriptions immediately. */
        fun runNow(context: Context) {
            if (ModelManager.get(context).isBusy) return
            val request = OneTimeWorkRequestBuilder<ChargingTranscriptionWorker>()
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
                .build()
            WorkManager.getInstance(context.applicationContext).enqueueUniqueWork(
                WORK_QUEUE,
                ExistingWorkPolicy.REPLACE,
                request
            )
        }

        /** Runs diarization + overlap isolation + transcription immediately for one specific recording. */
        fun runNowForRecording(
            context: Context,
            recordingId: String,
            forceRestart: Boolean = false
        ) {
            if (ModelManager.get(context).isBusy) return
            val data = Data.Builder()
                .putString(KEY_RECORDING_ID, recordingId)
                .putBoolean(KEY_FORCE_RESTART, forceRestart)
                .build()
            val request = OneTimeWorkRequestBuilder<ChargingTranscriptionWorker>()
                .setInputData(data)
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
                .build()
            WorkManager.getInstance(context.applicationContext).enqueueUniqueWork(
                WORK_QUEUE,
                ExistingWorkPolicy.REPLACE,
                request
            )
        }

        /** Cancels queued or active background transcription cleanly (preserving checkpoints). */
        fun cancelPendingWork(context: Context) {
            WorkManager.getInstance(context.applicationContext).cancelUniqueWork(WORK_QUEUE)
        }
    }
}
