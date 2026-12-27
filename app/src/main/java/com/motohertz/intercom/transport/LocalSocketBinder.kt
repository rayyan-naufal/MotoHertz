package com.motohertz.intercom.transport

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.util.Log
import com.motohertz.intercom.core.PacketProtocol
import com.motohertz.intercom.core.QrPayloadCodec
import java.io.IOException
import java.net.BindException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CopyOnWriteArraySet

/**
 * Primitive-returning clock SAM interface avoiding `java.lang.Long` boxing on the 20 ms RX hot path.
 */
fun interface MonoClock {
    fun nowMs(): Long
}

internal fun safeLogD(tag: String, msg: String) {
    runCatching { Log.d(tag, msg) }
}

internal fun safeLogW(tag: String, msg: String, throwable: Throwable? = null) {
    runCatching {
        if (throwable != null) Log.w(tag, msg, throwable) else Log.w(tag, msg)
    }
}

internal fun safeLogE(tag: String, msg: String, throwable: Throwable? = null) {
    runCatching {
        if (throwable != null) Log.e(tag, msg, throwable) else Log.e(tag, msg)
    }
}

/**
 * Multi-layer local interface resolver and UDP socket binder preventing 4G/5G cellular
 * routing leaks on Android OEMs (Samsung Galaxy S22 One UI, Xiaomi Redmi Note 12 HyperOS).
 *
 * Strategy:
 * 1. Explicit local IPv4 address binding on the exact `p2p*` or `swlan*`/`ap*`/`wlan*` interface.
 * 2. Per-socket [Network.bindSocket] whenever [ConnectivityManager] exposes a matching non-cellular,
 *    non-VPN [Network] for that interface (both synchronously and via async `onNetworkAvailable`
 *    callbacks) — NEVER calling process-wide `bindProcessToNetwork`, so cellular mobile data stays
 *    available for Maps, navigation, and Internet fallback.
 */
object LocalSocketBinder {

    private const val TAG = "LocalSocketBinder"

    /** VoIP Expedited Forwarding DSCP (46 << 2 = 0xB8) for Wi-Fi WMM AC_VO low-latency queue. */
    const val DSCP_EF_TOS: Int = 0xB8
    const val DEFAULT_SEND_BUFFER_BYTES: Int = 32 * 1024
    const val DEFAULT_RECV_BUFFER_BYTES: Int = 64 * 1024

    private val EXCLUDED_PREFIXES = arrayOf(
        "rmnet",
        "rev_rmnet",
        "r_rmnet",
        "ccmni",
        "tun",
        "tap",
        "ppp",
        "dummy",
        "clat",
        "v4-",
        "sit",
        "ip6tnl",
        "gre",
        "wg",
        "wwan",
        "pdp",
        "seth_lte",
        "radio"
    )

    data class InterfaceCandidate(
        val name: String,
        val address: Inet4Address,
        val broadcast: Inet4Address? = null,
        val prefixLength: Int = 24,
        val isUp: Boolean = true,
        val isLoopback: Boolean = false,
        val isVirtual: Boolean = false
    )

    data class ResolvedInterface(
        val interfaceName: String,
        val localIpv4: Inet4Address,
        val broadcastIpv4: Inet4Address?,
        val prefixLength: Int = 24,
        val network: Network? = null,
        val isSoftAp: Boolean = false
    )

    /**
     * Handle for passive [ConnectivityManager.NetworkCallback] tracking of Wi-Fi / P2P networks.
     * Always [close] when the owning transport or discovery component stops.
     */
    class NetworkTrackerHandle(
        private val connectivityManager: ConnectivityManager?,
        private val callback: ConnectivityManager.NetworkCallback?,
        private val tracked: CopyOnWriteArraySet<Network>
    ) : AutoCloseable {
        val networks: Set<Network> get() = tracked

        override fun close() {
            val cm = connectivityManager
            val cb = callback
            if (cm != null && cb != null) {
                runCatching { cm.unregisterNetworkCallback(cb) }
            }
            tracked.clear()
        }
    }

    // -------------------------------------------------------------------------
    // Pure, JVM-testable interface classification, ranking & subnet math
    // -------------------------------------------------------------------------

    fun isExcludedInterface(name: String): Boolean {
        val lower = name.trim().lowercase(Locale.US)
        if (lower.isEmpty()) return true
        if (lower == "lo" || lower.startsWith("lo0") || lower.startsWith("lo:")) return true
        for (prefix in EXCLUDED_PREFIXES) {
            if (lower.startsWith(prefix)) return true
        }
        return false
    }

