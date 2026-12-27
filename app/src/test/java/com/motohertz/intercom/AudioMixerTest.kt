package com.motohertz.intercom

import com.motohertz.intercom.audio.EarconPlayer
import com.motohertz.intercom.core.AudioMixer
import com.motohertz.intercom.core.ImaAdpcmCodec
import com.motohertz.intercom.domain.EarconType
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

class AudioMixerTest {

    private fun frameOf(value: Short, size: Int = 320): ShortArray = ShortArray(size) { value }

    @Test
    fun singleSpeakerIsBitExactPassthrough() {
        var nowMs = 1_000L
        val mixer = AudioMixer(frameSamples = 320, targetFrames = 2, clock = { nowMs })
        val expected = ShortArray(320) { i -> (sin(2.0 * PI * 440.0 * i / 16000.0) * 18_000.0).toInt().toShort() }

        mixer.pushPcm(senderId = 2, seq = 0, pcm = expected)
        mixer.pushPcm(senderId = 2, seq = 1, pcm = expected)

        val out = ShortArray(320)
        assertEquals(AudioMixer.MixStatus.AUDIO, mixer.pollMixedFrame(out))
        assertArrayEquals("Single speaker with unity duck must be bit-exact", expected, out)
    }

    @Test
    fun multiSpeakerTwoToSixPeersSoftClipWithoutInt16Wraparound() {
        var nowMs = 1_000L
        val mixer = AudioMixer(frameSamples = 320, targetFrames = 1, clock = { nowMs })

        // 6 loud simultaneous positive talkers (6 * 28,000 = 168,000) -> must stay positive & <= Short.MAX_VALUE
        for (peerId in 1..6) {
            mixer.pushPcm(senderId = peerId, seq = 0, pcm = frameOf(28_000))
        }
        val outPos = ShortArray(320)
        assertEquals(AudioMixer.MixStatus.AUDIO, mixer.pollMixedFrame(outPos))
        assertTrue("6 loud positive speakers must soft-clip > 26000 without wrap, got ${outPos[0]}", outPos[0] > 26_000)
        assertTrue("Must not overflow Short.MAX_VALUE", outPos[0] <= Short.MAX_VALUE)

        // 6 loud simultaneous negative talkers -> must stay negative & >= Short.MIN_VALUE
        nowMs += 20L
        for (peerId in 1..6) {
            mixer.pushPcm(senderId = peerId, seq = 1, pcm = frameOf(-28_000))
        }
        val outNeg = ShortArray(320)
        assertEquals(AudioMixer.MixStatus.AUDIO, mixer.pollMixedFrame(outNeg))
        assertTrue("6 loud negative speakers must soft-clip < -26000 without wrap, got ${outNeg[0]}", outNeg[0] < -26_000)
        assertTrue("Must not underflow Short.MIN_VALUE", outNeg[0] >= Short.MIN_VALUE)
    }

    @Test
    fun tracksPerPeerSpeakingTransitionsEdgeOnlyAndEvictsAfter10Seconds() {
        var nowMs = 1_000L
        val events = mutableListOf<List<Int>>()
        val mixer = AudioMixer(
            frameSamples = 320,
            targetFrames = 1,
            clock = { nowMs },
            onActiveSpeakersChanged = { ids, count ->
                events.add((0 until count).map { ids[it] }.sorted())
            }
        )
        val out = ShortArray(320)

        // Peer 2 starts speaking
        mixer.pushPcm(senderId = 2, seq = 0, pcm = frameOf(4_000), isEndOfTalk = false)
        assertEquals(AudioMixer.MixStatus.AUDIO, mixer.pollMixedFrame(out))
        assertEquals(listOf(listOf(2)), events)

        // Peer 2 continues speaking -> NO duplicate callback!
        nowMs += 20L
        mixer.pushPcm(senderId = 2, seq = 1, pcm = frameOf(4_000), isEndOfTalk = false)
        assertEquals(AudioMixer.MixStatus.AUDIO, mixer.pollMixedFrame(out))
        assertEquals(1, events.size)

        // Peer 5 joins speaking -> callback fires once with [2, 5]
        nowMs += 20L
        mixer.pushPcm(senderId = 5, seq = 10, pcm = frameOf(3_000), isEndOfTalk = true)
        assertEquals(AudioMixer.MixStatus.AUDIO, mixer.pollMixedFrame(out))
        assertEquals(2, events.size)
        assertEquals(listOf(2, 5), events.last())

        // After 350 ms silence (> 300 ms SPEAKING_HOLD_MS), both speaking flags clear -> callback fires with []
        nowMs += 350L
        mixer.markEndOfTalk(2)
        assertEquals(AudioMixer.MixStatus.IDLE, mixer.pollMixedFrame(out))
        assertEquals(3, events.size)
        assertTrue(events.last().isEmpty())
        assertEquals(2, mixer.activePeerCount())

        // After 10,000 ms inactivity, stale peers are auto-evicted
        nowMs += AudioMixer.PEER_EVICT_TIMEOUT_MS + 10L
        assertEquals(AudioMixer.MixStatus.IDLE, mixer.pollMixedFrame(out))
        assertEquals(0, mixer.activePeerCount())
    }

