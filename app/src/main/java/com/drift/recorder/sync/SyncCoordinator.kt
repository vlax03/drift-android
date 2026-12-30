package com.drift.recorder.sync

import android.content.Context
import com.drift.recorder.ai.AiPipelineGate
import com.drift.recorder.ai.ModelManager
import com.drift.recorder.data.DriftSettings
import com.drift.recorder.data.DriftSettingsStore

/**
 * Single entry point for triggering all user-enabled export/sync destinations
 * (SAF local backup folder, native Google Drive API worker, and optional Apps Script webhook),
 * eliminating duplicated sync-trigger blocks across MainActivity and background workers.
 */
object SyncCoordinator {

    suspend fun triggerAllEnabledSyncs(
        context: Context,
        settings: DriftSettings = DriftSettingsStore.get(context).current
    ) {
        val appContext = context.applicationContext
        val deferImmediateIo = AiPipelineGate.shouldDeferBackgroundSync(ModelManager.get(appContext).isBusy)
        if (!deferImmediateIo && settings.autoExportFolderUri.isNotBlank()) {
            runCatching {
                GoogleDriveExporter.syncToAutoExportFolder(appContext, settings.autoExportFolderUri)
            }
        }
        if (settings.driveAutoSyncEnabled && settings.isDriveLocationReady) {
            GoogleDriveSyncWorker.schedule(appContext, settings)
        }
        if (settings.cloudSyncEnabled && CloudSyncWorker.isValidWebhookUrl(settings.cloudSyncWebhookUrl)) {
            CloudSyncWorker.schedule(appContext, settings)
        }
    }
}
