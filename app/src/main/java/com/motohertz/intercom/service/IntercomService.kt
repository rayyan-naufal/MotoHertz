package com.motohertz.intercom.service

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.wifi.WifiManager
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.support.v4.media.session.MediaSessionCompat
import android.support.v4.media.session.PlaybackStateCompat
import android.util.Log
import android.view.KeyEvent
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.motohertz.intercom.BuildConfig
import com.motohertz.intercom.R
import com.motohertz.intercom.audio.AudioEngine
import com.motohertz.intercom.audio.AudioOutputMode
import com.motohertz.intercom.audio.MicInputMode
import com.motohertz.intercom.audio.TwsAudioRouter
import com.motohertz.intercom.core.ImaAdpcmCodec
import com.motohertz.intercom.core.PacketProtocol
import com.motohertz.intercom.core.QrPayloadCodec
import com.motohertz.intercom.core.VoxDetector
import com.motohertz.intercom.data.AppPrefs
import com.motohertz.intercom.data.IntercomConfig
import com.motohertz.intercom.data.MicMode
import com.motohertz.intercom.data.RecentRoom
import com.motohertz.intercom.domain.AudioMeterState
import com.motohertz.intercom.domain.AudioRouteInfo
import com.motohertz.intercom.domain.DiagnosticEvent
import com.motohertz.intercom.domain.EarconType
import com.motohertz.intercom.domain.NearbyRoomInfo
import com.motohertz.intercom.domain.NudgeBanner
import com.motohertz.intercom.domain.Participant
import com.motohertz.intercom.domain.QuickFixAction
import com.motohertz.intercom.domain.RiderAvatars
import com.motohertz.intercom.domain.RidingMode
import com.motohertz.intercom.domain.RoomSessionManager
import com.motohertz.intercom.domain.RoomUiState
import com.motohertz.intercom.domain.SessionPhase
import com.motohertz.intercom.domain.ThermalTier
import com.motohertz.intercom.domain.WindFilterLevel
import com.motohertz.intercom.transport.BluetoothRfcommTransport
import com.motohertz.intercom.transport.ConnectionManager
import com.motohertz.intercom.transport.InternetFallbackTransport
import com.motohertz.intercom.transport.LanUdpTransport
import com.motohertz.intercom.transport.NearbyRoomDiscovery
import com.motohertz.intercom.transport.QrConnectionInfo
import com.motohertz.intercom.transport.TransportHints
import com.motohertz.intercom.transport.TransportId
import com.motohertz.intercom.transport.TransportPreset
import com.motohertz.intercom.transport.TransportRole
import com.motohertz.intercom.transport.TransportState
import com.motohertz.intercom.transport.WifiDirectTransport
import com.motohertz.intercom.ui.MainActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.launch
import java.util.concurrent.CopyOnWriteArraySet
import kotlin.math.roundToInt

/**
 * MotoHertz v2 Persistent Foreground Service orchestrating:
 * - Multi-transport offline + optional Internet Relay stack ([LanUdpTransport],
 *   [WifiDirectTransport], [BluetoothRfcommTransport], [InternetFallbackTransport])
 *   through [ConnectionManager] v2.
 * - 2-6 rider group presence, Host star relay & attention nudges via [RoomSessionManager].
 * - Zero-allocation full-duplex voice pipeline via [AudioEngine] v2, [TwsAudioRouter] v2,
 *   and synthesized 9-chime [com.motohertz.intercom.audio.EarconPlayer].
 * - Event-driven thermal & battery protection via [PowerGuard] v2 (0 polling loops) with
 *   automatic `ThermalTier.ECO` & BT multi-peer 40 ms super-frame adaptation.
 * - Lobby-only [NearbyRoomDiscovery] (auto-stopped on room start or screen off).
 * - Screen ON/OFF metering gate (0 Hz UI work in pocket), OS radio-change reconnect hook,
 *   [MediaSessionCompat] TWS earbud tap control, Quick Settings Tile sync, and riding haptics.
 */
class IntercomService : Service(), IntercomController {

    inner class LocalBinder : Binder() {
        fun getController(): IntercomController = this@IntercomService
        fun getService(): IntercomService = this@IntercomService
    }

    @Deprecated("v0.2.0 compat - removed in Phase 3b; observe IntercomController.roomState")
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

    @Deprecated("v0.2.0 compat - removed in Phase 3b; collect IntercomController.roomState")
    fun interface StateListener {
        fun onSessionStateChanged(snapshot: SessionSnapshot)
    }

    private val localBinder = LocalBinder()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private lateinit var prefs: AppPrefs
    private lateinit var powerGuard: PowerGuard
    private lateinit var haptics: HapticFeedbackHelper
    private lateinit var twsRouter: TwsAudioRouter
    private lateinit var audioEngine: AudioEngine
    private lateinit var nearbyDiscovery: NearbyRoomDiscovery
    private lateinit var lanUdpTransport: LanUdpTransport
    private lateinit var wifiDirectTransport: WifiDirectTransport
    private lateinit var btTransport: BluetoothRfcommTransport
    private lateinit var internetTransport: InternetFallbackTransport
    private lateinit var roomSessionManager: RoomSessionManager
    private lateinit var connectionManager: ConnectionManager

    // Pre-allocated wire TX scratch owned strictly by MotoHertz-AudioTX thread (zero alloc!)
    private val txWireBuffer = ByteArray(PacketProtocol.MAX_PACKET_SIZE)

    private val _roomState = MutableStateFlow(RoomUiState())
    override val roomState: StateFlow<RoomUiState> = _roomState.asStateFlow()

    private val _meterState = MutableStateFlow(AudioMeterState())
    override val meterState: StateFlow<AudioMeterState> = _meterState.asStateFlow()

    private val _config = MutableStateFlow(defaultPlaceholderConfig())
    override val config: StateFlow<IntercomConfig> = _config.asStateFlow()

    private val _isMicLoopbackRunning = MutableStateFlow(false)
    override val isMicLoopbackRunning: StateFlow<Boolean> = _isMicLoopbackRunning.asStateFlow()

    private val _isAutoCalibratingVox = MutableStateFlow(false)
    override val isAutoCalibratingVox: StateFlow<Boolean> = _isAutoCalibratingVox.asStateFlow()

    override val diagnostics: StateFlow<List<DiagnosticEvent>>
        get() = connectionManager.diagnostics

    override val nearbyRooms: StateFlow<List<NearbyRoomInfo>>
        get() = nearbyDiscovery.rooms

    override val audioRoute: StateFlow<AudioRouteInfo>
        get() = twsRouter.routeInfo

    override val joinRejection: StateFlow<RoomSessionManager.JoinRejectionEvent?>
        get() = roomSessionManager.joinRejection

    private var mediaSession: MediaSessionCompat? = null

    @Volatile
    private var roomRunning: Boolean = false

    @Volatile
    private var loopbackRunning: Boolean = false

    @Volatile
    private var foregroundPromoted: Boolean = false

    @Volatile
    private var screenOn: Boolean = true

    @Volatile
    private var meterUiVisible: Boolean = false

    @Volatile
    private var lobbyRadarRequested: Boolean = false

    private var activeRole: TransportRole = TransportRole.HOST
    private var activePin: String = PacketProtocol.DEFAULT_PIN
    private var activeRoomName: String = ""
    private var activeHints: TransportHints = TransportHints()
    private var activeOrderedTransports: List<TransportId> = emptyList()
    private var lastPeerConnected: Boolean = false
    private var lastEffectiveThermalTier: ThermalTier = ThermalTier.NORMAL
    private var lastThermalEarconElapsedMs: Long = Long.MIN_VALUE
    private var lastNotificationFingerprint: String = ""
    private var lastTileFingerprint: String = ""

    private val refreshNotificationRunnable = Runnable {
        refreshNotificationNow()
    }

    private val refreshTileRunnable = Runnable {
        IntercomTileService.requestTileUpdate(this@IntercomService)
    }

    private var screenReceiverRegistered: Boolean = false
    private var radioReceiverRegistered: Boolean = false
    private var defaultNetworkCallback: ConnectivityManager.NetworkCallback? = null

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_SCREEN_OFF -> {
                    screenOn = false
                    updateMeterObserver()
                    // Stop Lobby Radar immediately when screen turns off to eliminate pocket heat
                    nearbyDiscovery.stop(clearRooms = false)
                }

