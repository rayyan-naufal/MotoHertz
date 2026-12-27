package com.motohertz.intercom.ui.screens

import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.MicOff
import androidx.compose.material.icons.rounded.NotificationsActive
import androidx.compose.material.icons.rounded.PhonePaused
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.motohertz.intercom.data.MicMode
import com.motohertz.intercom.domain.Participant
import com.motohertz.intercom.domain.ParticipantRole
import com.motohertz.intercom.domain.RidingMode
import com.motohertz.intercom.domain.RoomUiState
import com.motohertz.intercom.domain.SessionPhase
import com.motohertz.intercom.domain.TransportHealth
import com.motohertz.intercom.service.IntercomController
import com.motohertz.intercom.transport.TransportId
import com.motohertz.intercom.ui.components.HoldToUnlockRingCanvas
import com.motohertz.intercom.ui.theme.MotoColors
import com.motohertz.intercom.ui.theme.MotoHertzTheme
import com.motohertz.intercom.ui.theme.MotoRadii
import com.motohertz.intercom.ui.theme.MotoSpacing
import com.motohertz.intercom.ui.theme.MotoTextStyles
import com.motohertz.intercom.ui.theme.tabular
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private const val POCKET_UNLOCK_DURATION_MS = 1500
private const val POCKET_BURN_IN_SHIFT_MS = 60_000L
private const val GLOVE_NUDGE_COOLDOWN_SEC = 5

private val PocketMutedCrimson = Color(0xFF8B3336)
private val PocketDimAmber = Color(0xFF8A5D12)
private val GloveExitSurface = Color(0xFF141922)
private val GloveModeSurface = Color(0xFF0A141E)
private val GloveNudgeSurface = Color(0xFF1A1206)

/**
 * Full-screen Riding Mode host rendering either [RidingMode.POCKET_LOCK] (pure `#000000`
 * burn-in-safe lock screen with 1.5s hold-to-unlock ring) or [RidingMode.GLOVE_HUD]
 * (ultra-high-contrast `>=96dp` handlebar cockpit).
 */
@Composable
fun RidingModeScreen(
    controller: IntercomController,
    modifier: Modifier = Modifier,
    onExit: () -> Unit = { controller.setRidingMode(RidingMode.NONE) }
) {
    val roomState by controller.roomState.collectAsStateWithLifecycle()

    RidingModeScreenContent(
        roomState = roomState,
        onExit = onExit,
        onPttPressed = controller::setPttPressed,
        onToggleMute = controller::toggleMute,
        onCycleMicMode = controller::cycleMicMode,
        onSendNudge = { controller.sendNudge(0) },
        modifier = modifier
    )
}

@Composable
fun RidingModeScreenContent(
    roomState: RoomUiState,
    onExit: () -> Unit,
    onPttPressed: (Boolean) -> Unit,
    onToggleMute: () -> Unit,
    onCycleMicMode: () -> Unit,
    onSendNudge: () -> Unit,
    modifier: Modifier = Modifier
) {
    when (roomState.ridingMode) {
        RidingMode.GLOVE_HUD -> GloveHudScreen(
            roomState = roomState,
            onExit = onExit,
            onPttPressed = onPttPressed,
            onToggleMute = onToggleMute,
            onCycleMicMode = onCycleMicMode,
            onSendNudge = onSendNudge,
            modifier = modifier
        )

        RidingMode.POCKET_LOCK,
        RidingMode.NONE -> PocketLockOverlay(
            roomState = roomState,
            onUnlock = onExit,
            modifier = modifier
        )
    }
}

/**
 * Pure `#000000` OLED Pocket Lock preventing accidental pocket touches.
 *
 * Thermal guardrails:
 * - Zero infinite idle animations (0 fps when untouched).
 * - [HoldToUnlockRingCanvas] reads the 1.5s hold progress ONLY inside its Canvas draw phase.
 * - Gentle ±4dp discrete pixel shift once every 60 seconds for AMOLED burn-in safety.
 */
