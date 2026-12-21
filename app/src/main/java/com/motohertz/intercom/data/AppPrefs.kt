package com.motohertz.intercom.data

import android.content.Context
import android.content.SharedPreferences
import com.motohertz.intercom.audio.AudioOutputMode
import com.motohertz.intercom.core.PacketProtocol
import com.motohertz.intercom.core.VoxDetector
import com.motohertz.intercom.transport.TransportPreset
import com.motohertz.intercom.transport.TransportRole

enum class MicMode(val label: String) {
    PTT("PTT"),
    VOX("VOX"),
    OPEN_MIC("Open Mic");

    fun next(): MicMode = when (this) {
        PTT -> VOX
        VOX -> OPEN_MIC
        OPEN_MIC -> PTT
    }
}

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
    val directIpPort: Int
)

class AppPrefs(context: Context) {
    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    var role: TransportRole
        get() = runCatching {
            TransportRole.valueOf(prefs.getString(KEY_ROLE, TransportRole.HOST.name) ?: TransportRole.HOST.name)
        }.getOrDefault(TransportRole.HOST)
        set(value) = prefs.edit().putString(KEY_ROLE, value.name).apply()

    var roomPin: String
        get() = PacketProtocol.normalizePin(
            prefs.getString(KEY_ROOM_PIN, PacketProtocol.DEFAULT_PIN) ?: PacketProtocol.DEFAULT_PIN
        )
        set(value) = prefs.edit().putString(KEY_ROOM_PIN, PacketProtocol.normalizePin(value)).apply()

    var transportPreset: TransportPreset
        get() = runCatching {
            TransportPreset.valueOf(
                prefs.getString(KEY_TRANSPORT_PRESET, TransportPreset.AUTO_WIFI_FIRST.name)
                    ?: TransportPreset.AUTO_WIFI_FIRST.name
            )
        }.getOrDefault(TransportPreset.AUTO_WIFI_FIRST)
        set(value) = prefs.edit().putString(KEY_TRANSPORT_PRESET, value.name).apply()

    var micMode: MicMode
        get() = runCatching {
            MicMode.valueOf(prefs.getString(KEY_MIC_MODE, MicMode.VOX.name) ?: MicMode.VOX.name)
        }.getOrDefault(MicMode.VOX)
        set(value) = prefs.edit().putString(KEY_MIC_MODE, value.name).apply()

    var voxThresholdDb: Int
        get() = prefs.getInt(KEY_VOX_THRESHOLD_DB, VoxDetector.DEFAULT_THRESHOLD_DB.toInt())
            .coerceIn(VoxDetector.MIN_THRESHOLD_DB.toInt(), VoxDetector.MAX_THRESHOLD_DB.toInt())
        set(value) = prefs.edit().putInt(
            KEY_VOX_THRESHOLD_DB,
            value.coerceIn(VoxDetector.MIN_THRESHOLD_DB.toInt(), VoxDetector.MAX_THRESHOLD_DB.toInt())
        ).apply()

    var voxHangoverMs: Int
        get() = prefs.getInt(KEY_VOX_HANGOVER_MS, VoxDetector.DEFAULT_HANGOVER_MS.toInt())
            .coerceIn(VoxDetector.MIN_HANGOVER_MS.toInt(), VoxDetector.MAX_HANGOVER_MS.toInt())
        set(value) = prefs.edit().putInt(
            KEY_VOX_HANGOVER_MS,
            value.coerceIn(VoxDetector.MIN_HANGOVER_MS.toInt(), VoxDetector.MAX_HANGOVER_MS.toInt())
        ).apply()

    var micGainPercent: Int
        get() = prefs.getInt(KEY_MIC_GAIN_PERCENT, DEFAULT_MIC_GAIN_PERCENT)
            .coerceIn(MIN_MIC_GAIN_PERCENT, MAX_MIC_GAIN_PERCENT)
        set(value) = prefs.edit().putInt(
            KEY_MIC_GAIN_PERCENT,
            value.coerceIn(MIN_MIC_GAIN_PERCENT, MAX_MIC_GAIN_PERCENT)
        ).apply()

