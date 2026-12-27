package com.motohertz.intercom

import com.motohertz.intercom.transport.LocalSocketBinder
import com.motohertz.intercom.transport.UdpPeerTable
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.Inet4Address
import java.net.InetAddress

class LocalSocketBinderTest {

    private fun ipv4(text: String): Inet4Address =
        InetAddress.getByName(text) as Inet4Address

    @Test
    fun cellularVpnTunnelDummyAndLoopbackInterfacesAreStrictlyExcluded() {
        val excluded = listOf(
            "rmnet0",
            "rmnet_data0",
            "rmnet_data1",
            "rev_rmnet0",
            "r_rmnet_data0",
            "ccmni0",
            "ccmni1",
            "tun0",
            "tap0",
            "ppp0",
            "dummy0",
            "lo",
            "lo0",
            "clat4",
            "v4-rmnet_data0",
            "wg0",
            "wwan0",
            ""
        )
        for (name in excluded) {
            assertTrue("Expected $name to be excluded", LocalSocketBinder.isExcludedInterface(name))
        }

        val allowed = listOf("wlan0", "wlan1", "swlan0", "ap0", "ap_br0", "p2p-wlan0-0", "p2p0", "eth0")
        for (name in allowed) {
            assertFalse("Expected $name NOT to be excluded", LocalSocketBinder.isExcludedInterface(name))
        }
    }

    @Test
    fun lanRankingPrefersSoftApHotspotOverWlan0AndExcludesCellularAndP2p() {
        val candidates = listOf(
            LocalSocketBinder.InterfaceCandidate("rmnet_data0", ipv4("10.145.22.10"), prefixLength = 24),
            LocalSocketBinder.InterfaceCandidate("ccmni0", ipv4("10.12.34.56"), prefixLength = 24),
            LocalSocketBinder.InterfaceCandidate("tun0", ipv4("10.8.0.2"), prefixLength = 24),
            LocalSocketBinder.InterfaceCandidate("dummy0", ipv4("192.168.99.1"), prefixLength = 24),
            LocalSocketBinder.InterfaceCandidate("lo", ipv4("127.0.0.1"), prefixLength = 8, isLoopback = true),
            LocalSocketBinder.InterfaceCandidate("p2p-wlan0-0", ipv4("192.168.49.1"), prefixLength = 24),
            LocalSocketBinder.InterfaceCandidate("wlan0", ipv4("192.168.1.42"), prefixLength = 24),
            LocalSocketBinder.InterfaceCandidate("wlan0_public", ipv4("8.8.8.8"), prefixLength = 24),
            LocalSocketBinder.InterfaceCandidate("eth0", ipv4("172.16.0.10"), prefixLength = 24),
            LocalSocketBinder.InterfaceCandidate("ap0", ipv4("192.168.187.1"), prefixLength = 24),
            LocalSocketBinder.InterfaceCandidate("swlan0", ipv4("192.168.43.1"), prefixLength = 24),
            LocalSocketBinder.InterfaceCandidate("wlan1", ipv4("192.168.50.1"), prefixLength = 24),
            LocalSocketBinder.InterfaceCandidate("swlan1", ipv4("192.168.43.2"), prefixLength = 24, isUp = false)
        )

        val ranked = LocalSocketBinder.rankLanCandidates(candidates)
        assertEquals(listOf("swlan0", "ap0", "wlan1", "wlan0", "eth0"), ranked.map { it.name })
        assertEquals("swlan0", LocalSocketBinder.selectLanCandidate(candidates)?.name)

        // When Client provides a targetHostIp on wlan0's subnet, exact subnet match wins first
        val forHomeWifi = LocalSocketBinder.selectLanCandidate(candidates, targetHostIp = "192.168.1.99")
        assertEquals("wlan0", forHomeWifi?.name)

        // When Client provides a targetHostIp on Redmi ap0's subnet, ap0 wins first
        val forHotspot = LocalSocketBinder.selectLanCandidate(candidates, targetHostIp = "192.168.187.1")
        assertEquals("ap0", forHotspot?.name)
    }

