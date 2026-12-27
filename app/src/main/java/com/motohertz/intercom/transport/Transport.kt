package com.motohertz.intercom.transport

import android.net.Network
import androidx.compose.runtime.Immutable
import com.motohertz.intercom.core.PacketProtocol
import com.motohertz.intercom.core.QrPayloadCodec
import com.motohertz.intercom.domain.DiagnosticEvent
import java.net.URI

enum class TransportId(val code: Byte, val label: String) {
    LAN_UDP(PacketProtocol.TRANSPORT_CODE_LAN, "LAN / Hotspot"),
    WIFI_DIRECT(PacketProtocol.TRANSPORT_CODE_WIFI_DIRECT, "Wi-Fi Direct"),
    BLUETOOTH_RFCOMM(PacketProtocol.TRANSPORT_CODE_BLUETOOTH, "Bluetooth"),
    INTERNET_RELAY(PacketProtocol.TRANSPORT_CODE_INTERNET, "Internet Relay"),

    @Deprecated(
        message = "v0.2.0 compat - remove in Phase 2/3; use LAN_UDP",
        replaceWith = ReplaceWith("LAN_UDP")
    )
    DIRECT_UDP_IP(PacketProtocol.TRANSPORT_CODE_LAN, "Direct UDP IP");

    companion object {
        fun fromCode(code: Byte): TransportId? = when (code) {
            PacketProtocol.TRANSPORT_CODE_LAN -> LAN_UDP
            PacketProtocol.TRANSPORT_CODE_WIFI_DIRECT -> WIFI_DIRECT
            PacketProtocol.TRANSPORT_CODE_BLUETOOTH -> BLUETOOTH_RFCOMM
            PacketProtocol.TRANSPORT_CODE_INTERNET -> INTERNET_RELAY
            else -> null
        }
    }
}

enum class TransportRole(val label: String) {
    HOST("Host"),
    CLIENT("Client")
}

enum class TransportPreset(val label: String) {
    AUTO_SMART("Auto (LAN → Wi-Fi Direct → BT)"),
    AUTO_WITH_INTERNET("Auto + Internet Fallback"),
    AUTO_WIFI_DIRECT_FIRST("Wi-Fi Direct First"),
    LAN_HOTSPOT_ONLY("LAN / Hotspot Only"),
    WIFI_DIRECT_ONLY("Wi-Fi Direct Only"),
    BLUETOOTH_ONLY("Bluetooth Only"),
    INTERNET_ONLY("Internet Relay Only"),

    @Deprecated(
        message = "v0.2.0 compat - remove in Phase 2/3; use AUTO_WIFI_DIRECT_FIRST",
        replaceWith = ReplaceWith("AUTO_WIFI_DIRECT_FIRST")
    )
    AUTO_WIFI_FIRST("Auto (Wi-Fi Direct -> BT)"),

    @Deprecated(
        message = "v0.2.0 compat - remove in Phase 2/3; use AUTO_SMART",
        replaceWith = ReplaceWith("AUTO_SMART")
    )
    AUTO_BT_FIRST("Auto (BT -> Wi-Fi Direct)");

    fun orderedTransports(): List<TransportId> = when (this) {
        AUTO_SMART -> listOf(
            TransportId.LAN_UDP,
            TransportId.WIFI_DIRECT,
            TransportId.BLUETOOTH_RFCOMM
        )

        AUTO_WITH_INTERNET -> listOf(
            TransportId.LAN_UDP,
            TransportId.WIFI_DIRECT,
            TransportId.BLUETOOTH_RFCOMM,
            TransportId.INTERNET_RELAY
        )

        AUTO_WIFI_DIRECT_FIRST -> listOf(
            TransportId.WIFI_DIRECT,
            TransportId.LAN_UDP,
            TransportId.BLUETOOTH_RFCOMM
        )

        LAN_HOTSPOT_ONLY -> listOf(TransportId.LAN_UDP)
        WIFI_DIRECT_ONLY -> listOf(TransportId.WIFI_DIRECT)
        BLUETOOTH_ONLY -> listOf(TransportId.BLUETOOTH_RFCOMM)
        INTERNET_ONLY -> listOf(TransportId.INTERNET_RELAY)

        @Suppress("DEPRECATION")
        AUTO_WIFI_FIRST -> listOf(TransportId.WIFI_DIRECT, TransportId.BLUETOOTH_RFCOMM)

        @Suppress("DEPRECATION")
        AUTO_BT_FIRST -> listOf(TransportId.BLUETOOTH_RFCOMM, TransportId.WIFI_DIRECT)
    }

    companion object {
        val userSelectablePresets: List<TransportPreset> = listOf(
            AUTO_SMART,
            AUTO_WITH_INTERNET,
            AUTO_WIFI_DIRECT_FIRST,
            LAN_HOTSPOT_ONLY,
            WIFI_DIRECT_ONLY,
            BLUETOOTH_ONLY,
            INTERNET_ONLY
        )
    }
}

enum class TransportState(val label: String) {
    STOPPED("Stopped"),
    STARTING("Starting"),
    SEARCHING("Searching"),
    CONNECTING("Connecting"),
    CONNECTED("Connected"),
    UNCONFIGURED("Not Configured"),
    ERROR("Error")
}

/**
 * Hint-guided join credentials collected from QR scan, Nearby Room Radar, or Quick Reconnect.
 */
@Immutable
data class TransportHints(
    val roomName: String = "",
    val hostName: String = "",
    val p2pSsid: String = "",
    val p2pPassphrase: String = "",
    val lanHostIp: String = "",
    val lanPort: Int = QrPayloadCodec.DEFAULT_LAN_PORT,
    val btMacAddress: String = "",
    val internetRoomCode: String = "",
    val internetRelayUrl: String = ""
)

