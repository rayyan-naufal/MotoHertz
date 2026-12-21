package com.motohertz.intercom.ui

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.content.Context
import android.os.Build
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SwitchCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.motohertz.intercom.BuildConfig
import com.motohertz.intercom.R
import com.motohertz.intercom.audio.AudioOutputMode
import com.motohertz.intercom.core.VoxDetector
import com.motohertz.intercom.data.AppPrefs
import com.motohertz.intercom.data.MicMode
import com.motohertz.intercom.service.IntercomService
import com.motohertz.intercom.transport.TransportPreset
import com.motohertz.intercom.transport.TransportRole

class SettingsActivity : AppCompatActivity() {

    private lateinit var prefs: AppPrefs
    private lateinit var settingsScroll: View
    private var transportPresetInitialized: Boolean = false
    private var micModeInitialized: Boolean = false
    private var audioOutputInitialized: Boolean = false

    private val micTestPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        if (PermissionHelper.hasRecordAudio(this)) {
            IntercomService.startMicTest(this)
        } else {
            Toast.makeText(this, R.string.toast_permissions_required, Toast.LENGTH_LONG).show()
        }
    }

    private val stateListener = IntercomService.StateListener { snapshot ->
        btnMicTest.text = if (snapshot.isLoopbackActive) {
            getString(R.string.action_stop_mic_test)
        } else {
            getString(R.string.action_start_mic_test)
        }
    }

    private val btPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            showBluetoothPeerPicker()
        } else {
            Toast.makeText(this, R.string.toast_bt_perm_needed, Toast.LENGTH_LONG).show()
        }
    }

    private lateinit var btnBack: Button
    private lateinit var rgRole: RadioGroup
    private lateinit var rbHost: RadioButton
    private lateinit var rbClient: RadioButton
    private lateinit var etRoomPin: EditText
    private lateinit var spTransportPreset: Spinner
    private lateinit var tvBtPeerValue: TextView
    private lateinit var btnPickBtPeer: Button

    private lateinit var spMicMode: Spinner
    private lateinit var tvVoxThresholdLabel: TextView
    private lateinit var sbVoxThreshold: SeekBar
    private lateinit var tvVoxHangoverLabel: TextView
    private lateinit var sbVoxHangover: SeekBar
    private lateinit var tvMicGainLabel: TextView
    private lateinit var sbMicGain: SeekBar
    private lateinit var btnMicTest: Button

    private lateinit var spAudioOutput: Spinner
    private lateinit var swKeepVoiceOpen: SwitchCompat
    private lateinit var swSoundCues: SwitchCompat
    private lateinit var swHwNs: SwitchCompat
    private lateinit var swHwAec: SwitchCompat
    private lateinit var swHwAgc: SwitchCompat

    private lateinit var btnIgnoreBatteryOpt: Button
    private lateinit var tvVersionFooter: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_settings)

        prefs = AppPrefs(this)
        bindViews()
        applyEdgeToEdgeInsets()
        populateInitialValues()
        bindListeners()
    }

    override fun onStart() {
        super.onStart()
        IntercomService.addListener(stateListener)
    }

    override fun onStop() {
        super.onStop()
        IntercomService.removeListener(stateListener)
    }

    override fun onResume() {
        super.onResume()
        refreshBatteryOptButton()
    }

    override fun onPause() {
        super.onPause()
        val pinText = etRoomPin.text.toString().trim()
        if (pinText.length == 4 && pinText.all { it.isDigit() }) {
            prefs.roomPin = pinText
        } else if (pinText.isNotEmpty()) {
            Toast.makeText(this, R.string.toast_pin_invalid, Toast.LENGTH_SHORT).show()
        }
        IntercomService.reloadConfig(this)
    }

    private fun bindViews() {
        settingsScroll = findViewById(R.id.settingsScroll)
        btnBack = findViewById(R.id.btnBack)
        rgRole = findViewById(R.id.rgRole)
        rbHost = findViewById(R.id.rbHost)
        rbClient = findViewById(R.id.rbClient)
        etRoomPin = findViewById(R.id.etRoomPin)
        spTransportPreset = findViewById(R.id.spTransportPreset)
        tvBtPeerValue = findViewById(R.id.tvBtPeerValue)
        btnPickBtPeer = findViewById(R.id.btnPickBtPeer)

        spMicMode = findViewById(R.id.spMicMode)
        tvVoxThresholdLabel = findViewById(R.id.tvVoxThresholdLabel)
        sbVoxThreshold = findViewById(R.id.sbVoxThreshold)
        tvVoxHangoverLabel = findViewById(R.id.tvVoxHangoverLabel)
        sbVoxHangover = findViewById(R.id.sbVoxHangover)
        tvMicGainLabel = findViewById(R.id.tvMicGainLabel)
        sbMicGain = findViewById(R.id.sbMicGain)
        btnMicTest = findViewById(R.id.btnMicTest)

        spAudioOutput = findViewById(R.id.spAudioOutput)
        swKeepVoiceOpen = findViewById(R.id.swKeepVoiceOpen)
        swSoundCues = findViewById(R.id.swSoundCues)
        swHwNs = findViewById(R.id.swHwNs)
        swHwAec = findViewById(R.id.swHwAec)
        swHwAgc = findViewById(R.id.swHwAgc)

        btnIgnoreBatteryOpt = findViewById(R.id.btnIgnoreBatteryOpt)
        tvVersionFooter = findViewById(R.id.tvVersionFooter)
    }

    private fun applyEdgeToEdgeInsets() {
        val baseLeft = settingsScroll.paddingLeft
        val baseTop = settingsScroll.paddingTop
        val baseRight = settingsScroll.paddingRight
        val baseBottom = settingsScroll.paddingBottom
        val mask = WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
        ViewCompat.setOnApplyWindowInsetsListener(settingsScroll) { v, insets ->
            val bars = insets.getInsets(mask)
            v.setPadding(
                baseLeft + bars.left,
                baseTop + bars.top,
                baseRight + bars.right,
                baseBottom + bars.bottom
            )
            insets
        }
    }

    private fun populateInitialValues() {
        val cfg = prefs.loadConfig()

        if (cfg.role == TransportRole.HOST) {
            rbHost.isChecked = true
        } else {
            rbClient.isChecked = true
        }

        etRoomPin.setText(cfg.roomPin)

        val presets = TransportPreset.entries
        spTransportPreset.adapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_dropdown_item,
            presets.map { it.label }
        )
        spTransportPreset.setSelection(presets.indexOf(cfg.transportPreset).coerceAtLeast(0))

        updateBtPeerLabel(cfg.btPeerName, cfg.btPeerAddress)

        val micModes = MicMode.entries
        spMicMode.adapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_dropdown_item,
            micModes.map { it.label }
        )
        spMicMode.setSelection(micModes.indexOf(cfg.micMode).coerceAtLeast(0))

        // VOX Threshold: -60..-10 dBFS (step 1 dB -> 0..50)
        val minThresh = VoxDetector.MIN_THRESHOLD_DB.toInt()
        sbVoxThreshold.progress = (cfg.voxThresholdDb - minThresh).coerceIn(0, 50)
        tvVoxThresholdLabel.text = getString(R.string.label_vox_threshold, cfg.voxThresholdDb)

        // VOX Hangover: 500..3000 ms (step 100 ms -> 0..25)
        sbVoxHangover.progress = ((cfg.voxHangoverMs - 500) / 100).coerceIn(0, 25)
        tvVoxHangoverLabel.text = getString(R.string.label_vox_hangover, cfg.voxHangoverMs)

        // Mic Gain: 50..300% (step 10% -> 0..25)
        sbMicGain.progress = ((cfg.micGainPercent - 50) / 10).coerceIn(0, 25)
        tvMicGainLabel.text = getString(R.string.label_mic_gain, cfg.micGainPercent)

        val outputModes = AudioOutputMode.entries
        spAudioOutput.adapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_dropdown_item,
            outputModes.map { it.label }
        )
        spAudioOutput.setSelection(outputModes.indexOf(cfg.audioOutputMode).coerceAtLeast(0))

        swKeepVoiceOpen.isChecked = cfg.keepVoiceChannelOpen
        swSoundCues.isChecked = cfg.soundCuesEnabled
        swHwNs.isChecked = cfg.hwNoiseSuppressor
        swHwAec.isChecked = cfg.hwEchoCanceler
        swHwAgc.isChecked = cfg.hwAutoGain

        tvVersionFooter.text = getString(
            R.string.version_footer,
            BuildConfig.VERSION_NAME,
            BuildConfig.VERSION_CODE
        )
    }

    private fun bindListeners() {
        btnBack.setOnClickListener { finish() }

        rgRole.setOnCheckedChangeListener { _, checkedId ->
            prefs.role = if (checkedId == R.id.rbClient) TransportRole.CLIENT else TransportRole.HOST
        }

        etRoomPin.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                val text = s?.toString()?.trim().orEmpty()
                if (text.length == 4 && text.all { it.isDigit() }) {
                    prefs.roomPin = text
                }
            }
        })

        spTransportPreset.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (!transportPresetInitialized) {
                    transportPresetInitialized = true
                    return
                }
                prefs.transportPreset = TransportPreset.entries[position]
            }

            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
        }

        btnPickBtPeer.setOnClickListener { showBluetoothPeerPicker() }

        spMicMode.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (!micModeInitialized) {
                    micModeInitialized = true
                    return
                }
                val mode = MicMode.entries[position]
                prefs.micMode = mode
                IntercomService.setMicMode(this@SettingsActivity, mode)
            }

            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
        }

        sbVoxThreshold.setOnSeekBarChangeListener(simpleSeekListener { progress ->
            val db = VoxDetector.MIN_THRESHOLD_DB.toInt() + progress
            prefs.voxThresholdDb = db
            tvVoxThresholdLabel.text = getString(R.string.label_vox_threshold, db)
            IntercomService.reloadConfig(this)
        })

        sbVoxHangover.setOnSeekBarChangeListener(simpleSeekListener { progress ->
            val ms = 500 + progress * 100
            prefs.voxHangoverMs = ms
            tvVoxHangoverLabel.text = getString(R.string.label_vox_hangover, ms)
            IntercomService.reloadConfig(this)
        })

        sbMicGain.setOnSeekBarChangeListener(simpleSeekListener { progress ->
            val pct = 50 + progress * 10
            prefs.micGainPercent = pct
            tvMicGainLabel.text = getString(R.string.label_mic_gain, pct)
            IntercomService.reloadConfig(this)
        })

        spAudioOutput.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (!audioOutputInitialized) {
                    audioOutputInitialized = true
                    return
                }
                val mode = AudioOutputMode.entries[position]
                prefs.audioOutputMode = mode
                IntercomService.setAudioOutputMode(this@SettingsActivity, mode)
            }

            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
        }

        btnMicTest.setOnClickListener {
            if (IntercomService.currentState.isLoopbackActive) {
                IntercomService.stopSession(this)
            } else {
                val missing = PermissionHelper.missingPermissions(this)
                if (missing.isEmpty() || PermissionHelper.hasRecordAudio(this)) {
                    IntercomService.startMicTest(this)
                } else {
                    micTestPermissionLauncher.launch(missing)
                }
            }
        }

        swKeepVoiceOpen.setOnCheckedChangeListener { _, isChecked ->
            prefs.keepVoiceChannelOpen = isChecked
            IntercomService.reloadConfig(this)
        }
        swSoundCues.setOnCheckedChangeListener { _, isChecked ->
            prefs.soundCuesEnabled = isChecked
            IntercomService.reloadConfig(this)
        }
        swHwNs.setOnCheckedChangeListener { _, isChecked ->
            prefs.hwNoiseSuppressor = isChecked
            IntercomService.reloadConfig(this)
        }
        swHwAec.setOnCheckedChangeListener { _, isChecked ->
            prefs.hwEchoCanceler = isChecked
            IntercomService.reloadConfig(this)
        }
        swHwAgc.setOnCheckedChangeListener { _, isChecked ->
            prefs.hwAutoGain = isChecked
            IntercomService.reloadConfig(this)
        }

        btnIgnoreBatteryOpt.setOnClickListener {
            if (!PermissionHelper.isIgnoringBatteryOptimizations(this)) {
                runCatching {
                    startActivity(PermissionHelper.createIgnoreBatteryOptimizationsIntent(this))
                }
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun showBluetoothPeerPicker() {
        if (!PermissionHelper.hasBluetoothConnect(this)) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                btPermissionLauncher.launch(Manifest.permission.BLUETOOTH_CONNECT)
            } else {
                Toast.makeText(this, R.string.toast_bt_perm_needed, Toast.LENGTH_LONG).show()
            }
            return
        }
        val btManager = getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        val bonded = btManager?.adapter?.bondedDevices?.toList().orEmpty()
        if (bonded.isEmpty()) {
            Toast.makeText(this, R.string.toast_no_paired_bt, Toast.LENGTH_LONG).show()
            return
        }

        val labels = bonded.map { dev ->
            val name = dev.name?.takeIf { it.isNotBlank() } ?: "Unknown Device"
            "$name (${dev.address})"
        }.toTypedArray()

        AlertDialog.Builder(this)
            .setTitle(R.string.label_bt_peer)
            .setItems(labels) { _, which ->
                val chosen = bonded[which]
                val name = chosen.name?.takeIf { it.isNotBlank() } ?: chosen.address
                prefs.btPeerName = name
                prefs.btPeerAddress = chosen.address
                updateBtPeerLabel(name, chosen.address)
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun updateBtPeerLabel(name: String, address: String) {
        tvBtPeerValue.text = if (address.isBlank()) {
            getString(R.string.bt_peer_none)
        } else if (name.isBlank() || name == address) {
            address
        } else {
            "$name ($address)"
        }
    }

    private fun refreshBatteryOptButton() {
        val ignored = PermissionHelper.isIgnoringBatteryOptimizations(this)
        btnIgnoreBatteryOpt.text = if (ignored) {
            getString(R.string.battery_opt_already_disabled)
        } else {
            getString(R.string.action_ignore_battery_opt)
        }
        btnIgnoreBatteryOpt.isEnabled = !ignored
    }

    private fun simpleSeekListener(onChanged: (Int) -> Unit): SeekBar.OnSeekBarChangeListener {
        return object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) onChanged(progress)
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
        }
    }
}
