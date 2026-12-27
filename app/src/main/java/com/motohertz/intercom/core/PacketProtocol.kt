package com.motohertz.intercom.core

import java.nio.charset.StandardCharsets

/**
 * MotoHertz Wire Protocol v2 — compact 12-byte big-endian binary header shared across
 * Wi-Fi Direct UDP, LAN/Hotspot UDP, Bluetooth Classic RFCOMM, and Internet Relay.
 *
 * Header layout (12 bytes, big-endian):
 * - [0]     magic       = 0x4D ('M')
 * - [1]     version     = 0x02
 * - [2]     type        = 0x01..0x0B (see TYPE_* constants)
 * - [3]     flags       = bitfield (FLAG_TALKING .. FLAG_SAMPLE_RATE_8K)
 * - [4..5]  senderId    = unsigned 16-bit peer ID (0=unassigned, 1=Host, 2..65534=client, 0xFFFF=broadcast)
 * - [6..7]  seq         = unsigned 16-bit sequence number (0..65535)
 * - [8..11] timestampMs = 32-bit relative monotonic sender timestamp in milliseconds
 * - [12..]  payload     = variable length (0..MAX_PAYLOAD_SIZE)
 */
object PacketProtocol {
    const val MAGIC: Byte = 0x4D // 'M'
    const val VERSION: Byte = 0x02
    const val HEADER_SIZE: Int = 12
    const val MAX_PAYLOAD_SIZE: Int = 1024
    const val MAX_PACKET_SIZE: Int = HEADER_SIZE + MAX_PAYLOAD_SIZE

    // Sender ID space (unsigned 16-bit)
    const val SENDER_UNASSIGNED: Int = 0x0000
    const val SENDER_HOST: Int = 0x0001
    const val SENDER_MIN_CLIENT: Int = 0x0002
    const val SENDER_MAX_CLIENT: Int = 0xFFFE
    const val SENDER_BROADCAST: Int = 0xFFFF

    // Packet types (0x01..0x0B)
    const val TYPE_AUDIO_ADPCM: Byte = 0x01
    const val TYPE_AUDIO_OPUS: Byte = 0x02
    const val TYPE_HELLO: Byte = 0x03
    const val TYPE_JOIN_ACK: Byte = 0x04
    const val TYPE_JOIN_REJECT: Byte = 0x05
    const val TYPE_ROOM_ROSTER: Byte = 0x06
    const val TYPE_PEER_STATE: Byte = 0x07
    const val TYPE_NUDGE: Byte = 0x08
    const val TYPE_PING: Byte = 0x09
    const val TYPE_PONG: Byte = 0x0A
    const val TYPE_BYE: Byte = 0x0B

    @Deprecated(
        message = "v0.2.0 compat - remove in Phase 2/3; use TYPE_PEER_STATE",
        replaceWith = ReplaceWith("TYPE_PEER_STATE")
    )
    const val TYPE_HEARTBEAT: Byte = TYPE_PEER_STATE

    // Header flags (byte 3)
    const val FLAG_TALKING: Byte = 0x01
    const val FLAG_END_OF_TALK: Byte = 0x02
    const val FLAG_RELAYED: Byte = 0x04
    const val FLAG_URGENT: Byte = 0x08
    const val FLAG_SUPER_FRAME_40MS: Byte = 0x10
    const val FLAG_ENCRYPTED: Byte = 0x20
    const val FLAG_SAMPLE_RATE_8K: Byte = 0x40

    // 16-bit Peer stateFlags bitmask (ROOM_ROSTER & PEER_STATE)
    const val STATE_FLAG_HOST: Int = 1 shl 0
    const val STATE_FLAG_MUTED: Int = 1 shl 1
    const val STATE_FLAG_TALKING: Int = 1 shl 2
    const val STATE_FLAG_MIC_MODE_SHIFT: Int = 3
    const val STATE_FLAG_MIC_MODE_MASK: Int = 0x03 shl STATE_FLAG_MIC_MODE_SHIFT
    const val STATE_FLAG_ON_CALL: Int = 1 shl 5
    const val STATE_FLAG_RECONNECTING: Int = 1 shl 6
    const val STATE_FLAG_ECO_MODE: Int = 1 shl 7
    const val STATE_FLAG_TWS_CONNECTED: Int = 1 shl 8
    const val STATE_FLAG_POCKET_LOCKED: Int = 1 shl 9

    // Mic mode 2-bit wire codes inside stateFlags bits 3..4
    const val MIC_MODE_CODE_PTT: Int = 0
    const val MIC_MODE_CODE_VOX: Int = 1
    const val MIC_MODE_CODE_OPEN_MIC: Int = 2

    // Capability bits (HELLO & JOIN_ACK)
    const val CAP_ADPCM: Int = 1 shl 0
    const val CAP_SUPER_FRAME_40MS: Int = 1 shl 1
    const val CAP_NUDGE: Int = 1 shl 2
    const val CAP_NARROWBAND_8K: Int = 1 shl 3
    const val DEFAULT_CAPABILITIES: Int = CAP_ADPCM or CAP_SUPER_FRAME_40MS or CAP_NUDGE or CAP_NARROWBAND_8K

