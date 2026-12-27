package com.motohertz.intercom.transport

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothClass
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothServerSocket
import android.bluetooth.BluetoothSocket
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import androidx.core.content.ContextCompat
import com.motohertz.intercom.core.PacketProtocol
import com.motohertz.intercom.core.QrPayloadCodec
import com.motohertz.intercom.domain.DiagnosticCode
import com.motohertz.intercom.domain.DiagnosticEvent
import com.motohertz.intercom.domain.DiagnosticSeverity
import com.motohertz.intercom.domain.QuickFixAction
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Offline Bluetooth Classic RFCOMM transport v2 with 2-byte big-endian length-prefixed framing.
 *
 * Key v2 upgrades:
 * - Persistent dual Host accept loops (secure + insecure MotoHertz UUIDs); NEVER closes the
 *   [BluetoothServerSocket] after the first client, supporting up to [MAX_BT_CLIENTS] (5) riders.
 * - Per-client zero-allocation [BoundedFrameQueue] with drop-oldest eviction for audio frames
 *   while protecting [PacketProtocol.FLAG_URGENT] control frames, so one lagging peer never stalls
 *   the Host relay loop.
 * - Smart Client auto-probe eliminating dead-end settings errors: QR/hint MAC -> last connected MAC
 *   -> cached MotoHertz UUID -> bonded [BluetoothClass.Device.Major.PHONE] devices ONLY
 *   (explicitly skipping `AUDIO_VIDEO` TWS earbuds & wearables).
 * - 4.5s connect watchdog + insecure RFCOMM fallback, zero BT inquiry scans (protects TWS audio),
 *   and structured [DiagnosticEvent] + [QuickFixAction] emissions.
 */
