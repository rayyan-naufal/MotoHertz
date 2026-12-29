package com.motohertz.intercom.data

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.runtime.Immutable
import com.motohertz.intercom.audio.AudioOutputMode
import com.motohertz.intercom.audio.MicInputMode
import com.motohertz.intercom.core.PacketProtocol
import com.motohertz.intercom.core.VoxDetector
import com.motohertz.intercom.domain.RiderAvatars
import com.motohertz.intercom.domain.RidingMode
import com.motohertz.intercom.domain.WindFilterLevel
import com.motohertz.intercom.transport.TransportId
import com.motohertz.intercom.transport.TransportPreset
import com.motohertz.intercom.transport.TransportRole

enum class MicMode(val label: String, val wireCode: Int) {
    PTT("PTT", PacketProtocol.MIC_MODE_CODE_PTT),
    VOX("VOX", PacketProtocol.MIC_MODE_CODE_VOX),
    OPEN_MIC("Open Mic", PacketProtocol.MIC_MODE_CODE_OPEN_MIC);

    fun next(): MicMode = when (this) {
        PTT -> VOX
        VOX -> OPEN_MIC
        OPEN_MIC -> PTT
    }

    companion object {
        fun fromWireCode(code: Int): MicMode = when (code) {
            PacketProtocol.MIC_MODE_CODE_PTT -> PTT
            PacketProtocol.MIC_MODE_CODE_OPEN_MIC -> OPEN_MIC
            else -> VOX
        }
    }
}

@Immutable
data class IntercomConfig(
    val role: TransportRole,
    val roomPin: String,
    val transportPreset: TransportPreset,
    val micMode: MicMode,
    val voxThresholdDb: Int,
    val voxHangoverMs: Int,
    val micGainPercent: Int,
    val keepVoiceChannelOpen: Boolean,
    val audioOutputMode: AudioOutputMode,
    val soundCuesEnabled: Boolean,
    val hwNoiseSuppressor: Boolean,
    val hwEchoCanceler: Boolean,
    val hwAutoGain: Boolean,
    val btPeerAddress: String,
    val btPeerName: String,
    val directIpHost: String,
    val directIpPort: Int,
    // v1.0.0 fields (defaulted for full backward compatibility with v0.2.0 callers)
    val riderCallsign: String = AppPrefs.DEFAULT_RIDER_CALLSIGN,
    val avatarId: Int = RiderAvatars.DEFAULT_ID,
    val roomName: String = "",
    val onboardingCompleted: Boolean = false,
    val windFilterLevel: WindFilterLevel = WindFilterLevel.MEDIUM,
    val adaptiveWindFloor: Boolean = true,
    val voxAdaptiveMarginDb: Int = AppPrefs.DEFAULT_VOX_ADAPTIVE_MARGIN_DB,
    val hapticFeedbackEnabled: Boolean = true,
    val volumeKeyControlEnabled: Boolean = true,
    val mapsDuckingEnabled: Boolean = true,
    val wifiDirectEnabled: Boolean = true,
    val lanUdpEnabled: Boolean = true,
    val bluetoothEnabled: Boolean = true,
    val internetRelayEnabled: Boolean = false,
    val internetRelayUrl: String = "",
    val internetRoomCode: String = "",
    val thermalEcoAutoEnabled: Boolean = true,
    val preferredRidingMode: RidingMode = RidingMode.POCKET_LOCK,
    val micInputMode: MicInputMode = MicInputMode.AUTO
)

class AppPrefs(private val prefs: SharedPreferences) {

    constructor(context: Context) : this(
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    )

    private fun safeGetString(key: String, defaultValue: String): String {
        return try {
            prefs.getString(key, defaultValue) ?: defaultValue
        } catch (_: ClassCastException) {
            runCatching { prefs.edit().remove(key).apply() }
            defaultValue
        }
    }

    private fun safeGetInt(key: String, defaultValue: Int): Int {
        return try {
            prefs.getInt(key, defaultValue)
        } catch (_: ClassCastException) {
            runCatching { prefs.edit().remove(key).apply() }
            defaultValue
        }
    }

