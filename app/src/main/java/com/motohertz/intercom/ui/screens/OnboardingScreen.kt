package com.motohertz.intercom.ui.screens

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.ArrowForward
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.material.icons.rounded.BatteryChargingFull
import androidx.compose.material.icons.rounded.Bluetooth
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.Notifications
import androidx.compose.material.icons.rounded.RadioButtonUnchecked
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material.icons.rounded.Wifi
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.motohertz.intercom.data.AppPrefs
import com.motohertz.intercom.domain.RiderAvatars
import com.motohertz.intercom.ui.OemBatteryHelper
import com.motohertz.intercom.ui.PermissionGroup
import com.motohertz.intercom.ui.PermissionHelper
import com.motohertz.intercom.ui.PermissionStatus
import com.motohertz.intercom.ui.components.MotoCard
import com.motohertz.intercom.ui.components.MotoSectionHeader
import com.motohertz.intercom.ui.components.RiderAvatarBadge
import com.motohertz.intercom.ui.theme.MotoColors
import com.motohertz.intercom.ui.theme.MotoHertzTheme
import com.motohertz.intercom.ui.theme.MotoRadii
import com.motohertz.intercom.ui.theme.MotoShapes
import com.motohertz.intercom.ui.theme.MotoSpacing
import com.motohertz.intercom.ui.theme.MotoTextStyles
import com.motohertz.intercom.ui.theme.MotoTypography

/**
 * Pure JVM-testable helpers for Onboarding profile sanitization and step progression.
 */
object OnboardingHelpers {
    const val TOTAL_STEPS: Int = 3

    fun sanitizeCallsignInput(raw: String): String {
        return raw.replace("\n", "").replace("\r", "").take(AppPrefs.MAX_CALLSIGN_LEN)
    }

    fun resolveFinalCallsign(raw: String): String {
        val clean = raw.trim().take(AppPrefs.MAX_CALLSIGN_LEN).trim()
        return clean.ifBlank { AppPrefs.DEFAULT_RIDER_CALLSIGN }
    }

    fun stepHeadline(stepIndex: Int): String = when (stepIndex) {
        0 -> "Who's on the Intercom?"
        1 -> "Permissions for Riding"
        else -> "Keep Audio Alive in Your Pocket"
    }

    fun stepSubtitle(stepIndex: Int): String = when (stepIndex) {
        0 -> "Pick your rider callsign and helmet badge so partners recognize you instantly."
        1 -> "Grant core riding permissions once so voice, TWS earbuds, and nearby discovery work smoothly."
        else -> "Prevent Android from pausing MotoHertz when your screen turns off in a jacket pocket."
    }
}

/**
 * 3-step progressive first-launch onboarding wizard on pure `#000000` OLED canvas:
 * 1. Rider Identity (callsign + 6-preset cockpit avatar picker)
 * 2. Core Permissions (live [PermissionHelper] checklist, Camera deferred until QR scan)
 * 3. Pocket Reliability (live [OemBatteryHelper] Unrestricted status + Samsung/Xiaomi deep links)
 *
 * Every step offers a top-right Skip action so roadside riders are never blocked.
 */
