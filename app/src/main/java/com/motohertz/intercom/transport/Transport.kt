package com.motohertz.intercom.transport

import com.motohertz.intercom.core.PacketProtocol

enum class TransportId(val label: String) {
    WIFI_DIRECT("Wi-Fi Direct"),
    BLUETOOTH_RFCOMM("Bluetooth RFCOMM"),
    DIRECT_UDP_IP("Direct UDP IP")
}

enum class TransportRole(val label: String) {
    HOST("Host"),
    CLIENT("Client")
}

enum class TransportPreset(val label: String) {
    AUTO_WIFI_FIRST("Auto (Wi-Fi Direct -> BT)"),
    AUTO_BT_FIRST("Auto (BT -> Wi-Fi Direct)"),
    WIFI_DIRECT_ONLY("Wi-Fi Direct Only"),
    BLUETOOTH_ONLY("Bluetooth RFCOMM Only");

    fun orderedTransports(): List<TransportId> = when (this) {
        AUTO_WIFI_FIRST -> listOf(TransportId.WIFI_DIRECT, TransportId.BLUETOOTH_RFCOMM)
        AUTO_BT_FIRST -> listOf(TransportId.BLUETOOTH_RFCOMM, TransportId.WIFI_DIRECT)
        WIFI_DIRECT_ONLY -> listOf(TransportId.WIFI_DIRECT)
        BLUETOOTH_ONLY -> listOf(TransportId.BLUETOOTH_RFCOMM)
    }
}

enum class TransportState(val label: String) {
    STOPPED("Stopped"),
    STARTING("Starting"),
    SEARCHING("Searching"),
    CONNECTING("Connecting"),
    CONNECTED("Connected"),
    ERROR("Error")
}

interface TransportListener {
    fun onTransportStateChanged(id: TransportId, state: TransportState, detail: String = "")
    fun onPacketReceived(id: TransportId, packet: PacketProtocol.Packet)
}

interface Transport {
    val id: TransportId
    val state: TransportState

    fun start(role: TransportRole, pin: String, listener: TransportListener)
    fun send(packet: PacketProtocol.Packet): Boolean
    fun stop()
}
