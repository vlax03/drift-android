package com.drift.recorder

import android.app.Application
import com.drift.recorder.ai.ChargingTranscriptionWorker
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

class DriftApp : Application() {

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onCreate() {
        super.onCreate()
        // Automatically heal any recordings left stuck in TRANSCRIBING or RECORDING after an OS kill
        appScope.launch {
            runCatching {
                ChargingTranscriptionWorker.recoverInterruptedSessions(this@DriftApp)
            }
        }
    }
}
