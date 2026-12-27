package com.motohertz.intercom

import com.motohertz.intercom.core.PacketProtocol
import com.motohertz.intercom.core.QrPayloadCodec
import com.motohertz.intercom.domain.NearbyRoomInfo
import com.motohertz.intercom.transport.IntercomTransportListener
import com.motohertz.intercom.transport.LanUdpTransport
import com.motohertz.intercom.transport.LocalSocketBinder
import com.motohertz.intercom.transport.NearbyRoomDiscovery
import com.motohertz.intercom.transport.TransportHints
import com.motohertz.intercom.transport.TransportId
import com.motohertz.intercom.transport.TransportRole
import com.motohertz.intercom.transport.TransportStartConfig
import com.motohertz.intercom.transport.TransportState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.Inet4Address
import java.net.InetAddress
import java.nio.charset.StandardCharsets

class NearbyRoomDiscoveryTest {

    @Test
    fun beaconRequestAndResponseEncodeDecodeRoundTripAndRejectMalformedFrames() {
        val pinHash = NearbyRoomDiscovery.BeaconCodec.pinToVerifier16("4829")
        val reqBytes = NearbyRoomDiscovery.BeaconCodec.encodeRequest(nonce = 0x1A2B3C4D, pinHash16 = pinHash)
        assertEquals(NearbyRoomDiscovery.BeaconCodec.REQUEST_SIZE, reqBytes.size)

        val parsedReq = NearbyRoomDiscovery.BeaconCodec.decodeRequest(reqBytes)
        assertNotNull(parsedReq)
        assertEquals(0x1A2B3C4D, parsedReq!!.nonce)
        assertEquals(pinHash, parsedReq.pinHash16)
        assertEquals(PacketProtocol.VERSION.toInt(), parsedReq.version)

        // Bad magic or wrong version rejected
        assertNull(NearbyRoomDiscovery.BeaconCodec.decodeRequest(reqBytes.copyOf().apply { this[0] = 0x00 }))
        assertNull(NearbyRoomDiscovery.BeaconCodec.decodeRequest(reqBytes.copyOf().apply { this[10] = 1 }))
        assertNull(NearbyRoomDiscovery.BeaconCodec.decodeRequest(ByteArray(8)))

        val resp = NearbyRoomDiscovery.BeaconCodec.DiscoverResponse(
            nonce = 0x1A2B3C4D,
            dataPort = 45679,
            peerCount = 3,
            maxPeers = 6,
            pinHash16 = pinHash,
            roomName = "Bandung Ride",
            hostName = "Rayyan"
        )
        val respBytes = NearbyRoomDiscovery.BeaconCodec.encodeResponse(resp)
        val parsedResp = NearbyRoomDiscovery.BeaconCodec.decodeResponse(respBytes)
        assertEquals(resp, parsedResp)
        assertEquals(PacketProtocol.pinToShortVerifierHex("4829"), parsedResp!!.pinHashHex)

        // Empty room name allowed
        val emptyRoomResp = resp.copy(roomName = "")
        assertEquals(
            emptyRoomResp,
            NearbyRoomDiscovery.BeaconCodec.decodeResponse(
                NearbyRoomDiscovery.BeaconCodec.encodeResponse(emptyRoomResp)
            )
        )

        // Malformed / truncated responses rejected
        assertNull(NearbyRoomDiscovery.BeaconCodec.decodeResponse(respBytes.copyOf(respBytes.size - 1)))
        assertNull(NearbyRoomDiscovery.BeaconCodec.decodeResponse(respBytes.copyOf().apply { this[3] = 0x00 }))
    }

