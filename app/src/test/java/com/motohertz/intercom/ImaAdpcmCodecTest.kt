package com.motohertz.intercom

import com.motohertz.intercom.core.ImaAdpcmCodec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.sin

class ImaAdpcmCodecTest {

    private fun computeSnrDb(orig: ShortArray, decoded: ShortArray, count: Int = orig.size): Double {
        var signalPower = 0.0
        var noisePower = 0.0
        for (i in 0 until count) {
            val o = orig[i].toDouble()
            val err = o - decoded[i].toDouble()
            signalPower += o * o
            noisePower += err * err
        }
        return 10.0 * log10(signalPower / noisePower.coerceAtLeast(1.0))
    }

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

        val snrDb = computeSnrDb(pcm, decoded)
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

        val snrDb = computeSnrDb(frame3, out3)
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

    @Test
    fun zeroAllocEncodeIntoAndDecodeIntoRespectOffsetsAndPreserveSurroundingBytes() {
        val codec = ImaAdpcmCodec()
        val pcmPad = ShortArray(400) { 777 }
        for (i in 0 until 320) {
            pcmPad[25 + i] = (sin(2.0 * PI * 600.0 * i / 16000.0) * 15_000.0).toInt().toShort()
        }

        val wireBuf = ByteArray(256) { 0x5A }
        val encodedLen = codec.encodeInto(
            pcm = pcmPad,
            pcmOffset = 25,
            sampleCount = 320,
            dest = wireBuf,
            destOffset = 12,
            narrowband8k = false
        )
        assertEquals(164, encodedLen)
        assertFalse(ImaAdpcmCodec.isNarrowband8kFrame(wireBuf, 12, encodedLen))
        // Guard bytes before and after slice must remain untouched
        for (i in 0 until 12) assertEquals(0x5A.toByte(), wireBuf[i])
        for (i in 12 + encodedLen until wireBuf.size) assertEquals(0x5A.toByte(), wireBuf[i])

        val outBuf = ShortArray(400) { -1234 }
        val decodedCount = codec.decodeInto(
            adpcm = wireBuf,
            adpcmOffset = 12,
            adpcmLength = encodedLen,
            outPcm = outBuf,
            outOffset = 30
        )
        assertEquals(320, decodedCount)
        for (i in 0 until 30) assertEquals((-1234).toShort(), outBuf[i])
        for (i in 350 until 400) assertEquals((-1234).toShort(), outBuf[i])

        val origSlice = pcmPad.copyOfRange(25, 345)
        val decSlice = outBuf.copyOfRange(30, 350)
        val snrDb = computeSnrDb(origSlice, decSlice)
        assertTrue("Expected SNR > 25 dB for offset encodeInto/decodeInto, got $snrDb dB", snrDb > 25.0)
    }

    @Test
    fun fortyMsSuperFrameRoundTripEncodes324BytesAtHighSnr() {
        val codec = ImaAdpcmCodec()
        val superPcm = ShortArray(ImaAdpcmCodec.SUPER_FRAME_SAMPLES) { i ->
            (sin(2.0 * PI * 500.0 * i / 16000.0) * 18_000.0).toInt().toShort()
        }
        val dest = ByteArray(ImaAdpcmCodec.MAX_SUPER_FRAME_ENCODED_BYTES)
        val encodedLen = codec.encodeInto(superPcm, 0, superPcm.size, dest, 0, narrowband8k = false)
        assertEquals(324, encodedLen)

        val out = ShortArray(640)
        val decoded = codec.decodeInto(dest, 0, encodedLen, out, 0)
        assertEquals(640, decoded)

        val snrDb = computeSnrDb(superPcm, out)
        assertTrue("Expected 40 ms super-frame SNR > 25 dB, got $snrDb dB", snrDb > 25.0)
    }

    @Test
    fun narrowband8kModeDecimatesAndInterpolatesBackTo16kWithOver20DbSnr() {
        val codec = ImaAdpcmCodec()
        val pcm20ms = ShortArray(320) { i ->
            (sin(2.0 * PI * 500.0 * i / 16000.0) * 16_000.0).toInt().toShort()
        }
        val wire20 = ByteArray(164)
        val len20 = codec.encodeInto(pcm20ms, 0, 320, wire20, 0, narrowband8k = true)
        assertEquals(84, len20) // 4B header + 80B nibbles (160 samples @ 8 kHz)
        assertTrue(ImaAdpcmCodec.isNarrowband8kFrame(wire20, 0, len20))

        val out20 = ShortArray(320)
        val decoded20 = codec.decodeInto(wire20, 0, len20, out20, 0)
        assertEquals(320, decoded20)
        val snr20 = computeSnrDb(pcm20ms, out20)
        assertTrue("Expected 8 kHz narrowband 500 Hz SNR > 20 dB, got $snr20 dB", snr20 > 20.0)

        // 40 ms narrowband Eco super-frame: 640 -> 320 @ 8 kHz -> 164 bytes -> decodes back to 640 @ 16 kHz
        codec.reset()
        val pcm40ms = ShortArray(640) { i ->
            (sin(2.0 * PI * 400.0 * i / 16000.0) * 16_000.0).toInt().toShort()
        }
        val wire40 = ByteArray(ImaAdpcmCodec.MAX_SUPER_FRAME_ENCODED_BYTES)
        val len40 = codec.encodeInto(pcm40ms, 0, 640, wire40, 0, narrowband8k = true)
        assertEquals(164, len40)
        val out40 = ShortArray(640)
        assertEquals(640, codec.decodeInto(wire40, 0, len40, out40, 0))
        val snr40 = computeSnrDb(pcm40ms, out40)
        assertTrue("Expected 40 ms 8 kHz Eco super-frame SNR > 20 dB, got $snr40 dB", snr40 > 20.0)
    }
}
