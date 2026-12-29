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
import androidx.compose.material.icons.rounded.AutoFixHigh
import androidx.compose.material.icons.rounded.Hearing
import androidx.compose.material3.BottomSheetDefaults
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.motohertz.intercom.data.IntercomConfig
import com.motohertz.intercom.data.MicMode
import com.motohertz.intercom.domain.AudioMeterState
import com.motohertz.intercom.domain.AudioRouteInfo
import com.motohertz.intercom.domain.RouteDeviceType
import com.motohertz.intercom.domain.WindFilterLevel
import com.motohertz.intercom.service.IntercomController
import com.motohertz.intercom.transport.TransportPreset
import com.motohertz.intercom.transport.TransportRole
import com.motohertz.intercom.ui.components.MotoCard
import com.motohertz.intercom.ui.components.TwsStatusChip
import com.motohertz.intercom.ui.components.VoxAudioMeterCanvas
import com.motohertz.intercom.ui.theme.MotoColors
import com.motohertz.intercom.ui.theme.MotoHertzTheme
import com.motohertz.intercom.ui.theme.MotoRadii
import com.motohertz.intercom.ui.theme.MotoShapes
import com.motohertz.intercom.ui.theme.MotoSpacing
import com.motohertz.intercom.ui.theme.MotoTextStyles
import com.motohertz.intercom.ui.theme.tabular
import java.util.Locale
import kotlin.math.roundToInt

private const val HANGOVER_MIN_MS = 300
private const val HANGOVER_MAX_MS = 1800
private const val HANGOVER_STEP_MS = 100
private const val GAIN_MIN_X = 0.5f
private const val GAIN_MAX_X = 2.5f

