package com.motohertz.intercom.audio

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import androidx.annotation.RequiresApi
import androidx.core.content.ContextCompat
import com.motohertz.intercom.domain.AudioRouteInfo
import com.motohertz.intercom.domain.MicDeviceType
import com.motohertz.intercom.domain.RouteDeviceType
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Manages Bluetooth TWS voice routing, live device discovery, Maps/Waze ducking, and
 * zero-`READ_PHONE_STATE` cellular/VoIP call interruption across Android 8 (API 26) to Android 15 (API 35).
 *
 * Key v2 upgrades:
 * - Structured [AudioRouteInfo] with live [AudioDeviceInfo.getProductName] discovery, including
 *   0 mW passive Lobby monitoring ([startPassiveMonitoring] / [stopPassiveMonitoring]).
 * - API 31+ `setCommunicationDevice()` preferring `TYPE_BLE_HEADSET` -> `TYPE_BLUETOOTH_SCO`
 *   with Samsung One UI / Xiaomi HyperOS pending-state backoff retries (300/600/1000 ms) and
 *   `MODE_NORMAL` drift guard.
 * - API 26-30 `startBluetoothSco()` + `ACTION_SCO_AUDIO_STATE_UPDATED` receiver fallback.
 * - Preserved user-toggleable `Keep MODE_IN_COMMUNICATION Open` lock vs Dynamic A2DP coexistence.
 * - Zero-permission call interruption handling via `AudioFocusRequest` (Maps/Waze duck-tolerant!)
 *   + API 31+ `AudioManager.OnModeChangedListener` with 500 ms debounced auto-resume.
 */