    // JOIN_REJECT reason codes
    const val REJECT_WRONG_PIN: Byte = 1
    const val REJECT_ROOM_FULL: Byte = 2
    const val REJECT_VERSION_MISMATCH: Byte = 3
    const val REJECT_HOST_CLOSING: Byte = 4
    const val REJECT_BANNED: Byte = 5

    // NUDGE kinds
    const val NUDGE_ATTENTION_CHIME: Byte = 0
    const val NUDGE_PULL_OVER_ALERT: Byte = 1

    // BYE reason codes
    const val BYE_REASON_USER_LEFT: Byte = 0
    const val BYE_REASON_HOST_CLOSED: Byte = 1
    const val BYE_REASON_TRANSPORT_SWITCH: Byte = 2
    const val BYE_REASON_IDLE_TIMEOUT: Byte = 3

    // Wire transport codes
    const val TRANSPORT_CODE_UNKNOWN: Byte = 0
    const val TRANSPORT_CODE_LAN: Byte = 1
    const val TRANSPORT_CODE_WIFI_DIRECT: Byte = 2
    const val TRANSPORT_CODE_BLUETOOTH: Byte = 3
    const val TRANSPORT_CODE_INTERNET: Byte = 4

    // Sentinel & limit constants
    const val DEFAULT_PIN: String = "1234"
    const val MAX_ROOM_PEERS: Int = 6
    const val MAX_NAME_BYTES: Int = 24
    const val BATTERY_UNKNOWN: Int = 0xFF
    const val TEMP_UNAVAILABLE_DECI_C: Short = Short.MIN_VALUE
    const val RTT_UNKNOWN: Int = 0xFFFF

    private const val PEER_STATE_PAYLOAD_SIZE: Int = 11
    private const val NUDGE_PAYLOAD_SIZE: Int = 11
    private const val PING_PAYLOAD_SIZE: Int = 8
    private const val BYE_PAYLOAD_SIZE: Int = 5
    private const val JOIN_REJECT_PAYLOAD_SIZE: Int = 5
    private const val ROSTER_FIXED_HEADER_SIZE: Int = 7
    private const val ROSTER_PEER_FIXED_SIZE: Int = 12
    private const val HELLO_FIXED_HEADER_SIZE: Int = 14
    private const val JOIN_ACK_FIXED_HEADER_SIZE: Int = 13

    /**
     * Reusable mutable header struct for zero-allocation audio RX parsing via [decodeHeader].
     */
    class PacketHeader {
        var type: Byte = 0
        var flags: Byte = 0
        var senderId: Int = SENDER_UNASSIGNED
        var seq: Int = 0
        var timestampMs: Int = 0
        var payloadOffset: Int = HEADER_SIZE
        var payloadLength: Int = 0

        val isTalking: Boolean get() = (flags.toInt() and FLAG_TALKING.toInt()) != 0
        val isEndOfTalk: Boolean get() = (flags.toInt() and FLAG_END_OF_TALK.toInt()) != 0
        val isRelayed: Boolean get() = (flags.toInt() and FLAG_RELAYED.toInt()) != 0
        val isUrgent: Boolean get() = (flags.toInt() and FLAG_URGENT.toInt()) != 0
        val isSuperFrame40Ms: Boolean get() = (flags.toInt() and FLAG_SUPER_FRAME_40MS.toInt()) != 0
        val isEncrypted: Boolean get() = (flags.toInt() and FLAG_ENCRYPTED.toInt()) != 0
        val isSampleRate8k: Boolean get() = (flags.toInt() and FLAG_SAMPLE_RATE_8K.toInt()) != 0

        fun reset() {
            type = 0
            flags = 0
            senderId = SENDER_UNASSIGNED
            seq = 0
            timestampMs = 0
            payloadOffset = HEADER_SIZE
            payloadLength = 0
        }
    }

