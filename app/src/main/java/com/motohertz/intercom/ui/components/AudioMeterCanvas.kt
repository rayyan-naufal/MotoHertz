package com.motohertz.intercom.ui.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.motohertz.intercom.core.VoxDetector
import com.motohertz.intercom.domain.AudioMeterState
import com.motohertz.intercom.ui.theme.MotoColors
import com.motohertz.intercom.ui.theme.MotoHertzTheme
import com.motohertz.intercom.ui.theme.MotoTextStyles
import kotlin.math.roundToInt

/**
 * Zero-recomposition real-time VOX & Wind acoustic meter (`-72..0 dBFS`).
 *
 * CRITICAL THERMAL GUARDRAIL:
 * [meterProvider] is read EXCLUSIVELY inside the `Canvas` draw lambda so 15 Hz audio
 * metering ticks trigger **0 Compose recompositions** in parent containers.
 *
 * Supports both tap-to-set and smooth horizontal dragging of the VOX threshold line.
 */
@Composable
fun VoxAudioMeterCanvas(
    meterProvider: () -> AudioMeterState,
    onThresholdChange: (Float) -> Unit,
    modifier: Modifier = Modifier,
    minThresholdDb: Float = VoxDetector.MIN_THRESHOLD_DB,
    maxThresholdDb: Float = VoxDetector.MAX_THRESHOLD_DB,
    showHints: Boolean = true
) {
    val latestOnThresholdChange by rememberUpdatedState(onThresholdChange)
    var dragThresholdDb by remember { mutableFloatStateOf(Float.NaN) }

    val dashEffect = remember { PathEffect.dashPathEffect(floatArrayOf(10f, 8f), 0f) }
    val scaleTicksDb = remember { floatArrayOf(-60f, -48f, -36f, -24f, -12f) }

    Column(modifier = modifier.fillMaxWidth()) {
        Canvas(
            modifier = Modifier
                .fillMaxWidth()
                .height(54.dp)
                .pointerInput(minThresholdDb, maxThresholdDb) {
                    fun xToThresholdDb(x: Float): Float {
                        val width = size.width.toFloat().coerceAtLeast(1f)
                        val pad = 10.dp.toPx()
                        val usable = (width - pad * 2f).coerceAtLeast(1f)
                        val norm = ((x - pad) / usable).coerceIn(0f, 1f)
                        val rawDb = AudioMeterState.METER_MIN_DB +
                            norm * (AudioMeterState.METER_MAX_DB - AudioMeterState.METER_MIN_DB)
                        return rawDb.roundToInt().toFloat().coerceIn(minThresholdDb, maxThresholdDb)
                    }

                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        val initialDb = xToThresholdDb(down.position.x)
                        dragThresholdDb = initialDb
                        latestOnThresholdChange(initialDb)
                        down.consume()

                        var pointerId = down.id
                        while (true) {
                            val event = awaitPointerEvent()
                            val change = event.changes.firstOrNull { it.id == pointerId }
                                ?: event.changes.firstOrNull()
                                ?: break
                            pointerId = change.id
                            if (!change.pressed) {
                                change.consume()
                                break
                            }
                            val nextDb = xToThresholdDb(change.position.x)
                            if (nextDb != dragThresholdDb) {
                                dragThresholdDb = nextDb
                                latestOnThresholdChange(nextDb)
                            }
                            change.consume()
                        }
                        dragThresholdDb = Float.NaN
                    }
                }
        ) {
            // Draw-phase read: skips Composition & Layout on every 15 Hz meter tick.
            val meter = meterProvider()
            val activeManualThreshold = if (dragThresholdDb.isNaN()) {
                meter.voxThresholdDbfs
            } else {
                dragThresholdDb
            }

            val padX = 10.dp.toPx()
            val trackTop = 8.dp.toPx()
            val trackBottom = size.height - 8.dp.toPx()
            val trackHeight = (trackBottom - trackTop).coerceAtLeast(1f)
            val trackWidth = (size.width - padX * 2f).coerceAtLeast(1f)
            val corner = CornerRadius(10.dp.toPx(), 10.dp.toPx())

            fun dbToX(db: Float): Float {
                val norm = AudioMeterState.normalizeDb(db)
                return padX + norm * trackWidth
            }

            // 1. Track well
            drawRoundRect(
                color = MotoColors.SurfaceSubtle,
                topLeft = Offset(padX, trackTop),
                size = Size(trackWidth, trackHeight),
                cornerRadius = corner
            )

            // 2. Ambient noise floor translucent band
            val noiseFloorX = dbToX(meter.noiseFloorDbfs)
            val noiseFloorWidth = (noiseFloorX - padX).coerceAtLeast(0f)
            if (noiseFloorWidth > 1f) {
                drawRoundRect(
                    color = MotoColors.Amber.copy(alpha = 0.14f),
                    topLeft = Offset(padX, trackTop),
                    size = Size(noiseFloorWidth, trackHeight),
                    cornerRadius = corner
                )
            }

            // 3. Live RMS level bar
            val rmsX = dbToX(meter.rmsDbfs)
            val rmsWidth = (rmsX - padX).coerceAtLeast(0f)
            if (rmsWidth > 1f) {
                val fillColor = when {
                    meter.isClipped || meter.rmsDbfs >= -2f -> MotoColors.Crimson
                    meter.rmsDbfs >= -6f -> MotoColors.Amber
                    meter.isGateOpen -> MotoColors.Emerald
                    else -> MotoColors.Cyan.copy(alpha = 0.55f)
                }
                drawRoundRect(
                    color = fillColor,
                    topLeft = Offset(padX, trackTop),
                    size = Size(rmsWidth, trackHeight),
                    cornerRadius = corner
                )
            }

            // 4. Right-edge clip indicator when peak hits ceiling
            if (meter.isClipped) {
                val clipWidth = 6.dp.toPx()
                drawRoundRect(
                    color = MotoColors.Crimson,
                    topLeft = Offset(padX + trackWidth - clipWidth, trackTop),
                    size = Size(clipWidth, trackHeight),
                    cornerRadius = CornerRadius(4.dp.toPx(), 4.dp.toPx())
                )
            }

            // 5. Subtle scale tick marks
            val tickTop = trackTop + trackHeight * 0.25f
            val tickBottom = trackBottom - trackHeight * 0.25f
            for (tickDb in scaleTicksDb) {
                val tx = dbToX(tickDb)
                drawLine(
                    color = MotoColors.StrokeStrong.copy(alpha = 0.55f),
                    start = Offset(tx, tickTop),
                    end = Offset(tx, tickBottom),
                    strokeWidth = 1.dp.toPx()
                )
            }

            // 6. Track hairline border
            drawRoundRect(
                color = MotoColors.StrokeSubtle,
                topLeft = Offset(padX, trackTop),
                size = Size(trackWidth, trackHeight),
                cornerRadius = corner,
                style = Stroke(width = 1.dp.toPx())
            )

            // 7. Peak hold marker
            val peakX = dbToX(meter.peakDbfs)
            if (peakX > padX + 2.dp.toPx()) {
                val peakColor = if (meter.isClipped) MotoColors.Crimson else MotoColors.TextPrimary
                drawLine(
                    color = peakColor.copy(alpha = 0.85f),
                    start = Offset(peakX, trackTop + 3.dp.toPx()),
                    end = Offset(peakX, trackBottom - 3.dp.toPx()),
                    strokeWidth = 2.dp.toPx(),
                    cap = StrokeCap.Round
                )
            }

            // 8. Adaptive Noise Floor dashed vertical line
            if (noiseFloorX > padX + 1.dp.toPx()) {
                drawLine(
                    color = MotoColors.Amber.copy(alpha = 0.85f),
                    start = Offset(noiseFloorX, trackTop + 2.dp.toPx()),
                    end = Offset(noiseFloorX, trackBottom - 2.dp.toPx()),
                    strokeWidth = 1.5.dp.toPx(),
                    pathEffect = dashEffect
                )
            }

            // 9. Effective adaptive threshold dashed Cyan line (shown when adaptive wind raised gate)
            if (meter.effectiveThresholdDbfs > activeManualThreshold + 0.5f) {
                val effX = dbToX(meter.effectiveThresholdDbfs)
                drawLine(
                    color = MotoColors.Cyan,
                    start = Offset(effX, trackTop - 2.dp.toPx()),
                    end = Offset(effX, trackBottom + 2.dp.toPx()),
                    strokeWidth = 2.dp.toPx(),
                    pathEffect = dashEffect
                )
            }

            // 10. Draggable manual VOX Threshold vertical thumb & line
            val threshX = dbToX(activeManualThreshold)
            val thumbLineWidth = 3.dp.toPx()
            drawLine(
                color = MotoColors.GloveBorderWhite,
                start = Offset(threshX, 3.dp.toPx()),
                end = Offset(threshX, size.height - 3.dp.toPx()),
                strokeWidth = thumbLineWidth,
                cap = StrokeCap.Round
            )

            // Top & bottom thumb handle caps for clear touch affordance
            val capWidth = 10.dp.toPx()
            val capHeight = 6.dp.toPx()
            drawRoundRect(
                color = MotoColors.GloveBorderWhite,
                topLeft = Offset(threshX - capWidth / 2f, 1.dp.toPx()),
                size = Size(capWidth, capHeight),
                cornerRadius = CornerRadius(3.dp.toPx(), 3.dp.toPx())
            )
            drawRoundRect(
                color = MotoColors.GloveBorderWhite,
                topLeft = Offset(threshX - capWidth / 2f, size.height - capHeight - 1.dp.toPx()),
                size = Size(capWidth, capHeight),
                cornerRadius = CornerRadius(3.dp.toPx(), 3.dp.toPx())
            )
        }

        if (showHints) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 10.dp, vertical = 2.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "← Triggers Easier",
                    style = MotoTextStyles.MicroCaption,
                    color = MotoColors.TextDim
                )
                Text(
                    text = "-72 .. 0 dBFS",
                    style = MotoTextStyles.MicroCaption,
                    color = MotoColors.TextDim
                )
                Text(
                    text = "Blocks More Wind →",
                    style = MotoTextStyles.MicroCaption,
                    color = MotoColors.TextDim
                )
            }
        }
    }
}