/**
 * Live connection parameters published by active Host transports so the UI can assemble a
 * compact `motohertz://v2?...` QR code dynamically as P2P/LAN/BT endpoints come online.
 */
@Immutable
data class QrConnectionInfo(
    val transportId: TransportId,
    val p2pSsid: String = "",
    val p2pPassphrase: String = "",
    val lanIp: String = "",
    val lanPort: Int = QrPayloadCodec.DEFAULT_LAN_PORT,
    val btAddress: String = "",
    val internetRoomCode: String = "",
    val internetRelayUrl: String = ""
)

data class TransportStartConfig(
    val role: TransportRole,
    val pin: String,
    val localPeerId: Int = PacketProtocol.SENDER_UNASSIGNED,
    val hints: TransportHints = TransportHints()
)

interface TransportListener {
    fun onTransportStateChanged(id: TransportId, state: TransportState, detail: String = "")
    fun onPacketReceived(id: TransportId, packet: PacketProtocol.Packet)
}

/**
 * v2 multi-peer transport listener supporting endpoint attribution, zero-GC raw RX frames,
 * structured diagnostics, and dynamic Host QR connection info publishing.
 */
interface IntercomTransportListener : TransportListener {
    fun onPacketReceivedFromPeer(
        id: TransportId,
        endpointKey: String,
        packet: PacketProtocol.Packet
    ) {
        onPacketReceived(id, packet)
    }

    /**
     * Zero-allocation hot-path frame callback (called synchronously on transport RX thread).
     * Return `true` if handled directly without requiring [PacketProtocol.Packet] materialization.
     */
    fun onRawFrameReceived(
        id: TransportId,
        endpointKey: String,
        buffer: ByteArray,
        offset: Int,
        length: Int
    ): Boolean = false

    fun onDiagnosticEvent(event: DiagnosticEvent) {}

    fun onQrConnectionInfoChanged(info: QrConnectionInfo) {}

    fun onEndpointDisconnected(id: TransportId, endpointKey: String) {}
}

/**
 * Base transport contract (retained for v0.2.0 compatibility; v2 transports implement [IntercomTransport]).
 */
interface Transport {
    val id: TransportId
    val state: TransportState

    fun start(role: TransportRole, pin: String, listener: TransportListener)
    fun send(packet: PacketProtocol.Packet): Boolean
    fun stop()
}

/**
 * Multi-peer v2 transport contract supporting 2-6 riders, peer endpoint binding,
 * zero-allocation raw frame TX, precondition fast-skip checks, and QR publishing.
 */
interface IntercomTransport : Transport {
    fun start(config: TransportStartConfig, listener: IntercomTransportListener) {
        start(config.role, config.pin, listener)
    }

    /** Fast local precondition check so ConnectionManager v2 can skip unavailable radios in 0 ms. */
    fun isPreconditionMet(): Boolean = true

    /** Associates a logical room [peerId] (1..65534) with a transport-specific [endpointKey] (IP:port or BT MAC). */
    fun bindPeerEndpoint(peerId: Int, endpointKey: String) {}

    /** Removes a logical peer mapping on eviction or graceful BYE. */
    fun unbindPeer(peerId: Int) {}

    /** Sends a control/audio packet to a single bound [peerId]. */
    fun sendToPeer(peerId: Int, packet: PacketProtocol.Packet): Boolean = send(packet)

    /** Sends a packet directly to an unbound [endpointKey] (e.g. JOIN_ACK / JOIN_REJECT before binding). */
    fun sendToEndpoint(endpointKey: String, packet: PacketProtocol.Packet): Boolean = send(packet)

    /** Sends a packet to all bound peers, optionally skipping [excludePeerId] (Host star relay). */
    fun broadcast(packet: PacketProtocol.Packet, excludePeerId: Int? = null): Boolean = send(packet)

    /** Zero-allocation raw wire broadcast for pre-encoded ADPCM frames. */
    fun broadcastRaw(
        data: ByteArray,
        offset: Int = 0,
        length: Int = data.size - offset,
        urgent: Boolean = false,
        excludePeerId: Int? = null
    ): Boolean {
        val pkt = PacketProtocol.decode(data, length, offset) ?: return false
        return broadcast(pkt, excludePeerId)
    }

    /** Zero-allocation raw wire send to a single bound [peerId]. */
    fun sendRawToPeer(
        peerId: Int,
        data: ByteArray,
        offset: Int = 0,
        length: Int = data.size - offset,
        urgent: Boolean = false
    ): Boolean {
        val pkt = PacketProtocol.decode(data, length, offset) ?: return false
        return sendToPeer(peerId, pkt)
    }
}

/**
 * Pluggable pure-Kotlin relay adapter contract for [TransportId.INTERNET_RELAY]
 * (`udp://` primary low-latency relay and `wss://` serverless/firewall-proof fallback).
 */
interface InternetRelayAdapter {
    /** URL scheme handled by this adapter (e.g. `"udp"` or `"wss"`). */
    val scheme: String

    fun connect(
        serverUri: URI,
        roomCode: String,
        sessionTag: Int,
        internetNetwork: Network?,
        onFrame: (buffer: ByteArray, length: Int) -> Unit,
        onDisconnected: (reason: String) -> Unit
    ): Boolean

    fun sendFrame(data: ByteArray, length: Int, urgent: Boolean = false): Boolean

    fun sendKeepalive()

    fun disconnect()
}