    private fun safeGetBoolean(key: String, defaultValue: Boolean): Boolean {
        return try {
            prefs.getBoolean(key, defaultValue)
        } catch (_: ClassCastException) {
            runCatching { prefs.edit().remove(key).apply() }
            defaultValue
        }
    }

    // -------------------------------------------------------------------------
    // Rider Profile & Onboarding
    // -------------------------------------------------------------------------

    var riderCallsign: String
        get() = safeGetString(KEY_RIDER_CALLSIGN, DEFAULT_RIDER_CALLSIGN)
            .trim()
            .take(MAX_CALLSIGN_LEN)
            .trim()
            .ifBlank { DEFAULT_RIDER_CALLSIGN }
        set(value) {
            val clean = value.trim().take(MAX_CALLSIGN_LEN).trim().ifBlank { DEFAULT_RIDER_CALLSIGN }
            prefs.edit().putString(KEY_RIDER_CALLSIGN, clean).apply()
        }

    var avatarId: Int
        get() = RiderAvatars.clampId(safeGetInt(KEY_AVATAR_ID, RiderAvatars.DEFAULT_ID))
        set(value) = prefs.edit().putInt(KEY_AVATAR_ID, RiderAvatars.clampId(value)).apply()

    var roomName: String
        get() = safeGetString(KEY_ROOM_NAME, "").trim().take(MAX_ROOM_NAME_LEN).trim()
        set(value) = prefs.edit().putString(KEY_ROOM_NAME, value.trim().take(MAX_ROOM_NAME_LEN).trim()).apply()

    var onboardingCompleted: Boolean
        get() = safeGetBoolean(KEY_ONBOARDING_COMPLETED, false)
        set(value) = prefs.edit().putBoolean(KEY_ONBOARDING_COMPLETED, value).apply()

    var recentRooms: List<RecentRoom>
        get() = RecentRoomCodec.decodeList(safeGetString(KEY_RECENT_ROOMS, ""))
        set(value) = prefs.edit().putString(KEY_RECENT_ROOMS, RecentRoomCodec.encodeList(value)).apply()

    fun recordRecentRoom(room: RecentRoom): List<RecentRoom> {
        val updated = RecentRoomCodec.upsert(recentRooms, room)
        recentRooms = updated
        return updated
    }

    fun clearRecentRooms() {
        prefs.edit().remove(KEY_RECENT_ROOMS).apply()
    }

    // -------------------------------------------------------------------------
    // Room Role, PIN & Transports
    // -------------------------------------------------------------------------

    var role: TransportRole
        get() = runCatching {
            TransportRole.valueOf(safeGetString(KEY_ROLE, TransportRole.HOST.name))
        }.getOrDefault(TransportRole.HOST)
        set(value) = prefs.edit().putString(KEY_ROLE, value.name).apply()

    var roomPin: String
        get() = PacketProtocol.normalizePin(
            safeGetString(KEY_ROOM_PIN, PacketProtocol.DEFAULT_PIN)
        )
        set(value) = prefs.edit().putString(KEY_ROOM_PIN, PacketProtocol.normalizePin(value)).apply()

    var transportPreset: TransportPreset
        get() = runCatching {
            TransportPreset.valueOf(
                safeGetString(KEY_TRANSPORT_PRESET, TransportPreset.AUTO_SMART.name)
            )
        }.getOrDefault(TransportPreset.AUTO_SMART)
        set(value) = prefs.edit().putString(KEY_TRANSPORT_PRESET, value.name).apply()

    var wifiDirectEnabled: Boolean
        get() = safeGetBoolean(KEY_WIFI_DIRECT_ENABLED, true)
        set(value) = prefs.edit().putBoolean(KEY_WIFI_DIRECT_ENABLED, value).apply()

