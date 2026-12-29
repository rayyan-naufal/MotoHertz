package com.motohertz.intercom.ui.screens

import android.content.ClipData
import android.content.ClipboardManager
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
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material.icons.rounded.BatterySaver
import androidx.compose.material.icons.rounded.BugReport
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.NotificationsActive
import androidx.compose.material.icons.rounded.RadioButtonUnchecked
import androidx.compose.material.icons.rounded.RestartAlt
import androidx.compose.material.icons.rounded.Security
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.motohertz.intercom.audio.AudioOutputMode
import com.motohertz.intercom.data.AppPrefs
import com.motohertz.intercom.data.IntercomConfig
import com.motohertz.intercom.data.MicMode
import com.motohertz.intercom.domain.EarconType
import com.motohertz.intercom.domain.RiderAvatars
import com.motohertz.intercom.domain.WindFilterLevel
import com.motohertz.intercom.service.IntercomController
import com.motohertz.intercom.transport.TransportPreset
import com.motohertz.intercom.transport.TransportRole
import com.motohertz.intercom.ui.OemBatteryHelper
import com.motohertz.intercom.ui.components.MicModeSegmentedControl
import com.motohertz.intercom.ui.components.MotoCard
import com.motohertz.intercom.ui.components.MotoSectionHeader
import com.motohertz.intercom.ui.components.MotoTopBar
import com.motohertz.intercom.ui.components.RiderAvatarBadge
import com.motohertz.intercom.ui.sheets.motoSwitchColors
import com.motohertz.intercom.ui.theme.MotoColors
import com.motohertz.intercom.ui.theme.MotoHertzTheme
import com.motohertz.intercom.ui.theme.MotoRadii
import com.motohertz.intercom.ui.theme.MotoShapes
import com.motohertz.intercom.ui.theme.MotoSpacing
import com.motohertz.intercom.ui.theme.MotoTextStyles
import kotlinx.coroutines.delay

/**
 * Streamlined Material 3 Stealth OLED Settings screen for MotoHertz v1.0.0.
 *
 * Organized into 5 crisp groups (`Rider Profile`, `Connection & Transports`,
 * `Audio, Wind & TWS`, `Thermal & Battery Reliability`, `Diagnostics & About`) on a
 * pure `#000000` AMOLED canvas with 0 idle animations.
 */
@Composable
fun SettingsScreen(
    controller: IntercomController,
    onNavigateBack: () -> Unit,
    modifier: Modifier = Modifier,
    onOpenVoxCalibrator: () -> Unit = {},
    onOpenAudioOutput: () -> Unit = {},
    onOpenDiagnostics: () -> Unit = {},
    onRerunOnboarding: () -> Unit = {}
) {
    val context = LocalContext.current
    val config by controller.config.collectAsStateWithLifecycle()

    var batteryUnrestricted by remember {
        mutableStateOf(OemBatteryHelper.isIgnoringBatteryOptimizations(context))
    }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        batteryUnrestricted = OemBatteryHelper.isIgnoringBatteryOptimizations(context)
    }

    val oemGuide = remember { OemBatteryHelper.getSurvivalGuide() }

    SettingsScreenContent(
        config = config,
        batteryUnrestricted = batteryUnrestricted,
        oemGuide = oemGuide,
        onNavigateBack = onNavigateBack,
        onUpdateProfile = controller::updateProfile,
        onUpdateSettings = controller::updateSettings,
        onSetMicMode = controller::setMicMode,
        onSetKeepCommModeOpen = controller::setKeepCommModeOpen,
        onUpdateWindFilter = controller::updateWindFilter,
        onUpdateAdaptiveWindFloor = controller::updateAdaptiveWindFloor,
        onPreviewEarcon = { controller.playEarconPreview(EarconType.ATTENTION_NUDGE) },
        onOpenVoxCalibrator = onOpenVoxCalibrator,
        onOpenAudioOutput = onOpenAudioOutput,
        onOpenBatterySettings = { OemBatteryHelper.openBatterySettings(context) },
        onOpenOemAutostart = { OemBatteryHelper.openOemAutostartSettings(context) },
        onRerunOnboarding = {
            controller.updateSettings { it.copy(onboardingCompleted = false) }
            onRerunOnboarding()
        },
        onOpenDiagnostics = onOpenDiagnostics,
        onCopyDiagnosticsLog = {
            val report = controller.exportDiagnosticsText()
            val clipboard = context.getSystemService(ClipboardManager::class.java)
            clipboard?.setPrimaryClip(ClipData.newPlainText("MotoHertz Diagnostics", report))
        },
        modifier = modifier
    )
}

