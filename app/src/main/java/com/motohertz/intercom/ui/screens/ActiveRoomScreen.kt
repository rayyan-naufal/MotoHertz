package com.motohertz.intercom.ui.screens

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ExitToApp
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material.icons.rounded.BatteryStd
import androidx.compose.material.icons.rounded.BluetoothAudio
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Headphones
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.MicOff
import androidx.compose.material.icons.rounded.NotificationsActive
import androidx.compose.material.icons.rounded.PhoneInTalk
import androidx.compose.material.icons.rounded.QrCode2
import androidx.compose.material.icons.rounded.SportsMotorsports
import androidx.compose.material.icons.rounded.TouchApp
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.motohertz.intercom.core.PacketProtocol
import com.motohertz.intercom.data.MicMode
import com.motohertz.intercom.domain.AudioRouteInfo
import com.motohertz.intercom.domain.NudgeBanner
import com.motohertz.intercom.domain.Participant
import com.motohertz.intercom.domain.ParticipantRole
import com.motohertz.intercom.domain.QuickFixAction
import com.motohertz.intercom.domain.RiderAvatars
import com.motohertz.intercom.domain.RidingMode
import com.motohertz.intercom.domain.RoomUiState
import com.motohertz.intercom.domain.RouteDeviceType
import com.motohertz.intercom.domain.SessionPhase
import com.motohertz.intercom.domain.ThermalTier
import com.motohertz.intercom.domain.TransportHealth
import com.motohertz.intercom.transport.TransportId
import com.motohertz.intercom.transport.TransportState
import com.motohertz.intercom.ui.components.ConnectionHealthPill
import com.motohertz.intercom.ui.components.MicModeSegmentedControl
import com.motohertz.intercom.ui.components.MotoCard
import com.motohertz.intercom.ui.components.MotoSectionHeader
import com.motohertz.intercom.ui.components.QuickFixBanner
import com.motohertz.intercom.ui.components.RiderAvatarBadge
import com.motohertz.intercom.ui.components.SignalQualityBars
import com.motohertz.intercom.ui.components.ThermalChip
import com.motohertz.intercom.ui.theme.MotoColors
import com.motohertz.intercom.ui.theme.MotoHertzTheme
import com.motohertz.intercom.ui.theme.MotoRadii
import com.motohertz.intercom.ui.theme.MotoShapes
import com.motohertz.intercom.ui.theme.MotoSpacing
import com.motohertz.intercom.ui.theme.MotoTextStyles
import com.motohertz.intercom.ui.theme.MotoTypography

/**
 * Pure JVM-testable helpers for Active Room roster ordering, status pills, and voice orb copy.
 */
object ActiveRoomHelpers {
    enum class RosterLayoutMode {
        SOLO_WAITING,
        DUO_HERO,
        GROUP_GRID
    }

    fun selectRosterLayout(participantCount: Int): RosterLayoutMode = when {
        participantCount <= 1 -> RosterLayoutMode.SOLO_WAITING
        participantCount == 2 -> RosterLayoutMode.DUO_HERO
        else -> RosterLayoutMode.GROUP_GRID
    }

    /**
     * Orders participants deterministically: Self first (left card in Duo), then Host, then peers by peerId.
     */
    fun sortParticipantsForDisplay(participants: List<Participant>): List<Participant> {
        return participants.sortedWith(
            compareByDescending<Participant> { it.isSelf }
                .thenByDescending { it.role == ParticipantRole.HOST }
                .thenBy { it.peerId }
        )
    }

    fun formatPinSpaced(pin: String): String {
        val norm = PacketProtocol.normalizePin(pin)
        return norm.toCharArray().joinToString(" ")
    }

    fun participantStatusLabel(participant: Participant): String = when {
        participant.isOnCall -> "ON CALL"
        participant.isMuted -> "MUTED"
        participant.isReconnecting -> "RECONNECTING"
        participant.isTalking -> "SPEAKING"
        participant.micMode == MicMode.VOX -> "READY (VOX)"
        participant.micMode == MicMode.PTT -> "READY (PTT)"
        else -> "MIC LIVE"
    }

    fun shortOutputRouteLabel(audioRoute: AudioRouteInfo): String = when {
        audioRoute.isCallPaused -> "On Call"
        audioRoute.isBluetoothConnected -> "BT TWS"
        audioRoute.deviceType == RouteDeviceType.WIRED_HEADSET -> "Headset"
        audioRoute.deviceType == RouteDeviceType.EARPIECE -> "Earpiece"
        else -> "Speaker"
    }

    fun shouldConfirmLeave(roomState: RoomUiState): Boolean {
        return roomState.isHost && roomState.connectedPeerCount > 0
    }

    fun shouldShowInlineQuickFix(roomState: RoomUiState): Boolean {
        return roomState.quickFixes.isNotEmpty() &&
            roomState.transportHealth != TransportHealth.OPTIMAL &&
            roomState.transportHealth != TransportHealth.IDLE
    }

    fun quickFixTitle(action: QuickFixAction): String = when (action) {
        QuickFixAction.ENABLE_WIFI -> "Wi-Fi is turned off"
        QuickFixAction.ENABLE_BLUETOOTH -> "Bluetooth is turned off"
        QuickFixAction.ENABLE_LOCATION_SERVICES -> "Location Services required for discovery"
        QuickFixAction.GRANT_PERMISSIONS -> "Missing intercom permissions"
        QuickFixAction.SWITCH_TO_LAN_HOTSPOT -> "Try Hotspot / LAN connection"
        QuickFixAction.SWITCH_TO_BLUETOOTH -> "Switch to Bluetooth fallback"
        QuickFixAction.SWITCH_TO_INTERNET -> "Switch to Internet Relay fallback"
        QuickFixAction.OPEN_BLUETOOTH_PAIRING -> "No paired partner phone found"
        QuickFixAction.FIX_BATTERY_OPTIMIZATION -> "Battery restriction detected"
        QuickFixAction.OPEN_OEM_AUTOSTART -> "Enable background Autostart"
        QuickFixAction.RESET_WIFI_DIRECT -> "Wi-Fi Direct link stalled"
        QuickFixAction.CONFIGURE_INTERNET_RELAY -> "Internet Relay server not set"
    }
}

