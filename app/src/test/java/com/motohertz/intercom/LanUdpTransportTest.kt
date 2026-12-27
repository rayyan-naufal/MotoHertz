package com.motohertz.intercom

import com.motohertz.intercom.core.PacketProtocol
import com.motohertz.intercom.domain.DiagnosticCode
import com.motohertz.intercom.domain.DiagnosticEvent
import com.motohertz.intercom.domain.DiagnosticSeverity
import com.motohertz.intercom.domain.QuickFixAction
import com.motohertz.intercom.transport.IntercomTransportListener
import com.motohertz.intercom.transport.LanUdpTransport
import com.motohertz.intercom.transport.LocalSocketBinder
import com.motohertz.intercom.transport.QrConnectionInfo
import com.motohertz.intercom.transport.TransportHints
import com.motohertz.intercom.transport.TransportId
import com.motohertz.intercom.transport.TransportRole
import com.motohertz.intercom.transport.TransportStartConfig
import com.motohertz.intercom.transport.TransportState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class LanUdpTransportTest {

    private fun loopbackResolved(isSoftAp: Boolean = true): LocalSocketBinder.ResolvedInterface =
        LocalSocketBinder.ResolvedInterface(
            interfaceName = if (isSoftAp) "swlan0" else "wlan0",
            localIpv4 = InetAddress.getByName("127.0.0.1") as Inet4Address,
            broadcastIpv4 = InetAddress.getByName("127.0.0.1") as Inet4Address,
            prefixLength = 24,
            network = null,
            isSoftAp = isSoftAp
        )

    @Test
    fun missingLanInterfaceFastSkipsWithStructuredDiagnosticAndQuickFix() {
        val transport = LanUdpTransport(
            defaultPort = 0,
            discoveryPort = -1,
            customInterfaceResolver = { _, _ -> null }
        )

        assertFalse(transport.isPreconditionMet())

        val diagnostics = CopyOnWriteArrayList<DiagnosticEvent>()
        transport.start(
            TransportStartConfig(role = TransportRole.HOST, pin = "4829"),
            object : IntercomTransportListener {
                override fun onTransportStateChanged(id: TransportId, state: TransportState, detail: String) {}
                override fun onPacketReceived(id: TransportId, packet: PacketProtocol.Packet) {}
                override fun onDiagnosticEvent(event: DiagnosticEvent) {
                    diagnostics.add(event)
                }
            }
        )

        assertEquals(TransportState.ERROR, transport.state)
        assertEquals(1, diagnostics.size)
        assertEquals(DiagnosticCode.LAN_NO_INTERFACE, diagnostics[0].code)
        assertEquals(QuickFixAction.ENABLE_WIFI, diagnostics[0].quickFix)
    }

    @Test
    fun hostPublishesQrLanInfoAndClientAutoDiscoversViaUdpBeaconWithoutHintIp() {
        val host = LanUdpTransport(
            defaultPort = 0,
            discoveryPort = 0,
            customInterfaceResolver = { _, _ -> loopbackResolved(isSoftAp = true) }
        )

        val qrRef = AtomicReference<QrConnectionInfo?>(null)
        val qrLatch = CountDownLatch(1)
        val hostGotHello = CountDownLatch(1)
        val hostEndpointRef = AtomicReference<String?>(null)

        try {
            assertTrue(host.isPreconditionMet())
            host.start(
                TransportStartConfig(
                    role = TransportRole.HOST,
                    pin = "7744",
                    hints = TransportHints(roomName = "Puncak Morning", hostName = "Aldi")
                ),
                object : IntercomTransportListener {
                    override fun onTransportStateChanged(id: TransportId, state: TransportState, detail: String) {}
                    override fun onPacketReceived(id: TransportId, packet: PacketProtocol.Packet) {}
                    override fun onQrConnectionInfoChanged(info: QrConnectionInfo) {
                        qrRef.set(info)
                        qrLatch.countDown()
                    }

                    override fun onPacketReceivedFromPeer(
                        id: TransportId,
                        endpointKey: String,
                        packet: PacketProtocol.Packet
                    ) {
                        if (packet.type == PacketProtocol.TYPE_HELLO) {
                            hostEndpointRef.set(endpointKey)
                            hostGotHello.countDown()
                        }
                    }
                }
            )

            assertTrue("Host should publish LAN QR connection info", qrLatch.await(2, TimeUnit.SECONDS))
            val qr = qrRef.get()
            assertNotNull(qr)
            assertEquals(TransportId.LAN_UDP, qr!!.transportId)
            assertEquals("127.0.0.1", qr.lanIp)
            assertEquals(host.boundDataPort(), qr.lanPort)
            assertTrue("Host passive discovery responder should be bound", host.boundDiscoveryPort() > 0)
            assertTrue("Host bound unicast reply socket should be open", host.boundDiscoveryReplyPort() > 0)
            assertTrue(
                "Reply socket should be separate from broadcast listener socket",
                host.boundDiscoveryReplyPort() != host.boundDiscoveryPort()
            )

            // Client starts with NO lanHostIp hint -> must auto-discover Host via UDP beacon!
            val client = LanUdpTransport(
                defaultPort = 0,
                discoveryPort = host.boundDiscoveryPort(),
                customInterfaceResolver = { _, _ -> loopbackResolved(isSoftAp = false) },
                customProbeTargets = { listOf(InetAddress.getByName("127.0.0.1")) }
            )
            val clientConnectedLatch = CountDownLatch(1)
            val clientDiagCodes = CopyOnWriteArrayList<DiagnosticCode>()

            try {
                client.start(
                    TransportStartConfig(role = TransportRole.CLIENT, pin = "7744"),
                    object : IntercomTransportListener {
                        override fun onTransportStateChanged(id: TransportId, state: TransportState, detail: String) {
                            if (state == TransportState.CONNECTED) clientConnectedLatch.countDown()
                        }

                        override fun onPacketReceived(id: TransportId, packet: PacketProtocol.Packet) {}
                        override fun onDiagnosticEvent(event: DiagnosticEvent) {
                            clientDiagCodes.add(event.code)
                        }
                    }
                )

                assertTrue(
                    "Client should discover LAN Host via UDP probe in <2s",
                    clientConnectedLatch.await(2, TimeUnit.SECONDS)
                )
                assertEquals(host.boundDataPort(), client.resolvedHostEndpoint()?.port)
                assertTrue(clientDiagCodes.contains(DiagnosticCode.LAN_MULTICAST_BLOCKED_BEACON_USED))

                // Immediately send HELLO over discovered data port
                val tag = PacketProtocol.pinToSessionTag("7744")
                val hello = PacketProtocol.Packet(
                    type = PacketProtocol.TYPE_HELLO,
                    payload = PacketProtocol.buildHelloPayload(
                        PacketProtocol.HelloPayload(sessionTag = tag, clientNonce = 999, callsign = "Budi")
                    )
                )
                assertTrue(client.send(hello))
                assertTrue("Host should receive HELLO from probed client", hostGotHello.await(2, TimeUnit.SECONDS))
                assertNotNull(hostEndpointRef.get())
            } finally {
                client.stop()
            }
        } finally {
            host.stop()
        }
    }

    @Test
    fun hostMultiPeerRoutingSupportsSendToPeerSendRawToPeerAndBroadcastExcludeSender() {
        val host = LanUdpTransport(
            defaultPort = 0,
            discoveryPort = -1,
            customInterfaceResolver = { _, _ -> loopbackResolved() }
        )
        val c2 = LanUdpTransport(
            defaultPort = 0,
            discoveryPort = -1,
            customInterfaceResolver = { _, _ -> loopbackResolved(isSoftAp = false) }
        )
        val c3 = LanUdpTransport(
            defaultPort = 0,
            discoveryPort = -1,
            customInterfaceResolver = { _, _ -> loopbackResolved(isSoftAp = false) }
        )

        try {
            val endpoints = CopyOnWriteArrayList<Pair<Int, String>>()
            val helloLatch = CountDownLatch(2)
            host.start(
                TransportStartConfig(role = TransportRole.HOST, pin = "1234"),
                object : IntercomTransportListener {
                    override fun onTransportStateChanged(id: TransportId, state: TransportState, detail: String) {}
                    override fun onPacketReceived(id: TransportId, packet: PacketProtocol.Packet) {}
                    override fun onPacketReceivedFromPeer(
                        id: TransportId,
                        endpointKey: String,
                        packet: PacketProtocol.Packet
                    ) {
                        val hello = PacketProtocol.parseHelloPayload(packet.payload) ?: return
                        endpoints.add(hello.clientNonce to endpointKey)
                        helloLatch.countDown()
                    }
                }
            )

            val hints = TransportHints(lanHostIp = "127.0.0.1", lanPort = host.boundDataPort())
            val c2Raw = CopyOnWriteArrayList<Int>()
            val c3Raw = CopyOnWriteArrayList<Int>()
            val c2Pkts = CopyOnWriteArrayList<PacketProtocol.Packet>()
            val c3Pkts = CopyOnWriteArrayList<PacketProtocol.Packet>()
            val c2RawLatch = CountDownLatch(1)
            val c3RelayLatch = CountDownLatch(1)

            c2.start(
                TransportStartConfig(role = TransportRole.CLIENT, pin = "1234", hints = hints),
                object : IntercomTransportListener {
                    override fun onTransportStateChanged(id: TransportId, state: TransportState, detail: String) {}
                    override fun onPacketReceived(id: TransportId, packet: PacketProtocol.Packet) {}
                    override fun onRawFrameReceived(
                        id: TransportId,
                        endpointKey: String,
                        buffer: ByteArray,
                        offset: Int,
                        length: Int
                    ): Boolean {
                        val h = PacketProtocol.PacketHeader()
                        if (PacketProtocol.decodeHeader(buffer, length, h, offset) &&
                            h.type == PacketProtocol.TYPE_AUDIO_ADPCM
                        ) {
                            c2Raw.add(h.seq)
                            c2RawLatch.countDown()
                            return true
                        }
                        return false
                    }

                    override fun onPacketReceivedFromPeer(
                        id: TransportId,
                        endpointKey: String,
                        packet: PacketProtocol.Packet
                    ) {
                        c2Pkts.add(packet)
                    }
                }
            )
            c3.start(
                TransportStartConfig(role = TransportRole.CLIENT, pin = "1234", hints = hints),
                object : IntercomTransportListener {
                    override fun onTransportStateChanged(id: TransportId, state: TransportState, detail: String) {}
                    override fun onPacketReceived(id: TransportId, packet: PacketProtocol.Packet) {}
                    override fun onRawFrameReceived(
                        id: TransportId,
                        endpointKey: String,
                        buffer: ByteArray,
                        offset: Int,
                        length: Int
                    ): Boolean {
                        val h = PacketProtocol.PacketHeader()
                        if (PacketProtocol.decodeHeader(buffer, length, h, offset) &&
                            h.type == PacketProtocol.TYPE_AUDIO_ADPCM
                        ) {
                            c3Raw.add(h.seq)
                            c3RelayLatch.countDown()
                            return true
                        }
                        return false
                    }

                    override fun onPacketReceivedFromPeer(
                        id: TransportId,
                        endpointKey: String,
                        packet: PacketProtocol.Packet
                    ) {
                        c3Pkts.add(packet)
                    }
                }
            )

            val tag = PacketProtocol.pinToSessionTag("1234")
            c2.send(
                PacketProtocol.Packet(
                    type = PacketProtocol.TYPE_HELLO,
                    payload = PacketProtocol.buildHelloPayload(
                        PacketProtocol.HelloPayload(sessionTag = tag, clientNonce = 2, callsign = "Two")
                    )
                )
            )
            c3.send(
                PacketProtocol.Packet(
                    type = PacketProtocol.TYPE_HELLO,
                    payload = PacketProtocol.buildHelloPayload(
                        PacketProtocol.HelloPayload(sessionTag = tag, clientNonce = 3, callsign = "Three")
                    )
                )
            )

            assertTrue(helloLatch.await(2, TimeUnit.SECONDS))
            for ((peerId, ep) in endpoints) {
                host.bindPeerEndpoint(peerId, ep)
            }
            assertEquals(2, host.currentPeerCount())

            // Unicast zero-alloc raw frame strictly to peer 2
            val buf = ByteArray(PacketProtocol.MAX_PACKET_SIZE)
            val len1 = PacketProtocol.encodeAudioInto(
                dest = buf,
                senderId = 1,
                seq = 101,
                timestampMs = 500,
                flags = PacketProtocol.FLAG_TALKING,
                adpcmData = ByteArray(164)
            )
            assertTrue(host.sendRawToPeer(2, buf, 0, len1))
            assertTrue(c2RawLatch.await(2, TimeUnit.SECONDS))
            assertEquals(listOf(101), c2Raw.toList())
            assertTrue(c3Raw.isEmpty())

            // Relay zero-alloc raw frame from peer 2 -> broadcast excluding peer 2 reaches peer 3 only
            val len2 = PacketProtocol.encodeAudioInto(
                dest = buf,
                senderId = 2,
                seq = 202,
                timestampMs = 520,
                flags = (PacketProtocol.FLAG_TALKING.toInt() or PacketProtocol.FLAG_RELAYED.toInt()).toByte(),
                adpcmData = ByteArray(164)
            )
            assertTrue(host.broadcastRaw(buf, 0, len2, excludePeerId = 2))
            assertTrue(c3RelayLatch.await(2, TimeUnit.SECONDS))
            assertEquals(listOf(202), c3Raw.toList())
            assertEquals(listOf(101), c2Raw.toList())
        } finally {
            c2.stop()
            c3.stop()
            host.stop()
        }
    }

    @Test
    fun hostSuppressesBeaconRepliesWhenPausedRoomFullOrWrongPin() {
        val host = LanUdpTransport(
            defaultPort = 0,
            discoveryPort = 0,
            customInterfaceResolver = { _, _ -> loopbackResolved(isSoftAp = true) }
        )

        try {
            host.start(
                TransportStartConfig(
                    role = TransportRole.HOST,
                    pin = "2468",
                    hints = TransportHints(roomName = "Eco Ride", hostName = "Rafi")
                ),
                object : IntercomTransportListener {
                    override fun onTransportStateChanged(id: TransportId, state: TransportState, detail: String) {}
                    override fun onPacketReceived(id: TransportId, packet: PacketProtocol.Packet) {}
                }
            )
            assertTrue(host.boundDiscoveryPort() > 0)

            // 1. Wrong PIN client must NOT receive discovery reply
            val wrongPinClient = LanUdpTransport(
                defaultPort = 0,
                discoveryPort = host.boundDiscoveryPort(),
                customInterfaceResolver = { _, _ -> loopbackResolved(isSoftAp = false) },
                customProbeTargets = { listOf(InetAddress.getByName("127.0.0.1")) }
            )
            try {
                wrongPinClient.start(
                    TransportStartConfig(role = TransportRole.CLIENT, pin = "9999"),
                    object : IntercomTransportListener {
                        override fun onTransportStateChanged(id: TransportId, state: TransportState, detail: String) {}
                        override fun onPacketReceived(id: TransportId, packet: PacketProtocol.Packet) {}
                    }
                )
                Thread.sleep(450)
                assertEquals(TransportState.SEARCHING, wrongPinClient.state)
            } finally {
                wrongPinClient.stop()
            }

            // 2. Paused responder (Eco mode / active riding) must NOT answer probes
            host.setDiscoveryResponderPaused(true)
            val pausedProbeClient = LanUdpTransport(
                defaultPort = 0,
                discoveryPort = host.boundDiscoveryPort(),
                customInterfaceResolver = { _, _ -> loopbackResolved(isSoftAp = false) },
                customProbeTargets = { listOf(InetAddress.getByName("127.0.0.1")) }
            )
            try {
                pausedProbeClient.start(
                    TransportStartConfig(role = TransportRole.CLIENT, pin = "2468"),
                    object : IntercomTransportListener {
                        override fun onTransportStateChanged(id: TransportId, state: TransportState, detail: String) {}
                        override fun onPacketReceived(id: TransportId, packet: PacketProtocol.Packet) {}
                    }
                )
                Thread.sleep(450)
                assertEquals(TransportState.SEARCHING, pausedProbeClient.state)
            } finally {
                pausedProbeClient.stop()
            }

            // 3. Full room (6/6) must also suppress discovery replies even when unpaused
            host.setDiscoveryResponderPaused(false)
            host.updateRoomMetadata("Eco Ride", "Rafi", peerCount = 6, maxPeers = 6)
            val fullRoomClient = LanUdpTransport(
                defaultPort = 0,
                discoveryPort = host.boundDiscoveryPort(),
                customInterfaceResolver = { _, _ -> loopbackResolved(isSoftAp = false) },
                customProbeTargets = { listOf(InetAddress.getByName("127.0.0.1")) }
            )
            try {
                fullRoomClient.start(
                    TransportStartConfig(role = TransportRole.CLIENT, pin = "2468"),
                    object : IntercomTransportListener {
                        override fun onTransportStateChanged(id: TransportId, state: TransportState, detail: String) {}
                        override fun onPacketReceived(id: TransportId, packet: PacketProtocol.Packet) {}
                    }
                )
                Thread.sleep(450)
                assertEquals(TransportState.SEARCHING, fullRoomClient.state)
            } finally {
                fullRoomClient.stop()
            }
        } finally {
            host.stop()
        }
    }

    @Test
    fun bindFailurePreservesListenersAndEmitsErrorStateAndDiagnostic() {
        // Pre-bind a non-reuseAddress socket on 127.0.0.1 to force BindException on Host startup
        val blocker = DatagramSocket(null).apply {
            reuseAddress = false
            bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0))
        }
        try {
            val occupiedPort = blocker.localPort
            val host = LanUdpTransport(
                defaultPort = occupiedPort,
                discoveryPort = -1,
                customInterfaceResolver = { _, _ -> loopbackResolved(isSoftAp = true) }
            )
            val states = CopyOnWriteArrayList<TransportState>()
            val diagnostics = CopyOnWriteArrayList<DiagnosticEvent>()

            host.start(
                TransportStartConfig(role = TransportRole.HOST, pin = "4829"),
                object : IntercomTransportListener {
                    override fun onTransportStateChanged(id: TransportId, state: TransportState, detail: String) {
                        states.add(state)
                    }

                    override fun onPacketReceived(id: TransportId, packet: PacketProtocol.Packet) {}
                    override fun onDiagnosticEvent(event: DiagnosticEvent) {
                        diagnostics.add(event)
                    }
                }
            )

            assertEquals(TransportState.ERROR, host.state)
            assertTrue("Listener must receive ERROR state on bind failure", states.contains(TransportState.ERROR))
            assertFalse("Listener must NOT receive spurious STOPPED state", states.contains(TransportState.STOPPED))
            assertEquals(1, diagnostics.size)
            assertEquals(DiagnosticSeverity.ERROR, diagnostics[0].severity)
            assertEquals(DiagnosticCode.LAN_NO_INTERFACE, diagnostics[0].code)
            assertEquals(QuickFixAction.SWITCH_TO_BLUETOOTH, diagnostics[0].quickFix)
        } finally {
            blocker.close()
        }
    }

    @Test
    fun wildcardBeaconSenderFilterAllowsSameSubnetAndRejectsSelfCrossSubnetAndPublicIps() {
        val sharedWifi = LocalSocketBinder.ResolvedInterface(
            interfaceName = "wlan0",
            localIpv4 = InetAddress.getByName("192.168.1.42") as Inet4Address,
            broadcastIpv4 = InetAddress.getByName("192.168.1.255") as Inet4Address,
            prefixLength = 24,
            isSoftAp = false
        )

        assertTrue(
            LanUdpTransport.isAllowedBeaconSender(
                InetAddress.getByName("192.168.1.99") as Inet4Address,
                sharedWifi
            )
        )
        // Reject self
        assertFalse(
            LanUdpTransport.isAllowedBeaconSender(
                InetAddress.getByName("192.168.1.42") as Inet4Address,
                sharedWifi
            )
        )
        // Reject different private subnet
        assertFalse(
            LanUdpTransport.isAllowedBeaconSender(
                InetAddress.getByName("192.168.2.99") as Inet4Address,
                sharedWifi
            )
        )
        // Reject public IP
        assertFalse(
            LanUdpTransport.isAllowedBeaconSender(
                InetAddress.getByName("8.8.8.8") as Inet4Address,
                sharedWifi
            )
        )
    }
}