/**
 * Live VOX & Wind Filter Calibrator ModalBottomSheet.
 *
 * Thermal guardrails:
 * - Calls `controller.setMeterUiVisible(true)` on open and `false` on dispose (`DisposableEffect`).
 * - Passes `meterStateHolder` WITHOUT reading it in the sheet root so 15 Hz audio ticks
 *   render exclusively inside [VoxAudioMeterCanvas] draw phase (0 sheet recompositions/tick).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun VoxCalibratorSheet(
    controller: IntercomController,
    onDismiss: () -> Unit,
    onOpenAudioOutput: (() -> Unit)? = null
) {
    DisposableEffect(controller) {
        controller.setMeterUiVisible(true)
        onDispose {
            controller.setMeterUiVisible(false)
        }
    }

    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    // Intentionally NOT delegated with `by` so the sheet root never recomposes at 15 Hz.
    val meterStateHolder = controller.meterState.collectAsStateWithLifecycle()
    val config by controller.config.collectAsStateWithLifecycle()
    val roomState by controller.roomState.collectAsStateWithLifecycle()
    val audioRoute by controller.audioRoute.collectAsStateWithLifecycle()
    val isLoopbackRunning by controller.isMicLoopbackRunning.collectAsStateWithLifecycle()
    val isAutoCalibrating by controller.isAutoCalibratingVox.collectAsStateWithLifecycle()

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
        VoxCalibratorSheetContent(
            meterStateHolder = meterStateHolder,
            voxThresholdDb = config.voxThresholdDb,
            windFilterLevel = config.windFilterLevel,
            adaptiveWindFloor = config.adaptiveWindFloor,
            voxHangoverMs = config.voxHangoverMs,
            micGainPercent = config.micGainPercent,
            audioRoute = audioRoute,
            isSessionActive = roomState.isSessionActive,
            isOnCall = roomState.isOnCall,
            isLoopbackRunning = isLoopbackRunning,
            isAutoCalibrating = isAutoCalibrating,
            onThresholdChange = controller::updateVoxThresholdDbfs,
            onAutoSetFloor = controller::startAutoSetVoxFloor,
            onWindFilterChange = controller::updateWindFilter,
            onAdaptiveWindFloorChange = controller::updateAdaptiveWindFloor,
            onHangoverChange = controller::updateVoxHangoverMs,
            onMicGainChange = controller::updateMicGain,
            onToggleLoopback = { enabled ->
                if (enabled) controller.startMicLoopbackTest() else controller.stopMicLoopbackTest()
            },
            onOpenAudioOutput = onOpenAudioOutput
        )
    }
}

@Composable
fun VoxCalibratorSheetContent(
    meterStateHolder: State<AudioMeterState>,
    voxThresholdDb: Int,
    windFilterLevel: WindFilterLevel,
    adaptiveWindFloor: Boolean,
    voxHangoverMs: Int,
    micGainPercent: Int,
    audioRoute: AudioRouteInfo,
    isSessionActive: Boolean,
    isOnCall: Boolean,
    isLoopbackRunning: Boolean,
    isAutoCalibrating: Boolean,
    onThresholdChange: (Float) -> Unit,
    onAutoSetFloor: () -> Unit,
    onWindFilterChange: (WindFilterLevel) -> Unit,
    onAdaptiveWindFloorChange: (Boolean) -> Unit,
    onHangoverChange: (Int) -> Unit,
    onMicGainChange: (Float) -> Unit,
    onToggleLoopback: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    onOpenAudioOutput: (() -> Unit)? = null
) {
    val clampedHangover = voxHangoverMs.coerceIn(HANGOVER_MIN_MS, HANGOVER_MAX_MS)
    val gainMultiplier = (micGainPercent / 100f).coerceIn(GAIN_MIN_X, GAIN_MAX_X)

    Column(
        modifier = modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = MotoSpacing.ScreenHorizontal)
            .navigationBarsPadding()
            .padding(bottom = 20.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        // Header Row: Title + isolated live gate pill
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                text = "VOX & Wind Calibrator",
                style = MotoTextStyles.SheetTitle,
                color = MotoColors.TextPrimary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
            Spacer(modifier = Modifier.width(8.dp))
            VoxGateStatusPill(meterStateHolder = meterStateHolder)
        }

        // Real-time dB Meter Card (draw-phase Canvas read = 0 recomps/tick)
        MotoCard(
            containerColor = MotoColors.SurfaceCard,
            contentPadding = PaddingValues(14.dp)
        ) {
            VoxAudioMeterCanvas(
                meterProvider = { meterStateHolder.value },
                onThresholdChange = onThresholdChange
            )

            Spacer(modifier = Modifier.height(10.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Gate Threshold: $voxThresholdDb dBFS",
                        style = MotoTextStyles.LabelPill.tabular(),
                        color = MotoColors.TextPrimary
                    )
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                        text = "Drag white handle across bar",
                        style = MotoTextStyles.MicroCaption,
                        color = MotoColors.TextDim
                    )
                }

                Spacer(modifier = Modifier.width(8.dp))

                OutlinedButton(
                    onClick = onAutoSetFloor,
                    enabled = !isAutoCalibrating && !isOnCall,
                    shape = MotoRadii.PillShape,
                    border = BorderStroke(
                        width = 1.dp,
                        color = if (isAutoCalibrating) MotoColors.Amber else MotoColors.Cyan.copy(alpha = 0.60f)
                    ),
                    colors = ButtonDefaults.outlinedButtonColors(
                        containerColor = if (isAutoCalibrating) MotoColors.AmberContainer else MotoColors.CyanContainer,
                        contentColor = if (isAutoCalibrating) MotoColors.Amber else MotoColors.Cyan,
                        disabledContainerColor = MotoColors.AmberContainer,
                        disabledContentColor = MotoColors.Amber
                    ),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                    modifier = Modifier.defaultMinSize(minHeight = 40.dp)
                ) {
                    Icon(
                        imageVector = Icons.Rounded.AutoFixHigh,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = if (isAutoCalibrating) {
                            "Sampling ambient wind (1.5s)..."
                        } else {
                            "Auto-Set Floor"
                        },
                        style = MotoTextStyles.LabelPill,
                        maxLines = 1
                    )
                }
            }
        }

        // Wind Filter 4-Chip Selector
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            val cutoffLabel = if (windFilterLevel.cutoffHz > 0) {
                "High-Pass • ${windFilterLevel.cutoffHz} Hz"
            } else {
                "Disabled"
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "Wind Filter",
                    style = MotoTextStyles.CardHeroTitle,
                    color = MotoColors.TextPrimary
                )
                Text(
                    text = cutoffLabel,
                    style = MotoTextStyles.MicroCaption.tabular(),
                    color = MotoColors.Cyan
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                WindFilterLevel.entries.forEach { level ->
                    val isSelected = level == windFilterLevel
                    val chipSub = if (level.cutoffHz > 0) "${level.cutoffHz}Hz" else "0Hz"
                    Surface(
                        modifier = Modifier
                            .weight(1f)
                            .defaultMinSize(minHeight = 52.dp)
                            .clip(MotoShapes.small)
                            .clickable(role = Role.RadioButton) { onWindFilterChange(level) },
                        shape = MotoShapes.small,
                        color = if (isSelected) MotoColors.EmeraldContainer else MotoColors.SurfaceCard,
                        border = BorderStroke(
                            width = if (isSelected) 1.5.dp else 1.dp,
                            color = if (isSelected) MotoColors.Emerald else MotoColors.StrokeSubtle
                        )
                    ) {
                        Column(
                            modifier = Modifier.padding(vertical = 8.dp, horizontal = 4.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.Center
                        ) {
                            Text(
                                text = level.label,
                                style = MotoTextStyles.LabelPill,
                                color = if (isSelected) MotoColors.Emerald else MotoColors.TextPrimary,
                                maxLines = 1
                            )
                            Spacer(modifier = Modifier.height(2.dp))
                            Text(
                                text = chipSub,
                                style = MotoTextStyles.MicroCaption.tabular(),
                                color = if (isSelected) MotoColors.Emerald.copy(alpha = 0.85f) else MotoColors.TextDim,
                                maxLines = 1
                            )
                        }
                    }
                }
            }
        }

        // Adaptive Wind Floor Switch
        MotoCard(
            containerColor = MotoColors.SurfaceCard,
            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp)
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
                        text = "Adaptive Wind Floor",
                        style = MotoTextStyles.LabelPill,
                        color = MotoColors.TextPrimary
                    )
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                        text = "Automatically raises gate during steady highway wind",
                        style = MotoTextStyles.MicroCaption,
                        color = MotoColors.TextSecondary
                    )
                }
                Spacer(modifier = Modifier.width(12.dp))
                Switch(
                    checked = adaptiveWindFloor,
                    onCheckedChange = onAdaptiveWindFloorChange,
                    colors = motoSwitchColors()
                )
            }
        }

        // Fine-Tuning Sliders: VOX Hangover (300..1800ms) & Mic Gain (0.5x..2.5x)
        MotoCard(
            containerColor = MotoColors.SurfaceCard,
            contentPadding = PaddingValues(14.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "VOX Hangover",
                    style = MotoTextStyles.LabelPill,
                    color = MotoColors.TextPrimary
                )
                Text(
                    text = "$clampedHangover ms",
                    style = MotoTextStyles.LabelPill.tabular(),
                    color = MotoColors.Cyan
                )
            }
            Slider(
                value = clampedHangover.toFloat(),
                onValueChange = { raw ->
                    val snapped = ((raw / HANGOVER_STEP_MS).roundToInt() * HANGOVER_STEP_MS)
                        .coerceIn(HANGOVER_MIN_MS, HANGOVER_MAX_MS)
                    if (snapped != clampedHangover) {
                        onHangoverChange(snapped)
                    }
                },
                valueRange = HANGOVER_MIN_MS.toFloat()..HANGOVER_MAX_MS.toFloat(),
                steps = ((HANGOVER_MAX_MS - HANGOVER_MIN_MS) / HANGOVER_STEP_MS) - 1,
                colors = motoSliderColors()
            )
            Text(
                text = "Keeps mic open briefly between words so sentences are not clipped.",
                style = MotoTextStyles.MicroCaption,
                color = MotoColors.TextDim
            )

            Spacer(modifier = Modifier.height(14.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "Mic Gain",
                    style = MotoTextStyles.LabelPill,
                    color = MotoColors.TextPrimary
                )
                Text(
                    text = String.format(Locale.US, "%.1fx", gainMultiplier),
                    style = MotoTextStyles.LabelPill.tabular(),
                    color = MotoColors.Cyan
                )
            }
            Slider(
                value = gainMultiplier,
                onValueChange = { raw ->
                    val snapped = ((raw * 10f).roundToInt() / 10f).coerceIn(GAIN_MIN_X, GAIN_MAX_X)
                    onMicGainChange(snapped)
                },
                valueRange = GAIN_MIN_X..GAIN_MAX_X,
                steps = 19,
                colors = motoSliderColors()
            )
            Text(
                text = "Boosts quiet helmet or TWS microphones before VOX gating.",
                style = MotoTextStyles.MicroCaption,
                color = MotoColors.TextDim
            )
        }

        // Live Mic Loopback Test + Audio Route Pill
        MotoCard(
            containerColor = if (isLoopbackRunning) MotoColors.CyanContainer else MotoColors.SurfaceCard,
            accentBorderColor = if (isLoopbackRunning) MotoColors.Cyan.copy(alpha = 0.65f) else null,
            contentPadding = PaddingValues(14.dp)
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .defaultMinSize(minHeight = 48.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(
                    modifier = Modifier.weight(1f),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Hearing,
                        contentDescription = null,
                        tint = if (isLoopbackRunning) MotoColors.Cyan else MotoColors.TextSecondary,
                        modifier = Modifier.size(22.dp)
                    )
                    Column {
                        Text(
                            text = if (isLoopbackRunning && isSessionActive) {
                                "Local Loopback (Peers Paused)"
                            } else {
                                "Live Mic Loopback Test"
                            },
                            style = MotoTextStyles.LabelPill,
                            color = MotoColors.TextPrimary
                        )
                        Spacer(modifier = Modifier.height(2.dp))
                        Text(
                            text = when {
                                isOnCall -> "Unavailable during an active phone call"
                                isSessionActive -> "Hear your filtered mic locally without sending to riders"
                                else -> "Hear your own mic through TWS earbuds offline"
                            },
                            style = MotoTextStyles.MicroCaption,
                            color = MotoColors.TextSecondary
                        )
                    }
                }
                Spacer(modifier = Modifier.width(12.dp))
                Switch(
                    checked = isLoopbackRunning,
                    onCheckedChange = onToggleLoopback,
                    enabled = !isOnCall,
                    colors = motoSwitchColors()
                )
            }

            if (onOpenAudioOutput != null) {
                Spacer(modifier = Modifier.height(10.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Output Route",
                            style = MotoTextStyles.MicroCaption,
                            color = MotoColors.TextSecondary
                        )
                        Text(
                            text = "Active Mic: ${audioRoute.displayMicName}",
                            style = MotoTextStyles.MicroCaption,
                            color = MotoColors.Cyan,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    Spacer(modifier = Modifier.width(8.dp))
                    TwsStatusChip(
                        audioRoute = audioRoute,
                        onClick = onOpenAudioOutput
                    )
                }
            }
        }
    }
}

/**
 * Scoped gate status pill so only this tiny badge observes discrete gate/dB updates.
 */
