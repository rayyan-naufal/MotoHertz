package com.motohertz.intercom.core

import com.motohertz.intercom.domain.WindFilterLevel
import kotlin.math.abs

/**
 * 2nd-order Butterworth High-Pass Filter (Direct Form II Transposed, IEEE-754 Double state)
 * tuned for 16 kHz motorcycle helmet speech.
 *
 * Placed strictly upstream of Mic Gain, VOX, and ADPCM encoding so low-frequency wind buffeting
 * and exhaust rumble (20-170 Hz) are attenuated before they can trigger VOX, clip the soft
 * limiter, or inflate IMA-ADPCM quantization step sizes.
 *
 * Zero heap allocations in [processInPlace]; safe for live preset switching via [setLevel].
 */
class WindHighPassFilter(initialLevel: WindFilterLevel = WindFilterLevel.MEDIUM) {

    @Volatile
    private var targetLevel: WindFilterLevel = initialLevel

    private var activeLevel: WindFilterLevel = initialLevel
    private var b0: Double = 1.0
    private var b1: Double = 0.0
    private var b2: Double = 0.0
    private var a1: Double = 0.0
    private var a2: Double = 0.0
    private var z1: Double = 0.0
    private var z2: Double = 0.0

    val level: WindFilterLevel
        get() = targetLevel

    init {
        loadCoefficients(initialLevel)
    }

    /**
     * Requests a live filter preset change. Coefficients and DF2T state reset cleanly on the
     * audio thread at the start of the next [processInPlace] call with zero lock contention.
     */
    fun setLevel(newLevel: WindFilterLevel) {
        targetLevel = newLevel
    }

    /**
     * Filters [count] 16-bit PCM samples in-place starting at index 0. Zero heap allocations.
     */
    fun processInPlace(pcm: ShortArray, count: Int = pcm.size) {
        processInPlace(pcm, offset = 0, count = count)
    }

    /**
     * Filters [count] 16-bit PCM samples in-place starting at [offset]. Zero heap allocations.
     */
    fun processInPlace(pcm: ShortArray, offset: Int, count: Int) {
        val desired = targetLevel
        if (desired != activeLevel) {
            loadCoefficients(desired)
        }
        if (desired == WindFilterLevel.OFF) return
        if (offset < 0 || offset >= pcm.size || count <= 0) return

        val end = (offset + count).coerceAtMost(pcm.size)
        val lb0 = b0
        val lb1 = b1
        val lb2 = b2
        val la1 = a1
        val la2 = a2
        var lz1 = z1
        var lz2 = z2

        for (i in offset until end) {
            val x = pcm[i].toDouble()
            val y = lb0 * x + lz1
            lz1 = lb1 * x - la1 * y + lz2
            lz2 = lb2 * x - la2 * y

            val rounded = if (y >= 0.0) (y + 0.5) else (y - 0.5)
            val clamped = when {
                rounded > 32767.0 -> 32767
                rounded < -32768.0 -> -32768
                else -> rounded.toInt()
            }
            pcm[i] = clamped.toShort()
        }

        // Flush subnormal IEEE-754 floats once per 20 ms frame to prevent FPU microcode stalls
        z1 = if (abs(lz1) < SUBNORMAL_FLOOR) 0.0 else lz1
        z2 = if (abs(lz2) < SUBNORMAL_FLOOR) 0.0 else lz2
    }

    /** Clears filter delay line state (e.g., on capture start/resume). */
    fun reset() {
        z1 = 0.0
        z2 = 0.0
    }

    private fun loadCoefficients(lvl: WindFilterLevel) {
        activeLevel = lvl
        z1 = 0.0
        z2 = 0.0
        when (lvl) {
            WindFilterLevel.OFF -> {
                b0 = 1.0
                b1 = 0.0
                b2 = 0.0
                a1 = 0.0
                a2 = 0.0
            }

            WindFilterLevel.LIGHT -> {
                // 120 Hz 2nd-order Butterworth HPF @ fs = 16,000 Hz (Q = 1/sqrt(2))
                b0 = 0.96722728271477731
                b1 = -1.9344545654295546
                b2 = 0.96722728271477731
                a1 = -1.9333802258799304
                a2 = 0.93552890497917862
            }

            WindFilterLevel.MEDIUM -> {
                // 170 Hz 2nd-order Butterworth HPF @ fs = 16,000 Hz (Q = 1/sqrt(2))
                b0 = 0.95389065702535014
                b1 = -1.9077813140507003
                b2 = 0.95389065702535014
                a1 = -1.9056541112932537
                a2 = 0.90990851680814711
            }

            WindFilterLevel.STRONG -> {
                // 230 Hz 2nd-order Butterworth HPF @ fs = 16,000 Hz (Q = 1/sqrt(2))
                b0 = 0.93812842928555262
                b1 = -1.8762568585711052
                b2 = 0.93812842928555262
                a1 = -1.8724250967086897
                a2 = 0.88008862043352065
            }
        }
    }

    companion object {
        const val SAMPLE_RATE_HZ: Int = ImaAdpcmCodec.DEFAULT_SAMPLE_RATE_HZ
        private const val SUBNORMAL_FLOOR: Double = 1e-15
    }
}
