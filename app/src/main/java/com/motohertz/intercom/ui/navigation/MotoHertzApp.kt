package com.motohertz.intercom.ui.navigation

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Snackbar
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.motohertz.intercom.core.QrPayloadCodec
import com.motohertz.intercom.domain.RidingMode
import com.motohertz.intercom.service.IntercomController
import com.motohertz.intercom.ui.PermissionHelper
import com.motohertz.intercom.ui.screens.ActiveRoomScreen
import com.motohertz.intercom.ui.screens.LobbyScreen
import com.motohertz.intercom.ui.screens.OnboardingScreen
import com.motohertz.intercom.ui.screens.RidingModeScreen
import com.motohertz.intercom.ui.screens.SettingsScreen
import com.motohertz.intercom.ui.sheets.AudioOutputSheet
import com.motohertz.intercom.ui.sheets.DiagnosticsSheet
import com.motohertz.intercom.ui.sheets.QrInviteSheet
import com.motohertz.intercom.ui.sheets.QuickFixExecutor
import com.motohertz.intercom.ui.sheets.VoxCalibratorSheet
import com.motohertz.intercom.ui.theme.MotoColors
import com.motohertz.intercom.ui.theme.MotoHertzTheme
import com.motohertz.intercom.ui.theme.MotoShapes
import kotlinx.coroutines.launch

/**
 * Single modal bottom sheet slot hosted at the app root so Lobby, Active Room,
 * and Settings can all open calibrators/diagnostics cleanly without overlapping sheets.
 */
enum class ActiveSheet {
    NONE,
    VOX_CALIBRATOR,
    AUDIO_OUTPUT,
    QR_INVITE,
    DIAGNOSTICS
}

/**
 * Monotonically tagged transient notice displayed via the root OLED [SnackbarHost].
 * Using an explicit [id] ensures repeated identical messages still fire cleanly.
 */
@Immutable
data class SnackbarNotice(
    val id: Long,
    val message: String
)

/**
 * Root MotoHertz v1.0.0 Compose shell wiring:
 * - 3-step first-launch [OnboardingScreen]
 * - Pre-ride [LobbyScreen] (with Solo Mic & TWS Loopback Test)
 * - In-ride [ActiveRoomScreen] + full-screen [RidingModeScreen] (OLED Pocket Lock / Glove HUD)
 * - Streamlined [SettingsScreen]
 * - Root [ActiveSheet] modal bottom sheet host (`VOX_CALIBRATOR`, `AUDIO_OUTPUT`, `QR_INVITE`, `DIAGNOSTICS`)
 * - Automatic `motohertz://v2?...` & `motohertz://join?...` deep link dispatch
 *
 * Thermal guardrail: `controller.meterState` is intentionally NOT collected here so 15 Hz
 * audio metering never recomposes the navigation root.
 */
