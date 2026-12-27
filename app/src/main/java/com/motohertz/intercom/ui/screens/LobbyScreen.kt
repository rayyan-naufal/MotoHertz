package com.motohertz.intercom.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.Podcasts
import androidx.compose.material.icons.rounded.QrCodeScanner
import androidx.compose.material.icons.rounded.Radar
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.motohertz.intercom.audio.AudioOutputMode
import com.motohertz.intercom.core.PacketProtocol
import com.motohertz.intercom.data.AppPrefs
import com.motohertz.intercom.data.IntercomConfig
import com.motohertz.intercom.data.MicMode
import com.motohertz.intercom.data.RecentRoom
import com.motohertz.intercom.domain.AudioMeterState
import com.motohertz.intercom.domain.AudioRouteInfo
import com.motohertz.intercom.domain.NearbyRoomInfo
import com.motohertz.intercom.domain.QuickFixAction
import com.motohertz.intercom.domain.RiderAvatars
import com.motohertz.intercom.domain.RoomSessionManager
import com.motohertz.intercom.domain.RouteDeviceType
import com.motohertz.intercom.domain.WindFilterLevel
import com.motohertz.intercom.transport.TransportHints
import com.motohertz.intercom.transport.TransportId
import com.motohertz.intercom.transport.TransportPreset
import com.motohertz.intercom.transport.TransportRole
import com.motohertz.intercom.ui.OemBatteryHelper
import com.motohertz.intercom.ui.PermissionHelper
import com.motohertz.intercom.ui.components.MotoCard
import com.motohertz.intercom.ui.components.QuickFixBanner
import com.motohertz.intercom.ui.components.RiderAvatarBadge
import com.motohertz.intercom.ui.components.TwsStatusChip
import com.motohertz.intercom.ui.components.VoxAudioMeterCanvas
import com.motohertz.intercom.ui.theme.MotoColors
import com.motohertz.intercom.ui.theme.MotoHertzTheme
import com.motohertz.intercom.ui.theme.MotoRadii
import com.motohertz.intercom.ui.theme.MotoShapes
import com.motohertz.intercom.ui.theme.MotoSpacing
import com.motohertz.intercom.ui.theme.MotoTextStyles
import com.motohertz.intercom.ui.theme.MotoTypography
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * Pure JVM-testable helpers for Lobby formatting.
 */
object LobbyHelpers {
    fun formatQuickReconnectTitle(recent: RecentRoom): String {
        val primary = recent.roomName.trim().ifBlank { recent.partnerName.trim() }
        return primary.ifBlank { "Last Ride" }
    }

    fun formatQuickReconnectSubtitle(recent: RecentRoom): String {
        val parts = mutableListOf("PIN ${PacketProtocol.normalizePin(recent.roomPin)}")
        val partner = recent.partnerName.trim()
        if (partner.isNotBlank() && partner != recent.roomName.trim()) {
            parts.add("with $partner")
        }
        recent.lastTransport?.let { parts.add(JoinRoomHelpers.shortTransportPill(it)) }
        return parts.joinToString(" · ")
    }

    fun quickReconnectButtonLabel(recent: RecentRoom): String {
        return if (recent.wasHost) "Rehost" else "Rejoin"
    }
}

/**
 * Pre-Ride Hub (`LobbyScreen`) on pure `#000000` AMOLED canvas.
 *
 * Features:
 * - Rider Profile header (tap to edit callsign & helmet badge), live [TwsStatusChip], Settings.
 * - Conditional OEM / Permission Readiness Banner (hidden when healthy).
 * - 1-Tap Quick Reconnect card from [recentRooms].
 * - Dual Hero Action Cards: **Create Room** (`CreateRoomSheet`) & **Join Room** (`JoinRoomSheet`).
 * - Live **Nearby Rooms** preview (up to 2 rows inline, lifecycle-scoped radar, 0 idle spinners).
 * - **Solo Mic & TWS Loopback Test** card with draw-phase [VoxAudioMeterCanvas] (0 recomps/tick!)
 *   and quick [WindFilterLevel] chips.
 */
