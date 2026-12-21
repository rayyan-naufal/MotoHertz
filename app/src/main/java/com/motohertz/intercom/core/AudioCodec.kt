package com.motohertz.intercom.core

/**
 * Abstraction for voice codecs.
 * Phase 1 ships with pure-Kotlin [ImaAdpcmCodec]; Phase 3 can add Opus behind this interface.
 */
interface AudioCodec {
    val codecType: Byte
    val sampleRateHz: Int
    val frameSamples: Int

    /** Encodes [sampleCount] 16-bit PCM mono samples into a self-contained packet payload. */
    fun encode(pcm: ShortArray, sampleCount: Int = pcm.size): ByteArray

    /** Decodes a packet payload into [out] and returns the number of PCM samples written. */
    fun decode(data: ByteArray, out: ShortArray): Int

    /** Resets internal encoder/decoder state (e.g., on mute or new talkspurt). */
    fun reset()
}
