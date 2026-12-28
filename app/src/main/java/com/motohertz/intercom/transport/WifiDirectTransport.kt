package com.motohertz.intercom.transport

import android.Manifest
import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.location.LocationManager
import android.net.Network
import android.net.wifi.WifiManager
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pDevice
import android.net.wifi.p2p.WifiP2pGroup
import android.net.wifi.p2p.WifiP2pInfo
import android.net.wifi.p2p.WifiP2pManager
import android.net.wifi.p2p.nsd.WifiP2pDnsSdServiceInfo
import android.net.wifi.p2p.nsd.WifiP2pDnsSdServiceRequest
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import androidx.annotation.RequiresApi
import androidx.core.content.ContextCompat
import com.motohertz.intercom.core.PacketProtocol
import com.motohertz.intercom.core.QrPayloadCodec
import com.motohertz.intercom.domain.DiagnosticCode
import com.motohertz.intercom.domain.DiagnosticEvent
import com.motohertz.intercom.domain.DiagnosticSeverity
import com.motohertz.intercom.domain.QuickFixAction
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * MotoHertz v2 Offline Wi-Fi Direct (P2P) Multi-Peer Transport carrying [PacketProtocol] v2
 * datagrams over UDP bound strictly to the local `p2p*` interface.
 *
 * Key v2 guarantees:
 * - Zero blind `connect()` to random nearby devices and zero OS invitation popups on API 29+.
 * - Async Host startup state machine: `requestGroupInfo -> removeGroup (if stale) -> 350 ms settle
 *   -> createGroup` with `enablePersistentMode(false)` and `GROUP_OWNER_BAND_5GHZ` (with `AUTO`
 *   fallback) so 2.4 GHz Bluetooth TWS earbuds stay interference-free.
 * - Opens & binds UDP socket ONLY after `groupFormed` via [LocalSocketBinder] (local P2P IPv4 +
 *   per-socket `Network.bindSocket`, including async `onNetworkAvailable` binding), eliminating
 *   Samsung S22 / Redmi Note 12 cellular routing leaks.
 * - Multi-peer Host support (2–6 riders) with zero-allocation RX/TX hot path.
 * - Passive `_motohertz._udp` DNS-SD service advertisement on Host, paused during active audio or Eco mode.
 */
