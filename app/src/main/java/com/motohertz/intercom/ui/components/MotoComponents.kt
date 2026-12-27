package com.motohertz.intercom.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material.icons.rounded.BluetoothAudio
import androidx.compose.material.icons.rounded.Headphones
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.PhoneInTalk
import androidx.compose.material.icons.rounded.Thermostat
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.motohertz.intercom.data.MicMode
import com.motohertz.intercom.domain.AudioRouteInfo
import com.motohertz.intercom.domain.QuickFixAction
import com.motohertz.intercom.domain.RouteDeviceType
import com.motohertz.intercom.domain.SignalQuality
import com.motohertz.intercom.domain.ThermalTier
import com.motohertz.intercom.domain.TransportHealth
import com.motohertz.intercom.ui.theme.MotoColors
import com.motohertz.intercom.ui.theme.MotoHertzTheme
import com.motohertz.intercom.ui.theme.MotoRadii
import com.motohertz.intercom.ui.theme.MotoShapes
import com.motohertz.intercom.ui.theme.MotoSpacing
import com.motohertz.intercom.ui.theme.MotoTextStyles
import kotlin.math.roundToInt

/**
 * Standard Stealth OLED cockpit card (`#0D1117` with crisp `1dp` `#1F2630` stroke).
 * Optional [accentBorderColor] overrides the default hairline stroke for active/alert states.
 */
@Composable
fun MotoCard(
    modifier: Modifier = Modifier,
    containerColor: Color = MotoColors.SurfaceCard,
    accentBorderColor: Color? = null,
    borderWidth: Dp = 1.dp,
    shape: Shape = MotoShapes.large,
    contentPadding: PaddingValues = PaddingValues(16.dp),
    onClick: (() -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit
) {
    val borderColor = accentBorderColor ?: MotoColors.StrokeSubtle
    val border = BorderStroke(borderWidth, borderColor)

    if (onClick != null) {
        Surface(
            onClick = onClick,
            modifier = modifier,
            shape = shape,
            color = containerColor,
            contentColor = MotoColors.TextPrimary,
            border = border,
            tonalElevation = 0.dp,
            shadowElevation = 0.dp
        ) {
            Column(
                modifier = Modifier.padding(contentPadding),
                content = content
            )
        }
    } else {
        Surface(
            modifier = modifier,
            shape = shape,
            color = containerColor,
            contentColor = MotoColors.TextPrimary,
            border = border,
            tonalElevation = 0.dp,
            shadowElevation = 0.dp
        ) {
            Column(
                modifier = Modifier.padding(contentPadding),
                content = content
            )
        }
    }
}

/**
 * Calm single-line telemetry capsule showing transport health, active link name, and tabular RTT.
 * Tapping expands the collapsible Connection Diagnostics & Quick-Fix sheet.
 */
@Composable
fun ConnectionHealthPill(
    health: TransportHealth,
    transportLabel: String,
    rttMs: Int?,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    hasQuickFix: Boolean = false
) {
    val dotColor = when (health) {
        TransportHealth.OPTIMAL -> MotoColors.Emerald
        TransportHealth.DEGRADED, TransportHealth.RECONNECTING -> MotoColors.Amber
        TransportHealth.ERROR -> MotoColors.Crimson
        TransportHealth.IDLE -> MotoColors.TextDim
    }
    val borderColor = when (health) {
        TransportHealth.OPTIMAL -> MotoColors.StrokeSubtle
        TransportHealth.DEGRADED, TransportHealth.RECONNECTING -> MotoColors.Amber.copy(alpha = 0.45f)
        TransportHealth.ERROR -> MotoColors.Crimson.copy(alpha = 0.50f)
        TransportHealth.IDLE -> MotoColors.StrokeSubtle
    }

    val summaryText = when (health) {
        TransportHealth.OPTIMAL -> {
            val base = transportLabel.ifBlank { health.label }
            if (rttMs != null && rttMs >= 0) "$base ${rttMs}ms" else base
        }
        TransportHealth.DEGRADED -> {
            val base = transportLabel.ifBlank { health.label }
            if (rttMs != null && rttMs >= 0) "$base ${rttMs}ms" else health.label
        }
        TransportHealth.RECONNECTING -> health.label
        TransportHealth.ERROR -> health.label
        TransportHealth.IDLE -> transportLabel.ifBlank { health.label }
    }

    Surface(
        onClick = onClick,
        modifier = modifier.height(36.dp),
        shape = MotoRadii.PillShape,
        color = MotoColors.SurfaceCard,
        border = BorderStroke(1.dp, borderColor),
        tonalElevation = 0.dp
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(8.dp)
                    .clip(CircleShape)
                    .background(dotColor)
            )
            Text(
                text = summaryText,
                style = MotoTextStyles.LabelPill,
                color = MotoColors.TextPrimary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            if (hasQuickFix) {
                Box(
                    modifier = Modifier
                        .size(6.dp)
                        .clip(CircleShape)
                        .background(MotoColors.Amber)
                )
            }
            Icon(
                imageVector = Icons.Rounded.KeyboardArrowDown,
                contentDescription = "Open connection diagnostics",
                tint = MotoColors.TextSecondary,
                modifier = Modifier.size(16.dp)
            )
        }
    }
}