@Composable
fun OnboardingScreen(
    initialCallsign: String,
    initialAvatarId: Int,
    onSaveProfile: (callsign: String, avatarId: Int) -> Unit,
    onComplete: (callsign: String, avatarId: Int) -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current

    var currentStep by rememberSaveable { mutableIntStateOf(0) }
    var callsign by rememberSaveable {
        mutableStateOf(
            OnboardingHelpers.sanitizeCallsignInput(
                initialCallsign.ifBlank { AppPrefs.DEFAULT_RIDER_CALLSIGN }
            )
        )
    }
    var selectedAvatarId by rememberSaveable {
        mutableIntStateOf(RiderAvatars.clampId(initialAvatarId))
    }

    var permissionsChecklist by remember {
        mutableStateOf(PermissionHelper.getPermissionChecklist(context, includeDeferredCamera = false))
    }
    var isBatteryUnrestricted by remember {
        mutableStateOf(OemBatteryHelper.isIgnoringBatteryOptimizations(context))
    }

    val refreshDeviceReadiness = remember(context) {
        {
            permissionsChecklist = PermissionHelper.getPermissionChecklist(
                context = context,
                includeDeferredCamera = false
            )
            isBatteryUnrestricted = OemBatteryHelper.isIgnoringBatteryOptimizations(context)
        }
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions()
    ) {
        refreshDeviceReadiness()
    }

    DisposableEffect(lifecycleOwner, refreshDeviceReadiness) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                refreshDeviceReadiness()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val oemFamily = remember { OemBatteryHelper.detectOem() }
    val batteryGuide = remember(oemFamily) { OemBatteryHelper.getSurvivalGuide(oemFamily) }

    OnboardingScreenContent(
        currentStep = currentStep,
        callsign = callsign,
        selectedAvatarId = selectedAvatarId,
        permissionsChecklist = permissionsChecklist,
        isBatteryUnrestricted = isBatteryUnrestricted,
        batteryGuide = batteryGuide,
        onCallsignChange = { callsign = OnboardingHelpers.sanitizeCallsignInput(it) },
        onSelectAvatar = { selectedAvatarId = RiderAvatars.clampId(it) },
        onRequestPermissions = { perms ->
            if (perms.isNotEmpty()) {
                permissionLauncher.launch(perms.toTypedArray())
            }
        },
        onOpenPrimaryBatteryAction = {
            if (oemFamily == OemBatteryHelper.OemFamily.XIAOMI_HYPEROS) {
                OemBatteryHelper.openOemAutostartSettings(context)
            } else {
                OemBatteryHelper.openBatterySettings(context)
            }
        },
        onOpenSecondaryBatteryAction = {
            if (oemFamily == OemBatteryHelper.OemFamily.XIAOMI_HYPEROS) {
                OemBatteryHelper.openBatterySettings(context)
            } else {
                OemBatteryHelper.openBatteryOptimizationList(context)
            }
        },
        onBack = {
            if (currentStep > 0) currentStep -= 1
        },
        onNext = {
            val resolvedName = OnboardingHelpers.resolveFinalCallsign(callsign)
            onSaveProfile(resolvedName, selectedAvatarId)
            if (currentStep < OnboardingHelpers.TOTAL_STEPS - 1) {
                currentStep += 1
            } else {
                onComplete(resolvedName, selectedAvatarId)
            }
        },
        onSkip = {
            val resolvedName = OnboardingHelpers.resolveFinalCallsign(callsign)
            onSaveProfile(resolvedName, selectedAvatarId)
            onComplete(resolvedName, selectedAvatarId)
        },
        modifier = modifier
    )
}