    var lanUdpEnabled: Boolean
        get() = safeGetBoolean(KEY_LAN_UDP_ENABLED, true)
        set(value) = prefs.edit().putBoolean(KEY_LAN_UDP_ENABLED, value).apply()

    var bluetoothEnabled: Boolean
        get() = safeGetBoolean(KEY_BLUETOOTH_ENABLED, true)
        set(value) = prefs.edit().putBoolean(KEY_BLUETOOTH_ENABLED, value).apply()

    var internetRelayEnabled: Boolean
        get() = safeGetBoolean(KEY_INTERNET_RELAY_ENABLED, false)
        set(value) = prefs.edit().putBoolean(KEY_INTERNET_RELAY_ENABLED, value).apply()

    var internetRelayUrl: String
        get() = safeGetString(KEY_INTERNET_RELAY_URL, "").trim()
        set(value) = prefs.edit().putString(KEY_INTERNET_RELAY_URL, value.trim()).apply()

    var internetRoomCode: String
        get() = safeGetString(KEY_INTERNET_ROOM_CODE, "").trim().uppercase()
        set(value) {
            val clean = value.trim().uppercase().filter { it.isLetterOrDigit() }.take(10)
            prefs.edit().putString(KEY_INTERNET_ROOM_CODE, clean).apply()
        }

    /**
     * Resolves the ordered list of transports according to [transportPreset] filtered by the
     * user's individual transport toggles (always falls back to the preset order if all disabled).
     */
    fun effectiveOrderedTransports(): List<TransportId> {
        val base = transportPreset.orderedTransports()
        val filtered = base.filter { id ->
            when (id) {
                TransportId.LAN_UDP -> lanUdpEnabled
                TransportId.WIFI_DIRECT -> wifiDirectEnabled
                TransportId.BLUETOOTH_RFCOMM -> bluetoothEnabled
                TransportId.INTERNET_RELAY -> internetRelayEnabled
                @Suppress("DEPRECATION")
                TransportId.DIRECT_UDP_IP -> lanUdpEnabled
            }
        }
        return filtered.ifEmpty { base }
    }

    // -------------------------------------------------------------------------
    // Audio, Wind DSP, VOX & Earcons
    // -------------------------------------------------------------------------

    var micMode: MicMode
        get() = runCatching {
            MicMode.valueOf(safeGetString(KEY_MIC_MODE, MicMode.VOX.name))
        }.getOrDefault(MicMode.VOX)
        set(value) = prefs.edit().putString(KEY_MIC_MODE, value.name).apply()

    var windFilterLevel: WindFilterLevel
        get() = runCatching {
            WindFilterLevel.valueOf(
                safeGetString(KEY_WIND_FILTER_LEVEL, WindFilterLevel.MEDIUM.name)
            )
        }.getOrDefault(WindFilterLevel.MEDIUM)
        set(value) = prefs.edit().putString(KEY_WIND_FILTER_LEVEL, value.name).apply()

    var adaptiveWindFloor: Boolean
        get() = safeGetBoolean(KEY_ADAPTIVE_WIND_FLOOR, true)
        set(value) = prefs.edit().putBoolean(KEY_ADAPTIVE_WIND_FLOOR, value).apply()

    var voxAdaptiveMarginDb: Int
        get() = safeGetInt(KEY_VOX_ADAPTIVE_MARGIN_DB, DEFAULT_VOX_ADAPTIVE_MARGIN_DB)
            .coerceIn(MIN_VOX_ADAPTIVE_MARGIN_DB, MAX_VOX_ADAPTIVE_MARGIN_DB)
        set(value) = prefs.edit().putInt(
            KEY_VOX_ADAPTIVE_MARGIN_DB,
            value.coerceIn(MIN_VOX_ADAPTIVE_MARGIN_DB, MAX_VOX_ADAPTIVE_MARGIN_DB)
        ).apply()