    /**
     * Pure predicate verifying a [ConnectivityManager] [Network] is eligible for local LAN/P2P
     * socket binding: strictly rejects cellular and VPN networks, and requires interface name
     * or IPv4 link-address match.
     */
    fun isMatchingLocalNetwork(
        hasCellularTransport: Boolean,
        hasVpnTransport: Boolean,
        linkInterfaceName: String?,
        linkAddresses: Collection<InetAddress>,
        targetIfName: String,
        targetLocalIp: Inet4Address
    ): Boolean {
        if (hasCellularTransport || hasVpnTransport) return false
        if (linkInterfaceName != null && isExcludedInterface(linkInterfaceName)) return false
        val matchesName = linkInterfaceName?.equals(targetIfName, ignoreCase = true) == true
        val matchesIp = linkAddresses.any { it == targetLocalIp }
        return matchesName || matchesIp
    }

    fun isP2pInterfaceName(name: String): Boolean {
        return name.trim().lowercase(Locale.US).startsWith("p2p")
    }

    fun isSoftApInterface(name: String, ipv4: Inet4Address? = null): Boolean {
        val lower = name.trim().lowercase(Locale.US)
        if (isExcludedInterface(lower) || isP2pInterfaceName(lower)) return false
        if (lower.startsWith("swlan") ||
            lower.startsWith("softap") ||
            lower.startsWith("uap") ||
            lower.startsWith("tether") ||
            lower.startsWith("wifi-ap") ||
            lower.startsWith("wlan_ap") ||
            lower == "wlan1" ||
            lower == "wlan2" ||
            isApInterfaceName(lower)
        ) {
            return true
        }
        if (ipv4 != null && isClassicSoftApHostIp(ipv4)) {
            return true
        }
        return false
    }

    private fun isApInterfaceName(lower: String): Boolean {
        if (lower == "ap") return true
        if (!lower.startsWith("ap") || lower.length < 3) return false
        val third = lower[2]
        return third.isDigit() || third == '_' || third == '-'
    }

    private fun isClassicSoftApHostIp(ipv4: Inet4Address): Boolean {
        val b = ipv4.address
        val b0 = b[0].toInt() and 0xFF
        val b1 = b[1].toInt() and 0xFF
        val b2 = b[2].toInt() and 0xFF
        val b3 = b[3].toInt() and 0xFF
        return b0 == 192 && b1 == 168 && (b2 == 43 || b2 == 137) && b3 == 1
    }

    fun isPrivateIpv4(address: Inet4Address): Boolean {
        val b = address.address
        val b0 = b[0].toInt() and 0xFF
        val b1 = b[1].toInt() and 0xFF
        return when {
            b0 == 10 -> true
            b0 == 172 && b1 in 16..31 -> true
            b0 == 192 && b1 == 168 -> true
            else -> false
        }
    }

    fun isP2pSubnet(address: Inet4Address): Boolean {
        val b = address.address
        return (b[0].toInt() and 0xFF) == 192 &&
            (b[1].toInt() and 0xFF) == 168 &&
            (b[2].toInt() and 0xFF) == 49
    }

    fun isHotspotDefaultSubnet(address: Inet4Address): Boolean {
        val b = address.address
        return (b[0].toInt() and 0xFF) == 192 &&
            (b[1].toInt() and 0xFF) == 168 &&
            (b[2].toInt() and 0xFF) == 43
    }

    /**
     * Computes the directed IPv4 subnet broadcast address (e.g. `192.168.43.42/24` -> `192.168.43.255`).
     */
    fun computeBroadcastAddress(localIpv4: Inet4Address, prefixLength: Int): Inet4Address? {
        if (prefixLength !in 1..30) return null
        val ipInt = ipv4ToInt(localIpv4)
        val mask = (-1) shl (32 - prefixLength)
        val broadcastInt = ipInt or mask.inv()
        return intToInet4Address(broadcastInt)
    }

    /**
     * Returns the candidate's explicit broadcast IPv4 if valid, else derives it from [InterfaceCandidate.prefixLength].
     */
    fun resolveEffectiveBroadcast(candidate: InterfaceCandidate): Inet4Address? {
        val explicit = candidate.broadcast
        if (explicit != null && !explicit.isAnyLocalAddress && !explicit.isLoopbackAddress) {
            return explicit
        }
        return computeBroadcastAddress(candidate.address, candidate.prefixLength)
    }

    /**
     * Computes the `.1` gateway host IP of the candidate's subnet (e.g. `192.168.187.42/24` -> `192.168.187.1`).
     * Returns `null` if [localIpv4] is already the `.1` address (so a Hotspot Host does not probe itself).
     */
    fun computeSubnetGatewayAddress(localIpv4: Inet4Address, prefixLength: Int): Inet4Address? {
        if (prefixLength !in 1..30) return null
        val ipInt = ipv4ToInt(localIpv4)
        val mask = (-1) shl (32 - prefixLength)
        val gatewayInt = (ipInt and mask) or 1
        if (gatewayInt == ipInt) return null
        return intToInet4Address(gatewayInt)
    }