    var keepVoiceChannelOpen: Boolean
        get() = prefs.getBoolean(KEY_KEEP_VOICE_CHANNEL_OPEN, true)
        set(value) = prefs.edit().putBoolean(KEY_KEEP_VOICE_CHANNEL_OPEN, value).apply()

    var audioOutputMode: AudioOutputMode
        get() = runCatching {
            AudioOutputMode.valueOf(
                prefs.getString(KEY_AUDIO_OUTPUT_MODE, AudioOutputMode.AUTO.name)
                    ?: AudioOutputMode.AUTO.name
            )
        }.getOrDefault(AudioOutputMode.AUTO)
        set(value) = prefs.edit().putString(KEY_AUDIO_OUTPUT_MODE, value.name).apply()

    var soundCuesEnabled: Boolean
        get() = prefs.getBoolean(KEY_SOUND_CUES_ENABLED, true)
        set(value) = prefs.edit().putBoolean(KEY_SOUND_CUES_ENABLED, value).apply()

    var hwNoiseSuppressor: Boolean
        get() = prefs.getBoolean(KEY_HW_NS, true)
        set(value) = prefs.edit().putBoolean(KEY_HW_NS, value).apply()

    var hwEchoCanceler: Boolean
        get() = prefs.getBoolean(KEY_HW_AEC, true)
        set(value) = prefs.edit().putBoolean(KEY_HW_AEC, value).apply()

    var hwAutoGain: Boolean
        get() = prefs.getBoolean(KEY_HW_AGC, true)
        set(value) = prefs.edit().putBoolean(KEY_HW_AGC, value).apply()

    var btPeerAddress: String
        get() = prefs.getString(KEY_BT_PEER_ADDRESS, "") ?: ""
        set(value) = prefs.edit().putString(KEY_BT_PEER_ADDRESS, value.trim()).apply()

    var btPeerName: String
        get() = prefs.getString(KEY_BT_PEER_NAME, "") ?: ""
        set(value) = prefs.edit().putString(KEY_BT_PEER_NAME, value.trim()).apply()

    var directIpHost: String
        get() = prefs.getString(KEY_DIRECT_IP_HOST, "") ?: ""
        set(value) = prefs.edit().putString(KEY_DIRECT_IP_HOST, value.trim()).apply()

    var directIpPort: Int
        get() = prefs.getInt(KEY_DIRECT_IP_PORT, DEFAULT_DIRECT_IP_PORT).coerceIn(1024, 65535)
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
        directIpPort = directIpPort
    )

    companion object {
        private const val PREFS_NAME = "motohertz_prefs"

        const val MIN_MIC_GAIN_PERCENT = 50
        const val MAX_MIC_GAIN_PERCENT = 300
        const val DEFAULT_MIC_GAIN_PERCENT = 120
        const val DEFAULT_DIRECT_IP_PORT = 45679

        private const val KEY_ROLE = "role"
        private const val KEY_ROOM_PIN = "room_pin"
        private const val KEY_TRANSPORT_PRESET = "transport_preset"
        private const val KEY_MIC_MODE = "mic_mode"
        private const val KEY_VOX_THRESHOLD_DB = "vox_threshold_db"
        private const val KEY_VOX_HANGOVER_MS = "vox_hangover_ms"
        private const val KEY_MIC_GAIN_PERCENT = "mic_gain_percent"
        private const val KEY_KEEP_VOICE_CHANNEL_OPEN = "keep_voice_channel_open"
        private const val KEY_AUDIO_OUTPUT_MODE = "audio_output_mode"
        private const val KEY_SOUND_CUES_ENABLED = "sound_cues_enabled"
        private const val KEY_HW_NS = "hw_ns"
        private const val KEY_HW_AEC = "hw_aec"
        private const val KEY_HW_AGC = "hw_agc"
        private const val KEY_BT_PEER_ADDRESS = "bt_peer_address"
        private const val KEY_BT_PEER_NAME = "bt_peer_name"
        private const val KEY_DIRECT_IP_HOST = "direct_ip_host"
        private const val KEY_DIRECT_IP_PORT = "direct_ip_port"
    }
}
