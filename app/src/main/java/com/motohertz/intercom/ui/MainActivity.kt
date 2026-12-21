package com.motohertz.intercom.ui

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.widget.Button
import android.widget.ImageButton
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import com.motohertz.intercom.BuildConfig
import com.motohertz.intercom.R
import com.motohertz.intercom.audio.AudioOutputMode
import com.motohertz.intercom.core.QrPayloadCodec
import com.motohertz.intercom.core.VoxDetector
import com.motohertz.intercom.data.AppPrefs
import com.motohertz.intercom.data.MicMode
import com.motohertz.intercom.service.IntercomService
import com.motohertz.intercom.transport.TransportRole
import com.motohertz.intercom.transport.TransportState

class MainActivity : AppCompatActivity() {

    private lateinit var prefs: AppPrefs
    private val mainHandler = Handler(Looper.getMainLooper())

    private lateinit var tvVersionPill: TextView
    private lateinit var btnSettings: ImageButton
    private lateinit var tvTransportBadge: TextView
    private lateinit var tvRolePin: TextView
    private lateinit var tvStatusDetail: TextView
    private lateinit var tvTxBadge: TextView
    private lateinit var tvRxBadge: TextView
    private lateinit var tvRtt: TextView
    private lateinit var tvTemp: TextView
    private lateinit var tvAudioRoute: TextView

    private lateinit var btnModePtt: Button
    private lateinit var btnModeVox: Button
    private lateinit var btnModeOpenMic: Button
    private lateinit var pbMicLevel: ProgressBar
    private lateinit var tvMicDb: TextView
    private lateinit var btnOutputRoute: Button
    private lateinit var btnShowQr: Button
    private lateinit var btnScanQr: Button

    private lateinit var btnPtt: Button
    private lateinit var btnMute: Button
    private lateinit var btnPocketLock: Button
    private lateinit var btnStartStop: Button

    private lateinit var mainContent: View
    private lateinit var pocketLockOverlay: View
    private lateinit var btnUnlockPocket: Button
    private lateinit var pbUnlockProgress: ProgressBar

    private var currentSnapshot: IntercomService.SessionSnapshot = IntercomService.currentState
    private var screenPttHeld: Boolean = false
    private var unlockHolding: Boolean = false
    private var unlockStartMs: Long = 0L

