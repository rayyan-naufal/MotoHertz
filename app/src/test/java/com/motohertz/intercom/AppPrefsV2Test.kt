package com.motohertz.intercom

import android.content.SharedPreferences
import com.motohertz.intercom.audio.AudioOutputMode
import com.motohertz.intercom.data.AppPrefs
import com.motohertz.intercom.data.MicMode
import com.motohertz.intercom.data.RecentRoom
import com.motohertz.intercom.data.RecentRoomCodec
import com.motohertz.intercom.domain.RiderAvatars
import com.motohertz.intercom.domain.RidingMode
import com.motohertz.intercom.domain.WindFilterLevel
import com.motohertz.intercom.transport.TransportId
import com.motohertz.intercom.transport.TransportPreset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AppPrefsV2Test {

    private class InMemorySharedPreferences : SharedPreferences {
        private val map = LinkedHashMap<String, Any?>()

        override fun getAll(): MutableMap<String, *> = LinkedHashMap(map)
        override fun getString(key: String?, defValue: String?): String? =
            (map[key] as? String) ?: defValue

        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
            (map[key] as? Set<String>)?.toMutableSet() ?: defValues

        override fun getInt(key: String?, defValue: Int): Int = (map[key] as? Int) ?: defValue
        override fun getLong(key: String?, defValue: Long): Long = (map[key] as? Long) ?: defValue
        override fun getFloat(key: String?, defValue: Float): Float = (map[key] as? Float) ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean =
            (map[key] as? Boolean) ?: defValue

        override fun contains(key: String?): Boolean = map.containsKey(key)

        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val pending = LinkedHashMap<String, Any?>()
            private val removals = LinkedHashSet<String>()
            private var clearAll = false

            override fun putString(key: String?, value: String?) = apply {
                if (key != null) pending[key] = value
            }

            override fun putStringSet(key: String?, values: MutableSet<String>?) = apply {
                if (key != null) pending[key] = values?.toSet()
            }

            override fun putInt(key: String?, value: Int) = apply {
                if (key != null) pending[key] = value
            }

            override fun putLong(key: String?, value: Long) = apply {
                if (key != null) pending[key] = value
            }

            override fun putFloat(key: String?, value: Float) = apply {
                if (key != null) pending[key] = value
            }

            override fun putBoolean(key: String?, value: Boolean) = apply {
                if (key != null) pending[key] = value
            }

            override fun remove(key: String?) = apply {
                if (key != null) removals.add(key)
            }

            override fun clear() = apply { clearAll = true }

            override fun commit(): Boolean {
                apply()
                return true
            }

            override fun apply() {
                if (clearAll) map.clear()
                for (r in removals) map.remove(r)
                for ((k, v) in pending) {
                    if (v == null) map.remove(k) else map[k] = v
                }
            }
        }

        override fun registerOnSharedPreferenceChangeListener(
            listener: SharedPreferences.OnSharedPreferenceChangeListener?
        ) = Unit

        override fun unregisterOnSharedPreferenceChangeListener(
            listener: SharedPreferences.OnSharedPreferenceChangeListener?
        ) = Unit
    }

    @Test
    fun defaultValuesMatchV100Specifications() {
        val prefs = AppPrefs(InMemorySharedPreferences())
        val cfg = prefs.loadConfig()

        assertEquals(AppPrefs.DEFAULT_RIDER_CALLSIGN, cfg.riderCallsign)
        assertEquals(RiderAvatars.DEFAULT_ID, cfg.avatarId)
        assertFalse(cfg.onboardingCompleted)
        assertEquals(TransportPreset.AUTO_SMART, cfg.transportPreset)
        assertEquals(MicMode.VOX, cfg.micMode)
        assertEquals(WindFilterLevel.MEDIUM, cfg.windFilterLevel)
        assertTrue(cfg.adaptiveWindFloor)
        assertEquals(AppPrefs.DEFAULT_VOX_ADAPTIVE_MARGIN_DB, cfg.voxAdaptiveMarginDb)
        assertEquals(AppPrefs.DEFAULT_VOX_HANGOVER_MS, cfg.voxHangoverMs)
        assertEquals(AppPrefs.DEFAULT_MIC_GAIN_PERCENT, cfg.micGainPercent)
        assertTrue(cfg.keepVoiceChannelOpen)
        assertTrue(cfg.soundCuesEnabled)
        assertTrue(cfg.hapticFeedbackEnabled)
        assertTrue(cfg.volumeKeyControlEnabled)
        assertTrue(cfg.mapsDuckingEnabled)
        assertTrue(cfg.wifiDirectEnabled)
        assertTrue(cfg.lanUdpEnabled)
        assertTrue(cfg.bluetoothEnabled)
        assertFalse(cfg.internetRelayEnabled)
        assertEquals("", cfg.internetRelayUrl)
        assertTrue(cfg.thermalEcoAutoEnabled)
        assertEquals(RidingMode.POCKET_LOCK, cfg.preferredRidingMode)
        assertEquals(AudioOutputMode.AUTO, cfg.audioOutputMode)
    }

    @Test
    fun preferencesPersistAndClampOutOfRangeValues() {
        val prefs = AppPrefs(InMemorySharedPreferences())

        prefs.riderCallsign = "   RayyanTouringRiderName  "
        prefs.avatarId = 99
        prefs.roomName = "SundayLembangTouringLoop"
        prefs.onboardingCompleted = true
        prefs.windFilterLevel = WindFilterLevel.STRONG
        prefs.adaptiveWindFloor = false
        prefs.voxAdaptiveMarginDb = 25
        prefs.voxThresholdDb = -5
        prefs.voxHangoverMs = 100
        prefs.micGainPercent = 999
        prefs.softEarconsEnabled = false
        prefs.hapticFeedbackEnabled = false
        prefs.volumeKeyControlEnabled = false
        prefs.mapsDuckingEnabled = false
        prefs.thermalEcoAutoEnabled = false
        prefs.preferredRidingMode = RidingMode.GLOVE_HUD
        prefs.internetRelayEnabled = true
        prefs.internetRelayUrl = "  wss://relay.motohertz.io/ws  "
        prefs.internetRoomCode = " mh-7k2p! "

        val cfg = prefs.loadConfig()
        assertEquals(AppPrefs.MAX_CALLSIGN_LEN, cfg.riderCallsign.length)
        assertEquals(RiderAvatars.PRESETS.lastIndex, cfg.avatarId)
        assertEquals(AppPrefs.MAX_ROOM_NAME_LEN, cfg.roomName.length)
        assertTrue(cfg.onboardingCompleted)
        assertEquals(WindFilterLevel.STRONG, cfg.windFilterLevel)
        assertFalse(cfg.adaptiveWindFloor)
        assertEquals(AppPrefs.MAX_VOX_ADAPTIVE_MARGIN_DB, cfg.voxAdaptiveMarginDb)
        assertEquals(-10, cfg.voxThresholdDb)
        assertEquals(AppPrefs.MIN_VOX_HANGOVER_MS, cfg.voxHangoverMs)
        assertEquals(AppPrefs.MAX_MIC_GAIN_PERCENT, cfg.micGainPercent)
        assertFalse(cfg.soundCuesEnabled)
        assertFalse(cfg.hapticFeedbackEnabled)
        assertFalse(cfg.volumeKeyControlEnabled)
        assertFalse(cfg.mapsDuckingEnabled)
        assertFalse(cfg.thermalEcoAutoEnabled)
        assertEquals(RidingMode.GLOVE_HUD, cfg.preferredRidingMode)
        assertTrue(cfg.internetRelayEnabled)
        assertEquals("wss://relay.motohertz.io/ws", cfg.internetRelayUrl)
        assertEquals("MH7K2P", cfg.internetRoomCode)
    }

    @Test
    fun effectiveOrderedTransportsRespectsToggleFiltersWithSafeFallback() {
        val prefs = AppPrefs(InMemorySharedPreferences())
        prefs.transportPreset = TransportPreset.AUTO_WITH_INTERNET
        prefs.lanUdpEnabled = true
        prefs.wifiDirectEnabled = false
        prefs.bluetoothEnabled = true
        prefs.internetRelayEnabled = true

        assertEquals(
            listOf(TransportId.LAN_UDP, TransportId.BLUETOOTH_RFCOMM, TransportId.INTERNET_RELAY),
            prefs.effectiveOrderedTransports()
        )

        // If user turns off all transports in preset, safely falls back to preset list
        prefs.lanUdpEnabled = false
        prefs.bluetoothEnabled = false
        prefs.internetRelayEnabled = false
        assertEquals(
            TransportPreset.AUTO_WITH_INTERNET.orderedTransports(),
            prefs.effectiveOrderedTransports()
        )
    }

    @Test
    fun recentRoomsCodecRoundTripsSpecialCharsDeduplicatesAndCapsAt5() {
        val prefs = AppPrefs(InMemorySharedPreferences())

        val room1 = RecentRoom(
            roomPin = "4829",
            roomName = "Lembang & Ciater = Fun",
            partnerName = "Sarah (Pillion)",
            wasHost = true,
            lastTransport = TransportId.WIFI_DIRECT,
            btAddress = "AA:BB:CC:DD:EE:FF",
            lanIp = "192.168.43.1",
            lanPort = 45680,
            internetRoomCode = "MH4829",
            lastConnectedAtMs = 1_700_000_000_000L
        )
        prefs.recordRecentRoom(room1)

        repeat(6) { idx ->
            prefs.recordRecentRoom(
                RecentRoom(
                    roomPin = "${1000 + idx}",
                    roomName = "Ride $idx",
                    partnerName = "Partner $idx",
                    wasHost = false,
                    lastTransport = TransportId.LAN_UDP,
                    lastConnectedAtMs = 1_700_000_001_000L + idx
                )
            )
        }

        // Re-record room 1002 -> must move to index 0 without duplicating
        prefs.recordRecentRoom(
            RecentRoom(
                roomPin = "1002",
                roomName = "Ride 2 Updated",
                partnerName = "Partner 2",
                wasHost = false,
                lastTransport = TransportId.BLUETOOTH_RFCOMM,
                lastConnectedAtMs = 1_700_000_999_000L
            )
        )

        val stored = prefs.recentRooms
        assertEquals(RecentRoomCodec.MAX_ENTRIES, stored.size)
        assertEquals("1002", stored[0].roomPin)
        assertEquals("Ride 2 Updated", stored[0].roomName)
        assertEquals(TransportId.BLUETOOTH_RFCOMM, stored[0].lastTransport)
        assertEquals(1, stored.count { it.roomPin == "1002" && !it.wasHost })

        // Verify special characters in direct codec round-trip
        val encoded = RecentRoomCodec.encodeList(listOf(room1))
        val decoded = RecentRoomCodec.decodeList(encoded)
        assertEquals(listOf(room1), decoded)

        prefs.clearRecentRooms()
        assertTrue(prefs.recentRooms.isEmpty())
    }

    @Test
    fun loadConfigRecoversGracefullyFromCorruptedPreferenceTypes() {
        val raw = object : SharedPreferences {
            private val map = LinkedHashMap<String, Any?>().apply {
                put("vox_threshold_db", "-34.5") // Wrong type: String instead of Int
                put("onboarding_completed", 1) // Wrong type: Int instead of Boolean
                put("rider_callsign", 12345) // Wrong type: Int instead of String
                put("transport_preset", "LEGACY_REMOVED_PRESET")
                put("mic_mode", "UNKNOWN_MODE")
                put("direct_ip_port", "45679") // Wrong type: String instead of Int
            }

            override fun getAll(): MutableMap<String, *> = LinkedHashMap(map)
            override fun getString(key: String?, defValue: String?): String? {
                val v = map[key] ?: return defValue
                return v as String // Throws ClassCastException like real Android SharedPreferencesImpl
            }

            @Suppress("UNCHECKED_CAST")
            override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? {
                val v = map[key] ?: return defValues
                return (v as Set<String>).toMutableSet()
            }

            override fun getInt(key: String?, defValue: Int): Int {
                val v = map[key] ?: return defValue
                return v as Int
            }

            override fun getLong(key: String?, defValue: Long): Long {
                val v = map[key] ?: return defValue
                return v as Long
            }

            override fun getFloat(key: String?, defValue: Float): Float {
                val v = map[key] ?: return defValue
                return v as Float
            }

            override fun getBoolean(key: String?, defValue: Boolean): Boolean {
                val v = map[key] ?: return defValue
                return v as Boolean
            }

            override fun contains(key: String?): Boolean = map.containsKey(key)
            override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
                private val removals = LinkedHashSet<String>()
                override fun putString(key: String?, value: String?) = this
                override fun putStringSet(key: String?, values: MutableSet<String>?) = this
                override fun putInt(key: String?, value: Int) = this
                override fun putLong(key: String?, value: Long) = this
                override fun putFloat(key: String?, value: Float) = this
                override fun putBoolean(key: String?, value: Boolean) = this
                override fun remove(key: String?) = apply { if (key != null) removals.add(key) }
                override fun clear() = this
                override fun commit(): Boolean {
                    apply()
                    return true
                }
                override fun apply() {
                    for (k in removals) map.remove(k)
                }
            }

            override fun registerOnSharedPreferenceChangeListener(
                listener: SharedPreferences.OnSharedPreferenceChangeListener?
            ) = Unit

            override fun unregisterOnSharedPreferenceChangeListener(
                listener: SharedPreferences.OnSharedPreferenceChangeListener?
            ) = Unit
        }

        val prefs = AppPrefs(raw)
        val cfg = prefs.loadConfig()

        assertEquals(AppPrefs.DEFAULT_RIDER_CALLSIGN, cfg.riderCallsign)
        assertFalse(cfg.onboardingCompleted)
        assertEquals(TransportPreset.AUTO_SMART, cfg.transportPreset)
        assertEquals(MicMode.VOX, cfg.micMode)
        assertEquals(AppPrefs.DEFAULT_DIRECT_IP_PORT, cfg.directIpPort)
        assertFalse(raw.contains("vox_threshold_db"))
        assertFalse(raw.contains("onboarding_completed"))
        assertFalse(raw.contains("rider_callsign"))
    }
}
