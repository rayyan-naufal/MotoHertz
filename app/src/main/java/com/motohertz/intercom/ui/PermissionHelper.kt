package com.motohertz.intercom.ui

import android.Manifest
import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.compose.runtime.Immutable
import androidx.core.content.ContextCompat

enum class PermissionGroup {
    MICROPHONE,
    BLUETOOTH,
    NEARBY_WIFI_OR_LOCATION,
    NOTIFICATIONS,
    CAMERA
}

@Immutable
data class PermissionStatus(
    val group: PermissionGroup,
    val title: String,
    val rationale: String,
    val permissions: List<String>,
    val isGranted: Boolean,
    val isRequiredForSession: Boolean,
    val isDeferred: Boolean = false
)

/**
 * Runtime permission checklist & checks across Android 8 (API 26) through Android 15 (API 35).
 *
 * Camera permission is deliberately deferred until the rider taps "Scan QR".
 */
object PermissionHelper {

    fun requiredPermissions(): Array<String> {
        val perms = mutableListOf(Manifest.permission.RECORD_AUDIO)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            perms.add(Manifest.permission.BLUETOOTH_CONNECT)
            perms.add(Manifest.permission.BLUETOOTH_SCAN)
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            perms.add(Manifest.permission.NEARBY_WIFI_DEVICES)
            perms.add(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            perms.add(Manifest.permission.ACCESS_FINE_LOCATION)
            perms.add(Manifest.permission.ACCESS_COARSE_LOCATION)
        }

        return perms.toTypedArray()
    }

    fun missingPermissions(context: Context): Array<String> {
        return requiredPermissions().filter { perm ->
            ContextCompat.checkSelfPermission(context, perm) != PackageManager.PERMISSION_GRANTED
        }.toTypedArray()
    }

    fun getPermissionChecklist(
        context: Context,
        includeDeferredCamera: Boolean = false
    ): List<PermissionStatus> {
        val items = mutableListOf<PermissionStatus>()

        items.add(
            PermissionStatus(
                group = PermissionGroup.MICROPHONE,
                title = "Microphone",
                rationale = "Captures your voice for intercom rooms and offline mic calibration.",
                permissions = listOf(Manifest.permission.RECORD_AUDIO),
                isGranted = hasRecordAudio(context),
                isRequiredForSession = true
            )
        )

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            items.add(
                PermissionStatus(
                    group = PermissionGroup.BLUETOOTH,
                    title = "Bluetooth Devices",
                    rationale = "Routes intercom audio to your TWS earbuds and connects Bluetooth fallback.",
                    permissions = listOf(
                        Manifest.permission.BLUETOOTH_CONNECT,
                        Manifest.permission.BLUETOOTH_SCAN
                    ),
                    isGranted = hasBluetoothConnect(context) && hasBluetoothScan(context),
                    isRequiredForSession = true
                )
            )
        }

        val nearbyPerms = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            listOf(Manifest.permission.NEARBY_WIFI_DEVICES)
        } else {
            listOf(
                Manifest.permission.ACCESS_FINE_LOCATION,
                Manifest.permission.ACCESS_COARSE_LOCATION
            )
        }
        items.add(
            PermissionStatus(
                group = PermissionGroup.NEARBY_WIFI_OR_LOCATION,
                title = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    "Nearby Wi-Fi Devices"
                } else {
                    "Nearby Devices (Location)"
                },
                rationale = "Finds and links directly with nearby MotoHertz riders. GPS location is never tracked or shared.",
                permissions = nearbyPerms,
                isGranted = hasNearbyWifiOrLocation(context),
                isRequiredForSession = true
            )
        )

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            items.add(
                PermissionStatus(
                    group = PermissionGroup.NOTIFICATIONS,
                    title = "Notifications",
                    rationale = "Keeps quick Mute and Leave controls visible on your lock screen while riding.",
                    permissions = listOf(Manifest.permission.POST_NOTIFICATIONS),
                    isGranted = hasNotifications(context),
                    isRequiredForSession = false
                )
            )
        }

        if (includeDeferredCamera) {
            items.add(
                PermissionStatus(
                    group = PermissionGroup.CAMERA,
                    title = "Camera (QR Scan)",
                    rationale = "Used only when scanning a Host room QR code.",
                    permissions = listOf(Manifest.permission.CAMERA),
                    isGranted = hasCamera(context),
                    isRequiredForSession = false,
                    isDeferred = true
                )
            )
        }

        return items
    }

    fun hasRecordAudio(context: Context): Boolean {
        return ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
    }

    fun hasBluetoothConnect(context: Context): Boolean {
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) ==
            PackageManager.PERMISSION_GRANTED
    }

    fun hasBluetoothScan(context: Context): Boolean {
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_SCAN) ==
            PackageManager.PERMISSION_GRANTED
    }

    fun hasNearbyWifiOrLocation(context: Context): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(context, Manifest.permission.NEARBY_WIFI_DEVICES) ==
                PackageManager.PERMISSION_GRANTED
        } else {
            ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) ==
                PackageManager.PERMISSION_GRANTED
        }
    }

    fun hasNotifications(context: Context): Boolean {
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED
    }

    fun hasCamera(context: Context): Boolean {
        return ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED
    }

    fun isIgnoringBatteryOptimizations(context: Context): Boolean {
        return OemBatteryHelper.isIgnoringBatteryOptimizations(context)
    }

    /**
     * Opens Android's battery optimization settings without requiring Play-restricted
     * `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`.
     */
    fun createIgnoreBatteryOptimizationsIntent(context: Context): Intent {
        return OemBatteryHelper.buildBatterySettingsIntents(context).first()
    }
}