@Composable
fun LobbyScreen(
    config: IntercomConfig,
    audioRoute: AudioRouteInfo,
    nearbyRooms: List<NearbyRoomInfo>,
    isScanningNearby: Boolean,
    recentRooms: List<RecentRoom>,
    meterStateFlow: StateFlow<AudioMeterState>,
    isMicLoopbackRunning: Boolean,
    joinRejection: RoomSessionManager.JoinRejectionEvent?,
    onCreateRoom: (roomName: String, pin: String, preset: TransportPreset) -> Unit,
    onJoinByPin: (pin: String, hints: TransportHints) -> Unit,
    onJoinNearbyRoom: (room: NearbyRoomInfo, pinOverride: String) -> Unit,
    onQuickReconnect: (RecentRoom) -> Unit,
    onRequestQrScan: () -> Unit,
    onSetLobbyRadarActive: (Boolean) -> Unit,
    onRefreshNearbyRooms: () -> Unit,
    onToggleMicLoopback: (Boolean) -> Unit,
    onSetMeterUiVisible: (Boolean) -> Unit,
    onUpdateVoxThresholdDbfs: (Float) -> Unit,
    onUpdateWindFilter: (WindFilterLevel) -> Unit,
    onUpdateProfile: (callsign: String, avatarId: Int) -> Unit,
    onClearJoinRejection: () -> Unit,
    onOpenAudioOutput: () -> Unit,
    onOpenVoxCalibrator: () -> Unit,
    onOpenSettings: () -> Unit,
    onRequestPermissions: () -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current

    var missingCorePermissions by remember {
        mutableStateOf(PermissionHelper.missingPermissions(context).isNotEmpty())
    }
    var batteryRestricted by remember {
        mutableStateOf(!OemBatteryHelper.isIgnoringBatteryOptimizations(context))
    }

    var showCreateSheet by rememberSaveable { mutableStateOf(false) }
    var showJoinSheet by rememberSaveable { mutableStateOf(false) }
    var joinSheetInitialTab by rememberSaveable { mutableStateOf(JoinSheetTab.SCAN_QR) }
    var showEditProfileDialog by rememberSaveable { mutableStateOf(false) }

    // Lifecycle-scoped Nearby Radar + Readiness refresh (auto-stops when paused / screen off!)
    DisposableEffect(lifecycleOwner, context) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> {
                    missingCorePermissions = PermissionHelper.missingPermissions(context).isNotEmpty()
                    batteryRestricted = !OemBatteryHelper.isIgnoringBatteryOptimizations(context)
                    onSetLobbyRadarActive(true)
                }

                Lifecycle.Event.ON_PAUSE -> {
                    onSetLobbyRadarActive(false)
                }

                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        if (lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
            onSetLobbyRadarActive(true)
        }
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            onSetLobbyRadarActive(false)
        }
    }

    // Meter visibility gate: 0 Hz unless Solo Mic Test is actively running on screen
    DisposableEffect(isMicLoopbackRunning) {
        onSetMeterUiVisible(isMicLoopbackRunning)
        onDispose {
            if (isMicLoopbackRunning) {
                onSetMeterUiVisible(false)
            }
        }
    }

    LobbyScreenContent(
        config = config,
        audioRoute = audioRoute,
        nearbyRooms = nearbyRooms,
        isScanningNearby = isScanningNearby,
        recentRooms = recentRooms,
        meterStateFlow = meterStateFlow,
        isMicLoopbackRunning = isMicLoopbackRunning,
        joinRejection = joinRejection,
        missingCorePermissions = missingCorePermissions,
        batteryRestricted = batteryRestricted,
        onOpenProfileDialog = { showEditProfileDialog = true },
        onOpenAudioOutput = onOpenAudioOutput,
        onOpenSettings = onOpenSettings,
        onFixPermissions = onRequestPermissions,
        onFixBattery = { OemBatteryHelper.openBatterySettings(context) },
        onQuickReconnect = onQuickReconnect,
        onOpenCreateRoom = { showCreateSheet = true },
        onOpenJoinRoom = { tab ->
            joinSheetInitialTab = tab
            showJoinSheet = true
        },
        onJoinNearbyRoom = { room ->
            if (room.roomPin.length == 4 && room.roomPin.all(Char::isDigit)) {
                onJoinNearbyRoom(room, room.roomPin)
            } else {
                joinSheetInitialTab = JoinSheetTab.NEARBY_RADAR
                showJoinSheet = true
            }
        },
        onRefreshNearbyRooms = onRefreshNearbyRooms,
        onToggleMicLoopback = onToggleMicLoopback,
        onUpdateVoxThresholdDbfs = onUpdateVoxThresholdDbfs,
        onUpdateWindFilter = onUpdateWindFilter,
        onOpenVoxCalibrator = onOpenVoxCalibrator,
        onClearJoinRejection = onClearJoinRejection,
        modifier = modifier
    )

    if (showCreateSheet) {
        CreateRoomSheet(
            riderCallsign = config.riderCallsign,
            initialRoomName = config.roomName,
            initialPin = config.roomPin,
            initialPreset = config.transportPreset,
            onDismiss = { showCreateSheet = false },
            onCreateRoom = { name, pin, preset ->
                showCreateSheet = false
                onCreateRoom(name, pin, preset)
            }
        )
    }

    if (showJoinSheet) {
        JoinRoomSheet(
            nearbyRooms = nearbyRooms,
            isScanningNearby = isScanningNearby,
            initialPin = config.roomPin,
            initialLanIp = config.directIpHost,
            initialTab = joinSheetInitialTab,
            joinRejection = joinRejection,
            onDismiss = { showJoinSheet = false },
            onRequestQrScan = {
                showJoinSheet = false
                onRequestQrScan()
            },
            onJoinNearbyRoom = { room, pinOverride ->
                showJoinSheet = false
                onJoinNearbyRoom(room, pinOverride)
            },
            onJoinByPin = { pin, hints ->
                showJoinSheet = false
                onJoinByPin(pin, hints)
            },
            onRefreshNearby = onRefreshNearbyRooms,
            onSetRadarActive = null, // LobbyScreen owns radar lifecycle
            onDismissRejection = onClearJoinRejection
        )
    }

    if (showEditProfileDialog) {
        EditProfileDialog(
            initialCallsign = config.riderCallsign,
            initialAvatarId = config.avatarId,
            onDismiss = { showEditProfileDialog = false },
            onSave = { name, avatarId ->
                showEditProfileDialog = false
                onUpdateProfile(name, avatarId)
            }
        )
    }
}