class TwsAudioRouter(
    context: Context,
    onRouteInfoChanged: (AudioRouteInfo) -> Unit,
    onCallInterruptionChanged: (isCallPaused: Boolean) -> Unit = {},
    onDuckingChanged: (isDucked: Boolean) -> Unit = {},
    private val onRouteChanged: (routeLabel: String) -> Unit = {}
) {
    /** v0.2.0-compatible constructor supporting trailing lambda `TwsAudioRouter(context) { label -> ... }`. */
    constructor(
        context: Context,
        onRouteChanged: (routeLabel: String) -> Unit = {}
    ) : this(
        context = context,
        onRouteInfoChanged = {},
        onCallInterruptionChanged = {},
        onDuckingChanged = {},
        onRouteChanged = onRouteChanged
    )
    private val appContext: Context = context.applicationContext
    private val audioManager: AudioManager =
        appContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val mainHandler = Handler(Looper.getMainLooper())

    private val _routeInfo = MutableStateFlow(AudioRouteInfo())
    val routeInfo: StateFlow<AudioRouteInfo> = _routeInfo.asStateFlow()

    @Volatile
    private var routeInfoListener: (AudioRouteInfo) -> Unit = onRouteInfoChanged

    @Volatile
    private var callInterruptionListener: (Boolean) -> Unit = onCallInterruptionChanged

    @Volatile
    private var duckingListener: (Boolean) -> Unit = onDuckingChanged

    @Volatile
    private var preferredInputDeviceListener: ((AudioDeviceInfo?) -> Unit)? = null

    @Volatile
    private var sessionActive: Boolean = false

    @Volatile
    private var passiveMonitoringActive: Boolean = false

    @Volatile
    private var deviceCallbackRegistered: Boolean = false

    @Volatile
    private var keepVoiceChannelOpen: Boolean = true

    @Volatile
    private var outputMode: AudioOutputMode = AudioOutputMode.AUTO

    @Volatile
    private var micInputMode: MicInputMode = MicInputMode.AUTO

    @Volatile
    private var mapsDuckingEnabled: Boolean = true

    @Volatile
    private var voiceChannelAcquired: Boolean = false

    @Volatile
    private var hasAudioFocus: Boolean = false

    @Volatile
    private var legacyScoConnected: Boolean = false

    @Volatile
    private var lastDynamicRescheduleMs: Long = 0L

    private val callMachine = CallInterruptionMachine()
    private var retryAttemptIndex: Int = 0
    private var modeDriftReassertCount: Int = 0

    private var commDeviceListenerApi31: Any? = null
    private var modeChangedListenerApi31: Any? = null
    private var legacyScoReceiver: BroadcastReceiver? = null

    private val voiceAudioAttributes: AudioAttributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
        .build()

    private val focusChangeListener = AudioManager.OnAudioFocusChangeListener { focusChange ->
        handleAudioFocusChange(focusChange)
    }

    private val focusRequest: AudioFocusRequest =
        AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
            .setAudioAttributes(voiceAudioAttributes)
            .setAcceptsDelayedFocusGain(true)
            .setWillPauseWhenDucked(false) // Never pause intercom for Maps/Waze turn-by-turn prompts
            .setOnAudioFocusChangeListener(focusChangeListener, mainHandler)
            .build()

    private val dynamicAcquireRunnable = Runnable {
        synchronized(this@TwsAudioRouter) {
            if (sessionActive &&
                !keepVoiceChannelOpen &&
                !voiceChannelAcquired &&
                !callMachine.isCallPaused
            ) {
                acquireVoiceChannelInternal()
            }
        }
    }

    private val dynamicReleaseRunnable = Runnable {
        synchronized(this@TwsAudioRouter) {
            if (sessionActive && !keepVoiceChannelOpen && !callMachine.isCallPaused) {
                releaseVoiceChannelInternal(restoreNormalMode = true)
                publishPassiveOrDynamicIdleRoute("Dynamic (Idle)")
            }
        }
    }

    private val btRetryRunnable = Runnable {
        synchronized(this@TwsAudioRouter) {
            if (sessionActive && voiceChannelAcquired && !callMachine.isCallPaused) {
                applyPreferredCommunicationRoute(isRetry = true)
            }
        }
    }

    private val modeDriftReassertRunnable = Runnable {
        synchronized(this@TwsAudioRouter) {
            if (sessionActive &&
                keepVoiceChannelOpen &&
                voiceChannelAcquired &&
                !callMachine.isCallPaused &&
                hasAudioFocus
            ) {
                val currentMode = runCatching { audioManager.mode }.getOrDefault(AudioManager.MODE_NORMAL)
                if (currentMode == AudioManager.MODE_NORMAL &&
                    modeDriftReassertCount < MAX_MODE_DRIFT_REASSERTS
                ) {
                    modeDriftReassertCount++
                    Log.d(TAG, "Re-asserting MODE_IN_COMMUNICATION after OEM drift (#$modeDriftReassertCount)")
                    runCatching { audioManager.mode = AudioManager.MODE_IN_COMMUNICATION }
                    applyPreferredCommunicationRoute(isRetry = false)
                }
            }
        }
    }

    private val callResumeDebounceRunnable = Runnable {
        val shouldNotifyResume: Boolean
        synchronized(this@TwsAudioRouter) {
            if (!sessionActive) return@Runnable
            val stillInCallMode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                isSystemCallAudioMode(
                    mode = runCatching { audioManager.mode }.getOrDefault(AudioManager.MODE_NORMAL),
                    sdkInt = Build.VERSION.SDK_INT
                )
            } else {
                false
            }
            if (stillInCallMode) {
                return@Runnable
            }
            shouldNotifyResume = callMachine.completeResumeAfterDebounce()
            if (shouldNotifyResume) {
                modeDriftReassertCount = 0
                if (keepVoiceChannelOpen) {
                    acquireVoiceChannelInternal()
                } else {
                    publishPassiveOrDynamicIdleRoute("Dynamic (Idle)")
                }
            }
        }
        if (shouldNotifyResume) {
            callInterruptionListener.invoke(false)
        }
    }

    private val audioDeviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) {
            synchronized(this@TwsAudioRouter) {
                if (sessionActive) {
                    if (!callMachine.isCallPaused && (keepVoiceChannelOpen || voiceChannelAcquired)) {
                        retryAttemptIndex = 0
                        applyPreferredCommunicationRoute(isRetry = false)
                    } else {
                        refreshPassiveRouteInfoLocked()
                    }
                    if (!callMachine.isCallPaused) {
                        notifyPreferredInputDeviceLocked()
                    }
                } else if (passiveMonitoringActive) {
                    refreshPassiveRouteInfoLocked()
                }
            }
        }

        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) {
            synchronized(this@TwsAudioRouter) {
                if (sessionActive) {
                    if (!callMachine.isCallPaused && (keepVoiceChannelOpen || voiceChannelAcquired)) {
                        retryAttemptIndex = 0
                        applyPreferredCommunicationRoute(isRetry = false)
                    } else {
                        refreshPassiveRouteInfoLocked()
                    }
                    if (!callMachine.isCallPaused) {
                        notifyPreferredInputDeviceLocked()
                    }
                } else if (passiveMonitoringActive) {
                    refreshPassiveRouteInfoLocked()
                }
            }
        }
    }

    fun setRouteInfoListener(listener: (AudioRouteInfo) -> Unit) {
        routeInfoListener = listener
        listener(_routeInfo.value)
    }

    fun setCallInterruptionListener(listener: (isCallPaused: Boolean) -> Unit) {
        callInterruptionListener = listener
    }

    fun setDuckingListener(listener: (isDucked: Boolean) -> Unit) {
        duckingListener = listener
    }

    fun setPreferredInputDeviceListener(listener: ((AudioDeviceInfo?) -> Unit)?) {
        preferredInputDeviceListener = listener
    }

    fun resolvePreferredInputDevice(): AudioDeviceInfo? {
        return synchronized(this) {
            resolvePreferredInputDeviceLocked().first
        }
    }

    fun isCallPaused(): Boolean = synchronized(this) { callMachine.isCallPaused }

    fun isDucked(): Boolean = synchronized(this) { callMachine.isDucked }

    /**
     * Passive Lobby monitoring (0 mW overhead): discovers live connected TWS earbud names via
     * [AudioDeviceCallback] without ever changing `audioManager.mode`, requesting AudioFocus,
     * or starting Bluetooth SCO.
     */
    @Synchronized
    fun startPassiveMonitoring() {
        if (passiveMonitoringActive) {
            if (!sessionActive) refreshPassiveRouteInfoLocked()
            return
        }
        passiveMonitoringActive = true
        ensureDeviceCallbackRegisteredLocked()
        if (!sessionActive) {
            refreshPassiveRouteInfoLocked()
        }
    }

    @Synchronized
    fun stopPassiveMonitoring() {
        if (!passiveMonitoringActive) return
        passiveMonitoringActive = false
        if (!sessionActive) {
            unregisterDeviceCallbackIfUnusedLocked()
        }
    }

    @Synchronized
    fun startSession(
        keepVoiceChannelOpen: Boolean,
        outputMode: AudioOutputMode = AudioOutputMode.AUTO,
        mapsDuckingEnabled: Boolean = this.mapsDuckingEnabled,
        micInputMode: MicInputMode = this.micInputMode
    ) {
        this.keepVoiceChannelOpen = keepVoiceChannelOpen
        this.outputMode = outputMode
        this.mapsDuckingEnabled = mapsDuckingEnabled
        this.micInputMode = micInputMode

        if (sessionActive) {
            updateKeepVoiceChannelOpen(keepVoiceChannelOpen)
            notifyPreferredInputDeviceLocked()
            return
        }

        sessionActive = true
        callMachine.reset()
        retryAttemptIndex = 0
        modeDriftReassertCount = 0
        legacyScoConnected = false
        cancelPendingHandlersLocked()

        ensureDeviceCallbackRegisteredLocked()
        requestAudioFocusLocked()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            registerCommDeviceListenerApi31()
            registerModeChangedListenerApi31()
        } else {
            registerLegacyScoReceiverLocked()
        }

        val alreadyInCall = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            isSystemCallAudioMode(
                mode = runCatching { audioManager.mode }.getOrDefault(AudioManager.MODE_NORMAL),
                sdkInt = Build.VERSION.SDK_INT
            )
        } else {
            false
        }

        if (alreadyInCall) {
            callMachine.onSystemCallModeChanged(isSystemCallMode = true)
            enterCallInterruptionLocked()
            mainHandler.post { callInterruptionListener.invoke(true) }
        } else if (keepVoiceChannelOpen) {
            acquireVoiceChannelInternal()
        } else {
            publishPassiveOrDynamicIdleRoute("Dynamic (Idle)")
        }
        if (!alreadyInCall) {
            notifyPreferredInputDeviceLocked()
        }
    }

    @Synchronized
    fun updateOutputMode(mode: AudioOutputMode) {
        this.outputMode = mode
        retryAttemptIndex = 0
        mainHandler.removeCallbacks(btRetryRunnable)
        if (!sessionActive) {
            if (passiveMonitoringActive) refreshPassiveRouteInfoLocked()
            return
        }
        if (callMachine.isCallPaused) return
        if (keepVoiceChannelOpen || voiceChannelAcquired) {
            applyPreferredCommunicationRoute(isRetry = false)
        } else {
            publishPassiveOrDynamicIdleRoute("Dynamic • ${mode.label}")
        }
        notifyPreferredInputDeviceLocked()
    }

    @Synchronized
    fun updateMicInputMode(mode: MicInputMode) {
        this.micInputMode = mode
        if (!sessionActive) {
            refreshPassiveRouteInfoLocked()
            return
        }
        if (callMachine.isCallPaused) {
            publishRoute(_routeInfo.value, legacyLabel = "Paused (On Call)")
            return
        }
        notifyPreferredInputDeviceLocked()
        if (keepVoiceChannelOpen || voiceChannelAcquired) {
            applyPreferredCommunicationRoute(isRetry = false)
        } else {
            publishPassiveOrDynamicIdleRoute("Dynamic • ${outputMode.label}")
        }
    }

    @Synchronized
    fun updateKeepVoiceChannelOpen(keepOpen: Boolean) {
        this.keepVoiceChannelOpen = keepOpen
        modeDriftReassertCount = 0
        if (!sessionActive) return
        mainHandler.removeCallbacks(dynamicReleaseRunnable)
        mainHandler.removeCallbacks(modeDriftReassertRunnable)
        if (callMachine.isCallPaused) return
        if (keepOpen) {
            acquireVoiceChannelInternal()
        } else {
            releaseVoiceChannelInternal(restoreNormalMode = true)
            publishPassiveOrDynamicIdleRoute("Dynamic (Idle)")
        }
    }

    @Synchronized
    fun updateMapsDuckingEnabled(enabled: Boolean) {
        this.mapsDuckingEnabled = enabled
        if (!enabled && callMachine.isDucked) {
            callMachine.clearDucking()
            mainHandler.post { duckingListener.invoke(false) }
        }
    }

    /**
     * Signals active TX/RX voice or urgent earcon activity. In Dynamic Mode
     * (`keepVoiceChannelOpen == false`), opens the TWS communication route immediately and
     * postpones release until [DYNAMIC_RELEASE_DELAY_MS] after voice stops.
     */
    fun notifyVoiceActivity() {
        if (!sessionActive || keepVoiceChannelOpen || callMachine.isCallPaused) return
        val now = SystemClock.elapsedRealtime()
        if (!voiceChannelAcquired) {
            lastDynamicRescheduleMs = now
            mainHandler.removeCallbacks(dynamicReleaseRunnable)
            mainHandler.removeCallbacks(dynamicAcquireRunnable)
            mainHandler.post(dynamicAcquireRunnable)
            mainHandler.postDelayed(dynamicReleaseRunnable, DYNAMIC_RELEASE_DELAY_MS)
        } else if (now - lastDynamicRescheduleMs >= DYNAMIC_RESCHEDULE_THROTTLE_MS) {
            lastDynamicRescheduleMs = now
            mainHandler.removeCallbacks(dynamicReleaseRunnable)
            mainHandler.postDelayed(dynamicReleaseRunnable, DYNAMIC_RELEASE_DELAY_MS)
        }
    }

    @Synchronized
    fun stopSession() {
        if (!sessionActive && !voiceChannelAcquired) return
        val wasCallPaused = callMachine.isCallPaused
        val wasDucked = callMachine.isDucked
        sessionActive = false
        cancelPendingHandlersLocked()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            unregisterCommDeviceListenerApi31()
            unregisterModeChangedListenerApi31()
        } else {
            unregisterLegacyScoReceiverLocked()
        }

        // If stopped while a cellular/VoIP call is active, do NOT clobber MODE_IN_CALL
        releaseVoiceChannelInternal(restoreNormalMode = !wasCallPaused)
        abandonAudioFocusLocked()
        callMachine.reset()
        unregisterDeviceCallbackIfUnusedLocked()

        if (wasDucked) {
            mainHandler.post { duckingListener.invoke(false) }
        }
        if (passiveMonitoringActive) {
            refreshPassiveRouteInfoLocked()
        } else {
            publishRoute(
                info = AudioRouteInfo(
                    activeMode = outputMode,
                    deviceType = RouteDeviceType.SPEAKER,
                    displayDeviceName = "Phone Speaker",
                    isCommModeLocked = keepVoiceChannelOpen,
                    isVoiceChannelActive = false,
                    isCallPaused = false
                ),
                legacyLabel = "Idle"
            )
        }
    }

    private fun handleAudioFocusChange(focusChange: Int) {
        val transition: CallInterruptionMachine.Transition
        synchronized(this) {
            if (!sessionActive) return
            when (focusChange) {
                AudioManager.AUDIOFOCUS_GAIN -> hasAudioFocus = true
                AudioManager.AUDIOFOCUS_LOSS,
                AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> hasAudioFocus = false
            }
            transition = callMachine.onAudioFocusChange(focusChange, mapsDuckingEnabled)
            applyInterruptionTransitionLocked(transition)
        }
        dispatchTransitionCallbacks(transition)
    }

    @RequiresApi(Build.VERSION_CODES.S)
    private fun handleSystemModeChanged(newMode: Int) {
        val isCallMode = isSystemCallAudioMode(newMode, Build.VERSION.SDK_INT)
        val transition: CallInterruptionMachine.Transition
        synchronized(this) {
            if (!sessionActive) return
            transition = callMachine.onSystemCallModeChanged(isCallMode)
            applyInterruptionTransitionLocked(transition)

            // HyperOS / One UI MiSound drift guard: re-assert if OS dropped back to MODE_NORMAL
            if (!isCallMode &&
                newMode == AudioManager.MODE_NORMAL &&
                keepVoiceChannelOpen &&
                voiceChannelAcquired &&
                !callMachine.isCallPaused &&
                hasAudioFocus
            ) {
                mainHandler.removeCallbacks(modeDriftReassertRunnable)
                mainHandler.postDelayed(modeDriftReassertRunnable, MODE_DRIFT_DEBOUNCE_MS)
            }
        }
        dispatchTransitionCallbacks(transition)
    }

    private fun applyInterruptionTransitionLocked(transition: CallInterruptionMachine.Transition) {
        if (transition.enteredCallPause) {
            enterCallInterruptionLocked()
        }
        if (transition.cancelResumeDebounce) {
            mainHandler.removeCallbacks(callResumeDebounceRunnable)
        }
        if (transition.scheduleResumeDebounce) {
            mainHandler.removeCallbacks(callResumeDebounceRunnable)
            mainHandler.postDelayed(callResumeDebounceRunnable, CALL_RESUME_DEBOUNCE_MS)
        }
    }

    private fun dispatchTransitionCallbacks(transition: CallInterruptionMachine.Transition) {
        if (transition.duckingChanged) {
            duckingListener.invoke(transition.isDucked)
        }
        if (transition.enteredCallPause) {
            callInterruptionListener.invoke(true)
        }
    }

    private fun enterCallInterruptionLocked() {
        mainHandler.removeCallbacks(dynamicReleaseRunnable)
        mainHandler.removeCallbacks(btRetryRunnable)
        mainHandler.removeCallbacks(modeDriftReassertRunnable)
        mainHandler.removeCallbacks(callResumeDebounceRunnable)

        // Release MotoHertz communication route WITHOUT touching audioManager.mode
        // (never overwrite MODE_IN_CALL / MODE_RINGTONE!) and WITHOUT abandoning AudioFocusRequest!
        releaseVoiceChannelInternal(restoreNormalMode = false)

        val current = _routeInfo.value
        publishRoute(
            info = current.copy(
                isVoiceChannelActive = false,
                isScoActive = false,
                isCallPaused = true
            ),
            legacyLabel = "Paused (On Call)"
        )
    }

    private fun requestAudioFocusLocked() {
        val result = runCatching { audioManager.requestAudioFocus(focusRequest) }
            .onFailure { Log.w(TAG, "requestAudioFocus failed", it) }
            .getOrDefault(AudioManager.AUDIOFOCUS_REQUEST_FAILED)
        hasAudioFocus = (result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED)
    }

    private fun abandonAudioFocusLocked() {
        hasAudioFocus = false
        runCatching { audioManager.abandonAudioFocusRequest(focusRequest) }
            .onFailure { Log.w(TAG, "abandonAudioFocusRequest failed", it) }
    }

    private fun ensureDeviceCallbackRegisteredLocked() {
        if (deviceCallbackRegistered) return
        runCatching {
            audioManager.registerAudioDeviceCallback(audioDeviceCallback, mainHandler)
            deviceCallbackRegistered = true
        }.onFailure {
            Log.w(TAG, "registerAudioDeviceCallback failed", it)
        }
    }

    private fun unregisterDeviceCallbackIfUnusedLocked() {
        if (!deviceCallbackRegistered || sessionActive || passiveMonitoringActive) return
        deviceCallbackRegistered = false
        runCatching { audioManager.unregisterAudioDeviceCallback(audioDeviceCallback) }
    }

    private fun cancelPendingHandlersLocked() {
        mainHandler.removeCallbacks(dynamicAcquireRunnable)
        mainHandler.removeCallbacks(dynamicReleaseRunnable)
        mainHandler.removeCallbacks(btRetryRunnable)
        mainHandler.removeCallbacks(modeDriftReassertRunnable)
        mainHandler.removeCallbacks(callResumeDebounceRunnable)
    }

    @Synchronized
    private fun acquireVoiceChannelInternal() {
        if (!sessionActive || callMachine.isCallPaused) return
        voiceChannelAcquired = true
        retryAttemptIndex = 0
        runCatching {
            audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
        }.onFailure {
            Log.w(TAG, "Failed to set MODE_IN_COMMUNICATION", it)
        }
        applyPreferredCommunicationRoute(isRetry = false)
    }

    @Synchronized
    private fun releaseVoiceChannelInternal(restoreNormalMode: Boolean) {
        voiceChannelAcquired = false
        legacyScoConnected = false
        mainHandler.removeCallbacks(btRetryRunnable)
        mainHandler.removeCallbacks(modeDriftReassertRunnable)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            runCatching { audioManager.clearCommunicationDevice() }
        } else {
            releaseLegacySco()
        }
        if (restoreNormalMode) {
            runCatching {
                audioManager.mode = AudioManager.MODE_NORMAL
            }.onFailure {
                Log.w(TAG, "Failed to restore MODE_NORMAL", it)
            }
        }
    }

    @Synchronized
    private fun applyPreferredCommunicationRoute(isRetry: Boolean) {
        if (!sessionActive || !voiceChannelAcquired || callMachine.isCallPaused) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            applyRouteApi31(isRetry)
        } else {
            applyLegacySco()
        }
    }

    @RequiresApi(Build.VERSION_CODES.S)
    private fun applyRouteApi31(isRetry: Boolean) {
        runCatching {
            val devices = audioManager.availableCommunicationDevices
            val candidates = devices.map { info -> toCandidate(info) }
            val selection = selectPreferredCandidate(outputMode, candidates)
            val chosen = selection.primary
            if (chosen == null) {
                publishRoute(
                    info = AudioRouteInfo(
                        activeMode = outputMode,
                        deviceType = RouteDeviceType.UNKNOWN,
                        displayDeviceName = "Default Audio",
                        isCommModeLocked = keepVoiceChannelOpen,
                        isVoiceChannelActive = true
                    ),
                    legacyLabel = "Default Audio"
                )
                return
            }

            // Ensure MODE_IN_COMMUNICATION is set before setCommunicationDevice (API 34/35 requirement)
            if (audioManager.mode != AudioManager.MODE_IN_COMMUNICATION) {
                runCatching { audioManager.mode = AudioManager.MODE_IN_COMMUNICATION }
            }

            var appliedCandidate = chosen
            var appliedDevice = devices.firstOrNull { it.id == chosen.deviceId }
            var ok = appliedDevice != null && audioManager.setCommunicationDevice(appliedDevice)

            // If BLE Audio rejected/pending and classic SCO is also available, try SCO immediately
            if (!ok && selection.secondaryBluetooth != null) {
                val sec = selection.secondaryBluetooth
                val secDevice = devices.firstOrNull { it.id == sec.deviceId }
                if (secDevice != null && audioManager.setCommunicationDevice(secDevice)) {
                    ok = true
                    appliedCandidate = sec
                    appliedDevice = secDevice
                }
            }

            if (!ok && appliedCandidate.isBluetooth) {
                // Samsung One UI / Xiaomi HyperOS HfpTransport pending-state bounded retry
                val delayMs = nextRetryDelayMs(retryAttemptIndex)
                if (delayMs != null) {
                    retryAttemptIndex++
                    mainHandler.removeCallbacks(btRetryRunnable)
                    mainHandler.postDelayed(btRetryRunnable, delayMs)
                    Log.d(TAG, "BT setCommunicationDevice pending; retry #$retryAttemptIndex in ${delayMs}ms")
                }
            } else if (ok) {
                retryAttemptIndex = 0
                mainHandler.removeCallbacks(btRetryRunnable)
            }

            Log.d(
                TAG,
                "setCommunicationDevice(${appliedCandidate.displayName}, type=${appliedCandidate.type}, mode=$outputMode, retry=$isRetry) -> $ok"
            )

            val twsName = findBestConnectedTwsName(candidates)
            val suffix = if (keepVoiceChannelOpen) "Locked" else "Active"
            val fallbackHint = if (selection.isFallback) " (No BT)" else ""
            publishRoute(
                info = AudioRouteInfo(
                    activeMode = outputMode,
                    deviceType = appliedCandidate.type,
                    connectedTwsName = twsName,
                    displayDeviceName = appliedCandidate.displayName,
                    isBleAudio = appliedCandidate.type == RouteDeviceType.BLE_AUDIO,
                    isScoActive = appliedCandidate.type == RouteDeviceType.BLUETOOTH_SCO && ok,
                    isBluetoothConnected = twsName != null || appliedCandidate.isBluetooth,
                    isCommModeLocked = keepVoiceChannelOpen,
                    isVoiceChannelActive = true,
                    isCallPaused = false,
                    isFallback = selection.isFallback
                ),
                legacyLabel = "${appliedCandidate.displayName}$fallbackHint ($suffix)"
            )
        }.onFailure {
            Log.w(TAG, "applyRouteApi31 failed", it)
        }
    }

    @RequiresApi(Build.VERSION_CODES.S)
    private fun registerCommDeviceListenerApi31() {
        runCatching {
            val listener = AudioManager.OnCommunicationDeviceChangedListener { device ->
                synchronized(this@TwsAudioRouter) {
                    if (!sessionActive || !voiceChannelAcquired || callMachine.isCallPaused || device == null) {
                        return@OnCommunicationDeviceChangedListener
                    }
                    val candidate = toCandidate(device)
                    if (candidate.isBluetooth) {
                        retryAttemptIndex = 0
                        modeDriftReassertCount = 0
                        mainHandler.removeCallbacks(btRetryRunnable)
                    }
                    val allCandidates = runCatching {
                        audioManager.availableCommunicationDevices.map { toCandidate(it) }
                    }.getOrDefault(listOf(candidate))
                    val twsName = findBestConnectedTwsName(allCandidates) ?: candidate.displayName.takeIf { candidate.isBluetooth }
                    val suffix = if (keepVoiceChannelOpen) "Locked" else "Active"
                    publishRoute(
                        info = AudioRouteInfo(
                            activeMode = outputMode,
                            deviceType = candidate.type,
                            connectedTwsName = twsName,
                            displayDeviceName = candidate.displayName,
                            isBleAudio = candidate.type == RouteDeviceType.BLE_AUDIO,
                            isScoActive = candidate.type == RouteDeviceType.BLUETOOTH_SCO,
                            isBluetoothConnected = twsName != null || candidate.isBluetooth,
                            isCommModeLocked = keepVoiceChannelOpen,
                            isVoiceChannelActive = true,
                            isCallPaused = false,
                            isFallback = outputMode == AudioOutputMode.BLUETOOTH && !candidate.isBluetooth
                        ),
                        legacyLabel = "${candidate.displayName} ($suffix)"
                    )
                }
            }
            commDeviceListenerApi31 = listener
            audioManager.addOnCommunicationDeviceChangedListener(
                { command -> mainHandler.post(command) },
                listener
            )
        }.onFailure {
            Log.w(TAG, "Failed to register OnCommunicationDeviceChangedListener", it)
        }
    }

    @RequiresApi(Build.VERSION_CODES.S)
    private fun unregisterCommDeviceListenerApi31() {
        val listener = commDeviceListenerApi31 as? AudioManager.OnCommunicationDeviceChangedListener ?: return
        commDeviceListenerApi31 = null
        runCatching { audioManager.removeOnCommunicationDeviceChangedListener(listener) }
    }

    @RequiresApi(Build.VERSION_CODES.S)
    private fun registerModeChangedListenerApi31() {
        runCatching {
            val listener = AudioManager.OnModeChangedListener { newMode ->
                handleSystemModeChanged(newMode)
            }
            modeChangedListenerApi31 = listener
            audioManager.addOnModeChangedListener(
                { command -> mainHandler.post(command) },
                listener
            )
        }.onFailure {
            Log.w(TAG, "Failed to register OnModeChangedListener", it)
        }
    }

    @RequiresApi(Build.VERSION_CODES.S)
    private fun unregisterModeChangedListenerApi31() {
        val listener = modeChangedListenerApi31 as? AudioManager.OnModeChangedListener ?: return
        modeChangedListenerApi31 = null
        runCatching { audioManager.removeOnModeChangedListener(listener) }
    }

    @Suppress("DEPRECATION")
    private fun registerLegacyScoReceiverLocked() {
        if (legacyScoReceiver != null) return
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (intent?.action != AudioManager.ACTION_SCO_AUDIO_STATE_UPDATED) return
                val state = intent.getIntExtra(
                    AudioManager.EXTRA_SCO_AUDIO_STATE,
                    AudioManager.SCO_AUDIO_STATE_ERROR
                )
                synchronized(this@TwsAudioRouter) {
                    if (!sessionActive || callMachine.isCallPaused) return
                    legacyScoConnected = (state == AudioManager.SCO_AUDIO_STATE_CONNECTED)
                    val current = _routeInfo.value
                    if (current.deviceType == RouteDeviceType.BLUETOOTH_SCO) {
                        val suffix = when (state) {
                            AudioManager.SCO_AUDIO_STATE_CONNECTED ->
                                if (keepVoiceChannelOpen) "Locked" else "Active"
                            AudioManager.SCO_AUDIO_STATE_CONNECTING -> "Connecting"
                            else -> "Disconnected"
                        }
                        publishRoute(
                            info = current.copy(
                                isScoActive = legacyScoConnected,
                                isVoiceChannelActive = voiceChannelAcquired
                            ),
                            legacyLabel = "${current.displayDeviceName} ($suffix)"
                        )
                    }
                }
            }
        }
        legacyScoReceiver = receiver
        runCatching {
            ContextCompat.registerReceiver(
                appContext,
                receiver,
                IntentFilter(AudioManager.ACTION_SCO_AUDIO_STATE_UPDATED),
                ContextCompat.RECEIVER_NOT_EXPORTED
            )
        }.onFailure {
            legacyScoReceiver = null
            Log.w(TAG, "Failed to register ACTION_SCO_AUDIO_STATE_UPDATED receiver", it)
        }
    }

    private fun unregisterLegacyScoReceiverLocked() {
        val receiver = legacyScoReceiver ?: return
        legacyScoReceiver = null
        runCatching { appContext.unregisterReceiver(receiver) }
    }

    @Suppress("DEPRECATION")
    private fun applyLegacySco() {
        runCatching {
            val outputs = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            val candidates = outputs.map { toCandidate(it) }
            val scoCandidate = candidates.firstOrNull { it.type == RouteDeviceType.BLUETOOTH_SCO }
            val wiredCandidate = candidates.firstOrNull { it.type == RouteDeviceType.WIRED_HEADSET }
            val twsName = findBestConnectedTwsName(candidates)
            val suffix = if (keepVoiceChannelOpen) "Locked" else "Active"

            when (outputMode) {
                AudioOutputMode.SPEAKER -> {
                    if (audioManager.isBluetoothScoOn) {
                        audioManager.isBluetoothScoOn = false
                        audioManager.stopBluetoothSco()
                    }
                    audioManager.isSpeakerphoneOn = true
                    publishRoute(
                        info = AudioRouteInfo(
                            activeMode = outputMode,
                            deviceType = RouteDeviceType.SPEAKER,
                            connectedTwsName = twsName,
                            displayDeviceName = "Phone Speaker",
                            isBluetoothConnected = twsName != null,
                            isCommModeLocked = keepVoiceChannelOpen,
                            isVoiceChannelActive = true
                        ),
                        legacyLabel = "Speaker ($suffix)"
                    )
                }

                AudioOutputMode.EARPIECE -> {
                    if (audioManager.isBluetoothScoOn) {
                        audioManager.isBluetoothScoOn = false
                        audioManager.stopBluetoothSco()
                    }
                    audioManager.isSpeakerphoneOn = false
                    publishRoute(
                        info = AudioRouteInfo(
                            activeMode = outputMode,
                            deviceType = RouteDeviceType.EARPIECE,
                            connectedTwsName = twsName,
                            displayDeviceName = "Earpiece",
                            isBluetoothConnected = twsName != null,
                            isCommModeLocked = keepVoiceChannelOpen,
                            isVoiceChannelActive = true
                        ),
                        legacyLabel = "Earpiece ($suffix)"
                    )
                }

                AudioOutputMode.AUTO, AudioOutputMode.BLUETOOTH -> {
                    if (scoCandidate != null && audioManager.isBluetoothScoAvailableOffCall) {
                        audioManager.startBluetoothSco()
                        audioManager.isBluetoothScoOn = true
                        publishRoute(
                            info = AudioRouteInfo(
                                activeMode = outputMode,
                                deviceType = RouteDeviceType.BLUETOOTH_SCO,
                                connectedTwsName = scoCandidate.displayName,
                                displayDeviceName = scoCandidate.displayName,
                                isScoActive = legacyScoConnected || audioManager.isBluetoothScoOn,
                                isBluetoothConnected = true,
                                isCommModeLocked = keepVoiceChannelOpen,
                                isVoiceChannelActive = true
                            ),
                            legacyLabel = "${scoCandidate.displayName} ($suffix)"
                        )
                    } else {
                        audioManager.isBluetoothScoOn = false
                        val useSpeaker = wiredCandidate == null
                        audioManager.isSpeakerphoneOn = useSpeaker
                        val devType = if (wiredCandidate != null) RouteDeviceType.WIRED_HEADSET else RouteDeviceType.SPEAKER
                        val label = wiredCandidate?.displayName ?: "Phone Speaker"
                        val isFallback = outputMode == AudioOutputMode.BLUETOOTH
                        val fallbackHint = if (isFallback) " (No BT)" else ""
                        publishRoute(
                            info = AudioRouteInfo(
                                activeMode = outputMode,
                                deviceType = devType,
                                connectedTwsName = twsName,
                                displayDeviceName = label,
                                isBluetoothConnected = twsName != null,
                                isCommModeLocked = keepVoiceChannelOpen,
                                isVoiceChannelActive = true,
                                isFallback = isFallback
                            ),
                            legacyLabel = "$label$fallbackHint ($suffix)"
                        )
                    }
                }
            }
        }.onFailure {
            Log.w(TAG, "applyLegacySco failed", it)
        }
    }

    @Suppress("DEPRECATION")
    private fun releaseLegacySco() {
        runCatching {
            if (audioManager.isBluetoothScoOn) {
                audioManager.isBluetoothScoOn = false
                audioManager.stopBluetoothSco()
            }
            audioManager.isSpeakerphoneOn = false
        }
    }

    private fun refreshPassiveRouteInfoLocked() {
        val candidates = queryAvailableCandidatesLocked()
        val passive = selectPassiveCandidate(candidates)
        val twsName = findBestConnectedTwsName(candidates)
        val info = AudioRouteInfo(
            activeMode = outputMode,
            deviceType = passive?.type ?: RouteDeviceType.SPEAKER,
            connectedTwsName = twsName,
            displayDeviceName = passive?.displayName ?: "Phone Speaker",
            isBleAudio = passive?.type == RouteDeviceType.BLE_AUDIO,
            isScoActive = false,
            isBluetoothConnected = twsName != null,
            isCommModeLocked = keepVoiceChannelOpen,
            isVoiceChannelActive = false,
            isCallPaused = callMachine.isCallPaused,
            isFallback = false
        )
        publishRoute(info, legacyLabel = if (sessionActive) "Dynamic (Idle)" else info.displayDeviceName)
    }

    private fun publishPassiveOrDynamicIdleRoute(legacyLabel: String) {
        val candidates = queryAvailableCandidatesLocked()
        val passive = selectPassiveCandidate(candidates)
        val twsName = findBestConnectedTwsName(candidates)
        publishRoute(
            info = AudioRouteInfo(
                activeMode = outputMode,
                deviceType = passive?.type ?: RouteDeviceType.SPEAKER,
                connectedTwsName = twsName,
                displayDeviceName = passive?.displayName ?: "Phone Speaker",
                isBleAudio = passive?.type == RouteDeviceType.BLE_AUDIO,
                isScoActive = false,
                isBluetoothConnected = twsName != null,
                isCommModeLocked = keepVoiceChannelOpen,
                isVoiceChannelActive = false,
                isCallPaused = callMachine.isCallPaused,
                isFallback = false
            ),
            legacyLabel = legacyLabel
        )
    }

    private fun queryAvailableCandidatesLocked(): List<AudioDeviceCandidate> {
        val result = ArrayList<AudioDeviceCandidate>(8)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            runCatching {
                for (d in audioManager.availableCommunicationDevices) {
                    result.add(toCandidate(d))
                }
            }
        }
        runCatching {
            for (d in audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)) {
                val cand = toCandidate(d)
                if (result.none { it.deviceId == cand.deviceId && it.type == cand.type }) {
                    result.add(cand)
                }
            }
        }
        return result
    }

    private fun toCandidate(info: AudioDeviceInfo): AudioDeviceCandidate {
        val type = classifyAudioDeviceType(info.type, Build.VERSION.SDK_INT)
        val name = resolveFriendlyDeviceName(
            rawProductName = info.productName?.toString(),
            deviceType = type,
            deviceModel = Build.MODEL
        )
        return AudioDeviceCandidate(
            deviceId = info.id,
            type = type,
            displayName = name
        )
    }

    private fun toInputCandidate(info: AudioDeviceInfo): InputDeviceCandidate {
        val type = classifyInputDeviceType(info.type, Build.VERSION.SDK_INT)
        val name = resolveFriendlyMicName(
            rawProductName = info.productName?.toString(),
            micType = type,
            deviceModel = Build.MODEL
        )
        return InputDeviceCandidate(
            deviceId = info.id,
            type = type,
            displayName = name
        )
    }

    private fun resolvePreferredInputDeviceLocked(): Pair<AudioDeviceInfo?, MicSnapshot> {
        val inputDevices = runCatching {
            audioManager.getDevices(AudioManager.GET_DEVICES_INPUTS)
        }.getOrDefault(emptyArray())
        val candidates = inputDevices.map { toInputCandidate(it) }
        val selection = selectPreferredMicCandidate(micInputMode, candidates)
        val chosen = selection.primary
        val matchedDevice = if (chosen != null) {
            inputDevices.firstOrNull { it.id == chosen.deviceId }
        } else {
            null
        }
        val snapshot = MicSnapshot(
            micInputMode = micInputMode,
            micDeviceType = chosen?.type ?: MicDeviceType.PHONE_MIC,
            displayMicName = chosen?.displayName ?: "Phone Mic",
            isWiredMicAvailable = candidates.any { it.type == MicDeviceType.WIRED_HEADSET },
            isBluetoothMicAvailable = candidates.any {
                it.type == MicDeviceType.BLE_AUDIO || it.type == MicDeviceType.BLUETOOTH_SCO
            },
            isMicFallback = selection.isFallback
        )
        return matchedDevice to snapshot
    }

    private fun notifyPreferredInputDeviceLocked() {
        val listener = preferredInputDeviceListener ?: return
        val (device, _) = resolvePreferredInputDeviceLocked()
        listener.invoke(device)
    }

    private fun publishRoute(info: AudioRouteInfo, legacyLabel: String) {
        val (_, mic) = resolvePreferredInputDeviceLocked()
        val enriched = info.copy(
            micInputMode = mic.micInputMode,
            micDeviceType = mic.micDeviceType,
            displayMicName = mic.displayMicName,
            isWiredMicAvailable = mic.isWiredMicAvailable,
            isBluetoothMicAvailable = mic.isBluetoothMicAvailable,
            isMicFallback = mic.isMicFallback
        )
        _routeInfo.value = enriched
        onRouteChanged(legacyLabel)
        routeInfoListener.invoke(enriched)
    }

    private data class MicSnapshot(
        val micInputMode: MicInputMode,
        val micDeviceType: MicDeviceType,
        val displayMicName: String,
        val isWiredMicAvailable: Boolean,
        val isBluetoothMicAvailable: Boolean,
        val isMicFallback: Boolean
    )

    /**
     * Pure testable descriptor for an Android input [AudioDeviceInfo].
     */
    data class InputDeviceCandidate(
        val deviceId: Int,
        val type: MicDeviceType,
        val displayName: String
    )

    data class MicSelection(
        val primary: InputDeviceCandidate?,
        val isFallback: Boolean
    )

    /**
     * Pure testable descriptor for an Android [AudioDeviceInfo].
     */
    data class AudioDeviceCandidate(
        val deviceId: Int,
        val type: RouteDeviceType,
        val displayName: String
    ) {
        val isBluetooth: Boolean
            get() = type == RouteDeviceType.BLE_AUDIO ||
                type == RouteDeviceType.BLUETOOTH_SCO ||
                type == RouteDeviceType.BLUETOOTH_A2DP_ONLY
    }

    data class RouteSelection(
        val primary: AudioDeviceCandidate?,
        val secondaryBluetooth: AudioDeviceCandidate?,
        val isFallback: Boolean
    )

    /**
     * Pure state machine governing zero-`READ_PHONE_STATE` cellular/VoIP call interruption and
     * Maps/Waze navigation ducking.
     */
    class CallInterruptionMachine {
        data class Transition(
            val enteredCallPause: Boolean = false,
            val duckingChanged: Boolean = false,
            val isDucked: Boolean = false,
            val scheduleResumeDebounce: Boolean = false,
            val cancelResumeDebounce: Boolean = false
        )

        var isCallPaused: Boolean = false
            private set
        var isDucked: Boolean = false
            private set
        private var inSystemCallMode: Boolean = false
        private var focusLostTransient: Boolean = false
        private var focusLostPermanent: Boolean = false

        fun onAudioFocusChange(focusChange: Int, mapsDuckingEnabled: Boolean): Transition {
            return when (focusChange) {
                AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                    // Maps/Waze prompt: NEVER pause intercom; optionally duck RX by -6 dB
                    val nextDuck = mapsDuckingEnabled
                    val changed = nextDuck != isDucked
                    isDucked = nextDuck
                    Transition(duckingChanged = changed, isDucked = isDucked)
                }

                AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                    focusLostTransient = true
                    val entered = !isCallPaused
                    isCallPaused = true
                    val duckChanged = isDucked
                    isDucked = false
                    Transition(
                        enteredCallPause = entered,
                        duckingChanged = duckChanged,
                        isDucked = false,
                        cancelResumeDebounce = true
                    )
                }

                AudioManager.AUDIOFOCUS_LOSS -> {
                    focusLostPermanent = true
                    val entered = !isCallPaused
                    isCallPaused = true
                    val duckChanged = isDucked
                    isDucked = false
                    Transition(
                        enteredCallPause = entered,
                        duckingChanged = duckChanged,
                        isDucked = false,
                        cancelResumeDebounce = true
                    )
                }

                AudioManager.AUDIOFOCUS_GAIN -> {
                    focusLostTransient = false
                    focusLostPermanent = false
                    val duckChanged = isDucked
                    isDucked = false
                    val shouldScheduleResume = isCallPaused && !inSystemCallMode
                    Transition(
                        duckingChanged = duckChanged,
                        isDucked = false,
                        scheduleResumeDebounce = shouldScheduleResume
                    )
                }

                else -> Transition()
            }
        }

        fun onSystemCallModeChanged(isSystemCallMode: Boolean): Transition {
            inSystemCallMode = isSystemCallMode
            return if (isSystemCallMode) {
                val entered = !isCallPaused
                isCallPaused = true
                val duckChanged = isDucked
                isDucked = false
                Transition(
                    enteredCallPause = entered,
                    duckingChanged = duckChanged,
                    isDucked = false,
                    cancelResumeDebounce = true
                )
            } else {
                val canResume = isCallPaused && !focusLostTransient && !focusLostPermanent
                Transition(scheduleResumeDebounce = canResume)
            }
        }

        fun completeResumeAfterDebounce(): Boolean {
            if (!isCallPaused || inSystemCallMode || focusLostTransient || focusLostPermanent) {
                return false
            }
            isCallPaused = false
            return true
        }

        fun clearDucking() {
            isDucked = false
        }

        fun reset() {
            isCallPaused = false
            isDucked = false
            inSystemCallMode = false
            focusLostTransient = false
            focusLostPermanent = false
        }
    }

    companion object {
        private const val TAG = "TwsAudioRouter"
        const val DYNAMIC_RELEASE_DELAY_MS: Long = 2_000L
        const val DYNAMIC_RESCHEDULE_THROTTLE_MS: Long = 350L
        const val CALL_RESUME_DEBOUNCE_MS: Long = 500L
        const val MODE_DRIFT_DEBOUNCE_MS: Long = 250L
        private const val MAX_MODE_DRIFT_REASSERTS: Int = 3

        // Samsung One UI / Xiaomi HyperOS HfpTransport bounded retry schedule
        val BT_RETRY_DELAYS_MS: LongArray = longArrayOf(300L, 600L, 1_000L)

        // Integer constants mirrored for pure JVM tests without requiring API 30/31/33 stubs
        internal const val DEVICE_TYPE_BLE_HEADSET: Int = 26
        internal const val MODE_CALL_SCREENING_API30: Int = 4
        internal const val MODE_CALL_REDIRECT_API33: Int = 5
        internal const val MODE_COMMUNICATION_REDIRECT_API33: Int = 6

        fun nextRetryDelayMs(attemptIndex: Int): Long? {
            return if (attemptIndex in BT_RETRY_DELAYS_MS.indices) {
                BT_RETRY_DELAYS_MS[attemptIndex]
            } else {
                null
            }
        }

        fun classifyAudioDeviceType(androidDeviceType: Int, sdkInt: Int = Build.VERSION.SDK_INT): RouteDeviceType {
            if (sdkInt >= Build.VERSION_CODES.S && androidDeviceType == DEVICE_TYPE_BLE_HEADSET) {
                return RouteDeviceType.BLE_AUDIO
            }
            return when (androidDeviceType) {
                AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> RouteDeviceType.BLUETOOTH_SCO
                AudioDeviceInfo.TYPE_BLUETOOTH_A2DP -> RouteDeviceType.BLUETOOTH_A2DP_ONLY
                AudioDeviceInfo.TYPE_WIRED_HEADSET,
                AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
                AudioDeviceInfo.TYPE_USB_HEADSET,
                AudioDeviceInfo.TYPE_USB_DEVICE -> RouteDeviceType.WIRED_HEADSET
                AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> RouteDeviceType.SPEAKER
                AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> RouteDeviceType.EARPIECE
                else -> RouteDeviceType.UNKNOWN
            }
        }

        fun classifyInputDeviceType(androidDeviceType: Int, sdkInt: Int = Build.VERSION.SDK_INT): MicDeviceType {
            if (sdkInt >= Build.VERSION_CODES.S && androidDeviceType == DEVICE_TYPE_BLE_HEADSET) {
                return MicDeviceType.BLE_AUDIO
            }
            return when (androidDeviceType) {
                AudioDeviceInfo.TYPE_WIRED_HEADSET,
                AudioDeviceInfo.TYPE_USB_HEADSET,
                AudioDeviceInfo.TYPE_USB_DEVICE -> MicDeviceType.WIRED_HEADSET
                AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> MicDeviceType.BLUETOOTH_SCO
                AudioDeviceInfo.TYPE_BUILTIN_MIC -> MicDeviceType.PHONE_MIC
                else -> MicDeviceType.UNKNOWN
            }
        }

        fun resolveFriendlyMicName(
            rawProductName: String?,
            micType: MicDeviceType,
            deviceModel: String = ""
        ): String {
            val clean = rawProductName?.trim().orEmpty()
            val isGeneric = clean.isBlank() ||
                (deviceModel.isNotBlank() && clean.equals(deviceModel, ignoreCase = true))
            return when (micType) {
                MicDeviceType.WIRED_HEADSET -> if (isGeneric) "Wired / USB Mic" else clean
                MicDeviceType.BLE_AUDIO -> if (isGeneric) "LE Audio Mic" else "$clean Mic"
                MicDeviceType.BLUETOOTH_SCO -> if (isGeneric) "BT TWS Mic" else "$clean Mic"
                MicDeviceType.PHONE_MIC -> "Phone Mic"
                MicDeviceType.UNKNOWN -> if (isGeneric) "Default Mic" else clean
            }
        }

        /**
         * Pure microphone input route selection.
         *
         * - [MicInputMode.AUTO]: Wired/USB Mic -> BLE Audio Mic -> BT SCO Mic -> Phone Mic.
         * - [MicInputMode.WIRED_HEADSET]: Wired/USB Mic (fallback to Phone Mic -> BT Mic).
         * - [MicInputMode.BLUETOOTH]: BLE Audio / BT SCO Mic (fallback to Wired -> Phone Mic).
         * - [MicInputMode.PHONE_MIC]: Built-in Phone Mic (fallback to Wired -> BT Mic).
         */
        fun selectPreferredMicCandidate(
            micInputMode: MicInputMode,
            candidates: List<InputDeviceCandidate>
        ): MicSelection {
            val wired = candidates.firstOrNull { it.type == MicDeviceType.WIRED_HEADSET }
            val ble = candidates.firstOrNull { it.type == MicDeviceType.BLE_AUDIO }
            val sco = candidates.firstOrNull { it.type == MicDeviceType.BLUETOOTH_SCO }
            val phone = candidates.firstOrNull { it.type == MicDeviceType.PHONE_MIC }
            val bt = ble ?: sco

            return when (micInputMode) {
                MicInputMode.AUTO -> MicSelection(
                    primary = wired ?: bt ?: phone,
                    isFallback = false
                )

                MicInputMode.WIRED_HEADSET -> MicSelection(
                    primary = wired ?: phone ?: bt,
                    isFallback = wired == null
                )

                MicInputMode.BLUETOOTH -> MicSelection(
                    primary = bt ?: wired ?: phone,
                    isFallback = bt == null
                )

                MicInputMode.PHONE_MIC -> MicSelection(
                    primary = phone ?: wired ?: bt,
                    isFallback = phone == null
                )
            }
        }

        fun resolveFriendlyDeviceName(
            rawProductName: String?,
            deviceType: RouteDeviceType,
            deviceModel: String = ""
        ): String {
            val clean = rawProductName?.trim().orEmpty()
            val isGeneric = clean.isBlank() ||
                (deviceModel.isNotBlank() && clean.equals(deviceModel, ignoreCase = true))
            return when (deviceType) {
                RouteDeviceType.BLE_AUDIO -> if (isGeneric) "LE Audio TWS" else clean
                RouteDeviceType.BLUETOOTH_SCO,
                RouteDeviceType.BLUETOOTH_A2DP_ONLY -> if (isGeneric) "Bluetooth TWS" else clean
                RouteDeviceType.WIRED_HEADSET -> if (isGeneric) "Wired Headset" else clean
                RouteDeviceType.SPEAKER -> "Phone Speaker"
                RouteDeviceType.EARPIECE -> "Earpiece"
                RouteDeviceType.UNKNOWN -> if (isGeneric) "Audio Device" else clean
            }
        }

        fun isSystemCallAudioMode(mode: Int, sdkInt: Int = Build.VERSION.SDK_INT): Boolean {
            return when (mode) {
                AudioManager.MODE_RINGTONE,
                AudioManager.MODE_IN_CALL -> true
                MODE_CALL_SCREENING_API30 -> sdkInt >= Build.VERSION_CODES.R
                MODE_CALL_REDIRECT_API33,
                MODE_COMMUNICATION_REDIRECT_API33 -> sdkInt >= Build.VERSION_CODES.TIRAMISU
                else -> false
            }
        }

        /**
         * Pure communication-device route selection preferring `BLE_AUDIO` before `BLUETOOTH_SCO`.
         */
        fun selectPreferredCandidate(
            outputMode: AudioOutputMode,
            candidates: List<AudioDeviceCandidate>
        ): RouteSelection {
            val ble = candidates.firstOrNull { it.type == RouteDeviceType.BLE_AUDIO }
            val sco = candidates.firstOrNull { it.type == RouteDeviceType.BLUETOOTH_SCO }
            val wired = candidates.firstOrNull { it.type == RouteDeviceType.WIRED_HEADSET }
            val speaker = candidates.firstOrNull { it.type == RouteDeviceType.SPEAKER }
            val earpiece = candidates.firstOrNull { it.type == RouteDeviceType.EARPIECE }

            val btPrimary = ble ?: sco
            val btSecondary = if (ble != null && sco != null) sco else null

            val chosen = when (outputMode) {
                AudioOutputMode.AUTO,
                AudioOutputMode.BLUETOOTH -> btPrimary ?: wired ?: speaker ?: earpiece
                AudioOutputMode.SPEAKER -> speaker ?: wired ?: btPrimary ?: earpiece
                AudioOutputMode.EARPIECE -> earpiece ?: speaker ?: wired ?: btPrimary
            }

            val isFallback = outputMode == AudioOutputMode.BLUETOOTH && btPrimary == null
            val secondary = if (chosen === ble) btSecondary else null
            return RouteSelection(
                primary = chosen,
                secondaryBluetooth = secondary,
                isFallback = isFallback
            )
        }

        /**
         * Pure passive Lobby device selection (also recognizes `BLUETOOTH_A2DP_ONLY` buds on
         * HyperOS / Android 10-11 before SCO opens).
         */
        fun selectPassiveCandidate(candidates: List<AudioDeviceCandidate>): AudioDeviceCandidate? {
            return candidates.firstOrNull { it.type == RouteDeviceType.BLE_AUDIO }
                ?: candidates.firstOrNull { it.type == RouteDeviceType.BLUETOOTH_SCO }
                ?: candidates.firstOrNull { it.type == RouteDeviceType.BLUETOOTH_A2DP_ONLY }
                ?: candidates.firstOrNull { it.type == RouteDeviceType.WIRED_HEADSET }
                ?: candidates.firstOrNull { it.type == RouteDeviceType.SPEAKER }
                ?: candidates.firstOrNull { it.type == RouteDeviceType.EARPIECE }
        }

        fun findBestConnectedTwsName(candidates: List<AudioDeviceCandidate>): String? {
            val bt = candidates.firstOrNull { it.type == RouteDeviceType.BLE_AUDIO }
                ?: candidates.firstOrNull { it.type == RouteDeviceType.BLUETOOTH_SCO }
                ?: candidates.firstOrNull { it.type == RouteDeviceType.BLUETOOTH_A2DP_ONLY }
            return bt?.displayName
        }
    }
}
