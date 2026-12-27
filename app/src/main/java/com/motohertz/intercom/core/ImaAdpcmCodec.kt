package com.motohertz.intercom.core

import kotlin.math.abs

/**
 * Pure-Kotlin IMA-ADPCM voice codec v2 (16 kHz mono wideband + optional 8 kHz narrowband Eco).
 *
 * Frame layout:
 * - [0..1] initial predictor (big-endian signed 16-bit)
 * - [2]    initial stepIndex (0..88)
 * - [3]    frame flags:
 *          - bit 0 (0x01): [FLAG_ODD_SAMPLE_COUNT] = 1 when encoded sample count is odd
 *          - bit 1 (0x02): [FLAG_SAMPLE_RATE_8K]   = 1 when payload is 8 kHz narrowband (2:1 decimated)
 *          - bits 2..7: reserved (0)
 * - [4..]  packed 4-bit ADPCM nibbles (sample 2i in low nibble, sample 2i+1 in high nibble)
 *
 * Supports:
 * - Zero-allocation [encodeInto] / [decodeInto] on 20 ms hot paths
 * - 20 ms standard frames (320 samples @ 16 kHz -> 164 bytes; 84 bytes @ 8 kHz)
 * - 40 ms Eco/RFCOMM super-frames (640 samples @ 16 kHz -> 324 bytes; 164 bytes @ 8 kHz)
 * - Self-contained per-frame state header so UDP packet loss never desynchronizes subsequent frames
 */
