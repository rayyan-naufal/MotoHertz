package com.motohertz.intercom.core

import java.util.Arrays
import kotlin.math.PI
import kotlin.math.cos

/**
 * Zero-allocation power-of-2 primitive ring jitter buffer for 20 ms voice frames.
 *
 * Replaces v0.2.0's `HashMap<Int, ShortArray>` (which boxed sequence keys and allocated a new
 * `ShortArray(320)` on every RX packet) with a pre-allocated 16-slot pool (~11 KB RAM total).
 *
 * Features:
 * - O(1) modulo-16 indexing (`seq and 15`), seamless across 16-bit wraparound (65535 -> 0)
 * - Out-of-order UDP packet reordering & stale/duplicate dropping
 * - Automatic resync on new talkspurt / large sequence jump
 * - Upgraded zero-allocation waveform-decay PLC (Packet Loss Concealment):
 *   - 1st missing frame: reverse-mirrored [lastGoodFrame] with smooth boundary blend and
 *     attenuation (`1.0 -> 0.65 -> 0.25`) for zero-click continuation
 *   - 2nd missing frame: forward [lastGoodFrame] with raised-cosine taper (`0.25 -> 0.0`)
 *   - 3rd+ missing frame: exact silence `0` and clean return to BUFFERING once drained
 */
