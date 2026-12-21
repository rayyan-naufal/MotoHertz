package com.motohertz.intercom

import com.motohertz.intercom.core.ImaAdpcmCodec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.sin

class ImaAdpcmCodecTest {

    @Test
    fun roundTripSineWaveMaintainsHighSnrAndFrameSize() {
        val codec = ImaAdpcmCodec()
        val sampleRate = codec.sampleRateHz
        val frameSamples = codec.frameSamples
        val pcm = ShortArray(frameSamples) { i ->
            (sin(2.0 * PI * 440.0 * i / sampleRate) * 16_000.0).toInt().toShort()
        }

        val encoded = codec.encode(pcm)
        assertEquals(164, encoded.size) // 4B header + 160B nibbles

        val decoded = ShortArray(frameSamples)
        val decodedCount = codec.decode(encoded, decoded)
        assertEquals(frameSamples, decodedCount)

        var signalPower = 0.0
        var noisePower = 0.0
        for (i in 0 until frameSamples) {
            val orig = pcm[i].toDouble()
            val err = orig - decoded[i].toDouble()
            signalPower += orig * orig
            noisePower += err * err
        }
        val snrDb = 10.0 * log10(signalPower / noisePower.coerceAtLeast(1.0))
        assertTrue("Expected SNR > 25 dB for 440 Hz sine, got $snrDb dB", snrDb > 25.0)
    }

    @Test
    fun silenceRemainsNearZeroAndStable() {
        val codec = ImaAdpcmCodec()
        val silence = ShortArray(320)
        val decoded = ShortArray(320)

        repeat(10) {
            val encoded = codec.encode(silence)
            val count = codec.decode(encoded, decoded)
            assertEquals(320, count)
            for (s in decoded) {
                assertTrue("Silence drift too large: $s", abs(s.toInt()) <= 8)
            }
        }
    }

    @Test
    fun packetLossDoesNotCorruptSubsequentFrame() {
        val encoder = ImaAdpcmCodec()
        val decoder = ImaAdpcmCodec()

        val frame1 = ShortArray(320) { i -> (sin(2.0 * PI * 300.0 * i / 16000.0) * 20_000.0).toInt().toShort() }
        val frame2Dropped = ShortArray(320) { i -> (sin(2.0 * PI * 900.0 * i / 16000.0) * 24_000.0).toInt().toShort() }
        val frame3 = ShortArray(320) { i -> (sin(2.0 * PI * 500.0 * i / 16000.0) * 14_000.0).toInt().toShort() }

        val enc1 = encoder.encode(frame1)
        encoder.encode(frame2Dropped) // Dropped in transit!
        val enc3 = encoder.encode(frame3)

        val out1 = ShortArray(320)
        val out3 = ShortArray(320)
        assertEquals(320, decoder.decode(enc1, out1))
        assertEquals(320, decoder.decode(enc3, out3))

        var signalPower = 0.0
        var noisePower = 0.0
        for (i in 0 until 320) {
            val orig = frame3[i].toDouble()
            val err = orig - out3[i].toDouble()
            signalPower += orig * orig
            noisePower += err * err
        }
        val snrDb = 10.0 * log10(signalPower / noisePower.coerceAtLeast(1.0))
        assertTrue("Frame after packet loss must stay clean (SNR > 24 dB), got $snrDb dB", snrDb > 24.0)
    }

    @Test
    fun extremeAmplitudeClipsSafelyWithoutWraparound() {
        val codec = ImaAdpcmCodec()
        val extreme = ShortArray(320) { i ->
            if (i % 4 < 2) Short.MAX_VALUE else Short.MIN_VALUE
        }
        val encoded = codec.encode(extreme)
        val decoded = ShortArray(320)
        val count = codec.decode(encoded, decoded)
        assertEquals(320, count)
        // Ensure values stayed in valid Short range and tracked polarity on plateaus
        assertTrue(decoded.any { it > 10_000 })
        assertTrue(decoded.any { it < -10_000 })
    }

    @Test
    fun oddSampleCountAndMalformedInputsAreHandledSafely() {
        val codec = ImaAdpcmCodec()

        // Odd sample count
        val oddPcm = shortArrayOf(100, 400, 900, 1500, 2100)
        val oddEncoded = codec.encode(oddPcm, oddPcm.size)
        val oddOut = ShortArray(10)
        assertEquals(5, codec.decode(oddEncoded, oddOut))

        // Empty / truncated payloads
        assertEquals(0, codec.decode(ByteArray(0), oddOut))
        assertEquals(0, codec.decode(ByteArray(3), oddOut))
        assertEquals(0, codec.decode(byteArrayOf(0, 0, 0, 0), oddOut))
        assertEquals(0, codec.decode(oddEncoded, ShortArray(0)))

        // Empty encode
        val emptyEnc = codec.encode(ShortArray(0))
        assertEquals(0, codec.decode(emptyEnc, oddOut))

        // Out-of-bounds stepIndex byte in corrupted header must clamp safely
        val corruptedHeader = byteArrayOf(0, 0, 0xFF.toByte(), 0, 0x12, 0x34)
        val corruptOut = ShortArray(4)
        assertEquals(4, codec.decode(corruptedHeader, corruptOut))
    }

    @Test
    fun resetClearsInternalPredictorState() {
        val codec = ImaAdpcmCodec()
        val loud = ShortArray(320) { 25_000 }
        codec.encode(loud)
        codec.reset()

        val next = codec.encode(ShortArray(320))
        // Header predictor and stepIndex should be 0 after reset
        assertEquals(0, next[0].toInt())
        assertEquals(0, next[1].toInt())
        assertEquals(0, next[2].toInt())
    }
}
