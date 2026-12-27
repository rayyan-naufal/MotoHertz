package com.motohertz.intercom

import com.motohertz.intercom.audio.EarconPlayer
import com.motohertz.intercom.core.AudioMixer
import com.motohertz.intercom.domain.EarconType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class EarconPlayerTest {

    @Test
    fun allNineEarconsAreNonEmptyWithinDurationBoundsAndZeroClickEndpoints() {
        assertEquals(9, EarconType.entries.size)

        for (type in EarconType.entries) {
            val pcm = EarconPlayer.getPcm(type)
            val durationMs = pcm.size / (EarconPlayer.SAMPLE_RATE_HZ / 1000)

            assertTrue("$type must be non-empty", pcm.isNotEmpty())
            assertTrue("$type duration must be in 60..140 ms, got $durationMs ms", durationMs in 60..140)

            // Smooth raised-cosine envelope guarantees exact 0 at start and end (zero click!)
            assertEquals("$type must start at exact 0", 0.toShort(), pcm[0])
            assertEquals("$type must end at exact 0", 0.toShort(), pcm[pcm.lastIndex])
            assertTrue(
                "$type opening slope must be smooth (|sample[1]| < 120), got ${pcm[1]}",
                abs(pcm[1].toInt()) < 120
            )
            assertTrue(
                "$type closing slope must be smooth (|sample[last-1]| < 120), got ${pcm[pcm.lastIndex - 1]}",
                abs(pcm[pcm.lastIndex - 1].toInt()) < 120
            )

            // Peak amplitude must be audible yet cleanly bounded within [-12000, 12000]
            var peak = 0
            for (s in pcm) {
                val a = abs(s.toInt())
                if (a > peak) peak = a
            }
            assertTrue("$type must have audible peak (> 1500), got $peak", peak > 1_500)
            assertTrue("$type peak must stay <= 12000 headroom, got $peak", peak <= 12_000)
        }
    }

    @Test
    fun totalMemoryFootprintIsCompactAround31Kb() {
        val totalBytes = EarconPlayer.totalMemoryBytes()
        assertTrue("Expected total PCM bank < 40 KB, got $totalBytes B", totalBytes < 40_960)
        assertEquals("Expected exact 32,160 B (1005 ms @ 16 kHz 16-bit)", 32_160, totalBytes)
    }

    @Test
    fun playRoutesIntoAudioMixerAndTriggersWakeupOnlyForUrgentCues() {
        var nowMs = 1_000L
        val mixer = AudioMixer(frameSamples = 320, clock = { nowMs })
        var wakeupCalls = 0
        val player = EarconPlayer(
            mixer = mixer,
            onUrgentCueRouteWakeup = { wakeupCalls++ }
        )

        // Non-urgent local cue: plays into mixer, does NOT force urgent route wakeup
        assertTrue(player.play(EarconType.PTT_OPEN))
        assertEquals(0, wakeupCalls)
        assertTrue(mixer.hasReadyActivity())

        // Urgent cues trigger route wakeup
        nowMs += 200L
        assertTrue(player.play(EarconType.ATTENTION_NUDGE))
        assertEquals(1, wakeupCalls)
        assertTrue(EarconPlayer.shouldDuckVoice(EarconType.ATTENTION_NUDGE))
        assertTrue(EarconPlayer.shouldDuckVoice(EarconType.LINK_DROPPED))
        assertFalse(EarconPlayer.shouldDuckVoice(EarconType.MIC_MUTED))

        // Disabled player emits nothing
        player.enabled = false
        nowMs += 200L
        assertFalse(player.play(EarconType.THERMAL_WARNING))
        assertEquals(1, wakeupCalls)
    }
}
