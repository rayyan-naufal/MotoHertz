package com.motohertz.intercom.transport

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.net.Network
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.net.wifi.p2p.WifiP2pDevice
import android.net.wifi.p2p.WifiP2pManager
import android.net.wifi.p2p.nsd.WifiP2pDnsSdServiceRequest
import android.os.Build
import android.os.Looper
import androidx.annotation.RequiresApi
import androidx.core.content.ContextCompat
import com.motohertz.intercom.core.PacketProtocol
import com.motohertz.intercom.core.QrPayloadCodec
import com.motohertz.intercom.domain.NearbyRoomInfo
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.nio.charset.StandardCharsets
import java.security.SecureRandom
import java.util.ArrayDeque
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Lobby-only Nearby MotoHertz Room Radar combining three complementary discovery layers:
 * 1. Android [NsdManager] (`_motohertz._udp.`) using API 34+ `ServiceInfoCallback` and an
 *    API 26–33 serialized resolve queue, with a strictly Lobby-scoped `MulticastLock`.
 * 2. Lightweight UDP discovery probe on port `45680` targeting directed subnet broadcast,
 *    `255.255.255.255`, AND the subnet `.1` gateway unicast (punches through Samsung `swlan0`
 *    and Xiaomi `ap0` hotspot mDNS blocks in <250 ms).
 * 3. Optional Wi-Fi Direct DNS-SD (`_motohertz._udp`) listener for silent PIN-salted radar joins.
 *
 * Completely stopped upon leaving the Lobby or joining a room so it consumes 0% battery/radio
 * while riding. Lifecycle transitions are serialized with a generation token so stale auto-stop
 * timers can never race with [refresh] or [start].
 */