    fun isSameSubnet(a: Inet4Address, b: Inet4Address, prefixLength: Int): Boolean {
        if (prefixLength !in 1..32) return false
        val mask = if (prefixLength == 32) -1 else (-1) shl (32 - prefixLength)
        return (ipv4ToInt(a) and mask) == (ipv4ToInt(b) and mask)
    }

    /**
     * Ranks LAN/Hotspot IPv4 candidates:
     * - Explicitly excludes loopback, virtual, down, cellular (`rmnet*`, `ccmni*`), VPN (`tun*`),
     *   dummy, P2P (`p2p*`), and non-private IPv4 addresses.
     * - If [targetHostIp] is supplied, prefers an interface in the exact same subnet first.
     * - Otherwise ranks Soft-AP Hotspot interfaces (`swlan*` -> `ap*` -> `wlan1`/`wlan2` -> `192.168.43.1`)
     *   strictly ahead of standard Wi-Fi STA (`wlan0`) and Ethernet (`eth*`).
     */
    fun rankLanCandidates(
        candidates: List<InterfaceCandidate>,
        targetHostIp: String? = null
    ): List<InterfaceCandidate> {
        val targetAddr = parseIpv4OrNull(targetHostIp)
        return candidates
            .asSequence()
            .filter { c ->
                c.isUp &&
                    !c.isLoopback &&
                    !c.isVirtual &&
                    !isExcludedInterface(c.name) &&
                    !isP2pInterfaceName(c.name) &&
                    isPrivateIpv4(c.address)
            }
            .sortedWith(
                compareBy<InterfaceCandidate>(
                    { candidate ->
                        if (targetAddr != null && isSameSubnet(candidate.address, targetAddr, candidate.prefixLength)) {
                            0
                        } else {
                            1
                        }
                    },
                    { candidate -> lanInterfaceTier(candidate) },
                    { candidate -> if (isHotspotDefaultSubnet(candidate.address)) 0 else 1 },
                    { candidate -> candidate.name.lowercase(Locale.US) }
                )
            )
            .toList()
    }

    fun selectLanCandidate(
        candidates: List<InterfaceCandidate>,
        targetHostIp: String? = null
    ): InterfaceCandidate? = rankLanCandidates(candidates, targetHostIp).firstOrNull()

    /**
     * Selects the best Wi-Fi Direct (`p2p*` / `192.168.49.x`) interface candidate.
     * Explicitly excludes cellular, VPN, loopback, and dummy interfaces.
     */
    fun selectP2pCandidate(
        candidates: List<InterfaceCandidate>,
        expectedIfName: String? = null
    ): InterfaceCandidate? {
        val expected = expectedIfName?.trim().orEmpty()
        return candidates
            .asSequence()
            .filter { c ->
                c.isUp &&
                    !c.isLoopback &&
                    !c.isVirtual &&
                    !isExcludedInterface(c.name) &&
                    isPrivateIpv4(c.address)
            }
            .mapNotNull { c ->
                val rank = when {
                    expected.isNotEmpty() && c.name.equals(expected, ignoreCase = true) -> 0
                    isP2pInterfaceName(c.name) && isP2pSubnet(c.address) -> 1
                    isP2pInterfaceName(c.name) -> 2
                    isP2pSubnet(c.address) -> 3
                    else -> return@mapNotNull null
                }
                rank to c
            }
            .sortedWith(
                compareBy<Pair<Int, InterfaceCandidate>>(
                    { it.first },
                    { it.second.name.lowercase(Locale.US) }
                )
            )
            .firstOrNull()
            ?.second
    }

    private fun lanInterfaceTier(candidate: InterfaceCandidate): Int {
        val lower = candidate.name.trim().lowercase(Locale.US)
        return when {
            lower.startsWith("swlan") -> 10
            isApInterfaceName(lower) || lower.startsWith("softap") || lower.startsWith("uap") -> 11
            lower == "wlan1" || lower == "wlan2" || lower.startsWith("wlan_ap") -> 12
            isSoftApInterface(lower, candidate.address) -> 13
            lower == "wlan0" -> 20
            lower.startsWith("wlan") -> 21
            lower.startsWith("eth") || lower.startsWith("en") -> 30
            else -> 40
        }
    }