    private val unlockProgressRunnable = object : Runnable {
        override fun run() {
            if (!unlockHolding) return
            val elapsed = System.currentTimeMillis() - unlockStartMs
            val progress = ((elapsed * 100L) / POCKET_UNLOCK_HOLD_MS).toInt().coerceIn(0, 100)
            pbUnlockProgress.progress = progress
            if (elapsed >= POCKET_UNLOCK_HOLD_MS) {
                unlockHolding = false
                setPocketLocked(false)
            } else {
                mainHandler.postDelayed(this, 30L)
            }
        }
    }

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        if (PermissionHelper.hasRecordAudio(this)) {
            IntercomService.startSession(this)
        } else {
            Toast.makeText(this, R.string.toast_permissions_required, Toast.LENGTH_LONG).show()
        }
    }

    private val cameraPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            launchQrScanner()
        } else {
            Toast.makeText(this, R.string.toast_camera_perm_needed, Toast.LENGTH_LONG).show()
        }
    }

    private val qrScanLauncher = registerForActivityResult(ScanContract()) { result ->
        val contents = result.contents ?: return@registerForActivityResult
        handleQrScanResult(contents)
    }

    private val stateListener = IntercomService.StateListener { snapshot ->
        currentSnapshot = snapshot
        render(snapshot)
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        prefs = AppPrefs(this)
        bindViews()
        applyEdgeToEdgeInsets()

        tvVersionPill.text = getString(R.string.version_pill, BuildConfig.VERSION_NAME)

        btnSettings.setOnClickListener {
            startActivity(Intent(this, SettingsActivity::class.java))
        }

        btnModePtt.setOnClickListener { IntercomService.setMicMode(this, MicMode.PTT) }
        btnModeVox.setOnClickListener { IntercomService.setMicMode(this, MicMode.VOX) }
        btnModeOpenMic.setOnClickListener { IntercomService.setMicMode(this, MicMode.OPEN_MIC) }

        btnOutputRoute.setOnClickListener { showOutputPickerDialog() }
        btnShowQr.setOnClickListener {
            startActivity(Intent(this, QrHostActivity::class.java))
        }
        btnScanQr.setOnClickListener {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA)
                == PackageManager.PERMISSION_GRANTED
            ) {
                launchQrScanner()
            } else {
                cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
            }
        }

        btnPtt.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    if (currentSnapshot.isRunning && currentSnapshot.micMode == MicMode.PTT && !currentSnapshot.isMuted) {
                        v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                        screenPttHeld = true
                        IntercomService.setPttPressed(true)
                    }
                    true
                }

                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (screenPttHeld) {
                        screenPttHeld = false
                        IntercomService.setPttPressed(false)
                    }
                    if (event.actionMasked == MotionEvent.ACTION_UP) {
                        v.performClick()
                    }
                    true
                }

                else -> false
            }
        }

        btnMute.setOnClickListener {
            if (currentSnapshot.isRunning) {
                IntercomService.toggleMute(this)
            }
        }

        btnPocketLock.setOnClickListener {
            setPocketLocked(true)
        }

        btnUnlockPocket.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    unlockHolding = true
                    unlockStartMs = System.currentTimeMillis()
                    pbUnlockProgress.progress = 0
                    mainHandler.removeCallbacks(unlockProgressRunnable)
                    mainHandler.post(unlockProgressRunnable)
                    true
                }

                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    unlockHolding = false
                    mainHandler.removeCallbacks(unlockProgressRunnable)
                    pbUnlockProgress.progress = 0
                    if (event.actionMasked == MotionEvent.ACTION_UP) {
                        v.performClick()
                    }
                    true
                }

                else -> false
            }
        }

        btnStartStop.setOnClickListener {
            if (currentSnapshot.isRunning) {
                IntercomService.stopSession(this)
            } else {
                startWithPermissionCheck()
            }
        }
    }

    override fun onStart() {
        super.onStart()
        IntercomService.reloadConfig(this)
        IntercomService.addListener(stateListener)
    }

    override fun onStop() {
        super.onStop()
        IntercomService.removeListener(stateListener)
        unlockHolding = false
        mainHandler.removeCallbacks(unlockProgressRunnable)
        if (screenPttHeld) {
            screenPttHeld = false
            IntercomService.setPttPressed(false)
        }
    }

    private fun bindViews() {
        mainContent = findViewById(R.id.mainContent)
        tvVersionPill = findViewById(R.id.tvVersionPill)
        btnSettings = findViewById(R.id.btnSettings)
        tvTransportBadge = findViewById(R.id.tvTransportBadge)
        tvRolePin = findViewById(R.id.tvRolePin)
        tvStatusDetail = findViewById(R.id.tvStatusDetail)
        tvTxBadge = findViewById(R.id.tvTxBadge)
        tvRxBadge = findViewById(R.id.tvRxBadge)
        tvRtt = findViewById(R.id.tvRtt)
        tvTemp = findViewById(R.id.tvTemp)
        tvAudioRoute = findViewById(R.id.tvAudioRoute)

        btnModePtt = findViewById(R.id.btnModePtt)
        btnModeVox = findViewById(R.id.btnModeVox)
        btnModeOpenMic = findViewById(R.id.btnModeOpenMic)
        pbMicLevel = findViewById(R.id.pbMicLevel)
        tvMicDb = findViewById(R.id.tvMicDb)
        btnOutputRoute = findViewById(R.id.btnOutputRoute)
        btnShowQr = findViewById(R.id.btnShowQr)
        btnScanQr = findViewById(R.id.btnScanQr)

        btnPtt = findViewById(R.id.btnPtt)
        btnMute = findViewById(R.id.btnMute)
        btnPocketLock = findViewById(R.id.btnPocketLock)
        btnStartStop = findViewById(R.id.btnStartStop)

        pocketLockOverlay = findViewById(R.id.pocketLockOverlay)
        btnUnlockPocket = findViewById(R.id.btnUnlockPocket)
        pbUnlockProgress = findViewById(R.id.pbUnlockProgress)
    }

    private fun applyEdgeToEdgeInsets() {
        val baseLeft = mainContent.paddingLeft
        val baseTop = mainContent.paddingTop
        val baseRight = mainContent.paddingRight
        val baseBottom = mainContent.paddingBottom

        val overlayBaseLeft = pocketLockOverlay.paddingLeft
        val overlayBaseTop = pocketLockOverlay.paddingTop
        val overlayBaseRight = pocketLockOverlay.paddingRight
        val overlayBaseBottom = pocketLockOverlay.paddingBottom

        val mask = WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
        ViewCompat.setOnApplyWindowInsetsListener(mainContent) { v, insets ->
            val bars = insets.getInsets(mask)
            v.setPadding(
                baseLeft + bars.left,
                baseTop + bars.top,
                baseRight + bars.right,
                baseBottom + bars.bottom
            )
            insets
        }
        ViewCompat.setOnApplyWindowInsetsListener(pocketLockOverlay) { v, insets ->
            val bars = insets.getInsets(mask)
            v.setPadding(
                overlayBaseLeft + bars.left,
                overlayBaseTop + bars.top,
                overlayBaseRight + bars.right,
                overlayBaseBottom + bars.bottom
            )
            insets
        }
    }

    private fun startWithPermissionCheck() {
        val missing = PermissionHelper.missingPermissions(this)
        if (missing.isEmpty()) {
            IntercomService.startSession(this)
        } else {
            permissionLauncher.launch(missing)
        }
    }

    private fun setPocketLocked(locked: Boolean) {
        pocketLockOverlay.visibility = if (locked) View.VISIBLE else View.GONE
        pbUnlockProgress.progress = 0
    }

    private fun launchQrScanner() {
        val options = ScanOptions().apply {
            setDesiredBarcodeFormats(ScanOptions.QR_CODE)
            setPrompt(getString(R.string.qr_scan_prompt))
            setBeepEnabled(true)
            setOrientationLocked(true)
            setBarcodeImageEnabled(false)
        }
        qrScanLauncher.launch(options)
    }

    private fun handleQrScanResult(raw: String) {
        val parsed = QrPayloadCodec.decode(raw)
        if (parsed == null) {
            Toast.makeText(this, R.string.qr_scan_invalid, Toast.LENGTH_LONG).show()
            return
        }
        prefs.role = TransportRole.CLIENT
        prefs.roomPin = parsed.pin
        if (parsed.btAddress.isNotEmpty()) {
            prefs.btPeerAddress = parsed.btAddress
            prefs.btPeerName = parsed.hostName.ifBlank { parsed.btAddress }
        }
        IntercomService.reloadConfig(this)

        val msg = if (parsed.hostName.isNotEmpty()) {
            getString(R.string.qr_scan_success_with_host, parsed.hostName, parsed.pin)
        } else {
            getString(R.string.qr_scan_success, parsed.pin)
        }
        Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
        startWithPermissionCheck()
    }

    private fun showOutputPickerDialog() {
        val modes = AudioOutputMode.entries
        val labels = modes.map { it.label }.toTypedArray()
        val checked = modes.indexOf(currentSnapshot.audioOutputMode).coerceAtLeast(0)
        AlertDialog.Builder(this)
            .setTitle(R.string.label_audio_output)
            .setSingleChoiceItems(labels, checked) { dialog, which ->
                IntercomService.setAudioOutputMode(this, modes[which])
                dialog.dismiss()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun render(s: IntercomService.SessionSnapshot) {
        val transportName = if (s.isLoopbackActive) {
            getString(R.string.status_mic_test)
        } else {
            s.activeTransport?.label ?: getString(R.string.status_idle)
        }
        val linkStatus = if (s.peerConnected) getString(R.string.status_linked) else s.transportState.label
        tvTransportBadge.text = when {
            s.isLoopbackActive -> getString(R.string.status_mic_test)
            s.isRunning && s.peerConnected -> "● ${getString(R.string.format_transport_status, transportName, linkStatus)}"
            s.isRunning -> "◌ ${getString(R.string.format_transport_status, transportName, linkStatus)}"
            else -> getString(R.string.status_idle)
        }
        tvTransportBadge.setTextColor(
            ContextCompat.getColor(
                this,
                when {
                    s.isLoopbackActive -> R.color.accent_cyan
                    s.peerConnected -> R.color.accent_green
                    s.transportState == TransportState.ERROR -> R.color.accent_red
                    s.isRunning -> R.color.accent_amber
                    else -> R.color.text_primary
                }
            )
        )

        tvRolePin.text = getString(R.string.format_role_pin, s.role.label, s.roomPin)
        tvStatusDetail.text = s.statusDetail

        tvTxBadge.setTextColor(
            ContextCompat.getColor(
                this,
                if (s.isRunning && s.isTransmitting) R.color.accent_green else R.color.text_muted
            )
        )
        tvRxBadge.setTextColor(
            ContextCompat.getColor(
                this,
                if (s.isRunning && s.isReceiving) R.color.accent_cyan else R.color.text_muted
            )
        )

        tvRtt.text = s.rttMs?.let { getString(R.string.format_rtt_ms, it) }
            ?: getString(R.string.label_rtt_placeholder)
        tvTemp.text = when {
            s.localBatteryTempC != null && s.peerBatteryTempC != null ->
                getString(R.string.format_temp_both, s.localBatteryTempC, s.peerBatteryTempC)
            s.localBatteryTempC != null ->
                getString(R.string.format_temp_c, s.localBatteryTempC)
            else ->
                getString(R.string.label_temp_placeholder)
        }
        tvAudioRoute.text = getString(R.string.format_audio_route, s.audioRouteLabel)
        btnOutputRoute.text = getString(R.string.format_output_btn, s.audioOutputMode.label)

        // Highlight active Mic Mode button
        styleModeButton(btnModePtt, s.micMode == MicMode.PTT)
        styleModeButton(btnModeVox, s.micMode == MicMode.VOX)
        styleModeButton(btnModeOpenMic, s.micMode == MicMode.OPEN_MIC)

        // Mic level bar: map -60..0 dBFS to 0..100
        val norm = (((s.micLevelDb + 60f) / 60f) * 100f).toInt().coerceIn(0, 100)
        pbMicLevel.progress = if (s.isRunning && !s.isMuted) norm else 0
        tvMicDb.text = if (s.isRunning && s.micLevelDb > VoxDetector.MIN_DB + 1f) {
            getString(R.string.format_mic_db, s.micLevelDb)
        } else {
            getString(R.string.label_mic_db_placeholder)
        }

        // Center PTT / live indicator button
        when {
            !s.isRunning -> {
                btnPtt.text = getString(R.string.ptt_tap_start_first)
                btnPtt.setBackgroundResource(R.drawable.bg_ptt_idle)
            }

            s.isMuted -> {
                btnPtt.text = getString(R.string.ptt_muted)
                btnPtt.setBackgroundResource(R.drawable.bg_ptt_muted)
            }

            s.micMode == MicMode.PTT -> {
                btnPtt.text = if (s.isPttPressed || s.isTransmitting) {
                    getString(R.string.ptt_transmitting)
                } else {
                    getString(R.string.ptt_hold_to_talk)
                }
                btnPtt.setBackgroundResource(
                    if (s.isPttPressed || s.isTransmitting) R.drawable.bg_ptt_active else R.drawable.bg_ptt_idle
                )
            }

            s.micMode == MicMode.VOX -> {
                btnPtt.text = if (s.isTransmitting) {
                    getString(R.string.ptt_vox_talking)
                } else {
                    getString(R.string.ptt_vox_listening)
                }
                btnPtt.setBackgroundResource(
                    if (s.isTransmitting) R.drawable.bg_ptt_active else R.drawable.bg_ptt_idle
                )
            }

            s.micMode == MicMode.OPEN_MIC -> {
                btnPtt.text = getString(R.string.ptt_open_mic_live)
                btnPtt.setBackgroundResource(R.drawable.bg_ptt_active)
            }
        }

        // Mute button
        btnMute.isEnabled = s.isRunning
        btnMute.text = if (s.isMuted) getString(R.string.action_unmute) else getString(R.string.action_mute)
        btnMute.setTextColor(
            ContextCompat.getColor(
                this,
                if (s.isMuted) R.color.accent_red else R.color.text_primary
            )
        )

        // Start / Stop button
        if (s.isRunning) {
            btnStartStop.text = getString(R.string.action_stop_session)
            btnStartStop.setBackgroundResource(R.drawable.bg_btn_danger)
            btnStartStop.setTextColor(ContextCompat.getColor(this, R.color.text_primary))
        } else {
            btnStartStop.text = getString(R.string.action_start_session)
            btnStartStop.setBackgroundResource(R.drawable.bg_btn_primary)
            btnStartStop.setTextColor(ContextCompat.getColor(this, R.color.oled_black))
        }
    }

    private fun styleModeButton(button: Button, selected: Boolean) {
        if (selected) {
            button.setBackgroundResource(R.drawable.bg_btn_primary)
            button.setTextColor(ContextCompat.getColor(this, R.color.oled_black))
        } else {
            button.setBackgroundResource(R.drawable.bg_btn_secondary)
            button.setTextColor(ContextCompat.getColor(this, R.color.text_primary))
        }
    }

    companion object {
        private const val POCKET_UNLOCK_HOLD_MS = 1_500L
    }
}
