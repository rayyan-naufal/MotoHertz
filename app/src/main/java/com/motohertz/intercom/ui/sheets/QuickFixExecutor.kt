package com.motohertz.intercom.ui.sheets

import android.app.Activity
import android.bluetooth.BluetoothAdapter
import android.content.Context
import android.content.Intent
import com.motohertz.intercom.domain.QuickFixAction
import com.motohertz.intercom.service.IntercomController
import com.motohertz.intercom.transport.TransportPreset
import com.motohertz.intercom.ui.OemBatteryHelper
import com.motohertz.intercom.ui.PermissionHelper

/**
 * Executes all 12 [QuickFixAction] remediations by mapping them to real Android system
 * intents, OEM battery/autostart deep links, or live [IntercomController] transport actions.
 */
object QuickFixExecutor {

    fun execute(
        context: Context,
        action: QuickFixAction,
        controller: IntercomController? = null,
        onRequestPermissions: () -> Unit = {},
        onOpenSettings: () -> Unit = {}
    ): Boolean {
        return when (action) {
            QuickFixAction.ENABLE_WIFI -> {
                OemBatteryHelper.openWifiSettings(context)
            }

            QuickFixAction.ENABLE_BLUETOOTH -> {
                val requestEnableLaunched = if (PermissionHelper.hasBluetoothConnect(context)) {
                    val enableIntent = Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE).apply {
                        if (context !is Activity) {
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        }
                    }
                    runCatching {
                        context.startActivity(enableIntent)
                        true
                    }.getOrDefault(false)
                } else {
                    false
                }
                requestEnableLaunched || OemBatteryHelper.openBluetoothSettings(context)
            }

            QuickFixAction.ENABLE_LOCATION_SERVICES -> {
                OemBatteryHelper.openLocationSettings(context)
            }

            QuickFixAction.GRANT_PERMISSIONS -> {
                onRequestPermissions()
                true
            }

            QuickFixAction.SWITCH_TO_LAN_HOTSPOT -> {
                controller?.updateSettings { cfg ->
                    cfg.copy(
                        lanUdpEnabled = true,
                        transportPreset = TransportPreset.LAN_HOTSPOT_ONLY
                    )
                }
                controller?.retryConnection()
                controller != null
            }

            QuickFixAction.SWITCH_TO_BLUETOOTH -> {
                controller?.updateSettings { cfg ->
                    cfg.copy(
                        bluetoothEnabled = true,
                        transportPreset = TransportPreset.BLUETOOTH_ONLY
                    )
                }
                controller?.retryConnection()
                controller != null
            }

            QuickFixAction.SWITCH_TO_INTERNET -> {
                val relayUrl = controller?.config?.value?.internetRelayUrl.orEmpty().trim()
                if (relayUrl.isBlank()) {
                    onOpenSettings()
                    true
                } else {
                    controller?.updateSettings { cfg ->
                        cfg.copy(
                            internetRelayEnabled = true,
                            transportPreset = TransportPreset.AUTO_WITH_INTERNET
                        )
                    }
                    controller?.retryConnection()
                    controller != null
                }
            }

            QuickFixAction.OPEN_BLUETOOTH_PAIRING -> {
                OemBatteryHelper.openBluetoothSettings(context)
            }

            QuickFixAction.FIX_BATTERY_OPTIMIZATION -> {
                OemBatteryHelper.openBatterySettings(context)
            }

            QuickFixAction.OPEN_OEM_AUTOSTART -> {
                OemBatteryHelper.openOemAutostartSettings(context)
            }

            QuickFixAction.RESET_WIFI_DIRECT -> {
                controller?.updateSettings { cfg ->
                    cfg.copy(wifiDirectEnabled = true)
                }
                controller?.retryConnection()
                controller != null
            }

            QuickFixAction.CONFIGURE_INTERNET_RELAY -> {
                onOpenSettings()
                true
            }
        }
    }

    fun titleFor(action: QuickFixAction): String = when (action) {
        QuickFixAction.ENABLE_WIFI -> "Wi-Fi is turned off"
        QuickFixAction.ENABLE_BLUETOOTH -> "Bluetooth is turned off"
        QuickFixAction.ENABLE_LOCATION_SERVICES -> "Location services required for P2P"
        QuickFixAction.GRANT_PERMISSIONS -> "Missing required riding permissions"
        QuickFixAction.SWITCH_TO_LAN_HOTSPOT -> "Switch to Hotspot / LAN link"
        QuickFixAction.SWITCH_TO_BLUETOOTH -> "Switch to Bluetooth RFCOMM fallback"
        QuickFixAction.SWITCH_TO_INTERNET -> "Switch to Internet Relay fallback"
        QuickFixAction.OPEN_BLUETOOTH_PAIRING -> "Pair partner phone over Bluetooth"
        QuickFixAction.FIX_BATTERY_OPTIMIZATION -> "Battery saver may pause audio"
        QuickFixAction.OPEN_OEM_AUTOSTART -> "Enable background survival on this phone"
        QuickFixAction.RESET_WIFI_DIRECT -> "Wi-Fi Direct link stalled"
        QuickFixAction.CONFIGURE_INTERNET_RELAY -> "Internet Relay server not configured"
    }

    fun subtitleFor(action: QuickFixAction): String = when (action) {
        QuickFixAction.ENABLE_WIFI -> "Turn on Wi-Fi to use LAN or Wi-Fi Direct intercom."
        QuickFixAction.ENABLE_BLUETOOTH -> "Enable Bluetooth for TWS earbuds and BT fallback."
        QuickFixAction.ENABLE_LOCATION_SERVICES -> "Android requires Location enabled to discover Wi-Fi Direct peers."
        QuickFixAction.GRANT_PERMISSIONS -> "Allow Microphone and Nearby Devices to keep intercom active."
        QuickFixAction.SWITCH_TO_LAN_HOTSPOT -> "Use phone hotspot or shared Wi-Fi for fastest multi-rider audio."
        QuickFixAction.SWITCH_TO_BLUETOOTH -> "Fall back to paired Bluetooth link when Wi-Fi is unavailable."
        QuickFixAction.SWITCH_TO_INTERNET -> "Bridge riders over cellular data via your configured relay."
        QuickFixAction.OPEN_BLUETOOTH_PAIRING -> "Bond with your riding partner in Android Bluetooth settings."
        QuickFixAction.FIX_BATTERY_OPTIMIZATION -> "Set MotoHertz battery usage to Unrestricted for pocket riding."
        QuickFixAction.OPEN_OEM_AUTOSTART -> "Allow Autostart / Unrestricted background use so audio stays live."
        QuickFixAction.RESET_WIFI_DIRECT -> "Restart the Wi-Fi Direct radio and renegotiate peer connections."
        QuickFixAction.CONFIGURE_INTERNET_RELAY -> "Add a udp:// or wss:// relay server URL in Settings."
    }
}
