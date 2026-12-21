package com.motohertz.intercom.core

/**
 * Compact 10-byte binary wire protocol shared across Wi-Fi Direct UDP and Bluetooth RFCOMM.
 *
 * Header layout (big-endian):
 * - [0]    magic       = 0x4D ('M')
 * - [1]    version     = 0x01
 * - [2]    type        = AUDIO_ADPCM(1) | AUDIO_OPUS(2) | HEARTBEAT(3) | PING(4) | PONG(5) | BYE(6)
 * - [3]    flags       = bit 0: talking active, bit 1: end-of-talk
 * - [4..5] seq         = unsigned 16-bit sequence number (0..65535)
 * - [6..9] timestampMs = 32-bit relative monotonic timestamp in milliseconds
 * - [10..] payload     = variable length (0..MAX_PAYLOAD_SIZE)
 */
object PacketProtocol {
    const val MAGIC: Byte = 0x4D // 'M'
    const val VERSION: Byte = 0x01
    const val HEADER_SIZE: Int = 10
    const val MAX_PAYLOAD_SIZE: Int = 1024
    const val MAX_PACKET_SIZE: Int = HEADER_SIZE + MAX_PAYLOAD_SIZE

    const val TYPE_AUDIO_ADPCM: Byte = 1
    const val TYPE_AUDIO_OPUS: Byte = 2
    const val TYPE_HEARTBEAT: Byte = 3
    const val TYPE_PING: Byte = 4
    const val TYPE_PONG: Byte = 5
    const val TYPE_BYE: Byte = 6

    const val FLAG_TALKING: Byte = 0x01
    const val FLAG_END_OF_TALK: Byte = 0x02

    const val DEFAULT_PIN: String = "1234"
    const val TEMP_UNAVAILABLE_DECI_C: Short = Short.MIN_VALUE

