package com.motohertz.intercom

import com.motohertz.intercom.core.PacketProtocol
import com.motohertz.intercom.core.QrPayloadCodec
import com.motohertz.intercom.domain.DiagnosticEvent
import com.motohertz.intercom.domain.DiagnosticCode
import com.motohertz.intercom.domain.QuickFixAction
import com.motohertz.intercom.transport.IntercomTransportListener
import com.motohertz.intercom.transport.LocalSocketBinder
import com.motohertz.intercom.transport.NearbyRoomDiscovery
import com.motohertz.intercom.transport.QrConnectionInfo
import com.motohertz.intercom.transport.TransportHints
import com.motohertz.intercom.transport.TransportId
import com.motohertz.intercom.transport.TransportListener
import com.motohertz.intercom.transport.TransportRole
import com.motohertz.intercom.transport.TransportStartConfig
import com.motohertz.intercom.transport.TransportState
import com.motohertz.intercom.transport.WifiDirectTransport
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.Inet4Address
import java.net.InetAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class WifiDirectTransportTest {

    private fun loopbackResolved(): LocalSocketBinder.ResolvedInterface =
        LocalSocketBinder.ResolvedInterface(
            interfaceName = "p2p-wlan0-0",
            localIpv4 = InetAddress.getByName("127.0.0.1") as Inet4Address,
            broadcastIpv4 = null,
            prefixLength = 24
        )

    @Test
    fun hostCredentialsMatchApi29RulesAndDnsSdTxtNeverExposesPassphrase() {
        val ssid = WifiDirectTransport.generateHostSsid("4829", "K2")
        assertEquals("DIRECT-MH-4829K2", ssid)
        assertTrue(WifiDirectTransport.isValidP2pSsid(ssid))
        assertFalse(WifiDirectTransport.isValidP2pSsid("INVALID-SSID"))
        assertFalse(WifiDirectTransport.isValidP2pSsid("DIRECT-1"))

        val salt = "aB3x"
        val pass = QrPayloadCodec.deriveP2pPassphrase("4829", salt)
        assertTrue(WifiDirectTransport.isValidP2pPassphrase(pass))
        assertFalse(WifiDirectTransport.isValidP2pPassphrase("short"))

        val txt = NearbyRoomDiscovery.TxtRecordCodec.buildP2pTxtRecord(
            pin = "4829",
            roomName = "Lembang Touring",
            hostName = "Rayyan",
            peerCount = 2,
            maxPeers = 6,
            p2pSsid = ssid,
            p2pSalt = salt
        )
        assertTrue(
            "TXT record must fit single P2P probe frame (<= 180 B)",
            NearbyRoomDiscovery.TxtRecordCodec.estimateTxtBytes(txt) <= NearbyRoomDiscovery.TxtRecordCodec.MAX_P2P_TXT_BYTES
        )
        assertFalse("Plaintext passphrase must NEVER be broadcast in DNS-SD TXT", txt.values.contains(pass))
        assertFalse("Plaintext PIN must NEVER be broadcast as raw key", txt["p"] == "4829")
        assertEquals(PacketProtocol.pinToShortVerifierHex("4829"), txt["p"])
        assertEquals("4829K2", txt["s"])
        assertEquals(salt, txt["z"])
    }

    @Test
    fun hostPublishesRealQrInfoAndRoutesMultiPeerUnicastBroadcastAndZeroAllocRawFrames() {
        val host = WifiDirectTransport(port = 0, testInterfaceResolver = { loopbackResolved() })
        val client2 = WifiDirectTransport(port = 0, testInterfaceResolver = { loopbackResolved() })
        val client3 = WifiDirectTransport(port = 0, testInterfaceResolver = { loopbackResolved() })
        val client4 = WifiDirectTransport(port = 0, testInterfaceResolver = { loopbackResolved() })

        try {
            val qrInfoRef = AtomicReference<QrConnectionInfo?>(null)
            val qrLatch = CountDownLatch(1)
            val hostReceivedEndpoints = CopyOnWriteArrayList<Pair<String, PacketProtocol.Packet>>()
            val hostRxLatch = CountDownLatch(3)

            host.start(
                TransportStartConfig(
                    role = TransportRole.HOST,
                    pin = "4829",
                    hints = TransportHints(roomName = "Sunday Ride", hostName = "Rayyan")
                ),
                object : IntercomTransportListener {
                    override fun onTransportStateChanged(id: TransportId, state: TransportState, detail: String) {}
                    override fun onPacketReceived(id: TransportId, packet: PacketProtocol.Packet) {}
                    override fun onPacketReceivedFromPeer(
                        id: TransportId,
                        endpointKey: String,
                        packet: PacketProtocol.Packet
                    ) {
                        hostReceivedEndpoints.add(endpointKey to packet)
                        hostRxLatch.countDown()
                    }

                    override fun onQrConnectionInfoChanged(info: QrConnectionInfo) {
                        qrInfoRef.set(info)
                        qrLatch.countDown()
                    }
                }
            )

            assertTrue("Host should publish QR info", qrLatch.await(2, TimeUnit.SECONDS))
            val qrInfo = qrInfoRef.get()
            assertNotNull(qrInfo)
            assertEquals(TransportId.WIFI_DIRECT, qrInfo!!.transportId)
            assertTrue(WifiDirectTransport.isValidP2pSsid(qrInfo.p2pSsid))
            assertTrue(WifiDirectTransport.isValidP2pPassphrase(qrInfo.p2pPassphrase))
            assertTrue(host.boundLocalPort() > 0)

            val hostHints = TransportHints(lanHostIp = "127.0.0.1", lanPort = host.boundLocalPort())
            val c2Packets = CopyOnWriteArrayList<PacketProtocol.Packet>()
            val c3Packets = CopyOnWriteArrayList<PacketProtocol.Packet>()
            val c4Packets = CopyOnWriteArrayList<PacketProtocol.Packet>()
            val c2RawCount = CopyOnWriteArrayList<Int>()
            val c3RawCount = CopyOnWriteArrayList<Int>()
            val c4RawCount = CopyOnWriteArrayList<Int>()

            val c2UnicastLatch = CountDownLatch(1)
            val c3BroadcastLatch = CountDownLatch(1)
            val c4BroadcastLatch = CountDownLatch(1)
            val c3RawLatch = CountDownLatch(1)
            val c4RawLatch = CountDownLatch(1)

            fun startClient(
                client: WifiDirectTransport,
                pkts: CopyOnWriteArrayList<PacketProtocol.Packet>,
                rawLengths: CopyOnWriteArrayList<Int>,
                onPacket: (PacketProtocol.Packet) -> Unit = {},
                onRawAudio: () -> Unit = {}
            ) {
                client.start(
                    TransportStartConfig(role = TransportRole.CLIENT, pin = "4829", hints = hostHints),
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
                            val header = PacketProtocol.PacketHeader()
                            if (PacketProtocol.decodeHeader(buffer, length, header, offset) &&
                                header.type == PacketProtocol.TYPE_AUDIO_ADPCM
                            ) {
                                rawLengths.add(length)
                                onRawAudio()
                                return true // Handled zero-alloc!
                            }
                            return false
                        }

                        override fun onPacketReceivedFromPeer(
                            id: TransportId,
                            endpointKey: String,
                            packet: PacketProtocol.Packet
                        ) {
                            pkts.add(packet)
                            onPacket(packet)
                        }
                    }
                )
            }

            startClient(client2, c2Packets, c2RawCount, onPacket = { c2UnicastLatch.countDown() })
            startClient(
                client3,
                c3Packets,
                c3RawCount,
                onPacket = { c3BroadcastLatch.countDown() },
                onRawAudio = { c3RawLatch.countDown() }
            )
            startClient(
                client4,
                c4Packets,
                c4RawCount,
                onPacket = { c4BroadcastLatch.countDown() },
                onRawAudio = { c4RawLatch.countDown() }
            )

            // Clients send HELLO to Host
            val tag = PacketProtocol.pinToSessionTag("4829")
            fun sendHello(client: WifiDirectTransport, nonce: Int, callsign: String) {
                val hello = PacketProtocol.Packet(
                    type = PacketProtocol.TYPE_HELLO,
                    flags = PacketProtocol.FLAG_URGENT,
                    payload = PacketProtocol.buildHelloPayload(
                        PacketProtocol.HelloPayload(sessionTag = tag, clientNonce = nonce, callsign = callsign)
                    )
                )
                assertTrue(client.send(hello))
            }

            sendHello(client2, 102, "Rider2")
            sendHello(client3, 103, "Rider3")
            sendHello(client4, 104, "Rider4")

            assertTrue("Host should receive 3 HELLO packets", hostRxLatch.await(2, TimeUnit.SECONDS))
            assertEquals(3, hostReceivedEndpoints.size)

            // Bind peerIds 2, 3, 4 on Host
            val epByNonce = hostReceivedEndpoints.associate { (ep, pkt) ->
                PacketProtocol.parseHelloPayload(pkt.payload)!!.clientNonce to ep
            }
            val ep2 = epByNonce.getValue(102)
            val ep3 = epByNonce.getValue(103)
            val ep4 = epByNonce.getValue(104)

            // Verify sendToEndpoint BEFORE bindPeerEndpoint (JOIN_ACK path)
            val ackFor2 = PacketProtocol.Packet(
                type = PacketProtocol.TYPE_JOIN_ACK,
                senderId = PacketProtocol.SENDER_HOST,
                payload = PacketProtocol.buildJoinAckPayload(
                    PacketProtocol.JoinAckPayload(
                        sessionTag = tag,
                        clientNonce = 102,
                        assignedPeerId = 2,
                        hostName = "Rayyan"
                    )
                )
            )
            assertTrue(host.sendToEndpoint(ep2, ackFor2))
            assertTrue("Client 2 should receive unicast JOIN_ACK", c2UnicastLatch.await(2, TimeUnit.SECONDS))
            assertEquals(1, c2Packets.size)
            assertEquals(0, c3Packets.size)

            // Bind all 3 peers
            host.bindPeerEndpoint(2, ep2)
            host.bindPeerEndpoint(3, ep3)
            host.bindPeerEndpoint(4, ep4)
            assertEquals(3, host.currentPeerCount())
            assertEquals(TransportState.CONNECTED, host.state)

            // Broadcast control packet excluding peer 2 -> delivered to 3 & 4 ONLY
            val nudge = PacketProtocol.Packet(
                type = PacketProtocol.TYPE_NUDGE,
                senderId = 2,
                flags = PacketProtocol.FLAG_RELAYED,
                payload = PacketProtocol.buildNudgePayload(tag, nudgeNonce = 77)
            )
            assertTrue(host.broadcast(nudge, excludePeerId = 2))
            assertTrue(c3BroadcastLatch.await(2, TimeUnit.SECONDS))
            assertTrue(c4BroadcastLatch.await(2, TimeUnit.SECONDS))
            assertEquals(1, c2Packets.size) // Still only its earlier JOIN_ACK
            assertEquals(1, c3Packets.size)
            assertEquals(1, c4Packets.size)

            // Zero-alloc broadcastRaw ADPCM frame excluding peer 2 -> delivered via onRawFrameReceived on 3 & 4
            val adpcm = ByteArray(164) { it.toByte() }
            val rawFrame = ByteArray(PacketProtocol.MAX_PACKET_SIZE)
            val rawLen = PacketProtocol.encodeAudioInto(
                dest = rawFrame,
                senderId = 2,
                seq = 55,
                timestampMs = 12_345,
                flags = (PacketProtocol.FLAG_TALKING.toInt() or PacketProtocol.FLAG_RELAYED.toInt()).toByte(),
                adpcmData = adpcm
            )
            assertTrue(host.broadcastRaw(rawFrame, 0, rawLen, excludePeerId = 2))
            assertTrue(c3RawLatch.await(2, TimeUnit.SECONDS))
            assertTrue(c4RawLatch.await(2, TimeUnit.SECONDS))
            assertEquals(0, c2RawCount.size)
            assertEquals(listOf(rawLen), c3RawCount.toList())
            assertEquals(listOf(rawLen), c4RawCount.toList())

            // Unbind all peers -> Host returns cleanly to SEARCHING
            host.unbindPeer(2)
            host.unbindPeer(3)
            host.unbindPeer(4)
            assertEquals(0, host.currentPeerCount())
            assertEquals(TransportState.SEARCHING, host.state)
        } finally {
            client2.stop()
            client3.stop()
            client4.stop()
            host.stop()
        }
    }

    @Test
    fun missingP2pInterfaceEmitsStructuredDiagnosticWithQuickFixAndErrorState() {
        val transport = WifiDirectTransport(port = 0, testInterfaceResolver = { null })
        val diagnostics = CopyOnWriteArrayList<DiagnosticEvent>()
        val states = CopyOnWriteArrayList<TransportState>()

        transport.start(
            TransportStartConfig(role = TransportRole.HOST, pin = "1234"),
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

        assertEquals(TransportState.ERROR, transport.state)
        assertTrue(states.contains(TransportState.ERROR))
        assertEquals(1, diagnostics.size)
        assertEquals(DiagnosticCode.P2P_SOCKET_ROUTE_ERROR, diagnostics[0].code)
        assertEquals(QuickFixAction.RESET_WIFI_DIRECT, diagnostics[0].quickFix)
    }

    @Test
    fun legacyV020TransportListenerAuthenticatesByPinAndHandlesByeCleanly() {
        val host = WifiDirectTransport(port = 0, testInterfaceResolver = { loopbackResolved() })
        val client = WifiDirectTransport(port = 0, testInterfaceResolver = { loopbackResolved() })

        try {
            val hostReceived = CopyOnWriteArrayList<PacketProtocol.Packet>()
            val hostConnectedLatch = CountDownLatch(1)
            val hostByeLatch = CountDownLatch(1)

            // Legacy v0.2.0 start(role, pin, TransportListener) overload
            host.start(
                TransportRole.HOST,
                "4829",
                object : TransportListener {
                    override fun onTransportStateChanged(id: TransportId, state: TransportState, detail: String) {
                        if (state == TransportState.CONNECTED) hostConnectedLatch.countDown()
                    }

                    override fun onPacketReceived(id: TransportId, packet: PacketProtocol.Packet) {
                        hostReceived.add(packet)
                        if (packet.type == PacketProtocol.TYPE_BYE) hostByeLatch.countDown()
                    }
                }
            )

            client.start(
                TransportStartConfig(
                    role = TransportRole.CLIENT,
                    pin = "4829",
                    hints = TransportHints(lanHostIp = "127.0.0.1", lanPort = host.boundLocalPort())
                ),
                object : IntercomTransportListener {
                    override fun onTransportStateChanged(id: TransportId, state: TransportState, detail: String) {}
                    override fun onPacketReceived(id: TransportId, packet: PacketProtocol.Packet) {}
                }
            )

            // Wrong-PIN ping must NOT connect Host
            val wrongPing = PacketProtocol.Packet(
                type = PacketProtocol.TYPE_PING,
                payload = PacketProtocol.buildPingPayload(PacketProtocol.pinToSessionTag("9999"), 1)
            )
            assertTrue(client.send(wrongPing))
            Thread.sleep(100)
            assertEquals(TransportState.SEARCHING, host.state)
            assertTrue(hostReceived.isEmpty())

            // Valid-PIN ping binds legacy peer and transitions Host to CONNECTED
            val validTag = PacketProtocol.pinToSessionTag("4829")
            val validPing = PacketProtocol.Packet(
                type = PacketProtocol.TYPE_PING,
                payload = PacketProtocol.buildPingPayload(validTag, 2)
            )
            assertTrue(client.send(validPing))
            assertTrue(hostConnectedLatch.await(2, TimeUnit.SECONDS))

            // Valid BYE resets Host back to SEARCHING
            val bye = PacketProtocol.Packet(
                type = PacketProtocol.TYPE_BYE,
                payload = PacketProtocol.buildByePayload(validTag)
            )
            assertTrue(client.send(bye))
            assertTrue(hostByeLatch.await(2, TimeUnit.SECONDS))
            Thread.sleep(60)
            assertEquals(TransportState.SEARCHING, host.state)
        } finally {
            client.stop()
            host.stop()
        }
    }

    @Test
    fun customHintPassphraseClearsHostSaltSoDnsSdNeverAdvertisesMismatchedSalt() {
        val derivedHost = WifiDirectTransport(port = 0, testInterfaceResolver = { loopbackResolved() })
        val customHintHost = WifiDirectTransport(port = 0, testInterfaceResolver = { loopbackResolved() })
        try {
            derivedHost.start(
                TransportStartConfig(role = TransportRole.HOST, pin = "4829"),
                object : IntercomTransportListener {
                    override fun onTransportStateChanged(id: TransportId, state: TransportState, detail: String) {}
                    override fun onPacketReceived(id: TransportId, packet: PacketProtocol.Packet) {}
                }
            )
            assertEquals(4, derivedHost.currentHostSalt().length)

            customHintHost.start(
                TransportStartConfig(
                    role = TransportRole.HOST,
                    pin = "4829",
                    hints = TransportHints(
                        p2pSsid = "DIRECT-MH-4829Z9",
                        p2pPassphrase = "CustomPass1234"
                    )
                ),
                object : IntercomTransportListener {
                    override fun onTransportStateChanged(id: TransportId, state: TransportState, detail: String) {}
                    override fun onPacketReceived(id: TransportId, packet: PacketProtocol.Packet) {}
                }
            )
            assertEquals("", customHintHost.currentHostSalt())
        } finally {
            derivedHost.stop()
            customHintHost.stop()
        }
    }
}
