package com.motohertz.intercom.core

import androidx.compose.runtime.Immutable
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.security.MessageDigest

/**
 * Pure-Kotlin encoder/decoder for MotoHertz v2 compact room-join QR URIs, with full
 * backwards-compatible v1 decode fallback.
 *
 * v2 Compact URI grammar (target <= 105 bytes for QR Version 6-7 EC-M fast scan):
 * `motohertz://v2?p=<PIN>[&r=<Room>][&h=<Host>][&s=<P2pSsid>][&k=<P2pPass>][&l=<LanIp[:Port]>][&b=<BtHex12>][&i=<RelayRoom>][&u=<RelayUrl>]`
 *
 * Legacy v1 fallback grammar:
 * `motohertz://join?v=1&pin=<PIN>[&bt=AA:BB:CC:DD:EE:FF][&name=<Host>]`
 */
object QrPayloadCodec {
    const val SCHEME: String = "motohertz"
    const val HOST_V2: String = "v2"
    const val HOST_V1: String = "join"
    const val VERSION_V1: Int = 1
    const val VERSION_V2: Int = 2
    const val VERSION: Int = VERSION_V2

    @Deprecated("v0.2.0 compat - remove in Phase 2/3; use HOST_V2", ReplaceWith("HOST_V2"))
    const val HOST: String = HOST_V1

    const val P2P_SSID_PREFIX: String = "DIRECT-MH-"
    const val DEFAULT_LAN_PORT: Int = 45679
    const val PLACEHOLDER_MAC: String = "02:00:00:00:00:00"
    const val PLACEHOLDER_MAC_COMPACT: String = "020000000000"

    const val MAX_ROOM_NAME_LEN: Int = 20
    const val MAX_HOST_NAME_LEN: Int = 16
    const val MAX_P2P_SSID_LEN: Int = 32
    const val MIN_P2P_PASS_LEN: Int = 8
    const val MAX_P2P_PASS_LEN: Int = 63
    const val MAX_RELAY_ROOM_LEN: Int = 10
    const val MAX_RELAY_URL_LEN: Int = 48

    private val MAC_COLON_REGEX = Regex("^[0-9A-Fa-f]{2}(:[0-9A-Fa-f]{2}){5}$")
    private val MAC_COMPACT_REGEX = Regex("^[0-9A-Fa-f]{12}$")
    private val BASE62_CHARS = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz"

    @Immutable
    data class JoinPayload(
        val version: Int = VERSION_V2,
        val pin: String,
        val roomName: String = "",
        val hostName: String = "",
        val p2pSsid: String = "",
        val p2pPassphrase: String = "",
        val lanIp: String = "",
        val lanPort: Int = DEFAULT_LAN_PORT,
        val btAddress: String = "",
        val internetRoomCode: String = "",
        val internetRelayUrl: String = ""
    ) {
        val hasP2pCredentials: Boolean
            get() = p2pSsid.isNotBlank() && p2pPassphrase.length >= MIN_P2P_PASS_LEN

        val hasLanHint: Boolean
            get() = lanIp.isNotBlank()

        val hasBtHint: Boolean
            get() = btAddress.isNotBlank()

        val hasInternetHint: Boolean
            get() = internetRoomCode.isNotBlank()
    }

    fun encode(payload: JoinPayload): String {
        return encode(
            pin = payload.pin,
            roomName = payload.roomName,
            hostName = payload.hostName,
            p2pSsid = payload.p2pSsid,
            p2pPassphrase = payload.p2pPassphrase,
            lanIp = payload.lanIp,
            lanPort = payload.lanPort,
            btAddress = payload.btAddress,
            internetRoomCode = payload.internetRoomCode,
            internetRelayUrl = payload.internetRelayUrl
        )
    }

