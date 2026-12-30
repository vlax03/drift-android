package com.drift.recorder.sync

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.drift.recorder.ai.AiPipelineGate
import com.drift.recorder.ai.ModelManager
import com.drift.recorder.data.DriftLog
import com.drift.recorder.data.DriftSettings
import com.drift.recorder.data.DriftSettingsStore
import java.util.concurrent.TimeUnit

/**
 * Background WorkManager worker that silently syncs Drift's meetings, action items, and
 * structured `.txt` / `.csv` files directly into the user's connected Google Drive folder.
 */
class GoogleDriveSyncWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        if (AiPipelineGate.shouldDeferBackgroundSync(ModelManager.get(applicationContext).isBusy)) {
            DriftLog.i("DriveSync", "Deferring Drive sync until active transcription/summarization completes")
            return Result.retry()
        }
        val settingsStore = DriftSettingsStore.get(applicationContext)
        val settings = settingsStore.current
        if (!settings.isDriveLocationReady) return Result.success()

        val token = GoogleDriveApiClient.getSilentAccessToken(
            context = applicationContext,
            accountEmail = settings.driveAccountEmail
        ) ?: return Result.failure()

        val report = GoogleDriveApiClient.syncAllToDriveFolder(
            context = applicationContext,
            accessToken = token,
            folderId = settings.driveFolderId,
            folderPath = settings.driveFolderPath,
            accountEmail = settings.driveAccountEmail
        )

        if (report.ok) {
            settingsStore.update { cur ->
                if (cur.driveFolderId == settings.driveFolderId) {
                    cur.copy(
                        driveMeetingsFileId = report.masterFileIds.meetingsCsvId,
                        driveActionsFileId = report.masterFileIds.actionItemsCsvId,
                        driveReportFileId = report.masterFileIds.fieldReportTxtId,
                        driveGuideFileId = report.masterFileIds.guideFileId
                    )
                } else {
                    cur
                }
            }
        }

        return when {
            report.ok -> Result.success()
            report.needsReauth -> Result.failure()
            else -> Result.retry()
        }
    }

    companion object {
        private const val WORK_NAME = "drift_google_drive_sync"

        fun buildConstraints(settings: DriftSettings): Constraints =
            Constraints.Builder()
                .setRequiredNetworkType(
                    if (settings.driveSyncWifiOnly) NetworkType.UNMETERED else NetworkType.CONNECTED
                )
                .build()

        fun schedule(context: Context, settings: DriftSettings) {
            if (!settings.driveAutoSyncEnabled || !settings.isDriveLocationReady) return
            val req = OneTimeWorkRequestBuilder<GoogleDriveSyncWorker>()
                .setConstraints(buildConstraints(settings))
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
                .build()
            WorkManager.getInstance(context)
                .enqueueUniqueWork(WORK_NAME, ExistingWorkPolicy.REPLACE, req)
        }

        fun syncNow(context: Context, settings: DriftSettings) {
            if (!settings.isDriveLocationReady) return
            val req = OneTimeWorkRequestBuilder<GoogleDriveSyncWorker>()
                .setConstraints(
                    Constraints.Builder()
                        .setRequiredNetworkType(NetworkType.CONNECTED)
                        .build()
                )
                .build()
            WorkManager.getInstance(context)
                .enqueueUniqueWork("${WORK_NAME}_now", ExistingWorkPolicy.REPLACE, req)
        }
    }
}