@Composable
fun PocketLockOverlay(
    roomState: RoomUiState,
    onUnlock: () -> Unit,
    modifier: Modifier = Modifier
) {
    BackHandler(enabled = true) {
        // Consume back gestures while Pocket Lock is active to prevent accidental exits.
    }

    val haptic = LocalHapticFeedback.current
    val scope = rememberCoroutineScope()
    val latestOnUnlock by rememberUpdatedState(onUnlock)

    val unlockProgress = remember { Animatable(0f) }
    var isHoldingUnlock by remember { mutableStateOf(false) }

    // Burn-in protection: discrete 4dp shift once per minute (0 fps between shifts).
    var shiftStep by remember { mutableIntStateOf(0) }
    LaunchedEffect(Unit) {
        while (true) {
            delay(POCKET_BURN_IN_SHIFT_MS)
            shiftStep = (shiftStep + 1) % 4
        }
    }
    val pixelShiftOffset = when (shiftStep) {
        1 -> IntOffset(x = 4, y = 0)
        2 -> IntOffset(x = 0, y = 4)
        3 -> IntOffset(x = -4, y = 0)
        else -> IntOffset(x = 0, y = -4)
    }

    val remoteSpeaker = remember(roomState.participants) {
        roomState.participants.firstOrNull { !it.isSelf && it.isTalking }
    }
    val riderCount = roomState.totalRiderCount.coerceAtLeast(1)
    val riderLabel = if (riderCount == 1) "1 rider" else "$riderCount riders"

    val (statusText, statusColor) = when {
        roomState.isOnCall -> "PAUSED FOR CALL" to PocketDimAmber
        roomState.isMuted -> "MUTED" to PocketMutedCrimson
        remoteSpeaker != null -> "SPEAKING: ${remoteSpeaker.displayName}" to MotoColors.EmeraldDim
        roomState.isTransmitting -> "SPEAKING: YOU" to MotoColors.EmeraldDim
        else -> "● ${roomState.transportHealth.label} • $riderLabel" to MotoColors.PocketDimText
    }

    val subStatus = buildString {
        append(roomState.localMicMode.label)
        val transport = roomState.activeTransport?.label
        if (!transport.isNullOrBlank()) {
            append(" • ")
            append(transport)
        }
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(MotoColors.Canvas)
            // Consume all stray pocket touches across the entire screen.
            .pointerInput(Unit) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    down.consume()
                    while (true) {
                        val event = awaitPointerEvent()
                        event.changes.forEach { it.consume() }
                        if (event.changes.none { it.pressed }) break
                    }
                }
            }
            .safeDrawingPadding()
            .padding(horizontal = 24.dp, vertical = 28.dp)
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .offset { pixelShiftOffset },
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.SpaceBetween
        ) {
            // Top dimmed status readout (<=35% luminance)
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    text = "POCKET LOCK",
                    style = MotoTextStyles.SectionOverline,
                    color = MotoColors.PocketDimText
                )
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = statusText,
                    style = MotoTextStyles.CardHeroTitle.tabular(),
                    color = statusColor,
                    textAlign = TextAlign.Center,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = subStatus,
                    style = MotoTextStyles.MicroCaption,
                    color = MotoColors.PocketDimText,
                    textAlign = TextAlign.Center,
                    maxLines = 1
                )
            }

            // Center 1.5-second Hold-to-Unlock ring (draw-phase progress read: 0 recomps/frame)
            Box(
                modifier = Modifier
                    .defaultMinSize(minWidth = 172.dp, minHeight = 172.dp)
                    .pointerInput(Unit) {
                        awaitEachGesture {
                            val down = awaitFirstDown(requireUnconsumed = false)
                            down.consume()
                            isHoldingUnlock = true
                            val holdJob = scope.launch {
                                try {
                                    unlockProgress.snapTo(0f)
                                    unlockProgress.animateTo(
                                        targetValue = 1f,
                                        animationSpec = tween(
                                            durationMillis = POCKET_UNLOCK_DURATION_MS,
                                            easing = LinearEasing
                                        )
                                    )
                                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                    isHoldingUnlock = false
                                    latestOnUnlock()
                                } catch (_: CancellationException) {
                                    // Released early; reset handled below.
                                }
                            }

                            var releasedEarly = true
                            while (true) {
                                val event = awaitPointerEvent()
                                val change = event.changes.firstOrNull { it.id == down.id }
                                    ?: event.changes.firstOrNull()
                                if (change == null || !change.pressed) {
                                    change?.consume()
                                    break
                                }
                                change.consume()
                                if (!holdJob.isActive) {
                                    releasedEarly = false
                                    break
                                }
                            }

                            if (releasedEarly && holdJob.isActive) {
                                holdJob.cancel()
                                isHoldingUnlock = false
                                scope.launch { unlockProgress.snapTo(0f) }
                            }
                        }
                    },
                contentAlignment = Alignment.Center
            ) {
                HoldToUnlockRingCanvas(
                    progressProvider = { unlockProgress.value },
                    label = if (isHoldingUnlock) "Keep holding (1.5s)..." else "Hold 1.5s to Unlock",
                    ringSize = 140.dp,
                    trackColor = MotoColors.PocketTrack,
                    progressColor = MotoColors.EmeraldDim,
                    contentColor = MotoColors.PocketDimText
                )
            }

            // Bottom dimmed hardware hints
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Text(
                    text = "Volume Down: PTT / Mute",
                    style = MotoTextStyles.MicroCaption,
                    color = MotoColors.PocketDimText,
                    textAlign = TextAlign.Center
                )
                Text(
                    text = "Press Power key for Screen-Off lowest heat",
                    style = MotoTextStyles.MicroCaption,
                    color = MotoColors.PocketDimText.copy(alpha = 0.72f),
                    textAlign = TextAlign.Center
                )
            }
        }
    }
}

