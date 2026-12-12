package desu.inugram.helpers.privatenet

import android.content.Context
import android.content.DialogInterface
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import org.telegram.messenger.AndroidUtilities
import org.telegram.messenger.ApplicationLoader
import org.telegram.messenger.LocaleController
import org.telegram.messenger.MediaController
import org.telegram.messenger.MessageObject
import org.telegram.messenger.SendMessagesHelper
import org.telegram.tgnet.TLRPC
import org.telegram.ui.ActionBar.AlertDialog
import org.telegram.utils.recorder.audio.PnVoiceEnc
import java.io.File
import java.nio.ByteOrder

object PnVoiceFx {
    private const val KEY = "preset"
    private val done = HashSet<String>()

    private fun prefs() = ApplicationLoader.applicationContext.getSharedPreferences("pn_voicefx", Context.MODE_PRIVATE)

    private fun ar(): Boolean = try {
        (LocaleController.getInstance().currentLocaleInfo?.shortName ?: "").startsWith("ar") ||
            java.util.Locale.getDefault().language == "ar"
    } catch (_: Throwable) { false }

    private fun t(en: String, arabic: String): String = if (ar()) arabic else en

    @JvmStatic
    fun preset(): Int = try { prefs().getInt(KEY, 0) } catch (_: Throwable) { 0 }

    private fun names(): Array<CharSequence> = arrayOf(
        t("Off", "إيقاف"),
        t("Tone A (deep, light)", "نبرة A (عميقة، خفيفة)"),
        t("Tone B (deeper, stronger)", "نبرة B (أعمق، أقوى)")
    )

    private const val CALL_KEY = "call_preset"

    /** Live voice effect of group calls (separate from the voice note effect): 0 off, 1 tone A, 2 tone B. */
    @JvmStatic
    fun callPreset(): Int = try { prefs().getInt(CALL_KEY, 0).coerceIn(0, 2) } catch (_: Throwable) { 0 }

    @JvmStatic
    fun callMenuLabel(): String = t("Voice pitch: ", "تغيير النبرة: ") + names()[callPreset()]

    @JvmStatic
    fun callPickerDialog(ctx: Context): AlertDialog {
        val b = AlertDialog.Builder(ctx)
        b.setTitle(t("Voice pitch in the call", "تغيير النبرة في المكالمة"))
        b.setItems(names(), DialogInterface.OnClickListener { _, which ->
            try { prefs().edit().putInt(CALL_KEY, which).apply() } catch (_: Throwable) { }
        })
        b.setNegativeButton(t("Cancel", "إلغاء"), null)
        return b.create()
    }

    @JvmStatic
    fun menuLabel(): String = t("Voice effect: ", "مؤثر الصوت: ") + names()[preset().coerceIn(0, 2)]

    @JvmStatic
    fun pickerDialog(ctx: Context): AlertDialog {
        val b = AlertDialog.Builder(ctx)
        b.setTitle(t("Voice effect for voice notes", "مؤثر الصوت للرسائل الصوتية"))
        b.setItems(names(), DialogInterface.OnClickListener { _, which ->
            try { prefs().edit().putInt(KEY, which).apply() } catch (_: Throwable) { }
        })
        b.setNegativeButton(t("Cancel", "إلغاء"), null)
        return b.create()
    }

    private fun toast(s: String) {
        AndroidUtilities.runOnUIThread {
            try { android.widget.Toast.makeText(ApplicationLoader.applicationContext, s, android.widget.Toast.LENGTH_LONG).show() } catch (_: Throwable) { }
        }
    }

    /** returns true when the send must be cancelled (effect was on but failed): never send the raw voice by accident */
    @JvmStatic
    fun intercept(account: Int, p: SendMessagesHelper.SendMessageParams): Boolean {
        val pr = preset()
        if (pr <= 0) return false
        val doc = p.document ?: return false
        val path = p.path ?: return false
        if (!PnVirtualAccount.isVirtual(account) || !MessageObject.isVoiceDocument(doc)) return false
        val f = File(path)
        if (!f.exists()) return false
        synchronized(done) { if (done.contains(key(f))) return false }
        val ok = try { process(f, pr - 1, doc) } catch (_: Throwable) { false }
        if (!ok) {
            toast(t("Voice effect failed, the voice note was not sent.", "فشل مؤثر الصوت، لم تُرسل الرسالة الصوتية."))
            return true
        }
        synchronized(done) { done.add(key(f)) }
        return false
    }

    private fun key(f: File) = f.absolutePath + "|" + f.length() + "|" + f.lastModified()

    private fun process(f: File, idx: Int, doc: TLRPC.TL_document): Boolean {
        val pcm = decode(f) ?: return false
        if (pcm.size < 4800) return false
        var x = down(pcm)
        val n0 = x.size
        if (x.size < 4096) x = x.copyOf(4096)
        var y = PnVoiceDsp.process(x, idx)
        if (y.size > n0) y = y.copyOf(n0)
        val out = up(y)
        val tmp = File(f.parentFile, f.name + ".pnfx")
        try {
            if (!PnVoiceEnc.encode(tmp, out) || tmp.length() < 200) return false
            if (!f.delete() && !f.canWrite()) return false
            if (!tmp.renameTo(f)) {
                tmp.copyTo(f, true)
            }
        } finally {
            if (tmp.exists()) tmp.delete()
        }
        doc.size = f.length()
        for (a in doc.attributes) {
            if (a is TLRPC.TL_documentAttributeAudio) {
                val wf = MediaController.getWaveform(f.absolutePath)
                if (wf != null) { a.waveform = wf; a.flags = a.flags or 4 }
            }
        }
        return true
    }

