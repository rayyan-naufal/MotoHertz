package com.motohertz.intercom.core

import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.charset.StandardCharsets

/**
 * Pure-Kotlin encoder/decoder for offline MotoHertz room-join QR codes.
 *
 * Format:
 * `motohertz://join?v=1&pin=1234[&bt=AA:BB:CC:DD:EE:FF][&name=Samsung%20S22]`
 */
object QrPayloadCodec {
    const val SCHEME: String = "motohertz"
    const val HOST: String = "join"
    const val VERSION: Int = 1

    private val MAC_REGEX = Regex("^[0-9A-Fa-f]{2}(:[0-9A-Fa-f]{2}){5}$")

    data class JoinPayload(
        val version: Int = VERSION,
        val pin: String,
        val btAddress: String = "",
        val hostName: String = ""
    )

    fun encode(pin: String, btAddress: String = "", hostName: String = ""): String {
        val normPin = PacketProtocol.normalizePin(pin)
        val sb = StringBuilder()
            .append(SCHEME).append("://").append(HOST)
            .append("?v=").append(VERSION)
            .append("&pin=").append(normPin)

        val cleanMac = btAddress.trim().uppercase()
        if (isValidMacAddress(cleanMac)) {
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
        val prefix = "$SCHEME://$HOST?"
        if (!trimmed.startsWith(prefix, ignoreCase = true)) return null

        val query = trimmed.substring(prefix.length)
        if (query.isEmpty()) return null

        val params = mutableMapOf<String, String>()
        for (pair in query.split('&')) {
            if (pair.isEmpty()) continue
            val eqIdx = pair.indexOf('=')
            if (eqIdx <= 0) return null
            val key = pair.substring(0, eqIdx).lowercase()
            val value = decodeComponent(pair.substring(eqIdx + 1)) ?: return null
            params[key] = value
        }

        val version = params["v"]?.toIntOrNull() ?: return null
        if (version != VERSION) return null

        val pinRaw = params["pin"] ?: return null
        if (pinRaw.length != 4 || !pinRaw.all { it.isDigit() }) return null

        val btRaw = params["bt"]?.trim()?.uppercase().orEmpty()
        val validBt = if (btRaw.isEmpty()) {
            ""
        } else if (isValidMacAddress(btRaw)) {
            btRaw
        } else {
            return null
        }

        val name = params["name"]?.trim()?.take(32).orEmpty()

        return JoinPayload(
            version = version,
            pin = pinRaw,
            btAddress = validBt,
            hostName = name
        )
    }

    fun isValidMacAddress(mac: String): Boolean = MAC_REGEX.matches(mac.trim())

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