    @Test
    fun p2pAndNsdTxtRecordRoundTripAndSilentJoinHintDerivation() {
        val pin = "5190"
        val salt = "z9Kp"
        val ssid = "DIRECT-MH-5190Q7"

        val p2pTxt = NearbyRoomDiscovery.TxtRecordCodec.buildP2pTxtRecord(
            pin = pin,
            roomName = "Morning Loop",
            hostName = "Nadia",
            peerCount = 2,
            maxPeers = 6,
            p2pSsid = ssid,
            p2pSalt = salt
        )
        val p2pRoom = NearbyRoomDiscovery.TxtRecordCodec.parseP2pTxtRecord(
            txt = p2pTxt,
            deviceAddress = "AA:BB:CC:DD:EE:FF",
            discoveredAtMs = 5_000L
        )
        assertNotNull(p2pRoom)
        assertEquals(TransportId.WIFI_DIRECT, p2pRoom!!.transport)
        assertEquals(ssid, p2pRoom.p2pSsid)
        assertEquals(salt, p2pRoom.p2pSalt)
        assertEquals(2, p2pRoom.peerCount)
        assertEquals(6, p2pRoom.maxPeers)
        assertTrue(NearbyRoomDiscovery.matchesPin(p2pRoom, pin))
        assertFalse(NearbyRoomDiscovery.matchesPin(p2pRoom, "9999"))

        // buildHintsForRoom derives exact deterministic WPA2 passphrase for zero-popup API 29+ join
        val hints = NearbyRoomDiscovery.buildHintsForRoom(p2pRoom, pin)
        assertEquals(ssid, hints.p2pSsid)
        assertEquals(QrPayloadCodec.deriveP2pPassphrase(pin, salt), hints.p2pPassphrase)

        // NSD attributes round-trip
        val nsdStrings = NearbyRoomDiscovery.TxtRecordCodec.buildNsdAttributes(
            pin = pin,
            roomName = "Morning Loop",
            hostName = "Nadia",
            peerCount = 2,
            maxPeers = 6
        )
        val nsdBytes = nsdStrings.mapValues { (_, v) -> v.toByteArray(StandardCharsets.UTF_8) }
        val nsdRoom = NearbyRoomDiscovery.TxtRecordCodec.parseNsdAttributes(
            serviceName = "MotoHertz-${PacketProtocol.pinToShortVerifierHex(pin)}",
            attrs = nsdBytes,
            lanIp = "192.168.43.1",
            lanPort = 45679,
            discoveredAtMs = 5_100L
        )
        assertNotNull(nsdRoom)
        assertEquals(TransportId.LAN_UDP, nsdRoom!!.transport)
        assertEquals("192.168.43.1", nsdRoom.lanIp)
        assertEquals(45679, nsdRoom.lanPort)
        assertEquals("Morning Loop", nsdRoom.roomName)
        assertEquals("Nadia", nsdRoom.hostName)
    }

    @Test
    fun roomRadarStoreDeduplicatesAcrossTransportsAndExpiresStaleEntriesAfter8Seconds() {
        var now = 10_000L
        val store = NearbyRoomDiscovery.RoomRadarStore(staleTimeoutMs = 8_000L, monoClock = { now })
        val pinHash = PacketProtocol.pinToShortVerifierHex("4829")

        // Same host discovered via P2P DNS-SD first, then via LAN UDP beacon -> merged into 1 entry
        store.upsert(
            NearbyRoomInfo(
                id = "p2p:DIRECT-MH-4829K2",
                roomName = "Lembang",
                hostName = "Rayyan",
                pinHashHex = pinHash,
                peerCount = 1,
                maxPeers = 6,
                transport = TransportId.WIFI_DIRECT,
                p2pSsid = "DIRECT-MH-4829K2",
                p2pSalt = "Ab12",
                discoveredAtMs = now
            )
        )
        now = 11_000L
        store.upsert(
            NearbyRoomInfo(
                id = "lan:192.168.43.1:45679",
                roomName = "Lembang",
                hostName = "Rayyan",
                pinHashHex = pinHash,
                peerCount = 2,
                maxPeers = 6,
                transport = TransportId.LAN_UDP,
                lanIp = "192.168.43.1",
                lanPort = 45679,
                discoveredAtMs = now
            )
        )

        // Second distinct room (full 6/6)
        store.upsert(
            NearbyRoomInfo(
                id = "lan:192.168.43.5:45679",
                roomName = "Full Crew",
                hostName = "Dika",
                pinHashHex = PacketProtocol.pinToShortVerifierHex("9999"),
                peerCount = 6,
                maxPeers = 6,
                transport = TransportId.LAN_UDP,
                lanIp = "192.168.43.5",
                lanPort = 45679,
                discoveredAtMs = 10_500L
            )
        )

        val current = store.rooms.value
        assertEquals("Expected merged duplicate + 1 other room", 2, current.size)
        // Non-full room sorted ahead of full room, preserving BOTH LAN and P2P hints!
        val merged = current[0]
        assertEquals("Rayyan", merged.hostName)
        assertEquals(TransportId.LAN_UDP, merged.transport)
        assertEquals("192.168.43.1", merged.lanIp)
        assertEquals("DIRECT-MH-4829K2", merged.p2pSsid)
        assertEquals("Ab12", merged.p2pSalt)
        assertEquals(2, merged.peerCount)
        assertTrue(current[1].isFull)

        // Advance to 18_500 ms -> Full Crew (discovered at 10_500, age = 8_000 ms) expires; Rayyan (11_000, age = 7_500) stays
        now = 18_500L
        assertEquals(1, store.pruneExpired(now))
        assertEquals(1, store.rooms.value.size)
        assertEquals("Rayyan", store.rooms.value[0].hostName)

        // Advance to 19_000 ms -> Rayyan (age = 8_000 ms) expires too
        now = 19_000L
        assertEquals(1, store.pruneExpired(now))
        assertTrue(store.rooms.value.isEmpty())
    }

