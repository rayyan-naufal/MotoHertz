package com.motohertz.intercom

import com.motohertz.intercom.core.WindHighPassFilter
import com.motohertz.intercom.domain.WindFilterLevel
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.sin
import kotlin.math.sqrt

class WindHighPassFilterTest {

    private fun measureGainDb(level: WindFilterLevel, freqHz: Double): Double {
        val filter = WindHighPassFilter(level)
        val fs = WindHighPassFilter.SAMPLE_RATE_HZ.toDouble()
        val amplitude = 16_000.0
        val totalFrames = 30 // 600 ms total; first 15 frames settle transients, last 15 measure steady-state
        val frameSamples = 320
        val buf = ShortArray(frameSamples)

        var inPower = 0.0
        var outPower = 0.0
        var sampleIdx = 0

        for (frame in 0 until totalFrames) {
            for (i in 0 until frameSamples) {
                val x = (sin(2.0 * PI * freqHz * sampleIdx / fs) * amplitude).toInt().toShort()
                buf[i] = x
                if (frame >= 15) {
                    val d = x.toDouble()
                    inPower += d * d
                }
                sampleIdx++
            }
            filter.processInPlace(buf, frameSamples)
            if (frame >= 15) {
                for (i in 0 until frameSamples) {
                    val d = buf[i].toDouble()
                    outPower += d * d
                }
            }
        }
        val ratio = sqrt(outPower / inPower.coerceAtLeast(1.0))
        return 20.0 * log10(ratio.coerceAtLeast(1e-9))
    }

    @Test
    fun mediumPresetAttenuates60HzWindAndMatches170HzCornerAnd1kHzUnity() {
        val gain60 = measureGainDb(WindFilterLevel.MEDIUM, 60.0)
        val gain170 = measureGainDb(WindFilterLevel.MEDIUM, 170.0)
        val gain1000 = measureGainDb(WindFilterLevel.MEDIUM, 1000.0)

        assertTrue("Expected MEDIUM 60 Hz attenuation < -15 dB (near -18.16 dB), got $gain60 dB", gain60 < -15.0)
        assertEquals("MEDIUM 60 Hz should match -18.16 dB Butterworth response", -18.16, gain60, 0.5)
        assertEquals("MEDIUM 170 Hz corner should be -3.01 dB", -3.01, gain170, 0.3)
        assertEquals("MEDIUM 1 kHz speech passband should be unity (0 dB)", 0.0, gain1000, 0.15)
    }

    @Test
    fun lightAndStrongPresetsMatchExactCutoffCornersAndPassband() {
        val light120 = measureGainDb(WindFilterLevel.LIGHT, 120.0)
        val light60 = measureGainDb(WindFilterLevel.LIGHT, 60.0)
        val light1k = measureGainDb(WindFilterLevel.LIGHT, 1000.0)
        assertEquals("LIGHT 120 Hz corner", -3.01, light120, 0.3)
        assertEquals("LIGHT 60 Hz stopband", -12.31, light60, 0.5)
        assertEquals("LIGHT 1 kHz unity", 0.0, light1k, 0.15)

        val strong230 = measureGainDb(WindFilterLevel.STRONG, 230.0)
        val strong60 = measureGainDb(WindFilterLevel.STRONG, 60.0)
        val strong1k = measureGainDb(WindFilterLevel.STRONG, 1000.0)
        assertEquals("STRONG 230 Hz corner", -3.01, strong230, 0.3)
        assertEquals("STRONG 60 Hz stopband", -23.37, strong60, 0.6)
        assertEquals("STRONG 1 kHz unity", 0.0, strong1k, 0.15)
    }

    @Test
    fun offPresetIsBitExactBypass() {
        val filter = WindHighPassFilter(WindFilterLevel.OFF)
        val pcm = ShortArray(320) { i -> ((i * 197) - 30_000).coerceIn(-32768, 32767).toShort() }
        val expected = pcm.copyOf()

        filter.processInPlace(pcm, pcm.size)
        assertArrayEquals(expected, pcm)
    }

    @Test
    fun silenceAndLiveLevelSwitchStayStableWithZeroDrift() {
        val filter = WindHighPassFilter(WindFilterLevel.STRONG)
        val buf = ShortArray(320) { 20_000 } // Loud DC offset
        repeat(20) {
            buf.fill(20_000)
            filter.processInPlace(buf, buf.size)
        }
        // Pure DC must converge to 0 after settling
        assertTrue("DC should be completely blocked, got ${buf.last()}", abs(buf.last().toInt()) <= 2)

        // Switch live to LIGHT and process pure silence -> must stay exact 0 with zero drift
        filter.setLevel(WindFilterLevel.LIGHT)
        val silence = ShortArray(320)
        repeat(10) {
            silence.fill(0)
            filter.processInPlace(silence, silence.size)
            for (s in silence) {
                assertEquals("Expected exact zero on silence after level switch", 0.toShort(), s)
            }
        }
    }

    @Test
    fun handlesPartialCountAndOffsetSafely() {
        val filter = WindHighPassFilter(WindFilterLevel.MEDIUM)
        val pcm = ShortArray(100) { 10_000 }
        filter.processInPlace(pcm, offset = 20, count = 40)
        // Samples outside [20, 60) must be untouched
        for (i in 0 until 20) assertEquals(10_000.toShort(), pcm[i])
        for (i in 60 until 100) assertEquals(10_000.toShort(), pcm[i])
    }
}