@Composable
private fun VoxGateStatusPill(
    meterStateHolder: State<AudioMeterState>
) {
    val gateOpen by remember(meterStateHolder) {
        derivedStateOf { meterStateHolder.value.isGateOpen }
    }
    val roundedDb by remember(meterStateHolder) {
        derivedStateOf { meterStateHolder.value.rmsDbfs.roundToInt() }
    }

    val accent = if (gateOpen) MotoColors.Emerald else MotoColors.TextSecondary
    val bg = if (gateOpen) MotoColors.EmeraldContainer else MotoColors.SurfaceCard
    val border = if (gateOpen) MotoColors.Emerald.copy(alpha = 0.50f) else MotoColors.StrokeSubtle

    Surface(
        shape = MotoRadii.PillShape,
        color = bg,
        border = BorderStroke(1.dp, border)
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(7.dp)
                    .clip(CircleShape)
                    .background(accent)
            )
            Text(
                text = if (gateOpen) "GATE OPEN • $roundedDb dB" else "CLOSED • $roundedDb dB",
                style = MotoTextStyles.MicroCaption.tabular(),
                color = accent,
                maxLines = 1
            )
        }
    }
}

@Composable
internal fun motoSwitchColors() = SwitchDefaults.colors(
    checkedThumbColor = MotoColors.EmeraldOnPrimary,
    checkedTrackColor = MotoColors.Emerald,
    uncheckedThumbColor = MotoColors.TextSecondary,
    uncheckedTrackColor = MotoColors.SurfacePill,
    uncheckedBorderColor = MotoColors.StrokeStrong
)