@Composable
internal fun LobbyScreenContent(
    config: IntercomConfig,
    audioRoute: AudioRouteInfo,
    nearbyRooms: List<NearbyRoomInfo>,
    isScanningNearby: Boolean,
    recentRooms: List<RecentRoom>,
    meterStateFlow: StateFlow<AudioMeterState>,
    isMicLoopbackRunning: Boolean,
    joinRejection: RoomSessionManager.JoinRejectionEvent?,
    missingCorePermissions: Boolean,
    batteryRestricted: Boolean,
    onOpenProfileDialog: () -> Unit,
    onOpenAudioOutput: () -> Unit,
    onOpenSettings: () -> Unit,
    onFixPermissions: () -> Unit,
    onFixBattery: () -> Unit,
    onQuickReconnect: (RecentRoom) -> Unit,
    onOpenCreateRoom: () -> Unit,
    onOpenJoinRoom: (JoinSheetTab) -> Unit,
    onJoinNearbyRoom: (NearbyRoomInfo) -> Unit,
    onRefreshNearbyRooms: () -> Unit,
    onToggleMicLoopback: (Boolean) -> Unit,
    onUpdateVoxThresholdDbfs: (Float) -> Unit,
    onUpdateWindFilter: (WindFilterLevel) -> Unit,
    onOpenVoxCalibrator: () -> Unit,
    onClearJoinRejection: () -> Unit,
    modifier: Modifier = Modifier
) {
    val avatar = RiderAvatars.byId(config.avatarId)

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(MotoColors.Canvas)
            .safeDrawingPadding()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = MotoSpacing.ScreenHorizontal, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // 1. Top Cockpit Header Bar
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .defaultMinSize(minHeight = 48.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            // Rider Identity Pill (Tap to edit inline)
            Row(
                modifier = Modifier
                    .weight(1f)
                    .clip(MotoShapes.medium)
                    .clickable(role = Role.Button, onClick = onOpenProfileDialog)
                    .padding(vertical = 4.dp, horizontal = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                RiderAvatarBadge(avatar = avatar, size = 38.dp)
                Column(modifier = Modifier.weight(1f)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Text(
                            text = config.riderCallsign,
                            style = MotoTypography.titleSmall,
                            color = MotoColors.TextPrimary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Box(
                            modifier = Modifier
                                .clip(MotoRadii.PillShape)
                                .background(MotoColors.CyanContainer)
                                .padding(horizontal = 6.dp, vertical = 1.dp)
                        ) {
                            Text(
                                text = "v1.0",
                                style = MotoTextStyles.MicroCaption,
                                color = MotoColors.Cyan
                            )
                        }
                    }
                    Text(
                        text = "MotoHertz",
                        style = MotoTextStyles.MicroCaption,
                        color = MotoColors.TextDim
                    )
                }
            }

            // Live TWS Status Chip
            TwsStatusChip(
                audioRoute = audioRoute,
                onClick = onOpenAudioOutput
            )

            // Settings Button
            Surface(
                onClick = onOpenSettings,
                modifier = Modifier.size(38.dp),
                shape = RoundedCornerShape(12.dp),
                color = MotoColors.SurfaceCard,
                border = BorderStroke(1.dp, MotoColors.StrokeSubtle),
                tonalElevation = 0.dp
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        imageVector = Icons.Rounded.Settings,
                        contentDescription = "Open Settings",
                        tint = MotoColors.TextSecondary,
                        modifier = Modifier.size(20.dp)
                    )
                }
            }
        }

        // 2. Join Rejection Banner (if last join failed)
        if (joinRejection != null) {
            JoinRejectionBanner(
                rejection = joinRejection,
                onDismiss = onClearJoinRejection
            )
        }

        // 3. Conditional OEM / Permission Readiness Banner (Hidden when healthy!)
        if (missingCorePermissions) {
            QuickFixBanner(
                action = QuickFixAction.GRANT_PERMISSIONS,
                title = "Core riding permissions missing",
                subtitle = "Grant Microphone, Bluetooth, and Nearby access to start rooms",
                onFix = onFixPermissions
            )
        } else if (batteryRestricted) {
            QuickFixBanner(
                action = QuickFixAction.FIX_BATTERY_OPTIMIZATION,
                title = "Optimize battery for screen-off riding",
                subtitle = "Allow unrestricted background use so audio stays live in your pocket",
                onFix = onFixBattery
            )
        }

        // 4. 1-Tap Quick Reconnect Card (when recentRooms non-empty)
        val latestRecent = recentRooms.firstOrNull()
        if (latestRecent != null) {
            QuickReconnectCard(
                recent = latestRecent,
                onQuickReconnect = { onQuickReconnect(latestRecent) }
            )
        }

        // 5. Dual Hero Action Cards: Create Room (Emerald) & Join Room (Cyan)
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            HeroActionCard(
                title = "Create Room",
                subtitle = "Host a ride & share QR",
                icon = Icons.Rounded.Podcasts,
                accentColor = MotoColors.Emerald,
                topTint = Color(0xFF071913),
                iconWellColor = MotoColors.EmeraldContainer,
                onClick = onOpenCreateRoom,
                modifier = Modifier.weight(1f)
            )
            HeroActionCard(
                title = "Join Room",
                subtitle = "Scan QR, Nearby, or PIN",
                icon = Icons.Rounded.QrCodeScanner,
                accentColor = MotoColors.Cyan,
                topTint = Color(0xFF071722),
                iconWellColor = MotoColors.CyanContainer,
                onClick = { onOpenJoinRoom(JoinSheetTab.SCAN_QR) },
                modifier = Modifier.weight(1f)
            )
        }

        // 6. Nearby Rooms Live Preview Card (shows up to 2 quick-join rows immediately)
        NearbyRoomsPreviewCard(
            nearbyRooms = nearbyRooms,
            isScanningNearby = isScanningNearby,
            onJoinRoom = onJoinNearbyRoom,
            onRefresh = onRefreshNearbyRooms,
            onShowAll = { onOpenJoinRoom(JoinSheetTab.NEARBY_RADAR) }
        )

        // 7. Solo Mic & TWS Loopback Test Card (toggleable right from Lobby)
        SoloMicTestCard(
            meterStateFlow = meterStateFlow,
            isRunning = isMicLoopbackRunning,
            windFilterLevel = config.windFilterLevel,
            voxThresholdDb = config.voxThresholdDb,
            onToggle = { onToggleMicLoopback(!isMicLoopbackRunning) },
            onThresholdChange = onUpdateVoxThresholdDbfs,
            onWindFilterSelect = onUpdateWindFilter,
            onOpenFullCalibrator = onOpenVoxCalibrator
        )

        // 8. Subtle Transport Priority Footer Pill
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 4.dp, bottom = 8.dp),
            contentAlignment = Alignment.Center
        ) {
            Surface(
                onClick = onOpenSettings,
                shape = MotoRadii.PillShape,
                color = MotoColors.SurfaceSubtle,
                border = BorderStroke(1.dp, MotoColors.StrokeSubtle),
                tonalElevation = 0.dp
            ) {
                Text(
                    text = config.transportPreset.label,
                    style = MotoTextStyles.MicroCaption,
                    color = MotoColors.TextDim,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 7.dp)
                )
            }
        }
    }
}