@Composable
internal fun OnboardingScreenContent(
    currentStep: Int,
    callsign: String,
    selectedAvatarId: Int,
    permissionsChecklist: List<PermissionStatus>,
    isBatteryUnrestricted: Boolean,
    batteryGuide: OemBatteryHelper.OemBatteryGuide,
    onCallsignChange: (String) -> Unit,
    onSelectAvatar: (Int) -> Unit,
    onRequestPermissions: (List<String>) -> Unit,
    onOpenPrimaryBatteryAction: () -> Unit,
    onOpenSecondaryBatteryAction: () -> Unit,
    onBack: () -> Unit,
    onNext: () -> Unit,
    onSkip: () -> Unit,
    modifier: Modifier = Modifier
) {
    val allRequiredGranted = permissionsChecklist
        .filter { it.isRequiredForSession }
        .all { it.isGranted }
    val missingPerms = permissionsChecklist
        .filterNot { it.isGranted }
        .flatMap { it.permissions }
        .distinct()

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(MotoColors.Canvas)
            .safeDrawingPadding()
            .padding(horizontal = MotoSpacing.ScreenHorizontal, vertical = 12.dp)
    ) {
        // Top Step Header & Skip
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    text = "MOTOHERTZ",
                    style = MotoTextStyles.SectionOverline,
                    color = MotoColors.Emerald
                )
                Text(
                    text = "·  Step ${currentStep + 1} of ${OnboardingHelpers.TOTAL_STEPS}",
                    style = MotoTextStyles.MicroCaption,
                    color = MotoColors.TextSecondary
                )
            }

            TextButton(
                onClick = onSkip,
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)
            ) {
                Text(
                    text = "Skip",
                    style = MotoTextStyles.LabelPill,
                    color = MotoColors.TextSecondary
                )
            }
        }

        // Static 3-segment progress bar (0 fps)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 6.dp, bottom = 18.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            for (step in 0 until OnboardingHelpers.TOTAL_STEPS) {
                val active = step <= currentStep
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .height(4.dp)
                        .clip(MotoRadii.PillShape)
                        .background(if (active) MotoColors.Emerald else MotoColors.StrokeSubtle)
                )
            }
        }

        // Scrollable Step Content
        Column(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    text = OnboardingHelpers.stepHeadline(currentStep),
                    style = MotoTypography.headlineLarge,
                    color = MotoColors.TextPrimary
                )
                Text(
                    text = OnboardingHelpers.stepSubtitle(currentStep),
                    style = MotoTypography.bodyMedium,
                    color = MotoColors.TextSecondary
                )
            }

            when (currentStep) {
                0 -> RiderIdentityStep(
                    callsign = callsign,
                    selectedAvatarId = selectedAvatarId,
                    onCallsignChange = onCallsignChange,
                    onSelectAvatar = onSelectAvatar
                )

                1 -> CorePermissionsStep(
                    checklist = permissionsChecklist,
                    onRequestGroup = onRequestPermissions
                )

                else -> PocketReliabilityStep(
                    isBatteryUnrestricted = isBatteryUnrestricted,
                    guide = batteryGuide,
                    onOpenPrimary = onOpenPrimaryBatteryAction,
                    onOpenSecondary = onOpenSecondaryBatteryAction
                )
            }

            Spacer(modifier = Modifier.height(8.dp))
        }

        // Bottom Navigation Action Bar
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (currentStep > 0) {
                OutlinedButton(
                    onClick = onBack,
                    modifier = Modifier.defaultMinSize(minHeight = 52.dp),
                    shape = MotoShapes.medium,
                    border = BorderStroke(1.dp, MotoColors.StrokeStrong),
                    colors = ButtonDefaults.outlinedButtonColors(
                        contentColor = MotoColors.TextPrimary
                    )
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                        contentDescription = "Previous step",
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(modifier = Modifier.width(4.dp))
                    Text(text = "Back", style = MotoTypography.labelLarge)
                }
            }

            val isPermissionsStepNeedingGrant = currentStep == 1 && !allRequiredGranted && missingPerms.isNotEmpty()
            val primaryLabel = when {
                isPermissionsStepNeedingGrant -> "Grant Permissions"
                currentStep < OnboardingHelpers.TOTAL_STEPS - 1 -> "Continue"
                else -> "Start Riding"
            }

            Button(
                onClick = {
                    if (isPermissionsStepNeedingGrant) {
                        onRequestPermissions(missingPerms)
                    } else {
                        onNext()
                    }
                },
                modifier = Modifier
                    .weight(1f)
                    .defaultMinSize(minHeight = 52.dp),
                shape = MotoShapes.medium,
                colors = ButtonDefaults.buttonColors(
                    containerColor = MotoColors.Emerald,
                    contentColor = MotoColors.EmeraldOnPrimary
                )
            ) {
                Text(text = primaryLabel, style = MotoTypography.labelLarge)
                if (!isPermissionsStepNeedingGrant) {
                    Spacer(modifier = Modifier.width(6.dp))
                    Icon(
                        imageVector = Icons.AutoMirrored.Rounded.ArrowForward,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp)
                    )
                }
            }
        }
    }
}

