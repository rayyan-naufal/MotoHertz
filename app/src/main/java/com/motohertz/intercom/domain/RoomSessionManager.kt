package com.motohertz.intercom.domain

import com.motohertz.intercom.core.PacketProtocol
import com.motohertz.intercom.data.MicMode
import com.motohertz.intercom.transport.TransportId
import com.motohertz.intercom.transport.TransportRole
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.security.SecureRandom
import kotlin.math.roundToInt

/**
 * Owns the 2-6 rider MotoHertz room state cleanly separated from low-level transport failover.
 *
 * Responsibilities:
 * - Host mode: PIN-authenticated `HELLO` admission (up to [maxPeers] = 6 riders), seamless
 *   `requestedPeerId` / `clientNonce` preservation on transport roam (zero duplicate ghost peers),
 *   `JOIN_ACK` / `JOIN_REJECT`, authoritative `ROOM_ROSTER` broadcasts (+ 5s reconciliation),
 *   and **zero-decode Host star relay** for `AUDIO_ADPCM` / `AUDIO_OPUS` and `NUDGE` packets
 *   using [PacketProtocol.markRelayedInPlace].
 * - Client mode: sends `HELLO` on link connect/roam, handles `JOIN_ACK` / `JOIN_REJECT` /
 *   `ROOM_ROSTER` / `PEER_STATE` / `NUDGE` / `PING` / `PONG` / `BYE`.
 * - Peer health lifecycle: 6s silence -> `isReconnecting = true`, 10s silence -> evict peer &
 *   broadcast updated roster + fire `onPeerLeft`; EWMA RTT tracking via `PING`/`PONG`
 *   (2.5s normal, 5s Thermal Eco mode); cooldown-gated `sendNudge`; clean `BYE` on leave.
 */