    fun encode(
        pin: String,
        roomName: String = "",
        hostName: String = "",
        p2pSsid: String = "",
        p2pPassphrase: String = "",
        lanIp: String = "",
        lanPort: Int = DEFAULT_LAN_PORT,
        btAddress: String = "",
        internetRoomCode: String = "",
        internetRelayUrl: String = ""
    ): String {
        val normPin = PacketProtocol.normalizePin(pin)
        val sb = StringBuilder(112)
            .append(SCHEME).append("://").append(HOST_V2)
            .append("?p=").append(normPin)

        val cleanRoom = roomName.trim().take(MAX_ROOM_NAME_LEN)
        if (cleanRoom.isNotEmpty()) {
            sb.append("&r=").append(encodeComponent(cleanRoom))
        }

        val cleanHost = hostName.trim().take(MAX_HOST_NAME_LEN)
        if (cleanHost.isNotEmpty()) {
            sb.append("&h=").append(encodeComponent(cleanHost))
        }

        val cleanSsid = p2pSsid.trim().take(MAX_P2P_SSID_LEN)
        if (cleanSsid.isNotEmpty()) {
            val compactSsid = if (cleanSsid.startsWith(P2P_SSID_PREFIX)) {
                cleanSsid.removePrefix(P2P_SSID_PREFIX)
            } else {
                cleanSsid
            }
            if (compactSsid.isNotEmpty()) {
                sb.append("&s=").append(encodeComponent(compactSsid))
            }
        }

        val cleanPass = p2pPassphrase.trim().take(MAX_P2P_PASS_LEN)
        if (cleanPass.length >= MIN_P2P_PASS_LEN) {
            sb.append("&k=").append(encodeComponent(cleanPass))
        }

        val cleanLanIp = lanIp.trim()
        if (isValidIpv4(cleanLanIp)) {
            sb.append("&l=").append(cleanLanIp)
            if (lanPort != DEFAULT_LAN_PORT && lanPort in 1..65535) {
                sb.append(':').append(lanPort)
            }
        }

        val compactMac = stripMacColons(btAddress)
        if (compactMac != null && compactMac != PLACEHOLDER_MAC_COMPACT) {
            sb.append("&b=").append(compactMac)
        }

        val cleanRelayRoom = internetRoomCode.trim()
            .uppercase()
            .filter { it.isLetterOrDigit() }
            .take(MAX_RELAY_ROOM_LEN)
        if (cleanRelayRoom.isNotEmpty()) {
            sb.append("&i=").append(cleanRelayRoom)
        }

        val cleanRelayUrl = internetRelayUrl.trim().take(MAX_RELAY_URL_LEN)
        if (isValidRelayUrl(cleanRelayUrl)) {
            sb.append("&u=").append(encodeComponent(cleanRelayUrl))
        }

        return sb.toString()
    }

    @Deprecated("v0.2.0 compat - remove in Phase 2/3; use encode() for v2 URIs")
    fun encodeV1(pin: String, btAddress: String = "", hostName: String = ""): String {
        val normPin = PacketProtocol.normalizePin(pin)
        val sb = StringBuilder()
            .append(SCHEME).append("://").append(HOST_V1)
            .append("?v=").append(VERSION_V1)
            .append("&pin=").append(normPin)

        val cleanMac = normalizeMacAddress(btAddress)
        if (cleanMac != null && cleanMac != PLACEHOLDER_MAC) {
            sb.append("&bt=").append(encodeComponent(cleanMac))
        }

        val cleanName = hostName.trim().take(32)
        if (cleanName.isNotEmpty()) {
            sb.append("&name=").append(encodeComponent(cleanName))
        }
        return sb.toString()
    }

    fun decode(raw: String): JoinPayload? {
        val trimmed = raw.trim()
        val v2Prefix = "$SCHEME://$HOST_V2?"
        if (trimmed.startsWith(v2Prefix, ignoreCase = true)) {
            return decodeV2(trimmed.substring(v2Prefix.length))
        }
        val v1Prefix = "$SCHEME://$HOST_V1?"
        if (trimmed.startsWith(v1Prefix, ignoreCase = true)) {
            return decodeV1(trimmed.substring(v1Prefix.length))
        }
        return null
    }

    private fun decodeV2(query: String): JoinPayload? {
        val params = parseQueryParams(query) ?: return null

        val pinRaw = params["p"] ?: return null
        if (pinRaw.length != 4 || !pinRaw.all { it.isDigit() }) return null

        val roomName = params["r"]?.trim()?.take(MAX_ROOM_NAME_LEN).orEmpty()
        val hostName = params["h"]?.trim()?.take(MAX_HOST_NAME_LEN).orEmpty()

        val rawSsid = params["s"]?.trim().orEmpty()
        val p2pSsid = when {
            rawSsid.isEmpty() -> ""
            rawSsid.startsWith("DIRECT-") -> rawSsid.take(MAX_P2P_SSID_LEN)
            else -> (P2P_SSID_PREFIX + rawSsid).take(MAX_P2P_SSID_LEN)
        }

        val rawPass = params["k"]?.trim().orEmpty()
        val p2pPass = if (rawPass.isEmpty()) {
            ""
        } else if (rawPass.length in MIN_P2P_PASS_LEN..MAX_P2P_PASS_LEN) {
            rawPass
        } else {
            return null
        }

        var lanIp = ""
        var lanPort = DEFAULT_LAN_PORT
        val rawLan = params["l"]?.trim().orEmpty()
        if (rawLan.isNotEmpty()) {
            val colonIdx = rawLan.lastIndexOf(':')
            if (colonIdx >= 0) {
                val ipPart = rawLan.substring(0, colonIdx)
                val portPart = rawLan.substring(colonIdx + 1).toIntOrNull() ?: return null
                if (!isValidIpv4(ipPart) || portPart !in 1..65535) return null
                lanIp = ipPart
                lanPort = portPart
            } else {
                if (!isValidIpv4(rawLan)) return null
                lanIp = rawLan
            }
        }

        val rawBt = params["b"]?.trim().orEmpty()
        val btAddress = if (rawBt.isEmpty()) {
            ""
        } else {
            val normalized = normalizeMacAddress(rawBt) ?: return null
            if (normalized == PLACEHOLDER_MAC) "" else normalized
        }

        val rawRelayRoom = params["i"]?.trim()?.uppercase().orEmpty()
        val internetRoomCode = if (rawRelayRoom.isEmpty()) {
            ""
        } else if (rawRelayRoom.length <= MAX_RELAY_ROOM_LEN && rawRelayRoom.all { it.isLetterOrDigit() }) {
            rawRelayRoom
        } else {
            return null
        }

        val rawRelayUrl = params["u"]?.trim().orEmpty()
        val internetRelayUrl = if (rawRelayUrl.isEmpty()) {
            ""
        } else if (rawRelayUrl.length <= MAX_RELAY_URL_LEN && isValidRelayUrl(rawRelayUrl)) {
            rawRelayUrl
        } else {
            return null
        }

        return JoinPayload(
            version = VERSION_V2,
            pin = pinRaw,
            roomName = roomName,
            hostName = hostName,
            p2pSsid = p2pSsid,
            p2pPassphrase = p2pPass,
            lanIp = lanIp,
            lanPort = lanPort,
            btAddress = btAddress,
            internetRoomCode = internetRoomCode,
            internetRelayUrl = internetRelayUrl
        )
    }