    @Test
    fun p2pSelectionPrefersExpectedGroupInterfaceThenP2pSubnetAndExcludesCellular() {
        val candidates = listOf(
            LocalSocketBinder.InterfaceCandidate("rmnet_data0", ipv4("192.168.49.5"), prefixLength = 24),
            LocalSocketBinder.InterfaceCandidate("wlan0", ipv4("192.168.1.20"), prefixLength = 24),
            LocalSocketBinder.InterfaceCandidate("p2p0", ipv4("192.168.50.1"), prefixLength = 24),
            LocalSocketBinder.InterfaceCandidate("p2p-wlan0-0", ipv4("192.168.49.1"), prefixLength = 24)
        )

        // Default P2P preference: p2p* + 192.168.49.x
        assertEquals("p2p-wlan0-0", LocalSocketBinder.selectP2pCandidate(candidates)?.name)

        // Explicit WifiP2pGroup.interface match takes top priority
        assertEquals("p2p0", LocalSocketBinder.selectP2pCandidate(candidates, expectedIfName = "p2p0")?.name)

        // Cellular rmnet with spoofed 192.168.49.x is still excluded
        val cellularOnly = listOf(
            LocalSocketBinder.InterfaceCandidate("rmnet_data0", ipv4("192.168.49.5"), prefixLength = 24),
            LocalSocketBinder.InterfaceCandidate("tun0", ipv4("192.168.49.2"), prefixLength = 24)
        )
        assertNull(LocalSocketBinder.selectP2pCandidate(cellularOnly))
    }

    @Test
    fun broadcastGatewayAndSubnetCalculationsHandleVariousPrefixes() {
        // /24 Android Hotspot
        val ip24 = ipv4("192.168.187.42")
        assertEquals("192.168.187.255", LocalSocketBinder.computeBroadcastAddress(ip24, 24)?.hostAddress)
        assertEquals("192.168.187.1", LocalSocketBinder.computeSubnetGatewayAddress(ip24, 24)?.hostAddress)
        assertTrue(LocalSocketBinder.isSameSubnet(ip24, ipv4("192.168.187.1"), 24))
        assertFalse(LocalSocketBinder.isSameSubnet(ip24, ipv4("192.168.188.1"), 24))

        // Host phone already at .1 must not return itself as gateway target
        assertNull(LocalSocketBinder.computeSubnetGatewayAddress(ipv4("192.168.43.1"), 24))

        // /16 Corporate or campus Wi-Fi
        val ip16 = ipv4("172.16.12.34")
        assertEquals("172.16.255.255", LocalSocketBinder.computeBroadcastAddress(ip16, 16)?.hostAddress)
        assertEquals("172.16.0.1", LocalSocketBinder.computeSubnetGatewayAddress(ip16, 16)?.hostAddress)
        assertTrue(LocalSocketBinder.isSameSubnet(ip16, ipv4("172.16.99.5"), 16))

        // /20 Subnet
        val ip20 = ipv4("10.0.19.77")
        assertEquals("10.0.31.255", LocalSocketBinder.computeBroadcastAddress(ip20, 20)?.hostAddress)
        assertEquals("10.0.16.1", LocalSocketBinder.computeSubnetGatewayAddress(ip20, 20)?.hostAddress)

        // Invalid prefix lengths
        assertNull(LocalSocketBinder.computeBroadcastAddress(ip24, 0))
        assertNull(LocalSocketBinder.computeBroadcastAddress(ip24, 31))
        assertNull(LocalSocketBinder.computeBroadcastAddress(ip24, 32))
    }