    var voxThresholdDb: Int
        get() = safeGetInt(KEY_VOX_THRESHOLD_DB, VoxDetector.DEFAULT_THRESHOLD_DB.toInt())
            .coerceIn(VoxDetector.MIN_THRESHOLD_DB.toInt(), VoxDetector.MAX_THRESHOLD_DB.toInt())
        set(value) = prefs.edit().putInt(
            KEY_VOX_THRESHOLD_DB,
            value.coerceIn(VoxDetector.MIN_THRESHOLD_DB.toInt(), VoxDetector.MAX_THRESHOLD_DB.toInt())
        ).apply()

    var voxHangoverMs: Int
        get() = safeGetInt(KEY_VOX_HANGOVER_MS, DEFAULT_VOX_HANGOVER_MS)
            .coerceIn(MIN_VOX_HANGOVER_MS, MAX_VOX_HANGOVER_MS)
        set(value) = prefs.edit().putInt(
            KEY_VOX_HANGOVER_MS,
            value.coerceIn(MIN_VOX_HANGOVER_MS, MAX_VOX_HANGOVER_MS)
        ).apply()

    var micGainPercent: Int
        get() = safeGetInt(KEY_MIC_GAIN_PERCENT, DEFAULT_MIC_GAIN_PERCENT)
            .coerceIn(MIN_MIC_GAIN_PERCENT, MAX_MIC_GAIN_PERCENT)
        set(value) = prefs.edit().putInt(
            KEY_MIC_GAIN_PERCENT,
            value.coerceIn(MIN_MIC_GAIN_PERCENT, MAX_MIC_GAIN_PERCENT)
        ).apply()

    var keepVoiceChannelOpen: Boolean
        get() = safeGetBoolean(KEY_KEEP_VOICE_CHANNEL_OPEN, true)
        set(value) = prefs.edit().putBoolean(KEY_KEEP_VOICE_CHANNEL_OPEN, value).apply()

    var audioOutputMode: AudioOutputMode
        get() = runCatching {
            AudioOutputMode.valueOf(
                safeGetString(KEY_AUDIO_OUTPUT_MODE, AudioOutputMode.AUTO.name)
            )
        }.getOrDefault(AudioOutputMode.AUTO)
        set(value) = prefs.edit().putString(KEY_AUDIO_OUTPUT_MODE, value.name).apply()

    var micInputMode: MicInputMode
        get() = runCatching {
            MicInputMode.valueOf(
                safeGetString(KEY_MIC_INPUT_MODE, MicInputMode.AUTO.name)
            )
        }.getOrDefault(MicInputMode.AUTO)
        set(value) = prefs.edit().putString(KEY_MIC_INPUT_MODE, value.name).apply()

    /** Soft synthesized earcons enabled. */
    var soundCuesEnabled: Boolean
        get() = safeGetBoolean(KEY_SOUND_CUES_ENABLED, true)
        set(value) = prefs.edit().putBoolean(KEY_SOUND_CUES_ENABLED, value).apply()

    var softEarconsEnabled: Boolean
        get() = soundCuesEnabled
        set(value) {
            soundCuesEnabled = value
        }

    var hapticFeedbackEnabled: Boolean
        get() = safeGetBoolean(KEY_HAPTIC_FEEDBACK, true)
        set(value) = prefs.edit().putBoolean(KEY_HAPTIC_FEEDBACK, value).apply()

    var volumeKeyControlEnabled: Boolean
        get() = safeGetBoolean(KEY_VOLUME_KEY_CONTROL, true)
        set(value) = prefs.edit().putBoolean(KEY_VOLUME_KEY_CONTROL, value).apply()

    var mapsDuckingEnabled: Boolean
        get() = safeGetBoolean(KEY_MAPS_DUCKING, true)
        set(value) = prefs.edit().putBoolean(KEY_MAPS_DUCKING, value).apply()

    var thermalEcoAutoEnabled: Boolean
        get() = safeGetBoolean(KEY_THERMAL_ECO_AUTO, true)
        set(value) = prefs.edit().putBoolean(KEY_THERMAL_ECO_AUTO, value).apply()

