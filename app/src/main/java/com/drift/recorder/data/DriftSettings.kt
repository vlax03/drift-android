package com.drift.recorder.data

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class DriftSettings(
    /** Default ON: automatically starts local transcription right after a recording finishes. */
    val autoTranscribeAfterCapture: Boolean = true,
    /** Default OFF: allow transcription on battery power (opt-in to restrict to charging only). */
    val transcribeOnlyWhenCharging: Boolean = false,
    /** Default OFF: allow transcription on cellular data or offline (opt-in to restrict to Wi-Fi). */
    val transcribeOnlyOnWifi: Boolean = false,
    /** Default ON: automatically generates local summary, action items, and deadlines after transcription. */
    val autoSummarizeAfterTranscript: Boolean = true,
    /** Default ON: use the downloaded LiteRT-LM on-device LLM for coherent summaries when installed & RAM permits. */
    val useLocalLlmSummary: Boolean = true,
    /** Default OFF: keep original audio files until the user manually deletes them in Library. */
    val autoDeleteAudioAfterValidation: Boolean = false,
    /** Default OFF: record full unmodified audio unless the user explicitly enables silence trimming. */
    val trimSilenceDuringCapture: Boolean = false,
    val audioCuesEnabled: Boolean = true,
    val speakerIdEnabled: Boolean = true,
    val isolateOverlappingSpeech: Boolean = true,
    /** -1 = Auto-detect speaker count; 2/3/4 = hint exact speaker count to clustering. */
    val expectedSpeakers: Int = -1,
    /** Optional heavier FP16 model (~1.25 GB disk, ~1.6 GB RAM) for maximum English accuracy. */
    val useHeavyAsrModel: Boolean = false,
    /** Optional SAF folder URI (e.g. Drive-synced or local folder) for automatic CSV + .txt export. */
    val autoExportFolderUri: String = "",
    val autoExportFolderLabel: String = "",
    /** Direct Google Drive API sync: connected Google account + chosen Drive project folder. */
    val driveAccountEmail: String = "",
    val driveFolderId: String = "",
    val driveFolderPath: String = "",
    val driveMeetingsFileId: String = "",
    val driveActionsFileId: String = "",
    val driveReportFileId: String = "",
    val driveGuideFileId: String = "",
    val driveAutoSyncEnabled: Boolean = true,
    val driveSyncWifiOnly: Boolean = false,
    val cloudSyncEnabled: Boolean = false,
    val cloudSyncWebhookUrl: String = "",
    val cloudSyncSecret: String = "",
    val syncRequireCharging: Boolean = false,
    val syncWifiOnly: Boolean = true
) {
    val isDriveConnected: Boolean
        get() = driveAccountEmail.isNotBlank()

    val isDriveLocationReady: Boolean
        get() = driveAccountEmail.isNotBlank() && driveFolderId.isNotBlank()
}

/**
 * Process-wide reactive settings store backed by SharedPreferences.
 * Always use [get] so MainActivity, CaptureService, and WorkManager workers share one live
 * StateFlow and never see stale cached values when the user flips a toggle in Settings.
 */
class DriftSettingsStore private constructor(context: Context) {

    private val prefs = context.applicationContext.getSharedPreferences(
        "drift_settings",
        Context.MODE_PRIVATE
    )

    init {
        // One-time migration for installs upgrading from v0.4.x where charging-only was forced ON
        if (!prefs.getBoolean(KEY_V5_AUTO_TRANSCRIBE_MIGRATED, false)) {
            prefs.edit()
                .putBoolean(KEY_AUTO_TRANSCRIBE, true)
                .putBoolean(KEY_CHARGING_ONLY, false)
                .putBoolean(KEY_TRANSCRIBE_WIFI_ONLY, false)
                .putBoolean(KEY_AUTO_SUMMARIZE, true)
                .putBoolean(KEY_SYNC_REQUIRE_CHARGING, false)
                .putBoolean(KEY_V5_AUTO_TRANSCRIBE_MIGRATED, true)
                .apply()
        }
        // One-time migration for installs upgrading from <= v0.5.2 where silence trimming defaulted ON
        if (!prefs.getBoolean(KEY_V53_TRIM_OFF_DEFAULT_MIGRATED, false)) {
            prefs.edit()
                .putBoolean(KEY_TRIM_SILENCE, false)
                .putBoolean(KEY_V53_TRIM_OFF_DEFAULT_MIGRATED, true)
                .apply()
        }
    }

    private val _settings = MutableStateFlow(readSettings())
    val settings: StateFlow<DriftSettings> = _settings.asStateFlow()

    val current: DriftSettings get() = _settings.value

