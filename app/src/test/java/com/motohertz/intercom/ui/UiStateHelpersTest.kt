package com.motohertz.intercom.ui

import com.motohertz.intercom.core.PacketProtocol
import com.motohertz.intercom.core.QrPayloadCodec
import com.motohertz.intercom.data.AppPrefs
import com.motohertz.intercom.data.MicMode
import com.motohertz.intercom.data.RecentRoom
import com.motohertz.intercom.domain.AudioRouteInfo
import com.motohertz.intercom.domain.Participant
import com.motohertz.intercom.domain.ParticipantRole
import com.motohertz.intercom.domain.QuickFixAction
import com.motohertz.intercom.domain.RoomSessionManager
import com.motohertz.intercom.domain.RoomUiState
import com.motohertz.intercom.domain.RouteDeviceType
import com.motohertz.intercom.domain.TransportHealth
import com.motohertz.intercom.transport.TransportId
import com.motohertz.intercom.ui.screens.ActiveRoomHelpers
import com.motohertz.intercom.ui.screens.JoinRoomHelpers
import com.motohertz.intercom.ui.screens.LobbyHelpers
import com.motohertz.intercom.ui.screens.OnboardingHelpers
import com.motohertz.intercom.ui.screens.RoomCreationHelpers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class UiStateHelpersTest {

    @Test
    fun onboardingCallsignSanitizationAndFallback() {
        assertEquals("Alex", OnboardingHelpers.sanitizeCallsignInput("Alex\n"))
        assertEquals(
            AppPrefs.MAX_CALLSIGN_LEN,
            OnboardingHelpers.sanitizeCallsignInput("VeryLongRiderCallsign12345").length
        )
        assertEquals(AppPrefs.DEFAULT_RIDER_CALLSIGN, OnboardingHelpers.resolveFinalCallsign("   "))
        assertEquals("Sarah", OnboardingHelpers.resolveFinalCallsign("  Sarah  "))
    }

    @Test
    fun roomCreationPinGenerationAndValidation() {
        val deterministic = Random(42)
        repeat(20) {
            val pin = RoomCreationHelpers.generateRandomPin(deterministic)
            assertTrue("Generated PIN should be valid 4 digits: $pin", RoomCreationHelpers.isValidPin(pin))
            assertTrue("Generated PIN should be >= 1000: $pin", pin.toInt() >= 1000)
        }

        assertEquals("4829", RoomCreationHelpers.sanitizePinInput("4a8-2b999"))
        assertFalse(RoomCreationHelpers.isValidPin("123"))
        assertFalse(RoomCreationHelpers.isValidPin("12a4"))
        assertTrue(RoomCreationHelpers.isValidPin("0042"))

        assertEquals("Alex's Ride", RoomCreationHelpers.resolveRoomName("   ", "Alex"))
        assertEquals("Sunday Tour", RoomCreationHelpers.resolveRoomName("  Sunday Tour  ", "Alex"))
    }

    @Test
    fun joinRoomRejectionFormattingAndHints() {
        val custom = RoomSessionManager.JoinRejectionEvent(
            reasonCode = PacketProtocol.REJECT_WRONG_PIN,
            message = "Wrong PIN",
            timestampMs = 100L
        )
        assertEquals("Wrong PIN", JoinRoomHelpers.formatJoinRejectionMessage(custom))

        val emptyFull = RoomSessionManager.JoinRejectionEvent(
            reasonCode = PacketProtocol.REJECT_ROOM_FULL,
            message = "",
            timestampMs = 100L
        )
        assertTrue(JoinRoomHelpers.formatJoinRejectionMessage(emptyFull).contains("Room Full"))

        val hints = JoinRoomHelpers.buildManualHints(" 192.168.43.1 ", "45680", " abcd ")
        assertEquals("192.168.43.1", hints.lanHostIp)
        assertEquals(45680, hints.lanPort)
        assertEquals("ABCD", hints.internetRoomCode)

        val fallbackPortHints = JoinRoomHelpers.buildManualHints("10.0.0.1", "bad")
        assertEquals(QrPayloadCodec.DEFAULT_LAN_PORT, fallbackPortHints.lanPort)
    }

    @Test
    fun lobbyQuickReconnectFormatting() {
        val recentClient = RecentRoom(
            roomPin = "4829",
            roomName = "Sunday Ride",
            partnerName = "Sarah",
            wasHost = false,
            lastTransport = TransportId.WIFI_DIRECT
        )
        assertEquals("Sunday Ride", LobbyHelpers.formatQuickReconnectTitle(recentClient))
        assertEquals("PIN 4829 · with Sarah · Wi-Fi Direct", LobbyHelpers.formatQuickReconnectSubtitle(recentClient))
        assertEquals("Rejoin", LobbyHelpers.quickReconnectButtonLabel(recentClient))

        val recentHost = RecentRoom(
            roomPin = "99",
            roomName = "",
            partnerName = "Marco",
            wasHost = true,
            lastTransport = TransportId.LAN_UDP
        )
        assertEquals("Marco", LobbyHelpers.formatQuickReconnectTitle(recentHost))
        assertEquals("Rehost", LobbyHelpers.quickReconnectButtonLabel(recentHost))
    }

    @Test
    fun activeRoomAdaptiveRosterLayoutAndSorting() {
        assertEquals(ActiveRoomHelpers.RosterLayoutMode.SOLO_WAITING, ActiveRoomHelpers.selectRosterLayout(0))
        assertEquals(ActiveRoomHelpers.RosterLayoutMode.SOLO_WAITING, ActiveRoomHelpers.selectRosterLayout(1))
        assertEquals(ActiveRoomHelpers.RosterLayoutMode.DUO_HERO, ActiveRoomHelpers.selectRosterLayout(2))
        assertEquals(ActiveRoomHelpers.RosterLayoutMode.GROUP_GRID, ActiveRoomHelpers.selectRosterLayout(3))
        assertEquals(ActiveRoomHelpers.RosterLayoutMode.GROUP_GRID, ActiveRoomHelpers.selectRosterLayout(6))

        val participants = listOf(
            Participant(peerId = 3, displayName = "Marco", role = ParticipantRole.RIDER, isSelf = false),
            Participant(peerId = 1, displayName = "HostRider", role = ParticipantRole.HOST, isSelf = false),
            Participant(peerId = 2, displayName = "Me", role = ParticipantRole.PILLION, isSelf = true)
        )
        val sorted = ActiveRoomHelpers.sortParticipantsForDisplay(participants)
        assertEquals(listOf(2, 1, 3), sorted.map { it.peerId })
    }

    @Test
    fun activeRoomStatusPriorityAndQuickFixVisibility() {
        val onCall = Participant(
            peerId = 1,
            displayName = "Sarah",
            isTalking = true,
            isMuted = true,
            isOnCall = true,
            isReconnecting = true
        )
        assertEquals("ON CALL", ActiveRoomHelpers.participantStatusLabel(onCall))

        val muted = Participant(peerId = 1, displayName = "Sarah", isTalking = true, isMuted = true)
        assertEquals("MUTED", ActiveRoomHelpers.participantStatusLabel(muted))

        val speaking = Participant(peerId = 1, displayName = "Sarah", isTalking = true)
        assertEquals("SPEAKING", ActiveRoomHelpers.participantStatusLabel(speaking))

        val idleVox = Participant(peerId = 1, displayName = "Sarah", micMode = MicMode.VOX)
        assertEquals("READY (VOX)", ActiveRoomHelpers.participantStatusLabel(idleVox))

        assertEquals("4 8 2 9", ActiveRoomHelpers.formatPinSpaced("4829"))

        val btRoute = AudioRouteInfo(
            deviceType = RouteDeviceType.BLUETOOTH_SCO,
            isBluetoothConnected = true
        )
        assertEquals("BT TWS", ActiveRoomHelpers.shortOutputRouteLabel(btRoute))

        val hostWithPeers = RoomUiState(
            isHost = true,
            participants = listOf(
                Participant(peerId = 1, displayName = "Host", isSelf = true),
                Participant(peerId = 2, displayName = "Pillion", isSelf = false)
            ),
            transportHealth = TransportHealth.RECONNECTING,
            quickFixes = listOf(QuickFixAction.ENABLE_WIFI)
        )
        assertTrue(ActiveRoomHelpers.shouldConfirmLeave(hostWithPeers))
        assertTrue(ActiveRoomHelpers.shouldShowInlineQuickFix(hostWithPeers))

        val hostAlone = hostWithPeers.copy(
            participants = listOf(Participant(peerId = 1, displayName = "Host", isSelf = true)),
            transportHealth = TransportHealth.OPTIMAL
        )
        assertFalse(ActiveRoomHelpers.shouldConfirmLeave(hostAlone))
        assertFalse(ActiveRoomHelpers.shouldShowInlineQuickFix(hostAlone))
    }
}
