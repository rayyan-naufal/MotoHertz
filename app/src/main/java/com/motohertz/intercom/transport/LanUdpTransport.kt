package com.motohertz.intercom.transport

import android.content.Context
import android.net.Network
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import com.motohertz.intercom.core.PacketProtocol
import com.motohertz.intercom.core.QrPayloadCodec
import com.motohertz.intercom.domain.DiagnosticCode
import com.motohertz.intercom.domain.DiagnosticEvent
import com.motohertz.intercom.domain.DiagnosticSeverity
import com.motohertz.intercom.domain.QuickFixAction
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
import java.security.SecureRandom
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Low-latency LAN / Mobile Hotspot UDP Multi-Peer Transport (`TransportId.LAN_UDP`).
 *
 * Features:
 * - Ranks Soft-AP Hotspot interfaces (`swlan*`/`ap*`/`wlan1`/`192.168.43.x`) ahead of `wlan0`
 *   via [LocalSocketBinder] while strictly excluding cellular (`rmnet*`/`ccmni*`) and VPN interfaces.
 * - Uses per-socket `Network.bindSocket` (both synchronously and retroactively on async
 *   `NetworkCallback.onAvailable`) so cellular 4G/5G stays active for Maps/navigation without
 *   hijacking LAN UDP packets on Android 12–15.
 * - Multi-peer Host (`2–6` riders) with zero-allocation RX/TX loops + passive wildcard UDP beacon
 *   responder (`0.0.0.0:45680`) paired with a bound unicast reply socket (and NSD `_motohertz._udp.`),
 *   so Clients on both shared Wi-Fi and OEM hotspots discover Host in <300 ms.
 * - Client fast join via QR/Radar `lanHostIp` hint OR instant subnet broadcast + `.1` gateway
 *   unicast discovery probe on port `45680`.
 */
