package com.motohertz.intercom.core

import java.util.Arrays
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Zero-allocation multi-speaker PCM mixer & per-peer [RingJitterBuffer] pool (2-6 riders).
 *
 * Designed for MotoHertz v1.0.0 low-heat pocket operation:
 * - Fixed 6-slot peer pool mapped by Protocol v2 16-bit `senderId` (auto-evicts peers inactive
 *   for >10 s once their jitter buffer is empty).
 * - Decodes incoming ADPCM frames directly into a single lock-guarded scratch buffer (supports
 *   both 20 ms 320-sample frames and 40 ms 640-sample super-frames seamlessly).
 * - Sums active talkers in a pre-allocated 32-bit `IntArray`, applies multi-talker headroom
 *   scaling + smooth +/-26,000 soft-clipping knee (bit-exact fast-path for single speaker).
 * - Mixes pre-computed [EarconPlayer] PCM chimes directly into the playback stream (zero extra
 *   thread, zero AudioFocus theft) with optional voice ducking for urgent alerts.
 * - Edge-only per-`senderId` speaking transition callback (zero StateFlow polling spam).
 * - Strict zero-spin parking via [ReentrantLock] + [java.util.concurrent.locks.Condition.await]
 *   so `MotoHertz-AudioRX` consumes 0.0% CPU when all jitter buffers and earcons are idle.
 */