    data class Packet(
        val type: Byte,
        val flags: Byte = 0,
        val senderId: Int = SENDER_UNASSIGNED,
        val seq: Int = 0,
        val timestampMs: Int = 0,
        val payload: ByteArray = ByteArray(0)
    ) {
        val isTalking: Boolean get() = (flags.toInt() and FLAG_TALKING.toInt()) != 0
        val isEndOfTalk: Boolean get() = (flags.toInt() and FLAG_END_OF_TALK.toInt()) != 0
        val isRelayed: Boolean get() = (flags.toInt() and FLAG_RELAYED.toInt()) != 0
        val isUrgent: Boolean get() = (flags.toInt() and FLAG_URGENT.toInt()) != 0
        val isSuperFrame40Ms: Boolean get() = (flags.toInt() and FLAG_SUPER_FRAME_40MS.toInt()) != 0
        val isEncrypted: Boolean get() = (flags.toInt() and FLAG_ENCRYPTED.toInt()) != 0
        val isSampleRate8k: Boolean get() = (flags.toInt() and FLAG_SAMPLE_RATE_8K.toInt()) != 0

        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is Packet) return false
            return type == other.type &&
                flags == other.flags &&
                (senderId and 0xFFFF) == (other.senderId and 0xFFFF) &&
                (seq and 0xFFFF) == (other.seq and 0xFFFF) &&
                timestampMs == other.timestampMs &&
                payload.contentEquals(other.payload)
        }

        override fun hashCode(): Int {
            var result = type.toInt()
            result = 31 * result + flags.toInt()
            result = 31 * result + (senderId and 0xFFFF)
            result = 31 * result + (seq and 0xFFFF)
            result = 31 * result + timestampMs
            result = 31 * result + payload.contentHashCode()
            return result
        }
    }

    data class HelloPayload(
        val sessionTag: Int,
        val clientNonce: Int,
        val requestedPeerId: Int = SENDER_UNASSIGNED,
        val avatarId: Int = 0,
        val capabilities: Int = DEFAULT_CAPABILITIES,
        val batteryPct: Int = BATTERY_UNKNOWN,
        val callsign: String
    )

    data class JoinAckPayload(
        val sessionTag: Int,
        val clientNonce: Int,
        val assignedPeerId: Int,
        val maxPeers: Int = MAX_ROOM_PEERS,
        val hostCapabilities: Int = DEFAULT_CAPABILITIES,
        val roomName: String = "",
        val hostName: String
    )

    data class JoinRejectPayload(
        val clientNonce: Int,
        val reasonCode: Byte
    )

    data class RosterPeerRecord(
        val peerId: Int,
        val stateFlags: Int,
        val avatarId: Int = 0,
        val batteryPct: Int = BATTERY_UNKNOWN,
        val tempDeciC: Short = TEMP_UNAVAILABLE_DECI_C,
        val rttMs: Int = RTT_UNKNOWN,
        val transportCode: Byte = TRANSPORT_CODE_UNKNOWN,
        val callsign: String
    ) {
        val isHost: Boolean get() = (stateFlags and STATE_FLAG_HOST) != 0
        val isMuted: Boolean get() = (stateFlags and STATE_FLAG_MUTED) != 0
        val isTalking: Boolean get() = (stateFlags and STATE_FLAG_TALKING) != 0
        val micModeCode: Int get() = unpackMicModeCode(stateFlags)
        val isOnCall: Boolean get() = (stateFlags and STATE_FLAG_ON_CALL) != 0
        val isReconnecting: Boolean get() = (stateFlags and STATE_FLAG_RECONNECTING) != 0
        val isEcoMode: Boolean get() = (stateFlags and STATE_FLAG_ECO_MODE) != 0
        val isTwsConnected: Boolean get() = (stateFlags and STATE_FLAG_TWS_CONNECTED) != 0
        val isPocketLocked: Boolean get() = (stateFlags and STATE_FLAG_POCKET_LOCKED) != 0

        val batteryPctOrNull: Int?
            get() = batteryPct.takeIf { it in 0..100 }

        val tempCelsius: Float?
            get() = tempDeciC.takeIf { it != TEMP_UNAVAILABLE_DECI_C }?.let { it / 10f }

        val rttMsOrNull: Int?
            get() = rttMs.takeIf { it in 0 until RTT_UNKNOWN }
    }

    data class RoomRosterPayload(
        val sessionTag: Int,
        val rosterVersion: Int,
        val peers: List<RosterPeerRecord>
    )

    data class PeerStatePayload(
        val sessionTag: Int,
        val stateFlags: Int,
        val avatarId: Int = 0,
        val batteryPct: Int = BATTERY_UNKNOWN,
        val tempDeciC: Short = TEMP_UNAVAILABLE_DECI_C,
        val transportCode: Byte = TRANSPORT_CODE_UNKNOWN
    ) {
        val isHost: Boolean get() = (stateFlags and STATE_FLAG_HOST) != 0
        val isMuted: Boolean get() = (stateFlags and STATE_FLAG_MUTED) != 0
        val isTalking: Boolean get() = (stateFlags and STATE_FLAG_TALKING) != 0
        val micModeCode: Int get() = unpackMicModeCode(stateFlags)
        val isOnCall: Boolean get() = (stateFlags and STATE_FLAG_ON_CALL) != 0
        val isReconnecting: Boolean get() = (stateFlags and STATE_FLAG_RECONNECTING) != 0
        val isEcoMode: Boolean get() = (stateFlags and STATE_FLAG_ECO_MODE) != 0
        val isTwsConnected: Boolean get() = (stateFlags and STATE_FLAG_TWS_CONNECTED) != 0
        val isPocketLocked: Boolean get() = (stateFlags and STATE_FLAG_POCKET_LOCKED) != 0

        val batteryPctOrNull: Int?
            get() = batteryPct.takeIf { it in 0..100 }

        val tempCelsius: Float?
            get() = tempDeciC.takeIf { it != TEMP_UNAVAILABLE_DECI_C }?.let { it / 10f }
    }

    data class NudgePayload(
        val sessionTag: Int,
        val targetPeerId: Int = SENDER_BROADCAST,
        val nudgeKind: Byte = NUDGE_ATTENTION_CHIME,
        val nudgeNonce: Int
    )

    data class PingPayload(
        val sessionTag: Int,
        val nonce: Int
    )

    data class ByePayload(
        val sessionTag: Int,
        val reasonCode: Byte = BYE_REASON_USER_LEFT
    )

    @Deprecated("v0.2.0 compat - remove in Phase 2/3; use PeerStatePayload")
    data class HeartbeatPayload(
        val sessionTag: Int,
        val batteryTempDeciC: Short?
    ) {
        val batteryTempC: Float?
            get() = batteryTempDeciC?.takeIf { it != TEMP_UNAVAILABLE_DECI_C }?.let { it / 10f }
    }

    fun isValidType(type: Byte): Boolean = type in TYPE_AUDIO_ADPCM..TYPE_BYE

    fun packStateFlags(
        isHost: Boolean = false,
        isMuted: Boolean = false,
        isTalking: Boolean = false,
        micModeCode: Int = MIC_MODE_CODE_VOX,
        isOnCall: Boolean = false,
        isReconnecting: Boolean = false,
        isEcoMode: Boolean = false,
        isTwsConnected: Boolean = false,
        isPocketLocked: Boolean = false
    ): Int {
        var flags = 0
        if (isHost) flags = flags or STATE_FLAG_HOST
        if (isMuted) flags = flags or STATE_FLAG_MUTED
        if (isTalking) flags = flags or STATE_FLAG_TALKING
        flags = flags or ((micModeCode and 0x03) shl STATE_FLAG_MIC_MODE_SHIFT)
        if (isOnCall) flags = flags or STATE_FLAG_ON_CALL
        if (isReconnecting) flags = flags or STATE_FLAG_RECONNECTING
        if (isEcoMode) flags = flags or STATE_FLAG_ECO_MODE
        if (isTwsConnected) flags = flags or STATE_FLAG_TWS_CONNECTED
        if (isPocketLocked) flags = flags or STATE_FLAG_POCKET_LOCKED
        return flags and 0xFFFF
    }

    fun unpackMicModeCode(stateFlags: Int): Int =
        (stateFlags and STATE_FLAG_MIC_MODE_MASK) ushr STATE_FLAG_MIC_MODE_SHIFT

    fun celsiusToDeciC(tempC: Float?): Short {
        if (tempC == null || tempC.isNaN() || tempC.isInfinite()) return TEMP_UNAVAILABLE_DECI_C
        val deci = Math.round(tempC * 10f)
        return deci.coerceIn(Short.MIN_VALUE.toInt() + 1, Short.MAX_VALUE.toInt()).toShort()
    }

    // -------------------------------------------------------------------------
    // Core frame encoding / decoding (standard + zero-allocation hot path)
    // -------------------------------------------------------------------------

    fun encode(packet: Packet): ByteArray {
        require(packet.payload.size <= MAX_PAYLOAD_SIZE) {
            "Payload too large: ${packet.payload.size} > $MAX_PAYLOAD_SIZE"
        }
        val out = ByteArray(HEADER_SIZE + packet.payload.size)
        encodeInto(packet, out)
        return out
    }

    fun encodeInto(packet: Packet, dest: ByteArray, destOffset: Int = 0): Int {
        val payloadLen = packet.payload.size
        require(payloadLen <= MAX_PAYLOAD_SIZE) {
            "Payload too large: $payloadLen > $MAX_PAYLOAD_SIZE"
        }
        val total = HEADER_SIZE + payloadLen
        require(destOffset >= 0 && destOffset + total <= dest.size) {
            "Destination buffer too small: dest.size=${dest.size}, need ${destOffset + total}"
        }
        writeHeaderInto(
            dest = dest,
            destOffset = destOffset,
            type = packet.type,
            flags = packet.flags,
            senderId = packet.senderId,
            seq = packet.seq,
            timestampMs = packet.timestampMs
        )
        if (payloadLen > 0) {
            System.arraycopy(packet.payload, 0, dest, destOffset + HEADER_SIZE, payloadLen)
        }
        return total
    }

    /**
     * Zero-allocation header writer. Callers can encode ADPCM directly into [dest] at
     * `destOffset + HEADER_SIZE` and stamp the 12-byte header with zero intermediate copies.
     */
    fun writeHeaderInto(
        dest: ByteArray,
        destOffset: Int = 0,
        type: Byte,
        flags: Byte = 0,
        senderId: Int = SENDER_UNASSIGNED,
        seq: Int = 0,
        timestampMs: Int = 0
    ) {
        dest[destOffset] = MAGIC
        dest[destOffset + 1] = VERSION
        dest[destOffset + 2] = type
        dest[destOffset + 3] = flags
        writeUInt16(dest, destOffset + 4, senderId)
        writeUInt16(dest, destOffset + 6, seq)
        writeInt32(dest, destOffset + 8, timestampMs)
    }

    /**
     * Zero-allocation hot-path audio encoder. Writes the 12-byte v2 header followed by
     * [adpcmLength] bytes from [adpcmData] starting at [adpcmOffset] into [dest].
     *
     * @return Total encoded byte count (`HEADER_SIZE + adpcmLength`).
     */
    fun encodeAudioInto(
        dest: ByteArray,
        senderId: Int,
        seq: Int,
        timestampMs: Int,
        flags: Byte,
        adpcmData: ByteArray,
        adpcmOffset: Int = 0,
        adpcmLength: Int = adpcmData.size,
        destOffset: Int = 0,
        type: Byte = TYPE_AUDIO_ADPCM
    ): Int {
        require(adpcmOffset >= 0 && adpcmLength >= 0 && adpcmOffset + adpcmLength <= adpcmData.size) {
            "Invalid ADPCM slice: offset=$adpcmOffset, length=$adpcmLength, size=${adpcmData.size}"
        }
        require(adpcmLength <= MAX_PAYLOAD_SIZE) {
            "Audio payload too large: $adpcmLength > $MAX_PAYLOAD_SIZE"
        }
        val total = HEADER_SIZE + adpcmLength
        require(destOffset >= 0 && destOffset + total <= dest.size) {
            "Destination buffer too small: dest.size=${dest.size}, need ${destOffset + total}"
        }
        writeHeaderInto(
            dest = dest,
            destOffset = destOffset,
            type = type,
            flags = flags,
            senderId = senderId,
            seq = seq,
            timestampMs = timestampMs
        )
        if (adpcmLength > 0) {
            System.arraycopy(adpcmData, adpcmOffset, dest, destOffset + HEADER_SIZE, adpcmLength)
        }
        return total
    }

    /**
     * Sets [FLAG_RELAYED] in-place on an encoded v2 packet buffer for zero-copy Host star relay.
     */
    fun markRelayedInPlace(packetBytes: ByteArray, offset: Int = 0) {
        if (offset >= 0 && offset + HEADER_SIZE <= packetBytes.size) {
            packetBytes[offset + 3] = (packetBytes[offset + 3].toInt() or FLAG_RELAYED.toInt()).toByte()
        }
    }

    /**
     * Zero-allocation header decoder for the audio RX loop.
     * Populates [outHeader] in-place and returns `true` if the frame header is valid.
     */
    fun decodeHeader(
        src: ByteArray,
        length: Int,
        outHeader: PacketHeader,
        offset: Int = 0
    ): Boolean {
        if (offset < 0 || length < HEADER_SIZE || offset + length > src.size) return false
        val payloadLen = length - HEADER_SIZE
        if (payloadLen > MAX_PAYLOAD_SIZE) return false
        if (src[offset] != MAGIC) return false
        if (src[offset + 1] != VERSION) return false
        val type = src[offset + 2]
        if (!isValidType(type)) return false

        outHeader.type = type
        outHeader.flags = src[offset + 3]
        outHeader.senderId = readUInt16(src, offset + 4)
        outHeader.seq = readUInt16(src, offset + 6)
        outHeader.timestampMs = readInt32(src, offset + 8)
        outHeader.payloadOffset = offset + HEADER_SIZE
        outHeader.payloadLength = payloadLen
        return true
    }

    fun decode(buffer: ByteArray, length: Int = buffer.size, offset: Int = 0): Packet? {
        if (offset < 0 || length < HEADER_SIZE || offset + length > buffer.size) return null
        val payloadLen = length - HEADER_SIZE
        if (payloadLen > MAX_PAYLOAD_SIZE) return null
        if (buffer[offset] != MAGIC) return null
        if (buffer[offset + 1] != VERSION) return null
        val type = buffer[offset + 2]
        if (!isValidType(type)) return null

        val flags = buffer[offset + 3]
        val senderId = readUInt16(buffer, offset + 4)
        val seq = readUInt16(buffer, offset + 6)
        val timestampMs = readInt32(buffer, offset + 8)
        val payload = if (payloadLen > 0) {
            buffer.copyOfRange(offset + HEADER_SIZE, offset + length)
        } else {
            ByteArray(0)
        }
        return Packet(
            type = type,
            flags = flags,
            senderId = senderId,
            seq = seq,
            timestampMs = timestampMs,
            payload = payload
        )
    }

    // -------------------------------------------------------------------------
    // PIN hashing & sequence math
    // -------------------------------------------------------------------------

    /**
     * Derives a deterministic 32-bit session tag from the 4-digit room PIN using FNV-1a (v2 salt).
     * Isolates MotoHertz v2 rooms from stray instances and v1 packets.
     */
    fun pinToSessionTag(pin: String): Int {
        val normalized = normalizePin(pin)
        var hash = 0x811C9DC5.toInt()
        val salted = "MHv2:$normalized"
        for (ch in salted) {
            hash = hash xor (ch.code and 0xFF)
            hash *= 0x01000193
        }
        return hash
    }

    /**
     * Short 4-character uppercase hex verifier for DNS-SD / NSD TXT records (never exposes PIN).
     */
    fun pinToShortVerifierHex(pin: String): String {
        val tag = pinToSessionTag(pin)
        val tag16 = ((tag ushr 16) xor (tag and 0xFFFF)) and 0xFFFF
        return String.format("%04X", tag16)
    }

    fun normalizePin(pin: String): String {
        val digits = pin.filter { it.isDigit() }
        return if (digits.length == 4) digits else DEFAULT_PIN
    }

    /**
     * Signed difference (a - b) in 16-bit sequence space, in range [-32768, 32767].
     * Positive means [a] is newer than [b] modulo 65536.
     */
    fun seqDiff(a: Int, b: Int): Int {
        return ((a - b) and 0xFFFF).toShort().toInt()
    }

    // -------------------------------------------------------------------------
    // Control plane payload codecs (HELLO, JOIN_ACK, JOIN_REJECT, ROOM_ROSTER,
    // PEER_STATE, NUDGE, PING/PONG, BYE)
    // -------------------------------------------------------------------------

    fun buildHelloPayload(payload: HelloPayload): ByteArray {
        val nameBytes = truncateUtf8(payload.callsign.ifBlank { "Rider" }, MAX_NAME_BYTES)
        val out = ByteArray(HELLO_FIXED_HEADER_SIZE + nameBytes.size)
        writeInt32(out, 0, payload.sessionTag)
        writeInt32(out, 4, payload.clientNonce)
        writeUInt16(out, 8, payload.requestedPeerId)
        out[10] = (payload.avatarId and 0xFF).toByte()
        out[11] = (payload.capabilities and 0xFF).toByte()
        out[12] = sanitizeBatteryByte(payload.batteryPct)
        out[13] = nameBytes.size.toByte()
        System.arraycopy(nameBytes, 0, out, HELLO_FIXED_HEADER_SIZE, nameBytes.size)
        return out
    }

    fun parseHelloPayload(data: ByteArray, offset: Int = 0, length: Int = data.size - offset): HelloPayload? {
        if (offset < 0 || length < HELLO_FIXED_HEADER_SIZE || offset + length > data.size) return null
        val nameLen = data[offset + 13].toInt() and 0xFF
        if (nameLen < 1 || nameLen > MAX_NAME_BYTES || HELLO_FIXED_HEADER_SIZE + nameLen > length) return null
        val callsign = String(data, offset + HELLO_FIXED_HEADER_SIZE, nameLen, StandardCharsets.UTF_8)
        return HelloPayload(
            sessionTag = readInt32(data, offset),
            clientNonce = readInt32(data, offset + 4),
            requestedPeerId = readUInt16(data, offset + 8),
            avatarId = data[offset + 10].toInt() and 0xFF,
            capabilities = data[offset + 11].toInt() and 0xFF,
            batteryPct = data[offset + 12].toInt() and 0xFF,
            callsign = callsign
        )
    }

    fun buildJoinAckPayload(payload: JoinAckPayload): ByteArray {
        val roomBytes = truncateUtf8(payload.roomName, MAX_NAME_BYTES)
        val hostBytes = truncateUtf8(payload.hostName.ifBlank { "Host" }, MAX_NAME_BYTES)
        val out = ByteArray(JOIN_ACK_FIXED_HEADER_SIZE + roomBytes.size + 1 + hostBytes.size)
        writeInt32(out, 0, payload.sessionTag)
        writeInt32(out, 4, payload.clientNonce)
        writeUInt16(out, 8, payload.assignedPeerId)
        out[10] = payload.maxPeers.coerceIn(1, MAX_ROOM_PEERS).toByte()
        out[11] = (payload.hostCapabilities and 0xFF).toByte()
        out[12] = roomBytes.size.toByte()
        var pos = JOIN_ACK_FIXED_HEADER_SIZE
        if (roomBytes.isNotEmpty()) {
            System.arraycopy(roomBytes, 0, out, pos, roomBytes.size)
            pos += roomBytes.size
        }
        out[pos++] = hostBytes.size.toByte()
        System.arraycopy(hostBytes, 0, out, pos, hostBytes.size)
        return out
    }

    fun parseJoinAckPayload(data: ByteArray, offset: Int = 0, length: Int = data.size - offset): JoinAckPayload? {
        if (offset < 0 || length < JOIN_ACK_FIXED_HEADER_SIZE + 2 || offset + length > data.size) return null
        val roomLen = data[offset + 12].toInt() and 0xFF
        if (roomLen > MAX_NAME_BYTES) return null
        val hostLenIdx = JOIN_ACK_FIXED_HEADER_SIZE + roomLen
        if (hostLenIdx >= length) return null
        val hostLen = data[offset + hostLenIdx].toInt() and 0xFF
        if (hostLen < 1 || hostLen > MAX_NAME_BYTES || hostLenIdx + 1 + hostLen > length) return null

        val roomName = if (roomLen > 0) {
            String(data, offset + JOIN_ACK_FIXED_HEADER_SIZE, roomLen, StandardCharsets.UTF_8)
        } else {
            ""
        }
        val hostName = String(data, offset + hostLenIdx + 1, hostLen, StandardCharsets.UTF_8)
        return JoinAckPayload(
            sessionTag = readInt32(data, offset),
            clientNonce = readInt32(data, offset + 4),
            assignedPeerId = readUInt16(data, offset + 8),
            maxPeers = (data[offset + 10].toInt() and 0xFF).coerceIn(1, MAX_ROOM_PEERS),
            hostCapabilities = data[offset + 11].toInt() and 0xFF,
            roomName = roomName,
            hostName = hostName
        )
    }

    fun buildJoinRejectPayload(clientNonce: Int, reasonCode: Byte): ByteArray {
        val out = ByteArray(JOIN_REJECT_PAYLOAD_SIZE)
        writeInt32(out, 0, clientNonce)
        out[4] = reasonCode
        return out
    }

    fun parseJoinRejectPayload(data: ByteArray, offset: Int = 0, length: Int = data.size - offset): JoinRejectPayload? {
        if (offset < 0 || length < JOIN_REJECT_PAYLOAD_SIZE || offset + length > data.size) return null
        return JoinRejectPayload(
            clientNonce = readInt32(data, offset),
            reasonCode = data[offset + 4]
        )
    }

    fun buildRoomRosterPayload(payload: RoomRosterPayload): ByteArray {
        val boundedPeers = payload.peers.take(MAX_ROOM_PEERS)
        require(boundedPeers.isNotEmpty()) { "Room roster must contain at least 1 peer" }

        val encodedNames = Array(boundedPeers.size) { idx ->
            truncateUtf8(boundedPeers[idx].callsign.ifBlank { "Rider" }, MAX_NAME_BYTES)
        }
        var totalSize = ROSTER_FIXED_HEADER_SIZE
        for (i in boundedPeers.indices) {
            totalSize += ROSTER_PEER_FIXED_SIZE + encodedNames[i].size
        }
        require(totalSize <= MAX_PAYLOAD_SIZE) { "Roster payload exceeds MAX_PAYLOAD_SIZE: $totalSize" }

        val out = ByteArray(totalSize)
        writeInt32(out, 0, payload.sessionTag)
        writeUInt16(out, 4, payload.rosterVersion)
        out[6] = boundedPeers.size.toByte()

        var pos = ROSTER_FIXED_HEADER_SIZE
        for (i in boundedPeers.indices) {
            val peer = boundedPeers[i]
            val nameBytes = encodedNames[i]
            writeUInt16(out, pos, peer.peerId)
            writeUInt16(out, pos + 2, peer.stateFlags)
            out[pos + 4] = (peer.avatarId and 0xFF).toByte()
            out[pos + 5] = sanitizeBatteryByte(peer.batteryPct)
            writeInt16(out, pos + 6, peer.tempDeciC)
            writeUInt16(out, pos + 8, peer.rttMs)
            out[pos + 10] = peer.transportCode
            out[pos + 11] = nameBytes.size.toByte()
            pos += ROSTER_PEER_FIXED_SIZE
            System.arraycopy(nameBytes, 0, out, pos, nameBytes.size)
            pos += nameBytes.size
        }
        return out
    }

    fun parseRoomRosterPayload(data: ByteArray, offset: Int = 0, length: Int = data.size - offset): RoomRosterPayload? {
        if (offset < 0 || length < ROSTER_FIXED_HEADER_SIZE || offset + length > data.size) return null
        val sessionTag = readInt32(data, offset)
        val rosterVersion = readUInt16(data, offset + 4)
        val peerCount = data[offset + 6].toInt() and 0xFF
        if (peerCount < 1 || peerCount > MAX_ROOM_PEERS) return null

        val peers = ArrayList<RosterPeerRecord>(peerCount)
        var rel = ROSTER_FIXED_HEADER_SIZE
        for (i in 0 until peerCount) {
            if (rel + ROSTER_PEER_FIXED_SIZE > length) return null
            val base = offset + rel
            val peerId = readUInt16(data, base)
            val stateFlags = readUInt16(data, base + 2)
            val avatarId = data[base + 4].toInt() and 0xFF
            val batteryPct = data[base + 5].toInt() and 0xFF
            val tempDeciC = readInt16(data, base + 6)
            val rttMs = readUInt16(data, base + 8)
            val transportCode = data[base + 10]
            val nameLen = data[base + 11].toInt() and 0xFF
            rel += ROSTER_PEER_FIXED_SIZE
            if (nameLen < 1 || nameLen > MAX_NAME_BYTES || rel + nameLen > length) return null
            val callsign = String(data, offset + rel, nameLen, StandardCharsets.UTF_8)
            rel += nameLen
            peers.add(
                RosterPeerRecord(
                    peerId = peerId,
                    stateFlags = stateFlags,
                    avatarId = avatarId,
                    batteryPct = batteryPct,
                    tempDeciC = tempDeciC,
                    rttMs = rttMs,
                    transportCode = transportCode,
                    callsign = callsign
                )
            )
        }
        return RoomRosterPayload(
            sessionTag = sessionTag,
            rosterVersion = rosterVersion,
            peers = peers
        )
    }

    fun buildPeerStatePayload(payload: PeerStatePayload): ByteArray {
        val out = ByteArray(PEER_STATE_PAYLOAD_SIZE)
        writeInt32(out, 0, payload.sessionTag)
        writeUInt16(out, 4, payload.stateFlags)
        out[6] = (payload.avatarId and 0xFF).toByte()
        out[7] = sanitizeBatteryByte(payload.batteryPct)
        writeInt16(out, 8, payload.tempDeciC)
        out[10] = payload.transportCode
        return out
    }

    fun parsePeerStatePayload(data: ByteArray, offset: Int = 0, length: Int = data.size - offset): PeerStatePayload? {
        if (offset < 0 || length < PEER_STATE_PAYLOAD_SIZE || offset + length > data.size) return null
        return PeerStatePayload(
            sessionTag = readInt32(data, offset),
            stateFlags = readUInt16(data, offset + 4),
            avatarId = data[offset + 6].toInt() and 0xFF,
            batteryPct = data[offset + 7].toInt() and 0xFF,
            tempDeciC = readInt16(data, offset + 8),
            transportCode = data[offset + 10]
        )
    }

    fun buildNudgePayload(
        sessionTag: Int,
        targetPeerId: Int = SENDER_BROADCAST,
        nudgeKind: Byte = NUDGE_ATTENTION_CHIME,
        nudgeNonce: Int
    ): ByteArray {
        val out = ByteArray(NUDGE_PAYLOAD_SIZE)
        writeInt32(out, 0, sessionTag)
        writeUInt16(out, 4, targetPeerId)
        out[6] = nudgeKind
        writeInt32(out, 7, nudgeNonce)
        return out
    }

    fun parseNudgePayload(data: ByteArray, offset: Int = 0, length: Int = data.size - offset): NudgePayload? {
        if (offset < 0 || length < NUDGE_PAYLOAD_SIZE || offset + length > data.size) return null
        return NudgePayload(
            sessionTag = readInt32(data, offset),
            targetPeerId = readUInt16(data, offset + 4),
            nudgeKind = data[offset + 6],
            nudgeNonce = readInt32(data, offset + 7)
        )
    }

    fun buildPingPayload(sessionTag: Int, nonce: Int): ByteArray {
        val out = ByteArray(PING_PAYLOAD_SIZE)
        writeInt32(out, 0, sessionTag)
        writeInt32(out, 4, nonce)
        return out
    }

    fun parsePingPayload(payload: ByteArray, offset: Int = 0, length: Int = payload.size - offset): PingPayload? {
        if (offset < 0 || length < PING_PAYLOAD_SIZE || offset + length > payload.size) return null
        return PingPayload(
            sessionTag = readInt32(payload, offset),
            nonce = readInt32(payload, offset + 4)
        )
    }

    fun buildByePayload(sessionTag: Int, reasonCode: Byte = BYE_REASON_USER_LEFT): ByteArray {
        val out = ByteArray(BYE_PAYLOAD_SIZE)
        writeInt32(out, 0, sessionTag)
        out[4] = reasonCode
        return out
    }

    fun parseByePayload(payload: ByteArray, offset: Int = 0, length: Int = payload.size - offset): ByePayload? {
        if (offset < 0 || length < 4 || offset + length > payload.size) return null
        val tag = readInt32(payload, offset)
        val reason = if (length >= BYE_PAYLOAD_SIZE) payload[offset + 4] else BYE_REASON_USER_LEFT
        return ByePayload(sessionTag = tag, reasonCode = reason)
    }

    // -------------------------------------------------------------------------
    // v0.2.0 compatibility shims (remove in Phase 2/3 once callers migrate)
    // -------------------------------------------------------------------------

    @Deprecated("v0.2.0 compat - remove in Phase 2/3; use buildPeerStatePayload")
    fun buildHeartbeatPayload(sessionTag: Int, batteryTempC: Float? = null): ByteArray {
        val out = if (batteryTempC != null) ByteArray(6) else ByteArray(4)
        writeInt32(out, 0, sessionTag)
        if (batteryTempC != null) {
            writeInt16(out, 4, celsiusToDeciC(batteryTempC))
        }
        return out
    }

    @Deprecated("v0.2.0 compat - remove in Phase 2/3; use parsePeerStatePayload")
    @Suppress("DEPRECATION")
    fun parseHeartbeatPayload(payload: ByteArray): HeartbeatPayload? {
        if (payload.size < 4) return null
        val tag = readInt32(payload, 0)
        val temp = if (payload.size >= 6) readInt16(payload, 4) else null
        return HeartbeatPayload(sessionTag = tag, batteryTempDeciC = temp)
    }

    @Deprecated("v0.2.0 compat - remove in Phase 2/3; use parseByePayload")
    fun parseByeSessionTag(payload: ByteArray): Int? {
        if (payload.size < 4) return null
        return readInt32(payload, 0)
    }

    // -------------------------------------------------------------------------
    // Internal helpers
    // -------------------------------------------------------------------------

    private fun sanitizeBatteryByte(batteryPct: Int): Byte {
        return if (batteryPct in 0..100) batteryPct.toByte() else BATTERY_UNKNOWN.toByte()
    }

    internal fun truncateUtf8(input: String, maxBytes: Int): ByteArray {
        val trimmed = input.trim()
        if (trimmed.isEmpty() || maxBytes <= 0) return ByteArray(0)
        val full = trimmed.toByteArray(StandardCharsets.UTF_8)
        if (full.size <= maxBytes) return full

        val sb = StringBuilder(trimmed.length)
        var usedBytes = 0
        var i = 0
        while (i < trimmed.length) {
            val cp = trimmed.codePointAt(i)
            val charCount = Character.charCount(cp)
            val charBytes = when {
                cp <= 0x7F -> 1
                cp <= 0x7FF -> 2
                cp <= 0xFFFF -> 3
                else -> 4
            }
            if (usedBytes + charBytes > maxBytes) break
            sb.appendCodePoint(cp)
            usedBytes += charBytes
            i += charCount
        }
        return sb.toString().toByteArray(StandardCharsets.UTF_8)
    }

    private fun writeUInt16(buf: ByteArray, offset: Int, value: Int) {
        val v = value and 0xFFFF
        buf[offset] = (v ushr 8).toByte()
        buf[offset + 1] = (v and 0xFF).toByte()
    }

    private fun readUInt16(buf: ByteArray, offset: Int): Int {
        return ((buf[offset].toInt() and 0xFF) shl 8) or (buf[offset + 1].toInt() and 0xFF)
    }

    private fun writeInt16(buf: ByteArray, offset: Int, value: Short) {
        val v = value.toInt()
        buf[offset] = ((v shr 8) and 0xFF).toByte()
        buf[offset + 1] = (v and 0xFF).toByte()
    }

    private fun readInt16(buf: ByteArray, offset: Int): Short {
        return (((buf[offset].toInt() and 0xFF) shl 8) or (buf[offset + 1].toInt() and 0xFF)).toShort()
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