@Composable
private fun QuickReconnectCard(
    recent: RecentRoom,
    onQuickReconnect: () -> Unit
) {
    Surface(
        onClick = onQuickReconnect,
        modifier = Modifier.fillMaxWidth(),
        shape = MotoShapes.large,
        color = MotoColors.SurfaceCard,
        border = BorderStroke(1.dp, MotoColors.StrokeSubtle),
        tonalElevation = 0.dp
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Box(
                modifier = Modifier
                    .width(4.dp)
                    .height(42.dp)
                    .clip(MotoRadii.PillShape)
                    .background(MotoColors.Emerald)
            )
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "QUICK RECONNECT",
                    style = MotoTextStyles.SectionOverline,
                    color = MotoColors.Emerald
                )
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = LobbyHelpers.formatQuickReconnectTitle(recent),
                    style = MotoTypography.titleSmall,
                    color = MotoColors.TextPrimary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = LobbyHelpers.formatQuickReconnectSubtitle(recent),
                    style = MotoTextStyles.MicroCaption,
                    color = MotoColors.TextSecondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            Button(
                onClick = onQuickReconnect,
                shape = MotoRadii.PillShape,
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 0.dp),
                modifier = Modifier.defaultMinSize(minHeight = 38.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = MotoColors.Emerald,
                    contentColor = MotoColors.EmeraldOnPrimary
                )
            ) {
                Text(
                    text = LobbyHelpers.quickReconnectButtonLabel(recent),
                    style = MotoTextStyles.LabelPill
                )
            }
        }
    }
}

