package com.motohertz.intercom.audio

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.motohertz.intercom.core.AudioMixer
import com.motohertz.intercom.core.ImaAdpcmCodec
import com.motohertz.intercom.domain.EarconType
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.pow
import kotlin.math.sin

/**
 * Pre-computed musical PCM earcon synthesizer & player (16 kHz mono, ~31.4 KB total RAM).
 *
 * Replaces v0.2.0's harsh DTMF [android.media.ToneGenerator] and idle HandlerThread:
 * - Synthesizes all 9 [EarconType] chimes once lazily using warm additive harmonics
 *   (`sin(t) + h2*sin(2t) + h3*sin(3t)`) shaped with raised-cosine (Hann) attack/release
 *   envelopes and gentle exponential bell decay -> mathematically 0 at endpoints (zero clicks).
 * - During active sessions, mixes directly into [AudioMixer] on `MotoHertz-AudioRX` with
 *   zero extra thread, zero `AudioFocus` theft, and guaranteed TWS routing.
 * - Outside active sessions (e.g., Settings preview), plays via an on-demand `MODE_STATIC`
 *   [AudioTrack] that auto-releases upon completion.
 */
class EarconPlayer(
    mixer: AudioMixer? = null,
    private var onUrgentCueRouteWakeup: (() -> Unit)? = null
) {
    @Volatile
    var enabled: Boolean = true

    @Volatile
    private var attachedMixer: AudioMixer? = mixer

    private val previewLock = Any()
    private var activePreviewTrack: AudioTrack? = null

    fun attachMixer(mixer: AudioMixer?) {
        attachedMixer = mixer
    }

    fun setUrgentCueRouteWakeup(callback: (() -> Unit)?) {
        onUrgentCueRouteWakeup = callback
    }

    /**
     * Eagerly initializes the shared pre-computed PCM bank (~31.4 KB, <1.5 ms once per process).
     */
    fun prepare() {
        ensureBank()
    }

    /**
     * Enqueues [type] directly into the attached [AudioMixer] (zero allocation, zero focus theft).
     *
     * @return `true` if queued into the mixer; `false` if disabled, deduplicated, or no mixer attached.
     */
    fun play(type: EarconType): Boolean {
        if (!enabled) return false
        val mixer = attachedMixer ?: return false
        if (isUrgentCue(type)) {
            onUrgentCueRouteWakeup?.invoke()
        }
        val pcm = getPcm(type)
        return mixer.enqueueEarcon(
            pcm = pcm,
            duckVoice = shouldDuckVoice(type),
            earconId = type.ordinal
        )
    }

    /**
     * Plays [type] once via an on-demand `MODE_STATIC` [AudioTrack] when no active [AudioMixer]
     * session is running (e.g., Settings "Preview Chime" or legacy compatibility shim).
     */
    fun previewStandalone(type: EarconType): Boolean {
        if (!enabled) return false
        val pcm = getPcm(type)
        if (pcm.isEmpty()) return false

        return runCatching {
            val attrs = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                .build()
            val format = AudioFormat.Builder()
                .setSampleRate(SAMPLE_RATE_HZ)
                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .build()

            val track = AudioTrack.Builder()
                .setAudioAttributes(attrs)
                .setAudioFormat(format)
                .setBufferSizeInBytes(pcm.size * 2)
                .setTransferMode(AudioTrack.MODE_STATIC)
                .build()

            if (track.state != AudioTrack.STATE_INITIALIZED) {
                track.release()
                return false
            }

            synchronized(previewLock) {
                releasePreviewLocked()
                activePreviewTrack = track
            }

            track.write(pcm, 0, pcm.size)
            track.notificationMarkerPosition = pcm.size
            track.setPlaybackPositionUpdateListener(
                object : AudioTrack.OnPlaybackPositionUpdateListener {
                    override fun onMarkerReached(finishedTrack: AudioTrack) {
                        synchronized(previewLock) {
                            if (activePreviewTrack === finishedTrack) {
                                activePreviewTrack = null
                            }
                        }
                        runCatching { finishedTrack.release() }
                    }

                    override fun onPeriodicNotification(track: AudioTrack) = Unit
                },
                Handler(Looper.getMainLooper())
            )
            track.play()
            true
        }.onFailure {
            Log.w(TAG, "previewStandalone($type) failed", it)
        }.getOrDefault(false)
    }

    fun releasePreview() {
        synchronized(previewLock) {
            releasePreviewLocked()
        }
    }

    private fun releasePreviewLocked() {
        val old = activePreviewTrack ?: return
        activePreviewTrack = null
        runCatching {
            old.stop()
            old.release()
        }
    }

    companion object {
        private const val TAG = "EarconPlayer"
        const val SAMPLE_RATE_HZ: Int = ImaAdpcmCodec.DEFAULT_SAMPLE_RATE_HZ
        private const val SAMPLES_PER_MS: Int = SAMPLE_RATE_HZ / 1000 // 16

        private data class NoteSegment(
            val freqHz: Double,
            val durationMs: Int,
            val attackMs: Int = 8,
            val releaseMs: Int = 14,
            val decayTauSec: Double = 0.085,
            val harm2: Double = 0.18,
            val harm3: Double = 0.05
        )

        private data class EarconSpec(
            val peakDbfs: Double,
            val duckVoice: Boolean,
            val urgent: Boolean,
            val segments: List<NoteSegment>
        )

        private val SPECS: Map<EarconType, EarconSpec> = mapOf(
            EarconType.PEER_JOINED to EarconSpec(
                peakDbfs = -13.0,
                duckVoice = false,
                urgent = true,
                segments = listOf(
                    NoteSegment(freqHz = 523.25, durationMs = 55), // C5
                    NoteSegment(freqHz = 783.99, durationMs = 80)  // G5
                )
            ),
            EarconType.PEER_LEFT to EarconSpec(
                peakDbfs = -14.0,
                duckVoice = false,
                urgent = false,
                segments = listOf(
                    NoteSegment(freqHz = 783.99, durationMs = 55), // G5
                    NoteSegment(freqHz = 587.33, durationMs = 85)  // D5
                )
            ),
            EarconType.MIC_MUTED to EarconSpec(
                peakDbfs = -14.0,
                duckVoice = false,
                urgent = false,
                segments = listOf(
                    NoteSegment(freqHz = 659.25, durationMs = 40, harm2 = 0.08), // E5
                    NoteSegment(freqHz = 523.25, durationMs = 55, harm2 = 0.08)  // C5
                )
            ),
            EarconType.MIC_UNMUTED to EarconSpec(
                peakDbfs = -13.0,
                duckVoice = false,
                urgent = false,
                segments = listOf(
                    NoteSegment(freqHz = 523.25, durationMs = 40), // C5
                    NoteSegment(freqHz = 659.25, durationMs = 55)  // E5
                )
            ),
            EarconType.PTT_OPEN to EarconSpec(
                peakDbfs = -14.0,
                duckVoice = false,
                urgent = false,
                segments = listOf(
                    NoteSegment(freqHz = 880.00, durationMs = 60, attackMs = 5) // A5
                )
            ),
            EarconType.PTT_CLOSE to EarconSpec(
                peakDbfs = -16.0,
                duckVoice = false,
                urgent = false,
                segments = listOf(
                    NoteSegment(freqHz = 659.25, durationMs = 60, attackMs = 5) // E5
                )
            ),
            EarconType.ATTENTION_NUDGE to EarconSpec(
                peakDbfs = -10.5,
                duckVoice = true,
                urgent = true,
                segments = listOf(
                    NoteSegment(freqHz = 783.99, durationMs = 55),  // G5
                    NoteSegment(freqHz = 0.0, durationMs = 25),     // silence gap
                    NoteSegment(freqHz = 1046.50, durationMs = 60)  // C6
                )
            ),
            EarconType.LINK_DROPPED to EarconSpec(
                peakDbfs = -11.0,
                duckVoice = true,
                urgent = true,
                segments = listOf(
                    NoteSegment(freqHz = 587.33, durationMs = 60, harm3 = 0.10), // D5
                    NoteSegment(freqHz = 0.0, durationMs = 20),                  // silence gap
                    NoteSegment(freqHz = 440.00, durationMs = 60, harm3 = 0.10)  // A4
                )
            ),
            EarconType.THERMAL_WARNING to EarconSpec(
                peakDbfs = -11.5,
                duckVoice = false,
                urgent = true,
                segments = listOf(
                    NoteSegment(freqHz = 349.23, durationMs = 55), // F4
                    NoteSegment(freqHz = 0.0, durationMs = 25),    // silence gap
                    NoteSegment(freqHz = 349.23, durationMs = 60)  // F4
                )
            )
        )

        @Volatile
        private var cachedBank: Array<ShortArray>? = null

        private fun ensureBank(): Array<ShortArray> {
            cachedBank?.let { return it }
            synchronized(this) {
                cachedBank?.let { return it }
                val entries = EarconType.entries
                val bank = Array(entries.size) { idx ->
                    val type = entries[idx]
                    val spec = SPECS.getValue(type)
                    synthesizeEarcon(spec)
                }
                cachedBank = bank
                return bank
            }
        }

        fun getPcm(type: EarconType): ShortArray = ensureBank()[type.ordinal]

        fun shouldDuckVoice(type: EarconType): Boolean = SPECS.getValue(type).duckVoice

        fun isUrgentCue(type: EarconType): Boolean = SPECS.getValue(type).urgent

        fun totalMemoryBytes(): Int {
            val bank = ensureBank()
            var totalSamples = 0
            for (arr in bank) {
                totalSamples += arr.size
            }
            return totalSamples * 2
        }

        private fun synthesizeEarcon(spec: EarconSpec): ShortArray {
            var totalSamples = 0
            for (seg in spec.segments) {
                totalSamples += seg.durationMs * SAMPLES_PER_MS
            }
            val out = ShortArray(totalSamples)
            val peakAmp = 32767.0 * 10.0.pow(spec.peakDbfs / 20.0)

            var writePos = 0
            for (seg in spec.segments) {
                val n = seg.durationMs * SAMPLES_PER_MS
                if (seg.freqHz <= 0.0 || n <= 0) {
                    writePos += n
                    continue
                }
                val attSamples = (seg.attackMs * SAMPLES_PER_MS).coerceIn(1, n / 2)
                val relSamples = (seg.releaseMs * SAMPLES_PER_MS).coerceIn(1, n / 2)
                val relStart = n - relSamples
                val normFactor = 1.0 / (1.0 + seg.harm2 + seg.harm3)
                val omega = 2.0 * PI * seg.freqHz / SAMPLE_RATE_HZ
                val decayDenom = seg.decayTauSec * SAMPLE_RATE_HZ
                val relDenom = (n - 1 - relStart).coerceAtLeast(1).toDouble()

                for (i in 0 until n) {
                    val env = when {
                        i < attSamples -> {
                            0.5 * (1.0 - cos(PI * i / attSamples.toDouble()))
                        }

                        i >= relStart -> {
                            val decay = exp(-(i - attSamples) / decayDenom)
                            val rel = 0.5 * (1.0 + cos(PI * (i - relStart) / relDenom))
                            decay * rel
                        }

                        else -> {
                            exp(-(i - attSamples) / decayDenom)
                        }
                    }

                    val theta = omega * i
                    val wave = (
                        sin(theta) +
                            seg.harm2 * sin(2.0 * theta) +
                            seg.harm3 * sin(3.0 * theta)
                        ) * normFactor

                    val sample = (wave * env * peakAmp).toInt()
                        .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                    out[writePos + i] = sample.toShort()
                }
                // Guarantee mathematically exact zero at segment boundaries (zero click)
                out[writePos] = 0
                out[writePos + n - 1] = 0
                writePos += n
            }

            if (out.isNotEmpty()) {
                out[0] = 0
                out[out.lastIndex] = 0
            }
            return out
        }
    }
}
