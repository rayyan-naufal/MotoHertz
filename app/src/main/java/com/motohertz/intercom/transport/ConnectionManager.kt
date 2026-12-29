package com.motohertz.intercom.transport

import com.motohertz.intercom.core.PacketProtocol
import com.motohertz.intercom.domain.DiagnosticCode
import com.motohertz.intercom.domain.DiagnosticEvent
import com.motohertz.intercom.domain.DiagnosticSeverity
import com.motohertz.intercom.domain.QuickFixAction
import com.motohertz.intercom.domain.RoomSessionManager
import com.motohertz.intercom.domain.ThermalTier
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * Multi-transport orchestrator v2 supporting any subset of `LAN_UDP`, `WIFI_DIRECT`,
 * `BLUETOOTH_RFCOMM`, and `INTERNET_RELAY`.
 *
 * Key v2 capabilities:
 * - Fast-skips `UNCONFIGURED` and precondition-unmet transports in 0 ms without waiting out
 *   connect timeouts.
 * - Circular recovery ring with exponential backoff (`3s -> 6s -> 12s -> 15s`) so the session
 *   NEVER gets permanently stranded in `ERROR`.
 * - Instant radio-change wakeup hook ([onRadioEnvironmentChanged]) when OS Wi-Fi, Bluetooth,
 *   or Network state recovers.
 * - Make-before-break upgrade probing with escalating anti-flap cooldown (`15s -> 30s -> 60s -> 120s`)
 *   and automatic pause when [ThermalTier.ECO] or battery temp >= `42.0°C`.
 * - Bounded diagnostics timeline (`StateFlow<List<DiagnosticEvent>>`, max 60 events), active
 *   `QuickFixAction` stream, dynamic Host `QrConnectionInfo` aggregation, and seamless integration
 *   with [RoomSessionManager] (while keeping full v0.2.0 compatibility with `IntercomService`).
 */
