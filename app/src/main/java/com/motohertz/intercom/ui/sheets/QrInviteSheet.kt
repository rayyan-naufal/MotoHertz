package com.motohertz.intercom.ui.sheets

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material3.BottomSheetDefaults
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.motohertz.intercom.core.PacketProtocol
import com.motohertz.intercom.core.QrPayloadCodec
import com.motohertz.intercom.service.IntercomController
import com.motohertz.intercom.ui.components.QrCodeCard
import com.motohertz.intercom.ui.theme.MotoColors
import com.motohertz.intercom.ui.theme.MotoHertzTheme
import com.motohertz.intercom.ui.theme.MotoRadii
import com.motohertz.intercom.ui.theme.MotoShapes
import com.motohertz.intercom.ui.theme.MotoSpacing
import com.motohertz.intercom.ui.theme.MotoTextStyles
import com.motohertz.intercom.ui.theme.tabular
import kotlinx.coroutines.delay

/**
 * Room QR Invite ModalBottomSheet overlaying the Active Room so the Host can watch
 * the live rider count increment while riders scan `motohertz://v2?...`.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun QrInviteSheet(
    controller: IntercomController,
    onDismiss: () -> Unit
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val roomState by controller.roomState.collectAsStateWithLifecycle()
    val config by controller.config.collectAsStateWithLifecycle()

    val effectiveRoomName = roomState.roomName.ifBlank { "${config.riderCallsign}'s Ride" }
    val effectivePayload = remember(
        roomState.activeQrPayload,
        roomState.roomPin,
        effectiveRoomName,
        config.riderCallsign
    ) {
        roomState.activeQrPayload?.takeIf { it.isNotBlank() } ?: QrPayloadCodec.encode(
            pin = roomState.roomPin,
            roomName = effectiveRoomName,
            hostName = config.riderCallsign
        )
    }
    val readinessSummary = remember(effectivePayload) {
        buildTransportReadinessSummary(effectivePayload)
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
        QrInviteSheetContent(
            payload = effectivePayload,
            roomPin = roomState.roomPin,
            roomName = effectiveRoomName,
            riderCount = roomState.totalRiderCount.coerceAtLeast(1),
            maxRiders = PacketProtocol.MAX_ROOM_PEERS,
            transportReadiness = readinessSummary
        )
    }
}

@Composable
fun QrInviteSheetContent(
    payload: String,
    roomPin: String,
    roomName: String,
    riderCount: Int,
    maxRiders: Int,
    transportReadiness: String,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    var pinCopied by remember { mutableStateOf(false) }

    LaunchedEffect(pinCopied) {
        if (pinCopied) {
            delay(2000L)
            pinCopied = false
        }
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
        // Header with live rider count badge
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                text = "Invite Riders",
                style = MotoTextStyles.SheetTitle,
                color = MotoColors.TextPrimary
            )
            Surface(
                shape = MotoRadii.PillShape,
                color = MotoColors.EmeraldContainer,
                border = BorderStroke(1.dp, MotoColors.Emerald.copy(alpha = 0.45f))
            ) {
                Text(
                    text = "$riderCount / $maxRiders Riders",
                    style = MotoTextStyles.LabelPill.tabular(),
                    color = MotoColors.Emerald,
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
                )
            }
        }

        // High-contrast QR Code & oversized tabular PIN
        QrCodeCard(
            payload = payload,
            roomPin = roomPin,
            roomName = roomName,
            subtitle = transportReadiness,
            showActions = false
        )

        // Explicit Copy PIN + Share Deep Link Actions
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            OutlinedButton(
                onClick = {
                    val clipboard = context.getSystemService(ClipboardManager::class.java)
                    clipboard?.setPrimaryClip(ClipData.newPlainText("MotoHertz Room PIN", roomPin))
                    pinCopied = true
                },
                modifier = Modifier
                    .weight(1f)
                    .height(50.dp),
                shape = MotoShapes.small,
                border = BorderStroke(
                    width = 1.dp,
                    color = if (pinCopied) MotoColors.Emerald else MotoColors.StrokeStrong
                ),
                colors = ButtonDefaults.outlinedButtonColors(
                    containerColor = if (pinCopied) MotoColors.EmeraldContainer else MotoColors.SurfaceCard,
                    contentColor = if (pinCopied) MotoColors.Emerald else MotoColors.TextPrimary
                )
            ) {
                Icon(
                    imageVector = if (pinCopied) Icons.Rounded.Check else Icons.Rounded.ContentCopy,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp)
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = if (pinCopied) "Copied!" else "Copy PIN",
                    style = MotoTextStyles.LabelPill
                )
            }

            Button(
                onClick = {
                    val shareText = buildString {
                        append("Join my MotoHertz intercom room")
                        if (roomName.isNotBlank()) append(": $roomName")
                        append("\nPIN: $roomPin")
                        if (payload.isNotBlank()) {
                            append("\n")
                            append(payload)
                        }
                    }
                    val sendIntent = Intent(Intent.ACTION_SEND).apply {
                        type = "text/plain"
                        putExtra(Intent.EXTRA_TEXT, shareText)
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    runCatching {
                        context.startActivity(
                            Intent.createChooser(sendIntent, "Share MotoHertz Invite")
                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        )
                    }
                },
                modifier = Modifier
                    .weight(1f)
                    .height(50.dp),
                shape = MotoShapes.small,
                colors = ButtonDefaults.buttonColors(
                    containerColor = MotoColors.Emerald,
                    contentColor = MotoColors.EmeraldOnPrimary
                )
            ) {
                Icon(
                    imageVector = Icons.Rounded.Share,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp)
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = "Share Invite Link",
                    style = MotoTextStyles.LabelPill
                )
            }
        }
    }
}

private fun buildTransportReadinessSummary(payload: String): String {
    val decoded = QrPayloadCodec.decode(payload) ?: return "Room PIN Ready"
    val readyTransports = buildList {
        if (decoded.hasLanHint) add("LAN")
        if (decoded.hasP2pCredentials) add("Wi-Fi Direct")
        if (decoded.hasBtHint) add("Bluetooth")
        if (decoded.hasInternetHint) add("Internet Relay")
    }
    return if (readyTransports.isEmpty()) {
        "Offline PIN & Nearby Radar Ready"
    } else {
        readyTransports.joinToString(" + ") + " Ready"
    }
}

@Preview(showBackground = true, backgroundColor = 0xFF10141B, widthDp = 360)
@Composable
private fun QrInviteSheetPreview() {
    MotoHertzTheme {
        Box(
            modifier = Modifier
                .background(MotoColors.SurfaceSheet)
                .padding(top = 16.dp)
        ) {
            QrInviteSheetContent(
                payload = "motohertz://v2?p=4829&r=Sunday+Ride&h=Alex&l=192.168.43.1",
                roomPin = "4829",
                roomName = "Sunday Ride",
                riderCount = 2,
                maxRiders = 6,
                transportReadiness = "LAN + Wi-Fi Direct Ready"
            )
        }
    }
}