/**
 * OEM-aware background survival helper tailored for Samsung One UI (Galaxy S22)
 * and Xiaomi HyperOS / MIUI (Redmi Note 12), with safe fallback intents for all Android devices.
 */
object OemBatteryHelper {

    enum class OemFamily(val displayName: String) {
        SAMSUNG_ONE_UI("Samsung One UI"),
        XIAOMI_HYPEROS("Xiaomi HyperOS / MIUI"),
        GENERIC("Android")
    }

    @Immutable
    data class OemBatteryGuide(
        val oem: OemFamily,
        val headline: String,
        val primaryActionLabel: String,
        val secondaryActionLabel: String?,
        val steps: List<String>,
        val proTip: String
    )

    fun detectOem(
        manufacturer: String = Build.MANUFACTURER.orEmpty(),
        brand: String = Build.BRAND.orEmpty()
    ): OemFamily {
        val m = manufacturer.trim().lowercase()
        val b = brand.trim().lowercase()
        return when {
            m.contains("samsung") || b.contains("samsung") -> OemFamily.SAMSUNG_ONE_UI
            m.contains("xiaomi") || m.contains("redmi") || m.contains("poco") ||
                b.contains("xiaomi") || b.contains("redmi") || b.contains("poco") -> OemFamily.XIAOMI_HYPEROS
            else -> OemFamily.GENERIC
        }
    }

    fun isIgnoringBatteryOptimizations(context: Context): Boolean {
        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return false
        return runCatching { pm.isIgnoringBatteryOptimizations(context.packageName) }.getOrDefault(false)
    }

    fun getSurvivalGuide(oem: OemFamily = detectOem()): OemBatteryGuide = when (oem) {
        OemFamily.SAMSUNG_ONE_UI -> OemBatteryGuide(
            oem = oem,
            headline = "Samsung One UI Screen-Off Setup",
            primaryActionLabel = "Open App Battery Settings",
            secondaryActionLabel = "Battery Optimization List",
            steps = listOf(
                "Tap Battery → select Unrestricted so One UI never sleeps MotoHertz in your pocket."
            ),
            proTip = "For multi-hour rides: Device Care → Battery → Background usage limits → Never sleeping apps → Add MotoHertz."
        )

        OemFamily.XIAOMI_HYPEROS -> OemBatteryGuide(
            oem = oem,
            headline = "Xiaomi HyperOS / MIUI Setup",
            primaryActionLabel = "Enable Autostart",
            secondaryActionLabel = "Set Battery → No Restrictions",
            steps = listOf(
                "Turn on Autostart for MotoHertz.",
                "Set Battery saver to No restrictions."
            ),
            proTip = "Optional: Swipe down MotoHertz in Recents and tap the Lock icon so HyperOS never clears it."
        )

        OemFamily.GENERIC -> OemBatteryGuide(
            oem = oem,
            headline = "Keep Audio Alive with Screen Off",
            primaryActionLabel = "Open App Battery Settings",
            secondaryActionLabel = "Battery Optimization List",
            steps = listOf(
                "Open Battery settings for MotoHertz and select Unrestricted."
            ),
            proTip = "Once linked, lock your screen with the Power button for minimum battery drain and lowest heat."
        )
    }

