package com.motohertz.intercom

import com.motohertz.intercom.audio.AudioEngine
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AudioEngineLimiterTest {

    @Test
    fun unityGainLeavesSamplesUnchanged() {
        val pcm = shortArrayOf(0, 1000, -1000, 30_000, -30_000)
        val expected = pcm.copyOf()
        AudioEngine.applyGainAndLimiter(pcm, pcm.size, 1.0f)
        assertArrayEquals(expected, pcm)
    }

    @Test
    fun gainBelowKneeScalesLinearly() {
        val pcm = shortArrayOf(1000, -2000, 5000, -5000)
        AudioEngine.applyGainAndLimiter(pcm, pcm.size, 2.0f)
        assertArrayEquals(shortArrayOf(2000, -4000, 10_000, -10_000), pcm)
    }

    @Test
    fun extremePositiveAndNegativeGainSoftClipsWithoutWraparound() {
        val pcm = shortArrayOf(20_000, -20_000, Short.MAX_VALUE, Short.MIN_VALUE)
        AudioEngine.applyGainAndLimiter(pcm, pcm.size, 3.0f)

        // All positive inputs must stay strictly positive and below 32767, monotonic above knee (26000)
        assertTrue("Expected positive soft-clipped sample > 26000, got ${pcm[0]}", pcm[0] > 26_000)
        assertTrue("Expected peak soft-clipped sample > pcm[0], got ${pcm[2]}", pcm[2] > pcm[0])
        assertTrue("Expected no overflow above Short.MAX_VALUE", pcm[2] <= Short.MAX_VALUE)

        // All negative inputs must stay strictly negative without wrapping positive
        assertTrue("Expected negative soft-clipped sample < -26000, got ${pcm[1]}", pcm[1] < -26_000)
        assertTrue("Expected negative peak < pcm[1], got ${pcm[3]}", pcm[3] < pcm[1])
        assertTrue("Expected no underflow below Short.MIN_VALUE", pcm[3] >= Short.MIN_VALUE)
    }

    @Test
    fun handlesPartialCountSafely() {
        val pcm = shortArrayOf(1000, 2000, 3000, 4000)
        AudioEngine.applyGainAndLimiter(pcm, 2, 2.0f)
        assertEquals(2000.toShort(), pcm[0])
        assertEquals(4000.toShort(), pcm[1])
        assertEquals(3000.toShort(), pcm[2])
        assertEquals(4000.toShort(), pcm[3])
    }
}
