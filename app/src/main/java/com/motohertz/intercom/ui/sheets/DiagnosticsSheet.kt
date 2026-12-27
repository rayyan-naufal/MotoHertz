package com.motohertz.intercom.ui.sheets

import android.content.ClipData
import android.content.ClipboardManager
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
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
import androidx.compose.material.icons.rounded.BatteryChargingFull
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Thermostat
import androidx.compose.material.icons.rounded.Wifi
import androidx.compose.material3.BottomSheetDefaults
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.motohertz.intercom.domain.DiagnosticCode
import com.motohertz.intercom.domain.DiagnosticEvent
import com.motohertz.intercom.domain.DiagnosticSeverity
import com.motohertz.intercom.domain.Participant
import com.motohertz.intercom.domain.QuickFixAction
import com.motohertz.intercom.domain.RoomUiState
import com.motohertz.intercom.domain.SessionPhase
import com.motohertz.intercom.domain.ThermalTier
import com.motohertz.intercom.domain.TransportHealth
import com.motohertz.intercom.service.IntercomController
import com.motohertz.intercom.transport.TransportId
import com.motohertz.intercom.transport.TransportState
import com.motohertz.intercom.ui.OemBatteryHelper
import com.motohertz.intercom.ui.components.MotoCard
import com.motohertz.intercom.ui.components.MotoSectionHeader
import com.motohertz.intercom.ui.components.QuickFixBanner
import com.motohertz.intercom.ui.components.SignalQualityBars
import com.motohertz.intercom.ui.theme.MotoColors
import com.motohertz.intercom.ui.theme.MotoHertzTheme
import com.motohertz.intercom.ui.theme.MotoRadii
import com.motohertz.intercom.ui.theme.MotoShapes
import com.motohertz.intercom.ui.theme.MotoSpacing
import com.motohertz.intercom.ui.theme.MotoTextStyles
import com.motohertz.intercom.ui.theme.tabular
import kotlinx.coroutines.delay
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Collapsible Connection Diagnostics Timeline & 1-Tap Quick-Fix ModalBottomSheet.
 *
 * Keeps raw RTT, temperatures, transport failover history, and remediation buttons neatly
 * accessible from the Active Room Health Pill or Settings without cluttering the cockpit.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DiagnosticsSheet(
    controller: IntercomController,
    onDismiss: () -> Unit,
    onRequestPermissions: () -> Unit = {},
    onOpenSettings: () -> Unit = {}
) {
    val context = LocalContext.current
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val roomState by controller.roomState.collectAsStateWithLifecycle()
    val diagnostics by controller.diagnostics.collectAsStateWithLifecycle()

    var batteryUnrestricted by remember {
        mutableStateOf(OemBatteryHelper.isIgnoringBatteryOptimizations(context))
    }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        batteryUnrestricted = OemBatteryHelper.isIgnoringBatteryOptimizations(context)
    }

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
        DiagnosticsSheetContent(
            roomState = roomState,
            diagnostics = diagnostics,
            batteryUnrestricted = batteryUnrestricted,
            onExecuteQuickFix = { action ->
                QuickFixExecutor.execute(
                    context = context,
                    action = action,
                    controller = controller,
                    onRequestPermissions = onRequestPermissions,
                    onOpenSettings = {
                        onDismiss()
                        onOpenSettings()
                    }
                )
            },
            onRetryConnection = controller::retryConnection,
            onCopyFullLog = {
                val report = controller.exportDiagnosticsText()
                val clipboard = context.getSystemService(ClipboardManager::class.java)
                clipboard?.setPrimaryClip(ClipData.newPlainText("MotoHertz Diagnostics", report))
            }
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun DiagnosticsSheetContent(
    roomState: RoomUiState,
    diagnostics: List<DiagnosticEvent>,
    batteryUnrestricted: Boolean,
    onExecuteQuickFix: (QuickFixAction) -> Unit,
    onRetryConnection: () -> Unit,
    onCopyFullLog: () -> Unit,
    modifier: Modifier = Modifier
) {
    var logCopied by remember { mutableStateOf(false) }
    LaunchedEffect(logCopied) {
        if (logCopied) {
            delay(2000L)
            logCopied = false
        }
    }

    val reverseTimeline = remember(diagnostics) {
        diagnostics.asReversed().take(30)
    }
    val remotePeers = remember(roomState.participants) {
        roomState.participants.filter { !it.isSelf }
    }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = MotoSpacing.ScreenHorizontal)
            .navigationBarsPadding()
            .padding(bottom = 20.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        // Header Row
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                text = "Connection Diagnostics",
                style = MotoTextStyles.SheetTitle,
                color = MotoColors.TextPrimary
            )
            HealthStatusChip(health = roomState.transportHealth)
        }

        // Section 1: Active 1-Tap Quick-Fix Panel
        if (roomState.quickFixes.isNotEmpty()) {
            MotoSectionHeader(
                title = "Recommended Quick Fixes",
                trailingText = "${roomState.quickFixes.size} action${if (roomState.quickFixes.size == 1) "" else "s"}"
            )
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                roomState.quickFixes.forEach { action ->
                    val matchingEvent = reverseTimeline.firstOrNull { it.quickFix == action }
                    QuickFixBanner(
                        action = action,
                        title = QuickFixExecutor.titleFor(action),
                        subtitle = matchingEvent?.message?.takeIf { it.isNotBlank() }
                            ?: QuickFixExecutor.subtitleFor(action),
                        onFix = { onExecuteQuickFix(action) }
                    )
                }
            }
        }

        // Section 2: Live Radio, Thermal & Battery Summary Pills
        MotoSectionHeader(title = "Live System Health")

        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            val transportName = roomState.activeTransport?.label ?: "No Active Link"
            val rttSuffix = roomState.rttMs?.takeIf { it >= 0 }?.let { " • ${it}ms" }.orEmpty()
            DiagnosticSummaryPill(
                icon = Icons.Rounded.Wifi,
                label = "$transportName$rttSuffix",
                accent = when (roomState.transportHealth) {
                    TransportHealth.OPTIMAL -> MotoColors.Emerald
                    TransportHealth.DEGRADED, TransportHealth.RECONNECTING -> MotoColors.Amber
                    TransportHealth.ERROR -> MotoColors.Crimson
                    TransportHealth.IDLE -> MotoColors.TextSecondary
                }
            )

            val tempLabel = roomState.localTempC?.let {
                String.format(Locale.US, "%.1f°C • %s", it, roomState.thermalTier.label)
            } ?: "Thermal • ${roomState.thermalTier.label}"
            DiagnosticSummaryPill(
                icon = Icons.Rounded.Thermostat,
                label = tempLabel,
                accent = when (roomState.thermalTier) {
                    ThermalTier.NORMAL -> MotoColors.Cyan
                    ThermalTier.WARM -> MotoColors.Amber
                    ThermalTier.ECO -> MotoColors.Crimson
                }
            )

            DiagnosticSummaryPill(
                icon = Icons.Rounded.BatteryChargingFull,
                label = if (batteryUnrestricted) "Battery: Unrestricted" else "Battery: Restricted",
                accent = if (batteryUnrestricted) MotoColors.Emerald else MotoColors.Amber,
                onClick = if (!batteryUnrestricted) {
                    { onExecuteQuickFix(QuickFixAction.FIX_BATTERY_OPTIMIZATION) }
                } else {
                    null
                }
            )
        }

        // Per-Peer RTT & Battery Breakdown (when riders are connected)
        if (remotePeers.isNotEmpty()) {
            MotoCard(
                containerColor = MotoColors.SurfaceCard,
                contentPadding = PaddingValues(12.dp)
            ) {
                Text(
                    text = "CONNECTED RIDERS (${remotePeers.size})",
                    style = MotoTextStyles.SectionOverline,
                    color = MotoColors.TextDim
                )
                Spacer(modifier = Modifier.height(8.dp))
                remotePeers.forEachIndexed { index, peer ->
                    if (index > 0) {
                        HorizontalDivider(
                            color = MotoColors.StrokeSubtle,
                            modifier = Modifier.padding(vertical = 8.dp)
                        )
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = peer.displayName,
                                style = MotoTextStyles.LabelPill,
                                color = MotoColors.TextPrimary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            val peerMeta = buildList {
                                peer.activeTransport?.let { add(it.label) }
                                peer.batteryPct?.let { add("Bat $it%") }
                                peer.tempCelsius?.takeIf { it >= ThermalTier.WARM_ENTER_C }?.let {
                                    add(String.format(Locale.US, "%.0f°C", it))
                                }
                            }.joinToString(" • ")
                            if (peerMeta.isNotEmpty()) {
                                Text(
                                    text = peerMeta,
                                    style = MotoTextStyles.MicroCaption.tabular(),
                                    color = MotoColors.TextSecondary
                                )
                            }
                        }
                        SignalQualityBars(
                            quality = peer.signalQuality,
                            rttMs = peer.rttMs,
                            showRttLabel = true
                        )
                    }
                }
            }
        }

        // Section 3: Retry Connection & Copy Full Log Actions
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            OutlinedButton(
                onClick = onRetryConnection,
                enabled = roomState.isSessionActive,
                modifier = Modifier
                    .weight(1f)
                    .height(48.dp),
                shape = MotoShapes.small,
                border = BorderStroke(
                    width = 1.dp,
                    color = if (roomState.isSessionActive) MotoColors.Cyan.copy(alpha = 0.60f) else MotoColors.StrokeSubtle
                ),
                colors = ButtonDefaults.outlinedButtonColors(
                    containerColor = if (roomState.isSessionActive) MotoColors.CyanContainer else MotoColors.SurfaceCard,
                    contentColor = MotoColors.Cyan,
                    disabledContentColor = MotoColors.TextDim
                )
            ) {
                Icon(
                    imageVector = Icons.Rounded.Refresh,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp)
                )
                Spacer(modifier = Modifier.width(6.dp))
                Text(
                    text = "Retry Connection",
                    style = MotoTextStyles.LabelPill,
                    maxLines = 1
                )
            }

            OutlinedButton(
                onClick = {
                    onCopyFullLog()
                    logCopied = true
                },
                modifier = Modifier
                    .weight(1f)
                    .height(48.dp),
                shape = MotoShapes.small,
                border = BorderStroke(
                    width = 1.dp,
                    color = if (logCopied) MotoColors.Emerald else MotoColors.StrokeStrong
                ),
                colors = ButtonDefaults.outlinedButtonColors(
                    containerColor = if (logCopied) MotoColors.EmeraldContainer else MotoColors.SurfaceCard,
                    contentColor = if (logCopied) MotoColors.Emerald else MotoColors.TextPrimary
                )
            ) {
                Icon(
                    imageVector = if (logCopied) Icons.Rounded.Check else Icons.Rounded.ContentCopy,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp)
                )
                Spacer(modifier = Modifier.width(6.dp))
                Text(
                    text = if (logCopied) "Log Copied" else "Copy Full Log",
                    style = MotoTextStyles.LabelPill,
                    maxLines = 1
                )
            }
        }

        // Section 4: Reverse-Chronological Diagnostic Timeline
        MotoSectionHeader(
            title = "Event Timeline",
            trailingText = "${reverseTimeline.size} recent"
        )

        MotoCard(
            containerColor = MotoColors.SurfaceCard,
            contentPadding = PaddingValues(12.dp)
        ) {
            if (reverseTimeline.isEmpty()) {
                Text(
                    text = "No connection events recorded yet.",
                    style = MotoTextStyles.MicroCaption,
                    color = MotoColors.TextDim,
                    modifier = Modifier.padding(vertical = 8.dp)
                )
            } else {
                reverseTimeline.forEachIndexed { index, event ->
                    if (index > 0) {
                        HorizontalDivider(
                            color = MotoColors.StrokeSubtle,
                            modifier = Modifier.padding(vertical = 8.dp)
                        )
                    }
                    DiagnosticEventRow(
                        event = event,
                        onExecuteQuickFix = onExecuteQuickFix
                    )
                }
            }
        }
    }
}