    private fun decodeV1(query: String): JoinPayload? {
        val params = parseQueryParams(query) ?: return null

        val version = params["v"]?.toIntOrNull() ?: return null
        if (version != VERSION_V1) return null

        val pinRaw = params["pin"] ?: return null
        if (pinRaw.length != 4 || !pinRaw.all { it.isDigit() }) return null

        val btRaw = params["bt"]?.trim().orEmpty()
        val validBt = if (btRaw.isEmpty()) {
            ""
        } else {
            val normalized = normalizeMacAddress(btRaw) ?: return null
            if (normalized == PLACEHOLDER_MAC) "" else normalized
        }

        val name = params["name"]?.trim()?.take(32).orEmpty()

        return JoinPayload(
            version = VERSION_V1,
            pin = pinRaw,
            hostName = name,
            btAddress = validBt
        )
    }

    /**
     * Derives a deterministic 12-character Base62 Wi-Fi Direct WPA2 passphrase from the
     * 4-digit room PIN and a 4-character public salt (for silent Nearby Radar + PIN join).
     */
    fun deriveP2pPassphrase(pin: String, salt4: String): String {
        val normPin = PacketProtocol.normalizePin(pin)
        val cleanSalt = salt4.trim().take(8)
        val digest = MessageDigest.getInstance("SHA-256")
            .digest("MHv2-P2P:$normPin:$cleanSalt".toByteArray(StandardCharsets.UTF_8))
        val sb = StringBuilder(12)
        for (i in 0 until 12) {
            val idx = (digest[i].toInt() and 0xFF) % BASE62_CHARS.length
            sb.append(BASE62_CHARS[idx])
        }
        return sb.toString()
    }

    fun isValidMacAddress(mac: String): Boolean = MAC_COLON_REGEX.matches(mac.trim())

    fun normalizeMacAddress(mac: String): String? {
        val trimmed = mac.trim().uppercase()
        if (MAC_COLON_REGEX.matches(trimmed)) return trimmed
        if (MAC_COMPACT_REGEX.matches(trimmed)) {
            return buildString(17) {
                for (i in 0 until 12 step 2) {
                    if (i > 0) append(':')
                    append(trimmed, i, i + 2)
                }
            }
        }
        return null
    }

    fun stripMacColons(mac: String): String? {
        val normalized = normalizeMacAddress(mac) ?: return null
        return normalized.replace(":", "")
    }

    fun isValidIpv4(ip: String): Boolean {
        val trimmed = ip.trim()
        if (trimmed.isEmpty()) return false
        val parts = trimmed.split('.')
        if (parts.size != 4) return false
        for (part in parts) {
            if (part.isEmpty() || part.length > 3 || !part.all { it.isDigit() }) return false
            if (part.length > 1 && part[0] == '0') return false
            val octet = part.toIntOrNull() ?: return false
            if (octet !in 0..255) return false
        }
        return true
    }

    fun isValidRelayUrl(url: String): Boolean {
        val lower = url.trim().lowercase()
        return (lower.startsWith("udp://") || lower.startsWith("wss://") || lower.startsWith("ws://")) &&
            lower.length > 6
    }

    private fun parseQueryParams(query: String): Map<String, String>? {
        if (query.isEmpty()) return null
        val params = LinkedHashMap<String, String>()
        for (pair in query.split('&')) {
            if (pair.isEmpty()) continue
            val eqIdx = pair.indexOf('=')
            if (eqIdx <= 0) return null
            val key = pair.substring(0, eqIdx).lowercase()
            val value = decodeComponent(pair.substring(eqIdx + 1)) ?: return null
            params[key] = value
        }
        return params
    }

    private fun encodeComponent(value: String): String {
        return URLEncoder.encode(value, StandardCharsets.UTF_8.name())
            .replace("+", "%20")
    }

    private fun decodeComponent(value: String): String? {
        return runCatching {
            URLDecoder.decode(value, StandardCharsets.UTF_8.name())
        }.getOrNull()
    }
}

typealias JoinPayloadV2 = QrPayloadCodec.JoinPayload