class ConnectionManager(
    private val transports: Map<TransportId, Transport>,
    private val listener: ConnectionListener,
    private val clock: () -> Long = DEFAULT_CLOCK,
    private val heartbeatIntervalMs: Long = DEFAULT_HEARTBEAT_INTERVAL_MS,
    private val missedHeartbeatsBeforeFailover: Int = DEFAULT_MISSED_HEARTBEATS_BEFORE_FAILOVER,
    private val initialConnectTimeoutMs: Long = DEFAULT_INITIAL_CONNECT_TIMEOUT_MS,
    private val upgradeCooldownMs: Long = DEFAULT_UPGRADE_COOLDOWN_MS,
    private val pingIntervalMs: Long = DEFAULT_PING_INTERVAL_MS,
    private val batteryTempProvider: () -> Float? = { null },
    private val autoTick: Boolean = true,
    private val maxUpgradeCooldownMs: Long = DEFAULT_MAX_UPGRADE_COOLDOWN_MS,
    private val recoveryBackoffInitialMs: Long = DEFAULT_RECOVERY_BACKOFF_INITIAL_MS,
    private val recoveryBackoffMaxMs: Long = DEFAULT_RECOVERY_BACKOFF_MAX_MS,
    private val thermalTierProvider: () -> ThermalTier = { ThermalTier.NORMAL },
    roomSessionManager: RoomSessionManager? = null,
    private val perTransportConnectTimeoutsMs: Map<TransportId, Long> = emptyMap()
) : IntercomTransportListener, RoomSessionManager.PacketSender {

    private val isDefaultClock: Boolean = (clock === DEFAULT_CLOCK)
    private fun nowMs(): Long = if (isDefaultClock) System.nanoTime() / 1_000_000L else clock()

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

    @Volatile
    private var roomSession: RoomSessionManager? = null

    private val _diagnostics = MutableStateFlow<List<DiagnosticEvent>>(emptyList())
    val diagnostics: StateFlow<List<DiagnosticEvent>> = _diagnostics.asStateFlow()

    private val _activeQuickFixes = MutableStateFlow<List<QuickFixAction>>(emptyList())
    val activeQuickFixes: StateFlow<List<QuickFixAction>> = _activeQuickFixes.asStateFlow()

    private val _qrConnectionInfo = MutableStateFlow<Map<TransportId, QrConnectionInfo>>(emptyMap())
    val qrConnectionInfo: StateFlow<Map<TransportId, QrConnectionInfo>> = _qrConnectionInfo.asStateFlow()

    private val diagnosticBuffer = ArrayDeque<DiagnosticEvent>(MAX_DIAGNOSTICS_EVENTS + 1)
    private val quickFixesByTransport = LinkedHashMap<TransportId?, LinkedHashSet<QuickFixAction>>()
    private val qrInfoMap = LinkedHashMap<TransportId, QrConnectionInfo>()
    private val rawRxHeaderScratch = ThreadLocal.withInitial { PacketProtocol.PacketHeader() }

    private var running: Boolean = false
    private var sessionGeneration: Long = 0L
    private var role: TransportRole = TransportRole.HOST
    private var pin: String = PacketProtocol.DEFAULT_PIN
    private var sessionTag: Int = PacketProtocol.pinToSessionTag(PacketProtocol.DEFAULT_PIN)
    private var currentHints: TransportHints = TransportHints()
    private var currentLocalPeerId: Int = PacketProtocol.SENDER_UNASSIGNED
    private var orderedIds: List<TransportId> = emptyList()
    private val unconfiguredIds = HashSet<TransportId>()

    private var activeIndex: Int = -1
    private var activeStartedAtMs: Long = 0L
    private var activePeerVerified: Boolean = false
    private var activeVerifiedSinceMs: Long = Long.MIN_VALUE
    private var activeLastPeerRxMs: Long = 0L
    private var activeLastHeartbeatSentMs: Long = 0L
    private var activeLastPingSentMs: Long = 0L
    private var lastPingNonce: Int = 0
    private var lastRttMs: Int? = null
    private var lastPeerTempC: Float? = null

    private var lastFailoverAtMs: Long = Long.MIN_VALUE
    private var currentUpgradeCooldownMs: Long = upgradeCooldownMs
    private var probeIndex: Int? = null
    private var probeStartedAtMs: Long = 0L
    private var probeLastHeartbeatSentMs: Long = 0L
    private var thermalProbePauseNotified: Boolean = false

    private var recoveryScheduledAtMs: Long = Long.MIN_VALUE
    private var currentRecoveryBackoffMs: Long = recoveryBackoffInitialMs
    private var pendingRecoveryTargetIndex: Int? = null

    private val failoverTimeoutMs: Long
        get() = heartbeatIntervalMs * missedHeartbeatsBeforeFailover

    override val activeTransportId: TransportId?
        get() = synchronized(lock) { orderedIds.getOrNull(activeIndex) }

    val isPeerConnected: Boolean
        get() = synchronized(lock) { activePeerVerified }

    val currentUpgradeProbeCooldownMs: Long
        get() = synchronized(lock) { currentUpgradeCooldownMs }

    init {
        if (roomSessionManager != null) {
            attachRoomSessionManager(roomSessionManager)
        }
    }

    fun attachRoomSessionManager(manager: RoomSessionManager?) {
        roomSession = manager
        manager?.attachSender(this)
    }

    /**
     * v0.2.0 & v2 preset start entry point.
     */
    fun start(
        role: TransportRole,
        pin: String,
        preset: TransportPreset,
        hints: TransportHints = TransportHints(),
        localPeerId: Int = PacketProtocol.SENDER_UNASSIGNED
    ) {
        start(
            role = role,
            pin = pin,
            orderedTransports = preset.orderedTransports(),
            hints = hints,
            localPeerId = localPeerId
        )
    }

    /**
     * v2 explicit ordered-transport start entry point (e.g. from `AppPrefs.effectiveOrderedTransports()`).
     */
    fun start(
        role: TransportRole,
        pin: String,
        orderedTransports: List<TransportId>,
        hints: TransportHints = TransportHints(),
        localPeerId: Int = PacketProtocol.SENDER_UNASSIGNED
    ) {
        val stopPriorWork: StopWork?
        var primaryToStart: Transport? = null
        var startConfig: TransportStartConfig? = null
        val gen: Long
        val emittedDiag = ArrayList<DiagnosticEvent>()
        var notifyUnavail = false

        synchronized(lock) {
            stopPriorWork = if (running) prepareStopLocked(notifyListener = false) else null

            this.role = role
            this.pin = PacketProtocol.normalizePin(pin)
            this.sessionTag = PacketProtocol.pinToSessionTag(this.pin)
            this.currentHints = hints
            this.currentLocalPeerId = localPeerId
            this.orderedIds = orderedTransports.distinct().filter { transports.containsKey(it) }
            this.unconfiguredIds.clear()
            this.qrInfoMap.clear()
            this.quickFixesByTransport.clear()

            val now = clock()
            if (orderedIds.isEmpty()) {
                listener.onActiveTransportChanged(null, TransportState.ERROR, "No transport available")
                gen = ++sessionGeneration
                notifyUnavail = true
            } else {
                running = true
                gen = ++sessionGeneration
                lastFailoverAtMs = Long.MIN_VALUE
                currentUpgradeCooldownMs = upgradeCooldownMs
                currentRecoveryBackoffMs = recoveryBackoffInitialMs
                recoveryScheduledAtMs = Long.MIN_VALUE
                pendingRecoveryTargetIndex = null
                probeIndex = null
                thermalProbePauseNotified = false

                if (autoTick) {
                    val exec = ensureExecutorLocked()
                    tickFuture = exec.scheduleWithFixedDelay(
                        { tick() },
                        TICK_INTERVAL_MS,
                        TICK_INTERVAL_MS,
                        TimeUnit.MILLISECONDS
                    )
                }

                // Fast-skip precondition-unmet or UNCONFIGURED transports in 0 ms
                val selectedIdx = findFirstEligibleIndexLocked(startFrom = 0, now = now, skippedDiags = emittedDiag)
                if (selectedIdx != null) {
                    activeIndex = selectedIdx
                    resetActiveMetrics(now)
                    val primaryId = orderedIds[selectedIdx]
                    primaryToStart = transports.getValue(primaryId)
                    startConfig = buildStartConfigLocked()
                    listener.onActiveTransportChanged(
                        primaryId,
                        TransportState.STARTING,
                        "Starting ${primaryId.label}"
                    )
                    listener.onPeerStatusChanged(false, null, null)
                } else {
                    // All configured transports currently unavailable -> park in circular backoff (never stuck ERROR)
                    activeIndex = 0
                    resetActiveMetrics(now)
                    val firstId = orderedIds[0]
                    recoveryScheduledAtMs = now + currentRecoveryBackoffMs
                    pendingRecoveryTargetIndex = 0
                    listener.onActiveTransportChanged(
                        firstId,
                        TransportState.SEARCHING,
                        "Waiting for radio availability (retrying in ${currentRecoveryBackoffMs / 1000}s)"
                    )
                    listener.onPeerStatusChanged(false, null, null)
                }
            }
        }

        _qrConnectionInfo.value = emptyMap()
        if (notifyUnavail) {
            _activeQuickFixes.value = emptyList()
            return
        }
        for (ev in emittedDiag) recordDiagnostic(ev)
        publishQuickFixes()

        if (stopPriorWork != null) {
            dispatchLifecycle { executeStopWork(stopPriorWork) }
        }
        val toStart = primaryToStart
        val cfg = startConfig
        if (toStart != null && cfg != null) {
            dispatchLifecycle {
                if (isCurrentGeneration(gen)) {
                    startTransport(toStart, cfg)
                }
            }
        }
    }

    /**
     * Instant wakeup hook invoked by Android OS radio/network broadcasts
     * (Wi-Fi turned on, Bluetooth enabled/bonded, cellular/Wi-Fi network available).
     * Clears backoff and immediately evaluates recovery or higher-priority transport eligibility.
     */
    fun onRadioEnvironmentChanged() {
        val actions = ArrayList<() -> Unit>()
        var shouldDispatchTick = false

        synchronized(lock) {
            if (!running || orderedIds.isEmpty()) return
            val now = clock()
            val gen = sessionGeneration
            unconfiguredIds.clear()
            currentRecoveryBackoffMs = recoveryBackoffInitialMs
            currentUpgradeCooldownMs = upgradeCooldownMs
            recoveryScheduledAtMs = Long.MIN_VALUE

            val activeId = orderedIds.getOrNull(activeIndex)
            val activeTransport = activeId?.let { transports[it] }

            val needsImmediateRecovery =
                pendingRecoveryTargetIndex != null ||
                    activeTransport == null ||
                    activeTransport.state == TransportState.ERROR ||
                    activeTransport.state == TransportState.UNCONFIGURED ||
                    activeTransport.state == TransportState.STOPPED

            if (needsImmediateRecovery) {
                val diagList = ArrayList<DiagnosticEvent>()
                val targetIdx = findFirstEligibleIndexLocked(0, now, diagList)
                if (targetIdx != null) {
                    pendingRecoveryTargetIndex = null
                    collectSwitchToIndexLocked(
                        targetIndex = targetIdx,
                        now = now,
                        reason = "Radio environment updated",
                        gen = gen,
                        actions = actions,
                        isFailover = false
                    )
                }
            } else if (!activePeerVerified && activeIndex > 0) {
                // Searching on a lower-priority transport while a higher-priority radio just turned ON
                val diagList = ArrayList<DiagnosticEvent>()
                val betterIdx = findHighestEligibleBelowLocked(activeIndex, now, diagList)
                if (betterIdx != null) {
                    collectSwitchToIndexLocked(
                        targetIndex = betterIdx,
                        now = now,
                        reason = "${orderedIds[betterIdx].label} became available",
                        gen = gen,
                        actions = actions,
                        isFailover = false
                    )
                }
            } else if (autoTick) {
                shouldDispatchTick = true
            }
        }

        for (action in actions) {
            if (autoTick) {
                dispatchLifecycle(action)
            } else {
                action()
            }
        }
        if (shouldDispatchTick) {
            dispatchLifecycle { tick() }
        }
    }

    fun sendAudio(packet: PacketProtocol.Packet): Boolean {
        val transport = synchronized(lock) {
            if (!running) return false
            val allowTx = activePeerVerified || (roomSession?.isJoined?.value == true)
            if (!allowTx) return false
            val id = orderedIds.getOrNull(activeIndex) ?: return false
            transports[id]
        } ?: return false
        return if (transport is IntercomTransport) {
            transport.broadcast(packet)
        } else {
            transport.send(packet)
        }
    }

    /**
     * Zero-allocation audio TX helper for pre-encoded ADPCM buffers.
     */
    fun sendAudioRaw(
        data: ByteArray,
        offset: Int = 0,
        length: Int = data.size - offset,
        urgent: Boolean = false
    ): Boolean {
        val transport = synchronized(lock) {
            if (!running) return false
            val allowTx = activePeerVerified || (roomSession?.isJoined?.value == true)
            if (!allowTx) return false
            val id = orderedIds.getOrNull(activeIndex) ?: return false
            transports[id]
        } ?: return false
        return if (transport is IntercomTransport) {
            transport.broadcastRaw(data, offset, length, urgent, excludePeerId = null)
        } else {
            val pkt = PacketProtocol.decode(data, length, offset) ?: return false
            transport.send(pkt)
        }
    }

    // -------------------------------------------------------------------------
    // RoomSessionManager.PacketSender implementation
    // -------------------------------------------------------------------------

    override fun bindPeerEndpoint(peerId: Int, endpointKey: String) {
        val t = currentActiveIntercomTransport() ?: return
        t.bindPeerEndpoint(peerId, endpointKey)
    }

    override fun unbindPeer(peerId: Int) {
        val t = currentActiveIntercomTransport() ?: return
        t.unbindPeer(peerId)
    }

    override fun sendToPeer(peerId: Int, packet: PacketProtocol.Packet): Boolean {
        val t = currentActiveTransport() ?: return false
        return if (t is IntercomTransport) t.sendToPeer(peerId, packet) else t.send(packet)
    }

    override fun sendToEndpoint(endpointKey: String, packet: PacketProtocol.Packet): Boolean {
        val t = currentActiveTransport() ?: return false
        return if (t is IntercomTransport) t.sendToEndpoint(endpointKey, packet) else t.send(packet)
    }

    override fun broadcast(packet: PacketProtocol.Packet, excludePeerId: Int?): Boolean {
        val t = currentActiveTransport() ?: return false
        return if (t is IntercomTransport) t.broadcast(packet, excludePeerId) else t.send(packet)
    }

    override fun broadcastRaw(
        data: ByteArray,
        offset: Int,
        length: Int,
        urgent: Boolean,
        excludePeerId: Int?
    ): Boolean {
        val t = currentActiveTransport() ?: return false
        return if (t is IntercomTransport) {
            t.broadcastRaw(data, offset, length, urgent, excludePeerId)
        } else {
            val pkt = PacketProtocol.decode(data, length, offset) ?: return false
            t.send(pkt)
        }
    }

    fun stop() {
        val work = synchronized(lock) {
            prepareStopLocked(notifyListener = true)
        }
        _qrConnectionInfo.value = emptyMap()
        _activeQuickFixes.value = emptyList()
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

    fun clearDiagnostics() {
        synchronized(lock) {
            diagnosticBuffer.clear()
            quickFixesByTransport.clear()
        }
        _diagnostics.value = emptyList()
        _activeQuickFixes.value = emptyList()
    }

    private fun prepareStopLocked(notifyListener: Boolean): StopWork? {
        if (!running) return null
        running = false
        sessionGeneration++

        tickFuture?.cancel(false)
        tickFuture = null

        val currentId = orderedIds.getOrNull(activeIndex)
        val byeTransport = if (currentId != null && activePeerVerified && roomSession == null) {
            transports[currentId]
        } else {
            null
        }
        val byePacket = if (byeTransport != null) {
            PacketProtocol.Packet(
                type = PacketProtocol.TYPE_BYE,
                flags = PacketProtocol.FLAG_URGENT,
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
        activeVerifiedSinceMs = Long.MIN_VALUE
        lastRttMs = null
        lastPeerTempC = null
        recoveryScheduledAtMs = Long.MIN_VALUE
        pendingRecoveryTargetIndex = null
        quickFixesByTransport.clear()
        qrInfoMap.clear()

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
     * Advances heartbeats, RTT pings, failover, circular backoff recovery, and anti-flap upgrade
     * probes. Invoked periodically when [autoTick] is true, or manually in unit tests.
     */
    fun tick() {
        val actions = ArrayList<() -> Unit>()
        val emittedDiags = ArrayList<DiagnosticEvent>()
        var shouldTickSession = false

        synchronized(lock) {
            if (!running) return
            val now = clock()
            val gen = sessionGeneration
            shouldTickSession = (roomSession != null)

            // 0. Check pending circular recovery backoff timer
            if (recoveryScheduledAtMs != Long.MIN_VALUE) {
                if (now >= recoveryScheduledAtMs) {
                    recoveryScheduledAtMs = Long.MIN_VALUE
                    val startSearchFrom = pendingRecoveryTargetIndex ?: 0
                    pendingRecoveryTargetIndex = null
                    val nextEligible = findNextEligibleCircularLocked(
                        startInclusive = startSearchFrom,
                        now = now,
                        skippedDiags = emittedDiags
                    )
                    if (nextEligible != null) {
                        currentRecoveryBackoffMs = minOf(
                            currentRecoveryBackoffMs * 2,
                            recoveryBackoffMaxMs
                        )
                        collectSwitchToIndexLocked(
                            targetIndex = nextEligible,
                            now = now,
                            reason = "Recovering connection",
                            gen = gen,
                            actions = actions,
                            isFailover = false
                        )
                    } else {
                        // Still no eligible radio -> reschedule exponential backoff
                        currentRecoveryBackoffMs = minOf(
                            currentRecoveryBackoffMs * 2,
                            recoveryBackoffMaxMs
                        )
                        recoveryScheduledAtMs = now + currentRecoveryBackoffMs
                        pendingRecoveryTargetIndex = 0
                    }
                }
                return@synchronized
            }

            val activeId = orderedIds.getOrNull(activeIndex) ?: return
            val activeTransport = transports[activeId] ?: return

            // Reset escalating upgrade cooldown once connection has stayed healthy >= 60s
            if (activePeerVerified &&
                activeVerifiedSinceMs != Long.MIN_VALUE &&
                now - activeVerifiedSinceMs >= STABLE_COOLDOWN_RESET_MS
            ) {
                currentUpgradeCooldownMs = upgradeCooldownMs
            }

            // 1. Standalone v0.2.0-compatible heartbeat & RTT ping (skipped when RoomSessionManager owns control plane)
            if (roomSession == null && activeTransport.state == TransportState.CONNECTED) {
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

            // 2. Active transport failure / UNCONFIGURED / peer timeout -> failover or circular recovery
            val connectTimeout = connectTimeoutFor(activeId)
            val isUnconfigured = activeTransport.state == TransportState.UNCONFIGURED
            val isFatalError = activeTransport.state == TransportState.ERROR
            // A v2 Host actively listening (SEARCHING or CONNECTED) must stay stably on its
            // transport waiting for riders to join/rejoin — never tear down its listening socket,
            // P2P group, or RFCOMM server just because no rider joined within connectTimeout!
            val isHealthyListeningHost =
                role == TransportRole.HOST &&
                    roomSession != null &&
                    (activeTransport.state == TransportState.SEARCHING ||
                        activeTransport.state == TransportState.CONNECTED)

            if (activePeerVerified) {
                if (now - activeLastPeerRxMs >= failoverTimeoutMs) {
                    activePeerVerified = false
                    activeVerifiedSinceMs = Long.MIN_VALUE
                    lastRttMs = null
                    listener.onPeerStatusChanged(false, null, lastPeerTempC)
                    if (orderedIds.size > 1 && !isHealthyListeningHost) {
                        handleFailoverOrCircularRecoveryLocked(
                            now = now,
                            reason = "Peer timeout on ${activeId.label}",
                            gen = gen,
                            actions = actions,
                            emittedDiags = emittedDiags
                        )
                        return@synchronized
                    }
                }
            } else {
                val timedOutWithoutPeer = now - activeStartedAtMs >= connectTimeout
                if (isUnconfigured) {
                    unconfiguredIds.add(activeId)
                    if (orderedIds.size > 1) {
                        handleFailoverOrCircularRecoveryLocked(
                            now = now,
                            reason = "${activeId.label} not configured",
                            gen = gen,
                            actions = actions,
                            emittedDiags = emittedDiags
                        )
                        return@synchronized
                    }
                } else if (isFatalError) {
                    if (orderedIds.size > 1) {
                        handleFailoverOrCircularRecoveryLocked(
                            now = now,
                            reason = "${activeId.label} unavailable",
                            gen = gen,
                            actions = actions,
                            emittedDiags = emittedDiags
                        )
                    } else {
                        // Single transport locked in ERROR -> schedule exponential backoff retry (never stuck ERROR!)
                        scheduleCircularRecoveryLocked(
                            targetIndex = activeIndex,
                            now = now,
                            reason = "${activeId.label} error; retrying",
                            actions = actions
                        )
                    }
                    return@synchronized
                } else if (orderedIds.size > 1 && timedOutWithoutPeer && !isHealthyListeningHost) {
                    handleFailoverOrCircularRecoveryLocked(
                        now = now,
                        reason = "${activeId.label} timeout",
                        gen = gen,
                        actions = actions,
                        emittedDiags = emittedDiags
                    )
                    return@synchronized
                }
            }

            // 3. Anti-flap make-before-break upgrade probe back to higher-priority transport
            val allowUpgradeProbing = role == TransportRole.CLIENT || activePeerVerified || roomSession == null
            if (activeIndex > 0 && allowUpgradeProbing) {
                val tempC = batteryTempProvider()
                val isThermallyPaused =
                    thermalTierProvider() == ThermalTier.ECO ||
                        (tempC != null && tempC >= THERMAL_PROBE_PAUSE_TEMP_C)

                if (isThermallyPaused && activePeerVerified) {
                    if (probeIndex != null) {
                        collectStopUpgradeProbeLocked(now, escalateCooldown = false, actions = actions)
                    }
                    if (!thermalProbePauseNotified) {
                        thermalProbePauseNotified = true
                        emittedDiags.add(
                            DiagnosticEvent(
                                timestampMs = now,
                                severity = DiagnosticSeverity.INFO,
                                transport = activeId,
                                code = DiagnosticCode.THERMAL_PROBE_PAUSED,
                                message = "Paused higher-priority transport probes in Thermal Eco mode to keep phone cool"
                            )
                        )
                    }
                } else {
                    if (!isThermallyPaused) {
                        thermalProbePauseNotified = false
                    }
                    val pIdx = probeIndex
                    if (pIdx == null) {
                        if (now - lastFailoverAtMs >= currentUpgradeCooldownMs) {
                            val targetIdx = findHighestEligibleBelowLocked(activeIndex, now, emittedDiags)
                            if (targetIdx != null) {
                                collectStartUpgradeProbeLocked(targetIdx, now, gen, actions)
                            }
                        }
                    } else {
                        val probeId = orderedIds[pIdx]
                        val probeTransport = transports[probeId]
                        val probeTimeout = connectTimeoutFor(probeId)
                        if (probeTransport == null ||
                            probeTransport.state == TransportState.ERROR ||
                            probeTransport.state == TransportState.UNCONFIGURED ||
                            now - probeStartedAtMs >= probeTimeout
                        ) {
                            if (probeTransport?.state == TransportState.UNCONFIGURED) {
                                unconfiguredIds.add(probeId)
                            }
                            collectStopUpgradeProbeLocked(now, escalateCooldown = true, actions = actions)
                        } else if (probeTransport.state == TransportState.CONNECTED &&
                            now - probeLastHeartbeatSentMs >= heartbeatIntervalMs
                        ) {
                            val pkt = if (roomSession != null) {
                                createPingPacket(now)
                            } else {
                                createHeartbeatPacket(now)
                            }
                            probeLastHeartbeatSentMs = now
                            actions.add { probeTransport.send(pkt) }
                        }
                    }
                }
            }
        }

        for (ev in emittedDiags) recordDiagnostic(ev)
        for (action in actions) {
            action()
        }
        if (shouldTickSession) {
            roomSession?.tick()
        }
    }

    // -------------------------------------------------------------------------
    // IntercomTransportListener callbacks
    // -------------------------------------------------------------------------

    override fun onTransportStateChanged(id: TransportId, state: TransportState, detail: String) {
        var heartbeatToSend: Pair<Transport, PacketProtocol.Packet>? = null
        var notifyRoomLinkConnected: TransportId? = null
        var notifyRoomLinkDisconnected: TransportId? = null
        val immediateActions = ArrayList<() -> Unit>()
        val emittedDiags = ArrayList<DiagnosticEvent>()
        var clearQuickFixForTransport: TransportId? = null

        synchronized(lock) {
            if (!running) return
            val activeId = orderedIds.getOrNull(activeIndex)
            val probeId = probeIndex?.let { orderedIds.getOrNull(it) }
            val now = clock()
            val gen = sessionGeneration

            if (id == activeId) {
                listener.onActiveTransportChanged(id, state, detail)
                when (state) {
                    TransportState.CONNECTED -> {
                        clearQuickFixForTransport = id
                        activeLastHeartbeatSentMs = now
                        if (roomSession != null) {
                            notifyRoomLinkConnected = id
                        } else {
                            transports[id]?.let { t ->
                                heartbeatToSend = t to createHeartbeatPacket(now)
                            }
                        }
                    }
                    TransportState.UNCONFIGURED -> {
                        unconfiguredIds.add(id)
                        if (orderedIds.size > 1) {
                            handleFailoverOrCircularRecoveryLocked(
                                now = now,
                                reason = "${id.label} not configured",
                                gen = gen,
                                actions = immediateActions,
                                emittedDiags = emittedDiags
                            )
                        }
                    }
                    TransportState.ERROR, TransportState.STOPPED -> {
                        if (activePeerVerified) {
                            activePeerVerified = false
                            activeVerifiedSinceMs = Long.MIN_VALUE
                            lastRttMs = null
                            listener.onPeerStatusChanged(false, null, lastPeerTempC)
                        }
                        if (roomSession != null) {
                            notifyRoomLinkDisconnected = id
                        }
                    }
                    else -> Unit
                }
            } else if (id == probeId) {
                if (state == TransportState.CONNECTED) {
                    probeLastHeartbeatSentMs = now
                    val t = transports[id]
                    if (t != null) {
                        val pkt = if (roomSession != null) {
                            createPingPacket(now)
                        } else {
                            createHeartbeatPacket(now)
                        }
                        heartbeatToSend = t to pkt
                    }
                } else if (state == TransportState.UNCONFIGURED) {
                    unconfiguredIds.add(id)
                }
            }
        }

        if (clearQuickFixForTransport != null) {
            clearQuickFixesForTransport(clearQuickFixForTransport)
        }
        for (ev in emittedDiags) recordDiagnostic(ev)
        notifyRoomLinkDisconnected?.let { roomSession?.onLinkDisconnected(it) }
        notifyRoomLinkConnected?.let { roomSession?.onLinkConnected(it) }
        heartbeatToSend?.let { (t, pkt) ->
            dispatchLifecycle { t.send(pkt) }
        }
        for (action in immediateActions) {
            dispatchLifecycle(action)
        }
    }

    override fun onRawFrameReceived(
        id: TransportId,
        endpointKey: String,
        buffer: ByteArray,
        offset: Int,
        length: Int
    ): Boolean {
        val session = roomSession ?: return false
        val hdr = rawRxHeaderScratch.get() ?: PacketProtocol.PacketHeader()
        if (!PacketProtocol.decodeHeader(buffer, length, hdr, offset)) return false

        val isAudio = hdr.type == PacketProtocol.TYPE_AUDIO_ADPCM ||
            hdr.type == PacketProtocol.TYPE_AUDIO_OPUS

        // Route all control packets (HELLO, JOIN_ACK, ROOM_ROSTER, PING, etc.) through
        // onPacketReceivedFromPeer -> handlePacketWithRoomSession so PIN/sessionTag verification
        // is enforced before marking peer alive, while audio stays 100% zero-allocation!
        if (!isAudio) return false

        val isActive = synchronized(lock) {
            running && id == orderedIds.getOrNull(activeIndex)
        }
        if (!isActive) return false

        val accepted = session.onRawFrameReceived(id, endpointKey, buffer, offset, length)
        if (accepted) {
            val now = nowMs()
            synchronized(lock) {
                if (running && id == orderedIds.getOrNull(activeIndex)) {
                    activeLastPeerRxMs = now
                }
            }
        }
        return true
    }

    override fun onPacketReceivedFromPeer(
        id: TransportId,
        endpointKey: String,
        packet: PacketProtocol.Packet
    ) {
        val session = roomSession
        if (session != null) {
            handlePacketWithRoomSession(session, id, endpointKey, packet)
            return
        }
        onPacketReceived(id, packet)
    }

    override fun onPacketReceived(id: TransportId, packet: PacketProtocol.Packet) {
        val session = roomSession
        if (session != null) {
            handlePacketWithRoomSession(session, id, DEFAULT_ENDPOINT_KEY, packet)
            return
        }

        var audioToDeliver: PacketProtocol.Packet? = null
        var pongToSend: Pair<Transport, PacketProtocol.Packet>? = null
        var oldTransportToStop: Transport? = null
        var promotedDiag: DiagnosticEvent? = null

        synchronized(lock) {
            if (!running) return
            val now = clock()
            val activeId = orderedIds.getOrNull(activeIndex)
            val probeId = probeIndex?.let { orderedIds.getOrNull(it) }

            if (id != activeId && id != probeId) return

            when (packet.type) {
                PacketProtocol.TYPE_PEER_STATE -> {
                    val parsed = parsePeerStateOrLegacyHeartbeat(packet.payload) ?: return
                    if (parsed.first != sessionTag) return // PIN mismatch -> drop

                    if (id == probeId) {
                        oldTransportToStop = promoteProbeToActiveLocked(now, parsed.second)
                        promotedDiag = DiagnosticEvent(
                            timestampMs = now,
                            severity = DiagnosticSeverity.INFO,
                            transport = id,
                            code = DiagnosticCode.UPGRADE_PROMOTED,
                            message = "Upgraded connection to ${id.label}"
                        )
                    } else {
                        markPeerAliveLocked(now, parsed.second)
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
                    transports[id]?.let { target -> pongToSend = target to pong }

                    if (id == probeId) {
                        oldTransportToStop = promoteProbeToActiveLocked(now, null)
                        promotedDiag = DiagnosticEvent(
                            timestampMs = now,
                            severity = DiagnosticSeverity.INFO,
                            transport = id,
                            code = DiagnosticCode.UPGRADE_PROMOTED,
                            message = "Upgraded connection to ${id.label}"
                        )
                    } else {
                        markPeerAliveLocked(now, null)
                    }
                }

                PacketProtocol.TYPE_PONG -> {
                    val pong = PacketProtocol.parsePingPayload(packet.payload) ?: return
                    if (pong.sessionTag != sessionTag) return
                    if (id == probeId) {
                        oldTransportToStop = promoteProbeToActiveLocked(now, null)
                        promotedDiag = DiagnosticEvent(
                            timestampMs = now,
                            severity = DiagnosticSeverity.INFO,
                            transport = id,
                            code = DiagnosticCode.UPGRADE_PROMOTED,
                            message = "Upgraded connection to ${id.label}"
                        )
                    } else {
                        if (pong.nonce == lastPingNonce && activeLastPingSentMs > 0L) {
                            lastRttMs = (now - activeLastPingSentMs).coerceIn(0L, 9_999L).toInt()
                        }
                        markPeerAliveLocked(now, null)
                    }
                }

                PacketProtocol.TYPE_BYE -> {
                    val bye = PacketProtocol.parseByePayload(packet.payload) ?: return
                    if (bye.sessionTag != sessionTag) return
                    if (id == activeId && activePeerVerified) {
                        activePeerVerified = false
                        activeVerifiedSinceMs = Long.MIN_VALUE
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

        promotedDiag?.let { recordDiagnostic(it) }
        pongToSend?.let { (target, pong) ->
            dispatchLifecycle { target.send(pong) }
        }
        oldTransportToStop?.let { old ->
            dispatchLifecycle { runCatching { old.stop() } }
        }
        audioToDeliver?.let { listener.onAudioPacketReceived(it) }
    }

    private fun handlePacketWithRoomSession(
        session: RoomSessionManager,
        id: TransportId,
        endpointKey: String,
        packet: PacketProtocol.Packet
    ) {
        var deliver = false
        var oldTransportToStop: Transport? = null
        var promotedId: TransportId? = null
        var promotedDiag: DiagnosticEvent? = null

        synchronized(lock) {
            if (!running) return
            val now = clock()
            val activeId = orderedIds.getOrNull(activeIndex)
            val probeId = probeIndex?.let { orderedIds.getOrNull(it) }

            if (id == activeId) {
                val tag = extractSessionTag(packet)
                if (tag == sessionTag) {
                    markPeerAliveLocked(now, null)
                } else if (activePeerVerified &&
                    (packet.type == PacketProtocol.TYPE_AUDIO_ADPCM ||
                        packet.type == PacketProtocol.TYPE_AUDIO_OPUS)
                ) {
                    activeLastPeerRxMs = now
                }
                deliver = true
            } else if (id == probeId) {
                val tag = extractSessionTag(packet)
                if (tag == sessionTag) {
                    oldTransportToStop = promoteProbeToActiveLocked(now, null)
                    promotedId = id
                    promotedDiag = DiagnosticEvent(
                        timestampMs = now,
                        severity = DiagnosticSeverity.INFO,
                        transport = id,
                        code = DiagnosticCode.UPGRADE_PROMOTED,
                        message = "Upgraded connection to ${id.label}"
                    )
                    deliver = true
                }
            }
        }

        promotedDiag?.let { recordDiagnostic(it) }
        oldTransportToStop?.let { old -> dispatchLifecycle { runCatching { old.stop() } } }
        promotedId?.let { session.onTransportRoamed(it) }
        if (deliver) {
            session.onPacketReceived(id, endpointKey, packet)
        }
    }

    override fun onDiagnosticEvent(event: DiagnosticEvent) {
        recordDiagnostic(event)
    }

    override fun onQrConnectionInfoChanged(info: QrConnectionInfo) {
        val snapshot = synchronized(lock) {
            qrInfoMap[info.transportId] = info
            LinkedHashMap(qrInfoMap)
        }
        _qrConnectionInfo.value = snapshot
    }

    override fun onEndpointDisconnected(id: TransportId, endpointKey: String) {
        val activeId = synchronized(lock) { orderedIds.getOrNull(activeIndex) }
        if (id == activeId) {
            roomSession?.onEndpointDisconnected(endpointKey)
        }
    }

    // -------------------------------------------------------------------------
    // Failover, Circular Recovery & Upgrade Probe internals (caller holds lock)
    // -------------------------------------------------------------------------

    private fun handleFailoverOrCircularRecoveryLocked(
        now: Long,
        reason: String,
        gen: Long,
        actions: MutableList<() -> Unit>,
        emittedDiags: MutableList<DiagnosticEvent>
    ) {
        val currentIdx = activeIndex
        val currentId = orderedIds[currentIdx]

        // 1. Try remaining lower-priority transports first without backoff
        var nextIdx: Int? = null
        for (i in (currentIdx + 1) until orderedIds.size) {
            if (isTransportEligibleLocked(orderedIds[i], now, emittedDiags)) {
                nextIdx = i
                break
            }
        }

        if (nextIdx != null) {
            emittedDiags.add(
                DiagnosticEvent(
                    timestampMs = now,
                    severity = DiagnosticSeverity.WARNING,
                    transport = currentId,
                    code = DiagnosticCode.FAILOVER_TRIGGERED,
                    message = "Switching from ${currentId.label} to ${orderedIds[nextIdx].label}: $reason"
                )
            )
            collectSwitchToIndexLocked(
                targetIndex = nextIdx,
                now = now,
                reason = reason,
                gen = gen,
                actions = actions,
                isFailover = true
            )
            return
        }

        // 2. Reached end of priority list -> schedule circular wrap-around backoff (NEVER stuck ERROR!)
        emittedDiags.add(
            DiagnosticEvent(
                timestampMs = now,
                severity = DiagnosticSeverity.WARNING,
                transport = currentId,
                code = DiagnosticCode.FAILOVER_TRIGGERED,
                message = "All transports failed ($reason); retrying from ${orderedIds[0].label} in ${currentRecoveryBackoffMs / 1000}s"
            )
        )
        scheduleCircularRecoveryLocked(
            targetIndex = 0,
            now = now,
            reason = reason,
            actions = actions
        )
    }

    private fun scheduleCircularRecoveryLocked(
        targetIndex: Int,
        now: Long,
        reason: String,
        actions: MutableList<() -> Unit>
    ) {
        val probeToStop = probeIndex?.let { idx -> transports[orderedIds[idx]] }
        probeIndex = null
        val oldId = orderedIds.getOrNull(activeIndex)
        val oldToStop = oldId?.let { transports[it] }
        val qrUpdated = if (oldId != null && qrInfoMap.remove(oldId) != null) {
            LinkedHashMap(qrInfoMap)
        } else {
            null
        }

        activePeerVerified = false
        activeVerifiedSinceMs = Long.MIN_VALUE
        lastRttMs = null
        pendingRecoveryTargetIndex = targetIndex
        recoveryScheduledAtMs = now + currentRecoveryBackoffMs

        val targetId = orderedIds[targetIndex]
        listener.onActiveTransportChanged(
            targetId,
            TransportState.SEARCHING,
            "Retrying ${targetId.label} in ${currentRecoveryBackoffMs / 1000}s ($reason)"
        )
        listener.onPeerStatusChanged(false, null, null)

        actions.add {
            qrUpdated?.let { _qrConnectionInfo.value = it }
            probeToStop?.let { runCatching { it.stop() } }
            oldToStop?.let { runCatching { it.stop() } }
        }
    }

    private fun collectSwitchToIndexLocked(
        targetIndex: Int,
        now: Long,
        reason: String,
        gen: Long,
        actions: MutableList<() -> Unit>,
        isFailover: Boolean
    ) {
        val probeToStop = probeIndex?.let { idx -> transports[orderedIds[idx]] }
        probeIndex = null

        val oldId = orderedIds.getOrNull(activeIndex)
        val oldToStop = oldId?.let { transports[it] }
        val qrUpdated = if (oldId != null && qrInfoMap.remove(oldId) != null) {
            LinkedHashMap(qrInfoMap)
        } else {
            null
        }

        activeIndex = targetIndex
        if (isFailover) {
            lastFailoverAtMs = now
        }
        resetActiveMetrics(now)

        val nextId = orderedIds[targetIndex]
        val nextTransport = transports[nextId]
        val startCfg = buildStartConfigLocked()

        val statusLabel = if (isFailover) "Fallback: $reason" else "Starting ${nextId.label}: $reason"
        listener.onActiveTransportChanged(nextId, TransportState.STARTING, statusLabel)
        listener.onPeerStatusChanged(false, null, null)

        actions.add {
            qrUpdated?.let { _qrConnectionInfo.value = it }
            probeToStop?.let { runCatching { it.stop() } }
            if (oldToStop != null && oldToStop !== nextTransport) {
                runCatching { oldToStop.stop() }
            }
            if (nextTransport != null && isCurrentGeneration(gen)) {
                startTransport(nextTransport, startCfg)
            }
        }
    }

    private fun collectStartUpgradeProbeLocked(
        targetIndex: Int,
        now: Long,
        gen: Long,
        actions: MutableList<() -> Unit>
    ) {
        if (targetIndex == activeIndex) return
        val probeId = orderedIds[targetIndex]
        val probeTransport = transports[probeId] ?: return
        probeIndex = targetIndex
        probeStartedAtMs = now
        probeLastHeartbeatSentMs = 0L
        val startCfg = buildStartConfigLocked()
        actions.add {
            if (isCurrentGeneration(gen)) {
                startTransport(probeTransport, startCfg)
            }
        }
    }

    private fun collectStopUpgradeProbeLocked(
        now: Long,
        escalateCooldown: Boolean,
        actions: MutableList<() -> Unit>
    ) {
        val idx = probeIndex ?: return
        probeIndex = null
        val probeToStop = transports[orderedIds[idx]]
        lastFailoverAtMs = now
        if (escalateCooldown) {
            currentUpgradeCooldownMs = minOf(currentUpgradeCooldownMs * 2, maxUpgradeCooldownMs)
        }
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
        activeVerifiedSinceMs = now
        activeLastPeerRxMs = now
        activeLastHeartbeatSentMs = now
        activeLastPingSentMs = 0L
        lastRttMs = null
        currentRecoveryBackoffMs = recoveryBackoffInitialMs
        if (peerTempC != null) {
            lastPeerTempC = peerTempC
        }

        val promotedId = orderedIds[newIdx]
        val promotedState = transports[promotedId]?.state ?: TransportState.CONNECTED
        listener.onActiveTransportChanged(promotedId, promotedState, "Upgraded to ${promotedId.label}")
        listener.onPeerStatusChanged(true, lastRttMs, lastPeerTempC)
        return oldTransport
    }

    private fun markPeerAliveLocked(now: Long, peerTempC: Float?) {
        val wasVerified = activePeerVerified
        activePeerVerified = true
        if (!wasVerified) {
            activeVerifiedSinceMs = now
            currentRecoveryBackoffMs = recoveryBackoffInitialMs
        }
        activeLastPeerRxMs = now
        if (peerTempC != null) {
            lastPeerTempC = peerTempC
        }
        if (!wasVerified || peerTempC != null || lastRttMs != null) {
            listener.onPeerStatusChanged(true, lastRttMs, lastPeerTempC)
        }
    }

    private fun findFirstEligibleIndexLocked(
        startFrom: Int,
        now: Long,
        skippedDiags: MutableList<DiagnosticEvent>
    ): Int? {
        for (i in startFrom until orderedIds.size) {
            if (isTransportEligibleLocked(orderedIds[i], now, skippedDiags)) {
                return i
            }
        }
        return null
    }

    private fun findNextEligibleCircularLocked(
        startInclusive: Int,
        now: Long,
        skippedDiags: MutableList<DiagnosticEvent>
    ): Int? {
        if (orderedIds.isEmpty()) return null
        for (offset in orderedIds.indices) {
            val idx = (startInclusive + offset) % orderedIds.size
            if (isTransportEligibleLocked(orderedIds[idx], now, skippedDiags)) {
                return idx
            }
        }
        return null
    }

    private fun findHighestEligibleBelowLocked(
        ceilingExclusive: Int,
        now: Long,
        skippedDiags: MutableList<DiagnosticEvent>
    ): Int? {
        for (i in 0 until ceilingExclusive) {
            if (isTransportEligibleLocked(orderedIds[i], now, skippedDiags)) {
                return i
            }
        }
        return null
    }

    private fun isTransportEligibleLocked(
        id: TransportId,
        now: Long,
        skippedDiags: MutableList<DiagnosticEvent>
    ): Boolean {
        val transport = transports[id] ?: return false
        if (unconfiguredIds.contains(id) || transport.state == TransportState.UNCONFIGURED) {
            return false
        }
        if (transport is IntercomTransport) {
            // Allow Internet Relay through when QR/session hints provide a relay URL
            val hasHintUrl = id == TransportId.INTERNET_RELAY && currentHints.internetRelayUrl.isNotBlank()
            if (!hasHintUrl && !transport.isPreconditionMet()) {
                skippedDiags.add(buildPreconditionSkipDiagnostic(id, now))
                return false
            }
        }
        return true
    }

    private fun buildPreconditionSkipDiagnostic(id: TransportId, now: Long): DiagnosticEvent = when (id) {
        TransportId.LAN_UDP -> DiagnosticEvent(
            timestampMs = now,
            severity = DiagnosticSeverity.INFO,
            transport = id,
            code = DiagnosticCode.LAN_NO_INTERFACE,
            message = "Skipped LAN / Hotspot: no local Wi-Fi or hotspot interface detected"
        )
        TransportId.WIFI_DIRECT -> DiagnosticEvent(
            timestampMs = now,
            severity = DiagnosticSeverity.WARNING,
            transport = id,
            code = DiagnosticCode.P2P_WIFI_DISABLED,
            message = "Skipped Wi-Fi Direct: Wi-Fi or required permissions unavailable",
            quickFix = QuickFixAction.ENABLE_WIFI
        )
        TransportId.BLUETOOTH_RFCOMM -> DiagnosticEvent(
            timestampMs = now,
            severity = DiagnosticSeverity.WARNING,
            transport = id,
            code = DiagnosticCode.BT_DISABLED,
            message = "Skipped Bluetooth: Bluetooth is off or permission missing",
            quickFix = QuickFixAction.ENABLE_BLUETOOTH
        )
        TransportId.INTERNET_RELAY -> DiagnosticEvent(
            timestampMs = now,
            severity = DiagnosticSeverity.INFO,
            transport = id,
            code = DiagnosticCode.INTERNET_RELAY_UNCONFIGURED,
            message = "Skipped Internet Relay: relay server not configured or offline",
            quickFix = QuickFixAction.CONFIGURE_INTERNET_RELAY
        )
        @Suppress("DEPRECATION")
        TransportId.DIRECT_UDP_IP -> DiagnosticEvent(
            timestampMs = now,
            severity = DiagnosticSeverity.INFO,
            transport = id,
            code = DiagnosticCode.LAN_NO_INTERFACE,
            message = "Skipped Direct UDP: no local network interface detected"
        )
    }

    private fun startTransport(transport: Transport, config: TransportStartConfig) {
        if (transport is IntercomTransport) {
            transport.start(config, this)
        } else {
            transport.start(config.role, config.pin, this)
        }
    }

    private fun buildStartConfigLocked(): TransportStartConfig {
        val resolvedPeerId = roomSession?.localPeerId?.value
            ?.takeIf { it != PacketProtocol.SENDER_UNASSIGNED }
            ?: currentLocalPeerId
        return TransportStartConfig(
            role = role,
            pin = pin,
            localPeerId = resolvedPeerId,
            hints = currentHints
        )
    }

    private fun connectTimeoutFor(id: TransportId): Long {
        return perTransportConnectTimeoutsMs[id] ?: initialConnectTimeoutMs
    }

    private fun resetActiveMetrics(now: Long) {
        activeStartedAtMs = now
        activePeerVerified = false
        activeVerifiedSinceMs = Long.MIN_VALUE
        activeLastPeerRxMs = 0L
        activeLastHeartbeatSentMs = 0L
        activeLastPingSentMs = 0L
        lastRttMs = null
        lastPeerTempC = null
    }

    private fun recordDiagnostic(event: DiagnosticEvent) {
        val snapshot: List<DiagnosticEvent>
        val fixes: List<QuickFixAction>
        synchronized(lock) {
            if (diagnosticBuffer.size >= MAX_DIAGNOSTICS_EVENTS) {
                diagnosticBuffer.removeFirst()
            }
            diagnosticBuffer.addLast(event)
            event.quickFix?.let { fix ->
                quickFixesByTransport.getOrPut(event.transport) { LinkedHashSet() }.add(fix)
            }
            snapshot = diagnosticBuffer.toList()
            fixes = collectQuickFixesLocked()
        }
        _diagnostics.value = snapshot
        _activeQuickFixes.value = fixes
    }

    private fun clearQuickFixesForTransport(transportId: TransportId) {
        val fixes = synchronized(lock) {
            quickFixesByTransport.remove(transportId)
            collectQuickFixesLocked()
        }
        _activeQuickFixes.value = fixes
    }

    private fun publishQuickFixes() {
        val fixes = synchronized(lock) { collectQuickFixesLocked() }
        _activeQuickFixes.value = fixes
    }

    private fun collectQuickFixesLocked(): List<QuickFixAction> {
        val merged = LinkedHashSet<QuickFixAction>()
        for (set in quickFixesByTransport.values) {
            merged.addAll(set)
        }
        return merged.toList()
    }

    private fun currentActiveTransport(): Transport? = synchronized(lock) {
        if (!running) return null
        val id = orderedIds.getOrNull(activeIndex) ?: return null
        transports[id]
    }

    private fun currentActiveIntercomTransport(): IntercomTransport? =
        currentActiveTransport() as? IntercomTransport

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
        val activeCode = orderedIds.getOrNull(activeIndex)?.code
            ?: PacketProtocol.TRANSPORT_CODE_UNKNOWN
        return PacketProtocol.Packet(
            type = PacketProtocol.TYPE_PEER_STATE,
            timestampMs = now.toInt(),
            payload = PacketProtocol.buildPeerStatePayload(
                PacketProtocol.PeerStatePayload(
                    sessionTag = sessionTag,
                    stateFlags = PacketProtocol.packStateFlags(isHost = role == TransportRole.HOST),
                    tempDeciC = PacketProtocol.celsiusToDeciC(batteryTempProvider()),
                    transportCode = activeCode
                )
            )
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

    private fun parsePeerStateOrLegacyHeartbeat(payload: ByteArray): Pair<Int, Float?>? {
        PacketProtocol.parsePeerStatePayload(payload)?.let { ps ->
            return ps.sessionTag to ps.tempCelsius
        }
        @Suppress("DEPRECATION")
        PacketProtocol.parseHeartbeatPayload(payload)?.let { hb ->
            return hb.sessionTag to hb.batteryTempC
        }
        return null
    }

    private fun extractSessionTag(packet: PacketProtocol.Packet): Int? = when (packet.type) {
        PacketProtocol.TYPE_HELLO -> PacketProtocol.parseHelloPayload(packet.payload)?.sessionTag
        PacketProtocol.TYPE_JOIN_ACK -> PacketProtocol.parseJoinAckPayload(packet.payload)?.sessionTag
        PacketProtocol.TYPE_ROOM_ROSTER -> PacketProtocol.parseRoomRosterPayload(packet.payload)?.sessionTag
        PacketProtocol.TYPE_PEER_STATE -> parsePeerStateOrLegacyHeartbeat(packet.payload)?.first
        PacketProtocol.TYPE_NUDGE -> PacketProtocol.parseNudgePayload(packet.payload)?.sessionTag
        PacketProtocol.TYPE_PING, PacketProtocol.TYPE_PONG ->
            PacketProtocol.parsePingPayload(packet.payload)?.sessionTag
        PacketProtocol.TYPE_BYE -> PacketProtocol.parseByePayload(packet.payload)?.sessionTag
        else -> null
    }

    companion object {
        private const val DEFAULT_ENDPOINT_KEY = "peer"
        private val DEFAULT_CLOCK: () -> Long = { System.nanoTime() / 1_000_000L }

        const val DEFAULT_HEARTBEAT_INTERVAL_MS: Long = 2_000L
        const val DEFAULT_MISSED_HEARTBEATS_BEFORE_FAILOVER: Int = 3
        const val DEFAULT_INITIAL_CONNECT_TIMEOUT_MS: Long = 12_000L
        const val DEFAULT_UPGRADE_COOLDOWN_MS: Long = 15_000L
        const val DEFAULT_MAX_UPGRADE_COOLDOWN_MS: Long = 120_000L
        const val DEFAULT_PING_INTERVAL_MS: Long = 4_000L
        const val DEFAULT_RECOVERY_BACKOFF_INITIAL_MS: Long = 3_000L
        const val DEFAULT_RECOVERY_BACKOFF_MAX_MS: Long = 15_000L
        const val THERMAL_PROBE_PAUSE_TEMP_C: Float = 42.0f
        const val STABLE_COOLDOWN_RESET_MS: Long = 60_000L
        const val MAX_DIAGNOSTICS_EVENTS: Int = 60
        private const val TICK_INTERVAL_MS: Long = 500L

        /** Recommended production per-transport connect timeouts for Auto Smart presets. */
        val SMART_CONNECT_TIMEOUTS_MS: Map<TransportId, Long> = mapOf(
            TransportId.LAN_UDP to 5_000L,
            TransportId.WIFI_DIRECT to 8_000L,
            TransportId.BLUETOOTH_RFCOMM to 10_000L,
            TransportId.INTERNET_RELAY to 6_000L
        )
    }
}
