package com.motohertz.intercom.service

import com.motohertz.intercom.audio.AudioOutputMode
import com.motohertz.intercom.audio.MicInputMode
import com.motohertz.intercom.core.PacketProtocol
import com.motohertz.intercom.core.QrPayloadCodec
import com.motohertz.intercom.data.IntercomConfig
import com.motohertz.intercom.data.MicMode
import com.motohertz.intercom.data.RecentRoom
import com.motohertz.intercom.domain.AudioMeterState
import com.motohertz.intercom.domain.AudioRouteInfo
import com.motohertz.intercom.domain.DiagnosticEvent
import com.motohertz.intercom.domain.EarconType
import com.motohertz.intercom.domain.NearbyRoomInfo
import com.motohertz.intercom.domain.RidingMode
import com.motohertz.intercom.domain.RoomSessionManager
import com.motohertz.intercom.domain.RoomUiState
import com.motohertz.intercom.domain.SessionPhase
import com.motohertz.intercom.domain.TransportHealth
import com.motohertz.intercom.domain.WindFilterLevel
import com.motohertz.intercom.transport.TransportHints
import com.motohertz.intercom.transport.TransportId
import com.motohertz.intercom.transport.TransportPreset
import com.motohertz.intercom.transport.TransportState
import kotlinx.coroutines.flow.StateFlow
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Clean UI-facing contract implemented by [IntercomService] and exposed via `LocalBinder`
 * and [IntercomService.controllerFlow].
 *
 * Jetpack Compose screens collect these [StateFlow]s with `collectAsStateWithLifecycle()` so UI
 * metering drops to 0 Hz when the screen is off or the app is backgrounded.
 */
interface IntercomController {
    val roomState: StateFlow<RoomUiState>
    val meterState: StateFlow<AudioMeterState>
    val diagnostics: StateFlow<List<DiagnosticEvent>>
    val nearbyRooms: StateFlow<List<NearbyRoomInfo>>
    val audioRoute: StateFlow<AudioRouteInfo>
    val config: StateFlow<IntercomConfig>
    val isMicLoopbackRunning: StateFlow<Boolean>
    val isAutoCalibratingVox: StateFlow<Boolean>
    val joinRejection: StateFlow<RoomSessionManager.JoinRejectionEvent?>

    // -------------------------------------------------------------------------
    // Room lifecycle actions
    // -------------------------------------------------------------------------

    fun createRoom(roomName: String, pin: String, preset: TransportPreset? = null)
    fun joinRoom(pin: String, hints: TransportHints = TransportHints(), roomName: String = "")
    fun joinFromQr(payload: QrPayloadCodec.JoinPayload)
    fun joinNearbyRoom(room: NearbyRoomInfo, pinOverride: String = "")
    fun quickReconnect(recent: RecentRoom)
    fun leaveRoom()
    fun retryConnection()

    // -------------------------------------------------------------------------
    // Lobby radar, Solo Mic Test & Meter visibility
    // -------------------------------------------------------------------------

    fun setLobbyRadarActive(active: Boolean)
    fun refreshNearbyRooms()
    fun startMicLoopbackTest()
    fun stopMicLoopbackTest()

    /**
     * Drives 0 Hz audio metering when UI is hidden or screen is off.
     * Pass `true` ONLY while a live meter UI (e.g., VOX Calibrator Sheet) is visible on screen.
     */
    fun setMeterUiVisible(visible: Boolean)

    // -------------------------------------------------------------------------
    // Voice, Wind DSP & TWS Audio controls
    // -------------------------------------------------------------------------

    fun setMicMode(mode: MicMode)
    fun toggleMute()
    fun setMuted(muted: Boolean)
    fun setPttPressed(pressed: Boolean)

    /**
     * Sends an attention chime nudge. Pass `0` (default) to nudge all riders in the room,
     * or a specific participant `peerId` to nudge that rider directly.
     */
    fun sendNudge(targetPeerId: Int = 0)
    fun cycleMicMode()
    fun updateOutputMode(mode: AudioOutputMode)
    fun updateMicInputMode(mode: MicInputMode)
    fun setKeepCommModeOpen(enabled: Boolean)
    fun updateWindFilter(level: WindFilterLevel)
    fun updateVoxThresholdDbfs(dbfs: Float)
    fun updateVoxHangoverMs(ms: Int)
    fun updateAdaptiveWindFloor(enabled: Boolean)

    /**
     * Updates microphone gain. Accepts either a linear multiplier (`0.5f..3.0f`, e.g. `1.2f`)
     * or a percentage (`50f..300f`, e.g. `120f`).
     */
    fun updateMicGain(gain: Float)
    fun startAutoSetVoxFloor()
    fun playEarconPreview(type: EarconType)

