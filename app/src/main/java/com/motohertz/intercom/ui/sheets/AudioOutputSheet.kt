package com.motohertz.intercom.ui.sheets

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material.icons.rounded.BluetoothAudio
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Headphones
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.PhoneInTalk
import androidx.compose.material.icons.rounded.RadioButtonUnchecked
import androidx.compose.material.icons.rounded.SettingsInputComponent
import androidx.compose.material.icons.rounded.Smartphone
import androidx.compose.material3.BottomSheetDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.motohertz.intercom.audio.AudioOutputMode
import com.motohertz.intercom.audio.MicInputMode
import com.motohertz.intercom.domain.AudioRouteInfo
import com.motohertz.intercom.domain.MicDeviceType
import com.motohertz.intercom.domain.RouteDeviceType
import com.motohertz.intercom.service.IntercomController
import com.motohertz.intercom.ui.components.MotoCard
import com.motohertz.intercom.ui.components.MotoSectionHeader
import com.motohertz.intercom.ui.theme.MotoColors
import com.motohertz.intercom.ui.theme.MotoHertzTheme
import com.motohertz.intercom.ui.theme.MotoRadii
import com.motohertz.intercom.ui.theme.MotoShapes
import com.motohertz.intercom.ui.theme.MotoSpacing
import com.motohertz.intercom.ui.theme.MotoTextStyles