@Composable
fun SettingsScreenContent(
    config: IntercomConfig,
    batteryUnrestricted: Boolean,
    oemGuide: OemBatteryHelper.OemBatteryGuide,
    onNavigateBack: () -> Unit,
    onUpdateProfile: (String, Int) -> Unit,
    onUpdateSettings: ((IntercomConfig) -> IntercomConfig) -> Unit,
    onSetMicMode: (MicMode) -> Unit,
    onSetKeepCommModeOpen: (Boolean) -> Unit,
    onUpdateWindFilter: (WindFilterLevel) -> Unit,
    onUpdateAdaptiveWindFloor: (Boolean) -> Unit,
    onPreviewEarcon: () -> Unit,
    onOpenVoxCalibrator: () -> Unit,
    onOpenAudioOutput: () -> Unit,
    onOpenBatterySettings: () -> Unit,
    onOpenOemAutostart: () -> Unit,
    onRerunOnboarding: () -> Unit,
    onOpenDiagnostics: () -> Unit,
    onCopyDiagnosticsLog: () -> Unit,
    modifier: Modifier = Modifier
) {
    val focusManager = LocalFocusManager.current
    var callsignText by remember(config.riderCallsign) { mutableStateOf(config.riderCallsign) }
    var relayUrlText by remember(config.internetRelayUrl) { mutableStateOf(config.internetRelayUrl) }
    var presetExpanded by remember { mutableStateOf(false) }
    var logCopied by remember { mutableStateOf(false) }

    LaunchedEffect(logCopied) {
        if (logCopied) {
            delay(2000L)
            logCopied = false
        }
    }

    val relayUrlTrimmed = relayUrlText.trim()
    val isRelayUrlValid = relayUrlTrimmed.isEmpty() ||
        relayUrlTrimmed.startsWith("udp://", ignoreCase = true) ||
        relayUrlTrimmed.startsWith("wss://", ignoreCase = true) ||
        relayUrlTrimmed.startsWith("ws://", ignoreCase = true)

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(MotoColors.Canvas)
            .statusBarsPadding()
    ) {
        MotoTopBar(
            title = "Settings",
            subtitle = "MotoHertz v1.0.0",
            onNavigateBack = onNavigateBack
        )

        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .navigationBarsPadding(),
            contentPadding = PaddingValues(
                start = MotoSpacing.ScreenHorizontal,
                end = MotoSpacing.ScreenHorizontal,
                top = 8.dp,
                bottom = 28.dp
            ),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            // -----------------------------------------------------------------
            // 1. Rider Profile
            // -----------------------------------------------------------------
            item(key = "sec_profile") {
                MotoSectionHeader(title = "Rider Profile")
            }
            item(key = "card_profile") {
                MotoCard {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        RiderAvatarBadge(
                            avatar = RiderAvatars.byId(config.avatarId),
                            size = 52.dp
                        )
                        OutlinedTextField(
                            value = callsignText,
                            onValueChange = { raw ->
                                val clean = raw.take(AppPrefs.MAX_CALLSIGN_LEN)
                                callsignText = clean
                                if (clean.isNotBlank()) {
                                    onUpdateProfile(clean.trim(), config.avatarId)
                                }
                            },
                            label = { Text("Rider Callsign") },
                            placeholder = { Text("Rider") },
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(
                                capitalization = KeyboardCapitalization.Words,
                                imeAction = ImeAction.Done
                            ),
                            keyboardActions = KeyboardActions(
                                onDone = {
                                    val saved = callsignText.trim().ifBlank { AppPrefs.DEFAULT_RIDER_CALLSIGN }
                                    callsignText = saved
                                    onUpdateProfile(saved, config.avatarId)
                                    focusManager.clearFocus()
                                }
                            ),
                            colors = motoTextFieldColors(),
                            modifier = Modifier.weight(1f)
                        )
                    }

                    Spacer(modifier = Modifier.height(14.dp))

                    Text(
                        text = "Cockpit Avatar",
                        style = MotoTextStyles.MicroCaption,
                        color = MotoColors.TextSecondary
                    )
                    Spacer(modifier = Modifier.height(8.dp))

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        RiderAvatars.PRESETS.forEach { preset ->
                            val isSelected = preset.id == config.avatarId
                            Box(
                                modifier = Modifier
                                    .size(50.dp)
                                    .clip(CircleShape)
                                    .background(
                                        if (isSelected) MotoColors.EmeraldContainer else Color.Transparent
                                    )
                                    .border(
                                        width = if (isSelected) 1.5.dp else 0.dp,
                                        color = if (isSelected) MotoColors.Emerald else Color.Transparent,
                                        shape = CircleShape
                                    )
                                    .clickable(role = Role.RadioButton) {
                                        onUpdateProfile(
                                            callsignText.trim().ifBlank { config.riderCallsign },
                                            preset.id
                                        )
                                    },
                                contentAlignment = Alignment.Center
                            ) {
                                RiderAvatarBadge(
                                    avatar = preset,
                                    size = 42.dp
                                )
                            }
                        }
                    }
                }
            }

            // -----------------------------------------------------------------
            // 2. Connection & Transports
            // -----------------------------------------------------------------
            item(key = "sec_transports") {
                MotoSectionHeader(title = "Connection & Transports")
            }
            item(key = "card_transports") {
                MotoCard {
                    // Default Transport Preset selector
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .defaultMinSize(minHeight = 48.dp)
                            .clip(MotoShapes.small)
                            .clickable { presetExpanded = !presetExpanded }
                            .padding(vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Default Transport Preset",
                                style = MotoTextStyles.LabelPill,
                                color = MotoColors.TextPrimary
                            )
                            Spacer(modifier = Modifier.height(2.dp))
                            Text(
                                text = config.transportPreset.label,
                                style = MotoTextStyles.MicroCaption,
                                color = MotoColors.Cyan,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        Icon(
                            imageVector = if (presetExpanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                            contentDescription = "Select transport preset",
                            tint = MotoColors.TextSecondary
                        )
                    }

                    if (presetExpanded) {
                        Spacer(modifier = Modifier.height(6.dp))
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            TransportPreset.userSelectablePresets.forEach { preset ->
                                val selected = preset == config.transportPreset
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .defaultMinSize(minHeight = 44.dp)
                                        .clip(MotoShapes.small)
                                        .background(if (selected) MotoColors.SurfacePill else Color.Transparent)
                                        .clickable(role = Role.RadioButton) {
                                            onUpdateSettings { it.copy(transportPreset = preset) }
                                            presetExpanded = false
                                        }
                                        .padding(horizontal = 10.dp, vertical = 8.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween
                                ) {
                                    Text(
                                        text = preset.label,
                                        style = MotoTextStyles.LabelPill,
                                        color = if (selected) MotoColors.Emerald else MotoColors.TextPrimary,
                                        modifier = Modifier.weight(1f)
                                    )
                                    Icon(
                                        imageVector = if (selected) {
                                            Icons.Rounded.CheckCircle
                                        } else {
                                            Icons.Rounded.RadioButtonUnchecked
                                        },
                                        contentDescription = null,
                                        tint = if (selected) MotoColors.Emerald else MotoColors.StrokeStrong,
                                        modifier = Modifier.size(18.dp)
                                    )
                                }
                            }
                        }
                    }

                    SettingsDivider()

                    SettingsSwitchRow(
                        title = "LAN / Hotspot (UDP)",
                        subtitle = "Lowest latency when sharing a phone hotspot or Wi-Fi network",
                        checked = config.lanUdpEnabled,
                        onCheckedChange = { enabled ->
                            onUpdateSettings { it.copy(lanUdpEnabled = enabled) }
                        }
                    )
                    SettingsDivider()

                    SettingsSwitchRow(
                        title = "Wi-Fi Direct (P2P)",
                        subtitle = "Direct offline phone-to-phone link without a hotspot",
                        checked = config.wifiDirectEnabled,
                        onCheckedChange = { enabled ->
                            onUpdateSettings { it.copy(wifiDirectEnabled = enabled) }
                        }
                    )
                    SettingsDivider()

                    SettingsSwitchRow(
                        title = "Bluetooth RFCOMM",
                        subtitle = "Reliable short-range fallback between paired phones",
                        checked = config.bluetoothEnabled,
                        onCheckedChange = { enabled ->
                            onUpdateSettings { it.copy(bluetoothEnabled = enabled) }
                        }
                    )
                    SettingsDivider()

                    SettingsSwitchRow(
                        title = "Internet Relay",
                        subtitle = "Cellular / Wi-Fi bridge when riders separate beyond local range",
                        checked = config.internetRelayEnabled,
                        onCheckedChange = { enabled ->
                            onUpdateSettings { it.copy(internetRelayEnabled = enabled) }
                        }
                    )

                    Spacer(modifier = Modifier.height(12.dp))

                    OutlinedTextField(
                        value = relayUrlText,
                        onValueChange = { raw ->
                            relayUrlText = raw
                            onUpdateSettings { it.copy(internetRelayUrl = raw.trim()) }
                        },
                        label = { Text("Internet Relay Server URL") },
                        placeholder = { Text("udp://host:port or wss://host/path") },
                        supportingText = {
                            Text(
                                text = when {
                                    relayUrlTrimmed.isEmpty() -> "Leave blank for 100% offline local transports only."
                                    !isRelayUrlValid -> "Use udp://host:port or wss://host/path format."
                                    else -> "Ready for Internet Relay fallback."
                                },
                                color = when {
                                    !isRelayUrlValid -> MotoColors.Amber
                                    relayUrlTrimmed.isNotEmpty() -> MotoColors.Emerald
                                    else -> MotoColors.TextDim
                                }
                            )
                        },
                        isError = !isRelayUrlValid,
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(
                            keyboardType = KeyboardType.Uri,
                            imeAction = ImeAction.Done
                        ),
                        keyboardActions = KeyboardActions(
                            onDone = {
                                onUpdateSettings { it.copy(internetRelayUrl = relayUrlText.trim()) }
                                focusManager.clearFocus()
                            }
                        ),
                        colors = motoTextFieldColors(),
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            }

            // -----------------------------------------------------------------
            // 3. Audio, Wind & TWS
            // -----------------------------------------------------------------
            item(key = "sec_audio") {
                MotoSectionHeader(title = "Audio, Wind & TWS")
            }
            item(key = "card_audio") {
                MotoCard {
                    Text(
                        text = "Default Mic Mode",
                        style = MotoTextStyles.LabelPill,
                        color = MotoColors.TextPrimary
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    MicModeSegmentedControl(
                        selected = config.micMode,
                        onSelect = onSetMicMode,
                        modifier = Modifier.fillMaxWidth()
                    )

                    Spacer(modifier = Modifier.height(12.dp))

                    SettingsNavigationRow(
                        icon = Icons.Rounded.GraphicEq,
                        title = "Live VOX & Wind Calibrator",
                        subtitle = "Gate ${config.voxThresholdDb} dBFS • Hangover ${config.voxHangoverMs} ms",
                        accent = MotoColors.Cyan,
                        onClick = onOpenVoxCalibrator
                    )
                    SettingsDivider()

                    SettingsNavigationRow(
                        icon = Icons.AutoMirrored.Rounded.VolumeUp,
                        title = "Audio Output & Microphone",
                        subtitle = "Output: ${config.audioOutputMode.label} • Mic: ${config.micInputMode.label}",
                        accent = MotoColors.Emerald,
                        onClick = onOpenAudioOutput
                    )
                    SettingsDivider()

                    SettingsSwitchRow(
                        title = "Keep MODE_IN_COMMUNICATION Open",
                        subtitle = "Prevents TWS Bluetooth connect/disconnect beeps between sentences. Turn off to listen to stereo A2DP music when silent.",
                        checked = config.keepVoiceChannelOpen,
                        onCheckedChange = onSetKeepCommModeOpen
                    )
                    SettingsDivider()

                    // Wind Filter Default 4-chip selector
                    Text(
                        text = "Wind Filter Default",
                        style = MotoTextStyles.LabelPill,
                        color = MotoColors.TextPrimary
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        WindFilterLevel.entries.forEach { level ->
                            val selected = level == config.windFilterLevel
                            Surface(
                                modifier = Modifier
                                    .weight(1f)
                                    .defaultMinSize(minHeight = 46.dp)
                                    .clip(MotoShapes.small)
                                    .clickable(role = Role.RadioButton) { onUpdateWindFilter(level) },
                                shape = MotoShapes.small,
                                color = if (selected) MotoColors.EmeraldContainer else MotoColors.SurfaceSubtle,
                                border = BorderStroke(
                                    width = if (selected) 1.5.dp else 1.dp,
                                    color = if (selected) MotoColors.Emerald else MotoColors.StrokeSubtle
                                )
                            ) {
                                Column(
                                    modifier = Modifier.padding(vertical = 6.dp, horizontal = 4.dp),
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                    verticalArrangement = Arrangement.Center
                                ) {
                                    Text(
                                        text = level.label,
                                        style = MotoTextStyles.MicroCaption,
                                        color = if (selected) MotoColors.Emerald else MotoColors.TextPrimary,
                                        maxLines = 1
                                    )
                                    Text(
                                        text = if (level.cutoffHz > 0) "${level.cutoffHz}Hz" else "0Hz",
                                        style = MotoTextStyles.MicroCaption,
                                        color = if (selected) MotoColors.Emerald.copy(alpha = 0.8f) else MotoColors.TextDim,
                                        maxLines = 1
                                    )
                                }
                            }
                        }
                    }

                    SettingsDivider()

                    SettingsSwitchRow(
                        title = "Adaptive Wind Floor",
                        subtitle = "Raises VOX threshold dynamically during sustained highway wind",
                        checked = config.adaptiveWindFloor,
                        onCheckedChange = onUpdateAdaptiveWindFloor
                    )
                    SettingsDivider()

                    SettingsSwitchRow(
                        title = "Maps & Music Audio Ducking",
                        subtitle = "Softly lowers intercom voice during turn-by-turn navigation prompts",
                        checked = config.mapsDuckingEnabled,
                        onCheckedChange = { enabled ->
                            onUpdateSettings { it.copy(mapsDuckingEnabled = enabled) }
                        }
                    )
                    SettingsDivider()

                    // Soft Earcon Chimes + Preview Tap
                    SettingsSwitchRow(
                        title = "Soft Earcon Chimes",
                        subtitle = "Gentle musical cues for join, leave, mute, PTT, and nudge",
                        checked = config.soundCuesEnabled,
                        onCheckedChange = { enabled ->
                            onUpdateSettings { it.copy(soundCuesEnabled = enabled) }
                        }
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                    OutlinedButton(
                        onClick = onPreviewEarcon,
                        shape = MotoRadii.PillShape,
                        border = BorderStroke(1.dp, MotoColors.Cyan.copy(alpha = 0.45f)),
                        colors = ButtonDefaults.outlinedButtonColors(
                            containerColor = MotoColors.CyanContainer,
                            contentColor = MotoColors.Cyan
                        ),
                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp),
                        modifier = Modifier.defaultMinSize(minHeight = 36.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.NotificationsActive,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(text = "Preview Earcon Chime", style = MotoTextStyles.LabelPill)
                    }

                    SettingsDivider()

                    SettingsSwitchRow(
                        title = "Haptic Riding Feedback",
                        subtitle = "Tactile confirmation pulses for mute, PTT, nudge, and pocket unlock",
                        checked = config.hapticFeedbackEnabled,
                        onCheckedChange = { enabled ->
                            onUpdateSettings { it.copy(hapticFeedbackEnabled = enabled) }
                        }
                    )
                    SettingsDivider()

                    SettingsSwitchRow(
                        title = "Volume Down Key PTT / Mute",
                        subtitle = "Hold Volume Down for PTT or press to toggle Mute while Pocket Lock is active",
                        checked = config.volumeKeyControlEnabled,
                        onCheckedChange = { enabled ->
                            onUpdateSettings { it.copy(volumeKeyControlEnabled = enabled) }
                        }
                    )
                }
            }

            // -----------------------------------------------------------------
            // 4. Thermal & Battery Reliability
            // -----------------------------------------------------------------
            item(key = "sec_thermal") {
                MotoSectionHeader(title = "Thermal & Battery Reliability")
            }
            item(key = "card_thermal") {
                MotoCard {
                    SettingsSwitchRow(
                        title = "Auto Thermal Eco Mode (>= 43°C)",
                        subtitle = "Automatically switches Open Mic to VOX and slows background probes if phone warms up",
                        checked = config.thermalEcoAutoEnabled,
                        onCheckedChange = { enabled ->
                            onUpdateSettings { it.copy(thermalEcoAutoEnabled = enabled) }
                        }
                    )

                    SettingsDivider()

                    // Live Battery Optimization Status
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Battery Optimization Status",
                                style = MotoTextStyles.LabelPill,
                                color = MotoColors.TextPrimary
                            )
                            Spacer(modifier = Modifier.height(2.dp))
                            Text(
                                text = oemGuide.headline,
                                style = MotoTextStyles.MicroCaption,
                                color = MotoColors.TextSecondary
                            )
                        }
                        Spacer(modifier = Modifier.width(8.dp))
                        val statusAccent = if (batteryUnrestricted) MotoColors.Emerald else MotoColors.Amber
                        Surface(
                            shape = MotoRadii.PillShape,
                            color = statusAccent.copy(alpha = 0.14f),
                            border = BorderStroke(1.dp, statusAccent.copy(alpha = 0.45f))
                        ) {
                            Text(
                                text = if (batteryUnrestricted) "Unrestricted" else "Restricted",
                                style = MotoTextStyles.LabelPill,
                                color = statusAccent,
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
                            )
                        }
                    }

                    Spacer(modifier = Modifier.height(8.dp))
                    Text(
                        text = oemGuide.proTip,
                        style = MotoTextStyles.MicroCaption,
                        color = MotoColors.TextDim
                    )

                    Spacer(modifier = Modifier.height(12.dp))

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        OutlinedButton(
                            onClick = onOpenBatterySettings,
                            modifier = Modifier
                                .weight(1f)
                                .defaultMinSize(minHeight = 46.dp),
                            shape = MotoShapes.small,
                            border = BorderStroke(1.dp, MotoColors.StrokeStrong),
                            colors = ButtonDefaults.outlinedButtonColors(
                                contentColor = MotoColors.TextPrimary
                            ),
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.BatterySaver,
                                contentDescription = null,
                                modifier = Modifier.size(16.dp)
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(
                                text = "Battery Settings",
                                style = MotoTextStyles.MicroCaption,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }

                        OutlinedButton(
                            onClick = onOpenOemAutostart,
                            modifier = Modifier
                                .weight(1f)
                                .defaultMinSize(minHeight = 46.dp),
                            shape = MotoShapes.small,
                            border = BorderStroke(1.dp, MotoColors.Amber.copy(alpha = 0.50f)),
                            colors = ButtonDefaults.outlinedButtonColors(
                                containerColor = MotoColors.AmberContainer,
                                contentColor = MotoColors.Amber
                            ),
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Security,
                                contentDescription = null,
                                modifier = Modifier.size(16.dp)
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(
                                text = if (oemGuide.oem == OemBatteryHelper.OemFamily.XIAOMI_HYPEROS) {
                                    "Xiaomi Autostart"
                                } else {
                                    "OEM Background"
                                },
                                style = MotoTextStyles.MicroCaption,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }

                    Spacer(modifier = Modifier.height(10.dp))

                    OutlinedButton(
                        onClick = onRerunOnboarding,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(46.dp),
                        shape = MotoShapes.small,
                        border = BorderStroke(1.dp, MotoColors.StrokeSubtle),
                        colors = ButtonDefaults.outlinedButtonColors(
                            contentColor = MotoColors.TextSecondary
                        )
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.RestartAlt,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = "Re-run Onboarding Wizard",
                            style = MotoTextStyles.LabelPill
                        )
                    }
                }
            }

            // -----------------------------------------------------------------
            // 5. Diagnostics & About
            // -----------------------------------------------------------------
            item(key = "sec_diag") {
                MotoSectionHeader(title = "Diagnostics & About")
            }
            item(key = "card_diag") {
                MotoCard {
                    SettingsNavigationRow(
                        icon = Icons.Rounded.BugReport,
                        title = "Open Connection Diagnostics",
                        subtitle = "Inspect active transports, RTT, thermal state, and 1-tap Quick Fixes",
                        accent = MotoColors.Amber,
                        onClick = onOpenDiagnostics
                    )

                    Spacer(modifier = Modifier.height(12.dp))

                    OutlinedButton(
                        onClick = {
                            onCopyDiagnosticsLog()
                            logCopied = true
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(48.dp),
                        shape = MotoShapes.small,
                        border = BorderStroke(
                            width = 1.dp,
                            color = if (logCopied) MotoColors.Emerald else MotoColors.StrokeStrong
                        ),
                        colors = ButtonDefaults.outlinedButtonColors(
                            containerColor = if (logCopied) MotoColors.EmeraldContainer else MotoColors.SurfaceSubtle,
                            contentColor = if (logCopied) MotoColors.Emerald else MotoColors.TextPrimary
                        )
                    ) {
                        Icon(
                            imageVector = if (logCopied) Icons.Rounded.Check else Icons.Rounded.ContentCopy,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = if (logCopied) "Diagnostics Log Copied" else "Copy Diagnostics Log",
                            style = MotoTextStyles.LabelPill
                        )
                    }

                    Spacer(modifier = Modifier.height(14.dp))

                    Text(
                        text = "MotoHertz v1.0.0 — Lightweight Offline & Relay Motorcycle Intercom",
                        style = MotoTextStyles.MicroCaption,
                        color = MotoColors.TextDim,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            }
        }
    }
}

@Composable
private fun SettingsDivider() {
    HorizontalDivider(
        color = MotoColors.StrokeSubtle,
        modifier = Modifier.padding(vertical = 10.dp)
    )
}

@Composable
private fun SettingsSwitchRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit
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
                text = title,
                style = MotoTextStyles.LabelPill,
                color = MotoColors.TextPrimary
            )
            Spacer(modifier = Modifier.height(2.dp))
            Text(
                text = subtitle,
                style = MotoTextStyles.MicroCaption,
                color = MotoColors.TextSecondary
            )
        }
        Spacer(modifier = Modifier.width(12.dp))
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            colors = motoSwitchColors()
        )
    }
}