    data class Packet(
        val type: Byte,
        val flags: Byte = 0,
        val seq: Int = 0,
        val timestampMs: Int = 0,
        val payload: ByteArray = ByteArray(0)
    ) {
        val isTalking: Boolean get() = (flags.toInt() and FLAG_TALKING.toInt()) != 0
        val isEndOfTalk: Boolean get() = (flags.toInt() and FLAG_END_OF_TALK.toInt()) != 0

        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is Packet) return false
            return type == other.type &&
                flags == other.flags &&
                (seq and 0xFFFF) == (other.seq and 0xFFFF) &&
                timestampMs == other.timestampMs &&
                payload.contentEquals(other.payload)
        }

        override fun hashCode(): Int {
            var result = type.toInt()
            result = 31 * result + flags.toInt()
            result = 31 * result + (seq and 0xFFFF)
            result = 31 * result + timestampMs
            result = 31 * result + payload.contentHashCode()
            return result
        }
    }

    data class HeartbeatPayload(
        val sessionTag: Int,
        val batteryTempDeciC: Short?
    ) {
        val batteryTempC: Float?
            get() = batteryTempDeciC?.takeIf { it != TEMP_UNAVAILABLE_DECI_C }?.let { it / 10f }
    }

    data class PingPayload(
        val sessionTag: Int,
        val nonce: Int
    )

    fun isValidType(type: Byte): Boolean = type in TYPE_AUDIO_ADPCM..TYPE_BYE

    fun encode(packet: Packet): ByteArray {
        require(packet.payload.size <= MAX_PAYLOAD_SIZE) {
            "Payload too large: ${packet.payload.size} > $MAX_PAYLOAD_SIZE"
        }
        val out = ByteArray(HEADER_SIZE + packet.payload.size)
        encodeInto(packet, out)
        return out
    }

    fun encodeInto(packet: Packet, dest: ByteArray): Int {
        val total = HEADER_SIZE + packet.payload.size
        require(packet.payload.size <= MAX_PAYLOAD_SIZE) {
            "Payload too large: ${packet.payload.size} > $MAX_PAYLOAD_SIZE"
        }
        require(dest.size >= total) {
            "Destination buffer too small: ${dest.size} < $total"
        }
        dest[0] = MAGIC
        dest[1] = VERSION
        dest[2] = packet.type
        dest[3] = packet.flags
        val seq16 = packet.seq and 0xFFFF
        dest[4] = (seq16 ushr 8).toByte()
        dest[5] = (seq16 and 0xFF).toByte()
        writeInt32(dest, 6, packet.timestampMs)
        if (packet.payload.isNotEmpty()) {
            System.arraycopy(packet.payload, 0, dest, HEADER_SIZE, packet.payload.size)
        }
        return total
    }

    fun decode(buffer: ByteArray, length: Int = buffer.size): Packet? {
        if (length < HEADER_SIZE || length > buffer.size) return null
        val payloadLen = length - HEADER_SIZE
        if (payloadLen > MAX_PAYLOAD_SIZE) return null
        if (buffer[0] != MAGIC) return null
        if (buffer[1] != VERSION) return null
        val type = buffer[2]
        if (!isValidType(type)) return null

        val flags = buffer[3]
        val seq = ((buffer[4].toInt() and 0xFF) shl 8) or (buffer[5].toInt() and 0xFF)
        val timestampMs = readInt32(buffer, 6)
        val payload = if (payloadLen > 0) {
            buffer.copyOfRange(HEADER_SIZE, length)
        } else {
            ByteArray(0)
        }
        return Packet(
            type = type,
            flags = flags,
            seq = seq,
            timestampMs = timestampMs,
            payload = payload
        )
    }

    /**
     * Derives a deterministic 32-bit session tag from the 4-digit room PIN using FNV-1a.
     * Prevents stray nearby MotoHertz instances with different PINs from pairing or injecting packets.
     */
    fun pinToSessionTag(pin: String): Int {
        val normalized = normalizePin(pin)
        var hash = 0x811C9DC5.toInt()
        val salted = "MHv1:$normalized"
        for (ch in salted) {
            hash = hash xor (ch.code and 0xFF)
            hash *= 0x01000193
        }
        return hash
    }

    fun normalizePin(pin: String): String {
        val digits = pin.filter { it.isDigit() }
        return if (digits.length == 4) digits else DEFAULT_PIN
    }

    fun buildHeartbeatPayload(sessionTag: Int, batteryTempC: Float? = null): ByteArray {
        val out = if (batteryTempC != null) ByteArray(6) else ByteArray(4)
        writeInt32(out, 0, sessionTag)
        if (batteryTempC != null) {
            val deci = (batteryTempC * 10f).toInt().coerceIn(Short.MIN_VALUE.toInt() + 1, Short.MAX_VALUE.toInt())
            out[4] = ((deci shr 8) and 0xFF).toByte()
            out[5] = (deci and 0xFF).toByte()
        }
        return out
    }

    fun parseHeartbeatPayload(payload: ByteArray): HeartbeatPayload? {
        if (payload.size < 4) return null
        val tag = readInt32(payload, 0)
        val temp = if (payload.size >= 6) {
            (((payload[4].toInt() and 0xFF) shl 8) or (payload[5].toInt() and 0xFF)).toShort()
        } else {
            null
        }
        return HeartbeatPayload(sessionTag = tag, batteryTempDeciC = temp)
    }

    fun buildPingPayload(sessionTag: Int, nonce: Int): ByteArray {
        val out = ByteArray(8)
        writeInt32(out, 0, sessionTag)
        writeInt32(out, 4, nonce)
        return out
    }

    fun parsePingPayload(payload: ByteArray): PingPayload? {
        if (payload.size < 8) return null
        return PingPayload(
            sessionTag = readInt32(payload, 0),
            nonce = readInt32(payload, 4)
        )
    }

    fun buildByePayload(sessionTag: Int): ByteArray {
        val out = ByteArray(4)
        writeInt32(out, 0, sessionTag)
        return out
    }

    fun parseByeSessionTag(payload: ByteArray): Int? {
        if (payload.size < 4) return null
        return readInt32(payload, 0)
    }

    /**
     * Signed difference (a - b) in 16-bit sequence space, in range [-32768, 32767].
     * Positive means [a] is newer than [b] modulo 65536.
     */
    fun seqDiff(a: Int, b: Int): Int {
        return ((a - b) and 0xFFFF).toShort().toInt()
    }

    private fun writeInt32(buf: ByteArray, offset: Int, value: Int) {
        buf[offset] = (value ushr 24).toByte()
        buf[offset + 1] = (value ushr 16).toByte()
        buf[offset + 2] = (value ushr 8).toByte()
        buf[offset + 3] = (value and 0xFF).toByte()
    }

    private fun readInt32(buf: ByteArray, offset: Int): Int {
        return ((buf[offset].toInt() and 0xFF) shl 24) or
            ((buf[offset + 1].toInt() and 0xFF) shl 16) or
            ((buf[offset + 2].toInt() and 0xFF) shl 8) or
            (buf[offset + 3].toInt() and 0xFF)
    }
}
