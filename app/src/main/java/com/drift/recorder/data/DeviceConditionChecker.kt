package com.drift.recorder.data

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager

data class DeviceConditions(
    val isCharging: Boolean,
    val isOnWifi: Boolean
)

/**
 * Reads live device charging and Wi-Fi status so the UI can present each individual
 * setting that needs to be allowed before starting manual transcription or cloud sync.
 */
object DeviceConditionChecker {

    fun check(context: Context): DeviceConditions = DeviceConditions(
        isCharging = isCharging(context),
        isOnWifi = isOnWifi(context)
    )

    fun isCharging(context: Context): Boolean {
        val statusIntent = context.registerReceiver(
            null,
            IntentFilter(Intent.ACTION_BATTERY_CHANGED)
        ) ?: return false
        val plugged = statusIntent.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0)
        return plugged != 0
    }

    fun isOnWifi(context: Context): Boolean {
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return false
        val network = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(network) ?: return false
        return caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
    }
}