@Composable
private fun HealthStatusChip(health: TransportHealth) {
    val accent = when (health) {
        TransportHealth.OPTIMAL -> MotoColors.Emerald
        TransportHealth.DEGRADED, TransportHealth.RECONNECTING -> MotoColors.Amber
        TransportHealth.ERROR -> MotoColors.Crimson
        TransportHealth.IDLE -> MotoColors.TextSecondary
    }
    Surface(
        shape = MotoRadii.PillShape,
        color = accent.copy(alpha = 0.14f),
        border = BorderStroke(1.dp, accent.copy(alpha = 0.45f))
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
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
                text = health.label,
                style = MotoTextStyles.LabelPill,
                color = accent
            )
        }
    }
}

@Composable
private fun DiagnosticSummaryPill(
    icon: ImageVector,
    label: String,
    accent: Color,
    onClick: (() -> Unit)? = null
) {
    val pillContent: @Composable () -> Unit = {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = accent,
                modifier = Modifier.size(14.dp)
            )
            Text(
                text = label,
                style = MotoTextStyles.MicroCaption.tabular(),
                color = MotoColors.TextPrimary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }

    if (onClick != null) {
        Surface(
            onClick = onClick,
            shape = MotoRadii.PillShape,
            color = MotoColors.SurfaceCard,
            border = BorderStroke(1.dp, accent.copy(alpha = 0.45f))
        ) {
            pillContent()
        }
    } else {
        Surface(
            shape = MotoRadii.PillShape,
            color = MotoColors.SurfaceCard,
            border = BorderStroke(1.dp, accent.copy(alpha = 0.35f))
        ) {
            pillContent()
        }
    }
}

