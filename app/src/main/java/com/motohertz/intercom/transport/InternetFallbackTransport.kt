package com.motohertz.intercom.transport

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import android.util.Log
import com.motohertz.intercom.core.PacketProtocol
import com.motohertz.intercom.domain.DiagnosticCode
import com.motohertz.intercom.domain.DiagnosticEvent
import com.motohertz.intercom.domain.DiagnosticSeverity
import com.motohertz.intercom.domain.QuickFixAction
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.URI
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/**
 * Pure-Kotlin, zero-native-bloat Internet Fallback Transport (`TransportId.INTERNET_RELAY`).
 *
 * Supports two pluggable [InternetRelayAdapter] backends selected automatically by URL scheme:
 * - **`udp://host:port` ([UdpRelayAdapter], primary):** Prepends an 8-byte `"MR"` + 4B roomHash
 *   + 2B peerId envelope over a `DatagramSocket` bound explicitly to a validated
 *   `NET_CAPABILITY_INTERNET` [Network], with piggybacked 25-second CGNAT keepalive.
 * - **`wss://host/path` ([WssRelayAdapter], fallback):** Pure-JDK `SSLSocket` RFC 6455 binary
 *   WebSocket frames (`TCP_NODELAY`, 8 KB `SO_SNDBUF`, masked client frames, ping/pong keepalive)
 *   for strict carrier NAT / enterprise firewalls.
 *
 * When the relay URL is empty/unconfigured, transitions cleanly to [TransportState.UNCONFIGURED]
 * with a clear diagnostic and [QuickFixAction.CONFIGURE_INTERNET_RELAY] — never crashes or loops.
 */