class BluetoothRfcommTransport(
    context: Context,
    private val peerAddressProvider: () -> String,
    private val clock: () -> Long
) : IntercomTransport {

    private val isDefaultClock: Boolean = (clock === DEFAULT_CLOCK)
    private fun nowMs(): Long = if (isDefaultClock) System.currentTimeMillis() else clock()

    /**
     * Compatibility constructor supporting v0.2.0 `BluetoothRfcommTransport(context) { peerAddr }`
     * and zero-config `BluetoothRfcommTransport(context)`.
     */
    constructor(
        context: Context,
        peerAddressProvider: () -> String = { "" }
    ) : this(context, peerAddressProvider, DEFAULT_CLOCK)

    /**
     * Pure value object representing a bonded Bluetooth candidate for deterministic JVM filtering.
     */
    data class BondedDeviceCandidate(
        val address: String,
        val name: String = "",
        val majorDeviceClass: Int = BluetoothClass.Device.Major.UNCATEGORIZED,
        val cachedUuids: Set<UUID> = emptySet()
    )

    /**
     * Length-prefixed 2-byte big-endian RFCOMM wire framing with zero per-frame allocations.
     */
    object RfcommFramer {
        const val LENGTH_PREFIX_BYTES: Int = 2
        const val MAX_FRAMED_BYTES: Int = LENGTH_PREFIX_BYTES + PacketProtocol.MAX_PACKET_SIZE

        fun packFrameInto(
            src: ByteArray,
            srcOffset: Int,
            length: Int,
            dest: ByteArray,
            destOffset: Int = 0
        ): Int {
            require(length in PacketProtocol.HEADER_SIZE..PacketProtocol.MAX_PACKET_SIZE) {
                "Invalid RFCOMM frame length: $length"
            }
            require(srcOffset >= 0 && srcOffset + length <= src.size) {
                "Invalid source slice: offset=$srcOffset, length=$length, size=${src.size}"
            }
            require(destOffset >= 0 && destOffset + LENGTH_PREFIX_BYTES + length <= dest.size) {
                "Destination buffer too small for framed RFCOMM payload"
            }
            dest[destOffset] = ((length ushr 8) and 0xFF).toByte()
            dest[destOffset + 1] = (length and 0xFF).toByte()
            System.arraycopy(src, srcOffset, dest, destOffset + LENGTH_PREFIX_BYTES, length)
            return LENGTH_PREFIX_BYTES + length
        }

        @Throws(IOException::class)
        fun writeFrame(
            out: OutputStream,
            data: ByteArray,
            offset: Int,
            length: Int,
            headerScratch: ByteArray
        ) {
            if (length < PacketProtocol.HEADER_SIZE || length > PacketProtocol.MAX_PACKET_SIZE) {
                throw IOException("Invalid RFCOMM frame length=$length")
            }
            headerScratch[0] = ((length ushr 8) and 0xFF).toByte()
            headerScratch[1] = (length and 0xFF).toByte()
            out.write(headerScratch, 0, LENGTH_PREFIX_BYTES)
            out.write(data, offset, length)
            out.flush()
        }

        /**
         * Reads one length-prefixed frame into [dest] starting at index 0.
         * Returns the payload length (`HEADER_SIZE..MAX_PACKET_SIZE`), or `-1` on clean EOF.
         * Throws [IOException] on corrupt length prefix or truncated stream.
         */
        @Throws(IOException::class)
        fun readFrameInto(input: InputStream, dest: ByteArray): Int {
            val hi = input.read()
            if (hi == -1) return -1
            val lo = input.read()
            if (lo == -1) throw EOFException("Truncated RFCOMM frame length prefix")
            val frameLen = ((hi and 0xFF) shl 8) or (lo and 0xFF)
            if (frameLen < PacketProtocol.HEADER_SIZE || frameLen > PacketProtocol.MAX_PACKET_SIZE) {
                throw IOException("Invalid RFCOMM frame length=$frameLen")
            }
            if (frameLen > dest.size) {
                throw IOException("Destination buffer (${dest.size}) smaller than frame ($frameLen)")
            }
            var totalRead = 0
            while (totalRead < frameLen) {
                val n = input.read(dest, totalRead, frameLen - totalRead)
                if (n < 0) throw EOFException("Truncated RFCOMM frame payload ($totalRead/$frameLen)")
                totalRead += n
            }
            return frameLen
        }
    }

    /**
     * Pre-allocated, zero-GC bounded TX queue with drop-oldest policy for non-urgent audio frames.
     * Urgent control packets (`JOIN_ACK`, `ROOM_ROSTER`, `NUDGE`, `BYE`) are never evicted by
     * non-urgent audio frames.
     */
    class BoundedFrameQueue(
        val capacity: Int = DEFAULT_TX_QUEUE_CAPACITY,
        maxFrameBytes: Int = PacketProtocol.MAX_PACKET_SIZE
    ) {
        private class Slot(maxBytes: Int) {
            val data: ByteArray = ByteArray(maxBytes)
            var length: Int = 0
            var urgent: Boolean = false
        }

        init {
            require(capacity >= 1) { "Queue capacity must be >= 1" }
        }

        private val lock = ReentrantLock()
        private val notEmpty = lock.newCondition()
        private val slots = Array(capacity) { Slot(maxFrameBytes) }
        private val order = IntArray(capacity)
        private val freeStack = IntArray(capacity) { it }
        private var freeTop: Int = capacity
        private var size: Int = 0
        private var closed: Boolean = false

        @Volatile
        var droppedCount: Long = 0L
            private set

        val queuedCount: Int
            get() = lock.withLock { size }

        fun enqueue(data: ByteArray, offset: Int, length: Int, urgent: Boolean): Boolean {
            if (length <= 0 || offset < 0 || offset + length > data.size) return false
            lock.withLock {
                if (closed) return false
                if (size == capacity) {
                    val evictPos = findEvictIndexLocked(incomingUrgent = urgent)
                    if (evictPos < 0) {
                        droppedCount++
                        return false
                    }
                    val recycledSlotIdx = order[evictPos]
                    // Compact remaining indices
                    for (i in evictPos until size - 1) {
                        order[i] = order[i + 1]
                    }
                    size--
                    freeStack[freeTop++] = recycledSlotIdx
                    droppedCount++
                }

                val slotIdx = freeStack[--freeTop]
                val slot = slots[slotIdx]
                if (length > slot.data.size) {
                    freeStack[freeTop++] = slotIdx
                    return false
                }
                System.arraycopy(data, offset, slot.data, 0, length)
                slot.length = length
                slot.urgent = urgent
                order[size++] = slotIdx
                notEmpty.signal()
                return true
            }
        }

        /**
         * Blocks until a frame is available or the queue is closed.
         * Copies the dequeued frame into [dest] and returns its length, or `-1` if closed & empty.
         */
        fun takeInto(dest: ByteArray): Int {
            lock.withLock {
                while (size == 0 && !closed) {
                    try {
                        notEmpty.await()
                    } catch (_: InterruptedException) {
                        if (closed) return -1
                    }
                }
                if (size == 0) return -1
                return popHeadLocked(dest)
            }
        }

        /**
         * Non-blocking dequeue into [dest]. Returns frame length, or `-1` if empty.
         */
        fun pollInto(dest: ByteArray): Int {
            lock.withLock {
                if (size == 0) return -1
                return popHeadLocked(dest)
            }
        }

        fun close() {
            lock.withLock {
                closed = true
                notEmpty.signalAll()
            }
        }

        private fun popHeadLocked(dest: ByteArray): Int {
            val slotIdx = order[0]
            for (i in 0 until size - 1) {
                order[i] = order[i + 1]
            }
            size--
            val slot = slots[slotIdx]
            val len = slot.length
            System.arraycopy(slot.data, 0, dest, 0, len)
            freeStack[freeTop++] = slotIdx
            return len
        }

        private fun findEvictIndexLocked(incomingUrgent: Boolean): Int {
            // Prefer evicting oldest non-urgent audio frame
            for (i in 0 until size) {
                if (!slots[order[i]].urgent) return i
            }
            // All queued entries are urgent: never let a non-urgent frame evict them;
            // allow an urgent frame to evict the oldest stale urgent frame to prevent deadlock.
            return if (incomingUrgent && size > 0) 0 else -1
        }
    }

    private inner class BtPeerConnection(
        val endpointKey: String,
        val displayName: String,
        val socket: BluetoothSocket
    ) {
        val txQueue = BoundedFrameQueue(DEFAULT_TX_QUEUE_CAPACITY, PacketProtocol.MAX_PACKET_SIZE)
        private val closed = AtomicBoolean(false)
        @Volatile
        private var rxThread: Thread? = null
        @Volatile
        private var txThread: Thread? = null

        fun start(onClosed: (BtPeerConnection) -> Unit) {
            val shortTag = endpointKey.takeLast(5).replace(":", "")
            val tx = Thread({
                runWriterLoop(onClosed)
            }, "MotoHertz-BtTx-$shortTag").apply {
                isDaemon = true
            }
            val rx = Thread({
                runReaderLoop(onClosed)
            }, "MotoHertz-BtRx-$shortTag").apply {
                isDaemon = true
            }
            txThread = tx
            rxThread = rx
            tx.start()
            rx.start()
        }

        fun enqueueRaw(data: ByteArray, offset: Int, length: Int, urgent: Boolean): Boolean {
            if (closed.get()) return false
            return txQueue.enqueue(data, offset, length, urgent)
        }

        private fun runWriterLoop(onClosed: (BtPeerConnection) -> Unit) {
            val writeBuf = ByteArray(PacketProtocol.MAX_PACKET_SIZE)
            val headerScratch = ByteArray(RfcommFramer.LENGTH_PREFIX_BYTES)
            try {
                val out = BufferedOutputStream(socket.outputStream, WRITE_BUFFER_BYTES)
                while (!closed.get() && running.get()) {
                    val len = txQueue.takeInto(writeBuf)
                    if (len < 0) break
                    RfcommFramer.writeFrame(out, writeBuf, 0, len, headerScratch)
                }
            } catch (t: Throwable) {
                if (!closed.get() && running.get()) {
                    Log.w(TAG, "RFCOMM write ended ($endpointKey): ${t.message}")
                }
            } finally {
                close()
                onClosed(this)
            }
        }

        private fun runReaderLoop(onClosed: (BtPeerConnection) -> Unit) {
            val rxBuf = ByteArray(PacketProtocol.MAX_PACKET_SIZE)
            try {
                val input = BufferedInputStream(socket.inputStream, READ_BUFFER_BYTES)
                while (!closed.get() && running.get()) {
                    val frameLen = RfcommFramer.readFrameInto(input, rxBuf)
                    if (frameLen < 0) break
                    dispatchIncomingFrame(endpointKey, rxBuf, frameLen)
                }
            } catch (t: Throwable) {
                if (!closed.get() && running.get()) {
                    Log.w(TAG, "RFCOMM read ended ($endpointKey): ${t.message}")
                }
            } finally {
                close()
                onClosed(this)
            }
        }

        fun close() {
            if (!closed.compareAndSet(false, true)) return
            txQueue.close()
            runCatching { socket.close() }
            runCatching { txThread?.interrupt() }
            runCatching { rxThread?.interrupt() }
        }
    }

    private val appContext: Context = context.applicationContext
    private val bluetoothAdapter: BluetoothAdapter? =
        (appContext.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter

    override val id: TransportId = TransportId.BLUETOOTH_RFCOMM

    @Volatile
    override var state: TransportState = TransportState.STOPPED
        private set

    private val running = AtomicBoolean(false)
    private val endpointSeq = AtomicInteger(0)
    private val multiPeerWarningEmitted = AtomicBoolean(false)

    @Volatile
    private var legacyListener: TransportListener? = null

    @Volatile
    private var intercomListener: IntercomTransportListener? = null

    @Volatile
    private var currentConfig: TransportStartConfig? = null

    @Volatile
    private var lastConnectedMac: String = ""

    private val connectionsByEndpoint = ConcurrentHashMap<String, BtPeerConnection>()
    private val peerIdToEndpoint = ConcurrentHashMap<Int, String>()
    private val endpointToPeerId = ConcurrentHashMap<String, Int>()
    private val snapshotLock = Any()

    @Volatile
    private var connectionSnapshot: Array<BtPeerConnection> = emptyArray()

    private fun rebuildConnectionSnapshot() {
        synchronized(snapshotLock) {
            connectionSnapshot = connectionsByEndpoint.values.toTypedArray()
        }
    }

    @Volatile
    private var secureServerSocket: BluetoothServerSocket? = null

    @Volatile
    private var insecureServerSocket: BluetoothServerSocket? = null

    @Volatile
    private var activeConnectSocket: BluetoothSocket? = null

    private val workerThreads = mutableListOf<Thread>()
    private val lifecycleLock = Any()

    private val txEncodeScratch = ThreadLocal.withInitial {
        ByteArray(PacketProtocol.MAX_PACKET_SIZE)
    }

    @Volatile
    private var watchdogExecutor: ScheduledExecutorService? = null

    private fun ensureWatchdogExecutor(): ScheduledExecutorService = synchronized(lifecycleLock) {
        val existing = watchdogExecutor
        if (existing != null && !existing.isShutdown) return existing
        Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "MotoHertz-BtWatchdog").apply { isDaemon = true }
        }.also { watchdogExecutor = it }
    }

    override fun isPreconditionMet(): Boolean {
        val adapter = bluetoothAdapter ?: return false
        return hasBluetoothConnectPermission() && adapter.isEnabled
    }

    override fun start(role: TransportRole, pin: String, listener: TransportListener) {
        val cfg = TransportStartConfig(
            role = role,
            pin = PacketProtocol.normalizePin(pin),
            hints = TransportHints(btMacAddress = peerAddressProvider().trim())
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
            this.currentConfig = config
            this.multiPeerWarningEmitted.set(false)

            val adapter = bluetoothAdapter
            if (adapter == null) {
                emitDiagnostic(
                    severity = DiagnosticSeverity.ERROR,
                    code = DiagnosticCode.BT_DISABLED,
                    message = "Bluetooth hardware is not supported on this device"
                )
                updateState(TransportState.ERROR, "Bluetooth unsupported on this device")
                return
            }
            if (!hasBluetoothConnectPermission()) {
                emitDiagnostic(
                    severity = DiagnosticSeverity.ERROR,
                    code = DiagnosticCode.BT_PERMISSION_MISSING,
                    message = "Bluetooth Connect permission is required for Bluetooth intercom",
                    quickFix = QuickFixAction.GRANT_PERMISSIONS
                )
                updateState(TransportState.ERROR, "Bluetooth Connect permission required")
                return
            }
            if (!adapter.isEnabled) {
                emitDiagnostic(
                    severity = DiagnosticSeverity.ERROR,
                    code = DiagnosticCode.BT_DISABLED,
                    message = "Bluetooth is turned off",
                    quickFix = QuickFixAction.ENABLE_BLUETOOTH
                )
                updateState(TransportState.ERROR, "Bluetooth is disabled")
                return
            }

            running.set(true)
            updateState(TransportState.STARTING, "Starting Bluetooth RFCOMM")

            if (config.role == TransportRole.HOST) {
                publishHostQrInfo(adapter)
                startHostAcceptLoops(adapter)
            } else {
                val clientThread = Thread({
                    runClientAutoProbeLoop(adapter, config)
                }, "MotoHertz-BtClient").apply {
                    isDaemon = true
                    start()
                }
                workerThreads.add(clientThread)
            }
        }
    }

    override fun bindPeerEndpoint(peerId: Int, endpointKey: String) {
        if (peerId <= 0 || endpointKey.isBlank()) return
        val prevEndpoint = peerIdToEndpoint.put(peerId, endpointKey)
        if (prevEndpoint != null && prevEndpoint != endpointKey) {
            endpointToPeerId.remove(prevEndpoint, peerId)
        }
        endpointToPeerId[endpointKey] = peerId
    }

    override fun unbindPeer(peerId: Int) {
        val endpoint = peerIdToEndpoint.remove(peerId) ?: return
        endpointToPeerId.remove(endpoint, peerId)
    }

    override fun send(packet: PacketProtocol.Packet): Boolean {
        return broadcast(packet, excludePeerId = null)
    }

    override fun sendToPeer(peerId: Int, packet: PacketProtocol.Packet): Boolean {
        if (!running.get()) return false
        val conn = resolvePeerConnection(peerId) ?: return false
        val buf = txEncodeScratch.get() ?: ByteArray(PacketProtocol.MAX_PACKET_SIZE)
        val len = PacketProtocol.encodeInto(packet, buf)
        return conn.enqueueRaw(buf, 0, len, packet.isUrgent)
    }

    override fun sendToEndpoint(endpointKey: String, packet: PacketProtocol.Packet): Boolean {
        if (!running.get()) return false
        val conn = connectionsByEndpoint[endpointKey] ?: return false
        val buf = txEncodeScratch.get() ?: ByteArray(PacketProtocol.MAX_PACKET_SIZE)
        val len = PacketProtocol.encodeInto(packet, buf)
        return conn.enqueueRaw(buf, 0, len, packet.isUrgent)
    }

    override fun broadcast(packet: PacketProtocol.Packet, excludePeerId: Int?): Boolean {
        if (!running.get() || connectionSnapshot.isEmpty()) return false
        val buf = txEncodeScratch.get() ?: ByteArray(PacketProtocol.MAX_PACKET_SIZE)
        val len = PacketProtocol.encodeInto(packet, buf)
        return broadcastRaw(buf, 0, len, packet.isUrgent, excludePeerId)
    }

    override fun broadcastRaw(
        data: ByteArray,
        offset: Int,
        length: Int,
        urgent: Boolean,
        excludePeerId: Int?
    ): Boolean {
        val snapshot = connectionSnapshot
        if (!running.get() || snapshot.isEmpty()) return false
        val excludedEndpoint = if (excludePeerId != null) peerIdToEndpoint[excludePeerId] else null
        var sentAny = false
        for (i in snapshot.indices) {
            val conn = snapshot[i]
            if (excludedEndpoint != null && conn.endpointKey == excludedEndpoint) continue
            if (conn.enqueueRaw(data, offset, length, urgent)) {
                sentAny = true
            }
        }
        return sentAny
    }

    override fun sendRawToPeer(
        peerId: Int,
        data: ByteArray,
        offset: Int,
        length: Int,
        urgent: Boolean
    ): Boolean {
        if (!running.get()) return false
        val conn = resolvePeerConnection(peerId) ?: return false
        return conn.enqueueRaw(data, offset, length, urgent)
    }

    private fun resolvePeerConnection(peerId: Int): BtPeerConnection? {
        peerIdToEndpoint[peerId]?.let { ep ->
            connectionsByEndpoint[ep]?.let { return it }
        }
        if (currentConfig?.role == TransportRole.CLIENT && peerId == PacketProtocol.SENDER_HOST) {
            return connectionSnapshot.firstOrNull()
        }
        return null
    }

    override fun stop() {
        val threadsToJoin: List<Thread>
        synchronized(lifecycleLock) {
            running.set(false)
            runCatching { secureServerSocket?.close() }
            secureServerSocket = null
            runCatching { insecureServerSocket?.close() }
            insecureServerSocket = null
            runCatching { activeConnectSocket?.close() }
            activeConnectSocket = null

            val conns = connectionsByEndpoint.values.toList()
            connectionsByEndpoint.clear()
            rebuildConnectionSnapshot()
            peerIdToEndpoint.clear()
            endpointToPeerId.clear()
            for (conn in conns) {
                conn.close()
            }

            threadsToJoin = workerThreads.toList()
            workerThreads.clear()
            for (t in threadsToJoin) {
                runCatching { t.interrupt() }
            }
            val wd = watchdogExecutor
            watchdogExecutor = null
            runCatching { wd?.shutdownNow() }
        }

        for (t in threadsToJoin) {
            runCatching { t.join(350) }
        }

        updateState(TransportState.STOPPED, "")
        legacyListener = null
        intercomListener = null
        currentConfig = null
    }

    /**
     * Releases all internal transport resources (optional cleanup on service destroy).
     */
    fun shutdown() {
        stop()
    }

    // -------------------------------------------------------------------------
    // Host Persistent Dual Accept Loop (Secure + Insecure, up to 5 clients)
    // -------------------------------------------------------------------------

    @SuppressLint("MissingPermission")
    private fun startHostAcceptLoops(adapter: BluetoothAdapter) {
        updateState(TransportState.SEARCHING, "Listening on Bluetooth RFCOMM")

        val secureThread = Thread({
            runHostAcceptLoop(adapter, secure = true)
        }, "MotoHertz-BtHostSec").apply {
            isDaemon = true
            start()
        }
        val insecureThread = Thread({
            runHostAcceptLoop(adapter, secure = false)
        }, "MotoHertz-BtHostInsec").apply {
            isDaemon = true
            start()
        }
        workerThreads.add(secureThread)
        workerThreads.add(insecureThread)
    }

    @SuppressLint("MissingPermission")
    private fun runHostAcceptLoop(adapter: BluetoothAdapter, secure: Boolean) {
        var backoffMs = RECONNECT_INITIAL_MS
        while (running.get()) {
            var server: BluetoothServerSocket? = null
            try {
                server = if (secure) {
                    adapter.listenUsingRfcommWithServiceRecord(SERVICE_NAME_SECURE, APP_UUID_SECURE)
                        .also { secureServerSocket = it }
                } else {
                    adapter.listenUsingInsecureRfcommWithServiceRecord(
                        SERVICE_NAME_INSECURE,
                        APP_UUID_INSECURE
                    ).also { insecureServerSocket = it }
                }
                backoffMs = RECONNECT_INITIAL_MS

                // Persistent loop: NEVER closes BluetoothServerSocket after 1st client!
                while (running.get()) {
                    val socket = server.accept()
                    if (!running.get()) {
                        runCatching { socket.close() }
                        return
                    }
                    handleAcceptedHostClient(socket)
                }
            } catch (t: Throwable) {
                if (!running.get()) return
                Log.w(TAG, "RFCOMM host accept (${if (secure) "secure" else "insecure"}) error: ${t.message}")
                if (!adapter.isEnabled) {
                    emitDiagnostic(
                        severity = DiagnosticSeverity.ERROR,
                        code = DiagnosticCode.BT_DISABLED,
                        message = "Bluetooth was disabled",
                        quickFix = QuickFixAction.ENABLE_BLUETOOTH
                    )
                    updateState(TransportState.ERROR, "Bluetooth is disabled")
                    return
                }
                sleepQuietly(backoffMs)
                backoffMs = minOf(backoffMs * 2, RECONNECT_MAX_MS)
            } finally {
                runCatching { server?.close() }
                if (secure && secureServerSocket === server) secureServerSocket = null
                if (!secure && insecureServerSocket === server) insecureServerSocket = null
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun handleAcceptedHostClient(socket: BluetoothSocket) {
        val rawMac = runCatching { socket.remoteDevice?.address }.getOrNull().orEmpty()
        val endpointKey = QrPayloadCodec.normalizeMacAddress(rawMac)
            ?: "BT-CLIENT-${endpointSeq.incrementAndGet()}"
        val displayName = runCatching { socket.remoteDevice?.name }.getOrNull().orEmpty()
            .ifBlank { endpointKey }

        val replacingExisting = connectionsByEndpoint.containsKey(endpointKey)
        if (!replacingExisting && connectionsByEndpoint.size >= MAX_BT_CLIENTS) {
            Log.w(TAG, "Rejecting Bluetooth client $endpointKey: room full ($MAX_BT_CLIENTS clients)")
            sendRoomFullRejectAndClose(socket)
            return
        }

        val newConn = BtPeerConnection(endpointKey, displayName, socket)
        if (!running.get()) {
            newConn.close()
            return
        }
        val previous = connectionsByEndpoint.put(endpointKey, newConn)
        previous?.close()
        if (!running.get()) {
            connectionsByEndpoint.remove(endpointKey, newConn)
            rebuildConnectionSnapshot()
            newConn.close()
            return
        }
        rebuildConnectionSnapshot()

        newConn.start { closedConn ->
            onPeerConnectionClosed(closedConn, isHost = true)
        }

        val count = connectionsByEndpoint.size
        if (count >= MULTI_PEER_WARNING_CLIENT_COUNT && multiPeerWarningEmitted.compareAndSet(false, true)) {
            emitDiagnostic(
                severity = DiagnosticSeverity.WARNING,
                code = DiagnosticCode.BT_MULTI_PEER_BANDWIDTH_WARN,
                message = "3+ riders over Bluetooth can share TWS bandwidth; Hotspot or Wi-Fi Direct gives clearer group audio",
                quickFix = QuickFixAction.SWITCH_TO_LAN_HOTSPOT
            )
        }

        val label = if (count == 1) "BT $displayName" else "BT $count riders linked"
        updateState(TransportState.CONNECTED, label)
    }

    private fun sendRoomFullRejectAndClose(socket: BluetoothSocket) {
        runCatching {
            val rejectPkt = PacketProtocol.Packet(
                type = PacketProtocol.TYPE_JOIN_REJECT,
                flags = PacketProtocol.FLAG_URGENT,
                senderId = PacketProtocol.SENDER_HOST,
                timestampMs = nowMs().toInt(),
                payload = PacketProtocol.buildJoinRejectPayload(
                    clientNonce = 0,
                    reasonCode = PacketProtocol.REJECT_ROOM_FULL
                )
            )
            val bytes = PacketProtocol.encode(rejectPkt)
            val header = ByteArray(RfcommFramer.LENGTH_PREFIX_BYTES)
            RfcommFramer.writeFrame(socket.outputStream, bytes, 0, bytes.size, header)
        }
        runCatching { socket.close() }
    }

    // -------------------------------------------------------------------------
    // Smart Client Auto-Probe (QR/Hint -> Last MAC -> Cached UUID -> Bonded PHONEs)
    // -------------------------------------------------------------------------

    @SuppressLint("MissingPermission")
    private fun runClientAutoProbeLoop(adapter: BluetoothAdapter, config: TransportStartConfig) {
        var backoffMs = RECONNECT_INITIAL_MS
        var noPhonesDiagnosticSent = false

        while (running.get()) {
            if (!adapter.isEnabled) {
                emitDiagnostic(
                    severity = DiagnosticSeverity.ERROR,
                    code = DiagnosticCode.BT_DISABLED,
                    message = "Bluetooth is turned off",
                    quickFix = QuickFixAction.ENABLE_BLUETOOTH
                )
                updateState(TransportState.ERROR, "Bluetooth is disabled")
                return
            }

            val bonded = collectBondedCandidates(adapter)
            val probeList = selectProbeCandidates(
                bondedDevices = bonded,
                qrHintMac = config.hints.btMacAddress,
                lastConnectedMac = lastConnectedMac.ifBlank { peerAddressProvider() }
            )

            if (probeList.isEmpty()) {
                if (!noPhonesDiagnosticSent) {
                    noPhonesDiagnosticSent = true
                    emitDiagnostic(
                        severity = DiagnosticSeverity.WARNING,
                        code = DiagnosticCode.BT_NO_PAIRED_PHONES,
                        message = "No paired Android phones found; pair your riding partner in Bluetooth settings",
                        quickFix = QuickFixAction.OPEN_BLUETOOTH_PAIRING
                    )
                }
                updateState(TransportState.SEARCHING, "Waiting for paired partner phone")
                sleepQuietly(backoffMs)
                backoffMs = minOf(backoffMs * 2, RECONNECT_MAX_MS)
                continue
            }

            noPhonesDiagnosticSent = false
            var connected = false

            for (candidate in probeList) {
                if (!running.get()) return
                val label = candidate.name.ifBlank { candidate.address }
                updateState(TransportState.CONNECTING, "Connecting BT $label")

                // Never run BT inquiry discovery (would glitch TWS earbuds); cancel if active.
                cancelDiscoveryIfPermitted(adapter)

                val device = runCatching { adapter.getRemoteDevice(candidate.address) }.getOrNull()
                    ?: continue

                val socket = tryConnectCandidate(device, candidate.address)
                if (socket != null) {
                    connected = true
                    backoffMs = RECONNECT_INITIAL_MS
                    lastConnectedMac = candidate.address
                    runClientConnectedSession(socket, candidate.address, label)
                    break
                }
            }

            if (!running.get()) return
            if (!connected) {
                updateState(
                    TransportState.SEARCHING,
                    "No MotoHertz BT host found; retrying in ${backoffMs / 1000}s"
                )
                sleepQuietly(backoffMs)
                backoffMs = minOf(backoffMs * 2, RECONNECT_MAX_MS)
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun tryConnectCandidate(device: BluetoothDevice, address: String): BluetoothSocket? {
        // 1. Primary secure RFCOMM connect with 4.5s watchdog
        val secureSock = runCatching {
            device.createRfcommSocketToServiceRecord(APP_UUID_SECURE)
        }.getOrNull()
        if (secureSock != null) {
            if (connectSocketWithWatchdog(secureSock, CONNECT_WATCHDOG_SECURE_MS)) {
                return secureSock
            }
        }
        if (!running.get()) return null

        // 2. Insecure RFCOMM fallback (handles Samsung/Xiaomi SDP & bonding quirks)
        val insecureSock = runCatching {
            device.createInsecureRfcommSocketToServiceRecord(APP_UUID_INSECURE)
        }.getOrNull()
        if (insecureSock != null) {
            if (connectSocketWithWatchdog(insecureSock, CONNECT_WATCHDOG_INSECURE_MS)) {
                return insecureSock
            }
        }
        Log.d(TAG, "BT candidate $address unreachable on secure and insecure RFCOMM")
        return null
    }

    @SuppressLint("MissingPermission")
    private fun connectSocketWithWatchdog(socket: BluetoothSocket, timeoutMs: Long): Boolean {
        activeConnectSocket = socket
        val completed = AtomicBoolean(false)
        val watchdog = ensureWatchdogExecutor().schedule({
            if (completed.compareAndSet(false, true)) {
                runCatching { socket.close() }
            }
        }, timeoutMs, TimeUnit.MILLISECONDS)

        return try {
            socket.connect()
            completed.set(true)
            watchdog.cancel(false)
            activeConnectSocket = null
            if (!running.get()) {
                runCatching { socket.close() }
                false
            } else {
                true
            }
        } catch (_: Throwable) {
            completed.set(true)
            watchdog.cancel(false)
            if (activeConnectSocket === socket) activeConnectSocket = null
            runCatching { socket.close() }
            false
        }
    }

    private fun runClientConnectedSession(
        socket: BluetoothSocket,
        endpointKey: String,
        displayName: String
    ) {
        val disconnectLatch = java.util.concurrent.CountDownLatch(1)
        val conn = BtPeerConnection(endpointKey, displayName, socket)
        connectionsByEndpoint[endpointKey] = conn
        rebuildConnectionSnapshot()
        conn.start { closedConn ->
            onPeerConnectionClosed(closedConn, isHost = false)
            disconnectLatch.countDown()
        }

        updateState(TransportState.CONNECTED, "BT $displayName")

        try {
            while (running.get() && !disconnectLatch.await(500, TimeUnit.MILLISECONDS)) {
                // Parked until socket drops or stop() is called
            }
        } catch (_: InterruptedException) {
            // Stop requested
        } finally {
            conn.close()
            if (running.get()) {
                updateState(TransportState.SEARCHING, "Bluetooth link dropped")
            }
        }
    }

    private fun onPeerConnectionClosed(closedConn: BtPeerConnection, isHost: Boolean) {
        val removed = connectionsByEndpoint.remove(closedConn.endpointKey, closedConn)
        if (!removed) return
        rebuildConnectionSnapshot()
        val peerId = endpointToPeerId.remove(closedConn.endpointKey)
        if (peerId != null) {
            peerIdToEndpoint.remove(peerId, closedConn.endpointKey)
        }
        intercomListener?.onEndpointDisconnected(id, closedConn.endpointKey)

        if (isHost && running.get()) {
            val remaining = connectionsByEndpoint.size
            if (remaining == 0) {
                updateState(TransportState.SEARCHING, "Listening on Bluetooth RFCOMM")
            } else {
                val label = if (remaining == 1) {
                    val only = connectionsByEndpoint.values.firstOrNull()?.displayName ?: "Peer"
                    "BT $only"
                } else {
                    "BT $remaining riders linked"
                }
                updateState(TransportState.CONNECTED, label)
            }
        }
    }

    private fun dispatchIncomingFrame(endpointKey: String, rxBuf: ByteArray, frameLen: Int) {
        val v2 = intercomListener
        if (v2 != null) {
            if (v2.onRawFrameReceived(id, endpointKey, rxBuf, 0, frameLen)) {
                return
            }
            val packet = PacketProtocol.decode(rxBuf, frameLen) ?: return
            v2.onPacketReceivedFromPeer(id, endpointKey, packet)
            return
        }
        val packet = PacketProtocol.decode(rxBuf, frameLen) ?: return
        legacyListener?.onPacketReceived(id, packet)
    }

    @SuppressLint("MissingPermission")
    private fun collectBondedCandidates(adapter: BluetoothAdapter): List<BondedDeviceCandidate> {
        val bonded = runCatching { adapter.bondedDevices }.getOrNull().orEmpty()
        val result = ArrayList<BondedDeviceCandidate>(bonded.size)
        for (dev in bonded) {
            val mac = QrPayloadCodec.normalizeMacAddress(dev.address.orEmpty()) ?: continue
            val name = runCatching { dev.name }.getOrNull().orEmpty()
            val major = runCatching { dev.bluetoothClass?.majorDeviceClass }
                .getOrNull() ?: BluetoothClass.Device.Major.UNCATEGORIZED
            val uuids = runCatching {
                dev.uuids?.mapNotNull { it.uuid }?.toSet().orEmpty()
            }.getOrDefault(emptySet())
            result.add(
                BondedDeviceCandidate(
                    address = mac,
                    name = name,
                    majorDeviceClass = major,
                    cachedUuids = uuids
                )
            )
        }
        return result
    }

    @SuppressLint("MissingPermission", "HardwareIds")
    private fun publishHostQrInfo(adapter: BluetoothAdapter) {
        val rawAddr = runCatching { adapter.address }.getOrNull().orEmpty()
        val cleanMac = QrPayloadCodec.normalizeMacAddress(rawAddr)
            ?.takeIf { it != QrPayloadCodec.PLACEHOLDER_MAC }
            .orEmpty()
        if (cleanMac.isNotEmpty()) {
            intercomListener?.onQrConnectionInfoChanged(
                QrConnectionInfo(
                    transportId = id,
                    btAddress = cleanMac
                )
            )
        }
    }

    @SuppressLint("MissingPermission")
    private fun cancelDiscoveryIfPermitted(adapter: BluetoothAdapter) {
        val canScan = Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
            ContextCompat.checkSelfPermission(appContext, Manifest.permission.BLUETOOTH_SCAN) ==
            PackageManager.PERMISSION_GRANTED
        if (canScan) {
            runCatching { adapter.cancelDiscovery() }
        }
    }

    private fun hasBluetoothConnectPermission(): Boolean {
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
            ContextCompat.checkSelfPermission(appContext, Manifest.permission.BLUETOOTH_CONNECT) ==
            PackageManager.PERMISSION_GRANTED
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
            // Interrupted during stop()
        }
    }

    companion object {
        private const val TAG = "BluetoothRfcomm"
        private val DEFAULT_CLOCK: () -> Long = { System.currentTimeMillis() }
        private const val SERVICE_NAME_SECURE = "MotoHertzIntercom"
        private const val SERVICE_NAME_INSECURE = "MotoHertzIntercomOpen"

        /** Primary secure RFCOMM UUID (preserves v0.2.0 compatibility). */
        val APP_UUID: UUID = UUID.fromString("8a2e5c10-4b7d-4e92-9f31-6d0b3a4c7e12")
        val APP_UUID_SECURE: UUID = APP_UUID

        /** Secondary insecure RFCOMM UUID for OEM bonding/SDP quirk fallback. */
        val APP_UUID_INSECURE: UUID = UUID.fromString("8a2e5c11-4b7d-4e92-9f31-6d0b3a4c7e12")

        const val MAX_BT_CLIENTS: Int = 5
        const val DEFAULT_TX_QUEUE_CAPACITY: Int = 6
        const val CONNECT_WATCHDOG_SECURE_MS: Long = 4_500L
        const val CONNECT_WATCHDOG_INSECURE_MS: Long = 3_500L

        private const val READ_BUFFER_BYTES: Int = 2048
        private const val WRITE_BUFFER_BYTES: Int = 1024
        private const val MULTI_PEER_WARNING_CLIENT_COUNT: Int = 2
        private const val RECONNECT_INITIAL_MS: Long = 1_000L
        private const val RECONNECT_MAX_MS: Long = 8_000L

        // Standard Bluetooth Major Device Class constants (pure ints for JVM testability)
        const val MAJOR_CLASS_PHONE: Int = 0x0200
        const val MAJOR_CLASS_AUDIO_VIDEO: Int = 0x0400
        const val MAJOR_CLASS_PERIPHERAL: Int = 0x0500
        const val MAJOR_CLASS_IMAGING: Int = 0x0600
        const val MAJOR_CLASS_WEARABLE: Int = 0x0700
        const val MAJOR_CLASS_TOY: Int = 0x0800
        const val MAJOR_CLASS_HEALTH: Int = 0x0900

        /**
         * Returns `true` when [majorDeviceClass] is an explicitly excluded non-phone accessory
         * (TWS earbuds, helmet audio headsets, smartwatches, peripherals, etc.).
         */
        fun isExcludedAccessoryClass(majorDeviceClass: Int): Boolean = when (majorDeviceClass) {
            MAJOR_CLASS_AUDIO_VIDEO,
            MAJOR_CLASS_WEARABLE,
            MAJOR_CLASS_PERIPHERAL,
            MAJOR_CLASS_IMAGING,
            MAJOR_CLASS_TOY,
            MAJOR_CLASS_HEALTH -> true
            else -> false
        }

        /**
         * Pure, deterministic Client auto-probe ordering:
         * 1. Explicit QR / hint MAC (if valid & not placeholder)
         * 2. Last connected MAC (if valid & not placeholder)
         * 3. Bonded devices with cached MotoHertz UUID (excluding TWS/wearables)
         * 4. Bonded devices with `BluetoothClass.Device.Major.PHONE` ONLY
         *
         * Explicitly skips `AUDIO_VIDEO` (TWS earbuds/headsets), `WEARABLE` (smartwatches),
         * peripherals, computers, and uncategorized non-phone devices.
         */
        fun selectProbeCandidates(
            bondedDevices: List<BondedDeviceCandidate>,
            qrHintMac: String = "",
            lastConnectedMac: String = ""
        ): List<BondedDeviceCandidate> {
            val bondedByMac = LinkedHashMap<String, BondedDeviceCandidate>(bondedDevices.size)
            for (cand in bondedDevices) {
                val norm = QrPayloadCodec.normalizeMacAddress(cand.address) ?: continue
                if (norm == QrPayloadCodec.PLACEHOLDER_MAC) continue
                bondedByMac[norm] = cand.copy(address = norm)
            }

            val ordered = ArrayList<BondedDeviceCandidate>()
            val seen = HashSet<String>()

            fun addHintMac(rawMac: String) {
                val norm = QrPayloadCodec.normalizeMacAddress(rawMac) ?: return
                if (norm == QrPayloadCodec.PLACEHOLDER_MAC || !seen.add(norm)) return
                val existing = bondedByMac[norm]
                if (existing != null) {
                    if (!isExcludedAccessoryClass(existing.majorDeviceClass)) {
                        ordered.add(existing)
                    } else {
                        seen.remove(norm)
                    }
                } else {
                    ordered.add(
                        BondedDeviceCandidate(
                            address = norm,
                            name = "",
                            majorDeviceClass = MAJOR_CLASS_PHONE
                        )
                    )
                }
            }

            // Tier 1a: Explicit QR / Radar MAC hint
            addHintMac(qrHintMac)

            // Tier 1b: Last connected partner MAC
            addHintMac(lastConnectedMac)

            // Tier 2: Bonded devices carrying cached MotoHertz RFCOMM UUID (excluding accessories)
            for (cand in bondedByMac.values) {
                if (seen.contains(cand.address)) continue
                if (isExcludedAccessoryClass(cand.majorDeviceClass)) continue
                val hasMhUuid = cand.cachedUuids.contains(APP_UUID_SECURE) ||
                    cand.cachedUuids.contains(APP_UUID_INSECURE)
                if (hasMhUuid && seen.add(cand.address)) {
                    ordered.add(cand)
                }
            }

            // Tier 3: Remaining bonded Android PHONEs only
            for (cand in bondedByMac.values) {
                if (seen.contains(cand.address)) continue
                if (cand.majorDeviceClass == MAJOR_CLASS_PHONE && seen.add(cand.address)) {
                    ordered.add(cand)
                }
            }

            return ordered
        }
    }
}
