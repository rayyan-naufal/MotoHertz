package com.motohertz.intercom

import com.motohertz.intercom.core.PacketProtocol
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PacketProtocolTest {

    @Test
    fun encodeDecodeRoundTripPreservesHeaderAndPayload() {
        val payload = byteArrayOf(1, 2, 3, -4, 127, -128)
        val packet = PacketProtocol.Packet(
            type = PacketProtocol.TYPE_AUDIO_ADPCM,
            flags = (PacketProtocol.FLAG_TALKING.toInt() or PacketProtocol.FLAG_END_OF_TALK.toInt()).toByte(),
            seq = 65535,
            timestampMs = 1_234_567_890,
            payload = payload
        )

        val encoded = PacketProtocol.encode(packet)
        assertEquals(PacketProtocol.HEADER_SIZE + payload.size, encoded.size)
        assertEquals(PacketProtocol.MAGIC, encoded[0])
        assertEquals(PacketProtocol.VERSION, encoded[1])

        val decoded = PacketProtocol.decode(encoded)
        assertNotNull(decoded)
        assertEquals(packet, decoded)
        assertTrue(decoded!!.isTalking)
        assertTrue(decoded.isEndOfTalk)
        assertEquals(65535, decoded.seq)
        assertEquals(1_234_567_890, decoded.timestampMs)
    }

    @Test
    fun decodeRejectsMalformedPackets() {
        val valid = PacketProtocol.encode(
            PacketProtocol.Packet(type = PacketProtocol.TYPE_HEARTBEAT, seq = 7)
        )

        // Too short
        assertNull(PacketProtocol.decode(ByteArray(0)))
        assertNull(PacketProtocol.decode(ByteArray(9)))
        assertNull(PacketProtocol.decode(valid, length = 9))
        assertNull(PacketProtocol.decode(valid, length = valid.size + 1))

        // Bad magic
        val badMagic = valid.copyOf().apply { this[0] = 0x00 }
        assertNull(PacketProtocol.decode(badMagic))

        // Bad version
        val badVersion = valid.copyOf().apply { this[1] = 0x02 }
        assertNull(PacketProtocol.decode(badVersion))

        // Bad type
        val badTypeLow = valid.copyOf().apply { this[2] = 0x00 }
        val badTypeHigh = valid.copyOf().apply { this[2] = 0x7F }
        assertNull(PacketProtocol.decode(badTypeLow))
        assertNull(PacketProtocol.decode(badTypeHigh))

        // Oversized payload
        val oversized = ByteArray(PacketProtocol.MAX_PACKET_SIZE + 1).apply {
            this[0] = PacketProtocol.MAGIC
            this[1] = PacketProtocol.VERSION
            this[2] = PacketProtocol.TYPE_AUDIO_ADPCM
        }
        assertNull(PacketProtocol.decode(oversized))
    }

    @Test
    fun seqDiffHandles16BitWraparoundCorrectly() {
        assertEquals(1, PacketProtocol.seqDiff(0, 65535))
        assertEquals(-1, PacketProtocol.seqDiff(65535, 0))
        assertEquals(5, PacketProtocol.seqDiff(2, 65533))
        assertEquals(-5, PacketProtocol.seqDiff(65533, 2))
        assertEquals(0, PacketProtocol.seqDiff(1234, 1234))
        assertEquals(10, PacketProtocol.seqDiff(110, 100))
    }

    @Test
    fun pinSessionTagAndHeartbeatPayloadRoundTrip() {
        val tag1234 = PacketProtocol.pinToSessionTag("1234")
        val tag1234Again = PacketProtocol.pinToSessionTag("1234")
        val tag9999 = PacketProtocol.pinToSessionTag("9999")
        val tagInvalidFallsBack = PacketProtocol.pinToSessionTag("ab")

        assertEquals(tag1234, tag1234Again)
        assertEquals(tag1234, tagInvalidFallsBack)
        assertNotEquals(tag1234, tag9999)

        val hbPayload = PacketProtocol.buildHeartbeatPayload(tag1234, 36.4f)
        assertEquals(6, hbPayload.size)
        val parsed = PacketProtocol.parseHeartbeatPayload(hbPayload)
        assertNotNull(parsed)
        assertEquals(tag1234, parsed!!.sessionTag)
        assertEquals(36.4f, parsed.batteryTempC!!, 0.05f)

        val hbNoTemp = PacketProtocol.buildHeartbeatPayload(tag9999, null)
        assertEquals(4, hbNoTemp.size)
        val parsedNoTemp = PacketProtocol.parseHeartbeatPayload(hbNoTemp)
        assertNotNull(parsedNoTemp)
        assertEquals(tag9999, parsedNoTemp!!.sessionTag)
        assertNull(parsedNoTemp.batteryTempC)

        assertNull(PacketProtocol.parseHeartbeatPayload(ByteArray(3)))
    }

    @Test
    fun pingAndByePayloadRoundTrip() {
        val tag = PacketProtocol.pinToSessionTag("4321")
        val pingBytes = PacketProtocol.buildPingPayload(tag, 991122)
        val ping = PacketProtocol.parsePingPayload(pingBytes)
        assertNotNull(ping)
        assertEquals(tag, ping!!.sessionTag)
        assertEquals(991122, ping.nonce)
        assertNull(PacketProtocol.parsePingPayload(ByteArray(7)))

        val byeBytes = PacketProtocol.buildByePayload(tag)
        assertEquals(tag, PacketProtocol.parseByeSessionTag(byeBytes))
        assertNull(PacketProtocol.parseByeSessionTag(ByteArray(2)))

        val emptyFlagPacket = PacketProtocol.Packet(type = PacketProtocol.TYPE_BYE)
        assertFalse(emptyFlagPacket.isTalking)
        assertFalse(emptyFlagPacket.isEndOfTalk)
    }
}
