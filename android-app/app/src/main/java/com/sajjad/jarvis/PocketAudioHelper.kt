package com.sajjad.jarvis

import android.app.KeyguardManager
import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.PowerManager

/**
 * Pocket / Locked-Screen / Bluetooth Headset awareness helper (v2.8.0).
 *
 * Ensures Jarvis stays reliable when the phone is locked in a pocket with
 * screen OFF and wired or Bluetooth headphones connected, without breaking
 * A2DP media playback or hijacking the UI.
 */
object PocketAudioHelper {

    data class AudioRoutingSnapshot(
        val headphonesConnected: Boolean,
        val bluetoothHeadsetConnected: Boolean,
        val wiredHeadsetConnected: Boolean,
        val activeOutputType: Int = -1
    )

    private val BLUETOOTH_HEADSET_TYPES: Set<Int> by lazy {
        buildSet {
            add(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP)
            add(AudioDeviceInfo.TYPE_BLUETOOTH_SCO)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                add(AudioDeviceInfo.TYPE_BLE_HEADSET)
                add(AudioDeviceInfo.TYPE_BLE_SPEAKER)
            }
        }
    }

    private val WIRED_HEADSET_TYPES: Set<Int> by lazy {
        buildSet {
            add(AudioDeviceInfo.TYPE_WIRED_HEADSET)
            add(AudioDeviceInfo.TYPE_WIRED_HEADPHONES)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                add(AudioDeviceInfo.TYPE_USB_HEADSET)
            }
        }
    }

    /**
     * Pure check for whether an Android AudioDeviceInfo type represents headphones/headset.
     */
    fun isHeadphoneDeviceType(type: Int): Boolean {
        return type in BLUETOOTH_HEADSET_TYPES || type in WIRED_HEADSET_TYPES
    }

    fun isBluetoothDeviceType(type: Int): Boolean = type in BLUETOOTH_HEADSET_TYPES

    fun getAudioRoutingSnapshot(context: Context): AudioRoutingSnapshot {
        return try {
            val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
                ?: return AudioRoutingSnapshot(false, false, false)
            val devices = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            } else {
                emptyArray()
            }
            var hasBt = false
            var hasWired = false
            var firstType = -1
            for (d in devices) {
                if (d.type in BLUETOOTH_HEADSET_TYPES) {
                    hasBt = true
                    if (firstType == -1) firstType = d.type
                } else if (d.type in WIRED_HEADSET_TYPES) {
                    hasWired = true
                    if (firstType == -1) firstType = d.type
                }
            }
            AudioRoutingSnapshot(
                headphonesConnected = hasBt || hasWired,
                bluetoothHeadsetConnected = hasBt,
                wiredHeadsetConnected = hasWired,
                activeOutputType = firstType
            )
        } catch (_: Exception) {
            AudioRoutingSnapshot(false, false, false)
        }
    }

    fun isHeadphonesConnected(context: Context): Boolean {
        return getAudioRoutingSnapshot(context).headphonesConnected
    }

    /**
     * Routes communication mic input cleanly on API 31+ ONLY when a SCO/BLE headset
     * is available, avoiding unnecessary disruption to A2DP music playback.
     */
    fun selectCommunicationDeviceIfNeeded(context: Context, preferHeadsetMic: Boolean): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return false
        return try {
            val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return false
            if (!preferHeadsetMic) {
                am.clearCommunicationDevice()
                return true
            }
            val candidate = am.availableCommunicationDevices.firstOrNull { device ->
                device.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                    device.type == AudioDeviceInfo.TYPE_BLE_HEADSET ||
                    device.type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                    device.type == AudioDeviceInfo.TYPE_USB_HEADSET
            }
            if (candidate != null) {
                am.setCommunicationDevice(candidate)
            } else {
                false
            }
        } catch (_: Exception) {
            false
        }
    }

    fun clearCommunicationDeviceSafely(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        try {
            val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            am?.clearCommunicationDevice()
        } catch (_: Exception) {}
    }

    /**
     * True when the device is either locked (Keyguard) OR screen is OFF (pocket mode).
     * When true, non-launch actions MUST remain 100% headless with zero startActivity().
     */
    fun isLockedOrScreenOff(context: Context): Boolean {
        return try {
            val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
            val km = context.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
            val screenOff = pm != null && !pm.isInteractive
            val locked = km != null && km.isKeyguardLocked
            screenOff || locked
        } catch (_: Exception) {
            false
        }
    }

    /**
     * True when the app is exempt from Android Doze battery optimization.
     */
    fun isIgnoringBatteryOptimizations(context: Context): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            try {
                val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
                pm?.isIgnoringBatteryOptimizations(context.packageName) == true
            } catch (_: Exception) {
                false
            }
        } else {
            true
        }
    }
}
