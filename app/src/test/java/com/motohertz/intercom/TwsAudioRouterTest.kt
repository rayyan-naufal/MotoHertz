package com.motohertz.intercom

import android.media.AudioDeviceInfo
import android.media.AudioManager
import com.motohertz.intercom.audio.AudioOutputMode
import com.motohertz.intercom.audio.MicInputMode
import com.motohertz.intercom.audio.TwsAudioRouter
import com.motohertz.intercom.audio.TwsAudioRouter.AudioDeviceCandidate
import com.motohertz.intercom.audio.TwsAudioRouter.CallInterruptionMachine
import com.motohertz.intercom.audio.TwsAudioRouter.InputDeviceCandidate
import com.motohertz.intercom.domain.MicDeviceType
import com.motohertz.intercom.domain.RouteDeviceType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TwsAudioRouterTest {

    private val bleBuds = AudioDeviceCandidate(1, RouteDeviceType.BLE_AUDIO, "Galaxy Buds2 Pro")
    private val scoBuds = AudioDeviceCandidate(2, RouteDeviceType.BLUETOOTH_SCO, "Galaxy Buds2 Pro")
    private val a2dpBuds = AudioDeviceCandidate(3, RouteDeviceType.BLUETOOTH_A2DP_ONLY, "Redmi Buds 5")
    private val wired = AudioDeviceCandidate(4, RouteDeviceType.WIRED_HEADSET, "Wired Headset")
    private val speaker = AudioDeviceCandidate(5, RouteDeviceType.SPEAKER, "Phone Speaker")
    private val earpiece = AudioDeviceCandidate(6, RouteDeviceType.EARPIECE, "Earpiece")

    @Test
    fun api31RouteSelectionPrefersBleAudioBeforeClassicScoWithScoSecondaryFallback() {
        val all = listOf(earpiece, speaker, wired, scoBuds, bleBuds)

        val autoSel = TwsAudioRouter.selectPreferredCandidate(AudioOutputMode.AUTO, all)
        assertEquals(bleBuds, autoSel.primary)
        assertEquals(scoBuds, autoSel.secondaryBluetooth)
        assertFalse(autoSel.isFallback)

        val btSel = TwsAudioRouter.selectPreferredCandidate(AudioOutputMode.BLUETOOTH, all)
        assertEquals(bleBuds, btSel.primary)
        assertEquals(scoBuds, btSel.secondaryBluetooth)
        assertFalse(btSel.isFallback)

        // When only SCO is available, picks SCO cleanly
        val scoOnlySel = TwsAudioRouter.selectPreferredCandidate(
            AudioOutputMode.AUTO,
            listOf(speaker, scoBuds, earpiece)
        )
        assertEquals(scoBuds, scoOnlySel.primary)
        assertNull(scoOnlySel.secondaryBluetooth)
        assertFalse(scoOnlySel.isFallback)
    }

    @Test
    fun explicitSpeakerEarpieceAndNoBtFallbackAreRespected() {
        val withBt = listOf(bleBuds, wired, speaker, earpiece)
        assertEquals(speaker, TwsAudioRouter.selectPreferredCandidate(AudioOutputMode.SPEAKER, withBt).primary)
        assertEquals(earpiece, TwsAudioRouter.selectPreferredCandidate(AudioOutputMode.EARPIECE, withBt).primary)

        // BLUETOOTH requested when no BT exists -> falls back to wired/speaker with isFallback = true
        val noBtSel = TwsAudioRouter.selectPreferredCandidate(
            AudioOutputMode.BLUETOOTH,
            listOf(speaker, earpiece)
        )
        assertEquals(speaker, noBtSel.primary)
        assertTrue(noBtSel.isFallback)
    }

    @Test
    fun passiveLobbyDiscoveryRecognizesA2dpOnlyTwsAndStripsGenericBuildModel() {
        val passive = TwsAudioRouter.selectPassiveCandidate(listOf(speaker, a2dpBuds, earpiece))
        assertEquals(a2dpBuds, passive)
        assertEquals("Redmi Buds 5", TwsAudioRouter.findBestConnectedTwsName(listOf(speaker, a2dpBuds)))

        // Preserves real product names, strips blank or Build.MODEL
        assertEquals(
            "Galaxy Buds2 Pro",
            TwsAudioRouter.resolveFriendlyDeviceName("Galaxy Buds2 Pro", RouteDeviceType.BLE_AUDIO, "SM-S901B")
        )
        assertEquals(
            "LE Audio TWS",
            TwsAudioRouter.resolveFriendlyDeviceName("SM-S901B", RouteDeviceType.BLE_AUDIO, "SM-S901B")
        )
        assertEquals(
            "Bluetooth TWS",
            TwsAudioRouter.resolveFriendlyDeviceName("   ", RouteDeviceType.BLUETOOTH_SCO, "SM-S901B")
        )
        assertEquals(
            "Phone Speaker",
            TwsAudioRouter.resolveFriendlyDeviceName("SM-S901B", RouteDeviceType.SPEAKER, "SM-S901B")
        )
    }

    @Test
    fun callInterruptionMachineSupportsMapsDuckingAndDebouncedCallResume() {
        val machine = CallInterruptionMachine()

        // Google Maps / Waze prompt: ducks when enabled, NEVER pauses intercom!
        val duckOn = machine.onAudioFocusChange(
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK,
            mapsDuckingEnabled = true
        )
        assertFalse(machine.isCallPaused)
        assertTrue(machine.isDucked)
        assertTrue(duckOn.duckingChanged)
        assertTrue(duckOn.isDucked)

        // Maps prompt ends -> restores unity gain
        val duckOff = machine.onAudioFocusChange(AudioManager.AUDIOFOCUS_GAIN, mapsDuckingEnabled = true)
        assertFalse(machine.isDucked)
        assertTrue(duckOff.duckingChanged)
        assertFalse(duckOff.scheduleResumeDebounce)

        // When mapsDuckingEnabled = false, CAN_DUCK neither pauses nor ducks
        val ignoredDuck = machine.onAudioFocusChange(
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK,
            mapsDuckingEnabled = false
        )
        assertFalse(machine.isDucked)
        assertFalse(machine.isCallPaused)
        assertFalse(ignoredDuck.duckingChanged)

        // Incoming cellular call: both focus loss AND MODE_IN_CALL
        val callFocus = machine.onAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT, mapsDuckingEnabled = true)
        assertTrue(callFocus.enteredCallPause)
        assertTrue(machine.isCallPaused)

        val callMode = machine.onSystemCallModeChanged(isSystemCallMode = true)
        assertFalse("Already paused; should not double-trigger enter", callMode.enteredCallPause)
        assertTrue(callMode.cancelResumeDebounce)

        // Focus returns BEFORE call mode exits -> must NOT resume yet!
        val earlyFocusGain = machine.onAudioFocusChange(AudioManager.AUDIOFOCUS_GAIN, mapsDuckingEnabled = true)
        assertFalse(earlyFocusGain.scheduleResumeDebounce)
        assertFalse(machine.completeResumeAfterDebounce())
        assertTrue(machine.isCallPaused)

        // Call mode exits -> schedules 500 ms debounce; after debounce fires, cleanly resumes!
        val callEnded = machine.onSystemCallModeChanged(isSystemCallMode = false)
        assertTrue(callEnded.scheduleResumeDebounce)
        assertTrue(machine.completeResumeAfterDebounce())
        assertFalse(machine.isCallPaused)
    }

    @Test
    fun systemCallModeClassificationAndOneUiRetryScheduleMatchSpec() {
        assertTrue(TwsAudioRouter.isSystemCallAudioMode(AudioManager.MODE_RINGTONE, sdkInt = 26))
        assertTrue(TwsAudioRouter.isSystemCallAudioMode(AudioManager.MODE_IN_CALL, sdkInt = 26))
        assertFalse(TwsAudioRouter.isSystemCallAudioMode(AudioManager.MODE_IN_COMMUNICATION, sdkInt = 35))
        assertFalse(TwsAudioRouter.isSystemCallAudioMode(AudioManager.MODE_NORMAL, sdkInt = 35))
        assertTrue(TwsAudioRouter.isSystemCallAudioMode(TwsAudioRouter.MODE_CALL_SCREENING_API30, sdkInt = 31))
        assertTrue(TwsAudioRouter.isSystemCallAudioMode(TwsAudioRouter.MODE_CALL_REDIRECT_API33, sdkInt = 33))
        assertTrue(TwsAudioRouter.isSystemCallAudioMode(TwsAudioRouter.MODE_COMMUNICATION_REDIRECT_API33, sdkInt = 34))

        // Bounded One UI / HyperOS pending retry backoff: 300, 600, 1000 ms, then stop
        assertEquals(300L, TwsAudioRouter.nextRetryDelayMs(0))
        assertEquals(600L, TwsAudioRouter.nextRetryDelayMs(1))
        assertEquals(1_000L, TwsAudioRouter.nextRetryDelayMs(2))
        assertNull(TwsAudioRouter.nextRetryDelayMs(3))

        // BLE Headset classified only on API 31+
        assertEquals(
            RouteDeviceType.BLE_AUDIO,
            TwsAudioRouter.classifyAudioDeviceType(TwsAudioRouter.DEVICE_TYPE_BLE_HEADSET, sdkInt = 31)
        )
        assertEquals(
            RouteDeviceType.UNKNOWN,
            TwsAudioRouter.classifyAudioDeviceType(TwsAudioRouter.DEVICE_TYPE_BLE_HEADSET, sdkInt = 30)
        )
    }

    @Test
    fun wiredHeadphonesAndUsbDevicesAreClassifiedAsWiredOutputAndInput() {
        assertEquals(
            RouteDeviceType.WIRED_HEADSET,
            TwsAudioRouter.classifyAudioDeviceType(AudioDeviceInfo.TYPE_WIRED_HEADPHONES, sdkInt = 34)
        )
        assertEquals(
            RouteDeviceType.WIRED_HEADSET,
            TwsAudioRouter.classifyAudioDeviceType(AudioDeviceInfo.TYPE_USB_DEVICE, sdkInt = 34)
        )
        assertEquals(
            MicDeviceType.WIRED_HEADSET,
            TwsAudioRouter.classifyInputDeviceType(AudioDeviceInfo.TYPE_WIRED_HEADSET, sdkInt = 34)
        )
        assertEquals(
            MicDeviceType.WIRED_HEADSET,
            TwsAudioRouter.classifyInputDeviceType(AudioDeviceInfo.TYPE_USB_HEADSET, sdkInt = 34)
        )
        assertEquals(
            MicDeviceType.WIRED_HEADSET,
            TwsAudioRouter.classifyInputDeviceType(AudioDeviceInfo.TYPE_USB_DEVICE, sdkInt = 34)
        )
        assertEquals(
            MicDeviceType.PHONE_MIC,
            TwsAudioRouter.classifyInputDeviceType(AudioDeviceInfo.TYPE_BUILTIN_MIC, sdkInt = 34)
        )
        assertEquals(
            MicDeviceType.BLE_AUDIO,
            TwsAudioRouter.classifyInputDeviceType(TwsAudioRouter.DEVICE_TYPE_BLE_HEADSET, sdkInt = 31)
        )
    }

    @Test
    fun micInputSelectionPrefersWiredInAutoAndHonorsExplicitOverrides() {
        val wiredMic = InputDeviceCandidate(10, MicDeviceType.WIRED_HEADSET, "USB-C Headset")
        val bleMic = InputDeviceCandidate(11, MicDeviceType.BLE_AUDIO, "Galaxy Buds2 Pro Mic")
        val scoMic = InputDeviceCandidate(12, MicDeviceType.BLUETOOTH_SCO, "Redmi Buds Mic")
        val phoneMic = InputDeviceCandidate(13, MicDeviceType.PHONE_MIC, "Phone Mic")

        val all = listOf(phoneMic, scoMic, bleMic, wiredMic)

        // AUTO prefers Wired/USB -> BLE -> SCO -> Phone
        val autoWithWired = TwsAudioRouter.selectPreferredMicCandidate(MicInputMode.AUTO, all)
        assertEquals(wiredMic, autoWithWired.primary)
        assertFalse(autoWithWired.isFallback)

        val autoWithoutWired = TwsAudioRouter.selectPreferredMicCandidate(
            MicInputMode.AUTO,
            listOf(phoneMic, scoMic, bleMic)
        )
        assertEquals(bleMic, autoWithoutWired.primary)
        assertFalse(autoWithoutWired.isFallback)

        // Explicit PHONE_MIC forces built-in mic even when wired/BT are plugged in
        val forcePhone = TwsAudioRouter.selectPreferredMicCandidate(MicInputMode.PHONE_MIC, all)
        assertEquals(phoneMic, forcePhone.primary)
        assertFalse(forcePhone.isFallback)

        // Explicit WIRED_HEADSET forces wired mic; marks fallback if unplugged
        val forceWired = TwsAudioRouter.selectPreferredMicCandidate(MicInputMode.WIRED_HEADSET, all)
        assertEquals(wiredMic, forceWired.primary)
        assertFalse(forceWired.isFallback)

        val wiredUnplugged = TwsAudioRouter.selectPreferredMicCandidate(
            MicInputMode.WIRED_HEADSET,
            listOf(phoneMic, scoMic)
        )
        assertEquals(phoneMic, wiredUnplugged.primary)
        assertTrue(wiredUnplugged.isFallback)

        // Explicit BLUETOOTH forces BT mic; marks fallback if disconnected
        val forceBt = TwsAudioRouter.selectPreferredMicCandidate(MicInputMode.BLUETOOTH, all)
        assertEquals(bleMic, forceBt.primary)
        assertFalse(forceBt.isFallback)

        val btDisconnected = TwsAudioRouter.selectPreferredMicCandidate(
            MicInputMode.BLUETOOTH,
            listOf(phoneMic, wiredMic)
        )
        assertEquals(wiredMic, btDisconnected.primary)
        assertTrue(btDisconnected.isFallback)
    }
}
