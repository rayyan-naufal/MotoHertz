package com.motohertz.intercom.transport

import com.motohertz.intercom.core.PacketProtocol
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * Orchestrates offline transports according to the user's [TransportPreset], enforcing:
 * - Room PIN session-tag validation (blocking both RX and TX audio until peer is verified)
 * - Low-overhead 2000 ms DTX heartbeats & RTT ping/pong
 * - Failover after 3 missed heartbeats (~6000 ms) once peer is linked, or [initialConnectTimeoutMs]
 *   while initially searching
 * - 15-second upgrade cooldown (anti-flap hysteresis) before probing a higher-priority transport
 * - Lock-free transport I/O and serialized FIFO start/stop lifecycle to avoid deadlocks and races
 */
class ConnectionManager(
    private val transports: Map<TransportId, Transport>,
    private val listener: ConnectionListener,
    private val clock: () -> Long = { System.nanoTime() / 1_000_000L },
    private val heartbeatIntervalMs: Long = DEFAULT_HEARTBEAT_INTERVAL_MS,
    private val missedHeartbeatsBeforeFailover: Int = DEFAULT_MISSED_HEARTBEATS_BEFORE_FAILOVER,
    private val initialConnectTimeoutMs: Long = DEFAULT_INITIAL_CONNECT_TIMEOUT_MS,
    private val upgradeCooldownMs: Long = DEFAULT_UPGRADE_COOLDOWN_MS,
    private val pingIntervalMs: Long = DEFAULT_PING_INTERVAL_MS,
    private val batteryTempProvider: () -> Float? = { null },
    private val autoTick: Boolean = true
) : TransportListener {

    interface ConnectionListener {
        fun onActiveTransportChanged(id: TransportId?, state: TransportState, detail: String)
        fun onPeerStatusChanged(peerConnected: Boolean, rttMs: Int?, peerTempC: Float?)
        fun onAudioPacketReceived(packet: PacketProtocol.Packet)
    }

    private data class StopWork(
        val byeTransport: Transport?,
        val byePacket: PacketProtocol.Packet?,
        val transportsToStop: List<Transport>
    )

    private val lock = Any()
    private var workerExecutor: ScheduledExecutorService? = null
    private var tickFuture: ScheduledFuture<*>? = null

    private var running: Boolean = false
    private var sessionGeneration: Long = 0L
    private var role: TransportRole = TransportRole.HOST
    private var pin: String = PacketProtocol.DEFAULT_PIN
    private var sessionTag: Int = PacketProtocol.pinToSessionTag(PacketProtocol.DEFAULT_PIN)
    private var orderedIds: List<TransportId> = emptyList()

    private var activeIndex: Int = -1
    private var activeStartedAtMs: Long = 0L
    private var activePeerVerified: Boolean = false
    private var activeLastPeerRxMs: Long = 0L
    private var activeLastHeartbeatSentMs: Long = 0L
    private var activeLastPingSentMs: Long = 0L
    private var lastPingNonce: Int = 0
    private var lastRttMs: Int? = null
    private var lastPeerTempC: Float? = null

    private var lastFailoverAtMs: Long = Long.MIN_VALUE
    private var probeIndex: Int? = null
    private var probeStartedAtMs: Long = 0L
    private var probeLastHeartbeatSentMs: Long = 0L

    private val failoverTimeoutMs: Long
        get() = heartbeatIntervalMs * missedHeartbeatsBeforeFailover

    val activeTransportId: TransportId?
        get() = synchronized(lock) { orderedIds.getOrNull(activeIndex) }

    val isPeerConnected: Boolean
        get() = synchronized(lock) { activePeerVerified }

    fun start(role: TransportRole, pin: String, preset: TransportPreset) {
        val stopPriorWork: StopWork?
        val primaryToStart: Transport?
        val startRole: TransportRole
        val startPin: String
        val gen: Long
        val primaryId: TransportId?

        synchronized(lock) {
            stopPriorWork = if (running) prepareStopLocked(notifyListener = false) else null

            this.role = role
            this.pin = PacketProtocol.normalizePin(pin)
            this.sessionTag = PacketProtocol.pinToSessionTag(this.pin)
            this.orderedIds = preset.orderedTransports().filter { transports.containsKey(it) }
            if (orderedIds.isEmpty()) {
                listener.onActiveTransportChanged(null, TransportState.ERROR, "No transport available")
                primaryToStart = null
                primaryId = null
                startRole = this.role
                startPin = this.pin
                gen = ++sessionGeneration
            } else {
                running = true
                gen = ++sessionGeneration
                activeIndex = 0
                lastFailoverAtMs = Long.MIN_VALUE
                probeIndex = null
                resetActiveMetrics(clock())

                if (autoTick) {
                    val exec = ensureExecutorLocked()
                    tickFuture = exec.scheduleWithFixedDelay(
                        { tick() },
                        TICK_INTERVAL_MS,
                        TICK_INTERVAL_MS,
                        TimeUnit.MILLISECONDS
                    )
                }

                primaryId = orderedIds[0]
                primaryToStart = transports.getValue(primaryId)
                startRole = this.role
                startPin = this.pin
                listener.onActiveTransportChanged(primaryId, TransportState.STARTING, "Starting ${primaryId.label}")
                listener.onPeerStatusChanged(false, null, null)
            }
        }

        if (stopPriorWork != null) {
            dispatchLifecycle { executeStopWork(stopPriorWork) }
        }
        if (primaryToStart != null && primaryId != null) {
            dispatchLifecycle {
                if (isCurrentGeneration(gen)) {
                    primaryToStart.start(startRole, startPin, this)
                }
            }
        }
    }

    fun sendAudio(packet: PacketProtocol.Packet): Boolean {
        val transport = synchronized(lock) {
            if (!running || !activePeerVerified) return false
            val id = orderedIds.getOrNull(activeIndex) ?: return false
            transports[id]
        } ?: return false
        return transport.send(packet)
    }

    fun stop() {
        val work = synchronized(lock) {
            prepareStopLocked(notifyListener = true)
        }
        if (work != null) {
            dispatchLifecycle { executeStopWork(work) }
        }
    }

    /**
     * Permanently stops the manager and releases its background worker thread (call on Service destroy).
     */
    fun shutdown() {
        stop()
        val exec = synchronized(lock) {
            val e = workerExecutor
            workerExecutor = null
            e
        }
        exec?.shutdown()
    }

    private fun prepareStopLocked(notifyListener: Boolean): StopWork? {
        if (!running) return null
        running = false
        sessionGeneration++

        tickFuture?.cancel(false)
        tickFuture = null

        val currentId = orderedIds.getOrNull(activeIndex)
        val byeTransport = if (currentId != null && activePeerVerified) transports[currentId] else null
        val byePacket = if (byeTransport != null) {
            PacketProtocol.Packet(
                type = PacketProtocol.TYPE_BYE,
                timestampMs = clock().toInt(),
                payload = PacketProtocol.buildByePayload(sessionTag)
            )
        } else {
            null
        }
        val toStop = orderedIds.mapNotNull { transports[it] }

        activeIndex = -1
        probeIndex = null
        activePeerVerified = false
        lastRttMs = null
        lastPeerTempC = null

        if (notifyListener) {
            listener.onPeerStatusChanged(false, null, null)
            listener.onActiveTransportChanged(null, TransportState.STOPPED, "Session stopped")
        }

        return StopWork(byeTransport, byePacket, toStop)
    }

    private fun executeStopWork(work: StopWork) {
        if (work.byeTransport != null && work.byePacket != null) {
            runCatching { work.byeTransport.send(work.byePacket) }
        }
        for (t in work.transportsToStop) {
            runCatching { t.stop() }
        }
    }

    /**
     * Advances heartbeat, RTT ping, failover, and anti-flap upgrade-probe state machines.
     * Invoked periodically when [autoTick] is true, or manually in deterministic unit tests.
     */
    fun tick() {
        val actions = mutableListOf<() -> Unit>()

        synchronized(lock) {
            if (!running) return
            val now = clock()
            val gen = sessionGeneration
            val activeId = orderedIds.getOrNull(activeIndex) ?: return
            val activeTransport = transports[activeId] ?: return

            // 1. Periodic heartbeat & RTT ping on active transport
            if (activeTransport.state == TransportState.CONNECTED) {
                if (now - activeLastHeartbeatSentMs >= heartbeatIntervalMs) {
                    val pkt = createHeartbeatPacket(now)
                    activeLastHeartbeatSentMs = now
                    actions.add { activeTransport.send(pkt) }
                }
                if (activePeerVerified && now - activeLastPingSentMs >= pingIntervalMs) {
                    val pkt = createPingPacket(now)
                    activeLastPingSentMs = now
                    actions.add { activeTransport.send(pkt) }
                }
            }

            // 2. Check active peer timeout / error for failover
            val canFailover = orderedIds.size > 1 && activeIndex + 1 < orderedIds.size
            if (activePeerVerified) {
                if (now - activeLastPeerRxMs >= failoverTimeoutMs) {
                    activePeerVerified = false
                    lastRttMs = null
                    listener.onPeerStatusChanged(false, null, lastPeerTempC)
                    if (canFailover) {
                        collectFailoverLocked(now, "Peer timeout on ${activeId.label}", gen, actions)
                        // Execute collected actions after releasing lock
                        return@synchronized
                    }
                }
            } else if (canFailover) {
                val timedOutWithoutPeer = now - activeStartedAtMs >= initialConnectTimeoutMs
                val fatalError = activeTransport.state == TransportState.ERROR
                if (fatalError || timedOutWithoutPeer) {
                    val reason = if (fatalError) "${activeId.label} unavailable" else "${activeId.label} timeout"
                    collectFailoverLocked(now, reason, gen, actions)
                    return@synchronized
                }
            }

            // 3. Anti-flap upgrade probe back to highest-priority transport (index 0)
            if (activeIndex > 0) {
                val pIdx = probeIndex
                if (pIdx == null) {
                    if (now - lastFailoverAtMs >= upgradeCooldownMs) {
                        collectStartUpgradeProbeLocked(now, gen, actions)
                    }
                } else {
                    val probeId = orderedIds[pIdx]
                    val probeTransport = transports[probeId]
                    if (probeTransport == null ||
                        probeTransport.state == TransportState.ERROR ||
                        now - probeStartedAtMs >= initialConnectTimeoutMs
                    ) {
                        collectStopUpgradeProbeLocked(now, actions)
                    } else if (probeTransport.state == TransportState.CONNECTED &&
                        now - probeLastHeartbeatSentMs >= heartbeatIntervalMs
                    ) {
                        val pkt = createHeartbeatPacket(now)
                        probeLastHeartbeatSentMs = now
                        actions.add { probeTransport.send(pkt) }
                    }
                }
            }
        }

        for (action in actions) {
            action()
        }
    }

    override fun onTransportStateChanged(id: TransportId, state: TransportState, detail: String) {
        var heartbeatToSend: Pair<Transport, PacketProtocol.Packet>? = null
        synchronized(lock) {
            if (!running) return
            val activeId = orderedIds.getOrNull(activeIndex)
            val probeId = probeIndex?.let { orderedIds.getOrNull(it) }

            if (id == activeId) {
                listener.onActiveTransportChanged(id, state, detail)
                if (state == TransportState.CONNECTED) {
                    val now = clock()
                    activeLastHeartbeatSentMs = now
                    val t = transports[id]
                    if (t != null) {
                        heartbeatToSend = t to createHeartbeatPacket(now)
                    }
                } else if (state == TransportState.ERROR || state == TransportState.STOPPED) {
                    if (activePeerVerified) {
                        activePeerVerified = false
                        lastRttMs = null
                        listener.onPeerStatusChanged(false, null, lastPeerTempC)
                    }
                }
            } else if (id == probeId && state == TransportState.CONNECTED) {
                val now = clock()
                probeLastHeartbeatSentMs = now
                val t = transports[id]
                if (t != null) {
                    heartbeatToSend = t to createHeartbeatPacket(now)
                }
            }
        }

        heartbeatToSend?.let { (t, pkt) ->
            dispatchLifecycle { t.send(pkt) }
        }
    }

    override fun onPacketReceived(id: TransportId, packet: PacketProtocol.Packet) {
        var audioToDeliver: PacketProtocol.Packet? = null
        var pongToSend: Pair<Transport, PacketProtocol.Packet>? = null
        var oldTransportToStop: Transport? = null

        synchronized(lock) {
            if (!running) return
            val now = clock()
            val activeId = orderedIds.getOrNull(activeIndex)
            val probeId = probeIndex?.let { orderedIds.getOrNull(it) }

            if (id != activeId && id != probeId) return

            when (packet.type) {
                PacketProtocol.TYPE_HEARTBEAT -> {
                    val hb = PacketProtocol.parseHeartbeatPayload(packet.payload) ?: return
                    if (hb.sessionTag != sessionTag) return // PIN mismatch -> drop

                    if (id == probeId) {
                        oldTransportToStop = promoteProbeToActiveLocked(now, hb.batteryTempC)
                    } else {
                        markPeerAliveLocked(now, hb.batteryTempC)
                    }
                }

                PacketProtocol.TYPE_PING -> {
                    val ping = PacketProtocol.parsePingPayload(packet.payload) ?: return
                    if (ping.sessionTag != sessionTag) return
                    val pong = PacketProtocol.Packet(
                        type = PacketProtocol.TYPE_PONG,
                        timestampMs = now.toInt(),
                        payload = PacketProtocol.buildPingPayload(sessionTag, ping.nonce)
                    )
                    val target = transports[id]
                    if (target != null) {
                        pongToSend = target to pong
                    }

                    if (id == probeId) {
                        oldTransportToStop = promoteProbeToActiveLocked(now, null)
                    } else {
                        markPeerAliveLocked(now, null)
                    }
                }

                PacketProtocol.TYPE_PONG -> {
                    val pong = PacketProtocol.parsePingPayload(packet.payload) ?: return
                    if (pong.sessionTag != sessionTag) return
                    if (id == probeId) {
                        oldTransportToStop = promoteProbeToActiveLocked(now, null)
                    } else {
                        if (pong.nonce == lastPingNonce && activeLastPingSentMs > 0L) {
                            lastRttMs = (now - activeLastPingSentMs).coerceIn(0L, 9_999L).toInt()
                        }
                        markPeerAliveLocked(now, null)
                    }
                }

                PacketProtocol.TYPE_BYE -> {
                    val tag = PacketProtocol.parseByeSessionTag(packet.payload) ?: return
                    if (tag != sessionTag) return
                    if (id == activeId && activePeerVerified) {
                        activePeerVerified = false
                        lastRttMs = null
                        listener.onPeerStatusChanged(false, null, lastPeerTempC)
                    }
                }

                PacketProtocol.TYPE_AUDIO_ADPCM, PacketProtocol.TYPE_AUDIO_OPUS -> {
                    if (id == activeId && activePeerVerified) {
                        activeLastPeerRxMs = now
                        audioToDeliver = packet
                    }
                }
            }
        }

        pongToSend?.let { (target, pong) ->
            dispatchLifecycle { target.send(pong) }
        }
        oldTransportToStop?.let { old ->
            dispatchLifecycle { runCatching { old.stop() } }
        }
        audioToDeliver?.let { listener.onAudioPacketReceived(it) }
    }

    private fun markPeerAliveLocked(now: Long, peerTempC: Float?) {
        val wasVerified = activePeerVerified
        activePeerVerified = true
        activeLastPeerRxMs = now
        if (peerTempC != null) {
            lastPeerTempC = peerTempC
        }
        if (!wasVerified || peerTempC != null || lastRttMs != null) {
            listener.onPeerStatusChanged(true, lastRttMs, lastPeerTempC)
        }
    }

    private fun collectFailoverLocked(
        now: Long,
        reason: String,
        gen: Long,
        actions: MutableList<() -> Unit>
    ) {
        val probeToStop = probeIndex?.let { idx -> transports[orderedIds[idx]] }
        probeIndex = null

        val oldId = orderedIds[activeIndex]
        val oldToStop = transports[oldId]

        activeIndex++
        lastFailoverAtMs = now
        resetActiveMetrics(now)

        val nextId = orderedIds[activeIndex]
        val nextTransport = transports[nextId]
        val currentRole = role
        val currentPin = pin

        listener.onActiveTransportChanged(nextId, TransportState.STARTING, "Fallback: $reason")
        listener.onPeerStatusChanged(false, null, null)

        actions.add {
            probeToStop?.let { runCatching { it.stop() } }
            oldToStop?.let { runCatching { it.stop() } }
            if (nextTransport != null && isCurrentGeneration(gen)) {
                nextTransport.start(currentRole, currentPin, this)
            }
        }
    }

    private fun collectStartUpgradeProbeLocked(
        now: Long,
        gen: Long,
        actions: MutableList<() -> Unit>
    ) {
        val targetIndex = 0
        if (targetIndex == activeIndex) return
        val probeId = orderedIds[targetIndex]
        val probeTransport = transports[probeId] ?: return
        probeIndex = targetIndex
        probeStartedAtMs = now
        probeLastHeartbeatSentMs = 0L
        val currentRole = role
        val currentPin = pin
        actions.add {
            if (isCurrentGeneration(gen)) {
                probeTransport.start(currentRole, currentPin, this)
            }
        }
    }

    private fun collectStopUpgradeProbeLocked(now: Long, actions: MutableList<() -> Unit>) {
        val idx = probeIndex ?: return
        probeIndex = null
        val probeToStop = transports[orderedIds[idx]]
        // Enforce full cooldown before trying again to prevent battery-draining radio flap
        lastFailoverAtMs = now
        if (probeToStop != null) {
            actions.add { runCatching { probeToStop.stop() } }
        }
    }

    private fun promoteProbeToActiveLocked(now: Long, peerTempC: Float?): Transport? {
        val newIdx = probeIndex ?: return null
        val oldId = orderedIds.getOrNull(activeIndex)
        probeIndex = null

        val oldTransport = oldId?.let { transports[it] }

        activeIndex = newIdx
        activeStartedAtMs = now
        activePeerVerified = true
        activeLastPeerRxMs = now
        activeLastHeartbeatSentMs = now
        activeLastPingSentMs = 0L
        lastRttMs = null
        if (peerTempC != null) {
            lastPeerTempC = peerTempC
        }

        val promotedId = orderedIds[newIdx]
        val promotedState = transports[promotedId]?.state ?: TransportState.CONNECTED
        listener.onActiveTransportChanged(promotedId, promotedState, "Upgraded to ${promotedId.label}")
        listener.onPeerStatusChanged(true, lastRttMs, lastPeerTempC)
        return oldTransport
    }

    private fun resetActiveMetrics(now: Long) {
        activeStartedAtMs = now
        activePeerVerified = false
        activeLastPeerRxMs = 0L
        activeLastHeartbeatSentMs = 0L
        activeLastPingSentMs = 0L
        lastRttMs = null
        lastPeerTempC = null
    }

    private fun ensureExecutorLocked(): ScheduledExecutorService {
        val existing = workerExecutor
        if (existing != null && !existing.isShutdown) return existing
        return Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "MotoHertz-ConnMgr").apply { isDaemon = true }
        }.also { workerExecutor = it }
    }

    private fun dispatchLifecycle(action: () -> Unit) {
        val exec = synchronized(lock) {
            if (autoTick) ensureExecutorLocked() else null
        }
        if (exec != null && !exec.isShutdown) {
            runCatching { exec.execute(action) }.onFailure { action() }
        } else {
            action()
        }
    }

    private fun isCurrentGeneration(gen: Long): Boolean = synchronized(lock) {
        running && sessionGeneration == gen
    }

    private fun createHeartbeatPacket(now: Long): PacketProtocol.Packet {
        return PacketProtocol.Packet(
            type = PacketProtocol.TYPE_HEARTBEAT,
            timestampMs = now.toInt(),
            payload = PacketProtocol.buildHeartbeatPayload(sessionTag, batteryTempProvider())
        )
    }

    private fun createPingPacket(now: Long): PacketProtocol.Packet {
        lastPingNonce = (lastPingNonce + 1) and 0x7FFFFFFF
        return PacketProtocol.Packet(
            type = PacketProtocol.TYPE_PING,
            timestampMs = now.toInt(),
            payload = PacketProtocol.buildPingPayload(sessionTag, lastPingNonce)
        )
    }

    companion object {
        const val DEFAULT_HEARTBEAT_INTERVAL_MS: Long = 2_000L
        const val DEFAULT_MISSED_HEARTBEATS_BEFORE_FAILOVER: Int = 3
        const val DEFAULT_INITIAL_CONNECT_TIMEOUT_MS: Long = 12_000L
        const val DEFAULT_UPGRADE_COOLDOWN_MS: Long = 15_000L
        const val DEFAULT_PING_INTERVAL_MS: Long = 4_000L
        private const val TICK_INTERVAL_MS: Long = 500L
    }
}
