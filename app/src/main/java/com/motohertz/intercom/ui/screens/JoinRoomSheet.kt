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
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Dialpad
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.QrCodeScanner
import androidx.compose.material.icons.rounded.Radar
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.motohertz.intercom.core.PacketProtocol
import com.motohertz.intercom.core.QrPayloadCodec
import com.motohertz.intercom.domain.NearbyRoomInfo
import com.motohertz.intercom.domain.RoomSessionManager
import com.motohertz.intercom.transport.TransportHints
import com.motohertz.intercom.transport.TransportId
import com.motohertz.intercom.ui.components.MotoCard
import com.motohertz.intercom.ui.components.MotoSectionHeader
import com.motohertz.intercom.ui.theme.MotoColors
import com.motohertz.intercom.ui.theme.MotoHertzTheme
import com.motohertz.intercom.ui.theme.MotoRadii
import com.motohertz.intercom.ui.theme.MotoShapes
import com.motohertz.intercom.ui.theme.MotoSpacing
import com.motohertz.intercom.ui.theme.MotoTextStyles
import com.motohertz.intercom.ui.theme.MotoTypography
import com.motohertz.intercom.ui.theme.tabular

enum class JoinSheetTab(val label: String) {
    SCAN_QR("Scan QR"),
    NEARBY_RADAR("Nearby"),
    ENTER_PIN("Enter PIN")
}

/**
 * Pure JVM-testable helpers for Join Room validation and rejection messaging.
 */
object JoinRoomHelpers {
    fun shortTransportPill(transport: TransportId): String = when (transport) {
        TransportId.LAN_UDP -> "LAN"
        TransportId.WIFI_DIRECT -> "Wi-Fi Direct"
        TransportId.BLUETOOTH_RFCOMM -> "Bluetooth"
        TransportId.INTERNET_RELAY -> "Internet"
        else -> transport.label
    }

    fun formatJoinRejectionMessage(event: RoomSessionManager.JoinRejectionEvent): String {
        val raw = event.message.trim()
        if (raw.isNotEmpty()) return raw
        return when (event.reasonCode) {
            PacketProtocol.REJECT_WRONG_PIN -> "Wrong PIN — double-check the Host's 4-digit Room PIN."
            PacketProtocol.REJECT_ROOM_FULL -> "Room Full (${PacketProtocol.MAX_ROOM_PEERS}/${PacketProtocol.MAX_ROOM_PEERS})."
            PacketProtocol.REJECT_VERSION_MISMATCH -> "Protocol version mismatch — update MotoHertz on both phones."
            PacketProtocol.REJECT_HOST_CLOSING -> "Host closed this room."
            else -> "Could not join room. Please try again."
        }
    }

    fun buildManualHints(
        lanIp: String,
        lanPortText: String,
        internetRoomCode: String = ""
    ): TransportHints {
        val port = lanPortText.trim().toIntOrNull()?.takeIf { it in 1024..65535 }
            ?: QrPayloadCodec.DEFAULT_LAN_PORT
        return TransportHints(
            lanHostIp = lanIp.trim(),
            lanPort = port,
            internetRoomCode = internetRoomCode.trim().uppercase()
        )
    }
}

