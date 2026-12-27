package com.motohertz.intercom.domain

import androidx.compose.runtime.Immutable
import com.motohertz.intercom.core.PacketProtocol
import com.motohertz.intercom.core.QrPayloadCodec
import com.motohertz.intercom.transport.TransportId

/**
 * Thermal operating tier with anti-flap hysteresis for screen-off pocket reliability.
 */
enum class ThermalTier(val label: String) {
    NORMAL("Normal"),
    WARM("Warm"),
    ECO("Eco");

    companion object {
        const val WARM_ENTER_C: Float = 40.0f
        const val WARM_EXIT_C: Float = 38.5f
        const val ECO_ENTER_C: Float = 43.0f
        const val ECO_EXIT_C: Float = 41.0f

        /**
         * Pure hysteresis transition evaluator combining battery temperature and Android Thermal HAL status.
         */
        fun evaluate(
            current: ThermalTier,
            batteryTempC: Float?,
            osThermalModerate: Boolean = false,
            osThermalSevere: Boolean = false
        ): ThermalTier {
            val temp = batteryTempC
            if (osThermalSevere || (temp != null && temp >= ECO_ENTER_C)) {
                return ECO
            }
            return when (current) {
                ECO -> {
                    val tempCooled = temp == null || temp <= ECO_EXIT_C
                    if (tempCooled && !osThermalSevere) {
                        if (osThermalModerate || (temp != null && temp > WARM_EXIT_C)) WARM else NORMAL
                    } else {
                        ECO
                    }
                }

                WARM -> {
                    val tempCooled = temp == null || temp <= WARM_EXIT_C
                    if (tempCooled && !osThermalModerate) NORMAL else WARM
                }

                NORMAL -> {
                    if (osThermalModerate || (temp != null && temp >= WARM_ENTER_C)) WARM else NORMAL
                }
            }
        }
    }
}

enum class DiagnosticSeverity {
    INFO,
    WARNING,
    ERROR
}

/**
 * Actionable 1-tap remediation actions surfaced in the collapsible Connection Diagnostics drawer.
 */
enum class QuickFixAction(val buttonLabel: String) {
    ENABLE_WIFI("Enable Wi-Fi"),
    ENABLE_BLUETOOTH("Enable Bluetooth"),
    ENABLE_LOCATION_SERVICES("Enable Location"),
    GRANT_PERMISSIONS("Grant Permissions"),
    SWITCH_TO_LAN_HOTSPOT("Use Hotspot / LAN"),
    SWITCH_TO_BLUETOOTH("Switch to Bluetooth"),
    SWITCH_TO_INTERNET("Use Internet Fallback"),
    OPEN_BLUETOOTH_PAIRING("Pair Partner Phone"),
    FIX_BATTERY_OPTIMIZATION("Disable Battery Limit"),
    OPEN_OEM_AUTOSTART("Fix Background Kill"),
    RESET_WIFI_DIRECT("Reset Wi-Fi Direct"),
    CONFIGURE_INTERNET_RELAY("Set Relay Server")
}

enum class DiagnosticCode {
    P2P_WIFI_DISABLED,
    P2P_PERMISSION_MISSING,
    P2P_LOCATION_OFF,
    P2P_GROUP_BUSY_RECOVERED,
    P2P_5GHZ_FALLBACK_AUTO,
    P2P_SOCKET_ROUTE_ERROR,
    P2P_SILENT_JOIN_TIMEOUT,
    LAN_NO_INTERFACE,
    LAN_MULTICAST_BLOCKED_BEACON_USED,
    BT_DISABLED,
    BT_PERMISSION_MISSING,
    BT_NO_PAIRED_PHONES,
    BT_MULTI_PEER_BANDWIDTH_WARN,
    INTERNET_RELAY_UNCONFIGURED,
    INTERNET_NO_CELLULAR_OR_WIFI,
    INTERNET_RELAY_UNREACHABLE,
    FAILOVER_TRIGGERED,
    UPGRADE_PROMOTED,
    THERMAL_PROBE_PAUSED
}

@Immutable
data class DiagnosticEvent(
    val timestampMs: Long,
    val severity: DiagnosticSeverity,
    val transport: TransportId?,
    val code: DiagnosticCode,
    val message: String,
    val quickFix: QuickFixAction? = null
)

/**
 * Discovered nearby MotoHertz room shown in the Lobby Nearby Room Radar (NSD / UDP beacon / P2P DNS-SD).
 */
@Immutable
data class NearbyRoomInfo(
    val id: String,
    val roomName: String,
    val hostName: String,
    val roomPin: String = "",
    val pinHashHex: String = "",
    val peerCount: Int = 1,
    val maxPeers: Int = PacketProtocol.MAX_ROOM_PEERS,
    val transport: TransportId,
    val lanIp: String = "",
    val lanPort: Int = QrPayloadCodec.DEFAULT_LAN_PORT,
    val p2pSsid: String = "",
    val p2pSalt: String = "",
    val p2pDeviceAddress: String = "",
    val discoveredAtMs: Long = 0L
) {
    val isFull: Boolean get() = peerCount >= maxPeers
    val occupancyLabel: String get() = "$peerCount/$maxPeers"
}