    @Test
    fun openBoundUdpSocketBindsExplicitLocalIpv4AndSupportsEphemeralFallback() {
        val loopback = ipv4("127.0.0.1")
        val resolved = LocalSocketBinder.ResolvedInterface(
            interfaceName = "lo",
            localIpv4 = loopback,
            broadcastIpv4 = null,
            prefixLength = 8,
            network = null
        )

        val sock1 = LocalSocketBinder.openBoundUdpSocket(
            resolved = resolved,
            port = 0,
            soTimeoutMs = 200,
            enableBroadcast = false
        )
        try {
            assertEquals("127.0.0.1", sock1.localAddress.hostAddress)
            assertTrue(sock1.localPort > 0)
            assertEquals(200, sock1.soTimeout)

            // Ephemeral fallback when port is explicitly busy (using allowEphemeralFallback)
            val sock2 = LocalSocketBinder.openBoundUdpSocket(
                resolved = resolved,
                port = 0,
                soTimeoutMs = 250,
                allowEphemeralFallback = true
            )
            try {
                assertEquals("127.0.0.1", sock2.localAddress.hostAddress)
                assertTrue(sock2.localPort > 0)
            } finally {
                sock2.close()
            }
        } finally {
            sock1.close()
        }
    }

    @Test
    fun udpPeerTableSupportsMultiPeerBindingRoamRebindAndZeroAllocLookup() {
        val table = UdpPeerTable()
        val ipA = ipv4("192.168.49.10")
        val ipB = ipv4("192.168.49.11")

        val keyA = table.resolveOrRememberEndpointKey(ipA, 45678, nowMs = 1_000L)
        assertEquals("192.168.49.10:45678", keyA)
        // Second call returns exact same cached String instance (zero-alloc hot path)
        val keyAAgain = table.resolveOrRememberEndpointKey(ipA, 45678, nowMs = 1_020L)
        assertTrue(keyA === keyAAgain)

        assertTrue(table.bindPeer(2, keyA, nowMs = 1_020L))
        assertTrue(table.bindPeer(3, "192.168.49.11:45678", nowMs = 1_030L))
        assertEquals(2, table.peerCount())
        assertEquals(2, table.getPeerIdForEndpoint("192.168.49.10:45678"))
        assertEquals(3, table.getPeerIdForEndpoint("192.168.49.11:45678"))

        // Peer 2 roams to new port -> old endpoint key is cleaned up
        assertTrue(table.bindPeer(2, "192.168.49.10:50001", nowMs = 2_000L))
        assertNull(table.getPeerIdForEndpoint("192.168.49.10:45678"))
        assertEquals(2, table.getPeerIdForEndpoint("192.168.49.10:50001"))
        assertEquals(50001, table.getPeer(2)?.port)

        // Unbind peer 3
        assertNotNull(table.unbindPeer(3))
        assertEquals(1, table.peerCount())
        assertNull(table.getPeer(3))
        assertNull(table.getPeerIdForEndpoint(UdpPeerTable.formatEndpointKey(ipB, 45678)))
    }

    @Test
    fun softApDetectionAndEffectiveBroadcastResolutionHandleSamsungAndXiaomiOems() {
        assertTrue(LocalSocketBinder.isSoftApInterface("swlan0", ipv4("192.168.187.1")))
        assertTrue(LocalSocketBinder.isSoftApInterface("ap0", ipv4("192.168.43.1")))
        assertTrue(LocalSocketBinder.isSoftApInterface("ap_br0", ipv4("192.168.137.1")))
        assertTrue(LocalSocketBinder.isSoftApInterface("wlan1", ipv4("192.168.50.1")))
        assertTrue(LocalSocketBinder.isSoftApInterface("wlan0", ipv4("192.168.43.1")))

        // Client connected on wlan0 to a 192.168.43.x hotspot is NOT a Soft-AP Host
        assertFalse(LocalSocketBinder.isSoftApInterface("wlan0", ipv4("192.168.43.42")))
        assertFalse(LocalSocketBinder.isSoftApInterface("p2p-wlan0-0", ipv4("192.168.43.1")))
        assertFalse(LocalSocketBinder.isSoftApInterface("rmnet_data0", ipv4("192.168.43.1")))

        // Effective broadcast prefers valid explicit broadcast and falls back to computed subnet mask
        val withExplicit = LocalSocketBinder.InterfaceCandidate(
            name = "swlan0",
            address = ipv4("192.168.43.1"),
            broadcast = ipv4("192.168.43.255"),
            prefixLength = 24
        )
        assertEquals("192.168.43.255", LocalSocketBinder.resolveEffectiveBroadcast(withExplicit)?.hostAddress)

        val missingBroadcast = LocalSocketBinder.InterfaceCandidate(
            name = "ap0",
            address = ipv4("192.168.210.1"),
            broadcast = null,
            prefixLength = 24
        )
        assertEquals("192.168.210.255", LocalSocketBinder.resolveEffectiveBroadcast(missingBroadcast)?.hostAddress)
    }

