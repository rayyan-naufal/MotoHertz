package com.motohertz.intercom

import com.motohertz.intercom.core.PacketProtocol
import com.motohertz.intercom.data.MicMode
import com.motohertz.intercom.domain.NudgeBanner
import com.motohertz.intercom.domain.Participant
import com.motohertz.intercom.domain.ParticipantRole
import com.motohertz.intercom.domain.RoomSessionManager
import com.motohertz.intercom.domain.ThermalTier
import com.motohertz.intercom.transport.TransportId
import com.motohertz.intercom.transport.TransportRole
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RoomSessionManagerTest {

    private data class SentEnvelope(
        val targetPeerId: Int?,
        val targetEndpoint: String?,
        val excludePeerId: Int?,
        val isBroadcast: Boolean,
        val rawBytes: ByteArray
    ) {
        val packet: PacketProtocol.Packet?
            get() = PacketProtocol.decode(rawBytes)
    }

    private class RecordingSender(
        override var activeTransportId: TransportId? = TransportId.LAN_UDP
    ) : RoomSessionManager.PacketSender {
        val sent = mutableListOf<SentEnvelope>()
        val boundEndpoints = LinkedHashMap<Int, String>()
        val unboundPeerIds = mutableListOf<Int>()

        override fun bindPeerEndpoint(peerId: Int, endpointKey: String) {
            boundEndpoints[peerId] = endpointKey
        }

        override fun unbindPeer(peerId: Int) {
            boundEndpoints.remove(peerId)
            unboundPeerIds.add(peerId)
        }

        override fun sendToPeer(peerId: Int, packet: PacketProtocol.Packet): Boolean {
            sent.add(
                SentEnvelope(
                    targetPeerId = peerId,
                    targetEndpoint = boundEndpoints[peerId],
                    excludePeerId = null,
                    isBroadcast = false,
                    rawBytes = PacketProtocol.encode(packet)
                )
            )
            return true
        }

        override fun sendToEndpoint(endpointKey: String, packet: PacketProtocol.Packet): Boolean {
            sent.add(
                SentEnvelope(
                    targetPeerId = null,
                    targetEndpoint = endpointKey,
                    excludePeerId = null,
                    isBroadcast = false,
                    rawBytes = PacketProtocol.encode(packet)
                )
            )
            return true
        }

        override fun broadcast(packet: PacketProtocol.Packet, excludePeerId: Int?): Boolean {
            sent.add(
                SentEnvelope(
                    targetPeerId = null,
                    targetEndpoint = null,
                    excludePeerId = excludePeerId,
                    isBroadcast = true,
                    rawBytes = PacketProtocol.encode(packet)
                )
            )
            return true
        }

        override fun broadcastRaw(
            data: ByteArray,
            offset: Int,
            length: Int,
            urgent: Boolean,
            excludePeerId: Int?
        ): Boolean {
            sent.add(
                SentEnvelope(
                    targetPeerId = null,
                    targetEndpoint = null,
                    excludePeerId = excludePeerId,
                    isBroadcast = true,
                    rawBytes = data.copyOfRange(offset, offset + length)
                )
            )
            return true
        }

        fun clear() = sent.clear()
    }

    private fun helloPacket(
        pin: String,
        clientNonce: Int,
        callsign: String,
        requestedPeerId: Int = 0,
        avatarId: Int = 1,
        batteryPct: Int = 85
    ): PacketProtocol.Packet = PacketProtocol.Packet(
        type = PacketProtocol.TYPE_HELLO,
        flags = PacketProtocol.FLAG_URGENT,
        senderId = requestedPeerId,
        payload = PacketProtocol.buildHelloPayload(
            PacketProtocol.HelloPayload(
                sessionTag = PacketProtocol.pinToSessionTag(pin),
                clientNonce = clientNonce,
                requestedPeerId = requestedPeerId,
                avatarId = avatarId,
                batteryPct = batteryPct,
                callsign = callsign
            )
        )
    )

    @Test
    fun hostValidatesPinAcceptsUpToSixRidersAndRejectsWrongPinOrSeventhRider() {
        var now = 1_000L
        val hostSender = RecordingSender(TransportId.WIFI_DIRECT)
        val joined = mutableListOf<Participant>()
        val host = RoomSessionManager(clock = { now }).apply {
            attachSender(hostSender)
            setListener(object : RoomSessionManager.Listener {
                override fun onPeerJoined(participant: Participant) {
                    joined.add(participant)
                }
            })
        }

        host.startSession(
            role = TransportRole.HOST,
            pin = "4829",
            callsign = "Rayyan",
            roomName = "Lembang Loop"
        )
        assertEquals(1, host.participants.value.size)
        assertEquals(ParticipantRole.HOST, host.participants.value[0].role)

        // Wrong PIN rejected immediately
        host.onPacketReceived(
            TransportId.WIFI_DIRECT,
            "192.168.49.99:45678",
            helloPacket(pin = "9999", clientNonce = 100, callsign = "Stranger")
        )
        val wrongPinReply = hostSender.sent.single().packet!!
        assertEquals(PacketProtocol.TYPE_JOIN_REJECT, wrongPinReply.type)
        assertEquals(
            PacketProtocol.REJECT_WRONG_PIN,
            PacketProtocol.parseJoinRejectPayload(wrongPinReply.payload)!!.reasonCode
        )
        assertEquals(1, host.participants.value.size)

        // Admit 5 valid riders (total 6 including Host)
        for (i in 1..5) {
            hostSender.clear()
            host.onPacketReceived(
                TransportId.WIFI_DIRECT,
                "192.168.49.${10 + i}:45678",
                helloPacket(pin = "4829", clientNonce = 1000 + i, callsign = "Rider$i", avatarId = i % 6)
            )
            val ack = hostSender.sent.first { it.packet?.type == PacketProtocol.TYPE_JOIN_ACK }.packet!!
            val parsedAck = PacketProtocol.parseJoinAckPayload(ack.payload)!!
            assertEquals(1 + i, parsedAck.assignedPeerId)
            assertEquals("Lembang Loop", parsedAck.roomName)
            assertEquals("Rayyan", parsedAck.hostName)

            val rosterPkt = hostSender.sent.first { it.packet?.type == PacketProtocol.TYPE_ROOM_ROSTER }.packet!!
            val roster = PacketProtocol.parseRoomRosterPayload(rosterPkt.payload)!!
            assertEquals(1 + i, roster.peers.size)
        }

        assertEquals(6, host.participants.value.size)
        assertEquals(5, joined.size)

        // 7th rider rejected with REJECT_ROOM_FULL
        hostSender.clear()
        host.onPacketReceived(
            TransportId.WIFI_DIRECT,
            "192.168.49.77:45678",
            helloPacket(pin = "4829", clientNonce = 9999, callsign = "Rider7")
        )
        val fullReply = hostSender.sent.single().packet!!
        assertEquals(PacketProtocol.TYPE_JOIN_REJECT, fullReply.type)
        assertEquals(
            PacketProtocol.REJECT_ROOM_FULL,
            PacketProtocol.parseJoinRejectPayload(fullReply.payload)!!.reasonCode
        )
        assertEquals(6, host.participants.value.size)
    }

    @Test
    fun hostPerformsZeroDecodeAudioRelayMarkingFlagRelayedAndExcludingOriginSender() {
        var now = 2_000L
        val hostSender = RecordingSender(TransportId.LAN_UDP)
        val localPlaybackSenders = mutableListOf<Int>()
        val localPlaybackPayloads = mutableListOf<ByteArray>()

        val host = RoomSessionManager(clock = { now }).apply {
            attachSender(hostSender)
            setListener(object : RoomSessionManager.Listener {
                override fun onAudioFrameForPlayback(
                    senderId: Int,
                    seq: Int,
                    timestampMs: Int,
                    flags: Byte,
                    payload: ByteArray,
                    payloadOffset: Int,
                    payloadLength: Int
                ) {
                    localPlaybackSenders.add(senderId)
                    localPlaybackPayloads.add(payload.copyOfRange(payloadOffset, payloadOffset + payloadLength))
                }
            })
        }

        host.startSession(role = TransportRole.HOST, pin = "4829", callsign = "Host")
        host.onPacketReceived(TransportId.LAN_UDP, "192.168.43.2:45679", helloPacket("4829", 201, "Alice"))
        host.onPacketReceived(TransportId.LAN_UDP, "192.168.43.3:45679", helloPacket("4829", 202, "Bob"))
        hostSender.clear()

        // Alice (peerId=2) sends a raw ADPCM audio frame
        val adpcm = ByteArray(164) { (it * 5).toByte() }
        val wireBuf = ByteArray(PacketProtocol.MAX_PACKET_SIZE)
        val len = PacketProtocol.encodeAudioInto(
            dest = wireBuf,
            senderId = 2,
            seq = 12,
            timestampMs = 4_000,
            flags = PacketProtocol.FLAG_TALKING,
            adpcmData = adpcm
        )

        val consumed = host.onRawFrameReceived(TransportId.LAN_UDP, "192.168.43.2:45679", wireBuf, 0, len)
        assertTrue(consumed)

        // 1. Delivered locally to Host playback with exact ADPCM bytes
        assertEquals(listOf(2), localPlaybackSenders)
        assertArrayEquals(adpcm, localPlaybackPayloads.single())

        // 2. Relayed with FLAG_RELAYED stamped in-place and Alice (peerId=2) excluded!
        assertEquals(1, hostSender.sent.size)
        val relayed = hostSender.sent.single()
        assertTrue(relayed.isBroadcast)
        assertEquals(2, relayed.excludePeerId)
        val relayedPkt = relayed.packet!!
        assertEquals(PacketProtocol.TYPE_AUDIO_ADPCM, relayedPkt.type)
        assertEquals(2, relayedPkt.senderId)
        assertEquals(12, relayedPkt.seq)
        assertTrue("FLAG_RELAYED must be set on relayed frame", relayedPkt.isRelayed)
        assertArrayEquals(adpcm, relayedPkt.payload)

        // 3. Incoming packet that ALREADY has FLAG_RELAYED must NOT be re-relayed (anti-loop!)
        hostSender.clear()
        host.onRawFrameReceived(TransportId.LAN_UDP, "192.168.43.3:45679", wireBuf, 0, len)
        assertEquals("Already-relayed frame must not loop", 0, hostSender.sent.size)
    }

    @Test
    fun clientTransportRoamPreservesPeerIdWithoutDuplicateGhostPeers() {
        var now = 5_000L
        val hostSender = RecordingSender(TransportId.WIFI_DIRECT)
        val clientSender = RecordingSender(TransportId.WIFI_DIRECT)
        val hostJoinedEvents = mutableListOf<Participant>()

        val host = RoomSessionManager(clock = { now }).apply {
            attachSender(hostSender)
            setListener(object : RoomSessionManager.Listener {
                override fun onPeerJoined(participant: Participant) {
                    hostJoinedEvents.add(participant)
                }
            })
        }
        val client = RoomSessionManager(clock = { now }).apply {
            attachSender(clientSender)
        }

        host.startSession(role = TransportRole.HOST, pin = "1234", callsign = "HostRider", roomName = "Bandung")
        client.startSession(role = TransportRole.CLIENT, pin = "1234", callsign = "Pillion")

        // Initial connect over Wi-Fi Direct
        client.onLinkConnected(TransportId.WIFI_DIRECT)
        val initialHello = clientSender.sent.single().packet!!
        assertEquals(PacketProtocol.TYPE_HELLO, initialHello.type)
        assertEquals(0, PacketProtocol.parseHelloPayload(initialHello.payload)!!.requestedPeerId)

        host.onPacketReceived(TransportId.WIFI_DIRECT, "192.168.49.10:45678", initialHello)
        for (env in hostSender.sent) {
            client.onPacketReceived(TransportId.WIFI_DIRECT, "host", env.packet!!)
        }
        assertTrue(client.isJoined.value)
        val assignedPeerId = client.localPeerId.value
        assertEquals(2, assignedPeerId)
        assertEquals(2, host.participants.value.size)
        assertEquals(1, hostJoinedEvents.size)
        assertEquals("192.168.49.10:45678", hostSender.boundEndpoints[2])

        // Client roams to Bluetooth RFCOMM (new endpointKey!)
        clientSender.clear()
        hostSender.clear()
        clientSender.activeTransportId = TransportId.BLUETOOTH_RFCOMM
        hostSender.activeTransportId = TransportId.BLUETOOTH_RFCOMM
        client.onTransportRoamed(TransportId.BLUETOOTH_RFCOMM)

        val roamHello = clientSender.sent.single().packet!!
        assertEquals(PacketProtocol.TYPE_HELLO, roamHello.type)
        assertEquals(assignedPeerId, PacketProtocol.parseHelloPayload(roamHello.payload)!!.requestedPeerId)

        host.onPacketReceived(TransportId.BLUETOOTH_RFCOMM, "AA:BB:CC:DD:EE:FF", roamHello)
        for (env in hostSender.sent) {
            client.onPacketReceived(TransportId.BLUETOOTH_RFCOMM, "host", env.packet!!)
        }

        // Same peerId preserved, endpoint updated, ZERO duplicate ghost peers, no duplicate join event!
        assertEquals(assignedPeerId, client.localPeerId.value)
        assertEquals(2, host.participants.value.size)
        assertEquals(1, hostJoinedEvents.size)
        assertEquals("AA:BB:CC:DD:EE:FF", hostSender.boundEndpoints[2])
        assertEquals(TransportId.BLUETOOTH_RFCOMM, host.participants.value.first { it.peerId == 2 }.activeTransport)
    }

    @Test
    fun nudgeDeliveryRelaysDedupesEnforcesCooldownAndExpiresBanner() {
        var now = 10_000L
        val hostSender = RecordingSender(TransportId.LAN_UDP)
        val receivedBanners = mutableListOf<NudgeBanner>()

        val host = RoomSessionManager(clock = { now }, nudgeCooldownMs = 3_000L, nudgeBannerDurationMs = 4_000L).apply {
            attachSender(hostSender)
            setListener(object : RoomSessionManager.Listener {
                override fun onNudgeReceived(banner: NudgeBanner) {
                    receivedBanners.add(banner)
                }
            })
        }

        host.startSession(role = TransportRole.HOST, pin = "4829", callsign = "Host")
        host.onPacketReceived(TransportId.LAN_UDP, "ep2", helloPacket("4829", 21, "Alice"))
        host.onPacketReceived(TransportId.LAN_UDP, "ep3", helloPacket("4829", 22, "Bob"))
        hostSender.clear()

        // Alice broadcasts a NUDGE -> Host displays banner AND relays to Bob (excluding Alice)
        val nudge = PacketProtocol.Packet(
            type = PacketProtocol.TYPE_NUDGE,
            flags = PacketProtocol.FLAG_URGENT,
            senderId = 2,
            payload = PacketProtocol.buildNudgePayload(
                sessionTag = PacketProtocol.pinToSessionTag("4829"),
                targetPeerId = PacketProtocol.SENDER_BROADCAST,
                nudgeKind = PacketProtocol.NUDGE_PULL_OVER_ALERT,
                nudgeNonce = 505
            )
        )
        host.onPacketReceived(TransportId.LAN_UDP, "ep2", nudge)
        assertEquals(1, receivedBanners.size)
        assertEquals("Alice", receivedBanners[0].fromName)
        assertEquals(PacketProtocol.NUDGE_PULL_OVER_ALERT, receivedBanners[0].kind)
        assertNotNull(host.activeNudge.value)

        val relayedNudge = hostSender.sent.single()
        assertTrue(relayedNudge.isBroadcast)
        assertEquals(2, relayedNudge.excludePeerId)
        assertTrue(relayedNudge.packet!!.isRelayed)

        // Duplicate (senderId=2, nonce=505) within 5s must be deduplicated
        hostSender.clear()
        host.onPacketReceived(TransportId.LAN_UDP, "ep2", nudge)
        assertEquals(1, receivedBanners.size)
        assertEquals(0, hostSender.sent.size)

        // Host sendNudge enforces 3s cooldown
        assertTrue(host.sendNudge(targetPeerId = 3, kind = PacketProtocol.NUDGE_ATTENTION_CHIME))
        assertFalse("Second nudge within cooldown must be blocked", host.sendNudge(targetPeerId = 3))
        now += 3_000L
        assertTrue("Nudge allowed after cooldown", host.sendNudge(targetPeerId = 3))

        // Banner expires after 4_000ms (total elapsed since received at 10_000L is now 14_000L)
        now += 1_000L
        host.tick()
        assertNull(host.activeNudge.value)
    }

    @Test
    fun peerHealthLifecycleMarksReconnectingAt6sEvictsAt10sAndHandlesCleanBye() {
        var now = 1_000L
        val hostSender = RecordingSender(TransportId.WIFI_DIRECT)
        val departed = mutableListOf<Pair<Participant, String>>()

        val host = RoomSessionManager(clock = { now }).apply {
            attachSender(hostSender)
            setListener(object : RoomSessionManager.Listener {
                override fun onPeerLeft(participant: Participant, reason: String) {
                    departed.add(participant to reason)
                }
            })
        }

        host.startSession(role = TransportRole.HOST, pin = "4829", callsign = "Host")
        host.onPacketReceived(TransportId.WIFI_DIRECT, "ep2", helloPacket("4829", 301, "RiderA"))
        host.onPacketReceived(TransportId.WIFI_DIRECT, "ep3", helloPacket("4829", 302, "RiderB"))
        assertEquals(3, host.participants.value.size)

        // RiderB sends clean BYE -> immediately removed, unbound, roster broadcast
        hostSender.clear()
        host.onPacketReceived(
            TransportId.WIFI_DIRECT,
            "ep3",
            PacketProtocol.Packet(
                type = PacketProtocol.TYPE_BYE,
                flags = PacketProtocol.FLAG_URGENT,
                senderId = 3,
                payload = PacketProtocol.buildByePayload(
                    PacketProtocol.pinToSessionTag("4829"),
                    PacketProtocol.BYE_REASON_USER_LEFT
                )
            )
        )
        assertEquals(2, host.participants.value.size)
        assertTrue(hostSender.unboundPeerIds.contains(3))
        assertEquals(1, departed.size)
        assertEquals("RiderB", departed[0].first.displayName)
        assertTrue(hostSender.sent.any { it.packet?.type == PacketProtocol.TYPE_ROOM_ROSTER })

        // RiderA silent for 5_999ms -> still healthy
        now += 5_999L
        host.tick()
        assertFalse(host.participants.value.first { it.peerId == 2 }.isReconnecting)

        // At 6_000ms silence -> marked isReconnecting = true & roster updated
        hostSender.clear()
        now += 1L
        host.tick()
        assertTrue(host.participants.value.first { it.peerId == 2 }.isReconnecting)
        assertTrue(hostSender.sent.any { it.packet?.type == PacketProtocol.TYPE_ROOM_ROSTER })

        // At 10_000ms silence -> evicted, unbound, onPeerLeft fired
        hostSender.clear()
        now += 4_000L
        host.tick()
        assertEquals(1, host.participants.value.size) // Only Host remains
        assertTrue(hostSender.unboundPeerIds.contains(2))
        assertEquals(2, departed.size)
        assertEquals("RiderA", departed[1].first.displayName)
    }

    @Test
    fun rttPingCadenceAdaptsBetweenNormal2500msAndThermalEco5000msAndTracksEwma() {
        var now = 10_000L
        val hostSender = RecordingSender(TransportId.LAN_UDP)
        val host = RoomSessionManager(clock = { now }).apply {
            attachSender(hostSender)
        }

        host.startSession(role = TransportRole.HOST, pin = "4829", callsign = "Host", micMode = MicMode.VOX)
        host.onPacketReceived(TransportId.LAN_UDP, "ep2", helloPacket("4829", 401, "Pillion"))
        hostSender.clear()

        // First tick sends PING immediately
        host.tick()
        val firstPing = hostSender.sent.single { it.packet?.type == PacketProtocol.TYPE_PING }.packet!!
        val firstNonce = PacketProtocol.parsePingPayload(firstPing.payload)!!.nonce

        // PONG returns 40ms later -> RTT = 40ms
        now += 40L
        host.onPacketReceived(
            TransportId.LAN_UDP,
            "ep2",
            PacketProtocol.Packet(
                type = PacketProtocol.TYPE_PONG,
                senderId = 2,
                payload = PacketProtocol.buildPingPayload(PacketProtocol.pinToSessionTag("4829"), firstNonce)
            )
        )
        assertEquals(40, host.participants.value.first { it.peerId == 2 }.rttMs)

        // Normal mode: next PING sent at +2_500ms from first PING (now was 10_040, so advance +2_459ms -> no ping)
        hostSender.clear()
        now = 12_499L
        host.tick()
        assertEquals(0, hostSender.sent.count { it.packet?.type == PacketProtocol.TYPE_PING })

        now = 12_500L
        host.tick()
        val secondPing = hostSender.sent.single { it.packet?.type == PacketProtocol.TYPE_PING }.packet!!
        val secondNonce = PacketProtocol.parsePingPayload(secondPing.payload)!!.nonce

        // PONG returns 100ms later -> EWMA: round(0.7 * 40 + 0.3 * 100) = 58ms
        now += 100L
        host.onPacketReceived(
            TransportId.LAN_UDP,
            "ep2",
            PacketProtocol.Packet(
                type = PacketProtocol.TYPE_PONG,
                senderId = 2,
                payload = PacketProtocol.buildPingPayload(PacketProtocol.pinToSessionTag("4829"), secondNonce)
            )
        )
        assertEquals(58, host.participants.value.first { it.peerId == 2 }.rttMs)

        // Switch to Thermal Eco mode -> PING cadence slows to 5_000ms!
        host.setThermalTier(ThermalTier.ECO)
        hostSender.clear()
        now = 12_500L + 4_999L
        host.tick()
        assertEquals(0, hostSender.sent.count { it.packet?.type == PacketProtocol.TYPE_PING })

        now = 12_500L + 5_000L
        host.tick()
        assertEquals(1, hostSender.sent.count { it.packet?.type == PacketProtocol.TYPE_PING })
    }

    @Test
    fun concurrentUpdateLocalStateNeverClobbersOtherThreadsFields() {
        val session = RoomSessionManager()
        session.startSession(role = TransportRole.HOST, pin = "4829", callsign = "Rider", micMode = MicMode.VOX)

        val startLatch = java.util.concurrent.CountDownLatch(1)
        val t1 = Thread {
            startLatch.await()
            for (i in 1..400) {
                session.updateLocalState(isTalking = (i % 2 == 0))
            }
            session.updateLocalState(isTalking = true)
        }
        val t2 = Thread {
            startLatch.await()
            for (i in 1..400) {
                session.updateLocalState(isMuted = (i % 2 == 0), isTwsConnected = true)
            }
            session.updateLocalState(isMuted = true, micMode = MicMode.PTT)
        }
        t1.start()
        t2.start()
        startLatch.countDown()
        t1.join(3_000)
        t2.join(3_000)

        val self = session.participants.value.single { it.isSelf }
        assertTrue("isTalking update from thread 1 must not be clobbered", self.isTalking)
        assertTrue("isMuted update from thread 2 must not be clobbered", self.isMuted)
        assertTrue("isTwsConnected update from thread 2 must not be clobbered", self.isTwsConnected)
        assertEquals(MicMode.PTT, self.micMode)
    }

    @Test
    fun clientJoinAckResetsRosterVersionAfterHostRestartAndIgnoresNonHostPing() {
        var now = 1_000L
        val clientSender = RecordingSender(TransportId.INTERNET_RELAY)
        val client = RoomSessionManager(clock = { now }).apply {
            attachSender(clientSender)
        }
        client.startSession(role = TransportRole.CLIENT, pin = "4829", callsign = "Pillion")
        client.onLinkConnected(TransportId.INTERNET_RELAY)
        val hello = clientSender.sent.last { it.packet?.type == PacketProtocol.TYPE_HELLO }.packet!!
        val nonce = PacketProtocol.parseHelloPayload(hello.payload)!!.clientNonce

        fun ackPacket(): PacketProtocol.Packet = PacketProtocol.Packet(
            type = PacketProtocol.TYPE_JOIN_ACK,
            flags = PacketProtocol.FLAG_URGENT,
            senderId = PacketProtocol.SENDER_HOST,
            payload = PacketProtocol.buildJoinAckPayload(
                PacketProtocol.JoinAckPayload(
                    sessionTag = PacketProtocol.pinToSessionTag("4829"),
                    clientNonce = nonce,
                    assignedPeerId = 2,
                    hostName = "Host"
                )
            )
        )

        client.onPacketReceived(TransportId.INTERNET_RELAY, "relay", ackPacket())

        // High rosterVersion = 25 received before Host restart
        client.onPacketReceived(
            TransportId.INTERNET_RELAY,
            "relay",
            PacketProtocol.Packet(
                type = PacketProtocol.TYPE_ROOM_ROSTER,
                flags = PacketProtocol.FLAG_URGENT,
                senderId = PacketProtocol.SENDER_HOST,
                payload = PacketProtocol.buildRoomRosterPayload(
                    PacketProtocol.RoomRosterPayload(
                        sessionTag = PacketProtocol.pinToSessionTag("4829"),
                        rosterVersion = 25,
                        peers = listOf(
                            PacketProtocol.RosterPeerRecord(1, PacketProtocol.STATE_FLAG_HOST, callsign = "Host"),
                            PacketProtocol.RosterPeerRecord(2, 0, callsign = "Pillion"),
                            PacketProtocol.RosterPeerRecord(3, 0, callsign = "OldPeer")
                        )
                    )
                )
            )
        )
        assertEquals(3, client.participants.value.size)

        // Client ignores PING from another client (senderId = 3) over shared relay -> zero echo storm!
        clientSender.clear()
        client.onPacketReceived(
            TransportId.INTERNET_RELAY,
            "relay",
            PacketProtocol.Packet(
                type = PacketProtocol.TYPE_PING,
                senderId = 3,
                payload = PacketProtocol.buildPingPayload(PacketProtocol.pinToSessionTag("4829"), 99)
            )
        )
        assertEquals(0, clientSender.sent.size)

        // Host restarts -> new JOIN_ACK resets lastClientRosterVersion -> fresh rosterVersion = 1 accepted!
        client.onPacketReceived(TransportId.INTERNET_RELAY, "relay", ackPacket())
        client.onPacketReceived(
            TransportId.INTERNET_RELAY,
            "relay",
            PacketProtocol.Packet(
                type = PacketProtocol.TYPE_ROOM_ROSTER,
                flags = PacketProtocol.FLAG_URGENT,
                senderId = PacketProtocol.SENDER_HOST,
                payload = PacketProtocol.buildRoomRosterPayload(
                    PacketProtocol.RoomRosterPayload(
                        sessionTag = PacketProtocol.pinToSessionTag("4829"),
                        rosterVersion = 1,
                        peers = listOf(
                            PacketProtocol.RosterPeerRecord(1, PacketProtocol.STATE_FLAG_HOST, callsign = "Host"),
                            PacketProtocol.RosterPeerRecord(2, 0, callsign = "Pillion")
                        )
                    )
                )
            )
        )
        assertEquals(2, client.participants.value.size)
    }
}
