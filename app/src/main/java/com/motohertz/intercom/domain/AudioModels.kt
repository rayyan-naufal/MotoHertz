package com.motohertz.intercom.domain

import androidx.compose.runtime.Immutable
import com.motohertz.intercom.audio.AudioOutputMode
import com.motohertz.intercom.audio.MicInputMode
import com.motohertz.intercom.core.VoxDetector

/**
 * 2nd-order Butterworth high-pass wind filter presets (16 kHz sample rate).
 */
enum class WindFilterLevel(val label: String, val cutoffHz: Int) {
    OFF("Off", 0),
    LIGHT("Light", 120),
    MEDIUM("Medium", 170),
    STRONG("Strong", 230)
}

/**
 * Physical audio route classification discovered via Android AudioManager / AudioDeviceInfo.
 */
enum class RouteDeviceType(val label: String) {
    BLE_AUDIO("LE Audio"),
    BLUETOOTH_SCO("BT SCO"),
    BLUETOOTH_A2DP_ONLY("BT Audio"),
    WIRED_HEADSET("Wired Headset"),
    SPEAKER("Phone Speaker"),
    EARPIECE("Earpiece"),
    UNKNOWN("Audio Device")
}

/**
 * Physical microphone input classification discovered via Android AudioManager (`GET_DEVICES_INPUTS`).
 */
enum class MicDeviceType(val label: String) {
    WIRED_HEADSET("Wired / USB Mic"),
    BLE_AUDIO("LE Audio Mic"),
    BLUETOOTH_SCO("BT SCO Mic"),
    PHONE_MIC("Phone Mic"),
    UNKNOWN("Default Mic")
}

/**
 * Live audio output & TWS route state shared across Lobby, Active Room, and VOX Calibrator.
 */
@Immutable
data class AudioRouteInfo(
    val activeMode: AudioOutputMode = AudioOutputMode.AUTO,
    val deviceType: RouteDeviceType = RouteDeviceType.SPEAKER,
    val connectedTwsName: String? = null,
    val displayDeviceName: String = "Phone Speaker",
    val isBleAudio: Boolean = false,
    val isScoActive: Boolean = false,
    val isBluetoothConnected: Boolean = false,
    val isCommModeLocked: Boolean = true,
    val isVoiceChannelActive: Boolean = false,
    val isCallPaused: Boolean = false,
    val isFallback: Boolean = false,
    val micInputMode: MicInputMode = MicInputMode.AUTO,
    val micDeviceType: MicDeviceType = MicDeviceType.PHONE_MIC,
    val displayMicName: String = "Phone Mic",
    val isWiredMicAvailable: Boolean = false,
    val isBluetoothMicAvailable: Boolean = false,
    val isMicFallback: Boolean = false
)

/**
 * Throttled (<= 15 Hz visible, 0 Hz screen-off) live input metering state for the VOX Calibrator.
 */
@Immutable
data class AudioMeterState(
    val rmsDbfs: Float = VoxDetector.MIN_DB,
    val peakDbfs: Float = VoxDetector.MIN_DB,
    val voxThresholdDbfs: Float = VoxDetector.DEFAULT_THRESHOLD_DB,
    val noiseFloorDbfs: Float = -60f,
    val effectiveThresholdDbfs: Float = VoxDetector.DEFAULT_THRESHOLD_DB,
    val isGateOpen: Boolean = false,
    val isWindFiltered: Boolean = true,
    val isClipped: Boolean = false
) {
    fun normalizedRms(minDb: Float = METER_MIN_DB, maxDb: Float = METER_MAX_DB): Float {
        return normalizeDb(rmsDbfs, minDb, maxDb)
    }

    fun normalizedPeak(minDb: Float = METER_MIN_DB, maxDb: Float = METER_MAX_DB): Float {
        return normalizeDb(peakDbfs, minDb, maxDb)
    }

    fun normalizedThreshold(minDb: Float = METER_MIN_DB, maxDb: Float = METER_MAX_DB): Float {
        return normalizeDb(voxThresholdDbfs, minDb, maxDb)
    }

    fun normalizedEffectiveThreshold(minDb: Float = METER_MIN_DB, maxDb: Float = METER_MAX_DB): Float {
        return normalizeDb(effectiveThresholdDbfs, minDb, maxDb)
    }

    fun normalizedNoiseFloor(minDb: Float = METER_MIN_DB, maxDb: Float = METER_MAX_DB): Float {
        return normalizeDb(noiseFloorDbfs, minDb, maxDb)
    }

    companion object {
        const val METER_MIN_DB: Float = -72f
        const val METER_MAX_DB: Float = 0f

        fun normalizeDb(db: Float, minDb: Float = METER_MIN_DB, maxDb: Float = METER_MAX_DB): Float {
            if (maxDb <= minDb) return 0f
            return ((db - minDb) / (maxDb - minDb)).coerceIn(0f, 1f)
        }
    }
}

/**
 * Complete 9-chime synthesized earcon palette mixed directly into AudioMixer (zero focus theft).
 */
enum class EarconType(val label: String) {
    PEER_JOINED("Peer Joined"),
    PEER_LEFT("Peer Left"),
    MIC_MUTED("Mic Muted"),
    MIC_UNMUTED("Mic Unmuted"),
    PTT_OPEN("PTT Open"),
    PTT_CLOSE("PTT Close"),
    ATTENTION_NUDGE("Attention Nudge"),
    LINK_DROPPED("Link Dropped"),
    THERMAL_WARNING("Thermal Warning")
}