@Composable
private fun RiderIdentityStep(
    callsign: String,
    selectedAvatarId: Int,
    onCallsignChange: (String) -> Unit,
    onSelectAvatar: (Int) -> Unit
) {
    val focusManager = LocalFocusManager.current
    val previewAvatar = RiderAvatars.byId(selectedAvatarId)
    val previewName = OnboardingHelpers.resolveFinalCallsign(callsign)

    // Live Roster Preview Card
    MotoCard(
        modifier = Modifier.fillMaxWidth(),
        accentBorderColor = Color(previewAvatar.accentColorHex).copy(alpha = 0.45f)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            RiderAvatarBadge(
                avatar = previewAvatar,
                isTalking = false,
                size = 60.dp
            )
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "ROSTER PREVIEW",
                    style = MotoTextStyles.SectionOverline,
                    color = MotoColors.TextDim
                )
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = previewName,
                    style = MotoTextStyles.CardHeroTitle,
                    color = MotoColors.TextPrimary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = previewAvatar.name,
                    style = MotoTextStyles.MicroCaption,
                    color = Color(previewAvatar.accentColorHex)
                )
            }
        }
    }

    // Rider Callsign Input
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        MotoSectionHeader(
            title = "Rider Callsign",
            trailingText = "${callsign.length}/${AppPrefs.MAX_CALLSIGN_LEN}"
        )
        OutlinedTextField(
            value = callsign,
            onValueChange = onCallsignChange,
            modifier = Modifier.fillMaxWidth(),
            singleLine = true,
            placeholder = {
                Text(
                    text = "e.g., Alex, Rider 1",
                    color = MotoColors.TextDim
                )
            },
            keyboardOptions = KeyboardOptions(
                capitalization = KeyboardCapitalization.Words,
                imeAction = ImeAction.Done
            ),
            keyboardActions = KeyboardActions(onDone = { focusManager.clearFocus() }),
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

    // 6-Preset Cockpit Avatar Picker
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        MotoSectionHeader(
            title = "Helmet & Cockpit Badge",
            trailingText = "6 Presets"
        )

        val rows = remember { RiderAvatars.PRESETS.chunked(3) }
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            rows.forEach { rowPresets ->
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    rowPresets.forEach { preset ->
                        val isSelected = preset.id == selectedAvatarId
                        val accent = Color(preset.accentColorHex)
                        Surface(
                            modifier = Modifier
                                .weight(1f)
                                .clip(MotoShapes.medium)
                                .clickable(role = Role.RadioButton) { onSelectAvatar(preset.id) },
                            shape = MotoShapes.medium,
                            color = if (isSelected) accent.copy(alpha = 0.12f) else MotoColors.SurfaceCard,
                            border = BorderStroke(
                                width = if (isSelected) 2.dp else 1.dp,
                                color = if (isSelected) accent else MotoColors.StrokeSubtle
                            ),
                            tonalElevation = 0.dp
                        ) {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = 12.dp, horizontal = 8.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                RiderAvatarBadge(
                                    avatar = preset,
                                    size = 48.dp
                                )
                                Text(
                                    text = preset.icon.label,
                                    style = MotoTextStyles.MicroCaption,
                                    color = if (isSelected) accent else MotoColors.TextSecondary,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun CorePermissionsStep(
    checklist: List<PermissionStatus>,
    onRequestGroup: (List<String>) -> Unit
) {
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        checklist.forEach { item ->
            val icon = permissionIconFor(item.group)
            val borderColor = if (item.isGranted) {
                MotoColors.Emerald.copy(alpha = 0.45f)
            } else {
                MotoColors.StrokeSubtle
            }

            MotoCard(
                modifier = Modifier.fillMaxWidth(),
                accentBorderColor = borderColor,
                contentPadding = PaddingValues(14.dp),
                onClick = if (!item.isGranted) {
                    { onRequestGroup(item.permissions) }
                } else {
                    null
                }
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .size(40.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .background(
                                if (item.isGranted) MotoColors.EmeraldContainer else MotoColors.SurfacePill
                            ),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = icon,
                            contentDescription = null,
                            tint = if (item.isGranted) MotoColors.Emerald else MotoColors.Cyan,
                            modifier = Modifier.size(20.dp)
                        )
                    }

                    Column(modifier = Modifier.weight(1f)) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Text(
                                text = item.title,
                                style = MotoTypography.titleSmall,
                                color = MotoColors.TextPrimary
                            )
                            if (!item.isRequiredForSession) {
                                Text(
                                    text = "OPTIONAL",
                                    style = MotoTextStyles.MicroCaption,
                                    color = MotoColors.TextDim
                                )
                            }
                        }
                        Spacer(modifier = Modifier.height(2.dp))
                        Text(
                            text = item.rationale,
                            style = MotoTypography.bodySmall,
                            color = MotoColors.TextSecondary
                        )
                    }

                    Icon(
                        imageVector = if (item.isGranted) {
                            Icons.Rounded.CheckCircle
                        } else {
                            Icons.Rounded.RadioButtonUnchecked
                        },
                        contentDescription = if (item.isGranted) "Granted" else "Not granted",
                        tint = if (item.isGranted) MotoColors.Emerald else MotoColors.StrokeStrong,
                        modifier = Modifier.size(24.dp)
                    )
                }
            }
        }

        // Deferred Camera Notice
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = MotoShapes.medium,
            color = MotoColors.SurfaceSubtle,
            border = BorderStroke(1.dp, MotoColors.StrokeSubtle)
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Icon(
                    imageVector = Icons.Rounded.Info,
                    contentDescription = null,
                    tint = MotoColors.Cyan,
                    modifier = Modifier.size(18.dp)
                )
                Text(
                    text = "Camera permission is deferred and only requested if you tap Scan QR to join a ride.",
                    style = MotoTypography.bodySmall,
                    color = MotoColors.TextSecondary
                )
            }
        }
    }
}

