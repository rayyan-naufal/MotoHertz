package com.motohertz.intercom.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.material.icons.rounded.Podcasts
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.motohertz.intercom.core.PacketProtocol
import com.motohertz.intercom.data.AppPrefs
import com.motohertz.intercom.transport.TransportPreset
import com.motohertz.intercom.ui.components.MotoSectionHeader
import com.motohertz.intercom.ui.theme.MotoColors
import com.motohertz.intercom.ui.theme.MotoHertzTheme
import com.motohertz.intercom.ui.theme.MotoRadii
import com.motohertz.intercom.ui.theme.MotoShapes
import com.motohertz.intercom.ui.theme.MotoSpacing
import com.motohertz.intercom.ui.theme.MotoTextStyles
import com.motohertz.intercom.ui.theme.MotoTypography
import com.motohertz.intercom.ui.theme.tabular
import kotlin.random.Random

/**
 * Pure JVM-testable helpers for Room Creation & PIN validation.
 */
object RoomCreationHelpers {
    fun generateRandomPin(random: Random = Random.Default): String {
        val number = random.nextInt(1000, 10000)
        return number.toString()
    }

    fun sanitizePinInput(raw: String): String {
        return raw.filter(Char::isDigit).take(4)
    }

    fun isValidPin(pin: String): Boolean {
        return pin.length == 4 && pin.all(Char::isDigit)
    }

    fun resolveRoomName(input: String, riderCallsign: String): String {
        val trimmed = input.trim().take(AppPrefs.MAX_ROOM_NAME_LEN).trim()
        if (trimmed.isNotBlank()) return trimmed
        val cleanRider = riderCallsign.trim().ifBlank { AppPrefs.DEFAULT_RIDER_CALLSIGN }
        return "$cleanRider's Ride".take(AppPrefs.MAX_ROOM_NAME_LEN)
    }

    fun shortPresetLabel(preset: TransportPreset): String = when (preset) {
        TransportPreset.AUTO_SMART -> "Auto Smart"
        TransportPreset.AUTO_WITH_INTERNET -> "Auto + Internet"
        TransportPreset.AUTO_WIFI_DIRECT_FIRST -> "Wi-Fi Direct First"
        TransportPreset.LAN_HOTSPOT_ONLY -> "LAN / Hotspot"
        TransportPreset.WIFI_DIRECT_ONLY -> "Wi-Fi Direct"
        TransportPreset.BLUETOOTH_ONLY -> "Bluetooth"
        TransportPreset.INTERNET_ONLY -> "Internet Relay"
        else -> preset.label
    }
}

