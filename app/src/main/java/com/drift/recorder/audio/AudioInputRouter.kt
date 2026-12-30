package com.drift.recorder.audio

import android.content.Context
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class InputSourceUi(
    val id: Int,
    val label: String,
    val deviceInfo: AudioDeviceInfo?
)

class AudioInputRouter(
    context: Context,
    private val onActiveDeviceRemoved: () -> Unit
) {
    private val audioManager = context.getSystemService(AudioManager::class.java)

    private val _activeInput = MutableStateFlow(InputSourceUi(-1, "PHONE MIC", null))
    val activeInput: StateFlow<InputSourceUi> = _activeInput.asStateFlow()

    private val deviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) {
            refreshBestInput()
        }

        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) {
            val activeId = _activeInput.value.id
            if (removedDevices.any { it.id == activeId }) {
                releaseRouting()
                refreshBestInput()
                onActiveDeviceRemoved()
            }
        }
    }

    fun startMonitoring() {
        audioManager.registerAudioDeviceCallback(deviceCallback, null)
        refreshBestInput()
    }

    fun stopMonitoring() {
        runCatching { audioManager.unregisterAudioDeviceCallback(deviceCallback) }
        releaseRouting()
    }

    fun refreshBestInput(): AudioDeviceInfo? {
        val inputs = audioManager.getDevices(AudioManager.GET_DEVICES_INPUTS)

        // Priority: USB-C Mic -> Wired Headset -> BLE Audio (API 31+) -> Bluetooth HFP -> Built-in Mic
        val priorityOrder = buildList {
            add(AudioDeviceInfo.TYPE_USB_HEADSET)
            add(AudioDeviceInfo.TYPE_USB_DEVICE)
            add(AudioDeviceInfo.TYPE_WIRED_HEADSET)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                add(AudioDeviceInfo.TYPE_BLE_HEADSET)
            }
            add(AudioDeviceInfo.TYPE_BLUETOOTH_SCO)
            add(AudioDeviceInfo.TYPE_BUILTIN_MIC)
        }

        val chosen = priorityOrder.firstNotNullOfOrNull { type ->
            inputs.firstOrNull { it.type == type }
        }

        val label = when {
            chosen?.type == AudioDeviceInfo.TYPE_USB_HEADSET ||
                chosen?.type == AudioDeviceInfo.TYPE_USB_DEVICE -> "USB-C MIC"
            chosen?.type == AudioDeviceInfo.TYPE_WIRED_HEADSET -> "WIRED HEADSET"
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                chosen?.type == AudioDeviceInfo.TYPE_BLE_HEADSET -> "BLE HEADSET"
            chosen?.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> "BT HEADSET"
            else -> "PHONE MIC"
        }

        _activeInput.value = InputSourceUi(chosen?.id ?: -1, label, chosen)
        return chosen
    }

    /**
     * Activates communication routing only while capturing from Bluetooth HFP/BLE headsets.
     * Avoids forcing earbuds into low-bandwidth call mode while idle.
     */
    fun activateBluetoothRouteIfNeeded(): AudioDeviceInfo? {
        val target = _activeInput.value.deviceInfo ?: refreshBestInput() ?: return null
        val isBleHeadset = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            target.type == AudioDeviceInfo.TYPE_BLE_HEADSET
        val needsCommRoute = target.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO || isBleHeadset

        if (needsCommRoute && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val commDevice = audioManager.availableCommunicationDevices.firstOrNull {
                it.type == target.type
            }
            if (commDevice != null) {
                audioManager.setCommunicationDevice(commDevice)
            }
        }
        return target
    }

    fun releaseRouting() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            audioManager.clearCommunicationDevice()
        }
    }
}
