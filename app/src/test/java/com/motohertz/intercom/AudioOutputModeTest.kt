package com.motohertz.intercom

import com.motohertz.intercom.audio.AudioOutputMode
import org.junit.Assert.assertEquals
import org.junit.Test

class AudioOutputModeTest {

    @Test
    fun cyclesThroughAllOutputModesInOrder() {
        assertEquals(AudioOutputMode.SPEAKER, AudioOutputMode.AUTO.next())
        assertEquals(AudioOutputMode.BLUETOOTH, AudioOutputMode.SPEAKER.next())
        assertEquals(AudioOutputMode.EARPIECE, AudioOutputMode.BLUETOOTH.next())
        assertEquals(AudioOutputMode.AUTO, AudioOutputMode.EARPIECE.next())
    }
}