/**
 * Ultra-high-contrast Glove HUD for handlebar-mounted phones.
 *
 * Geometry contract:
 * - Pure `#000000` AMOLED background with strict `16dp` dead-zone gutters.
 * - Maximum 4 giant flat elements (`EXIT HUD`, `TALK / MUTE SLAB >=140dp`, `CYCLE MODE >=96dp`, `NUDGE >=96dp`).
 */
@Composable
fun GloveHudScreen(
    roomState: RoomUiState,
    onExit: () -> Unit,
    onPttPressed: (Boolean) -> Unit,
    onToggleMute: () -> Unit,
    onCycleMicMode: () -> Unit,
    onSendNudge: () -> Unit,
    modifier: Modifier = Modifier
) {
    val haptic = LocalHapticFeedback.current
    val latestOnPttPressed by rememberUpdatedState(onPttPressed)
    val latestOnToggleMute by rememberUpdatedState(onToggleMute)
    val latestIsMuted by rememberUpdatedState(roomState.isMuted)
    val latestMicMode by rememberUpdatedState(roomState.localMicMode)

    var nudgeCooldownSec by remember { mutableIntStateOf(0) }
    LaunchedEffect(nudgeCooldownSec) {
        if (nudgeCooldownSec > 0) {
            delay(1000L)
            nudgeCooldownSec -= 1
        }
    }

    val remoteSpeaker = remember(roomState.participants) {
        roomState.participants.firstOrNull { !it.isSelf && it.isTalking }
    }
    val riderCount = roomState.totalRiderCount.coerceAtLeast(1)

    val (bannerEyebrow, bannerHeadline, bannerAccent) = when {
        roomState.isOnCall -> Triple("PHONE CALL", "AUDIO PAUSED", MotoColors.Amber)
        remoteSpeaker != null -> Triple(
            "SPEAKING NOW",
            remoteSpeaker.displayName.uppercase(),
            MotoColors.Emerald
        )
        roomState.isTransmitting -> Triple("TRANSMITTING", "YOU", MotoColors.Emerald)
        roomState.isMuted -> Triple(
            "MIC MUTED",
            "$riderCount ${if (riderCount == 1) "RIDER" else "RIDERS"}",
            MotoColors.Crimson
        )
        else -> Triple(
            roomState.activeTransport?.label?.uppercase() ?: "INTERCOM READY",
            "$riderCount ${if (riderCount == 1) "RIDER" else "RIDERS"} READY",
            MotoColors.TextSecondary
        )
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(MotoColors.Canvas)
            .safeDrawingPadding()
            .padding(MotoSpacing.GloveGutter),
        verticalArrangement = Arrangement.spacedBy(MotoSpacing.GloveGutter)
    ) {
        // Element 1: Top Speaker Banner + large corner EXIT HUD button (>=56dp)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .defaultMinSize(minHeight = 76.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(MotoSpacing.GloveGutter)
        ) {
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Text(
                    text = bannerEyebrow,
                    style = MotoTextStyles.LabelPill,
                    color = bannerAccent,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = bannerHeadline,
                    style = MotoTextStyles.GloveHero.tabular(),
                    color = MotoColors.GloveBorderWhite,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }

            Surface(
                onClick = {
                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    onExit()
                },
                modifier = Modifier.defaultMinSize(minWidth = 104.dp, minHeight = 60.dp),
                shape = RoundedCornerShape(18.dp),
                color = GloveExitSurface,
                border = BorderStroke(2.5.dp, MotoColors.GloveBorderWhite)
            ) {
                Box(
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = "EXIT HUD",
                        style = MotoTextStyles.VoiceOrbLabel,
                        color = MotoColors.GloveBorderWhite,
                        maxLines = 1
                    )
                }
            }
        }

        // Element 2: Giant TALK / MUTE SLAB (>=160dp, expands to fill middle)
        val isPtt = roomState.localMicMode == MicMode.PTT
        val isTxActive = roomState.isPttPressed || roomState.isTransmitting

        val slabBg = when {
            roomState.isOnCall -> MotoColors.AmberContainer
            roomState.isMuted -> MotoColors.CrimsonContainer
            isPtt && isTxActive -> MotoColors.Emerald
            isPtt -> MotoColors.SurfaceCard
            else -> MotoColors.EmeraldContainer
        }
        val slabBorder = when {
            roomState.isOnCall -> MotoColors.Amber
            roomState.isMuted -> MotoColors.Crimson
            isPtt && !isTxActive -> MotoColors.GloveBorderWhite
            else -> MotoColors.Emerald
        }
        val slabContentColor = when {
            roomState.isOnCall -> MotoColors.Amber
            isPtt && isTxActive && !roomState.isMuted -> MotoColors.EmeraldOnPrimary
            else -> MotoColors.GloveBorderWhite
        }
        val slabSubtitleColor = when {
            roomState.isOnCall -> MotoColors.Amber
            roomState.isMuted -> MotoColors.Crimson
            isPtt && isTxActive -> MotoColors.EmeraldOnPrimary
            isPtt -> MotoColors.TextSecondary
            else -> MotoColors.Emerald
        }
        val slabIcon = when {
            roomState.isOnCall -> Icons.Rounded.PhonePaused
            roomState.isMuted -> Icons.Rounded.MicOff
            else -> Icons.Rounded.Mic
        }
        val slabTitle = when {
            roomState.isOnCall -> "ON PHONE CALL"
            roomState.isMuted -> "MUTED"
            isPtt && isTxActive -> "TRANSMITTING"
            isPtt -> "HOLD TO TALK"
            isTxActive -> "SPEAKING"
            else -> "MIC LIVE"
        }
        val slabHint = when {
            roomState.isOnCall -> "AUTO-RESUMES AFTER CALL"
            roomState.isMuted -> "TAP TO UNMUTE"
            isPtt && isTxActive -> "RELEASE TO STOP"
            isPtt -> "PRESS & HOLD"
            else -> "TAP TO MUTE"
        }

        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .defaultMinSize(minHeight = 160.dp)
                .pointerInput(roomState.isOnCall) {
                    if (roomState.isOnCall) return@pointerInput
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        down.consume()

                        if (latestMicMode == MicMode.PTT && !latestIsMuted) {
                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            latestOnPttPressed(true)
                            try {
                                while (true) {
                                    val event = awaitPointerEvent()
                                    val change = event.changes.firstOrNull { it.id == down.id }
                                        ?: event.changes.firstOrNull()
                                    if (change == null || !change.pressed) {
                                        change?.consume()
                                        break
                                    }
                                    change.consume()
                                }
                            } finally {
                                latestOnPttPressed(false)
                            }
                        } else {
                            // Wait for release to trigger tap-to-toggle mute cleanly.
                            while (true) {
                                val event = awaitPointerEvent()
                                val change = event.changes.firstOrNull { it.id == down.id }
                                    ?: event.changes.firstOrNull()
                                if (change == null || !change.pressed) {
                                    change?.consume()
                                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    latestOnToggleMute()
                                    break
                                }
                                change.consume()
                            }
                        }
                    }
                },
            shape = RoundedCornerShape(MotoRadii.GloveSlab),
            color = slabBg,
            border = BorderStroke(3.5.dp, slabBorder)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center
            ) {
                Icon(
                    imageVector = slabIcon,
                    contentDescription = slabTitle,
                    tint = slabContentColor,
                    modifier = Modifier.size(64.dp)
                )
                Spacer(modifier = Modifier.height(16.dp))
                Text(
                    text = slabTitle,
                    style = MotoTextStyles.GloveHero,
                    color = slabContentColor,
                    textAlign = TextAlign.Center
                )
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = slabHint,
                    style = MotoTextStyles.VoiceOrbLabel,
                    color = slabSubtitleColor,
                    textAlign = TextAlign.Center
                )
            }
        }

        // Elements 3 & 4: Bottom Giant Split Row (>=128dp tall, 16dp gutter)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(148.dp),
            horizontalArrangement = Arrangement.spacedBy(MotoSpacing.GloveGutter)
        ) {
            // Element 3: CYCLE MODE (PTT -> VOX -> OPEN)
            Surface(
                onClick = {
                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    onCycleMicMode()
                },
                modifier = Modifier
                    .weight(1f)
                    .fillMaxSize()
                    .defaultMinSize(minHeight = MotoSpacing.GloveMinTarget),
                shape = RoundedCornerShape(MotoRadii.GloveCard),
                color = GloveModeSurface,
                border = BorderStroke(3.dp, MotoColors.Cyan)
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(16.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center
                ) {
                    Text(
                        text = "MODE",
                        style = MotoTextStyles.LabelPill,
                        color = MotoColors.TextSecondary
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        text = when (roomState.localMicMode) {
                            MicMode.PTT -> "PTT"
                            MicMode.VOX -> "VOX"
                            MicMode.OPEN_MIC -> "OPEN"
                        },
                        style = MotoTextStyles.GloveHero,
                        color = MotoColors.Cyan,
                        maxLines = 1
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = "TAP TO CYCLE",
                        style = MotoTextStyles.MicroCaption,
                        color = MotoColors.TextSecondary
                    )
                }
            }

            // Element 4: NUDGE (attention double-chime with 5s anti-spam cooldown)
            val nudgeReady = nudgeCooldownSec == 0
            Surface(
                onClick = {
                    if (nudgeReady) {
                        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                        onSendNudge()
                        nudgeCooldownSec = GLOVE_NUDGE_COOLDOWN_SEC
                    }
                },
                modifier = Modifier
                    .weight(1f)
                    .fillMaxSize()
                    .defaultMinSize(minHeight = MotoSpacing.GloveMinTarget),
                shape = RoundedCornerShape(MotoRadii.GloveCard),
                color = if (nudgeReady) GloveNudgeSurface else MotoColors.SurfaceSubtle,
                border = BorderStroke(
                    width = 3.dp,
                    color = if (nudgeReady) MotoColors.Amber else MotoColors.StrokeStrong
                )
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(16.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center
                ) {
                    Icon(
                        imageVector = Icons.Rounded.NotificationsActive,
                        contentDescription = "Send attention nudge",
                        tint = if (nudgeReady) MotoColors.Amber else MotoColors.TextDim,
                        modifier = Modifier.size(38.dp)
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    Text(
                        text = if (nudgeReady) "NUDGE" else "SENT • ${nudgeCooldownSec}s",
                        style = MotoTextStyles.VoiceOrbLabel.tabular(),
                        color = if (nudgeReady) MotoColors.GloveBorderWhite else MotoColors.TextSecondary,
                        maxLines = 1
                    )
                }
            }
        }
    }
}