@Composable
internal fun motoSliderColors() = SliderDefaults.colors(
    thumbColor = MotoColors.Emerald,
    activeTrackColor = MotoColors.Emerald,
    inactiveTrackColor = MotoColors.SurfacePill,
    activeTickColor = MotoColors.EmeraldOnPrimary.copy(alpha = 0.4f),
    inactiveTickColor = MotoColors.StrokeStrong
)

@Preview(showBackground = true, backgroundColor = 0xFF10141B, widthDp = 360)
@Composable
private fun VoxCalibratorSheetPreview() {
    val sampleMeter = remember {
        mutableStateOf(
            AudioMeterState(
                rmsDbfs = -24f,
                peakDbfs = -18f,
                voxThresholdDbfs = -34f,
                noiseFloorDbfs = -52f,
                effectiveThresholdDbfs = -31f,
                isGateOpen = true,
                isWindFiltered = true
            )
        )
    }
    val sampleConfig = IntercomConfig(
        role = TransportRole.HOST,
        roomPin = "4829",
        transportPreset = TransportPreset.AUTO_SMART,
        micMode = MicMode.VOX,
        voxThresholdDb = -34,
        voxHangoverMs = 900,
        micGainPercent = 120,
        keepVoiceChannelOpen = true,
        audioOutputMode = com.motohertz.intercom.audio.AudioOutputMode.AUTO,
        soundCuesEnabled = true,
        hwNoiseSuppressor = true,
        hwEchoCanceler = true,
        hwAutoGain = true,
        btPeerAddress = "",
        btPeerName = "",
        directIpHost = "",
        directIpPort = 45679
    )
    MotoHertzTheme {
        Box(
            modifier = Modifier
                .background(MotoColors.SurfaceSheet)
                .padding(top = 16.dp)
        ) {
            VoxCalibratorSheetContent(
                meterStateHolder = sampleMeter,
                voxThresholdDb = sampleConfig.voxThresholdDb,
                windFilterLevel = sampleConfig.windFilterLevel,
                adaptiveWindFloor = sampleConfig.adaptiveWindFloor,
                voxHangoverMs = sampleConfig.voxHangoverMs,
                micGainPercent = sampleConfig.micGainPercent,
                audioRoute = AudioRouteInfo(
                    deviceType = RouteDeviceType.BLUETOOTH_SCO,
                    connectedTwsName = "Galaxy Buds2 Pro",
                    displayDeviceName = "Galaxy Buds2 Pro",
                    isBluetoothConnected = true,
                    isScoActive = true
                ),
                isSessionActive = true,
                isOnCall = false,
                isLoopbackRunning = false,
                isAutoCalibrating = false,
                onThresholdChange = {},
                onAutoSetFloor = {},
                onWindFilterChange = {},
                onAdaptiveWindFloorChange = {},
                onHangoverChange = {},
                onMicGainChange = {},
                onToggleLoopback = {},
                onOpenAudioOutput = {}
            )
        }
    }
}
