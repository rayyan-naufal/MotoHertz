package com.motohertz.intercom.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.wifi.WifiManager
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import android.util.Log
import androidx.annotation.RequiresApi
import androidx.compose.runtime.Immutable
import androidx.core.content.ContextCompat
import com.motohertz.intercom.domain.ThermalTier
import com.motohertz.intercom.transport.TransportId
import com.motohertz.intercom.transport.TransportState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * PowerGuard v2: event-driven thermal/battery monitor + guarded Partial WakeLock & conditional WifiLock.
 *
 * Guarantees:
 * - **ZERO polling loops:** subscribes to `ACTION_BATTERY_CHANGED` (sticky + event-driven) and
 *   API 29+ `PowerManager.OnThermalStatusChangedListener`.
 * - Evaluates hysteresis [ThermalTier] (`NORMAL` / `WARM >= 40°C` / `ECO >= 43°C`) via
 *   [ThermalTier.evaluate].
 * - Acquires `WifiLock` ONLY while an active room uses `WIFI_DIRECT` or `LAN_UDP` AND is NOT in
 *   [ThermalTier.ECO]; releases immediately on Bluetooth, Internet, Idle, Eco, or [releaseAll].
 * - Acquires Partial `WakeLock` ONLY during an active room or loopback session, with idempotent
 *   cleanup guards.
 */
class PowerGuard(context: Context) {

    @Immutable
    data class ThermalSnapshot(
        val tier: ThermalTier = ThermalTier.NORMAL,
        val batteryTempC: Float? = null,
        val batteryPct: Int? = null,
        val osThermalStatus: Int = 0
    )

    private val appContext = context.applicationContext
    private val powerManager = appContext.getSystemService(Context.POWER_SERVICE) as? PowerManager
    private val wifiManager = appContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager

    private val _thermalState = MutableStateFlow(ThermalSnapshot())
    val thermalState: StateFlow<ThermalSnapshot> = _thermalState.asStateFlow()

    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    private var monitoring: Boolean = false
    private var batteryReceiverRegistered: Boolean = false
    private var thermalListenerApi29: Any? = null
    private var thermalCallback: ((ThermalSnapshot) -> Unit)? = null

    private var lastSessionActive: Boolean = false
    private var lastActiveTransport: TransportId? = null
    private var lastTransportState: TransportState = TransportState.STOPPED

    private var currentBatteryTempC: Float? = null
    private var currentBatteryPct: Int? = null
    private var currentOsThermalStatus: Int = 0