    internal fun parseIpv4OrNull(ip: String?): Inet4Address? {
        if (ip.isNullOrBlank() || !QrPayloadCodec.isValidIpv4(ip)) return null
        val parts = ip.trim().split('.')
        val bytes = ByteArray(4) { idx -> parts[idx].toInt().toByte() }
        return runCatching { InetAddress.getByAddress(bytes) as? Inet4Address }.getOrNull()
    }

    private fun ipv4ToInt(addr: Inet4Address): Int {
        val b = addr.address
        return ((b[0].toInt() and 0xFF) shl 24) or
            ((b[1].toInt() and 0xFF) shl 16) or
            ((b[2].toInt() and 0xFF) shl 8) or
            (b[3].toInt() and 0xFF)
    }

    private fun intToInet4Address(value: Int): Inet4Address? {
        val bytes = byteArrayOf(
            ((value ushr 24) and 0xFF).toByte(),
            ((value ushr 16) and 0xFF).toByte(),
            ((value ushr 8) and 0xFF).toByte(),
            (value and 0xFF).toByte()
        )
        return runCatching { InetAddress.getByAddress(bytes) as? Inet4Address }.getOrNull()
    }

    // -------------------------------------------------------------------------
    // Live Android interface enumeration, Network tracking & bound UDP socket
    // -------------------------------------------------------------------------

    fun enumerateSystemCandidates(): List<InterfaceCandidate> {
        val result = mutableListOf<InterfaceCandidate>()
        runCatching {
            val ifaces = NetworkInterface.getNetworkInterfaces() ?: return emptyList()
            while (ifaces.hasMoreElements()) {
                val nif = ifaces.nextElement()
                val up = runCatching { nif.isUp }.getOrDefault(false)
                val loopback = runCatching { nif.isLoopback }.getOrDefault(true)
                val virtual = runCatching { nif.isVirtual }.getOrDefault(false)
                for (ia in nif.interfaceAddresses) {
                    val addr = ia.address as? Inet4Address ?: continue
                    val bcast = ia.broadcast as? Inet4Address
                    val prefix = ia.networkPrefixLength.toInt().coerceIn(0, 32)
                    result.add(
                        InterfaceCandidate(
                            name = nif.name.orEmpty(),
                            address = addr,
                            broadcast = bcast,
                            prefixLength = if (prefix in 1..30) prefix else 24,
                            isUp = up,
                            isLoopback = loopback,
                            isVirtual = virtual
                        )
                    )
                }
            }
        }.onFailure {
            safeLogW(TAG, "Failed to enumerate network interfaces: ${it.message}")
        }
        return result
    }

    /** Fast 0 ms precondition check for LAN/Hotspot availability without requiring Android Context. */
    fun hasLocalLanInterface(): Boolean {
        return rankLanCandidates(enumerateSystemCandidates()).isNotEmpty()
    }

    /**
     * Registers a passive [ConnectivityManager.NetworkCallback] tracking active Wi-Fi and local-only
     * Wi-Fi/P2P networks without ever calling `bindProcessToNetwork`.
     *
     * Supply [onNetworkAvailable] so transports can immediately apply [Network.bindSocket] to
     * already-open sockets when the Wi-Fi [Network] arrives asynchronously on Android 12–15
     * (even while 4G/5G cellular is the active default network).
     */
    fun registerLocalWifiNetworkTracker(
        context: Context,
        onNetworkAvailable: ((Network) -> Unit)? = null
    ): NetworkTrackerHandle {
        val tracked = CopyOnWriteArraySet<Network>()
        val cm = runCatching {
            context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        }.getOrNull() ?: return NetworkTrackerHandle(null, null, tracked)

        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()

        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                tracked.add(network)
                onNetworkAvailable?.let { cb ->
                    runCatching { cb(network) }
                        .onFailure { safeLogW(TAG, "onNetworkAvailable handler failed: ${it.message}") }
                }
            }