/**
 * In-Ride Active Room Cockpit (`ActiveRoomScreen`) on pure `#000000` AMOLED canvas.
 *
 * Thermal & zero-recomposition guardrails:
 * - ZERO `rememberInfiniteTransition` idle animations (0 fps static canvas when silent).
 * - Speaking ring animates strictly via one-shot state transition ONLY when
 *   `participant.isTalking && !roomState.isEcoMode`.
 * - Does NOT collect 15 Hz `AudioMeterState` (kept strictly inside `VoxCalibratorSheet`).
 * - Zero modal `AlertDialog`s while riding (uses non-blocking inline banners & bottom sheets).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ActiveRoomScreen(
    roomState: RoomUiState,
    onSetMicMode: (MicMode) -> Unit,
    onToggleMute: () -> Unit,
    onPttChanged: (Boolean) -> Unit,
    onSendNudge: (targetPeerId: Int) -> Unit,
    onDismissNudgeBanner: () -> Unit,
    onOpenQrInvite: () -> Unit,
    onOpenDiagnostics: () -> Unit,
    onOpenAudioOutput: () -> Unit,
    onOpenVoxCalibrator: () -> Unit,
    onSelectRidingMode: (RidingMode) -> Unit,
    onQuickFix: (QuickFixAction) -> Unit,
    onLeaveRoom: () -> Unit,
    modifier: Modifier = Modifier,
    onRetryConnection: () -> Unit = {}
) {
    var showHostLeaveConfirm by rememberSaveable { mutableStateOf(false) }
    var showRideModePicker by rememberSaveable { mutableStateOf(false) }

    val sortedParticipants = remember(roomState.participants) {
        ActiveRoomHelpers.sortParticipantsForDisplay(roomState.participants)
    }
    val rosterLayout = ActiveRoomHelpers.selectRosterLayout(sortedParticipants.size)

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(MotoColors.Canvas)
            .safeDrawingPadding()
            .padding(horizontal = MotoSpacing.ScreenHorizontal, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        // 1. Top Cockpit Header Bar
        ActiveRoomTopBar(
            roomState = roomState,
            onOpenQrInvite = onOpenQrInvite,
            onOpenDiagnostics = onOpenDiagnostics,
            onTapLeave = {
                if (ActiveRoomHelpers.shouldConfirmLeave(roomState)) {
                    showHostLeaveConfirm = !showHostLeaveConfirm
                } else {
                    onLeaveRoom()
                }
            }
        )

        // Non-blocking Host Leave Confirmation Banner (zero AlertDialog while riding)
        if (showHostLeaveConfirm && ActiveRoomHelpers.shouldConfirmLeave(roomState)) {
            HostLeaveConfirmBanner(
                peerCount = roomState.connectedPeerCount,
                onCancel = { showHostLeaveConfirm = false },
                onConfirmEnd = {
                    showHostLeaveConfirm = false
                    onLeaveRoom()
                }
            )
        }

        // 2. Inline Nudge, Thermal & Quick-Fix Banners
        roomState.activeNudgeBanner?.let { banner ->
            NudgeAlertBanner(
                banner = banner,
                onDismiss = onDismissNudgeBanner
            )
        }

        if (roomState.showThermalChip) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                ThermalChip(
                    tempCelsius = roomState.localTempC,
                    tier = roomState.thermalTier
                )
                if (roomState.isEcoMode) {
                    Text(
                        text = "Phone warm — lock screen or use Pocket Lock to cool fast.",
                        style = MotoTextStyles.MicroCaption,
                        color = MotoColors.TextSecondary,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                }
            }
        }

        if (ActiveRoomHelpers.shouldShowInlineQuickFix(roomState)) {
            val topFix = roomState.quickFixes.first()
            QuickFixBanner(
                action = topFix,
                title = ActiveRoomHelpers.quickFixTitle(topFix),
                subtitle = roomState.statusDetail,
                onFix = { onQuickFix(topFix) }
            )
        }

        // 3. Adaptive Participant Roster + Voice Control Stage
        Column(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            MotoSectionHeader(
                title = "In Room",
                trailingText = "${sortedParticipants.size.coerceAtLeast(1)} / ${PacketProtocol.MAX_ROOM_PEERS} Riders"
            )

            when (rosterLayout) {
                ActiveRoomHelpers.RosterLayoutMode.SOLO_WAITING -> {
                    SoloWaitingRoster(
                        selfParticipant = sortedParticipants.firstOrNull(),
                        roomState = roomState,
                        onOpenQrInvite = onOpenQrInvite,
                        onRetryConnection = onRetryConnection
                    )
                }

                ActiveRoomHelpers.RosterLayoutMode.DUO_HERO -> {
                    DuoHeroRoster(
                        left = sortedParticipants[0],
                        right = sortedParticipants[1],
                        isEcoMode = roomState.isEcoMode,
                        onSendNudge = onSendNudge
                    )
                }

                ActiveRoomHelpers.RosterLayoutMode.GROUP_GRID -> {
                    GroupGridRoster(
                        participants = sortedParticipants,
                        isEcoMode = roomState.isEcoMode,
                        onSendNudge = onSendNudge
                    )
                }
            }

            Spacer(modifier = Modifier.height(2.dp))

            // 4. Interactive Voice Control Area
            MicModeSegmentedControl(
                selected = roomState.localMicMode,
                onSelect = onSetMicMode,
                isEcoLockedOpenMic = roomState.isEcoMode,
                modifier = Modifier.fillMaxWidth()
            )

            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 4.dp),
                contentAlignment = Alignment.Center
            ) {
                VoiceActionOrb(
                    roomState = roomState,
                    onToggleMute = onToggleMute,
                    onPttChanged = onPttChanged
                )
            }
        }

        // 5. 4-Action Ergonomic Bottom Dock (>=56dp touch targets)
        ActiveRoomBottomDock(
            isMuted = roomState.isMuted,
            audioRoute = roomState.audioRouteInfo,
            onToggleMute = onToggleMute,
            onOpenAudioOutput = onOpenAudioOutput,
            onOpenVoxCalibrator = onOpenVoxCalibrator,
            onOpenRideModePicker = { showRideModePicker = true }
        )
    }

    if (showRideModePicker) {
        RideModePickerSheet(
            onDismiss = { showRideModePicker = false },
            onSelectMode = { mode ->
                showRideModePicker = false
                onSelectRidingMode(mode)
            }
        )
    }
}

@Composable
private fun ActiveRoomTopBar(
    roomState: RoomUiState,
    onOpenQrInvite: () -> Unit,
    onOpenDiagnostics: () -> Unit,
    onTapLeave: () -> Unit
) {
    val roomTitle = roomState.roomName.ifBlank { "MotoHertz" }
    val normalizedPin = PacketProtocol.normalizePin(roomState.roomPin)

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            // Room Name + Tappable PIN Pill (opens QR Invite Sheet)
            Surface(
                onClick = onOpenQrInvite,
                modifier = Modifier
                    .weight(1f)
                    .height(40.dp),
                shape = MotoRadii.PillShape,
                color = MotoColors.SurfaceCard,
                border = BorderStroke(1.dp, MotoColors.StrokeSubtle),
                tonalElevation = 0.dp
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Text(
                        text = roomTitle,
                        style = MotoTextStyles.LabelPill,
                        color = MotoColors.TextPrimary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false)
                    )
                    Text(
                        text = "|",
                        style = MotoTextStyles.MicroCaption,
                        color = MotoColors.StrokeStrong
                    )
                    Text(
                        text = "PIN $normalizedPin",
                        style = MotoTextStyles.LabelPill,
                        color = MotoColors.Emerald,
                        maxLines = 1
                    )
                }
            }

            // Invite QR Icon Button (Host only)
            if (roomState.isHost) {
                Surface(
                    onClick = onOpenQrInvite,
                    modifier = Modifier.size(40.dp),
                    shape = CircleShape,
                    color = MotoColors.SurfaceCard,
                    border = BorderStroke(1.dp, MotoColors.StrokeSubtle),
                    tonalElevation = 0.dp
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            imageVector = Icons.Rounded.QrCode2,
                            contentDescription = "Show QR Invite",
                            tint = MotoColors.Cyan,
                            modifier = Modifier.size(20.dp)
                        )
                    }
                }
            }

            // Crimson Leave Room Button
            Surface(
                onClick = onTapLeave,
                modifier = Modifier.size(40.dp),
                shape = CircleShape,
                color = MotoColors.CrimsonContainer,
                border = BorderStroke(1.dp, MotoColors.Crimson.copy(alpha = 0.55f)),
                tonalElevation = 0.dp
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Rounded.ExitToApp,
                        contentDescription = "Leave Room",
                        tint = MotoColors.Crimson,
                        modifier = Modifier.size(20.dp)
                    )
                }
            }
        }

        // Second compact row: Connection Health Pill + TWS Quick Indicator
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            ConnectionHealthPill(
                health = roomState.transportHealth,
                transportLabel = roomState.activeTransport?.label ?: roomState.transportState.label,
                rttMs = roomState.rttMs,
                hasQuickFix = roomState.quickFixes.isNotEmpty(),
                onClick = onOpenDiagnostics
            )

            Text(
                text = roomState.audioRouteInfo.connectedTwsName
                    ?.takeIf { it.isNotBlank() && roomState.audioRouteInfo.isBluetoothConnected }
                    ?: roomState.audioRouteInfo.displayDeviceName,
                style = MotoTextStyles.MicroCaption,
                color = if (roomState.audioRouteInfo.isBluetoothConnected) {
                    MotoColors.Emerald
                } else {
                    MotoColors.TextSecondary
                },
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(start = 8.dp)
            )
        }
    }
}

@Composable
private fun HostLeaveConfirmBanner(
    peerCount: Int,
    onCancel: () -> Unit,
    onConfirmEnd: () -> Unit
) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = MotoShapes.medium,
        color = MotoColors.CrimsonContainer,
        border = BorderStroke(1.dp, MotoColors.Crimson.copy(alpha = 0.60f)),
        tonalElevation = 0.dp
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(
                text = "End room for $peerCount connected ${if (peerCount == 1) "rider" else "riders"}?",
                style = MotoTextStyles.LabelPill,
                color = MotoColors.TextPrimary,
                modifier = Modifier.weight(1f)
            )
            OutlinedButton(
                onClick = onCancel,
                shape = MotoRadii.PillShape,
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp),
                modifier = Modifier.defaultMinSize(minHeight = 34.dp),
                border = BorderStroke(1.dp, MotoColors.StrokeStrong)
            ) {
                Text(text = "Cancel", style = MotoTextStyles.MicroCaption, color = MotoColors.TextPrimary)
            }
            Button(
                onClick = onConfirmEnd,
                shape = MotoRadii.PillShape,
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 0.dp),
                modifier = Modifier.defaultMinSize(minHeight = 34.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = MotoColors.Crimson,
                    contentColor = MotoColors.TextPrimary
                )
            ) {
                Text(text = "End", style = MotoTextStyles.LabelPill)
            }
        }
    }
}

@Composable
private fun NudgeAlertBanner(
    banner: NudgeBanner,
    onDismiss: () -> Unit
) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = MotoShapes.medium,
        color = MotoColors.AmberContainer,
        border = BorderStroke(1.dp, MotoColors.Amber.copy(alpha = 0.55f)),
        tonalElevation = 0.dp
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Icon(
                imageVector = Icons.Rounded.NotificationsActive,
                contentDescription = null,
                tint = MotoColors.Amber,
                modifier = Modifier.size(20.dp)
            )
            Text(
                text = "${banner.fromName.ifBlank { "Partner" }} sent an attention chime!",
                style = MotoTypography.titleSmall,
                color = MotoColors.TextPrimary,
                modifier = Modifier.weight(1f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            IconButton(
                onClick = onDismiss,
                modifier = Modifier.size(30.dp)
            ) {
                Icon(
                    imageVector = Icons.Rounded.Close,
                    contentDescription = "Dismiss nudge",
                    tint = MotoColors.TextSecondary,
                    modifier = Modifier.size(16.dp)
                )
            }
        }
    }
}

@Composable
private fun SoloWaitingRoster(
    selfParticipant: Participant?,
    roomState: RoomUiState,
    onOpenQrInvite: () -> Unit,
    onRetryConnection: () -> Unit
) {
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        // Compact Self Strip
        if (selfParticipant != null) {
            val avatar = RiderAvatars.byId(selfParticipant.avatarId)
            MotoCard(
                modifier = Modifier.fillMaxWidth(),
                accentBorderColor = if (selfParticipant.isTalking) MotoColors.Emerald else null,
                contentPadding = PaddingValues(12.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    RiderAvatarBadge(
                        avatar = avatar,
                        isTalking = selfParticipant.isTalking,
                        isMuted = selfParticipant.isMuted,
                        isOnCall = selfParticipant.isOnCall,
                        isEcoMode = roomState.isEcoMode,
                        size = 42.dp
                    )
                    Column(modifier = Modifier.weight(1f)) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Text(
                                text = selfParticipant.displayName,
                                style = MotoTypography.titleSmall,
                                color = MotoColors.TextPrimary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            RoleTagChip(label = "YOU")
                            RoleTagChip(label = selfParticipant.role.label.uppercase())
                        }
                        Spacer(modifier = Modifier.height(2.dp))
                        ParticipantStatusPill(participant = selfParticipant)
                    }
                    selfParticipant.batteryPct?.let { pct ->
                        BatteryMiniReadout(percent = pct)
                    }
                }
            }
        }

        if (roomState.isHost) {
            // Prominent Waiting for Partner Card (0 fps static, zero spinner!)
            MotoCard(
                modifier = Modifier.fillMaxWidth(),
                accentBorderColor = MotoColors.Emerald.copy(alpha = 0.35f)
            ) {
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Text(
                        text = "ROOM PIN",
                        style = MotoTextStyles.SectionOverline,
                        color = MotoColors.TextDim
                    )
                    Text(
                        text = ActiveRoomHelpers.formatPinSpaced(roomState.roomPin),
                        style = MotoTextStyles.PinDisplay,
                        color = MotoColors.Emerald
                    )
                    Text(
                        text = "Waiting for riders to join...",
                        style = MotoTypography.titleSmall,
                        color = MotoColors.TextPrimary
                    )
                    Text(
                        text = "Visible on Nearby Radar · ${roomState.activeTransport?.label ?: "LAN & Wi-Fi Direct"}",
                        style = MotoTextStyles.MicroCaption,
                        color = MotoColors.TextSecondary,
                        textAlign = TextAlign.Center
                    )
                    Button(
                        onClick = onOpenQrInvite,
                        shape = MotoShapes.medium,
                        modifier = Modifier
                            .fillMaxWidth()
                            .defaultMinSize(minHeight = 48.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = MotoColors.Emerald,
                            contentColor = MotoColors.EmeraldOnPrimary
                        )
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.QrCode2,
                            contentDescription = null,
                            modifier = Modifier.size(20.dp)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(text = "Show QR Invite", style = MotoTypography.labelLarge)
                    }
                }
            }
        } else {
            // Client still waiting for Host JOIN_ACK handshake
            MotoCard(
                modifier = Modifier.fillMaxWidth(),
                accentBorderColor = MotoColors.Cyan.copy(alpha = 0.45f)
            ) {
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Text(
                        text = "JOINING ROOM",
                        style = MotoTextStyles.SectionOverline,
                        color = MotoColors.TextDim
                    )
                    Text(
                        text = ActiveRoomHelpers.formatPinSpaced(roomState.roomPin),
                        style = MotoTextStyles.PinDisplay,
                        color = MotoColors.Cyan
                    )
                    Text(
                        text = "Connecting to Host...",
                        style = MotoTypography.titleSmall,
                        color = MotoColors.TextPrimary
                    )
                    Text(
                        text = "${roomState.activeTransport?.label ?: "Searching"} · ${roomState.statusDetail}",
                        style = MotoTextStyles.MicroCaption,
                        color = MotoColors.TextSecondary,
                        textAlign = TextAlign.Center
                    )
                    OutlinedButton(
                        onClick = onRetryConnection,
                        shape = MotoShapes.medium,
                        modifier = Modifier
                            .fillMaxWidth()
                            .defaultMinSize(minHeight = 48.dp),
                        border = BorderStroke(1.dp, MotoColors.Cyan.copy(alpha = 0.6f))
                    ) {
                        Text(
                            text = "Retry Connection",
                            style = MotoTypography.labelLarge,
                            color = MotoColors.Cyan
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun DuoHeroRoster(
    left: Participant,
    right: Participant,
    isEcoMode: Boolean,
    onSendNudge: (Int) -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        DuoParticipantHeroCard(
            participant = left,
            isEcoMode = isEcoMode,
            onSendNudge = onSendNudge,
            modifier = Modifier.weight(1f)
        )
        DuoParticipantHeroCard(
            participant = right,
            isEcoMode = isEcoMode,
            onSendNudge = onSendNudge,
            modifier = Modifier.weight(1f)
        )
    }
}

@Composable
private fun DuoParticipantHeroCard(
    participant: Participant,
    isEcoMode: Boolean,
    onSendNudge: (Int) -> Unit,
    modifier: Modifier = Modifier
) {
    val avatar = RiderAvatars.byId(participant.avatarId)
    val activeSpeaking = participant.isTalking && !participant.isMuted && !participant.isOnCall

    val containerColor = when {
        activeSpeaking -> MotoColors.EmeraldContainer
        participant.isOnCall -> MotoColors.AmberContainer
        participant.isMuted -> Color(0xFF140B0C)
        else -> MotoColors.SurfaceCard
    }
    val borderColor = when {
        activeSpeaking -> MotoColors.Emerald
        participant.isOnCall -> MotoColors.Amber.copy(alpha = 0.65f)
        participant.isReconnecting -> MotoColors.Amber.copy(alpha = 0.70f)
        participant.isMuted -> MotoColors.Crimson.copy(alpha = 0.45f)
        else -> MotoColors.StrokeSubtle
    }
    val borderWidth = if (activeSpeaking) 2.dp else 1.dp

    MotoCard(
        modifier = modifier.defaultMinSize(minHeight = 204.dp),
        containerColor = containerColor,
        accentBorderColor = borderColor,
        borderWidth = borderWidth,
        shape = RoundedCornerShape(MotoRadii.HeroCard),
        contentPadding = PaddingValues(12.dp)
    ) {
        // Top Row: Role Badge + Remote Nudge Bell
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                RoleTagChip(
                    label = if (participant.isSelf) "YOU" else participant.role.label.uppercase(),
                    accent = if (participant.isSelf) MotoColors.Cyan else MotoColors.TextSecondary
                )
                if (participant.isSelf && participant.role == ParticipantRole.HOST) {
                    RoleTagChip(label = "HOST", accent = MotoColors.Emerald)
                }
            }

            if (!participant.isSelf) {
                Surface(
                    onClick = { onSendNudge(participant.peerId) },
                    modifier = Modifier.size(32.dp),
                    shape = CircleShape,
                    color = MotoColors.AmberContainer,
                    border = BorderStroke(1.dp, MotoColors.Amber.copy(alpha = 0.55f)),
                    tonalElevation = 0.dp
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            imageVector = Icons.Rounded.NotificationsActive,
                            contentDescription = "Nudge ${participant.displayName}",
                            tint = MotoColors.Amber,
                            modifier = Modifier.size(16.dp)
                        )
                    }
                }
            } else {
                Spacer(modifier = Modifier.size(32.dp))
            }
        }

        Spacer(modifier = Modifier.height(8.dp))

        // Avatar + Callsign + Status Pill
        Column(
            modifier = Modifier.fillMaxWidth(),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            RiderAvatarBadge(
                avatar = avatar,
                isTalking = participant.isTalking,
                isMuted = participant.isMuted,
                isOnCall = participant.isOnCall,
                isEcoMode = isEcoMode,
                size = 60.dp
            )

            Text(
                text = participant.displayName,
                style = MotoTextStyles.CardHeroTitle,
                color = MotoColors.TextPrimary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )

            ParticipantStatusPill(participant = participant)
        }

        Spacer(modifier = Modifier.height(10.dp))

        // Bottom Telemetry Strip (Signal + Battery + Conditional Thermal >=40°C)
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            if (!participant.isSelf) {
                SignalQualityBars(
                    quality = participant.signalQuality,
                    rttMs = participant.rttMs
                )
            } else {
                Text(
                    text = participant.micMode.label,
                    style = MotoTextStyles.MicroCaption,
                    color = MotoColors.TextDim
                )
            }

            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                if (participant.showThermalChip) {
                    ThermalChip(
                        tempCelsius = participant.tempCelsius,
                        tier = if (participant.isThermalEco) ThermalTier.ECO else ThermalTier.WARM
                    )
                }
                participant.batteryPct?.let { pct ->
                    BatteryMiniReadout(percent = pct)
                }
            }
        }
    }
}

@Composable
private fun GroupGridRoster(
    participants: List<Participant>,
    isEcoMode: Boolean,
    onSendNudge: (Int) -> Unit
) {
    val rows = remember(participants) { participants.chunked(2) }
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        rows.forEach { rowItems ->
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                rowItems.forEach { participant ->
                    CompactGroupParticipantCard(
                        participant = participant,
                        isEcoMode = isEcoMode,
                        onSendNudge = onSendNudge,
                        modifier = Modifier.weight(1f)
                    )
                }
                if (rowItems.size == 1) {
                    Spacer(modifier = Modifier.weight(1f))
                }
            }
        }
    }
}

@Composable
private fun CompactGroupParticipantCard(
    participant: Participant,
    isEcoMode: Boolean,
    onSendNudge: (Int) -> Unit,
    modifier: Modifier = Modifier
) {
    val avatar = RiderAvatars.byId(participant.avatarId)
    val activeSpeaking = participant.isTalking && !participant.isMuted && !participant.isOnCall

    val containerColor = when {
        activeSpeaking -> MotoColors.EmeraldContainer
        participant.isOnCall -> MotoColors.AmberContainer
        participant.isMuted -> Color(0xFF140B0C)
        else -> MotoColors.SurfaceCard
    }
    val borderColor = when {
        activeSpeaking -> MotoColors.Emerald
        participant.isOnCall || participant.isReconnecting -> MotoColors.Amber.copy(alpha = 0.60f)
        participant.isMuted -> MotoColors.Crimson.copy(alpha = 0.45f)
        else -> MotoColors.StrokeSubtle
    }

    MotoCard(
        modifier = modifier.defaultMinSize(minHeight = 92.dp),
        containerColor = containerColor,
        accentBorderColor = borderColor,
        borderWidth = if (activeSpeaking) 1.5.dp else 1.dp,
        shape = MotoShapes.medium,
        contentPadding = PaddingValues(10.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            RiderAvatarBadge(
                avatar = avatar,
                isTalking = participant.isTalking,
                isMuted = participant.isMuted,
                isOnCall = participant.isOnCall,
                isEcoMode = isEcoMode,
                size = 40.dp
            )
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = participant.displayName,
                    style = MotoTypography.titleSmall,
                    color = MotoColors.TextPrimary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Spacer(modifier = Modifier.height(2.dp))
                ParticipantStatusPill(participant = participant, compact = true)
            }
            if (!participant.isSelf) {
                Surface(
                    onClick = { onSendNudge(participant.peerId) },
                    modifier = Modifier.size(30.dp),
                    shape = CircleShape,
                    color = MotoColors.AmberContainer,
                    border = BorderStroke(1.dp, MotoColors.Amber.copy(alpha = 0.50f)),
                    tonalElevation = 0.dp
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            imageVector = Icons.Rounded.NotificationsActive,
                            contentDescription = "Nudge ${participant.displayName}",
                            tint = MotoColors.Amber,
                            modifier = Modifier.size(14.dp)
                        )
                    }
                }
            }
        }

        Spacer(modifier = Modifier.height(6.dp))

        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                RoleTagChip(
                    label = if (participant.isSelf) "YOU" else participant.role.label.uppercase()
                )
                if (!participant.isSelf && participant.rttMs != null) {
                    Text(
                        text = "${participant.rttMs}ms",
                        style = MotoTextStyles.MicroCaption,
                        color = MotoColors.TextDim
                    )
                }
            }

            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                if (participant.showThermalChip) {
                    ThermalChip(
                        tempCelsius = participant.tempCelsius,
                        tier = if (participant.isThermalEco) ThermalTier.ECO else ThermalTier.WARM
                    )
                }
                participant.batteryPct?.let { pct ->
                    BatteryMiniReadout(percent = pct)
                }
            }
        }
    }
}

@Composable
private fun ParticipantStatusPill(
    participant: Participant,
    compact: Boolean = false
) {
    val label = ActiveRoomHelpers.participantStatusLabel(participant)
    val activeSpeaking = participant.isTalking && !participant.isMuted && !participant.isOnCall

    val bg = when {
        participant.isOnCall -> MotoColors.Amber
        participant.isMuted -> MotoColors.CrimsonContainer
        participant.isReconnecting -> MotoColors.AmberContainer
        activeSpeaking -> MotoColors.Emerald
        else -> MotoColors.SurfacePill
    }
    val fg = when {
        participant.isOnCall -> MotoColors.AmberOnTertiary
        participant.isMuted -> MotoColors.Crimson
        participant.isReconnecting -> MotoColors.Amber
        activeSpeaking -> MotoColors.EmeraldOnPrimary
        else -> MotoColors.TextSecondary
    }

    Box(
        modifier = Modifier
            .clip(MotoRadii.PillShape)
            .background(bg)
            .padding(horizontal = if (compact) 7.dp else 10.dp, vertical = 3.dp)
    ) {
        Text(
            text = label,
            style = if (compact) MotoTextStyles.MicroCaption else MotoTextStyles.LabelPill,
            color = fg,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
private fun RoleTagChip(
    label: String,
    accent: Color = MotoColors.TextSecondary
) {
    Box(
        modifier = Modifier
            .clip(MotoRadii.PillShape)
            .background(MotoColors.SurfacePill)
            .padding(horizontal = 6.dp, vertical = 2.dp)
    ) {
        Text(
            text = label,
            style = MotoTextStyles.MicroCaption,
            color = accent,
            maxLines = 1
        )
    }
}

@Composable
private fun BatteryMiniReadout(percent: Int) {
    val color = when {
        percent <= 15 -> MotoColors.Crimson
        percent <= 30 -> MotoColors.Amber
        else -> MotoColors.TextSecondary
    }
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(2.dp)
    ) {
        Icon(
            imageVector = Icons.Rounded.BatteryStd,
            contentDescription = null,
            tint = color,
            modifier = Modifier.size(12.dp)
        )
        Text(
            text = "$percent%",
            style = MotoTextStyles.MicroCaption,
            color = color
        )
    }
}

/**
 * Center ergonomic Voice Action Orb (`158dp` diameter touch zone).
 * - PTT: press-and-hold (`detectTapGestures(onPress = ...)` with guaranteed `finally` release)
 * - VOX / Open Mic: live state orb, single tap toggles Mute.
 * - Zero infinite idle animations.
 */