    @Test
    fun fortyMsSuperFrameSplitsIntoTwoConsecutive20MsSlots() {
        var nowMs = 1_000L
        val mixer = AudioMixer(frameSamples = 320, targetFrames = 2, clock = { nowMs })
        val encCodec = ImaAdpcmCodec()
        val decCodec = ImaAdpcmCodec()

        val superPcm = ShortArray(640) { i ->
            if (i < 320) 6_000.toShort() else (-6_000).toShort()
        }
        val wireBuf = ByteArray(ImaAdpcmCodec.MAX_SUPER_FRAME_ENCODED_BYTES)
        val len = encCodec.encodeInto(superPcm, 0, 640, wireBuf, 0)
        assertEquals(324, len)

        assertTrue(mixer.pushEncoded(senderId = 3, seq = 100, adpcm = wireBuf, offset = 0, length = len, isEndOfTalk = true, codec = decCodec))

        val out1 = ShortArray(320)
        val out2 = ShortArray(320)
        val outIdle = ShortArray(320)
        assertEquals(AudioMixer.MixStatus.AUDIO, mixer.pollMixedFrame(out1))
        assertEquals(AudioMixer.MixStatus.AUDIO, mixer.pollMixedFrame(out2))
        assertEquals(AudioMixer.MixStatus.IDLE, mixer.pollMixedFrame(outIdle))

        // First 20 ms frame is strongly positive, second 20 ms frame is strongly negative
        assertTrue("First half should be positive, got ${out1[160]}", out1[160] > 4_000)
        assertTrue("Second half should be negative, got ${out2[160]}", out2[160] < -4_000)
    }

    @Test
    fun seventhPeerEvictsLeastRecentlyActiveSlot() {
        var nowMs = 1_000L
        val mixer = AudioMixer(frameSamples = 320, targetFrames = 1, clock = { nowMs })
        for (peerId in 1..6) {
            mixer.pushPcm(senderId = peerId, seq = 0, pcm = frameOf((peerId * 1000).toShort()))
            nowMs += 10L
        }
        assertEquals(6, mixer.activePeerCount())

        // 7th peer claims slot of oldest peer (peer 1) while keeping pool fixed at MAX_PEERS = 6
        mixer.pushPcm(senderId = 7, seq = 0, pcm = frameOf(7000))
        assertEquals(6, mixer.activePeerCount())

        val out = ShortArray(320)
        assertEquals(AudioMixer.MixStatus.AUDIO, mixer.pollMixedFrame(out))
        val activeIds = IntArray(6)
        val count = mixer.copyActiveSpeakerIds(activeIds)
        val ids = (0 until count).map { activeIds[it] }.toSet()
        assertFalse("Oldest peer 1 should have been LRU-evicted", ids.contains(1))
        assertTrue("Newest peer 7 should be present", ids.contains(7))
    }

