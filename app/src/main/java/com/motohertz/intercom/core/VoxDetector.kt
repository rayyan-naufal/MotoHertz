package com.motohertz.intercom.core

import com.motohertz.intercom.domain.AudioMeterState
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Voice Activity / VOX noise gate v2 tuned for motorcycle wind noise and pocket operation.
 *
 * Key v2 capabilities (ZERO per-frame heap allocation on the 20 ms hot path via [evaluateFrame]):
 * - 2-frame click-reject attack (rejects single-frame visor clicks/bumps) + loud (+8 dB)
 *   instant 1-frame punch-through + [needsPreRoll] flag so [AudioEngine] emits the preceding
 *   20 ms frame and never clips the opening syllable.
 * - Configurable hangover (default 900 ms, range 300..3000 ms) + 3 dB closing hysteresis.
 * - Asymmetric adaptive background wind noise floor: fast fall when slowing down, slow climb
 *   during acceleration, frozen during the first 2.5 s of speech, and variance-gated unstick
 *   climb so steady highway wind roar cannot jam the gate open indefinitely.
 * - Single-pass exact RMS dBFS + Peak PPM dBFS computation + reusable [MeterScratch].
 * - Built-in zero-alloc 1.5 s "Auto-Set Floor" ambient calibration helper.
 */