@Composable
private fun VoiceActionOrb(
    roomState: RoomUiState,
    onToggleMute: () -> Unit,
    onPttChanged: (Boolean) -> Unit
) {
    val latestOnPttChanged by rememberUpdatedState(onPttChanged)
    val latestOnToggleMute by rememberUpdatedState(onToggleMute)

    val isPttMode = roomState.localMicMode == MicMode.PTT
    val isActiveTx = when {
        roomState.isOnCall -> false
        roomState.isMuted -> false
        isPttMode -> roomState.isPttPressed
        roomState.localMicMode == MicMode.VOX -> roomState.isTransmitting || roomState.isVoxOpen
        else -> true
    }

    val targetFill = when {
        roomState.isOnCall -> MotoColors.AmberContainer
        roomState.isMuted -> MotoColors.CrimsonContainer
        isPttMode && roomState.isPttPressed -> MotoColors.Emerald
        isActiveTx -> MotoColors.EmeraldContainer
        else -> MotoColors.SurfaceCard
    }
    val targetBorder = when {
        roomState.isOnCall -> MotoColors.Amber
        roomState.isMuted -> MotoColors.Crimson
        isActiveTx -> MotoColors.Emerald
        else -> MotoColors.StrokeStrong
    }
    val contentColor = when {
        roomState.isOnCall -> MotoColors.Amber
        roomState.isMuted -> MotoColors.Crimson
        isPttMode && roomState.isPttPressed -> MotoColors.EmeraldOnPrimary
        isActiveTx -> MotoColors.Emerald
        else -> MotoColors.TextPrimary
    }

    val fillColor = if (roomState.isEcoMode) {
        targetFill
    } else {
        val anim by animateColorAsState(
            targetValue = targetFill,
            animationSpec = tween(durationMillis = 160),
            label = "orbFill"
        )
        anim
    }
    val borderColor = if (roomState.isEcoMode) {
        targetBorder
    } else {
        val anim by animateColorAsState(
            targetValue = targetBorder,
            animationSpec = tween(durationMillis = 160),
            label = "orbBorder"
        )
        anim
    }

    val headline = when {
        roomState.isOnCall -> "ON PHONE CALL"
        roomState.isMuted -> "MUTED"
        isPttMode && roomState.isPttPressed -> "TRANSMITTING"
        isPttMode -> "HOLD TO TALK"
        roomState.localMicMode == MicMode.VOX && isActiveTx -> "TRANSMITTING VOICE"
        roomState.localMicMode == MicMode.VOX -> "GATE CLOSED"
        else -> "MIC LIVE"
    }
    val subtext = when {
        roomState.isOnCall -> "Auto-resumes after call"
        roomState.isMuted -> "Tap to Unmute"
        isPttMode && roomState.isPttPressed -> "Release to listen"
        isPttMode -> "Press & hold or Vol Down"
        roomState.localMicMode == MicMode.VOX && isActiveTx -> "Tap to Mute"
        roomState.localMicMode == MicMode.VOX -> "Wind Blocked · Tap to Mute"
        else -> "Open Mic · Tap to Mute"
    }
    val icon = when {
        roomState.isOnCall -> Icons.Rounded.PhoneInTalk
        roomState.isMuted -> Icons.Rounded.MicOff
        else -> Icons.Rounded.Mic
    }

    val interactionModifier = if (roomState.isOnCall) {
        Modifier
    } else if (isPttMode && !roomState.isMuted) {
        Modifier.pointerInput(Unit) {
            detectTapGestures(
                onPress = {
                    latestOnPttChanged(true)
                    try {
                        tryAwaitRelease()
                    } finally {
                        latestOnPttChanged(false)
                    }
                }
            )
        }
    } else {
        Modifier.clickable(role = Role.Button) { latestOnToggleMute() }
    }

    Box(
        modifier = Modifier
            .size(158.dp)
            .clip(CircleShape)
            .background(fillColor)
            .then(interactionModifier),
        contentAlignment = Alignment.Center
    ) {
        // Precision ring + subtle VOX standby top arc drawn in Canvas (0 fps idle)
        Canvas(modifier = Modifier.fillMaxSize()) {
            val strokePx = if (isActiveTx) 3.dp.toPx() else 2.5.dp.toPx()
            val inset = strokePx / 2f
            val arcSize = Size(size.width - strokePx, size.height - strokePx)
            drawArc(
                color = borderColor,
                startAngle = 0f,
                sweepAngle = 360f,
                useCenter = false,
                topLeft = Offset(inset, inset),
                size = arcSize,
                style = Stroke(width = strokePx)
            )
            if (roomState.localMicMode == MicMode.VOX && !isActiveTx && !roomState.isMuted && !roomState.isOnCall) {
                drawArc(
                    color = MotoColors.Emerald.copy(alpha = 0.65f),
                    startAngle = -130f,
                    sweepAngle = 80f,
                    useCenter = false,
                    topLeft = Offset(inset, inset),
                    size = arcSize,
                    style = Stroke(width = strokePx, cap = StrokeCap.Round)
                )
            }
        }

        Column(
            modifier = Modifier.padding(horizontal = 16.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(5.dp)
        ) {
            Icon(
                imageVector = icon,
                contentDescription = headline,
                tint = contentColor,
                modifier = Modifier.size(30.dp)
            )
            Text(
                text = headline,
                style = MotoTextStyles.VoiceOrbLabel,
                color = contentColor,
                textAlign = TextAlign.Center,
                maxLines = 2
            )
            Text(
                text = subtext,
                style = MotoTextStyles.MicroCaption,
                color = if (isPttMode && roomState.isPttPressed) {
                    MotoColors.EmeraldOnPrimary.copy(alpha = 0.80f)
                } else {
                    MotoColors.TextSecondary
                },
                textAlign = TextAlign.Center,
                maxLines = 2
            )
        }
    }
}

/**
 * Ergonomic 4-Action Bottom Dock (`>=56dp` touch targets):
 * 1. Mute / Unmute
 * 2. Output (live route icon & short label)
 * 3. Audio / VOX
 * 4. Ride Mode (Pocket Lock / Glove HUD)
 */
@Composable
private fun ActiveRoomBottomDock(
    isMuted: Boolean,
    audioRoute: AudioRouteInfo,
    onToggleMute: () -> Unit,
    onOpenAudioOutput: () -> Unit,
    onOpenVoxCalibrator: () -> Unit,
    onOpenRideModePicker: () -> Unit
) {
    val outputIcon = when {
        audioRoute.isBluetoothConnected -> Icons.Rounded.BluetoothAudio
        audioRoute.deviceType == RouteDeviceType.WIRED_HEADSET -> Icons.Rounded.Headphones
        else -> Icons.AutoMirrored.Rounded.VolumeUp
    }

    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(MotoRadii.HeroCard),
        color = MotoColors.SurfaceCard,
        border = BorderStroke(1.dp, MotoColors.StrokeSubtle),
        tonalElevation = 0.dp
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 6.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            DockActionItem(
                icon = if (isMuted) Icons.Rounded.MicOff else Icons.Rounded.Mic,
                label = if (isMuted) "Unmute" else "Mute",
                tint = if (isMuted) MotoColors.Crimson else MotoColors.TextPrimary,
                containerColor = if (isMuted) MotoColors.CrimsonContainer else Color.Transparent,
                borderColor = if (isMuted) MotoColors.Crimson.copy(alpha = 0.55f) else Color.Transparent,
                onClick = onToggleMute,
                modifier = Modifier.weight(1f)
            )
            DockActionItem(
                icon = outputIcon,
                label = ActiveRoomHelpers.shortOutputRouteLabel(audioRoute),
                tint = if (audioRoute.isBluetoothConnected) MotoColors.Emerald else MotoColors.Amber,
                containerColor = Color.Transparent,
                borderColor = Color.Transparent,
                onClick = onOpenAudioOutput,
                modifier = Modifier.weight(1f)
            )
            DockActionItem(
                icon = Icons.Rounded.Tune,
                label = "Audio / VOX",
                tint = MotoColors.Cyan,
                containerColor = Color.Transparent,
                borderColor = Color.Transparent,
                onClick = onOpenVoxCalibrator,
                modifier = Modifier.weight(1f)
            )
            DockActionItem(
                icon = Icons.Rounded.SportsMotorsports,
                label = "Ride Mode",
                tint = MotoColors.TextPrimary,
                containerColor = Color.Transparent,
                borderColor = Color.Transparent,
                onClick = onOpenRideModePicker,
                modifier = Modifier.weight(1f)
            )
        }
    }
}

