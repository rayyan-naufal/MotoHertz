package com.motohertz.intercom.audio

/**
 * User-selectable audio output route.
 *
 * - [AUTO]: prefers Bluetooth TWS -> Wired/USB headset -> Loudspeaker -> Earpiece.
 * - [BLUETOOTH]: forces Bluetooth TWS (SCO / BLE headset) when available.
 * - [SPEAKER]: forces main loudspeaker.
 * - [EARPIECE]: forces top phone earpiece.
 */
enum class AudioOutputMode(val label: String) {
    AUTO("Auto"),
    BLUETOOTH("BT TWS"),
    SPEAKER("Speaker"),
    EARPIECE("Earpiece");

    fun next(): AudioOutputMode = when (this) {
        AUTO -> SPEAKER
        SPEAKER -> BLUETOOTH
        BLUETOOTH -> EARPIECE
        EARPIECE -> AUTO
    }
}