class WifiDirectTransport private constructor(
    private val appContext: Context?,
    private val port: Int,
    private val monoClock: MonoClock,
    private val testInterfaceResolver: ((String?) -> LocalSocketBinder.ResolvedInterface?)?
) : IntercomTransport {

    constructor(
        context: Context,
        port: Int = UDP_PORT,
        clock: MonoClock = MonoClock { System.currentTimeMillis() }
    ) : this(
        appContext = context.applicationContext,
        port = port,
        monoClock = clock,
        testInterfaceResolver = null
    )

    internal constructor(
        port: Int = 0,
        clock: MonoClock = MonoClock { System.currentTimeMillis() },
        testInterfaceResolver: (String?) -> LocalSocketBinder.ResolvedInterface?
    ) : this(
        appContext = null,
        port = port,
        monoClock = clock,
        testInterfaceResolver = testInterfaceResolver
    )

    enum class HostGroupPhase {
        IDLE,
        CHECKING_STALE_GROUP,
        REMOVING_STALE_GROUP,
        CREATING_GROUP_5GHZ,
        CREATING_GROUP_AUTO,
        CREATING_GROUP_LEGACY,
        AWAITING_GROUP_INFO,
        BINDING_SOCKET,
        READY_HOST
    }

    override val id: TransportId = TransportId.WIFI_DIRECT

    @Volatile
    override var state: TransportState = TransportState.STOPPED
        private set

    @Volatile
    var hostPhase: HostGroupPhase = HostGroupPhase.IDLE
        private set

    private val running = AtomicBoolean(false)
    private val generation = AtomicInteger(0)
    private val random = SecureRandom()
    private val peerTable = UdpPeerTable()
    private val udpSender = ZeroAllocUdpSender()

    /** Cached error callback avoiding per-packet callable reference allocation in the TX hot path. */
    private val onUdpSendErrorCallback: (IOException) -> Unit = { ioe ->
        onUdpSendIoError(ioe)
    }

    private val mainHandler: Handler? by lazy {
        appContext?.let { Handler(Looper.getMainLooper()) }
    }
    private val wifiP2pManager: WifiP2pManager? by lazy {
        appContext?.getSystemService(Context.WIFI_P2P_SERVICE) as? WifiP2pManager
    }
    private val wifiManager: WifiManager? by lazy {
        appContext?.getSystemService(Context.WIFI_SERVICE) as? WifiManager
    }

    private var role: TransportRole = TransportRole.HOST
    private var roomPin: String = PacketProtocol.DEFAULT_PIN
    private var expectedSessionTag: Int = PacketProtocol.pinToSessionTag(PacketProtocol.DEFAULT_PIN)
    private var activeHints: TransportHints = TransportHints()

    @Volatile
    private var listener: TransportListener? = null

    @Volatile
    private var intercomListener: IntercomTransportListener? = null

    private var channel: WifiP2pManager.Channel? = null
    private var receiverRegistered: Boolean = false
    private var networkTracker: LocalSocketBinder.NetworkTrackerHandle? = null

    // Host credentials & DNS-SD room metadata
    @Volatile
    private var hostSsid: String = ""

    @Volatile
    private var hostPassphrase: String = ""

    @Volatile
    private var hostSalt: String = ""

    @Volatile
    private var hostUsedLegacyGroup: Boolean = false

    private var legacyGroupInfoRetries: Int = 0

    @Volatile
    private var hostRoomName: String = ""

    @Volatile
    private var hostDisplayName: String = "Host"

    @Volatile
    private var advertisedPeerCount: Int = 1

    @Volatile
    private var advertisedMaxPeers: Int = PacketProtocol.MAX_ROOM_PEERS

    @Volatile
    private var advertisingPaused: Boolean = false

    private var activeLocalService: WifiP2pDnsSdServiceInfo? = null

    // Client silent join & radar discovery state
    private var clientTargetSsid: String = ""
    private var clientTargetPassphrase: String = ""
    private var clientTargetDeviceAddress: String = ""
    private var clientJoinAttempts: Int = 0
    private var clientJoinInFlight: Boolean = false
    private var clientRadarRequest: WifiP2pDnsSdServiceRequest? = null

    // Group & UDP socket state
    @Volatile
    private var activeGroupInterface: String? = null

    @Volatile
    private var resolvedP2pInterface: LocalSocketBinder.ResolvedInterface? = null

    @Volatile
    private var groupFormed: Boolean = false

    private val socketBindInFlight = AtomicBoolean(false)

    @Volatile
    private var udpSocket: DatagramSocket? = null
    private var rxThread: Thread? = null
    private val routeRebindAttempted = AtomicBoolean(false)

    @Volatile
    private var defaultPeerEndpoint: InetSocketAddress? = null

    private val clientJoinWatchdog = Runnable {
        if (!running.get() || role != TransportRole.CLIENT || groupFormed) return@Runnable
        onClientSilentJoinTimeout()
    }

    private val clientRadarTimeout = Runnable {
        if (!running.get() || role != TransportRole.CLIENT || groupFormed || clientJoinInFlight) return@Runnable
        stopClientDnsSdRadar()
        emitDiagnostic(
            severity = DiagnosticSeverity.WARNING,
            code = DiagnosticCode.P2P_SILENT_JOIN_TIMEOUT,
            message = "No matching MotoHertz Wi-Fi Direct room found nearby. Scan the Host QR code or switch to Hotspot / LAN.",
            quickFix = QuickFixAction.SWITCH_TO_LAN_HOTSPOT
        )
        updateState(TransportState.ERROR, "No matching Wi-Fi Direct room found")
    }

    private val p2pReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (!running.get()) return
            when (intent.action) {
                WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION -> {
                    val p2pState = intent.getIntExtra(
                        WifiP2pManager.EXTRA_WIFI_STATE,
                        WifiP2pManager.WIFI_P2P_STATE_DISABLED
                    )
                    if (p2pState != WifiP2pManager.WIFI_P2P_STATE_ENABLED) {
                        emitDiagnostic(
                            severity = DiagnosticSeverity.ERROR,
                            code = DiagnosticCode.P2P_WIFI_DISABLED,
                            message = "Wi-Fi Direct disabled. Enable Wi-Fi to continue.",
                            quickFix = QuickFixAction.ENABLE_WIFI
                        )
                        updateState(TransportState.ERROR, "Wi-Fi is disabled")
                    }
                }

                WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION -> {
                    requestConnectionAndGroupInfo()
                }
            }
        }
    }

    // -------------------------------------------------------------------------
    // IntercomTransport lifecycle
    // -------------------------------------------------------------------------

    override fun isPreconditionMet(): Boolean {
        val ctx = appContext ?: return testInterfaceResolver != null
        if (wifiP2pManager == null) return false
        if (!hasWifiDirectPermission(ctx)) return false
        val wifiEnabled = runCatching { wifiManager?.isWifiEnabled }.getOrNull()
        if (wifiEnabled == false) return false
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU && !isLocationEnabled(ctx)) {
            return false
        }
        return true
    }

    override fun start(role: TransportRole, pin: String, listener: TransportListener) {
        val intercom = listener as? IntercomTransportListener
        val config = TransportStartConfig(role = role, pin = pin)
        startInternal(config, listener, intercom)
    }

    override fun start(config: TransportStartConfig, listener: IntercomTransportListener) {
        startInternal(config, listener, listener)
    }

    private fun startInternal(
        config: TransportStartConfig,
        baseListener: TransportListener,
        v2Listener: IntercomTransportListener?
    ) {
        if (running.get()) stop()

        val gen = generation.incrementAndGet()
        this.listener = baseListener
        this.intercomListener = v2Listener
        this.role = config.role
        this.roomPin = PacketProtocol.normalizePin(config.pin)
        this.expectedSessionTag = PacketProtocol.pinToSessionTag(this.roomPin)
        this.activeHints = config.hints
        this.hostRoomName = config.hints.roomName
        this.hostDisplayName = config.hints.hostName.ifBlank { "Host" }
        this.advertisedPeerCount = 1
        this.advertisedMaxPeers = PacketProtocol.MAX_ROOM_PEERS
        this.activeGroupInterface = null
        this.resolvedP2pInterface = null
        this.groupFormed = false
        this.hostUsedLegacyGroup = false
        this.legacyGroupInfoRetries = 0
        this.defaultPeerEndpoint = null
        this.clientJoinAttempts = 0
        this.clientJoinInFlight = false
        this.socketBindInFlight.set(false)
        this.routeRebindAttempted.set(false)
        peerTable.clear()

        // Pure JVM loopback test mode when constructed with testInterfaceResolver
        if (appContext == null && testInterfaceResolver != null) {
            running.set(true)
            startTestHarnessMode()
            return
        }

        val ctx = appContext
        val manager = wifiP2pManager
        if (ctx == null || manager == null) {
            emitDiagnostic(
                severity = DiagnosticSeverity.ERROR,
                code = DiagnosticCode.P2P_WIFI_DISABLED,
                message = "Wi-Fi Direct hardware is not supported on this device.",
                quickFix = QuickFixAction.SWITCH_TO_BLUETOOTH
            )
            updateState(TransportState.ERROR, "Wi-Fi Direct unsupported on this device")
            return
        }

        if (!hasWifiDirectPermission(ctx)) {
            emitDiagnostic(
                severity = DiagnosticSeverity.ERROR,
                code = DiagnosticCode.P2P_PERMISSION_MISSING,
                message = "Nearby Wi-Fi permission is required for Wi-Fi Direct.",
                quickFix = QuickFixAction.GRANT_PERMISSIONS
            )
            updateState(TransportState.ERROR, "Nearby Wi-Fi permission required")
            return
        }

        val wifiEnabled = runCatching { wifiManager?.isWifiEnabled }.getOrNull()
        if (wifiEnabled == false) {
            emitDiagnostic(
                severity = DiagnosticSeverity.ERROR,
                code = DiagnosticCode.P2P_WIFI_DISABLED,
                message = "Wi-Fi is turned off. Enable Wi-Fi to use Wi-Fi Direct.",
                quickFix = QuickFixAction.ENABLE_WIFI
            )
            updateState(TransportState.ERROR, "Wi-Fi is turned off")
            return
        }

        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU && !isLocationEnabled(ctx)) {
            emitDiagnostic(
                severity = DiagnosticSeverity.ERROR,
                code = DiagnosticCode.P2P_LOCATION_OFF,
                message = "Location services must be enabled for Wi-Fi Direct on this Android version.",
                quickFix = QuickFixAction.ENABLE_LOCATION_SERVICES
            )
            updateState(TransportState.ERROR, "Location services turned off")
            return
        }

        running.set(true)
        updateState(TransportState.STARTING, "Initializing Wi-Fi Direct")

        networkTracker = LocalSocketBinder.registerLocalWifiNetworkTracker(ctx) { network ->
            onWifiNetworkAvailable(ctx, gen, network)
        }

        val ch = manager.initialize(ctx, Looper.getMainLooper()) {
            if (isActiveGen(gen)) {
                emitDiagnostic(
                    severity = DiagnosticSeverity.ERROR,
                    code = DiagnosticCode.P2P_SOCKET_ROUTE_ERROR,
                    message = "Wi-Fi Direct framework channel disconnected.",
                    quickFix = QuickFixAction.RESET_WIFI_DIRECT
                )
                updateState(TransportState.ERROR, "Wi-Fi Direct channel lost")
            }
        }
        channel = ch

        val filter = IntentFilter().apply {
            addAction(WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION)
            addAction(WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION)
        }
        runCatching {
            ContextCompat.registerReceiver(ctx, p2pReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
            receiverRegistered = true
        }.onFailure {
            safeLogW(TAG, "Failed to register Wi-Fi Direct broadcast receiver", it)
        }

        if (role == TransportRole.HOST) {
            prepareHostCredentials()
            beginHostStartupMachine(gen)
        } else {
            beginClientJoinFlow(gen)
        }
    }

    override fun stop() {
        val wasRunning = running.getAndSet(false)
        generation.incrementAndGet()
        hostPhase = HostGroupPhase.IDLE
        socketBindInFlight.set(false)
        legacyGroupInfoRetries = 0
        hostUsedLegacyGroup = false

        mainHandler?.removeCallbacksAndMessages(null)
        closeUdpSocketAndJoinRx()

        peerTable.clear()
        defaultPeerEndpoint = null
        activeGroupInterface = null
        resolvedP2pInterface = null
        groupFormed = false
        clientJoinInFlight = false
        activeLocalService = null
        clientRadarRequest = null

        val ctx = appContext
        if (receiverRegistered && ctx != null) {
            receiverRegistered = false
            runCatching { ctx.unregisterReceiver(p2pReceiver) }
        }

        runCatching { networkTracker?.close() }
        networkTracker = null

        val manager = wifiP2pManager
        val ch = channel
        channel = null

        if (wasRunning && manager != null && ch != null) {
            runCatching { manager.clearLocalServices(ch, null) }
            runCatching { manager.clearServiceRequests(ch, null) }
            runCatching { manager.stopPeerDiscovery(ch, null) }
            runCatching { manager.cancelConnect(ch, null) }
            runCatching { manager.removeGroup(ch, null) }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                runCatching { ch.close() }
            }
        }

        updateState(TransportState.STOPPED, "")
        listener = null
        intercomListener = null
    }

    private fun onWifiNetworkAvailable(ctx: Context, gen: Int, network: Network) {
        if (!isActiveGen(gen)) return
        val resolved = resolvedP2pInterface ?: return
        if (LocalSocketBinder.bindSocketIfNetworkMatches(ctx, network, resolved, udpSocket) &&
            resolved.network == null
        ) {
            resolvedP2pInterface = resolved.copy(network = network)
        }
    }

    // -------------------------------------------------------------------------
    // Multi-peer routing & zero-allocation TX
    // -------------------------------------------------------------------------

    override fun bindPeerEndpoint(peerId: Int, endpointKey: String) {
        if (peerTable.bindPeer(peerId, endpointKey, monoClock.nowMs())) {
            if (role == TransportRole.HOST && state != TransportState.CONNECTED) {
                updateState(TransportState.CONNECTED, "Connected (${peerTable.peerCount()} rider(s))")
            }
        }
    }

    override fun unbindPeer(peerId: Int) {
        peerTable.unbindPeer(peerId)
        if (role == TransportRole.HOST && peerTable.peerCount() == 0 && running.get() && groupFormed) {
            updateState(TransportState.SEARCHING, "Wi-Fi Direct group open — waiting for riders")
        }
    }

    override fun send(packet: PacketProtocol.Packet): Boolean {
        return broadcast(packet, excludePeerId = null)
    }

    override fun sendToPeer(peerId: Int, packet: PacketProtocol.Packet): Boolean {
        val sock = udpSocket ?: return false
        if (!running.get() || sock.isClosed) return false
        val peer = peerTable.getPeer(peerId)
        if (peer != null) {
            return udpSender.sendPacket(sock, peer.address, peer.port, packet, onUdpSendErrorCallback)
        }
        if (role == TransportRole.CLIENT && peerId == PacketProtocol.SENDER_HOST) {
            val host = defaultPeerEndpoint ?: return false
            val addr = host.address ?: return false
            return udpSender.sendPacket(sock, addr, host.port, packet, onUdpSendErrorCallback)
        }
        return false
    }

    override fun sendToEndpoint(endpointKey: String, packet: PacketProtocol.Packet): Boolean {
        val sock = udpSocket ?: return false
        if (!running.get() || sock.isClosed) return false
        val target = peerTable.resolveEndpointAddress(endpointKey) ?: return false
        val addr = target.address ?: return false
        return udpSender.sendPacket(sock, addr, target.port, packet, onUdpSendErrorCallback)
    }

    override fun broadcast(packet: PacketProtocol.Packet, excludePeerId: Int?): Boolean {
        val sock = udpSocket ?: return false
        if (!running.get() || sock.isClosed) return false
        return udpSender.broadcastPacket(
            sock = sock,
            peers = peerTable.snapshotPeersArray(),
            packet = packet,
            excludePeerId = excludePeerId,
            fallbackEndpoint = defaultPeerEndpoint,
            onIoError = onUdpSendErrorCallback
        )
    }

    override fun broadcastRaw(
        data: ByteArray,
        offset: Int,
        length: Int,
        urgent: Boolean,
        excludePeerId: Int?
    ): Boolean {
        val sock = udpSocket ?: return false
        if (!running.get() || sock.isClosed) return false
        return udpSender.broadcastRaw(
            sock = sock,
            peers = peerTable.snapshotPeersArray(),
            data = data,
            offset = offset,
            length = length,
            excludePeerId = excludePeerId,
            fallbackEndpoint = defaultPeerEndpoint,
            onIoError = onUdpSendErrorCallback
        )
    }

    override fun sendRawToPeer(
        peerId: Int,
        data: ByteArray,
        offset: Int,
        length: Int,
        urgent: Boolean
    ): Boolean {
        val sock = udpSocket ?: return false
        if (!running.get() || sock.isClosed) return false
        val peer = peerTable.getPeer(peerId)
        if (peer != null) {
            return udpSender.sendRaw(sock, peer.address, peer.port, data, offset, length, onUdpSendErrorCallback)
        }
        if (role == TransportRole.CLIENT && peerId == PacketProtocol.SENDER_HOST) {
            val host = defaultPeerEndpoint ?: return false
            val addr = host.address ?: return false
            return udpSender.sendRaw(sock, addr, host.port, data, offset, length, onUdpSendErrorCallback)
        }
        return false
    }

    /**
     * Updates Host room metadata for passive DNS-SD advertising. Automatically pauses
     * advertisement when the room reaches [maxPeers].
     */
    fun updateRoomMetadata(
        roomName: String,
        hostName: String,
        peerCount: Int,
        maxPeers: Int = PacketProtocol.MAX_ROOM_PEERS
    ) {
        this.hostRoomName = roomName.trim()
        this.hostDisplayName = hostName.trim().ifBlank { "Host" }
        this.advertisedMaxPeers = maxPeers.coerceIn(1, PacketProtocol.MAX_ROOM_PEERS)
        this.advertisedPeerCount = peerCount.coerceIn(1, advertisedMaxPeers)
        if (running.get() && role == TransportRole.HOST && hostPhase == HostGroupPhase.READY_HOST) {
            refreshHostDnsSdAdvertisement()
        }
    }

    /**
     * Pauses or resumes passive Host DNS-SD local service advertisement (call `paused = true`
     * during active riding audio or Thermal Eco mode to keep Wi-Fi radio activity minimal).
     */
    fun setDiscoveryAdvertisingPaused(paused: Boolean) {
        advertisingPaused = paused
        if (running.get() && role == TransportRole.HOST && hostPhase == HostGroupPhase.READY_HOST) {
            refreshHostDnsSdAdvertisement()
        }
    }

    internal fun boundLocalPort(): Int = udpSocket?.localPort ?: -1

    internal fun currentPeerCount(): Int = peerTable.peerCount()

    internal fun currentHostSalt(): String = hostSalt

    // -------------------------------------------------------------------------
    // Host Async Startup State Machine
    // requestGroupInfo -> removeGroup (if stale) -> 350ms settle -> createGroup
    // -------------------------------------------------------------------------

    private fun prepareHostCredentials() {
        val nonce2 = generateRandomAlphaNum(2, random)
        hostSsid = activeHints.p2pSsid.takeIf { isValidP2pSsid(it) }
            ?: generateHostSsid(roomPin, nonce2)

        val customPass = activeHints.p2pPassphrase.takeIf { isValidP2pPassphrase(it) }
        if (customPass != null) {
            // Custom hint passphrase does not match a derived PIN+salt -> never advertise a bogus salt!
            hostPassphrase = customPass
            hostSalt = ""
        } else {
            val salt = generateRandomBase62(4, random)
            hostSalt = salt
            hostPassphrase = QrPayloadCodec.deriveP2pPassphrase(roomPin, salt)
        }
    }

    @SuppressLint("MissingPermission")
    private fun beginHostStartupMachine(gen: Int) {
        val manager = wifiP2pManager ?: return
        val ch = channel ?: return
        hostPhase = HostGroupPhase.CHECKING_STALE_GROUP
        hostUsedLegacyGroup = false
        legacyGroupInfoRetries = 0
        updateState(TransportState.STARTING, "Checking Wi-Fi Direct group state")

        manager.requestGroupInfo(ch) { existingGroup: WifiP2pGroup? ->
            if (!isActiveGen(gen)) return@requestGroupInfo
            if (existingGroup != null) {
                hostPhase = HostGroupPhase.REMOVING_STALE_GROUP
                emitDiagnostic(
                    severity = DiagnosticSeverity.INFO,
                    code = DiagnosticCode.P2P_GROUP_BUSY_RECOVERED,
                    message = "Clearing stale Wi-Fi Direct group before hosting."
                )
                manager.removeGroup(ch, object : WifiP2pManager.ActionListener {
                    override fun onSuccess() {
                        scheduleCreateHostGroupAfterSettle(gen)
                    }

                    override fun onFailure(reason: Int) {
                        safeLogW(TAG, "Stale removeGroup returned code=$reason; settling before createGroup")
                        scheduleCreateHostGroupAfterSettle(gen)
                    }
                })
            } else {
                createHostGroup(gen, prefer5Ghz = true, legacyFallback = false)
            }
        }
    }

    private fun scheduleCreateHostGroupAfterSettle(gen: Int) {
        mainHandler?.postDelayed({
            if (!isActiveGen(gen)) return@postDelayed
            createHostGroup(gen, prefer5Ghz = true, legacyFallback = false)
        }, GROUP_SETTLE_DELAY_MS)
    }

    @SuppressLint("MissingPermission")
    private fun createHostGroup(gen: Int, prefer5Ghz: Boolean, legacyFallback: Boolean) {
        val manager = wifiP2pManager ?: return
        val ch = channel ?: return
        if (!isActiveGen(gen)) return

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && !legacyFallback) {
            hostUsedLegacyGroup = false
            hostPhase = if (prefer5Ghz) HostGroupPhase.CREATING_GROUP_5GHZ else HostGroupPhase.CREATING_GROUP_AUTO
            val bandLabel = if (prefer5Ghz) "5 GHz" else "Auto band"
            updateState(TransportState.SEARCHING, "Creating Wi-Fi Direct group ($bandLabel)")
            val config = buildHostConfigApi29(hostSsid, hostPassphrase, prefer5Ghz)

            manager.createGroup(ch, config, object : WifiP2pManager.ActionListener {
                override fun onSuccess() {
                    if (!isActiveGen(gen)) return
                    hostPhase = HostGroupPhase.AWAITING_GROUP_INFO
                    updateState(TransportState.SEARCHING, "Group open — retrieving credentials")
                    requestConnectionAndGroupInfo()
                }

                override fun onFailure(reason: Int) {
                    if (!isActiveGen(gen)) return
                    if (prefer5Ghz) {
                        emitDiagnostic(
                            severity = DiagnosticSeverity.WARNING,
                            code = DiagnosticCode.P2P_5GHZ_FALLBACK_AUTO,
                            message = "5 GHz Wi-Fi Direct group rejected (code $reason); falling back to automatic band."
                        )
                        mainHandler?.postDelayed({
                            if (isActiveGen(gen)) {
                                createHostGroup(gen, prefer5Ghz = false, legacyFallback = false)
                            }
                        }, BAND_RETRY_DELAY_MS)
                    } else {
                        mainHandler?.postDelayed({
                            if (isActiveGen(gen)) {
                                createHostGroup(gen, prefer5Ghz = false, legacyFallback = true)
                            }
                        }, BAND_RETRY_DELAY_MS)
                    }
                }
            })
        } else {
            hostUsedLegacyGroup = true
            hostSalt = "" // Legacy OS-assigned passphrase cannot be derived from PIN+salt
            hostPhase = HostGroupPhase.CREATING_GROUP_LEGACY
            updateState(TransportState.SEARCHING, "Creating Wi-Fi Direct group")
            manager.createGroup(ch, object : WifiP2pManager.ActionListener {
                override fun onSuccess() {
                    if (!isActiveGen(gen)) return
                    hostPhase = HostGroupPhase.AWAITING_GROUP_INFO
                    requestConnectionAndGroupInfo()
                }

                override fun onFailure(reason: Int) {
                    if (!isActiveGen(gen)) return
                    if (reason == WifiP2pManager.BUSY) {
                        emitDiagnostic(
                            severity = DiagnosticSeverity.INFO,
                            code = DiagnosticCode.P2P_GROUP_BUSY_RECOVERED,
                            message = "Wi-Fi Direct reported BUSY; checking active group."
                        )
                        requestConnectionAndGroupInfo()
                    } else {
                        val ctx = appContext
                        val locationOff = ctx != null && !isLocationEnabled(ctx)
                        emitDiagnostic(
                            severity = DiagnosticSeverity.ERROR,
                            code = if (locationOff) DiagnosticCode.P2P_LOCATION_OFF else DiagnosticCode.P2P_SOCKET_ROUTE_ERROR,
                            message = if (locationOff) {
                                "Wi-Fi Direct group creation failed (code $reason) while Location is off."
                            } else {
                                "Failed to create Wi-Fi Direct group (code $reason)."
                            },
                            quickFix = if (locationOff) {
                                QuickFixAction.ENABLE_LOCATION_SERVICES
                            } else {
                                QuickFixAction.RESET_WIFI_DIRECT
                            }
                        )
                        updateState(TransportState.ERROR, "Failed to create Wi-Fi Direct group (code $reason)")
                    }
                }
            })
        }
    }

    // -------------------------------------------------------------------------
    // Client Silent QR / Radar Join (API 29+ Zero OS Popup)
    // -------------------------------------------------------------------------

    @SuppressLint("MissingPermission")
    private fun beginClientJoinFlow(gen: Int) {
        val manager = wifiP2pManager ?: return
        val ch = channel ?: return

        clientTargetSsid = activeHints.p2pSsid.trim()
        clientTargetPassphrase = activeHints.p2pPassphrase.trim()
        clientTargetDeviceAddress = ""

        val hasSilentCreds = isValidP2pSsid(clientTargetSsid) && isValidP2pPassphrase(clientTargetPassphrase)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && hasSilentCreds) {
            manager.requestGroupInfo(ch) { existing: WifiP2pGroup? ->
                if (!isActiveGen(gen)) return@requestGroupInfo
                if (existing != null && existing.networkName == clientTargetSsid) {
                    requestConnectionAndGroupInfo()
                } else if (existing != null) {
                    manager.removeGroup(ch, object : WifiP2pManager.ActionListener {
                        override fun onSuccess() {
                            scheduleClientSilentConnect(gen, GROUP_SETTLE_DELAY_MS)
                        }

                        override fun onFailure(reason: Int) {
                            scheduleClientSilentConnect(gen, GROUP_SETTLE_DELAY_MS)
                        }
                    })
                } else {
                    performClientSilentConnectApi29(gen)
                }
            }
        } else {
            // No QR credentials supplied (or API 26-28): discover ONLY matching MotoHertz DNS-SD rooms
            // — never blindly connect to generic nearby Wi-Fi Direct devices!
            startClientMotoHertzDnsSdLookup(gen)
        }
    }

    private fun scheduleClientSilentConnect(gen: Int, delayMs: Long) {
        mainHandler?.postDelayed({
            if (isActiveGen(gen) && !groupFormed) {
                performClientSilentConnectApi29(gen)
            }
        }, delayMs)
    }

    @SuppressLint("MissingPermission")
    private fun performClientSilentConnectApi29(gen: Int) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            performClientLegacyDirectedConnect(gen)
            return
        }
        val manager = wifiP2pManager ?: return
        val ch = channel ?: return
        if (!isActiveGen(gen)) return

        clientJoinAttempts++
        clientJoinInFlight = true
        updateState(TransportState.CONNECTING, "Joining $clientTargetSsid")

        val config = buildSilentClientConfigApi29(clientTargetSsid, clientTargetPassphrase)
        mainHandler?.removeCallbacks(clientJoinWatchdog)
        mainHandler?.postDelayed(clientJoinWatchdog, SILENT_JOIN_TIMEOUT_MS)

        manager.connect(ch, config, object : WifiP2pManager.ActionListener {
            override fun onSuccess() {
                // Connection confirmation arrives via WIFI_P2P_CONNECTION_CHANGED_ACTION
                safeLogD(TAG, "Silent P2P connect initiated for $clientTargetSsid")
            }

            override fun onFailure(reason: Int) {
                if (!isActiveGen(gen)) return
                clientJoinInFlight = false
                safeLogW(TAG, "Silent P2P connect failed: reason=$reason (attempt $clientJoinAttempts)")
                if (clientJoinAttempts < MAX_CLIENT_JOIN_ATTEMPTS) {
                    scheduleClientSilentConnect(gen, BAND_RETRY_DELAY_MS)
                } else {
                    onClientSilentJoinTimeout()
                }
            }
        })
    }

    @SuppressLint("MissingPermission")
    private fun performClientLegacyDirectedConnect(gen: Int) {
        val manager = wifiP2pManager ?: return
        val ch = channel ?: return
        val mac = clientTargetDeviceAddress
        if (!isActiveGen(gen) || mac.isBlank()) {
            onClientSilentJoinTimeout()
            return
        }
        clientJoinAttempts++
        clientJoinInFlight = true
        updateState(TransportState.CONNECTING, "Connecting to MotoHertz Host")

        val config = WifiP2pConfig().apply {
            deviceAddress = mac
            groupOwnerIntent = 0
        }
        mainHandler?.removeCallbacks(clientJoinWatchdog)
        mainHandler?.postDelayed(clientJoinWatchdog, SILENT_JOIN_TIMEOUT_MS)

        manager.connect(ch, config, object : WifiP2pManager.ActionListener {
            override fun onSuccess() {
                safeLogD(TAG, "Directed legacy P2P connect initiated to $mac")
            }

            override fun onFailure(reason: Int) {
                if (!isActiveGen(gen)) return
                clientJoinInFlight = false
                onClientSilentJoinTimeout()
            }
        })
    }

    @SuppressLint("MissingPermission")
    private fun onClientSilentJoinTimeout() {
        val gen = generation.get()
        val manager = wifiP2pManager
        val ch = channel
        mainHandler?.removeCallbacks(clientJoinWatchdog)
        clientJoinInFlight = false

        if (manager != null && ch != null) {
            runCatching { manager.cancelConnect(ch, null) }
        }

        if (clientJoinAttempts < MAX_CLIENT_JOIN_ATTEMPTS &&
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
            isValidP2pSsid(clientTargetSsid) &&
            isValidP2pPassphrase(clientTargetPassphrase)
        ) {
            scheduleClientSilentConnect(gen, BAND_RETRY_DELAY_MS)
            return
        }

        emitDiagnostic(
            severity = DiagnosticSeverity.WARNING,
            code = DiagnosticCode.P2P_SILENT_JOIN_TIMEOUT,
            message = "Wi-Fi Direct silent join timed out. Verify Host room is active or switch to Hotspot / LAN.",
            quickFix = QuickFixAction.SWITCH_TO_LAN_HOTSPOT
        )
        updateState(TransportState.ERROR, "Wi-Fi Direct join timed out")
    }

    @SuppressLint("MissingPermission")
    private fun startClientMotoHertzDnsSdLookup(gen: Int) {
        val manager = wifiP2pManager ?: return
        val ch = channel ?: return
        val expectedVerifier = PacketProtocol.pinToShortVerifierHex(roomPin)

        updateState(TransportState.SEARCHING, "Searching for MotoHertz Wi-Fi Direct room")
        val txtListener = WifiP2pManager.DnsSdTxtRecordListener { fullDomain, record, srcDevice: WifiP2pDevice ->
            if (!isActiveGen(gen) || groupFormed || clientJoinInFlight) return@DnsSdTxtRecordListener
            if (!fullDomain.contains("motohertz", ignoreCase = true)) return@DnsSdTxtRecordListener

            val room = NearbyRoomDiscovery.TxtRecordCodec.parseP2pTxtRecord(
                txt = record,
                deviceAddress = srcDevice.deviceAddress.orEmpty(),
                discoveredAtMs = monoClock.nowMs()
            ) ?: return@DnsSdTxtRecordListener

            if (!room.pinHashHex.equals(expectedVerifier, ignoreCase = true)) return@DnsSdTxtRecordListener

            // Verified matching MotoHertz room! Stop discovery before connecting to prevent radio stutter.
            stopClientDnsSdRadar()
            clientTargetSsid = room.p2pSsid
            clientTargetDeviceAddress = room.p2pDeviceAddress
            clientTargetPassphrase = if (room.p2pSalt.isNotBlank()) {
                QrPayloadCodec.deriveP2pPassphrase(roomPin, room.p2pSalt)
            } else {
                ""
            }

            mainHandler?.postDelayed({
                if (!isActiveGen(gen) || groupFormed) return@postDelayed
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
                    isValidP2pSsid(clientTargetSsid) &&
                    isValidP2pPassphrase(clientTargetPassphrase)
                ) {
                    performClientSilentConnectApi29(gen)
                } else {
                    performClientLegacyDirectedConnect(gen)
                }
            }, GROUP_SETTLE_DELAY_MS)
        }

        val serviceListener = WifiP2pManager.DnsSdServiceResponseListener { _, _, _ -> }
        manager.setDnsSdResponseListeners(ch, serviceListener, txtListener)

        val req = WifiP2pDnsSdServiceRequest.newInstance()
        clientRadarRequest = req
        mainHandler?.removeCallbacks(clientRadarTimeout)
        mainHandler?.postDelayed(clientRadarTimeout, CLIENT_RADAR_TIMEOUT_MS)

        manager.addServiceRequest(ch, req, object : WifiP2pManager.ActionListener {
            override fun onSuccess() {
                if (!isActiveGen(gen)) return
                manager.discoverServices(ch, object : WifiP2pManager.ActionListener {
                    override fun onSuccess() {
                        safeLogD(TAG, "Client MotoHertz DNS-SD lookup active")
                    }

                    override fun onFailure(reason: Int) {
                        if (!isActiveGen(gen)) return
                        emitDiagnostic(
                            severity = DiagnosticSeverity.WARNING,
                            code = DiagnosticCode.P2P_SILENT_JOIN_TIMEOUT,
                            message = "Wi-Fi Direct service lookup failed (code $reason).",
                            quickFix = QuickFixAction.SWITCH_TO_LAN_HOTSPOT
                        )
                        updateState(TransportState.ERROR, "Wi-Fi Direct lookup failed (code $reason)")
                    }
                })
            }

            override fun onFailure(reason: Int) {
                if (!isActiveGen(gen)) return
                updateState(TransportState.ERROR, "Failed to register Wi-Fi Direct lookup (code $reason)")
            }
        })
    }

    @SuppressLint("MissingPermission")
    private fun stopClientDnsSdRadar() {
        mainHandler?.removeCallbacks(clientRadarTimeout)
        val manager = wifiP2pManager ?: return
        val ch = channel ?: return
        if (clientRadarRequest != null) {
            clientRadarRequest = null
            runCatching { manager.clearServiceRequests(ch, null) }
            runCatching { manager.stopPeerDiscovery(ch, null) }
        }
    }

    // -------------------------------------------------------------------------
    // Group Info -> Post-groupFormed LocalSocketBinder UDP Socket Setup
    // -------------------------------------------------------------------------

    @SuppressLint("MissingPermission")
    private fun requestConnectionAndGroupInfo() {
        val manager = wifiP2pManager ?: return
        val ch = channel ?: return
        val gen = generation.get()
        if (!isActiveGen(gen)) return

        manager.requestConnectionInfo(ch) { info: WifiP2pInfo? ->
            if (!isActiveGen(gen) || info == null) return@requestConnectionInfo
            if (!info.groupFormed) {
                val wasFormed = groupFormed
                groupFormed = false
                socketBindInFlight.set(false)
                if (wasFormed) {
                    closeUdpSocketAndJoinRx()
                    peerTable.clear()
                    defaultPeerEndpoint = null
                    resolvedP2pInterface = null
                    if (role == TransportRole.HOST) {
                        updateState(TransportState.SEARCHING, "Wi-Fi Direct group lost — recreating")
                        beginHostStartupMachine(gen)
                    } else {
                        updateState(TransportState.SEARCHING, "Wi-Fi Direct group disconnected")
                    }
                }
                return@requestConnectionInfo
            }

            groupFormed = true
            mainHandler?.removeCallbacks(clientJoinWatchdog)
            stopClientDnsSdRadar()

            manager.requestGroupInfo(ch) { group: WifiP2pGroup? ->
                if (!isActiveGen(gen)) return@requestGroupInfo
                val ifName = group?.`interface`
                activeGroupInterface = ifName

                if (role == TransportRole.HOST && info.isGroupOwner) {
                    val osSsid = group?.networkName?.takeIf { it.isNotBlank() }
                    val osPass = group?.passphrase?.takeIf { it.isNotBlank() }

                    // Cover both API 26–28 and API 29+ fallback to CREATING_GROUP_LEGACY with bounded retries
                    val needsLegacyGroupRetry = (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q || hostUsedLegacyGroup) &&
                        (osSsid == null || osPass == null)
                    if (needsLegacyGroupRetry && legacyGroupInfoRetries < MAX_LEGACY_GROUP_INFO_RETRIES) {
                        legacyGroupInfoRetries++
                        mainHandler?.postDelayed({
                            if (isActiveGen(gen) && groupFormed) {
                                requestConnectionAndGroupInfo()
                            }
                        }, LEGACY_GROUP_INFO_RETRY_MS)
                    }

                    // If OS assigned a different passphrase than our derived one (or legacy group),
                    // clear hostSalt so DNS-SD never advertises a mismatched salt.
                    if (hostUsedLegacyGroup || (osPass != null && osPass != hostPassphrase)) {
                        hostSalt = ""
                    }
                    val actualSsid = osSsid ?: hostSsid
                    val actualPass = osPass ?: hostPassphrase
                    hostSsid = actualSsid
                    hostPassphrase = actualPass

                    // Publish real SSID + Passphrase so QR screen displays exact live credentials!
                    if (actualSsid.isNotBlank() && actualPass.isNotBlank()) {
                        intercomListener?.onQrConnectionInfoChanged(
                            QrConnectionInfo(
                                transportId = TransportId.WIFI_DIRECT,
                                p2pSsid = actualSsid,
                                p2pPassphrase = actualPass
                            )
                        )
                    }

                    if ((udpSocket == null || udpSocket?.isClosed == true) &&
                        socketBindInFlight.compareAndSet(false, true)
                    ) {
                        hostPhase = HostGroupPhase.BINDING_SOCKET
                        bindP2pSocketWithRetries(gen, ifName, groupOwnerAddress = null, attempt = 0)
                    }
                } else if (role == TransportRole.CLIENT && info.groupOwnerAddress != null) {
                    val goAddr = info.groupOwnerAddress
                    defaultPeerEndpoint = InetSocketAddress(goAddr, port)
                    if (udpSocket == null || udpSocket?.isClosed == true) {
                        if (socketBindInFlight.compareAndSet(false, true)) {
                            bindP2pSocketWithRetries(gen, ifName, groupOwnerAddress = goAddr, attempt = 0)
                        }
                    } else if (state != TransportState.CONNECTED) {
                        updateState(TransportState.CONNECTED, "Linked to ${goAddr.hostAddress}")
                    }
                }
            }
        }
    }

    private fun bindP2pSocketWithRetries(
        gen: Int,
        expectedIfName: String?,
        groupOwnerAddress: InetAddress?,
        attempt: Int
    ) {
        if (!isActiveGen(gen) || !groupFormed) {
            socketBindInFlight.set(false)
            return
        }
        val ctx = appContext
        if (ctx == null) {
            socketBindInFlight.set(false)
            return
        }
        val tracked = networkTracker?.networks.orEmpty()
        val resolved = LocalSocketBinder.resolveP2pInterface(ctx, expectedIfName, tracked)

        if (resolved == null) {
            if (attempt < MAX_IFACE_POLL_ATTEMPTS) {
                mainHandler?.postDelayed({
                    bindP2pSocketWithRetries(gen, expectedIfName, groupOwnerAddress, attempt + 1)
                }, IFACE_POLL_INTERVAL_MS)
                return
            }
            socketBindInFlight.set(false)
            emitDiagnostic(
                severity = DiagnosticSeverity.ERROR,
                code = DiagnosticCode.P2P_SOCKET_ROUTE_ERROR,
                message = "Wi-Fi Direct interface did not obtain an IPv4 address.",
                quickFix = QuickFixAction.RESET_WIFI_DIRECT
            )
            updateState(TransportState.ERROR, "P2P interface IPv4 unavailable")
            return
        }

        val opened = openBoundP2pSocket(resolved)
        socketBindInFlight.set(false)
        if (!opened) {
            emitDiagnostic(
                severity = DiagnosticSeverity.ERROR,
                code = DiagnosticCode.P2P_SOCKET_ROUTE_ERROR,
                message = "Failed to bind Wi-Fi Direct UDP socket on ${resolved.interfaceName}.",
                quickFix = QuickFixAction.RESET_WIFI_DIRECT
            )
            updateState(TransportState.ERROR, "Failed to bind P2P UDP socket")
            return
        }

        resolvedP2pInterface = resolved
        routeRebindAttempted.set(false)
        if (role == TransportRole.HOST) {
            hostPhase = HostGroupPhase.READY_HOST
            refreshHostDnsSdAdvertisement()
            val detail = if (peerTable.peerCount() > 0) {
                "Connected (${peerTable.peerCount()} rider(s))"
            } else {
                "Group ready on ${resolved.localIpv4.hostAddress} — waiting for riders"
            }
            updateState(
                if (peerTable.peerCount() > 0) TransportState.CONNECTED else TransportState.SEARCHING,
                detail
            )
        } else {
            val hostLabel = groupOwnerAddress?.hostAddress ?: "Host"
            updateState(TransportState.CONNECTED, "Linked to $hostLabel via ${resolved.interfaceName}")
        }
    }

    private fun openBoundP2pSocket(resolved: LocalSocketBinder.ResolvedInterface): Boolean {
        closeUdpSocketAndJoinRx()
        return runCatching {
            val sock = LocalSocketBinder.openBoundUdpSocket(
                resolved = resolved,
                port = port,
                soTimeoutMs = SOCKET_TIMEOUT_MS,
                enableBroadcast = false,
                allowEphemeralFallback = (role == TransportRole.CLIENT),
                dscpVoip = true
            )
            udpSocket = sock
            rxThread = Thread({ udpReceiveLoop(sock) }, "MotoHertz-P2pUdpRX").apply {
                isDaemon = true
                start()
            }
            true
        }.onFailure {
            safeLogE(TAG, "Failed to bind P2P UDP socket on ${resolved.interfaceName}", it)
        }.getOrDefault(false)
    }

    private fun onUdpSendIoError(ioe: IOException) {
        if (!running.get()) return
        safeLogW(TAG, "P2P UDP send I/O error: ${ioe.message}")
        if (routeRebindAttempted.compareAndSet(false, true)) {
            emitDiagnostic(
                severity = DiagnosticSeverity.WARNING,
                code = DiagnosticCode.P2P_SOCKET_ROUTE_ERROR,
                message = "Wi-Fi Direct UDP route error (${ioe.message ?: "I/O"}); rebinding P2P socket.",
                quickFix = QuickFixAction.RESET_WIFI_DIRECT
            )
            val gen = generation.get()
            mainHandler?.postDelayed({
                if (isActiveGen(gen) && groupFormed && socketBindInFlight.compareAndSet(false, true)) {
                    bindP2pSocketWithRetries(
                        gen = gen,
                        expectedIfName = activeGroupInterface,
                        groupOwnerAddress = defaultPeerEndpoint?.address,
                        attempt = 0
                    )
                }
            }, ROUTE_REBIND_DELAY_MS)
        }
    }

    // -------------------------------------------------------------------------
    // Passive Host DNS-SD Service Advertisement (_motohertz._udp)
    // -------------------------------------------------------------------------

    @SuppressLint("MissingPermission")
    private fun refreshHostDnsSdAdvertisement() {
        val manager = wifiP2pManager ?: return
        val ch = channel ?: return
        if (!running.get() || role != TransportRole.HOST) return

        val shouldAdvertise = !advertisingPaused &&
            advertisedPeerCount < advertisedMaxPeers &&
            hostSsid.isNotBlank()

        if (!shouldAdvertise) {
            if (activeLocalService != null) {
                activeLocalService = null
                runCatching { manager.clearLocalServices(ch, null) }
            }
            return
        }

        val txtRecord = NearbyRoomDiscovery.TxtRecordCodec.buildP2pTxtRecord(
            pin = roomPin,
            roomName = hostRoomName,
            hostName = hostDisplayName,
            peerCount = advertisedPeerCount,
            maxPeers = advertisedMaxPeers,
            p2pSsid = hostSsid,
            p2pSalt = hostSalt
        )
        val instanceName = "MH-${PacketProtocol.pinToShortVerifierHex(roomPin)}"
        val serviceInfo = WifiP2pDnsSdServiceInfo.newInstance(
            instanceName,
            NearbyRoomDiscovery.P2P_DNS_SD_SERVICE_TYPE,
            txtRecord
        )
        activeLocalService = serviceInfo
        runCatching {
            manager.clearLocalServices(ch, object : WifiP2pManager.ActionListener {
                override fun onSuccess() {
                    if (running.get() && activeLocalService === serviceInfo) {
                        runCatching { manager.addLocalService(ch, serviceInfo, null) }
                    }
                }

                override fun onFailure(reason: Int) {
                    if (running.get() && activeLocalService === serviceInfo) {
                        runCatching { manager.addLocalService(ch, serviceInfo, null) }
                    }
                }
            })
        }
    }

    // -------------------------------------------------------------------------
    // Zero-Allocation RX Loop
    // -------------------------------------------------------------------------

    private fun udpReceiveLoop(sock: DatagramSocket) {
        val rxBuf = ByteArray(PacketProtocol.MAX_PACKET_SIZE)
        val dp = DatagramPacket(rxBuf, rxBuf.size)
        val header = PacketProtocol.PacketHeader()

        while (running.get() && !sock.isClosed) {
            try {
                dp.length = rxBuf.size
                sock.receive(dp)
                val len = dp.length
                if (!PacketProtocol.decodeHeader(rxBuf, len, header, offset = 0)) continue

                val now = monoClock.nowMs()
                val endpointKey = peerTable.resolveOrRememberEndpointKey(dp.address, dp.port, now)
                val v2 = intercomListener

                if (v2 != null) {
                    // Zero-allocation hot path (e.g. ADPCM audio frames)
                    if (v2.onRawFrameReceived(id, endpointKey, rxBuf, 0, len)) {
                        continue
                    }
                    val packet = PacketProtocol.decode(rxBuf, len) ?: continue
                    maybeAutoTrackLegacyDefaultPeer(packet, dp.address, dp.port)
                    v2.onPacketReceivedFromPeer(id, endpointKey, packet)
                } else {
                    // Legacy v0.2.0 TransportListener fallback path
                    val packet = PacketProtocol.decode(rxBuf, len) ?: continue
                    if (isLegacyPinAuthenticatedControl(packet)) {
                        val prev = defaultPeerEndpoint
                        defaultPeerEndpoint = InetSocketAddress(dp.address, dp.port)
                        if (prev == null && state != TransportState.CONNECTED) {
                            updateState(TransportState.CONNECTED, "Peer ${dp.address.hostAddress}")
                        }
                    }
                    val bound = defaultPeerEndpoint
                    if (bound == null || bound.address != dp.address) continue
                    listener?.onPacketReceived(id, packet)
                    if (packet.type == PacketProtocol.TYPE_BYE &&
                        PacketProtocol.parseByePayload(packet.payload)?.sessionTag == expectedSessionTag &&
                        role == TransportRole.HOST
                    ) {
                        defaultPeerEndpoint = null
                        updateState(TransportState.SEARCHING, "Peer left — waiting for riders")
                    }
                }
            } catch (_: SocketTimeoutException) {
                // Periodic wakeup to check running flag
            } catch (t: Throwable) {
                if (running.get() && !sock.isClosed) {
                    safeLogW(TAG, "P2P UDP receive error: ${t.message}")
                }
            }
        }
    }

    private fun maybeAutoTrackLegacyDefaultPeer(
        packet: PacketProtocol.Packet,
        address: InetAddress,
        port: Int
    ) {
        if (role == TransportRole.HOST && peerTable.peerCount() == 0 && isLegacyPinAuthenticatedControl(packet)) {
            defaultPeerEndpoint = InetSocketAddress(address, port)
        }
    }

    private fun isLegacyPinAuthenticatedControl(packet: PacketProtocol.Packet): Boolean {
        return when (packet.type) {
            PacketProtocol.TYPE_HELLO ->
                PacketProtocol.parseHelloPayload(packet.payload)?.sessionTag == expectedSessionTag
            PacketProtocol.TYPE_JOIN_ACK ->
                PacketProtocol.parseJoinAckPayload(packet.payload)?.sessionTag == expectedSessionTag
            PacketProtocol.TYPE_PEER_STATE -> {
                val v2Tag = PacketProtocol.parsePeerStatePayload(packet.payload)?.sessionTag
                @Suppress("DEPRECATION")
                val v1Tag = PacketProtocol.parseHeartbeatPayload(packet.payload)?.sessionTag
                v2Tag == expectedSessionTag || v1Tag == expectedSessionTag
            }
            PacketProtocol.TYPE_PING, PacketProtocol.TYPE_PONG ->
                PacketProtocol.parsePingPayload(packet.payload)?.sessionTag == expectedSessionTag
            else -> false
        }
    }

    private fun closeUdpSocketAndJoinRx() {
        val sock = udpSocket
        udpSocket = null
        runCatching { sock?.close() }
        val thread = rxThread
        rxThread = null
        if (thread != null && thread !== Thread.currentThread()) {
            runCatching { thread.join(400) }
        }
    }

    // -------------------------------------------------------------------------
    // Pure JVM loopback test harness startup (no Android framework required)
    // -------------------------------------------------------------------------

    private fun startTestHarnessMode() {
        val resolved = testInterfaceResolver?.invoke(null)
        if (resolved == null) {
            emitDiagnostic(
                severity = DiagnosticSeverity.ERROR,
                code = DiagnosticCode.P2P_SOCKET_ROUTE_ERROR,
                message = "No P2P interface available.",
                quickFix = QuickFixAction.RESET_WIFI_DIRECT
            )
            updateState(TransportState.ERROR, "P2P interface unavailable")
            return
        }
        groupFormed = true
        resolvedP2pInterface = resolved
        if (role == TransportRole.HOST) {
            prepareHostCredentials()
            intercomListener?.onQrConnectionInfoChanged(
                QrConnectionInfo(
                    transportId = TransportId.WIFI_DIRECT,
                    p2pSsid = hostSsid,
                    p2pPassphrase = hostPassphrase
                )
            )
            if (!openBoundP2pSocket(resolved)) {
                updateState(TransportState.ERROR, "Failed to bind P2P UDP socket")
                return
            }
            hostPhase = HostGroupPhase.READY_HOST
            updateState(TransportState.SEARCHING, "Group ready on ${resolved.localIpv4.hostAddress}")
        } else {
            val hostIp = activeHints.lanHostIp.takeIf { QrPayloadCodec.isValidIpv4(it) }
                ?: resolved.localIpv4.hostAddress
            val hostPort = activeHints.lanPort.takeIf { it in 1..65535 } ?: port
            defaultPeerEndpoint = InetSocketAddress(InetAddress.getByName(hostIp), hostPort)
            if (!openBoundP2pSocket(resolved)) {
                updateState(TransportState.ERROR, "Failed to bind P2P UDP socket")
                return
            }
            updateState(TransportState.CONNECTED, "Linked to $hostIp:$hostPort")
        }
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    private fun isActiveGen(gen: Int): Boolean = running.get() && generation.get() == gen

    private fun hasWifiDirectPermission(ctx: Context): Boolean {
        val perm = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            Manifest.permission.NEARBY_WIFI_DEVICES
        } else {
            Manifest.permission.ACCESS_FINE_LOCATION
        }
        return ContextCompat.checkSelfPermission(ctx, perm) == PackageManager.PERMISSION_GRANTED
    }

    private fun isLocationEnabled(ctx: Context): Boolean {
        return runCatching {
            val lm = ctx.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && lm != null) {
                lm.isLocationEnabled
            } else {
                @Suppress("DEPRECATION")
                Settings.Secure.getInt(
                    ctx.contentResolver,
                    Settings.Secure.LOCATION_MODE,
                    Settings.Secure.LOCATION_MODE_OFF
                ) != Settings.Secure.LOCATION_MODE_OFF
            }
        }.getOrDefault(true)
    }

    private fun emitDiagnostic(
        severity: DiagnosticSeverity,
        code: DiagnosticCode,
        message: String,
        quickFix: QuickFixAction? = null
    ) {
        intercomListener?.onDiagnosticEvent(
            DiagnosticEvent(
                timestampMs = monoClock.nowMs(),
                severity = severity,
                transport = id,
                code = code,
                message = message,
                quickFix = quickFix
            )
        )
    }

    private fun updateState(newState: TransportState, detail: String) {
        state = newState
        listener?.onTransportStateChanged(id, newState, detail)
    }

    companion object {
        private const val TAG = "WifiDirectTransport"

        const val UDP_PORT: Int = 45678
        const val GROUP_SETTLE_DELAY_MS: Long = 350L
        const val BAND_RETRY_DELAY_MS: Long = 400L
        const val SILENT_JOIN_TIMEOUT_MS: Long = 6_000L
        const val CLIENT_RADAR_TIMEOUT_MS: Long = 12_000L
        private const val ROUTE_REBIND_DELAY_MS: Long = 300L
        private const val LEGACY_GROUP_INFO_RETRY_MS: Long = 250L
        private const val MAX_LEGACY_GROUP_INFO_RETRIES: Int = 6
        private const val IFACE_POLL_INTERVAL_MS: Long = 150L
        private const val MAX_IFACE_POLL_ATTEMPTS: Int = 8
        private const val MAX_CLIENT_JOIN_ATTEMPTS: Int = 2
        private const val SOCKET_TIMEOUT_MS: Int = 500

        private val P2P_SSID_REGEX = Regex("^DIRECT-[a-zA-Z0-9]{2}.{1,23}$")
        private const val ALPHANUM = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZ"
        private const val BASE62 = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz"

        /**
         * Generates a spec-compliant API 29+ Wi-Fi Direct SSID (`DIRECT-MH-<pin><rand2>`).
         */
        fun generateHostSsid(pin: String, rand2: String = generateRandomAlphaNum(2)): String {
            val normPin = PacketProtocol.normalizePin(pin)
            val cleanSuffix = rand2.filter { it.isLetterOrDigit() }.take(2).padEnd(2, 'A')
            return "${QrPayloadCodec.P2P_SSID_PREFIX}$normPin$cleanSuffix"
        }

        fun isValidP2pSsid(ssid: String): Boolean {
            val trimmed = ssid.trim()
            return trimmed.length in 9..QrPayloadCodec.MAX_P2P_SSID_LEN && P2P_SSID_REGEX.matches(trimmed)
        }

        fun isValidP2pPassphrase(passphrase: String): Boolean {
            val trimmed = passphrase.trim()
            if (trimmed.length !in QrPayloadCodec.MIN_P2P_PASS_LEN..QrPayloadCodec.MAX_P2P_PASS_LEN) {
                return false
            }
            return trimmed.all { it.code in 0x20..0x7E }
        }

        fun generateRandomAlphaNum(length: Int, rng: SecureRandom = SecureRandom()): String {
            return buildString(length) {
                repeat(length) { append(ALPHANUM[rng.nextInt(ALPHANUM.length)]) }
            }
        }

        fun generateRandomBase62(length: Int, rng: SecureRandom = SecureRandom()): String {
            return buildString(length) {
                repeat(length) { append(BASE62[rng.nextInt(BASE62.length)]) }
            }
        }

        @RequiresApi(Build.VERSION_CODES.Q)
        internal fun buildHostConfigApi29(
            ssid: String,
            passphrase: String,
            prefer5Ghz: Boolean
        ): WifiP2pConfig {
            return WifiP2pConfig.Builder()
                .setNetworkName(ssid)
                .setPassphrase(passphrase)
                .enablePersistentMode(false)
                .setGroupOperatingBand(
                    if (prefer5Ghz) WifiP2pConfig.GROUP_OWNER_BAND_5GHZ
                    else WifiP2pConfig.GROUP_OWNER_BAND_AUTO
                )
                .build()
        }

        @RequiresApi(Build.VERSION_CODES.Q)
        internal fun buildSilentClientConfigApi29(
            ssid: String,
            passphrase: String
        ): WifiP2pConfig {
            // Deliberately omits setDeviceAddress() to avoid Samsung One UI MAC randomization mismatches
            return WifiP2pConfig.Builder()
                .setNetworkName(ssid)
                .setPassphrase(passphrase)
                .enablePersistentMode(false)
                .build()
        }
    }
}