@Composable
private fun HeroActionCard(
    title: String,
    subtitle: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    accentColor: Color,
    topTint: Color,
    iconWellColor: Color,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    Surface(
        onClick = onClick,
        modifier = modifier.defaultMinSize(minHeight = 156.dp),
        shape = RoundedCornerShape(MotoRadii.HeroCard),
        color = MotoColors.SurfaceCard,
        border = BorderStroke(1.dp, accentColor.copy(alpha = 0.36f)),
        tonalElevation = 0.dp
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .background(
                    Brush.verticalGradient(
                        colors = listOf(topTint, MotoColors.SurfaceCard)
                    )
                )
                .padding(16.dp),
            verticalArrangement = Arrangement.SpaceBetween
        ) {
            Box(
                modifier = Modifier
                    .size(44.dp)
                    .clip(RoundedCornerShape(14.dp))
                    .background(iconWellColor),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = accentColor,
                    modifier = Modifier.size(24.dp)
                )
            }

            Spacer(modifier = Modifier.height(22.dp))

            Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(
                    text = title,
                    style = MotoTextStyles.CardHeroTitle,
                    color = MotoColors.TextPrimary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = subtitle,
                    style = MotoTypography.bodySmall,
                    color = MotoColors.TextSecondary,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}

@Composable
private fun NearbyRoomsPreviewCard(
    nearbyRooms: List<NearbyRoomInfo>,
    isScanningNearby: Boolean,
    onJoinRoom: (NearbyRoomInfo) -> Unit,
    onRefresh: () -> Unit,
    onShowAll: () -> Unit
) {
    MotoCard(
        modifier = Modifier.fillMaxWidth(),
        contentPadding = PaddingValues(14.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Icon(
                    imageVector = Icons.Rounded.Radar,
                    contentDescription = null,
                    tint = MotoColors.Cyan,
                    modifier = Modifier.size(18.dp)
                )
                Text(
                    text = "Nearby Rooms",
                    style = MotoTypography.titleSmall,
                    color = MotoColors.TextPrimary
                )
                Box(
                    modifier = Modifier
                        .clip(MotoRadii.PillShape)
                        .background(MotoColors.SurfacePill)
                        .padding(horizontal = 8.dp, vertical = 2.dp)
                ) {
                    Text(
                        text = "LAN · Wi-Fi Direct",
                        style = MotoTextStyles.MicroCaption,
                        color = MotoColors.TextDim
                    )
                }
            }

            TextButton(
                onClick = onRefresh,
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                modifier = Modifier.defaultMinSize(minHeight = 32.dp)
            ) {
                Icon(
                    imageVector = Icons.Rounded.Refresh,
                    contentDescription = "Rescan nearby rooms",
                    tint = MotoColors.Cyan,
                    modifier = Modifier.size(14.dp)
                )
                Spacer(modifier = Modifier.width(4.dp))
                Text(
                    text = "Rescan",
                    style = MotoTextStyles.LabelPill,
                    color = MotoColors.Cyan
                )
            }
        }

        Spacer(modifier = Modifier.height(10.dp))

        if (nearbyRooms.isEmpty()) {
            Text(
                text = "No MotoHertz rooms detected nearby",
                style = MotoTypography.bodyMedium,
                color = MotoColors.TextSecondary
            )
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = if (isScanningNearby) {
                    "Listening passively · Auto-pauses when screen locks"
                } else {
                    "Tap Rescan to check for active riders nearby"
                },
                style = MotoTextStyles.MicroCaption,
                color = MotoColors.TextDim
            )
        } else {
            val previewList = nearbyRooms.take(2)
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                previewList.forEach { room ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(MotoShapes.small)
                            .background(MotoColors.SurfaceSubtle)
                            .border(1.dp, MotoColors.StrokeSubtle, MotoShapes.small)
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = room.roomName.ifBlank { room.hostName.ifBlank { "Nearby Ride" } },
                                style = MotoTypography.titleSmall,
                                color = MotoColors.TextPrimary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                text = "${room.occupancyLabel} riders · ${JoinRoomHelpers.shortTransportPill(room.transport)}" +
                                    if (room.roomPin.isNotBlank()) " · PIN ${room.roomPin}" else "",
                                style = MotoTextStyles.MicroCaption,
                                color = MotoColors.TextSecondary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        Surface(
                            onClick = { onJoinRoom(room) },
                            enabled = !room.isFull,
                            shape = MotoRadii.PillShape,
                            color = MotoColors.CyanContainer,
                            border = BorderStroke(
                                1.dp,
                                if (room.isFull) MotoColors.StrokeSubtle else MotoColors.Cyan.copy(alpha = 0.60f)
                            ),
                            tonalElevation = 0.dp
                        ) {
                            Text(
                                text = if (room.isFull) "Full" else "Join",
                                style = MotoTextStyles.LabelPill,
                                color = if (room.isFull) MotoColors.TextDim else MotoColors.Cyan,
                                modifier = Modifier.padding(horizontal = 14.dp, vertical = 7.dp)
                            )
                        }
                    }
                }

                if (nearbyRooms.size > 2) {
                    TextButton(
                        onClick = onShowAll,
                        modifier = Modifier.align(Alignment.End),
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)
                    ) {
                        Text(
                            text = "View all ${nearbyRooms.size} rooms",
                            style = MotoTextStyles.LabelPill,
                            color = MotoColors.Cyan
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun SoloMicTestCard(
    meterStateFlow: StateFlow<AudioMeterState>,
    isRunning: Boolean,
    windFilterLevel: WindFilterLevel,
    voxThresholdDb: Int,
    onToggle: () -> Unit,
    onThresholdChange: (Float) -> Unit,
    onWindFilterSelect: (WindFilterLevel) -> Unit,
    onOpenFullCalibrator: () -> Unit
) {
    MotoCard(
        modifier = Modifier.fillMaxWidth(),
        accentBorderColor = if (isRunning) MotoColors.Cyan.copy(alpha = 0.55f) else null,
        contentPadding = PaddingValues(14.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(42.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(if (isRunning) MotoColors.EmeraldContainer else MotoColors.CyanContainer),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = Icons.Rounded.GraphicEq,
                    contentDescription = null,
                    tint = if (isRunning) MotoColors.Emerald else MotoColors.Cyan,
                    modifier = Modifier.size(22.dp)
                )
            }

            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "Solo Mic & TWS Test",
                    style = MotoTypography.titleSmall,
                    color = MotoColors.TextPrimary
                )
                Text(
                    text = if (isRunning) {
                        "Loopback active · Gate $voxThresholdDb dB"
                    } else {
                        "Verify TWS mic & wind gate offline"
                    },
                    style = MotoTextStyles.MicroCaption,
                    color = if (isRunning) MotoColors.Emerald else MotoColors.TextSecondary
                )
            }

            Button(
                onClick = onToggle,
                shape = MotoRadii.PillShape,
                contentPadding = PaddingValues(horizontal = 14.dp, vertical = 0.dp),
                modifier = Modifier.defaultMinSize(minHeight = 36.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = if (isRunning) MotoColors.CrimsonContainer else MotoColors.CyanContainer,
                    contentColor = if (isRunning) MotoColors.Crimson else MotoColors.Cyan
                ),
                border = BorderStroke(
                    1.dp,
                    if (isRunning) MotoColors.Crimson.copy(alpha = 0.6f) else MotoColors.Cyan.copy(alpha = 0.5f)
                )
            ) {
                Text(
                    text = if (isRunning) "Stop" else "Test",
                    style = MotoTextStyles.LabelPill
                )
            }
        }

        if (isRunning) {
            Spacer(modifier = Modifier.height(12.dp))

            // Isolated zero-recomposition draw-phase meter collector!
            SoloMicLoopbackMeterSection(
                meterStateFlow = meterStateFlow,
                onThresholdChange = onThresholdChange
            )

            Spacer(modifier = Modifier.height(10.dp))

            // Wind Filter Quick Chips
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                WindFilterLevel.entries.forEach { level ->
                    val selected = level == windFilterLevel
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .clip(MotoShapes.small)
                            .background(if (selected) MotoColors.EmeraldContainer else MotoColors.SurfaceSubtle)
                            .border(
                                width = if (selected) 1.5.dp else 1.dp,
                                color = if (selected) MotoColors.Emerald else MotoColors.StrokeSubtle,
                                shape = MotoShapes.small
                            )
                            .clickable(role = Role.RadioButton) { onWindFilterSelect(level) }
                            .padding(vertical = 8.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = level.label,
                            style = MotoTextStyles.MicroCaption,
                            color = if (selected) MotoColors.Emerald else MotoColors.TextSecondary,
                            maxLines = 1
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(8.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End
            ) {
                TextButton(
                    onClick = onOpenFullCalibrator,
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Tune,
                        contentDescription = null,
                        tint = MotoColors.Cyan,
                        modifier = Modifier.size(15.dp)
                    )
                    Spacer(modifier = Modifier.width(4.dp))
                    Text(
                        text = "Full VOX Calibrator",
                        style = MotoTextStyles.LabelPill,
                        color = MotoColors.Cyan
                    )
                }
            }
        }
    }
}

/**
 * Isolated StateFlow collector for the Lobby Solo Mic Test meter.
 * Reads `meterState.value` strictly inside `VoxAudioMeterCanvas`'s DrawScope lambda ->
 * **0 recompositions per 15 Hz audio metering tick**.
 */
@Composable
private fun SoloMicLoopbackMeterSection(
    meterStateFlow: StateFlow<AudioMeterState>,
    onThresholdChange: (Float) -> Unit
) {
    val meterState = meterStateFlow.collectAsStateWithLifecycle()
    VoxAudioMeterCanvas(
        meterProvider = { meterState.value },
        onThresholdChange = onThresholdChange,
        showHints = true
    )
}

@Composable
private fun EditProfileDialog(
    initialCallsign: String,
    initialAvatarId: Int,
    onDismiss: () -> Unit,
    onSave: (callsign: String, avatarId: Int) -> Unit
) {
    var name by rememberSaveable { mutableStateOf(OnboardingHelpers.sanitizeCallsignInput(initialCallsign)) }
    var avatarId by rememberSaveable { mutableIntStateOf(RiderAvatars.clampId(initialAvatarId)) }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = MotoColors.SurfaceSheet,
        titleContentColor = MotoColors.TextPrimary,
        textContentColor = MotoColors.TextSecondary,
        title = {
            Text(text = "Edit Rider Profile", style = MotoTextStyles.SheetTitle)
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = OnboardingHelpers.sanitizeCallsignInput(it) },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    label = { Text("Rider Callsign") },
                    shape = MotoShapes.medium,
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedContainerColor = MotoColors.SurfaceCard,
                        unfocusedContainerColor = MotoColors.SurfaceCard,
                        focusedBorderColor = MotoColors.Emerald,
                        unfocusedBorderColor = MotoColors.StrokeSubtle,
                        focusedTextColor = MotoColors.TextPrimary,
                        unfocusedTextColor = MotoColors.TextPrimary
                    )
                )

                val rows = remember { RiderAvatars.PRESETS.chunked(3) }
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    rows.forEach { row ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            row.forEach { preset ->
                                val selected = preset.id == avatarId
                                val accent = Color(preset.accentColorHex)
                                Box(
                                    modifier = Modifier
                                        .weight(1f)
                                        .clip(MotoShapes.small)
                                        .background(
                                            if (selected) accent.copy(alpha = 0.14f) else MotoColors.SurfaceCard
                                        )
                                        .border(
                                            width = if (selected) 2.dp else 1.dp,
                                            color = if (selected) accent else MotoColors.StrokeSubtle,
                                            shape = MotoShapes.small
                                        )
                                        .clickable(role = Role.RadioButton) { avatarId = preset.id }
                                        .padding(vertical = 8.dp),
                                    contentAlignment = Alignment.Center
                                ) {
                                    RiderAvatarBadge(avatar = preset, size = 40.dp)
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            Button(
                onClick = { onSave(OnboardingHelpers.resolveFinalCallsign(name), avatarId) },
                colors = ButtonDefaults.buttonColors(
                    containerColor = MotoColors.Emerald,
                    contentColor = MotoColors.EmeraldOnPrimary
                )
            ) {
                Text(text = "Save", style = MotoTextStyles.LabelPill)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(text = "Cancel", color = MotoColors.TextSecondary)
            }
        }
    )
}

