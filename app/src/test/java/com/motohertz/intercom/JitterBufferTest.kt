@file:Suppress("DEPRECATION")

package com.motohertz.intercom

import com.motohertz.intercom.core.JitterBuffer
import com.motohertz.intercom.core.RingJitterBuffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

class JitterBufferTest {

    private fun frameWithValue(value: Short, size: Int = 320): ShortArray = ShortArray(size) { value }

    private fun sineFrame(freqHz: Double = 440.0, amp: Double = 12_000.0, size: Int = 320): ShortArray =
        ShortArray(size) { i -> (sin(2.0 * PI * freqHz * i / 16000.0) * amp).toInt().toShort() }

    private fun frameEnergy(pcm: ShortArray): Double {
        var sum = 0.0
        for (s in pcm) {
            val d = s.toDouble()
            sum += d * d
        }
        return sum / pcm.size
    }

    @Test
    fun buffersUntilTargetFramesThenPlaysInOrder() {
        val jb = RingJitterBuffer(frameSamples = 320, targetFrames = 3)
        val out = ShortArray(320)

        jb.push(0, frameWithValue(10))
        assertEquals(RingJitterBuffer.PollStatus.BUFFERING, jb.poll(out))
        jb.push(1, frameWithValue(20))
        assertEquals(RingJitterBuffer.PollStatus.BUFFERING, jb.poll(out))
        jb.push(2, frameWithValue(30))

        assertEquals(RingJitterBuffer.PollStatus.AUDIO, jb.poll(out))
        assertEquals(10.toShort(), out[0])
        assertEquals(RingJitterBuffer.PollStatus.AUDIO, jb.poll(out))
        assertEquals(20.toShort(), out[0])
        assertEquals(RingJitterBuffer.PollStatus.AUDIO, jb.poll(out))
        assertEquals(30.toShort(), out[0])
    }

    @Test
    fun reordersOutOfOrderPackets() {
        val jb = RingJitterBuffer(frameSamples = 320, targetFrames = 3)
        val out = ShortArray(320)

        jb.push(12, frameWithValue(120))
        jb.push(10, frameWithValue(100))
        jb.push(11, frameWithValue(110))

        assertEquals(RingJitterBuffer.PollStatus.AUDIO, jb.poll(out))
        assertEquals(100.toShort(), out[0])
        assertEquals(RingJitterBuffer.PollStatus.AUDIO, jb.poll(out))
        assertEquals(110.toShort(), out[0])
        assertEquals(RingJitterBuffer.PollStatus.AUDIO, jb.poll(out))
        assertEquals(120.toShort(), out[0])
    }

    @Test
    fun handles16BitSequenceWraparound65535To0AndContinuousRingWrap() {
        val jb = RingJitterBuffer(frameSamples = 320, targetFrames = 3)
        val out = ShortArray(320)

        jb.push(65534, frameWithValue(1))
        jb.push(0, frameWithValue(3))
        jb.push(65535, frameWithValue(2))
        jb.push(1, frameWithValue(4))

        val values = mutableListOf<Short>()
        repeat(4) {
            assertEquals(RingJitterBuffer.PollStatus.AUDIO, jb.poll(out))
            values.add(out[0])
        }
        assertEquals(listOf<Short>(1, 2, 3, 4), values)

        // Stream 40 consecutive frames wrapping around 16-slot ring multiple times
        for (i in 2 until 42) {
            jb.push(i, frameWithValue(i.toShort()))
            assertEquals(RingJitterBuffer.PollStatus.AUDIO, jb.poll(out))
            assertEquals(i.toShort(), out[0])
        }
    }

    @Test
    fun waveformDecayPlcDecaysSmoothlyAcrossTwoFramesThenSilenceAndResumesCleanly() {
        val jb = RingJitterBuffer(frameSamples = 320, targetFrames = 2)
        val outReal = ShortArray(320)
        val outPlc1 = ShortArray(320)
        val outPlc2 = ShortArray(320)
        val outPlc3 = ShortArray(320)

        val real = sineFrame(440.0, 14_000.0)
        jb.push(100, real)
        // seq 101, 102, 103 missing!
        jb.push(104, frameWithValue(2500))

        assertEquals(RingJitterBuffer.PollStatus.AUDIO, jb.poll(outReal))
        val realEnergy = frameEnergy(outReal)

        // 1st missing frame: waveform-decay PLC continuous at boundary, lower energy than real frame
        assertEquals(RingJitterBuffer.PollStatus.CONCEALED_SILENCE, jb.poll(outPlc1))
        val plc1Energy = frameEnergy(outPlc1)
        assertTrue("PLC frame 1 must stay continuous with previous frame tail", abs(outPlc1[0] - outReal.last()) <= 10)
        assertTrue("PLC frame 1 energy must be > 0 and < real frame energy", plc1Energy > 100.0 && plc1Energy < realEnergy)

        // 2nd missing frame: raised-cosine taper to exact 0 at tail, lower energy than frame 1
        assertEquals(RingJitterBuffer.PollStatus.CONCEALED_SILENCE, jb.poll(outPlc2))
        val plc2Energy = frameEnergy(outPlc2)
        assertTrue("PLC frame 2 energy must decay below frame 1", plc2Energy < plc1Energy * 0.5)
        assertEquals("PLC frame 2 tail must taper to exact 0", 0.toShort(), outPlc2[outPlc2.lastIndex])

        // 3rd missing frame: exact pure silence
        assertEquals(RingJitterBuffer.PollStatus.CONCEALED_SILENCE, jb.poll(outPlc3))
        assertEquals(0.0, frameEnergy(outPlc3), 0.0)

        // Real packet seq 104 resumes cleanly
        val outResume = ShortArray(320)
        assertEquals(RingJitterBuffer.PollStatus.AUDIO, jb.poll(outResume))
        assertEquals(2500.toShort(), outResume[0])
    }