@Composable
private fun DockActionItem(
    icon: ImageVector,
    label: String,
    tint: Color,
    containerColor: Color,
    borderColor: Color,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier
            .defaultMinSize(minHeight = 58.dp)
            .clip(MotoShapes.medium)
            .background(containerColor)
            .border(1.dp, borderColor, MotoShapes.medium)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(vertical = 8.dp, horizontal = 4.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        Icon(
            imageVector = icon,
            contentDescription = label,
            tint = tint,
            modifier = Modifier.size(22.dp)
        )
        Text(
            text = label,
            style = MotoTextStyles.MicroCaption,
            color = tint,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun RideModePickerSheet(
    onDismiss: () -> Unit,
    onSelectMode: (RidingMode) -> Unit
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        shape = MotoRadii.SheetTopShape,
        containerColor = MotoColors.SurfaceSheet,
        contentColor = MotoColors.TextPrimary,
        scrimColor = MotoColors.ScrimBlack,
        dragHandle = {
            Box(
                modifier = Modifier
                    .padding(top = 12.dp, bottom = 6.dp)
                    .size(width = 40.dp, height = 4.dp)
                    .clip(MotoRadii.PillShape)
                    .background(MotoColors.StrokeStrong)
            )
        }
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = MotoSpacing.ScreenHorizontal)
                .padding(top = 4.dp, bottom = 22.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Text(
                text = "Select Riding Mode",
                style = MotoTextStyles.SheetTitle,
                color = MotoColors.TextPrimary
            )
            Text(
                text = "Optimize controls for jacket pocket or handlebar mount.",
                style = MotoTypography.bodySmall,
                color = MotoColors.TextSecondary
            )

            MotoCard(
                modifier = Modifier.fillMaxWidth(),
                accentBorderColor = MotoColors.Emerald.copy(alpha = 0.45f),
                onClick = { onSelectMode(RidingMode.POCKET_LOCK) }
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .size(44.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .background(MotoColors.EmeraldContainer),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Lock,
                            contentDescription = null,
                            tint = MotoColors.Emerald,
                            modifier = Modifier.size(22.dp)
                        )
                    }
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "OLED Pocket Lock",
                            style = MotoTextStyles.CardHeroTitle,
                            color = MotoColors.TextPrimary
                        )
                        Text(
                            text = "Pitch-black screen prevents pocket touches · Hold 1.5s to unlock · Lowest heat",
                            style = MotoTypography.bodySmall,
                            color = MotoColors.TextSecondary
                        )
                    }
                }
            }

            MotoCard(
                modifier = Modifier.fillMaxWidth(),
                accentBorderColor = MotoColors.Cyan.copy(alpha = 0.45f),
                onClick = { onSelectMode(RidingMode.GLOVE_HUD) }
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .size(44.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .background(MotoColors.CyanContainer),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.TouchApp,
                            contentDescription = null,
                            tint = MotoColors.Cyan,
                            modifier = Modifier.size(22.dp)
                        )
                    }
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Glove HUD",
                            style = MotoTextStyles.CardHeroTitle,
                            color = MotoColors.TextPrimary
                        )
                        Text(
                            text = "Oversized high-contrast slabs (>=96dp) for handlebar mounts and riding gloves",
                            style = MotoTypography.bodySmall,
                            color = MotoColors.TextSecondary
                        )
                    }
                }
            }
        }
    }
}

