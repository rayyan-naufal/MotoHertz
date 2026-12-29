package com.motohertz.intercom

import com.motohertz.intercom.audio.AudioOutputMode
import com.motohertz.intercom.audio.MicInputMode
import com.motohertz.intercom.core.QrPayloadCodec
import com.motohertz.intercom.data.IntercomConfig
import com.motohertz.intercom.data.MicMode
import com.motohertz.intercom.data.RecentRoom
import com.motohertz.intercom.data.RecentRoomCodec
import com.motohertz.intercom.domain.AudioMeterState
import com.motohertz.intercom.domain.AudioRouteInfo
import com.motohertz.intercom.domain.DiagnosticCode
import com.motohertz.intercom.domain.DiagnosticEvent
import com.motohertz.intercom.domain.DiagnosticSeverity
import com.motohertz.intercom.domain.EarconType
import com.motohertz.intercom.domain.NearbyRoomInfo
import com.motohertz.intercom.domain.Participant
import com.motohertz.intercom.domain.ParticipantRole
import com.motohertz.intercom.domain.QuickFixAction
import com.motohertz.intercom.domain.RidingMode
import com.motohertz.intercom.domain.RoomSessionManager
import com.motohertz.intercom.domain.RoomUiState
import com.motohertz.intercom.domain.RouteDeviceType
import com.motohertz.intercom.domain.SessionPhase
import com.motohertz.intercom.domain.ThermalTier
import com.motohertz.intercom.domain.TransportHealth
import com.motohertz.intercom.domain.WindFilterLevel
import com.motohertz.intercom.service.IntercomController
import com.motohertz.intercom.service.IntercomControllerHelpers
import com.motohertz.intercom.transport.TransportHints
import com.motohertz.intercom.transport.TransportId
import com.motohertz.intercom.transport.TransportPreset
import com.motohertz.intercom.transport.TransportRole
import com.motohertz.intercom.transport.TransportState
import com.motohertz.intercom.ui.OemBatteryHelper
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class IntercomControllerContractTest {

    @Test
    fun diagnosticsExport_formatsComprehensiveEnglishSummary() {
        val cfg = sampleConfig()
        val roomState = RoomUiState(
            phase = SessionPhase.ACTIVE,
            roomName = "Sunday Ride",
            roomPin = "4829",
            isHost = true,
            localPeerId = 1,
            activeTransport = TransportId.WIFI_DIRECT,
            transportState = TransportState.CONNECTED,
            transportHealth = TransportHealth.OPTIMAL,
            rttMs = 18,
            participants = listOf(
                Participant(
                    peerId = 1,
                    displayName = "Alex",
                    role = ParticipantRole.HOST,
                    isSelf = true,
                    micMode = MicMode.VOX,
                    batteryPct = 86
                ),
                Participant(
                    peerId = 2,
                    displayName = "Sarah",
                    role = ParticipantRole.RIDER,
                    isSelf = false,
                    micMode = MicMode.VOX,
                    rttMs = 18,
                    batteryPct = 79
                )
            ),
            localMicMode = MicMode.VOX,
            audioRouteInfo = AudioRouteInfo(
                activeMode = AudioOutputMode.AUTO,
                deviceType = RouteDeviceType.BLE_AUDIO,
                connectedTwsName = "Galaxy Buds2 Pro",
                displayDeviceName = "Galaxy Buds2 Pro",
                isBleAudio = true,
                isBluetoothConnected = true
            ),
            thermalTier = ThermalTier.WARM,
            localTempC = 40.6f,
            quickFixes = listOf(QuickFixAction.FIX_BATTERY_OPTIMIZATION)
        )
        val events = listOf(
            DiagnosticEvent(
                timestampMs = 1_700_000_000_000L,
                severity = DiagnosticSeverity.INFO,
                transport = TransportId.WIFI_DIRECT,
                code = DiagnosticCode.UPGRADE_PROMOTED,
                message = "Upgraded connection to Wi-Fi Direct"
            )
        )

        val report = IntercomControllerHelpers.formatDiagnosticsReport(
            roomState = roomState,
            config = cfg,
            diagnostics = events,
            appVersion = "1.0.0",
            deviceInfo = "Samsung SM-S901B (API 35)"
        )

        assertTrue(report.contains("=== MotoHertz Diagnostics ==="))
        assertTrue(report.contains("MotoHertz v1.0.0"))
        assertTrue(report.contains("room=\"Sunday Ride\", pin=4829, riders=2"))
        assertTrue(report.contains("Wi-Fi Direct"))
        assertTrue(report.contains("Galaxy Buds2 Pro"))
        assertTrue(report.contains("Medium (170Hz)"))
        assertTrue(report.contains("40.6°C"))
        assertTrue(report.contains("#1 Alex [Host] (YOU)"))
        assertTrue(report.contains("#2 Sarah [Rider]"))
        assertTrue(report.contains("Disable Battery Limit"))
        assertTrue(report.contains("UPGRADE_PROMOTED"))
    }

    @Test
    fun recentRoomRecording_buildsNormalizesAndUpsertsCleanly() {
        val hints = TransportHints(
            roomName = "Bandung Run",
            hostName = "Alex",
            lanHostIp = "192.168.43.1",
            lanPort = 45679,
            btMacAddress = "aa:bb:cc:dd:ee:ff",
            internetRoomCode = "ride99"
        )
        val first = IntercomControllerHelpers.buildRecentRoom(
            roomPin = "4829",
            roomName = "Bandung Run",
            partnerName = "",
            wasHost = true,
            activeTransport = TransportId.LAN_UDP,
            hints = hints,
            connectedAtMs = 1_000L
        )
        val enriched = IntercomControllerHelpers.buildRecentRoom(
            roomPin = "4829",
            roomName = "Bandung Run",
            partnerName = "Sarah",
            wasHost = true,
            activeTransport = TransportId.LAN_UDP,
            hints = hints,
            connectedAtMs = 2_000L
        )

        val list1 = RecentRoomCodec.upsert(emptyList(), first)
        val list2 = RecentRoomCodec.upsert(list1, enriched)
        val roundTripped = RecentRoomCodec.decodeList(RecentRoomCodec.encodeList(list2))

        assertEquals(1, roundTripped.size)
        assertEquals("4829", roundTripped[0].roomPin)
        assertEquals("Bandung Run", roundTripped[0].roomName)
        assertEquals("Sarah", roundTripped[0].partnerName)
        assertEquals("AA:BB:CC:DD:EE:FF", roundTripped[0].btAddress)
        assertEquals("RIDE99", roundTripped[0].internetRoomCode)
        assertEquals(TransportId.LAN_UDP, roundTripped[0].lastTransport)
    }

    @Test
    fun micGainNormalization_acceptsBothLinearMultiplierAndPercentage() {
        assertEquals(50, IntercomControllerHelpers.normalizeMicGainToPercent(0.5f))
        assertEquals(120, IntercomControllerHelpers.normalizeMicGainToPercent(1.2f))
        assertEquals(250, IntercomControllerHelpers.normalizeMicGainToPercent(2.5f))
        assertEquals(300, IntercomControllerHelpers.normalizeMicGainToPercent(4.0f))

        assertEquals(120, IntercomControllerHelpers.normalizeMicGainToPercent(120f))
        assertEquals(200, IntercomControllerHelpers.normalizeMicGainToPercent(200f))
        assertEquals(50, IntercomControllerHelpers.normalizeMicGainToPercent(20f))
        assertEquals(300, IntercomControllerHelpers.normalizeMicGainToPercent(500f))
        assertEquals(120, IntercomControllerHelpers.normalizeMicGainToPercent(Float.NaN))
    }

    @Test
    fun nearbyRoomAndQrHints_derivePassphraseAndCopyTransportFields() {
        val nearby = NearbyRoomInfo(
            id = "p2p:DIRECT-MH-4829K2",
            roomName = "Morning Ride",
            hostName = "Alex",
            roomPin = "4829",
            transport = TransportId.WIFI_DIRECT,
            p2pSsid = "DIRECT-MH-4829K2",
            p2pSalt = "Ab9Z"
        )
        val hints = IntercomControllerHelpers.buildHintsForNearbyRoom(nearby, "4829")
        assertEquals("DIRECT-MH-4829K2", hints.p2pSsid)
        assertEquals(QrPayloadCodec.deriveP2pPassphrase("4829", "Ab9Z"), hints.p2pPassphrase)

        val qrPayload = QrPayloadCodec.JoinPayload(
            pin = "7391",
            roomName = "Touring",
            hostName = "Sarah",
            p2pSsid = "DIRECT-MH-7391X1",
            p2pPassphrase = "PassWord1234",
            lanIp = "192.168.43.1",
            lanPort = 45679,
            btAddress = "11:22:33:44:55:66",
            internetRoomCode = "TOURING1",
            internetRelayUrl = "udp://relay.example.com:45690"
        )
        val qrHints = IntercomControllerHelpers.buildHintsFromQr(qrPayload)
        assertEquals("192.168.43.1", qrHints.lanHostIp)
        assertEquals("11:22:33:44:55:66", qrHints.btMacAddress)
        assertEquals("TOURING1", qrHints.internetRoomCode)
        assertEquals("udp://relay.example.com:45690", qrHints.internetRelayUrl)
    }

    @Test
    fun transportHealth_mapsStatesDeterministically() {
        assertEquals(
            TransportHealth.IDLE,
            IntercomControllerHelpers.computeTransportHealth(
                SessionPhase.LOBBY, TransportState.CONNECTED, 0, true, 12
            )
        )
        assertEquals(
            TransportHealth.OPTIMAL,
            IntercomControllerHelpers.computeTransportHealth(
                SessionPhase.ACTIVE, TransportState.CONNECTED, 1, false, 24
            )
        )
        assertEquals(
            TransportHealth.DEGRADED,
            IntercomControllerHelpers.computeTransportHealth(
                SessionPhase.ACTIVE, TransportState.CONNECTED, 1, false, 260
            )
        )
        assertEquals(
            TransportHealth.RECONNECTING,
            IntercomControllerHelpers.computeTransportHealth(
                SessionPhase.ACTIVE, TransportState.SEARCHING, 1, false, null
            )
        )
        assertEquals(
            TransportHealth.RECONNECTING,
            IntercomControllerHelpers.computeTransportHealth(
                SessionPhase.CONNECTING, TransportState.CONNECTED, 0, false, null
            )
        )
        assertEquals(
            TransportHealth.ERROR,
            IntercomControllerHelpers.computeTransportHealth(
                SessionPhase.ACTIVE, TransportState.ERROR, 0, false, null
            )
        )
    }

    @Test
    fun oemBatteryHelper_detectsSamsungXiaomiAndGeneric() {
        assertEquals(
            OemBatteryHelper.OemFamily.SAMSUNG_ONE_UI,
            OemBatteryHelper.detectOem(manufacturer = "samsung", brand = "samsung")
        )
        assertEquals(
            OemBatteryHelper.OemFamily.XIAOMI_HYPEROS,
            OemBatteryHelper.detectOem(manufacturer = "Xiaomi", brand = "Redmi")
        )
        assertEquals(
            OemBatteryHelper.OemFamily.XIAOMI_HYPEROS,
            OemBatteryHelper.detectOem(manufacturer = "Xiaomi", brand = "POCO")
        )
        assertEquals(
            OemBatteryHelper.OemFamily.GENERIC,
            OemBatteryHelper.detectOem(manufacturer = "Google", brand = "google")
        )
        assertTrue(
            OemBatteryHelper.getSurvivalGuide(OemBatteryHelper.OemFamily.SAMSUNG_ONE_UI)
                .headline.contains("Samsung")
        )
        assertTrue(
            OemBatteryHelper.getSurvivalGuide(OemBatteryHelper.OemFamily.XIAOMI_HYPEROS)
                .primaryActionLabel.contains("Autostart")
        )
    }

    @Test
    fun controllerContract_fakeImplementationSatisfiesAllUiMethods() {
        val fake = FakeIntercomController(sampleConfig())
        fake.createRoom("Test Ride", "4829")
        assertEquals(SessionPhase.ACTIVE, fake.roomState.value.phase)
        assertEquals("4829", fake.roomState.value.roomPin)

        fake.toggleMute()
        assertTrue(fake.roomState.value.isMuted)

        fake.setRidingMode(RidingMode.POCKET_LOCK)
        assertEquals(RidingMode.POCKET_LOCK, fake.roomState.value.ridingMode)

        fake.leaveRoom()
        assertEquals(SessionPhase.LOBBY, fake.roomState.value.phase)
    }

    private fun sampleConfig(): IntercomConfig = IntercomConfig(
        role = TransportRole.HOST,
        roomPin = "4829",
        transportPreset = TransportPreset.AUTO_SMART,
        micMode = MicMode.VOX,
        voxThresholdDb = -34,
        voxHangoverMs = 900,
        micGainPercent = 120,
        keepVoiceChannelOpen = true,
        audioOutputMode = AudioOutputMode.AUTO,
        soundCuesEnabled = true,
        hwNoiseSuppressor = true,
        hwEchoCanceler = true,
        hwAutoGain = true,
        btPeerAddress = "",
        btPeerName = "",
        directIpHost = "",
        directIpPort = 45679,
        riderCallsign = "Alex",
        roomName = "Sunday Ride",
        windFilterLevel = WindFilterLevel.MEDIUM,
        adaptiveWindFloor = true
    )

    private class FakeIntercomController(initialConfig: IntercomConfig) : IntercomController {
        override val roomState = MutableStateFlow(RoomUiState())
        override val meterState = MutableStateFlow(AudioMeterState())
        override val diagnostics = MutableStateFlow<List<DiagnosticEvent>>(emptyList())
        override val nearbyRooms = MutableStateFlow<List<NearbyRoomInfo>>(emptyList())
        override val audioRoute = MutableStateFlow(AudioRouteInfo())
        override val config = MutableStateFlow(initialConfig)
        override val isMicLoopbackRunning = MutableStateFlow(false)
        override val isAutoCalibratingVox = MutableStateFlow(false)
        override val joinRejection: StateFlow<RoomSessionManager.JoinRejectionEvent?> =
            MutableStateFlow(null)

        override fun createRoom(roomName: String, pin: String, preset: TransportPreset?) {
            roomState.value = roomState.value.copy(
                phase = SessionPhase.ACTIVE,
                roomName = roomName,
                roomPin = pin,
                isHost = true
            )
        }

        override fun joinRoom(pin: String, hints: TransportHints, roomName: String) {
            roomState.value = roomState.value.copy(
                phase = SessionPhase.CONNECTING,
                roomName = roomName,
                roomPin = pin,
                isHost = false
            )
        }

        override fun joinFromQr(payload: QrPayloadCodec.JoinPayload) = joinRoom(payload.pin)
        override fun joinNearbyRoom(room: NearbyRoomInfo, pinOverride: String) = joinRoom(pinOverride)
        override fun quickReconnect(recent: RecentRoom) = createRoom(recent.roomName, recent.roomPin)
        override fun leaveRoom() {
            roomState.value = roomState.value.copy(phase = SessionPhase.LOBBY)
        }

        override fun retryConnection() = Unit
        override fun setLobbyRadarActive(active: Boolean) = Unit
        override fun refreshNearbyRooms() = Unit
        override fun startMicLoopbackTest() { isMicLoopbackRunning.value = true }
        override fun stopMicLoopbackTest() { isMicLoopbackRunning.value = false }
        override fun setMeterUiVisible(visible: Boolean) = Unit
        override fun setMicMode(mode: MicMode) {
            roomState.value = roomState.value.copy(localMicMode = mode)
        }

        override fun toggleMute() = setMuted(!roomState.value.isMuted)
        override fun setMuted(muted: Boolean) {
            roomState.value = roomState.value.copy(isMuted = muted)
        }

        override fun setPttPressed(pressed: Boolean) {
            roomState.value = roomState.value.copy(isPttPressed = pressed)
        }

        override fun sendNudge(targetPeerId: Int) = Unit
        override fun cycleMicMode() = setMicMode(roomState.value.localMicMode.next())
        override fun updateOutputMode(mode: AudioOutputMode) = Unit
        override fun updateMicInputMode(mode: MicInputMode) = Unit
        override fun setKeepCommModeOpen(enabled: Boolean) = Unit
        override fun updateWindFilter(level: WindFilterLevel) = Unit
        override fun updateVoxThresholdDbfs(dbfs: Float) = Unit
        override fun updateVoxHangoverMs(ms: Int) = Unit
        override fun updateAdaptiveWindFloor(enabled: Boolean) = Unit
        override fun updateMicGain(gain: Float) = Unit
        override fun startAutoSetVoxFloor() = Unit
        override fun playEarconPreview(type: EarconType) = Unit
        override fun setRidingMode(mode: RidingMode) {
            roomState.value = roomState.value.copy(ridingMode = mode)
        }

        override fun handleVolumeDownKey(isDown: Boolean): Boolean = false
        override fun updateProfile(riderName: String, avatarId: Int) = Unit
        override fun updateSettings(block: (IntercomConfig) -> IntercomConfig) {
            config.value = block(config.value)
        }

        override fun dismissNudgeBanner() = Unit
        override fun clearJoinRejection() = Unit
        override fun exportDiagnosticsText(): String =
            IntercomControllerHelpers.formatDiagnosticsReport(
                roomState.value,
                config.value,
                diagnostics.value
            )
    }
}