@Composable
fun MotoHertzApp(
    controller: IntercomController,
    pendingDeepLink: QrPayloadCodec.JoinPayload?,
    onConsumeDeepLink: () -> Unit,
    onRequestQrScan: () -> Unit,
    onRequestCorePermissions: () -> Unit,
    snackbarNotice: SnackbarNotice? = null,
    onConsumeSnackbarNotice: () -> Unit = {}
) {
    MotoHertzTheme {
        val context = LocalContext.current
        val scope = rememberCoroutineScope()
        val snackbarHostState = remember { SnackbarHostState() }

        val roomState by controller.roomState.collectAsStateWithLifecycle()
        val config by controller.config.collectAsStateWithLifecycle()
        val audioRoute by controller.audioRoute.collectAsStateWithLifecycle()
        val nearbyRooms by controller.nearbyRooms.collectAsStateWithLifecycle()
        val isMicLoopbackRunning by controller.isMicLoopbackRunning.collectAsStateWithLifecycle()
        val joinRejection by controller.joinRejection.collectAsStateWithLifecycle()

        var showOnboardingOverride by rememberSaveable { mutableStateOf(false) }
        var showSettings by rememberSaveable { mutableStateOf(false) }
        var activeSheet by rememberSaveable { mutableStateOf(ActiveSheet.NONE) }

        val showSnackbar: (String) -> Unit = remember(scope, snackbarHostState) {
            { message ->
                scope.launch {
                    snackbarHostState.currentSnackbarData?.dismiss()
                    snackbarHostState.showSnackbar(
                        message = message,
                        duration = SnackbarDuration.Short
                    )
                }
            }
        }

        // Surface activity-level notices (QR scan errors, camera permission, core permissions)
        LaunchedEffect(snackbarNotice?.id) {
            val notice = snackbarNotice ?: return@LaunchedEffect
            onConsumeSnackbarNotice()
            snackbarHostState.currentSnackbarData?.dismiss()
            snackbarHostState.showSnackbar(
                message = notice.message,
                duration = SnackbarDuration.Short
            )
        }

        // Dismiss open sheets when entering Pocket Lock / Glove HUD so riding overlays stay clean
        LaunchedEffect(roomState.ridingMode) {
            if (roomState.ridingMode != RidingMode.NONE && activeSheet != ActiveSheet.NONE) {
                activeSheet = ActiveSheet.NONE
            }
        }

        // Automatically process incoming QR / deep link payloads once onboarding is complete
        LaunchedEffect(pendingDeepLink, config.onboardingCompleted) {
            val payload = pendingDeepLink ?: return@LaunchedEffect
            if (!config.onboardingCompleted) return@LaunchedEffect

            onConsumeDeepLink()
            showSettings = false
            showOnboardingOverride = false
            activeSheet = ActiveSheet.NONE

            if (!PermissionHelper.hasRecordAudio(context)) {
                onRequestCorePermissions()
                showSnackbar("Grant Microphone permission to join room ${payload.pin}.")
                return@LaunchedEffect
            }

            controller.joinFromQr(payload)
            val label = payload.roomName.ifBlank {
                payload.hostName.ifBlank { "Room ${payload.pin}" }
            }
            showSnackbar("Joining $label (PIN ${payload.pin})")
        }

        val isInActiveRoom = roomState.isSessionActive
        val showOnboarding = !config.onboardingCompleted || showOnboardingOverride
        val isPocketLocked = isInActiveRoom && !showOnboarding && !showSettings &&
            roomState.ridingMode == RidingMode.POCKET_LOCK

        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(MotoColors.Canvas)
        ) {
            when {
                showOnboarding -> {
                    if (showOnboardingOverride && config.onboardingCompleted) {
                        BackHandler(enabled = activeSheet == ActiveSheet.NONE) {
                            showOnboardingOverride = false
                        }
                    }
                    OnboardingScreen(
                        initialCallsign = config.riderCallsign,
                        initialAvatarId = config.avatarId,
                        onSaveProfile = { callsign, avatarId ->
                            controller.updateProfile(callsign, avatarId)
                        },
                        onComplete = { callsign, avatarId ->
                            controller.updateProfile(callsign, avatarId)
                            controller.updateSettings { it.copy(onboardingCompleted = true) }
                            showOnboardingOverride = false
                        }
                    )
                }

                showSettings -> {
                    BackHandler(enabled = activeSheet == ActiveSheet.NONE) {
                        showSettings = false
                    }
                    SettingsScreen(
                        controller = controller,
                        onNavigateBack = { showSettings = false },
                        onOpenVoxCalibrator = { activeSheet = ActiveSheet.VOX_CALIBRATOR },
                        onOpenAudioOutput = { activeSheet = ActiveSheet.AUDIO_OUTPUT },
                        onOpenDiagnostics = { activeSheet = ActiveSheet.DIAGNOSTICS },
                        onRerunOnboarding = {
                            showSettings = false
                            showOnboardingOverride = true
                        }
                    )
                }

                isInActiveRoom -> {
                    ActiveRoomScreen(
                        roomState = roomState,
                        onSetMicMode = controller::setMicMode,
                        onToggleMute = controller::toggleMute,
                        onPttChanged = controller::setPttPressed,
                        onSendNudge = controller::sendNudge,
                        onDismissNudgeBanner = controller::dismissNudgeBanner,
                        onOpenQrInvite = { activeSheet = ActiveSheet.QR_INVITE },
                        onOpenDiagnostics = { activeSheet = ActiveSheet.DIAGNOSTICS },
                        onOpenAudioOutput = { activeSheet = ActiveSheet.AUDIO_OUTPUT },
                        onOpenVoxCalibrator = { activeSheet = ActiveSheet.VOX_CALIBRATOR },
                        onSelectRidingMode = controller::setRidingMode,
                        onQuickFix = { action ->
                            val executed = QuickFixExecutor.execute(
                                context = context,
                                action = action,
                                controller = controller,
                                onRequestPermissions = onRequestCorePermissions,
                                onOpenSettings = {
                                    activeSheet = ActiveSheet.NONE
                                    showSettings = true
                                }
                            )
                            if (!executed) {
                                showSnackbar("Unable to open that setting on this device.")
                            }
                        },
                        onLeaveRoom = {
                            activeSheet = ActiveSheet.NONE
                            controller.leaveRoom()
                        },
                        onRetryConnection = controller::retryConnection
                    )

                    if (roomState.ridingMode != RidingMode.NONE) {
                        // PocketLockOverlay swallows Back internally; Glove HUD exits cleanly on Back
                        if (roomState.ridingMode == RidingMode.GLOVE_HUD) {
                            BackHandler(enabled = true) {
                                controller.setRidingMode(RidingMode.NONE)
                            }
                        }
                        RidingModeScreen(
                            controller = controller,
                            onExit = { controller.setRidingMode(RidingMode.NONE) }
                        )
                    }
                }

                else -> {
                    LobbyScreen(
                        config = config,
                        audioRoute = audioRoute,
                        nearbyRooms = nearbyRooms,
                        isScanningNearby = roomState.isScanningNearby,
                        recentRooms = roomState.recentRooms,
                        meterStateFlow = controller.meterState,
                        isMicLoopbackRunning = isMicLoopbackRunning,
                        joinRejection = joinRejection,
                        onCreateRoom = { roomName, pin, preset ->
                            if (PermissionHelper.hasRecordAudio(context)) {
                                controller.createRoom(roomName, pin, preset)
                            } else {
                                onRequestCorePermissions()
                                showSnackbar("Grant Microphone permission to host a room.")
                            }
                        },
                        onJoinByPin = { pin, hints ->
                            if (PermissionHelper.hasRecordAudio(context)) {
                                controller.joinRoom(pin = pin, hints = hints)
                            } else {
                                onRequestCorePermissions()
                                showSnackbar("Grant Microphone permission to join a room.")
                            }
                        },
                        onJoinNearbyRoom = { room, pinOverride ->
                            if (PermissionHelper.hasRecordAudio(context)) {
                                controller.joinNearbyRoom(room, pinOverride)
                            } else {
                                onRequestCorePermissions()
                                showSnackbar("Grant Microphone permission to join nearby room.")
                            }
                        },
                        onQuickReconnect = { recent ->
                            if (PermissionHelper.hasRecordAudio(context)) {
                                controller.quickReconnect(recent)
                            } else {
                                onRequestCorePermissions()
                                showSnackbar("Grant Microphone permission to reconnect.")
                            }
                        },
                        onRequestQrScan = onRequestQrScan,
                        onSetLobbyRadarActive = controller::setLobbyRadarActive,
                        onRefreshNearbyRooms = controller::refreshNearbyRooms,
                        onToggleMicLoopback = { enabled ->
                            if (enabled) {
                                if (PermissionHelper.hasRecordAudio(context)) {
                                    controller.startMicLoopbackTest()
                                } else {
                                    onRequestCorePermissions()
                                    showSnackbar("Grant Microphone permission to run Solo Mic Test.")
                                }
                            } else {
                                controller.stopMicLoopbackTest()
                            }
                        },
                        onSetMeterUiVisible = controller::setMeterUiVisible,
                        onUpdateVoxThresholdDbfs = controller::updateVoxThresholdDbfs,
                        onUpdateWindFilter = controller::updateWindFilter,
                        onUpdateProfile = controller::updateProfile,
                        onClearJoinRejection = controller::clearJoinRejection,
                        onOpenAudioOutput = { activeSheet = ActiveSheet.AUDIO_OUTPUT },
                        onOpenVoxCalibrator = { activeSheet = ActiveSheet.VOX_CALIBRATOR },
                        onOpenSettings = { showSettings = true },
                        onRequestPermissions = onRequestCorePermissions
                    )
                }
            }

            // Root Modal Bottom Sheet host
            when (activeSheet) {
                ActiveSheet.NONE -> Unit

                ActiveSheet.VOX_CALIBRATOR -> {
                    VoxCalibratorSheet(
                        controller = controller,
                        onDismiss = { activeSheet = ActiveSheet.NONE },
                        onOpenAudioOutput = { activeSheet = ActiveSheet.AUDIO_OUTPUT }
                    )
                }

                ActiveSheet.AUDIO_OUTPUT -> {
                    AudioOutputSheet(
                        controller = controller,
                        onDismiss = { activeSheet = ActiveSheet.NONE }
                    )
                }

                ActiveSheet.QR_INVITE -> {
                    QrInviteSheet(
                        controller = controller,
                        onDismiss = { activeSheet = ActiveSheet.NONE }
                    )
                }

                ActiveSheet.DIAGNOSTICS -> {
                    DiagnosticsSheet(
                        controller = controller,
                        onDismiss = { activeSheet = ActiveSheet.NONE },
                        onRequestPermissions = onRequestCorePermissions,
                        onOpenSettings = {
                            activeSheet = ActiveSheet.NONE
                            showSettings = true
                        }
                    )
                }
            }

            // Crisp Stealth OLED Snackbar (suppressed in Pocket Lock to keep pure #000000 screen)
            if (!isPocketLocked) {
                SnackbarHost(
                    hostState = snackbarHostState,
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .navigationBarsPadding()
                        .padding(horizontal = 16.dp, vertical = 12.dp)
                ) { data ->
                    Snackbar(
                        snackbarData = data,
                        shape = MotoShapes.medium,
                        containerColor = MotoColors.SurfaceElevated,
                        contentColor = MotoColors.TextPrimary,
                        actionColor = MotoColors.Emerald,
                        dismissActionContentColor = MotoColors.TextSecondary,
                        modifier = Modifier.border(
                            width = 1.dp,
                            color = MotoColors.StrokeStrong,
                            shape = MotoShapes.medium
                        )
                    )
                }
            }
        }
    }
}
