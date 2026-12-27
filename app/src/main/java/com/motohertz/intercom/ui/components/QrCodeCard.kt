package com.motohertz.intercom.ui.components

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color as AndroidColor
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedButton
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
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
import com.motohertz.intercom.ui.theme.MotoColors
import com.motohertz.intercom.ui.theme.MotoHertzTheme
import com.motohertz.intercom.ui.theme.MotoRadii
import com.motohertz.intercom.ui.theme.MotoShapes
import com.motohertz.intercom.ui.theme.MotoTextStyles
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * High-contrast offline Room QR card with pure white quiet zone, oversized tabular Room PIN,
 * and Copy / Share invite actions.
 *
 * Generates the ZXing QR [Bitmap] off the main thread (`Dispatchers.Default`) keyed by
 * [payload], and renders with [FilterQuality.None] so modules stay razor-sharp in outdoor light.
 */
@Composable
fun QrCodeCard(
    payload: String,
    roomPin: String,
    modifier: Modifier = Modifier,
    roomName: String = "",
    subtitle: String = "Wi-Fi Direct + LAN Ready",
    qrSize: Dp = 224.dp,
    showActions: Boolean = true,
    onCopyPin: (() -> Unit)? = null,
    onShareInvite: (() -> Unit)? = null
) {
    val context = LocalContext.current
    var qrImage by remember(payload) { mutableStateOf<ImageBitmap?>(null) }

    LaunchedEffect(payload) {
        if (payload.isBlank()) {
            qrImage = null
            return@LaunchedEffect
        }
        val bitmap = withContext(Dispatchers.Default) {
            generateQrBitmap(payload = payload, sizePx = QR_BITMAP_PX)
        }
        qrImage = bitmap?.asImageBitmap()
    }

    val spacedPin = remember(roomPin) {
        roomPin.trim().toCharArray().joinToString(" ")
    }

    MotoCard(
        modifier = modifier.fillMaxWidth(),
        containerColor = MotoColors.SurfaceCard
    ) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            if (roomName.isNotBlank()) {
                Text(
                    text = roomName,
                    style = MotoTextStyles.CardHeroTitle,
                    color = MotoColors.TextPrimary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Spacer(modifier = Modifier.height(4.dp))
            }

            if (subtitle.isNotBlank()) {
                Text(
                    text = subtitle,
                    style = MotoTextStyles.MicroCaption,
                    color = MotoColors.Cyan,
                    textAlign = TextAlign.Center
                )
                Spacer(modifier = Modifier.height(14.dp))
            }

            // Pure white quiet-zone container for reliable scanning in sunlight or dim light
            Box(
                modifier = Modifier
                    .size(qrSize)
                    .clip(RoundedCornerShape(MotoRadii.Large))
                    .background(Color.White)
                    .padding(14.dp),
                contentAlignment = Alignment.Center
            ) {
                val image = qrImage
                if (image != null) {
                    Image(
                        bitmap = image,
                        contentDescription = "Room QR code for PIN $roomPin",
                        contentScale = ContentScale.Fit,
                        filterQuality = FilterQuality.None,
                        modifier = Modifier.size(qrSize - 28.dp)
                    )
                } else {
                    Text(
                        text = if (payload.isBlank()) "QR unavailable" else "Preparing QR…",
                        style = MotoTextStyles.MicroCaption,
                        color = MotoColors.SurfaceCard,
                        textAlign = TextAlign.Center
                    )
                }
            }

            Spacer(modifier = Modifier.height(16.dp))

            Text(
                text = "ROOM PIN",
                style = MotoTextStyles.SectionOverline,
                color = MotoColors.TextDim
            )
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = spacedPin.ifBlank { "----" },
                style = MotoTextStyles.PinDisplay,
                color = MotoColors.Emerald
            )

            if (showActions) {
                Spacer(modifier = Modifier.height(16.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    OutlinedButton(
                        onClick = {
                            if (onCopyPin != null) {
                                onCopyPin()
                            } else {
                                val clipboard = context.getSystemService(ClipboardManager::class.java)
                                val clipText = if (payload.isNotBlank()) payload else roomPin
                                clipboard?.setPrimaryClip(
                                    ClipData.newPlainText("MotoHertz Room Invite", clipText)
                                )
                            }
                        },
                        modifier = Modifier
                            .weight(1f)
                            .height(48.dp),
                        shape = MotoShapes.small,
                        border = androidx.compose.foundation.BorderStroke(
                            1.dp,
                            MotoColors.StrokeStrong
                        ),
                        colors = ButtonDefaults.outlinedButtonColors(
                            contentColor = MotoColors.TextPrimary
                        )
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.ContentCopy,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(text = "Copy", style = MotoTextStyles.LabelPill)
                    }

                    OutlinedButton(
                        onClick = {
                            if (onShareInvite != null) {
                                onShareInvite()
                            } else {
                                val shareBody = buildString {
                                    append("Join my MotoHertz intercom room")
                                    if (roomName.isNotBlank()) append(" ($roomName)")
                                    append("\nPIN: $roomPin")
                                    if (payload.isNotBlank()) append("\n$payload")
                                }
                                val sendIntent = Intent(Intent.ACTION_SEND).apply {
                                    type = "text/plain"
                                    putExtra(Intent.EXTRA_TEXT, shareBody)
                                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                }
                                runCatching {
                                    context.startActivity(
                                        Intent.createChooser(sendIntent, "Share Room Invite")
                                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                    )
                                }
                            }
                        },
                        modifier = Modifier
                            .weight(1f)
                            .height(48.dp)
                            .border(
                                width = 1.dp,
                                color = MotoColors.Emerald.copy(alpha = 0.45f),
                                shape = MotoShapes.small
                            ),
                        shape = MotoShapes.small,
                        border = null,
                        colors = ButtonDefaults.outlinedButtonColors(
                            containerColor = MotoColors.EmeraldContainer,
                            contentColor = MotoColors.Emerald
                        )
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Share,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(text = "Share Invite", style = MotoTextStyles.LabelPill)
                    }
                }
            }
        }
    }
}

private const val QR_BITMAP_PX = 512

private fun generateQrBitmap(payload: String, sizePx: Int): Bitmap? {
    return runCatching {
        val hints = mapOf(
            EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.M,
            EncodeHintType.MARGIN to 1,
            EncodeHintType.CHARACTER_SET to "UTF-8"
        )
        val matrix = QRCodeWriter().encode(payload, BarcodeFormat.QR_CODE, sizePx, sizePx, hints)
        val width = matrix.width
        val height = matrix.height
        val pixels = IntArray(width * height)
        for (y in 0 until height) {
            val rowOffset = y * width
            for (x in 0 until width) {
                pixels[rowOffset + x] = if (matrix.get(x, y)) {
                    AndroidColor.BLACK
                } else {
                    AndroidColor.WHITE
                }
            }
        }
        Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).apply {
            setPixels(pixels, 0, width, 0, 0, width, height)
        }
    }.getOrNull()
}

@Preview(showBackground = true, backgroundColor = 0xFF000000)
@Composable
private fun QrCodeCardPreview() {
    MotoHertzTheme {
        Box(
            modifier = Modifier
                .background(MotoColors.Canvas)
                .padding(16.dp)
        ) {
            QrCodeCard(
                payload = "motohertz://v2?p=4829&n=Sunday+Ride&ip=192.168.43.1",
                roomPin = "4829",
                roomName = "Sunday Ride"
            )
        }
    }
}