    private fun readSettings(): DriftSettings = DriftSettings(
        autoTranscribeAfterCapture = prefs.getBoolean(KEY_AUTO_TRANSCRIBE, true),
        transcribeOnlyWhenCharging = prefs.getBoolean(KEY_CHARGING_ONLY, false),
        transcribeOnlyOnWifi = prefs.getBoolean(KEY_TRANSCRIBE_WIFI_ONLY, false),
        autoSummarizeAfterTranscript = prefs.getBoolean(KEY_AUTO_SUMMARIZE, true),
        useLocalLlmSummary = prefs.getBoolean(KEY_USE_LOCAL_LLM_SUMMARY, true),
        autoDeleteAudioAfterValidation = prefs.getBoolean(KEY_AUTO_DELETE, false),
        trimSilenceDuringCapture = prefs.getBoolean(KEY_TRIM_SILENCE, false),
        audioCuesEnabled = prefs.getBoolean(KEY_AUDIO_CUES, true),
        speakerIdEnabled = prefs.getBoolean(KEY_SPEAKER_ID, true),
        isolateOverlappingSpeech = prefs.getBoolean(KEY_ISOLATE_OVERLAP, true),
        expectedSpeakers = prefs.getInt(KEY_EXPECTED_SPEAKERS, -1),
        useHeavyAsrModel = prefs.getBoolean(KEY_USE_HEAVY_ASR, false),
        autoExportFolderUri = prefs.getString(KEY_AUTO_EXPORT_URI, "") ?: "",
        autoExportFolderLabel = prefs.getString(KEY_AUTO_EXPORT_LABEL, "") ?: "",
        driveAccountEmail = prefs.getString(KEY_DRIVE_ACCOUNT_EMAIL, "") ?: "",
        driveFolderId = prefs.getString(KEY_DRIVE_FOLDER_ID, "") ?: "",
        driveFolderPath = prefs.getString(KEY_DRIVE_FOLDER_PATH, "") ?: "",
        driveMeetingsFileId = prefs.getString(KEY_DRIVE_MEETINGS_FILE_ID, "") ?: "",
        driveActionsFileId = prefs.getString(KEY_DRIVE_ACTIONS_FILE_ID, "") ?: "",
        driveReportFileId = prefs.getString(KEY_DRIVE_REPORT_FILE_ID, "") ?: "",
        driveGuideFileId = prefs.getString(KEY_DRIVE_GUIDE_FILE_ID, "") ?: "",
        driveAutoSyncEnabled = prefs.getBoolean(KEY_DRIVE_AUTO_SYNC, true),
        driveSyncWifiOnly = prefs.getBoolean(KEY_DRIVE_WIFI_ONLY, false),
        cloudSyncEnabled = prefs.getBoolean(KEY_CLOUD_SYNC_ENABLED, false),
        cloudSyncWebhookUrl = prefs.getString(KEY_CLOUD_WEBHOOK_URL, "") ?: "",
        cloudSyncSecret = prefs.getString(KEY_CLOUD_SECRET, "") ?: "",
        syncRequireCharging = prefs.getBoolean(KEY_SYNC_REQUIRE_CHARGING, false),
        syncWifiOnly = prefs.getBoolean(KEY_SYNC_WIFI_ONLY, true)
    )

