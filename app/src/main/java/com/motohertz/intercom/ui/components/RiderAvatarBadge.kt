package com.motohertz.intercom.ui.components

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Call
import androidx.compose.material.icons.rounded.MicOff
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.motohertz.intercom.domain.AvatarIcon
import com.motohertz.intercom.domain.RiderAvatar
import com.motohertz.intercom.domain.RiderAvatars
import com.motohertz.intercom.ui.theme.MotoColors
import com.motohertz.intercom.ui.theme.MotoHertzTheme

/**
 * Cockpit rider avatar with OLED-safe accent ring, event-driven speaking highlight,
 * and muted / on-call status badges.
 *
 * Thermal guardrail: ZERO continuous/infinite idle animation loops.
 * - Idle: 0 fps static vector + accent ring.
 * - Speaking (`isTalking == true`): crisp Emerald halo; static in `isEcoMode`, or a single
 *   one-shot 160 ms state transition when `!isEcoMode`.
 */
@Composable
fun RiderAvatarBadge(
    avatar: RiderAvatar,
    isTalking: Boolean = false,
    isMuted: Boolean = false,
    isOnCall: Boolean = false,
    isEcoMode: Boolean = false,
    size: Dp = 56.dp,
    modifier: Modifier = Modifier
) {
    val activeSpeaking = isTalking && !isMuted && !isOnCall
    val accentColor = Color(avatar.accentColorHex)

    val targetRingColor = when {
        isOnCall -> MotoColors.Amber
        isMuted -> MotoColors.TextDim.copy(alpha = 0.65f)
        activeSpeaking -> MotoColors.Emerald
        else -> accentColor
    }
    val targetHaloAlpha = if (activeSpeaking) 0.24f else 0f

    val ringColor = if (isEcoMode) {
        targetRingColor
    } else {
        val animated by animateColorAsState(
            targetValue = targetRingColor,
            animationSpec = tween(durationMillis = 160),
            label = "avatarRingColor"
        )
        animated
    }

    val haloAlpha = if (isEcoMode) {
        targetHaloAlpha
    } else {
        val animated by animateFloatAsState(
            targetValue = targetHaloAlpha,
            animationSpec = tween(durationMillis = 160),
            label = "avatarHaloAlpha"
        )
        animated
    }

    val glyphTint = when {
        isMuted -> MotoColors.TextDim.copy(alpha = 0.65f)
        isOnCall -> MotoColors.Amber.copy(alpha = 0.90f)
        activeSpeaking -> MotoColors.Emerald
        else -> accentColor
    }

    val ringStrokeWidth = if (activeSpeaking) 3.dp else 2.dp
    val badgeSize = (size * 0.36f).coerceIn(18.dp, 26.dp)
    val badgeIconSize = (badgeSize * 0.62f).coerceIn(11.dp, 16.dp)

    Box(
        modifier = modifier.size(size),
        contentAlignment = Alignment.Center
    ) {
        // Speaking halo + circular border drawn in Canvas (0 extra views / zero blur cost)
        Canvas(modifier = Modifier.fillMaxSize()) {
            val radius = this.size.minDimension / 2f
            val center = Offset(this.size.width / 2f, this.size.height / 2f)

            if (haloAlpha > 0.01f) {
                drawCircle(
                    color = MotoColors.Emerald.copy(alpha = haloAlpha),
                    radius = radius,
                    center = center
                )
            }

            val inset = if (activeSpeaking) 4.dp.toPx() else 2.dp.toPx()
            val innerRadius = (radius - inset).coerceAtLeast(1f)
            val fillBg = when {
                activeSpeaking -> MotoColors.EmeraldContainer
                isOnCall -> MotoColors.AmberContainer
                isMuted -> MotoColors.SurfaceSubtle
                else -> MotoColors.SurfaceSubtle
            }
            drawCircle(
                color = fillBg,
                radius = innerRadius,
                center = center
            )

            val strokePx = ringStrokeWidth.toPx()
            drawCircle(
                color = ringColor,
                radius = (innerRadius - strokePx / 2f).coerceAtLeast(1f),
                center = center,
                style = Stroke(width = strokePx)
            )
        }

        RiderAvatarGlyph(
            icon = avatar.icon,
            tint = glyphTint,
            modifier = Modifier.size(size * 0.48f)
        )

        if (isMuted || isOnCall) {
            val badgeBg = if (isOnCall) MotoColors.Amber else MotoColors.Crimson
            val badgeFg = if (isOnCall) MotoColors.AmberOnTertiary else MotoColors.TextPrimary
            Box(
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .size(badgeSize)
                    .clip(CircleShape)
                    .background(badgeBg)
                    .border(width = 1.5.dp, color = MotoColors.Canvas, shape = CircleShape),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = if (isOnCall) Icons.Rounded.Call else Icons.Rounded.MicOff,
                    contentDescription = if (isOnCall) "On phone call" else "Muted",
                    tint = badgeFg,
                    modifier = Modifier.size(badgeIconSize)
                )
            }
        }
    }
}