            override fun onLost(network: Network) {
                tracked.remove(network)
            }
        }

        return runCatching {
            cm.registerNetworkCallback(request, callback)
            NetworkTrackerHandle(cm, callback, tracked)
        }.onFailure {
            safeLogW(TAG, "registerNetworkCallback unavailable: ${it.message}")
        }.getOrElse {
            NetworkTrackerHandle(null, null, tracked)
        }
    }

    fun resolveP2pInterface(
        context: Context,
        expectedIfName: String? = null,
        knownNetworks: Collection<Network> = emptyList()
    ): ResolvedInterface? {
        val candidate = selectP2pCandidate(enumerateSystemCandidates(), expectedIfName) ?: return null
        val cm = context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        val matchingNetwork = cm?.let {
            findMatchingConnectivityNetwork(it, knownNetworks, candidate.name, candidate.address)
        }
        return ResolvedInterface(
            interfaceName = candidate.name,
            localIpv4 = candidate.address,
            broadcastIpv4 = resolveEffectiveBroadcast(candidate),
            prefixLength = candidate.prefixLength,
            network = matchingNetwork,
            isSoftAp = false
        )
    }

    fun resolveLanInterface(
        context: Context,
        targetHostIp: String? = null,
        knownNetworks: Collection<Network> = emptyList()
    ): ResolvedInterface? {
        val candidate = selectLanCandidate(enumerateSystemCandidates(), targetHostIp) ?: return null
        val cm = context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        val matchingNetwork = cm?.let {
            findMatchingConnectivityNetwork(it, knownNetworks, candidate.name, candidate.address)
        }
        return ResolvedInterface(
            interfaceName = candidate.name,
            localIpv4 = candidate.address,
            broadcastIpv4 = resolveEffectiveBroadcast(candidate),
            prefixLength = candidate.prefixLength,
            network = matchingNetwork,
            isSoftAp = isSoftApInterface(candidate.name, candidate.address)
        )
    }

    fun resolveAllLanInterfaces(
        context: Context,
        knownNetworks: Collection<Network> = emptyList()
    ): List<ResolvedInterface> {
        val candidates = rankLanCandidates(enumerateSystemCandidates())
        if (candidates.isEmpty()) return emptyList()
        val cm = context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        return candidates.map { candidate ->
            val matchingNetwork = cm?.let {
                findMatchingConnectivityNetwork(it, knownNetworks, candidate.name, candidate.address)
            }
            ResolvedInterface(
                interfaceName = candidate.name,
                localIpv4 = candidate.address,
                broadcastIpv4 = resolveEffectiveBroadcast(candidate),
                prefixLength = candidate.prefixLength,
                network = matchingNetwork,
                isSoftAp = isSoftApInterface(candidate.name, candidate.address)
            )
        }
    }

    fun findMatchingConnectivityNetwork(
        cm: ConnectivityManager,
        trackedNetworks: Collection<Network>,
        ifName: String,
        localIp: Inet4Address
    ): Network? {
        val candidates = LinkedHashSet<Network>(trackedNetworks)
        runCatching { cm.activeNetwork?.let { candidates.add(it) } }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            @Suppress("DEPRECATION")
            runCatching { candidates.addAll(cm.allNetworks) }
        }
        for (net in candidates) {
            if (networkMatchesLocalInterface(cm, net, ifName, localIp)) {
                return net
            }
        }
        return null
    }

    /**
     * Checks whether [network] belongs to the local Wi-Fi/P2P interface [ifName]/[localIp]
     * while strictly rejecting cellular (`TRANSPORT_CELLULAR`) and VPN (`TRANSPORT_VPN`) networks.
     */
    fun networkMatchesLocalInterface(
        cm: ConnectivityManager,
        network: Network,
        ifName: String,
        localIp: Inet4Address
    ): Boolean {
        val caps = runCatching { cm.getNetworkCapabilities(network) }.getOrNull()
        val hasCellular = caps?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true
        val hasVpn = caps?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
        val lp = runCatching { cm.getLinkProperties(network) }.getOrNull() ?: return false
        val addrs = lp.linkAddresses.map { it.address }
        return isMatchingLocalNetwork(
            hasCellularTransport = hasCellular,
            hasVpnTransport = hasVpn,
            linkInterfaceName = lp.interfaceName,
            linkAddresses = addrs,
            targetIfName = ifName,
            targetLocalIp = localIp
        )
    }

    /**
     * Retroactively binds an already-open [socket] to [network] if [network] matches [resolved]
     * and is neither cellular nor VPN. Resolves the API 31+ async `NetworkCallback` startup race.
     */
    fun bindSocketIfNetworkMatches(
        context: Context,
        network: Network,
        resolved: ResolvedInterface,
        socket: DatagramSocket?
    ): Boolean {
        if (socket == null || socket.isClosed) return false
        val cm = runCatching {
            context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        }.getOrNull() ?: return false
        if (!networkMatchesLocalInterface(cm, network, resolved.interfaceName, resolved.localIpv4)) {
            return false
        }
        return runCatching {
            network.bindSocket(socket)
            true
        }.onFailure {
            safeLogW(TAG, "Async network.bindSocket failed on ${resolved.interfaceName}: ${it.message}")
        }.getOrDefault(false)
    }

    /**
     * Opens a UDP [DatagramSocket] pinned explicitly to [resolved]'s local IPv4 address AND
     * matching [Network] (when present). Never modifies process-wide default network routing.
     */
    @Throws(IOException::class)
    fun openBoundUdpSocket(
        resolved: ResolvedInterface,
        port: Int,
        soTimeoutMs: Int = 500,
        enableBroadcast: Boolean = false,
        allowEphemeralFallback: Boolean = false,
        dscpVoip: Boolean = true
    ): DatagramSocket {
        val sock = DatagramSocket(null).apply {
            reuseAddress = true
            broadcast = enableBroadcast
            soTimeout = soTimeoutMs
            if (dscpVoip) {
                runCatching { trafficClass = DSCP_EF_TOS }
            }
            runCatching {
                sendBufferSize = DEFAULT_SEND_BUFFER_BYTES
                receiveBufferSize = DEFAULT_RECV_BUFFER_BYTES
            }
        }
        try {
            // Layer 1: Explicit local IPv4 bind routes via netd local/tether tables even when
            // ConnectivityManager does not expose a Network object (e.g. p2p-wlan0-0 or swlan0).
            try {
                sock.bind(InetSocketAddress(resolved.localIpv4, port))
            } catch (bindEx: BindException) {
                if (allowEphemeralFallback && port != 0) {
                    sock.bind(InetSocketAddress(resolved.localIpv4, 0))
                } else {
                    throw bindEx
                }
            }

            // Layer 2: Per-socket Network.bindSocket pins netd fwmark strictly to the local Wi-Fi/P2P
            // network so active 4G/5G cellular never hijacks local UDP packets.
            resolved.network?.let { net ->
                runCatching { net.bindSocket(sock) }
                    .onFailure {
                        safeLogW(TAG, "network.bindSocket failed on ${resolved.interfaceName}: ${it.message}")
                    }
            }
            return sock
        } catch (t: Throwable) {
            runCatching { sock.close() }
            throw t
        }
    }

    /**
     * Opens a UDP broadcast listener socket bound to wildcard `0.0.0.0:port` (or `127.0.0.1:port`
     * for loopback tests) so Linux/Android kernels deliver incoming directed (`192.168.x.255`)
     * and limited (`255.255.255.255`) broadcast probes on shared Wi-Fi networks, while pinning
     * [Network.bindSocket] when available.
     */
    @Throws(IOException::class)
    fun openBroadcastListenerUdpSocket(
        resolved: ResolvedInterface,
        port: Int,
        soTimeoutMs: Int = 500
    ): DatagramSocket {
        val sock = DatagramSocket(null).apply {
            reuseAddress = true
            broadcast = true
            soTimeout = soTimeoutMs
        }
        try {
            if (resolved.localIpv4.isLoopbackAddress) {
                sock.bind(InetSocketAddress(resolved.localIpv4, port))
            } else {
                sock.bind(InetSocketAddress(port))
            }
            resolved.network?.let { net ->
                runCatching { net.bindSocket(sock) }
                    .onFailure {
                        safeLogW(TAG, "Broadcast listener network.bindSocket failed on ${resolved.interfaceName}: ${it.message}")
                    }
            }
            return sock
        } catch (t: Throwable) {
            runCatching { sock.close() }
            throw t
        }
    }
}

