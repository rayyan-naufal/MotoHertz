package com.motohertz.intercom

import com.motohertz.intercom.core.PacketProtocol
import com.motohertz.intercom.data.MicMode
import com.motohertz.intercom.domain.AudioMeterState
import com.motohertz.intercom.domain.EarconType
import com.motohertz.intercom.domain.Participant
import com.motohertz.intercom.domain.ParticipantRole
import com.motohertz.intercom.domain.QuickFixAction
import com.motohertz.intercom.domain.RiderAvatars
import com.motohertz.intercom.domain.RoomUiState
import com.motohertz.intercom.domain.SessionPhase
import com.motohertz.intercom.domain.SignalQuality
import com.motohertz.intercom.domain.ThermalTier
import com.motohertz.intercom.domain.WindFilterLevel
import com.motohertz.intercom.transport.TransportId
import com.motohertz.intercom.transport.TransportPreset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DomainModelsTest {

    @Test
    fun thermalTierHysteresisPreventsFlapping() {
        // Starts NORMAL, stays NORMAL below 40.0C
        assertEquals(ThermalTier.NORMAL, ThermalTier.evaluate(ThermalTier.NORMAL, 39.9f))
        // Crosses >= 40.0C -> WARM
        assertEquals(ThermalTier.WARM, ThermalTier.evaluate(ThermalTier.NORMAL, 40.0f))
        // Holds WARM in hysteresis band (38.6..42.9C)
        assertEquals(ThermalTier.WARM, ThermalTier.evaluate(ThermalTier.WARM, 39.0f))
        assertEquals(ThermalTier.WARM, ThermalTier.evaluate(ThermalTier.WARM, 38.6f))
        // Cools <= 38.5C -> NORMAL
        assertEquals(ThermalTier.NORMAL, ThermalTier.evaluate(ThermalTier.WARM, 38.5f))

        // Crosses >= 43.0C -> ECO
        assertEquals(ThermalTier.ECO, ThermalTier.evaluate(ThermalTier.WARM, 43.0f))
        // Holds ECO in hysteresis band (41.1..42.9C)
        assertEquals(ThermalTier.ECO, ThermalTier.evaluate(ThermalTier.ECO, 41.5f))
        // Cools <= 41.0C -> drops back to WARM (not straight to NORMAL while > 38.5C)
        assertEquals(ThermalTier.WARM, ThermalTier.evaluate(ThermalTier.ECO, 41.0f))
        // Rapid drop <= 38.5C from ECO -> directly NORMAL
        assertEquals(ThermalTier.NORMAL, ThermalTier.evaluate(ThermalTier.ECO, 38.0f))

        // Android OS Thermal HAL overrides independently of battery temp
        assertEquals(
            ThermalTier.WARM,
            ThermalTier.evaluate(ThermalTier.NORMAL, 34.0f, osThermalModerate = true)
        )
        assertEquals(
            ThermalTier.ECO,
            ThermalTier.evaluate(ThermalTier.NORMAL, 34.0f, osThermalSevere = true)
        )
    }

    @Test
    fun participantThermalChipStrictlyHiddenBelow40CAndSignalQualityMapsRtt() {
        val coolRider = Participant(
            peerId = 1,
            displayName = "Alex",
            role = ParticipantRole.HOST,
            isSelf = true,
            rttMs = 18,
            tempCelsius = 39.9f
        )
        assertFalse(coolRider.showThermalChip)
        assertEquals(SignalQuality.EXCELLENT, coolRider.signalQuality)

        val warmRider = coolRider.copy(tempCelsius = 40.5f, rttMs = 85)
        assertTrue(warmRider.isWarm)
        assertFalse(warmRider.isThermalEco)
        assertTrue(warmRider.showThermalChip)
        assertEquals(SignalQuality.GOOD, SignalQuality.fromRttMs(85))
        assertEquals(SignalQuality.FAIR, SignalQuality.fromRttMs(180))
        assertEquals(SignalQuality.POOR, SignalQuality.fromRttMs(320))
        assertEquals(SignalQuality.UNKNOWN, SignalQuality.fromRttMs(null))
    }

    @Test
    fun audioMeterNormalizationAndSpecCatalogCompleteness() {
        val meter = AudioMeterState(
            rmsDbfs = -36f,
            peakDbfs = 0f,
            voxThresholdDbfs = -36f,
            noiseFloorDbfs = -72f,
            effectiveThresholdDbfs = -18f,
            isGateOpen = true,
            isWindFiltered = true
        )
        assertEquals(0.5f, meter.normalizedRms(), 0.001f)
        assertEquals(1.0f, meter.normalizedPeak(), 0.001f)
        assertEquals(0.0f, meter.normalizedNoiseFloor(), 0.001f)
        assertEquals(0.75f, meter.normalizedEffectiveThreshold(), 0.001f)

        // Exact spec catalog counts
        assertEquals(4, WindFilterLevel.entries.size)
        assertEquals(170, WindFilterLevel.MEDIUM.cutoffHz)
        assertEquals(9, EarconType.entries.size)
        assertEquals(12, QuickFixAction.entries.size)
        assertEquals(6, RiderAvatars.PRESETS.size)
        assertEquals(RiderAvatars.PRESETS[0], RiderAvatars.byId(-5))
        assertEquals(RiderAvatars.PRESETS[0], RiderAvatars.byId(99))
    }

    @Test
    fun roomUiStateAndTransportContractsWorkCleanly() {
        val self = Participant(peerId = 1, displayName = "Alex", isSelf = true, isTalking = false)
        val partner = Participant(peerId = 2, displayName = "Sarah", isSelf = false, isTalking = true)

        val state = RoomUiState(
            phase = SessionPhase.ACTIVE,
            roomName = "Sunday Ride",
            roomPin = "4829",
            participants = listOf(self, partner),
            localMicMode = MicMode.VOX
        )

        assertTrue(state.isSessionActive)
        assertEquals(1, state.connectedPeerCount)
        assertEquals(2, state.totalRiderCount)
        assertEquals(listOf(partner), state.activeSpeakers)
        assertFalse(state.showThermalChip)

        assertEquals(TransportId.LAN_UDP, TransportId.fromCode(PacketProtocol.TRANSPORT_CODE_LAN))
        assertEquals(TransportId.WIFI_DIRECT, TransportId.fromCode(PacketProtocol.TRANSPORT_CODE_WIFI_DIRECT))
        assertEquals(TransportId.BLUETOOTH_RFCOMM, TransportId.fromCode(PacketProtocol.TRANSPORT_CODE_BLUETOOTH))
        assertEquals(TransportId.INTERNET_RELAY, TransportId.fromCode(PacketProtocol.TRANSPORT_CODE_INTERNET))
        assertNull(TransportId.fromCode(99))

        assertEquals(7, TransportPreset.userSelectablePresets.size)
        assertEquals(MicMode.PTT, MicMode.fromWireCode(PacketProtocol.MIC_MODE_CODE_PTT))
        assertEquals(MicMode.VOX, MicMode.fromWireCode(PacketProtocol.MIC_MODE_CODE_VOX))
        assertEquals(MicMode.OPEN_MIC, MicMode.fromWireCode(PacketProtocol.MIC_MODE_CODE_OPEN_MIC))
    }
}