class LanUdpTransport private constructor(
    private val appContext: Context?,
    private val defaultPort: Int,
    private val discoveryPort: Int,
    private val monoClock: MonoClock,
    private val enableNsdRegistration: Boolean,
    private val customInterfaceResolver: ((targetHostIp: String?, networks: Collection<Network>) -> LocalSocketBinder.ResolvedInterface?)?,
    private val customProbeTargets: ((LocalSocketBinder.ResolvedInterface) -> List<InetAddress>)?
) : IntercomTransport {

    constructor(
        context: Context,
        defaultPort: Int = DEFAULT_PORT,
        discoveryPort: Int = NearbyRoomDiscovery.BEACON_UDP_PORT,
        clock: MonoClock = MonoClock { System.currentTimeMillis() }
    ) : this(
        appContext = context.applicationContext,
        defaultPort = defaultPort,
        discoveryPort = discoveryPort,
        monoClock = clock,
        enableNsdRegistration = true,
        customInterfaceResolver = null,
        customProbeTargets = null
    )

    internal constructor(
        defaultPort: Int = DEFAULT_PORT,
        discoveryPort: Int = NearbyRoomDiscovery.BEACON_UDP_PORT,
        clock: MonoClock = MonoClock { System.currentTimeMillis() },
        customInterfaceResolver: (targetHostIp: String?, networks: Collection<Network>) -> LocalSocketBinder.ResolvedInterface?,
        customProbeTargets: ((LocalSocketBinder.ResolvedInterface) -> List<InetAddress>)? = null
    ) : this(
        appContext = null,
        defaultPort = defaultPort,
        discoveryPort = discoveryPort,
        monoClock = clock,
        enableNsdRegistration = false,
        customInterfaceResolver = customInterfaceResolver,
        customProbeTargets = customProbeTargets
    )

    override val id: TransportId = TransportId.LAN_UDP

    @Volatile
    override var state: TransportState = TransportState.STOPPED
        private set

    private val running = AtomicBoolean(false)
    private val peerTable = UdpPeerTable()
    private val udpSender = ZeroAllocUdpSender()
    private val random = SecureRandom()

    /** Cached error callback avoiding per-packet callable reference allocation in the TX hot path. */
    private val onSendIoErrorCallback: (IOException) -> Unit = { ioe ->
        if (running.get()) {
            safeLogW(TAG, "LAN UDP send failed: ${ioe.message}")
        }
    }

    private var role: TransportRole = TransportRole.HOST
    private var roomPin: String = PacketProtocol.DEFAULT_PIN
    private var expectedSessionTag: Int = PacketProtocol.pinToSessionTag(PacketProtocol.DEFAULT_PIN)
    private var expectedPinHash16: Int = NearbyRoomDiscovery.BeaconCodec.pinToVerifier16(PacketProtocol.DEFAULT_PIN)
    private var activeHints: TransportHints = TransportHints()

    @Volatile
    private var listener: TransportListener? = null

    @Volatile
    private var intercomListener: IntercomTransportListener? = null

    private var networkTracker: LocalSocketBinder.NetworkTrackerHandle? = null

    @Volatile
    private var resolvedInterface: LocalSocketBinder.ResolvedInterface? = null

    // Data socket (default UDP 45679)
    @Volatile
    private var dataSocket: DatagramSocket? = null
    private var dataRxThread: Thread? = null

    @Volatile
    private var defaultPeerEndpoint: InetSocketAddress? = null

    // Host passive UDP discovery responder (wildcard 0.0.0.0:45680 + bound unicast reply socket) + NSD
    @Volatile
    private var hostRoomName: String = ""

    @Volatile
    private var hostDisplayName: String = "Host"

    @Volatile
    private var advertisedPeerCount: Int = 1

    @Volatile
    private var advertisedMaxPeers: Int = PacketProtocol.MAX_ROOM_PEERS

    @Volatile
    private var discoveryResponderPaused: Boolean = false

    @Volatile
    private var beaconResponderSocket: DatagramSocket? = null

    @Volatile
    private var beaconReplySocket: DatagramSocket? = null
    private var beaconResponderThread: Thread? = null
    private var nsdManager: NsdManager? = null
    private var nsdRegistrationListener: NsdManager.RegistrationListener? = null

    // Client instant UDP discovery probe (when no hint IP supplied)
    @Volatile
    private var clientProbeSocket: DatagramSocket? = null
    private var clientProbeThread: Thread? = null
    private var probeScheduler: ScheduledExecutorService? = null
    private val probeFutures = mutableListOf<ScheduledFuture<*>>()

    // -------------------------------------------------------------------------
    // IntercomTransport lifecycle
    // -------------------------------------------------------------------------

    override fun isPreconditionMet(): Boolean {
        if (customInterfaceResolver != null) {
            return customInterfaceResolver.invoke(null, emptyList()) != null
        }
        return LocalSocketBinder.hasLocalLanInterface()
    }

    override fun start(role: TransportRole, pin: String, listener: TransportListener) {
        val config = TransportStartConfig(role = role, pin = pin)
        startInternal(config, listener, listener as? IntercomTransportListener)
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

        this.listener = baseListener
        this.intercomListener = v2Listener
        this.role = config.role
        this.roomPin = PacketProtocol.normalizePin(config.pin)
        this.expectedSessionTag = PacketProtocol.pinToSessionTag(this.roomPin)
        this.expectedPinHash16 = NearbyRoomDiscovery.BeaconCodec.pinToVerifier16(this.roomPin)
        this.activeHints = config.hints
        this.hostRoomName = config.hints.roomName
        this.hostDisplayName = config.hints.hostName.ifBlank { "Host" }
        this.advertisedPeerCount = 1
        this.advertisedMaxPeers = PacketProtocol.MAX_ROOM_PEERS
        this.defaultPeerEndpoint = null
        peerTable.clear()

        val ctx = appContext
        if (ctx != null) {
            networkTracker = LocalSocketBinder.registerLocalWifiNetworkTracker(ctx) { network ->
                onWifiNetworkAvailable(ctx, network)
            }
        }
        val knownNetworks = networkTracker?.networks.orEmpty()
        val hintIp = config.hints.lanHostIp.trim().takeIf {
            role == TransportRole.CLIENT && QrPayloadCodec.isValidIpv4(it)
        }

        val resolved = customInterfaceResolver?.invoke(hintIp, knownNetworks)
            ?: ctx?.let { LocalSocketBinder.resolveLanInterface(it, hintIp, knownNetworks) }

        if (resolved == null) {
            cleanupResources(notifyStopped = false, clearListeners = false)
            emitDiagnostic(
                severity = DiagnosticSeverity.WARNING,
                code = DiagnosticCode.LAN_NO_INTERFACE,
                message = "No active Wi-Fi or Hotspot network interface found.",
                quickFix = QuickFixAction.ENABLE_WIFI
            )
            updateState(TransportState.ERROR, "No Wi-Fi or Hotspot interface")
            return
        }

        resolvedInterface = resolved
        running.set(true)
        updateState(TransportState.STARTING, "Binding LAN socket on ${resolved.interfaceName}")

        val desiredPort = when {
            role == TransportRole.HOST && config.hints.lanPort in 1..65535 && config.hints.lanPort != QrPayloadCodec.DEFAULT_LAN_PORT ->
                config.hints.lanPort
            role == TransportRole.HOST -> defaultPort
            else -> 0 // Client uses an ephemeral local port to avoid colliding with local Host/tests
        }

        val sock = runCatching {
            LocalSocketBinder.openBoundUdpSocket(
                resolved = resolved,
                port = desiredPort,
                soTimeoutMs = SOCKET_TIMEOUT_MS,
                enableBroadcast = false,
                allowEphemeralFallback = (role == TransportRole.CLIENT),
                dscpVoip = true
            )
        }.onFailure {
            safeLogE(TAG, "Failed to bind LAN UDP socket on ${resolved.interfaceName}:$desiredPort", it)
        }.getOrNull()

        if (sock == null) {
            // Preserve listeners so ERROR state and diagnostic event are delivered cleanly!
            cleanupResources(notifyStopped = false, clearListeners = false)
            emitDiagnostic(
                severity = DiagnosticSeverity.ERROR,
                code = DiagnosticCode.LAN_NO_INTERFACE,
                message = "Failed to bind LAN UDP port $desiredPort on ${resolved.interfaceName}.",
                quickFix = QuickFixAction.SWITCH_TO_BLUETOOTH
            )
            updateState(TransportState.ERROR, "Failed to bind LAN UDP port")
            return
        }

        dataSocket = sock
        dataRxThread = Thread({ dataReceiveLoop(sock) }, "MotoHertz-LanUdpRX").apply {
            isDaemon = true
            start()
        }

        if (role == TransportRole.HOST) {
            startHostServices(resolved, sock.localPort)
        } else {
            startClientJoin(resolved, hintIp, config.hints.lanPort)
        }
    }

    override fun stop() {
        cleanupResources(notifyStopped = true, clearListeners = true)
    }

    private fun cleanupResources(notifyStopped: Boolean, clearListeners: Boolean) {
        running.set(false)

        stopClientDiscoveryProbe()
        stopHostDiscoveryResponder()
        unregisterHostNsdService()

        val sock = dataSocket
        dataSocket = null
        runCatching { sock?.close() }
        val rx = dataRxThread
        dataRxThread = null
        if (rx != null && rx !== Thread.currentThread()) {
            runCatching { rx.join(400) }
        }

        peerTable.clear()
        defaultPeerEndpoint = null
        resolvedInterface = null

        runCatching { networkTracker?.close() }
        networkTracker = null

        if (notifyStopped) {
            updateState(TransportState.STOPPED, "")
        }
        if (clearListeners) {
            listener = null
            intercomListener = null
        }
    }

    /**
     * Retroactively binds already-open LAN UDP sockets to the matching Wi-Fi [Network] when
     * Android 12–15 delivers `NetworkCallback.onAvailable` asynchronously after startup.
     */
    private fun onWifiNetworkAvailable(ctx: Context, network: Network) {
        if (!running.get()) return
        val resolved = resolvedInterface ?: return
        var matched = false
        if (LocalSocketBinder.bindSocketIfNetworkMatches(ctx, network, resolved, dataSocket)) {
            matched = true
        }
        if (LocalSocketBinder.bindSocketIfNetworkMatches(ctx, network, resolved, beaconResponderSocket)) {
            matched = true
        }
        if (LocalSocketBinder.bindSocketIfNetworkMatches(ctx, network, resolved, beaconReplySocket)) {
            matched = true
        }
        if (LocalSocketBinder.bindSocketIfNetworkMatches(ctx, network, resolved, clientProbeSocket)) {
            matched = true
        }
        if (matched && resolved.network == null) {
            resolvedInterface = resolved.copy(network = network)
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
        if (role == TransportRole.HOST && peerTable.peerCount() == 0 && running.get()) {
            val localIp = resolvedInterface?.localIpv4?.hostAddress.orEmpty()
            updateState(TransportState.SEARCHING, "LAN Host ready on $localIp — waiting for riders")
        }
    }

    override fun send(packet: PacketProtocol.Packet): Boolean = broadcast(packet, excludePeerId = null)

    override fun sendToPeer(peerId: Int, packet: PacketProtocol.Packet): Boolean {
        val sock = dataSocket ?: return false
        if (!running.get() || sock.isClosed) return false
        val peer = peerTable.getPeer(peerId)
        if (peer != null) {
            return udpSender.sendPacket(sock, peer.address, peer.port, packet, onSendIoErrorCallback)
        }
        if (role == TransportRole.CLIENT && peerId == PacketProtocol.SENDER_HOST) {
            val host = defaultPeerEndpoint ?: return false
            val addr = host.address ?: return false
            return udpSender.sendPacket(sock, addr, host.port, packet, onSendIoErrorCallback)
        }
        return false
    }

    override fun sendToEndpoint(endpointKey: String, packet: PacketProtocol.Packet): Boolean {
        val sock = dataSocket ?: return false
        if (!running.get() || sock.isClosed) return false
        val target = peerTable.resolveEndpointAddress(endpointKey) ?: return false
        val addr = target.address ?: return false
        return udpSender.sendPacket(sock, addr, target.port, packet, onSendIoErrorCallback)
    }

    override fun broadcast(packet: PacketProtocol.Packet, excludePeerId: Int?): Boolean {
        val sock = dataSocket ?: return false
        if (!running.get() || sock.isClosed) return false
        return udpSender.broadcastPacket(
            sock = sock,
            peers = peerTable.snapshotPeersArray(),
            packet = packet,
            excludePeerId = excludePeerId,
            fallbackEndpoint = defaultPeerEndpoint,
            onIoError = onSendIoErrorCallback
        )
    }

    override fun broadcastRaw(
        data: ByteArray,
        offset: Int,
        length: Int,
        urgent: Boolean,
        excludePeerId: Int?
    ): Boolean {
        val sock = dataSocket ?: return false
        if (!running.get() || sock.isClosed) return false
        return udpSender.broadcastRaw(
            sock = sock,
            peers = peerTable.snapshotPeersArray(),
            data = data,
            offset = offset,
            length = length,
            excludePeerId = excludePeerId,
            fallbackEndpoint = defaultPeerEndpoint,
            onIoError = onSendIoErrorCallback
        )
    }

    override fun sendRawToPeer(
        peerId: Int,
        data: ByteArray,
        offset: Int,
        length: Int,
        urgent: Boolean
    ): Boolean {
        val sock = dataSocket ?: return false
        if (!running.get() || sock.isClosed) return false
        val peer = peerTable.getPeer(peerId)
        if (peer != null) {
            return udpSender.sendRaw(sock, peer.address, peer.port, data, offset, length, onSendIoErrorCallback)
        }
        if (role == TransportRole.CLIENT && peerId == PacketProtocol.SENDER_HOST) {
            val host = defaultPeerEndpoint ?: return false
            val addr = host.address ?: return false
            return udpSender.sendRaw(sock, addr, host.port, data, offset, length, onSendIoErrorCallback)
        }
        return false
    }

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
    }

    fun setDiscoveryResponderPaused(paused: Boolean) {
        discoveryResponderPaused = paused
    }

    internal fun boundDataPort(): Int = dataSocket?.localPort ?: -1

    internal fun boundDiscoveryPort(): Int = beaconResponderSocket?.localPort ?: -1

    internal fun boundDiscoveryReplyPort(): Int = beaconReplySocket?.localPort ?: -1

    internal fun resolvedHostEndpoint(): InetSocketAddress? = defaultPeerEndpoint

    internal fun currentPeerCount(): Int = peerTable.peerCount()

    // -------------------------------------------------------------------------
    // Host Services: QR IP Publish, Passive Beacon Responder, NSD Registration
    // -------------------------------------------------------------------------

    private fun startHostServices(resolved: LocalSocketBinder.ResolvedInterface, boundPort: Int) {
        val localIp = resolved.localIpv4.hostAddress.orEmpty()
        intercomListener?.onQrConnectionInfoChanged(
            QrConnectionInfo(
                transportId = TransportId.LAN_UDP,
                lanIp = localIp,
                lanPort = boundPort
            )
        )

        startHostDiscoveryResponder(resolved, boundPort)
        if (enableNsdRegistration && appContext != null) {
            registerHostNsdService(appContext, boundPort)
        }

        val modeTag = if (resolved.isSoftAp) "Hotspot" else "LAN"
        updateState(TransportState.SEARCHING, "$modeTag Host ready on $localIp:$boundPort")
    }

    private fun startHostDiscoveryResponder(
        resolved: LocalSocketBinder.ResolvedInterface,
        boundDataPort: Int
    ) {
        if (discoveryPort < 0) return
        // Listen on wildcard 0.0.0.0:discoveryPort (or 127.0.0.1 for loopback tests) so Linux/Android
        // delivers broadcast probes (192.168.x.255 / 255.255.255.255) on shared Wi-Fi as well as .1 unicast.
        val listenSock = runCatching {
            LocalSocketBinder.openBroadcastListenerUdpSocket(
                resolved = resolved,
                port = discoveryPort,
                soTimeoutMs = SOCKET_TIMEOUT_MS
            )
        }.onFailure {
            safeLogW(TAG, "Passive discovery listener unavailable on port $discoveryPort: ${it.message}")
        }.getOrNull() ?: return

        // Send unicast DiscoverResponse via a separate explicitly bound ephemeral socket on resolved.localIpv4
        // + resolved.network so replies NEVER leak onto active 4G/5G cellular.
        val replySock = runCatching {
            LocalSocketBinder.openBoundUdpSocket(
                resolved = resolved,
                port = 0,
                soTimeoutMs = SOCKET_TIMEOUT_MS,
                enableBroadcast = false,
                allowEphemeralFallback = true,
                dscpVoip = false
            )
        }.onFailure {
            safeLogW(TAG, "Passive discovery reply socket unavailable: ${it.message}")
            runCatching { listenSock.close() }
        }.getOrNull() ?: return

        beaconResponderSocket = listenSock
        beaconReplySocket = replySock
        beaconResponderThread = Thread(
            { runHostDiscoveryResponderLoop(listenSock, replySock, resolved, boundDataPort) },
            "MotoHertz-LanBeaconResp"
        ).apply {
            isDaemon = true
            start()
        }
    }

    private fun runHostDiscoveryResponderLoop(
        listenSock: DatagramSocket,
        replySock: DatagramSocket,
        resolved: LocalSocketBinder.ResolvedInterface,
        boundDataPort: Int
    ) {
        val rxBuf = ByteArray(64)
        val rxPacket = DatagramPacket(rxBuf, rxBuf.size)

        while (running.get() && !listenSock.isClosed) {
            try {
                rxPacket.length = rxBuf.size
                listenSock.receive(rxPacket)
                if (discoveryResponderPaused || advertisedPeerCount >= advertisedMaxPeers) continue

                val senderIp = rxPacket.address as? Inet4Address ?: continue
                if (!isAllowedBeaconSender(senderIp, resolved)) continue

                val req = NearbyRoomDiscovery.BeaconCodec.decodeRequest(rxBuf, rxPacket.length) ?: continue
                // Match wildcard radar probes (pinHash16 == 0) OR PIN-targeted Client probes
                if (req.pinHash16 != 0 && req.pinHash16 != expectedPinHash16) continue

                val respBytes = NearbyRoomDiscovery.BeaconCodec.encodeResponse(
                    NearbyRoomDiscovery.BeaconCodec.DiscoverResponse(
                        nonce = req.nonce,
                        dataPort = boundDataPort,
                        peerCount = advertisedPeerCount,
                        maxPeers = advertisedMaxPeers,
                        pinHash16 = expectedPinHash16,
                        roomName = hostRoomName,
                        hostName = hostDisplayName
                    )
                )
                val reply = DatagramPacket(respBytes, respBytes.size, senderIp, rxPacket.port)
                runCatching { replySock.send(reply) }
            } catch (_: SocketTimeoutException) {
                // Periodic wakeup
            } catch (_: Throwable) {
                if (!running.get() || listenSock.isClosed) break
            }
        }
    }

    private fun stopHostDiscoveryResponder() {
        val listenSock = beaconResponderSocket
        beaconResponderSocket = null
        runCatching { listenSock?.close() }

        val replySock = beaconReplySocket
        beaconReplySocket = null
        runCatching { replySock?.close() }

        val thread = beaconResponderThread
        beaconResponderThread = null
        if (thread != null && thread !== Thread.currentThread()) {
            runCatching { thread.join(300) }
        }
    }

    private fun registerHostNsdService(ctx: Context, boundPort: Int) {
        val manager = runCatching {
            ctx.getSystemService(Context.NSD_SERVICE) as? NsdManager
        }.getOrNull() ?: return
        nsdManager = manager

        val serviceInfo = NsdServiceInfo().apply {
            serviceName = "MotoHertz-${PacketProtocol.pinToShortVerifierHex(roomPin)}"
            serviceType = NearbyRoomDiscovery.NSD_SERVICE_TYPE
            port = boundPort
            val attrs = NearbyRoomDiscovery.TxtRecordCodec.buildNsdAttributes(
                pin = roomPin,
                roomName = hostRoomName,
                hostName = hostDisplayName,
                peerCount = advertisedPeerCount,
                maxPeers = advertisedMaxPeers
            )
            for ((k, v) in attrs) {
                setAttribute(k, v)
            }
        }

        val regListener = object : NsdManager.RegistrationListener {
            override fun onRegistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                safeLogW(TAG, "LAN NSD registration failed: code=$errorCode")
            }

            override fun onUnregistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                safeLogW(TAG, "LAN NSD unregistration failed: code=$errorCode")
            }

            override fun onServiceRegistered(serviceInfo: NsdServiceInfo) {
                safeLogD(TAG, "LAN NSD service registered: ${serviceInfo.serviceName}")
            }

            override fun onServiceUnregistered(serviceInfo: NsdServiceInfo) {
                safeLogD(TAG, "LAN NSD service unregistered: ${serviceInfo.serviceName}")
            }
        }
        nsdRegistrationListener = regListener
        runCatching {
            manager.registerService(serviceInfo, NsdManager.PROTOCOL_DNS_SD, regListener)
        }.onFailure {
            safeLogW(TAG, "NsdManager.registerService failed: ${it.message}")
            nsdRegistrationListener = null
        }
    }

    private fun unregisterHostNsdService() {
        val manager = nsdManager
        val reg = nsdRegistrationListener
        nsdManager = null
        nsdRegistrationListener = null
        if (manager != null && reg != null) {
            runCatching { manager.unregisterService(reg) }
        }
    }

    // -------------------------------------------------------------------------
    // Client Fast Join: Direct Hint IP OR Instant UDP Subnet + .1 Gateway Probe
    // -------------------------------------------------------------------------

    private fun startClientJoin(
        resolved: LocalSocketBinder.ResolvedInterface,
        hintIp: String?,
        hintPort: Int
    ) {
        if (!hintIp.isNullOrBlank()) {
            val targetPort = hintPort.takeIf { it in 1..65535 } ?: defaultPort
            val addr = LocalSocketBinder.parseIpv4OrNull(hintIp)
            if (addr != null) {
                defaultPeerEndpoint = InetSocketAddress(addr, targetPort)
                updateState(TransportState.CONNECTED, "LAN link to $hintIp:$targetPort")
                return
            }
        }

        // No hint IP: fire instant UDP broadcast + .1 gateway unicast probe on port 45680
        updateState(TransportState.SEARCHING, "Probing local LAN / Hotspot for Host")
        startClientDiscoveryProbe(resolved)
    }

    private fun startClientDiscoveryProbe(resolved: LocalSocketBinder.ResolvedInterface) {
        val sock = runCatching {
            LocalSocketBinder.openBoundUdpSocket(
                resolved = resolved,
                port = 0,
                soTimeoutMs = PROBE_RX_TIMEOUT_MS,
                enableBroadcast = true,
                allowEphemeralFallback = true,
                dscpVoip = false
            )
        }.getOrNull() ?: return

        clientProbeSocket = sock
        val probeNonce = random.nextInt()

        clientProbeThread = Thread(
            { runClientProbeReceiveLoop(sock, probeNonce) },
            "MotoHertz-LanProbeRX"
        ).apply {
            isDaemon = true
            start()
        }

        val targets = customProbeTargets?.invoke(resolved) ?: buildDefaultClientProbeTargets(resolved)
        val exec = Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "MotoHertz-LanProbeTX").apply { isDaemon = true }
        }
        probeScheduler = exec

        val sendProbeOnce = {
            if (running.get() && defaultPeerEndpoint == null && !sock.isClosed) {
                val req = NearbyRoomDiscovery.BeaconCodec.encodeRequest(
                    nonce = probeNonce,
                    pinHash16 = expectedPinHash16
                )
                val dp = DatagramPacket(req, req.size)
                dp.port = discoveryPort
                for (target in targets) {
                    if (!running.get() || defaultPeerEndpoint != null || sock.isClosed) break
                    dp.address = target
                    runCatching { sock.send(dp) }
                }
            }
        }

        for (delayMs in CLIENT_PROBE_SCHEDULE_MS) {
            val future = exec.schedule(sendProbeOnce, delayMs, TimeUnit.MILLISECONDS)
            synchronized(probeFutures) { probeFutures.add(future) }
        }
        // Gentle low-rate continuation for LAN_HOTSPOT_ONLY if Host starts a few seconds later
        val steadyFuture = exec.scheduleWithFixedDelay(
            sendProbeOnce,
            CLIENT_PROBE_STEADY_START_MS,
            CLIENT_PROBE_STEADY_INTERVAL_MS,
            TimeUnit.MILLISECONDS
        )
        synchronized(probeFutures) { probeFutures.add(steadyFuture) }
    }

    private fun buildDefaultClientProbeTargets(
        resolved: LocalSocketBinder.ResolvedInterface
    ): List<InetAddress> {
        val targets = LinkedHashSet<InetAddress>()
        // 1. Direct .1 gateway unicast (works even when OEM hotspot blocks broadcast!)
        LocalSocketBinder.computeSubnetGatewayAddress(resolved.localIpv4, resolved.prefixLength)
            ?.let { targets.add(it) }
        // 2. Subnet directed broadcast (e.g. 192.168.43.255)
        resolved.broadcastIpv4?.let { targets.add(it) }
        // 3. Limited broadcast fallback
        runCatching { InetAddress.getByName("255.255.255.255") }.getOrNull()
            ?.let { targets.add(it) }
        return targets.toList()
    }

    private fun runClientProbeReceiveLoop(sock: DatagramSocket, expectedNonce: Int) {
        val buf = ByteArray(NearbyRoomDiscovery.BeaconCodec.MAX_RESPONSE_BYTES)
        val dp = DatagramPacket(buf, buf.size)
        while (running.get() && !sock.isClosed && defaultPeerEndpoint == null) {
            try {
                dp.length = buf.size
                sock.receive(dp)
                val resp = NearbyRoomDiscovery.BeaconCodec.decodeResponse(buf, dp.length) ?: continue
                if (resp.pinHash16 != expectedPinHash16) continue
                if (resp.nonce != expectedNonce) continue

                val hostIp = dp.address as? Inet4Address ?: continue
                val hostEndpoint = InetSocketAddress(hostIp, resp.dataPort)
                defaultPeerEndpoint = hostEndpoint

                emitDiagnostic(
                    severity = DiagnosticSeverity.INFO,
                    code = DiagnosticCode.LAN_MULTICAST_BLOCKED_BEACON_USED,
                    message = "Discovered LAN Host at ${hostIp.hostAddress}:${resp.dataPort} via UDP probe."
                )
                updateState(TransportState.CONNECTED, "Linked to ${hostIp.hostAddress}:${resp.dataPort}")
                synchronized(probeFutures) {
                    for (f in probeFutures) f.cancel(false)
                    probeFutures.clear()
                }
                probeScheduler?.shutdownNow()
                probeScheduler = null
                break
            } catch (_: SocketTimeoutException) {
                // Keep waiting until next burst or stop()
            } catch (_: Throwable) {
                if (!running.get() || sock.isClosed) break
            }
        }
        runCatching { sock.close() }
    }

    private fun stopClientDiscoveryProbe() {
        synchronized(probeFutures) {
            for (f in probeFutures) f.cancel(false)
            probeFutures.clear()
        }
        probeScheduler?.shutdownNow()
        probeScheduler = null

        val sock = clientProbeSocket
        clientProbeSocket = null
        runCatching { sock?.close() }

        val thread = clientProbeThread
        clientProbeThread = null
        if (thread != null && thread !== Thread.currentThread()) {
            runCatching { thread.join(300) }
        }
    }

    // -------------------------------------------------------------------------
    // Zero-Allocation Data RX Loop
    // -------------------------------------------------------------------------

    private fun dataReceiveLoop(sock: DatagramSocket) {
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
                    if (v2.onRawFrameReceived(id, endpointKey, rxBuf, 0, len)) {
                        continue
                    }
                    val packet = PacketProtocol.decode(rxBuf, len) ?: continue
                    if (role == TransportRole.HOST && peerTable.peerCount() == 0 && isPinAuthenticatedControl(packet)) {
                        defaultPeerEndpoint = InetSocketAddress(dp.address, dp.port)
                    }
                    v2.onPacketReceivedFromPeer(id, endpointKey, packet)
                } else {
                    val packet = PacketProtocol.decode(rxBuf, len) ?: continue
                    if (isPinAuthenticatedControl(packet)) {
                        val prev = defaultPeerEndpoint
                        defaultPeerEndpoint = InetSocketAddress(dp.address, dp.port)
                        if (prev == null && state != TransportState.CONNECTED) {
                            updateState(TransportState.CONNECTED, "Peer ${dp.address.hostAddress}")
                        }
                    }
                    val bound = defaultPeerEndpoint
                    if (bound == null || bound.address != dp.address) continue
                    listener?.onPacketReceived(id, packet)
                }
            } catch (_: SocketTimeoutException) {
                // Periodic wakeup to check running flag
            } catch (t: Throwable) {
                if (running.get() && !sock.isClosed) {
                    safeLogW(TAG, "LAN UDP receive error: ${t.message}")
                }
            }
        }
    }

    private fun isPinAuthenticatedControl(packet: PacketProtocol.Packet): Boolean {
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
        private const val TAG = "LanUdpTransport"

        const val DEFAULT_PORT: Int = QrPayloadCodec.DEFAULT_LAN_PORT // 45679
        private const val SOCKET_TIMEOUT_MS: Int = 500
        private const val PROBE_RX_TIMEOUT_MS: Int = 300
        private val CLIENT_PROBE_SCHEDULE_MS = longArrayOf(0L, 300L, 900L, 1_800L)
        private const val CLIENT_PROBE_STEADY_START_MS: Long = 4_000L
        private const val CLIENT_PROBE_STEADY_INTERVAL_MS: Long = 2_500L

        /**
         * Pure filter for the wildcard Host beacon listener: accepts probes strictly from
         * [resolved]'s private IPv4 subnet (excluding self), or loopback during JVM tests.
         */
        fun isAllowedBeaconSender(
            senderIp: Inet4Address,
            resolved: LocalSocketBinder.ResolvedInterface
        ): Boolean {
            if (resolved.localIpv4.isLoopbackAddress) {
                return senderIp.isLoopbackAddress
            }
            if (senderIp == resolved.localIpv4) return false
            if (!LocalSocketBinder.isPrivateIpv4(senderIp)) return false
            return LocalSocketBinder.isSameSubnet(senderIp, resolved.localIpv4, resolved.prefixLength)
        }
    }
}
