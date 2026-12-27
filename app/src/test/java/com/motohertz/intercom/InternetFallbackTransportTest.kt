package com.motohertz.intercom

import com.motohertz.intercom.core.PacketProtocol
import com.motohertz.intercom.domain.DiagnosticCode
import com.motohertz.intercom.domain.DiagnosticEvent
import com.motohertz.intercom.domain.QuickFixAction
import com.motohertz.intercom.transport.IntercomTransportListener
import com.motohertz.intercom.transport.InternetFallbackTransport
import com.motohertz.intercom.transport.InternetFallbackTransport.Rfc6455Codec
import com.motohertz.intercom.transport.InternetFallbackTransport.UdpRelayAdapter
import com.motohertz.intercom.transport.InternetFallbackTransport.UdpRelayEnvelope
import com.motohertz.intercom.transport.InternetFallbackTransport.WssRelayAdapter
import com.motohertz.intercom.transport.TransportHints
import com.motohertz.intercom.transport.TransportId
import com.motohertz.intercom.transport.TransportRole
import com.motohertz.intercom.transport.TransportStartConfig
import com.motohertz.intercom.transport.TransportState
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayInputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.ServerSocket
import java.net.URI
import java.nio.charset.StandardCharsets
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class InternetFallbackTransportTest {

    @Test
    fun emptyOrInvalidRelayUrlTransitionsGracefullyToUnconfiguredWithoutErrorLoop() {
        val states = mutableListOf<TransportState>()
        val diagnostics = mutableListOf<DiagnosticEvent>()
        val listener = object : IntercomTransportListener {
            override fun onTransportStateChanged(id: TransportId, state: TransportState, detail: String) {
                states.add(state)
            }
            override fun onPacketReceived(id: TransportId, packet: PacketProtocol.Packet) {}
            override fun onDiagnosticEvent(event: DiagnosticEvent) {
                diagnostics.add(event)
            }
        }

        val transport = InternetFallbackTransport(
            context = null,
            relayUrlProvider = { "" }
        )

        try {
            assertFalse(transport.isPreconditionMet())
            transport.start(
                TransportStartConfig(role = TransportRole.HOST, pin = "4829"),
                listener
            )

            assertEquals(TransportState.UNCONFIGURED, transport.state)
            assertEquals(listOf(TransportState.UNCONFIGURED), states)
            assertTrue(diagnostics.any {
                it.code == DiagnosticCode.INTERNET_RELAY_UNCONFIGURED &&
                    it.quickFix == QuickFixAction.CONFIGURE_INTERNET_RELAY
            })
            assertFalse(
                transport.send(
                    PacketProtocol.Packet(type = PacketProtocol.TYPE_PING, payload = ByteArray(8))
                )
            )
        } finally {
            transport.shutdown()
        }
    }

    @Test
    fun udpRelayEnvelopeEncodesAndDecodesKeepaliveAndPayload() {
        val roomHash = UdpRelayEnvelope.computeRoomHash("MH7K2P:4829")
        val buf = ByteArray(UdpRelayEnvelope.MAX_DATAGRAM_SIZE)

        // 8-byte keepalive
        val kaLen = UdpRelayEnvelope.encodeKeepaliveInto(buf, roomHash, peerId = 3)
        assertEquals(8, kaLen)
        assertEquals('M'.code.toByte(), buf[0])
        assertEquals('R'.code.toByte(), buf[1])
        val kaHdr = UdpRelayEnvelope.decodeHeader(buf, kaLen)
        assertNotNull(kaHdr)
        assertEquals(roomHash, kaHdr!!.roomHash)
        assertEquals(3, kaHdr.peerId)
        assertEquals(0, kaHdr.payloadLength)

        // Payload frame
        val pkt = PacketProtocol.Packet(
            type = PacketProtocol.TYPE_AUDIO_ADPCM,
            flags = PacketProtocol.FLAG_TALKING,
            senderId = 2,
            seq = 42,
            timestampMs = 12_345,
            payload = ByteArray(164) { it.toByte() }
        )
        val pktBytes = PacketProtocol.encode(pkt)
        val totalLen = UdpRelayEnvelope.encodeInto(buf, roomHash, peerId = 2, payload = pktBytes)
        assertEquals(8 + pktBytes.size, totalLen)

        val hdr = UdpRelayEnvelope.decodeHeader(buf, totalLen)
        assertNotNull(hdr)
        assertEquals(roomHash, hdr!!.roomHash)
        assertEquals(2, hdr.peerId)
        assertEquals(pktBytes.size, hdr.payloadLength)
        assertEquals(pkt, PacketProtocol.decode(buf, hdr.payloadLength, UdpRelayEnvelope.HEADER_SIZE))

        // Invalid magic rejected
        buf[0] = 0x00
        assertNull(UdpRelayEnvelope.decodeHeader(buf, totalLen))
        // Truncated rejected
        assertNull(UdpRelayEnvelope.decodeHeader(ByteArray(4), 4))
    }

    @Test
    fun udpRelayAdapterRoundtripsOverLocalLoopbackDatagramSocket() {
        val serverSock = DatagramSocket(0, InetAddress.getByName("127.0.0.1")).apply {
            soTimeout = 3_000
        }
        val keepalivesSeen = AtomicInteger(0)
        val echoedPayload = AtomicBoolean(false)
        val serverStop = AtomicBoolean(false)

        val serverThread = Thread({
            val buf = ByteArray(UdpRelayEnvelope.MAX_DATAGRAM_SIZE)
            val dp = DatagramPacket(buf, buf.size)
            while (!serverStop.get() && !serverSock.isClosed) {
                try {
                    dp.length = buf.size
                    serverSock.receive(dp)
                    val hdr = UdpRelayEnvelope.decodeHeader(buf, dp.length) ?: continue
                    if (hdr.payloadLength == 0) {
                        keepalivesSeen.incrementAndGet()
                        // Echo keepalive ACK
                        serverSock.send(DatagramPacket(buf, 0, dp.length, dp.address, dp.port))
                    } else {
                        echoedPayload.set(true)
                        // Relay back to sender for loopback verification
                        serverSock.send(DatagramPacket(buf, 0, dp.length, dp.address, dp.port))
                    }
                } catch (_: Throwable) {
                    if (serverStop.get()) break
                }
            }
        }, "TestUdpRelayServer").apply {
            isDaemon = true
            start()
        }

        val receivedLatch = CountDownLatch(1)
        val receivedPacket = AtomicReference<PacketProtocol.Packet?>(null)
        val connectedLatch = CountDownLatch(1)

        val transport = InternetFallbackTransport(
            context = null,
            relayUrlProvider = { "udp://127.0.0.1:${serverSock.localPort}" },
            roomCodeProvider = { "TOUR01" },
            keepaliveIntervalMs = 250L,
            keepaliveIdleThresholdMs = 200L
        )

        try {
            assertTrue(transport.isPreconditionMet())
            transport.start(
                TransportStartConfig(
                    role = TransportRole.CLIENT,
                    pin = "4829",
                    hints = TransportHints(
                        internetRelayUrl = "udp://127.0.0.1:${serverSock.localPort}",
                        internetRoomCode = "TOUR01"
                    )
                ),
                object : IntercomTransportListener {
                    override fun onTransportStateChanged(id: TransportId, state: TransportState, detail: String) {
                        if (state == TransportState.CONNECTED) connectedLatch.countDown()
                    }
                    override fun onPacketReceived(id: TransportId, packet: PacketProtocol.Packet) {
                        receivedPacket.set(packet)
                        receivedLatch.countDown()
                    }
                }
            )

            assertTrue("Transport should reach CONNECTED", connectedLatch.await(3, TimeUnit.SECONDS))

            val audioPkt = PacketProtocol.Packet(
                type = PacketProtocol.TYPE_AUDIO_ADPCM,
                flags = PacketProtocol.FLAG_TALKING,
                senderId = 2,
                seq = 7,
                timestampMs = 9_999,
                payload = ByteArray(164) { (it xor 0x5A).toByte() }
            )
            assertTrue(transport.send(audioPkt))
            assertTrue("Loopback audio packet should arrive", receivedLatch.await(3, TimeUnit.SECONDS))
            assertEquals(audioPkt, receivedPacket.get())
            assertTrue(echoedPayload.get())
            assertTrue("Expected initial CGNAT keepalive", keepalivesSeen.get() >= 1)
        } finally {
            serverStop.set(true)
            transport.shutdown()
            runCatching { serverSock.close() }
            runCatching { serverThread.join(500) }
        }
    }

    @Test
    fun rfc6455CodecMatchesStandardAcceptVectorAndRoundtripsShortAndMediumMaskedBinaryFrames() {
        // RFC 6455 Section 1.3 official test vector
        assertEquals(
            "s3pPLMBiTxaQ9kYGzzhZRbK+xOo=",
            Rfc6455Codec.computeAcceptKey("dGhlIHNhbXBsZSBub25jZQ==")
        )

        val maskKey = byteArrayOf(0x37, 0xFA.toByte(), 0x21, 0x3D)

        // 1. Short binary frame (<= 125 bytes)
        val shortPayload = ByteArray(48) { (it * 5).toByte() }
        val wireShort = ByteArray(128)
        val encodedShort = Rfc6455Codec.encodeFrameInto(
            opcode = Rfc6455Codec.OPCODE_BINARY,
            payload = shortPayload,
            masked = true,
            maskKey = maskKey,
            dest = wireShort
        )
        assertEquals(2 + 4 + shortPayload.size, encodedShort)
        assertEquals(0x82.toByte(), wireShort[0]) // FIN=1, opcode=BINARY
        assertTrue((wireShort[1].toInt() and 0x80) != 0) // MASK bit set

        val decodedShortBuf = ByteArray(128)
        val decodedShort = Rfc6455Codec.readFrameInto(
            ByteArrayInputStream(wireShort, 0, encodedShort),
            decodedShortBuf
        )
        assertNotNull(decodedShort)
        assertTrue(decodedShort!!.fin)
        assertEquals(Rfc6455Codec.OPCODE_BINARY, decodedShort.opcode)
        assertEquals(shortPayload.size, decodedShort.payloadLength)
        assertArrayEquals(shortPayload, decodedShortBuf.copyOf(decodedShort.payloadLength))

        // 2. Medium binary frame (126..1036 bytes, uses 16-bit extended length)
        val medPayload = ByteArray(336) { (it * 7 + 13).toByte() }
        val wireMed = ByteArray(400)
        val encodedMed = Rfc6455Codec.encodeFrameInto(
            opcode = Rfc6455Codec.OPCODE_BINARY,
            payload = medPayload,
            masked = true,
            maskKey = maskKey,
            dest = wireMed
        )
        assertEquals(2 + 2 + 4 + medPayload.size, encodedMed)
        assertEquals((0x80 or 126).toByte(), wireMed[1])

        val decodedMedBuf = ByteArray(512)
        val decodedMed = Rfc6455Codec.readFrameInto(
            ByteArrayInputStream(wireMed, 0, encodedMed),
            decodedMedBuf
        )
        assertNotNull(decodedMed)
        assertEquals(Rfc6455Codec.OPCODE_BINARY, decodedMed!!.opcode)
        assertEquals(medPayload.size, decodedMed.payloadLength)
        assertArrayEquals(medPayload, decodedMedBuf.copyOf(decodedMed.payloadLength))
    }

    @Test
    fun wssRelayAdapterCompletesHandshakeEchoesBinaryFrameAndRespondsToPingOverLoopback() {
        val serverSocket = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).apply {
            soTimeout = 3_000
        }
        val pongReceived = CountDownLatch(1)
        val serverStop = AtomicBoolean(false)

        val serverThread = Thread({
            try {
                val client = serverSocket.accept()
                client.use { sock ->
                    val input = BufferedInputStream(sock.getInputStream())
                    val out = BufferedOutputStream(sock.getOutputStream())
                    // Read HTTP upgrade request headers
                    var clientKey = ""
                    val sb = StringBuilder()
                    while (true) {
                        sb.setLength(0)
                        while (true) {
                            val b = input.read()
                            if (b == -1 || b == '\n'.code) break
                            if (b != '\r'.code) sb.append(b.toChar())
                        }
                        val line = sb.toString()
                        if (line.isEmpty()) break
                        if (line.startsWith("Sec-WebSocket-Key:", ignoreCase = true)) {
                            clientKey = line.substringAfter(':').trim()
                        }
                    }
                    val accept = Rfc6455Codec.computeAcceptKey(clientKey)
                    val resp = "HTTP/1.1 101 Switching Protocols\r\n" +
                        "Upgrade: websocket\r\n" +
                        "Connection: Upgrade\r\n" +
                        "Sec-WebSocket-Accept: $accept\r\n\r\n"
                    out.write(resp.toByteArray(StandardCharsets.US_ASCII))
                    out.flush()

                    // Send a server PING to verify client automatically replies PONG
                    val pingWire = ByteArray(32)
                    val pingPayload = byteArrayOf(1, 2, 3, 4)
                    val pingLen = Rfc6455Codec.encodeFrameInto(
                        opcode = Rfc6455Codec.OPCODE_PING,
                        payload = pingPayload,
                        masked = false,
                        dest = pingWire
                    )
                    out.write(pingWire, 0, pingLen)
                    out.flush()

                    val rxBuf = ByteArray(PacketProtocol.MAX_PACKET_SIZE)
                    val txBuf = ByteArray(PacketProtocol.MAX_PACKET_SIZE + 16)
                    while (!serverStop.get()) {
                        val frame = Rfc6455Codec.readFrameInto(input, rxBuf) ?: break
                        when (frame.opcode) {
                            Rfc6455Codec.OPCODE_PONG -> {
                                if (frame.payloadLength == 4) pongReceived.countDown()
                            }
                            Rfc6455Codec.OPCODE_BINARY -> {
                                val echoLen = Rfc6455Codec.encodeFrameInto(
                                    opcode = Rfc6455Codec.OPCODE_BINARY,
                                    payload = rxBuf,
                                    payloadOffset = 0,
                                    payloadLength = frame.payloadLength,
                                    masked = false,
                                    dest = txBuf
                                )
                                out.write(txBuf, 0, echoLen)
                                out.flush()
                            }
                            Rfc6455Codec.OPCODE_CLOSE -> break
                        }
                    }
                }
            } catch (_: Throwable) {
                // Server stopped
            }
        }, "TestWsRelayServer").apply {
            isDaemon = true
            start()
        }

        val adapter = WssRelayAdapter(useTlsByDefault = false)
        val frameLatch = CountDownLatch(1)
        val echoedBytes = AtomicReference<ByteArray?>(null)

        try {
            val uri = URI("ws://127.0.0.1:${serverSocket.localPort}/ws")
            val ok = adapter.connect(
                serverUri = uri,
                roomCode = "TESTROOM:4829",
                sessionTag = PacketProtocol.pinToSessionTag("4829"),
                internetNetwork = null,
                onFrame = { buf, len ->
                    echoedBytes.set(buf.copyOf(len))
                    frameLatch.countDown()
                },
                onDisconnected = {}
            )
            assertTrue("WebSocket handshake should succeed", ok)
            assertTrue("Client should reply PONG to server PING", pongReceived.await(3, TimeUnit.SECONDS))

            val pkt = PacketProtocol.Packet(
                type = PacketProtocol.TYPE_AUDIO_ADPCM,
                flags = (PacketProtocol.FLAG_TALKING.toInt() or PacketProtocol.FLAG_SUPER_FRAME_40MS.toInt()).toByte(),
                senderId = 3,
                seq = 55,
                timestampMs = 88_000,
                payload = ByteArray(324) { (it * 11).toByte() }
            )
            val raw = PacketProtocol.encode(pkt)
            assertTrue(adapter.sendFrame(raw, raw.size, urgent = false))
            assertTrue("Echoed WS binary frame should arrive", frameLatch.await(3, TimeUnit.SECONDS))
            assertArrayEquals(raw, echoedBytes.get())
        } finally {
            serverStop.set(true)
            adapter.disconnect()
            runCatching { serverSocket.close() }
            runCatching { serverThread.join(500) }
        }
    }

    @Test
    fun wssRelayAdapterDisconnectsWithoutDeadlockAndStopUnblocksHangingHandshake() {
        // Server accepts TCP connection and deliberately NEVER replies (simulates captive portal / dead 4G)
        val stalledServer = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val acceptedLatch = CountDownLatch(1)
        val acceptedSockets = java.util.Collections.synchronizedList(mutableListOf<java.net.Socket>())
        val acceptThread = Thread({
            runCatching {
                val s = stalledServer.accept()
                acceptedSockets.add(s)
                acceptedLatch.countDown()
                Thread.sleep(10_000)
            }
        }, "StalledWsServer").apply {
            isDaemon = true
            start()
        }

        val transport = InternetFallbackTransport(
            context = null,
            relayUrlProvider = { "ws://127.0.0.1:${stalledServer.localPort}/ws" },
            roomCodeProvider = { "STALL01" }
        )

        try {
            transport.start(
                TransportStartConfig(
                    role = TransportRole.CLIENT,
                    pin = "4829",
                    hints = TransportHints(
                        internetRelayUrl = "ws://127.0.0.1:${stalledServer.localPort}/ws",
                        internetRoomCode = "STALL01"
                    )
                ),
                object : IntercomTransportListener {
                    override fun onTransportStateChanged(id: TransportId, state: TransportState, detail: String) {}
                    override fun onPacketReceived(id: TransportId, packet: PacketProtocol.Packet) {}
                }
            )

            assertTrue("Stalled server should accept socket", acceptedLatch.await(2, TimeUnit.SECONDS))

            // Calling stop() while handshake is blocked MUST return rapidly without deadlock!
            val startStopMs = System.nanoTime() / 1_000_000L
            transport.stop()
            val stopElapsedMs = (System.nanoTime() / 1_000_000L) - startStopMs
            assertTrue("stop() during stalled WS handshake took ${stopElapsedMs}ms (expected < 1500ms)", stopElapsedMs < 1_500L)
            assertEquals(TransportState.STOPPED, transport.state)
        } finally {
            transport.shutdown()
            acceptedSockets.forEach { runCatching { it.close() } }
            runCatching { stalledServer.close() }
            acceptThread.interrupt()
        }
    }
}