    @Test
    fun connectivityNetworkMatchingRejectsCellularAndVpnAndAcceptsLocalWifi() {
        val localWifiIp = ipv4("192.168.1.42")
        val p2pIp = ipv4("192.168.49.1")

        // Cellular network must NEVER match even if IP/name somehow overlapped
        assertFalse(
            LocalSocketBinder.isMatchingLocalNetwork(
                hasCellularTransport = true,
                hasVpnTransport = false,
                linkInterfaceName = "wlan0",
                linkAddresses = listOf(localWifiIp),
                targetIfName = "wlan0",
                targetLocalIp = localWifiIp
            )
        )

        // VPN network must NEVER match
        assertFalse(
            LocalSocketBinder.isMatchingLocalNetwork(
                hasCellularTransport = false,
                hasVpnTransport = true,
                linkInterfaceName = "wlan0",
                linkAddresses = listOf(localWifiIp),
                targetIfName = "wlan0",
                targetLocalIp = localWifiIp
            )
        )

        // Excluded interface name rejected
        assertFalse(
            LocalSocketBinder.isMatchingLocalNetwork(
                hasCellularTransport = false,
                hasVpnTransport = false,
                linkInterfaceName = "rmnet_data0",
                linkAddresses = listOf(localWifiIp),
                targetIfName = "wlan0",
                targetLocalIp = localWifiIp
            )
        )

        // Matching Wi-Fi network accepted by interface name or IPv4 address
        assertTrue(
            LocalSocketBinder.isMatchingLocalNetwork(
                hasCellularTransport = false,
                hasVpnTransport = false,
                linkInterfaceName = "wlan0",
                linkAddresses = listOf(localWifiIp),
                targetIfName = "wlan0",
                targetLocalIp = localWifiIp
            )
        )
        assertTrue(
            LocalSocketBinder.isMatchingLocalNetwork(
                hasCellularTransport = false,
                hasVpnTransport = false,
                linkInterfaceName = "p2p-wlan0-0",
                linkAddresses = listOf(p2pIp),
                targetIfName = "p2p-wlan0-0",
                targetLocalIp = p2pIp
            )
        )
    }

    @Test
    fun udpPeerTableSnapshotArrayUpdatesOnlyOnMembershipMutationAndTracksLastRx() {
        val table = UdpPeerTable()
        val ipA = ipv4("192.168.49.10")
        assertEquals(0, table.snapshotPeersArray().size)

        assertTrue(table.bindPeer(2, "192.168.49.10:45678", nowMs = 100L))
        val snap1 = table.snapshotPeersArray()
        assertEquals(1, snap1.size)
        assertEquals(2, snap1[0].peerId)
        assertEquals(100L, snap1[0].lastRxMs)

        // Hot-path lookup updates lastRxMs in-place without rebuilding array snapshot
        table.resolveOrRememberEndpointKey(ipA, 45678, nowMs = 250L)
        assertTrue(snap1 === table.snapshotPeersArray())
        assertEquals(250L, table.getPeer(2)?.lastRxMs)

        table.unbindPeer(2)
        assertEquals(0, table.snapshotPeersArray().size)
    }
}
