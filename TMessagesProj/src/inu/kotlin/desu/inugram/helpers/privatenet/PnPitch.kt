package desu.inugram.helpers.privatenet

/**
 * Live pitch shifter for the call microphone (16 kHz mono blocks). Two read heads sweep a short delay line and are cross faded,
 * so the pitch changes by `ratio` (0.79 = about 4 semitones deeper) with about 12 ms extra delay and no block edges.
 */
class PnPitch(private val ratio: Float) {
    private val n = 2048
    private val w = 480f                       // 30 ms window
    private val buf = FloatArray(n)
    private var wr = 0
    private var d1 = 0f

    private fun tap(pos: Float): Float {
        var p = wr - pos
        while (p < 0f) p += n
        val i = p.toInt()
        val f = p - i
        val a = buf[i % n]
        val b = buf[(i + 1) % n]
        return a + (b - a) * f
    }

    fun process(x: ShortArray, len: Int) {
        val step = 1f - ratio
        for (k in 0 until len) {
            buf[wr] = x[k].toFloat()
            var d2 = d1 + w / 2f
            if (d2 >= w) d2 -= w
            val w1 = 0.5f - 0.5f * Math.cos(2.0 * Math.PI * d1 / w).toFloat()
            val w2 = 0.5f - 0.5f * Math.cos(2.0 * Math.PI * d2 / w).toFloat()
            val o = tap(d1 + 1f) * w1 + tap(d2 + 1f) * w2
            x[k] = (if (o > 32767f) 32767f else if (o < -32768f) -32768f else o).toInt().toShort()
            d1 += step
            if (d1 >= w) d1 -= w else if (d1 < 0f) d1 += w
            wr = (wr + 1) % n
        }
    }
}