class RoomSessionManager(
    private val clock: () -> Long = DEFAULT_CLOCK,
    private val maxPeers: Int = PacketProtocol.MAX_ROOM_PEERS,
    private val peerReconnectingMs: Long = DEFAULT_PEER_RECONNECTING_MS,
    private val peerEvictMs: Long = DEFAULT_PEER_EVICT_MS,
    private val pingIntervalNormalMs: Long = DEFAULT_PING_INTERVAL_NORMAL_MS,
    private val pingIntervalEcoMs: Long = DEFAULT_PING_INTERVAL_ECO_MS,
    private val peerStateIntervalNormalMs: Long = DEFAULT_PEER_STATE_INTERVAL_NORMAL_MS,
    private val peerStateIntervalEcoMs: Long = DEFAULT_PEER_STATE_INTERVAL_ECO_MS,
    private val rosterReconcileIntervalMs: Long = DEFAULT_ROSTER_RECONCILE_INTERVAL_MS,
    private val nudgeCooldownMs: Long = DEFAULT_NUDGE_COOLDOWN_MS,
    private val nudgeBannerDurationMs: Long = DEFAULT_NUDGE_BANNER_DURATION_MS,
    private val helloRetryIntervalMs: Long = DEFAULT_HELLO_RETRY_INTERVAL_MS,
    private val relayOnTransport: (TransportId?) -> Boolean = { it != TransportId.INTERNET_RELAY }
) {
    private val isDefaultClock: Boolean = (clock === DEFAULT_CLOCK)
    private fun nowMs(): Long = if (isDefaultClock) System.nanoTime() / 1_000_000L else clock()
    /**
     * Low-level link abstraction supplied by [com.motohertz.intercom.transport.ConnectionManager]
     * or unit test harnesses.
     */
    interface PacketSender {
        val activeTransportId: TransportId?
        fun bindPeerEndpoint(peerId: Int, endpointKey: String) {}
        fun unbindPeer(peerId: Int) {}
        fun sendToPeer(peerId: Int, packet: PacketProtocol.Packet): Boolean
        fun sendToEndpoint(endpointKey: String, packet: PacketProtocol.Packet): Boolean
        fun broadcast(packet: PacketProtocol.Packet, excludePeerId: Int? = null): Boolean
        fun broadcastRaw(
            data: ByteArray,
            offset: Int = 0,
            length: Int = data.size - offset,
            urgent: Boolean = false,
            excludePeerId: Int? = null
        ): Boolean
    }

    data class JoinRejectionEvent(
        val reasonCode: Byte,
        val message: String,
        val timestampMs: Long
    )

    interface Listener {
        /** Zero-allocation hot-path audio frame callback (buffer is only valid synchronously). */
        fun onAudioFrameForPlayback(
            senderId: Int,
            seq: Int,
            timestampMs: Int,
            flags: Byte,
            payload: ByteArray,
            payloadOffset: Int,
            payloadLength: Int
        ) {}

        /** Optional packet callback for callers/tests using materialized [PacketProtocol.Packet]. */
        fun onAudioPacketForPlayback(packet: PacketProtocol.Packet) {}

        fun onPeerJoined(participant: Participant) {}
        fun onPeerLeft(participant: Participant, reason: String) {}
        fun onJoinRejected(reasonCode: Byte, message: String) {}
        fun onNudgeReceived(banner: NudgeBanner) {}
        fun onHostClosedRoom() {}
    }

    private data class PeerSlot(
        val peerId: Int,
        var endpointKey: String,
        var clientNonce: Int,
        var callsign: String,
        var avatarId: Int,
        var role: ParticipantRole,
        var isSelf: Boolean = false,
        var isMuted: Boolean = false,
        var isTalking: Boolean = false,
        var isOnCall: Boolean = false,
        var isReconnecting: Boolean = false,
        var isEcoMode: Boolean = false,
        var isTwsConnected: Boolean = false,
        var isPocketLocked: Boolean = false,
        var micMode: MicMode = MicMode.VOX,
        var rttMs: Int? = null,
        var batteryPct: Int? = null,
        var tempCelsius: Float? = null,
        var activeTransport: TransportId? = null,
        var lastSeenMs: Long = 0L,
        var lastAudioRxMs: Long = 0L
    ) {
        fun toParticipant(): Participant = Participant(
            peerId = peerId,
            displayName = callsign,
            avatarId = RiderAvatars.clampId(avatarId),
            role = role,
            isSelf = isSelf,
            isTalking = isTalking,
            isMuted = isMuted,
            isOnCall = isOnCall,
            isReconnecting = isReconnecting,
            isEcoMode = isEcoMode,
            isTwsConnected = isTwsConnected,
            isPocketLocked = isPocketLocked,
            micMode = micMode,
            rttMs = rttMs,
            batteryPct = batteryPct,
            tempCelsius = tempCelsius,
            activeTransport = activeTransport,
            signalQuality = SignalQuality.fromRttMs(rttMs)
        )

        fun toWireStateFlags(): Int = PacketProtocol.packStateFlags(
            isHost = role == ParticipantRole.HOST,
            isMuted = isMuted,
            isTalking = isTalking,
            micModeCode = micMode.wireCode,
            isOnCall = isOnCall,
            isReconnecting = isReconnecting,
            isEcoMode = isEcoMode,
            isTwsConnected = isTwsConnected,
            isPocketLocked = isPocketLocked
        )

        fun toRosterRecord(): PacketProtocol.RosterPeerRecord = PacketProtocol.RosterPeerRecord(
            peerId = peerId,
            stateFlags = toWireStateFlags(),
            avatarId = RiderAvatars.clampId(avatarId),
            batteryPct = batteryPct ?: PacketProtocol.BATTERY_UNKNOWN,
            tempDeciC = PacketProtocol.celsiusToDeciC(tempCelsius),
            rttMs = rttMs ?: PacketProtocol.RTT_UNKNOWN,
            transportCode = activeTransport?.code ?: PacketProtocol.TRANSPORT_CODE_UNKNOWN,
            callsign = callsign
        )
    }

    private data class PendingPing(val nonce: Int, val sentAtMs: Long)

    private val lock = Any()
    private val random = SecureRandom()

    private val _participants = MutableStateFlow<List<Participant>>(emptyList())
    val participants: StateFlow<List<Participant>> = _participants.asStateFlow()

    private val _activeNudge = MutableStateFlow<NudgeBanner?>(null)
    val activeNudge: StateFlow<NudgeBanner?> = _activeNudge.asStateFlow()

    private val _joinRejection = MutableStateFlow<JoinRejectionEvent?>(null)
    val joinRejection: StateFlow<JoinRejectionEvent?> = _joinRejection.asStateFlow()

    private val _roomName = MutableStateFlow("")
    val roomName: StateFlow<String> = _roomName.asStateFlow()

    private val _localPeerId = MutableStateFlow(PacketProtocol.SENDER_UNASSIGNED)
    val localPeerId: StateFlow<Int> = _localPeerId.asStateFlow()

    private val _isJoined = MutableStateFlow(false)
    val isJoined: StateFlow<Boolean> = _isJoined.asStateFlow()

    @Volatile
    private var sender: PacketSender? = null

    @Volatile
    private var listener: Listener? = null

    private var active: Boolean = false
    private var role: TransportRole = TransportRole.HOST
    private var pin: String = PacketProtocol.DEFAULT_PIN
    private var sessionTag: Int = PacketProtocol.pinToSessionTag(PacketProtocol.DEFAULT_PIN)
    private var clientNonce: Int = 0
    private var currentPeerId: Int = PacketProtocol.SENDER_UNASSIGNED
    private var nextAllocPeerId: Int = PacketProtocol.SENDER_MIN_CLIENT
    private var rosterVersion: Int = 0
    private var lastClientRosterVersion: Int = -1
    private var linkConnected: Boolean = false
    private var joined: Boolean = false
    private var thermalTier: ThermalTier = ThermalTier.NORMAL

    private var lastHelloSentMs: Long = Long.MIN_VALUE
    private var lastPeerStateSentMs: Long = Long.MIN_VALUE
    private var lastPingSentMs: Long = Long.MIN_VALUE
    private var lastRosterBroadcastMs: Long = Long.MIN_VALUE
    private var lastNudgeSentMs: Long = Long.MIN_VALUE
    private var pingNonceCounter: Int = 0
    private var nudgeNonceCounter: Int = 0
    private var hostLastSeenMs: Long = 0L

    private val peers = LinkedHashMap<Int, PeerSlot>()
    private val pendingPings = HashMap<Int, PendingPing>()
    private val recentNudges = LinkedHashMap<Long, Long>() // (senderId<<32 | nonce) -> receivedAtMs

    private var localSlot: PeerSlot = defaultLocalSlot()

    private val rxHeaderScratch = ThreadLocal.withInitial { PacketProtocol.PacketHeader() }
    private val relayEncodeScratch = ThreadLocal.withInitial { ByteArray(PacketProtocol.MAX_PACKET_SIZE) }

    val currentSessionTag: Int
        get() = synchronized(lock) { sessionTag }

    val isSessionActive: Boolean
        get() = synchronized(lock) { active }

    val remotePeerCount: Int
        get() = synchronized(lock) { peers.values.count { !it.isSelf } }

    fun attachSender(packetSender: PacketSender?) {
        this.sender = packetSender
    }

    fun setListener(sessionListener: Listener?) {
        this.listener = sessionListener
    }

    /**
     * Initializes a new Host or Client room session.
     */
    fun startSession(
        role: TransportRole,
        pin: String,
        callsign: String = "Rider",
        avatarId: Int = RiderAvatars.DEFAULT_ID,
        roomName: String = "",
        micMode: MicMode = MicMode.VOX,
        batteryPct: Int? = null,
        tempCelsius: Float? = null,
        isTwsConnected: Boolean = false,
        isPocketLocked: Boolean = false
    ) {
        val snapshot: List<Participant>
        val assignedLocalId: Int
        val initialJoined: Boolean
        val cleanRoomName = roomName.trim().take(24)

        synchronized(lock) {
            val now = clock()
            this.active = true
            this.role = role
            this.pin = PacketProtocol.normalizePin(pin)
            this.sessionTag = PacketProtocol.pinToSessionTag(this.pin)
            this.clientNonce = generateNonZeroNonce()
            this.nextAllocPeerId = PacketProtocol.SENDER_MIN_CLIENT
            this.rosterVersion = 1
            this.lastClientRosterVersion = -1
            this.linkConnected = false
            this.peers.clear()
            this.pendingPings.clear()
            this.recentNudges.clear()
            this.lastHelloSentMs = Long.MIN_VALUE
            this.lastPeerStateSentMs = Long.MIN_VALUE
            this.lastPingSentMs = Long.MIN_VALUE
            this.lastRosterBroadcastMs = now
            this.lastNudgeSentMs = Long.MIN_VALUE
            this.hostLastSeenMs = now

            assignedLocalId = if (role == TransportRole.HOST) {
                PacketProtocol.SENDER_HOST
            } else {
                PacketProtocol.SENDER_UNASSIGNED
            }
            this.currentPeerId = assignedLocalId
            initialJoined = (role == TransportRole.HOST)
            this.joined = initialJoined

            localSlot = PeerSlot(
                peerId = assignedLocalId,
                endpointKey = LOCAL_ENDPOINT,
                clientNonce = clientNonce,
                callsign = callsign.trim().ifBlank { "Rider" }.take(24),
                avatarId = RiderAvatars.clampId(avatarId),
                role = if (role == TransportRole.HOST) ParticipantRole.HOST else ParticipantRole.RIDER,
                isSelf = true,
                isEcoMode = thermalTier == ThermalTier.ECO,
                isTwsConnected = isTwsConnected,
                isPocketLocked = isPocketLocked,
                micMode = micMode,
                batteryPct = batteryPct?.takeIf { it in 0..100 },
                tempCelsius = tempCelsius,
                activeTransport = sender?.activeTransportId,
                lastSeenMs = now
            )

            if (role == TransportRole.HOST) {
                peers[PacketProtocol.SENDER_HOST] = localSlot
            }

            snapshot = buildParticipantsLocked()
        }

        _roomName.value = cleanRoomName
        _localPeerId.value = assignedLocalId
        _isJoined.value = initialJoined
        _joinRejection.value = null
        _activeNudge.value = null
        _participants.value = snapshot
    }

    /**
     * Gracefully sends `TYPE_BYE` and resets local room state.
     */
    fun leaveRoom(reasonCode: Byte? = null) {
        val byePacket: PacketProtocol.Packet?
        synchronized(lock) {
            if (!active) return
            val resolvedReason = reasonCode ?: if (role == TransportRole.HOST) {
                PacketProtocol.BYE_REASON_HOST_CLOSED
            } else {
                PacketProtocol.BYE_REASON_USER_LEFT
            }
            byePacket = if (joined || peers.size > 1) {
                PacketProtocol.Packet(
                    type = PacketProtocol.TYPE_BYE,
                    flags = PacketProtocol.FLAG_URGENT,
                    senderId = currentPeerId,
                    timestampMs = clock().toInt(),
                    payload = PacketProtocol.buildByePayload(sessionTag, resolvedReason)
                )
            } else {
                null
            }
            active = false
            joined = false
            linkConnected = false
            peers.clear()
            pendingPings.clear()
            recentNudges.clear()
        }

        byePacket?.let { pkt ->
            sender?.broadcast(pkt)
        }

        _isJoined.value = false
        _localPeerId.value = PacketProtocol.SENDER_UNASSIGNED
        _activeNudge.value = null
        _participants.value = emptyList()
    }

    fun dismissNudge() {
        _activeNudge.value = null
    }

    fun clearJoinRejection() {
        _joinRejection.value = null
    }

    fun setThermalTier(tier: ThermalTier) {
        val statePacket: PacketProtocol.Packet?
        val snapshot: List<Participant>?
        synchronized(lock) {
            if (thermalTier == tier) return
            thermalTier = tier
            localSlot.isEcoMode = (tier == ThermalTier.ECO)
            if (!active) return
            snapshot = buildParticipantsLocked()
            statePacket = if (joined && linkConnected) buildLocalPeerStatePacketLocked(clock()) else null
        }
        snapshot?.let { _participants.value = it }
        statePacket?.let { sender?.broadcast(it) }
    }

    fun updateLocalState(
        isMuted: Boolean? = null,
        isTalking: Boolean? = null,
        micMode: MicMode? = null,
        isOnCall: Boolean? = null,
        isTwsConnected: Boolean? = null,
        isPocketLocked: Boolean? = null,
        batteryPct: Int? = null,
        clearBatteryPct: Boolean = false,
        tempCelsius: Float? = null,
        clearTempCelsius: Boolean = false,
        activeTransport: TransportId? = null,
        clearActiveTransport: Boolean = false
    ) {
        var snapshot: List<Participant>? = null
        var statePacket: PacketProtocol.Packet? = null
        var rosterPacket: PacketProtocol.Packet? = null

        synchronized(lock) {
            if (!active) return
            val nextMuted = isMuted ?: localSlot.isMuted
            val nextTalking = isTalking ?: localSlot.isTalking
            val nextMicMode = micMode ?: localSlot.micMode
            val nextOnCall = isOnCall ?: localSlot.isOnCall
            val nextTws = isTwsConnected ?: localSlot.isTwsConnected
            val nextPocket = isPocketLocked ?: localSlot.isPocketLocked
            val nextBattery = when {
                clearBatteryPct -> null
                batteryPct != null -> batteryPct.takeIf { it in 0..100 }
                else -> localSlot.batteryPct
            }
            val nextTemp = when {
                clearTempCelsius -> null
                tempCelsius != null -> tempCelsius
                else -> localSlot.tempCelsius
            }
            val nextTransport = when {
                clearActiveTransport -> null
                activeTransport != null -> activeTransport
                else -> localSlot.activeTransport
            }

            val meaningfulChange =
                localSlot.isMuted != nextMuted ||
                    localSlot.micMode != nextMicMode ||
                    localSlot.isOnCall != nextOnCall ||
                    localSlot.isTwsConnected != nextTws ||
                    localSlot.isPocketLocked != nextPocket ||
                    localSlot.activeTransport != nextTransport

            val uiChanged = meaningfulChange ||
                localSlot.isTalking != nextTalking ||
                localSlot.batteryPct != nextBattery ||
                localSlot.tempCelsius != nextTemp

            localSlot.isMuted = nextMuted
            localSlot.isTalking = nextTalking
            localSlot.micMode = nextMicMode
            localSlot.isOnCall = nextOnCall
            localSlot.isTwsConnected = nextTws
            localSlot.isPocketLocked = nextPocket
            localSlot.batteryPct = nextBattery
            localSlot.tempCelsius = nextTemp
            localSlot.activeTransport = nextTransport

            if (uiChanged) {
                snapshot = buildParticipantsLocked()
            }
            if (meaningfulChange && joined) {
                val now = nowMs()
                if (role == TransportRole.HOST && peers.size > 1) {
                    rosterVersion = (rosterVersion + 1) and 0xFFFF
                    lastRosterBroadcastMs = now
                    rosterPacket = buildRosterPacketLocked(now)
                } else if (role == TransportRole.CLIENT && linkConnected) {
                    lastPeerStateSentMs = now
                    statePacket = buildLocalPeerStatePacketLocked(now)
                }
            }
        }

        snapshot?.let { _participants.value = it }
        rosterPacket?.let { sender?.broadcast(it) }
        statePacket?.let { sender?.broadcast(it) }
    }

    /**
     * Called by [com.motohertz.intercom.transport.ConnectionManager] when the underlying transport
     * link connects (or upgrades/roams to a new transport).
     */
    fun onLinkConnected(transportId: TransportId) {
        var helloPacket: PacketProtocol.Packet? = null
        var snapshot: List<Participant>? = null

        synchronized(lock) {
            if (!active) return
            val now = clock()
            linkConnected = true
            localSlot.activeTransport = transportId
            snapshot = buildParticipantsLocked()

            if (role == TransportRole.CLIENT) {
                // Always send HELLO carrying currentPeerId (0 on initial join, assigned ID on roam!)
                lastHelloSentMs = now
                helloPacket = buildHelloPacketLocked(now)
            }
        }

        snapshot?.let { _participants.value = it }
        helloPacket?.let { sender?.broadcast(it) }
    }

    /**
     * Called when Client or Host switches active transport (make-before-break upgrade or failover).
     */
    fun onTransportRoamed(newTransportId: TransportId) {
        onLinkConnected(newTransportId)
    }

    fun onLinkDisconnected(transportId: TransportId) {
        synchronized(lock) {
            if (!active) return
            if (localSlot.activeTransport == transportId) {
                linkConnected = false
            }
        }
    }

    /**
     * Called when a peer's transport endpoint (e.g. RFCOMM socket) disconnects cleanly.
     */
    fun onEndpointDisconnected(endpointKey: String) {
        var snapshot: List<Participant>? = null
        var rosterPacket: PacketProtocol.Packet? = null
        synchronized(lock) {
            if (!active || role != TransportRole.HOST) return
            var changed = false
            for (slot in peers.values) {
                if (!slot.isSelf && slot.endpointKey == endpointKey && !slot.isReconnecting) {
                    slot.isReconnecting = true
                    changed = true
                }
            }
            if (changed) {
                rosterVersion = (rosterVersion + 1) and 0xFFFF
                val now = clock()
                lastRosterBroadcastMs = now
                rosterPacket = buildRosterPacketLocked(now)
                snapshot = buildParticipantsLocked()
            }
        }
        snapshot?.let { _participants.value = it }
        rosterPacket?.let { sender?.broadcast(it) }
    }

    /**
     * Zero-allocation local audio transmit helper for pre-encoded [PacketProtocol] v2 frames.
     * Skips transmission if not yet joined or if hosting an empty room (0 remote riders).
     */
    fun sendLocalAudioRaw(
        data: ByteArray,
        offset: Int = 0,
        length: Int = data.size - offset
    ): Boolean {
        val canSend = synchronized(lock) {
            if (!active || !joined) false
            else if (role == TransportRole.HOST) peers.size > 1
            else linkConnected
        }
        if (!canSend) return false
        return sender?.broadcastRaw(data, offset, length, urgent = false, excludePeerId = null) ?: false
    }

    /**
     * Sends a cooldown-gated `TYPE_NUDGE` chime to a specific rider or all riders (`SENDER_BROADCAST`).
     */
    fun sendNudge(
        targetPeerId: Int = PacketProtocol.SENDER_BROADCAST,
        kind: Byte = PacketProtocol.NUDGE_ATTENTION_CHIME
    ): Boolean {
        val pkt: PacketProtocol.Packet
        val sendDirectPeerId: Int?
        synchronized(lock) {
            if (!active || !joined) return false
            val now = clock()
            if (lastNudgeSentMs != Long.MIN_VALUE && now - lastNudgeSentMs < nudgeCooldownMs) {
                return false
            }
            if (role == TransportRole.HOST) {
                if (targetPeerId != PacketProtocol.SENDER_BROADCAST && !peers.containsKey(targetPeerId)) {
                    return false
                }
                if (peers.size <= 1) return false
            }
            lastNudgeSentMs = now
            nudgeNonceCounter = (nudgeNonceCounter + 1) and 0x7FFFFFFF
            pkt = PacketProtocol.Packet(
                type = PacketProtocol.TYPE_NUDGE,
                flags = PacketProtocol.FLAG_URGENT,
                senderId = currentPeerId,
                timestampMs = now.toInt(),
                payload = PacketProtocol.buildNudgePayload(
                    sessionTag = sessionTag,
                    targetPeerId = targetPeerId,
                    nudgeKind = kind,
                    nudgeNonce = nudgeNonceCounter
                )
            )
            sendDirectPeerId = if (role == TransportRole.HOST && targetPeerId != PacketProtocol.SENDER_BROADCAST) {
                targetPeerId
            } else {
                null
            }
        }

        val s = sender ?: return false
        return if (sendDirectPeerId != null) {
            s.sendToPeer(sendDirectPeerId, pkt)
        } else {
            s.broadcast(pkt)
        }
    }

    /**
     * Zero-allocation raw wire frame entry point called directly from transport RX threads.
     *
     * Handles `TYPE_AUDIO_ADPCM` and `TYPE_AUDIO_OPUS` with **zero heap allocation**, performing
     * in-place [PacketProtocol.markRelayedInPlace] Host star relay to all other joined peers!
     *
     * @return `true` if the frame was valid Protocol v2 and consumed by this session manager.
     */
    fun onRawFrameReceived(
        transportId: TransportId,
        endpointKey: String,
        buffer: ByteArray,
        offset: Int,
        length: Int
    ): Boolean {
        val hdr = rxHeaderScratch.get() ?: PacketProtocol.PacketHeader()
        if (!PacketProtocol.decodeHeader(buffer, length, hdr, offset)) {
            return false
        }

        if (hdr.type == PacketProtocol.TYPE_AUDIO_ADPCM || hdr.type == PacketProtocol.TYPE_AUDIO_OPUS) {
            return handleRawAudioFrame(transportId, endpointKey, buffer, offset, length, hdr)
        }

        val packet = PacketProtocol.decode(buffer, length, offset) ?: return false
        onPacketReceived(transportId, endpointKey, packet)
        return true
    }

    private fun handleRawAudioFrame(
        transportId: TransportId,
        endpointKey: String,
        buffer: ByteArray,
        offset: Int,
        length: Int,
        hdr: PacketProtocol.PacketHeader
    ): Boolean {
        var accepted = false
        var shouldRelay = false
        var updatedSnapshot: List<Participant>? = null

        synchronized(lock) {
            if (!active || !joined) return false
            val senderId = hdr.senderId
            if (senderId == PacketProtocol.SENDER_UNASSIGNED || senderId == currentPeerId) return false

            val now = nowMs()
            val slot = peers[senderId]
            if (role == TransportRole.HOST) {
                if (slot == null || slot.isSelf) return false
                slot.lastSeenMs = now
                slot.lastAudioRxMs = now
                slot.activeTransport = transportId
                val wasReconnecting = slot.isReconnecting
                slot.isReconnecting = false
                val nextTalking = hdr.isTalking && !hdr.isEndOfTalk
                val talkingChanged = slot.isTalking != nextTalking
                slot.isTalking = nextTalking
                if (wasReconnecting || talkingChanged) {
                    updatedSnapshot = buildParticipantsLocked()
                }
                accepted = true
                shouldRelay = !hdr.isRelayed && peers.size > 2 && relayOnTransport(transportId)
            } else {
                // Client mode: accept audio from Host or any peer known in roster
                hostLastSeenMs = now
                if (slot != null) {
                    slot.lastSeenMs = now
                    slot.lastAudioRxMs = now
                    val wasReconnecting = slot.isReconnecting
                    slot.isReconnecting = false
                    val nextTalking = hdr.isTalking && !hdr.isEndOfTalk
                    val talkingChanged = slot.isTalking != nextTalking
                    slot.isTalking = nextTalking
                    if (wasReconnecting || talkingChanged) {
                        updatedSnapshot = buildParticipantsLocked()
                    }
                }
                accepted = true
            }
        }

        if (!accepted) return false

        updatedSnapshot?.let { _participants.value = it }

        listener?.onAudioFrameForPlayback(
            senderId = hdr.senderId,
            seq = hdr.seq,
            timestampMs = hdr.timestampMs,
            flags = hdr.flags,
            payload = buffer,
            payloadOffset = hdr.payloadOffset,
            payloadLength = hdr.payloadLength
        )

        if (shouldRelay) {
            PacketProtocol.markRelayedInPlace(buffer, offset)
            sender?.broadcastRaw(
                data = buffer,
                offset = offset,
                length = length,
                urgent = false,
                excludePeerId = hdr.senderId
            )
        }
        return true
    }

    /**
     * Handles a decoded [PacketProtocol.Packet] from [transportId] / [endpointKey].
     */
    fun onPacketReceived(
        transportId: TransportId,
        endpointKey: String,
        packet: PacketProtocol.Packet
    ) {
        when (packet.type) {
            PacketProtocol.TYPE_AUDIO_ADPCM, PacketProtocol.TYPE_AUDIO_OPUS -> {
                handlePacketAudio(transportId, endpointKey, packet)
            }
            PacketProtocol.TYPE_HELLO -> handleHello(transportId, endpointKey, packet)
            PacketProtocol.TYPE_JOIN_ACK -> handleJoinAck(transportId, packet)
            PacketProtocol.TYPE_JOIN_REJECT -> handleJoinReject(packet)
            PacketProtocol.TYPE_ROOM_ROSTER -> handleRoomRoster(transportId, packet)
            PacketProtocol.TYPE_PEER_STATE -> handlePeerState(transportId, packet)
            PacketProtocol.TYPE_NUDGE -> handleNudge(transportId, packet)
            PacketProtocol.TYPE_PING -> handlePing(transportId, endpointKey, packet)
            PacketProtocol.TYPE_PONG -> handlePong(packet)
            PacketProtocol.TYPE_BYE -> handleBye(packet)
        }
    }

    private fun handlePacketAudio(
        transportId: TransportId,
        endpointKey: String,
        packet: PacketProtocol.Packet
    ) {
        val scratch = relayEncodeScratch.get() ?: ByteArray(PacketProtocol.MAX_PACKET_SIZE)
        val totalLen = PacketProtocol.encodeInto(packet, scratch, 0)
        val hdr = rxHeaderScratch.get() ?: PacketProtocol.PacketHeader()
        if (!PacketProtocol.decodeHeader(scratch, totalLen, hdr, 0)) return

        if (handleRawAudioFrame(transportId, endpointKey, scratch, 0, totalLen, hdr)) {
            listener?.onAudioPacketForPlayback(packet)
        }
    }

    private fun handleHello(
        transportId: TransportId,
        endpointKey: String,
        packet: PacketProtocol.Packet
    ) {
        val hello = PacketProtocol.parseHelloPayload(packet.payload) ?: return

        var rejectPacket: PacketProtocol.Packet? = null
        var ackPacket: PacketProtocol.Packet? = null
        var rosterPacket: PacketProtocol.Packet? = null
        var assignedPeerIdToBind: Int? = null
        var newlyJoinedParticipant: Participant? = null
        var snapshot: List<Participant>? = null

        synchronized(lock) {
            if (!active || role != TransportRole.HOST) return
            val now = clock()

            // 1. Validate PIN sessionTag
            if (hello.sessionTag != sessionTag) {
                rejectPacket = PacketProtocol.Packet(
                    type = PacketProtocol.TYPE_JOIN_REJECT,
                    flags = PacketProtocol.FLAG_URGENT,
                    senderId = PacketProtocol.SENDER_HOST,
                    timestampMs = now.toInt(),
                    payload = PacketProtocol.buildJoinRejectPayload(
                        clientNonce = hello.clientNonce,
                        reasonCode = PacketProtocol.REJECT_WRONG_PIN
                    )
                )
                return@synchronized
            }

            // 2. Check existing peer by clientNonce (seamless transport roam or idempotent HELLO retry!)
            val existingByNonce = peers.values.firstOrNull { !it.isSelf && it.clientNonce == hello.clientNonce }
            if (existingByNonce != null) {
                existingByNonce.endpointKey = endpointKey
                existingByNonce.callsign = hello.callsign.ifBlank { existingByNonce.callsign }
                existingByNonce.avatarId = RiderAvatars.clampId(hello.avatarId)
                existingByNonce.batteryPct = hello.batteryPct.takeIf { it in 0..100 }
                existingByNonce.activeTransport = transportId
                existingByNonce.isReconnecting = false
                existingByNonce.lastSeenMs = now

                assignedPeerIdToBind = existingByNonce.peerId
                ackPacket = buildJoinAckPacketLocked(hello.clientNonce, existingByNonce.peerId, now)
                rosterVersion = (rosterVersion + 1) and 0xFFFF
                lastRosterBroadcastMs = now
                rosterPacket = buildRosterPacketLocked(now)
                snapshot = buildParticipantsLocked()
                return@synchronized
            }

            // 3. Enforce room capacity (2-6 riders including Host)
            if (peers.size >= maxPeers) {
                rejectPacket = PacketProtocol.Packet(
                    type = PacketProtocol.TYPE_JOIN_REJECT,
                    flags = PacketProtocol.FLAG_URGENT,
                    senderId = PacketProtocol.SENDER_HOST,
                    timestampMs = now.toInt(),
                    payload = PacketProtocol.buildJoinRejectPayload(
                        clientNonce = hello.clientNonce,
                        reasonCode = PacketProtocol.REJECT_ROOM_FULL
                    )
                )
                return@synchronized
            }

            // 4. Honor requestedPeerId if valid & unused (e.g. roam after brief timeout), else assign fresh ID
            val requested = hello.requestedPeerId
            val assignedId = if (
                requested in PacketProtocol.SENDER_MIN_CLIENT..PacketProtocol.SENDER_MAX_CLIENT &&
                !peers.containsKey(requested)
            ) {
                requested
            } else {
                allocateNextPeerIdLocked()
            }

            val newSlot = PeerSlot(
                peerId = assignedId,
                endpointKey = endpointKey,
                clientNonce = hello.clientNonce,
                callsign = hello.callsign.ifBlank { "Rider $assignedId" }.take(24),
                avatarId = RiderAvatars.clampId(hello.avatarId),
                role = ParticipantRole.RIDER,
                isSelf = false,
                batteryPct = hello.batteryPct.takeIf { it in 0..100 },
                activeTransport = transportId,
                lastSeenMs = now
            )
            peers[assignedId] = newSlot
            assignedPeerIdToBind = assignedId
            newlyJoinedParticipant = newSlot.toParticipant()
            ackPacket = buildJoinAckPacketLocked(hello.clientNonce, assignedId, now)
            rosterVersion = (rosterVersion + 1) and 0xFFFF
            lastRosterBroadcastMs = now
            rosterPacket = buildRosterPacketLocked(now)
            snapshot = buildParticipantsLocked()
        }

        rejectPacket?.let {
            sender?.sendToEndpoint(endpointKey, it)
            return
        }

        assignedPeerIdToBind?.let { peerId ->
            sender?.bindPeerEndpoint(peerId, endpointKey)
        }
        ackPacket?.let { ack ->
            sender?.sendToEndpoint(endpointKey, ack)
        }
        rosterPacket?.let { roster ->
            sender?.broadcast(roster)
        }
        snapshot?.let { _participants.value = it }
        newlyJoinedParticipant?.let { listener?.onPeerJoined(it) }
    }

    private fun handleJoinAck(transportId: TransportId, packet: PacketProtocol.Packet) {
        val ack = PacketProtocol.parseJoinAckPayload(packet.payload) ?: return
        var assignedId: Int = PacketProtocol.SENDER_UNASSIGNED
        var newRoomName: String? = null
        var snapshot: List<Participant>? = null
        var initialPeerState: PacketProtocol.Packet? = null

        synchronized(lock) {
            if (!active || role != TransportRole.CLIENT) return
            if (ack.sessionTag != sessionTag || ack.clientNonce != clientNonce) return

            val now = nowMs()
            assignedId = ack.assignedPeerId
            currentPeerId = assignedId
            joined = true
            lastClientRosterVersion = -1
            hostLastSeenMs = now

            if (ack.roomName.isNotBlank()) {
                newRoomName = ack.roomName
            }

            // Re-key self slot with Host-assigned peerId
            peers.entries.removeIf { it.value.isSelf }
            localSlot = localSlot.copy(
                peerId = assignedId,
                activeTransport = transportId,
                lastSeenMs = now
            )
            peers[assignedId] = localSlot

            // Ensure Host entry exists immediately even before first ROOM_ROSTER arrives
            val hostSlot = peers[PacketProtocol.SENDER_HOST]
            if (hostSlot == null) {
                peers[PacketProtocol.SENDER_HOST] = PeerSlot(
                    peerId = PacketProtocol.SENDER_HOST,
                    endpointKey = HOST_ENDPOINT,
                    clientNonce = 0,
                    callsign = ack.hostName.ifBlank { "Host" },
                    avatarId = RiderAvatars.DEFAULT_ID,
                    role = ParticipantRole.HOST,
                    isSelf = false,
                    activeTransport = transportId,
                    lastSeenMs = now
                )
            } else {
                hostSlot.callsign = ack.hostName.ifBlank { hostSlot.callsign }
                hostSlot.isReconnecting = false
                hostSlot.lastSeenMs = now
                hostSlot.activeTransport = transportId
            }

            lastPeerStateSentMs = now
            initialPeerState = buildLocalPeerStatePacketLocked(now)
            snapshot = buildParticipantsLocked()
        }

        if (assignedId == PacketProtocol.SENDER_UNASSIGNED) return
        _localPeerId.value = assignedId
        _isJoined.value = true
        _joinRejection.value = null
        newRoomName?.let { _roomName.value = it }
        snapshot?.let { _participants.value = it }
        initialPeerState?.let { sender?.broadcast(it) }
    }

    private fun handleJoinReject(packet: PacketProtocol.Packet) {
        val reject = PacketProtocol.parseJoinRejectPayload(packet.payload) ?: return
        val event: JoinRejectionEvent
        synchronized(lock) {
            if (!active || role != TransportRole.CLIENT) return
            if (reject.clientNonce != 0 && reject.clientNonce != clientNonce) return
            event = JoinRejectionEvent(
                reasonCode = reject.reasonCode,
                message = rejectReasonMessage(reject.reasonCode),
                timestampMs = clock()
            )
        }
        _joinRejection.value = event
        listener?.onJoinRejected(event.reasonCode, event.message)
    }

    private fun handleRoomRoster(transportId: TransportId, packet: PacketProtocol.Packet) {
        val roster = PacketProtocol.parseRoomRosterPayload(packet.payload) ?: return
        val joinedPeers = ArrayList<Participant>()
        val leftPeers = ArrayList<Participant>()
        var snapshot: List<Participant>? = null

        synchronized(lock) {
            if (!active || role != TransportRole.CLIENT) return
            if (roster.sessionTag != sessionTag) return
            if (lastClientRosterVersion >= 0 &&
                PacketProtocol.seqDiff(roster.rosterVersion, lastClientRosterVersion) < 0
            ) {
                return // Stale out-of-order roster packet
            }

            val now = clock()
            lastClientRosterVersion = roster.rosterVersion
            hostLastSeenMs = now

            val previousRemote = peers.values.filter { !it.isSelf }.associateBy { it.peerId }
            val incomingIds = HashSet<Int>(roster.peers.size)

            for (rec in roster.peers) {
                incomingIds.add(rec.peerId)
                if (rec.peerId == currentPeerId && currentPeerId != PacketProtocol.SENDER_UNASSIGNED) {
                    // Keep authoritative local self state, update Host-measured RTT if available
                    localSlot.rttMs = rec.rttMsOrNull ?: localSlot.rttMs
                    peers[currentPeerId] = localSlot
                    continue
                }

                val existing = peers[rec.peerId]
                val resolvedTransport = TransportId.fromCode(rec.transportCode) ?: transportId
                val updatedSlot = PeerSlot(
                    peerId = rec.peerId,
                    endpointKey = existing?.endpointKey ?: "peer:${rec.peerId}",
                    clientNonce = existing?.clientNonce ?: 0,
                    callsign = rec.callsign,
                    avatarId = RiderAvatars.clampId(rec.avatarId),
                    role = if (rec.isHost) ParticipantRole.HOST else ParticipantRole.RIDER,
                    isSelf = false,
                    isMuted = rec.isMuted,
                    isTalking = rec.isTalking,
                    isOnCall = rec.isOnCall,
                    isReconnecting = rec.isReconnecting,
                    isEcoMode = rec.isEcoMode,
                    isTwsConnected = rec.isTwsConnected,
                    isPocketLocked = rec.isPocketLocked,
                    micMode = MicMode.fromWireCode(rec.micModeCode),
                    rttMs = if (rec.isHost) (existing?.rttMs ?: rec.rttMsOrNull) else rec.rttMsOrNull,
                    batteryPct = rec.batteryPctOrNull,
                    tempCelsius = rec.tempCelsius,
                    activeTransport = resolvedTransport,
                    lastSeenMs = now,
                    lastAudioRxMs = existing?.lastAudioRxMs ?: 0L
                )
                peers[rec.peerId] = updatedSlot
                if (!previousRemote.containsKey(rec.peerId) && rec.peerId != PacketProtocol.SENDER_HOST) {
                    joinedPeers.add(updatedSlot.toParticipant())
                }
            }

            for ((oldId, oldSlot) in previousRemote) {
                if (!incomingIds.contains(oldId)) {
                    peers.remove(oldId)
                    leftPeers.add(oldSlot.toParticipant())
                }
            }

            snapshot = buildParticipantsLocked()
        }

        snapshot?.let { _participants.value = it }
        for (p in joinedPeers) listener?.onPeerJoined(p)
        for (p in leftPeers) listener?.onPeerLeft(p, "Left room")
    }

    private fun handlePeerState(transportId: TransportId, packet: PacketProtocol.Packet) {
        val ps = PacketProtocol.parsePeerStatePayload(packet.payload) ?: return
        var snapshot: List<Participant>? = null
        var rosterPacket: PacketProtocol.Packet? = null

        synchronized(lock) {
            if (!active || !joined) return
            if (ps.sessionTag != sessionTag) return
            val senderId = packet.senderId
            if (senderId == PacketProtocol.SENDER_UNASSIGNED || senderId == currentPeerId) return

            val now = clock()
            val slot = peers[senderId] ?: return
            val wasReconnecting = slot.isReconnecting
            val meaningfulChange =
                slot.isMuted != ps.isMuted ||
                    slot.micMode != MicMode.fromWireCode(ps.micModeCode) ||
                    slot.isOnCall != ps.isOnCall ||
                    slot.isEcoMode != ps.isEcoMode ||
                    slot.isTwsConnected != ps.isTwsConnected ||
                    slot.isPocketLocked != ps.isPocketLocked ||
                    wasReconnecting

            slot.isMuted = ps.isMuted
            slot.isTalking = ps.isTalking
            slot.micMode = MicMode.fromWireCode(ps.micModeCode)
            slot.isOnCall = ps.isOnCall
            slot.isReconnecting = false
            slot.isEcoMode = ps.isEcoMode
            slot.isTwsConnected = ps.isTwsConnected
            slot.isPocketLocked = ps.isPocketLocked
            slot.avatarId = RiderAvatars.clampId(ps.avatarId)
            slot.batteryPct = ps.batteryPctOrNull
            slot.tempCelsius = ps.tempCelsius
            slot.activeTransport = TransportId.fromCode(ps.transportCode) ?: transportId
            slot.lastSeenMs = now
            if (senderId == PacketProtocol.SENDER_HOST) {
                hostLastSeenMs = now
            }

            snapshot = buildParticipantsLocked()
            if (role == TransportRole.HOST && meaningfulChange && peers.size > 1) {
                rosterVersion = (rosterVersion + 1) and 0xFFFF
                lastRosterBroadcastMs = now
                rosterPacket = buildRosterPacketLocked(now)
            }
        }

        snapshot?.let { _participants.value = it }
        rosterPacket?.let { sender?.broadcast(it) }
    }

    private fun handleNudge(transportId: TransportId, packet: PacketProtocol.Packet) {
        val nudge = PacketProtocol.parseNudgePayload(packet.payload) ?: return
        var localBanner: NudgeBanner? = null
        var relayPacket: PacketProtocol.Packet? = null
        var relayTargetPeerId: Int? = null
        var excludePeerId: Int? = null

        synchronized(lock) {
            if (!active || !joined) return
            if (nudge.sessionTag != sessionTag) return
            val senderId = packet.senderId
            if (senderId == PacketProtocol.SENDER_UNASSIGNED || senderId == currentPeerId) return

            val now = clock()
            pruneRecentNudgesLocked(now)
            val dedupeKey = ((senderId.toLong() and 0xFFFFL) shl 32) or (nudge.nudgeNonce.toLong() and 0xFFFFFFFFL)
            if (recentNudges.containsKey(dedupeKey)) return
            recentNudges[dedupeKey] = now

            val senderSlot = peers[senderId]
            if (role == TransportRole.HOST && senderSlot == null) return
            senderSlot?.lastSeenMs = now
            if (senderId == PacketProtocol.SENDER_HOST) hostLastSeenMs = now

            val forMe = nudge.targetPeerId == currentPeerId ||
                nudge.targetPeerId == PacketProtocol.SENDER_BROADCAST
            if (forMe) {
                localBanner = NudgeBanner(
                    fromPeerId = senderId,
                    fromName = senderSlot?.callsign ?: "Rider #$senderId",
                    kind = nudge.nudgeKind,
                    receivedAtMs = now
                )
            }

            // Host star relay for NUDGE excluding originating sender
            if (role == TransportRole.HOST && !packet.isRelayed && relayOnTransport(transportId)) {
                val relayedFlags = (packet.flags.toInt() or
                    PacketProtocol.FLAG_RELAYED.toInt() or
                    PacketProtocol.FLAG_URGENT.toInt()).toByte()
                val relayed = packet.copy(flags = relayedFlags)
                if (nudge.targetPeerId == PacketProtocol.SENDER_BROADCAST) {
                    if (peers.size > 2) {
                        relayPacket = relayed
                        excludePeerId = senderId
                    }
                } else if (nudge.targetPeerId != PacketProtocol.SENDER_HOST &&
                    nudge.targetPeerId != senderId &&
                    peers.containsKey(nudge.targetPeerId)
                ) {
                    relayPacket = relayed
                    relayTargetPeerId = nudge.targetPeerId
                }
            }
        }

        localBanner?.let { banner ->
            _activeNudge.value = banner
            listener?.onNudgeReceived(banner)
        }
        relayPacket?.let { relayed ->
            val target = relayTargetPeerId
            if (target != null) {
                sender?.sendToPeer(target, relayed)
            } else {
                sender?.broadcast(relayed, excludePeerId = excludePeerId)
            }
        }
    }

    private fun handlePing(
        transportId: TransportId,
        endpointKey: String,
        packet: PacketProtocol.Packet
    ) {
        val ping = PacketProtocol.parsePingPayload(packet.payload) ?: return
        val pongPacket: PacketProtocol.Packet
        val replyPeerId: Int?

        synchronized(lock) {
            if (!active) return
            if (ping.sessionTag != sessionTag) return
            val senderId = packet.senderId
            // Clients only answer PING from Host (prevents relay echo storms across shared relays)
            if (role == TransportRole.CLIENT && senderId != PacketProtocol.SENDER_HOST) return
            val now = nowMs()
            peers[senderId]?.let {
                it.lastSeenMs = now
                it.isReconnecting = false
                it.activeTransport = transportId
            }
            if (senderId == PacketProtocol.SENDER_HOST) {
                hostLastSeenMs = now
            }
            pongPacket = PacketProtocol.Packet(
                type = PacketProtocol.TYPE_PONG,
                senderId = currentPeerId,
                timestampMs = now.toInt(),
                payload = PacketProtocol.buildPingPayload(sessionTag, ping.nonce)
            )
            replyPeerId = if (role == TransportRole.HOST && peers.containsKey(senderId)) senderId else null
        }

        val s = sender ?: return
        if (replyPeerId != null) {
            s.sendToPeer(replyPeerId, pongPacket)
        } else {
            s.sendToEndpoint(endpointKey, pongPacket)
        }
    }

    private fun handlePong(packet: PacketProtocol.Packet) {
        val pong = PacketProtocol.parsePingPayload(packet.payload) ?: return
        var snapshot: List<Participant>? = null

        synchronized(lock) {
            if (!active) return
            if (pong.sessionTag != sessionTag) return
            val now = clock()
            val senderId = packet.senderId
            val slot = peers[senderId] ?: return
            slot.lastSeenMs = now
            slot.isReconnecting = false
            if (senderId == PacketProtocol.SENDER_HOST) {
                hostLastSeenMs = now
            }

            val pending = pendingPings[senderId]
            if (pending != null && pending.nonce == pong.nonce) {
                pendingPings.remove(senderId)
                val sampleMs = (now - pending.sentAtMs).coerceIn(0L, 9_999L).toInt()
                val prev = slot.rttMs
                slot.rttMs = if (prev == null) {
                    sampleMs
                } else {
                    (0.7f * prev + 0.3f * sampleMs).roundToInt()
                }
                if (role == TransportRole.CLIENT && senderId == PacketProtocol.SENDER_HOST) {
                    localSlot.rttMs = slot.rttMs
                }
                snapshot = buildParticipantsLocked()
            }
        }

        snapshot?.let { _participants.value = it }
    }

    private fun handleBye(packet: PacketProtocol.Packet) {
        val bye = PacketProtocol.parseByePayload(packet.payload) ?: return
        var departed: Participant? = null
        var unbindPeerId: Int? = null
        var rosterPacket: PacketProtocol.Packet? = null
        var snapshot: List<Participant>? = null
        var hostClosed = false

        synchronized(lock) {
            if (!active) return
            if (bye.sessionTag != sessionTag) return
            val senderId = packet.senderId
            val now = clock()

            if (role == TransportRole.HOST) {
                val slot = peers[senderId] ?: return
                if (slot.isSelf) return
                if (bye.reasonCode == PacketProtocol.BYE_REASON_TRANSPORT_SWITCH) {
                    slot.isReconnecting = true
                    rosterVersion = (rosterVersion + 1) and 0xFFFF
                    lastRosterBroadcastMs = now
                    rosterPacket = buildRosterPacketLocked(now)
                    snapshot = buildParticipantsLocked()
                } else {
                    peers.remove(senderId)
                    pendingPings.remove(senderId)
                    unbindPeerId = senderId
                    departed = slot.toParticipant()
                    rosterVersion = (rosterVersion + 1) and 0xFFFF
                    lastRosterBroadcastMs = now
                    if (peers.size > 1) {
                        rosterPacket = buildRosterPacketLocked(now)
                    }
                    snapshot = buildParticipantsLocked()
                }
            } else {
                // Client receiving BYE from Host
                if (senderId == PacketProtocol.SENDER_HOST) {
                    if (bye.reasonCode == PacketProtocol.BYE_REASON_HOST_CLOSED) {
                        hostClosed = true
                        joined = false
                        peers.entries.removeIf { !it.value.isSelf }
                        snapshot = buildParticipantsLocked()
                    } else if (bye.reasonCode == PacketProtocol.BYE_REASON_TRANSPORT_SWITCH) {
                        peers[PacketProtocol.SENDER_HOST]?.isReconnecting = true
                        snapshot = buildParticipantsLocked()
                    }
                }
            }
        }

        unbindPeerId?.let { sender?.unbindPeer(it) }
        rosterPacket?.let { sender?.broadcast(it) }
        snapshot?.let { _participants.value = it }
        departed?.let { listener?.onPeerLeft(it, "Left room") }
        if (hostClosed) {
            _isJoined.value = false
            listener?.onHostClosedRoom()
        }
    }

    /**
     * Periodic maintenance tick (invoked by [com.motohertz.intercom.transport.ConnectionManager]
     * or manually in deterministic unit tests).
     */
    fun tick() {
        val outboundDirect = ArrayList<Pair<Int, PacketProtocol.Packet>>()
        val outboundBroadcast = ArrayList<PacketProtocol.Packet>()
        val evictedPeers = ArrayList<Participant>()
        val peerIdsToUnbind = ArrayList<Int>()
        var snapshot: List<Participant>? = null
        var clearExpiredNudge = false

        synchronized(lock) {
            if (!active) return
            val now = clock()
            var rosterChanged = false
            var stateChanged = false

            // Expire active nudge banner after display window
            val currentNudge = _activeNudge.value
            if (currentNudge != null && now - currentNudge.receivedAtMs >= nudgeBannerDurationMs) {
                clearExpiredNudge = true
            }

            // Clear stale speaking indicators if FLAG_END_OF_TALK was dropped
            for (slot in peers.values) {
                if (!slot.isSelf && slot.isTalking && now - slot.lastAudioRxMs >= TALKING_HOLD_TIMEOUT_MS) {
                    slot.isTalking = false
                    stateChanged = true
                }
            }

            val effectivePingInterval = if (thermalTier == ThermalTier.ECO) {
                pingIntervalEcoMs
            } else {
                pingIntervalNormalMs
            }
            val effectivePeerStateInterval = if (thermalTier == ThermalTier.ECO) {
                peerStateIntervalEcoMs
            } else {
                peerStateIntervalNormalMs
            }

            if (role == TransportRole.HOST) {
                // 1. Evaluate 6s reconnecting / 10s eviction for remote peers
                val iter = peers.entries.iterator()
                while (iter.hasNext()) {
                    val entry = iter.next()
                    val slot = entry.value
                    if (slot.isSelf) continue
                    val silenceMs = now - slot.lastSeenMs
                    if (silenceMs >= peerEvictMs) {
                        iter.remove()
                        pendingPings.remove(slot.peerId)
                        peerIdsToUnbind.add(slot.peerId)
                        evictedPeers.add(slot.toParticipant())
                        rosterChanged = true
                        stateChanged = true
                    } else if (silenceMs >= peerReconnectingMs && !slot.isReconnecting) {
                        slot.isReconnecting = true
                        rosterChanged = true
                        stateChanged = true
                    }
                }

                // 2. Host roster broadcast on change OR lightweight 5s reconciliation
                if (rosterChanged) {
                    rosterVersion = (rosterVersion + 1) and 0xFFFF
                    lastRosterBroadcastMs = now
                    if (peers.size > 1) {
                        outboundBroadcast.add(buildRosterPacketLocked(now))
                    }
                } else if (peers.size > 1 && now - lastRosterBroadcastMs >= rosterReconcileIntervalMs) {
                    lastRosterBroadcastMs = now
                    outboundBroadcast.add(buildRosterPacketLocked(now))
                }

                // 3. Host periodic PING to each remote peer for RTT tracking
                if (peers.size > 1 &&
                    (lastPingSentMs == Long.MIN_VALUE || now - lastPingSentMs >= effectivePingInterval)
                ) {
                    lastPingSentMs = now
                    for (slot in peers.values) {
                        if (slot.isSelf) continue
                        pingNonceCounter = (pingNonceCounter + 1) and 0x7FFFFFFF
                        val nonce = pingNonceCounter
                        pendingPings[slot.peerId] = PendingPing(nonce, now)
                        outboundDirect.add(
                            slot.peerId to PacketProtocol.Packet(
                                type = PacketProtocol.TYPE_PING,
                                senderId = PacketProtocol.SENDER_HOST,
                                timestampMs = now.toInt(),
                                payload = PacketProtocol.buildPingPayload(sessionTag, nonce)
                            )
                        )
                    }
                }
            } else {
                // Client mode
                if (linkConnected && !joined) {
                    if (lastHelloSentMs == Long.MIN_VALUE || now - lastHelloSentMs >= helloRetryIntervalMs) {
                        lastHelloSentMs = now
                        outboundBroadcast.add(buildHelloPacketLocked(now))
                    }
                } else if (joined) {
                    // Check Host silence
                    val hostSlot = peers[PacketProtocol.SENDER_HOST]
                    if (hostSlot != null) {
                        val hostSilence = now - hostLastSeenMs
                        if (hostSilence >= peerReconnectingMs && !hostSlot.isReconnecting) {
                            hostSlot.isReconnecting = true
                            stateChanged = true
                        }
                    }

                    // Periodic PEER_STATE heartbeat
                    if (linkConnected &&
                        (lastPeerStateSentMs == Long.MIN_VALUE || now - lastPeerStateSentMs >= effectivePeerStateInterval)
                    ) {
                        lastPeerStateSentMs = now
                        outboundBroadcast.add(buildLocalPeerStatePacketLocked(now))
                    }

                    // Periodic PING to Host
                    if (linkConnected &&
                        (lastPingSentMs == Long.MIN_VALUE || now - lastPingSentMs >= effectivePingInterval)
                    ) {
                        lastPingSentMs = now
                        pingNonceCounter = (pingNonceCounter + 1) and 0x7FFFFFFF
                        val nonce = pingNonceCounter
                        pendingPings[PacketProtocol.SENDER_HOST] = PendingPing(nonce, now)
                        outboundBroadcast.add(
                            PacketProtocol.Packet(
                                type = PacketProtocol.TYPE_PING,
                                senderId = currentPeerId,
                                timestampMs = now.toInt(),
                                payload = PacketProtocol.buildPingPayload(sessionTag, nonce)
                            )
                        )
                    }
                }
            }

            if (stateChanged) {
                snapshot = buildParticipantsLocked()
            }
        }

        if (clearExpiredNudge) {
            _activeNudge.value = null
        }
        for (pid in peerIdsToUnbind) {
            sender?.unbindPeer(pid)
        }
        for (pkt in outboundBroadcast) {
            sender?.broadcast(pkt)
        }
        for ((pid, pkt) in outboundDirect) {
            sender?.sendToPeer(pid, pkt)
        }
        snapshot?.let { _participants.value = it }
        for (evicted in evictedPeers) {
            listener?.onPeerLeft(evicted, "Connection timed out")
        }
    }

    // -------------------------------------------------------------------------
    // Internal helpers (caller must hold [lock])
    // -------------------------------------------------------------------------

    private fun allocateNextPeerIdLocked(): Int {
        var candidate = nextAllocPeerId
        var attempts = 0
        while (peers.containsKey(candidate) && attempts < 65530) {
            candidate++
            if (candidate > PacketProtocol.SENDER_MAX_CLIENT) {
                candidate = PacketProtocol.SENDER_MIN_CLIENT
            }
            attempts++
        }
        nextAllocPeerId = if (candidate >= PacketProtocol.SENDER_MAX_CLIENT) {
            PacketProtocol.SENDER_MIN_CLIENT
        } else {
            candidate + 1
        }
        return candidate
    }

    private fun buildHelloPacketLocked(now: Long): PacketProtocol.Packet {
        return PacketProtocol.Packet(
            type = PacketProtocol.TYPE_HELLO,
            flags = PacketProtocol.FLAG_URGENT,
            senderId = currentPeerId,
            timestampMs = now.toInt(),
            payload = PacketProtocol.buildHelloPayload(
                PacketProtocol.HelloPayload(
                    sessionTag = sessionTag,
                    clientNonce = clientNonce,
                    requestedPeerId = currentPeerId,
                    avatarId = localSlot.avatarId,
                    capabilities = PacketProtocol.DEFAULT_CAPABILITIES,
                    batteryPct = localSlot.batteryPct ?: PacketProtocol.BATTERY_UNKNOWN,
                    callsign = localSlot.callsign
                )
            )
        )
    }

    private fun buildJoinAckPacketLocked(
        clientNonce: Int,
        assignedPeerId: Int,
        now: Long
    ): PacketProtocol.Packet {
        return PacketProtocol.Packet(
            type = PacketProtocol.TYPE_JOIN_ACK,
            flags = PacketProtocol.FLAG_URGENT,
            senderId = PacketProtocol.SENDER_HOST,
            timestampMs = now.toInt(),
            payload = PacketProtocol.buildJoinAckPayload(
                PacketProtocol.JoinAckPayload(
                    sessionTag = sessionTag,
                    clientNonce = clientNonce,
                    assignedPeerId = assignedPeerId,
                    maxPeers = maxPeers,
                    hostCapabilities = PacketProtocol.DEFAULT_CAPABILITIES,
                    roomName = _roomName.value,
                    hostName = localSlot.callsign
                )
            )
        )
    }

    private fun buildRosterPacketLocked(now: Long): PacketProtocol.Packet {
        val records = peers.values
            .sortedWith(compareBy<PeerSlot> { it.role != ParticipantRole.HOST }.thenBy { it.peerId })
            .take(maxPeers)
            .map { it.toRosterRecord() }

        return PacketProtocol.Packet(
            type = PacketProtocol.TYPE_ROOM_ROSTER,
            flags = PacketProtocol.FLAG_URGENT,
            senderId = PacketProtocol.SENDER_HOST,
            timestampMs = now.toInt(),
            payload = PacketProtocol.buildRoomRosterPayload(
                PacketProtocol.RoomRosterPayload(
                    sessionTag = sessionTag,
                    rosterVersion = rosterVersion,
                    peers = records
                )
            )
        )
    }

    private fun buildLocalPeerStatePacketLocked(now: Long): PacketProtocol.Packet {
        return PacketProtocol.Packet(
            type = PacketProtocol.TYPE_PEER_STATE,
            senderId = currentPeerId,
            timestampMs = now.toInt(),
            payload = PacketProtocol.buildPeerStatePayload(
                PacketProtocol.PeerStatePayload(
                    sessionTag = sessionTag,
                    stateFlags = localSlot.toWireStateFlags(),
                    avatarId = localSlot.avatarId,
                    batteryPct = localSlot.batteryPct ?: PacketProtocol.BATTERY_UNKNOWN,
                    tempDeciC = PacketProtocol.celsiusToDeciC(localSlot.tempCelsius),
                    transportCode = localSlot.activeTransport?.code
                        ?: PacketProtocol.TRANSPORT_CODE_UNKNOWN
                )
            )
        )
    }

    private fun buildParticipantsLocked(): List<Participant> {
        if (!active) return emptyList()
        val list = if (peers.isEmpty()) {
            listOf(localSlot.toParticipant())
        } else {
            peers.values
                .sortedWith(compareBy<PeerSlot> { it.role != ParticipantRole.HOST }.thenBy { it.peerId })
                .map { it.toParticipant() }
        }
        return list
    }

    private fun pruneRecentNudgesLocked(now: Long) {
        val iter = recentNudges.entries.iterator()
        while (iter.hasNext()) {
            if (now - iter.next().value >= NUDGE_DEDUPE_WINDOW_MS) {
                iter.remove()
            }
        }
    }

    private fun generateNonZeroNonce(): Int {
        var v = random.nextInt()
        if (v == 0) v = 1
        return v
    }

    private fun defaultLocalSlot(): PeerSlot = PeerSlot(
        peerId = PacketProtocol.SENDER_UNASSIGNED,
        endpointKey = LOCAL_ENDPOINT,
        clientNonce = 0,
        callsign = "Rider",
        avatarId = RiderAvatars.DEFAULT_ID,
        role = ParticipantRole.HOST,
        isSelf = true
    )

    companion object {
        private const val LOCAL_ENDPOINT = "local"
        private const val HOST_ENDPOINT = "host"
        private val DEFAULT_CLOCK: () -> Long = { System.nanoTime() / 1_000_000L }

        const val DEFAULT_PEER_RECONNECTING_MS: Long = 6_000L
        const val DEFAULT_PEER_EVICT_MS: Long = 10_000L
        const val DEFAULT_PING_INTERVAL_NORMAL_MS: Long = 2_500L
        const val DEFAULT_PING_INTERVAL_ECO_MS: Long = 5_000L
        const val DEFAULT_PEER_STATE_INTERVAL_NORMAL_MS: Long = 2_000L
        const val DEFAULT_PEER_STATE_INTERVAL_ECO_MS: Long = 5_000L
        const val DEFAULT_ROSTER_RECONCILE_INTERVAL_MS: Long = 5_000L
        const val DEFAULT_NUDGE_COOLDOWN_MS: Long = 3_000L
        const val DEFAULT_NUDGE_BANNER_DURATION_MS: Long = 4_000L
        const val DEFAULT_HELLO_RETRY_INTERVAL_MS: Long = 1_500L
        const val NUDGE_DEDUPE_WINDOW_MS: Long = 5_000L
        const val TALKING_HOLD_TIMEOUT_MS: Long = 600L

        fun rejectReasonMessage(reasonCode: Byte): String = when (reasonCode) {
            PacketProtocol.REJECT_WRONG_PIN -> "Incorrect room PIN"
            PacketProtocol.REJECT_ROOM_FULL -> "Room is full (maximum 6 riders)"
            PacketProtocol.REJECT_VERSION_MISMATCH -> "MotoHertz app version mismatch"
            PacketProtocol.REJECT_HOST_CLOSING -> "Host is closing the room"
            PacketProtocol.REJECT_BANNED -> "Unable to join this room"
            else -> "Join request rejected"
        }
    }
}
