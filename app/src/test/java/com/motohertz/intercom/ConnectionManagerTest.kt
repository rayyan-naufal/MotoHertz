package com.motohertz.intercom

import com.motohertz.intercom.core.PacketProtocol
import com.motohertz.intercom.transport.ConnectionManager
import com.motohertz.intercom.transport.Transport
import com.motohertz.intercom.transport.TransportId
import com.motohertz.intercom.transport.TransportListener
import com.motohertz.intercom.transport.TransportPreset
import com.motohertz.intercom.transport.TransportRole
import com.motohertz.intercom.transport.TransportState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ConnectionManagerTest {

    private class FakeTransport(override val id: TransportId) : Transport {
        override var state: TransportState = TransportState.STOPPED
            private set

        var startCount: Int = 0
        var stopCount: Int = 0
        var listener: TransportListener? = null
        val sentPackets = mutableListOf<PacketProtocol.Packet>()

        override fun start(role: TransportRole, pin: String, listener: TransportListener) {
            this.listener = listener
            startCount++
            setState(TransportState.SEARCHING, "Fake searching")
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
        }

        fun setState(newState: TransportState, detail: String = "") {
            state = newState
            listener?.onTransportStateChanged(id, newState, detail)
        }

        fun emitPacket(packet: PacketProtocol.Packet) {
            listener?.onPacketReceived(id, packet)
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

    private fun heartbeatPacket(pin: String, tempC: Float? = 35.5f): PacketProtocol.Packet {
        val tag = PacketProtocol.pinToSessionTag(pin)
        return PacketProtocol.Packet(
            type = PacketProtocol.TYPE_HEARTBEAT,
            payload = PacketProtocol.buildHeartbeatPayload(tag, tempC)
        )
    }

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

        // Wi-Fi connects and receives matching PIN heartbeat
        wifi.setState(TransportState.CONNECTED)
        wifi.emitPacket(heartbeatPacket("1234", 34.2f))
        assertTrue(mgr.isPeerConnected)
        assertEquals(34.2f, rec.lastPeerTempC!!, 0.1f)

        // Wrong PIN packet must not refresh or disrupt valid session, nor authenticate
        val audioPkt = PacketProtocol.Packet(
            type = PacketProtocol.TYPE_AUDIO_ADPCM,
            seq = 1,
            payload = byteArrayOf(1, 2, 3, 4, 5)
        )
        wifi.emitPacket(audioPkt)
        assertEquals(1, rec.audioReceived.size)

        // Advance 5_999 ms (< 3 missed heartbeats = 6_000 ms): must stay on Wi-Fi Direct
        now += 5_999L
        mgr.tick()
        assertEquals(TransportId.WIFI_DIRECT, mgr.activeTransportId)

        // Advance 1 ms (total 6_000 ms = 3 missed heartbeats): fails over to Bluetooth RFCOMM
        now += 1L
        mgr.tick()
        assertEquals(TransportId.BLUETOOTH_RFCOMM, mgr.activeTransportId)
        assertEquals(1, wifi.stopCount)
        assertEquals(1, bt.startCount)

        // BT connects and peer responds
        bt.setState(TransportState.CONNECTED)
        bt.emitPacket(heartbeatPacket("1234"))
        assertTrue(mgr.isPeerConnected)

        // Advance 14_999 ms (< 15_000 ms cooldown): MUST NOT probe Wi-Fi Direct yet
        now += 14_999L
        bt.emitPacket(heartbeatPacket("1234")) // keep BT peer alive
        mgr.tick()
        assertEquals(1, wifi.startCount) // No premature probe!

        // Advance 1 ms (15_000 ms cooldown reached): starts background probe on Wi-Fi Direct while BT stays active
        now += 1L
        mgr.tick()
        assertEquals(2, wifi.startCount)
        assertEquals(TransportId.BLUETOOTH_RFCOMM, mgr.activeTransportId) // Zero interruption during probe

        // Wi-Fi Direct recovers and peer sends valid heartbeat -> promotes back to Wi-Fi Direct and stops BT
        wifi.setState(TransportState.CONNECTED)
        wifi.emitPacket(heartbeatPacket("1234"))
        assertEquals(TransportId.WIFI_DIRECT, mgr.activeTransportId)
        assertEquals(1, bt.stopCount)
        assertTrue(mgr.isPeerConnected)

        mgr.stop()
        assertEquals(null, mgr.activeTransportId)
    }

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

        // BT errors out -> next tick fails over to Wi-Fi Direct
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

        // Heartbeat with wrong PIN is rejected
        wifi.emitPacket(heartbeatPacket("9999"))
        assertFalse(mgr.isPeerConnected)

        // Audio from unauthenticated peer is rejected
        wifi.emitPacket(
            PacketProtocol.Packet(
                type = PacketProtocol.TYPE_AUDIO_ADPCM,
                seq = 1,
                payload = byteArrayOf(1, 2, 3, 4, 5)
            )
        )
        assertEquals(0, rec.audioReceived.size)

        // Outgoing audio MUST ALSO be blocked until peer PIN is verified
        val sentBeforeVerify = mgr.sendAudio(
            PacketProtocol.Packet(
                type = PacketProtocol.TYPE_AUDIO_ADPCM,
                seq = 2,
                payload = byteArrayOf(9, 8, 7, 6)
            )
        )
        assertFalse(sentBeforeVerify)
        assertEquals(0, wifi.sentPackets.count { it.type == PacketProtocol.TYPE_AUDIO_ADPCM })

        // Once matching PIN heartbeat arrives, outgoing audio is allowed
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

        // At 6s (active failover window), initial Wi-Fi Direct search must still be given time
        now = 6_000L
        mgr.tick()
        assertEquals(TransportId.WIFI_DIRECT, mgr.activeTransportId)
        assertEquals(0, bt.startCount)

        // At 12s (initialConnectTimeoutMs), fails over to BT RFCOMM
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

            // Rapid stop -> start must complete slow stop() BEFORE running second start()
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
}