    @Test
    fun awaitNextActivityClearsSpeakingRingAfterHoldExpiresAndThenParks() {
        var nowMs = 1_000L
        val events = mutableListOf<List<Int>>()
        val clearedLatch = CountDownLatch(1)
        val mixer = AudioMixer(
            frameSamples = 320,
            targetFrames = 1,
            clock = { nowMs },
            onActiveSpeakersChanged = { ids, count ->
                val list = (0 until count).map { ids[it] }
                events.add(list)
                if (list.isEmpty()) clearedLatch.countDown()
            }
        )
        val out = ShortArray(320)
        mixer.pushPcm(senderId = 9, seq = 0, pcm = frameOf(5_000), isEndOfTalk = true)
        assertEquals(AudioMixer.MixStatus.AUDIO, mixer.pollMixedFrame(out))
        assertEquals(AudioMixer.MixStatus.IDLE, mixer.pollMixedFrame(out))
        assertEquals(listOf(listOf(9)), events)

        // Advance clock past 300 ms speaking hold; awaitNextActivity clears speaking ring cleanly
        nowMs += AudioMixer.SPEAKING_HOLD_MS + 10L
        val running = AtomicBoolean(true)
        val t = Thread { mixer.awaitNextActivity(running) }
        t.start()
        assertTrue("Speaking ring must clear via awaitNextActivity", clearedLatch.await(1, TimeUnit.SECONDS))
        running.set(false)
        mixer.signalWakeup()
        t.join(500)
        assertEquals(listOf(listOf(9), emptyList()), events)
    }

    @Test
    fun earconMixingPlaysThroughMixerAndDucksVoiceWhenUrgent() {
        var nowMs = 1_000L
        val mixer = AudioMixer(frameSamples = 320, targetFrames = 1, clock = { nowMs })
        val earcon = EarconPlayer.getPcm(EarconType.PTT_OPEN) // 60 ms = 960 samples = 3 frames

        assertTrue(mixer.enqueueEarcon(earcon, duckVoice = false, earconId = EarconType.PTT_OPEN.ordinal))
        // Immediate duplicate within 150 ms must be deduplicated
        assertFalse(mixer.enqueueEarcon(earcon, duckVoice = false, earconId = EarconType.PTT_OPEN.ordinal))

        val out = ShortArray(320)
        var nonZeroFrames = 0
        repeat(3) {
            assertEquals(AudioMixer.MixStatus.AUDIO, mixer.pollMixedFrame(out))
            if (out.any { it != 0.toShort() }) nonZeroFrames++
        }
        assertEquals(3, nonZeroFrames)
        assertEquals(AudioMixer.MixStatus.IDLE, mixer.pollMixedFrame(out))

        // External Maps ducking reduces voice by 0.5x
        mixer.setExternalDuckGain(0.5f)
        mixer.pushPcm(senderId = 4, seq = 0, pcm = frameOf(10_000), isEndOfTalk = true)
        assertEquals(AudioMixer.MixStatus.AUDIO, mixer.pollMixedFrame(out))
        assertEquals(5_000.toShort(), out[0])
    }

    @Test
    fun zeroSpinAwaitParksUntilPushOrEarconWakesIt() {
        val mixer = AudioMixer(frameSamples = 320, targetFrames = 1)
        val running = AtomicBoolean(true)
        val entered = CountDownLatch(1)
        val wokeUp = CountDownLatch(1)

        val rxThread = Thread {
            entered.countDown()
            mixer.awaitNextActivity(running)
            wokeUp.countDown()
        }
        rxThread.start()
        assertTrue(entered.await(1, TimeUnit.SECONDS))
        Thread.sleep(40)
        assertEquals("Thread must remain parked while idle", 1L, wokeUp.count)

        // Enqueue an earcon -> wakes thread immediately!
        mixer.enqueueEarcon(EarconPlayer.getPcm(EarconType.PTT_OPEN), earconId = EarconType.PTT_OPEN.ordinal)
        assertTrue("Thread must wake immediately on earcon enqueue", wokeUp.await(1, TimeUnit.SECONDS))
        rxThread.join(500)
    }

    @Test
    fun softClipSampleIsMonotonicAndBounded() {
        assertEquals(10_000.toShort(), AudioMixer.softClipSample(10_000f))
        assertEquals((-10_000).toShort(), AudioMixer.softClipSample(-10_000f))
        val s1 = AudioMixer.softClipSample(30_000f)
        val s2 = AudioMixer.softClipSample(90_000f)
        assertTrue(s1 > 26_000)
        assertTrue(s2 > s1)
        assertTrue(s2 <= Short.MAX_VALUE)
        assertTrue(abs(AudioMixer.softClipSample(-90_000f).toInt()) > 26_000)
    }
}
