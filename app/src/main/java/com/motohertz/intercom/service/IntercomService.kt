package com.motohertz.intercom.service

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.BatteryManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.support.v4.media.session.MediaSessionCompat
import android.support.v4.media.session.PlaybackStateCompat
import android.util.Log
import android.view.KeyEvent
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.motohertz.intercom.R
import com.motohertz.intercom.audio.AudioEngine
import com.motohertz.intercom.audio.AudioOutputMode
import com.motohertz.intercom.audio.ToneCuePlayer
import com.motohertz.intercom.audio.TwsAudioRouter
import com.motohertz.intercom.core.ImaAdpcmCodec
import com.motohertz.intercom.core.PacketProtocol
import com.motohertz.intercom.core.VoxDetector
import com.motohertz.intercom.data.AppPrefs
import com.motohertz.intercom.data.MicMode
import com.motohertz.intercom.transport.BluetoothRfcommTransport
import com.motohertz.intercom.transport.ConnectionManager
import com.motohertz.intercom.transport.TransportId
import com.motohertz.intercom.transport.TransportPreset
import com.motohertz.intercom.transport.TransportRole
import com.motohertz.intercom.transport.TransportState
import com.motohertz.intercom.transport.WifiDirectTransport
import com.motohertz.intercom.ui.MainActivity
import java.util.concurrent.CopyOnWriteArraySet

/**
 * Persistent Foreground Service orchestrating audio, TWS routing, offline transports,
 * wake locks, notification controls, and MediaSession TWS earbud single-tap control.
 */
class IntercomService : Service() {

    data class SessionSnapshot(
        val isRunning: Boolean = false,
        val role: TransportRole = TransportRole.HOST,
        val roomPin: String = PacketProtocol.DEFAULT_PIN,
        val activeTransport: TransportId? = null,
        val transportState: TransportState = TransportState.STOPPED,
        val statusDetail: String = "Idle",
        val peerConnected: Boolean = false,
        val rttMs: Int? = null,
        val localBatteryTempC: Float? = null,
        val peerBatteryTempC: Float? = null,
        val micMode: MicMode = MicMode.VOX,
        val isMuted: Boolean = false,
        val isPttPressed: Boolean = false,
        val isTransmitting: Boolean = false,
        val isReceiving: Boolean = false,
        val micLevelDb: Float = VoxDetector.MIN_DB,
        val audioRouteLabel: String = "Idle",
        val keepVoiceChannelOpen: Boolean = true,
        val audioOutputMode: AudioOutputMode = AudioOutputMode.AUTO,
        val isLoopbackActive: Boolean = false
    )