class RingJitterBuffer(
    val frameSamples: Int = ImaAdpcmCodec.DEFAULT_FRAME_SAMPLES,
    targetFrames: Int = DEFAULT_TARGET_FRAMES,
    maxCapacity: Int = DEFAULT_MAX_CAPACITY
) {
    enum class PollStatus {
        BUFFERING,
        AUDIO,
        CONCEALED_SILENCE
    }

    private val maxCapacity: Int = maxCapacity.coerceIn(2, RING_CAPACITY)
    private val targetFrames: Int = targetFrames.coerceIn(1, this.maxCapacity - 1)

    // Pre-allocated slot buffers — zero heap allocations after construction
    private val pcmPool: Array<ShortArray> = Array(RING_CAPACITY) { ShortArray(frameSamples) }
    private val seqAtSlot: IntArray = IntArray(RING_CAPACITY) { EMPTY_SEQ }
    private val lastGoodFrame: ShortArray = ShortArray(frameSamples)

    private var count: Int = 0
    private var playing: Boolean = false
    private var nextExpectedSeq: Int = 0
    private var hasInitializedSeq: Boolean = false
    private var consecutiveMissing: Int = 0
    private var endOfTalkReceived: Boolean = false
    private var hasLastGoodFrame: Boolean = false
    private var partialBufferSinceMs: Long = 0L

    @Synchronized
    fun push(
        seq: Int,
        pcm: ShortArray,
        srcOffset: Int = 0,
        sampleCount: Int = pcm.size - srcOffset,
        isEndOfTalk: Boolean = false,
        nowMs: Long = 0L
    ) {
        val normSeq = seq and 0xFFFF

        if (!hasInitializedSeq) {
            nextExpectedSeq = normSeq
            hasInitializedSeq = true
            playing = false
            consecutiveMissing = 0
            endOfTalkReceived = false
        } else {
            val delta = PacketProtocol.seqDiff(normSeq, nextExpectedSeq)
            when {
                delta < 0 -> {
                    if (!playing && delta >= -maxCapacity) {
                        // Out-of-order earlier frame arrived before playout began; verify span < 16
                        val latest = findLatestSeq()
                        val newSpan = if (latest == EMPTY_SEQ) 0 else PacketProtocol.seqDiff(latest, normSeq)
                        if (newSpan < RING_CAPACITY) {
                            nextExpectedSeq = normSeq
                        } else {
                            return
                        }
                    } else if (delta < -RESYNC_JUMP_THRESHOLD) {
                        resyncTo(normSeq)
                    } else {
                        // Stale packet behind playout cursor
                        return
                    }
                }

                delta > RESYNC_JUMP_THRESHOLD -> {
                    resyncTo(normSeq)
                }

                delta >= RING_CAPACITY -> {
                    // Advance cursor so modulo-16 slot indexing cannot alias older frames
                    advanceCursorToFit(normSeq)
                }
            }
        }

        if (isEndOfTalk) {
            endOfTalkReceived = true
        }

        val slot = normSeq and RING_MASK
        if (seqAtSlot[slot] == normSeq) {
            // Exact duplicate packet
            updatePartialTimestamp(nowMs)
            return
        }

        if (seqAtSlot[slot] != EMPTY_SEQ) {
            // Defensive overwrite if slot was somehow occupied by an older aliased frame
            count = (count - 1).coerceAtLeast(0)
        }

        val dst = pcmPool[slot]
        val safeOffset = srcOffset.coerceIn(0, pcm.size)
        val copyLen = minOf(sampleCount.coerceAtLeast(0), pcm.size - safeOffset, frameSamples)
        if (copyLen > 0) {
            System.arraycopy(pcm, safeOffset, dst, 0, copyLen)
        }
        if (copyLen < frameSamples) {
            Arrays.fill(dst, copyLen, frameSamples, 0)
        }
        seqAtSlot[slot] = normSeq
        count++

        if (!playing && count > 1) {
            val earliest = findEarliestSeq()
            if (earliest != EMPTY_SEQ) {
                nextExpectedSeq = earliest
            }
        }

        // Cap runaway backlog to bound latency
        while (count > maxCapacity) {
            val evictSlot = nextExpectedSeq and RING_MASK
            if (seqAtSlot[evictSlot] == nextExpectedSeq) {
                seqAtSlot[evictSlot] = EMPTY_SEQ
                count--
            }
            nextExpectedSeq = (nextExpectedSeq + 1) and 0xFFFF
            if (count > 0 && seqAtSlot[nextExpectedSeq and RING_MASK] != nextExpectedSeq) {
                val earliest = findEarliestSeq()
                if (earliest != EMPTY_SEQ && PacketProtocol.seqDiff(earliest, nextExpectedSeq) > 0) {
                    nextExpectedSeq = earliest
                }
            }
        }

        updatePartialTimestamp(nowMs)
    }

    @Synchronized
    fun poll(out: ShortArray, outOffset: Int = 0): PollStatus {
        val safeOffset = outOffset.coerceIn(0, out.size)
        val len = minOf(out.size - safeOffset, frameSamples)
        if (!hasInitializedSeq) {
            if (len > 0) Arrays.fill(out, safeOffset, safeOffset + len, 0)
            return PollStatus.BUFFERING
        }

        if (!playing) {
            val ready = count >= targetFrames || (endOfTalkReceived && count > 0)
            if (!ready) {
                if (len > 0) Arrays.fill(out, safeOffset, safeOffset + len, 0)
                return PollStatus.BUFFERING
            }
            val earliest = findEarliestSeq()
            if (earliest != EMPTY_SEQ) {
                nextExpectedSeq = earliest
            }
            playing = true
            consecutiveMissing = 0
            partialBufferSinceMs = 0L
        }

        val slot = nextExpectedSeq and RING_MASK
        if (seqAtSlot[slot] == nextExpectedSeq) {
            val src = pcmPool[slot]
            if (len > 0) {
                System.arraycopy(src, 0, out, safeOffset, len)
            }
            System.arraycopy(src, 0, lastGoodFrame, 0, frameSamples)
            hasLastGoodFrame = true
            seqAtSlot[slot] = EMPTY_SEQ
            count--
            nextExpectedSeq = (nextExpectedSeq + 1) and 0xFFFF
            consecutiveMissing = 0

            if (count == 0 && endOfTalkReceived) {
                // Talkspurt finished cleanly; reset to buffering for next talkspurt
                playing = false
                hasInitializedSeq = false
                endOfTalkReceived = false
                partialBufferSinceMs = 0L
            }
            return PollStatus.AUDIO
        }

        // Packet missing: waveform-decay PLC (2 concealed frames, then pure silence)
        fillConcealedFrame(out, safeOffset, len, consecutiveMissing)
        nextExpectedSeq = (nextExpectedSeq + 1) and 0xFFFF
        consecutiveMissing++

        if (count == 0 && consecutiveMissing >= MAX_CONCEAL_FRAMES_WHEN_EMPTY) {
            playing = false
            hasInitializedSeq = false
            endOfTalkReceived = false
            consecutiveMissing = 0
            hasLastGoodFrame = false
            partialBufferSinceMs = 0L
        }
        return PollStatus.CONCEALED_SILENCE
    }

    @Synchronized
    fun markEndOfTalk() {
        if (!hasInitializedSeq) return
        if (count == 0) {
            playing = false
            hasInitializedSeq = false
            endOfTalkReceived = false
            consecutiveMissing = 0
            partialBufferSinceMs = 0L
        } else {
            endOfTalkReceived = true
            partialBufferSinceMs = 0L
        }
    }

    /**
     * Releases a partially-filled pre-buffer (e.g., a 1-2 frame talkspurt whose EOT packet was
     * lost over UDP) so buffered speech plays out instead of stalling indefinitely.
     */
    @Synchronized
    fun flushBufferedOnTimeout() {
        if (hasInitializedSeq && !playing && count > 0) {
            endOfTalkReceived = true
            partialBufferSinceMs = 0L
        }
    }

    @Synchronized
    fun isReadyToPlay(): Boolean {
        if (!hasInitializedSeq) return false
        return playing || count >= targetFrames || (endOfTalkReceived && count > 0)
    }

    @Synchronized
    fun isPartialBuffering(): Boolean {
        return hasInitializedSeq && !playing && count > 0 && count < targetFrames && !endOfTalkReceived
    }

    @Synchronized
    fun partialBufferSinceMs(): Long = partialBufferSinceMs

    @Synchronized
    fun size(): Int = count

    @Synchronized
    fun reset() {
        Arrays.fill(seqAtSlot, EMPTY_SEQ)
        Arrays.fill(lastGoodFrame, 0)
        count = 0
        playing = false
        hasInitializedSeq = false
        nextExpectedSeq = 0
        consecutiveMissing = 0
        endOfTalkReceived = false
        hasLastGoodFrame = false
        partialBufferSinceMs = 0L
    }

    private fun resyncTo(seq: Int) {
        Arrays.fill(seqAtSlot, EMPTY_SEQ)
        count = 0
        nextExpectedSeq = seq
        hasInitializedSeq = true
        playing = false
        consecutiveMissing = 0
        endOfTalkReceived = false
        partialBufferSinceMs = 0L
    }

    private fun advanceCursorToFit(normSeq: Int) {
        while (PacketProtocol.seqDiff(normSeq, nextExpectedSeq) >= maxCapacity) {
            val evictSlot = nextExpectedSeq and RING_MASK
            if (seqAtSlot[evictSlot] == nextExpectedSeq) {
                seqAtSlot[evictSlot] = EMPTY_SEQ
                count--
            }
            nextExpectedSeq = (nextExpectedSeq + 1) and 0xFFFF
        }
    }

    private fun updatePartialTimestamp(nowMs: Long) {
        if (hasInitializedSeq && !playing && count > 0 && count < targetFrames && !endOfTalkReceived) {
            if (partialBufferSinceMs == 0L && nowMs > 0L) {
                partialBufferSinceMs = nowMs
            }
        } else {
            partialBufferSinceMs = 0L
        }
    }

    private fun findEarliestSeq(): Int {
        var earliest = EMPTY_SEQ
        for (i in 0 until RING_CAPACITY) {
            val s = seqAtSlot[i]
            if (s != EMPTY_SEQ) {
                if (earliest == EMPTY_SEQ || PacketProtocol.seqDiff(s, earliest) < 0) {
                    earliest = s
                }
            }
        }
        return earliest
    }

    private fun findLatestSeq(): Int {
        var latest = EMPTY_SEQ
        for (i in 0 until RING_CAPACITY) {
            val s = seqAtSlot[i]
            if (s != EMPTY_SEQ) {
                if (latest == EMPTY_SEQ || PacketProtocol.seqDiff(s, latest) > 0) {
                    latest = s
                }
            }
        }
        return latest
    }

    /**
     * Zero-allocation waveform-decay PLC:
     * - Missing frame 0: reverse-mirror [lastGoodFrame] (naturally continuous with last sample)
     *   with a 16-sample boundary blend (`1.0 -> 0.65`) followed by linear decay (`0.65 -> 0.25`).
     * - Missing frame 1: forward [lastGoodFrame] (naturally continuous with end of frame 0)
     *   multiplied by a raised-cosine taper (`0.25 -> 0.0`), ending at exact 0.
     * - Missing frame 2+: exact silence `0`.
     */
    private fun fillConcealedFrame(out: ShortArray, outOffset: Int, len: Int, missingIndex: Int) {
        if (len <= 0) return
        if (!hasLastGoodFrame || missingIndex >= MAX_WAVEFORM_PLC_FRAMES) {
            Arrays.fill(out, outOffset, outOffset + len, 0)
            hasLastGoodFrame = false
            return
        }

        if (missingIndex == 0) {
            val blendLen = minOf(len, PLC_BOUNDARY_BLEND_SAMPLES)
            val tailSpan = (len - blendLen).coerceAtLeast(1)
            for (i in 0 until len) {
                val srcSample = lastGoodFrame[len - 1 - i].toInt()
                val gain = if (i < blendLen) {
                    // Smooth entry from 1.0 down to 0.65 over the first 16 samples (1 ms)
                    val t = i.toFloat() / blendLen.toFloat()
                    1.0f - (1.0f - PLC_FRAME1_START_GAIN) * t
                } else {
                    // Linear attenuation from 0.65 down to 0.25 across the remaining frame
                    val t = (i - blendLen).toFloat() / tailSpan.toFloat()
                    PLC_FRAME1_START_GAIN - (PLC_FRAME1_START_GAIN - PLC_FRAME1_END_GAIN) * t
                }
                val value = (srcSample * gain).toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                out[outOffset + i] = value.toShort()
            }
        } else {
            // missingIndex == 1: forward replay with raised-cosine taper 0.25 -> exact 0.0
            val denom = (len - 1).coerceAtLeast(1).toDouble()
            for (i in 0 until len) {
                val srcSample = lastGoodFrame[i].toInt()
                val cosineTaper = 0.5 * (1.0 + cos(PI * i / denom))
                val gain = PLC_FRAME1_END_GAIN * cosineTaper
                val value = (srcSample * gain).toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                out[outOffset + i] = value.toShort()
            }
            out[outOffset + len - 1] = 0
        }
    }

    companion object {
        const val RING_CAPACITY: Int = 16
        private const val RING_MASK: Int = RING_CAPACITY - 1
        private const val EMPTY_SEQ: Int = -1

        const val DEFAULT_TARGET_FRAMES: Int = 3 // 60 ms at 20 ms/frame
        const val DEFAULT_MAX_CAPACITY: Int = 12 // 240 ms max backlog
        private const val RESYNC_JUMP_THRESHOLD: Int = 20
        private const val MAX_WAVEFORM_PLC_FRAMES: Int = 2
        private const val MAX_CONCEAL_FRAMES_WHEN_EMPTY: Int = 3
        private const val PLC_BOUNDARY_BLEND_SAMPLES: Int = 16
        private const val PLC_FRAME1_START_GAIN: Float = 0.65f
        private const val PLC_FRAME1_END_GAIN: Float = 0.25f
    }
}