/**
 * Bound multi-peer UDP endpoint entry shared by [WifiDirectTransport] and [LanUdpTransport].
 */
data class UdpPeerEntry(
    val peerId: Int,
    val address: InetAddress,
    val port: Int,
    @Volatile var lastRxMs: Long = 0L
) {
    val socketAddress: InetSocketAddress = InetSocketAddress(address, port)
    val endpointKey: String = UdpPeerTable.formatEndpointKey(address, port)
}

/**
 * Thread-safe 2–6 rider UDP peer routing table with:
 * - Zero-allocation RX endpoint lookup cache (no string formatting, no map lookup on hot path).
 * - Copy-on-write `@Volatile Array<UdpPeerEntry>` snapshot for zero-allocation index iteration on TX.
 */
class UdpPeerTable {

    private class CachedEndpoint(
        val address: InetAddress,
        val port: Int,
        val endpointKey: String,
        val socketAddress: InetSocketAddress,
        @Volatile var boundEntry: UdpPeerEntry? = null
    )

    private val snapshotLock = Any()
    val peersById: ConcurrentHashMap<Int, UdpPeerEntry> = ConcurrentHashMap()
    private val peerIdByEndpointKey: ConcurrentHashMap<String, Int> = ConcurrentHashMap()
    private val endpointByKey: ConcurrentHashMap<String, InetSocketAddress> = ConcurrentHashMap()
    private val rxEndpointCache: CopyOnWriteArrayList<CachedEndpoint> = CopyOnWriteArrayList()

    @Volatile
    private var peersSnapshot: Array<UdpPeerEntry> = emptyArray()