@Preview(showBackground = true, backgroundColor = 0xFF000000, widthDp = 360, heightDp = 800)
@Composable
private fun ActiveRoomDuoPreview() {
    MotoHertzTheme {
        ActiveRoomScreen(
            roomState = RoomUiState(
                phase = SessionPhase.ACTIVE,
                roomName = "Sunday Ride",
                roomPin = "4829",
                isHost = true,
                activeTransport = TransportId.WIFI_DIRECT,
                transportState = TransportState.CONNECTED,
                transportHealth = TransportHealth.OPTIMAL,
                rttMs = 18,
                localMicMode = MicMode.VOX,
                audioRouteInfo = AudioRouteInfo(
                    deviceType = RouteDeviceType.BLUETOOTH_SCO,
                    connectedTwsName = "Galaxy Buds2 Pro",
                    displayDeviceName = "Galaxy Buds2 Pro",
                    isBluetoothConnected = true
                ),
                participants = listOf(
                    Participant(
                        peerId = 1,
                        displayName = "Alex",
                        avatarId = 0,
                        role = ParticipantRole.HOST,
                        isSelf = true,
                        micMode = MicMode.VOX,
                        batteryPct = 86
                    ),
                    Participant(
                        peerId = 2,
                        displayName = "Sarah",
                        avatarId = 1,
                        role = ParticipantRole.PILLION,
                        isSelf = false,
                        isTalking = true,
                        micMode = MicMode.VOX,
                        rttMs = 18,
                        batteryPct = 79
                    )
                )
            ),
            onSetMicMode = {},
            onToggleMute = {},
            onPttChanged = {},
            onSendNudge = {},
            onDismissNudgeBanner = {},
            onOpenQrInvite = {},
            onOpenDiagnostics = {},
            onOpenAudioOutput = {},
            onOpenVoxCalibrator = {},
            onSelectRidingMode = {},
            onQuickFix = {},
            onLeaveRoom = {}
        )
    }
}