    fun interface StateListener {
        fun onSessionStateChanged(snapshot: SessionSnapshot)
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private lateinit var prefs: AppPrefs
    private lateinit var powerGuard: PowerGuard
    private lateinit var twsRouter: TwsAudioRouter
    private lateinit var toneCuePlayer: ToneCuePlayer
    private lateinit var audioEngine: AudioEngine
    private lateinit var connectionManager: ConnectionManager

    private var mediaSession: MediaSessionCompat? = null
    private var sessionRunning: Boolean = false
    private var loopbackRunning: Boolean = false
    private var lastPeerConnectedState: Boolean = false
    private var activeRole: TransportRole? = null
    private var activeRoomPin: String? = null
    private var activeTransportPreset: TransportPreset? = null
    private var activeBtPeerAddress: String? = null

    private val tempPollRunnable = object : Runnable {
        override fun run() {
            if (!sessionRunning) return
            val tempC = readBatteryTempC()
            updateSnapshot { copy(localBatteryTempC = tempC) }
            mainHandler.postDelayed(this, BATTERY_TEMP_POLL_MS)
        }
    }

    override fun onCreate() {
        super.onCreate()
        activeInstance = this
        prefs = AppPrefs(this)
        powerGuard = PowerGuard(this)

        twsRouter = TwsAudioRouter(this) { routeLabel ->
            updateSnapshot { copy(audioRouteLabel = routeLabel) }
        }
        toneCuePlayer = ToneCuePlayer()

        audioEngine = AudioEngine(
            context = this,
            router = twsRouter,
            codec = ImaAdpcmCodec(),
            onEncodedPacket = { packet ->
                if (sessionRunning && !loopbackRunning) {
                    connectionManager.sendAudio(packet)
                }
            },
            onAudioTelemetry = { rmsDb, tx, rx ->
                updateSnapshot(refreshNotification = false) {
                    copy(
                        micLevelDb = rmsDb,
                        isTransmitting = tx,
                        isReceiving = rx
                    )
                }
            }
        )

        val transports = mapOf(
            TransportId.WIFI_DIRECT to WifiDirectTransport(this),
            TransportId.BLUETOOTH_RFCOMM to BluetoothRfcommTransport(this) { prefs.btPeerAddress }
        )

        connectionManager = ConnectionManager(
            transports = transports,
            listener = object : ConnectionManager.ConnectionListener {
                override fun onActiveTransportChanged(
                    id: TransportId?,
                    state: TransportState,
                    detail: String
                ) {
                    val holdWifiLock = sessionRunning &&
                        id == TransportId.WIFI_DIRECT &&
                        state != TransportState.STOPPED &&
                        state != TransportState.ERROR
                    powerGuard.setWifiLockHeld(holdWifiLock)
                    updateSnapshot {
                        copy(
                            activeTransport = id,
                            transportState = state,
                            statusDetail = detail.ifBlank { state.label }
                        )
                    }
                }

                override fun onPeerStatusChanged(
                    peerConnected: Boolean,
                    rttMs: Int?,
                    peerTempC: Float?
                ) {
                    if (sessionRunning && !loopbackRunning && peerConnected != lastPeerConnectedState) {
                        lastPeerConnectedState = peerConnected
                        toneCuePlayer.play(
                            if (peerConnected) ToneCuePlayer.Cue.PEER_CONNECTED
                            else ToneCuePlayer.Cue.PEER_DISCONNECTED
                        )
                    }
                    updateSnapshot {
                        copy(
                            peerConnected = peerConnected,
                            rttMs = rttMs,
                            peerBatteryTempC = peerTempC
                        )
                    }
                }

                override fun onAudioPacketReceived(packet: PacketProtocol.Packet) {
                    audioEngine.onIncomingAudioPacket(packet)
                }
            },
            batteryTempProvider = { currentState.localBatteryTempC }
        )

        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> startSession(loopbackOnly = false)
            ACTION_START_MIC_TEST -> startSession(loopbackOnly = true)
            ACTION_STOP -> stopSessionAndSelf()
            ACTION_TOGGLE_MUTE -> toggleMute()
            ACTION_CYCLE_MODE -> cycleMicMode()
            ACTION_SET_MODE -> {
                val modeName = intent.getStringExtra(EXTRA_MIC_MODE)
                val mode = modeName?.let { runCatching { MicMode.valueOf(it) }.getOrNull() }
                if (mode != null) setMicMode(mode)
            }
            ACTION_RELOAD_CONFIG -> reloadConfigLive()
        }
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        stopSessionInternal()
        runCatching { connectionManager.shutdown() }
        if (activeInstance === this) {
            activeInstance = null
        }
        super.onDestroy()
    }

    private fun startSession(loopbackOnly: Boolean) {
        val config = prefs.loadConfig()
        if (sessionRunning) {
            if (loopbackOnly != loopbackRunning) {
                stopSessionInternal()
            } else {
                reloadConfigLive()
                return
            }
        }

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            Log.e(TAG, "Cannot start IntercomService without RECORD_AUDIO")
            updateSnapshot {
                copy(
                    isRunning = false,
                    transportState = TransportState.ERROR,
                    statusDetail = "Microphone permission required"
                )
            }
            stopSelf()
            return
        }

        sessionRunning = true
        loopbackRunning = loopbackOnly
        lastPeerConnectedState = false
        val initialTemp = readBatteryTempC()