class AudioMixer(
    val frameSamples: Int = ImaAdpcmCodec.DEFAULT_FRAME_SAMPLES,
    targetFrames: Int = RingJitterBuffer.DEFAULT_TARGET_FRAMES,
    maxCapacity: Int = RingJitterBuffer.DEFAULT_MAX_CAPACITY,
    private val clock: MonotonicClock = MonotonicClock { System.nanoTime() / 1_000_000L },
    onActiveSpeakersChanged: ActiveSpeakersListener? = null
) {
    /** Primitive SAM clock returning unboxed monotonic milliseconds (zero Long boxing on hot path). */
    fun interface MonotonicClock {
        fun elapsedRealtimeMs(): Long
    }

    /** Primitive SAM speaking-state transition listener (zero Int boxing). */
    fun interface ActiveSpeakersListener {
        fun onActiveSpeakersChanged(speakerIds: IntArray, count: Int)
    }

    enum class MixStatus {
        IDLE,
        AUDIO
    }

    private class PeerSlot(
        frameSamples: Int,
        targetFrames: Int,
        maxCapacity: Int
    ) {
        var active: Boolean = false
        var senderId: Int = UNASSIGNED_SENDER
        var lastPacketMs: Long = 0L
        var lastAudioPlayedMs: Long = 0L
        var isSpeaking: Boolean = false
        val jitterBuffer = RingJitterBuffer(
            frameSamples = frameSamples,
            targetFrames = targetFrames,
            maxCapacity = maxCapacity
        )
        val pollScratch = ShortArray(frameSamples)

        fun clear() {
            active = false
            senderId = UNASSIGNED_SENDER
            lastPacketMs = 0L
            lastAudioPlayedMs = 0L
            isSpeaking = false
            jitterBuffer.reset()
        }
    }

    private val lock = ReentrantLock()
    private val callbackLock = ReentrantLock()
    private val wakeCondition = lock.newCondition()

    private val peerSlots: Array<PeerSlot> = Array(MAX_PEERS) {
        PeerSlot(frameSamples, targetFrames, maxCapacity)
    }

    // Pre-allocated scratch buffers — 0 bytes allocated per 20 ms frame
    private val decodeScratch: ShortArray = ShortArray(frameSamples * 2) // Fits 20 ms or 40 ms super-frame
    private val mixAccum: IntArray = IntArray(frameSamples)
    private val speakerIdsSnapshot: IntArray = IntArray(MAX_PEERS)
    private var speakerIdsSnapshotCount: Int = 0
    private val speakerIdsCallbackScratch: IntArray = IntArray(MAX_PEERS)

    // Pre-allocated 4-slot earcon ring queue (holds references to immutable pre-computed PCM arrays)
    private val earconQueue: Array<ShortArray?> = arrayOfNulls(EARCON_QUEUE_CAPACITY)
    private val earconDuckQueue: BooleanArray = BooleanArray(EARCON_QUEUE_CAPACITY)
    private var earconHead: Int = 0
    private var earconTail: Int = 0
    private var earconCount: Int = 0
    private var activeEarconPcm: ShortArray? = null
    private var activeEarconDuckVoice: Boolean = false
    private var activeEarconOffset: Int = 0
    private var lastQueuedEarconId: Int = -1
    private var lastQueuedEarconMs: Long = Long.MIN_VALUE

    @Volatile
    private var externalDuckGain: Float = 1.0f

    @Volatile
    private var activeSpeakersMaskInternal: Int = 0

    @Volatile
    private var speakersListener: ActiveSpeakersListener? = onActiveSpeakersChanged

    /**
     * Bitmask of currently speaking peer slots (bits 0..5). Useful for quick lock-free checks.
     */
    val activeSpeakersMask: Int
        get() = activeSpeakersMaskInternal

    fun setActiveSpeakersListener(listener: ActiveSpeakersListener?) {
        speakersListener = listener
    }

    /**
     * Sets external ducking gain (e.g., `0.5f` during Google Maps `AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK`,
     * `1.0f` normal). Does not duck earcons.
     */
    fun setExternalDuckGain(gain: Float) {
        externalDuckGain = gain.coerceIn(0.15f, 1.0f)
    }

    /**
     * Zero-allocation RX entry point decoding an encoded ADPCM slice directly into the peer's
     * [RingJitterBuffer]. Automatically splits 40 ms (640-sample) super-frames into two
     * consecutive 20 ms slots (`seq` and `(seq + 1) and 0xFFFF`).
     */
    fun pushEncoded(
        senderId: Int,
        seq: Int,
        adpcm: ByteArray,
        offset: Int = 0,
        length: Int = adpcm.size - offset,
        isEndOfTalk: Boolean = false,
        codec: AudioCodec
    ): Boolean {
        val normSender = senderId and 0xFFFF
        val nowMs = clock.elapsedRealtimeMs()
        lock.withLock {
            val decoded = if (codec is ImaAdpcmCodec) {
                codec.decodeInto(adpcm, offset, length, decodeScratch, 0)
            } else {
                val slice = if (offset == 0 && length == adpcm.size) adpcm else adpcm.copyOfRange(offset, offset + length)
                codec.decode(slice, decodeScratch)
            }
            if (decoded <= 0) return false

            val slot = findOrAllocateSlotLocked(normSender, nowMs)
            slot.lastPacketMs = nowMs
            pushDecodedBufferLocked(slot, seq, decodeScratch, 0, decoded, isEndOfTalk, nowMs)
            wakeCondition.signalAll()
            return true
        }
    }

    /**
     * Zero-allocation PCM push for local loopback testing or pre-decoded frames.
     * Supports both 20 ms (`frameSamples`) and 40 ms (`frameSamples * 2`) frames.
     */
    fun pushPcm(
        senderId: Int,
        seq: Int,
        pcm: ShortArray,
        offset: Int = 0,
        sampleCount: Int = pcm.size - offset,
        isEndOfTalk: Boolean = false
    ) {
        val normSender = senderId and 0xFFFF
        val nowMs = clock.elapsedRealtimeMs()
        lock.withLock {
            val slot = findOrAllocateSlotLocked(normSender, nowMs)
            slot.lastPacketMs = nowMs
            pushDecodedBufferLocked(slot, seq, pcm, offset, sampleCount, isEndOfTalk, nowMs)
            wakeCondition.signalAll()
        }
    }

    /**
     * Marks End-Of-Talk for [senderId] so short talkspurts flush immediately without PLC gaps.
     */
    fun markEndOfTalk(senderId: Int) {
        val normSender = senderId and 0xFFFF
        val nowMs = clock.elapsedRealtimeMs()
        lock.withLock {
            val slot = findSlotLocked(normSender) ?: return
            slot.lastPacketMs = nowMs
            slot.jitterBuffer.markEndOfTalk()
            wakeCondition.signalAll()
        }
    }

    /**
     * Immediately removes and resets a peer's slot (e.g., on `TYPE_BYE` or peer disconnect).
     */
    fun removePeer(senderId: Int) {
        val normSender = senderId and 0xFFFF
        var changed = false
        lock.withLock {
            val slot = findSlotLocked(normSender) ?: return
            val wasSpeaking = slot.isSpeaking
            slot.clear()
            if (wasSpeaking) {
                captureActiveSpeakersLocked()
                changed = true
            }
        }
        if (changed) {
            dispatchActiveSpeakersCallback()
        }
    }

    /**
     * Enqueues a pre-computed PCM earcon array for direct mixing into the playback stream.
     * Deduplicates back-to-back identical [earconId] cues within 150 ms. Zero allocations.
     */
    fun enqueueEarcon(
        pcm: ShortArray,
        duckVoice: Boolean = false,
        earconId: Int = -1
    ): Boolean {
        if (pcm.isEmpty()) return false
        val nowMs = clock.elapsedRealtimeMs()
        lock.withLock {
            if (earconId >= 0 &&
                earconId == lastQueuedEarconId &&
                lastQueuedEarconMs != Long.MIN_VALUE &&
                (nowMs - lastQueuedEarconMs) < EARCON_DEDUPE_WINDOW_MS
            ) {
                return false
            }

            if (earconCount == EARCON_QUEUE_CAPACITY) {
                // Drop oldest queued earcon to bound queue and never block caller
                earconQueue[earconHead] = null
                earconHead = (earconHead + 1) % EARCON_QUEUE_CAPACITY
                earconCount--
            }

            earconQueue[earconTail] = pcm
            earconDuckQueue[earconTail] = duckVoice
            earconTail = (earconTail + 1) % EARCON_QUEUE_CAPACITY
            earconCount++
            lastQueuedEarconId = earconId
            lastQueuedEarconMs = nowMs
            wakeCondition.signalAll()
            return true
        }
    }

    /**
     * Polls one mixed 20 ms PCM frame into [outPcm].
     *
     * Returns [MixStatus.IDLE] when all peer jitter buffers and earcons are idle so the playback
     * thread can drain `AudioTrack` and park in [awaitNextActivity] at 0.0% CPU.
     */
    fun pollMixedFrame(outPcm: ShortArray, outOffset: Int = 0): MixStatus {
        val safeOffset = outOffset.coerceIn(0, outPcm.size)
        val len = minOf(outPcm.size - safeOffset, frameSamples)
        if (len <= 0) return MixStatus.IDLE

        val nowMs = clock.elapsedRealtimeMs()
        var speakersChanged = false
        val resultStatus: MixStatus

        lock.withLock {
            Arrays.fill(mixAccum, 0, len, 0)
            var activeVoiceCount = 0
            var anySpeakingTransition = false

            for (slotIdx in 0 until MAX_PEERS) {
                val slot = peerSlots[slotIdx]
                if (!slot.active) continue

                val jb = slot.jitterBuffer
                if (!jb.isReadyToPlay() && jb.size() == 0 && (nowMs - slot.lastPacketMs) >= PEER_EVICT_TIMEOUT_MS) {
                    if (slot.isSpeaking) {
                        anySpeakingTransition = true
                    }
                    slot.clear()
                    continue
                }

                if (jb.isReadyToPlay()) {
                    val status = jb.poll(slot.pollScratch, 0)
                    if (status == RingJitterBuffer.PollStatus.AUDIO ||
                        status == RingJitterBuffer.PollStatus.CONCEALED_SILENCE
                    ) {
                        val scratch = slot.pollScratch
                        for (i in 0 until len) {
                            mixAccum[i] += scratch[i].toInt()
                        }
                        activeVoiceCount++
                        if (status == RingJitterBuffer.PollStatus.AUDIO) {
                            slot.lastAudioPlayedMs = nowMs
                        }
                    }
                }

                val nowSpeaking = slot.lastAudioPlayedMs > 0L &&
                    (nowMs - slot.lastAudioPlayedMs) <= SPEAKING_HOLD_MS
                if (nowSpeaking != slot.isSpeaking) {
                    slot.isSpeaking = nowSpeaking
                    anySpeakingTransition = true
                }
            }

            if (anySpeakingTransition) {
                captureActiveSpeakersLocked()
                speakersChanged = true
            }

            // Advance / check earcon stream
            if (activeEarconPcm == null && earconCount > 0) {
                popNextEarconLocked()
            }
            val hasEarcon = activeEarconPcm != null

            if (activeVoiceCount == 0 && !hasEarcon) {
                Arrays.fill(outPcm, safeOffset, safeOffset + len, 0)
                resultStatus = MixStatus.IDLE
            } else {
                val extDuck = externalDuckGain
                if (activeVoiceCount == 1 && !hasEarcon && extDuck == 1.0f) {
                    // Single-speaker fast path: bit-exact copy, zero float math
                    for (i in 0 until len) {
                        outPcm[safeOffset + i] = mixAccum[i].toShort()
                    }
                } else {
                    val baseScale = voiceHeadroomScale(activeVoiceCount)
                    val earconDuck = if (hasEarcon && activeEarconDuckVoice) EARCON_VOICE_DUCK_GAIN else 1.0f
                    val totalVoiceScale = baseScale * earconDuck * extDuck

                    for (i in 0 until len) {
                        val earconSample = nextEarconSampleLocked()
                        val scaled = mixAccum[i] * totalVoiceScale + earconSample
                        outPcm[safeOffset + i] = softClipSample(scaled)
                    }
                }
                resultStatus = MixStatus.AUDIO
            }
        }

        if (speakersChanged) {
            dispatchActiveSpeakersCallback()
        }
        return resultStatus
    }

    /**
     * Parks the playback thread at 0.0% CPU until audio, an earcon, a partial-buffer flush
     * timeout, a speaking-ring expiry (one-shot 300 ms after speech ends), or shutdown occurs.
     */
    fun awaitNextActivity(running: AtomicBoolean) {
        while (running.get()) {
            var speakersExpired = false
            var shouldReturn = false

            lock.withLock {
                if (!running.get() || hasReadyAudioOrEarconLocked()) {
                    shouldReturn = true
                } else {
                    val nowMs = clock.elapsedRealtimeMs()
                    var earliestWaitMs = Long.MAX_VALUE
                    var flushedPartial = false

                    for (i in 0 until MAX_PEERS) {
                        val slot = peerSlots[i]
                        if (!slot.active) continue

                        if (slot.jitterBuffer.isPartialBuffering()) {
                            val since = slot.jitterBuffer.partialBufferSinceMs()
                            val effectiveSince = if (since > 0L) since else nowMs
                            val remaining = PREBUFFER_FLUSH_TIMEOUT_MS - (nowMs - effectiveSince)
                            if (remaining <= 0L) {
                                slot.jitterBuffer.flushBufferedOnTimeout()
                                flushedPartial = true
                            } else if (remaining < earliestWaitMs) {
                                earliestWaitMs = remaining
                            }
                        }

                        if (slot.isSpeaking) {
                            val remainingSpeak = SPEAKING_HOLD_MS - (nowMs - slot.lastAudioPlayedMs)
                            if (remainingSpeak <= 0L) {
                                slot.isSpeaking = false
                                speakersExpired = true
                            } else if (remainingSpeak < earliestWaitMs) {
                                earliestWaitMs = remainingSpeak
                            }
                        }
                    }

                    if (speakersExpired) {
                        captureActiveSpeakersLocked()
                    }

                    if (flushedPartial || hasReadyAudioOrEarconLocked()) {
                        shouldReturn = true
                    } else if (!speakersExpired) {
                        try {
                            if (earliestWaitMs == Long.MAX_VALUE) {
                                // Completely idle & no active speaking rings — infinite zero-spin park!
                                wakeCondition.await()
                            } else {
                                wakeCondition.await(earliestWaitMs, TimeUnit.MILLISECONDS)
                            }
                        } catch (_: InterruptedException) {
                            // Re-check running flag on wake
                        }
                    }
                }
            }

            if (speakersExpired) {
                dispatchActiveSpeakersCallback()
            }
            if (shouldReturn) return
        }
    }

    /**
     * Wakes any thread parked inside [awaitNextActivity] (e.g., on stop or call interruption).
     */
    fun signalWakeup() {
        lock.withLock {
            wakeCondition.signalAll()
        }
    }

    /**
     * Copies currently speaking remote `senderId`s into [outIds] without allocating.
     *
     * @return Number of speaking peers written to [outIds].
     */
    fun copyActiveSpeakerIds(outIds: IntArray): Int {
        val nowMs = clock.elapsedRealtimeMs()
        lock.withLock {
            var written = 0
            for (i in 0 until MAX_PEERS) {
                val slot = peerSlots[i]
                if (slot.active && slot.lastAudioPlayedMs > 0L && (nowMs - slot.lastAudioPlayedMs) <= SPEAKING_HOLD_MS) {
                    if (written < outIds.size) {
                        outIds[written++] = slot.senderId
                    }
                }
            }
            return written
        }
    }

    /** Returns count of currently allocated peer slots (0..[MAX_PEERS]). */
    fun activePeerCount(): Int = lock.withLock {
        var c = 0
        for (i in 0 until MAX_PEERS) {
            if (peerSlots[i].active) c++
        }
        c
    }

    /** Returns true if any peer has ready audio or an earcon is active/queued. */
    fun hasReadyActivity(): Boolean = lock.withLock { hasReadyAudioOrEarconLocked() }

    /** Clears all peer jitter buffers, earcon queue, and speaking flags. */
    fun reset() {
        var hadSpeakers = false
        lock.withLock {
            for (i in 0 until MAX_PEERS) {
                if (peerSlots[i].isSpeaking) hadSpeakers = true
                peerSlots[i].clear()
            }
            Arrays.fill(earconQueue, null)
            Arrays.fill(earconDuckQueue, false)
            earconHead = 0
            earconTail = 0
            earconCount = 0
            activeEarconPcm = null
            activeEarconDuckVoice = false
            activeEarconOffset = 0
            lastQueuedEarconId = -1
            lastQueuedEarconMs = Long.MIN_VALUE
            activeSpeakersMaskInternal = 0
            speakerIdsSnapshotCount = 0
            wakeCondition.signalAll()
        }
        if (hadSpeakers) {
            dispatchActiveSpeakersCallback()
        }
    }

    private fun pushDecodedBufferLocked(
        slot: PeerSlot,
        seq: Int,
        pcm: ShortArray,
        offset: Int,
        sampleCount: Int,
        isEndOfTalk: Boolean,
        nowMs: Long
    ) {
        if (sampleCount <= frameSamples) {
            slot.jitterBuffer.push(
                seq = seq,
                pcm = pcm,
                srcOffset = offset,
                sampleCount = sampleCount,
                isEndOfTalk = isEndOfTalk,
                nowMs = nowMs
            )
        } else {
            // 40 ms super-frame (640 samples): split into two consecutive 20 ms slots (seq, seq + 1)
            slot.jitterBuffer.push(
                seq = seq,
                pcm = pcm,
                srcOffset = offset,
                sampleCount = frameSamples,
                isEndOfTalk = false,
                nowMs = nowMs
            )
            val secondLen = (sampleCount - frameSamples).coerceAtMost(frameSamples)
            slot.jitterBuffer.push(
                seq = (seq + 1) and 0xFFFF,
                pcm = pcm,
                srcOffset = offset + frameSamples,
                sampleCount = secondLen,
                isEndOfTalk = isEndOfTalk,
                nowMs = nowMs
            )
        }
    }

    private fun findSlotLocked(senderId: Int): PeerSlot? {
        for (i in 0 until MAX_PEERS) {
            val slot = peerSlots[i]
            if (slot.active && slot.senderId == senderId) {
                return slot
            }
        }
        return null
    }

    private fun findOrAllocateSlotLocked(senderId: Int, nowMs: Long): PeerSlot {
        var freeSlot: PeerSlot? = null
        var oldestSlot: PeerSlot = peerSlots[0]

        for (i in 0 until MAX_PEERS) {
            val slot = peerSlots[i]
            if (slot.active && slot.senderId == senderId) {
                return slot
            }
            if (!slot.active && freeSlot == null) {
                freeSlot = slot
            }
            if (slot.active && slot.lastPacketMs < oldestSlot.lastPacketMs) {
                oldestSlot = slot
            }
        }

        val chosen = freeSlot ?: oldestSlot
        chosen.clear()
        chosen.active = true
        chosen.senderId = senderId
        chosen.lastPacketMs = nowMs
        return chosen
    }

    private fun hasReadyAudioOrEarconLocked(): Boolean {
        if (activeEarconPcm != null || earconCount > 0) return true
        for (i in 0 until MAX_PEERS) {
            val slot = peerSlots[i]
            if (slot.active && slot.jitterBuffer.isReadyToPlay()) {
                return true
            }
        }
        return false
    }

    private fun popNextEarconLocked() {
        if (earconCount <= 0) {
            activeEarconPcm = null
            activeEarconDuckVoice = false
            activeEarconOffset = 0
            return
        }
        activeEarconPcm = earconQueue[earconHead]
        activeEarconDuckVoice = earconDuckQueue[earconHead]
        earconQueue[earconHead] = null
        earconHead = (earconHead + 1) % EARCON_QUEUE_CAPACITY
        earconCount--
        activeEarconOffset = 0
    }

    private fun nextEarconSampleLocked(): Int {
        val pcm = activeEarconPcm ?: return 0
        if (activeEarconOffset >= pcm.size) {
            popNextEarconLocked()
            val next = activeEarconPcm ?: return 0
            val s = next[0].toInt()
            activeEarconOffset = 1
            if (activeEarconOffset >= next.size) {
                popNextEarconLocked()
            }
            return s
        }
        val sample = pcm[activeEarconOffset++].toInt()
        if (activeEarconOffset >= pcm.size) {
            popNextEarconLocked()
        }
        return sample
    }

    private fun captureActiveSpeakersLocked(): Int {
        var mask = 0
        var count = 0
        for (i in 0 until MAX_PEERS) {
            val slot = peerSlots[i]
            if (slot.active && slot.isSpeaking) {
                mask = mask or (1 shl i)
                speakerIdsSnapshot[count++] = slot.senderId
            }
        }
        speakerIdsSnapshotCount = count
        activeSpeakersMaskInternal = mask
        return count
    }

    private fun dispatchActiveSpeakersCallback() {
        val listener = speakersListener ?: return
        callbackLock.withLock {
            val count = lock.withLock {
                val n = speakerIdsSnapshotCount
                if (n > 0) {
                    System.arraycopy(speakerIdsSnapshot, 0, speakerIdsCallbackScratch, 0, n)
                }
                n
            }
            listener.onActiveSpeakersChanged(speakerIdsCallbackScratch, count)
        }
    }

    companion object {
        const val MAX_PEERS: Int = 6
        const val PEER_EVICT_TIMEOUT_MS: Long = 10_000L
        const val SPEAKING_HOLD_MS: Long = 300L
        const val PREBUFFER_FLUSH_TIMEOUT_MS: Long = 80L
        const val EARCON_DEDUPE_WINDOW_MS: Long = 150L

        private const val UNASSIGNED_SENDER: Int = -1
        private const val EARCON_QUEUE_CAPACITY: Int = 4
        private const val EARCON_VOICE_DUCK_GAIN: Float = 0.75f
        private const val SOFT_CLIP_KNEE: Float = 26_000f
        private const val SOFT_CLIP_HEADROOM: Float = 6_767f

        fun voiceHeadroomScale(activeVoiceCount: Int): Float = when {
            activeVoiceCount <= 1 -> 1.0f
            activeVoiceCount == 2 -> 0.85f
            activeVoiceCount <= 4 -> 0.72f
            else -> 0.62f
        }

        /**
         * Smooth hyperbolic soft-clipping limiter above +/-26,000 preventing 16-bit integer wrap.
         */
        fun softClipSample(scaled: Float): Short {
            val limited = when {
                scaled > SOFT_CLIP_KNEE -> {
                    val excess = scaled - SOFT_CLIP_KNEE
                    SOFT_CLIP_KNEE + (excess * SOFT_CLIP_HEADROOM) / (excess + SOFT_CLIP_HEADROOM)
                }

                scaled < -SOFT_CLIP_KNEE -> {
                    val excess = -scaled - SOFT_CLIP_KNEE
                    -(SOFT_CLIP_KNEE + (excess * SOFT_CLIP_HEADROOM) / (excess + SOFT_CLIP_HEADROOM))
                }

                else -> scaled
            }
            return limited.toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
        }
    }
}