@Composable
private fun SettingsNavigationRow(
    icon: ImageVector,
    title: String,
    subtitle: String,
    accent: Color,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = 48.dp)
            .clip(MotoShapes.small)
            .clickable(onClick = onClick)
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = accent,
            modifier = Modifier.size(22.dp)
        )
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MotoTextStyles.LabelPill,
                color = MotoColors.TextPrimary
            )
            Spacer(modifier = Modifier.height(2.dp))
            Text(
                text = subtitle,
                style = MotoTextStyles.MicroCaption,
                color = MotoColors.TextSecondary,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
        }
        Icon(
            imageVector = Icons.AutoMirrored.Rounded.KeyboardArrowRight,
            contentDescription = null,
            tint = MotoColors.TextDim
        )
    }
}

@Composable
private fun motoTextFieldColors() = OutlinedTextFieldDefaults.colors(
    focusedTextColor = MotoColors.TextPrimary,
    unfocusedTextColor = MotoColors.TextPrimary,
    focusedContainerColor = MotoColors.SurfaceSubtle,
    unfocusedContainerColor = MotoColors.SurfaceSubtle,
    focusedBorderColor = MotoColors.Emerald,
    unfocusedBorderColor = MotoColors.StrokeStrong,
    errorBorderColor = MotoColors.Amber,
    focusedLabelColor = MotoColors.Emerald,
    unfocusedLabelColor = MotoColors.TextSecondary,
    cursorColor = MotoColors.Emerald
)

@Preview(showBackground = true, backgroundColor = 0xFF000000, widthDp = 360, heightDp = 800)
@Composable
private fun SettingsScreenPreview() {
    val sampleConfig = IntercomConfig(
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
    )
    MotoHertzTheme {
        SettingsScreenContent(
            config = sampleConfig,
            batteryUnrestricted = false,
            oemGuide = OemBatteryHelper.getSurvivalGuide(OemBatteryHelper.OemFamily.SAMSUNG_ONE_UI),
            onNavigateBack = {},
            onUpdateProfile = { _, _ -> },
            onUpdateSettings = {},
            onSetMicMode = {},
            onSetKeepCommModeOpen = {},
            onUpdateWindFilter = {},
            onUpdateAdaptiveWindFloor = {},
            onPreviewEarcon = {},
            onOpenVoxCalibrator = {},
            onOpenAudioOutput = {},
            onOpenBatterySettings = {},
            onOpenOemAutostart = {},
            onRerunOnboarding = {},
            onOpenDiagnostics = {},
            onCopyDiagnosticsLog = {}
        )
    }
}