@Preview(showBackground = true, backgroundColor = 0xFF000000, widthDp = 360, heightDp = 800)
@Composable
private fun ActiveRoomGroupPreview() {
    MotoHertzTheme {
        ActiveRoomScreen(
            roomState = RoomUiState(
                phase = SessionPhase.ACTIVE,
                roomName = "Alpine Tour",
                roomPin = "9042",
                isHost = true,
                activeTransport = TransportId.LAN_UDP,
                transportState = TransportState.CONNECTED,
                transportHealth = TransportHealth.OPTIMAL,
                rttMs = 12,
                localMicMode = MicMode.PTT,
                thermalTier = ThermalTier.WARM,
                localTempC = 41.2f,
                participants = listOf(
                    Participant(peerId = 1, displayName = "Alex", avatarId = 0, role = ParticipantRole.HOST, isSelf = true, batteryPct = 84),
                    Participant(peerId = 2, displayName = "Sarah", avatarId = 1, role = ParticipantRole.RIDER, isTalking = true, rttMs = 12, batteryPct = 72),
                    Participant(peerId = 3, displayName = "Marco", avatarId = 2, role = ParticipantRole.RIDER, isMuted = true, rttMs = 24, batteryPct = 65),
                    Participant(peerId = 4, displayName = "Lena", avatarId = 3, role = ParticipantRole.RIDER, isOnCall = true, rttMs = 31, batteryPct = 90)
                )
            ),
            onSetMicMode = {},
            onToggleMute = {},
            onPttChanged = {},
            onSendNudge = {},
            onDismissNudgeBanner = {},
            onOpenQrInvite = {},
            onOpenDiagnostics = {},
            onOpenAudioOutput = {},
            onOpenVoxCalibrator = {},
            onSelectRidingMode = {},
            onQuickFix = {},
            onLeaveRoom = {}
        )
    }
}
