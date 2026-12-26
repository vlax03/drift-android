package com.drift.recorder.ai

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.ServiceInfo
import android.os.Build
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
import com.drift.recorder.data.DriftDatabase
import com.drift.recorder.data.DriftSettings
import com.drift.recorder.data.DriftSettingsStore
import com.drift.recorder.data.RecordingEntity
import com.drift.recorder.data.SegmentEntity
import com.drift.recorder.data.SyncStatus
import com.drift.recorder.data.TranscriptionStatus
import com.drift.recorder.security.CryptoAudioStore
import com.drift.recorder.sync.CloudSyncWorker
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.TimeUnit

/**
 * Background transcription worker supporting both:
 * - Automatic queue execution whenever the phone is plugged in (and optionally on Wi-Fi)
 * - Individual single-recording transcription triggered from the Library tab
 *
 * Uses ConversationDiarizer (Pyannote Segmentation 3.0 + 3D-Speaker ERes2Net EN global clustering +
 * VoxLock target-speaker voice isolation for overlapping speech + Moonshine v2 Base EN) in
 * memory-safe 8-minute windows (~300 MB peak RAM).
 *
 * Keeps original audio files by default so the user can listen or re-transcribe anytime and
 * manually delete audio when ready (unless auto-delete is explicitly toggled ON in Settings).
 */
class ChargingTranscriptionWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result = workerMutex.withLock {
        val db = DriftDatabase.get(applicationContext)
        val dao = db.dao()
        val cryptoStore = CryptoAudioStore.get(applicationContext)
        val downloader = ModelDownloader(applicationContext)

        if (!downloader.areModelsReady()) {
            return@withLock Result.retry()
        }

        val targetId = inputData.getString(KEY_RECORDING_ID)
        val diarizer = ConversationDiarizer(downloader.modelsDir, applicationContext.cacheDir)
        val processedIds = mutableSetOf<String>()
        var currentRecordingId: String? = null