@Composable
private fun PocketReliabilityStep(
    isBatteryUnrestricted: Boolean,
    guide: OemBatteryHelper.OemBatteryGuide,
    onOpenPrimary: () -> Unit,
    onOpenSecondary: () -> Unit
) {
    val statusColor = if (isBatteryUnrestricted) MotoColors.Emerald else MotoColors.Amber
    val statusBg = if (isBatteryUnrestricted) MotoColors.EmeraldContainer else MotoColors.AmberContainer

    // Live Battery Status Card
    MotoCard(
        modifier = Modifier.fillMaxWidth(),
        containerColor = statusBg,
        accentBorderColor = statusColor.copy(alpha = 0.50f)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(44.dp)
                    .clip(CircleShape)
                    .background(statusColor.copy(alpha = 0.16f)),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = if (isBatteryUnrestricted) {
                        Icons.Rounded.CheckCircle
                    } else {
                        Icons.Rounded.BatteryChargingFull
                    },
                    contentDescription = null,
                    tint = statusColor,
                    modifier = Modifier.size(24.dp)
                )
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = if (isBatteryUnrestricted) "Battery Ready · Unrestricted" else "Action Needed · Battery Restricted",
                    style = MotoTypography.titleSmall,
                    color = MotoColors.TextPrimary
                )
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = if (isBatteryUnrestricted) {
                        "Android will keep MotoHertz audio active while your screen is locked."
                    } else {
                        "Detected ${guide.oem.displayName}. Allow unrestricted background power for screen-off rides."
                    },
                    style = MotoTypography.bodySmall,
                    color = MotoColors.TextSecondary
                )
            }
        }
    }

    // OEM-Tailored Deep Links & Instructions
    MotoCard(modifier = Modifier.fillMaxWidth()) {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Icon(
                    imageVector = Icons.Rounded.Shield,
                    contentDescription = null,
                    tint = MotoColors.Cyan,
                    modifier = Modifier.size(18.dp)
                )
                Text(
                    text = guide.headline,
                    style = MotoTextStyles.CardHeroTitle,
                    color = MotoColors.TextPrimary
                )
            }

            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                guide.steps.forEachIndexed { idx, stepText ->
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.Top
                    ) {
                        Text(
                            text = "${idx + 1}.",
                            style = MotoTextStyles.LabelPill,
                            color = MotoColors.Emerald
                        )
                        Text(
                            text = stepText,
                            style = MotoTypography.bodyMedium,
                            color = MotoColors.TextSecondary
                        )
                    }
                }
            }

            // Primary 1-tap OEM Deep-Link Button
            Button(
                onClick = onOpenPrimary,
                modifier = Modifier
                    .fillMaxWidth()
                    .defaultMinSize(minHeight = 48.dp),
                shape = MotoShapes.medium,
                colors = ButtonDefaults.buttonColors(
                    containerColor = MotoColors.CyanContainer,
                    contentColor = MotoColors.Cyan
                ),
                border = BorderStroke(1.dp, MotoColors.Cyan.copy(alpha = 0.45f))
            ) {
                Text(text = guide.primaryActionLabel, style = MotoTypography.labelLarge)
                Spacer(modifier = Modifier.width(6.dp))
                Icon(
                    imageVector = Icons.AutoMirrored.Rounded.OpenInNew,
                    contentDescription = null,
                    modifier = Modifier.size(16.dp)
                )
            }

            if (!guide.secondaryActionLabel.isNullOrBlank()) {
                OutlinedButton(
                    onClick = onOpenSecondary,
                    modifier = Modifier
                        .fillMaxWidth()
                        .defaultMinSize(minHeight = 48.dp),
                    shape = MotoShapes.medium,
                    border = BorderStroke(1.dp, MotoColors.StrokeStrong),
                    colors = ButtonDefaults.outlinedButtonColors(
                        contentColor = MotoColors.TextPrimary
                    )
                ) {
                    Text(text = guide.secondaryActionLabel, style = MotoTypography.labelLarge)
                    Spacer(modifier = Modifier.width(6.dp))
                    Icon(
                        imageVector = Icons.AutoMirrored.Rounded.OpenInNew,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp)
                    )
                }
            }

            // OEM Pro Tip
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(MotoShapes.small)
                    .background(MotoColors.SurfaceSubtle)
                    .border(1.dp, MotoColors.StrokeSubtle, MotoShapes.small)
                    .padding(12.dp)
            ) {
                Text(
                    text = guide.proTip,
                    style = MotoTypography.bodySmall,
                    color = MotoColors.TextSecondary
                )
            }
        }
    }
}

