package com.motohertz.intercom

import com.motohertz.intercom.core.PacketProtocol
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PacketProtocolTest {

    @Test
    fun headerLayoutIsExact12ByteBigEndianAndPreservesAllFlags() {
        val payload = byteArrayOf(1, 2, 3, -4, 127, -128)
        val allFlags = (
            PacketProtocol.FLAG_TALKING.toInt() or
                PacketProtocol.FLAG_END_OF_TALK.toInt() or
                PacketProtocol.FLAG_RELAYED.toInt() or
                PacketProtocol.FLAG_URGENT.toInt() or
                PacketProtocol.FLAG_SUPER_FRAME_40MS.toInt() or
                PacketProtocol.FLAG_ENCRYPTED.toInt() or
                PacketProtocol.FLAG_SAMPLE_RATE_8K.toInt()
            ).toByte()

        val packet = PacketProtocol.Packet(
            type = PacketProtocol.TYPE_AUDIO_ADPCM,
            flags = allFlags,
            senderId = 0xBEEF,
            seq = 0xCAFE,
            timestampMs = 0x12345678,
            payload = payload
        )

        val encoded = PacketProtocol.encode(packet)
        assertEquals(12, PacketProtocol.HEADER_SIZE)
        assertEquals(12 + payload.size, encoded.size)
        // Verify exact big-endian byte offsets
        assertEquals(0x4D.toByte(), encoded[0]) // magic
        assertEquals(0x02.toByte(), encoded[1]) // version = 2
        assertEquals(PacketProtocol.TYPE_AUDIO_ADPCM, encoded[2])
        assertEquals(allFlags, encoded[3])
        assertEquals(0xBE.toByte(), encoded[4]) // senderId hi
        assertEquals(0xEF.toByte(), encoded[5]) // senderId lo
        assertEquals(0xCA.toByte(), encoded[6]) // seq hi
        assertEquals(0xFE.toByte(), encoded[7]) // seq lo
        assertEquals(0x12.toByte(), encoded[8]) // timestampMs byte 3
        assertEquals(0x34.toByte(), encoded[9]) // timestampMs byte 2
        assertEquals(0x56.toByte(), encoded[10]) // timestampMs byte 1
        assertEquals(0x78.toByte(), encoded[11]) // timestampMs byte 0

        val decoded = PacketProtocol.decode(encoded)
        assertNotNull(decoded)
        assertEquals(packet, decoded)
        assertTrue(decoded!!.isTalking)
        assertTrue(decoded.isEndOfTalk)
        assertTrue(decoded.isRelayed)
        assertTrue(decoded.isUrgent)
        assertTrue(decoded.isSuperFrame40Ms)
        assertTrue(decoded.isEncrypted)
        assertTrue(decoded.isSampleRate8k)
        assertEquals(0xBEEF, decoded.senderId)
        assertEquals(0xCAFE, decoded.seq)
        assertEquals(0x12345678, decoded.timestampMs)
    }

    @Test
    fun all11PacketTypesRoundTripWireHeaderCleanly() {
        val allTypes = listOf(
            PacketProtocol.TYPE_AUDIO_ADPCM,
            PacketProtocol.TYPE_AUDIO_OPUS,
            PacketProtocol.TYPE_HELLO,
            PacketProtocol.TYPE_JOIN_ACK,
            PacketProtocol.TYPE_JOIN_REJECT,
            PacketProtocol.TYPE_ROOM_ROSTER,
            PacketProtocol.TYPE_PEER_STATE,
            PacketProtocol.TYPE_NUDGE,
            PacketProtocol.TYPE_PING,
            PacketProtocol.TYPE_PONG,
            PacketProtocol.TYPE_BYE
        )
        assertEquals(11, allTypes.size)
        assertEquals(11, allTypes.toSet().size)

        for ((idx, type) in allTypes.withIndex()) {
            assertTrue(PacketProtocol.isValidType(type))
            val pkt = PacketProtocol.Packet(
                type = type,
                flags = PacketProtocol.FLAG_URGENT,
                senderId = idx + 1,
                seq = 100 + idx,
                timestampMs = 50_000 + idx,
                payload = byteArrayOf(idx.toByte(), (idx * 3).toByte())
            )
            val bytes = PacketProtocol.encode(pkt)
            val decoded = PacketProtocol.decode(bytes)
            assertEquals("Failed round-trip for packet type $type", pkt, decoded)
        }
    }

    @Test
    fun zeroAllocAudioPathEncodeAndDecodeHeaderWithRelayedMark() {
        val adpcmFrame = ByteArray(164) { i -> ((i * 7) and 0xFF).toByte() }
        val wireBuf = ByteArray(PacketProtocol.MAX_PACKET_SIZE)
        val header = PacketProtocol.PacketHeader()

        val written = PacketProtocol.encodeAudioInto(
            dest = wireBuf,
            senderId = 3,
            seq = 65535,
            timestampMs = 987_654,
            flags = (PacketProtocol.FLAG_TALKING.toInt() or PacketProtocol.FLAG_SUPER_FRAME_40MS.toInt()).toByte(),
            adpcmData = adpcmFrame,
            adpcmOffset = 0,
            adpcmLength = adpcmFrame.size,
            destOffset = 4 // verify non-zero offset support too (e.g. relay envelope prefix)
        )
        assertEquals(12 + 164, written)

        assertTrue(PacketProtocol.decodeHeader(wireBuf, written, header, offset = 4))
        assertEquals(PacketProtocol.TYPE_AUDIO_ADPCM, header.type)
        assertEquals(3, header.senderId)
        assertEquals(65535, header.seq)
        assertEquals(987_654, header.timestampMs)
        assertTrue(header.isTalking)
        assertTrue(header.isSuperFrame40Ms)
        assertFalse(header.isRelayed)
        assertEquals(4 + 12, header.payloadOffset)
        assertEquals(164, header.payloadLength)

        val extracted = wireBuf.copyOfRange(header.payloadOffset, header.payloadOffset + header.payloadLength)
        assertArrayEquals(adpcmFrame, extracted)

        // In-place Host relay flag stamping
        PacketProtocol.markRelayedInPlace(wireBuf, offset = 4)
        assertTrue(PacketProtocol.decodeHeader(wireBuf, written, header, offset = 4))
        assertTrue(header.isRelayed)
        assertTrue(header.isTalking)
    }

    @Test
    fun decodeAndDecodeHeaderRejectMalformedTruncatedAndOversizedPackets() {
        val valid = PacketProtocol.encode(
            PacketProtocol.Packet(type = PacketProtocol.TYPE_PING, senderId = 1, seq = 7)
        )
        val header = PacketProtocol.PacketHeader()

        // Too short / invalid bounds
        assertNull(PacketProtocol.decode(ByteArray(0)))
        assertNull(PacketProtocol.decode(ByteArray(11)))
        assertNull(PacketProtocol.decode(valid, length = 11))
        assertNull(PacketProtocol.decode(valid, length = valid.size + 1))
        assertFalse(PacketProtocol.decodeHeader(ByteArray(11), 11, header))
        assertFalse(PacketProtocol.decodeHeader(valid, valid.size, header, offset = -1))
        assertFalse(PacketProtocol.decodeHeader(valid, valid.size, header, offset = 1))

        // Bad magic
        val badMagic = valid.copyOf().apply { this[0] = 0x00 }
        assertNull(PacketProtocol.decode(badMagic))
        assertFalse(PacketProtocol.decodeHeader(badMagic, badMagic.size, header))

        // Bad version (v1 rejected by v2 parser)
        val badVersionV1 = valid.copyOf().apply { this[1] = 0x01 }
        assertNull(PacketProtocol.decode(badVersionV1))
        assertFalse(PacketProtocol.decodeHeader(badVersionV1, badVersionV1.size, header))

        // Bad type
        val badTypeLow = valid.copyOf().apply { this[2] = 0x00 }
        val badTypeHigh = valid.copyOf().apply { this[2] = 0x0C }
        assertNull(PacketProtocol.decode(badTypeLow))
        assertNull(PacketProtocol.decode(badTypeHigh))

        // Oversized payload (> MAX_PAYLOAD_SIZE)
        val oversized = ByteArray(PacketProtocol.MAX_PACKET_SIZE + 1).apply {
            this[0] = PacketProtocol.MAGIC
            this[1] = PacketProtocol.VERSION
            this[2] = PacketProtocol.TYPE_AUDIO_ADPCM
        }
        assertNull(PacketProtocol.decode(oversized))
        assertFalse(PacketProtocol.decodeHeader(oversized, oversized.size, header))
    }

    @Test
    fun helloJoinAckAndJoinRejectPayloadsRoundTrip() {
        val tag = PacketProtocol.pinToSessionTag("4829")

        val hello = PacketProtocol.HelloPayload(
            sessionTag = tag,
            clientNonce = 0x5A5A1234,
            requestedPeerId = 4,
            avatarId = 2,
            capabilities = PacketProtocol.DEFAULT_CAPABILITIES,
            batteryPct = 87,
            callsign = "Sarah"
        )
        val helloBytes = PacketProtocol.buildHelloPayload(hello)
        val parsedHello = PacketProtocol.parseHelloPayload(helloBytes)
        assertEquals(hello, parsedHello)
        assertNull(PacketProtocol.parseHelloPayload(ByteArray(13)))
        assertNull(PacketProtocol.parseHelloPayload(helloBytes.copyOf(helloBytes.size - 1)))

        val ack = PacketProtocol.JoinAckPayload(
            sessionTag = tag,
            clientNonce = 0x5A5A1234,
            assignedPeerId = 2,
            maxPeers = 6,
            hostCapabilities = PacketProtocol.DEFAULT_CAPABILITIES,
            roomName = "Sunday Ride",
            hostName = "Rayyan"
        )
        val ackBytes = PacketProtocol.buildJoinAckPayload(ack)
        val parsedAck = PacketProtocol.parseJoinAckPayload(ackBytes)
        assertEquals(ack, parsedAck)

        // Empty room name allowed in JOIN_ACK
        val ackEmptyRoom = ack.copy(roomName = "")
        assertEquals(ackEmptyRoom, PacketProtocol.parseJoinAckPayload(PacketProtocol.buildJoinAckPayload(ackEmptyRoom)))
        assertNull(PacketProtocol.parseJoinAckPayload(ByteArray(12)))

        val rejectBytes = PacketProtocol.buildJoinRejectPayload(0x11223344, PacketProtocol.REJECT_ROOM_FULL)
        val parsedReject = PacketProtocol.parseJoinRejectPayload(rejectBytes)
        assertEquals(
            PacketProtocol.JoinRejectPayload(0x11223344, PacketProtocol.REJECT_ROOM_FULL),
            parsedReject
        )
        assertNull(PacketProtocol.parseJoinRejectPayload(ByteArray(4)))
    }

    @Test
    fun roomRosterMax6PeersRoundTripAndFitsCompactBudget() {
        val tag = PacketProtocol.pinToSessionTag("7788")
        val peers = (1..6).map { i ->
            PacketProtocol.RosterPeerRecord(
                peerId = i,
                stateFlags = PacketProtocol.packStateFlags(
                    isHost = (i == 1),
                    isMuted = (i == 2),
                    isTalking = (i == 3),
                    micModeCode = i % 3,
                    isOnCall = (i == 4),
                    isReconnecting = (i == 5),
                    isEcoMode = (i == 6),
                    isTwsConnected = true,
                    isPocketLocked = (i % 2 == 0)
                ),
                avatarId = i - 1,
                batteryPct = if (i == 6) PacketProtocol.BATTERY_UNKNOWN else 95 - i * 10,
                tempDeciC = if (i == 6) PacketProtocol.TEMP_UNAVAILABLE_DECI_C else (350 + i * 15).toShort(),
                rttMs = if (i == 1) PacketProtocol.RTT_UNKNOWN else 12 * i,
                transportCode = PacketProtocol.TRANSPORT_CODE_WIFI_DIRECT,
                callsign = "RiderNumber$i"
            )
        }
        val roster = PacketProtocol.RoomRosterPayload(
            sessionTag = tag,
            rosterVersion = 42,
            peers = peers
        )

        val bytes = PacketProtocol.buildRoomRosterPayload(roster)
        assertTrue("6-rider roster payload should stay compact (< 250 B), was ${bytes.size}", bytes.size < 250)

        val parsed = PacketProtocol.parseRoomRosterPayload(bytes)
        assertNotNull(parsed)
        assertEquals(roster, parsed)
        assertEquals(6, parsed!!.peers.size)
        assertTrue(parsed.peers[0].isHost)
        assertTrue(parsed.peers[1].isMuted)
        assertTrue(parsed.peers[2].isTalking)
        assertTrue(parsed.peers[3].isOnCall)
        assertTrue(parsed.peers[4].isReconnecting)
        assertTrue(parsed.peers[5].isEcoMode)
        assertNull(parsed.peers[5].batteryPctOrNull)
        assertNull(parsed.peers[5].tempCelsius)
        assertNull(parsed.peers[0].rttMsOrNull)
        assertEquals(36.5f, parsed.peers[0].tempCelsius!!, 0.05f)

        // Truncated roster rejected
        assertNull(PacketProtocol.parseRoomRosterPayload(bytes.copyOf(bytes.size - 2)))
        // Zero peerCount rejected
        val zeroPeers = bytes.copyOf().apply { this[6] = 0 }
        assertNull(PacketProtocol.parseRoomRosterPayload(zeroPeers))
    }

    @Test
    fun peerStateNudgePingAndByePayloadsRoundTrip() {
        val tag = PacketProtocol.pinToSessionTag("4321")

        val stateFlags = PacketProtocol.packStateFlags(
            isHost = false,
            isMuted = true,
            isTalking = false,
            micModeCode = PacketProtocol.MIC_MODE_CODE_OPEN_MIC,
            isOnCall = true,
            isReconnecting = false,
            isEcoMode = true,
            isTwsConnected = true,
            isPocketLocked = true
        )
        val peerState = PacketProtocol.PeerStatePayload(
            sessionTag = tag,
            stateFlags = stateFlags,
            avatarId = 4,
            batteryPct = 64,
            tempDeciC = PacketProtocol.celsiusToDeciC(41.6f),
            transportCode = PacketProtocol.TRANSPORT_CODE_LAN
        )
        val psBytes = PacketProtocol.buildPeerStatePayload(peerState)
        assertEquals(11, psBytes.size)
        val parsedPs = PacketProtocol.parsePeerStatePayload(psBytes)
        assertEquals(peerState, parsedPs)
        assertTrue(parsedPs!!.isMuted)
        assertTrue(parsedPs.isOnCall)
        assertTrue(parsedPs.isEcoMode)
        assertTrue(parsedPs.isTwsConnected)
        assertTrue(parsedPs.isPocketLocked)
        assertEquals(PacketProtocol.MIC_MODE_CODE_OPEN_MIC, parsedPs.micModeCode)
        assertEquals(41.6f, parsedPs.tempCelsius!!, 0.05f)
        assertNull(PacketProtocol.parsePeerStatePayload(ByteArray(10)))

        val nudgeBytes = PacketProtocol.buildNudgePayload(
            sessionTag = tag,
            targetPeerId = 2,
            nudgeKind = PacketProtocol.NUDGE_PULL_OVER_ALERT,
            nudgeNonce = 778899
        )
        assertEquals(11, nudgeBytes.size)
        val parsedNudge = PacketProtocol.parseNudgePayload(nudgeBytes)
        assertEquals(
            PacketProtocol.NudgePayload(tag, 2, PacketProtocol.NUDGE_PULL_OVER_ALERT, 778899),
            parsedNudge
        )
        assertNull(PacketProtocol.parseNudgePayload(ByteArray(10)))

        val pingBytes = PacketProtocol.buildPingPayload(tag, 991122)
        val ping = PacketProtocol.parsePingPayload(pingBytes)
        assertEquals(PacketProtocol.PingPayload(tag, 991122), ping)
        assertNull(PacketProtocol.parsePingPayload(ByteArray(7)))

        val byeBytes = PacketProtocol.buildByePayload(tag, PacketProtocol.BYE_REASON_HOST_CLOSED)
        assertEquals(5, byeBytes.size)
        assertEquals(
            PacketProtocol.ByePayload(tag, PacketProtocol.BYE_REASON_HOST_CLOSED),
            PacketProtocol.parseByePayload(byeBytes)
        )
        // Legacy 4-byte BYE tolerated with default USER_LEFT reason
        assertEquals(
            PacketProtocol.ByePayload(tag, PacketProtocol.BYE_REASON_USER_LEFT),
            PacketProtocol.parseByePayload(byeBytes.copyOf(4))
        )
        assertNull(PacketProtocol.parseByePayload(ByteArray(3)))
    }

    @Test
    fun utf8TruncationNeverSplitsMultiByteCharacters() {
        val emojiName = "Rider\uD83C\uDFCD\uD83C\uDFCD\uD83C\uDFCD\uD83C\uDFCD\uD83C\uDFCD\uD83C\uDFCD"
        val truncated = PacketProtocol.truncateUtf8(emojiName, PacketProtocol.MAX_NAME_BYTES)
        assertTrue(truncated.size <= PacketProtocol.MAX_NAME_BYTES)
        val roundTripped = String(truncated, Charsets.UTF_8)
        assertFalse("Must not contain Unicode replacement character", roundTripped.contains('\uFFFD'))
    }

    @Test
    fun seqDiffAndPinHashingWorkCorrectly() {
        assertEquals(1, PacketProtocol.seqDiff(0, 65535))
        assertEquals(-1, PacketProtocol.seqDiff(65535, 0))
        assertEquals(5, PacketProtocol.seqDiff(2, 65533))
        assertEquals(-5, PacketProtocol.seqDiff(65533, 2))
        assertEquals(0, PacketProtocol.seqDiff(1234, 1234))

        val tag1234 = PacketProtocol.pinToSessionTag("1234")
        val tag9999 = PacketProtocol.pinToSessionTag("9999")
        val tagInvalidFallsBack = PacketProtocol.pinToSessionTag("ab")
        assertEquals(tag1234, tagInvalidFallsBack)
        assertNotEquals(tag1234, tag9999)

        val verifier = PacketProtocol.pinToShortVerifierHex("4829")
        assertEquals(4, verifier.length)
        assertTrue(verifier.all { it in '0'..'9' || it in 'A'..'F' })
    }

    @Suppress("DEPRECATION")
    @Test
    fun deprecatedV020CompatHeartbeatShimsStillWork() {
        val tag = PacketProtocol.pinToSessionTag("1234")
        val hbPayload = PacketProtocol.buildHeartbeatPayload(tag, 36.4f)
        val parsed = PacketProtocol.parseHeartbeatPayload(hbPayload)
        assertNotNull(parsed)
        assertEquals(tag, parsed!!.sessionTag)
        assertEquals(36.4f, parsed.batteryTempC!!, 0.05f)
        assertEquals(tag, PacketProtocol.parseByeSessionTag(PacketProtocol.buildByePayload(tag)))
    }
}