class VoxDetector(
    thresholdDb: Float = DEFAULT_THRESHOLD_DB,
    hangoverMs: Long = DEFAULT_HANGOVER_MS,
    private val hysteresisDb: Float = DEFAULT_HYSTERESIS_DB,
    adaptiveNoiseFloor: Boolean = true,
    adaptiveMarginDb: Float = DEFAULT_ADAPTIVE_MARGIN_DB,
    attackFrames: Int = DEFAULT_ATTACK_FRAMES
) {
    /**
     * Reusable mutable meter state container for zero-allocation telemetry inspection.
     */
    class MeterScratch {
        var rmsDbfs: Float = MIN_DB
        var peakDbfs: Float = MIN_DB
        var voxThresholdDbfs: Float = DEFAULT_THRESHOLD_DB
        var noiseFloorDbfs: Float = DEFAULT_NOISE_FLOOR_DB
        var effectiveThresholdDbfs: Float = DEFAULT_THRESHOLD_DB
        var isGateOpen: Boolean = false
        var isWindFiltered: Boolean = true
        var isClipped: Boolean = false

        fun toImmutable(): AudioMeterState = AudioMeterState(
            rmsDbfs = rmsDbfs,
            peakDbfs = peakDbfs,
            voxThresholdDbfs = voxThresholdDbfs,
            noiseFloorDbfs = noiseFloorDbfs,
            effectiveThresholdDbfs = effectiveThresholdDbfs,
            isGateOpen = isGateOpen,
            isWindFiltered = isWindFiltered,
            isClipped = isClipped
        )
    }

    /**
     * Legacy immutable frame result retained for v0.2.0 compatibility.
     * Prefer zero-allocation [evaluateFrame] on audio hot paths.
     */
    @Deprecated("Allocates per frame; use zero-alloc evaluateFrame() on hot paths")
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

    @Volatile
    var adaptiveNoiseFloor: Boolean = adaptiveNoiseFloor

    @Volatile
    var adaptiveMarginDb: Float = adaptiveMarginDb.coerceIn(MIN_ADAPTIVE_MARGIN_DB, MAX_ADAPTIVE_MARGIN_DB)
        set(value) {
            field = value.coerceIn(MIN_ADAPTIVE_MARGIN_DB, MAX_ADAPTIVE_MARGIN_DB)
        }

    @Volatile
    var attackFrames: Int = attackFrames.coerceIn(1, MAX_ATTACK_FRAMES)
        set(value) {
            field = value.coerceIn(1, MAX_ATTACK_FRAMES)
        }

    // Hot-path primitive outputs updated in-place by evaluateFrame() / measureFrameOnly()
    var isGateOpen: Boolean = false
        private set
    var justOpened: Boolean = false
        private set
    var justClosed: Boolean = false
        private set

    /**
     * True on the exact frame where multi-frame click-reject attack caused [justOpened],
     * instructing the caller to prepend the buffered 1-frame pre-roll PCM so the first syllable
     * is never clipped. False for 1-frame loud punch-through openings.
     */
    var needsPreRoll: Boolean = false
        private set

    var lastRmsDb: Float = MIN_DB
        private set
    var lastPeakDb: Float = MIN_DB
        private set
    var lastClipped: Boolean = false
        private set
    var noiseFloorDb: Float = DEFAULT_NOISE_FLOOR_DB
        private set
    var effectiveThresholdDb: Float = this.thresholdDb
        private set

    private var attackCounter: Int = 0
    private var openSinceMs: Long = Long.MIN_VALUE
    private var lastSpeechTimeMs: Long = Long.MIN_VALUE
    private var prevRmsDb: Float = MIN_DB
    private var hasPrevRms: Boolean = false
    private var avgDeltaDb: Float = 0f

    // Zero-alloc 1.5 s "Auto-Set Floor" ambient calibration state
    private var calibrating: Boolean = false
    private var calibrationStartMs: Long = Long.MIN_VALUE
    private var calibrationDurationMs: Long = DEFAULT_CALIBRATION_DURATION_MS
    private var calibrationSumDb: Double = 0.0
    private var calibrationMaxDb: Float = MIN_DB
    private var calibrationFrameCount: Int = 0
    private var calibrationCallback: ((recommendedThresholdDb: Int, measuredFloorDb: Float) -> Unit)? = null

    private var pendingCalibrationCallback: ((Int, Float) -> Unit)? = null
    private var pendingCalibrationThreshold: Int = 0
    private var pendingCalibrationFloor: Float = DEFAULT_NOISE_FLOOR_DB

    /**
     * Zero-allocation VOX evaluation for one 20 ms PCM frame.
     * Updates [isGateOpen], [justOpened], [justClosed], [needsPreRoll], [lastRmsDb],
     * [lastPeakDb], [lastClipped], [noiseFloorDb], and [effectiveThresholdDb] in place.
     *
     * @return Current [isGateOpen] state after evaluating this frame.
     */
    fun evaluateFrame(pcm: ShortArray, sampleCount: Int = pcm.size, nowMs: Long): Boolean {
        val result: Boolean
        val doneCb: ((Int, Float) -> Unit)?
        val doneThreshold: Int
        val doneFloor: Float

        synchronized(this) {
            measureLevelsLocked(pcm, sampleCount)
            val rmsDb = lastRmsDb

            updateCalibrationLocked(rmsDb, nowMs)
            updateAdaptiveNoiseFloorLocked(rmsDb, nowMs)

            val manualThreshold = thresholdDb
            val effThreshold = if (adaptiveNoiseFloor) {
                maxOf(manualThreshold, noiseFloorDb + adaptiveMarginDb)
                    .coerceAtMost(MAX_EFFECTIVE_THRESHOLD_DB)
            } else {
                manualThreshold
            }
            effectiveThresholdDb = effThreshold

            val wasOpen = isGateOpen
            var preRoll = false

            if (!isGateOpen) {
                val reqAttack = attackFrames
                when {
                    rmsDb >= effThreshold + LOUD_PUNCH_THROUGH_DB -> {
                        // Loud speech / shout bypasses click-reject delay for 20 ms latency
                        isGateOpen = true
                        attackCounter = 0
                        openSinceMs = nowMs
                        lastSpeechTimeMs = nowMs
                        preRoll = false
                    }

                    rmsDb >= effThreshold -> {
                        attackCounter++
                        if (attackCounter >= reqAttack) {
                            isGateOpen = true
                            attackCounter = 0
                            openSinceMs = nowMs
                            lastSpeechTimeMs = nowMs
                            preRoll = reqAttack > 1
                        }
                    }

                    else -> {
                        attackCounter = 0
                    }
                }
            } else {
                attackCounter = 0
                val keepOpenThreshold = effThreshold - hysteresisDb
                if (rmsDb >= keepOpenThreshold) {
                    lastSpeechTimeMs = nowMs
                } else if (nowMs - lastSpeechTimeMs >= hangoverMs) {
                    isGateOpen = false
                    openSinceMs = Long.MIN_VALUE
                }
            }

            justOpened = !wasOpen && isGateOpen
            justClosed = wasOpen && !isGateOpen
            needsPreRoll = justOpened && preRoll
            result = isGateOpen

            doneCb = pendingCalibrationCallback
            doneThreshold = pendingCalibrationThreshold
            doneFloor = pendingCalibrationFloor
            pendingCalibrationCallback = null
        }

        // Invoke calibration completion outside lock to prevent lock-order inversion
        doneCb?.invoke(doneThreshold, doneFloor)
        return result
    }

    /**
     * Zero-allocation level & ambient floor measurement without altering the VOX gate state
     * (used in PTT / Open Mic modes so the live meter and Auto-Set Floor stay accurate).
     */
    fun measureFrameOnly(pcm: ShortArray, sampleCount: Int = pcm.size, nowMs: Long): Float {
        val rmsDb: Float
        val doneCb: ((Int, Float) -> Unit)?
        val doneThreshold: Int
        val doneFloor: Float

        synchronized(this) {
            measureLevelsLocked(pcm, sampleCount)
            rmsDb = lastRmsDb
            updateCalibrationLocked(rmsDb, nowMs)
            updateAdaptiveNoiseFloorLocked(rmsDb, nowMs)
            val manualThreshold = thresholdDb
            effectiveThresholdDb = if (adaptiveNoiseFloor) {
                maxOf(manualThreshold, noiseFloorDb + adaptiveMarginDb)
                    .coerceAtMost(MAX_EFFECTIVE_THRESHOLD_DB)
            } else {
                manualThreshold
            }
            justOpened = false
            justClosed = false
            needsPreRoll = false

            doneCb = pendingCalibrationCallback
            doneThreshold = pendingCalibrationThreshold
            doneFloor = pendingCalibrationFloor
            pendingCalibrationCallback = null
        }

        doneCb?.invoke(doneThreshold, doneFloor)
        return rmsDb
    }

    /**
     * Populates a reusable [MeterScratch] in-place with zero allocations.
     */
    @Synchronized
    fun fillMeterScratch(
        out: MeterScratch,
        isWindFiltered: Boolean,
        displayRmsDb: Float = lastRmsDb,
        displayPeakDb: Float = lastPeakDb,
        isGateOpenOverride: Boolean = isGateOpen,
        isClippedOverride: Boolean = lastClipped
    ) {
        out.rmsDbfs = displayRmsDb
        out.peakDbfs = displayPeakDb
        out.voxThresholdDbfs = thresholdDb
        out.noiseFloorDbfs = noiseFloorDb
        out.effectiveThresholdDbfs = effectiveThresholdDb
        out.isGateOpen = isGateOpenOverride
        out.isWindFiltered = isWindFiltered
        out.isClipped = isClippedOverride
    }

    /**
     * Builds an immutable [AudioMeterState] snapshot for throttled (<=15 Hz) UI emission.
     */
    @Synchronized
    fun snapshotMeterState(
        isWindFiltered: Boolean,
        displayRmsDb: Float = lastRmsDb,
        displayPeakDb: Float = lastPeakDb,
        isGateOpenOverride: Boolean = isGateOpen,
        isClippedOverride: Boolean = lastClipped
    ): AudioMeterState {
        return AudioMeterState(
            rmsDbfs = displayRmsDb,
            peakDbfs = displayPeakDb,
            voxThresholdDbfs = thresholdDb,
            noiseFloorDbfs = noiseFloorDb,
            effectiveThresholdDbfs = effectiveThresholdDb,
            isGateOpen = isGateOpenOverride,
            isWindFiltered = isWindFiltered,
            isClipped = isClippedOverride
        )
    }

    /**
     * Begins a 1-tap "Auto-Set Floor" ambient sampling window (default 1.5 s / ~75 frames).
     * When the window finishes, automatically updates [thresholdDb], seeds [noiseFloorDb],
     * and invokes [onComplete] outside the lock via the caller or immediately on completion.
     */
    @Synchronized
    fun startAutoFloorCalibration(
        durationMs: Long = DEFAULT_CALIBRATION_DURATION_MS,
        onComplete: ((recommendedThresholdDb: Int, measuredFloorDb: Float) -> Unit)? = null
    ) {
        calibrating = true
        calibrationStartMs = Long.MIN_VALUE
        calibrationDurationMs = durationMs.coerceIn(300L, 5_000L)
        calibrationSumDb = 0.0
        calibrationMaxDb = MIN_DB
        calibrationFrameCount = 0
        calibrationCallback = onComplete
    }

    @Synchronized
    fun cancelAutoFloorCalibration() {
        calibrating = false
        calibrationCallback = null
        calibrationFrameCount = 0
    }

    @Synchronized
    fun isCalibratingAutoFloor(): Boolean = calibrating

    /**
     * Computes an immediate recommended manual VOX threshold (dBFS) safely above the current
     * tracked [noiseFloorDb].
     */
    @Synchronized
    fun computeRecommendedThresholdDb(): Int {
        return computeAutoFloorThresholdDb(
            meanAmbientDb = noiseFloorDb,
            peakAmbientDb = noiseFloorDb,
            marginDb = adaptiveMarginDb
        )
    }

    @Suppress("DEPRECATION")
    @Deprecated("Allocates VoxResult per frame; use zero-alloc evaluateFrame() on hot paths")
    @Synchronized
    fun processFrame(pcm: ShortArray, sampleCount: Int = pcm.size, nowMs: Long): VoxResult {
        val open = evaluateFrame(pcm, sampleCount, nowMs)
        return VoxResult(
            isOpen = open,
            rmsDb = lastRmsDb,
            justOpened = justOpened,
            justClosed = justClosed
        )
    }

    @Synchronized
    fun isOpen(): Boolean = isGateOpen

    /**
     * Closes the VOX gate and clears transient speech/attack state while optionally preserving
     * or resetting the learned ambient wind noise floor.
     */
    @Synchronized
    fun reset(resetNoiseFloor: Boolean = true) {
        isGateOpen = false
        justOpened = false
        justClosed = false
        needsPreRoll = false
        attackCounter = 0
        openSinceMs = Long.MIN_VALUE
        lastSpeechTimeMs = Long.MIN_VALUE
        lastRmsDb = MIN_DB
        lastPeakDb = MIN_DB
        lastClipped = false
        hasPrevRms = false
        prevRmsDb = MIN_DB
        avgDeltaDb = 0f
        if (resetNoiseFloor) {
            noiseFloorDb = DEFAULT_NOISE_FLOOR_DB
        }
        effectiveThresholdDb = if (adaptiveNoiseFloor) {
            maxOf(thresholdDb, noiseFloorDb + adaptiveMarginDb)
                .coerceAtMost(MAX_EFFECTIVE_THRESHOLD_DB)
        } else {
            thresholdDb
        }
    }

    private fun measureLevelsLocked(pcm: ShortArray, sampleCount: Int) {
        val count = sampleCount.coerceIn(0, pcm.size)
        if (count == 0) {
            lastRmsDb = MIN_DB
            lastPeakDb = MIN_DB
            lastClipped = false
            return
        }
        var sumSquares = 0.0
        var maxAbs = 0
        for (i in 0 until count) {
            val s = pcm[i].toInt()
            val absS = if (s == Int.MIN_VALUE) 32768 else abs(s)
            if (absS > maxAbs) maxAbs = absS
            val d = s.toDouble()
            sumSquares += d * d
        }
        val rms = sqrt(sumSquares / count)
        lastRmsDb = if (rms <= 1e-6) {
            MIN_DB
        } else {
            (20.0 * log10(rms / 32768.0)).toFloat().coerceIn(MIN_DB, 0.0f)
        }
        lastPeakDb = if (maxAbs == 0) {
            MIN_DB
        } else {
            (20.0 * log10(maxAbs / 32768.0)).toFloat().coerceIn(MIN_DB, 0.0f)
        }
        lastClipped = lastPeakDb >= CLIP_THRESHOLD_DB
    }

    private fun updateAdaptiveNoiseFloorLocked(rmsDb: Float, nowMs: Long) {
        if (!hasPrevRms) {
            prevRmsDb = rmsDb
            avgDeltaDb = 0f
            hasPrevRms = true
        } else {
            val delta = abs(rmsDb - prevRmsDb)
            avgDeltaDb += DELTA_SMOOTH_ALPHA * (delta - avgDeltaDb)
            prevRmsDb = rmsDb
        }

        val floorInput = rmsDb.coerceIn(MIN_NOISE_FLOOR_DB, MAX_NOISE_FLOOR_DB)
        when {
            floorInput < noiseFloorDb -> {
                // Fast fall when slowing down for a stop / quieter environment (tau ~240 ms)
                noiseFloorDb += FLOOR_FALL_ALPHA * (floorInput - noiseFloorDb)
            }

            !isGateOpen -> {
                // Slow climb during acceleration / rising ambient wind (tau ~1.3 s)
                noiseFloorDb += FLOOR_CLIMB_CLOSED_ALPHA * (floorInput - noiseFloorDb)
            }

            else -> {
                // Gate is open: freeze during first 2.5 s of speech; after 2.5 s only unstick if
                // frame-to-frame variance looks like steady wind roar (not modulated speech!)
                val openDuration = if (openSinceMs == Long.MIN_VALUE) 0L else (nowMs - openSinceMs)
                if (openDuration >= SPEECH_FREEZE_MS && avgDeltaDb < STEADY_WIND_DELTA_DB) {
                    noiseFloorDb += FLOOR_CLIMB_UNSTICK_ALPHA * (floorInput - noiseFloorDb)
                }
            }
        }
        noiseFloorDb = noiseFloorDb.coerceIn(MIN_NOISE_FLOOR_DB, MAX_NOISE_FLOOR_DB)
    }

    private fun updateCalibrationLocked(rmsDb: Float, nowMs: Long) {
        if (!calibrating) return
        if (calibrationStartMs == Long.MIN_VALUE) {
            calibrationStartMs = nowMs
        }
        val clampedSample = rmsDb.coerceIn(MIN_NOISE_FLOOR_DB, 0f)
        calibrationSumDb += clampedSample
        if (clampedSample > calibrationMaxDb) {
            calibrationMaxDb = clampedSample
        }
        calibrationFrameCount++

        if (nowMs - calibrationStartMs >= calibrationDurationMs && calibrationFrameCount > 0) {
            val meanDb = (calibrationSumDb / calibrationFrameCount).toFloat()
            val recommended = computeAutoFloorThresholdDb(
                meanAmbientDb = meanDb,
                peakAmbientDb = calibrationMaxDb,
                marginDb = adaptiveMarginDb
            )
            thresholdDb = recommended.toFloat()
            noiseFloorDb = meanDb.coerceIn(MIN_NOISE_FLOOR_DB, MAX_NOISE_FLOOR_DB)
            pendingCalibrationCallback = calibrationCallback
            pendingCalibrationThreshold = recommended
            pendingCalibrationFloor = meanDb
            calibrating = false
            calibrationCallback = null
        }
    }

    companion object {
        const val MIN_THRESHOLD_DB: Float = -60f
        const val MAX_THRESHOLD_DB: Float = -10f
        const val DEFAULT_THRESHOLD_DB: Float = -35f

        const val MIN_HANGOVER_MS: Long = 300L
        const val MAX_HANGOVER_MS: Long = 3000L
        const val DEFAULT_HANGOVER_MS: Long = 900L

        const val DEFAULT_HYSTERESIS_DB: Float = 3.0f
        const val MIN_DB: Float = -96.0f
        const val CLIP_THRESHOLD_DB: Float = -1.5f

        const val DEFAULT_ATTACK_FRAMES: Int = 2
        const val MAX_ATTACK_FRAMES: Int = 5
        const val LOUD_PUNCH_THROUGH_DB: Float = 8.0f

        const val DEFAULT_ADAPTIVE_MARGIN_DB: Float = 8.0f
        const val MIN_ADAPTIVE_MARGIN_DB: Float = 6.0f
        const val MAX_ADAPTIVE_MARGIN_DB: Float = 12.0f

        const val DEFAULT_NOISE_FLOOR_DB: Float = -60.0f
        const val MIN_NOISE_FLOOR_DB: Float = -75.0f
        const val MAX_NOISE_FLOOR_DB: Float = -20.0f
        const val MAX_EFFECTIVE_THRESHOLD_DB: Float = -12.0f

        const val DEFAULT_CALIBRATION_DURATION_MS: Long = 1_500L

        private const val FLOOR_FALL_ALPHA: Float = 0.08f
        private const val FLOOR_CLIMB_CLOSED_ALPHA: Float = 0.015f
        private const val FLOOR_CLIMB_UNSTICK_ALPHA: Float = 0.005f
        private const val DELTA_SMOOTH_ALPHA: Float = 0.12f
        private const val SPEECH_FREEZE_MS: Long = 2_500L
        private const val STEADY_WIND_DELTA_DB: Float = 2.5f

        /**
         * Pure helper computing a safe manual VOX threshold above ambient helmet/engine noise.
         */
        fun computeAutoFloorThresholdDb(
            meanAmbientDb: Float,
            peakAmbientDb: Float = meanAmbientDb,
            marginDb: Float = DEFAULT_ADAPTIVE_MARGIN_DB
        ): Int {
            val effectiveAmbient = 0.7f * meanAmbientDb + 0.3f * maxOf(meanAmbientDb, peakAmbientDb)
            return (effectiveAmbient + marginDb).roundToInt().coerceIn(-58, -15)
        }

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

        fun computePeakDb(pcm: ShortArray, sampleCount: Int = pcm.size): Float {
            val count = sampleCount.coerceIn(0, pcm.size)
            if (count == 0) return MIN_DB
            var maxAbs = 0
            for (i in 0 until count) {
                val s = pcm[i].toInt()
                val absS = if (s == Int.MIN_VALUE) 32768 else abs(s)
                if (absS > maxAbs) maxAbs = absS
            }
            if (maxAbs == 0) return MIN_DB
            return (20.0 * log10(maxAbs / 32768.0)).toFloat().coerceIn(MIN_DB, 0.0f)
        }
    }
}