class NearbyRoomDiscovery(
    private val context: Context?,
    private val beaconPort: Int = BEACON_UDP_PORT,
    private val staleTimeoutMs: Long = STALE_ROOM_EXPIRY_MS,
    private val monoClock: MonoClock = MonoClock { System.currentTimeMillis() },
    private val interfaceResolver: ((Collection<Network>) -> List<LocalSocketBinder.ResolvedInterface>)? = null,
    private val customProbeTargets: ((LocalSocketBinder.ResolvedInterface) -> List<InetAddress>)? = null
) {

    constructor(context: Context) : this(
        context = context.applicationContext,
        beaconPort = BEACON_UDP_PORT,
        staleTimeoutMs = STALE_ROOM_EXPIRY_MS
    )

    private data class BeaconSocketEntry(
        val resolved: LocalSocketBinder.ResolvedInterface,
        val socket: DatagramSocket
    )

    private val appContext: Context? = context?.applicationContext
    private val store = RoomRadarStore(staleTimeoutMs = staleTimeoutMs, monoClock = monoClock)

    val rooms: StateFlow<List<NearbyRoomInfo>> = store.rooms

    private val _isScanning = MutableStateFlow(false)
    val isScanning: StateFlow<Boolean> = _isScanning.asStateFlow()

    private val lifecycleLock = Any()
    private val running = AtomicBoolean(false)
    private val scanGeneration = AtomicInteger(0)
    private val random = SecureRandom()

    private var scheduler: ScheduledExecutorService? = null
    private var pruneFuture: ScheduledFuture<*>? = null
    private var autoStopFuture: ScheduledFuture<*>? = null
    private val probeFutures = mutableListOf<ScheduledFuture<*>>()

    private var networkTracker: LocalSocketBinder.NetworkTrackerHandle? = null
    private var multicastLock: WifiManager.MulticastLock? = null

    // Layer A: NsdManager state
    // Use a direct executor for NsdManager callbacks: NsdManager already dispatches on its own
    // background HandlerThread, and a direct executor can never reject callbacks with
    // RejectedExecutionException after a scan's ScheduledExecutorService shuts down.
    private val nsdCallbackExecutor = Executor { it.run() }
    private var nsdManager: NsdManager? = null
    private var nsdDiscoveryListener: NsdManager.DiscoveryListener? = null
    private val nsdApi34Callbacks = ConcurrentHashMap<String, Any>()
    private val legacyResolveLock = Any()
    private val legacyResolveQueue = ArrayDeque<NsdServiceInfo>()
    private var legacyResolveInFlight: Boolean = false
    private val nsdServiceNameToRoomId = ConcurrentHashMap<String, String>()

    // Layer B: UDP subnet/gateway beacon probe state
    private val beaconEntries = mutableListOf<BeaconSocketEntry>()
    private val beaconThreads = mutableListOf<Thread>()

    // Layer C: Wi-Fi Direct DNS-SD state
    private var p2pManager: WifiP2pManager? = null
    private var p2pChannel: WifiP2pManager.Channel? = null
    private var p2pServiceRequest: WifiP2pDnsSdServiceRequest? = null

    private var lastEnableNsd: Boolean = true
    private var lastEnableUdpBeacon: Boolean = true
    private var lastEnableWifiDirect: Boolean = true
    private var lastScanWindowMs: Long = DEFAULT_SCAN_WINDOW_MS

    fun start(
        enableNsd: Boolean = true,
        enableUdpBeacon: Boolean = true,
        enableWifiDirect: Boolean = true,
        scanWindowMs: Long = DEFAULT_SCAN_WINDOW_MS
    ) {
        val threadsToJoin: List<Thread>
        synchronized(lifecycleLock) {
            threadsToJoin = stopLocked(clearRooms = false)
            val gen = scanGeneration.incrementAndGet()
            lastEnableNsd = enableNsd
            lastEnableUdpBeacon = enableUdpBeacon
            lastEnableWifiDirect = enableWifiDirect
            lastScanWindowMs = scanWindowMs.coerceIn(MIN_SCAN_WINDOW_MS, MAX_SCAN_WINDOW_MS)

            running.set(true)
            _isScanning.value = true

            val exec = Executors.newSingleThreadScheduledExecutor { r ->
                Thread(r, "MotoHertz-RoomRadar").apply { isDaemon = true }
            }
            scheduler = exec

            val ctx = appContext
            if (ctx != null) {
                networkTracker = LocalSocketBinder.registerLocalWifiNetworkTracker(ctx) { network ->
                    onWifiNetworkAvailable(ctx, gen, network)
                }
            }

            // Periodic 1 s stale-entry pruning (expires rooms silent > 8 s)
            pruneFuture = exec.scheduleWithFixedDelay(
                { if (isActiveGen(gen)) store.pruneExpired() },
                1_000L,
                1_000L,
                TimeUnit.MILLISECONDS
            )

            // Generation-guarded auto-stop so an expired timer can never race with refresh()/start()
            autoStopFuture = exec.schedule(
                { stopIfGeneration(gen) },
                lastScanWindowMs,
                TimeUnit.MILLISECONDS
            )

            if (enableUdpBeacon) {
                // Run interface enumeration & UDP socket binding off the caller's thread
                // (prevents Main-Thread network I/O when invoked from Lobby ON_RESUME).
                exec.execute {
                    if (isActiveGen(gen)) {
                        synchronized(lifecycleLock) {
                            if (isActiveGen(gen)) {
                                startUdpBeaconDiscoveryLocked(gen, exec)
                            }
                        }
                    }
                }
            }
            if (enableNsd && ctx != null) {
                startNsdDiscoveryLocked(gen, ctx)
            }
            if (enableWifiDirect && ctx != null) {
                startWifiDirectDnsSdDiscoveryLocked(gen, ctx)
            }
        }
        joinThreadsQuietly(threadsToJoin)
    }

    fun refresh() {
        start(
            enableNsd = lastEnableNsd,
            enableUdpBeacon = lastEnableUdpBeacon,
            enableWifiDirect = lastEnableWifiDirect,
            scanWindowMs = lastScanWindowMs
        )
    }

    fun stop(clearRooms: Boolean = false) {
        val threadsToJoin = synchronized(lifecycleLock) {
            stopLocked(clearRooms)
        }
        joinThreadsQuietly(threadsToJoin)
    }

    private fun stopIfGeneration(expectedGen: Int) {
        val threadsToJoin = synchronized(lifecycleLock) {
            if (scanGeneration.get() != expectedGen) return
            stopLocked(clearRooms = false)
        }
        joinThreadsQuietly(threadsToJoin)
    }

    private fun stopLocked(clearRooms: Boolean): List<Thread> {
        scanGeneration.incrementAndGet()
        running.set(false)
        _isScanning.value = false

        pruneFuture?.cancel(false)
        pruneFuture = null
        autoStopFuture?.cancel(false)
        autoStopFuture = null
        synchronized(probeFutures) {
            for (f in probeFutures) f.cancel(false)
            probeFutures.clear()
        }

        val threadsToJoin = stopUdpBeaconDiscoveryLocked()
        stopNsdDiscoveryLocked()
        stopWifiDirectDnsSdDiscoveryLocked()

        releaseMulticastLockLocked()

        runCatching { networkTracker?.close() }
        networkTracker = null

        scheduler?.shutdown()
        scheduler = null

        if (clearRooms) {
            store.clear()
        }
        return threadsToJoin
    }

    private fun isActiveGen(gen: Int): Boolean = running.get() && scanGeneration.get() == gen

    private fun onWifiNetworkAvailable(ctx: Context, gen: Int, network: Network) {
        if (!isActiveGen(gen)) return
        val entriesSnapshot = synchronized(beaconEntries) { beaconEntries.toList() }
        for (entry in entriesSnapshot) {
            if (!isActiveGen(gen)) return
            LocalSocketBinder.bindSocketIfNetworkMatches(ctx, network, entry.resolved, entry.socket)
        }
    }

    private fun joinThreadsQuietly(threads: List<Thread>) {
        if (threads.isEmpty()) return
        val isAndroidMainThread = runCatching {
            val main = Looper.getMainLooper()
            main != null && Looper.myLooper() === main
        }.getOrDefault(false)
        if (isAndroidMainThread) return

        val current = Thread.currentThread()
        for (thread in threads) {
            if (thread !== current) {
                runCatching { thread.join(300) }
            }
        }
    }

    // -------------------------------------------------------------------------
    // Layer A: Android NsdManager (_motohertz._udp.)
    // -------------------------------------------------------------------------

    private fun startNsdDiscoveryLocked(gen: Int, ctx: Context) {
        val manager = runCatching {
            ctx.getSystemService(Context.NSD_SERVICE) as? NsdManager
        }.getOrNull() ?: return
        nsdManager = manager

        acquireMulticastLockLocked(ctx)

        val discoveryListener = object : NsdManager.DiscoveryListener {
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                safeLogW(TAG, "NSD startDiscovery failed: code=$errorCode")
                runCatching { manager.stopServiceDiscovery(this) }
                synchronized(lifecycleLock) {
                    if (scanGeneration.get() == gen) {
                        nsdDiscoveryListener = null
                        releaseMulticastLockLocked()
                    }
                }
            }

            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {
                safeLogW(TAG, "NSD stopDiscovery failed: code=$errorCode")
            }

            override fun onDiscoveryStarted(serviceType: String) {
                safeLogD(TAG, "NSD discovery started for $serviceType")
            }

            override fun onDiscoveryStopped(serviceType: String) {
                safeLogD(TAG, "NSD discovery stopped for $serviceType")
            }

            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                if (!isActiveGen(gen)) return
                if (!serviceInfo.serviceType.contains("motohertz", ignoreCase = true)) return
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    trackServiceApi34(gen, manager, serviceInfo)
                } else {
                    enqueueLegacyResolve(gen, manager, serviceInfo)
                }
            }

            override fun onServiceLost(serviceInfo: NsdServiceInfo) {
                if (!isActiveGen(gen)) return
                val roomId = nsdServiceNameToRoomId.remove(serviceInfo.serviceName)
                if (roomId != null) {
                    store.removeById(roomId)
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    unregisterSingleApi34Callback(manager, serviceInfo.serviceName)
                }
            }
        }

        nsdDiscoveryListener = discoveryListener
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                val wifiNet = networkTracker?.networks?.firstOrNull()
                manager.discoverServices(
                    NSD_SERVICE_TYPE,
                    NsdManager.PROTOCOL_DNS_SD,
                    wifiNet,
                    nsdCallbackExecutor,
                    discoveryListener
                )
            } else {
                manager.discoverServices(
                    NSD_SERVICE_TYPE,
                    NsdManager.PROTOCOL_DNS_SD,
                    discoveryListener
                )
            }
        }.onFailure {
            safeLogW(TAG, "Failed to start NSD discovery: ${it.message}")
            nsdDiscoveryListener = null
            releaseMulticastLockLocked()
        }
    }

    @RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    private fun trackServiceApi34(
        gen: Int,
        manager: NsdManager,
        serviceInfo: NsdServiceInfo
    ) {
        val serviceName = serviceInfo.serviceName ?: return

        val callback = object : NsdManager.ServiceInfoCallback {
            override fun onServiceInfoCallbackRegistrationFailed(errorCode: Int) {
                nsdApi34Callbacks.remove(serviceName)
            }

            override fun onServiceUpdated(updatedInfo: NsdServiceInfo) {
                if (!isActiveGen(gen)) return
                val ipv4 = updatedInfo.hostAddresses.firstOrNull { it is Inet4Address } as? Inet4Address ?: return
                val ip = ipv4.hostAddress ?: return
                val room = TxtRecordCodec.parseNsdAttributes(
                    serviceName = updatedInfo.serviceName.orEmpty(),
                    attrs = updatedInfo.attributes,
                    lanIp = ip,
                    lanPort = updatedInfo.port,
                    discoveredAtMs = monoClock.nowMs()
                ) ?: return
                nsdServiceNameToRoomId[serviceName] = room.id
                store.upsert(room)
            }

            override fun onServiceLost() {
                val roomId = nsdServiceNameToRoomId.remove(serviceName)
                if (roomId != null) {
                    store.removeById(roomId)
                }
            }

            override fun onServiceInfoCallbackUnregistered() {
                nsdApi34Callbacks.remove(serviceName)
            }
        }

        synchronized(lifecycleLock) {
            if (!isActiveGen(gen)) return
            unregisterSingleApi34Callback(manager, serviceName)
            nsdApi34Callbacks[serviceName] = callback
            runCatching {
                manager.registerServiceInfoCallback(serviceInfo, nsdCallbackExecutor, callback)
            }.onFailure {
                nsdApi34Callbacks.remove(serviceName)
                safeLogW(TAG, "registerServiceInfoCallback failed for $serviceName: ${it.message}")
            }
        }
    }

    @RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    private fun unregisterSingleApi34Callback(manager: NsdManager, serviceName: String) {
        val existing = nsdApi34Callbacks.remove(serviceName) as? NsdManager.ServiceInfoCallback ?: return
        runCatching { manager.unregisterServiceInfoCallback(existing) }
    }

    private fun enqueueLegacyResolve(gen: Int, manager: NsdManager, serviceInfo: NsdServiceInfo) {
        synchronized(legacyResolveLock) {
            if (!isActiveGen(gen)) return
            legacyResolveQueue.addLast(serviceInfo)
            if (!legacyResolveInFlight) {
                drainNextLegacyResolveLocked(gen, manager)
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun drainNextLegacyResolveLocked(gen: Int, manager: NsdManager) {
        if (!isActiveGen(gen) || legacyResolveQueue.isEmpty()) {
            legacyResolveInFlight = false
            return
        }
        val next = legacyResolveQueue.removeFirst()
        legacyResolveInFlight = true
        runCatching {
            manager.resolveService(next, object : NsdManager.ResolveListener {
                override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                    synchronized(legacyResolveLock) {
                        drainNextLegacyResolveLocked(gen, manager)
                    }
                }

                override fun onServiceResolved(resolved: NsdServiceInfo) {
                    if (isActiveGen(gen)) {
                        val host = resolved.host as? Inet4Address
                        val ip = host?.hostAddress
                        if (!ip.isNullOrBlank()) {
                            val room = TxtRecordCodec.parseNsdAttributes(
                                serviceName = resolved.serviceName.orEmpty(),
                                attrs = resolved.attributes,
                                lanIp = ip,
                                lanPort = resolved.port,
                                discoveredAtMs = monoClock.nowMs()
                            )
                            if (room != null) {
                                nsdServiceNameToRoomId[resolved.serviceName.orEmpty()] = room.id
                                store.upsert(room)
                            }
                        }
                    }
                    synchronized(legacyResolveLock) {
                        drainNextLegacyResolveLocked(gen, manager)
                    }
                }
            })
        }.onFailure {
            legacyResolveInFlight = false
        }
    }

    private fun stopNsdDiscoveryLocked() {
        val manager = nsdManager
        nsdManager = null

        val listener = nsdDiscoveryListener
        nsdDiscoveryListener = null
        if (manager != null && listener != null) {
            runCatching { manager.stopServiceDiscovery(listener) }
        }

        if (manager != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            for (cb in nsdApi34Callbacks.values) {
                (cb as? NsdManager.ServiceInfoCallback)?.let {
                    runCatching { manager.unregisterServiceInfoCallback(it) }
                }
            }
        }
        nsdApi34Callbacks.clear()
        nsdServiceNameToRoomId.clear()
        synchronized(legacyResolveLock) {
            legacyResolveQueue.clear()
            legacyResolveInFlight = false
        }
    }

    private fun acquireMulticastLockLocked(ctx: Context) {
        releaseMulticastLockLocked()
        val wm = runCatching {
            ctx.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        }.getOrNull() ?: return
        runCatching {
            val lock = wm.createMulticastLock("MotoHertz:NsdDiscovery").apply {
                setReferenceCounted(false)
                acquire()
            }
            multicastLock = lock
        }.onFailure {
            safeLogW(TAG, "MulticastLock unavailable (UDP beacon remains active): ${it.message}")
        }
    }

    private fun releaseMulticastLockLocked() {
        val lock = multicastLock
        multicastLock = null
        if (lock != null) {
            runCatching {
                if (lock.isHeld) lock.release()
            }
        }
    }

    // -------------------------------------------------------------------------
    // Layer B: Lightweight UDP Subnet & .1 Gateway Beacon Probe (Port 45680)
    // -------------------------------------------------------------------------

    private fun startUdpBeaconDiscoveryLocked(gen: Int, exec: ScheduledExecutorService) {
        val networks = networkTracker?.networks.orEmpty()
        val resolvedList = interfaceResolver?.invoke(networks)
            ?: appContext?.let { LocalSocketBinder.resolveAllLanInterfaces(it, networks) }
            ?: emptyList()

        if (resolvedList.isEmpty()) return

        for (resolved in resolvedList) {
            val sock = runCatching {
                LocalSocketBinder.openBoundUdpSocket(
                    resolved = resolved,
                    port = 0,
                    soTimeoutMs = BEACON_RX_TIMEOUT_MS,
                    enableBroadcast = true,
                    allowEphemeralFallback = true,
                    dscpVoip = false
                )
            }.getOrNull() ?: continue

            synchronized(beaconEntries) { beaconEntries.add(BeaconSocketEntry(resolved, sock)) }

            val rxThread = Thread(
                { runBeaconReceiveLoop(gen, sock, resolved.localIpv4) },
                "MotoHertz-BeaconRX-${resolved.interfaceName}"
            ).apply {
                isDaemon = true
                start()
            }
            synchronized(beaconThreads) { beaconThreads.add(rxThread) }

            val targets = customProbeTargets?.invoke(resolved) ?: computeProbeTargets(resolved)
            for (delayMs in PROBE_SCHEDULE_MS) {
                if (delayMs >= lastScanWindowMs) continue
                val future = exec.schedule(
                    {
                        if (isActiveGen(gen) && !sock.isClosed) {
                            sendDiscoverProbeBurst(gen, sock, targets)
                        }
                    },
                    delayMs,
                    TimeUnit.MILLISECONDS
                )
                synchronized(probeFutures) { probeFutures.add(future) }
            }
        }
    }

    private fun computeProbeTargets(resolved: LocalSocketBinder.ResolvedInterface): List<InetAddress> {
        val targets = LinkedHashSet<InetAddress>()
        resolved.broadcastIpv4?.let { targets.add(it) }
        LocalSocketBinder.computeSubnetGatewayAddress(resolved.localIpv4, resolved.prefixLength)
            ?.let { targets.add(it) }
        runCatching { InetAddress.getByName(LIMITED_BROADCAST_IP) }.getOrNull()
            ?.let { targets.add(it) }
        return targets.toList()
    }

    private fun sendDiscoverProbeBurst(gen: Int, sock: DatagramSocket, targets: List<InetAddress>) {
        val nonce = random.nextInt()
        val reqBytes = BeaconCodec.encodeRequest(nonce = nonce, pinHash16 = 0)
        val dp = DatagramPacket(reqBytes, reqBytes.size)
        dp.port = beaconPort
        for (target in targets) {
            if (!isActiveGen(gen) || sock.isClosed) return
            dp.address = target
            runCatching { sock.send(dp) }
        }
    }

    private fun runBeaconReceiveLoop(gen: Int, sock: DatagramSocket, localIp: Inet4Address) {
        val buf = ByteArray(BeaconCodec.MAX_RESPONSE_BYTES)
        val dp = DatagramPacket(buf, buf.size)
        while (isActiveGen(gen) && !sock.isClosed) {
            try {
                dp.length = buf.size
                sock.receive(dp)
                val senderIp = dp.address as? Inet4Address ?: continue
                if (senderIp == localIp && !localIp.isLoopbackAddress) continue
                val resp = BeaconCodec.decodeResponse(buf, dp.length) ?: continue
                val ipStr = senderIp.hostAddress ?: continue
                val room = NearbyRoomInfo(
                    id = "lan:$ipStr:${resp.dataPort}",
                    roomName = resp.roomName,
                    hostName = resp.hostName,
                    pinHashHex = resp.pinHashHex,
                    peerCount = resp.peerCount,
                    maxPeers = resp.maxPeers,
                    transport = TransportId.LAN_UDP,
                    lanIp = ipStr,
                    lanPort = resp.dataPort,
                    discoveredAtMs = monoClock.nowMs()
                )
                if (isActiveGen(gen)) {
                    store.upsert(room)
                }
            } catch (_: SocketTimeoutException) {
                // Periodic wakeup to check running flag
            } catch (_: Throwable) {
                if (!isActiveGen(gen) || sock.isClosed) break
            }
        }
    }

    private fun stopUdpBeaconDiscoveryLocked(): List<Thread> {
        val entries = synchronized(beaconEntries) {
            beaconEntries.toList().also { beaconEntries.clear() }
        }
        for (entry in entries) {
            runCatching { entry.socket.close() }
        }
        return synchronized(beaconThreads) {
            beaconThreads.toList().also { beaconThreads.clear() }
        }
    }

    // -------------------------------------------------------------------------
    // Layer C: Optional Wi-Fi Direct DNS-SD Discovery (_motohertz._udp)
    // -------------------------------------------------------------------------

    @SuppressLint("MissingPermission")
    private fun startWifiDirectDnsSdDiscoveryLocked(gen: Int, ctx: Context) {
        if (!hasWifiDirectPermission(ctx)) return
        val manager = runCatching {
            ctx.getSystemService(Context.WIFI_P2P_SERVICE) as? WifiP2pManager
        }.getOrNull() ?: return

        val ch = runCatching {
            manager.initialize(ctx, Looper.getMainLooper(), null)
        }.getOrNull() ?: return

        p2pManager = manager
        p2pChannel = ch

        val txtListener = WifiP2pManager.DnsSdTxtRecordListener { fullDomain, record, srcDevice: WifiP2pDevice ->
            if (!isActiveGen(gen)) return@DnsSdTxtRecordListener
            if (!fullDomain.contains("motohertz", ignoreCase = true)) return@DnsSdTxtRecordListener
            val room = TxtRecordCodec.parseP2pTxtRecord(
                txt = record,
                deviceAddress = srcDevice.deviceAddress.orEmpty(),
                discoveredAtMs = monoClock.nowMs()
            ) ?: return@DnsSdTxtRecordListener
            store.upsert(room)
        }

        val serviceListener = WifiP2pManager.DnsSdServiceResponseListener { _, _, _ ->
            // TXT record listener carries full room metadata
        }

        runCatching {
            manager.setDnsSdResponseListeners(ch, serviceListener, txtListener)
            val req = WifiP2pDnsSdServiceRequest.newInstance()
            p2pServiceRequest = req
            manager.addServiceRequest(ch, req, object : WifiP2pManager.ActionListener {
                override fun onSuccess() {
                    if (!isActiveGen(gen)) return
                    runCatching { manager.discoverServices(ch, null) }
                }

                override fun onFailure(reason: Int) {
                    safeLogW(TAG, "P2P DNS-SD addServiceRequest failed: reason=$reason")
                }
            })
        }.onFailure {
            safeLogW(TAG, "Failed to start Wi-Fi Direct DNS-SD discovery: ${it.message}")
        }
    }

    @SuppressLint("MissingPermission")
    private fun stopWifiDirectDnsSdDiscoveryLocked() {
        val manager = p2pManager
        val ch = p2pChannel
        p2pManager = null
        p2pChannel = null
        p2pServiceRequest = null

        if (manager != null && ch != null) {
            runCatching { manager.clearServiceRequests(ch, null) }
            runCatching { manager.stopPeerDiscovery(ch, null) }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                runCatching { ch.close() }
            }
        }
    }

    private fun hasWifiDirectPermission(ctx: Context): Boolean {
        val perm = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            Manifest.permission.NEARBY_WIFI_DEVICES
        } else {
            Manifest.permission.ACCESS_FINE_LOCATION
        }
        return ContextCompat.checkSelfPermission(ctx, perm) == PackageManager.PERMISSION_GRANTED
    }

    // -------------------------------------------------------------------------
    // Pure, JVM-testable Beacon Wire Codec, TXT Record Codec & Radar Store
    // -------------------------------------------------------------------------

    object BeaconCodec {
        private val REQ_MAGIC = byteArrayOf(0x4D, 0x48, 0x32, 0x44) // "MH2D"
        private val RESP_MAGIC = byteArrayOf(0x4D, 0x48, 0x32, 0x52) // "MH2R"

        const val REQUEST_SIZE: Int = 12
        const val RESPONSE_HEADER_SIZE: Int = 16
        const val MAX_RESPONSE_BYTES: Int = 128

        data class DiscoverRequest(
            val nonce: Int,
            val pinHash16: Int = 0,
            val version: Int = PacketProtocol.VERSION.toInt()
        )

        data class DiscoverResponse(
            val nonce: Int,
            val version: Int = PacketProtocol.VERSION.toInt(),
            val dataPort: Int = QrPayloadCodec.DEFAULT_LAN_PORT,
            val peerCount: Int = 1,
            val maxPeers: Int = PacketProtocol.MAX_ROOM_PEERS,
            val pinHash16: Int = 0,
            val roomName: String = "",
            val hostName: String = "Host"
        ) {
            val pinHashHex: String get() = verifier16ToHex(pinHash16)
        }

        fun pinToVerifier16(pin: String): Int {
            val tag = PacketProtocol.pinToSessionTag(pin)
            return ((tag ushr 16) xor (tag and 0xFFFF)) and 0xFFFF
        }

        fun verifier16ToHex(hash16: Int): String =
            String.format(Locale.US, "%04X", hash16 and 0xFFFF)

        fun encodeRequest(nonce: Int, pinHash16: Int = 0): ByteArray {
            val out = ByteArray(REQUEST_SIZE)
            encodeRequestInto(out, nonce, pinHash16, 0)
            return out
        }

        fun encodeRequestInto(
            dest: ByteArray,
            nonce: Int,
            pinHash16: Int = 0,
            offset: Int = 0
        ): Int {
            require(offset >= 0 && offset + REQUEST_SIZE <= dest.size) {
                "Buffer too small for DiscoverRequest"
            }
            dest[offset] = REQ_MAGIC[0]
            dest[offset + 1] = REQ_MAGIC[1]
            dest[offset + 2] = REQ_MAGIC[2]
            dest[offset + 3] = REQ_MAGIC[3]
            writeInt32(dest, offset + 4, nonce)
            writeUInt16(dest, offset + 8, pinHash16)
            dest[offset + 10] = PacketProtocol.VERSION
            dest[offset + 11] = 0
            return REQUEST_SIZE
        }

        fun decodeRequest(
            data: ByteArray,
            length: Int = data.size,
            offset: Int = 0
        ): DiscoverRequest? {
            if (offset < 0 || length < REQUEST_SIZE || offset + length > data.size) return null
            if (data[offset] != REQ_MAGIC[0] ||
                data[offset + 1] != REQ_MAGIC[1] ||
                data[offset + 2] != REQ_MAGIC[2] ||
                data[offset + 3] != REQ_MAGIC[3]
            ) {
                return null
            }
            val version = data[offset + 10].toInt() and 0xFF
            if (version != PacketProtocol.VERSION.toInt()) return null
            return DiscoverRequest(
                nonce = readInt32(data, offset + 4),
                pinHash16 = readUInt16(data, offset + 8),
                version = version
            )
        }

        fun encodeResponse(response: DiscoverResponse): ByteArray {
            val roomBytes = PacketProtocol.truncateUtf8(response.roomName, PacketProtocol.MAX_NAME_BYTES)
            val hostBytes = PacketProtocol.truncateUtf8(
                response.hostName.ifBlank { "Host" },
                PacketProtocol.MAX_NAME_BYTES
            )
            val total = RESPONSE_HEADER_SIZE + roomBytes.size + 1 + hostBytes.size
            val out = ByteArray(total)
            out[0] = RESP_MAGIC[0]
            out[1] = RESP_MAGIC[1]
            out[2] = RESP_MAGIC[2]
            out[3] = RESP_MAGIC[3]
            writeInt32(out, 4, response.nonce)
            out[8] = (response.version and 0xFF).toByte()
            writeUInt16(out, 9, response.dataPort)
            out[11] = response.peerCount.coerceIn(1, PacketProtocol.MAX_ROOM_PEERS).toByte()
            out[12] = response.maxPeers.coerceIn(1, PacketProtocol.MAX_ROOM_PEERS).toByte()
            writeUInt16(out, 13, response.pinHash16)
            out[15] = roomBytes.size.toByte()
            var pos = RESPONSE_HEADER_SIZE
            if (roomBytes.isNotEmpty()) {
                System.arraycopy(roomBytes, 0, out, pos, roomBytes.size)
                pos += roomBytes.size
            }
            out[pos++] = hostBytes.size.toByte()
            System.arraycopy(hostBytes, 0, out, pos, hostBytes.size)
            return out
        }

        fun decodeResponse(
            data: ByteArray,
            length: Int = data.size,
            offset: Int = 0
        ): DiscoverResponse? {
            if (offset < 0 || length < RESPONSE_HEADER_SIZE + 2 || offset + length > data.size) return null
            if (data[offset] != RESP_MAGIC[0] ||
                data[offset + 1] != RESP_MAGIC[1] ||
                data[offset + 2] != RESP_MAGIC[2] ||
                data[offset + 3] != RESP_MAGIC[3]
            ) {
                return null
            }
            val version = data[offset + 8].toInt() and 0xFF
            if (version != PacketProtocol.VERSION.toInt()) return null
            val dataPort = readUInt16(data, offset + 9)
            if (dataPort !in 1..65535) return null
            val peerCount = (data[offset + 11].toInt() and 0xFF).coerceIn(1, PacketProtocol.MAX_ROOM_PEERS)
            val maxPeers = (data[offset + 12].toInt() and 0xFF).coerceIn(1, PacketProtocol.MAX_ROOM_PEERS)
            val pinHash16 = readUInt16(data, offset + 13)
            val roomLen = data[offset + 15].toInt() and 0xFF
            if (roomLen > PacketProtocol.MAX_NAME_BYTES) return null

            val hostLenRel = RESPONSE_HEADER_SIZE + roomLen
            if (hostLenRel >= length) return null
            val hostLen = data[offset + hostLenRel].toInt() and 0xFF
            if (hostLen < 1 || hostLen > PacketProtocol.MAX_NAME_BYTES || hostLenRel + 1 + hostLen > length) {
                return null
            }

            val roomName = if (roomLen > 0) {
                String(data, offset + RESPONSE_HEADER_SIZE, roomLen, StandardCharsets.UTF_8)
            } else {
                ""
            }
            val hostName = String(data, offset + hostLenRel + 1, hostLen, StandardCharsets.UTF_8)

            return DiscoverResponse(
                nonce = readInt32(data, offset + 4),
                version = version,
                dataPort = dataPort,
                peerCount = peerCount,
                maxPeers = maxPeers,
                pinHash16 = pinHash16,
                roomName = roomName,
                hostName = hostName
            )
        }

        private fun writeUInt16(buf: ByteArray, offset: Int, value: Int) {
            val v = value and 0xFFFF
            buf[offset] = (v ushr 8).toByte()
            buf[offset + 1] = (v and 0xFF).toByte()
        }

        private fun readUInt16(buf: ByteArray, offset: Int): Int {
            return ((buf[offset].toInt() and 0xFF) shl 8) or (buf[offset + 1].toInt() and 0xFF)
        }

        private fun writeInt32(buf: ByteArray, offset: Int, value: Int) {
            buf[offset] = (value ushr 24).toByte()
            buf[offset + 1] = (value ushr 16).toByte()
            buf[offset + 2] = (value ushr 8).toByte()
            buf[offset + 3] = (value and 0xFF).toByte()
        }

        private fun readInt32(buf: ByteArray, offset: Int): Int {
            return ((buf[offset].toInt() and 0xFF) shl 24) or
                ((buf[offset + 1].toInt() and 0xFF) shl 16) or
                ((buf[offset + 2].toInt() and 0xFF) shl 8) or
                (buf[offset + 3].toInt() and 0xFF)
        }
    }

    object TxtRecordCodec {
        const val MAX_P2P_TXT_BYTES: Int = 180

        fun buildP2pTxtRecord(
            pin: String,
            roomName: String,
            hostName: String,
            peerCount: Int,
            maxPeers: Int,
            p2pSsid: String,
            p2pSalt: String
        ): Map<String, String> {
            val map = LinkedHashMap<String, String>(7)
            map["v"] = PacketProtocol.VERSION.toString()
            val cleanRoom = roomName.trim().take(16)
            if (cleanRoom.isNotEmpty()) map["r"] = cleanRoom
            map["h"] = hostName.trim().take(12).ifBlank { "Host" }
            val boundedMax = maxPeers.coerceIn(1, PacketProtocol.MAX_ROOM_PEERS)
            val boundedCount = peerCount.coerceIn(1, boundedMax)
            map["n"] = "$boundedCount/$boundedMax"
            val cleanSsid = p2pSsid.trim().take(QrPayloadCodec.MAX_P2P_SSID_LEN)
            if (cleanSsid.isNotEmpty()) {
                map["s"] = cleanSsid.removePrefix(QrPayloadCodec.P2P_SSID_PREFIX)
            }
            val cleanSalt = p2pSalt.trim().take(8)
            if (cleanSalt.isNotEmpty()) {
                map["z"] = cleanSalt
            }
            map["p"] = PacketProtocol.pinToShortVerifierHex(pin)
            return map
        }

        fun parseP2pTxtRecord(
            txt: Map<String, String>,
            deviceAddress: String,
            discoveredAtMs: Long
        ): NearbyRoomInfo? {
            if (txt["v"]?.trim() != PacketProtocol.VERSION.toString()) return null
            val pinHash = txt["p"]?.trim()?.uppercase(Locale.US).orEmpty()
            if (pinHash.length != 4 || !pinHash.all { it in '0'..'9' || it in 'A'..'F' }) return null

            val rawSsid = txt["s"]?.trim().orEmpty()
            val fullSsid = when {
                rawSsid.isEmpty() -> ""
                rawSsid.startsWith("DIRECT-") -> rawSsid.take(QrPayloadCodec.MAX_P2P_SSID_LEN)
                else -> (QrPayloadCodec.P2P_SSID_PREFIX + rawSsid).take(QrPayloadCodec.MAX_P2P_SSID_LEN)
            }
            val salt = txt["z"]?.trim()?.take(8).orEmpty()
            val (peerCount, maxPeers) = parseOccupancy(txt["n"])
            val roomName = txt["r"]?.trim()?.take(20).orEmpty()
            val hostName = txt["h"]?.trim()?.take(16)?.ifBlank { "Host" } ?: "Host"

            val stableId = when {
                fullSsid.isNotEmpty() -> "p2p:$fullSsid"
                deviceAddress.isNotBlank() -> "p2p:$deviceAddress"
                else -> "p2p:$pinHash:$hostName"
            }
            return NearbyRoomInfo(
                id = stableId,
                roomName = roomName,
                hostName = hostName,
                pinHashHex = pinHash,
                peerCount = peerCount,
                maxPeers = maxPeers,
                transport = TransportId.WIFI_DIRECT,
                p2pSsid = fullSsid,
                p2pSalt = salt,
                p2pDeviceAddress = deviceAddress.trim(),
                discoveredAtMs = discoveredAtMs
            )
        }

        fun buildNsdAttributes(
            pin: String,
            roomName: String,
            hostName: String,
            peerCount: Int,
            maxPeers: Int
        ): Map<String, String> {
            val map = LinkedHashMap<String, String>(5)
            map["v"] = PacketProtocol.VERSION.toString()
            val cleanRoom = roomName.trim().take(20)
            if (cleanRoom.isNotEmpty()) map["r"] = cleanRoom
            map["h"] = hostName.trim().take(16).ifBlank { "Host" }
            val boundedMax = maxPeers.coerceIn(1, PacketProtocol.MAX_ROOM_PEERS)
            val boundedCount = peerCount.coerceIn(1, boundedMax)
            map["n"] = "$boundedCount/$boundedMax"
            map["ph"] = PacketProtocol.pinToShortVerifierHex(pin)
            return map
        }

        fun parseNsdAttributes(
            serviceName: String,
            attrs: Map<String, ByteArray?>,
            lanIp: String,
            lanPort: Int,
            discoveredAtMs: Long
        ): NearbyRoomInfo? {
            if (!QrPayloadCodec.isValidIpv4(lanIp) || lanPort !in 1..65535) return null
            val strAttrs = attrs.mapValues { (_, v) ->
                v?.let { String(it, StandardCharsets.UTF_8).trim() }.orEmpty()
            }
            if (strAttrs["v"] != PacketProtocol.VERSION.toString()) return null
            val pinHash = (strAttrs["ph"] ?: strAttrs["p"]).orEmpty().uppercase(Locale.US)
            if (pinHash.length != 4 || !pinHash.all { it in '0'..'9' || it in 'A'..'F' }) return null

            val (peerCount, maxPeers) = parseOccupancy(strAttrs["n"])
            val roomName = strAttrs["r"]?.take(20).orEmpty()
            val hostName = strAttrs["h"]?.take(16)?.ifBlank {
                serviceName.removePrefix("MotoHertz-").removePrefix("MH-").ifBlank { "Host" }
            } ?: "Host"

            return NearbyRoomInfo(
                id = "lan:$lanIp:$lanPort",
                roomName = roomName,
                hostName = hostName,
                pinHashHex = pinHash,
                peerCount = peerCount,
                maxPeers = maxPeers,
                transport = TransportId.LAN_UDP,
                lanIp = lanIp,
                lanPort = lanPort,
                discoveredAtMs = discoveredAtMs
            )
        }

        fun estimateTxtBytes(txt: Map<String, String>): Int {
            var total = 0
            for ((k, v) in txt) {
                // DNS-SD TXT entry wire cost: 1 length byte + key + '=' + value
                total += 1 + k.toByteArray(StandardCharsets.UTF_8).size + 1 + v.toByteArray(StandardCharsets.UTF_8).size
            }
            return total
        }

        private fun parseOccupancy(raw: String?): Pair<Int, Int> {
            val parts = raw?.trim()?.split('/') ?: return 1 to PacketProtocol.MAX_ROOM_PEERS
            if (parts.size != 2) return 1 to PacketProtocol.MAX_ROOM_PEERS
            val max = parts[1].toIntOrNull()?.coerceIn(1, PacketProtocol.MAX_ROOM_PEERS)
                ?: PacketProtocol.MAX_ROOM_PEERS
            val count = parts[0].toIntOrNull()?.coerceIn(1, max) ?: 1
            return count to max
        }
    }

    /**
     * Thread-safe, deduplicating radar store with automatic 8-second stale entry expiry.
     * Merges discoveries of the same Host across NSD, UDP Beacon, and Wi-Fi Direct DNS-SD.
     */
    class RoomRadarStore(
        private val staleTimeoutMs: Long = STALE_ROOM_EXPIRY_MS,
        private val monoClock: MonoClock = MonoClock { System.currentTimeMillis() }
    ) {
        private val lock = Any()
        private val entriesByDedupKey = LinkedHashMap<String, NearbyRoomInfo>()
        private val _rooms = MutableStateFlow<List<NearbyRoomInfo>>(emptyList())
        val rooms: StateFlow<List<NearbyRoomInfo>> = _rooms.asStateFlow()

        fun upsert(incoming: NearbyRoomInfo) {
            synchronized(lock) {
                val now = if (incoming.discoveredAtMs > 0L) incoming.discoveredAtMs else monoClock.nowMs()
                val stamped = incoming.copy(discoveredAtMs = now)
                val key = dedupKey(stamped)
                val existing = entriesByDedupKey[key]
                entriesByDedupKey[key] = if (existing == null) stamped else mergeRooms(existing, stamped)
                publishLocked()
            }
        }

        fun removeById(id: String) {
            synchronized(lock) {
                val removed = entriesByDedupKey.entries.removeIf { it.value.id == id }
                if (removed) publishLocked()
            }
        }

        fun pruneExpired(nowMs: Long = monoClock.nowMs()): Int {
            synchronized(lock) {
                var removedCount = 0
                val iter = entriesByDedupKey.entries.iterator()
                while (iter.hasNext()) {
                    val entry = iter.next().value
                    if (nowMs - entry.discoveredAtMs >= staleTimeoutMs) {
                        iter.remove()
                        removedCount++
                    }
                }
                if (removedCount > 0) {
                    publishLocked()
                }
                return removedCount
            }
        }

        fun clear() {
            synchronized(lock) {
                if (entriesByDedupKey.isNotEmpty()) {
                    entriesByDedupKey.clear()
                    _rooms.value = emptyList()
                }
            }
        }

        private fun dedupKey(room: NearbyRoomInfo): String {
            val pinHash = room.pinHashHex.trim().uppercase(Locale.US)
            val host = room.hostName.trim().lowercase(Locale.US)
            if (pinHash.isNotEmpty() && host.isNotEmpty()) {
                return "pin:$pinHash|host:$host"
            }
            if (room.roomPin.isNotBlank() && host.isNotEmpty()) {
                return "rawpin:${room.roomPin}|host:$host"
            }
            return room.id
        }

        private fun mergeRooms(existing: NearbyRoomInfo, incoming: NearbyRoomInfo): NearbyRoomInfo {
            val preferredTransport = when {
                existing.transport == TransportId.LAN_UDP || incoming.transport == TransportId.LAN_UDP ->
                    TransportId.LAN_UDP
                else -> incoming.transport
            }
            val lanIp = incoming.lanIp.ifBlank { existing.lanIp }
            val lanPort = if (incoming.lanIp.isNotBlank()) incoming.lanPort else existing.lanPort
            val p2pSsid = incoming.p2pSsid.ifBlank { existing.p2pSsid }
            val p2pSalt = incoming.p2pSalt.ifBlank { existing.p2pSalt }
            val p2pMac = incoming.p2pDeviceAddress.ifBlank { existing.p2pDeviceAddress }
            return existing.copy(
                id = if (preferredTransport == TransportId.LAN_UDP && lanIp.isNotBlank()) {
                    "lan:$lanIp:$lanPort"
                } else {
                    incoming.id.ifBlank { existing.id }
                },
                roomName = incoming.roomName.ifBlank { existing.roomName },
                hostName = incoming.hostName.ifBlank { existing.hostName },
                roomPin = incoming.roomPin.ifBlank { existing.roomPin },
                pinHashHex = incoming.pinHashHex.ifBlank { existing.pinHashHex },
                peerCount = incoming.peerCount,
                maxPeers = incoming.maxPeers,
                transport = preferredTransport,
                lanIp = lanIp,
                lanPort = lanPort,
                p2pSsid = p2pSsid,
                p2pSalt = p2pSalt,
                p2pDeviceAddress = p2pMac,
                discoveredAtMs = maxOf(existing.discoveredAtMs, incoming.discoveredAtMs)
            )
        }

        private fun publishLocked() {
            _rooms.value = entriesByDedupKey.values.sortedWith(
                compareBy<NearbyRoomInfo>(
                    { it.isFull },
                    { if (it.transport == TransportId.LAN_UDP) 0 else 1 },
                    { -it.discoveredAtMs },
                    { it.roomName.lowercase(Locale.US) },
                    { it.hostName.lowercase(Locale.US) }
                )
            )
        }
    }

    companion object {
        private const val TAG = "NearbyRoomDiscovery"

        const val NSD_SERVICE_TYPE: String = "_motohertz._udp."
        const val P2P_DNS_SD_SERVICE_TYPE: String = "_motohertz._udp"
        const val BEACON_UDP_PORT: Int = 45680
        const val STALE_ROOM_EXPIRY_MS: Long = 8_000L
        const val DEFAULT_SCAN_WINDOW_MS: Long = 12_000L
        const val MIN_SCAN_WINDOW_MS: Long = 200L
        const val MAX_SCAN_WINDOW_MS: Long = 15_000L

        private const val BEACON_RX_TIMEOUT_MS: Int = 400
        private const val LIMITED_BROADCAST_IP: String = "255.255.255.255"
        private val PROBE_SCHEDULE_MS = longArrayOf(0L, 500L, 1_500L, 4_500L, 7_500L, 10_500L)

        fun matchesPin(room: NearbyRoomInfo, pin: String): Boolean {
            val normalized = PacketProtocol.normalizePin(pin)
            if (room.roomPin.isNotBlank()) {
                return PacketProtocol.normalizePin(room.roomPin) == normalized
            }
            if (room.pinHashHex.isBlank()) return true
            return room.pinHashHex.equals(PacketProtocol.pinToShortVerifierHex(normalized), ignoreCase = true)
        }

        /**
         * Builds [TransportHints] for joining a radar-discovered room using the user-entered [pin].
         * Derives the exact API 29+ Wi-Fi Direct WPA2 passphrase locally when `p2pSalt` is present
         * so both LAN and Wi-Fi Direct radar joins stay 100% silent with zero OS popups.
         */
        fun buildHintsForRoom(room: NearbyRoomInfo, pin: String): TransportHints {
            val derivedPass = if (room.p2pSsid.isNotBlank() && room.p2pSalt.isNotBlank()) {
                QrPayloadCodec.deriveP2pPassphrase(pin, room.p2pSalt)
            } else {
                ""
            }
            return TransportHints(
                roomName = room.roomName,
                hostName = room.hostName,
                p2pSsid = room.p2pSsid,
                p2pPassphrase = derivedPass,
                lanHostIp = room.lanIp,
                lanPort = room.lanPort
            )
        }
    }
}
