package com.motohertz.intercom.domain

import androidx.compose.runtime.Immutable
import com.motohertz.intercom.data.MicMode
import com.motohertz.intercom.transport.TransportId

enum class ParticipantRole(val label: String) {
    HOST("Host"),
    RIDER("Rider"),
    PILLION("Pillion")
}

enum class SignalQuality(val label: String) {
    EXCELLENT("Excellent"),
    GOOD("Good"),
    FAIR("Fair"),
    POOR("Poor"),
    UNKNOWN("Unknown");

    companion object {
        fun fromRttMs(rttMs: Int?): SignalQuality = when {
            rttMs == null || rttMs < 0 -> UNKNOWN
            rttMs <= 40 -> EXCELLENT
            rttMs <= 100 -> GOOD
            rttMs <= 200 -> FAIR
            else -> POOR
        }
    }
}

/**
 * Immutable participant state rendered in the Active Room roster (1, 2, or 3-6 riders).
 */
@Immutable
data class Participant(
    val peerId: Int,
    val displayName: String,
    val avatarId: Int = RiderAvatars.DEFAULT_ID,
    val role: ParticipantRole = ParticipantRole.RIDER,
    val isSelf: Boolean = false,
    val isTalking: Boolean = false,
    val isMuted: Boolean = false,
    val isOnCall: Boolean = false,
    val isReconnecting: Boolean = false,
    val isEcoMode: Boolean = false,
    val isTwsConnected: Boolean = false,
    val isPocketLocked: Boolean = false,
    val micMode: MicMode = MicMode.VOX,
    val rttMs: Int? = null,
    val batteryPct: Int? = null,
    val tempCelsius: Float? = null,
    val activeTransport: TransportId? = null,
    val signalQuality: SignalQuality = SignalQuality.fromRttMs(rttMs)
) {
    val isWarm: Boolean
        get() = tempCelsius != null && tempCelsius >= ThermalTier.WARM_ENTER_C

    val isThermalEco: Boolean
        get() = isEcoMode || (tempCelsius != null && tempCelsius >= ThermalTier.ECO_ENTER_C)

    /** Thermal chips are strictly hidden below 40.0°C to avoid cockpit noise. */
    val showThermalChip: Boolean
        get() = isWarm || isThermalEco
}