/**
 * Custom crisp vector emblem for all 6 MotoHertz [AvatarIcon] presets.
 * Zero bitmap decoding, zero gallery permissions, pure Canvas stroke vectors.
 */
@Composable
fun RiderAvatarGlyph(
    icon: AvatarIcon,
    tint: Color,
    modifier: Modifier = Modifier
) {
    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        val strokePx = (size.minDimension * 0.085f).coerceIn(1.5.dp.toPx(), 3.dp.toPx())
        val stroke = Stroke(
            width = strokePx,
            cap = StrokeCap.Round,
            join = StrokeJoin.Round
        )
        when (icon) {
            AvatarIcon.FULL_FACE -> drawFullFaceHelmet(w, h, tint, stroke)
            AvatarIcon.ADV_PEAK -> drawAdvPeakHelmet(w, h, tint, stroke)
            AvatarIcon.OPEN_JET -> drawOpenJetHelmet(w, h, tint, stroke)
            AvatarIcon.HEADSET -> drawHeadsetGlyph(w, h, tint, stroke)
            AvatarIcon.BOLT -> drawBoltWaveGlyph(w, h, tint, stroke)
            AvatarIcon.COMPASS -> drawCompassGlyph(w, h, tint, stroke)
        }
    }
}

private fun DrawScope.drawFullFaceHelmet(w: Float, h: Float, tint: Color, stroke: Stroke) {
    val shell = Path().apply {
        moveTo(w * 0.16f, h * 0.60f)
        cubicTo(w * 0.14f, h * 0.24f, w * 0.36f, h * 0.12f, w * 0.56f, h * 0.14f)
        cubicTo(w * 0.78f, h * 0.16f, w * 0.88f, h * 0.34f, w * 0.86f, h * 0.56f)
        lineTo(w * 0.88f, h * 0.72f)
        cubicTo(w * 0.86f, h * 0.84f, w * 0.68f, h * 0.86f, w * 0.44f, h * 0.84f)
        lineTo(w * 0.22f, h * 0.76f)
        cubicTo(w * 0.16f, h * 0.72f, w * 0.16f, h * 0.66f, w * 0.16f, h * 0.60f)
        close()
    }
    drawPath(path = shell, color = tint, style = stroke)

    val visor = Path().apply {
        moveTo(w * 0.48f, h * 0.38f)
        lineTo(w * 0.85f, h * 0.42f)
        lineTo(w * 0.83f, h * 0.60f)
        lineTo(w * 0.52f, h * 0.58f)
        cubicTo(w * 0.45f, h * 0.56f, w * 0.44f, h * 0.42f, w * 0.48f, h * 0.38f)
        close()
    }
    drawPath(path = visor, color = tint.copy(alpha = 0.26f))
    drawPath(path = visor, color = tint, style = stroke)
}

private fun DrawScope.drawAdvPeakHelmet(w: Float, h: Float, tint: Color, stroke: Stroke) {
    // Upper peak brim extending forward
    val peak = Path().apply {
        moveTo(w * 0.44f, h * 0.20f)
        lineTo(w * 0.94f, h * 0.26f)
        lineTo(w * 0.78f, h * 0.35f)
    }
    drawPath(path = peak, color = tint, style = stroke)

    val shell = Path().apply {
        moveTo(w * 0.14f, h * 0.60f)
        cubicTo(w * 0.12f, h * 0.26f, w * 0.32f, h * 0.16f, w * 0.54f, h * 0.20f)
        cubicTo(w * 0.70f, h * 0.22f, w * 0.80f, h * 0.32f, w * 0.80f, h * 0.48f)
        lineTo(w * 0.90f, h * 0.72f)
        lineTo(w * 0.66f, h * 0.84f)
        lineTo(w * 0.24f, h * 0.78f)
        cubicTo(w * 0.16f, h * 0.74f, w * 0.14f, h * 0.68f, w * 0.14f, h * 0.60f)
        close()
    }
    drawPath(path = shell, color = tint, style = stroke)

    // Goggle cutout
    val goggle = Path().apply {
        moveTo(w * 0.50f, h * 0.40f)
        lineTo(w * 0.80f, h * 0.44f)
        lineTo(w * 0.78f, h * 0.58f)
        lineTo(w * 0.50f, h * 0.56f)
        close()
    }
    drawPath(path = goggle, color = tint.copy(alpha = 0.26f))
    drawPath(path = goggle, color = tint, style = stroke)
}

private fun DrawScope.drawOpenJetHelmet(w: Float, h: Float, tint: Color, stroke: Stroke) {
    val shell = Path().apply {
        moveTo(w * 0.18f, h * 0.76f)
        cubicTo(w * 0.12f, h * 0.46f, w * 0.24f, h * 0.14f, w * 0.54f, h * 0.14f)
        cubicTo(w * 0.76f, h * 0.14f, w * 0.84f, h * 0.30f, w * 0.82f, h * 0.46f)
        lineTo(w * 0.58f, h * 0.48f)
        cubicTo(w * 0.54f, h * 0.64f, w * 0.58f, h * 0.76f, w * 0.46f, h * 0.84f)
        lineTo(w * 0.24f, h * 0.82f)
        close()
    }
    drawPath(path = shell, color = tint, style = stroke)

    // Bubble shield visor
    val shield = Path().apply {
        moveTo(w * 0.80f, h * 0.34f)
        cubicTo(w * 0.90f, h * 0.44f, w * 0.90f, h * 0.60f, w * 0.78f, h * 0.68f)
    }
    drawPath(path = shield, color = tint, style = stroke)
}