/**
 * Live TWS earbud / audio route status chip driven by [AudioRouteInfo].
 * Renders live product name (e.g. `Galaxy Buds2 Pro`) with Emerald accent when on TWS/Headset,
 * or Amber indicator when on Phone Speaker / Earpiece fallback.
 */
@Composable
fun TwsStatusChip(
    audioRoute: AudioRouteInfo,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val isHeadsetReady = audioRoute.isBluetoothConnected ||
        audioRoute.deviceType == RouteDeviceType.WIRED_HEADSET
    val isCallPaused = audioRoute.isCallPaused

    val accentColor = when {
        isCallPaused -> MotoColors.Amber
        isHeadsetReady && !audioRoute.isFallback -> MotoColors.Emerald
        else -> MotoColors.Amber
    }
    val borderColor = accentColor.copy(alpha = 0.38f)

    val label = audioRoute.connectedTwsName
        ?.takeIf { it.isNotBlank() && audioRoute.isBluetoothConnected }
        ?: audioRoute.displayDeviceName.ifBlank { audioRoute.deviceType.label }

    val icon = when {
        isCallPaused -> Icons.Rounded.PhoneInTalk
        audioRoute.isBluetoothConnected -> Icons.Rounded.BluetoothAudio
        audioRoute.deviceType == RouteDeviceType.WIRED_HEADSET -> Icons.Rounded.Headphones
        else -> Icons.AutoMirrored.Rounded.VolumeUp
    }

    Surface(
        onClick = onClick,
        modifier = modifier.height(36.dp),
        shape = MotoRadii.PillShape,
        color = MotoColors.SurfaceCard,
        border = BorderStroke(1.dp, borderColor),
        tonalElevation = 0.dp
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            if (isHeadsetReady && !audioRoute.isFallback && !isCallPaused) {
                Box(
                    modifier = Modifier
                        .size(7.dp)
                        .clip(CircleShape)
                        .background(accentColor)
                )
            } else {
                Box(
                    modifier = Modifier
                        .size(7.dp)
                        .border(width = 1.5.dp, color = accentColor, shape = CircleShape)
                )
            }
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = accentColor,
                modifier = Modifier.size(14.dp)
            )
            Text(
                text = label,
                style = MotoTextStyles.LabelPill,
                color = MotoColors.TextPrimary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

/**
 * Conditional thermal alert pill.
 *
 * STRICT COCKPIT RULE: Renders NOTHING when `tempCelsius < 40.0f` (or null) AND
 * `tier == ThermalTier.NORMAL`, eliminating unnecessary cockpit clutter when cool.
 */
@Composable
fun ThermalChip(
    tempCelsius: Float?,
    tier: ThermalTier,
    modifier: Modifier = Modifier
) {
    val effectiveTemp = tempCelsius ?: 0f
    if (tier == ThermalTier.NORMAL && (tempCelsius == null || tempCelsius < ThermalTier.WARM_ENTER_C)) {
        return
    }

    val isEco = tier == ThermalTier.ECO ||
        (tempCelsius != null && tempCelsius >= ThermalTier.ECO_ENTER_C)

    val accent = if (isEco) MotoColors.Crimson else MotoColors.Amber
    val bg = if (isEco) MotoColors.CrimsonContainer else MotoColors.AmberContainer
    val tempLabel = if (tempCelsius != null && tempCelsius > 0f) {
        "${effectiveTemp.roundToInt()}°C "
    } else {
        ""
    }
    val text = if (isEco) "${tempLabel}ECO" else "${tempLabel}WARM"

    Row(
        modifier = modifier
            .clip(MotoRadii.PillShape)
            .background(bg)
            .border(width = 1.dp, color = accent.copy(alpha = 0.50f), shape = MotoRadii.PillShape)
            .padding(horizontal = 8.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        Icon(
            imageVector = Icons.Rounded.Thermostat,
            contentDescription = null,
            tint = accent,
            modifier = Modifier.size(13.dp)
        )
        Text(
            text = text,
            style = MotoTextStyles.LabelPill,
            color = accent,
            maxLines = 1
        )
    }
}

/**
 * Crisp 3-bar signal quality indicator with optional tabular RTT millisecond readout.
 */
@Composable
fun SignalQualityBars(
    quality: SignalQuality,
    rttMs: Int?,
    modifier: Modifier = Modifier,
    showRttLabel: Boolean = true
) {
    val activeBars = when (quality) {
        SignalQuality.EXCELLENT -> 3
        SignalQuality.GOOD -> 2
        SignalQuality.FAIR -> 2
        SignalQuality.POOR -> 1
        SignalQuality.UNKNOWN -> 0
    }
    val activeColor = when (quality) {
        SignalQuality.EXCELLENT -> MotoColors.Emerald
        SignalQuality.GOOD -> MotoColors.Cyan
        SignalQuality.FAIR -> MotoColors.Amber
        SignalQuality.POOR -> MotoColors.Crimson
        SignalQuality.UNKNOWN -> MotoColors.StrokeStrong
    }

    Row(
        modifier = modifier,
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp)
    ) {
        Canvas(modifier = Modifier.size(width = 15.dp, height = 12.dp)) {
            val barWidth = 3.dp.toPx()
            val gap = 2.5.dp.toPx()
            val heights = floatArrayOf(0.40f, 0.70f, 1.0f)
            val radius = CornerRadius(1.5.dp.toPx(), 1.5.dp.toPx())

            for (i in 0 until 3) {
                val barHeight = size.height * heights[i]
                val x = i * (barWidth + gap)
                val y = size.height - barHeight
                val color = if (i < activeBars) activeColor else MotoColors.StrokeStrong
                drawRoundRect(
                    color = color,
                    topLeft = Offset(x, y),
                    size = Size(barWidth, barHeight),
                    cornerRadius = radius
                )
            }
        }

        if (showRttLabel && rttMs != null && rttMs >= 0) {
            Text(
                text = "${rttMs}ms",
                style = MotoTextStyles.MicroCaption,
                color = MotoColors.TextSecondary,
                maxLines = 1
            )
        }
    }
}

/**
 * Compact 3-segment pill (`PTT` | `VOX` | `Open Mic`) for switching microphone gating modes.
 * When [isEcoLockedOpenMic] is true (thermal Eco tier), `Open Mic` displays a subtle lock cue.
 */
@Composable
fun MicModeSegmentedControl(
    selected: MicMode,
    onSelect: (MicMode) -> Unit,
    modifier: Modifier = Modifier,
    isEcoLockedOpenMic: Boolean = false
) {
    val modes = listOf(MicMode.PTT, MicMode.VOX, MicMode.OPEN_MIC)

    Row(
        modifier = modifier
            .height(44.dp)
            .clip(MotoRadii.PillShape)
            .background(MotoColors.SurfaceCard)
            .border(width = 1.dp, color = MotoColors.StrokeSubtle, shape = MotoRadii.PillShape)
            .padding(3.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(3.dp)
    ) {
        modes.forEach { mode ->
            val isSelected = mode == selected
            val isLocked = isEcoLockedOpenMic && mode == MicMode.OPEN_MIC
            val bgColor = if (isSelected) MotoColors.SurfacePill else Color.Transparent
            val borderColor = if (isSelected) {
                MotoColors.Emerald.copy(alpha = 0.50f)
            } else {
                Color.Transparent
            }
            val textColor = when {
                isSelected -> MotoColors.Emerald
                isLocked -> MotoColors.TextDim
                else -> MotoColors.TextSecondary
            }

            Box(
                modifier = Modifier
                    .weight(1f)
                    .height(38.dp)
                    .clip(MotoRadii.PillShape)
                    .background(bgColor)
                    .border(width = 1.dp, color = borderColor, shape = MotoRadii.PillShape)
                    .clickable(
                        enabled = !isLocked,
                        role = Role.RadioButton,
                        onClick = { onSelect(mode) }
                    ),
                contentAlignment = Alignment.Center
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    if (isLocked) {
                        Icon(
                            imageVector = Icons.Rounded.Lock,
                            contentDescription = "Locked in Thermal Eco mode",
                            tint = MotoColors.TextDim,
                            modifier = Modifier.size(12.dp)
                        )
                    }
                    Text(
                        text = mode.label,
                        style = MotoTextStyles.LabelPill,
                        color = textColor,
                        maxLines = 1
                    )
                }
            }
        }
    }
}

/**
 * High-contrast 1-tap remediation banner mapping a [QuickFixAction] to a single clear CTA.
 */
@Composable
fun QuickFixBanner(
    action: QuickFixAction,
    title: String,
    subtitle: String,
    onFix: () -> Unit,
    modifier: Modifier = Modifier
) {
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = MotoShapes.medium,
        color = MotoColors.AmberContainer,
        border = BorderStroke(1.dp, MotoColors.Amber.copy(alpha = 0.45f)),
        tonalElevation = 0.dp
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Icon(
                imageVector = Icons.Rounded.WarningAmber,
                contentDescription = null,
                tint = MotoColors.Amber,
                modifier = Modifier.size(22.dp)
            )
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title,
                    style = MotoTextStyles.LabelPill,
                    color = MotoColors.TextPrimary,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
                if (subtitle.isNotBlank()) {
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                        text = subtitle,
                        style = MotoTextStyles.MicroCaption,
                        color = MotoColors.TextSecondary,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
            Button(
                onClick = onFix,
                shape = MotoRadii.PillShape,
                contentPadding = PaddingValues(horizontal = 14.dp, vertical = 0.dp),
                modifier = Modifier.defaultMinSize(minHeight = 36.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = MotoColors.Amber,
                    contentColor = MotoColors.AmberOnTertiary
                )
            ) {
                Text(
                    text = action.buttonLabel,
                    style = MotoTextStyles.LabelPill,
                    maxLines = 1
                )
            }
        }
    }
}

/**
 * Pure `#000000` Stealth OLED top bar with optional back navigation, title/subtitle, and actions.
 */
@Composable
fun MotoTopBar(
    title: String,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    onNavigateBack: (() -> Unit)? = null,
    actions: @Composable RowScope.() -> Unit = {}
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = 56.dp)
            .background(MotoColors.Canvas)
            .padding(
                start = if (onNavigateBack != null) 4.dp else MotoSpacing.ScreenHorizontal,
                end = MotoSpacing.ScreenHorizontal,
                top = 4.dp,
                bottom = 4.dp
            ),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (onNavigateBack != null) {
            IconButton(
                onClick = onNavigateBack,
                modifier = Modifier.size(MotoSpacing.MinTouchTarget)
            ) {
                Icon(
                    imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                    contentDescription = "Back",
                    tint = MotoColors.TextPrimary
                )
            }
            Spacer(modifier = Modifier.width(4.dp))
        }

        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MotoTextStyles.ScreenTitle,
                color = MotoColors.TextPrimary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            if (!subtitle.isNullOrBlank()) {
                Text(
                    text = subtitle,
                    style = MotoTextStyles.MicroCaption,
                    color = MotoColors.TextSecondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }

        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            content = actions
        )
    }
}