    var preferredRidingMode: RidingMode
        get() = runCatching {
            RidingMode.valueOf(
                safeGetString(KEY_PREFERRED_RIDING_MODE, RidingMode.POCKET_LOCK.name)
            )
        }.getOrDefault(RidingMode.POCKET_LOCK)
        set(value) = prefs.edit().putString(KEY_PREFERRED_RIDING_MODE, value.name).apply()

    var hwNoiseSuppressor: Boolean
        get() = safeGetBoolean(KEY_HW_NS, true)
        set(value) = prefs.edit().putBoolean(KEY_HW_NS, value).apply()

    var hwEchoCanceler: Boolean
        get() = safeGetBoolean(KEY_HW_AEC, true)
        set(value) = prefs.edit().putBoolean(KEY_HW_AEC, value).apply()

    var hwAutoGain: Boolean
        get() = safeGetBoolean(KEY_HW_AGC, true)
        set(value) = prefs.edit().putBoolean(KEY_HW_AGC, value).apply()

    // -------------------------------------------------------------------------
    // Saved Peer Hints (Legacy + Quick Reconnect fallback)
    // -------------------------------------------------------------------------

    var btPeerAddress: String
        get() = safeGetString(KEY_BT_PEER_ADDRESS, "")
        set(value) = prefs.edit().putString(KEY_BT_PEER_ADDRESS, value.trim()).apply()

    var btPeerName: String
        get() = safeGetString(KEY_BT_PEER_NAME, "")
        set(value) = prefs.edit().putString(KEY_BT_PEER_NAME, value.trim()).apply()

    var directIpHost: String
        get() = safeGetString(KEY_DIRECT_IP_HOST, "")
        set(value) = prefs.edit().putString(KEY_DIRECT_IP_HOST, value.trim()).apply()

    var directIpPort: Int
        get() = safeGetInt(KEY_DIRECT_IP_PORT, DEFAULT_DIRECT_IP_PORT).coerceIn(1024, 65535)
        set(value) = prefs.edit().putInt(KEY_DIRECT_IP_PORT, value.coerceIn(1024, 65535)).apply()

    fun loadConfig(): IntercomConfig = IntercomConfig(
        role = role,
        roomPin = roomPin,
        transportPreset = transportPreset,
        micMode = micMode,
        voxThresholdDb = voxThresholdDb,
        voxHangoverMs = voxHangoverMs,
        micGainPercent = micGainPercent,
        keepVoiceChannelOpen = keepVoiceChannelOpen,
        audioOutputMode = audioOutputMode,
        soundCuesEnabled = soundCuesEnabled,
        hwNoiseSuppressor = hwNoiseSuppressor,
        hwEchoCanceler = hwEchoCanceler,
        hwAutoGain = hwAutoGain,
        btPeerAddress = btPeerAddress,
        btPeerName = btPeerName,
        directIpHost = directIpHost,
        directIpPort = directIpPort,
        riderCallsign = riderCallsign,
        avatarId = avatarId,
        roomName = roomName,
        onboardingCompleted = onboardingCompleted,
        windFilterLevel = windFilterLevel,
        adaptiveWindFloor = adaptiveWindFloor,
        voxAdaptiveMarginDb = voxAdaptiveMarginDb,
        hapticFeedbackEnabled = hapticFeedbackEnabled,
        volumeKeyControlEnabled = volumeKeyControlEnabled,
        mapsDuckingEnabled = mapsDuckingEnabled,
        wifiDirectEnabled = wifiDirectEnabled,
        lanUdpEnabled = lanUdpEnabled,
        bluetoothEnabled = bluetoothEnabled,
        internetRelayEnabled = internetRelayEnabled,
        internetRelayUrl = internetRelayUrl,
        internetRoomCode = internetRoomCode,
        thermalEcoAutoEnabled = thermalEcoAutoEnabled,
        preferredRidingMode = preferredRidingMode,
        micInputMode = micInputMode
    )

