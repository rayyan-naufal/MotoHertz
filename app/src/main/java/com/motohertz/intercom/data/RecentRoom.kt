package com.motohertz.intercom.data

import androidx.compose.runtime.Immutable
import com.motohertz.intercom.core.PacketProtocol
import com.motohertz.intercom.core.QrPayloadCodec
import com.motohertz.intercom.transport.TransportId
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.charset.StandardCharsets

/**
 * Saved room entry backing 1-tap Quick Reconnect on the Lobby screen.
 */
@Immutable
data class RecentRoom(
    val roomPin: String,
    val roomName: String,
    val partnerName: String = "",
    val wasHost: Boolean = true,
    val lastTransport: TransportId? = null,
    val btAddress: String = "",
    val lanIp: String = "",
    val lanPort: Int = QrPayloadCodec.DEFAULT_LAN_PORT,
    val internetRoomCode: String = "",
    val lastConnectedAtMs: Long = 0L
)

/**
 * Lightweight zero-dependency persistence codec for [RecentRoom] lists (no Gson/Moshi bloat).
 * Encodes one URL-escaped key=value record per line.
 */
object RecentRoomCodec {
    const val MAX_ENTRIES: Int = 5

    fun encodeList(rooms: List<RecentRoom>): String {
        if (rooms.isEmpty()) return ""
        return rooms.take(MAX_ENTRIES).joinToString("\n") { room ->
            buildString {
                append("p=").append(PacketProtocol.normalizePin(room.roomPin))
                append("&r=").append(enc(room.roomName.trim().take(24)))
                append("&n=").append(enc(room.partnerName.trim().take(24)))
                append("&h=").append(if (room.wasHost) "1" else "0")
                room.lastTransport?.let { append("&t=").append(it.name) }
                if (room.btAddress.isNotBlank()) append("&b=").append(enc(room.btAddress.trim().uppercase()))
                if (room.lanIp.isNotBlank()) append("&l=").append(enc(room.lanIp.trim()))
                if (room.lanPort != QrPayloadCodec.DEFAULT_LAN_PORT && room.lanPort in 1..65535) {
                    append("&o=").append(room.lanPort)
                }
                if (room.internetRoomCode.isNotBlank()) {
                    append("&i=").append(enc(room.internetRoomCode.trim().uppercase()))
                }
                if (room.lastConnectedAtMs > 0L) {
                    append("&ts=").append(room.lastConnectedAtMs)
                }
            }
        }
    }

    fun decodeList(raw: String): List<RecentRoom> {
        if (raw.isBlank()) return emptyList()
        val result = ArrayList<RecentRoom>(MAX_ENTRIES)
        for (line in raw.lineSequence()) {
            if (line.isBlank()) continue
            val map = LinkedHashMap<String, String>()
            for (pair in line.split('&')) {
                val eq = pair.indexOf('=')
                if (eq <= 0) continue
                val key = pair.substring(0, eq)
                val value = dec(pair.substring(eq + 1)) ?: continue
                map[key] = value
            }
            val pin = map["p"]?.takeIf { it.length == 4 && it.all(Char::isDigit) } ?: continue
            val transport = map["t"]?.let { name ->
                runCatching { TransportId.valueOf(name) }.getOrNull()
            }
            val port = map["o"]?.toIntOrNull()?.takeIf { it in 1..65535 }
                ?: QrPayloadCodec.DEFAULT_LAN_PORT
            val ts = map["ts"]?.toLongOrNull() ?: 0L
            result.add(
                RecentRoom(
                    roomPin = pin,
                    roomName = map["r"].orEmpty(),
                    partnerName = map["n"].orEmpty(),
                    wasHost = map["h"] != "0",
                    lastTransport = transport,
                    btAddress = map["b"].orEmpty(),
                    lanIp = map["l"].orEmpty(),
                    lanPort = port,
                    internetRoomCode = map["i"].orEmpty(),
                    lastConnectedAtMs = ts
                )
            )
            if (result.size >= MAX_ENTRIES) break
        }
        return result
    }

    /**
     * Inserts or updates [room] at the front of [existing], deduplicating by `(roomPin, wasHost)`
     * and capping to [MAX_ENTRIES].
     */
    fun upsert(existing: List<RecentRoom>, room: RecentRoom): List<RecentRoom> {
        val normPin = PacketProtocol.normalizePin(room.roomPin)
        val normalized = room.copy(roomPin = normPin)
        val filtered = existing.filterNot {
            it.roomPin == normPin && it.wasHost == normalized.wasHost
        }
        return (listOf(normalized) + filtered).take(MAX_ENTRIES)
    }

    private fun enc(value: String): String =
        URLEncoder.encode(value, StandardCharsets.UTF_8.name()).replace("+", "%20")

    private fun dec(value: String): String? =
        runCatching { URLDecoder.decode(value, StandardCharsets.UTF_8.name()) }.getOrNull()
}