        try {
            while (!isStopped) {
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
                }

                targets.forEachIndexed { idx, rec ->
                    if (isStopped) return@withLock Result.retry()
                    processedIds += rec.id

                    if (!cryptoStore.hasAudioFile(rec.id)) {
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
                    dao.updateStatus(rec.id, TranscriptionStatus.TRANSCRIBING)
                    runCatching {
                        setForeground(
                            buildForegroundInfo("Diarizing & transcribing ${idx + 1}/${targets.size}: ${rec.title}")
                        )
                    }

                    val timeline = cryptoStore.readTimelineIndex(rec.id)
                    val (completedFully, produced, totalAudioSamples) = processEncryptedRecordingInWindows(
                        recording = rec,
                        timeline = timeline,
                        cryptoStore = cryptoStore,
                        diarizer = diarizer,
                        settings = settings
                    )

                    // CRITICAL: Never save partial results or delete audio if stopped mid-file
                    if (!completedFully || isStopped) {
                        dao.updateStatus(rec.id, TranscriptionStatus.PENDING_CHARGE)
                        currentRecordingId = null
                        return@withLock Result.retry()
                    }

                    dao.deleteSegmentsForRecording(rec.id)
                    if (produced.isNotEmpty()) {
                        dao.insertSegments(produced)
                    }

                    val persisted = dao.getSegmentsOnce(rec.id)
                    if (totalAudioSamples == 0L) {
                        dao.updateTranscriptionResult(
                            id = rec.id,
                            status = TranscriptionStatus.VERIFIED,
                            summary = "No speech audio captured",
                            audioDeleted = false,
                            audioBytesFreed = 0L,
                            syncStatus = SyncStatus.NOT_SYNCED
                        )
                        currentRecordingId = null
                        return@forEachIndexed
                    }

                    val effectiveSpeechMs = if (rec.speechDurationMs > 0L) {
                        rec.speechDurationMs
                    } else {
                        (totalAudioSamples * 1000L) / 16_000L
                    }
                    val validation = TranscriptValidator.validate(persisted, effectiveSpeechMs)

                    // Run 100% local on-device summarizer immediately so Overview, Decisions,
                    // Action Items by party, and Deadlines are ready on-phone and for sync.
                    if (settings.autoSummarizeAfterTranscript && persisted.isNotEmpty()) {
                        runCatching {
                            setForeground(buildForegroundInfo("Summarizing locally: ${rec.title}"))
                        }
                        runCatching {
                            val summaryResult = LocalMeetingSummarizer.summarize(rec, persisted)
                            dao.upsertSummary(summaryResult.summary)
                            dao.deleteActionItemsForRecording(rec.id)
                            if (summaryResult.actionItems.isNotEmpty()) {
                                dao.insertActionItems(summaryResult.actionItems)
                            }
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
                        dao.updateTranscriptionResult(
                            id = rec.id,
                            status = TranscriptionStatus.VERIFIED,
                            summary = summaryWithOverlap,
                            audioDeleted = freedBytes > 0L,
                            audioBytesFreed = freedBytes,
                            syncStatus = SyncStatus.PENDING_SYNC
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
                    }
                    currentRecordingId = null
                }

                if (!targetId.isNullOrBlank()) break
            }

            val finalSettings = DriftSettingsStore.get(applicationContext).current
            if (finalSettings.autoExportFolderUri.isNotBlank()) {
                runCatching {
                    com.drift.recorder.sync.GoogleDriveExporter.syncToAutoExportFolder(
                        applicationContext,
                        finalSettings.autoExportFolderUri
                    )
                }
            }
            if (finalSettings.driveAutoSyncEnabled && finalSettings.isDriveLocationReady) {
                com.drift.recorder.sync.GoogleDriveSyncWorker.schedule(applicationContext, finalSettings)
            }
            if (finalSettings.cloudSyncEnabled && CloudSyncWorker.isValidWebhookUrl(finalSettings.cloudSyncWebhookUrl)) {
                CloudSyncWorker.schedule(applicationContext, finalSettings)
            }

            return@withLock Result.success()
        } catch (_: Throwable) {
            currentRecordingId?.let { id ->
                runCatching { dao.updateStatus(id, TranscriptionStatus.PENDING_CHARGE) }
            }
            return@withLock Result.retry()
        }
    }

    /**
     * Streams decrypted 16 kHz PCM into 8-minute float windows (~30 MB RAM max) with strict
     * 2-byte PCM alignment carry-over across stream reads, then passes each window through
     * Pyannote 3.0 + ERes2Net + VoxLock + Parakeet TDT 0.6B v2.
     */
    private suspend fun processEncryptedRecordingInWindows(
        recording: RecordingEntity,
        timeline: List<Pair<Long, Long>>,
        cryptoStore: CryptoAudioStore,
        diarizer: ConversationDiarizer,
        settings: DriftSettings
    ): Triple<Boolean, List<SegmentEntity>, Long> {
        val windowMaxSamples = 8 * 60 * 16_000 // 8 minutes per window
        val readBuf = ByteArray(16_384)
        val allSegments = mutableListOf<SegmentEntity>()
        var totalSamplesProcessed = 0L
        var carryByte: Byte? = null

        cryptoStore.openDecryptedInput(recording.id).use { input ->
            var eof = false
            while (!eof) {
                if (isStopped) return Triple(false, emptyList(), totalSamplesProcessed)

                val windowList = ArrayList<FloatArray>()
                var windowSamples = 0
                while (windowSamples < windowMaxSamples) {
                    if (isStopped) return Triple(false, emptyList(), totalSamplesProcessed)
                    val n = input.read(readBuf)
                    if (n <= 0) {
                        eof = true
                        break
                    }
                    val (floats, nextCarry) = pcmBytesToFloatsAligned(readBuf, n, carryByte)
                    carryByte = nextCarry
                    if (floats.isEmpty()) continue

                    windowList += floats
                    windowSamples += floats.size
                }

                if (windowSamples == 0) break

                val merged = FloatArray(windowSamples)
                var pos = 0
                for (chunk in windowList) {
                    chunk.copyInto(merged, destinationOffset = pos)
                    pos += chunk.size
                }
                windowList.clear()

                val baseOffsetMs = (totalSamplesProcessed * 1000L) / 16_000L
                val (ok, segs) = diarizer.diarizeAndTranscribe(
                    sessionId = recording.id,
                    samples = merged,
                    baseAudioOffsetMs = baseOffsetMs,
                    createdAtMs = recording.createdAtMs,
                    timeline = timeline,
                    expectedSpeakers = settings.expectedSpeakers,
                    enableSpeakerId = settings.speakerIdEnabled,
                    isolateOverlappingSpeech = settings.isolateOverlappingSpeech,
                    useHeavyAsrModel = settings.useHeavyAsrModel,
                    isCancelled = { isStopped }
                )
                if (!ok) return Triple(false, emptyList(), totalSamplesProcessed)
                allSegments += segs
                totalSamplesProcessed += windowSamples
            }
        }

        return Triple(true, allSegments, totalSamplesProcessed)
    }

    private fun buildForegroundInfo(status: String): ForegroundInfo {
        val channelId = "drift_transcribe_channel"
        val nm = applicationContext.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(channelId, "Drift Transcription", NotificationManager.IMPORTANCE_LOW)
        )
        val notification = NotificationCompat.Builder(applicationContext, channelId)
            .setContentTitle("Drift Transcription")
            .setContentText(status)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setOngoing(true)
            .build()

        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ForegroundInfo(102, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            ForegroundInfo(102, notification)
        }
    }

    companion object {
        private const val WORK_QUEUE = "drift_transcribe_queue"
        const val KEY_RECORDING_ID = "recording_id"
        private val workerMutex = Mutex()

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
         * Enqueues background local transcription obeying the user's current power and Wi-Fi
         * preferences (by default: runs immediately on battery and cellular/offline).
         */
        fun scheduleQueue(
            context: Context,
            settings: DriftSettings = DriftSettingsStore.get(context).current,
            replaceExisting: Boolean = false
        ) {
            val request = OneTimeWorkRequestBuilder<ChargingTranscriptionWorker>()
                .setConstraints(buildQueueConstraints(settings))
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 15, TimeUnit.MINUTES)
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
            val request = OneTimeWorkRequestBuilder<ChargingTranscriptionWorker>().build()
            WorkManager.getInstance(context.applicationContext).enqueueUniqueWork(
                WORK_QUEUE,
                ExistingWorkPolicy.REPLACE,
                request
            )
        }

        /** Runs diarization + overlap isolation + transcription immediately for one specific recording. */
        fun runNowForRecording(context: Context, recordingId: String) {
            val data = Data.Builder()
                .putString(KEY_RECORDING_ID, recordingId)
                .build()
            val request = OneTimeWorkRequestBuilder<ChargingTranscriptionWorker>()
                .setInputData(data)
                .build()
            WorkManager.getInstance(context.applicationContext).enqueueUniqueWork(
                WORK_QUEUE,
                ExistingWorkPolicy.REPLACE,
                request
            )
        }
    }
}
