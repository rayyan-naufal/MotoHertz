package com.motohertz.intercom

import com.motohertz.intercom.core.VoxDetector
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.pow

class VoxDetectorTest {

    private fun frameAtDb(db: Float, samples: Int = 320): ShortArray {
        val amp = (32768.0 * 10.0.pow(db / 20.0)).toInt().coerceIn(0, 32767).toShort()
        return ShortArray(samples) { amp }
    }

    @Test
    fun silenceRemainsClosed() {
        val vox = VoxDetector(thresholdDb = -35f, hangoverMs = 1000L)
        val silence = ShortArray(320)
        val res = vox.processFrame(silence, nowMs = 1000L)
        assertFalse(res.isOpen)
        assertFalse(res.justOpened)
        assertFalse(res.justClosed)
        assertTrue(res.rmsDb <= -90f)
    }

    @Test
    fun thresholdCrossingOpensAndHangoverHoldsBeforeClosing() {
        val vox = VoxDetector(thresholdDb = -35f, hangoverMs = 1000L, hysteresisDb = 3f)
        val loud = frameAtDb(-25f)
        val quiet = frameAtDb(-55f)

        // Speech opens gate
        val openRes = vox.processFrame(loud, nowMs = 1000L)
        assertTrue(openRes.isOpen)
        assertTrue(openRes.justOpened)
        assertFalse(openRes.justClosed)

        // Quiet within hangover stays open
        val holdRes = vox.processFrame(quiet, nowMs = 1999L)
        assertTrue(holdRes.isOpen)
        assertFalse(holdRes.justClosed)

        // At hangover expiry (1000 + 1000 = 2000), gate closes cleanly once
        val closeRes = vox.processFrame(quiet, nowMs = 2000L)
        assertFalse(closeRes.isOpen)
        assertTrue(closeRes.justClosed)

        // Next quiet frame does not re-emit justClosed
        val afterClose = vox.processFrame(quiet, nowMs = 2020L)
        assertFalse(afterClose.isOpen)
        assertFalse(afterClose.justClosed)
    }

    @Test
    fun hysteresisKeepsGateOpenJustBelowOpeningThreshold() {
        val vox = VoxDetector(thresholdDb = -35f, hangoverMs = 800L, hysteresisDb = 3f)
        val midVoice = frameAtDb(-37f) // Below -35 dB open threshold, above -38 dB keep-open threshold
        val loud = frameAtDb(-28f)

        // While closed, -37 dB must NOT open gate
        assertFalse(vox.processFrame(midVoice, nowMs = 0L).isOpen)

        // Loud voice opens gate
        assertTrue(vox.processFrame(loud, nowMs = 100L).isOpen)

        // Sustained -37 dB refreshes hangover indefinitely because -37 >= (-35 - 3)
        assertTrue(vox.processFrame(midVoice, nowMs = 500L).isOpen)
        assertTrue(vox.processFrame(midVoice, nowMs = 1200L).isOpen)
        assertTrue(vox.processFrame(midVoice, nowMs = 1900L).isOpen)
    }

    @Test
    fun resetClosesGateImmediately() {
        val vox = VoxDetector(thresholdDb = -35f, hangoverMs = 2000L)
        assertTrue(vox.processFrame(frameAtDb(-20f), nowMs = 100L).isOpen)
        assertTrue(vox.isOpen())

        vox.reset()
        assertFalse(vox.isOpen())
        assertFalse(vox.processFrame(ShortArray(320), nowMs = 120L).isOpen)
    }
}