/**
 * Uppercase tracked cockpit section header with optional trailing caption or custom action.
 */
@Composable
fun MotoSectionHeader(
    title: String,
    modifier: Modifier = Modifier,
    trailingText: String? = null,
    trailingContent: (@Composable () -> Unit)? = null
) {
    Row(
        modifier = modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Text(
            text = title.uppercase(),
            style = MotoTextStyles.SectionOverline,
            color = MotoColors.TextDim,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
        when {
            trailingContent != null -> trailingContent()
            !trailingText.isNullOrBlank() -> Text(
                text = trailingText,
                style = MotoTextStyles.MicroCaption,
                color = MotoColors.TextSecondary,
                maxLines = 1
            )
        }
    }
}

@Preview(showBackground = true, backgroundColor = 0xFF000000)
@Composable
private fun MotoComponentsPreview() {
    MotoHertzTheme {
        Column(
            modifier = Modifier
                .background(MotoColors.Canvas)
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            MotoTopBar(title = "Settings", subtitle = "Stealth OLED Cockpit", onNavigateBack = {})

            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                ConnectionHealthPill(
                    health = TransportHealth.OPTIMAL,
                    transportLabel = "Wi-Fi Direct",
                    rttMs = 18,
                    onClick = {}
                )
                ThermalChip(tempCelsius = 41.2f, tier = ThermalTier.WARM)
                ThermalChip(tempCelsius = 43.4f, tier = ThermalTier.ECO)
                // Hidden when cool & NORMAL:
                ThermalChip(tempCelsius = 35.0f, tier = ThermalTier.NORMAL)
            }

            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                TwsStatusChip(
                    audioRoute = AudioRouteInfo(
                        deviceType = RouteDeviceType.BLUETOOTH_SCO,
                        connectedTwsName = "Galaxy Buds2 Pro",
                        displayDeviceName = "Galaxy Buds2 Pro",
                        isBluetoothConnected = true
                    ),
                    onClick = {}
                )
                SignalQualityBars(quality = SignalQuality.EXCELLENT, rttMs = 18)
            }

            MotoSectionHeader(title = "Voice Control", trailingText = "2 / 6 Riders")

            MicModeSegmentedControl(
                selected = MicMode.VOX,
                onSelect = {},
                modifier = Modifier.fillMaxWidth()
            )

            QuickFixBanner(
                action = QuickFixAction.FIX_BATTERY_OPTIMIZATION,
                title = "Optimize battery for screen-off riding",
                subtitle = "Keep intercom audio live in your pocket",
                onFix = {}
            )
        }
    }
}
