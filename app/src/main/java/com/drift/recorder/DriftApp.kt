package com.drift.recorder

import android.app.Application
import com.drift.recorder.ai.ChargingTranscriptionWorker
import com.drift.recorder.data.DriftLog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

class DriftApp : Application() {

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onCreate() {
        super.onCreate()
        DriftLog.i(
            "App",
            "Startup v${BuildConfig.VERSION_NAME} (code=${BuildConfig.VERSION_CODE}, build=${BuildConfig.BUILD_TYPE})"
        )
        // Automatically heal any recordings left stuck in TRANSCRIBING or RECORDING after an OS kill
        appScope.launch {
            runCatching {
                ChargingTranscriptionWorker.recoverInterruptedSessions(this@DriftApp)
            }.onFailure { err ->
                DriftLog.e("App", "Startup interrupted-session recovery failed", err)
            }
        }
    }
}
