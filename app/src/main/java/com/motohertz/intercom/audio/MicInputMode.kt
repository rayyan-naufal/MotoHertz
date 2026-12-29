package com.motohertz.intercom.audio

/**
 * User-selectable microphone input route.
 *
 * - [AUTO]: prefers Wired/USB Headset Mic -> Bluetooth TWS Mic -> Built-in Phone Mic.
 * - [WIRED_HEADSET]: forces wired 3.5mm or USB-C headset/microphone when connected.
 * - [BLUETOOTH]: forces Bluetooth TWS (BLE Audio / SCO) microphone when connected.
 * - [PHONE_MIC]: forces the phone's built-in microphone (useful with mic-less IEMs).
 */
enum class MicInputMode(val label: String) {
    AUTO("Auto"),
    WIRED_HEADSET("Wired / USB"),
    BLUETOOTH("BT TWS"),
    PHONE_MIC("Phone Mic");

    fun next(): MicInputMode = when (this) {
        AUTO -> WIRED_HEADSET
        WIRED_HEADSET -> BLUETOOTH
        BLUETOOTH -> PHONE_MIC
        PHONE_MIC -> AUTO
    }
}
