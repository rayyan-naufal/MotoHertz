package com.motohertz.intercom.core

import java.util.Arrays

/**
 * Thread-safe lightweight jitter buffer for 20 ms voice frames (40-80 ms target buffering).
 *
 * Handles:
 * - Out-of-order UDP packet reordering
 * - 16-bit sequence number wraparound (65535 -> 0)
 * - Duplicate / stale frame dropping
 * - Smooth fade-out silence concealment (PLC) on missing packets
 * - Automatic resync on new talkspurt / large sequence jump
 */
class JitterBuffer(
    private val frameSamples: Int = ImaAdpcmCodec.DEFAULT_FRAME_SAMPLES,
    targetFrames: Int = DEFAULT_TARGET_FRAMES,
    private val maxCapacity: Int = DEFAULT_MAX_CAPACITY
) {
    enum class PollStatus {
        BUFFERING,
        AUDIO,
        CONCEALED_SILENCE
    }

    private val targetFrames: Int = targetFrames.coerceIn(1, maxCapacity - 1)
    private val slots = HashMap<Int, ShortArray>(maxCapacity * 2)
    private var playing: Boolean = false
    private var nextExpectedSeq: Int = 0
    private var hasInitializedSeq: Boolean = false
    private var consecutiveMissing: Int = 0
    private var endOfTalkReceived: Boolean = false
    private var lastSample: Short = 0

    @Synchronized
    fun push(seq: Int, pcm: ShortArray, sampleCount: Int = pcm.size, isEndOfTalk: Boolean = false) {
        val normSeq = seq and 0xFFFF

        if (!hasInitializedSeq) {
            nextExpectedSeq = normSeq
            hasInitializedSeq = true
            playing = false
            consecutiveMissing = 0
        } else {
            val delta = PacketProtocol.seqDiff(normSeq, nextExpectedSeq)
            when {
                delta < 0 -> {
                    if (!playing && delta >= -maxCapacity) {
                        // Out-of-order earlier frame arrived before initial playout began
                        nextExpectedSeq = normSeq
                    } else if (delta < -RESYNC_JUMP_THRESHOLD) {
                        // Sender restarted far behind / wrapped on a new talkspurt
                        resyncTo(normSeq)
                    } else {
                        // Stale packet already played
                        return
                    }
                }
                // Huge forward jump (e.g., long silence / DTX gap or restart)
                delta > RESYNC_JUMP_THRESHOLD -> {
                    resyncTo(normSeq)
                }
            }
        }

        if (isEndOfTalk) {
            endOfTalkReceived = true
        }

        // Duplicate sequence check
        if (slots.containsKey(normSeq)) return

        // Copy frame cleanly sized to frameSamples
        val frame = ShortArray(frameSamples)
        val copyLen = minOf(sampleCount, pcm.size, frameSamples)
        if (copyLen > 0) {
            System.arraycopy(pcm, 0, frame, 0, copyLen)
        }
        slots[normSeq] = frame

        // If buffering and an earlier-than-nextExpectedSeq packet arrived before playout started,
        // update nextExpectedSeq to the earliest queued frame so out-of-order bursts play in order.
        if (!playing && slots.size > 1) {
            val earliest = findEarliestSeq()
            if (earliest != null) {
                nextExpectedSeq = earliest
            }
        }

        // Cap runaway buffer backlog to bound latency
        while (slots.size > maxCapacity) {
            slots.remove(nextExpectedSeq)
            nextExpectedSeq = (nextExpectedSeq + 1) and 0xFFFF
            if (!slots.containsKey(nextExpectedSeq)) {
                val earliest = findEarliestSeq()
                if (earliest != null && PacketProtocol.seqDiff(earliest, nextExpectedSeq) > 0) {
                    nextExpectedSeq = earliest
                }
            }
        }
    }

    @Synchronized
    fun poll(out: ShortArray): PollStatus {
        val len = minOf(out.size, frameSamples)
        if (!hasInitializedSeq) {
            Arrays.fill(out, 0, len, 0)
            return PollStatus.BUFFERING
        }

        if (!playing) {
            val ready = slots.size >= targetFrames || (endOfTalkReceived && slots.isNotEmpty())
            if (!ready) {
                Arrays.fill(out, 0, len, 0)
                return PollStatus.BUFFERING
            }
            val earliest = findEarliestSeq()
            if (earliest != null) {
                nextExpectedSeq = earliest
            }
            playing = true
            consecutiveMissing = 0
        }

        val frame = slots.remove(nextExpectedSeq)
        if (frame != null) {
            System.arraycopy(frame, 0, out, 0, len)
            lastSample = if (len > 0) out[len - 1] else 0
            nextExpectedSeq = (nextExpectedSeq + 1) and 0xFFFF
            consecutiveMissing = 0
            if (slots.isEmpty() && endOfTalkReceived) {
                // Talkspurt finished cleanly; reset to buffering for next talkspurt
                playing = false
                hasInitializedSeq = false
                endOfTalkReceived = false
            }
            return PollStatus.AUDIO
        }

        // Packet missing: conceal with quick fade-to-zero to avoid audible click
        fillConcealedSilence(out, len)
        nextExpectedSeq = (nextExpectedSeq + 1) and 0xFFFF
        consecutiveMissing++

        if (slots.isEmpty() && consecutiveMissing >= MAX_CONCEAL_FRAMES_WHEN_EMPTY) {
            playing = false
            hasInitializedSeq = false
            endOfTalkReceived = false
            consecutiveMissing = 0
        }
        return PollStatus.CONCEALED_SILENCE
    }

    @Synchronized
    fun markEndOfTalk() {
        if (!hasInitializedSeq) return
        if (slots.isEmpty()) {
            playing = false
            hasInitializedSeq = false
            endOfTalkReceived = false
            consecutiveMissing = 0
        } else {
            endOfTalkReceived = true
        }
    }

    /**
     * Releases a partially-filled pre-buffer (e.g. a 1-2 frame talkspurt whose EOT packet was
     * lost over UDP) so buffered speech plays out instead of stalling indefinitely.
     */
    @Synchronized
    fun flushBufferedOnTimeout() {
        if (hasInitializedSeq && !playing && slots.isNotEmpty()) {
            endOfTalkReceived = true
        }
    }

    @Synchronized
    fun isReadyToPlay(): Boolean {
        if (!hasInitializedSeq) return false
        return playing || slots.size >= targetFrames || (endOfTalkReceived && slots.isNotEmpty())
    }

    @Synchronized
    fun size(): Int = slots.size

    @Synchronized
    fun reset() {
        slots.clear()
        playing = false
        hasInitializedSeq = false
        nextExpectedSeq = 0
        consecutiveMissing = 0
        endOfTalkReceived = false
        lastSample = 0
    }

    private fun resyncTo(seq: Int) {
        slots.clear()
        nextExpectedSeq = seq
        hasInitializedSeq = true
        playing = false
        consecutiveMissing = 0
        endOfTalkReceived = false
    }

    private fun findEarliestSeq(): Int? {
        var earliest: Int? = null
        for (s in slots.keys) {
            if (earliest == null || PacketProtocol.seqDiff(s, earliest) < 0) {
                earliest = s
            }
        }
        return earliest
    }

    private fun fillConcealedSilence(out: ShortArray, len: Int) {
        val start = lastSample.toInt()
        if (start == 0 || len == 0) {
            Arrays.fill(out, 0, len, 0)
            lastSample = 0
            return
        }
        val fadeLen = minOf(len, 32)
        for (i in 0 until fadeLen) {
            val factor = (fadeLen - 1 - i) / fadeLen.toFloat()
            out[i] = (start * factor).toInt().toShort()
        }
        if (fadeLen < len) {
            Arrays.fill(out, fadeLen, len, 0)
        }
        lastSample = 0
    }

    companion object {
        const val DEFAULT_TARGET_FRAMES: Int = 3 // 60 ms at 20 ms/frame
        const val DEFAULT_MAX_CAPACITY: Int = 12 // 240 ms max backlog
        private const val RESYNC_JUMP_THRESHOLD: Int = 20
        private const val MAX_CONCEAL_FRAMES_WHEN_EMPTY: Int = 3
    }
}