private fun permissionIconFor(group: PermissionGroup): ImageVector = when (group) {
    PermissionGroup.MICROPHONE -> Icons.Rounded.Mic
    PermissionGroup.BLUETOOTH -> Icons.Rounded.Bluetooth
    PermissionGroup.NEARBY_WIFI_OR_LOCATION -> Icons.Rounded.Wifi
    PermissionGroup.NOTIFICATIONS -> Icons.Rounded.Notifications
    PermissionGroup.CAMERA -> Icons.Rounded.Info
}

@Preview(showBackground = true, backgroundColor = 0xFF000000, widthDp = 360, heightDp = 800)
@Composable
private fun OnboardingStep1Preview() {
    MotoHertzTheme {
        OnboardingScreenContent(
            currentStep = 0,
            callsign = "Alex",
            selectedAvatarId = 0,
            permissionsChecklist = emptyList(),
            isBatteryUnrestricted = false,
            batteryGuide = OemBatteryHelper.getSurvivalGuide(OemBatteryHelper.OemFamily.SAMSUNG_ONE_UI),
            onCallsignChange = {},
            onSelectAvatar = {},
            onRequestPermissions = {},
            onOpenPrimaryBatteryAction = {},
            onOpenSecondaryBatteryAction = {},
            onBack = {},
            onNext = {},
            onSkip = {}
        )
    }
}

@Preview(showBackground = true, backgroundColor = 0xFF000000, widthDp = 360, heightDp = 800)
@Composable
private fun OnboardingStep3Preview() {
    MotoHertzTheme {
        OnboardingScreenContent(
            currentStep = 2,
            callsign = "Alex",
            selectedAvatarId = 1,
            permissionsChecklist = emptyList(),
            isBatteryUnrestricted = false,
            batteryGuide = OemBatteryHelper.getSurvivalGuide(OemBatteryHelper.OemFamily.XIAOMI_HYPEROS),
            onCallsignChange = {},
            onSelectAvatar = {},
            onRequestPermissions = {},
            onOpenPrimaryBatteryAction = {},
            onOpenSecondaryBatteryAction = {},
            onBack = {},
            onNext = {},
            onSkip = {}
        )
    }
}
