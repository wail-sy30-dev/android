package desu.inugram.helpers.privatenet

/**
 * IMA ADPCM, 4 bits per sample. One frame is self contained: [predictor s16 BE][step index u8][nibbles...],
 * so a lost frame never damages the next one. 640 samples (40 ms at 16 kHz) become 3 + 320 bytes.
 */
object PnAdpcm {
    private val STEPS = intArrayOf(
        7, 8, 9, 10, 11, 12, 13, 14, 16, 17, 19, 21, 23, 25, 28, 31, 34, 37, 41, 45, 50, 55, 60, 66, 73, 80, 88, 97, 107, 118, 130, 143,
        157, 173, 190, 209, 230, 253, 279, 307, 337, 371, 408, 449, 494, 544, 598, 658, 724, 796, 876, 963, 1060, 1166, 1282, 1411,
        1552, 1707, 1878, 2066, 2272, 2499, 2749, 3024, 3327, 3660, 4026, 4428, 4871, 5358, 5894, 6484, 7132, 7845, 8630, 9493,
        10442, 11487, 12635, 13899, 15289, 16818, 18500, 20350, 22385, 24623, 27086, 29794, 32767,
    )
    private val INDEX = intArrayOf(-1, -1, -1, -1, 2, 4, 6, 8)

    /** Encodes `n` samples (n must be even) from `pcm` starting at `off`. */
    fun encode(pcm: ShortArray, off: Int, n: Int): ByteArray {
        val out = ByteArray(3 + n / 2)
        var pred = pcm[off].toInt()
        var idx = 0
        out[0] = (pred shr 8).toByte(); out[1] = pred.toByte(); out[2] = idx.toByte()
        var hi = false
        var cur = 0
        var o = 3
        for (i in 0 until n) {
            val s = pcm[off + i].toInt()
            val step = STEPS[idx]
            var diff = s - pred
            var code = 0
            if (diff < 0) { code = 8; diff = -diff }
            var vp = step shr 3
            if (diff >= step) { code = code or 4; diff -= step; vp += step }
            if (diff >= (step shr 1)) { code = code or 2; diff -= step shr 1; vp += step shr 1 }
            if (diff >= (step shr 2)) { code = code or 1; vp += step shr 2 }
            pred = if (code and 8 != 0) pred - vp else pred + vp
            if (pred > 32767) pred = 32767 else if (pred < -32768) pred = -32768
            idx += INDEX[code and 7]
            if (idx < 0) idx = 0 else if (idx > 88) idx = 88
            if (!hi) { cur = code; hi = true } else { out[o++] = (cur or (code shl 4)).toByte(); hi = false }
        }
        return out
    }

    /** Decodes a frame produced by encode; returns the samples or null when the frame is malformed. */
    fun decode(b: ByteArray, off: Int, len: Int): ShortArray? {
        if (len < 4) return null
        var pred = (b[off].toInt() shl 8) or (b[off + 1].toInt() and 0xFF)
        pred = pred.toShort().toInt()
        var idx = b[off + 2].toInt() and 0xFF
        if (idx > 88) return null
        val n = (len - 3) * 2
        val out = ShortArray(n)
        var k = 0
        for (j in 0 until len - 3) {
            val byte = b[off + 3 + j].toInt() and 0xFF
            for (h in 0..1) {
                val code = if (h == 0) byte and 15 else byte shr 4
                val step = STEPS[idx]
                var vp = step shr 3
                if (code and 4 != 0) vp += step
                if (code and 2 != 0) vp += step shr 1
                if (code and 1 != 0) vp += step shr 2
                pred = if (code and 8 != 0) pred - vp else pred + vp
                if (pred > 32767) pred = 32767 else if (pred < -32768) pred = -32768
                idx += INDEX[code and 7]
                if (idx < 0) idx = 0 else if (idx > 88) idx = 88
                out[k++] = pred.toShort()
            }
        }
        return out
    }
}
