package com.motohertz.intercom

import com.motohertz.intercom.domain.ThermalTier
import com.motohertz.intercom.service.PowerGuard
import com.motohertz.intercom.transport.TransportId
import com.motohertz.intercom.transport.TransportState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PowerGuardTest {

    @Test
    fun thermalHysteresis_normalToWarmAndBack() {
        var tier = ThermalTier.NORMAL

        // Below 40.0°C stays NORMAL
        tier = PowerGuard.evaluateThermalTier(tier, batteryTempC = 39.9f)
        assertEquals(ThermalTier.NORMAL, tier)

        // Crossing >= 40.0°C enters WARM
        tier = PowerGuard.evaluateThermalTier(tier, batteryTempC = 40.0f)
        assertEquals(ThermalTier.WARM, tier)

        // Inside hysteresis band (38.6..39.9°C) remains WARM (zero flapping)
        tier = PowerGuard.evaluateThermalTier(tier, batteryTempC = 39.2f)
        assertEquals(ThermalTier.WARM, tier)
        tier = PowerGuard.evaluateThermalTier(tier, batteryTempC = 38.6f)
        assertEquals(ThermalTier.WARM, tier)

        // Cooling <= 38.5°C returns to NORMAL
        tier = PowerGuard.evaluateThermalTier(tier, batteryTempC = 38.5f)
        assertEquals(ThermalTier.NORMAL, tier)
    }

    @Test
    fun thermalHysteresis_warmToEcoAndGradualCooldown() {
        var tier = ThermalTier.WARM

        // Crossing >= 43.0°C enters ECO
        tier = PowerGuard.evaluateThermalTier(tier, batteryTempC = 43.0f)
        assertEquals(ThermalTier.ECO, tier)

        // Stays ECO above 41.0°C hysteresis exit
        tier = PowerGuard.evaluateThermalTier(tier, batteryTempC = 42.1f)
        assertEquals(ThermalTier.ECO, tier)
        tier = PowerGuard.evaluateThermalTier(tier, batteryTempC = 41.1f)
        assertEquals(ThermalTier.ECO, tier)

        // Cooling <= 41.0°C (still > 38.5°C) steps down cleanly to WARM
        tier = PowerGuard.evaluateThermalTier(tier, batteryTempC = 41.0f)
        assertEquals(ThermalTier.WARM, tier)

        // Further cooling <= 38.5°C returns to NORMAL
        tier = PowerGuard.evaluateThermalTier(tier, batteryTempC = 38.0f)
        assertEquals(ThermalTier.NORMAL, tier)
    }

    @Test
    fun thermalEvaluation_osThermalHalOverridesBatteryTemp() {
        assertEquals(
            ThermalTier.WARM,
            PowerGuard.evaluateThermalTier(
                current = ThermalTier.NORMAL,
                batteryTempC = 34.0f,
                osThermalStatus = PowerGuard.OS_THERMAL_MODERATE
            )
        )
        assertEquals(
            ThermalTier.ECO,
            PowerGuard.evaluateThermalTier(
                current = ThermalTier.NORMAL,
                batteryTempC = 35.0f,
                osThermalStatus = PowerGuard.OS_THERMAL_SEVERE
            )
        )
        assertEquals(
            ThermalTier.ECO,
            PowerGuard.evaluateThermalTier(
                current = ThermalTier.NORMAL,
                batteryTempC = null,
                osThermalStatus = PowerGuard.OS_THERMAL_CRITICAL
            )
        )
    }

    @Test
    fun conditionalWifiLock_acquiredOnlyForLocalWifiTransportsOutsideEco() {
        // Active Wi-Fi Direct or LAN UDP in NORMAL/WARM -> HOLD WifiLock
        for (transport in listOf(TransportId.WIFI_DIRECT, TransportId.LAN_UDP)) {
            for (tier in listOf(ThermalTier.NORMAL, ThermalTier.WARM)) {
                for (state in listOf(
                    TransportState.STARTING,
                    TransportState.SEARCHING,
                    TransportState.CONNECTING,
                    TransportState.CONNECTED
                )) {
                    assertTrue(
                        "Expected WifiLock held for $transport/$state/$tier",
                        PowerGuard.shouldHoldWifiLock(
                            sessionActive = true,
                            activeTransport = transport,
                            transportState = state,
                            thermalTier = tier
                        )
                    )
                }
            }
        }
    }

    @Test
    fun conditionalWifiLock_releasedOnEcoBluetoothInternetOrInactive() {
        // ThermalTier.ECO MUST release WifiLock even on Wi-Fi Direct / LAN UDP
        assertFalse(
            PowerGuard.shouldHoldWifiLock(
                sessionActive = true,
                activeTransport = TransportId.WIFI_DIRECT,
                transportState = TransportState.CONNECTED,
                thermalTier = ThermalTier.ECO
            )
        )
        assertFalse(
            PowerGuard.shouldHoldWifiLock(
                sessionActive = true,
                activeTransport = TransportId.LAN_UDP,
                transportState = TransportState.CONNECTED,
                thermalTier = ThermalTier.ECO
            )
        )

        // Bluetooth & Internet Relay & null MUST NOT hold WifiLock
        assertFalse(
            PowerGuard.shouldHoldWifiLock(
                sessionActive = true,
                activeTransport = TransportId.BLUETOOTH_RFCOMM,
                transportState = TransportState.CONNECTED,
                thermalTier = ThermalTier.NORMAL
            )
        )
        assertFalse(
            PowerGuard.shouldHoldWifiLock(
                sessionActive = true,
                activeTransport = TransportId.INTERNET_RELAY,
                transportState = TransportState.CONNECTED,
                thermalTier = ThermalTier.NORMAL
            )
        )
        assertFalse(
            PowerGuard.shouldHoldWifiLock(
                sessionActive = true,
                activeTransport = null,
                transportState = TransportState.CONNECTED,
                thermalTier = ThermalTier.NORMAL
            )
        )

        // Idle session or stopped/error/unconfigured state MUST NOT hold WifiLock
        assertFalse(
            PowerGuard.shouldHoldWifiLock(
                sessionActive = false,
                activeTransport = TransportId.WIFI_DIRECT,
                transportState = TransportState.CONNECTED,
                thermalTier = ThermalTier.NORMAL
            )
        )
        for (badState in listOf(
            TransportState.STOPPED,
            TransportState.ERROR,
            TransportState.UNCONFIGURED
        )) {
            assertFalse(
                PowerGuard.shouldHoldWifiLock(
                    sessionActive = true,
                    activeTransport = TransportId.WIFI_DIRECT,
                    transportState = badState,
                    thermalTier = ThermalTier.NORMAL
                )
            )
        }
    }

    @Test
    fun batteryParsing_handlesValidAndInvalidExtras() {
        assertEquals(36.4f, PowerGuard.parseBatteryTempTenths(364))
        assertEquals(0.0f, PowerGuard.parseBatteryTempTenths(0))
        assertNull(PowerGuard.parseBatteryTempTenths(Int.MIN_VALUE))
        assertNull(PowerGuard.parseBatteryTempTenths(2000))

        assertEquals(85, PowerGuard.computeBatteryPercent(level = 85, scale = 100))
        assertEquals(50, PowerGuard.computeBatteryPercent(level = 5, scale = 10))
        assertEquals(100, PowerGuard.computeBatteryPercent(level = 120, scale = 100))
        assertNull(PowerGuard.computeBatteryPercent(level = -1, scale = 100))
        assertNull(PowerGuard.computeBatteryPercent(level = 50, scale = 0))
    }
}