/**
 * Audio Output & TWS Stability ModalBottomSheet.
 *
 * Surfaces the live detected TWS earbud name (`AudioDeviceInfo.productName`), BLE Audio / SCO
 * channel status, selectable output modes, the `Keep MODE_IN_COMMUNICATION Open` lock toggle,
 * and Maps/Navigation audio ducking.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AudioOutputSheet(
    controller: IntercomController,
    onDismiss: () -> Unit
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val audioRoute by controller.audioRoute.collectAsStateWithLifecycle()
    val config by controller.config.collectAsStateWithLifecycle()

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = MotoColors.SurfaceSheet,
        contentColor = MotoColors.TextPrimary,
        scrimColor = MotoColors.ScrimBlack,
        shape = MotoRadii.SheetTopShape,
        dragHandle = {
            BottomSheetDefaults.DragHandle(color = MotoColors.StrokeStrong)
        }
    ) {
        AudioOutputSheetContent(
            audioRoute = audioRoute,
            selectedMode = config.audioOutputMode,
            selectedMicInputMode = config.micInputMode,
            keepCommModeOpen = config.keepVoiceChannelOpen,
            mapsDuckingEnabled = config.mapsDuckingEnabled,
            onSelectMode = controller::updateOutputMode,
            onSelectMicInputMode = controller::updateMicInputMode,
            onToggleKeepCommModeOpen = controller::setKeepCommModeOpen,
            onToggleMapsDucking = { enabled ->
                controller.updateSettings { it.copy(mapsDuckingEnabled = enabled) }
            }
        )
    }
}

@Composable
fun AudioOutputSheetContent(
    audioRoute: AudioRouteInfo,
    selectedMode: AudioOutputMode,
    selectedMicInputMode: MicInputMode = MicInputMode.AUTO,
    keepCommModeOpen: Boolean,
    mapsDuckingEnabled: Boolean,
    onSelectMode: (AudioOutputMode) -> Unit,
    onSelectMicInputMode: (MicInputMode) -> Unit = {},
    onToggleKeepCommModeOpen: (Boolean) -> Unit,
    onToggleMapsDucking: (Boolean) -> Unit,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = MotoSpacing.ScreenHorizontal)
            .navigationBarsPadding()
            .padding(bottom = 20.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        Text(
            text = "Audio Output & Microphone",
            style = MotoTextStyles.SheetTitle,
            color = MotoColors.TextPrimary
        )

        // Live Detected Headset / TWS Summary Card
        val isTwsDetected = audioRoute.isBluetoothConnected
        val primaryDeviceName = audioRoute.connectedTwsName
            ?.takeIf { it.isNotBlank() && isTwsDetected }
            ?: audioRoute.displayDeviceName.ifBlank { audioRoute.deviceType.label }

        val badgeAccent = when {
            audioRoute.isCallPaused -> MotoColors.Amber
            isTwsDetected || audioRoute.deviceType == RouteDeviceType.WIRED_HEADSET -> MotoColors.Emerald
            else -> MotoColors.Amber
        }

        MotoCard(
            containerColor = if (isTwsDetected) MotoColors.EmeraldContainer else MotoColors.SurfaceCard,
            accentBorderColor = badgeAccent.copy(alpha = 0.45f),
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
                        .clip(CircleShape)
                        .background(badgeAccent.copy(alpha = 0.16f)),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = when {
                            audioRoute.isCallPaused -> Icons.Rounded.PhoneInTalk
                            isTwsDetected -> Icons.Rounded.BluetoothAudio
                            audioRoute.deviceType == RouteDeviceType.WIRED_HEADSET -> Icons.Rounded.Headphones
                            else -> Icons.AutoMirrored.Rounded.VolumeUp
                        },
                        contentDescription = null,
                        tint = badgeAccent,
                        modifier = Modifier.size(22.dp)
                    )
                }

                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = primaryDeviceName,
                        style = MotoTextStyles.CardHeroTitle,
                        color = MotoColors.TextPrimary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        val protocolBadge = when {
                            audioRoute.isCallPaused -> "Paused for Call"
                            audioRoute.isBleAudio -> "BLE Audio"
                            audioRoute.isScoActive -> "BT SCO Active"
                            isTwsDetected -> audioRoute.deviceType.label
                            else -> audioRoute.deviceType.label
                        }
                        RouteBadgePill(text = protocolBadge, accent = badgeAccent)

                        if (audioRoute.isCommModeLocked && audioRoute.isVoiceChannelActive) {
                            RouteBadgePill(text = "Channel Locked", accent = MotoColors.Cyan)
                        }
                    }
                    Spacer(modifier = Modifier.height(6.dp))
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Mic,
                            contentDescription = null,
                            tint = if (audioRoute.isMicFallback) MotoColors.Amber else MotoColors.Cyan,
                            modifier = Modifier.size(14.dp)
                        )
                        Text(
                            text = "Mic: ${audioRoute.displayMicName}" +
                                if (audioRoute.isMicFallback) " (Fallback)" else "",
                            style = MotoTextStyles.MicroCaption,
                            color = if (audioRoute.isMicFallback) MotoColors.Amber else MotoColors.TextSecondary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }
        }

        // Selectable Microphone Input Source
        MotoSectionHeader(title = "Microphone Input")

        MotoCard(
            containerColor = MotoColors.SurfaceCard,
            contentPadding = PaddingValues(6.dp)
        ) {
            OutputModeOptionRow(
                title = "Auto (Prefer Wired / TWS)",
                subtitle = "Uses plugged-in wired/USB mic first, then Bluetooth TWS, then phone mic",
                icon = Icons.Rounded.Mic,
                selected = selectedMicInputMode == MicInputMode.AUTO,
                onClick = { onSelectMicInputMode(MicInputMode.AUTO) }
            )
            OutputModeOptionRow(
                title = "Wired / USB Headset Mic",
                subtitle = if (audioRoute.isWiredMicAvailable) {
                    "Forces wired 3.5mm or USB-C headset microphone (Detected)"
                } else {
                    "Forces wired 3.5mm or USB-C headset microphone when plugged in"
                },
                icon = Icons.Rounded.SettingsInputComponent,
                selected = selectedMicInputMode == MicInputMode.WIRED_HEADSET,
                onClick = { onSelectMicInputMode(MicInputMode.WIRED_HEADSET) }
            )
            OutputModeOptionRow(
                title = "Bluetooth TWS Mic",
                subtitle = if (audioRoute.isBluetoothMicAvailable) {
                    "Forces Bluetooth TWS microphone (Detected)"
                } else {
                    "Forces Bluetooth TWS microphone (SCO / LE Audio)"
                },
                icon = Icons.Rounded.BluetoothAudio,
                selected = selectedMicInputMode == MicInputMode.BLUETOOTH,
                onClick = { onSelectMicInputMode(MicInputMode.BLUETOOTH) }
            )
            OutputModeOptionRow(
                title = "Phone Mic (Built-in)",
                subtitle = "Uses the phone's built-in mic (ideal for mic-less IEMs or helmet mic placement)",
                icon = Icons.Rounded.Smartphone,
                selected = selectedMicInputMode == MicInputMode.PHONE_MIC,
                onClick = { onSelectMicInputMode(MicInputMode.PHONE_MIC) }
            )
        }

        // Selectable Output Modes
        MotoSectionHeader(title = "Output Route")

        MotoCard(
            containerColor = MotoColors.SurfaceCard,
            contentPadding = PaddingValues(6.dp)
        ) {
            OutputModeOptionRow(
                title = "Auto (Prefer TWS)",
                subtitle = "Uses connected Bluetooth TWS or wired headset automatically",
                icon = Icons.Rounded.Headphones,
                selected = selectedMode == AudioOutputMode.AUTO,
                onClick = { onSelectMode(AudioOutputMode.AUTO) }
            )
            OutputModeOptionRow(
                title = "Bluetooth TWS",
                subtitle = "Routes voice through Bluetooth SCO / BLE Audio headset",
                icon = Icons.Rounded.BluetoothAudio,
                selected = selectedMode == AudioOutputMode.BLUETOOTH,
                onClick = { onSelectMode(AudioOutputMode.BLUETOOTH) }
            )
            OutputModeOptionRow(
                title = "Speaker",
                subtitle = "Plays intercom voice on the phone loudspeaker",
                icon = Icons.AutoMirrored.Rounded.VolumeUp,
                selected = selectedMode == AudioOutputMode.SPEAKER,
                onClick = { onSelectMode(AudioOutputMode.SPEAKER) }
            )
            OutputModeOptionRow(
                title = "Earpiece",
                subtitle = "Plays intercom voice on the top phone receiver",
                icon = Icons.Rounded.Smartphone,
                selected = selectedMode == AudioOutputMode.EARPIECE,
                onClick = { onSelectMode(AudioOutputMode.EARPIECE) }
            )
        }

        // Prominent Keep MODE_IN_COMMUNICATION Open Toggle
        MotoSectionHeader(title = "TWS Stability & Ducking")

        MotoCard(
            containerColor = MotoColors.SurfaceCard,
            accentBorderColor = if (keepCommModeOpen) MotoColors.Emerald.copy(alpha = 0.35f) else null,
            contentPadding = PaddingValues(14.dp)
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .defaultMinSize(minHeight = 48.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Keep MODE_IN_COMMUNICATION Open",
                        style = MotoTextStyles.LabelPill,
                        color = MotoColors.TextPrimary
                    )
                    Spacer(modifier = Modifier.height(3.dp))
                    Text(
                        text = "Eliminates TWS connect/disconnect beeps between sentences. Turn off to listen to stereo A2DP music while silent.",
                        style = MotoTextStyles.MicroCaption,
                        color = MotoColors.TextSecondary
                    )
                }
                Spacer(modifier = Modifier.width(12.dp))
                Switch(
                    checked = keepCommModeOpen,
                    onCheckedChange = onToggleKeepCommModeOpen,
                    colors = motoSwitchColors()
                )
            }
        }

        // Maps / Navigation Ducking Toggle
        MotoCard(
            containerColor = MotoColors.SurfaceCard,
            contentPadding = PaddingValues(14.dp)
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .defaultMinSize(minHeight = 48.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Maps & Navigation Ducking",
                        style = MotoTextStyles.LabelPill,
                        color = MotoColors.TextPrimary
                    )
                    Spacer(modifier = Modifier.height(3.dp))
                    Text(
                        text = "Softly lowers intercom volume during turn-by-turn GPS voice prompts.",
                        style = MotoTextStyles.MicroCaption,
                        color = MotoColors.TextSecondary
                    )
                }
                Spacer(modifier = Modifier.width(12.dp))
                Switch(
                    checked = mapsDuckingEnabled,
                    onCheckedChange = onToggleMapsDucking,
                    colors = motoSwitchColors()
                )
            }
        }
    }
}

@Composable
private fun RouteBadgePill(
    text: String,
    accent: Color
) {
    Surface(
        shape = MotoRadii.PillShape,
        color = accent.copy(alpha = 0.14f),
        border = BorderStroke(1.dp, accent.copy(alpha = 0.40f))
    ) {
        Text(
            text = text,
            style = MotoTextStyles.MicroCaption,
            color = accent,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
            maxLines = 1
        )
    }
}

@Composable
private fun OutputModeOptionRow(
    title: String,
    subtitle: String,
    icon: ImageVector,
    selected: Boolean,
    onClick: () -> Unit
) {
    val bg = if (selected) MotoColors.SurfacePill else Color.Transparent
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = 56.dp)
            .clip(MotoShapes.small)
            .background(bg)
            .clickable(role = Role.RadioButton, onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = if (selected) MotoColors.Emerald else MotoColors.TextSecondary,
            modifier = Modifier.size(20.dp)
        )
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MotoTextStyles.LabelPill,
                color = if (selected) MotoColors.Emerald else MotoColors.TextPrimary,
                maxLines = 1
            )
            Spacer(modifier = Modifier.height(2.dp))
            Text(
                text = subtitle,
                style = MotoTextStyles.MicroCaption,
                color = MotoColors.TextSecondary,
                maxLines = 2
            )
        }
        Icon(
            imageVector = if (selected) Icons.Rounded.CheckCircle else Icons.Rounded.RadioButtonUnchecked,
            contentDescription = if (selected) "Selected" else "Not selected",
            tint = if (selected) MotoColors.Emerald else MotoColors.StrokeStrong,
            modifier = Modifier.size(20.dp)
        )
    }
}

@Preview(showBackground = true, backgroundColor = 0xFF10141B, widthDp = 360)
@Composable
private fun AudioOutputSheetPreview() {
    MotoHertzTheme {
        Box(
            modifier = Modifier
                .background(MotoColors.SurfaceSheet)
                .padding(top = 16.dp)
        ) {
            AudioOutputSheetContent(
                audioRoute = AudioRouteInfo(
                    activeMode = AudioOutputMode.AUTO,
                    deviceType = RouteDeviceType.BLE_AUDIO,
                    connectedTwsName = "Galaxy Buds2 Pro",
                    displayDeviceName = "Galaxy Buds2 Pro",
                    isBleAudio = true,
                    isBluetoothConnected = true,
                    isCommModeLocked = true,
                    isVoiceChannelActive = true
                ),
                selectedMode = AudioOutputMode.AUTO,
                keepCommModeOpen = true,
                mapsDuckingEnabled = true,
                onSelectMode = {},
                onToggleKeepCommModeOpen = {},
                onToggleMapsDucking = {}
            )
        }
    }
}
