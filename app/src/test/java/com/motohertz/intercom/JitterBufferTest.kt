package com.motohertz.intercom

import com.motohertz.intercom.core.JitterBuffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class JitterBufferTest {

    private fun frameWithValue(value: Short, size: Int = 320): ShortArray = ShortArray(size) { value }

    @Test
    fun buffersUntilTargetFramesThenPlaysInOrder() {
        val jb = JitterBuffer(frameSamples = 320, targetFrames = 3)
        val out = ShortArray(320)

        jb.push(0, frameWithValue(10))
        assertEquals(JitterBuffer.PollStatus.BUFFERING, jb.poll(out))
        jb.push(1, frameWithValue(20))
        assertEquals(JitterBuffer.PollStatus.BUFFERING, jb.poll(out))
        jb.push(2, frameWithValue(30))

        assertEquals(JitterBuffer.PollStatus.AUDIO, jb.poll(out))
        assertEquals(10.toShort(), out[0])
        assertEquals(JitterBuffer.PollStatus.AUDIO, jb.poll(out))
        assertEquals(20.toShort(), out[0])
        assertEquals(JitterBuffer.PollStatus.AUDIO, jb.poll(out))
        assertEquals(30.toShort(), out[0])
    }

    @Test
    fun reordersOutOfOrderPackets() {
        val jb = JitterBuffer(frameSamples = 320, targetFrames = 3)
        val out = ShortArray(320)

        jb.push(12, frameWithValue(120))
        jb.push(10, frameWithValue(100))
        jb.push(11, frameWithValue(110))

        assertEquals(JitterBuffer.PollStatus.AUDIO, jb.poll(out))
        assertEquals(100.toShort(), out[0])
        assertEquals(JitterBuffer.PollStatus.AUDIO, jb.poll(out))
        assertEquals(110.toShort(), out[0])
        assertEquals(JitterBuffer.PollStatus.AUDIO, jb.poll(out))
        assertEquals(120.toShort(), out[0])
    }

    @Test
    fun handles16BitSequenceWraparound65535To0() {
        val jb = JitterBuffer(frameSamples = 320, targetFrames = 3)
        val out = ShortArray(320)

        jb.push(65534, frameWithValue(1))
        jb.push(0, frameWithValue(3))
        jb.push(65535, frameWithValue(2))
        jb.push(1, frameWithValue(4))

        val values = mutableListOf<Short>()
        repeat(4) {
            assertEquals(JitterBuffer.PollStatus.AUDIO, jb.poll(out))
            values.add(out[0])
        }
        assertEquals(listOf<Short>(1, 2, 3, 4), values)
    }

    @Test
    fun concealsMissingPacketWithSilenceFadeAndResumesNextPacket() {
        val jb = JitterBuffer(frameSamples = 320, targetFrames = 3)
        val out = ShortArray(320)

        jb.push(100, frameWithValue(1000))
        // seq 101 missing!
        jb.push(102, frameWithValue(2000))
        jb.push(103, frameWithValue(3000))

        assertEquals(JitterBuffer.PollStatus.AUDIO, jb.poll(out))
        assertEquals(1000.toShort(), out[0])

        assertEquals(JitterBuffer.PollStatus.CONCEALED_SILENCE, jb.poll(out))
        // Tail of concealed frame must be pure silence (0)
        assertEquals(0.toShort(), out[out.lastIndex])

        assertEquals(JitterBuffer.PollStatus.AUDIO, jb.poll(out))
        assertEquals(2000.toShort(), out[0])
        assertEquals(JitterBuffer.PollStatus.AUDIO, jb.poll(out))
        assertEquals(3000.toShort(), out[0])
    }

    @Test
    fun dropsStaleDuplicatesAndResyncsOnLargeJump() {
        val jb = JitterBuffer(frameSamples = 320, targetFrames = 2)
        val out = ShortArray(320)

        jb.push(5, frameWithValue(50))
        jb.push(6, frameWithValue(60))
        assertEquals(JitterBuffer.PollStatus.AUDIO, jb.poll(out))
        assertEquals(50.toShort(), out[0])

        // Stale packet behind nextExpectedSeq (6) must be dropped
        jb.push(4, frameWithValue(40))
        assertEquals(JitterBuffer.PollStatus.AUDIO, jb.poll(out))
        assertEquals(60.toShort(), out[0])

        // Large jump (>20) triggers resync to new talkspurt
        jb.push(200, frameWithValue(2000))
        jb.push(201, frameWithValue(2010))
        assertEquals(JitterBuffer.PollStatus.AUDIO, jb.poll(out))
        assertEquals(2000.toShort(), out[0])
        assertEquals(JitterBuffer.PollStatus.AUDIO, jb.poll(out))
        assertEquals(2010.toShort(), out[0])

        jb.reset()
        assertEquals(0, jb.size())
        assertTrue(jb.poll(out) == JitterBuffer.PollStatus.BUFFERING)
    }

    @Test
    fun markEndOfTalkFlushesShortTalkspurtWithoutConcealedSilence() {
        val jb = JitterBuffer(frameSamples = 320, targetFrames = 3)
        val out = ShortArray(320)

        // Short 2-frame PTT burst (< targetFrames = 3)
        jb.push(10, frameWithValue(111))
        jb.push(11, frameWithValue(222))
        assertFalse(jb.isReadyToPlay())
        assertEquals(JitterBuffer.PollStatus.BUFFERING, jb.poll(out))

        // Empty-payload EOT arrives
        jb.markEndOfTalk()
        assertTrue(jb.isReadyToPlay())

        assertEquals(JitterBuffer.PollStatus.AUDIO, jb.poll(out))
        assertEquals(111.toShort(), out[0])
        assertEquals(JitterBuffer.PollStatus.AUDIO, jb.poll(out))
        assertEquals(222.toShort(), out[0])

        // Immediately returns to BUFFERING without injecting concealed silence frames
        assertFalse(jb.isReadyToPlay())
        assertEquals(JitterBuffer.PollStatus.BUFFERING, jb.poll(out))
    }

    @Test
    fun flushBufferedOnTimeoutUnblocksStalledPartialBuffer() {
        val jb = JitterBuffer(frameSamples = 320, targetFrames = 3)
        val out = ShortArray(320)

        jb.push(50, frameWithValue(555))
        assertFalse(jb.isReadyToPlay())
        assertEquals(JitterBuffer.PollStatus.BUFFERING, jb.poll(out))

        // Simulate lost EOT packet over UDP -> timeout triggers flush
        jb.flushBufferedOnTimeout()
        assertTrue(jb.isReadyToPlay())
        assertEquals(JitterBuffer.PollStatus.AUDIO, jb.poll(out))
        assertEquals(555.toShort(), out[0])
        assertEquals(JitterBuffer.PollStatus.BUFFERING, jb.poll(out))
    }
}