private fun DrawScope.drawHeadsetGlyph(w: Float, h: Float, tint: Color, stroke: Stroke) {
    // Headband arc
    drawArc(
        color = tint,
        startAngle = 180f,
        sweepAngle = 180f,
        useCenter = false,
        topLeft = Offset(w * 0.18f, h * 0.14f),
        size = Size(w * 0.64f, h * 0.64f),
        style = stroke
    )
    // Left & right ear cups
    drawRoundRect(
        color = tint.copy(alpha = 0.25f),
        topLeft = Offset(w * 0.14f, h * 0.44f),
        size = Size(w * 0.18f, h * 0.28f),
        cornerRadius = CornerRadius(w * 0.08f, w * 0.08f)
    )
    drawRoundRect(
        color = tint,
        topLeft = Offset(w * 0.14f, h * 0.44f),
        size = Size(w * 0.18f, h * 0.28f),
        cornerRadius = CornerRadius(w * 0.08f, w * 0.08f),
        style = stroke
    )
    drawRoundRect(
        color = tint.copy(alpha = 0.25f),
        topLeft = Offset(w * 0.68f, h * 0.44f),
        size = Size(w * 0.18f, h * 0.28f),
        cornerRadius = CornerRadius(w * 0.08f, w * 0.08f)
    )
    drawRoundRect(
        color = tint,
        topLeft = Offset(w * 0.68f, h * 0.44f),
        size = Size(w * 0.18f, h * 0.28f),
        cornerRadius = CornerRadius(w * 0.08f, w * 0.08f),
        style = stroke
    )
    // Boom mic curving to mouth
    val boom = Path().apply {
        moveTo(w * 0.76f, h * 0.72f)
        quadraticTo(w * 0.72f, h * 0.88f, w * 0.50f, h * 0.86f)
    }
    drawPath(path = boom, color = tint, style = stroke)
    drawCircle(
        color = tint,
        radius = w * 0.055f,
        center = Offset(w * 0.48f, h * 0.86f)
    )
}

private fun DrawScope.drawBoltWaveGlyph(w: Float, h: Float, tint: Color, stroke: Stroke) {
    val bolt = Path().apply {
        moveTo(w * 0.56f, h * 0.12f)
        lineTo(w * 0.26f, h * 0.54f)
        lineTo(w * 0.48f, h * 0.54f)
        lineTo(w * 0.40f, h * 0.88f)
        lineTo(w * 0.74f, h * 0.44f)
        lineTo(w * 0.52f, h * 0.44f)
        close()
    }
    drawPath(path = bolt, color = tint.copy(alpha = 0.26f))
    drawPath(path = bolt, color = tint, style = stroke)

    // Subtle RF arc on right side
    drawArc(
        color = tint.copy(alpha = 0.85f),
        startAngle = -35f,
        sweepAngle = 70f,
        useCenter = false,
        topLeft = Offset(w * 0.50f, h * 0.22f),
        size = Size(w * 0.38f, h * 0.56f),
        style = stroke
    )
}

private fun DrawScope.drawCompassGlyph(w: Float, h: Float, tint: Color, stroke: Stroke) {
    val center = Offset(w * 0.5f, h * 0.5f)
    drawCircle(
        color = tint,
        radius = w * 0.38f,
        center = center,
        style = stroke
    )
    val needle = Path().apply {
        moveTo(w * 0.66f, h * 0.34f)
        lineTo(w * 0.56f, h * 0.56f)
        lineTo(w * 0.34f, h * 0.66f)
        lineTo(w * 0.44f, h * 0.44f)
        close()
    }
    drawPath(path = needle, color = tint.copy(alpha = 0.30f))
    drawPath(path = needle, color = tint, style = stroke)
    drawCircle(color = tint, radius = w * 0.045f, center = center)
}

@Preview(showBackground = true, backgroundColor = 0xFF000000)
@Composable
private fun RiderAvatarBadgePreview() {
    MotoHertzTheme {
        Row(
            modifier = Modifier
                .background(MotoColors.Canvas)
                .padding(16.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            RiderAvatarBadge(avatar = RiderAvatars.PRESETS[0], isTalking = true)
            RiderAvatarBadge(avatar = RiderAvatars.PRESETS[1], isMuted = true)
            RiderAvatarBadge(avatar = RiderAvatars.PRESETS[2], isOnCall = true)
            RiderAvatarBadge(avatar = RiderAvatars.PRESETS[3], isTalking = true, isEcoMode = true)
            RiderAvatarBadge(avatar = RiderAvatars.PRESETS[4], size = 44.dp)
            RiderAvatarBadge(avatar = RiderAvatars.PRESETS[5], size = 44.dp)
        }
    }
}