class InternetFallbackTransport(
    context: Context? = null,
    private val relayUrlProvider: () -> String = { "" },
    private val roomCodeProvider: () -> String = { "" },
    private val adapterFactory: (String) -> InternetRelayAdapter? = ::createDefaultAdapter,
    private val internetNetworkProvider: (() -> Network?)? = null,
    private val clock: () -> Long = DEFAULT_CLOCK,
    private val keepaliveIntervalMs: Long = DEFAULT_KEEPALIVE_INTERVAL_MS,
    private val keepaliveIdleThresholdMs: Long = DEFAULT_KEEPALIVE_IDLE_THRESHOLD_MS
) : IntercomTransport {

    private val isDefaultClock: Boolean = (clock === DEFAULT_CLOCK)
    private fun nowMs(): Long = if (isDefaultClock) System.currentTimeMillis() else clock()

    private val appContext: Context? = context?.applicationContext

    override val id: TransportId = TransportId.INTERNET_RELAY

    @Volatile
    override var state: TransportState = TransportState.STOPPED
        private set

    private val running = AtomicBoolean(false)
    private val lifecycleLock = Any()

    @Volatile
    private var legacyListener: TransportListener? = null

    @Volatile
    private var intercomListener: IntercomTransportListener? = null

    @Volatile
    private var activeAdapter: InternetRelayAdapter? = null

    @Volatile
    private var connectingAdapter: InternetRelayAdapter? = null

    @Volatile
    private var lastTxMs: Long = 0L

    @Volatile
    private var workerThread: Thread? = null

    @Volatile
    private var keepaliveFuture: ScheduledFuture<*>? = null

    @Volatile
    private var keepaliveExecutor: ScheduledExecutorService? = null

    private fun ensureKeepaliveExecutor(): ScheduledExecutorService = synchronized(lifecycleLock) {
        val existing = keepaliveExecutor
        if (existing != null && !existing.isShutdown) return existing
        Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "MotoHertz-InetKA").apply { isDaemon = true }
        }.also { keepaliveExecutor = it }
    }

    private val txEncodeScratch = ThreadLocal.withInitial {
        ByteArray(PacketProtocol.MAX_PACKET_SIZE)
    }

    override fun isPreconditionMet(): Boolean {
        val url = relayUrlProvider().trim()
        if (url.isEmpty()) return false
        val uri = parseRelayUri(url) ?: return false
        if (adapterFactory(uri.scheme.lowercase()) == null) return false
        if (appContext != null && internetNetworkProvider == null) {
            return resolveValidatedInternetNetwork(appContext) != null
        }
        return true
    }

    override fun start(role: TransportRole, pin: String, listener: TransportListener) {
        val cfg = TransportStartConfig(
            role = role,
            pin = PacketProtocol.normalizePin(pin),
            hints = TransportHints(
                internetRelayUrl = relayUrlProvider().trim(),
                internetRoomCode = roomCodeProvider().trim()
            )
        )
        startInternal(cfg, listener, listener as? IntercomTransportListener)
    }

    override fun start(config: TransportStartConfig, listener: IntercomTransportListener) {
        startInternal(config, listener, listener)
    }

    private fun startInternal(
        config: TransportStartConfig,
        listener: TransportListener,
        v2Listener: IntercomTransportListener?
    ) {
        if (running.get()) stop()

        synchronized(lifecycleLock) {
            this.legacyListener = listener
            this.intercomListener = v2Listener

            val rawUrl = config.hints.internetRelayUrl.trim()
                .ifBlank { relayUrlProvider().trim() }

            if (rawUrl.isEmpty()) {
                emitDiagnostic(
                    severity = DiagnosticSeverity.INFO,
                    code = DiagnosticCode.INTERNET_RELAY_UNCONFIGURED,
                    message = "Internet fallback relay server is not configured",
                    quickFix = QuickFixAction.CONFIGURE_INTERNET_RELAY
                )
                updateState(TransportState.UNCONFIGURED, "Relay server not configured")
                return
            }

            val uri = parseRelayUri(rawUrl)
            val adapter = uri?.let { adapterFactory(it.scheme.lowercase()) }
            if (uri == null || adapter == null) {
                emitDiagnostic(
                    severity = DiagnosticSeverity.WARNING,
                    code = DiagnosticCode.INTERNET_RELAY_UNCONFIGURED,
                    message = "Invalid Internet relay URL (expected udp:// or wss://)",
                    quickFix = QuickFixAction.CONFIGURE_INTERNET_RELAY
                )
                updateState(TransportState.UNCONFIGURED, "Invalid relay server URL")
                return
            }

            val normPin = PacketProtocol.normalizePin(config.pin)
            val roomCode = config.hints.internetRoomCode.trim()
                .ifBlank { roomCodeProvider().trim() }
                .ifBlank { "MH$normPin" }
                .uppercase()
            val sessionTag = PacketProtocol.pinToSessionTag(normPin)

            running.set(true)
            updateState(TransportState.STARTING, "Connecting to Internet relay")

            if (config.role == TransportRole.HOST) {
                intercomListener?.onQrConnectionInfoChanged(
                    QrConnectionInfo(
                        transportId = id,
                        internetRoomCode = roomCode,
                        internetRelayUrl = rawUrl
                    )
                )
            }

            val thread = Thread({
                runRelayLoop(uri, adapter, roomCode, normPin, sessionTag)
            }, "MotoHertz-InetRelay").apply {
                isDaemon = true
                start()
            }
            workerThread = thread
        }
    }

    private fun runRelayLoop(
        uri: URI,
        adapter: InternetRelayAdapter,
        roomCode: String,
        pin: String,
        sessionTag: Int
    ) {
        var backoffMs = RECONNECT_INITIAL_MS
        val roomIdentity = "$roomCode:$pin"

        while (running.get()) {
            val internetNet = resolveInternetNetwork()
            if (appContext != null && internetNetworkProvider == null && internetNet == null) {
                emitDiagnostic(
                    severity = DiagnosticSeverity.WARNING,
                    code = DiagnosticCode.INTERNET_NO_CELLULAR_OR_WIFI,
                    message = "No active mobile data or Wi-Fi internet connection for relay"
                )
                updateState(TransportState.SEARCHING, "Waiting for internet connection")
                sleepQuietly(backoffMs)
                backoffMs = minOf(backoffMs * 2, RECONNECT_MAX_MS)
                continue
            }

            updateState(TransportState.CONNECTING, "Connecting ${uri.scheme.uppercase()} relay")
            val disconnectLatch = java.util.concurrent.CountDownLatch(1)
            val disconnectReason = java.util.concurrent.atomic.AtomicReference<String>("")

            connectingAdapter = adapter
            val connected = try {
                runCatching {
                    adapter.connect(
                        serverUri = uri,
                        roomCode = roomIdentity,
                        sessionTag = sessionTag,
                        internetNetwork = internetNet,
                        onFrame = { buf, len -> dispatchIncomingFrame(buf, len) },
                        onDisconnected = { reason ->
                            disconnectReason.set(reason)
                            disconnectLatch.countDown()
                        }
                    )
                }.getOrElse {
                    Log.w(TAG, "Internet relay connect threw: ${it.message}")
                    false
                }
            } finally {
                if (connectingAdapter === adapter) connectingAdapter = null
            }

            if (!running.get()) {
                runCatching { adapter.disconnect() }
                return
            }

            if (!connected) {
                emitDiagnostic(
                    severity = DiagnosticSeverity.WARNING,
                    code = DiagnosticCode.INTERNET_RELAY_UNREACHABLE,
                    message = "Unable to reach Internet relay ${uri.host}"
                )
                updateState(TransportState.SEARCHING, "Relay unreachable; retrying")
                sleepQuietly(backoffMs)
                backoffMs = minOf(backoffMs * 2, RECONNECT_MAX_MS)
                continue
            }

            activeAdapter = adapter
            backoffMs = RECONNECT_INITIAL_MS
            lastTxMs = nowMs()
            startKeepaliveScheduler(adapter)
            updateState(TransportState.CONNECTED, "Relay ${uri.host}")

            try {
                while (running.get() && !disconnectLatch.await(500, TimeUnit.MILLISECONDS)) {
                    // Wait until adapter disconnects or stop() is invoked
                }
            } catch (_: InterruptedException) {
                // Stop requested
            } finally {
                stopKeepaliveScheduler()
                if (activeAdapter === adapter) activeAdapter = null
                runCatching { adapter.disconnect() }
            }

            if (!running.get()) return
            val reason = disconnectReason.get().ifBlank { "Relay disconnected" }
            emitDiagnostic(
                severity = DiagnosticSeverity.WARNING,
                code = DiagnosticCode.INTERNET_RELAY_UNREACHABLE,
                message = reason
            )
            updateState(TransportState.SEARCHING, "$reason; reconnecting")
            sleepQuietly(backoffMs)
            backoffMs = minOf(backoffMs * 2, RECONNECT_MAX_MS)
        }
    }

    private fun startKeepaliveScheduler(adapter: InternetRelayAdapter) {
        stopKeepaliveScheduler()
        val checkPeriodMs = minOf(keepaliveIntervalMs, 5_000L).coerceAtLeast(250L)
        keepaliveFuture = ensureKeepaliveExecutor().scheduleWithFixedDelay({
            if (!running.get() || activeAdapter !== adapter) return@scheduleWithFixedDelay
            val now = nowMs()
            // Piggybacked keepalive: only send if idle >= keepaliveIdleThresholdMs
            if (now - lastTxMs >= keepaliveIdleThresholdMs) {
                runCatching {
                    adapter.sendKeepalive()
                    lastTxMs = now
                }
            }
        }, checkPeriodMs, checkPeriodMs, TimeUnit.MILLISECONDS)
    }

    private fun stopKeepaliveScheduler() {
        keepaliveFuture?.cancel(false)
        keepaliveFuture = null
    }

    private fun dispatchIncomingFrame(buf: ByteArray, len: Int) {
        if (!running.get() || len < PacketProtocol.HEADER_SIZE) return
        val v2 = intercomListener
        if (v2 != null) {
            if (v2.onRawFrameReceived(id, RELAY_ENDPOINT_KEY, buf, 0, len)) {
                return
            }
            val pkt = PacketProtocol.decode(buf, len) ?: return
            v2.onPacketReceivedFromPeer(id, RELAY_ENDPOINT_KEY, pkt)
            return
        }
        val pkt = PacketProtocol.decode(buf, len) ?: return
        legacyListener?.onPacketReceived(id, pkt)
    }

    override fun send(packet: PacketProtocol.Packet): Boolean {
        val buf = txEncodeScratch.get() ?: ByteArray(PacketProtocol.MAX_PACKET_SIZE)
        val len = PacketProtocol.encodeInto(packet, buf)
        return broadcastRaw(buf, 0, len, urgent = packet.isUrgent, excludePeerId = null)
    }

    override fun sendToPeer(peerId: Int, packet: PacketProtocol.Packet): Boolean = send(packet)

    override fun sendToEndpoint(endpointKey: String, packet: PacketProtocol.Packet): Boolean = send(packet)

    override fun broadcast(packet: PacketProtocol.Packet, excludePeerId: Int?): Boolean = send(packet)

    override fun broadcastRaw(
        data: ByteArray,
        offset: Int,
        length: Int,
        urgent: Boolean,
        excludePeerId: Int?
    ): Boolean {
        if (!running.get()) return false
        val adapter = activeAdapter ?: return false
        val payloadBytes = if (offset == 0) {
            data
        } else {
            val scratch = txEncodeScratch.get() ?: ByteArray(PacketProtocol.MAX_PACKET_SIZE)
            System.arraycopy(data, offset, scratch, 0, length)
            scratch
        }
        val ok = runCatching { adapter.sendFrame(payloadBytes, length, urgent) }.getOrDefault(false)
        if (ok) {
            lastTxMs = nowMs()
        }
        return ok
    }

    override fun sendRawToPeer(
        peerId: Int,
        data: ByteArray,
        offset: Int,
        length: Int,
        urgent: Boolean
    ): Boolean = broadcastRaw(data, offset, length, urgent, excludePeerId = null)

    override fun stop() {
        val threadToJoin: Thread?
        synchronized(lifecycleLock) {
            running.set(false)
            stopKeepaliveScheduler()
            val pendingAdapter = connectingAdapter
            connectingAdapter = null
            val adapter = activeAdapter
            activeAdapter = null
            runCatching { pendingAdapter?.disconnect() }
            if (adapter != null && adapter !== pendingAdapter) {
                runCatching { adapter.disconnect() }
            }
            threadToJoin = workerThread
            workerThread = null
            runCatching { threadToJoin?.interrupt() }
            val exec = keepaliveExecutor
            keepaliveExecutor = null
            runCatching { exec?.shutdownNow() }
        }
        runCatching { threadToJoin?.join(500) }
        updateState(TransportState.STOPPED, "")
        legacyListener = null
        intercomListener = null
    }

    fun shutdown() {
        stop()
    }

    private fun resolveInternetNetwork(): Network? {
        internetNetworkProvider?.let { return it() }
        val ctx = appContext ?: return null
        return resolveValidatedInternetNetwork(ctx)
    }

    private fun emitDiagnostic(
        severity: DiagnosticSeverity,
        code: DiagnosticCode,
        message: String,
        quickFix: QuickFixAction? = null
    ) {
        intercomListener?.onDiagnosticEvent(
            DiagnosticEvent(
                timestampMs = nowMs(),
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
        val v2 = intercomListener
        if (v2 != null) {
            v2.onTransportStateChanged(id, newState, detail)
        } else {
            legacyListener?.onTransportStateChanged(id, newState, detail)
        }
    }

    private fun sleepQuietly(ms: Long) {
        try {
            Thread.sleep(ms)
        } catch (_: InterruptedException) {
            // Interrupted on stop()
        }
    }

    // =========================================================================
    // Adapter 1 (Primary): UdpRelayAdapter ("MR" 8-byte envelope over UDP)
    // =========================================================================

    /**
     * Pure codec for the 8-byte MotoHertz UDP Relay envelope:
     * - `[0..1]` Magic `'M'` (`0x4D`), `'R'` (`0x52`)
     * - `[2..5]` 32-bit big-endian `roomHash`
     * - `[6..7]` 16-bit unsigned big-endian `peerId`
     * - `[8..]`  Raw [PacketProtocol] v2 frame bytes (or 0 bytes for keepalive).
     */
    object UdpRelayEnvelope {
        const val MAGIC_0: Byte = 0x4D // 'M'
        const val MAGIC_1: Byte = 0x52 // 'R'
        const val HEADER_SIZE: Int = 8
        const val MAX_DATAGRAM_SIZE: Int = HEADER_SIZE + PacketProtocol.MAX_PACKET_SIZE

        data class Header(
            val roomHash: Int,
            val peerId: Int,
            val payloadLength: Int
        )

        /** Reusable mutable header for zero-allocation UDP relay RX loops. */
        class MutableHeader {
            var roomHash: Int = 0
            var peerId: Int = 0
            var payloadLength: Int = 0
        }

        fun parseHeaderInto(src: ByteArray, length: Int, out: MutableHeader): Boolean {
            if (length < HEADER_SIZE || length > src.size) return false
            if (src[0] != MAGIC_0 || src[1] != MAGIC_1) return false
            val payloadLen = length - HEADER_SIZE
            if (payloadLen > PacketProtocol.MAX_PACKET_SIZE) return false
            out.roomHash = ((src[2].toInt() and 0xFF) shl 24) or
                ((src[3].toInt() and 0xFF) shl 16) or
                ((src[4].toInt() and 0xFF) shl 8) or
                (src[5].toInt() and 0xFF)
            out.peerId = ((src[6].toInt() and 0xFF) shl 8) or (src[7].toInt() and 0xFF)
            out.payloadLength = payloadLen
            return true
        }

        fun computeRoomHash(roomIdentity: String): Int {
            val clean = roomIdentity.trim().uppercase()
            var hash = 0x811C9DC5.toInt()
            for (ch in clean) {
                hash = hash xor (ch.code and 0xFF)
                hash *= 0x01000193
            }
            return hash
        }

        fun encodeKeepaliveInto(dest: ByteArray, roomHash: Int, peerId: Int): Int {
            require(dest.size >= HEADER_SIZE) { "Buffer too small for UDP relay keepalive" }
            writeHeader(dest, roomHash, peerId)
            return HEADER_SIZE
        }

        fun encodeInto(
            dest: ByteArray,
            roomHash: Int,
            peerId: Int,
            payload: ByteArray,
            payloadOffset: Int = 0,
            payloadLength: Int = payload.size - payloadOffset
        ): Int {
            require(payloadLength in 0..PacketProtocol.MAX_PACKET_SIZE) {
                "Invalid relay payload length=$payloadLength"
            }
            require(payloadOffset >= 0 && payloadOffset + payloadLength <= payload.size) {
                "Invalid payload slice"
            }
            val total = HEADER_SIZE + payloadLength
            require(dest.size >= total) { "Destination buffer too small ($total > ${dest.size})" }
            writeHeader(dest, roomHash, peerId)
            if (payloadLength > 0) {
                System.arraycopy(payload, payloadOffset, dest, HEADER_SIZE, payloadLength)
            }
            return total
        }

        fun decodeHeader(src: ByteArray, length: Int): Header? {
            if (length < HEADER_SIZE || length > src.size) return null
            if (src[0] != MAGIC_0 || src[1] != MAGIC_1) return null
            val payloadLen = length - HEADER_SIZE
            if (payloadLen > PacketProtocol.MAX_PACKET_SIZE) return null
            val roomHash = ((src[2].toInt() and 0xFF) shl 24) or
                ((src[3].toInt() and 0xFF) shl 16) or
                ((src[4].toInt() and 0xFF) shl 8) or
                (src[5].toInt() and 0xFF)
            val peerId = ((src[6].toInt() and 0xFF) shl 8) or (src[7].toInt() and 0xFF)
            return Header(roomHash = roomHash, peerId = peerId, payloadLength = payloadLen)
        }

        private fun writeHeader(dest: ByteArray, roomHash: Int, peerId: Int) {
            dest[0] = MAGIC_0
            dest[1] = MAGIC_1
            dest[2] = (roomHash ushr 24).toByte()
            dest[3] = (roomHash ushr 16).toByte()
            dest[4] = (roomHash ushr 8).toByte()
            dest[5] = (roomHash and 0xFF).toByte()
            dest[6] = ((peerId ushr 8) and 0xFF).toByte()
            dest[7] = (peerId and 0xFF).toByte()
        }
    }

    class UdpRelayAdapter : InternetRelayAdapter {
        override val scheme: String = "udp"

        private val active = AtomicBoolean(false)
        private val sendLock = Any()

        @Volatile
        private var socket: DatagramSocket? = null

        @Volatile
        private var remoteAddress: InetSocketAddress? = null

        @Volatile
        private var roomHash: Int = 0

        @Volatile
        private var lastPeerId: Int = PacketProtocol.SENDER_UNASSIGNED

        @Volatile
        private var rxThread: Thread? = null

        private val txBuf = ByteArray(UdpRelayEnvelope.MAX_DATAGRAM_SIZE)
        private val txPacket = DatagramPacket(txBuf, 0)

        override fun connect(
            serverUri: URI,
            roomCode: String,
            sessionTag: Int,
            internetNetwork: Network?,
            onFrame: (buffer: ByteArray, length: Int) -> Unit,
            onDisconnected: (reason: String) -> Unit
        ): Boolean {
            disconnect()
            val host = serverUri.host ?: return false
            val port = if (serverUri.port in 1..65535) serverUri.port else DEFAULT_UDP_RELAY_PORT
            val resolvedHost = runCatching {
                internetNetwork?.getByName(host) ?: InetAddress.getByName(host)
            }.getOrNull() ?: return false

            val sock = DatagramSocket(null).apply {
                reuseAddress = true
                soTimeout = SOCKET_SO_TIMEOUT_MS
                runCatching { trafficClass = 0xB8 } // DSCP EF low-latency VoIP
                runCatching {
                    sendBufferSize = 32 * 1024
                    receiveBufferSize = 64 * 1024
                }
            }
            try {
                sock.bind(InetSocketAddress(0))
                internetNetwork?.let { net ->
                    net.bindSocket(sock)
                }
            } catch (t: Throwable) {
                runCatching { sock.close() }
                Log.w(TAG, "UDP relay socket bind failed: ${t.message}")
                return false
            }

            this.socket = sock
            this.remoteAddress = InetSocketAddress(resolvedHost, port)
            this.roomHash = UdpRelayEnvelope.computeRoomHash(roomCode)
            this.lastPeerId = PacketProtocol.SENDER_UNASSIGNED
            this.active.set(true)

            // Punch CGNAT immediately on connect
            sendKeepalive()

            val reader = Thread({
                runRxLoop(sock, onFrame, onDisconnected)
            }, "MotoHertz-InetUdpRx").apply {
                isDaemon = true
                start()
            }
            rxThread = reader
            return true
        }

        override fun sendFrame(data: ByteArray, length: Int, urgent: Boolean): Boolean {
            if (!active.get()) return false
            val sock = socket ?: return false
            val destAddr = remoteAddress ?: return false
            if (length <= 0 || length > PacketProtocol.MAX_PACKET_SIZE || length > data.size) return false

            if (length >= PacketProtocol.HEADER_SIZE) {
                val pktSender = ((data[4].toInt() and 0xFF) shl 8) or (data[5].toInt() and 0xFF)
                if (pktSender != PacketProtocol.SENDER_UNASSIGNED) {
                    lastPeerId = pktSender
                }
            }

            return synchronized(sendLock) {
                runCatching {
                    val total = UdpRelayEnvelope.encodeInto(
                        dest = txBuf,
                        roomHash = roomHash,
                        peerId = lastPeerId,
                        payload = data,
                        payloadOffset = 0,
                        payloadLength = length
                    )
                    txPacket.setData(txBuf, 0, total)
                    txPacket.socketAddress = destAddr
                    sock.send(txPacket)
                    true
                }.getOrDefault(false)
            }
        }

        override fun sendKeepalive() {
            if (!active.get()) return
            val sock = socket ?: return
            val destAddr = remoteAddress ?: return
            synchronized(sendLock) {
                runCatching {
                    val total = UdpRelayEnvelope.encodeKeepaliveInto(txBuf, roomHash, lastPeerId)
                    txPacket.setData(txBuf, 0, total)
                    txPacket.socketAddress = destAddr
                    sock.send(txPacket)
                }
            }
        }

        override fun disconnect() {
            active.set(false)
            val s = socket
            socket = null
            remoteAddress = null
            runCatching { s?.close() }
            val t = rxThread
            rxThread = null
            runCatching { t?.interrupt() }
            if (t != null && t !== Thread.currentThread()) {
                runCatching { t.join(300) }
            }
        }

        private fun runRxLoop(
            sock: DatagramSocket,
            onFrame: (ByteArray, Int) -> Unit,
            onDisconnected: (String) -> Unit
        ) {
            val rawBuf = ByteArray(UdpRelayEnvelope.MAX_DATAGRAM_SIZE)
            val payloadBuf = ByteArray(PacketProtocol.MAX_PACKET_SIZE)
            val dp = DatagramPacket(rawBuf, rawBuf.size)
            val hdr = UdpRelayEnvelope.MutableHeader()
            try {
                while (active.get() && !sock.isClosed) {
                    try {
                        dp.length = rawBuf.size
                        sock.receive(dp)
                        if (!UdpRelayEnvelope.parseHeaderInto(rawBuf, dp.length, hdr)) continue
                        if (hdr.roomHash != roomHash) continue
                        if (hdr.payloadLength == 0) continue // Keepalive ACK
                        System.arraycopy(rawBuf, UdpRelayEnvelope.HEADER_SIZE, payloadBuf, 0, hdr.payloadLength)
                        onFrame(payloadBuf, hdr.payloadLength)
                    } catch (_: SocketTimeoutException) {
                        // Periodic wakeup to observe active flag
                    }
                }
            } catch (t: Throwable) {
                if (active.get()) {
                    onDisconnected("UDP relay error: ${t.message}")
                }
            }
        }
    }

    // =========================================================================
    // Adapter 2 (Fallback): WssRelayAdapter (Pure-JDK RFC 6455 Binary WebSocket)
    // =========================================================================

    /**
     * Pure-Kotlin RFC 6455 binary WebSocket frame codec (zero external dependencies).
     */
    object Rfc6455Codec {
        const val OPCODE_CONTINUATION: Int = 0x0
        const val OPCODE_TEXT: Int = 0x1
        const val OPCODE_BINARY: Int = 0x2
        const val OPCODE_CLOSE: Int = 0x8
        const val OPCODE_PING: Int = 0x9
        const val OPCODE_PONG: Int = 0xA

        private const val WS_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"

        data class DecodedFrame(
            val fin: Boolean,
            val opcode: Int,
            val payloadLength: Int
        )

        fun computeAcceptKey(secWebSocketKey: String): String {
            val sha1 = MessageDigest.getInstance("SHA-1")
                .digest((secWebSocketKey.trim() + WS_GUID).toByteArray(StandardCharsets.US_ASCII))
            return Base64.getEncoder().encodeToString(sha1)
        }

        fun generateClientKey(random: SecureRandom = SecureRandom()): String {
            val nonce = ByteArray(16)
            random.nextBytes(nonce)
            return Base64.getEncoder().encodeToString(nonce)
        }

        /**
         * Encodes a single FIN RFC 6455 frame directly into [dest] at [destOffset].
         * Client-to-server frames MUST set [masked] = true per RFC 6455 Section 5.1.
         */
        fun encodeFrameInto(
            opcode: Int,
            payload: ByteArray,
            payloadOffset: Int = 0,
            payloadLength: Int = payload.size - payloadOffset,
            masked: Boolean = true,
            maskKey: ByteArray? = null,
            dest: ByteArray,
            destOffset: Int = 0
        ): Int {
            require(payloadLength >= 0 && payloadOffset >= 0 && payloadOffset + payloadLength <= payload.size) {
                "Invalid WebSocket payload slice"
            }
            val headerLen = 2 + when {
                payloadLength <= 125 -> 0
                payloadLength <= 65535 -> 2
                else -> 8
            } + if (masked) 4 else 0

            require(destOffset >= 0 && destOffset + headerLen + payloadLength <= dest.size) {
                "Destination buffer too small for WebSocket frame"
            }

            var pos = destOffset
            dest[pos++] = (0x80 or (opcode and 0x0F)).toByte() // FIN=1

            val maskBit = if (masked) 0x80 else 0x00
            when {
                payloadLength <= 125 -> {
                    dest[pos++] = (maskBit or payloadLength).toByte()
                }
                payloadLength <= 65535 -> {
                    dest[pos++] = (maskBit or 126).toByte()
                    dest[pos++] = ((payloadLength ushr 8) and 0xFF).toByte()
                    dest[pos++] = (payloadLength and 0xFF).toByte()
                }
                else -> {
                    dest[pos++] = (maskBit or 127).toByte()
                    val lenLong = payloadLength.toLong()
                    for (shift in 56 downTo 0 step 8) {
                        dest[pos++] = ((lenLong ushr shift) and 0xFFL).toByte()
                    }
                }
            }

            if (masked) {
                val m0: Byte
                val m1: Byte
                val m2: Byte
                val m3: Byte
                if (maskKey != null && maskKey.size >= 4) {
                    m0 = maskKey[0]; m1 = maskKey[1]; m2 = maskKey[2]; m3 = maskKey[3]
                } else {
                    m0 = 0x37; m1 = 0xFA.toByte(); m2 = 0x21; m3 = 0x3D
                }
                dest[pos++] = m0
                dest[pos++] = m1
                dest[pos++] = m2
                dest[pos++] = m3
                val mask0 = m0.toInt()
                val mask1 = m1.toInt()
                val mask2 = m2.toInt()
                val mask3 = m3.toInt()
                for (i in 0 until payloadLength) {
                    val m = when (i and 3) {
                        0 -> mask0
                        1 -> mask1
                        2 -> mask2
                        else -> mask3
                    }
                    dest[pos++] = (payload[payloadOffset + i].toInt() xor m).toByte()
                }
            } else if (payloadLength > 0) {
                System.arraycopy(payload, payloadOffset, dest, pos, payloadLength)
                pos += payloadLength
            }

            return pos - destOffset
        }

        /**
         * Reads one RFC 6455 frame from [input] into [dest] (unmasking in-place if masked).
         * Returns `null` on clean EOF.
         */
        @Throws(IOException::class)
        fun readFrameInto(
            input: InputStream,
            dest: ByteArray,
            maxPayloadLength: Int = dest.size
        ): DecodedFrame? {
            val b0 = input.read()
            if (b0 == -1) return null
            val b1 = input.read()
            if (b1 == -1) throw EOFException("Truncated WebSocket frame header")

            val fin = (b0 and 0x80) != 0
            val opcode = b0 and 0x0F
            val masked = (b1 and 0x80) != 0
            var payloadLen = (b1 and 0x7F).toLong()

            when (payloadLen) {
                126L -> {
                    val h = readExactByte(input)
                    val l = readExactByte(input)
                    payloadLen = (((h and 0xFF) shl 8) or (l and 0xFF)).toLong()
                }
                127L -> {
                    var extended = 0L
                    for (i in 0 until 8) {
                        extended = (extended shl 8) or (readExactByte(input).toLong() and 0xFFL)
                    }
                    payloadLen = extended
                }
            }

            if (payloadLen < 0 || payloadLen > maxPayloadLength || payloadLen > dest.size) {
                throw IOException("WebSocket frame payload too large: $payloadLen > $maxPayloadLength")
            }

            val maskKey = if (masked) {
                ByteArray(4).also { readFully(input, it, 0, 4) }
            } else {
                null
            }

            val lenInt = payloadLen.toInt()
            if (lenInt > 0) {
                readFully(input, dest, 0, lenInt)
                if (maskKey != null) {
                    for (i in 0 until lenInt) {
                        dest[i] = (dest[i].toInt() xor maskKey[i and 3].toInt()).toByte()
                    }
                }
            }

            return DecodedFrame(fin = fin, opcode = opcode, payloadLength = lenInt)
        }

        @Throws(IOException::class)
        private fun readExactByte(input: InputStream): Int {
            val v = input.read()
            if (v == -1) throw EOFException("Unexpected EOF reading WebSocket frame")
            return v
        }

        @Throws(IOException::class)
        private fun readFully(input: InputStream, dest: ByteArray, offset: Int, length: Int) {
            var read = 0
            while (read < length) {
                val n = input.read(dest, offset + read, length - read)
                if (n < 0) throw EOFException("Unexpected EOF in WebSocket payload ($read/$length)")
                read += n
            }
        }
    }

    class WssRelayAdapter(
        private val useTlsByDefault: Boolean = true
    ) : InternetRelayAdapter {
        override val scheme: String = if (useTlsByDefault) "wss" else "ws"

        private val active = AtomicBoolean(false)
        private val secureRandom = SecureRandom()

        @Volatile
        private var socket: Socket? = null

        @Volatile
        private var connectingSocket: Socket? = null

        @Volatile
        private var txQueue: BluetoothRfcommTransport.BoundedFrameQueue? = null

        @Volatile
        private var rxThread: Thread? = null

        @Volatile
        private var txThread: Thread? = null

        private val writeLock = Any()

        @Volatile
        private var bufferedOut: BufferedOutputStream? = null

        override fun connect(
            serverUri: URI,
            roomCode: String,
            sessionTag: Int,
            internetNetwork: Network?,
            onFrame: (buffer: ByteArray, length: Int) -> Unit,
            onDisconnected: (reason: String) -> Unit
        ): Boolean {
            disconnect()
            val host = serverUri.host ?: return false
            val isTls = serverUri.scheme.equals("wss", ignoreCase = true)
            val port = if (serverUri.port in 1..65535) serverUri.port else if (isTls) 443 else 80
            val roomHex = String.format("%08x", UdpRelayEnvelope.computeRoomHash(roomCode))

            var sock: Socket? = null
            try {
                val baseSocket = internetNetwork?.socketFactory?.createSocket() ?: Socket()
                connectingSocket = baseSocket
                baseSocket.tcpNoDelay = true
                runCatching { baseSocket.sendBufferSize = WSS_SO_SNDBUF_BYTES }
                baseSocket.connect(InetSocketAddress(host, port), WSS_CONNECT_TIMEOUT_MS)

                sock = if (isTls) {
                    val sslFactory = SSLSocketFactory.getDefault() as SSLSocketFactory
                    val sslSocket = sslFactory.createSocket(baseSocket, host, port, true) as SSLSocket
                    connectingSocket = sslSocket
                    sslSocket.tcpNoDelay = true
                    sslSocket.soTimeout = WSS_CONNECT_TIMEOUT_MS
                    runCatching { sslSocket.sendBufferSize = WSS_SO_SNDBUF_BYTES }
                    // Enforce HTTPS hostname verification (RFC 2818) to prevent MITM!
                    val params = sslSocket.sslParameters
                    params.endpointIdentificationAlgorithm = "HTTPS"
                    if (!isIpLiteral(host)) {
                        runCatching { params.serverNames = listOf(SNIHostName(host)) }
                    }
                    sslSocket.sslParameters = params
                    sslSocket.startHandshake()
                    sslSocket
                } else {
                    baseSocket.soTimeout = WSS_CONNECT_TIMEOUT_MS
                    baseSocket
                }

                val out = BufferedOutputStream(sock.getOutputStream(), WSS_SO_SNDBUF_BYTES)
                val input = BufferedInputStream(sock.getInputStream(), WSS_READ_BUF_BYTES)

                if (!performUpgradeHandshake(serverUri, host, port, roomHex, input, out)) {
                    runCatching { sock.close() }
                    return false
                }
                // Clear handshake read timeout once HTTP 101 upgrade succeeds
                sock.soTimeout = 0

                this.socket = sock
                this.connectingSocket = null
                this.bufferedOut = out
                val queue = BluetoothRfcommTransport.BoundedFrameQueue(
                    capacity = WSS_TX_QUEUE_CAPACITY,
                    maxFrameBytes = PacketProtocol.MAX_PACKET_SIZE
                )
                this.txQueue = queue
                this.active.set(true)

                val writer = Thread({
                    runWriterLoop(queue, out, onDisconnected)
                }, "MotoHertz-InetWssTx").apply {
                    isDaemon = true
                    start()
                }
                val reader = Thread({
                    runReaderLoop(input, onFrame, onDisconnected)
                }, "MotoHertz-InetWssRx").apply {
                    isDaemon = true
                    start()
                }
                txThread = writer
                rxThread = reader
                return true
            } catch (t: Throwable) {
                runCatching { sock?.close() }
                runCatching { connectingSocket?.close() }
                connectingSocket = null
                Log.w(TAG, "WSS relay connect failed: ${t.message}")
                return false
            }
        }

        override fun sendFrame(data: ByteArray, length: Int, urgent: Boolean): Boolean {
            if (!active.get()) return false
            val q = txQueue ?: return false
            return q.enqueue(data, 0, length, urgent)
        }

        override fun sendKeepalive() {
            if (!active.get()) return
            sendControlFrame(Rfc6455Codec.OPCODE_PING, ByteArray(0), 0)
        }

        override fun disconnect() {
            // NEVER acquire writeLock or send CLOSE before closing socket: on a half-open 4G/5G
            // TCP socket, runWriterLoop may be blocked inside out.write() holding writeLock!
            active.set(false)
            txQueue?.close()
            txQueue = null
            val pending = connectingSocket
            connectingSocket = null
            val s = socket
            socket = null
            bufferedOut = null
            runCatching { pending?.close() }
            if (s != null && s !== pending) {
                runCatching { s.close() }
            }
            val r = rxThread
            val w = txThread
            rxThread = null
            txThread = null
            runCatching { r?.interrupt() }
            runCatching { w?.interrupt() }
            if (r != null && r !== Thread.currentThread()) runCatching { r.join(250) }
            if (w != null && w !== Thread.currentThread()) runCatching { w.join(250) }
        }

        private fun isIpLiteral(host: String): Boolean {
            if (host.contains(':')) return true // IPv6 literal
            val parts = host.split('.')
            if (parts.size != 4) return false
            return parts.all { p -> p.isNotEmpty() && p.all { it.isDigit() } }
        }

        private fun performUpgradeHandshake(
            uri: URI,
            host: String,
            port: Int,
            roomHex: String,
            input: InputStream,
            out: BufferedOutputStream
        ): Boolean {
            val rawPath = uri.rawPath?.takeIf { it.isNotEmpty() } ?: "/"
            val existingQuery = uri.rawQuery
            val target = if (existingQuery.isNullOrEmpty()) {
                "$rawPath?room=$roomHex"
            } else {
                "$rawPath?$existingQuery&room=$roomHex"
            }
            val hostHeader = if (port == 443 || port == 80) host else "$host:$port"
            val wsKey = Rfc6455Codec.generateClientKey(secureRandom)
            val expectedAccept = Rfc6455Codec.computeAcceptKey(wsKey)

            val request = buildString {
                append("GET ").append(target).append(" HTTP/1.1\r\n")
                append("Host: ").append(hostHeader).append("\r\n")
                append("Upgrade: websocket\r\n")
                append("Connection: Upgrade\r\n")
                append("Sec-WebSocket-Key: ").append(wsKey).append("\r\n")
                append("Sec-WebSocket-Version: 13\r\n\r\n")
            }
            out.write(request.toByteArray(StandardCharsets.US_ASCII))
            out.flush()

            val statusLine = readHttpLine(input) ?: return false
            if (!statusLine.startsWith("HTTP/1.1 101")) return false

            var acceptValid = false
            while (true) {
                val line = readHttpLine(input) ?: return false
                if (line.isEmpty()) break
                val colon = line.indexOf(':')
                if (colon > 0) {
                    val headerName = line.substring(0, colon).trim()
                    if (headerName.equals("Sec-WebSocket-Accept", ignoreCase = true)) {
                        val headerVal = line.substring(colon + 1).trim()
                        acceptValid = (headerVal == expectedAccept)
                    }
                }
            }
            return acceptValid
        }

        private fun runWriterLoop(
            queue: BluetoothRfcommTransport.BoundedFrameQueue,
            out: BufferedOutputStream,
            onDisconnected: (String) -> Unit
        ) {
            val payloadBuf = ByteArray(PacketProtocol.MAX_PACKET_SIZE)
            val wireBuf = ByteArray(PacketProtocol.MAX_PACKET_SIZE + 16)
            val maskKey = ByteArray(4)
            try {
                while (active.get()) {
                    val len = queue.takeInto(payloadBuf)
                    if (len < 0) break
                    secureRandom.nextBytes(maskKey)
                    val encodedLen = Rfc6455Codec.encodeFrameInto(
                        opcode = Rfc6455Codec.OPCODE_BINARY,
                        payload = payloadBuf,
                        payloadOffset = 0,
                        payloadLength = len,
                        masked = true,
                        maskKey = maskKey,
                        dest = wireBuf,
                        destOffset = 0
                    )
                    synchronized(writeLock) {
                        out.write(wireBuf, 0, encodedLen)
                        out.flush()
                    }
                }
            } catch (t: Throwable) {
                if (active.getAndSet(false)) {
                    onDisconnected("WSS write error: ${t.message}")
                }
            }
        }

        private fun runReaderLoop(
            input: InputStream,
            onFrame: (ByteArray, Int) -> Unit,
            onDisconnected: (String) -> Unit
        ) {
            val rxBuf = ByteArray(PacketProtocol.MAX_PACKET_SIZE)
            try {
                while (active.get()) {
                    val frame = Rfc6455Codec.readFrameInto(input, rxBuf, PacketProtocol.MAX_PACKET_SIZE)
                        ?: break
                    when (frame.opcode) {
                        Rfc6455Codec.OPCODE_BINARY -> {
                            if (frame.payloadLength > 0) {
                                onFrame(rxBuf, frame.payloadLength)
                            }
                        }
                        Rfc6455Codec.OPCODE_PING -> {
                            sendControlFrame(Rfc6455Codec.OPCODE_PONG, rxBuf, frame.payloadLength)
                        }
                        Rfc6455Codec.OPCODE_PONG -> {
                            // Keepalive acknowledged
                        }
                        Rfc6455Codec.OPCODE_CLOSE -> {
                            sendControlFrame(Rfc6455Codec.OPCODE_CLOSE, ByteArray(0), 0)
                            break
                        }
                    }
                }
                if (active.getAndSet(false)) {
                    onDisconnected("WSS relay closed by server")
                }
            } catch (t: Throwable) {
                if (active.getAndSet(false)) {
                    onDisconnected("WSS read error: ${t.message}")
                }
            }
        }

        private fun sendControlFrame(opcode: Int, payload: ByteArray, length: Int) {
            val out = bufferedOut ?: return
            val boundedLen = length.coerceIn(0, 125)
            val wireBuf = ByteArray(boundedLen + 14)
            val maskKey = ByteArray(4).also { secureRandom.nextBytes(it) }
            val encodedLen = Rfc6455Codec.encodeFrameInto(
                opcode = opcode,
                payload = payload,
                payloadOffset = 0,
                payloadLength = boundedLen,
                masked = true,
                maskKey = maskKey,
                dest = wireBuf,
                destOffset = 0
            )
            synchronized(writeLock) {
                runCatching {
                    out.write(wireBuf, 0, encodedLen)
                    out.flush()
                }
            }
        }

        private fun readHttpLine(input: InputStream): String? {
            val sb = StringBuilder(128)
            var prev = -1
            while (true) {
                val b = input.read()
                if (b == -1) return if (sb.isEmpty()) null else sb.toString()
                if (b == '\n'.code) {
                    if (prev == '\r'.code && sb.isNotEmpty()) {
                        sb.setLength(sb.length - 1)
                    }
                    return sb.toString()
                }
                sb.append(b.toChar())
                if (sb.length > 4096) throw IOException("HTTP upgrade header line too long")
                prev = b
            }
        }
    }

    companion object {
        private const val TAG = "InternetFallback"
        private val DEFAULT_CLOCK: () -> Long = { System.currentTimeMillis() }
        const val RELAY_ENDPOINT_KEY: String = "relay"
        const val DEFAULT_UDP_RELAY_PORT: Int = 45690
        const val DEFAULT_KEEPALIVE_INTERVAL_MS: Long = 25_000L
        const val DEFAULT_KEEPALIVE_IDLE_THRESHOLD_MS: Long = 20_000L
        const val WSS_SO_SNDBUF_BYTES: Int = 8 * 1024
        const val WSS_TX_QUEUE_CAPACITY: Int = 4

        private const val SOCKET_SO_TIMEOUT_MS: Int = 1_000
        private const val WSS_CONNECT_TIMEOUT_MS: Int = 5_000
        private const val WSS_READ_BUF_BYTES: Int = 8 * 1024
        private const val RECONNECT_INITIAL_MS: Long = 2_000L
        private const val RECONNECT_MAX_MS: Long = 15_000L

        fun parseRelayUri(rawUrl: String): URI? {
            val trimmed = rawUrl.trim()
            if (trimmed.isEmpty()) return null
            val uri = runCatching { URI(trimmed) }.getOrNull() ?: return null
            val scheme = uri.scheme?.lowercase() ?: return null
            if (scheme !in setOf("udp", "wss", "ws")) return null
            if (uri.host.isNullOrBlank()) return null
            return uri
        }

        fun createDefaultAdapter(scheme: String): InternetRelayAdapter? = when (scheme.lowercase()) {
            "udp" -> UdpRelayAdapter()
            "wss" -> WssRelayAdapter(useTlsByDefault = true)
            "ws" -> WssRelayAdapter(useTlsByDefault = false)
            else -> null
        }

        /**
         * Resolves an active [Network] carrying validated internet capability (`NET_CAPABILITY_INTERNET`
         * + `NET_CAPABILITY_VALIDATED`) so relay sockets bypass offline P2P/Hotspot interfaces.
         */
        fun resolveValidatedInternetNetwork(context: Context): Network? {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                ?: return null
            val active = cm.activeNetwork
            if (active != null && isValidatedInternet(cm, active)) {
                return active
            }
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
                @Suppress("DEPRECATION")
                for (net in cm.allNetworks) {
                    if (isValidatedInternet(cm, net)) return net
                }
            }
            return null
        }

        private fun isValidatedInternet(cm: ConnectivityManager, network: Network): Boolean {
            val caps = cm.getNetworkCapabilities(network) ?: return false
            return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        }
    }
}