    /**
     * Zero-allocation endpoint key lookup for already-seen peers on the RX hot path.
     * Allocates only once when a brand-new `(address, port)` is first observed.
     */
    fun resolveOrRememberEndpointKey(address: InetAddress, port: Int, nowMs: Long = 0L): String {
        val cache = rxEndpointCache
        var i = 0
        val n = cache.size
        while (i < n) {
            val item = cache[i++]
            if (item.port == port && item.address == address) {
                if (nowMs > 0L) {
                    item.boundEntry?.lastRxMs = nowMs
                }
                return item.endpointKey
            }
        }
        val key = formatEndpointKey(address, port)
        val sockAddr = InetSocketAddress(address, port)
        endpointByKey[key] = sockAddr
        val boundPeer = peerIdByEndpointKey[key]?.let { peersById[it] }
        if (boundPeer != null && nowMs > 0L) {
            boundPeer.lastRxMs = nowMs
        }
        if (cache.size >= MAX_RX_ENDPOINT_CACHE) {
            runCatching { cache.removeAt(0) }
        }
        cache.add(CachedEndpoint(address, port, key, sockAddr, boundPeer))
        return key
    }

    fun bindPeer(peerId: Int, endpointKey: String, nowMs: Long = 0L): Boolean {
        val sockAddr = resolveEndpointAddress(endpointKey) ?: return false
        val addr = sockAddr.address ?: return false
        val normalizedKey = formatEndpointKey(addr, sockAddr.port)

        synchronized(snapshotLock) {
            // Remove any previous mapping for this peerId
            val previous = peersById.remove(peerId)
            if (previous != null) {
                peerIdByEndpointKey.remove(previous.endpointKey, peerId)
                updateCachedBoundEntry(previous.address, previous.port, null)
            }

            // Remove any stale peerId pointing at the exact same endpointKey (re-join / roam)
            val priorPeerAtEndpoint = peerIdByEndpointKey.put(normalizedKey, peerId)
            if (priorPeerAtEndpoint != null && priorPeerAtEndpoint != peerId) {
                peersById.remove(priorPeerAtEndpoint)
            }

            val entry = UdpPeerEntry(
                peerId = peerId,
                address = addr,
                port = sockAddr.port,
                lastRxMs = nowMs
            )
            peersById[peerId] = entry
            endpointByKey[normalizedKey] = entry.socketAddress
            ensureCachedWithBoundEntry(addr, sockAddr.port, normalizedKey, entry.socketAddress, entry)
            rebuildSnapshotLocked()
        }
        return true
    }

    fun unbindPeer(peerId: Int): UdpPeerEntry? {
        synchronized(snapshotLock) {
            val removed = peersById.remove(peerId) ?: return null
            peerIdByEndpointKey.remove(removed.endpointKey, peerId)
            updateCachedBoundEntry(removed.address, removed.port, null)
            rebuildSnapshotLocked()
            return removed
        }
    }

    fun getPeer(peerId: Int): UdpPeerEntry? = peersById[peerId]

    fun getPeerIdForEndpoint(endpointKey: String): Int? = peerIdByEndpointKey[endpointKey]

    fun resolveEndpointAddress(endpointKey: String): InetSocketAddress? {
        endpointByKey[endpointKey]?.let { return it }
        val parsed = parseEndpointKey(endpointKey) ?: return null
        endpointByKey[endpointKey] = parsed
        return parsed
    }

    fun peerCount(): Int = peersSnapshot.size

    /** Zero-allocation array snapshot for indexed TX fan-out loops. */
    fun snapshotPeersArray(): Array<UdpPeerEntry> = peersSnapshot

    fun snapshotPeers(): Collection<UdpPeerEntry> = peersById.values

    fun clear() {
        synchronized(snapshotLock) {
            peersById.clear()
            peerIdByEndpointKey.clear()
            endpointByKey.clear()
            rxEndpointCache.clear()
            peersSnapshot = emptyArray()
        }
    }

    private fun rebuildSnapshotLocked() {
        peersSnapshot = peersById.values.toTypedArray()
    }

    private fun updateCachedBoundEntry(address: InetAddress, port: Int, entry: UdpPeerEntry?) {
        val cache = rxEndpointCache
        for (i in 0 until cache.size) {
            val item = cache[i]
            if (item.port == port && item.address == address) {
                item.boundEntry = entry
                return
            }
        }
    }

