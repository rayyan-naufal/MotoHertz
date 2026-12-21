package com.motohertz.intercom.audio

import android.content.Context
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import androidx.annotation.RequiresApi

/**
 * Manages Bluetooth TWS voice routing across Android 8 (API 26) through Android 15 (API 35).
 *
 * Supports two user-selectable modes:
 * - [keepVoiceChannelOpen] = true: locks [AudioManager.MODE_IN_COMMUNICATION] and pins the TWS
 *   communication device for the entire session so there are zero switching dropouts/beeps.
 * - [keepVoiceChannelOpen] = false: dynamically enters [AudioManager.MODE_IN_COMMUNICATION] only
 *   during active TX/RX and returns to [AudioManager.MODE_NORMAL] after a short idle grace period
 *   so A2DP music/navigation stays stereo between utterances.
 */
class TwsAudioRouter(
    context: Context,
    private val onRouteChanged: (routeLabel: String) -> Unit = {}
) {
    private val audioManager: AudioManager =
        context.applicationContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile
    private var sessionActive: Boolean = false

    @Volatile
    private var keepVoiceChannelOpen: Boolean = true

    @Volatile
    private var outputMode: AudioOutputMode = AudioOutputMode.AUTO

    @Volatile
    private var voiceChannelAcquired: Boolean = false

    @Volatile
    private var lastDynamicRescheduleMs: Long = 0L

    private var commDeviceListenerApi31: Any? = null

    private val dynamicReleaseRunnable = Runnable {
        if (sessionActive && !keepVoiceChannelOpen) {
            releaseVoiceChannelInternal()
            onRouteChanged("Dynamic (Idle)")
        }
    }

    private val audioDeviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) {
            if (sessionActive && (keepVoiceChannelOpen || voiceChannelAcquired)) {
                applyPreferredCommunicationRoute()
            }
        }

        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) {
            if (sessionActive && (keepVoiceChannelOpen || voiceChannelAcquired)) {
                applyPreferredCommunicationRoute()
            }
        }
    }

    @Synchronized
    fun startSession(
        keepVoiceChannelOpen: Boolean,
        outputMode: AudioOutputMode = AudioOutputMode.AUTO
    ) {
        this.keepVoiceChannelOpen = keepVoiceChannelOpen
        this.outputMode = outputMode
        if (sessionActive) {
            updateKeepVoiceChannelOpen(keepVoiceChannelOpen)
            return
        }
        sessionActive = true
        mainHandler.removeCallbacks(dynamicReleaseRunnable)
        audioManager.registerAudioDeviceCallback(audioDeviceCallback, mainHandler)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            registerCommDeviceListenerApi31()
        }

        if (keepVoiceChannelOpen) {
            acquireVoiceChannelInternal()
        } else {
            onRouteChanged("Dynamic (Idle)")
        }
    }

    @Synchronized
    fun updateOutputMode(mode: AudioOutputMode) {
        this.outputMode = mode
        if (!sessionActive) return
        if (keepVoiceChannelOpen || voiceChannelAcquired) {
            applyPreferredCommunicationRoute()
        } else {
            onRouteChanged("Dynamic • ${mode.label}")
        }
    }

    @Synchronized
    fun updateKeepVoiceChannelOpen(keepOpen: Boolean) {
        this.keepVoiceChannelOpen = keepOpen
        if (!sessionActive) return
        mainHandler.removeCallbacks(dynamicReleaseRunnable)
        if (keepOpen) {
            acquireVoiceChannelInternal()
        } else {
            releaseVoiceChannelInternal()
            onRouteChanged("Dynamic (Idle)")
        }
    }

    /**
     * Signals active TX or RX voice activity. In dynamic mode, opens the TWS communication route
     * immediately and postpones release until [DYNAMIC_RELEASE_DELAY_MS] after voice stops.
     */
    fun notifyVoiceActivity() {
        if (!sessionActive || keepVoiceChannelOpen) return
        val now = SystemClock.elapsedRealtime()
        if (!voiceChannelAcquired) {
            lastDynamicRescheduleMs = now
            mainHandler.removeCallbacks(dynamicReleaseRunnable)
            mainHandler.post {
                if (sessionActive && !keepVoiceChannelOpen && !voiceChannelAcquired) {
                    acquireVoiceChannelInternal()
                }
            }
            mainHandler.postDelayed(dynamicReleaseRunnable, DYNAMIC_RELEASE_DELAY_MS)
        } else if (now - lastDynamicRescheduleMs >= DYNAMIC_RESCHEDULE_THROTTLE_MS) {
            lastDynamicRescheduleMs = now
            mainHandler.removeCallbacks(dynamicReleaseRunnable)
            mainHandler.postDelayed(dynamicReleaseRunnable, DYNAMIC_RELEASE_DELAY_MS)
        }
    }

    @Synchronized
    fun stopSession() {
        if (!sessionActive && !voiceChannelAcquired) return
        sessionActive = false
        mainHandler.removeCallbacks(dynamicReleaseRunnable)

        runCatching { audioManager.unregisterAudioDeviceCallback(audioDeviceCallback) }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            unregisterCommDeviceListenerApi31()
        }

        releaseVoiceChannelInternal()
        onRouteChanged("Idle")
    }

    @Synchronized
    private fun acquireVoiceChannelInternal() {
        if (!sessionActive) return
        voiceChannelAcquired = true
        runCatching {
            audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
        }.onFailure {
            Log.w(TAG, "Failed to set MODE_IN_COMMUNICATION", it)
        }
        applyPreferredCommunicationRoute()
    }

    @Synchronized
    private fun releaseVoiceChannelInternal() {
        voiceChannelAcquired = false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            runCatching { audioManager.clearCommunicationDevice() }
        } else {
            releaseLegacySco()
        }
        runCatching {
            audioManager.mode = AudioManager.MODE_NORMAL
        }.onFailure {
            Log.w(TAG, "Failed to restore MODE_NORMAL", it)
        }
    }

    @Synchronized
    private fun applyPreferredCommunicationRoute() {
        if (!sessionActive || !voiceChannelAcquired) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            applyRouteApi31()
        } else {
            applyLegacySco()
        }
    }

    @RequiresApi(Build.VERSION_CODES.S)
    private fun applyRouteApi31() {
        runCatching {
            val devices = audioManager.availableCommunicationDevices
            val bt = devices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO }
                ?: devices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BLE_HEADSET }
            val wired = devices.firstOrNull { it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET }
                ?: devices.firstOrNull { it.type == AudioDeviceInfo.TYPE_USB_HEADSET }
            val speaker = devices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
            val earpiece = devices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_EARPIECE }

            val preferred = when (outputMode) {
                AudioOutputMode.AUTO -> bt ?: wired ?: speaker ?: earpiece
                AudioOutputMode.BLUETOOTH -> bt ?: wired ?: speaker ?: earpiece
                AudioOutputMode.SPEAKER -> speaker ?: wired ?: bt ?: earpiece
                AudioOutputMode.EARPIECE -> earpiece ?: speaker ?: wired ?: bt
            }

            if (preferred != null) {
                val ok = audioManager.setCommunicationDevice(preferred)
                val label = deviceTypeLabel(preferred)
                Log.d(TAG, "setCommunicationDevice($label, mode=$outputMode) -> $ok")
                val suffix = if (keepVoiceChannelOpen) "Locked" else "Active"
                val fallbackHint = if (outputMode == AudioOutputMode.BLUETOOTH && bt == null) " (No BT)" else ""
                onRouteChanged("$label$fallbackHint ($suffix)")
            } else {
                onRouteChanged("Default Audio")
            }
        }.onFailure {
            Log.w(TAG, "applyRouteApi31 failed", it)
        }
    }

    @RequiresApi(Build.VERSION_CODES.S)
    private fun registerCommDeviceListenerApi31() {
        runCatching {
            val listener = AudioManager.OnCommunicationDeviceChangedListener { device ->
                if (sessionActive && voiceChannelAcquired && device != null) {
                    val label = deviceTypeLabel(device)
                    onRouteChanged(if (keepVoiceChannelOpen) "$label (Locked)" else "$label (Active)")
                }
            }
            commDeviceListenerApi31 = listener
            audioManager.addOnCommunicationDeviceChangedListener(
                { command -> mainHandler.post(command) },
                listener
            )
        }.onFailure {
            Log.w(TAG, "Failed to register OnCommunicationDeviceChangedListener", it)
        }
    }

    @RequiresApi(Build.VERSION_CODES.S)
    private fun unregisterCommDeviceListenerApi31() {
        val listener = commDeviceListenerApi31 as? AudioManager.OnCommunicationDeviceChangedListener ?: return
        commDeviceListenerApi31 = null
        runCatching { audioManager.removeOnCommunicationDeviceChangedListener(listener) }
    }

    @Suppress("DEPRECATION")
    private fun applyLegacySco() {
        runCatching {
            val outputs = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            val hasBtSco = outputs.any { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO }
            val hasWired = outputs.any {
                it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET || it.type == AudioDeviceInfo.TYPE_USB_HEADSET
            }
            val suffix = if (keepVoiceChannelOpen) "Locked" else "Active"

            when (outputMode) {
                AudioOutputMode.SPEAKER -> {
                    if (audioManager.isBluetoothScoOn) {
                        audioManager.isBluetoothScoOn = false
                        audioManager.stopBluetoothSco()
                    }
                    audioManager.isSpeakerphoneOn = true
                    onRouteChanged("Speaker ($suffix)")
                }

                AudioOutputMode.EARPIECE -> {
                    if (audioManager.isBluetoothScoOn) {
                        audioManager.isBluetoothScoOn = false
                        audioManager.stopBluetoothSco()
                    }
                    audioManager.isSpeakerphoneOn = false
                    onRouteChanged("Earpiece ($suffix)")
                }

                AudioOutputMode.AUTO, AudioOutputMode.BLUETOOTH -> {
                    if (hasBtSco && audioManager.isBluetoothScoAvailableOffCall) {
                        audioManager.startBluetoothSco()
                        audioManager.isBluetoothScoOn = true
                        onRouteChanged("Bluetooth TWS ($suffix)")
                    } else {
                        audioManager.isBluetoothScoOn = false
                        val useSpeaker = !hasWired
                        audioManager.isSpeakerphoneOn = useSpeaker
                        val base = when {
                            hasWired -> "Wired Headset"
                            useSpeaker -> "Speaker"
                            else -> "Earpiece"
                        }
                        val fallbackHint = if (outputMode == AudioOutputMode.BLUETOOTH) " (No BT)" else ""
                        onRouteChanged("$base$fallbackHint ($suffix)")
                    }
                }
            }
        }.onFailure {
            Log.w(TAG, "applyLegacySco failed", it)
        }
    }

    @Suppress("DEPRECATION")
    private fun releaseLegacySco() {
        runCatching {
            if (audioManager.isBluetoothScoOn) {
                audioManager.isBluetoothScoOn = false
                audioManager.stopBluetoothSco()
            }
            audioManager.isSpeakerphoneOn = false
        }
    }

    private fun deviceTypeLabel(info: AudioDeviceInfo): String {
        val name = info.productName?.toString()?.takeIf { it.isNotBlank() }
        return when (info.type) {
            AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> name ?: "Bluetooth TWS"
            AudioDeviceInfo.TYPE_BLE_HEADSET -> name ?: "LE Audio TWS"
            AudioDeviceInfo.TYPE_WIRED_HEADSET -> "Wired Headset"
            AudioDeviceInfo.TYPE_USB_HEADSET -> "USB Headset"
            AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> "Earpiece"
            AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> "Speaker"
            else -> name ?: "Audio Device"
        }
    }

    companion object {
        private const val TAG = "TwsAudioRouter"
        private const val DYNAMIC_RELEASE_DELAY_MS = 1_500L
        private const val DYNAMIC_RESCHEDULE_THROTTLE_MS = 300L
    }
}
