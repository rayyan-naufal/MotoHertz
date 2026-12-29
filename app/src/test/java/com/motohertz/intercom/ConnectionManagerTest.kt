package com.motohertz.intercom

import com.motohertz.intercom.core.PacketProtocol
import com.motohertz.intercom.domain.DiagnosticCode
import com.motohertz.intercom.domain.DiagnosticEvent
import com.motohertz.intercom.domain.DiagnosticSeverity
import com.motohertz.intercom.domain.QuickFixAction
import com.motohertz.intercom.domain.RoomSessionManager
import com.motohertz.intercom.domain.ThermalTier
import com.motohertz.intercom.transport.ConnectionManager
import com.motohertz.intercom.transport.IntercomTransport
import com.motohertz.intercom.transport.IntercomTransportListener
import com.motohertz.intercom.transport.Transport
import com.motohertz.intercom.transport.TransportId
import com.motohertz.intercom.transport.TransportListener
import com.motohertz.intercom.transport.TransportPreset
import com.motohertz.intercom.transport.TransportRole
import com.motohertz.intercom.transport.TransportStartConfig
import com.motohertz.intercom.transport.TransportState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ConnectionManagerTest {

    private class FakeTransport(
        override val id: TransportId,
        var preconditionMet: Boolean = true,
        var startIntoState: TransportState = TransportState.SEARCHING
    ) : IntercomTransport {
        override var state: TransportState = TransportState.STOPPED
            private set

        var startCount: Int = 0
        var stopCount: Int = 0
        var listener: TransportListener? = null
        var v2Listener: IntercomTransportListener? = null
        val sentPackets = mutableListOf<PacketProtocol.Packet>()

        override fun isPreconditionMet(): Boolean = preconditionMet

        override fun start(role: TransportRole, pin: String, listener: TransportListener) {
            this.listener = listener
            this.v2Listener = listener as? IntercomTransportListener
            startCount++
            setState(startIntoState, "Fake $startIntoState")
        }

        override fun start(config: TransportStartConfig, listener: IntercomTransportListener) {
            this.listener = listener
            this.v2Listener = listener
            startCount++
            setState(startIntoState, "Fake $startIntoState")
        }

        override fun send(packet: PacketProtocol.Packet): Boolean {
            if (state != TransportState.CONNECTED) return false
            sentPackets.add(packet)
            return true
        }

        override fun stop() {
            stopCount++
            state = TransportState.STOPPED
            listener = null
            v2Listener = null
        }

        fun setState(newState: TransportState, detail: String = "") {
            state = newState
            val v2 = v2Listener
            if (v2 != null) {
                v2.onTransportStateChanged(id, newState, detail)
            } else {
                listener?.onTransportStateChanged(id, newState, detail)
            }
        }

        fun emitPacket(packet: PacketProtocol.Packet, endpointKey: String = "peer") {
            val v2 = v2Listener
            if (v2 != null) {
                v2.onPacketReceivedFromPeer(id, endpointKey, packet)
            } else {
                listener?.onPacketReceived(id, packet)
            }
        }

        /** Simulates real v2 transport dispatch: raw fast-path first, falling back to decoded packet. */
        fun emitRawFrame(packet: PacketProtocol.Packet, endpointKey: String = "peer") {
            val raw = PacketProtocol.encode(packet)
            val v2 = v2Listener
            if (v2 != null) {
                if (!v2.onRawFrameReceived(id, endpointKey, raw, 0, raw.size)) {
                    val decoded = PacketProtocol.decode(raw, raw.size) ?: return
                    v2.onPacketReceivedFromPeer(id, endpointKey, decoded)
                }
            } else {
                listener?.onPacketReceived(id, packet)
            }
        }

        fun emitDiagnostic(event: DiagnosticEvent) {
            v2Listener?.onDiagnosticEvent(event)
        }
    }

    private class RecordingListener : ConnectionManager.ConnectionListener {
        var activeTransport: TransportId? = null
        var activeState: TransportState = TransportState.STOPPED
        var peerConnected: Boolean = false
        var lastRttMs: Int? = null
        var lastPeerTempC: Float? = null
        val audioReceived = mutableListOf<PacketProtocol.Packet>()

        override fun onActiveTransportChanged(id: TransportId?, state: TransportState, detail: String) {
            activeTransport = id
            activeState = state
        }

        override fun onPeerStatusChanged(peerConnected: Boolean, rttMs: Int?, peerTempC: Float?) {
            this.peerConnected = peerConnected
            this.lastRttMs = rttMs
            this.lastPeerTempC = peerTempC
        }

        override fun onAudioPacketReceived(packet: PacketProtocol.Packet) {
            audioReceived.add(packet)
        }
    }

    @Suppress("DEPRECATION")
    private fun heartbeatPacket(pin: String, tempC: Float? = 35.5f): PacketProtocol.Packet {
        val tag = PacketProtocol.pinToSessionTag(pin)
        return PacketProtocol.Packet(
            type = PacketProtocol.TYPE_HEARTBEAT,
            payload = PacketProtocol.buildHeartbeatPayload(tag, tempC)
        )
    }

    private fun peerStatePacket(pin: String, tempC: Float? = 36.0f): PacketProtocol.Packet {
        val tag = PacketProtocol.pinToSessionTag(pin)
        return PacketProtocol.Packet(
            type = PacketProtocol.TYPE_PEER_STATE,
            senderId = 1,
            payload = PacketProtocol.buildPeerStatePayload(
                PacketProtocol.PeerStatePayload(
                    sessionTag = tag,
                    stateFlags = PacketProtocol.packStateFlags(isHost = true),
                    tempDeciC = PacketProtocol.celsiusToDeciC(tempC),
                    transportCode = PacketProtocol.TRANSPORT_CODE_LAN
                )
            )
        )
    }

    // -------------------------------------------------------------------------
    // Preserved v0.2.0 compatibility tests
    // -------------------------------------------------------------------------

    @Suppress("DEPRECATION")
    @Test
    fun autoWifiFirstStartsWifiFailsOverAfter3MissedHeartbeatsAndRespects15sCooldown() {
        var now = 1_000L
        val wifi = FakeTransport(TransportId.WIFI_DIRECT)
        val bt = FakeTransport(TransportId.BLUETOOTH_RFCOMM)
        val rec = RecordingListener()

        val mgr = ConnectionManager(
            transports = mapOf(
                TransportId.WIFI_DIRECT to wifi,
                TransportId.BLUETOOTH_RFCOMM to bt
            ),
            listener = rec,
            clock = { now },
            heartbeatIntervalMs = 2_000L,
            missedHeartbeatsBeforeFailover = 3,
            upgradeCooldownMs = 15_000L,
            autoTick = false
        )

        mgr.start(TransportRole.HOST, "1234", TransportPreset.AUTO_WIFI_FIRST)
        assertEquals(TransportId.WIFI_DIRECT, mgr.activeTransportId)
        assertEquals(1, wifi.startCount)
        assertEquals(0, bt.startCount)

        wifi.setState(TransportState.CONNECTED)
        wifi.emitPacket(heartbeatPacket("1234", 34.2f))
        assertTrue(mgr.isPeerConnected)
        assertEquals(34.2f, rec.lastPeerTempC!!, 0.1f)

        val audioPkt = PacketProtocol.Packet(
            type = PacketProtocol.TYPE_AUDIO_ADPCM,
            seq = 1,
            payload = byteArrayOf(1, 2, 3, 4, 5)
        )
        wifi.emitPacket(audioPkt)
        assertEquals(1, rec.audioReceived.size)

        now += 5_999L
        mgr.tick()
        assertEquals(TransportId.WIFI_DIRECT, mgr.activeTransportId)

        now += 1L
        mgr.tick()
        assertEquals(TransportId.BLUETOOTH_RFCOMM, mgr.activeTransportId)
        assertEquals(1, wifi.stopCount)
        assertEquals(1, bt.startCount)

        bt.setState(TransportState.CONNECTED)
        bt.emitPacket(heartbeatPacket("1234"))
        assertTrue(mgr.isPeerConnected)

        now += 14_999L
        bt.emitPacket(heartbeatPacket("1234"))
        mgr.tick()
        assertEquals(1, wifi.startCount)

        now += 1L
        mgr.tick()
        assertEquals(2, wifi.startCount)
        assertEquals(TransportId.BLUETOOTH_RFCOMM, mgr.activeTransportId)

        wifi.setState(TransportState.CONNECTED)
        wifi.emitPacket(heartbeatPacket("1234"))
        assertEquals(TransportId.WIFI_DIRECT, mgr.activeTransportId)
        assertEquals(1, bt.stopCount)
        assertTrue(mgr.isPeerConnected)

        mgr.stop()
        assertEquals(null, mgr.activeTransportId)
    }

    @Suppress("DEPRECATION")
    @Test
    fun autoBtFirstPrioritizesBluetoothAndFailsOverToWifiDirect() {
        var now = 0L
        val wifi = FakeTransport(TransportId.WIFI_DIRECT)
        val bt = FakeTransport(TransportId.BLUETOOTH_RFCOMM)
        val rec = RecordingListener()

        val mgr = ConnectionManager(
            transports = mapOf(
                TransportId.WIFI_DIRECT to wifi,
                TransportId.BLUETOOTH_RFCOMM to bt
            ),
            listener = rec,
            clock = { now },
            autoTick = false
        )

        mgr.start(TransportRole.CLIENT, "5678", TransportPreset.AUTO_BT_FIRST)
        assertEquals(TransportId.BLUETOOTH_RFCOMM, mgr.activeTransportId)
        assertEquals(1, bt.startCount)
        assertEquals(0, wifi.startCount)

        bt.setState(TransportState.ERROR, "BT disabled")
        now += 500L
        mgr.tick()
        assertEquals(TransportId.WIFI_DIRECT, mgr.activeTransportId)
        assertEquals(1, wifi.startCount)
    }

    @Test
    fun singleTransportLocksNeverFailOver() {
        var now = 0L
        val wifi = FakeTransport(TransportId.WIFI_DIRECT)
        val bt = FakeTransport(TransportId.BLUETOOTH_RFCOMM)
        val rec = RecordingListener()

        val mgr = ConnectionManager(
            transports = mapOf(
                TransportId.WIFI_DIRECT to wifi,
                TransportId.BLUETOOTH_RFCOMM to bt
            ),
            listener = rec,
            clock = { now },
            autoTick = false
        )

        mgr.start(TransportRole.HOST, "1234", TransportPreset.WIFI_DIRECT_ONLY)
        assertEquals(TransportId.WIFI_DIRECT, mgr.activeTransportId)

        now += 30_000L
        mgr.tick()
        assertEquals(TransportId.WIFI_DIRECT, mgr.activeTransportId)
        assertEquals(0, bt.startCount)

        mgr.start(TransportRole.HOST, "1234", TransportPreset.BLUETOOTH_ONLY)
        assertEquals(TransportId.BLUETOOTH_RFCOMM, mgr.activeTransportId)
        now += 30_000L
        mgr.tick()
        assertEquals(TransportId.BLUETOOTH_RFCOMM, mgr.activeTransportId)
    }

    @Test
    fun mismatchedPinCannotAuthenticatePeerOrPassAudio() {
        val now = 100L
        val wifi = FakeTransport(TransportId.WIFI_DIRECT)
        val rec = RecordingListener()

        val mgr = ConnectionManager(
            transports = mapOf(TransportId.WIFI_DIRECT to wifi),
            listener = rec,
            clock = { now },
            autoTick = false
        )

        mgr.start(TransportRole.HOST, "1234", TransportPreset.WIFI_DIRECT_ONLY)
        wifi.setState(TransportState.CONNECTED)

        wifi.emitPacket(heartbeatPacket("9999"))
        assertFalse(mgr.isPeerConnected)

        wifi.emitPacket(
            PacketProtocol.Packet(
                type = PacketProtocol.TYPE_AUDIO_ADPCM,
                seq = 1,
                payload = byteArrayOf(1, 2, 3, 4, 5)
            )
        )
        assertEquals(0, rec.audioReceived.size)

        val sentBeforeVerify = mgr.sendAudio(
            PacketProtocol.Packet(
                type = PacketProtocol.TYPE_AUDIO_ADPCM,
                seq = 2,
                payload = byteArrayOf(9, 8, 7, 6)
            )
        )
        assertFalse(sentBeforeVerify)
        assertEquals(0, wifi.sentPackets.count { it.type == PacketProtocol.TYPE_AUDIO_ADPCM })

        wifi.emitPacket(heartbeatPacket("1234"))
        assertTrue(mgr.isPeerConnected)
        val sentAfterVerify = mgr.sendAudio(
            PacketProtocol.Packet(
                type = PacketProtocol.TYPE_AUDIO_ADPCM,
                seq = 3,
                payload = byteArrayOf(9, 8, 7, 6)
            )
        )
        assertTrue(sentAfterVerify)
        assertEquals(1, wifi.sentPackets.count { it.type == PacketProtocol.TYPE_AUDIO_ADPCM })
    }

    @Suppress("DEPRECATION")
    @Test
    fun initialSearchRespectsInitialConnectTimeoutBeforeFailover() {
        var now = 0L
        val wifi = FakeTransport(TransportId.WIFI_DIRECT)
        val bt = FakeTransport(TransportId.BLUETOOTH_RFCOMM)
        val rec = RecordingListener()

        val mgr = ConnectionManager(
            transports = mapOf(
                TransportId.WIFI_DIRECT to wifi,
                TransportId.BLUETOOTH_RFCOMM to bt
            ),
            listener = rec,
            clock = { now },
            heartbeatIntervalMs = 2_000L,
            missedHeartbeatsBeforeFailover = 3,
            initialConnectTimeoutMs = 12_000L,
            autoTick = false
        )

        mgr.start(TransportRole.HOST, "1234", TransportPreset.AUTO_WIFI_FIRST)
        assertEquals(TransportId.WIFI_DIRECT, mgr.activeTransportId)

        now = 6_000L
        mgr.tick()
        assertEquals(TransportId.WIFI_DIRECT, mgr.activeTransportId)
        assertEquals(0, bt.startCount)

        now = 12_000L
        mgr.tick()
        assertEquals(TransportId.BLUETOOTH_RFCOMM, mgr.activeTransportId)
        assertEquals(1, bt.startCount)
    }

    @Test
    fun rapidStopAndStartSerializesLifecycleWithoutRace() {
        val events = java.util.Collections.synchronizedList(mutableListOf<String>())
        val firstStartLatch = java.util.concurrent.CountDownLatch(1)
        val secondStartLatch = java.util.concurrent.CountDownLatch(2)

        val slowStopTransport = object : Transport {
            override val id: TransportId = TransportId.WIFI_DIRECT
            @Volatile
            override var state: TransportState = TransportState.STOPPED

            override fun start(role: TransportRole, pin: String, listener: TransportListener) {
                events.add("start")
                state = TransportState.SEARCHING
                listener.onTransportStateChanged(id, state, "started")
                firstStartLatch.countDown()
                secondStartLatch.countDown()
            }

            override fun send(packet: PacketProtocol.Packet): Boolean = true

            override fun stop() {
                Thread.sleep(60)
                events.add("stop")
                state = TransportState.STOPPED
            }
        }

        val rec = RecordingListener()
        val mgr = ConnectionManager(
            transports = mapOf(TransportId.WIFI_DIRECT to slowStopTransport),
            listener = rec,
            autoTick = true
        )

        try {
            mgr.start(TransportRole.HOST, "1234", TransportPreset.WIFI_DIRECT_ONLY)
            assertTrue("First start should run", firstStartLatch.await(2, java.util.concurrent.TimeUnit.SECONDS))

            mgr.stop()
            mgr.start(TransportRole.HOST, "1234", TransportPreset.WIFI_DIRECT_ONLY)

            assertTrue(
                "Expected serialized start->stop->start to complete",
                secondStartLatch.await(2, java.util.concurrent.TimeUnit.SECONDS)
            )
            assertEquals(listOf("start", "stop", "start"), events)
            assertEquals(TransportState.SEARCHING, slowStopTransport.state)
        } finally {
            mgr.shutdown()
        }
    }

    // -------------------------------------------------------------------------
    // v2 multi-transport failover, fast-skip, circular recovery, anti-flap & diagnostics
    // -------------------------------------------------------------------------

    @Test
    fun smartFailoverWalksLanWifiBtInternetAndFastSkipsPreconditionUnmetOrUnconfigured() {
        var now = 1_000L
        val lan = FakeTransport(TransportId.LAN_UDP, preconditionMet = false) // Fast-skipped at 0 ms!
        val wifi = FakeTransport(TransportId.WIFI_DIRECT)
        val bt = FakeTransport(TransportId.BLUETOOTH_RFCOMM)
        val inet = FakeTransport(
            TransportId.INTERNET_RELAY,
            preconditionMet = true,
            startIntoState = TransportState.UNCONFIGURED
        )
        val rec = RecordingListener()

        val map: Map<TransportId, IntercomTransport> = mapOf(
            TransportId.LAN_UDP to lan,
            TransportId.WIFI_DIRECT to wifi,
            TransportId.BLUETOOTH_RFCOMM to bt,
            TransportId.INTERNET_RELAY to inet
        )

        val mgr = ConnectionManager(
            transports = map,
            listener = rec,
            clock = { now },
            recoveryBackoffInitialMs = 3_000L,
            autoTick = false
        )

        // Start AUTO_WITH_INTERNET -> LAN has no interface -> fast-skipped in 0ms -> starts WIFI_DIRECT!
        mgr.start(TransportRole.CLIENT, "4829", TransportPreset.AUTO_WITH_INTERNET)
        assertEquals(TransportId.WIFI_DIRECT, mgr.activeTransportId)
        assertEquals(0, lan.startCount)
        assertEquals(1, wifi.startCount)
        assertTrue(mgr.diagnostics.value.any { it.code == DiagnosticCode.LAN_NO_INTERFACE })

        // Wi-Fi Direct errors -> fails over to Bluetooth
        wifi.setState(TransportState.ERROR, "P2P busy")
        now += 500L
        mgr.tick()
        assertEquals(TransportId.BLUETOOTH_RFCOMM, mgr.activeTransportId)
        assertEquals(1, bt.startCount)

        // BT errors -> tries Internet -> Internet enters UNCONFIGURED -> immediately skips & schedules circular recovery!
        bt.setState(TransportState.ERROR, "BT unreachable")
        now += 500L
        mgr.tick()
        assertEquals(1, inet.startCount)
        // Because inet entered UNCONFIGURED synchronously inside start(), manager scheduled circular recovery
        assertEquals(TransportState.SEARCHING, rec.activeState)

        // After 3s circular backoff -> wraps back around to WIFI_DIRECT (skipping LAN precondition-unmet & UNCONFIGURED inet)
        now += 3_000L
        mgr.tick()
        assertEquals(TransportId.WIFI_DIRECT, mgr.activeTransportId)
        assertEquals(2, wifi.startCount)
    }

    @Test
    fun circularRecoveryNeverStaysStuckInErrorAndRadioChangeWakesUpInstantly() {
        var now = 10_000L
        val wifi = FakeTransport(TransportId.WIFI_DIRECT)
        val bt = FakeTransport(TransportId.BLUETOOTH_RFCOMM)
        val rec = RecordingListener()

        val mgr = ConnectionManager(
            transports = mapOf(
                TransportId.WIFI_DIRECT to wifi,
                TransportId.BLUETOOTH_RFCOMM to bt
            ),
            listener = rec,
            clock = { now },
            recoveryBackoffInitialMs = 3_000L,
            recoveryBackoffMaxMs = 15_000L,
            autoTick = false
        )

        mgr.start(TransportRole.CLIENT, "4829", TransportPreset.AUTO_WIFI_DIRECT_FIRST)
        assertEquals(TransportId.WIFI_DIRECT, mgr.activeTransportId)

        // Both transports error out
        wifi.setState(TransportState.ERROR, "Wi-Fi off")
        now += 500L
        mgr.tick()
        assertEquals(TransportId.BLUETOOTH_RFCOMM, mgr.activeTransportId)

        bt.setState(TransportState.ERROR, "BT off")
        now += 500L
        mgr.tick()
        // Never stuck permanently in ERROR: parked in circular recovery (SEARCHING, retrying in 3s)
        assertEquals(TransportState.SEARCHING, rec.activeState)

        // Before 3s backoff elapses (only +200ms), OS turns Wi-Fi back ON -> instant wakeup!
        now += 200L
        mgr.onRadioEnvironmentChanged()
        assertEquals(TransportId.WIFI_DIRECT, mgr.activeTransportId)
        assertEquals(2, wifi.startCount)

        // Single-transport locked mode also recovers from ERROR instead of hanging forever
        mgr.start(TransportRole.CLIENT, "4829", TransportPreset.BLUETOOTH_ONLY)
        assertEquals(TransportId.BLUETOOTH_RFCOMM, mgr.activeTransportId)
        val btStartsBeforeError = bt.startCount
        bt.setState(TransportState.ERROR, "BT toggled off")
        now += 500L
        mgr.tick()
        assertEquals(TransportState.SEARCHING, rec.activeState)
        now += 3_000L
        mgr.tick()
        assertEquals(btStartsBeforeError + 1, bt.startCount)
    }

    @Test
    fun escalatingUpgradeCooldownScales15s30s60s120sAndPausesInThermalEcoMode() {
        var now = 1_000L
        var tempC: Float? = 35.0f
        var tier = ThermalTier.NORMAL
        val wifi = FakeTransport(TransportId.WIFI_DIRECT)
        val bt = FakeTransport(TransportId.BLUETOOTH_RFCOMM)
        val rec = RecordingListener()

        val mgr = ConnectionManager(
            transports = mapOf(
                TransportId.WIFI_DIRECT to wifi,
                TransportId.BLUETOOTH_RFCOMM to bt
            ),
            listener = rec,
            clock = { now },
            upgradeCooldownMs = 15_000L,
            maxUpgradeCooldownMs = 120_000L,
            initialConnectTimeoutMs = 5_000L,
            batteryTempProvider = { tempC },
            thermalTierProvider = { tier },
            autoTick = false
        )

        // Fail over from Wi-Fi Direct to BT and establish peer link on BT
        mgr.start(TransportRole.CLIENT, "4829", TransportPreset.AUTO_WIFI_DIRECT_FIRST)
        wifi.setState(TransportState.ERROR, "Unavailable")
        now += 500L
        mgr.tick()
        assertEquals(TransportId.BLUETOOTH_RFCOMM, mgr.activeTransportId)
        bt.setState(TransportState.CONNECTED)
        bt.emitPacket(peerStatePacket("4829"))
        assertTrue(mgr.isPeerConnected)

        // Helper to keep BT alive while advancing simulated time
        fun advanceKeepingBtAlive(deltaMs: Long) {
            var remaining = deltaMs
            while (remaining > 0L) {
                val step = minOf(remaining, 2_000L)
                now += step
                remaining -= step
                bt.emitPacket(peerStatePacket("4829"))
            }
        }

        // Probe #1 at 15s -> fails -> cooldown escalates to 30s
        advanceKeepingBtAlive(15_000L)
        mgr.tick()
        assertEquals(2, wifi.startCount)
        wifi.setState(TransportState.ERROR, "Still down")
        mgr.tick()
        assertEquals(30_000L, mgr.currentUpgradeProbeCooldownMs)

        // At +29_999ms -> no probe yet!
        advanceKeepingBtAlive(29_999L)
        mgr.tick()
        assertEquals(2, wifi.startCount)

        // At +30_000ms -> Probe #2 -> fails -> cooldown escalates to 60s
        advanceKeepingBtAlive(1L)
        mgr.tick()
        assertEquals(3, wifi.startCount)
        wifi.setState(TransportState.ERROR, "Still down")
        mgr.tick()
        assertEquals(60_000L, mgr.currentUpgradeProbeCooldownMs)

        // Thermal Eco (>= 42.0°C or ThermalTier.ECO) pauses background probing completely!
        tempC = 43.0f
        tier = ThermalTier.ECO
        advanceKeepingBtAlive(120_000L)
        mgr.tick()
        assertEquals("Thermal Eco must pause background upgrade probes", 3, wifi.startCount)
        assertTrue(mgr.diagnostics.value.any { it.code == DiagnosticCode.THERMAL_PROBE_PAUSED })
    }

    @Test
    fun diagnosticsTimelineCapsAt60EventsAndQuickFixesClearWhenTransportConnects() {
        var now = 1_000L
        val bt = FakeTransport(TransportId.BLUETOOTH_RFCOMM)
        val rec = RecordingListener()
        val mgr = ConnectionManager(
            transports = mapOf(TransportId.BLUETOOTH_RFCOMM to bt),
            listener = rec,
            clock = { now },
            autoTick = false
        )

        mgr.start(TransportRole.CLIENT, "4829", TransportPreset.BLUETOOTH_ONLY)
        for (i in 1..75) {
            now += 10L
            bt.emitDiagnostic(
                DiagnosticEvent(
                    timestampMs = now,
                    severity = DiagnosticSeverity.WARNING,
                    transport = TransportId.BLUETOOTH_RFCOMM,
                    code = DiagnosticCode.BT_NO_PAIRED_PHONES,
                    message = "Event #$i",
                    quickFix = QuickFixAction.OPEN_BLUETOOTH_PAIRING
                )
            )
        }

        // Capped strictly at 60 events keeping newest
        assertEquals(ConnectionManager.MAX_DIAGNOSTICS_EVENTS, mgr.diagnostics.value.size)
        assertEquals("Event #16", mgr.diagnostics.value.first().message)
        assertEquals("Event #75", mgr.diagnostics.value.last().message)
        assertEquals(listOf(QuickFixAction.OPEN_BLUETOOTH_PAIRING), mgr.activeQuickFixes.value)

        // When BT connects, unresolved BT quick-fixes clear automatically
        bt.setState(TransportState.CONNECTED, "BT Partner")
        assertTrue(mgr.activeQuickFixes.value.isEmpty())
    }

    @Test
    fun integrationWithRoomSessionManagerPromotesProbeAndTriggersRoamHello() {
        var now = 1_000L
        val lan = FakeTransport(TransportId.LAN_UDP)
        val bt = FakeTransport(TransportId.BLUETOOTH_RFCOMM)
        val rec = RecordingListener()
        val roomSession = RoomSessionManager(clock = { now })

        val mgr = ConnectionManager(
            transports = mapOf(
                TransportId.LAN_UDP to lan,
                TransportId.BLUETOOTH_RFCOMM to bt
            ),
            listener = rec,
            clock = { now },
            upgradeCooldownMs = 15_000L,
            roomSessionManager = roomSession,
            autoTick = false
        )

        roomSession.startSession(role = TransportRole.CLIENT, pin = "4829", callsign = "RiderOne")
        mgr.start(TransportRole.CLIENT, "4829", TransportPreset.AUTO_SMART)

        // LAN errors -> fail over to BT
        lan.setState(TransportState.ERROR, "No LAN")
        now += 500L
        mgr.tick()
        assertEquals(TransportId.BLUETOOTH_RFCOMM, mgr.activeTransportId)

        // BT connects -> RoomSessionManager sends HELLO -> simulate Host JOIN_ACK
        bt.setState(TransportState.CONNECTED)
        val hello = bt.sentPackets.last { it.type == PacketProtocol.TYPE_HELLO }
        val nonce = PacketProtocol.parseHelloPayload(hello.payload)!!.clientNonce
        val ack = PacketProtocol.Packet(
            type = PacketProtocol.TYPE_JOIN_ACK,
            flags = PacketProtocol.FLAG_URGENT,
            senderId = PacketProtocol.SENDER_HOST,
            payload = PacketProtocol.buildJoinAckPayload(
                PacketProtocol.JoinAckPayload(
                    sessionTag = PacketProtocol.pinToSessionTag("4829"),
                    clientNonce = nonce,
                    assignedPeerId = 2,
                    hostName = "LeadHost"
                )
            )
        )
        bt.emitPacket(ack, "host-bt")
        assertTrue(roomSession.isJoined.value)
        assertEquals(2, roomSession.localPeerId.value)

        // Advance 15s keeping BT alive -> LAN upgrade probe starts
        repeat(8) {
            now += 2_000L
            bt.emitPacket(
                PacketProtocol.Packet(
                    type = PacketProtocol.TYPE_PONG,
                    senderId = 1,
                    payload = PacketProtocol.buildPingPayload(PacketProtocol.pinToSessionTag("4829"), it)
                ),
                "host-bt"
            )
        }
        mgr.tick()
        assertEquals(2, lan.startCount)

        // LAN connects and replies with valid PONG -> promotes to LAN and RoomSessionManager sends roam HELLO with peerId=2!
        lan.setState(TransportState.CONNECTED)
        val probePing = lan.sentPackets.last { it.type == PacketProtocol.TYPE_PING }
        val pingNonce = PacketProtocol.parsePingPayload(probePing.payload)!!.nonce
        lan.emitPacket(
            PacketProtocol.Packet(
                type = PacketProtocol.TYPE_PONG,
                senderId = 1,
                payload = PacketProtocol.buildPingPayload(PacketProtocol.pinToSessionTag("4829"), pingNonce)
            ),
            "192.168.43.1:45679"
        )

        assertEquals(TransportId.LAN_UDP, mgr.activeTransportId)
        assertEquals(1, bt.stopCount)
        val roamHello = lan.sentPackets.last { it.type == PacketProtocol.TYPE_HELLO }
        assertEquals(2, PacketProtocol.parseHelloPayload(roamHello.payload)!!.requestedPeerId)
    }

    @Test
    fun wrongPinHelloOnRawFrameDoesNotVerifyHostPeerAndValidJoinAckVerifiesClientImmediately() {
        var now = 2_000L
        val hostLan = FakeTransport(TransportId.LAN_UDP)
        val hostRec = RecordingListener()
        val hostRoom = RoomSessionManager(clock = { now })
        val hostMgr = ConnectionManager(
            transports = mapOf(TransportId.LAN_UDP to hostLan),
            listener = hostRec,
            clock = { now },
            roomSessionManager = hostRoom,
            autoTick = false
        )

        hostRoom.startSession(role = TransportRole.HOST, pin = "4829", callsign = "LeadHost")
        hostMgr.start(TransportRole.HOST, "4829", TransportPreset.LAN_HOTSPOT_ONLY)
        hostLan.setState(TransportState.CONNECTED)
        assertFalse(hostMgr.isPeerConnected)

        // 1. Wrong-PIN HELLO via raw frame dispatch MUST NOT set isPeerConnected = true!
        val wrongHello = PacketProtocol.Packet(
            type = PacketProtocol.TYPE_HELLO,
            flags = PacketProtocol.FLAG_URGENT,
            senderId = 0,
            payload = PacketProtocol.buildHelloPayload(
                PacketProtocol.HelloPayload(
                    sessionTag = PacketProtocol.pinToSessionTag("9999"),
                    clientNonce = 777,
                    callsign = "Intruder"
                )
            )
        )
        hostLan.emitRawFrame(wrongHello, "192.168.43.99:45679")
        assertFalse("Wrong-PIN HELLO must NOT verify Host peer", hostMgr.isPeerConnected)
        assertTrue(hostLan.sentPackets.any { it.type == PacketProtocol.TYPE_JOIN_REJECT })

        // 2. Spoofed audio frame from unauthenticated senderId MUST NOT verify Host peer
        val spoofAudio = PacketProtocol.Packet(
            type = PacketProtocol.TYPE_AUDIO_ADPCM,
            flags = PacketProtocol.FLAG_TALKING,
            senderId = 5,
            seq = 1,
            payload = ByteArray(164)
        )
        hostLan.emitRawFrame(spoofAudio, "192.168.43.99:45679")
        assertFalse("Spoofed audio from unjoined sender must NOT verify Host peer", hostMgr.isPeerConnected)

        // 3. Valid-PIN HELLO verifies Host peer and admits rider
        val validHello = PacketProtocol.Packet(
            type = PacketProtocol.TYPE_HELLO,
            flags = PacketProtocol.FLAG_URGENT,
            senderId = 0,
            payload = PacketProtocol.buildHelloPayload(
                PacketProtocol.HelloPayload(
                    sessionTag = PacketProtocol.pinToSessionTag("4829"),
                    clientNonce = 888,
                    callsign = "Pillion"
                )
            )
        )
        hostLan.emitRawFrame(validHello, "192.168.43.10:45679")
        assertTrue(hostMgr.isPeerConnected)
        assertEquals(2, hostRoom.participants.value.size)

        // 4. Client receiving valid JOIN_ACK via raw frame dispatch immediately sets BOTH isPeerConnected & isJoined
        val clientLan = FakeTransport(TransportId.LAN_UDP)
        val clientRec = RecordingListener()
        val clientRoom = RoomSessionManager(clock = { now })
        val clientMgr = ConnectionManager(
            transports = mapOf(TransportId.LAN_UDP to clientLan),
            listener = clientRec,
            clock = { now },
            roomSessionManager = clientRoom,
            autoTick = false
        )
        clientRoom.startSession(role = TransportRole.CLIENT, pin = "4829", callsign = "Pillion")
        clientMgr.start(TransportRole.CLIENT, "4829", TransportPreset.LAN_HOTSPOT_ONLY)
        clientLan.setState(TransportState.CONNECTED)
        val clientHello = clientLan.sentPackets.last { it.type == PacketProtocol.TYPE_HELLO }
        val clientNonce = PacketProtocol.parseHelloPayload(clientHello.payload)!!.clientNonce
        val ack = PacketProtocol.Packet(
            type = PacketProtocol.TYPE_JOIN_ACK,
            flags = PacketProtocol.FLAG_URGENT,
            senderId = PacketProtocol.SENDER_HOST,
            payload = PacketProtocol.buildJoinAckPayload(
                PacketProtocol.JoinAckPayload(
                    sessionTag = PacketProtocol.pinToSessionTag("4829"),
                    clientNonce = clientNonce,
                    assignedPeerId = 2,
                    hostName = "LeadHost"
                )
            )
        )
        clientLan.emitRawFrame(ack, "192.168.43.1:45679")
        assertTrue("Valid JOIN_ACK via raw frame must immediately verify Client", clientMgr.isPeerConnected)
        assertTrue(clientRoom.isJoined.value)
    }

    @Test
    fun v2HostListeningInSearchingDoesNotFailOverWhileWaitingForLateJoiningClient() {
        var now = 1_000L
        val hostLan = FakeTransport(TransportId.LAN_UDP, startIntoState = TransportState.SEARCHING)
        val hostWifi = FakeTransport(TransportId.WIFI_DIRECT, startIntoState = TransportState.SEARCHING)
        val hostBt = FakeTransport(TransportId.BLUETOOTH_RFCOMM, startIntoState = TransportState.SEARCHING)
        val hostRec = RecordingListener()
        val hostRoom = RoomSessionManager(clock = { now })

        val hostMgr = ConnectionManager(
            transports = mapOf(
                TransportId.LAN_UDP to hostLan,
                TransportId.WIFI_DIRECT to hostWifi,
                TransportId.BLUETOOTH_RFCOMM to hostBt
            ),
            listener = hostRec,
            clock = { now },
            roomSessionManager = hostRoom,
            perTransportConnectTimeoutsMs = ConnectionManager.SMART_CONNECT_TIMEOUTS_MS,
            autoTick = false
        )

        hostRoom.startSession(role = TransportRole.HOST, pin = "4829", callsign = "HostPhone1")
        hostMgr.start(TransportRole.HOST, "4829", TransportPreset.AUTO_SMART)
        assertEquals(TransportId.LAN_UDP, hostMgr.activeTransportId)
        assertEquals(1, hostLan.startCount)

        // Simulate waiting 60 seconds with no client yet (far past 5s LAN timeout)
        repeat(120) {
            now += 500L
            hostMgr.tick()
        }

        // Host must STILL be stably listening on LAN_UDP (never torn down or cycled away!)
        assertEquals(TransportId.LAN_UDP, hostMgr.activeTransportId)
        assertEquals(0, hostLan.stopCount)
        assertEquals(0, hostWifi.startCount)
        assertEquals(0, hostBt.startCount)

        // Late-joining Client arrives after 60s -> Host admits rider cleanly!
        val clientHello = PacketProtocol.Packet(
            type = PacketProtocol.TYPE_HELLO,
            flags = PacketProtocol.FLAG_URGENT,
            senderId = 0,
            payload = PacketProtocol.buildHelloPayload(
                PacketProtocol.HelloPayload(
                    sessionTag = PacketProtocol.pinToSessionTag("4829"),
                    clientNonce = 555,
                    callsign = "ClientPhone2"
                )
            )
        )
        hostLan.emitRawFrame(clientHello, "192.168.43.42:54321")
        assertTrue(hostMgr.isPeerConnected)
        assertEquals(2, hostRoom.participants.value.size)

        // If LAN actually fails with ERROR, Host still fails over immediately to Wi-Fi Direct
        hostLan.setState(TransportState.ERROR, "Wi-Fi turned off")
        now += 500L
        hostMgr.tick()
        assertEquals(TransportId.WIFI_DIRECT, hostMgr.activeTransportId)
        assertEquals(1, hostWifi.startCount)
    }
}