@Composable
private fun DiagnosticEventRow(
    event: DiagnosticEvent,
    onExecuteQuickFix: (QuickFixAction) -> Unit
) {
    val dotColor = when (event.severity) {
        DiagnosticSeverity.INFO -> MotoColors.Cyan
        DiagnosticSeverity.WARNING -> MotoColors.Amber
        DiagnosticSeverity.ERROR -> MotoColors.Crimson
    }
    val formattedTime = remember(event.timestampMs) {
        formatDiagnosticTimestamp(event.timestampMs)
    }

    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.Top,
        horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Box(
            modifier = Modifier
                .padding(top = 5.dp)
                .size(8.dp)
                .clip(CircleShape)
                .background(dotColor)
        )

        Column(modifier = Modifier.weight(1f)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    text = formattedTime,
                    style = MotoTextStyles.MicroCaption.tabular(),
                    color = MotoColors.TextDim
                )
                event.transport?.let { transport ->
                    Text(
                        text = transport.label,
                        style = MotoTextStyles.MicroCaption,
                        color = MotoColors.Cyan
                    )
                }
            }
            Spacer(modifier = Modifier.height(2.dp))
            Text(
                text = event.message,
                style = MotoTextStyles.LabelPill,
                color = MotoColors.TextPrimary
            )
            event.quickFix?.let { fix ->
                TextButton(
                    onClick = { onExecuteQuickFix(fix) },
                    contentPadding = PaddingValues(horizontal = 0.dp, vertical = 2.dp),
                    modifier = Modifier.defaultMinSize(minHeight = 32.dp)
                ) {
                    Text(
                        text = "${fix.buttonLabel} →",
                        style = MotoTextStyles.MicroCaption,
                        color = MotoColors.Amber
                    )
                }
            }
        }
    }
}