        updateSnapshot(refreshNotification = false) {
            SessionSnapshot(
                isRunning = true,
                role = config.role,
                roomPin = config.roomPin,
                activeTransport = if (loopbackOnly) null else config.transportPreset.orderedTransports().firstOrNull(),
                transportState = if (loopbackOnly) TransportState.CONNECTED else TransportState.STARTING,
                statusDetail = if (loopbackOnly) "Mic Test (Local Loopback)" else "Starting session",
                localBatteryTempC = initialTemp,
                micMode = config.micMode,
                isMuted = false,
                isPttPressed = false,
                keepVoiceChannelOpen = config.keepVoiceChannelOpen,
                audioOutputMode = config.audioOutputMode,
                isLoopbackActive = loopbackOnly
            )
        }

        val notification = buildNotification(currentState)
        try {
            ServiceCompat.startForeground(
                this,
                NOTIFICATION_ID,
                notification,
                computeForegroundServiceTypes()
            )
        } catch (se: SecurityException) {
            Log.e(TAG, "startForeground failed with SecurityException", se)
            sessionRunning = false
            loopbackRunning = false
            updateSnapshot(refreshNotification = false) {
                copy(
                    isRunning = false,
                    transportState = TransportState.ERROR,
                    statusDetail = "Missing background/device permission"
                )
            }
            stopSelf()
            return
        }

        powerGuard.acquireSessionWakeLock()
        toneCuePlayer.enabled = config.soundCuesEnabled
        toneCuePlayer.start()
        twsRouter.startSession(config.keepVoiceChannelOpen, config.audioOutputMode)
        audioEngine.setLoopbackEnabled(loopbackOnly)

        val audioStarted = audioEngine.start(config)
        if (!audioStarted) {
            Log.e(TAG, "AudioEngine failed to start")
            stopSessionAndSelf(errorDetail = "Audio hardware unavailable")
            return
        }

        setupMediaSession()
        if (!loopbackOnly) {
            activeRole = config.role
            activeRoomPin = config.roomPin
            activeTransportPreset = config.transportPreset
            activeBtPeerAddress = config.btPeerAddress
            connectionManager.start(config.role, config.roomPin, config.transportPreset)
        }

