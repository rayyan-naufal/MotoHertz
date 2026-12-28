package com.motohertz.intercom.ui

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.graphics.Color
import android.os.Bundle
import android.os.IBinder
import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import com.motohertz.intercom.R
import com.motohertz.intercom.core.QrPayloadCodec
import com.motohertz.intercom.service.IntercomController
import com.motohertz.intercom.service.IntercomService
import com.motohertz.intercom.ui.navigation.MotoHertzApp
import com.motohertz.intercom.ui.navigation.SnackbarNotice
import com.motohertz.intercom.ui.theme.MotoColors
import com.motohertz.intercom.ui.theme.MotoHertzTheme
import com.motohertz.intercom.ui.theme.MotoShapes
import com.motohertz.intercom.ui.theme.MotoTypography
import kotlinx.coroutines.delay
import java.util.concurrent.atomic.AtomicLong

/**
 * Single-Activity Jetpack Compose host for MotoHertz v1.0.0.
 *
 * Responsibilities:
 * - Pure `#000000` OLED edge-to-edge system chrome.
 * - Passive `BIND_AUTO_CREATE` binding to [IntercomService] (never promotes to FGS until a room
 *   or Solo Mic Loopback starts, and never stops an active room when the Activity closes).
 * - Hardware Volume Down PTT hold / Mute toggle interception (preserving Volume Up for audio).
 * - Deferred Camera permission + ZXing QR Scanner (`ScanContract`).
 * - Core runtime permission launcher (`PermissionHelper.missingPermissions`).
 * - Deep link parsing for `motohertz://v2?...` and `motohertz://join?...`.
 */
class MainActivity : ComponentActivity() {

    private var serviceBound: Boolean = false
    private var volumeDownConsumed: Boolean = false
    private val noticeCounter = AtomicLong(0L)

