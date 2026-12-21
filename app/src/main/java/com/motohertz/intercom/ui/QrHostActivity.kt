package com.motohertz.intercom.ui

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.Context
import android.os.Build
import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.ImageView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.google.zxing.BarcodeFormat
import com.journeyapps.barcodescanner.BarcodeEncoder
import com.motohertz.intercom.R
import com.motohertz.intercom.core.QrPayloadCodec
import com.motohertz.intercom.data.AppPrefs

/**
 * Displays a high-contrast offline QR code containing the Host's room PIN, Bluetooth MAC
 * (when permitted/accessible), and device name so the Client phone can join in one scan.
 */
class QrHostActivity : AppCompatActivity() {

    @SuppressLint("MissingPermission", "HardwareIds")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_qr_host)

        val root: View = findViewById(R.id.qrHostRoot)
        val baseLeft = root.paddingLeft
        val baseTop = root.paddingTop
        val baseRight = root.paddingRight
        val baseBottom = root.paddingBottom
        val mask = WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val bars = insets.getInsets(mask)
            v.setPadding(
                baseLeft + bars.left,
                baseTop + bars.top,
                baseRight + bars.right,
                baseBottom + bars.bottom
            )
            insets
        }

        val prefs = AppPrefs(this)
        val pin = prefs.roomPin
        val hostName = Build.MODEL.orEmpty().take(32)
        val btMac = readLocalBluetoothAddress()

        val payload = QrPayloadCodec.encode(
            pin = pin,
            btAddress = btMac,
            hostName = hostName
        )

        val ivQr: ImageView = findViewById(R.id.ivQrCode)
        val tvPin: TextView = findViewById(R.id.tvQrPinInfo)
        val tvBt: TextView = findViewById(R.id.tvQrBtInfo)
        val btnClose: Button = findViewById(R.id.btnQrClose)

        runCatching {
            val encoder = BarcodeEncoder()
            val bitmap = encoder.encodeBitmap(payload, BarcodeFormat.QR_CODE, QR_SIZE_PX, QR_SIZE_PX)
            ivQr.setImageBitmap(bitmap)
        }

        tvPin.text = getString(R.string.qr_host_pin_format, pin)
        tvBt.text = if (btMac.isNotEmpty() && QrPayloadCodec.isValidMacAddress(btMac)) {
            getString(R.string.qr_host_bt_format, hostName.ifBlank { "Host" }, btMac)
        } else {
            getString(R.string.qr_host_bt_pin_only)
        }

        btnClose.setOnClickListener { finish() }
    }

    @SuppressLint("MissingPermission", "HardwareIds")
    private fun readLocalBluetoothAddress(): String {
        if (!PermissionHelper.hasBluetoothConnect(this)) return ""
        val adapter: BluetoothAdapter =
            (getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter ?: return ""
        val addr = runCatching { adapter.address }.getOrNull().orEmpty().trim().uppercase()
        // Android 6+ often returns placeholder 02:00:00:00:00:00 to non-system apps
        if (addr.isEmpty() || addr == PLACEHOLDER_MAC) return ""
        return if (QrPayloadCodec.isValidMacAddress(addr)) addr else ""
    }

    companion object {
        private const val QR_SIZE_PX = 768
        private const val PLACEHOLDER_MAC = "02:00:00:00:00:00"
    }
}
