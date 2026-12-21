package com.motohertz.intercom.core

import kotlin.math.log10
import kotlin.math.sqrt

/**
 * Voice Activity / VOX noise gate tuned for motorcycle wind noise and pocket operation.
 *
 * Uses:
 * - RMS level in dBFS ([-96.0, 0.0])
 * - Opening threshold [thresholdDb]
 * - Closing hysteresis [hysteresisDb] to prevent rapid flickering around the threshold
 * - [hangoverMs] timer so pauses between words stay smooth without clipping syllable endings
 */
class VoxDetector(
    thresholdDb: Float = DEFAULT_THRESHOLD_DB,
    hangoverMs: Long = DEFAULT_HANGOVER_MS,
    private val hysteresisDb: Float = DEFAULT_HYSTERESIS_DB
) {
    data class VoxResult(
        val isOpen: Boolean,
        val rmsDb: Float,
        val justOpened: Boolean,
        val justClosed: Boolean
    )

    @Volatile
    var thresholdDb: Float = thresholdDb.coerceIn(MIN_THRESHOLD_DB, MAX_THRESHOLD_DB)
        set(value) {
            field = value.coerceIn(MIN_THRESHOLD_DB, MAX_THRESHOLD_DB)
        }

    @Volatile
    var hangoverMs: Long = hangoverMs.coerceIn(MIN_HANGOVER_MS, MAX_HANGOVER_MS)
        set(value) {
            field = value.coerceIn(MIN_HANGOVER_MS, MAX_HANGOVER_MS)
        }

    private var gateOpen: Boolean = false
    private var lastSpeechTimeMs: Long = Long.MIN_VALUE

    @Synchronized
    fun processFrame(pcm: ShortArray, sampleCount: Int = pcm.size, nowMs: Long): VoxResult {
        val rmsDb = computeRmsDb(pcm, sampleCount)
        val wasOpen = gateOpen

        if (!gateOpen) {
            if (rmsDb >= thresholdDb) {
                gateOpen = true
                lastSpeechTimeMs = nowMs
            }
        } else {
            val keepOpenThreshold = thresholdDb - hysteresisDb
            if (rmsDb >= keepOpenThreshold) {
                lastSpeechTimeMs = nowMs
            } else if (nowMs - lastSpeechTimeMs >= hangoverMs) {
                gateOpen = false
            }
        }

        return VoxResult(
            isOpen = gateOpen,
            rmsDb = rmsDb,
            justOpened = !wasOpen && gateOpen,
            justClosed = wasOpen && !gateOpen
        )
    }

    @Synchronized
    fun isOpen(): Boolean = gateOpen

    @Synchronized
    fun reset() {
        gateOpen = false
        lastSpeechTimeMs = Long.MIN_VALUE
    }

    companion object {
        const val MIN_THRESHOLD_DB: Float = -60f
        const val MAX_THRESHOLD_DB: Float = -10f
        const val DEFAULT_THRESHOLD_DB: Float = -35f

        const val MIN_HANGOVER_MS: Long = 500L
        const val MAX_HANGOVER_MS: Long = 3000L
        const val DEFAULT_HANGOVER_MS: Long = 1200L

        const val DEFAULT_HYSTERESIS_DB: Float = 3.0f
        const val MIN_DB: Float = -96.0f

        fun computeRmsDb(pcm: ShortArray, sampleCount: Int = pcm.size): Float {
            val count = sampleCount.coerceIn(0, pcm.size)
            if (count == 0) return MIN_DB
            var sumSquares = 0.0
            for (i in 0 until count) {
                val s = pcm[i].toDouble()
                sumSquares += s * s
            }
            val rms = sqrt(sumSquares / count)
            if (rms <= 1e-6) return MIN_DB
            val db = 20.0 * log10(rms / 32768.0)
            return db.toFloat().coerceIn(MIN_DB, 0.0f)
        }
    }
}