@Preview(showBackground = true, backgroundColor = 0xFF000000, widthDp = 360, heightDp = 800)
@Composable
private fun LobbyScreenPreview() {
    val previewMeter = remember {
        MutableStateFlow(
            AudioMeterState(
                rmsDbfs = -26f,
                peakDbfs = -18f,
                voxThresholdDbfs = -34f,
                noiseFloorDbfs = -52f,
                effectiveThresholdDbfs = -32f,
                isGateOpen = true
            )
        )
    }
    MotoHertzTheme {
        LobbyScreenContent(
            config = IntercomConfig(
                role = TransportRole.HOST,
                roomPin = "4829",
                transportPreset = TransportPreset.AUTO_SMART,
                micMode = MicMode.VOX,
                voxThresholdDb = -34,
                voxHangoverMs = 900,
                micGainPercent = 120,
                keepVoiceChannelOpen = true,
                audioOutputMode = AudioOutputMode.AUTO,
                soundCuesEnabled = true,
                hwNoiseSuppressor = true,
                hwEchoCanceler = true,
                hwAutoGain = true,
                btPeerAddress = "",
                btPeerName = "",
                directIpHost = "",
                directIpPort = 45679,
                riderCallsign = "Alex",
                avatarId = 0
            ),
            audioRoute = AudioRouteInfo(
                deviceType = RouteDeviceType.BLUETOOTH_SCO,
                connectedTwsName = "Galaxy Buds2 Pro",
                displayDeviceName = "Galaxy Buds2 Pro",
                isBluetoothConnected = true
            ),
            nearbyRooms = listOf(
                NearbyRoomInfo(
                    id = "1",
                    roomName = "Sarah's Ride",
                    hostName = "Sarah",
                    roomPin = "7194",
                    peerCount = 1,
                    maxPeers = 6,
                    transport = TransportId.LAN_UDP
                )
            ),
            isScanningNearby = true,
            recentRooms = listOf(
                RecentRoom(
                    roomPin = "4829",
                    roomName = "Sunday Ride",
                    partnerName = "Sarah",
                    wasHost = false,
                    lastTransport = TransportId.WIFI_DIRECT
                )
            ),
            meterStateFlow = previewMeter,
            isMicLoopbackRunning = true,
            joinRejection = null,
            missingCorePermissions = false,
            batteryRestricted = false,
            onOpenProfileDialog = {},
            onOpenAudioOutput = {},
            onOpenSettings = {},
            onFixPermissions = {},
            onFixBattery = {},
            onQuickReconnect = {},
            onOpenCreateRoom = {},
            onOpenJoinRoom = {},
            onJoinNearbyRoom = {},
            onRefreshNearbyRooms = {},
            onToggleMicLoopback = {},
            onUpdateVoxThresholdDbfs = {},
            onUpdateWindFilter = {},
            onOpenVoxCalibrator = {},
            onClearJoinRejection = {}
        )
    }
}