    fun buildAppDetailsIntent(context: Context): Intent {
        return Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
            data = Uri.fromParts("package", context.packageName, null)
        }
    }

    fun buildBatteryOptimizationListIntent(): Intent {
        return Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
    }

    fun buildBatterySettingsIntents(
        context: Context,
        oem: OemFamily = detectOem()
    ): List<Intent> {
        val appDetails = buildAppDetailsIntent(context)
        val batteryList = buildBatteryOptimizationListIntent()
        return when (oem) {
            OemFamily.SAMSUNG_ONE_UI -> listOf(
                appDetails,
                batteryList
            )

            OemFamily.XIAOMI_HYPEROS -> listOf(
                Intent().setComponent(
                    ComponentName(
                        "com.miui.powerkeeper",
                        "com.miui.powerkeeper.ui.HiddenAppsConfigActivity"
                    )
                ).putExtra("package_name", context.packageName)
                    .putExtra("package_label", "MotoHertz"),
                appDetails,
                batteryList
            )

            OemFamily.GENERIC -> listOf(
                appDetails,
                batteryList
            )
        }
    }

    fun buildOemAutostartIntents(
        context: Context,
        oem: OemFamily = detectOem()
    ): List<Intent> {
        val appDetails = buildAppDetailsIntent(context)
        return when (oem) {
            OemFamily.XIAOMI_HYPEROS -> listOf(
                Intent().setComponent(
                    ComponentName(
                        "com.miui.securitycenter",
                        "com.miui.permcenter.autostart.AutoStartManagementActivity"
                    )
                ),
                appDetails
            )

            OemFamily.SAMSUNG_ONE_UI -> listOf(
                Intent().setComponent(
                    ComponentName(
                        "com.samsung.android.lool",
                        "com.samsung.android.sm.battery.ui.BatteryActivity"
                    )
                ),
                appDetails,
                buildBatteryOptimizationListIntent()
            )

            OemFamily.GENERIC -> listOf(
                appDetails,
                buildBatteryOptimizationListIntent()
            )
        }
    }

    fun buildWifiSettingsIntents(): List<Intent> {
        val intents = mutableListOf<Intent>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            intents.add(Intent(Settings.Panel.ACTION_WIFI))
        }
        intents.add(Intent(Settings.ACTION_WIFI_SETTINGS))
        return intents
    }

    fun buildBluetoothSettingsIntent(): Intent = Intent(Settings.ACTION_BLUETOOTH_SETTINGS)

    fun buildLocationSettingsIntent(): Intent = Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS)

    fun openBatterySettings(context: Context): Boolean {
        return launchFirstResolvableIntent(context, buildBatterySettingsIntents(context))
    }

    fun openBatteryOptimizationList(context: Context): Boolean {
        return launchFirstResolvableIntent(
            context,
            listOf(buildBatteryOptimizationListIntent(), buildAppDetailsIntent(context))
        )
    }

    fun openOemAutostartSettings(context: Context): Boolean {
        return launchFirstResolvableIntent(context, buildOemAutostartIntents(context))
    }

    fun openWifiSettings(context: Context): Boolean {
        return launchFirstResolvableIntent(context, buildWifiSettingsIntents())
    }

    fun openBluetoothSettings(context: Context): Boolean {
        return launchFirstResolvableIntent(context, listOf(buildBluetoothSettingsIntent()))
    }

    fun openLocationSettings(context: Context): Boolean {
        return launchFirstResolvableIntent(context, listOf(buildLocationSettingsIntent()))
    }

    fun openAppDetailsSettings(context: Context): Boolean {
        return launchFirstResolvableIntent(context, listOf(buildAppDetailsIntent(context)))
    }

    fun launchFirstResolvableIntent(context: Context, intents: List<Intent>): Boolean {
        for (raw in intents) {
            val intent = Intent(raw)
            if (context !is Activity) {
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            val launched = runCatching {
                context.startActivity(intent)
                true
            }.getOrDefault(false)
            if (launched) return true
        }
        return false
    }
}