    private fun decode(f: File): ShortArray? {
        val ex = MediaExtractor()
        var codec: MediaCodec? = null
        try {
            ex.setDataSource(f.absolutePath)
            var ti = -1
            var fmt: MediaFormat? = null
            for (i in 0 until ex.trackCount) {
                val tf = ex.getTrackFormat(i)
                if ((tf.getString(MediaFormat.KEY_MIME) ?: "").startsWith("audio/")) { ti = i; fmt = tf; break }
            }
            if (ti < 0 || fmt == null) return null
            ex.selectTrack(ti)
            codec = MediaCodec.createDecoderByType(fmt.getString(MediaFormat.KEY_MIME)!!)
            codec.configure(fmt, null, null, 0)
            codec.start()
            var rate = if (fmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE) else 48000
            var ch = if (fmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT) else 1
            var buf = ShortArray(1 shl 18)
            var len = 0
            val info = MediaCodec.BufferInfo()
            var inEos = false
            val t0 = System.currentTimeMillis()
            while (System.currentTimeMillis() - t0 < 20000) {
                if (!inEos) {
                    val ii = codec.dequeueInputBuffer(10000)
                    if (ii >= 0) {
                        val ib = codec.getInputBuffer(ii)!!
                        val n = ex.readSampleData(ib, 0)
                        if (n < 0) {
                            codec.queueInputBuffer(ii, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inEos = true
                        } else {
                            codec.queueInputBuffer(ii, 0, n, ex.sampleTime, 0)
                            ex.advance()
                        }
                    }
                }
                val oi = codec.dequeueOutputBuffer(info, 10000)
                if (oi >= 0) {
                    val ob = codec.getOutputBuffer(oi)!!
                    ob.position(info.offset)
                    ob.limit(info.offset + info.size)
                    val sb = ob.order(ByteOrder.nativeOrder()).asShortBuffer()
                    val cnt = sb.remaining()
                    if (len + cnt > buf.size) buf = buf.copyOf(maxOf(buf.size * 2, len + cnt))
                    sb.get(buf, len, cnt)
                    len += cnt
                    codec.releaseOutputBuffer(oi, false)
                    if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break
                } else if (oi == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    val of = codec.outputFormat
                    if (of.containsKey(MediaFormat.KEY_SAMPLE_RATE)) rate = of.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                    if (of.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) ch = of.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                }
            }
            if (len == 0) return null
            val frames = len / ch
            val mono = ShortArray(frames)
            for (i in 0 until frames) {
                var s = 0
                for (c in 0 until ch) s += buf[i * ch + c]
                mono[i] = (s / ch).toShort()
            }
            if (rate == 48000) return mono
            val outN = (frames.toLong() * 48000 / rate).toInt()
            val res = ShortArray(outN)
            for (i in 0 until outN) {
                val p = i.toDouble() * rate / 48000
                val a = p.toInt().coerceAtMost(frames - 1)
                val b = (a + 1).coerceAtMost(frames - 1)
                val fr = p - a
                res[i] = (mono[a] * (1 - fr) + mono[b] * fr).toInt().toShort()
            }
            return res
        } finally {
            try { codec?.stop() } catch (_: Throwable) { }
            try { codec?.release() } catch (_: Throwable) { }
            try { ex.release() } catch (_: Throwable) { }
        }
    }

    private const val TAPS = 61
    private val lp: DoubleArray by lazy {
        val h = DoubleArray(TAPS)
        val fc = 7000.0 / 48000.0
        var s = 0.0
        for (i in 0 until TAPS) {
            val m = i - (TAPS - 1) / 2.0
            val sinc = if (m == 0.0) 2 * fc else Math.sin(2 * Math.PI * fc * m) / (Math.PI * m)
            h[i] = sinc * (0.54 - 0.46 * Math.cos(2 * Math.PI * i / (TAPS - 1)))
            s += h[i]
        }
        for (i in 0 until TAPS) h[i] /= s
        h
    }

    private fun down(x: ShortArray): FloatArray {
        val n = x.size / 3
        val y = FloatArray(n)
        val half = (TAPS - 1) / 2
        for (i in 0 until n) {
            val c = i * 3
            var s = 0.0
            for (k in 0 until TAPS) {
                val j = c + k - half
                if (j >= 0 && j < x.size) s += lp[k] * x[j]
            }
            y[i] = (s / 32768.0).toFloat()
        }
        return y
    }

    private fun up(y: FloatArray): ShortArray {
        val n = y.size * 3
        val out = ShortArray(n)
        val half = (TAPS - 1) / 2
        for (m in 0 until n) {
            var s = 0.0
            val base = m + half
            var k = base % 3
            while (k < TAPS) {
                val idx = (base - k) / 3
                if (idx in y.indices) s += lp[k] * y[idx]
                k += 3
            }
            val v = Math.round(s * 3 * 32767.0).toInt().coerceIn(-32768, 32767)
            out[m] = v.toShort()
        }
        return out
    }
}
