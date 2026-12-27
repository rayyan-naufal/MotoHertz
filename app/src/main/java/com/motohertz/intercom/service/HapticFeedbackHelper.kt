package com.motohertz.intercom.service

import android.content.Context
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager

/**
 * Distinct riding-blind tactile haptic cues (API 26+ [VibrationEffect] / API 31+ [VibratorManager]).
 *
 * Strictly gated by [enabled] and fail-safe on devices without vibrator hardware.
 */
class HapticFeedbackHelper(context: Context) {

    private val appContext: Context = context.applicationContext

    @Volatile
    var enabled: Boolean = true

    private val vibrator: Vibrator? by lazy { resolveVibrator(appContext) }

    fun onPttDown() {
        if (!enabled) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            vibratePredefinedOrOneShot(VibrationEffect.EFFECT_CLICK, 20L, 140)
        } else {
            vibrateOneShot(20L, 140)
        }
    }

    fun onPttUp() {
        if (!enabled) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            vibratePredefinedOrOneShot(VibrationEffect.EFFECT_TICK, 12L, 80)
        } else {
            vibrateOneShot(12L, 80)
        }
    }

    fun onMuteToggled(muted: Boolean) {
        if (!enabled) return
        if (muted) {
            vibrateWaveform(
                timings = longArrayOf(0L, 18L, 45L, 26L),
                amplitudes = intArrayOf(0, 120, 0, 160)
            )
        } else {
            vibrateOneShot(22L, 140)
        }
    }

    fun onPeerJoined() {
        if (!enabled) return
        vibrateWaveform(
            timings = longArrayOf(0L, 18L, 50L, 30L),
            amplitudes = intArrayOf(0, 95, 0, 155)
        )
    }

    fun onPeerLeft() {
        if (!enabled) return
        vibrateWaveform(
            timings = longArrayOf(0L, 28L, 50L, 16L),
            amplitudes = intArrayOf(0, 140, 0, 85)
        )
    }

    fun onNudgeReceived() {
        if (!enabled) return
        vibrateWaveform(
            timings = longArrayOf(0L, 60L, 70L, 60L, 70L, 90L),
            amplitudes = intArrayOf(0, 220, 0, 220, 0, 255)
        )
    }

    fun onLinkDropped() {
        if (!enabled) return
        vibrateWaveform(
            timings = longArrayOf(0L, 50L, 80L, 50L),
            amplitudes = intArrayOf(0, 175, 0, 175)
        )
    }

    fun onLinkRestored() {
        if (!enabled) return
        vibrateWaveform(
            timings = longArrayOf(0L, 24L, 45L, 40L),
            amplitudes = intArrayOf(0, 110, 0, 185)
        )
    }

    fun onPocketUnlockComplete() {
        if (!enabled) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            vibratePredefinedOrOneShot(VibrationEffect.EFFECT_HEAVY_CLICK, 45L, 200)
        } else {
            vibrateOneShot(45L, 200)
        }
    }

    private fun vibratePredefinedOrOneShot(effectId: Int, fallbackMs: Long, fallbackAmp: Int) {
        val vib = activeVibrator() ?: return
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                vib.vibrate(VibrationEffect.createPredefined(effectId))
            } else {
                vib.vibrate(VibrationEffect.createOneShot(fallbackMs, resolveAmplitude(vib, fallbackAmp)))
            }
        }.onFailure {
            vibrateOneShot(fallbackMs, fallbackAmp)
        }
    }

    private fun vibrateOneShot(durationMs: Long, amplitude: Int) {
        val vib = activeVibrator() ?: return
        runCatching {
            vib.vibrate(VibrationEffect.createOneShot(durationMs, resolveAmplitude(vib, amplitude)))
        }
    }

    private fun vibrateWaveform(timings: LongArray, amplitudes: IntArray) {
        val vib = activeVibrator() ?: return
        runCatching {
            val effect = if (vib.hasAmplitudeControl()) {
                VibrationEffect.createWaveform(timings, amplitudes, -1)
            } else {
                VibrationEffect.createWaveform(timings, -1)
            }
            vib.vibrate(effect)
        }
    }

    private fun resolveAmplitude(vib: Vibrator, desired: Int): Int {
        return if (vib.hasAmplitudeControl()) {
            desired.coerceIn(1, 255)
        } else {
            VibrationEffect.DEFAULT_AMPLITUDE
        }
    }

    private fun activeVibrator(): Vibrator? {
        val vib = vibrator ?: return null
        return if (runCatching { vib.hasVibrator() }.getOrDefault(false)) vib else null
    }

    companion object {
        private fun resolveVibrator(context: Context): Vibrator? {
            return runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    val manager = context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager
                    manager?.defaultVibrator
                } else {
                    @Suppress("DEPRECATION")
                    context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
                }
            }.getOrNull()
        }
    }
}