/**
 * Thin compatibility wrapper delegating to zero-allocation [RingJitterBuffer].
 */
@Deprecated(
    message = "Use zero-allocation RingJitterBuffer directly",
    replaceWith = ReplaceWith("RingJitterBuffer")
)
class JitterBuffer(
    frameSamples: Int = ImaAdpcmCodec.DEFAULT_FRAME_SAMPLES,
    targetFrames: Int = DEFAULT_TARGET_FRAMES,
    maxCapacity: Int = DEFAULT_MAX_CAPACITY
) {
    enum class PollStatus {
        BUFFERING,
        AUDIO,
        CONCEALED_SILENCE
    }

    private val ring = RingJitterBuffer(
        frameSamples = frameSamples,
        targetFrames = targetFrames,
        maxCapacity = maxCapacity
    )

    fun push(seq: Int, pcm: ShortArray, sampleCount: Int = pcm.size, isEndOfTalk: Boolean = false) {
        ring.push(seq = seq, pcm = pcm, srcOffset = 0, sampleCount = sampleCount, isEndOfTalk = isEndOfTalk)
    }

    fun poll(out: ShortArray): PollStatus {
        return when (ring.poll(out, 0)) {
            RingJitterBuffer.PollStatus.BUFFERING -> PollStatus.BUFFERING
            RingJitterBuffer.PollStatus.AUDIO -> PollStatus.AUDIO
            RingJitterBuffer.PollStatus.CONCEALED_SILENCE -> PollStatus.CONCEALED_SILENCE
        }
    }

    fun markEndOfTalk() = ring.markEndOfTalk()

    fun flushBufferedOnTimeout() = ring.flushBufferedOnTimeout()

    fun isReadyToPlay(): Boolean = ring.isReadyToPlay()

    fun size(): Int = ring.size()

    fun reset() = ring.reset()

    companion object {
        const val DEFAULT_TARGET_FRAMES: Int = RingJitterBuffer.DEFAULT_TARGET_FRAMES
        const val DEFAULT_MAX_CAPACITY: Int = RingJitterBuffer.DEFAULT_MAX_CAPACITY
    }
}