/**
 * Draw-phase circular hold-to-unlock progress ring for OLED Pocket Lock.
 *
 * CRITICAL THERMAL GUARDRAIL:
 * - Pure `#000000` background compatible (0 fps when untouched).
 * - [progressProvider] is read ONLY inside `Canvas` draw phase so the 1.5s hold sweep
 *   triggers **0 Compose recompositions per frame**.
 */
@Composable
fun HoldToUnlockRingCanvas(
    progressProvider: () -> Float,
    label: String,
    modifier: Modifier = Modifier,
    ringSize: Dp = 136.dp,
    trackColor: Color = MotoColors.PocketTrack,
    progressColor: Color = MotoColors.EmeraldDim,
    contentColor: Color = MotoColors.PocketDimText
) {
    Column(
        modifier = modifier,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Box(
            modifier = Modifier.size(ringSize),
            contentAlignment = Alignment.Center
        ) {
            Canvas(modifier = Modifier.size(ringSize)) {
                val progress = progressProvider().coerceIn(0f, 1f)
                val strokeWidth = 5.dp.toPx()
                val inset = strokeWidth / 2f
                val arcSize = Size(
                    width = (size.width - strokeWidth).coerceAtLeast(1f),
                    height = (size.height - strokeWidth).coerceAtLeast(1f)
                )
                val topLeft = Offset(inset, inset)

                // Base track ring
                drawArc(
                    color = trackColor,
                    startAngle = 0f,
                    sweepAngle = 360f,
                    useCenter = false,
                    topLeft = topLeft,
                    size = arcSize,
                    style = Stroke(width = strokeWidth)
                )

                // Active hold progress sweep
                if (progress > 0f) {
                    drawArc(
                        color = progressColor,
                        startAngle = -90f,
                        sweepAngle = 360f * progress,
                        useCenter = false,
                        topLeft = topLeft,
                        size = arcSize,
                        style = Stroke(width = strokeWidth, cap = StrokeCap.Round)
                    )
                }
            }

            Icon(
                imageVector = Icons.Rounded.Lock,
                contentDescription = label,
                tint = contentColor,
                modifier = Modifier.size(30.dp)
            )
        }

        Spacer(modifier = Modifier.height(14.dp))

        Text(
            text = label,
            style = MotoTextStyles.MicroCaption,
            color = contentColor
        )
    }
}

@Preview(showBackground = true, backgroundColor = 0xFF000000)
@Composable
private fun VoxAudioMeterCanvasPreview() {
    MotoHertzTheme {
        Column(
            modifier = Modifier
                .background(MotoColors.Canvas)
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            VoxAudioMeterCanvas(
                meterProvider = {
                    AudioMeterState(
                        rmsDbfs = -24f,
                        peakDbfs = -16f,
                        voxThresholdDbfs = -34f,
                        noiseFloorDbfs = -52f,
                        effectiveThresholdDbfs = -30f,
                        isGateOpen = true,
                        isWindFiltered = true,
                        isClipped = false
                    )
                },
                onThresholdChange = {}
            )

            HoldToUnlockRingCanvas(
                progressProvider = { 0.65f },
                label = "Hold 1.5s to Unlock"
            )
        }
    }
}
