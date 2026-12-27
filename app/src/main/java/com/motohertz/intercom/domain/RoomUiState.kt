package com.motohertz.intercom.domain

import androidx.compose.runtime.Immutable
import com.motohertz.intercom.core.PacketProtocol
import com.motohertz.intercom.data.MicMode
import com.motohertz.intercom.data.RecentRoom
import com.motohertz.intercom.transport.TransportId
import com.motohertz.intercom.transport.TransportState

enum class SessionPhase {
    LOBBY,
    CONNECTING,
    ACTIVE,
    LOOPBACK_TEST
}

enum class TransportHealth(val label: String) {
    IDLE("Idle"),
    OPTIMAL("Connected"),
    DEGRADED("Weak Link"),
    RECONNECTING("Reconnecting"),
    ERROR("Link Issue")
}

enum class RidingMode(val label: String) {
    NONE("Standard"),
    POCKET_LOCK("Pocket Lock"),
    GLOVE_HUD("Glove HUD")
}

@Immutable
data class NudgeBanner(
    val fromPeerId: Int,
    val fromName: String,
    val kind: Byte = PacketProtocol.NUDGE_ATTENTION_CHIME,
    val receivedAtMs: Long
)

/**
 * Single immutable source of truth rendered by the Jetpack Compose Lobby, Active Room,
 * OLED Pocket Lock, and Glove HUD screens.
 *
 * High-frequency live mic dB metering is deliberately decoupled into [AudioMeterState]
 * so this state only emits on meaningful edge transitions (0 Hz when screen is off).
 */
@Immutable
data class RoomUiState(
    val phase: SessionPhase = SessionPhase.LOBBY,
    val roomName: String = "",
    val roomPin: String = PacketProtocol.DEFAULT_PIN,
    val isHost: Boolean = true,
    val localPeerId: Int = PacketProtocol.SENDER_UNASSIGNED,
    val activeTransport: TransportId? = null,
    val transportState: TransportState = TransportState.STOPPED,
    val transportHealth: TransportHealth = TransportHealth.IDLE,
    val statusDetail: String = "Idle",
    val rttMs: Int? = null,
    val participants: List<Participant> = emptyList(),
    val localMicMode: MicMode = MicMode.VOX,
    val isMuted: Boolean = false,
    val isPttPressed: Boolean = false,
    val isVoxOpen: Boolean = false,
    val isTransmitting: Boolean = false,
    val isReceiving: Boolean = false,
    val isOnCall: Boolean = false,
    val isEcoMode: Boolean = false,
    val thermalTier: ThermalTier = ThermalTier.NORMAL,
    val localTempC: Float? = null,
    val activeQrPayload: String? = null,
    val nearbyRooms: List<NearbyRoomInfo> = emptyList(),
    val isScanningNearby: Boolean = false,
    val audioRouteInfo: AudioRouteInfo = AudioRouteInfo(),
    val ridingMode: RidingMode = RidingMode.NONE,
    val recentRooms: List<RecentRoom> = emptyList(),
    val diagnostics: List<DiagnosticEvent> = emptyList(),
    val quickFixes: List<QuickFixAction> = emptyList(),
    val activeNudgeBanner: NudgeBanner? = null,
    val isLoopbackActive: Boolean = false
) {
    val isSessionActive: Boolean
        get() = phase == SessionPhase.ACTIVE || phase == SessionPhase.CONNECTING

    val connectedPeerCount: Int
        get() = participants.count { !it.isSelf }

    val totalRiderCount: Int
        get() = participants.size

    val activeSpeakers: List<Participant>
        get() = participants.filter { it.isTalking }

    val showThermalChip: Boolean
        get() = thermalTier != ThermalTier.NORMAL ||
            (localTempC != null && localTempC >= ThermalTier.WARM_ENTER_C)
}