private fun formatDiagnosticTimestamp(timestampMs: Long): String {
    return if (timestampMs > 1_000_000_000_000L) {
        SimpleDateFormat("HH:mm:ss", Locale.US).format(Date(timestampMs))
    } else {
        "${timestampMs}ms"
    }
}

@Preview(showBackground = true, backgroundColor = 0xFF10141B, widthDp = 360)
@Composable
private fun DiagnosticsSheetPreview() {
    val now = 1_735_300_000_000L
    MotoHertzTheme {
        Box(
            modifier = Modifier
                .background(MotoColors.SurfaceSheet)
                .padding(top = 16.dp)
        ) {
            DiagnosticsSheetContent(
                roomState = RoomUiState(
                    phase = SessionPhase.ACTIVE,
                    activeTransport = TransportId.WIFI_DIRECT,
                    transportState = TransportState.CONNECTED,
                    transportHealth = TransportHealth.OPTIMAL,
                    rttMs = 18,
                    localTempC = 36.4f,
                    thermalTier = ThermalTier.NORMAL,
                    participants = listOf(
                        Participant(peerId = 1, displayName = "Alex", isSelf = true),
                        Participant(
                            peerId = 2,
                            displayName = "Sarah",
                            rttMs = 18,
                            batteryPct = 82,
                            activeTransport = TransportId.WIFI_DIRECT
                        )
                    ),
                    quickFixes = listOf(QuickFixAction.FIX_BATTERY_OPTIMIZATION)
                ),
                diagnostics = listOf(
                    DiagnosticEvent(
                        timestampMs = now - 15_000L,
                        severity = DiagnosticSeverity.WARNING,
                        transport = TransportId.WIFI_DIRECT,
                        code = DiagnosticCode.P2P_5GHZ_FALLBACK_AUTO,
                        message = "5 GHz P2P channel busy — switched to 2.4 GHz band automatically."
                    ),
                    DiagnosticEvent(
                        timestampMs = now - 4_000L,
                        severity = DiagnosticSeverity.INFO,
                        transport = TransportId.WIFI_DIRECT,
                        code = DiagnosticCode.UPGRADE_PROMOTED,
                        message = "Connected to Sarah over Wi-Fi Direct (18 ms RTT)."
                    )
                ),
                batteryUnrestricted = false,
                onExecuteQuickFix = {},
                onRetryConnection = {},
                onCopyFullLog = {}
            )
        }
    }
}