        mainHandler.removeCallbacks(tempPollRunnable)
        mainHandler.postDelayed(tempPollRunnable, BATTERY_TEMP_POLL_MS)
    }

    private fun stopSessionAndSelf(errorDetail: String? = null) {
        stopSessionInternal(errorDetail)
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun stopSessionInternal(errorDetail: String? = null) {
        if (!sessionRunning) return
        val wasLoopback = loopbackRunning
        sessionRunning = false
        loopbackRunning = false
        lastPeerConnectedState = false
        activeRole = null
        activeRoomPin = null
        activeTransportPreset = null
        activeBtPeerAddress = null
        mainHandler.removeCallbacks(tempPollRunnable)

        teardownMediaSession()
        audioEngine.setLoopbackEnabled(false)
        runCatching { audioEngine.stop() }
        if (!wasLoopback) {
            runCatching { connectionManager.stop() }
        }
        runCatching { toneCuePlayer.release() }
        runCatching { twsRouter.stopSession() }
        runCatching { powerGuard.releaseAll() }

        val config = prefs.loadConfig()
        updateSnapshot(refreshNotification = false) {
            SessionSnapshot(
                isRunning = false,
                role = config.role,
                roomPin = config.roomPin,
                transportState = if (errorDetail != null) TransportState.ERROR else TransportState.STOPPED,
                micMode = config.micMode,
                localBatteryTempC = readBatteryTempC(),
                keepVoiceChannelOpen = config.keepVoiceChannelOpen,
                audioOutputMode = config.audioOutputMode,
                isLoopbackActive = false,
                statusDetail = errorDetail ?: "Idle"
            )
        }
    }

    private fun toggleMute() {
        if (!sessionRunning) return
        val nextMuted = !audioEngine.isMuted()
        audioEngine.setMuted(nextMuted)
        if (nextMuted) {
            audioEngine.setPttPressed(false)
        }
        toneCuePlayer.play(if (nextMuted) ToneCuePlayer.Cue.MUTED else ToneCuePlayer.Cue.UNMUTED)
        updateSnapshot {
            copy(
                isMuted = nextMuted,
                isPttPressed = if (nextMuted) false else isPttPressed
            )
        }
    }

    private fun cycleMicMode() {
        val nextMode = prefs.micMode.next()
        setMicMode(nextMode)
    }

    private fun setMicMode(mode: MicMode) {
        prefs.micMode = mode
        if (sessionRunning) {
            audioEngine.setMicMode(mode)
            if (mode != MicMode.PTT) {
                audioEngine.setPttPressed(false)
            }
        }
        updateSnapshot {
            copy(
                micMode = mode,
                isPttPressed = if (mode != MicMode.PTT) false else isPttPressed
            )
        }
    }

    private fun setAudioOutputModeInternal(mode: AudioOutputMode) {
        prefs.audioOutputMode = mode
        if (sessionRunning) {
            twsRouter.updateOutputMode(mode)
        }
        updateSnapshot { copy(audioOutputMode = mode) }
    }

    private fun setPttInternal(pressed: Boolean) {
        if (!sessionRunning) return
        if (pressed && audioEngine.isMuted()) return
        val changed = audioEngine.isPttPressed() != pressed
        audioEngine.setPttPressed(pressed)
        if (changed) {
            toneCuePlayer.play(if (pressed) ToneCuePlayer.Cue.PTT_START else ToneCuePlayer.Cue.PTT_END)
        }
        updateSnapshot(refreshNotification = false) { copy(isPttPressed = pressed) }
    }

    private fun reloadConfigLive() {
        val config = prefs.loadConfig()
        if (!sessionRunning) {
            updateSnapshot(refreshNotification = false) {
                copy(
                    role = config.role,
                    roomPin = config.roomPin,
                    micMode = config.micMode,
                    keepVoiceChannelOpen = config.keepVoiceChannelOpen,
                    audioOutputMode = config.audioOutputMode
                )
            }
            return
        }
        toneCuePlayer.enabled = config.soundCuesEnabled
        audioEngine.applyConfig(config)
        twsRouter.updateOutputMode(config.audioOutputMode)
        twsRouter.updateKeepVoiceChannelOpen(config.keepVoiceChannelOpen)

        val connectionChanged = !loopbackRunning && (
            activeRole != config.role ||
                activeRoomPin != config.roomPin ||
                activeTransportPreset != config.transportPreset ||
                activeBtPeerAddress != config.btPeerAddress
            )

        updateSnapshot {
            copy(
                role = config.role,
                roomPin = config.roomPin,
                micMode = config.micMode,
                keepVoiceChannelOpen = config.keepVoiceChannelOpen,
                audioOutputMode = config.audioOutputMode
            )
        }

        if (connectionChanged) {
            activeRole = config.role
            activeRoomPin = config.roomPin
            activeTransportPreset = config.transportPreset
            activeBtPeerAddress = config.btPeerAddress
            lastPeerConnectedState = false
            connectionManager.start(config.role, config.roomPin, config.transportPreset)
        }
    }

    private fun setupMediaSession() {
        teardownMediaSession()
        val session = MediaSessionCompat(this, MEDIA_SESSION_TAG)
        session.setCallback(object : MediaSessionCompat.Callback() {
            override fun onMediaButtonEvent(mediaButtonEvent: Intent): Boolean {
                val keyEvent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    mediaButtonEvent.getParcelableExtra(Intent.EXTRA_KEY_EVENT, KeyEvent::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    mediaButtonEvent.getParcelableExtra(Intent.EXTRA_KEY_EVENT)
                }
                if (keyEvent != null) {
                    when (keyEvent.keyCode) {
                        KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
                        KeyEvent.KEYCODE_HEADSETHOOK,
                        KeyEvent.KEYCODE_MEDIA_PLAY,
                        KeyEvent.KEYCODE_MEDIA_PAUSE -> {
                            if (keyEvent.action == KeyEvent.ACTION_DOWN && keyEvent.repeatCount == 0) {
                                handleTwsTap()
                            }
                            return true
                        }
                    }
                }
                return super.onMediaButtonEvent(mediaButtonEvent)
            }

            override fun onPlay() {
                handleTwsTap()
            }

            override fun onPause() {
                handleTwsTap()
            }
        })

        val playbackState = PlaybackStateCompat.Builder()
            .setActions(
                PlaybackStateCompat.ACTION_PLAY_PAUSE or
                    PlaybackStateCompat.ACTION_PLAY or
                    PlaybackStateCompat.ACTION_PAUSE
            )
            .setState(PlaybackStateCompat.STATE_PLAYING, 0L, 1.0f)
            .build()
        session.setPlaybackState(playbackState)
        session.isActive = true
        mediaSession = session
    }

    private fun handleTwsTap() {
        if (!sessionRunning) return
        if (currentState.micMode == MicMode.PTT) {
            if (audioEngine.isMuted()) {
                toggleMute()
            } else {
                setPttInternal(!audioEngine.isPttPressed())
            }
        } else {
            toggleMute()
        }
    }

    private fun teardownMediaSession() {
        val session = mediaSession ?: return
        mediaSession = null
        runCatching {
            session.isActive = false
            session.release()
        }
    }

    private fun computeForegroundServiceTypes(): Int {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return 0
        var types = 0
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        ) {
            types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        }
        val hasConnectedDevicePerm = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) ==
                PackageManager.PERMISSION_GRANTED ||
                (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                    ContextCompat.checkSelfPermission(this, Manifest.permission.NEARBY_WIFI_DEVICES) ==
                    PackageManager.PERMISSION_GRANTED)
        } else {
            true
        }
        if (hasConnectedDevicePerm) {
            types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
        }
        return types
    }

    private fun createNotificationChannel() {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        val channel = NotificationChannel(
            NOTIFICATION_CHANNEL_ID,
            getString(R.string.notif_channel_name),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = getString(R.string.notif_channel_desc)
            setShowBadge(false)
            setSound(null, null)
        }
        manager.createNotificationChannel(channel)
    }

    private fun buildNotification(snapshot: SessionSnapshot): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val contentPending = PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val muteAction = NotificationCompat.Action(
            0,
            if (snapshot.isMuted) getString(R.string.action_unmute) else getString(R.string.action_mute),
            servicePendingIntent(ACTION_TOGGLE_MUTE, 1)
        )
        val modeAction = NotificationCompat.Action(
            0,
            getString(R.string.notif_mode_btn, snapshot.micMode.label),
            servicePendingIntent(ACTION_CYCLE_MODE, 2)
        )
        val stopAction = NotificationCompat.Action(
            0,
            getString(R.string.action_stop),
            servicePendingIntent(ACTION_STOP, 3)
        )

        val transportLabel = if (snapshot.isLoopbackActive) {
            "Mic Test"
        } else {
            snapshot.activeTransport?.label ?: "Offline"
        }
        val peerLabel = when {
            snapshot.isLoopbackActive -> "Local Loopback (${snapshot.audioOutputMode.label})"
            snapshot.peerConnected -> {
                val rtt = snapshot.rttMs?.let { " • ${it}ms" } ?: ""
                "● Linked$rtt"
            }
            else -> "◌ ${snapshot.statusDetail}"
        }
        val muteSuffix = if (snapshot.isMuted) " • MUTED" else ""

        return NotificationCompat.Builder(this, NOTIFICATION_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle("MotoHertz • $transportLabel")
            .setContentText("${snapshot.micMode.label}$muteSuffix • $peerLabel")
            .setContentIntent(contentPending)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .addAction(muteAction)
            .addAction(modeAction)
            .addAction(stopAction)
            .build()
    }

    private fun servicePendingIntent(action: String, requestCode: Int): PendingIntent {
        val intent = Intent(this, IntercomService::class.java).setAction(action)
        return PendingIntent.getService(
            this,
            requestCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun readBatteryTempC(): Float? {
        val batteryIntent = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            ?: return null
        val tenths = batteryIntent.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE)
        return if (tenths > -1000 && tenths < 1500) tenths / 10f else null
    }

    private fun updateSnapshot(
        refreshNotification: Boolean = true,
        transform: SessionSnapshot.() -> SessionSnapshot
    ) {
        val updated = synchronized(stateLock) {
            val next = currentState.transform()
            currentState = next
            next
        }
        if (refreshNotification && sessionRunning) {
            val nm = getSystemService(NotificationManager::class.java)
            nm?.notify(NOTIFICATION_ID, buildNotification(updated))
        }
        mainHandler.post {
            for (l in listeners) {
                l.onSessionStateChanged(updated)
            }
        }
    }

    companion object {
        private const val TAG = "IntercomService"
        private const val MEDIA_SESSION_TAG = "MotoHertzMediaSession"
        private const val NOTIFICATION_CHANNEL_ID = "motohertz_session_channel"
        private const val NOTIFICATION_ID = 1001
        private const val BATTERY_TEMP_POLL_MS = 5_000L

        const val ACTION_START = "com.motohertz.intercom.action.START"
        const val ACTION_START_MIC_TEST = "com.motohertz.intercom.action.START_MIC_TEST"
        const val ACTION_STOP = "com.motohertz.intercom.action.STOP"
        const val ACTION_TOGGLE_MUTE = "com.motohertz.intercom.action.TOGGLE_MUTE"
        const val ACTION_CYCLE_MODE = "com.motohertz.intercom.action.CYCLE_MODE"
        const val ACTION_SET_MODE = "com.motohertz.intercom.action.SET_MODE"
        const val ACTION_RELOAD_CONFIG = "com.motohertz.intercom.action.RELOAD_CONFIG"
        const val EXTRA_MIC_MODE = "extra_mic_mode"

        private val stateLock = Any()
        private val listeners = CopyOnWriteArraySet<StateListener>()

        @Volatile
        var currentState: SessionSnapshot = SessionSnapshot()
            private set

        @Volatile
        private var activeInstance: IntercomService? = null

        fun addListener(listener: StateListener) {
            listeners.add(listener)
            listener.onSessionStateChanged(currentState)
        }

        fun removeListener(listener: StateListener) {
            listeners.remove(listener)
        }

        fun startSession(context: Context) {
            val intent = Intent(context, IntercomService::class.java).setAction(ACTION_START)
            ContextCompat.startForegroundService(context, intent)
        }

        fun startMicTest(context: Context) {
            val intent = Intent(context, IntercomService::class.java).setAction(ACTION_START_MIC_TEST)
            ContextCompat.startForegroundService(context, intent)
        }

        fun stopSession(context: Context) {
            val intent = Intent(context, IntercomService::class.java).setAction(ACTION_STOP)
            context.startService(intent)
        }

        fun toggleMute(context: Context) {
            val intent = Intent(context, IntercomService::class.java).setAction(ACTION_TOGGLE_MUTE)
            context.startService(intent)
        }

        fun setAudioOutputMode(context: Context, mode: AudioOutputMode) {
            val instance = activeInstance
            if (instance != null) {
                instance.setAudioOutputModeInternal(mode)
            } else {
                AppPrefs(context).audioOutputMode = mode
                val next = synchronized(stateLock) {
                    currentState.copy(audioOutputMode = mode).also { currentState = it }
                }
                for (l in listeners) l.onSessionStateChanged(next)
            }
        }

        fun setMicMode(context: Context, mode: MicMode) {
            val instance = activeInstance
            if (instance != null) {
                instance.setMicMode(mode)
            } else {
                AppPrefs(context).micMode = mode
                val next = synchronized(stateLock) {
                    currentState.copy(micMode = mode).also { currentState = it }
                }
                for (l in listeners) l.onSessionStateChanged(next)
            }
        }

        fun setPttPressed(pressed: Boolean) {
            activeInstance?.setPttInternal(pressed)
        }

        fun reloadConfig(context: Context) {
            val instance = activeInstance
            if (instance != null) {
                instance.reloadConfigLive()
            } else {
                val cfg = AppPrefs(context).loadConfig()
                val next = synchronized(stateLock) {
                    currentState.copy(
                        role = cfg.role,
                        roomPin = cfg.roomPin,
                        micMode = cfg.micMode,
                        keepVoiceChannelOpen = cfg.keepVoiceChannelOpen,
                        audioOutputMode = cfg.audioOutputMode
                    ).also { currentState = it }
                }
                for (l in listeners) l.onSessionStateChanged(next)
            }
        }
    }
}
