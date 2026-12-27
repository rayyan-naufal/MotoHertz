package com.motohertz.intercom

import com.motohertz.intercom.core.VoxDetector
import org.junit.Assert.assertEquals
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
        val open = vox.evaluateFrame(silence, nowMs = 1000L)
        assertFalse(open)
        assertFalse(vox.justOpened)
        assertFalse(vox.justClosed)
        assertTrue(vox.lastRmsDb <= -90f)
    }

    @Test
    fun loudPunchThroughOpensOnFrame1AndHangoverHoldsBeforeClosing() {
        val vox = VoxDetector(thresholdDb = -35f, hangoverMs = 900L, hysteresisDb = 3f)
        val loud = frameAtDb(-25f) // +10 dB over -35 dB -> >= +8 dB punch-through
        val quiet = frameAtDb(-55f)

        // Loud speech opens immediately on frame 1 without pre-roll
        assertTrue(vox.evaluateFrame(loud, nowMs = 1000L))
        assertTrue(vox.justOpened)
        assertFalse(vox.needsPreRoll)
        assertFalse(vox.justClosed)

        // Quiet within 900 ms hangover stays open
        assertTrue(vox.evaluateFrame(quiet, nowMs = 1899L))
        assertFalse(vox.justClosed)

        // At hangover expiry (1000 + 900 = 1900), gate closes cleanly once
        assertFalse(vox.evaluateFrame(quiet, nowMs = 1900L))
        assertTrue(vox.justClosed)

        // Next quiet frame does not re-emit justClosed
        assertFalse(vox.evaluateFrame(quiet, nowMs = 1920L))
        assertFalse(vox.justClosed)
    }

    @Test
    fun twoFrameClickRejectBlocksSingleImpulseAndSignalsPreRollOnSpeech() {
        val vox = VoxDetector(thresholdDb = -35f, hangoverMs = 900L, adaptiveNoiseFloor = false)
        val moderateSpeech = frameAtDb(-31f) // +4 dB above -35 dB (below +8 dB punch-through)
        val quiet = frameAtDb(-58f)

        // Single 20 ms click/bump above threshold must NOT open gate!
        assertFalse(vox.evaluateFrame(moderateSpeech, nowMs = 100L))
        assertFalse(vox.justOpened)

        // Followed by quiet resets attack counter
        assertFalse(vox.evaluateFrame(quiet, nowMs = 120L))

        // Two consecutive speech frames open gate and request 1-frame pre-roll so first syllable isn't clipped!
        assertFalse(vox.evaluateFrame(moderateSpeech, nowMs = 200L))
        assertTrue(vox.evaluateFrame(moderateSpeech, nowMs = 220L))
        assertTrue(vox.justOpened)
        assertTrue("Multi-frame attack opening must request pre-roll", vox.needsPreRoll)
    }

    @Test
    fun hysteresisKeepsGateOpenJustBelowOpeningThreshold() {
        val vox = VoxDetector(thresholdDb = -35f, hangoverMs = 800L, hysteresisDb = 3f, adaptiveNoiseFloor = false)
        val midVoice = frameAtDb(-37f) // Below -35 dB open threshold, above -38 dB keep-open threshold
        val normalVoice = frameAtDb(-30f)

        // While closed, -37 dB must NOT open gate even across multiple frames
        assertFalse(vox.evaluateFrame(midVoice, nowMs = 0L))
        assertFalse(vox.evaluateFrame(midVoice, nowMs = 20L))

        // Two consecutive frames of normal voice open gate
        assertFalse(vox.evaluateFrame(normalVoice, nowMs = 100L))
        assertTrue(vox.evaluateFrame(normalVoice, nowMs = 120L))

        // Sustained -37 dB refreshes hangover indefinitely because -37 >= (-35 - 3)
        assertTrue(vox.evaluateFrame(midVoice, nowMs = 500L))
        assertTrue(vox.evaluateFrame(midVoice, nowMs = 1200L))
        assertTrue(vox.evaluateFrame(midVoice, nowMs = 1900L))
    }

    @Test
    fun adaptiveWindFloorFreezesDuringModulatedSpeechAndUnsticksOnSteadyWindRoar() {
        val vox = VoxDetector(
            thresholdDb = -35f,
            hangoverMs = 900L,
            adaptiveNoiseFloor = true,
            adaptiveMarginDb = 8f
        )

        // 1) Modulated speech for 4 seconds (oscillating -22 dB / -34 dB) must keep noiseFloor frozen!
        val speechHi = frameAtDb(-22f)
        val speechLo = frameAtDb(-34f)
        var t = 0L
        val initialFloor = vox.noiseFloorDb
        repeat(200) { idx -> // 4.0 seconds @ 20 ms
            val frame = if ((idx / 2) % 2 == 0) speechHi else speechLo
            vox.evaluateFrame(frame, nowMs = t)
            t += 20L
        }
        assertTrue("Modulated speech should keep gate open", vox.isGateOpen)
        assertTrue(
            "Adaptive floor must remain frozen during modulated speech (was $initialFloor, now ${vox.noiseFloorDb})",
            vox.noiseFloorDb <= initialFloor + 1.0f
        )

        // 2) Steady constant highway wind roar at -28 dBFS jams gate open, then unsticks after freeze + climb!
        vox.reset(resetNoiseFloor = true)
        val steadyWind = frameAtDb(-28f)
        t = 0L
        // First 2.0 s (< 2.5 s freeze): floor stays frozen near -60 dB and gate stays open
        repeat(100) {
            vox.evaluateFrame(steadyWind, nowMs = t)
            t += 20L
        }
        assertTrue("Gate still open during initial 2.5 s speech freeze", vox.isGateOpen)
        assertEquals(-60f, vox.noiseFloorDb, 1.5f)

        // Continue steady wind for another 12 seconds -> variance-gated unstick climbs floor and closes gate!
        repeat(600) {
            vox.evaluateFrame(steadyWind, nowMs = t)
            t += 20L
        }
        assertFalse("Adaptive wind floor must unstick and close gate under prolonged steady wind", vox.isGateOpen)
        assertTrue("Noise floor should climb toward -28 dB wind, got ${vox.noiseFloorDb}", vox.noiseFloorDb > -35f)

        // 3) Wind stops (traffic light at -62 dBFS) -> fast decay pulls noiseFloor down quickly!
        val quietStop = frameAtDb(-62f)
        val floorBeforeStop = vox.noiseFloorDb
        repeat(30) { // 600 ms
            vox.evaluateFrame(quietStop, nowMs = t)
            t += 20L
        }
        assertTrue(
            "Noise floor must decay rapidly when stopping at traffic light ($floorBeforeStop -> ${vox.noiseFloorDb})",
            vox.noiseFloorDb < floorBeforeStop - 15f
        )
    }

    @Test
    fun autoSetFloorCalibrationComputesSafeThresholdAndPopulatesMeterState() {
        val vox = VoxDetector(thresholdDb = -35f, adaptiveMarginDb = 8f)
        var completedThreshold: Int? = null
        var completedFloor: Float? = null

        vox.startAutoFloorCalibration(durationMs = 1_500L) { recThresh, floorDb ->
            completedThreshold = recThresh
            completedFloor = floorDb
        }
        assertTrue(vox.isCalibratingAutoFloor())

        // Feed 1.5 s (76 frames) of -46 dBFS ambient engine idle noise
        val ambient = frameAtDb(-46f)
        var t = 1_000L
        repeat(76) {
            vox.measureFrameOnly(ambient, nowMs = t)
            t += 20L
        }

        assertFalse(vox.isCalibratingAutoFloor())
        assertTrue("Calibration callback must fire", completedThreshold != null)
        // -46 + 8 = -38 dBFS expected
        assertEquals(-38f, completedThreshold!!.toFloat(), 1.0f)
        assertEquals(-46f, completedFloor!!, 1.0f)
        assertEquals(completedThreshold!!.toFloat(), vox.thresholdDb, 0.01f)

        // MeterScratch & AudioMeterState snapshot reflect peak clipping accurately
        val hotFrame = ShortArray(320) { 32_000 }
        vox.evaluateFrame(hotFrame, nowMs = t)
        val scratch = VoxDetector.MeterScratch()
        vox.fillMeterScratch(scratch, isWindFiltered = true)
        val snapshot = scratch.toImmutable()
        assertTrue("Hot 32000 sample frame must set isClipped", snapshot.isClipped)
        assertTrue("Peak dBFS should be near 0 dB, got ${snapshot.peakDbfs}", snapshot.peakDbfs > -1.0f)
        assertTrue(snapshot.isWindFiltered)
    }

    @Test
    fun resetClosesGateImmediately() {
        val vox = VoxDetector(thresholdDb = -35f, hangoverMs = 2000L)
        assertTrue(vox.evaluateFrame(frameAtDb(-20f), nowMs = 100L))
        assertTrue(vox.isOpen())

        vox.reset()
        assertFalse(vox.isOpen())
        assertFalse(vox.evaluateFrame(ShortArray(320), nowMs = 120L))
    }
}