/**
 * Lobby Create Room Bottom Sheet (Auto-Host):
 * - Optional Room Name (defaults to "<Callsign>'s Ride")
 * - Auto-generated / editable 4-digit tabular PIN with 1-tap Randomize
 * - Transport Preset chip selector
 * - 1-tap "Create & Launch" CTA
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CreateRoomSheet(
    riderCallsign: String,
    initialRoomName: String,
    initialPin: String,
    initialPreset: TransportPreset,
    onDismiss: () -> Unit,
    onCreateRoom: (roomName: String, pin: String, preset: TransportPreset) -> Unit,
    modifier: Modifier = Modifier
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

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
        CreateRoomSheetContent(
            riderCallsign = riderCallsign,
            initialRoomName = initialRoomName,
            initialPin = initialPin,
            initialPreset = initialPreset,
            onDismiss = onDismiss,
            onCreateRoom = onCreateRoom
        )
    }
}

@Composable
internal fun CreateRoomSheetContent(
    riderCallsign: String,
    initialRoomName: String,
    initialPin: String,
    initialPreset: TransportPreset,
    onDismiss: () -> Unit,
    onCreateRoom: (roomName: String, pin: String, preset: TransportPreset) -> Unit
) {
    val focusManager = LocalFocusManager.current
    var roomName by rememberSaveable {
        mutableStateOf(initialRoomName.take(AppPrefs.MAX_ROOM_NAME_LEN))
    }
    var pin by rememberSaveable {
        mutableStateOf(
            if (RoomCreationHelpers.isValidPin(initialPin)) {
                initialPin
            } else {
                RoomCreationHelpers.generateRandomPin()
            }
        )
    }
    var selectedPreset by rememberSaveable {
        mutableStateOf(
            if (initialPreset in TransportPreset.userSelectablePresets) {
                initialPreset
            } else {
                TransportPreset.AUTO_SMART
            }
        )
    }

    val defaultPlaceholder = remember(riderCallsign) {
        RoomCreationHelpers.resolveRoomName("", riderCallsign)
    }
    val canLaunch = RoomCreationHelpers.isValidPin(pin)

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .navigationBarsPadding()
            .padding(horizontal = MotoSpacing.ScreenHorizontal)
            .padding(top = 4.dp, bottom = 20.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        // Sheet Header
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Box(
                    modifier = Modifier
                        .size(36.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(MotoColors.EmeraldContainer),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Podcasts,
                        contentDescription = null,
                        tint = MotoColors.Emerald,
                        modifier = Modifier.size(20.dp)
                    )
                }
                Column {
                    Text(
                        text = "Create Room",
                        style = MotoTextStyles.SheetTitle,
                        color = MotoColors.TextPrimary
                    )
                    Text(
                        text = "Host up to 6 riders · QR ready immediately",
                        style = MotoTextStyles.MicroCaption,
                        color = MotoColors.TextSecondary
                    )
                }
            }

            IconButton(onClick = onDismiss) {
                Icon(
                    imageVector = Icons.Rounded.Close,
                    contentDescription = "Close",
                    tint = MotoColors.TextSecondary
                )
            }
        }

        // Room Name Field
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            MotoSectionHeader(
                title = "Room Name (Optional)",
                trailingText = "${roomName.length}/${AppPrefs.MAX_ROOM_NAME_LEN}"
            )
            OutlinedTextField(
                value = roomName,
                onValueChange = { next ->
                    roomName = next.replace("\n", "").take(AppPrefs.MAX_ROOM_NAME_LEN)
                },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
                placeholder = {
                    Text(text = defaultPlaceholder, color = MotoColors.TextDim)
                },
                keyboardOptions = KeyboardOptions(
                    capitalization = KeyboardCapitalization.Words,
                    imeAction = ImeAction.Next
                ),
                shape = MotoShapes.medium,
                colors = OutlinedTextFieldDefaults.colors(
                    focusedContainerColor = MotoColors.SurfaceCard,
                    unfocusedContainerColor = MotoColors.SurfaceCard,
                    focusedBorderColor = MotoColors.Emerald,
                    unfocusedBorderColor = MotoColors.StrokeSubtle,
                    focusedTextColor = MotoColors.TextPrimary,
                    unfocusedTextColor = MotoColors.TextPrimary,
                    cursorColor = MotoColors.Emerald
                )
            )
        }

        // 4-Digit Room PIN + Randomize
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            MotoSectionHeader(
                title = "4-Digit Room PIN",
                trailingText = "Required for partners to join"
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                OutlinedTextField(
                    value = pin,
                    onValueChange = { pin = RoomCreationHelpers.sanitizePinInput(it) },
                    modifier = Modifier.weight(1f),
                    singleLine = true,
                    textStyle = MotoTextStyles.CardHeroTitle.tabular(),
                    placeholder = {
                        Text(text = PacketProtocol.DEFAULT_PIN, color = MotoColors.TextDim)
                    },
                    keyboardOptions = KeyboardOptions(
                        keyboardType = KeyboardType.Number,
                        imeAction = ImeAction.Done
                    ),
                    keyboardActions = KeyboardActions(onDone = { focusManager.clearFocus() }),
                    shape = MotoShapes.medium,
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedContainerColor = MotoColors.SurfaceCard,
                        unfocusedContainerColor = MotoColors.SurfaceCard,
                        focusedBorderColor = MotoColors.Emerald,
                        unfocusedBorderColor = MotoColors.StrokeSubtle,
                        focusedTextColor = MotoColors.Emerald,
                        unfocusedTextColor = MotoColors.Emerald,
                        cursorColor = MotoColors.Emerald
                    )
                )

                Surface(
                    onClick = { pin = RoomCreationHelpers.generateRandomPin() },
                    modifier = Modifier.height(54.dp),
                    shape = MotoShapes.medium,
                    color = MotoColors.SurfaceCard,
                    border = BorderStroke(1.dp, MotoColors.StrokeStrong),
                    tonalElevation = 0.dp
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Refresh,
                            contentDescription = "Generate random PIN",
                            tint = MotoColors.Cyan,
                            modifier = Modifier.size(18.dp)
                        )
                        Text(
                            text = "Random",
                            style = MotoTextStyles.LabelPill,
                            color = MotoColors.TextPrimary
                        )
                    }
                }
            }
        }

        // Transport Preset Chip Selector
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            MotoSectionHeader(
                title = "Connection Mode",
                trailingText = RoomCreationHelpers.shortPresetLabel(selectedPreset)
            )
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                TransportPreset.userSelectablePresets.forEach { preset ->
                    val isSelected = preset == selectedPreset
                    Surface(
                        modifier = Modifier
                            .clip(MotoRadii.PillShape)
                            .clickable(role = Role.RadioButton) { selectedPreset = preset },
                        shape = MotoRadii.PillShape,
                        color = if (isSelected) MotoColors.EmeraldContainer else MotoColors.SurfaceCard,
                        border = BorderStroke(
                            width = if (isSelected) 1.5.dp else 1.dp,
                            color = if (isSelected) MotoColors.Emerald else MotoColors.StrokeSubtle
                        ),
                        tonalElevation = 0.dp
                    ) {
                        Text(
                            text = RoomCreationHelpers.shortPresetLabel(preset),
                            style = MotoTextStyles.LabelPill,
                            color = if (isSelected) MotoColors.Emerald else MotoColors.TextSecondary,
                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp)
                        )
                    }
                }
            }
            Text(
                text = selectedPreset.label,
                style = MotoTextStyles.MicroCaption,
                color = MotoColors.TextDim
            )
        }

        Spacer(modifier = Modifier.height(2.dp))

        // Primary Create & Launch CTA
        Button(
            onClick = {
                val resolvedName = RoomCreationHelpers.resolveRoomName(roomName, riderCallsign)
                onCreateRoom(resolvedName, PacketProtocol.normalizePin(pin), selectedPreset)
            },
            enabled = canLaunch,
            modifier = Modifier
                .fillMaxWidth()
                .defaultMinSize(minHeight = 54.dp),
            shape = MotoShapes.medium,
            contentPadding = PaddingValues(vertical = 14.dp),
            colors = ButtonDefaults.buttonColors(
                containerColor = MotoColors.Emerald,
                contentColor = MotoColors.EmeraldOnPrimary,
                disabledContainerColor = MotoColors.SurfacePill,
                disabledContentColor = MotoColors.TextDim
            )
        ) {
            Icon(
                imageVector = Icons.Rounded.Podcasts,
                contentDescription = null,
                modifier = Modifier.size(20.dp)
            )
            Spacer(modifier = Modifier.width(8.dp))
            Text(
                text = "Create & Launch Room",
                style = MotoTypography.labelLarge
            )
        }
    }
}

@Preview(showBackground = true, backgroundColor = 0xFF10141B, widthDp = 360)
@Composable
private fun CreateRoomSheetPreview() {
    MotoHertzTheme {
        CreateRoomSheetContent(
            riderCallsign = "Alex",
            initialRoomName = "Sunday Ride",
            initialPin = "4829",
            initialPreset = TransportPreset.AUTO_SMART,
            onDismiss = {},
            onCreateRoom = { _, _, _ -> }
        )
    }
}
