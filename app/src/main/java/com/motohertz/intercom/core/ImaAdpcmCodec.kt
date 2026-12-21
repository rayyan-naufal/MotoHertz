package com.motohertz.intercom.core

/**
 * Pure-Kotlin IMA-ADPCM voice codec (16 kHz mono, 320 samples / 20 ms frame -> 164 bytes).
 *
 * Frame layout:
 * - [0..1] initial predictor (big-endian signed 16-bit)
 * - [2]    initial stepIndex (0..88)
 * - [3]    padding flag (bit 0 = 1 when sampleCount is odd, else 0)
 * - [4..]  packed 4-bit ADPCM nibbles (sample 2i in low nibble, sample 2i+1 in high nibble)
 *
 * Because every packet embeds the exact starting (predictor, stepIndex) state, losing any
 * packet over UDP never desynchronizes subsequent packets.
 */
class ImaAdpcmCodec(
    override val sampleRateHz: Int = DEFAULT_SAMPLE_RATE_HZ,
    override val frameSamples: Int = DEFAULT_FRAME_SAMPLES
) : AudioCodec {

    override val codecType: Byte = PacketProtocol.TYPE_AUDIO_ADPCM

    private var encPredictor: Int = 0
    private var encStepIndex: Int = 0
    private var needsSeed: Boolean = true

    override fun encode(pcm: ShortArray, sampleCount: Int): ByteArray {
        val count = sampleCount.coerceIn(0, pcm.size)
        if (count == 0) {
            return byteArrayOf(0, 0, 0, 0)
        }

        if (needsSeed) {
            encPredictor = pcm[0].toInt()
            encStepIndex = estimateInitialStepIndex(pcm, count)
            needsSeed = false
        }

        val nibbleBytes = (count + 1) / 2
        val out = ByteArray(FRAME_HEADER_SIZE + nibbleBytes)

        var predictor = encPredictor.coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
        var stepIndex = encStepIndex.coerceIn(0, MAX_STEP_INDEX)

        // Write self-contained frame header representing state BEFORE sample 0
        out[0] = ((predictor shr 8) and 0xFF).toByte()
        out[1] = (predictor and 0xFF).toByte()
        out[2] = stepIndex.toByte()
        out[3] = if ((count and 1) == 1) FLAG_ODD_SAMPLE_COUNT else 0

        var outPos = FRAME_HEADER_SIZE
        var lowNibble = 0
        var hasLow = false

        for (i in 0 until count) {
            val sample = pcm[i].toInt()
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
                out[outPos++] = (((code and 0x0F) shl 4) or lowNibble).toByte()
                hasLow = false
            }
        }

        if (hasLow) {
            out[outPos] = lowNibble.toByte()
        }

        encPredictor = predictor
        encStepIndex = stepIndex
        return out
    }

    override fun decode(data: ByteArray, out: ShortArray): Int {
        if (data.size < FRAME_HEADER_SIZE || out.isEmpty()) return 0

        val dataBytes = data.size - FRAME_HEADER_SIZE
        if (dataBytes == 0) return 0

        val isOdd = (data[3].toInt() and FLAG_ODD_SAMPLE_COUNT.toInt()) != 0
        val encodedSamples = dataBytes * 2 - if (isOdd) 1 else 0
        val toDecode = minOf(encodedSamples, out.size)
        if (toDecode <= 0) return 0

        var predictor = (((data[0].toInt() and 0xFF) shl 8) or (data[1].toInt() and 0xFF)).toShort().toInt()
        var stepIndex = (data[2].toInt() and 0xFF).coerceIn(0, MAX_STEP_INDEX)

        var inPos = FRAME_HEADER_SIZE
        var readHigh = false
        var currentByte = 0

        for (i in 0 until toDecode) {
            val code = if (!readHigh) {
                currentByte = data[inPos++].toInt() and 0xFF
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

            out[i] = predictor.toShort()
        }

        return toDecode
    }

    override fun reset() {
        encPredictor = 0
        encStepIndex = 0
        needsSeed = true
    }

    private fun estimateInitialStepIndex(pcm: ShortArray, count: Int): Int {
        if (count <= 1) return 0
        var maxDelta = 0
        val lookahead = minOf(count, 4)
        for (i in 1 until lookahead) {
            val d = kotlin.math.abs(pcm[i].toInt() - pcm[i - 1].toInt())
            if (d > maxDelta) maxDelta = d
        }
        val targetStep = maxDelta / 2
        if (targetStep <= STEP_TABLE[0]) return 0
        for (idx in 0..MAX_STEP_INDEX) {
            if (STEP_TABLE[idx] >= targetStep) return idx
        }
        return MAX_STEP_INDEX
    }

    companion object {
        const val DEFAULT_SAMPLE_RATE_HZ: Int = 16_000
        const val DEFAULT_FRAME_SAMPLES: Int = 320 // 20 ms at 16 kHz
        const val FRAME_HEADER_SIZE: Int = 4
        private const val FLAG_ODD_SAMPLE_COUNT: Byte = 0x01
        private const val MAX_STEP_INDEX: Int = 88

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