                Intent.ACTION_SCREEN_ON -> {
                    screenOn = true
                    updateMeterObserver()
                    if (lobbyRadarRequested && !roomRunning && !loopbackRunning) {
                        nearbyDiscovery.start()
                    }
                }
            }
        }
    }

    private val radioReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (!roomRunning) return
            when (intent?.action) {
                WifiManager.WIFI_STATE_CHANGED_ACTION -> {
                    val state = intent.getIntExtra(
                        WifiManager.EXTRA_WIFI_STATE,
                        WifiManager.WIFI_STATE_UNKNOWN
                    )
                    if (state == WifiManager.WIFI_STATE_ENABLED || state == WifiManager.WIFI_STATE_DISABLED) {
                        connectionManager.onRadioEnvironmentChanged()
                    }
                }

                BluetoothAdapter.ACTION_STATE_CHANGED -> {
                    val state = intent.getIntExtra(
                        BluetoothAdapter.EXTRA_STATE,
                        BluetoothAdapter.ERROR
                    )
                    if (state == BluetoothAdapter.STATE_ON || state == BluetoothAdapter.STATE_OFF) {
                        connectionManager.onRadioEnvironmentChanged()
                    }
                }

                BluetoothDevice.ACTION_BOND_STATE_CHANGED -> {
                    val bond = intent.getIntExtra(
                        BluetoothDevice.EXTRA_BOND_STATE,
                        BluetoothDevice.BOND_NONE
                    )
                    if (bond == BluetoothDevice.BOND_BONDED) {
                        connectionManager.onRadioEnvironmentChanged()
                    }
                }
            }
        }
    }

    // -------------------------------------------------------------------------
    // Android Service Lifecycle
    // -------------------------------------------------------------------------

    override fun onCreate() {
        super.onCreate()
        activeInstance = this

        prefs = AppPrefs(this)
        val initialConfig = prefs.loadConfig()
        _config.value = initialConfig

        powerGuard = PowerGuard(this)
        haptics = HapticFeedbackHelper(this).apply {
            enabled = initialConfig.hapticFeedbackEnabled
        }
        nearbyDiscovery = NearbyRoomDiscovery(this)

        val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
        screenOn = runCatching { pm?.isInteractive }.getOrNull() ?: true

        twsRouter = TwsAudioRouter(
            context = this,
            onRouteInfoChanged = { routeInfo ->
                handleAudioRouteChanged(routeInfo)
            },
            onCallInterruptionChanged = { isCallPaused ->
                handleCallInterruptionChanged(isCallPaused)
            },
            onDuckingChanged = { isDucked ->
                audioEngine.setRxDucking(isDucked)
            }
        )

        audioEngine = AudioEngine(
            context = this,
            router = twsRouter,
            codec = ImaAdpcmCodec(),
            onEncodedFrameZeroAlloc = AudioEngine.EncodedFrameListener { codecType, flags, seq, timestampMs, payload, payloadOffset, payloadLength ->
                // Zero-allocation audio TX bridge: pause outgoing peer audio during local loopback
                if (!roomRunning || loopbackRunning) return@EncodedFrameListener
                val senderId = roomSessionManager.localPeerId.value
                if (senderId == PacketProtocol.SENDER_UNASSIGNED) return@EncodedFrameListener
                val totalLen = PacketProtocol.encodeAudioInto(
                    dest = txWireBuffer,
                    senderId = senderId,
                    seq = seq,
                    timestampMs = timestampMs,
                    flags = flags,
                    adpcmData = payload,
                    adpcmOffset = payloadOffset,
                    adpcmLength = payloadLength,
                    type = codecType
                )
                roomSessionManager.sendLocalAudioRaw(txWireBuffer, 0, totalLen)
            },
            onAudioMeterUpdate = { meter ->
                _meterState.value = meter
                updateLegacySnapshot(refreshNotification = false) {
                    copy(micLevelDb = meter.rmsDbfs)
                }
            },
            onTransmitStateChanged = { isTx ->
                if (roomRunning) {
                    roomSessionManager.updateLocalState(isTalking = isTx)
                }
                updateRoomState(refreshNotification = false) {
                    copy(
                        isTransmitting = isTx,
                        isVoxOpen = localMicMode == MicMode.VOX && isTx
                    )
                }
            },
            onActiveSpeakersChanged = { activeIds, count ->
                val rxActive = count > 0
                updateRoomState(refreshNotification = true) {
                    copy(isReceiving = rxActive)
                }
            }
        )
        audioEngine.setMeterObserverEnabled(false)

        lanUdpTransport = LanUdpTransport(this)
        wifiDirectTransport = WifiDirectTransport(this)
        btTransport = BluetoothRfcommTransport(this) {
            activeHints.btMacAddress.ifBlank { prefs.btPeerAddress }
        }
        internetTransport = InternetFallbackTransport(
            context = this,
            relayUrlProvider = { activeHints.internetRelayUrl.ifBlank { prefs.internetRelayUrl } },
            roomCodeProvider = { activeHints.internetRoomCode.ifBlank { prefs.internetRoomCode } }
        )

        roomSessionManager = RoomSessionManager()
        roomSessionManager.setListener(object : RoomSessionManager.Listener {
            override fun onAudioFrameForPlayback(
                senderId: Int,
                seq: Int,
                timestampMs: Int,
                flags: Byte,
                payload: ByteArray,
                payloadOffset: Int,
                payloadLength: Int
            ) {
                if (roomRunning && !loopbackRunning) {
                    audioEngine.onIncomingAudioFrame(
                        senderId = senderId,
                        codecType = PacketProtocol.TYPE_AUDIO_ADPCM,
                        seq = seq,
                        flags = flags,
                        payload = payload,
                        payloadOffset = payloadOffset,
                        payloadLength = payloadLength
                    )
                }
            }

            override fun onPeerJoined(participant: Participant) {
                if (roomRunning && !loopbackRunning) {
                    audioEngine.playEarcon(EarconType.PEER_JOINED)
                    haptics.onPeerJoined()
                    recordCurrentRecentRoom(partnerOverride = participant.displayName)
                    refreshHostTransportMetadata()
                    refreshAudioFramingPolicy()
                }
            }

            override fun onPeerLeft(participant: Participant, reason: String) {
                audioEngine.removeRemotePeer(participant.peerId)
                if (roomRunning && !loopbackRunning) {
                    audioEngine.playEarcon(EarconType.PEER_LEFT)
                    haptics.onPeerLeft()
                    refreshHostTransportMetadata()
                    refreshAudioFramingPolicy()
                }
            }

            override fun onJoinRejected(reasonCode: Byte, message: String) {
                if (roomRunning) {
                    audioEngine.playEarcon(EarconType.LINK_DROPPED)
                    haptics.onLinkDropped()
                    updateRoomState(refreshNotification = true) {
                        copy(statusDetail = message)
                    }
                }
            }

            override fun onNudgeReceived(banner: NudgeBanner) {
                if (roomRunning) {
                    audioEngine.playEarcon(EarconType.ATTENTION_NUDGE)
                    haptics.onNudgeReceived()
                }
            }

            override fun onHostClosedRoom() {
                if (roomRunning) {
                    audioEngine.playEarcon(EarconType.PEER_LEFT)
                    haptics.onPeerLeft()
                    mainHandler.post { leaveRoom() }
                }
            }
        })

        val transports = mapOf(
            TransportId.LAN_UDP to lanUdpTransport,
            TransportId.WIFI_DIRECT to wifiDirectTransport,
            TransportId.BLUETOOTH_RFCOMM to btTransport,
            TransportId.INTERNET_RELAY to internetTransport
        )

        connectionManager = ConnectionManager(
            transports = transports,
            listener = object : ConnectionManager.ConnectionListener {
                override fun onActiveTransportChanged(
                    id: TransportId?,
                    state: TransportState,
                    detail: String
                ) {
                    powerGuard.updateWifiLock(
                        sessionActive = roomRunning,
                        activeTransport = id,
                        transportState = state
                    )
                    if (roomRunning && id != null) {
                        roomSessionManager.updateLocalState(activeTransport = id)
                    }
                    val clientJoined = roomSessionManager.isJoined.value
                    updateRoomState(refreshNotification = true) {
                        val nextPhase = when {
                            !roomRunning && loopbackRunning -> SessionPhase.LOOPBACK_TEST
                            !roomRunning -> SessionPhase.LOBBY
                            isHost || clientJoined -> SessionPhase.ACTIVE
                            else -> SessionPhase.CONNECTING
                        }
                        copy(
                            phase = nextPhase,
                            activeTransport = id,
                            transportState = state,
                            transportHealth = IntercomControllerHelpers.computeTransportHealth(
                                phase = nextPhase,
                                transportState = state,
                                connectedPeerCount = connectedPeerCount,
                                isHost = isHost,
                                rttMs = rttMs
                            ),
                            statusDetail = detail.ifBlank { state.label }
                        )
                    }
                    refreshAudioFramingPolicy()
                }

                override fun onPeerStatusChanged(
                    peerConnected: Boolean,
                    rttMs: Int?,
                    peerTempC: Float?
                ) {
                    if (roomRunning && !loopbackRunning && peerConnected != lastPeerConnected) {
                        lastPeerConnected = peerConnected
                        if (peerConnected) {
                            audioEngine.playEarcon(EarconType.PEER_JOINED)
                            haptics.onLinkRestored()
                        } else {
                            audioEngine.playEarcon(EarconType.LINK_DROPPED)
                            haptics.onLinkDropped()
                        }
                    }
                    val clientJoined = roomSessionManager.isJoined.value
                    updateRoomState(refreshNotification = true) {
                        val nextPhase = when {
                            !roomRunning && loopbackRunning -> SessionPhase.LOOPBACK_TEST
                            !roomRunning -> SessionPhase.LOBBY
                            isHost || clientJoined -> SessionPhase.ACTIVE
                            else -> SessionPhase.CONNECTING
                        }
                        copy(
                            phase = nextPhase,
                            rttMs = rttMs ?: this.rttMs,
                            transportHealth = IntercomControllerHelpers.computeTransportHealth(
                                phase = nextPhase,
                                transportState = transportState,
                                connectedPeerCount = connectedPeerCount,
                                isHost = isHost,
                                rttMs = rttMs ?: this.rttMs
                            )
                        )
                    }
                    updateLegacySnapshot(refreshNotification = false) {
                        copy(
                            peerConnected = peerConnected,
                            rttMs = rttMs,
                            peerBatteryTempC = peerTempC
                        )
                    }
                }

                override fun onAudioPacketReceived(packet: PacketProtocol.Packet) {
                    if (roomRunning && !loopbackRunning) {
                        audioEngine.onIncomingAudioPacket(packet)
                    }
                }
            },
            batteryTempProvider = { powerGuard.thermalState.value.batteryTempC },
            thermalTierProvider = { effectiveThermalTier(powerGuard.thermalState.value.tier) },
            roomSessionManager = roomSessionManager,
            perTransportConnectTimeoutsMs = ConnectionManager.SMART_CONNECT_TIMEOUTS_MS
        )

        val initialThermalTier = effectiveThermalTier(powerGuard.thermalState.value.tier)
        _roomState.value = RoomUiState(
            phase = SessionPhase.LOBBY,
            roomName = initialConfig.roomName,
            roomPin = initialConfig.roomPin,
            isHost = initialConfig.role == TransportRole.HOST,
            localMicMode = initialConfig.micMode,
            audioRouteInfo = twsRouter.routeInfo.value,
            recentRooms = prefs.recentRooms,
            isEcoMode = initialThermalTier == ThermalTier.ECO,
            thermalTier = initialThermalTier,
            localTempC = powerGuard.thermalState.value.batteryTempC
        )
        publishSharedState(_roomState.value)

        runCatching { createNotificationChannel() }
            .onFailure { Log.w(TAG, "createNotificationChannel failed", it) }
        runCatching { registerSystemReceivers() }
            .onFailure { Log.w(TAG, "registerSystemReceivers failed", it) }
        runCatching {
            powerGuard.startMonitoring { snapshot ->
                handleThermalSnapshotChanged(snapshot)
            }
        }.onFailure { Log.w(TAG, "powerGuard.startMonitoring failed", it) }
        runCatching {
            twsRouter.setPreferredInputDeviceListener { device ->
                audioEngine.updatePreferredInputDevice(device)
            }
            twsRouter.updateMicInputMode(initialConfig.micInputMode)
            twsRouter.startPassiveMonitoring()
        }
            .onFailure { Log.w(TAG, "twsRouter.startPassiveMonitoring failed", it) }

        observeEngineFlows()

        _controllerFlow.value = this
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                val cfg = prefs.loadConfig()
                if (cfg.role == TransportRole.HOST) {
                    createRoom(cfg.roomName, cfg.roomPin, cfg.transportPreset)
                } else {
                    joinRoom(
                        pin = cfg.roomPin,
                        hints = TransportHints(
                            roomName = cfg.roomName,
                            btMacAddress = cfg.btPeerAddress,
                            lanHostIp = cfg.directIpHost,
                            lanPort = cfg.directIpPort,
                            internetRoomCode = cfg.internetRoomCode,
                            internetRelayUrl = cfg.internetRelayUrl
                        ),
                        roomName = cfg.roomName
                    )
                }
                if (!foregroundPromoted) {
                    stopSelf()
                }
            }

            ACTION_START_MIC_TEST -> {
                startMicLoopbackTest()
                if (!foregroundPromoted) {
                    stopSelf()
                }
            }
            ACTION_STOP, ACTION_LEAVE_ROOM -> {
                leaveRoom()
                if (loopbackRunning) stopMicLoopbackTest()
            }
            ACTION_TOGGLE_MUTE -> toggleMute()
            ACTION_CYCLE_MODE -> cycleMicMode()
            ACTION_SET_MODE -> {
                val modeName = intent.getStringExtra(EXTRA_MIC_MODE)
                val mode = modeName?.let { runCatching { MicMode.valueOf(it) }.getOrNull() }
                if (mode != null) setMicMode(mode)
            }
            ACTION_RELOAD_CONFIG -> reloadConfigFromPrefs()
            ACTION_KEEP_ALIVE -> Unit
        }
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder = localBinder

    override fun onDestroy() {
        mainHandler.removeCallbacks(refreshNotificationRunnable)
        mainHandler.removeCallbacks(refreshTileRunnable)
        stopAllSessionsInternal()
        runCatching { nearbyDiscovery.stop(clearRooms = true) }
        unregisterSystemReceivers()
        runCatching { powerGuard.releaseAndStopMonitoring() }
        runCatching { twsRouter.stopPassiveMonitoring() }
        runCatching { twsRouter.stopSession() }
        runCatching { audioEngine.earconPlayer.releasePreview() }
        runCatching { connectionManager.shutdown() }
        runCatching { btTransport.shutdown() }
        runCatching { internetTransport.shutdown() }
        serviceScope.cancel()
        if (_controllerFlow.value === this) {
            _controllerFlow.value = null
        }
        if (activeInstance === this) {
            activeInstance = null
        }
        IntercomTileService.requestTileUpdate(this)
        super.onDestroy()
    }

    // -------------------------------------------------------------------------
    // IntercomController — Room lifecycle
    // -------------------------------------------------------------------------

    override fun createRoom(roomName: String, pin: String, preset: TransportPreset?) {
        val normPin = PacketProtocol.normalizePin(pin)
        val cleanName = roomName.trim().take(AppPrefs.MAX_ROOM_NAME_LEN)
        prefs.role = TransportRole.HOST
        prefs.roomPin = normPin
        prefs.roomName = cleanName
        if (preset != null) {
            prefs.transportPreset = preset
        }
        val cfg = refreshConfigFromPrefs()
        val hints = TransportHints(
            roomName = cleanName,
            hostName = cfg.riderCallsign,
            internetRoomCode = cfg.internetRoomCode,
            internetRelayUrl = cfg.internetRelayUrl
        )
        startRoomSession(
            role = TransportRole.HOST,
            pin = normPin,
            roomName = cleanName,
            hints = hints,
            orderedTransports = resolveOrderedTransports(cfg, hints, preset)
        )
    }

    override fun joinRoom(pin: String, hints: TransportHints, roomName: String) {
        val normPin = PacketProtocol.normalizePin(pin)
        val effectiveRoomName = roomName.trim().ifBlank { hints.roomName.trim() }
            .take(AppPrefs.MAX_ROOM_NAME_LEN)
        prefs.role = TransportRole.CLIENT
        prefs.roomPin = normPin
        if (effectiveRoomName.isNotEmpty()) {
            prefs.roomName = effectiveRoomName
        }
        if (hints.btMacAddress.isNotBlank()) {
            prefs.btPeerAddress = hints.btMacAddress
        }
        if (hints.lanHostIp.isNotBlank()) {
            prefs.directIpHost = hints.lanHostIp
            prefs.directIpPort = hints.lanPort
        }
        if (hints.internetRoomCode.isNotBlank()) {
            prefs.internetRoomCode = hints.internetRoomCode
        }
        if (hints.internetRelayUrl.isNotBlank()) {
            prefs.internetRelayUrl = hints.internetRelayUrl
        }
        val cfg = refreshConfigFromPrefs()
        val effectiveHints = hints.copy(
            roomName = effectiveRoomName,
            internetRoomCode = hints.internetRoomCode.ifBlank { cfg.internetRoomCode },
            internetRelayUrl = hints.internetRelayUrl.ifBlank { cfg.internetRelayUrl }
        )
        startRoomSession(
            role = TransportRole.CLIENT,
            pin = normPin,
            roomName = effectiveRoomName,
            hints = effectiveHints,
            orderedTransports = resolveOrderedTransports(cfg, effectiveHints, presetOverride = null)
        )
    }

    override fun joinFromQr(payload: QrPayloadCodec.JoinPayload) {
        val hints = IntercomControllerHelpers.buildHintsFromQr(payload)
        joinRoom(
            pin = payload.pin,
            hints = hints,
            roomName = payload.roomName
        )
    }

    override fun joinNearbyRoom(room: NearbyRoomInfo, pinOverride: String) {
        val resolvedPin = pinOverride.trim().ifBlank { room.roomPin.ifBlank { prefs.roomPin } }
        val hints = IntercomControllerHelpers.buildHintsForNearbyRoom(room, resolvedPin)
        val cfg = refreshConfigFromPrefs()
        // Prioritize the exact transport where the room was discovered first!
        val base = resolveOrderedTransports(cfg, hints, presetOverride = null)
        val prioritized = (listOf(room.transport) + base).distinct()
        prefs.role = TransportRole.CLIENT
        prefs.roomPin = PacketProtocol.normalizePin(resolvedPin)
        if (room.roomName.isNotBlank()) {
            prefs.roomName = room.roomName
        }
        refreshConfigFromPrefs()
        startRoomSession(
            role = TransportRole.CLIENT,
            pin = PacketProtocol.normalizePin(resolvedPin),
            roomName = room.roomName,
            hints = hints,
            orderedTransports = prioritized
        )
    }

    override fun quickReconnect(recent: RecentRoom) {
        if (recent.wasHost) {
            createRoom(roomName = recent.roomName, pin = recent.roomPin)
        } else {
            val hints = TransportHints(
                roomName = recent.roomName,
                hostName = recent.partnerName,
                lanHostIp = recent.lanIp,
                lanPort = recent.lanPort,
                btMacAddress = recent.btAddress,
                internetRoomCode = recent.internetRoomCode
            )
            joinRoom(pin = recent.roomPin, hints = hints, roomName = recent.roomName)
        }
    }

    override fun leaveRoom() {
        if (!roomRunning && !loopbackRunning) return
        stopAllSessionsInternal()
        demoteFromForegroundAndStopIfIdle()
        if (lobbyRadarRequested && screenOn) {
            nearbyDiscovery.start()
        }
        IntercomTileService.requestTileUpdate(this)
    }

    override fun retryConnection() {
        if (!roomRunning) return
        connectionManager.onRadioEnvironmentChanged()
    }

    // -------------------------------------------------------------------------
    // IntercomController — Lobby radar, Solo Mic Test & Meter visibility
    // -------------------------------------------------------------------------

    override fun setLobbyRadarActive(active: Boolean) {
        lobbyRadarRequested = active
        if (active && !roomRunning && !loopbackRunning && screenOn) {
            if (!nearbyDiscovery.isScanning.value) {
                nearbyDiscovery.start()
            }
        } else {
            nearbyDiscovery.stop(clearRooms = false)
        }
    }

    override fun refreshNearbyRooms() {
        if (!roomRunning && !loopbackRunning && screenOn) {
            nearbyDiscovery.refresh()
        }
    }

    override fun startMicLoopbackTest() {
        val cfg = refreshConfigFromPrefs()
        if (!hasRecordAudioPermission()) {
            updateRoomState(refreshNotification = false) {
                copy(
                    statusDetail = "Microphone permission required",
                    quickFixes = (quickFixes + QuickFixAction.GRANT_PERMISSIONS).distinct()
                )
            }
            return
        }

        // Case 1: Active room already running -> safe local loopback pausing outgoing peer audio
        if (roomRunning) {
            loopbackRunning = true
            audioEngine.setLoopbackEnabled(true)
            _isMicLoopbackRunning.value = true
            updateMeterObserver()
            updateRoomState(refreshNotification = true) {
                copy(isLoopbackActive = true)
            }
            return
        }

        // Case 2: Lobby solo mic & TWS test (0 radio activity)
        nearbyDiscovery.stop(clearRooms = false)
        loopbackRunning = true
        _isMicLoopbackRunning.value = true

        updateRoomState(refreshNotification = false) {
            copy(
                phase = SessionPhase.LOOPBACK_TEST,
                statusDetail = "Solo Mic & TWS Loopback Test",
                isLoopbackActive = true,
                isMuted = false,
                isPttPressed = false
            )
        }

        if (!promoteToForeground()) {
            loopbackRunning = false
            _isMicLoopbackRunning.value = false
            updateRoomState(refreshNotification = false) {
                copy(
                    phase = SessionPhase.LOBBY,
                    isLoopbackActive = false,
                    statusDetail = "Missing foreground service permission"
                )
            }
            demoteFromForegroundAndStopIfIdle()
            return
        }
        keepStartedForActiveSession()

        powerGuard.acquireSessionWakeLock()
        twsRouter.startSession(
            cfg.keepVoiceChannelOpen,
            cfg.audioOutputMode,
            cfg.mapsDuckingEnabled,
            cfg.micInputMode
        )
        val started = audioEngine.startSoloLoopbackTest(cfg)
        if (!started) {
            stopMicLoopbackTest()
            updateRoomState(refreshNotification = false) {
                copy(statusDetail = "Audio hardware unavailable")
            }
            return
        }
        updateMeterObserver()
        IntercomTileService.requestTileUpdate(this)
    }

    override fun stopMicLoopbackTest() {
        if (!loopbackRunning) return
        loopbackRunning = false
        _isMicLoopbackRunning.value = false
        _isAutoCalibratingVox.value = false
        audioEngine.cancelAutoFloorCalibration()

        if (roomRunning) {
            // Returning to live room TX
            audioEngine.setLoopbackEnabled(false)
            updateMeterObserver()
            updateRoomState(refreshNotification = true) {
                copy(isLoopbackActive = false)
            }
            return
        }

        // Ending Lobby solo mic test
        runCatching { audioEngine.stopSoloLoopbackTest() }
        runCatching { twsRouter.stopSession() }
        runCatching { powerGuard.releaseAll() }
        updateMeterObserver()

        updateRoomState(refreshNotification = false) {
            copy(
                phase = SessionPhase.LOBBY,
                statusDetail = "Idle",
                isLoopbackActive = false,
                isTransmitting = false,
                isReceiving = false,
                isVoxOpen = false
            )
        }
        demoteFromForegroundAndStopIfIdle()
        if (lobbyRadarRequested && screenOn) {
            nearbyDiscovery.start()
        }
        IntercomTileService.requestTileUpdate(this)
    }

    override fun setMeterUiVisible(visible: Boolean) {
        meterUiVisible = visible
        updateMeterObserver()
    }

    // -------------------------------------------------------------------------
    // IntercomController — Voice, Wind DSP & TWS Audio controls
    // -------------------------------------------------------------------------

    override fun setMicMode(mode: MicMode) {
        val effectiveMode = if (mode == MicMode.OPEN_MIC &&
            effectiveThermalTier(powerGuard.thermalState.value.tier) == ThermalTier.ECO &&
            _config.value.thermalEcoAutoEnabled
        ) {
            MicMode.VOX
        } else {
            mode
        }
        prefs.micMode = effectiveMode
        refreshConfigFromPrefs()

        if (roomRunning || loopbackRunning) {
            audioEngine.setMicMode(effectiveMode)
            if (effectiveMode != MicMode.PTT) {
                audioEngine.setPttPressed(false)
            }
        }
        if (roomRunning) {
            roomSessionManager.updateLocalState(micMode = effectiveMode)
        }
        updateRoomState(refreshNotification = true) {
            copy(
                localMicMode = effectiveMode,
                isPttPressed = if (effectiveMode != MicMode.PTT) false else isPttPressed
            )
        }
    }

    override fun toggleMute() {
        val nextMuted = !audioEngine.isMuted()
        setMuted(nextMuted)
    }

    override fun setMuted(muted: Boolean) {
        if (!roomRunning && !loopbackRunning) return
        val changed = audioEngine.isMuted() != muted
        audioEngine.setMuted(muted)
        if (muted) {
            audioEngine.setPttPressed(false)
        }
        if (roomRunning) {
            roomSessionManager.updateLocalState(
                isMuted = muted,
                isTalking = if (muted) false else null
            )
        }
        if (changed) {
            audioEngine.playEarcon(if (muted) EarconType.MIC_MUTED else EarconType.MIC_UNMUTED)
            haptics.onMuteToggled(muted)
        }
        updateRoomState(refreshNotification = true) {
            copy(
                isMuted = muted,
                isPttPressed = if (muted) false else isPttPressed,
                isTransmitting = if (muted) false else isTransmitting
            )
        }
        IntercomTileService.requestTileUpdate(this)
    }

    override fun setPttPressed(pressed: Boolean) {
        if (!roomRunning && !loopbackRunning) return
        if (pressed && audioEngine.isMuted()) return
        val changed = audioEngine.isPttPressed() != pressed
        audioEngine.setPttPressed(pressed)
        if (changed) {
            audioEngine.playEarcon(if (pressed) EarconType.PTT_OPEN else EarconType.PTT_CLOSE)
            if (pressed) haptics.onPttDown() else haptics.onPttUp()
        }
        updateRoomState(refreshNotification = false) {
            copy(isPttPressed = pressed)
        }
    }

    override fun sendNudge(targetPeerId: Int) {
        if (!roomRunning) return
        val resolvedTarget = if (targetPeerId <= 0) PacketProtocol.SENDER_BROADCAST else targetPeerId
        val sent = roomSessionManager.sendNudge(
            targetPeerId = resolvedTarget,
            kind = PacketProtocol.NUDGE_ATTENTION_CHIME
        )
        if (sent) {
            haptics.onPttDown()
        }
    }

    override fun cycleMicMode() {
        val next = _config.value.micMode.next()
        setMicMode(next)
        haptics.onPttUp()
    }

    override fun updateOutputMode(mode: AudioOutputMode) {
        prefs.audioOutputMode = mode
        refreshConfigFromPrefs()
        if (roomRunning || loopbackRunning) {
            twsRouter.updateOutputMode(mode)
        }
        updateLegacySnapshot(refreshNotification = false) { copy(audioOutputMode = mode) }
    }

    override fun updateMicInputMode(mode: MicInputMode) {
        prefs.micInputMode = mode
        refreshConfigFromPrefs()
        twsRouter.updateMicInputMode(mode)
    }

    override fun setKeepCommModeOpen(enabled: Boolean) {
        prefs.keepVoiceChannelOpen = enabled
        refreshConfigFromPrefs()
        if (roomRunning || loopbackRunning) {
            twsRouter.updateKeepVoiceChannelOpen(enabled)
        }
        updateLegacySnapshot(refreshNotification = false) { copy(keepVoiceChannelOpen = enabled) }
    }

    override fun updateWindFilter(level: WindFilterLevel) {
        prefs.windFilterLevel = level
        refreshConfigFromPrefs()
        audioEngine.updateWindFilter(level)
    }

    override fun updateVoxThresholdDbfs(dbfs: Float) {
        val clamped = dbfs.roundToInt().coerceIn(
            VoxDetector.MIN_THRESHOLD_DB.toInt(),
            VoxDetector.MAX_THRESHOLD_DB.toInt()
        )
        prefs.voxThresholdDb = clamped
        refreshConfigFromPrefs()
        audioEngine.updateVoxThresholdDbfs(clamped)
    }

    override fun updateVoxHangoverMs(ms: Int) {
        val clamped = ms.coerceIn(AppPrefs.MIN_VOX_HANGOVER_MS, AppPrefs.MAX_VOX_HANGOVER_MS)
        prefs.voxHangoverMs = clamped
        refreshConfigFromPrefs()
        audioEngine.updateVoxHangoverMs(clamped)
    }

    override fun updateAdaptiveWindFloor(enabled: Boolean) {
        prefs.adaptiveWindFloor = enabled
        refreshConfigFromPrefs()
        audioEngine.updateAdaptiveWindFloor(enabled)
    }

    override fun updateMicGain(gain: Float) {
        val percent = IntercomControllerHelpers.normalizeMicGainToPercent(gain)
        prefs.micGainPercent = percent
        refreshConfigFromPrefs()
        audioEngine.updateMicGain(percent)
    }

    override fun startAutoSetVoxFloor() {
        if (_isAutoCalibratingVox.value) return
        if (!roomRunning && !loopbackRunning) {
            startMicLoopbackTest()
            if (!loopbackRunning) return
        }
        _isAutoCalibratingVox.value = true
        audioEngine.startAutoFloorCalibration { recommendedDb, _ ->
            mainHandler.post {
                _isAutoCalibratingVox.value = false
                updateVoxThresholdDbfs(recommendedDb.toFloat())
                audioEngine.playEarcon(EarconType.MIC_UNMUTED)
                haptics.onPttUp()
            }
        }
    }

    override fun playEarconPreview(type: EarconType) {
        val wasEnabled = audioEngine.earconPlayer.enabled
        audioEngine.earconPlayer.enabled = true
        if (roomRunning || loopbackRunning) {
            audioEngine.playEarcon(type)
        } else {
            audioEngine.earconPlayer.previewStandalone(type)
        }
        audioEngine.earconPlayer.enabled = wasEnabled
    }

    // -------------------------------------------------------------------------
    // IntercomController — Riding, profile, settings & diagnostics
    // -------------------------------------------------------------------------

    override fun setRidingMode(mode: RidingMode) {
        val prev = _roomState.value.ridingMode
        if (prev == RidingMode.POCKET_LOCK && mode == RidingMode.NONE) {
            haptics.onPocketUnlockComplete()
        }
        if (roomRunning) {
            roomSessionManager.updateLocalState(isPocketLocked = mode == RidingMode.POCKET_LOCK)
        }
        updateRoomState(refreshNotification = false) {
            copy(ridingMode = mode)
        }
    }

    override fun handleVolumeDownKey(isDown: Boolean): Boolean {
        if (!roomRunning || !_config.value.volumeKeyControlEnabled) return false
        return when (_roomState.value.localMicMode) {
            MicMode.PTT -> {
                setPttPressed(isDown)
                true
            }

            MicMode.VOX, MicMode.OPEN_MIC -> {
                if (isDown) {
                    toggleMute()
                }
                true
            }
        }
    }

    override fun updateProfile(riderName: String, avatarId: Int) {
        prefs.riderCallsign = riderName
        prefs.avatarId = RiderAvatars.clampId(avatarId)
        refreshConfigFromPrefs()
        refreshHostTransportMetadata()
    }

    override fun updateSettings(block: (IntercomConfig) -> IntercomConfig) {
        val current = prefs.loadConfig()
        val updated = block(current)
        persistConfig(updated)
        applyConfigLive(updated)
    }

    override fun dismissNudgeBanner() {
        roomSessionManager.dismissNudge()
    }

    override fun clearJoinRejection() {
        roomSessionManager.clearJoinRejection()
    }

    override fun exportDiagnosticsText(): String {
        val deviceInfo = "${Build.MANUFACTURER} ${Build.MODEL} (API ${Build.VERSION.SDK_INT})"
        return IntercomControllerHelpers.formatDiagnosticsReport(
            roomState = _roomState.value,
            config = _config.value,
            diagnostics = connectionManager.diagnostics.value,
            appVersion = BuildConfig.VERSION_NAME,
            deviceInfo = deviceInfo
        )
    }

    // -------------------------------------------------------------------------
    // Internal Session Orchestration
    // -------------------------------------------------------------------------

    private fun startRoomSession(
        role: TransportRole,
        pin: String,
        roomName: String,
        hints: TransportHints,
        orderedTransports: List<TransportId>
    ) {
        val cfg = refreshConfigFromPrefs()

        if (!hasRecordAudioPermission()) {
            Log.e(TAG, "Cannot start IntercomService without RECORD_AUDIO")
            updateRoomState(refreshNotification = false) {
                copy(
                    phase = SessionPhase.LOBBY,
                    transportState = TransportState.ERROR,
                    statusDetail = "Microphone permission required",
                    quickFixes = (quickFixes + QuickFixAction.GRANT_PERMISSIONS).distinct()
                )
            }
            return
        }

        // Stop Lobby discovery immediately so radio is 100% dedicated to audio
        nearbyDiscovery.stop(clearRooms = false)

        // Tear down any previous room or solo loopback cleanly
        if (roomRunning || loopbackRunning) {
            stopAllSessionsInternal()
        }

        roomRunning = true
        loopbackRunning = false
        _isMicLoopbackRunning.value = false
        lastPeerConnected = false
        activeRole = role
        activePin = pin
        activeRoomName = roomName
        activeHints = hints
        activeOrderedTransports = orderedTransports

        val initialThermal = powerGuard.thermalState.value
        val effectiveTier = effectiveThermalTier(initialThermal.tier)
        lastEffectiveThermalTier = effectiveTier

        val effectiveMicMode = if (effectiveTier == ThermalTier.ECO &&
            cfg.thermalEcoAutoEnabled &&
            cfg.micMode == MicMode.OPEN_MIC
        ) {
            MicMode.VOX
        } else {
            cfg.micMode
        }

        val initialPhase = if (role == TransportRole.HOST) SessionPhase.ACTIVE else SessionPhase.CONNECTING
        updateRoomState(refreshNotification = false) {
            copy(
                phase = initialPhase,
                roomName = roomName,
                roomPin = pin,
                isHost = role == TransportRole.HOST,
                activeTransport = orderedTransports.firstOrNull(),
                transportState = TransportState.STARTING,
                transportHealth = IntercomControllerHelpers.computeTransportHealth(
                    phase = initialPhase,
                    transportState = TransportState.STARTING,
                    connectedPeerCount = 0,
                    isHost = role == TransportRole.HOST,
                    rttMs = null
                ),
                statusDetail = if (role == TransportRole.HOST) "Starting room" else "Joining room",
                rttMs = null,
                localMicMode = effectiveMicMode,
                isMuted = false,
                isPttPressed = false,
                isVoxOpen = false,
                isTransmitting = false,
                isReceiving = false,
                isOnCall = false,
                isEcoMode = effectiveTier == ThermalTier.ECO,
                thermalTier = effectiveTier,
                localTempC = initialThermal.batteryTempC,
                activeQrPayload = if (role == TransportRole.HOST) {
                    QrPayloadCodec.encode(
                        pin = pin,
                        roomName = roomName,
                        hostName = cfg.riderCallsign
                    )
                } else {
                    null
                },
                ridingMode = RidingMode.NONE,
                isLoopbackActive = false
            )
        }

        if (!promoteToForeground()) {
            stopAllSessionsInternal()
            demoteFromForegroundAndStopIfIdle()
            updateRoomState(refreshNotification = false) {
                copy(
                    phase = SessionPhase.LOBBY,
                    transportState = TransportState.ERROR,
                    statusDetail = "Missing background or device permission"
                )
            }
            return
        }
        keepStartedForActiveSession()

        powerGuard.acquireSessionWakeLock()
        twsRouter.startSession(
            cfg.keepVoiceChannelOpen,
            cfg.audioOutputMode,
            cfg.mapsDuckingEnabled,
            cfg.micInputMode
        )
        audioEngine.setLoopbackEnabled(false)
        audioEngine.setMuted(false)
        audioEngine.setPttPressed(false)

        val effectiveCfg = cfg.copy(micMode = effectiveMicMode)
        val audioStarted = audioEngine.start(effectiveCfg)
        if (!audioStarted) {
            Log.e(TAG, "AudioEngine failed to start")
            stopAllSessionsInternal()
            demoteFromForegroundAndStopIfIdle()
            updateRoomState(refreshNotification = false) {
                copy(
                    phase = SessionPhase.LOBBY,
                    transportState = TransportState.ERROR,
                    statusDetail = "Audio hardware unavailable"
                )
            }
            return
        }

        setupMediaSession()

        roomSessionManager.setThermalTier(effectiveTier)
        roomSessionManager.startSession(
            role = role,
            pin = pin,
            callsign = cfg.riderCallsign,
            avatarId = cfg.avatarId,
            roomName = roomName,
            micMode = effectiveMicMode,
            batteryPct = initialThermal.batteryPct,
            tempCelsius = initialThermal.batteryTempC,
            isTwsConnected = twsRouter.routeInfo.value.isBluetoothConnected,
            isPocketLocked = false
        )

        lanUdpTransport.setDiscoveryResponderPaused(effectiveTier == ThermalTier.ECO)
        wifiDirectTransport.setDiscoveryAdvertisingPaused(effectiveTier == ThermalTier.ECO)

        val localPeerId = if (role == TransportRole.HOST) {
            PacketProtocol.SENDER_HOST
        } else {
            PacketProtocol.SENDER_UNASSIGNED
        }
        connectionManager.start(
            role = role,
            pin = pin,
            orderedTransports = orderedTransports,
            hints = hints,
            localPeerId = localPeerId
        )

        if (role == TransportRole.HOST) {
            recordCurrentRecentRoom()
        }

        refreshAudioFramingPolicy()
        updateMeterObserver()
        refreshNotificationNow()
        IntercomTileService.requestTileUpdate(this)
    }

    private fun stopAllSessionsInternal() {
        val wasActive = roomRunning || loopbackRunning
        roomRunning = false
        loopbackRunning = false
        lastPeerConnected = false
        _isMicLoopbackRunning.value = false
        _isAutoCalibratingVox.value = false

        teardownMediaSession()
        runCatching { audioEngine.cancelAutoFloorCalibration() }
        runCatching { audioEngine.setLoopbackEnabled(false) }
        runCatching { audioEngine.setMeterObserverEnabled(false) }
        runCatching { audioEngine.stop() }
        runCatching { roomSessionManager.leaveRoom() }
        runCatching { connectionManager.stop() }
        runCatching { twsRouter.stopSession() }
        runCatching { powerGuard.releaseAll() }

        if (wasActive) {
            val cfg = refreshConfigFromPrefs()
            updateRoomState(refreshNotification = false) {
                RoomUiState(
                    phase = SessionPhase.LOBBY,
                    roomName = cfg.roomName,
                    roomPin = cfg.roomPin,
                    isHost = cfg.role == TransportRole.HOST,
                    localMicMode = cfg.micMode,
                    audioRouteInfo = twsRouter.routeInfo.value,
                    nearbyRooms = nearbyDiscovery.rooms.value,
                    isScanningNearby = nearbyDiscovery.isScanning.value,
                    recentRooms = prefs.recentRooms,
                    thermalTier = effectiveThermalTier(powerGuard.thermalState.value.tier),
                    localTempC = powerGuard.thermalState.value.batteryTempC,
                    diagnostics = connectionManager.diagnostics.value,
                    statusDetail = "Idle"
                )
            }
        }
    }

    private fun observeEngineFlows() {
        serviceScope.launch {
            roomSessionManager.participants.collect { list ->
                val medianRtt = list.filter { !it.isSelf }.mapNotNull { it.rttMs }
                    .takeIf { it.isNotEmpty() }?.let { rtts ->
                        val sorted = rtts.sorted()
                        sorted[sorted.size / 2]
                    }
                val peerTemp = list.firstOrNull { !it.isSelf }?.tempCelsius
                updateRoomState(refreshNotification = true) {
                    copy(
                        participants = list,
                        rttMs = medianRtt ?: rttMs,
                        transportHealth = IntercomControllerHelpers.computeTransportHealth(
                            phase = phase,
                            transportState = transportState,
                            connectedPeerCount = list.count { !it.isSelf },
                            isHost = isHost,
                            rttMs = medianRtt ?: rttMs
                        )
                    )
                }
                updateLegacySnapshot(refreshNotification = false) {
                    copy(
                        peerConnected = list.any { !it.isSelf },
                        rttMs = medianRtt ?: rttMs,
                        peerBatteryTempC = peerTemp ?: peerBatteryTempC
                    )
                }
                refreshHostTransportMetadata()
                refreshAudioFramingPolicy()
            }
        }

        serviceScope.launch {
            roomSessionManager.localPeerId.collect { peerId ->
                updateRoomState(refreshNotification = false) { copy(localPeerId = peerId) }
            }
        }

        serviceScope.launch {
            roomSessionManager.isJoined.collect { joined ->
                if (joined && roomRunning) {
                    updateRoomState(refreshNotification = true) {
                        copy(phase = SessionPhase.ACTIVE)
                    }
                    if (activeRole == TransportRole.CLIENT) {
                        val hostName = roomSessionManager.participants.value
                            .firstOrNull { !it.isSelf }?.displayName
                            ?: activeHints.hostName
                        recordCurrentRecentRoom(partnerOverride = hostName)
                    }
                }
            }
        }

        serviceScope.launch {
            roomSessionManager.roomName.collect { name ->
                if (roomRunning && name.isNotBlank()) {
                    activeRoomName = name
                    updateRoomState(refreshNotification = true) { copy(roomName = name) }
                }
            }
        }

        serviceScope.launch {
            roomSessionManager.activeNudge.collect { banner ->
                updateRoomState(refreshNotification = false) { copy(activeNudgeBanner = banner) }
            }
        }

        serviceScope.launch {
            connectionManager.diagnostics.collect { events ->
                updateRoomState(refreshNotification = false) { copy(diagnostics = events) }
            }
        }

        serviceScope.launch {
            connectionManager.activeQuickFixes.collect { fixes ->
                updateRoomState(refreshNotification = false) { copy(quickFixes = fixes) }
            }
        }

        serviceScope.launch {
            connectionManager.qrConnectionInfo.collect { infoMap ->
                if (roomRunning && activeRole == TransportRole.HOST) {
                    val qrUri = assembleHostQrPayload(infoMap)
                    updateRoomState(refreshNotification = false) {
                        copy(activeQrPayload = qrUri)
                    }
                }
            }
        }

        serviceScope.launch {
            nearbyDiscovery.rooms.collect { rooms ->
                updateRoomState(refreshNotification = false) { copy(nearbyRooms = rooms) }
            }
        }

        serviceScope.launch {
            nearbyDiscovery.isScanning.collect { scanning ->
                updateRoomState(refreshNotification = false) { copy(isScanningNearby = scanning) }
            }
        }
    }

    private fun handleThermalSnapshotChanged(snapshot: PowerGuard.ThermalSnapshot) {
        val prevTier = lastEffectiveThermalTier
        val nextTier = effectiveThermalTier(snapshot.tier)
        lastEffectiveThermalTier = nextTier
        val isEco = (nextTier == ThermalTier.ECO)

        if (roomRunning) {
            roomSessionManager.setThermalTier(nextTier)
            roomSessionManager.updateLocalState(
                batteryPct = snapshot.batteryPct,
                tempCelsius = snapshot.batteryTempC
            )
            lanUdpTransport.setDiscoveryResponderPaused(isEco)
            wifiDirectTransport.setDiscoveryAdvertisingPaused(isEco)
            powerGuard.updateWifiLock(
                sessionActive = true,
                activeTransport = _roomState.value.activeTransport,
                transportState = _roomState.value.transportState
            )

            // Automatic Eco reaction on tier entry
            if (isEco && prevTier != ThermalTier.ECO) {
                if (_roomState.value.localMicMode == MicMode.OPEN_MIC &&
                    _config.value.thermalEcoAutoEnabled
                ) {
                    setMicMode(MicMode.VOX)
                }
                val nowElapsed = SystemClock.elapsedRealtime()
                if (lastThermalEarconElapsedMs == Long.MIN_VALUE ||
                    nowElapsed - lastThermalEarconElapsedMs >= THERMAL_EARCON_COOLDOWN_MS
                ) {
                    lastThermalEarconElapsedMs = nowElapsed
                    audioEngine.playEarcon(EarconType.THERMAL_WARNING)
                }
            }
        }

        refreshAudioFramingPolicy()
        updateRoomState(refreshNotification = false) {
            copy(
                thermalTier = nextTier,
                isEcoMode = isEco,
                localTempC = snapshot.batteryTempC
            )
        }
    }

    private fun refreshAudioFramingPolicy() {
        val tier = effectiveThermalTier(powerGuard.thermalState.value.tier)
        val remotePeers = if (roomRunning) roomSessionManager.remotePeerCount else 0
        val activeTransport = _roomState.value.activeTransport

        audioEngine.updateThermalTier(tier, activePeerCount = remotePeers)

        // Enforce 40 ms super-frames on Bluetooth RFCOMM with >=2 peers to protect TWS audio quality
        if (tier != ThermalTier.ECO &&
            activeTransport == TransportId.BLUETOOTH_RFCOMM &&
            remotePeers >= 2
        ) {
            audioEngine.updateSuperFrameMode(
                superFrame40Ms = true,
                narrowband8k = remotePeers >= 3
            )
        }
    }

    private fun handleAudioRouteChanged(routeInfo: AudioRouteInfo) {
        if (roomRunning) {
            roomSessionManager.updateLocalState(isTwsConnected = routeInfo.isBluetoothConnected)
        }
        updateRoomState(refreshNotification = false) {
            copy(
                audioRouteInfo = routeInfo,
                isOnCall = routeInfo.isCallPaused
            )
        }
        updateLegacySnapshot(refreshNotification = false) {
            copy(audioRouteLabel = routeInfo.displayDeviceName)
        }
    }

    private fun handleCallInterruptionChanged(isCallPaused: Boolean) {
        if (isCallPaused) {
            audioEngine.pauseForInterruption()
            if (roomRunning) {
                roomSessionManager.updateLocalState(isOnCall = true, isTalking = false)
            }
            updateRoomState(refreshNotification = true) {
                copy(isOnCall = true, isTransmitting = false, isPttPressed = false)
            }
        } else {
            val resumed = audioEngine.resumeFromInterruption()
            if (roomRunning) {
                roomSessionManager.updateLocalState(isOnCall = false)
            }
            if (resumed) {
                audioEngine.playEarcon(EarconType.MIC_UNMUTED)
            }
            updateRoomState(refreshNotification = true) {
                copy(isOnCall = false)
            }
        }
    }

    private fun updateMeterObserver() {
        val shouldMeter = (roomRunning || loopbackRunning) && screenOn && meterUiVisible
        audioEngine.setMeterObserverEnabled(shouldMeter)
        if (!shouldMeter) {
            val cfg = _config.value
            _meterState.value = AudioMeterState(
                voxThresholdDbfs = cfg.voxThresholdDb.toFloat(),
                effectiveThresholdDbfs = cfg.voxThresholdDb.toFloat(),
                isWindFiltered = cfg.windFilterLevel != WindFilterLevel.OFF
            )
        }
    }

    private fun refreshHostTransportMetadata() {
        if (!roomRunning || activeRole != TransportRole.HOST) return
        val count = _roomState.value.totalRiderCount.coerceAtLeast(1)
        val hostName = _config.value.riderCallsign
        lanUdpTransport.updateRoomMetadata(
            roomName = activeRoomName,
            hostName = hostName,
            peerCount = count
        )
        wifiDirectTransport.updateRoomMetadata(
            roomName = activeRoomName,
            hostName = hostName,
            peerCount = count
        )
    }

    private fun assembleHostQrPayload(infoMap: Map<TransportId, QrConnectionInfo>): String {
        val p2p = infoMap[TransportId.WIFI_DIRECT]
        val lan = infoMap[TransportId.LAN_UDP]
        val bt = infoMap[TransportId.BLUETOOTH_RFCOMM]
        val inet = infoMap[TransportId.INTERNET_RELAY]
        val cfg = _config.value
        return QrPayloadCodec.encode(
            pin = activePin,
            roomName = activeRoomName,
            hostName = cfg.riderCallsign,
            p2pSsid = p2p?.p2pSsid.orEmpty(),
            p2pPassphrase = p2p?.p2pPassphrase.orEmpty(),
            lanIp = lan?.lanIp.orEmpty(),
            lanPort = lan?.lanPort ?: QrPayloadCodec.DEFAULT_LAN_PORT,
            btAddress = bt?.btAddress.orEmpty(),
            internetRoomCode = inet?.internetRoomCode?.ifBlank { cfg.internetRoomCode }
                ?: cfg.internetRoomCode,
            internetRelayUrl = inet?.internetRelayUrl?.ifBlank { cfg.internetRelayUrl }
                ?: cfg.internetRelayUrl
        )
    }

    private fun recordCurrentRecentRoom(partnerOverride: String? = null) {
        val partner = partnerOverride?.trim().orEmpty().ifBlank {
            roomSessionManager.participants.value.firstOrNull { !it.isSelf }?.displayName.orEmpty()
        }
        val recent = IntercomControllerHelpers.buildRecentRoom(
            roomPin = activePin,
            roomName = activeRoomName,
            partnerName = partner,
            wasHost = activeRole == TransportRole.HOST,
            activeTransport = _roomState.value.activeTransport,
            hints = activeHints,
            connectedAtMs = System.currentTimeMillis()
        )
        val updated = prefs.recordRecentRoom(recent)
        updateRoomState(refreshNotification = false) {
            copy(recentRooms = updated)
        }
    }

    private fun resolveOrderedTransports(
        cfg: IntercomConfig,
        hints: TransportHints,
        presetOverride: TransportPreset?
    ): List<TransportId> {
        val base = if (presetOverride != null) {
            presetOverride.orderedTransports()
        } else {
            prefs.effectiveOrderedTransports()
        }.toMutableList()

        // Hint-guided promotion: if QR/Radar supplied explicit credentials, try them first
        val prioritized = LinkedHashSet<TransportId>()
        if (hints.lanHostIp.isNotBlank() && base.contains(TransportId.LAN_UDP)) {
            prioritized.add(TransportId.LAN_UDP)
        }
        if (hints.p2pSsid.isNotBlank() && hints.p2pPassphrase.isNotBlank() &&
            base.contains(TransportId.WIFI_DIRECT)
        ) {
            prioritized.add(TransportId.WIFI_DIRECT)
        }
        prioritized.addAll(base)
        if (hints.internetRoomCode.isNotBlank() && hints.internetRelayUrl.isNotBlank()) {
            prioritized.add(TransportId.INTERNET_RELAY)
        }
        return prioritized.toList()
    }

    private fun effectiveThermalTier(rawTier: ThermalTier): ThermalTier {
        return if (!_config.value.thermalEcoAutoEnabled && rawTier == ThermalTier.ECO) {
            ThermalTier.WARM
        } else {
            rawTier
        }
    }

    // -------------------------------------------------------------------------
    // Config persistence & live reload
    // -------------------------------------------------------------------------

    private fun refreshConfigFromPrefs(): IntercomConfig {
        val cfg = prefs.loadConfig()
        _config.value = cfg
        haptics.enabled = cfg.hapticFeedbackEnabled
        return cfg
    }

    private fun persistConfig(cfg: IntercomConfig) {
        prefs.role = cfg.role
        prefs.roomPin = cfg.roomPin
        prefs.transportPreset = cfg.transportPreset
        prefs.micMode = cfg.micMode
        prefs.voxThresholdDb = cfg.voxThresholdDb
        prefs.voxHangoverMs = cfg.voxHangoverMs
        prefs.micGainPercent = cfg.micGainPercent
        prefs.keepVoiceChannelOpen = cfg.keepVoiceChannelOpen
        prefs.audioOutputMode = cfg.audioOutputMode
        prefs.micInputMode = cfg.micInputMode
        prefs.soundCuesEnabled = cfg.soundCuesEnabled
        prefs.hwNoiseSuppressor = cfg.hwNoiseSuppressor
        prefs.hwEchoCanceler = cfg.hwEchoCanceler
        prefs.hwAutoGain = cfg.hwAutoGain
        prefs.btPeerAddress = cfg.btPeerAddress
        prefs.btPeerName = cfg.btPeerName
        prefs.directIpHost = cfg.directIpHost
        prefs.directIpPort = cfg.directIpPort
        prefs.riderCallsign = cfg.riderCallsign
        prefs.avatarId = cfg.avatarId
        prefs.roomName = cfg.roomName
        prefs.onboardingCompleted = cfg.onboardingCompleted
        prefs.windFilterLevel = cfg.windFilterLevel
        prefs.adaptiveWindFloor = cfg.adaptiveWindFloor
        prefs.voxAdaptiveMarginDb = cfg.voxAdaptiveMarginDb
        prefs.hapticFeedbackEnabled = cfg.hapticFeedbackEnabled
        prefs.volumeKeyControlEnabled = cfg.volumeKeyControlEnabled
        prefs.mapsDuckingEnabled = cfg.mapsDuckingEnabled
        prefs.wifiDirectEnabled = cfg.wifiDirectEnabled
        prefs.lanUdpEnabled = cfg.lanUdpEnabled
        prefs.bluetoothEnabled = cfg.bluetoothEnabled
        prefs.internetRelayEnabled = cfg.internetRelayEnabled
        prefs.internetRelayUrl = cfg.internetRelayUrl
        prefs.internetRoomCode = cfg.internetRoomCode
        prefs.thermalEcoAutoEnabled = cfg.thermalEcoAutoEnabled
        prefs.preferredRidingMode = cfg.preferredRidingMode
    }

    private fun applyConfigLive(cfg: IntercomConfig) {
        val loaded = refreshConfigFromPrefs()
        if (roomRunning || loopbackRunning) {
            audioEngine.applyConfig(loaded)
            twsRouter.updateOutputMode(loaded.audioOutputMode)
            twsRouter.updateMicInputMode(loaded.micInputMode)
            twsRouter.updateKeepVoiceChannelOpen(loaded.keepVoiceChannelOpen)
            twsRouter.updateMapsDuckingEnabled(loaded.mapsDuckingEnabled)
        } else {
            twsRouter.updateMicInputMode(loaded.micInputMode)
        }
        if (roomRunning) {
            roomSessionManager.updateLocalState(micMode = loaded.micMode)
        }
        refreshHostTransportMetadata()
        handleThermalSnapshotChanged(powerGuard.thermalState.value)
        updateRoomState(refreshNotification = roomRunning) {
            copy(localMicMode = loaded.micMode)
        }
    }

    private fun reloadConfigFromPrefs() {
        applyConfigLive(prefs.loadConfig())
    }

    // -------------------------------------------------------------------------
    // MediaSessionCompat (TWS Earbud single-tap)
    // -------------------------------------------------------------------------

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

            override fun onPlay() = handleTwsTap()
            override fun onPause() = handleTwsTap()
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
        if (!roomRunning && !loopbackRunning) return
        if (_roomState.value.localMicMode == MicMode.PTT) {
            if (audioEngine.isMuted()) {
                toggleMute()
            } else {
                setPttPressed(!audioEngine.isPttPressed())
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

    // -------------------------------------------------------------------------
    // System Receivers & Network Callbacks
    // -------------------------------------------------------------------------

    private fun registerSystemReceivers() {
        if (!screenReceiverRegistered) {
            val screenFilter = IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(Intent.ACTION_SCREEN_ON)
            }
            runCatching {
                ContextCompat.registerReceiver(
                    this,
                    screenReceiver,
                    screenFilter,
                    ContextCompat.RECEIVER_NOT_EXPORTED
                )
                screenReceiverRegistered = true
            }
        }

        if (!radioReceiverRegistered) {
            val radioFilter = IntentFilter().apply {
                addAction(WifiManager.WIFI_STATE_CHANGED_ACTION)
                addAction(BluetoothAdapter.ACTION_STATE_CHANGED)
                addAction(BluetoothDevice.ACTION_BOND_STATE_CHANGED)
            }
            runCatching {
                ContextCompat.registerReceiver(
                    this,
                    radioReceiver,
                    radioFilter,
                    ContextCompat.RECEIVER_NOT_EXPORTED
                )
                radioReceiverRegistered = true
            }
        }

        if (defaultNetworkCallback == null) {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            if (cm != null) {
                val cb = object : ConnectivityManager.NetworkCallback() {
                    override fun onAvailable(network: Network) {
                        if (roomRunning) connectionManager.onRadioEnvironmentChanged()
                    }

                    override fun onLost(network: Network) {
                        if (roomRunning) connectionManager.onRadioEnvironmentChanged()
                    }
                }
                runCatching {
                    cm.registerDefaultNetworkCallback(cb)
                    defaultNetworkCallback = cb
                }.onFailure {
                    Log.w(TAG, "registerDefaultNetworkCallback failed", it)
                }
            }
        }
    }

    private fun unregisterSystemReceivers() {
        if (screenReceiverRegistered) {
            screenReceiverRegistered = false
            runCatching { unregisterReceiver(screenReceiver) }
        }
        if (radioReceiverRegistered) {
            radioReceiverRegistered = false
            runCatching { unregisterReceiver(radioReceiver) }
        }
        val cb = defaultNetworkCallback
        defaultNetworkCallback = null
        if (cb != null) {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            runCatching { cm?.unregisterNetworkCallback(cb) }
        }
    }

    // -------------------------------------------------------------------------
    // Foreground Service Promotion & Modern English Notification
    // -------------------------------------------------------------------------

    private fun keepStartedForActiveSession() {
        runCatching {
            val intent = Intent(this, IntercomService::class.java).setAction(ACTION_KEEP_ALIVE)
            startService(intent)
        }
    }

    private fun promoteToForeground(): Boolean {
        val notification = buildNotification(_roomState.value)
        return try {
            ServiceCompat.startForeground(
                this,
                NOTIFICATION_ID,
                notification,
                computeForegroundServiceTypes()
            )
            foregroundPromoted = true
            true
        } catch (re: RuntimeException) {
            // Covers SecurityException, ForegroundServiceStartNotAllowedException (API 31+),
            // and InvalidForegroundServiceTypeException (API 34+).
            Log.e(TAG, "startForeground failed", re)
            foregroundPromoted = false
            false
        }
    }

    private fun demoteFromForegroundAndStopIfIdle() {
        if (foregroundPromoted) {
            foregroundPromoted = false
            runCatching {
                ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            }
        }
        lastNotificationFingerprint = ""
        stopSelf()
    }

    private fun hasRecordAudioPermission(): Boolean {
        return ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
    }

    private fun computeForegroundServiceTypes(): Int {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return 0
        var types = ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && hasRecordAudioPermission()) {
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
            "MotoHertz Active Intercom",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Keeps MotoHertz voice intercom active with the screen off"
            setShowBadge(false)
            setSound(null, null)
        }
        manager.createNotificationChannel(channel)
    }

    private fun buildNotification(state: RoomUiState): Notification {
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
            if (state.isMuted) "Unmute" else "Mute",
            servicePendingIntent(ACTION_TOGGLE_MUTE, 1)
        )
        val leaveAction = NotificationCompat.Action(
            0,
            if (state.phase == SessionPhase.LOOPBACK_TEST) "Stop Test" else "Leave Room",
            servicePendingIntent(ACTION_LEAVE_ROOM, 2)
        )

        val title: String
        val body: String
        if (state.phase == SessionPhase.LOOPBACK_TEST) {
            title = "MotoHertz • Solo Mic & TWS Test"
            body = "Local loopback (${state.audioRouteInfo.displayDeviceName})" +
                if (state.isMuted) " • MUTED" else ""
        } else {
            val roomLabel = state.roomName.ifBlank { "Intercom" }
            title = "MotoHertz • Room $roomLabel (PIN ${state.roomPin})"

            val transportPill = when (state.activeTransport) {
                TransportId.LAN_UDP -> "LAN"
                TransportId.WIFI_DIRECT -> "Wi-Fi Direct"
                TransportId.BLUETOOTH_RFCOMM -> "Bluetooth"
                TransportId.INTERNET_RELAY -> "Internet"
                else -> "Connecting"
            }
            val riderCount = state.totalRiderCount.coerceAtLeast(1)
            val countText = if (riderCount == 1) "1 rider" else "$riderCount riders"
            val speaker = state.activeSpeakers.firstOrNull()
            val speakingPart = when {
                state.isOnCall -> " • On Call"
                state.isMuted -> " • MUTED"
                speaker != null -> " • ${speaker.displayName} speaking"
                else -> " • ${state.localMicMode.label}"
            }
            body = "$transportPill • $countText$speakingPart"
        }

        return NotificationCompat.Builder(this, NOTIFICATION_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(title)
            .setContentText(body)
            .setContentIntent(contentPending)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .addAction(muteAction)
            .addAction(leaveAction)
            .build()
    }

    private fun refreshNotificationNow() {
        if (!foregroundPromoted) return
        val state = _roomState.value
        val speakerName = state.activeSpeakers.firstOrNull()?.displayName.orEmpty()
        val fp = "${state.phase}|${state.roomName}|${state.roomPin}|${state.activeTransport}|" +
            "${state.totalRiderCount}|${state.isMuted}|${state.isOnCall}|${state.localMicMode}|$speakerName"
        if (fp == lastNotificationFingerprint) return
        lastNotificationFingerprint = fp

        val nm = getSystemService(NotificationManager::class.java) ?: return
        runCatching { nm.notify(NOTIFICATION_ID, buildNotification(state)) }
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

    // -------------------------------------------------------------------------
    // State publication & Legacy v0.2.0 compatibility bridge
    // -------------------------------------------------------------------------

    private fun scheduleNotificationRefresh() {
        if (!foregroundPromoted) return
        if (Looper.myLooper() == Looper.getMainLooper()) {
            refreshNotificationNow()
        } else {
            mainHandler.removeCallbacks(refreshNotificationRunnable)
            mainHandler.post(refreshNotificationRunnable)
        }
    }

    private fun scheduleTileUpdate() {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            IntercomTileService.requestTileUpdate(this)
        } else {
            mainHandler.removeCallbacks(refreshTileRunnable)
            mainHandler.post(refreshTileRunnable)
        }
    }

    private fun updateRoomState(
        refreshNotification: Boolean,
        transform: RoomUiState.() -> RoomUiState
    ) {
        val next = _roomState.updateAndGet(transform)
        publishSharedState(next)

        if (refreshNotification && foregroundPromoted) {
            scheduleNotificationRefresh()
        }

        val tileFp = "${next.phase}|${next.isMuted}|${next.totalRiderCount}"
        if (tileFp != lastTileFingerprint) {
            lastTileFingerprint = tileFp
            scheduleTileUpdate()
        }

        syncLegacySnapshotFromRoomState(next)
    }

    @Suppress("DEPRECATION")
    private fun syncLegacySnapshotFromRoomState(state: RoomUiState) {
        val cfg = _config.value
        updateLegacySnapshot(refreshNotification = false) {
            copy(
                isRunning = state.isSessionActive || state.phase == SessionPhase.LOOPBACK_TEST,
                role = if (state.isHost) TransportRole.HOST else TransportRole.CLIENT,
                roomPin = state.roomPin,
                activeTransport = state.activeTransport,
                transportState = state.transportState,
                statusDetail = state.statusDetail,
                peerConnected = state.connectedPeerCount > 0,
                rttMs = state.rttMs,
                localBatteryTempC = state.localTempC,
                micMode = state.localMicMode,
                isMuted = state.isMuted,
                isPttPressed = state.isPttPressed,
                isTransmitting = state.isTransmitting,
                isReceiving = state.isReceiving,
                audioRouteLabel = state.audioRouteInfo.displayDeviceName,
                keepVoiceChannelOpen = cfg.keepVoiceChannelOpen,
                audioOutputMode = cfg.audioOutputMode,
                isLoopbackActive = state.isLoopbackActive
            )
        }
    }

    @Suppress("DEPRECATION")
    private fun updateLegacySnapshot(
        refreshNotification: Boolean,
        transform: SessionSnapshot.() -> SessionSnapshot
    ) {
        val updated = synchronized(legacyLock) {
            val next = currentState.transform()
            currentState = next
            next
        }
        if (legacyListeners.isNotEmpty()) {
            mainHandler.post {
                for (l in legacyListeners) {
                    l.onSessionStateChanged(updated)
                }
            }
        }
    }

    companion object {
        private const val TAG = "IntercomService"
        private const val MEDIA_SESSION_TAG = "MotoHertzMediaSession"
        private const val NOTIFICATION_CHANNEL_ID = "motohertz_session_channel"
        private const val NOTIFICATION_ID = 1001
        private const val THERMAL_EARCON_COOLDOWN_MS = 5L * 60L * 1000L

        const val ACTION_START = "com.motohertz.intercom.action.START"
        const val ACTION_START_MIC_TEST = "com.motohertz.intercom.action.START_MIC_TEST"
        const val ACTION_STOP = "com.motohertz.intercom.action.STOP"
        const val ACTION_LEAVE_ROOM = "com.motohertz.intercom.action.LEAVE_ROOM"
        const val ACTION_TOGGLE_MUTE = "com.motohertz.intercom.action.TOGGLE_MUTE"
        const val ACTION_CYCLE_MODE = "com.motohertz.intercom.action.CYCLE_MODE"
        const val ACTION_SET_MODE = "com.motohertz.intercom.action.SET_MODE"
        const val ACTION_RELOAD_CONFIG = "com.motohertz.intercom.action.RELOAD_CONFIG"
        const val ACTION_KEEP_ALIVE = "com.motohertz.intercom.action.KEEP_ALIVE"
        const val EXTRA_MIC_MODE = "extra_mic_mode"

        private val _controllerFlow = MutableStateFlow<IntercomController?>(null)
        val controllerFlow: StateFlow<IntercomController?> = _controllerFlow.asStateFlow()

        private val _roomStateFlow = MutableStateFlow(RoomUiState())
        val roomStateFlow: StateFlow<RoomUiState> = _roomStateFlow.asStateFlow()

        @Volatile
        private var activeInstance: IntercomService? = null

        private fun publishSharedState(state: RoomUiState) {
            _roomStateFlow.value = state
        }

        fun requestToggleMute(context: Context) {
            val inst = activeInstance
            if (inst != null) {
                inst.toggleMute()
            } else {
                val intent = Intent(context, IntercomService::class.java).setAction(ACTION_TOGGLE_MUTE)
                runCatching { context.startService(intent) }
            }
        }

        fun requestLeaveRoom(context: Context) {
            val inst = activeInstance
            if (inst != null) {
                inst.leaveRoom()
            } else {
                val intent = Intent(context, IntercomService::class.java).setAction(ACTION_LEAVE_ROOM)
                runCatching { context.startService(intent) }
            }
        }

        private fun defaultPlaceholderConfig(): IntercomConfig = IntercomConfig(
            role = TransportRole.HOST,
            roomPin = PacketProtocol.DEFAULT_PIN,
            transportPreset = TransportPreset.AUTO_SMART,
            micMode = MicMode.VOX,
            voxThresholdDb = VoxDetector.DEFAULT_THRESHOLD_DB.toInt(),
            voxHangoverMs = AppPrefs.DEFAULT_VOX_HANGOVER_MS,
            micGainPercent = AppPrefs.DEFAULT_MIC_GAIN_PERCENT,
            keepVoiceChannelOpen = true,
            audioOutputMode = AudioOutputMode.AUTO,
            soundCuesEnabled = true,
            hwNoiseSuppressor = true,
            hwEchoCanceler = true,
            hwAutoGain = true,
            btPeerAddress = "",
            btPeerName = "",
            directIpHost = "",
            directIpPort = AppPrefs.DEFAULT_DIRECT_IP_PORT
        )

        // ---------------------------------------------------------------------
        // @Deprecated v0.2.0 compatibility shims (kept until Phase 3b removes
        // legacy MainActivity / SettingsActivity / QrHostActivity)
        // ---------------------------------------------------------------------

        private val legacyLock = Any()

        @Suppress("DEPRECATION")
        private val legacyListeners = CopyOnWriteArraySet<StateListener>()

        @Suppress("DEPRECATION")
        @Deprecated("v0.2.0 compat - observe IntercomController.roomState")
        @Volatile
        var currentState: SessionSnapshot = SessionSnapshot()
            private set

        @Suppress("DEPRECATION")
        @Deprecated("v0.2.0 compat - observe IntercomController.roomState")
        fun addListener(listener: StateListener) {
            legacyListeners.add(listener)
            listener.onSessionStateChanged(currentState)
        }

        @Suppress("DEPRECATION")
        @Deprecated("v0.2.0 compat - observe IntercomController.roomState")
        fun removeListener(listener: StateListener) {
            legacyListeners.remove(listener)
        }

        @Deprecated("v0.2.0 compat - use IntercomController.createRoom / joinRoom")
        fun startSession(context: Context) {
            val intent = Intent(context, IntercomService::class.java).setAction(ACTION_START)
            ContextCompat.startForegroundService(context, intent)
        }

        @Deprecated("v0.2.0 compat - use IntercomController.startMicLoopbackTest")
        fun startMicTest(context: Context) {
            val intent = Intent(context, IntercomService::class.java).setAction(ACTION_START_MIC_TEST)
            ContextCompat.startForegroundService(context, intent)
        }

        @Deprecated("v0.2.0 compat - use IntercomController.leaveRoom")
        fun stopSession(context: Context) {
            val intent = Intent(context, IntercomService::class.java).setAction(ACTION_STOP)
            context.startService(intent)
        }

        @Deprecated("v0.2.0 compat - use IntercomController.toggleMute")
        fun toggleMute(context: Context) {
            requestToggleMute(context)
        }

        @Suppress("DEPRECATION")
        @Deprecated("v0.2.0 compat - use IntercomController.updateOutputMode")
        fun setAudioOutputMode(context: Context, mode: AudioOutputMode) {
            val instance = activeInstance
            if (instance != null) {
                instance.updateOutputMode(mode)
            } else {
                AppPrefs(context).audioOutputMode = mode
                val next = synchronized(legacyLock) {
                    currentState.copy(audioOutputMode = mode).also { currentState = it }
                }
                for (l in legacyListeners) l.onSessionStateChanged(next)
            }
        }

        @Suppress("DEPRECATION")
        @Deprecated("v0.2.0 compat - use IntercomController.setMicMode")
        fun setMicMode(context: Context, mode: MicMode) {
            val instance = activeInstance
            if (instance != null) {
                instance.setMicMode(mode)
            } else {
                AppPrefs(context).micMode = mode
                val next = synchronized(legacyLock) {
                    currentState.copy(micMode = mode).also { currentState = it }
                }
                for (l in legacyListeners) l.onSessionStateChanged(next)
            }
        }

        @Deprecated("v0.2.0 compat - use IntercomController.setPttPressed")
        fun setPttPressed(pressed: Boolean) {
            activeInstance?.setPttPressed(pressed)
        }

        @Suppress("DEPRECATION")
        @Deprecated("v0.2.0 compat - use IntercomController.updateSettings")
        fun reloadConfig(context: Context) {
            val instance = activeInstance
            if (instance != null) {
                instance.reloadConfigFromPrefs()
            } else {
                val cfg = AppPrefs(context).loadConfig()
                val next = synchronized(legacyLock) {
                    currentState.copy(
                        role = cfg.role,
                        roomPin = cfg.roomPin,
                        micMode = cfg.micMode,
                        keepVoiceChannelOpen = cfg.keepVoiceChannelOpen,
                        audioOutputMode = cfg.audioOutputMode
                    ).also { currentState = it }
                }
                for (l in legacyListeners) l.onSessionStateChanged(next)
            }
        }
    }
}