    @Test
    fun nearbyRoomDiscoveryDiscoversLiveLanUdpHostOverLoopbackAndStopsCleanly() {
        val loopback = LocalSocketBinder.ResolvedInterface(
            interfaceName = "swlan0",
            localIpv4 = InetAddress.getByName("127.0.0.1") as Inet4Address,
            broadcastIpv4 = InetAddress.getByName("127.0.0.1") as Inet4Address,
            prefixLength = 24,
            isSoftAp = true
        )

        val host = LanUdpTransport(
            defaultPort = 0,
            discoveryPort = 0,
            customInterfaceResolver = { _, _ -> loopback }
        )

        try {
            host.start(
                TransportStartConfig(
                    role = TransportRole.HOST,
                    pin = "3311",
                    hints = TransportHints(roomName = "Night Ride", hostName = "Fajar")
                ),
                object : IntercomTransportListener {
                    override fun onTransportStateChanged(id: TransportId, state: TransportState, detail: String) {}
                    override fun onPacketReceived(id: TransportId, packet: PacketProtocol.Packet) {}
                }
            )
            assertTrue(host.boundDiscoveryPort() > 0)

            val radar = NearbyRoomDiscovery(
                context = null,
                beaconPort = host.boundDiscoveryPort(),
                staleTimeoutMs = 8_000L,
                interfaceResolver = { listOf(loopback) },
                customProbeTargets = { listOf(InetAddress.getByName("127.0.0.1")) }
            )

            try {
                radar.start(enableNsd = false, enableUdpBeacon = true, enableWifiDirect = false, scanWindowMs = 5_000L)
                assertTrue(radar.isScanning.value)

                // Wait up to 2 seconds for loopback UDP beacon discovery
                val deadline = System.currentTimeMillis() + 2_000L
                while (radar.rooms.value.isEmpty() && System.currentTimeMillis() < deadline) {
                    Thread.sleep(40)
                }

                val discovered = radar.rooms.value
                assertEquals(1, discovered.size)
                assertEquals("Night Ride", discovered[0].roomName)
                assertEquals("Fajar", discovered[0].hostName)
                assertEquals("127.0.0.1", discovered[0].lanIp)
                assertEquals(host.boundDataPort(), discovered[0].lanPort)
                assertTrue(NearbyRoomDiscovery.matchesPin(discovered[0], "3311"))
            } finally {
                radar.stop(clearRooms = true)
                assertFalse(radar.isScanning.value)
                assertTrue(radar.rooms.value.isEmpty())
            }
        } finally {
            host.stop()
        }
    }

    @Test
    fun txtParsersRejectInvalidVersionsPinHashesAndAddresses() {
        val validPinHash = PacketProtocol.pinToShortVerifierHex("1234")
        val validNsdAttrs = mapOf(
            "v" to "2".toByteArray(),
            "ph" to validPinHash.toByteArray(),
            "h" to "Host".toByteArray()
        )
        // Invalid IPv4 / invalid port rejected
        assertNull(NearbyRoomDiscovery.TxtRecordCodec.parseNsdAttributes("MH", validNsdAttrs, "not-an-ip", 45679, 100L))
        assertNull(NearbyRoomDiscovery.TxtRecordCodec.parseNsdAttributes("MH", validNsdAttrs, "192.168.43.1", 0, 100L))
        // Wrong protocol version rejected
        assertNull(
            NearbyRoomDiscovery.TxtRecordCodec.parseNsdAttributes(
                "MH",
                validNsdAttrs + ("v" to "1".toByteArray()),
                "192.168.43.1",
                45679,
                100L
            )
        )
        // Malformed P2P TXT pin hash rejected
        assertNull(
            NearbyRoomDiscovery.TxtRecordCodec.parseP2pTxtRecord(
                mapOf("v" to "2", "p" to "ZZZZ", "h" to "Host"),
                "AA:BB:CC:DD:EE:FF",
                100L
            )
        )
        assertNull(
            NearbyRoomDiscovery.TxtRecordCodec.parseP2pTxtRecord(
                mapOf("v" to "1", "p" to validPinHash, "h" to "Host"),
                "AA:BB:CC:DD:EE:FF",
                100L
            )
        )
    }

    @Test
    fun refreshGenerationGuardPreventsStaleAutoStopFromKillingNewScan() {
        val radar = NearbyRoomDiscovery(
            context = null,
            beaconPort = 0,
            staleTimeoutMs = 8_000L,
            interfaceResolver = { emptyList() }
        )

        try {
            // Start with a short 250 ms scan window
            radar.start(enableNsd = false, enableUdpBeacon = false, enableWifiDirect = false, scanWindowMs = 250L)
            assertTrue(radar.isScanning.value)

            // Refresh right before old timer expires with a longer 1500 ms window
            Thread.sleep(150L)
            radar.start(enableNsd = false, enableUdpBeacon = false, enableWifiDirect = false, scanWindowMs = 1_500L)
            assertTrue(radar.isScanning.value)

            // Wait past the first timer's original 250 ms expiry -> new generation must still be scanning!
            Thread.sleep(250L)
            assertTrue("Stale auto-stop timer must NOT clobber refreshed scan", radar.isScanning.value)
        } finally {
            radar.stop(clearRooms = true)
            assertFalse(radar.isScanning.value)
        }
    }
}