    private val batteryReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != Intent.ACTION_BATTERY_CHANGED) return
            handleBatteryIntent(intent)
        }
    }

    @Synchronized
    fun startMonitoring(onThermalChanged: ((ThermalSnapshot) -> Unit)? = null) {
        thermalCallback = onThermalChanged
        if (monitoring) {
            onThermalChanged?.invoke(_thermalState.value)
            return
        }
        monitoring = true

        // Register sticky + event-driven battery receiver (0 polling timers)
        val filter = IntentFilter(Intent.ACTION_BATTERY_CHANGED)
        val stickyIntent = runCatching {
            val sticky = ContextCompat.registerReceiver(
                appContext,
                batteryReceiver,
                filter,
                ContextCompat.RECEIVER_NOT_EXPORTED
            )
            batteryReceiverRegistered = true
            sticky
        }.onFailure {
            Log.w(TAG, "Failed to register ACTION_BATTERY_CHANGED receiver", it)
        }.getOrNull()
        if (stickyIntent != null) {
            handleBatteryIntent(stickyIntent)
        }

        // Register OS Thermal HAL listener on API 29+
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            registerThermalListenerApi29()
        }
    }

    @Synchronized
    fun stopMonitoring() {
        if (!monitoring) return
        monitoring = false
        thermalCallback = null

        if (batteryReceiverRegistered) {
            batteryReceiverRegistered = false
            runCatching { appContext.unregisterReceiver(batteryReceiver) }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            unregisterThermalListenerApi29()
        }
    }

    @Synchronized
    fun acquireSessionWakeLock() {
        val pm = powerManager ?: return
        val lock = wakeLock ?: pm.newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK,
            WAKE_LOCK_TAG
        ).apply {
            setReferenceCounted(false)
            wakeLock = this
        }
        if (!lock.isHeld) {
            runCatching { lock.acquire(MAX_WAKELOCK_DURATION_MS) }
                .onFailure { Log.w(TAG, "Failed to acquire WakeLock", it) }
        }
    }

    @Synchronized
    fun releaseSessionWakeLock() {
        val lock = wakeLock ?: return
        try {
            if (lock.isHeld) {
                runCatching { lock.release() }
                    .onFailure { Log.w(TAG, "Failed to release WakeLock", it) }
            }
        } finally {
            wakeLock = null
        }
    }

    /**
     * Evaluates the v2 conditional WifiLock rule and acquires/releases accordingly.
     * Held ONLY for `WIFI_DIRECT` or `LAN_UDP` during an active session when NOT in [ThermalTier.ECO].
     */
    @Synchronized
    fun updateWifiLock(
        sessionActive: Boolean,
        activeTransport: TransportId?,
        transportState: TransportState
    ) {
        lastSessionActive = sessionActive
        lastActiveTransport = activeTransport
        lastTransportState = transportState

        val shouldHold = shouldHoldWifiLock(
            sessionActive = sessionActive,
            activeTransport = activeTransport,
            transportState = transportState,
            thermalTier = _thermalState.value.tier
        )
        setWifiLockHeld(shouldHold)
    }

    @Synchronized
    fun setWifiLockHeld(held: Boolean) {
        if (held && _thermalState.value.tier != ThermalTier.ECO) {
            val wm = wifiManager ?: return
            val lock = wifiLock ?: createWifiLock(wm).apply {
                setReferenceCounted(false)
                wifiLock = this
            }
            if (!lock.isHeld) {
                runCatching { lock.acquire() }
                    .onFailure { Log.w(TAG, "Failed to acquire WifiLock", it) }
            }
        } else {
            val lock = wifiLock
            if (lock != null && lock.isHeld) {
                runCatching { lock.release() }
                    .onFailure { Log.w(TAG, "Failed to release WifiLock", it) }
            }
        }
    }

    @Synchronized
    fun releaseAll() {
        lastSessionActive = false
        lastActiveTransport = null
        lastTransportState = TransportState.STOPPED
        try {
            setWifiLockHeld(false)
        } finally {
            wifiLock = null
            releaseSessionWakeLock()
        }
    }

    @Synchronized
    fun releaseAndStopMonitoring() {
        try {
            releaseAll()
        } finally {
            stopMonitoring()
        }
    }

    private fun handleBatteryIntent(intent: Intent) {
        val tenths = intent.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE)
        val tempC = parseBatteryTempTenths(tenths)

        val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
        val pct = computeBatteryPercent(level, scale)

        val snapshot: ThermalSnapshot
        val cb: ((ThermalSnapshot) -> Unit)?
        synchronized(this) {
            currentBatteryTempC = tempC
            currentBatteryPct = pct
            snapshot = recomputeThermalLocked()
            cb = thermalCallback
        }
        cb?.invoke(snapshot)
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    private fun registerThermalListenerApi29() {
        val pm = powerManager ?: return
        runCatching {
            currentOsThermalStatus = pm.currentThermalStatus
            val listener = PowerManager.OnThermalStatusChangedListener { status ->
                val snapshot: ThermalSnapshot
                val cb: ((ThermalSnapshot) -> Unit)?
                synchronized(this@PowerGuard) {
                    currentOsThermalStatus = status
                    snapshot = recomputeThermalLocked()
                    cb = thermalCallback
                }
                cb?.invoke(snapshot)
            }
            thermalListenerApi29 = listener
            pm.addThermalStatusListener(listener)
            recomputeThermalLocked()
        }.onFailure {
            Log.w(TAG, "Failed to register OnThermalStatusChangedListener", it)
        }
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    private fun unregisterThermalListenerApi29() {
        val pm = powerManager ?: return
        val listener = thermalListenerApi29 as? PowerManager.OnThermalStatusChangedListener ?: return
        thermalListenerApi29 = null
        runCatching { pm.removeThermalStatusListener(listener) }
    }

    private fun recomputeThermalLocked(): ThermalSnapshot {
        val prev = _thermalState.value
        val nextTier = evaluateThermalTier(
            current = prev.tier,
            batteryTempC = currentBatteryTempC,
            osThermalStatus = currentOsThermalStatus
        )
        val next = ThermalSnapshot(
            tier = nextTier,
            batteryTempC = currentBatteryTempC,
            batteryPct = currentBatteryPct,
            osThermalStatus = currentOsThermalStatus
        )
        _thermalState.value = next

        // Automatically enforce WifiLock release when transitioning into ThermalTier.ECO
        if (nextTier != prev.tier && lastSessionActive) {
            val shouldHold = shouldHoldWifiLock(
                sessionActive = lastSessionActive,
                activeTransport = lastActiveTransport,
                transportState = lastTransportState,
                thermalTier = nextTier
            )
            setWifiLockHeld(shouldHold)
        }
        return next
    }

    @Suppress("DEPRECATION")
    private fun createWifiLock(wm: WifiManager): WifiManager.WifiLock {
        val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            WifiManager.WIFI_MODE_FULL_LOW_LATENCY
        } else {
            WifiManager.WIFI_MODE_FULL_HIGH_PERF
        }
        return wm.createWifiLock(mode, WIFI_LOCK_TAG)
    }

    companion object {
        private const val TAG = "PowerGuard"
        private const val WAKE_LOCK_TAG = "MotoHertz:SessionWakeLock"
        private const val WIFI_LOCK_TAG = "MotoHertz:WifiLock"
        private const val MAX_WAKELOCK_DURATION_MS = 4L * 60L * 60L * 1000L // 4 hours safety cap

        // Android PowerManager.THERMAL_STATUS_* constants mirrored for pure JVM testing
        const val OS_THERMAL_NONE: Int = 0
        const val OS_THERMAL_LIGHT: Int = 1
        const val OS_THERMAL_MODERATE: Int = 2
        const val OS_THERMAL_SEVERE: Int = 3
        const val OS_THERMAL_CRITICAL: Int = 4

        /**
         * Pure JVM-testable conditional WifiLock policy.
         *
         * Returns `true` ONLY when an active session is using `WIFI_DIRECT` or `LAN_UDP` in a
         * live transport state AND the device is NOT in [ThermalTier.ECO].
         */
        fun shouldHoldWifiLock(
            sessionActive: Boolean,
            activeTransport: TransportId?,
            transportState: TransportState,
            thermalTier: ThermalTier
        ): Boolean {
            if (!sessionActive) return false
            if (thermalTier == ThermalTier.ECO) return false
            val isLocalWifiTransport = activeTransport == TransportId.WIFI_DIRECT ||
                activeTransport == TransportId.LAN_UDP
            if (!isLocalWifiTransport) return false
            return transportState != TransportState.STOPPED &&
                transportState != TransportState.ERROR &&
                transportState != TransportState.UNCONFIGURED
        }

        /**
         * Pure JVM-testable thermal tier evaluator combining battery temperature and OS Thermal HAL.
         */
        fun evaluateThermalTier(
            current: ThermalTier,
            batteryTempC: Float?,
            osThermalStatus: Int = OS_THERMAL_NONE
        ): ThermalTier {
            val osModerate = osThermalStatus == OS_THERMAL_MODERATE
            val osSevere = osThermalStatus >= OS_THERMAL_SEVERE
            return ThermalTier.evaluate(
                current = current,
                batteryTempC = batteryTempC,
                osThermalModerate = osModerate,
                osThermalSevere = osSevere
            )
        }

        fun parseBatteryTempTenths(tenths: Int): Float? {
            return if (tenths in -1000..1500) tenths / 10f else null
        }

        fun computeBatteryPercent(level: Int, scale: Int): Int? {
            if (level < 0 || scale <= 0) return null
            return ((level * 100f) / scale).toInt().coerceIn(0, 100)
        }
    }
}