    @Test
    fun dropsStaleDuplicatesAndResyncsOnLargeJump() {
        val jb = RingJitterBuffer(frameSamples = 320, targetFrames = 2)
        val out = ShortArray(320)

        jb.push(5, frameWithValue(50))
        jb.push(6, frameWithValue(60))
        assertEquals(RingJitterBuffer.PollStatus.AUDIO, jb.poll(out))
        assertEquals(50.toShort(), out[0])

        // Stale packet behind nextExpectedSeq (6) must be dropped
        jb.push(4, frameWithValue(40))
        assertEquals(RingJitterBuffer.PollStatus.AUDIO, jb.poll(out))
        assertEquals(60.toShort(), out[0])

        // Large jump (>20) triggers resync to new talkspurt
        jb.push(200, frameWithValue(2000))
        jb.push(201, frameWithValue(2010))
        assertEquals(RingJitterBuffer.PollStatus.AUDIO, jb.poll(out))
        assertEquals(2000.toShort(), out[0])
        assertEquals(RingJitterBuffer.PollStatus.AUDIO, jb.poll(out))
        assertEquals(2010.toShort(), out[0])

        jb.reset()
        assertEquals(0, jb.size())
        assertEquals(RingJitterBuffer.PollStatus.BUFFERING, jb.poll(out))
    }

    @Test
    fun markEndOfTalkAndFlushTimeoutUnblockShortTalkspurtWithoutPlcGap() {
        val jb = RingJitterBuffer(frameSamples = 320, targetFrames = 3)
        val out = ShortArray(320)

        // Short 2-frame PTT burst (< targetFrames = 3)
        jb.push(10, frameWithValue(111), nowMs = 1_000L)
        jb.push(11, frameWithValue(222), nowMs = 1_020L)
        assertFalse(jb.isReadyToPlay())
        assertTrue(jb.isPartialBuffering())
        assertEquals(1_000L, jb.partialBufferSinceMs())
        assertEquals(RingJitterBuffer.PollStatus.BUFFERING, jb.poll(out))

        // Empty-payload EOT arrives
        jb.markEndOfTalk()
        assertTrue(jb.isReadyToPlay())
        assertEquals(RingJitterBuffer.PollStatus.AUDIO, jb.poll(out))
        assertEquals(111.toShort(), out[0])
        assertEquals(RingJitterBuffer.PollStatus.AUDIO, jb.poll(out))
        assertEquals(222.toShort(), out[0])

        // Returns immediately to BUFFERING
        assertFalse(jb.isReadyToPlay())
        assertEquals(RingJitterBuffer.PollStatus.BUFFERING, jb.poll(out))

        // Lost EOT -> flushBufferedOnTimeout unblocks partial buffer
        jb.push(50, frameWithValue(555), nowMs = 2_000L)
        assertFalse(jb.isReadyToPlay())
        jb.flushBufferedOnTimeout()
        assertTrue(jb.isReadyToPlay())
        assertEquals(RingJitterBuffer.PollStatus.AUDIO, jb.poll(out))
        assertEquals(555.toShort(), out[0])
        assertEquals(RingJitterBuffer.PollStatus.BUFFERING, jb.poll(out))
    }

    @Suppress("DEPRECATION")
    @Test
    fun legacyJitterBufferCompatShimDelegatesCleanly() {
        val compat = JitterBuffer(frameSamples = 320, targetFrames = 2)
        val out = ShortArray(320)
        compat.push(1, frameWithValue(42))
        assertEquals(JitterBuffer.PollStatus.BUFFERING, compat.poll(out))
        compat.push(2, frameWithValue(84))
        assertEquals(JitterBuffer.PollStatus.AUDIO, compat.poll(out))
        assertEquals(42.toShort(), out[0])
        assertEquals(JitterBuffer.PollStatus.AUDIO, compat.poll(out))
        assertEquals(84.toShort(), out[0])
    }
}
