package com.motohertz.intercom.service

import android.content.Context
import android.net.wifi.WifiManager
import android.os.Build
import android.os.PowerManager
import android.util.Log

/**
 * Manages [PowerManager.PARTIAL_WAKE_LOCK] and conditional [WifiManager.WifiLock] so the intercom
 * stays alive with the screen off while minimizing battery & thermal impact.
 */
class PowerGuard(context: Context) {

    private val appContext = context.applicationContext
    private val powerManager = appContext.getSystemService(Context.POWER_SERVICE) as? PowerManager
    private val wifiManager = appContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager

    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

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

    /**
     * Holds a low-latency Wi-Fi lock ONLY while Wi-Fi Direct is the active transport.
     * Releasing it when running on Bluetooth RFCOMM avoids keeping the Wi-Fi radio awake.
     */
    @Synchronized
    fun setWifiLockHeld(held: Boolean) {
        if (held) {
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
        setWifiLockHeld(false)
        val lock = wakeLock
        if (lock != null && lock.isHeld) {
            runCatching { lock.release() }
                .onFailure { Log.w(TAG, "Failed to release WakeLock", it) }
        }
        wakeLock = null
        wifiLock = null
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
        private const val WIFI_LOCK_TAG = "MotoHertz:WifiDirectLock"
        private const val MAX_WAKELOCK_DURATION_MS = 4L * 60L * 60L * 1000L // 4 hours safety cap
    }
}