    // -------------------------------------------------------------------------
    // Riding ergonomics, profile, settings & diagnostics
    // -------------------------------------------------------------------------

    fun setRidingMode(mode: RidingMode)

    /**
     * Handles hardware Volume Down key events for gloved/pocket riding.
     * Returns `true` if consumed (PTT hold or Mute toggle while session active and enabled).
     */
    fun handleVolumeDownKey(isDown: Boolean): Boolean
    fun updateProfile(riderName: String, avatarId: Int)
    fun updateSettings(block: (IntercomConfig) -> IntercomConfig)
    fun dismissNudgeBanner()
    fun clearJoinRejection()
    fun exportDiagnosticsText(): String
}

/**
 * Pure JVM-testable helpers supporting [IntercomController] contract invariants.
 */
object IntercomControllerHelpers {

    /**
     * Normalizes [gain] into a clamped `50..300` percentage whether callers pass a linear factor
     * (`0.5f..3.0f`) or a percentage (`50f..300f`).
     */
    fun normalizeMicGainToPercent(gain: Float): Int {
        if (gain.isNaN() || gain.isInfinite()) return 120
        val pct = if (gain <= 10f) {
            (gain * 100f).roundToInt()
        } else {
            gain.roundToInt()
        }
        return pct.coerceIn(50, 300)
    }

    /**
     * Resolves a [NearbyRoomInfo] + optional user-entered PIN into [TransportHints] ready for
     * silent Wi-Fi Direct or fast LAN UDP join.
     */
    fun buildHintsForNearbyRoom(room: NearbyRoomInfo, pin: String): TransportHints {
        val normPin = PacketProtocol.normalizePin(pin)
        val p2pPass = if (room.p2pSsid.isNotBlank() && room.p2pSalt.isNotBlank()) {
            QrPayloadCodec.deriveP2pPassphrase(normPin, room.p2pSalt)
        } else {
            ""
        }
        return TransportHints(
            roomName = room.roomName,
            hostName = room.hostName,
            p2pSsid = room.p2pSsid,
            p2pPassphrase = p2pPass,
            lanHostIp = room.lanIp,
            lanPort = room.lanPort.takeIf { it in 1..65535 } ?: QrPayloadCodec.DEFAULT_LAN_PORT
        )
    }

    /**
     * Converts a decoded [QrPayloadCodec.JoinPayload] into [TransportHints].
     */
    fun buildHintsFromQr(payload: QrPayloadCodec.JoinPayload): TransportHints {
        return TransportHints(
            roomName = payload.roomName,
            hostName = payload.hostName,
            p2pSsid = payload.p2pSsid,
            p2pPassphrase = payload.p2pPassphrase,
            lanHostIp = payload.lanIp,
            lanPort = payload.lanPort.takeIf { it in 1..65535 } ?: QrPayloadCodec.DEFAULT_LAN_PORT,
            btMacAddress = payload.btAddress,
            internetRoomCode = payload.internetRoomCode,
            internetRelayUrl = payload.internetRelayUrl
        )
    }

    /**
     * Builds a [RecentRoom] record for 1-tap Lobby Quick Reconnect.
     */
    fun buildRecentRoom(
        roomPin: String,
        roomName: String,
        partnerName: String,
        wasHost: Boolean,
        activeTransport: TransportId?,
        hints: TransportHints,
        connectedAtMs: Long
    ): RecentRoom {
        return RecentRoom(
            roomPin = PacketProtocol.normalizePin(roomPin),
            roomName = roomName.trim().take(24),
            partnerName = partnerName.trim().take(24),
            wasHost = wasHost,
            lastTransport = activeTransport,
            btAddress = hints.btMacAddress.trim().uppercase(),
            lanIp = hints.lanHostIp.trim(),
            lanPort = hints.lanPort.takeIf { it in 1..65535 } ?: QrPayloadCodec.DEFAULT_LAN_PORT,
            internetRoomCode = hints.internetRoomCode.trim().uppercase(),
            lastConnectedAtMs = connectedAtMs
        )
    }