    private val boundControllerState = mutableStateOf<IntercomController?>(null)
    private val pendingDeepLinkState = mutableStateOf<QrPayloadCodec.JoinPayload?>(null)
    private val snackbarNoticeState = mutableStateOf<SnackbarNotice?>(null)
    private var deferredPayloadAfterPermission: QrPayloadCodec.JoinPayload? = null

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            val binder = service as? IntercomService.LocalBinder
            boundControllerState.value = binder?.getController()
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            serviceBound = false
            boundControllerState.value = null
            if (!isFinishing && !isDestroyed) {
                bindIntercomService()
            }
        }

        override fun onBindingDied(name: ComponentName?) {
            boundControllerState.value = null
            if (!isFinishing && !isDestroyed) {
                rebindIntercomService()
            }
        }

        override fun onNullBinding(name: ComponentName?) {
            boundControllerState.value = null
            if (!isFinishing && !isDestroyed) {
                rebindIntercomService()
            }
        }
    }

    private val corePermissionsLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        if (PermissionHelper.hasRecordAudio(this)) {
            val deferred = deferredPayloadAfterPermission
            if (deferred != null) {
                deferredPayloadAfterPermission = null
                pendingDeepLinkState.value = deferred
            } else if (PermissionHelper.missingPermissions(this).isEmpty()) {
                postSnackbar("Riding permissions granted.")
            }
        } else {
            deferredPayloadAfterPermission = null
            postSnackbar(getString(R.string.toast_permissions_required))
        }
    }

    private val cameraPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            launchQrScanner()
        } else {
            postSnackbar(getString(R.string.toast_camera_perm_needed))
        }
    }

    private val qrScanLauncher = registerForActivityResult(ScanContract()) { result ->
        val contents = result.contents ?: return@registerForActivityResult
        handleScannedQr(contents)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(Color.TRANSPARENT)
        )
        super.onCreate(savedInstanceState)

        if (savedInstanceState == null) {
            handleDeepLinkIntent(intent)
        }

        bindIntercomService()

        setContent {
            val flowController by IntercomService.controllerFlow.collectAsStateWithLifecycle()
            val controller = boundControllerState.value ?: flowController
            val pendingDeepLink by pendingDeepLinkState
            val snackbarNotice by snackbarNoticeState

            if (controller != null) {
                MotoHertzApp(
                    controller = controller,
                    pendingDeepLink = pendingDeepLink,
                    onConsumeDeepLink = {
                        val payload = pendingDeepLinkState.value
                        pendingDeepLinkState.value = null
                        if (payload != null && !PermissionHelper.hasRecordAudio(this)) {
                            deferredPayloadAfterPermission = payload
                        }
                    },
                    onRequestQrScan = ::requestQrScan,
                    onRequestCorePermissions = ::requestCorePermissions,
                    snackbarNotice = snackbarNotice,
                    onConsumeSnackbarNotice = { snackbarNoticeState.value = null }
                )
            } else {
                // Pure #000000 OLED splash fallback during the brief millisecond before service bind,
                // escalating to a retry prompt if binding is delayed or blocked.
                var showRetry by remember { mutableStateOf(false) }
                LaunchedEffect(Unit) {
                    delay(1500L)
                    showRetry = true
                }
                MotoHertzTheme {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .background(MotoColors.Canvas),
                        contentAlignment = Alignment.Center
                    ) {
                        if (showRetry) {
                            Column(
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.Center,
                                modifier = Modifier.padding(24.dp)
                            ) {
                                Text(
                                    text = "Connecting to MotoHertz service…",
                                    style = MotoTypography.bodyMedium,
                                    color = MotoColors.TextSecondary
                                )
                                Spacer(modifier = Modifier.height(14.dp))
                                Button(
                                    onClick = { rebindIntercomService() },
                                    shape = MotoShapes.medium,
                                    colors = ButtonDefaults.buttonColors(
                                        containerColor = MotoColors.Emerald,
                                        contentColor = MotoColors.EmeraldOnPrimary
                                    )
                                ) {
                                    Text(text = "Retry", style = MotoTypography.labelLarge)
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        if (!serviceBound) {
            bindIntercomService()
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleDeepLinkIntent(intent)
    }

    override fun onStop() {
        super.onStop()
        // Never leave PTT latched if the screen turns off or focus leaves while holding Vol Down
        if (volumeDownConsumed) {
            volumeDownConsumed = false
            activeController()?.handleVolumeDownKey(isDown = false)
        }
    }

    override fun onDestroy() {
        if (serviceBound) {
            runCatching { unbindService(serviceConnection) }
            serviceBound = false
        }
        boundControllerState.value = null
        super.onDestroy()
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) {
            val controller = activeController()
            if (controller != null &&
                controller.roomState.value.isSessionActive &&
                controller.config.value.volumeKeyControlEnabled
            ) {
                if ((event?.repeatCount ?: 0) > 0) {
                    // Swallow hardware key repeats so PTT doesn't stutter or bounce Mute
                    return true
                }
                val handled = controller.handleVolumeDownKey(isDown = true)
                if (handled) {
                    volumeDownConsumed = true
                    return true
                }
            }
        }
        // Preserve Volume Up (and Volume Down outside active rooms) for normal highway audio volume
        return super.onKeyDown(keyCode, event)
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) {
            val controller = activeController()
            if (volumeDownConsumed ||
                (controller != null &&
                    controller.roomState.value.isSessionActive &&
                    controller.config.value.volumeKeyControlEnabled)
            ) {
                volumeDownConsumed = false
                if (controller?.handleVolumeDownKey(isDown = false) == true) {
                    return true
                }
            }
        }
        return super.onKeyUp(keyCode, event)
    }

    private fun activeController(): IntercomController? {
        return boundControllerState.value ?: IntercomService.controllerFlow.value
    }

    private fun bindIntercomService() {
        if (serviceBound) return
        val serviceIntent = Intent(this, IntercomService::class.java)
        serviceBound = runCatching {
            bindService(serviceIntent, serviceConnection, Context.BIND_AUTO_CREATE)
        }.getOrDefault(false)
    }

    private fun rebindIntercomService() {
        if (serviceBound) {
            runCatching { unbindService(serviceConnection) }
            serviceBound = false
        }
        bindIntercomService()
    }

    private fun requestCorePermissions() {
        val missing = PermissionHelper.missingPermissions(this)
        if (missing.isNotEmpty()) {
            runCatching { corePermissionsLauncher.launch(missing) }
                .onFailure { postSnackbar(getString(R.string.toast_permissions_required)) }
        } else {
            postSnackbar("All core riding permissions are already granted.")
        }
    }

    private fun requestQrScan() {
        if (PermissionHelper.hasCamera(this)) {
            launchQrScanner()
        } else {
            runCatching { cameraPermissionLauncher.launch(Manifest.permission.CAMERA) }
                .onFailure { postSnackbar(getString(R.string.toast_camera_perm_needed)) }
        }
    }

    private fun launchQrScanner() {
        val options = ScanOptions().apply {
            setDesiredBarcodeFormats(ScanOptions.QR_CODE)
            setPrompt(getString(R.string.qr_scan_prompt))
            setBeepEnabled(true)
            setOrientationLocked(true)
            setBarcodeImageEnabled(false)
        }
        runCatching { qrScanLauncher.launch(options) }
            .onFailure { postSnackbar("Unable to open QR scanner on this device.") }
    }

    private fun handleScannedQr(raw: String) {
        val payload = QrPayloadCodec.decode(raw)
        if (payload == null) {
            postSnackbar(getString(R.string.qr_scan_invalid))
            return
        }
        pendingDeepLinkState.value = payload
    }

    private fun handleDeepLinkIntent(intent: Intent?) {
        val rawUri = intent?.dataString ?: return
        if (!rawUri.startsWith("${QrPayloadCodec.SCHEME}://", ignoreCase = true)) return
        val payload = QrPayloadCodec.decode(rawUri)
        if (payload != null) {
            pendingDeepLinkState.value = payload
        } else {
            postSnackbar(getString(R.string.qr_scan_invalid))
        }
    }

    private fun postSnackbar(message: String) {
        snackbarNoticeState.value = SnackbarNotice(
            id = noticeCounter.incrementAndGet(),
            message = message
        )
    }
}