@Preview(showBackground = true, backgroundColor = 0xFF000000, widthDp = 360, heightDp = 780)
@Composable
private fun PocketLockPreview() {
    MotoHertzTheme {
        PocketLockOverlay(
            roomState = RoomUiState(
                phase = SessionPhase.ACTIVE,
                activeTransport = TransportId.WIFI_DIRECT,
                transportHealth = TransportHealth.OPTIMAL,
                localMicMode = MicMode.VOX,
                ridingMode = RidingMode.POCKET_LOCK,
                participants = listOf(
                    Participant(peerId = 1, displayName = "Alex", role = ParticipantRole.HOST, isSelf = true),
                    Participant(peerId = 2, displayName = "Sarah", isTalking = true)
                )
            ),
            onUnlock = {}
        )
    }
}

@Preview(showBackground = true, backgroundColor = 0xFF000000, widthDp = 360, heightDp = 780)
@Composable
private fun GloveHudPreview() {
    MotoHertzTheme {
        GloveHudScreen(
            roomState = RoomUiState(
                phase = SessionPhase.ACTIVE,
                activeTransport = TransportId.WIFI_DIRECT,
                transportHealth = TransportHealth.OPTIMAL,
                localMicMode = MicMode.VOX,
                ridingMode = RidingMode.GLOVE_HUD,
                participants = listOf(
                    Participant(peerId = 1, displayName = "Alex", role = ParticipantRole.HOST, isSelf = true),
                    Participant(peerId = 2, displayName = "Sarah", isTalking = true)
                )
            ),
            onExit = {},
            onPttPressed = {},
            onToggleMute = {},
            onCycleMicMode = {},
            onSendNudge = {}
        )
    }
}