    /**
     * Computes high-level [TransportHealth] for the Active Room header pill.
     */
    fun computeTransportHealth(
        phase: SessionPhase,
        transportState: TransportState,
        connectedPeerCount: Int,
        isHost: Boolean,
        rttMs: Int?
    ): TransportHealth {
        if (phase == SessionPhase.LOBBY || phase == SessionPhase.LOOPBACK_TEST) {
            return TransportHealth.IDLE
        }
        return when (transportState) {
            TransportState.ERROR, TransportState.UNCONFIGURED -> TransportHealth.ERROR
            TransportState.CONNECTED -> {
                if (!isHost && phase == SessionPhase.CONNECTING) {
                    TransportHealth.RECONNECTING
                } else if (rttMs != null && rttMs > 200) {
                    TransportHealth.DEGRADED
                } else {
                    TransportHealth.OPTIMAL
                }
            }
            TransportState.STARTING, TransportState.SEARCHING, TransportState.CONNECTING -> {
                if (phase == SessionPhase.ACTIVE && (connectedPeerCount > 0 || !isHost)) {
                    TransportHealth.RECONNECTING
                } else if (isHost && transportState == TransportState.SEARCHING) {
                    TransportHealth.OPTIMAL
                } else {
                    TransportHealth.RECONNECTING
                }
            }
            TransportState.STOPPED -> TransportHealth.IDLE
        }
    }

    /**
     * Formats a concise, copy-ready English diagnostic summary for support or field testing.
     */
    fun formatDiagnosticsReport(
        roomState: RoomUiState,
        config: IntercomConfig,
        diagnostics: List<DiagnosticEvent>,
        appVersion: String = "1.0.0",
        deviceInfo: String = "Android"
    ): String {
        val timeFmt = SimpleDateFormat("HH:mm:ss", Locale.US)
        return buildString {
            appendLine("=== MotoHertz Diagnostics ===")
            appendLine("App: MotoHertz v$appVersion | Device: $deviceInfo")
            appendLine(
                "Session: phase=${roomState.phase.name}, role=${if (roomState.isHost) "HOST" else "CLIENT"}, " +
                    "room=\"${roomState.roomName.ifBlank { "Unnamed" }}\", pin=${roomState.roomPin}, " +
                    "riders=${roomState.totalRiderCount}"
            )
            appendLine(
                "Transport: active=${roomState.activeTransport?.label ?: "None"} " +
                    "(${roomState.transportState.label} / ${roomState.transportHealth.label}), " +
                    "preset=${config.transportPreset.label}, rtt=${roomState.rttMs?.let { "${it}ms" } ?: "N/A"}"
            )
            appendLine(
                "Audio: route=${roomState.audioRouteInfo.displayDeviceName} " +
                    "(${roomState.audioRouteInfo.deviceType.label}), " +
                    "micInput=${config.micInputMode.label} -> ${roomState.audioRouteInfo.displayMicName} " +
                    "(${roomState.audioRouteInfo.micDeviceType.label}), " +
                    "mode=${roomState.localMicMode.label}, muted=${roomState.isMuted}, " +
                    "wind=${config.windFilterLevel.label} (${config.windFilterLevel.cutoffHz}Hz), " +
                    "vox=${config.voxThresholdDb}dBFS, adaptive=${config.adaptiveWindFloor}, " +
                    "gain=${config.micGainPercent}%"
            )
            appendLine(
                "Thermal: tier=${roomState.thermalTier.label}, eco=${roomState.isEcoMode}, " +
                    "temp=${roomState.localTempC?.let { String.format(Locale.US, "%.1f°C", it) } ?: "N/A"}"
            )
            if (roomState.participants.isNotEmpty()) {
                appendLine("--- Participants (${roomState.participants.size}) ---")
                for (p in roomState.participants) {
                    appendLine(
                        "  #${p.peerId} ${p.displayName} [${p.role.label}]" +
                            (if (p.isSelf) " (YOU)" else "") +
                            " mic=${p.micMode.label} muted=${p.isMuted} onCall=${p.isOnCall}" +
                            " rtt=${p.rttMs?.let { "${it}ms" } ?: "-"}" +
                            " bat=${p.batteryPct?.let { "$it%" } ?: "-"}"
                    )
                }
            }
            if (roomState.quickFixes.isNotEmpty()) {
                appendLine("--- Active Quick Fixes ---")
                for (fix in roomState.quickFixes) {
                    appendLine("  * ${fix.buttonLabel} (${fix.name})")
                }
            }
            appendLine("--- Recent Events (${diagnostics.size}) ---")
            if (diagnostics.isEmpty()) {
                appendLine("  (none)")
            } else {
                for (ev in diagnostics.takeLast(30)) {
                    val ts = if (ev.timestampMs > 1_000_000_000_000L) {
                        timeFmt.format(Date(ev.timestampMs))
                    } else {
                        "${ev.timestampMs}ms"
                    }
                    val tr = ev.transport?.label ?: "System"
                    appendLine("  [$ts] [${ev.severity.name}] [$tr] ${ev.code.name}: ${ev.message}")
                }
            }
        }
    }
}