class ImaAdpcmCodec(
    override val sampleRateHz: Int = DEFAULT_SAMPLE_RATE_HZ,
    override val frameSamples: Int = DEFAULT_FRAME_SAMPLES
) : AudioCodec {

    override val codecType: Byte = PacketProtocol.TYPE_AUDIO_ADPCM

    private var encPredictor: Int = 0
    private var encStepIndex: Int = 0
    private var needsSeed: Boolean = true

    /**
     * Maximum encoded payload bytes required for [sampleCount] 16 kHz PCM samples.
     */
    fun maxEncodedBytes(
        sampleCount: Int = frameSamples,
        narrowband8k: Boolean = false
    ): Int {
        val safeCount = sampleCount.coerceAtLeast(0)
        val encodedSamples = if (narrowband8k) (safeCount + 1) / 2 else safeCount
        val nibbleBytes = (encodedSamples + 1) / 2
        return FRAME_HEADER_SIZE + nibbleBytes
    }

    /**
     * Zero-allocation encoder writing directly into [dest] starting at [destOffset].
     *
     * Supports arbitrary frame lengths including 20 ms (320 samples) and 40 ms super-frames
     * (640 samples). When [narrowband8k] is true, applies an inline 3-tap anti-aliasing FIR
     * (`[0.25, 0.5, 0.25]`) with 2:1 decimation and sets [FLAG_SAMPLE_RATE_8K] in the frame header.
     *
     * @return Number of encoded bytes written into [dest].
     */
    fun encodeInto(
        pcm: ShortArray,
        pcmOffset: Int = 0,
        sampleCount: Int = pcm.size - pcmOffset,
        dest: ByteArray,
        destOffset: Int = 0,
        narrowband8k: Boolean = false
    ): Int {
        require(pcmOffset >= 0 && pcmOffset <= pcm.size) {
            "Invalid pcmOffset=$pcmOffset for pcm.size=${pcm.size}"
        }
        val count = sampleCount.coerceIn(0, pcm.size - pcmOffset)
        val requiredBytes = maxEncodedBytes(count, narrowband8k)
        require(destOffset >= 0 && destOffset + requiredBytes <= dest.size) {
            "Destination buffer too small: dest.size=${dest.size}, need ${destOffset + requiredBytes}"
        }

        if (count == 0) {
            dest[destOffset] = 0
            dest[destOffset + 1] = 0
            dest[destOffset + 2] = 0
            dest[destOffset + 3] = 0
            return FRAME_HEADER_SIZE
        }

        val encodedCount = if (narrowband8k) (count + 1) / 2 else count

        if (needsSeed) {
            encPredictor = if (narrowband8k) {
                decimatedSampleAt(pcm, pcmOffset, count, 0)
            } else {
                pcm[pcmOffset].toInt()
            }
            encStepIndex = estimateInitialStepIndex(pcm, pcmOffset, count, narrowband8k)
            needsSeed = false
        }

        var predictor = encPredictor.coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
        var stepIndex = encStepIndex.coerceIn(0, MAX_STEP_INDEX)

        var headerFlags = 0
        if ((encodedCount and 1) == 1) {
            headerFlags = headerFlags or FLAG_ODD_SAMPLE_COUNT.toInt()
        }
        if (narrowband8k) {
            headerFlags = headerFlags or FLAG_SAMPLE_RATE_8K.toInt()
        }

        // Write self-contained frame header representing encoder state BEFORE sample 0
        dest[destOffset] = ((predictor shr 8) and 0xFF).toByte()
        dest[destOffset + 1] = (predictor and 0xFF).toByte()
        dest[destOffset + 2] = stepIndex.toByte()
        dest[destOffset + 3] = headerFlags.toByte()

        var outPos = destOffset + FRAME_HEADER_SIZE
        var lowNibble = 0
        var hasLow = false

        for (i in 0 until encodedCount) {
            val sample = if (narrowband8k) {
                decimatedSampleAt(pcm, pcmOffset, count, i)
            } else {
                pcm[pcmOffset + i].toInt()
            }
            val step = STEP_TABLE[stepIndex]

            var diff = sample - predictor
            var code = 0
            if (diff < 0) {
                code = 8
                diff = -diff
            }

            var vpdiff = step shr 3
            if (diff >= step) {
                code = code or 4
                diff -= step
                vpdiff += step
            }
            val step2 = step shr 1
            if (diff >= step2) {
                code = code or 2
                diff -= step2
                vpdiff += step2
            }
            val step4 = step shr 2
            if (diff >= step4) {
                code = code or 1
                vpdiff += step4
            }

            predictor = if ((code and 8) != 0) predictor - vpdiff else predictor + vpdiff
            if (predictor > Short.MAX_VALUE) predictor = Short.MAX_VALUE.toInt()
            else if (predictor < Short.MIN_VALUE) predictor = Short.MIN_VALUE.toInt()

            stepIndex += INDEX_TABLE[code]
            if (stepIndex < 0) stepIndex = 0
            else if (stepIndex > MAX_STEP_INDEX) stepIndex = MAX_STEP_INDEX

            if (!hasLow) {
                lowNibble = code and 0x0F
                hasLow = true
            } else {
                dest[outPos++] = (((code and 0x0F) shl 4) or lowNibble).toByte()
                hasLow = false
            }
        }

        if (hasLow) {
            dest[outPos++] = lowNibble.toByte()
        }

        encPredictor = predictor
        encStepIndex = stepIndex
        return outPos - destOffset
    }

    /**
     * Zero-allocation decoder reading [adpcmLength] bytes from [adpcm] starting at [adpcmOffset]
     * and writing 16 kHz PCM samples into [outPcm] starting at [outOffset].
     *
     * Automatically detects [FLAG_SAMPLE_RATE_8K] frames and performs zero-allocation in-place
     * 2x linear interpolation back to 16 kHz PCM.
     *
     * @return Number of 16 kHz PCM samples written into [outPcm].
     */
    fun decodeInto(
        adpcm: ByteArray,
        adpcmOffset: Int = 0,
        adpcmLength: Int = adpcm.size - adpcmOffset,
        outPcm: ShortArray,
        outOffset: Int = 0
    ): Int {
        if (adpcmOffset < 0 || adpcmLength < FRAME_HEADER_SIZE || adpcmOffset + adpcmLength > adpcm.size) {
            return 0
        }
        if (outOffset < 0 || outOffset >= outPcm.size) return 0

        val dataBytes = adpcmLength - FRAME_HEADER_SIZE
        if (dataBytes <= 0) return 0

        val flags = adpcm[adpcmOffset + 3].toInt() and 0xFF
        val isOdd = (flags and FLAG_ODD_SAMPLE_COUNT.toInt()) != 0
        val isNarrowband8k = (flags and FLAG_SAMPLE_RATE_8K.toInt()) != 0
        val encodedSamples = dataBytes * 2 - if (isOdd) 1 else 0
        if (encodedSamples <= 0) return 0

        val availableOut = outPcm.size - outOffset
        val toDecode = if (isNarrowband8k) {
            minOf(encodedSamples, availableOut / 2)
        } else {
            minOf(encodedSamples, availableOut)
        }
        if (toDecode <= 0) return 0

        var predictor = (
            ((adpcm[adpcmOffset].toInt() and 0xFF) shl 8) or
                (adpcm[adpcmOffset + 1].toInt() and 0xFF)
            ).toShort().toInt()
        var stepIndex = (adpcm[adpcmOffset + 2].toInt() and 0xFF).coerceIn(0, MAX_STEP_INDEX)

        var inPos = adpcmOffset + FRAME_HEADER_SIZE
        var readHigh = false
        var currentByte = 0

        for (i in 0 until toDecode) {
            val code = if (!readHigh) {
                currentByte = adpcm[inPos++].toInt() and 0xFF
                readHigh = true
                currentByte and 0x0F
            } else {
                readHigh = false
                (currentByte ushr 4) and 0x0F
            }

            val step = STEP_TABLE[stepIndex]
            var vpdiff = step shr 3
            if ((code and 4) != 0) vpdiff += step
            if ((code and 2) != 0) vpdiff += step shr 1
            if ((code and 1) != 0) vpdiff += step shr 2

            predictor = if ((code and 8) != 0) predictor - vpdiff else predictor + vpdiff
            if (predictor > Short.MAX_VALUE) predictor = Short.MAX_VALUE.toInt()
            else if (predictor < Short.MIN_VALUE) predictor = Short.MIN_VALUE.toInt()

            stepIndex += INDEX_TABLE[code]
            if (stepIndex < 0) stepIndex = 0
            else if (stepIndex > MAX_STEP_INDEX) stepIndex = MAX_STEP_INDEX

            outPcm[outOffset + i] = predictor.toShort()
        }

        if (isNarrowband8k) {
            return upsample8kTo16kInPlace(outPcm, outOffset, toDecode)
        }
        return toDecode
    }

    override fun encode(pcm: ShortArray, sampleCount: Int): ByteArray {
        val count = sampleCount.coerceIn(0, pcm.size)
        val out = ByteArray(maxEncodedBytes(count, narrowband8k = false))
        val written = encodeInto(
            pcm = pcm,
            pcmOffset = 0,
            sampleCount = count,
            dest = out,
            destOffset = 0,
            narrowband8k = false
        )
        return if (written == out.size) out else out.copyOf(written)
    }

    override fun decode(data: ByteArray, out: ShortArray): Int {
        return decodeInto(
            adpcm = data,
            adpcmOffset = 0,
            adpcmLength = data.size,
            outPcm = out,
            outOffset = 0
        )
    }

    override fun reset() {
        encPredictor = 0
        encStepIndex = 0
        needsSeed = true
    }

    /**
     * Mean-absolute-delta initial step-index estimator over up to 8 samples.
     * Prevents a single initial plosive/pop from over-inflating quantization step size.
     */
    private fun estimateInitialStepIndex(
        pcm: ShortArray,
        pcmOffset: Int,
        count: Int,
        narrowband8k: Boolean
    ): Int {
        val effectiveCount = if (narrowband8k) (count + 1) / 2 else count
        if (effectiveCount <= 1) return 0

        val lookahead = minOf(effectiveCount, INITIAL_SEED_LOOKAHEAD)
        var sumDelta = 0L
        var prev = if (narrowband8k) {
            decimatedSampleAt(pcm, pcmOffset, count, 0)
        } else {
            pcm[pcmOffset].toInt()
        }
        for (i in 1 until lookahead) {
            val curr = if (narrowband8k) {
                decimatedSampleAt(pcm, pcmOffset, count, i)
            } else {
                pcm[pcmOffset + i].toInt()
            }
            sumDelta += abs(curr - prev)
            prev = curr
        }
        val meanDelta = (sumDelta / (lookahead - 1)).toInt()
        val targetStep = meanDelta / 2
        if (targetStep <= STEP_TABLE[0]) return 0
        for (idx in 0..MAX_STEP_INDEX) {
            if (STEP_TABLE[idx] >= targetStep) return idx
        }
        return MAX_STEP_INDEX
    }

    companion object {
        const val DEFAULT_SAMPLE_RATE_HZ: Int = 16_000
        const val DEFAULT_FRAME_SAMPLES: Int = 320 // 20 ms at 16 kHz
        const val SUPER_FRAME_SAMPLES: Int = 640 // 40 ms at 16 kHz (Eco / RFCOMM 25 pps)
        const val FRAME_HEADER_SIZE: Int = 4
        const val STANDARD_ENCODED_BYTES: Int = FRAME_HEADER_SIZE + (DEFAULT_FRAME_SAMPLES / 2) // 164 B
        const val MAX_SUPER_FRAME_ENCODED_BYTES: Int = FRAME_HEADER_SIZE + (SUPER_FRAME_SAMPLES / 2) // 324 B

        const val FLAG_ODD_SAMPLE_COUNT: Byte = 0x01
        const val FLAG_SAMPLE_RATE_8K: Byte = 0x02

        private const val INITIAL_SEED_LOOKAHEAD: Int = 8
        private const val MAX_STEP_INDEX: Int = 88

        /**
         * Returns true if the ADPCM frame header indicates an 8 kHz narrowband payload.
         */
        fun isNarrowband8kFrame(
            adpcm: ByteArray,
            adpcmOffset: Int = 0,
            adpcmLength: Int = adpcm.size - adpcmOffset
        ): Boolean {
            if (adpcmOffset < 0 || adpcmLength < FRAME_HEADER_SIZE || adpcmOffset + adpcmLength > adpcm.size) {
                return false
            }
            return (adpcm[adpcmOffset + 3].toInt() and FLAG_SAMPLE_RATE_8K.toInt()) != 0
        }

        /**
         * Inline 3-tap anti-aliasing FIR (`[0.25, 0.5, 0.25]`) evaluated at 2:1 decimated index [index8k].
         */
        fun decimatedSampleAt(
            pcm16k: ShortArray,
            pcmOffset: Int,
            sampleCount16k: Int,
            index8k: Int
        ): Int {
            val c = index8k shl 1
            val prevIdx = if (c > 0) c - 1 else 0
            val nextIdx = if (c + 1 < sampleCount16k) c + 1 else c
            val prev = pcm16k[pcmOffset + prevIdx].toInt()
            val curr = pcm16k[pcmOffset + c].toInt()
            val next = pcm16k[pcmOffset + nextIdx].toInt()
            return (prev + (curr shl 1) + next) shr 2
        }

        /**
         * Zero-allocation 2:1 downsampler (16 kHz -> 8 kHz) using a 3-tap `[0.25, 0.5, 0.25]` FIR.
         * Writes into [out8k] starting at [outOffset] and returns the number of 8 kHz samples written.
         */
        fun downsample16kTo8k(
            pcm16k: ShortArray,
            pcmOffset: Int = 0,
            sampleCount16k: Int = pcm16k.size - pcmOffset,
            out8k: ShortArray,
            outOffset: Int = 0
        ): Int {
            val count = sampleCount16k.coerceIn(0, (pcm16k.size - pcmOffset).coerceAtLeast(0))
            val outCount = minOf((count + 1) / 2, (out8k.size - outOffset).coerceAtLeast(0))
            for (i in 0 until outCount) {
                out8k[outOffset + i] = decimatedSampleAt(pcm16k, pcmOffset, count, i).toShort()
            }
            return outCount
        }

        /**
         * Zero-allocation in-place 2x linear upsampler (8 kHz -> 16 kHz).
         * Expands [sampleCount8k] samples stored at `buf[offset .. offset + sampleCount8k - 1]`
         * backwards in-place into `buf[offset .. offset + sampleCount8k * 2 - 1]`.
         *
         * @return Number of 16 kHz samples written (`sampleCount8k * 2`).
         */
        fun upsample8kTo16kInPlace(
            buf: ShortArray,
            offset: Int = 0,
            sampleCount8k: Int
        ): Int {
            if (sampleCount8k <= 0) return 0
            require(offset >= 0 && offset + sampleCount8k * 2 <= buf.size) {
                "Buffer too small for in-place 2x upsample: size=${buf.size}, need ${offset + sampleCount8k * 2}"
            }
            var nextSample = buf[offset + sampleCount8k - 1].toInt()
            for (i in sampleCount8k - 1 downTo 0) {
                val curr = buf[offset + i].toInt()
                buf[offset + (i shl 1) + 1] = ((curr + nextSample) shr 1).toShort()
                buf[offset + (i shl 1)] = curr.toShort()
                nextSample = curr
            }
            return sampleCount8k * 2
        }

        private val INDEX_TABLE = intArrayOf(
            -1, -1, -1, -1, 2, 4, 6, 8,
            -1, -1, -1, -1, 2, 4, 6, 8
        )

        private val STEP_TABLE = intArrayOf(
            7, 8, 9, 10, 11, 12, 13, 14, 16, 17,
            19, 21, 23, 25, 28, 31, 34, 37, 41, 45,
            50, 55, 60, 66, 73, 80, 88, 97, 107, 118,
            130, 143, 157, 173, 190, 209, 230, 253, 279, 307,
            337, 371, 408, 449, 494, 544, 598, 658, 724, 796,
            876, 963, 1060, 1166, 1282, 1411, 1552, 1707, 1878, 2066,
            2272, 2499, 2749, 3024, 3327, 3660, 4026, 4428, 4871, 5358,
            5894, 6484, 7132, 7845, 8630, 9493, 10442, 11487, 12635, 13899,
            15289, 16818, 18500, 20350, 22385, 24623, 27086, 29794, 32767
        )
    }
}