    fun update(transform: (DriftSettings) -> DriftSettings) {
        synchronized(this) {
            val next = transform(_settings.value)
            prefs.edit()
                .putBoolean(KEY_AUTO_TRANSCRIBE, next.autoTranscribeAfterCapture)
                .putBoolean(KEY_CHARGING_ONLY, next.transcribeOnlyWhenCharging)
                .putBoolean(KEY_TRANSCRIBE_WIFI_ONLY, next.transcribeOnlyOnWifi)
                .putBoolean(KEY_AUTO_SUMMARIZE, next.autoSummarizeAfterTranscript)
                .putBoolean(KEY_USE_LOCAL_LLM_SUMMARY, next.useLocalLlmSummary)
                .putBoolean(KEY_AUTO_DELETE, next.autoDeleteAudioAfterValidation)
                .putBoolean(KEY_TRIM_SILENCE, next.trimSilenceDuringCapture)
                .putBoolean(KEY_AUDIO_CUES, next.audioCuesEnabled)
                .putBoolean(KEY_SPEAKER_ID, next.speakerIdEnabled)
                .putBoolean(KEY_ISOLATE_OVERLAP, next.isolateOverlappingSpeech)
                .putInt(KEY_EXPECTED_SPEAKERS, next.expectedSpeakers)
                .putBoolean(KEY_USE_HEAVY_ASR, next.useHeavyAsrModel)
                .putString(KEY_AUTO_EXPORT_URI, next.autoExportFolderUri.trim())
                .putString(KEY_AUTO_EXPORT_LABEL, next.autoExportFolderLabel.trim())
                .putString(KEY_DRIVE_ACCOUNT_EMAIL, next.driveAccountEmail.trim())
                .putString(KEY_DRIVE_FOLDER_ID, next.driveFolderId.trim())
                .putString(KEY_DRIVE_FOLDER_PATH, next.driveFolderPath.trim())
                .putString(KEY_DRIVE_MEETINGS_FILE_ID, next.driveMeetingsFileId.trim())
                .putString(KEY_DRIVE_ACTIONS_FILE_ID, next.driveActionsFileId.trim())
                .putString(KEY_DRIVE_REPORT_FILE_ID, next.driveReportFileId.trim())
                .putString(KEY_DRIVE_GUIDE_FILE_ID, next.driveGuideFileId.trim())
                .putBoolean(KEY_DRIVE_AUTO_SYNC, next.driveAutoSyncEnabled)
                .putBoolean(KEY_DRIVE_WIFI_ONLY, next.driveSyncWifiOnly)
                .putBoolean(KEY_CLOUD_SYNC_ENABLED, next.cloudSyncEnabled)
                .putString(KEY_CLOUD_WEBHOOK_URL, next.cloudSyncWebhookUrl.trim())
                .putString(KEY_CLOUD_SECRET, next.cloudSyncSecret.trim())
                .putBoolean(KEY_SYNC_REQUIRE_CHARGING, next.syncRequireCharging)
                .putBoolean(KEY_SYNC_WIFI_ONLY, next.syncWifiOnly)
                .apply()
            _settings.value = next
        }
    }

    companion object {
        @Volatile
        private var instance: DriftSettingsStore? = null

        fun get(context: Context): DriftSettingsStore =
            instance ?: synchronized(this) {
                instance ?: DriftSettingsStore(context.applicationContext).also { instance = it }
            }

        private const val KEY_V5_AUTO_TRANSCRIBE_MIGRATED = "v5_auto_transcribe_defaults_migrated"
        private const val KEY_V53_TRIM_OFF_DEFAULT_MIGRATED = "v53_trim_off_default_migrated"
        private const val KEY_AUTO_TRANSCRIBE = "auto_transcribe_after_capture"
        private const val KEY_CHARGING_ONLY = "transcribe_only_when_charging"
        private const val KEY_TRANSCRIBE_WIFI_ONLY = "transcribe_only_on_wifi"
        private const val KEY_AUTO_SUMMARIZE = "auto_summarize_after_transcript"
        private const val KEY_USE_LOCAL_LLM_SUMMARY = "use_local_llm_summary"
        private const val KEY_AUTO_DELETE = "auto_delete_audio_after_validation"
        private const val KEY_TRIM_SILENCE = "trim_silence_during_capture"
        private const val KEY_AUDIO_CUES = "audio_cues_enabled"
        private const val KEY_SPEAKER_ID = "speaker_id_enabled"
        private const val KEY_ISOLATE_OVERLAP = "isolate_overlapping_speech"
        private const val KEY_EXPECTED_SPEAKERS = "expected_speakers"
        private const val KEY_USE_HEAVY_ASR = "use_heavy_asr_model"
        private const val KEY_AUTO_EXPORT_URI = "auto_export_folder_uri"
        private const val KEY_AUTO_EXPORT_LABEL = "auto_export_folder_label"
        private const val KEY_DRIVE_ACCOUNT_EMAIL = "drive_account_email"
        private const val KEY_DRIVE_FOLDER_ID = "drive_folder_id"
        private const val KEY_DRIVE_FOLDER_PATH = "drive_folder_path"
        private const val KEY_DRIVE_MEETINGS_FILE_ID = "drive_meetings_file_id"
        private const val KEY_DRIVE_ACTIONS_FILE_ID = "drive_actions_file_id"
        private const val KEY_DRIVE_REPORT_FILE_ID = "drive_report_file_id"
        private const val KEY_DRIVE_GUIDE_FILE_ID = "drive_guide_file_id"
        private const val KEY_DRIVE_AUTO_SYNC = "drive_auto_sync_enabled"
        private const val KEY_DRIVE_WIFI_ONLY = "drive_sync_wifi_only"
        private const val KEY_CLOUD_SYNC_ENABLED = "cloud_sync_enabled"
        private const val KEY_CLOUD_WEBHOOK_URL = "cloud_sync_webhook_url"
        private const val KEY_CLOUD_SECRET = "cloud_sync_secret"
        private const val KEY_SYNC_REQUIRE_CHARGING = "sync_require_charging"
        private const val KEY_SYNC_WIFI_ONLY = "sync_wifi_only"
    }
}