    companion object {
        private const val PREFS_NAME = "motohertz_prefs"

        const val DEFAULT_RIDER_CALLSIGN: String = "Rider"
        const val MAX_CALLSIGN_LEN: Int = 16
        const val MAX_ROOM_NAME_LEN: Int = 20

        const val MIN_VOX_HANGOVER_MS: Int = 300
        const val MAX_VOX_HANGOVER_MS: Int = 3000
        const val DEFAULT_VOX_HANGOVER_MS: Int = 900

        const val MIN_VOX_ADAPTIVE_MARGIN_DB: Int = 6
        const val MAX_VOX_ADAPTIVE_MARGIN_DB: Int = 12
        const val DEFAULT_VOX_ADAPTIVE_MARGIN_DB: Int = 8

        const val MIN_MIC_GAIN_PERCENT: Int = 50
        const val MAX_MIC_GAIN_PERCENT: Int = 300
        const val DEFAULT_MIC_GAIN_PERCENT: Int = 120
        const val DEFAULT_DIRECT_IP_PORT: Int = 45679

        private const val KEY_RIDER_CALLSIGN = "rider_callsign"
        private const val KEY_AVATAR_ID = "avatar_id"
        private const val KEY_ROOM_NAME = "room_name"
        private const val KEY_ONBOARDING_COMPLETED = "onboarding_completed"
        private const val KEY_RECENT_ROOMS = "recent_rooms"

        private const val KEY_ROLE = "role"
        private const val KEY_ROOM_PIN = "room_pin"
        private const val KEY_TRANSPORT_PRESET = "transport_preset"
        private const val KEY_WIFI_DIRECT_ENABLED = "transport_wifi_direct_enabled"
        private const val KEY_LAN_UDP_ENABLED = "transport_lan_udp_enabled"
        private const val KEY_BLUETOOTH_ENABLED = "transport_bluetooth_enabled"
        private const val KEY_INTERNET_RELAY_ENABLED = "transport_internet_relay_enabled"
        private const val KEY_INTERNET_RELAY_URL = "internet_relay_url"
        private const val KEY_INTERNET_ROOM_CODE = "internet_room_code"

        private const val KEY_MIC_MODE = "mic_mode"
        private const val KEY_WIND_FILTER_LEVEL = "wind_filter_level"
        private const val KEY_ADAPTIVE_WIND_FLOOR = "vox_adaptive_floor"
        private const val KEY_VOX_ADAPTIVE_MARGIN_DB = "vox_adaptive_margin_db"
        private const val KEY_VOX_THRESHOLD_DB = "vox_threshold_db"
        private const val KEY_VOX_HANGOVER_MS = "vox_hangover_ms"
        private const val KEY_MIC_GAIN_PERCENT = "mic_gain_percent"
        private const val KEY_KEEP_VOICE_CHANNEL_OPEN = "keep_voice_channel_open"
        private const val KEY_AUDIO_OUTPUT_MODE = "audio_output_mode"
        private const val KEY_MIC_INPUT_MODE = "mic_input_mode"
        private const val KEY_SOUND_CUES_ENABLED = "sound_cues_enabled"
        private const val KEY_HAPTIC_FEEDBACK = "haptic_feedback_enabled"
        private const val KEY_VOLUME_KEY_CONTROL = "volume_key_control_enabled"
        private const val KEY_MAPS_DUCKING = "maps_ducking_enabled"
        private const val KEY_THERMAL_ECO_AUTO = "eco_thermal_auto"
        private const val KEY_PREFERRED_RIDING_MODE = "preferred_riding_mode"
        private const val KEY_HW_NS = "hw_ns"
        private const val KEY_HW_AEC = "hw_aec"
        private const val KEY_HW_AGC = "hw_agc"
        private const val KEY_BT_PEER_ADDRESS = "bt_peer_address"
        private const val KEY_BT_PEER_NAME = "bt_peer_name"
        private const val KEY_DIRECT_IP_HOST = "direct_ip_host"
        private const val KEY_DIRECT_IP_PORT = "direct_ip_port"
    }
}