/**
 * Lobby Join Room Bottom Sheet (Auto-Client) with 3 crisp sections:
 * 1. **Scan QR**: Instant offline QR scan (`onRequestQrScan`) with deferred Camera permission note.
 * 2. **Nearby Radar**: Live discovered MotoHertz rooms (`LAN` / `Wi-Fi Direct`) with 1-tap Join
 *    and bounded Rescan (zero spinning loaders).
 * 3. **Enter PIN**: Large tabular 4-digit PIN entry + collapsible optional LAN IP / Port fallback.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun JoinRoomSheet(
    nearbyRooms: List<NearbyRoomInfo>,
    isScanningNearby: Boolean,
    onDismiss: () -> Unit,
    onRequestQrScan: () -> Unit,
    onJoinNearbyRoom: (room: NearbyRoomInfo, pinOverride: String) -> Unit,
    onJoinByPin: (pin: String, hints: TransportHints) -> Unit,
    onRefreshNearby: () -> Unit,
    modifier: Modifier = Modifier,
    initialPin: String = "",
    initialLanIp: String = "",
    initialTab: JoinSheetTab = JoinSheetTab.SCAN_QR,
    joinRejection: RoomSessionManager.JoinRejectionEvent? = null,
    onSetRadarActive: ((Boolean) -> Unit)? = null,
    onDismissRejection: () -> Unit = {}
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

    DisposableEffect(onSetRadarActive) {
        onSetRadarActive?.invoke(true)
        onDispose {
            onSetRadarActive?.invoke(false)
        }
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        modifier = modifier,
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
        JoinRoomSheetContent(
            nearbyRooms = nearbyRooms,
            isScanningNearby = isScanningNearby,
            initialPin = initialPin,
            initialLanIp = initialLanIp,
            initialTab = initialTab,
            joinRejection = joinRejection,
            onDismiss = onDismiss,
            onRequestQrScan = onRequestQrScan,
            onJoinNearbyRoom = onJoinNearbyRoom,
            onJoinByPin = onJoinByPin,
            onRefreshNearby = onRefreshNearby,
            onDismissRejection = onDismissRejection
        )
    }
}

@Composable
internal fun JoinRoomSheetContent(
    nearbyRooms: List<NearbyRoomInfo>,
    isScanningNearby: Boolean,
    initialPin: String,
    initialLanIp: String,
    initialTab: JoinSheetTab,
    joinRejection: RoomSessionManager.JoinRejectionEvent?,
    onDismiss: () -> Unit,
    onRequestQrScan: () -> Unit,
    onJoinNearbyRoom: (room: NearbyRoomInfo, pinOverride: String) -> Unit,
    onJoinByPin: (pin: String, hints: TransportHints) -> Unit,
    onRefreshNearby: () -> Unit,
    onDismissRejection: () -> Unit
) {
    var selectedTab by rememberSaveable { mutableStateOf(initialTab) }
    var manualPin by rememberSaveable {
        mutableStateOf(RoomCreationHelpers.sanitizePinInput(initialPin))
    }
    var lanIp by rememberSaveable { mutableStateOf(initialLanIp.trim()) }
    var lanPortText by rememberSaveable {
        mutableStateOf(QrPayloadCodec.DEFAULT_LAN_PORT.toString())
    }
    var showAdvancedLan by rememberSaveable { mutableStateOf(initialLanIp.isNotBlank()) }
    var pendingPinRoomId by remember { mutableStateOf<String?>(null) }
    var pendingNearbyPin by remember { mutableStateOf("") }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .navigationBarsPadding()
            .padding(horizontal = MotoSpacing.ScreenHorizontal)
            .padding(top = 4.dp, bottom = 20.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        // Header
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Column {
                Text(
                    text = "Join Room",
                    style = MotoTextStyles.SheetTitle,
                    color = MotoColors.TextPrimary
                )
                Text(
                    text = "Scan Host QR, tap a nearby room, or enter PIN",
                    style = MotoTextStyles.MicroCaption,
                    color = MotoColors.TextSecondary
                )
            }
            IconButton(onClick = onDismiss) {
                Icon(
                    imageVector = Icons.Rounded.Close,
                    contentDescription = "Close",
                    tint = MotoColors.TextSecondary
                )
            }
        }

        // Optional Join Rejection Alert Banner
        if (joinRejection != null) {
            JoinRejectionBanner(
                rejection = joinRejection,
                onDismiss = onDismissRejection
            )
        }

        // 3-Tab Pill Switcher
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(44.dp)
                .clip(MotoRadii.PillShape)
                .background(MotoColors.SurfaceCard)
                .border(1.dp, MotoColors.StrokeSubtle, MotoRadii.PillShape)
                .padding(3.dp),
            horizontalArrangement = Arrangement.spacedBy(3.dp)
        ) {
            JoinSheetTab.entries.forEach { tab ->
                val selected = tab == selectedTab
                val label = if (tab == JoinSheetTab.NEARBY_RADAR && nearbyRooms.isNotEmpty()) {
                    "${tab.label} (${nearbyRooms.size})"
                } else {
                    tab.label
                }
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .height(38.dp)
                        .clip(MotoRadii.PillShape)
                        .background(if (selected) MotoColors.SurfacePill else Color.Transparent)
                        .border(
                            width = 1.dp,
                            color = if (selected) MotoColors.Cyan.copy(alpha = 0.55f) else Color.Transparent,
                            shape = MotoRadii.PillShape
                        )
                        .clickable(role = Role.Tab) { selectedTab = tab },
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = label,
                        style = MotoTextStyles.LabelPill,
                        color = if (selected) MotoColors.Cyan else MotoColors.TextSecondary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }

        when (selectedTab) {
            JoinSheetTab.SCAN_QR -> ScanQrTabSection(onRequestQrScan = onRequestQrScan)

            JoinSheetTab.NEARBY_RADAR -> NearbyRadarTabSection(
                nearbyRooms = nearbyRooms,
                isScanningNearby = isScanningNearby,
                pendingPinRoomId = pendingPinRoomId,
                pendingNearbyPin = pendingNearbyPin,
                onPendingPinChange = { pendingNearbyPin = RoomCreationHelpers.sanitizePinInput(it) },
                onRefreshNearby = onRefreshNearby,
                onTapRoom = { room ->
                    if (room.roomPin.length == 4 && room.roomPin.all(Char::isDigit)) {
                        onJoinNearbyRoom(room, room.roomPin)
                    } else if (pendingPinRoomId == room.id) {
                        pendingPinRoomId = null
                    } else {
                        pendingPinRoomId = room.id
                        pendingNearbyPin = ""
                    }
                },
                onConfirmNearbyPin = { room ->
                    if (RoomCreationHelpers.isValidPin(pendingNearbyPin)) {
                        onJoinNearbyRoom(room, pendingNearbyPin)
                    }
                }
            )

            JoinSheetTab.ENTER_PIN -> EnterPinTabSection(
                pin = manualPin,
                lanIp = lanIp,
                lanPortText = lanPortText,
                showAdvancedLan = showAdvancedLan,
                onPinChange = { manualPin = RoomCreationHelpers.sanitizePinInput(it) },
                onLanIpChange = { lanIp = it.trim() },
                onLanPortChange = { lanPortText = it.filter(Char::isDigit).take(5) },
                onToggleAdvanced = { showAdvancedLan = !showAdvancedLan },
                onSubmit = {
                    val hints = JoinRoomHelpers.buildManualHints(lanIp, lanPortText)
                    onJoinByPin(PacketProtocol.normalizePin(manualPin), hints)
                }
            )
        }
    }
}

@Composable
private fun ScanQrTabSection(onRequestQrScan: () -> Unit) {
    MotoCard(
        modifier = Modifier.fillMaxWidth(),
        containerColor = MotoColors.SurfaceCard,
        accentBorderColor = MotoColors.Cyan.copy(alpha = 0.35f)
    ) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(56.dp)
                    .clip(RoundedCornerShape(16.dp))
                    .background(MotoColors.CyanContainer),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = Icons.Rounded.QrCodeScanner,
                    contentDescription = null,
                    tint = MotoColors.Cyan,
                    modifier = Modifier.size(30.dp)
                )
            }

            Text(
                text = "Instant Roadside QR Join",
                style = MotoTextStyles.CardHeroTitle,
                color = MotoColors.TextPrimary
            )
            Text(
                text = "Point your camera at the Host's MotoHertz QR code to auto-configure PIN, Wi-Fi Direct, LAN, and Bluetooth fallback in one scan.",
                style = MotoTypography.bodySmall,
                color = MotoColors.TextSecondary,
                textAlign = TextAlign.Center
            )

            Button(
                onClick = onRequestQrScan,
                modifier = Modifier
                    .fillMaxWidth()
                    .defaultMinSize(minHeight = 52.dp),
                shape = MotoShapes.medium,
                colors = ButtonDefaults.buttonColors(
                    containerColor = MotoColors.Cyan,
                    contentColor = MotoColors.CyanOnSecondary
                )
            ) {
                Icon(
                    imageVector = Icons.Rounded.QrCodeScanner,
                    contentDescription = null,
                    modifier = Modifier.size(20.dp)
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = "Open Camera to Scan QR",
                    style = MotoTypography.labelLarge
                )
            }

            Text(
                text = "Camera permission is requested only when you tap above.",
                style = MotoTextStyles.MicroCaption,
                color = MotoColors.TextDim
            )
        }
    }
}

@Composable
private fun NearbyRadarTabSection(
    nearbyRooms: List<NearbyRoomInfo>,
    isScanningNearby: Boolean,
    pendingPinRoomId: String?,
    pendingNearbyPin: String,
    onPendingPinChange: (String) -> Unit,
    onRefreshNearby: () -> Unit,
    onTapRoom: (NearbyRoomInfo) -> Unit,
    onConfirmNearbyPin: (NearbyRoomInfo) -> Unit
) {
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Icon(
                    imageVector = Icons.Rounded.Radar,
                    contentDescription = null,
                    tint = MotoColors.Cyan,
                    modifier = Modifier.size(16.dp)
                )
                Text(
                    text = if (isScanningNearby) {
                        "Listening on LAN & Wi-Fi Direct"
                    } else {
                        "Radar paused"
                    },
                    style = MotoTextStyles.MicroCaption,
                    color = MotoColors.TextSecondary
                )
            }

            Surface(
                onClick = onRefreshNearby,
                shape = MotoRadii.PillShape,
                color = MotoColors.CyanContainer,
                border = BorderStroke(1.dp, MotoColors.Cyan.copy(alpha = 0.45f)),
                tonalElevation = 0.dp
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Refresh,
                        contentDescription = "Rescan nearby rooms",
                        tint = MotoColors.Cyan,
                        modifier = Modifier.size(14.dp)
                    )
                    Text(
                        text = "Rescan",
                        style = MotoTextStyles.LabelPill,
                        color = MotoColors.Cyan
                    )
                }
            }
        }

        if (nearbyRooms.isEmpty()) {
            MotoCard(
                modifier = Modifier.fillMaxWidth(),
                containerColor = MotoColors.SurfaceSubtle
            ) {
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Text(
                        text = "No MotoHertz rooms detected nearby",
                        style = MotoTypography.titleSmall,
                        color = MotoColors.TextPrimary
                    )
                    Text(
                        text = "Ask the Host to tap Create Room, then tap Rescan or scan their QR code.",
                        style = MotoTypography.bodySmall,
                        color = MotoColors.TextSecondary,
                        textAlign = TextAlign.Center
                    )
                }
            }
        } else {
            nearbyRooms.forEach { room ->
                val isEnteringPin = pendingPinRoomId == room.id
                NearbyRoomRowCard(
                    room = room,
                    isEnteringPin = isEnteringPin,
                    pinInput = pendingNearbyPin,
                    onPinChange = onPendingPinChange,
                    onTapJoin = { onTapRoom(room) },
                    onConfirmPin = { onConfirmNearbyPin(room) }
                )
            }
        }
    }
}

@Composable
internal fun NearbyRoomRowCard(
    room: NearbyRoomInfo,
    isEnteringPin: Boolean,
    pinInput: String,
    onPinChange: (String) -> Unit,
    onTapJoin: () -> Unit,
    onConfirmPin: () -> Unit,
    modifier: Modifier = Modifier
) {
    val displayTitle = room.roomName.ifBlank {
        room.hostName.ifBlank { "MotoHertz Ride" }
    }
    val transportLabel = JoinRoomHelpers.shortTransportPill(room.transport)
    val hostCaption = if (room.hostName.isNotBlank() && room.hostName != displayTitle) {
        "Host: ${room.hostName} · ${room.occupancyLabel} riders"
    } else {
        "${room.occupancyLabel} riders"
    }

    MotoCard(
        modifier = modifier.fillMaxWidth(),
        contentPadding = PaddingValues(14.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Text(
                        text = displayTitle,
                        style = MotoTypography.titleSmall,
                        color = MotoColors.TextPrimary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false)
                    )
                    Box(
                        modifier = Modifier
                            .clip(MotoRadii.PillShape)
                            .background(MotoColors.CyanContainer)
                            .padding(horizontal = 8.dp, vertical = 2.dp)
                    ) {
                        Text(
                            text = transportLabel,
                            style = MotoTextStyles.MicroCaption,
                            color = MotoColors.Cyan
                        )
                    }
                }
                Spacer(modifier = Modifier.height(3.dp))
                Text(
                    text = hostCaption,
                    style = MotoTextStyles.MicroCaption,
                    color = MotoColors.TextSecondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }

            OutlinedButton(
                onClick = onTapJoin,
                enabled = !room.isFull,
                shape = MotoRadii.PillShape,
                contentPadding = PaddingValues(horizontal = 14.dp, vertical = 0.dp),
                modifier = Modifier.defaultMinSize(minHeight = 36.dp),
                border = BorderStroke(
                    1.dp,
                    if (room.isFull) MotoColors.StrokeSubtle else MotoColors.Cyan
                ),
                colors = ButtonDefaults.outlinedButtonColors(
                    contentColor = MotoColors.Cyan,
                    disabledContentColor = MotoColors.TextDim
                )
            ) {
                Text(
                    text = if (room.isFull) "Full" else "Join",
                    style = MotoTextStyles.LabelPill
                )
            }
        }

        if (isEnteringPin) {
            Spacer(modifier = Modifier.height(10.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                OutlinedTextField(
                    value = pinInput,
                    onValueChange = onPinChange,
                    modifier = Modifier.weight(1f),
                    singleLine = true,
                    placeholder = { Text("Enter 4-digit PIN", color = MotoColors.TextDim) },
                    textStyle = MotoTypography.bodyMedium.tabular(),
                    keyboardOptions = KeyboardOptions(
                        keyboardType = KeyboardType.Number,
                        imeAction = ImeAction.Done
                    ),
                    keyboardActions = KeyboardActions(onDone = { onConfirmPin() }),
                    shape = MotoShapes.small,
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedContainerColor = MotoColors.SurfaceSubtle,
                        unfocusedContainerColor = MotoColors.SurfaceSubtle,
                        focusedBorderColor = MotoColors.Cyan,
                        unfocusedBorderColor = MotoColors.StrokeSubtle,
                        focusedTextColor = MotoColors.TextPrimary,
                        unfocusedTextColor = MotoColors.TextPrimary
                    )
                )
                Button(
                    onClick = onConfirmPin,
                    enabled = RoomCreationHelpers.isValidPin(pinInput),
                    shape = MotoShapes.small,
                    modifier = Modifier.defaultMinSize(minHeight = 48.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MotoColors.Cyan,
                        contentColor = MotoColors.CyanOnSecondary
                    )
                ) {
                    Text(text = "Connect", style = MotoTextStyles.LabelPill)
                }
            }
        }
    }
}

@Composable
private fun EnterPinTabSection(
    pin: String,
    lanIp: String,
    lanPortText: String,
    showAdvancedLan: Boolean,
    onPinChange: (String) -> Unit,
    onLanIpChange: (String) -> Unit,
    onLanPortChange: (String) -> Unit,
    onToggleAdvanced: () -> Unit,
    onSubmit: () -> Unit
) {
    val focusManager = LocalFocusManager.current
    val isValid = RoomCreationHelpers.isValidPin(pin)

    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        MotoSectionHeader(
            title = "4-Digit Room PIN",
            trailingText = "${pin.length}/4 digits"
        )

        // Large Tabular PIN Input
        OutlinedTextField(
            value = pin,
            onValueChange = onPinChange,
            modifier = Modifier.fillMaxWidth(),
            singleLine = true,
            textStyle = MotoTextStyles.PinDisplay.copy(textAlign = TextAlign.Center),
            placeholder = {
                Text(
                    text = "0000",
                    style = MotoTextStyles.PinDisplay,
                    color = MotoColors.TextDim,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth()
                )
            },
            leadingIcon = {
                Icon(
                    imageVector = Icons.Rounded.Dialpad,
                    contentDescription = null,
                    tint = MotoColors.Cyan
                )
            },
            keyboardOptions = KeyboardOptions(
                keyboardType = KeyboardType.Number,
                imeAction = ImeAction.Done
            ),
            keyboardActions = KeyboardActions(
                onDone = {
                    focusManager.clearFocus()
                    if (isValid) onSubmit()
                }
            ),
            shape = MotoShapes.medium,
            colors = OutlinedTextFieldDefaults.colors(
                focusedContainerColor = MotoColors.SurfaceCard,
                unfocusedContainerColor = MotoColors.SurfaceCard,
                focusedBorderColor = MotoColors.Cyan,
                unfocusedBorderColor = MotoColors.StrokeSubtle,
                focusedTextColor = MotoColors.Cyan,
                unfocusedTextColor = MotoColors.Cyan,
                cursorColor = MotoColors.Cyan
            )
        )

        // Collapsible Optional Direct LAN IP / Port
        Surface(
            onClick = onToggleAdvanced,
            shape = MotoShapes.medium,
            color = MotoColors.SurfaceCard,
            border = BorderStroke(1.dp, MotoColors.StrokeSubtle),
            tonalElevation = 0.dp
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 14.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Optional Direct LAN IP",
                        style = MotoTypography.titleSmall,
                        color = MotoColors.TextPrimary
                    )
                    Text(
                        text = "Use when on a shared hotspot or router",
                        style = MotoTextStyles.MicroCaption,
                        color = MotoColors.TextDim
                    )
                }
                Icon(
                    imageVector = if (showAdvancedLan) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                    contentDescription = "Toggle Direct LAN IP fields",
                    tint = MotoColors.TextSecondary
                )
            }
        }

        if (showAdvancedLan) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                OutlinedTextField(
                    value = lanIp,
                    onValueChange = onLanIpChange,
                    modifier = Modifier.weight(2f),
                    singleLine = true,
                    label = { Text("Host IP (optional)") },
                    placeholder = { Text("192.168.43.1", color = MotoColors.TextDim) },
                    textStyle = MotoTypography.bodyMedium.tabular(),
                    keyboardOptions = KeyboardOptions(
                        keyboardType = KeyboardType.Uri,
                        imeAction = ImeAction.Next
                    ),
                    shape = MotoShapes.medium,
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedContainerColor = MotoColors.SurfaceCard,
                        unfocusedContainerColor = MotoColors.SurfaceCard,
                        focusedBorderColor = MotoColors.Cyan,
                        unfocusedBorderColor = MotoColors.StrokeSubtle,
                        focusedTextColor = MotoColors.TextPrimary,
                        unfocusedTextColor = MotoColors.TextPrimary
                    )
                )
                OutlinedTextField(
                    value = lanPortText,
                    onValueChange = onLanPortChange,
                    modifier = Modifier.weight(1f),
                    singleLine = true,
                    label = { Text("Port") },
                    textStyle = MotoTypography.bodyMedium.tabular(),
                    keyboardOptions = KeyboardOptions(
                        keyboardType = KeyboardType.Number,
                        imeAction = ImeAction.Done
                    ),
                    shape = MotoShapes.medium,
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedContainerColor = MotoColors.SurfaceCard,
                        unfocusedContainerColor = MotoColors.SurfaceCard,
                        focusedBorderColor = MotoColors.Cyan,
                        unfocusedBorderColor = MotoColors.StrokeSubtle,
                        focusedTextColor = MotoColors.TextPrimary,
                        unfocusedTextColor = MotoColors.TextPrimary
                    )
                )
            }
        }

        Button(
            onClick = onSubmit,
            enabled = isValid,
            modifier = Modifier
                .fillMaxWidth()
                .defaultMinSize(minHeight = 54.dp),
            shape = MotoShapes.medium,
            colors = ButtonDefaults.buttonColors(
                containerColor = MotoColors.Cyan,
                contentColor = MotoColors.CyanOnSecondary,
                disabledContainerColor = MotoColors.SurfacePill,
                disabledContentColor = MotoColors.TextDim
            )
        ) {
            Text(text = "Join Room", style = MotoTypography.labelLarge)
        }
    }
}

@Composable
internal fun JoinRejectionBanner(
    rejection: RoomSessionManager.JoinRejectionEvent,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier
) {
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = MotoShapes.medium,
        color = MotoColors.CrimsonContainer,
        border = BorderStroke(1.dp, MotoColors.Crimson.copy(alpha = 0.55f)),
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
                imageVector = Icons.Rounded.ErrorOutline,
                contentDescription = null,
                tint = MotoColors.Crimson,
                modifier = Modifier.size(20.dp)
            )
            Text(
                text = JoinRoomHelpers.formatJoinRejectionMessage(rejection),
                style = MotoTypography.bodySmall,
                color = MotoColors.TextPrimary,
                modifier = Modifier.weight(1f)
            )
            IconButton(
                onClick = onDismiss,
                modifier = Modifier.size(32.dp)
            ) {
                Icon(
                    imageVector = Icons.Rounded.Close,
                    contentDescription = "Dismiss error",
                    tint = MotoColors.TextSecondary,
                    modifier = Modifier.size(16.dp)
                )
            }
        }
    }
}

@Preview(showBackground = true, backgroundColor = 0xFF10141B, widthDp = 360)
@Composable
private fun JoinRoomSheetRadarPreview() {
    MotoHertzTheme {
        JoinRoomSheetContent(
            nearbyRooms = listOf(
                NearbyRoomInfo(
                    id = "1",
                    roomName = "Sunday Ride",
                    hostName = "Sarah",
                    roomPin = "4829",
                    peerCount = 2,
                    maxPeers = 6,
                    transport = TransportId.LAN_UDP
                ),
                NearbyRoomInfo(
                    id = "2",
                    roomName = "Mountain Pass",
                    hostName = "Devon",
                    roomPin = "",
                    peerCount = 6,
                    maxPeers = 6,
                    transport = TransportId.WIFI_DIRECT
                )
            ),
            isScanningNearby = true,
            initialPin = "",
            initialLanIp = "",
            initialTab = JoinSheetTab.NEARBY_RADAR,
            joinRejection = null,
            onDismiss = {},
            onRequestQrScan = {},
            onJoinNearbyRoom = { _, _ -> },
            onJoinByPin = { _, _ -> },
            onRefreshNearby = {},
            onDismissRejection = {}
        )
    }
}