    private fun ensureCachedWithBoundEntry(
        address: InetAddress,
        port: Int,
        key: String,
        socketAddress: InetSocketAddress,
        entry: UdpPeerEntry
    ) {
        val cache = rxEndpointCache
        for (i in 0 until cache.size) {
            val item = cache[i]
            if (item.port == port && item.address == address) {
                item.boundEntry = entry
                return
            }
        }
        if (cache.size >= MAX_RX_ENDPOINT_CACHE) {
            runCatching { cache.removeAt(0) }
        }
        cache.add(CachedEndpoint(address, port, key, socketAddress, entry))
    }

    companion object {
        private const val MAX_RX_ENDPOINT_CACHE = 32

        fun formatEndpointKey(address: InetAddress, port: Int): String {
            return "${address.hostAddress}:$port"
        }

        fun parseEndpointKey(endpointKey: String): InetSocketAddress? {
            val trimmed = endpointKey.trim()
            val colonIdx = trimmed.lastIndexOf(':')
            if (colonIdx <= 0 || colonIdx >= trimmed.length - 1) return null
            val host = trimmed.substring(0, colonIdx).removePrefix("[").removeSuffix("]")
            val port = trimmed.substring(colonIdx + 1).toIntOrNull() ?: return null
            if (port !in 1..65535) return null
            return runCatching {
                val addr = LocalSocketBinder.parseIpv4OrNull(host) ?: InetAddress.getByName(host)
                InetSocketAddress(addr, port)
            }.getOrNull()
        }
    }
}

/**
 * Zero-allocation UDP packet sender reusing per-thread TX scratch buffers and [DatagramPacket]s.
 */
internal class ZeroAllocUdpSender {

    private val txBufLocal = ThreadLocal.withInitial { ByteArray(PacketProtocol.MAX_PACKET_SIZE) }
    private val txPacketLocal = ThreadLocal.withInitial { DatagramPacket(ByteArray(0), 0) }

    fun sendPacket(
        sock: DatagramSocket,
        address: InetAddress,
        port: Int,
        packet: PacketProtocol.Packet,
        onIoError: ((IOException) -> Unit)? = null
    ): Boolean {
        if (sock.isClosed) return false
        val buf = txBufLocal.get() ?: return false
        val encodedLen = runCatching { PacketProtocol.encodeInto(packet, buf, 0) }.getOrNull() ?: return false
        return sendRaw(sock, address, port, buf, 0, encodedLen, onIoError)
    }

    fun sendRaw(
        sock: DatagramSocket,
        address: InetAddress,
        port: Int,
        data: ByteArray,
        offset: Int,
        length: Int,
        onIoError: ((IOException) -> Unit)? = null
    ): Boolean {
        if (sock.isClosed || offset < 0 || length <= 0 || offset + length > data.size) return false
        val dp = txPacketLocal.get() ?: return false
        dp.setData(data, offset, length)
        dp.address = address
        dp.port = port
        return try {
            sock.send(dp)
            true
        } catch (ioe: IOException) {
            onIoError?.invoke(ioe)
            false
        } catch (_: Throwable) {
            false
        }
    }

    fun broadcastPacket(
        sock: DatagramSocket,
        peers: Array<UdpPeerEntry>,
        packet: PacketProtocol.Packet,
        excludePeerId: Int? = null,
        fallbackEndpoint: InetSocketAddress? = null,
        onIoError: ((IOException) -> Unit)? = null
    ): Boolean {
        if (sock.isClosed) return false
        val buf = txBufLocal.get() ?: return false
        val encodedLen = runCatching { PacketProtocol.encodeInto(packet, buf, 0) }.getOrNull() ?: return false
        return broadcastRaw(sock, peers, buf, 0, encodedLen, excludePeerId, fallbackEndpoint, onIoError)
    }

    fun broadcastRaw(
        sock: DatagramSocket,
        peers: Array<UdpPeerEntry>,
        data: ByteArray,
        offset: Int,
        length: Int,
        excludePeerId: Int? = null,
        fallbackEndpoint: InetSocketAddress? = null,
        onIoError: ((IOException) -> Unit)? = null
    ): Boolean {
        if (sock.isClosed || offset < 0 || length <= 0 || offset + length > data.size) return false
        val count = peers.size
        if (count == 0) {
            if (excludePeerId == null && fallbackEndpoint != null) {
                val addr = fallbackEndpoint.address ?: return false
                return sendRaw(sock, addr, fallbackEndpoint.port, data, offset, length, onIoError)
            }
            return false
        }
        val hasExclude = excludePeerId != null
        val excludeId = excludePeerId ?: Int.MIN_VALUE
        var sentAny = false
        var i = 0
        while (i < count) {
            val peer = peers[i++]
            if (hasExclude && peer.peerId == excludeId) continue
            if (sendRaw(sock, peer.address, peer.port, data, offset, length, onIoError)) {
                sentAny = true
            }
        }
        return sentAny
    }
}
