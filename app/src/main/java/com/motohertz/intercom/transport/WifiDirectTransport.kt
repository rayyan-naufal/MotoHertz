package com.motohertz.intercom.transport

import android.Manifest
import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pDevice
import android.net.wifi.p2p.WifiP2pInfo
import android.net.wifi.p2p.WifiP2pManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.core.content.ContextCompat
import com.motohertz.intercom.core.PacketProtocol
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Offline Wi-Fi Direct (P2P) transport carrying [PacketProtocol] datagrams over UDP.
 *
 * Keeps Bluetooth 100% free for TWS earbuds while delivering low-latency rider-pillion voice.
 */
class WifiDirectTransport(
    context: Context
) : Transport {

    private val appContext: Context = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val wifiP2pManager: WifiP2pManager? =
        appContext.getSystemService(Context.WIFI_P2P_SERVICE) as? WifiP2pManager

    override val id: TransportId = TransportId.WIFI_DIRECT

    @Volatile
    override var state: TransportState = TransportState.STOPPED
        private set

    private val running = AtomicBoolean(false)
    private var role: TransportRole = TransportRole.HOST
    private var expectedSessionTag: Int = 0
    private var listener: TransportListener? = null

    private var channel: WifiP2pManager.Channel? = null
    private var receiverRegistered: Boolean = false
    private var connectAttemptInFlight: Boolean = false
    private var lastConnectAttemptMs: Long = 0L

    @Volatile
    private var udpSocket: DatagramSocket? = null
    private var rxThread: Thread? = null

    @Volatile
    private var peerAddress: InetAddress? = null

    @Volatile
    private var peerPort: Int = UDP_PORT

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
                        updateState(TransportState.ERROR, "Wi-Fi is disabled")
                    }
                }

                WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION -> {
                    if (role == TransportRole.CLIENT && peerAddress == null) {
                        requestPeersAndConnect()
                    }
                }

                WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION -> {
                    requestConnectionInfo()
                }
            }
        }
    }

    private val retryDiscoveryRunnable = Runnable {
        if (running.get() && role == TransportRole.CLIENT && peerAddress == null) {
            startPeerDiscovery()
        }
    }

    override fun start(role: TransportRole, pin: String, listener: TransportListener) {
        if (running.get()) stop()

        val manager = wifiP2pManager
        if (manager == null) {
            this.listener = listener
            updateState(TransportState.ERROR, "Wi-Fi Direct unsupported on this device")
            return
        }

        if (!hasWifiDirectPermission()) {
            this.listener = listener
            updateState(TransportState.ERROR, "Nearby Wi-Fi permission required")
            return
        }

        this.role = role
        this.expectedSessionTag = PacketProtocol.pinToSessionTag(pin)
        this.listener = listener
        this.peerAddress = null
        this.peerPort = UDP_PORT
        this.connectAttemptInFlight = false
        running.set(true)

        updateState(TransportState.STARTING, "Initializing Wi-Fi Direct")

        val ch = manager.initialize(appContext, Looper.getMainLooper()) {
            if (running.get()) {
                updateState(TransportState.ERROR, "Wi-Fi Direct channel lost")
            }
        }
        channel = ch

        val filter = IntentFilter().apply {
            addAction(WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION)
            addAction(WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION)
            addAction(WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION)
        }
        ContextCompat.registerReceiver(appContext, p2pReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        receiverRegistered = true

        if (!openUdpSocket()) {
            val cb = this.listener
            stop()
            state = TransportState.ERROR
            cb?.onTransportStateChanged(id, TransportState.ERROR, "Failed to bind UDP port $UDP_PORT")
            return
        }

        // Check if a P2P group is already active, then start host/client flow
        requestConnectionInfo()
        if (role == TransportRole.HOST) {
            createHostGroup()
        } else {
            startPeerDiscovery()
        }
    }

    override fun send(packet: PacketProtocol.Packet): Boolean {
        val sock = udpSocket ?: return false
        val addr = peerAddress ?: return false
        if (!running.get() || sock.isClosed) return false

        return runCatching {
            val bytes = PacketProtocol.encode(packet)
            val dp = DatagramPacket(bytes, bytes.size, addr, peerPort)
            sock.send(dp)
            true
        }.onFailure {
            Log.w(TAG, "UDP send failed: ${it.message}")
        }.getOrDefault(false)
    }

    override fun stop() {
        val wasRunning = running.getAndSet(false)
        mainHandler.removeCallbacks(retryDiscoveryRunnable)

        val sock = udpSocket
        udpSocket = null
        runCatching { sock?.close() }
        runCatching { rxThread?.join(400) }
        rxThread = null

        peerAddress = null
        connectAttemptInFlight = false

        if (receiverRegistered) {
            receiverRegistered = false
            runCatching { appContext.unregisterReceiver(p2pReceiver) }
        }

        val manager = wifiP2pManager
        val ch = channel
        channel = null

        if (wasRunning && manager != null && ch != null) {
            runCatching { manager.stopPeerDiscovery(ch, null) }
            runCatching { manager.cancelConnect(ch, null) }
            runCatching { manager.removeGroup(ch, null) }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                runCatching { ch.close() }
            }
        }

        updateState(TransportState.STOPPED, "")
        listener = null
    }

    private fun hasWifiDirectPermission(): Boolean {
        val perm = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            Manifest.permission.NEARBY_WIFI_DEVICES
        } else {
            Manifest.permission.ACCESS_FINE_LOCATION
        }
        return ContextCompat.checkSelfPermission(appContext, perm) == PackageManager.PERMISSION_GRANTED
    }

    @SuppressLint("MissingPermission")
    private fun createHostGroup() {
        val manager = wifiP2pManager ?: return
        val ch = channel ?: return
        if (!hasWifiDirectPermission()) return

        updateState(TransportState.SEARCHING, "Creating Wi-Fi Direct group")
        manager.createGroup(ch, object : WifiP2pManager.ActionListener {
            override fun onSuccess() {
                if (!running.get()) return
                updateState(TransportState.SEARCHING, "Group open — waiting for peer")
                requestConnectionInfo()
            }

            override fun onFailure(reason: Int) {
                if (!running.get()) return
                // Reason 2 (BUSY) often means a group already exists; inspect connection info
                if (reason == WifiP2pManager.BUSY) {
                    requestConnectionInfo()
                } else {
                    updateState(TransportState.ERROR, "createGroup failed (code $reason)")
                }
            }
        })
    }

    @SuppressLint("MissingPermission")
    private fun startPeerDiscovery() {
        val manager = wifiP2pManager ?: return
        val ch = channel ?: return
        if (!running.get() || !hasWifiDirectPermission()) return

        updateState(TransportState.SEARCHING, "Scanning Wi-Fi Direct peers")
        manager.discoverPeers(ch, object : WifiP2pManager.ActionListener {
            override fun onSuccess() {
                if (running.get()) {
                    mainHandler.removeCallbacks(retryDiscoveryRunnable)
                    mainHandler.postDelayed(retryDiscoveryRunnable, DISCOVERY_RETRY_MS)
                }
            }

            override fun onFailure(reason: Int) {
                if (!running.get()) return
                Log.w(TAG, "discoverPeers failed: reason=$reason")
                mainHandler.removeCallbacks(retryDiscoveryRunnable)
                mainHandler.postDelayed(retryDiscoveryRunnable, DISCOVERY_RETRY_MS)
            }
        })
    }

    @SuppressLint("MissingPermission")
    private fun requestPeersAndConnect() {
        val manager = wifiP2pManager ?: return
        val ch = channel ?: return
        if (!running.get() || !hasWifiDirectPermission()) return

        manager.requestPeers(ch) { peerList ->
            if (!running.get() || peerAddress != null || connectAttemptInFlight) return@requestPeers
            val now = System.currentTimeMillis()
            if (now - lastConnectAttemptMs < CONNECT_COOLDOWN_MS) return@requestPeers

            val devices = peerList.deviceList
            if (devices.isEmpty()) return@requestPeers

            // If a peer is already connected or invitation is pending, don't spam connect()
            if (devices.any { it.status == WifiP2pDevice.CONNECTED }) {
                requestConnectionInfo()
                return@requestPeers
            }
            if (devices.any { it.status == WifiP2pDevice.INVITED }) {
                return@requestPeers
            }

            // Prefer available devices already acting as Group Owner, else first available peer
            val target: WifiP2pDevice = devices.firstOrNull {
                it.isGroupOwner && it.status == WifiP2pDevice.AVAILABLE
            } ?: devices.firstOrNull { it.status == WifiP2pDevice.AVAILABLE }
                ?: return@requestPeers

            connectToPeer(target)
        }
    }

    @SuppressLint("MissingPermission")
    private fun connectToPeer(device: WifiP2pDevice) {
        val manager = wifiP2pManager ?: return
        val ch = channel ?: return
        if (!running.get() || !hasWifiDirectPermission()) return

        connectAttemptInFlight = true
        lastConnectAttemptMs = System.currentTimeMillis()
        updateState(TransportState.CONNECTING, "Connecting to ${device.deviceName}")

        val config = WifiP2pConfig().apply {
            deviceAddress = device.deviceAddress
            groupOwnerIntent = 0 // Let Host stay Group Owner
        }

        manager.connect(ch, config, object : WifiP2pManager.ActionListener {
            override fun onSuccess() {
                connectAttemptInFlight = false
            }

            override fun onFailure(reason: Int) {
                connectAttemptInFlight = false
                if (running.get()) {
                    Log.w(TAG, "Wi-Fi Direct connect failed: reason=$reason")
                    updateState(TransportState.SEARCHING, "Retrying peer discovery")
                }
            }
        })
    }

    private fun requestConnectionInfo() {
        val manager = wifiP2pManager ?: return
        val ch = channel ?: return
        if (!running.get()) return

        manager.requestConnectionInfo(ch) { info: WifiP2pInfo? ->
            if (!running.get() || info == null) return@requestConnectionInfo
            if (info.groupFormed) {
                if (!info.isGroupOwner && info.groupOwnerAddress != null) {
                    peerAddress = info.groupOwnerAddress
                    peerPort = UDP_PORT
                    mainHandler.removeCallbacks(retryDiscoveryRunnable)
                    updateState(
                        TransportState.CONNECTED,
                        "Linked to ${info.groupOwnerAddress.hostAddress}"
                    )
                } else if (info.isGroupOwner) {
                    // Host waits for client's first PIN-verified UDP packet to learn client IP
                    if (peerAddress != null) {
                        updateState(TransportState.CONNECTED, "Peer connected")
                    } else {
                        updateState(TransportState.SEARCHING, "Host ready — waiting for peer")
                    }
                }
            } else {
                peerAddress = null
                if (role == TransportRole.CLIENT) {
                    updateState(TransportState.SEARCHING, "Waiting for Wi-Fi Direct group")
                } else if (state == TransportState.CONNECTED) {
                    updateState(TransportState.SEARCHING, "Group lost — recreating")
                    createHostGroup()
                }
            }
        }
    }

    private fun openUdpSocket(): Boolean {
        return runCatching {
            val sock = DatagramSocket(null).apply {
                reuseAddress = true
                soTimeout = SOCKET_TIMEOUT_MS
                bind(InetSocketAddress(UDP_PORT))
            }
            udpSocket = sock
            rxThread = Thread({ udpReceiveLoop(sock) }, "MotoHertz-WifiUdpRX").apply { start() }
            true
        }.onFailure {
            Log.e(TAG, "Failed to open UDP socket", it)
        }.getOrDefault(false)
    }

    private fun udpReceiveLoop(sock: DatagramSocket) {
        val buf = ByteArray(PacketProtocol.MAX_PACKET_SIZE + 64)
        val dp = DatagramPacket(buf, buf.size)

        while (running.get() && !sock.isClosed) {
            try {
                dp.length = buf.size
                sock.receive(dp)
                val packet = PacketProtocol.decode(buf, dp.length) ?: continue

                // Bind/refresh peer IP on Host ONLY from PIN-authenticated liveness control packets (never BYE)
                if (isPeerBindPacketMatchingPin(packet)) {
                    val prev = peerAddress
                    peerAddress = dp.address
                    peerPort = dp.port
                    if (prev == null && state != TransportState.CONNECTED) {
                        updateState(TransportState.CONNECTED, "Peer ${dp.address.hostAddress}")
                    }
                }

                // Ignore packets from unknown source addresses until peer is bound
                val boundAddr = peerAddress
                if (boundAddr == null || dp.address != boundAddr) continue

                listener?.onPacketReceived(id, packet)

                if (packet.type == PacketProtocol.TYPE_BYE &&
                    PacketProtocol.parseByeSessionTag(packet.payload) == expectedSessionTag &&
                    role == TransportRole.HOST
                ) {
                    peerAddress = null
                    updateState(TransportState.SEARCHING, "Peer left — waiting for peer")
                }
            } catch (_: SocketTimeoutException) {
                // Periodic wakeup to check running flag
            } catch (t: Throwable) {
                if (running.get()) {
                    Log.w(TAG, "UDP receive error: ${t.message}")
                }
            }
        }
    }

    private fun isPeerBindPacketMatchingPin(packet: PacketProtocol.Packet): Boolean {
        return when (packet.type) {
            PacketProtocol.TYPE_HEARTBEAT -> {
                PacketProtocol.parseHeartbeatPayload(packet.payload)?.sessionTag == expectedSessionTag
            }

            PacketProtocol.TYPE_PING, PacketProtocol.TYPE_PONG -> {
                PacketProtocol.parsePingPayload(packet.payload)?.sessionTag == expectedSessionTag
            }

            else -> false
        }
    }

    private fun updateState(newState: TransportState, detail: String) {
        state = newState
        listener?.onTransportStateChanged(id, newState, detail)
    }

    companion object {
        private const val TAG = "WifiDirectTransport"
        const val UDP_PORT: Int = 45678
        private const val SOCKET_TIMEOUT_MS: Int = 500
        private const val DISCOVERY_RETRY_MS: Long = 8_000L
        private const val CONNECT_COOLDOWN_MS: Long = 5_000L
    }
}
