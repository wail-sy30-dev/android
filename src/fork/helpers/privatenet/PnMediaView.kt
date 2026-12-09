package desu.inugram.helpers.privatenet

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.SurfaceTexture
import android.media.MediaPlayer
import android.view.GestureDetector
import android.view.Gravity
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import org.telegram.messenger.AndroidUtilities
import org.telegram.ui.ActionBar.ActionBar
import org.telegram.ui.ActionBar.BaseFragment
import org.telegram.messenger.R
import org.telegram.ui.Components.LayoutHelper
import java.io.File

/** Pinch / double-tap / pan image view. Horizontal fling at zoom 1 reports a swipe. */
class PnZoomImage(ctx: Context) : View(ctx) {
    private var bmp: Bitmap? = null
    private val m = Matrix()
    private var fit = 1f
    private var scale = 1f
    var onSwipe: ((Int) -> Unit)? = null
    var onTap: (() -> Unit)? = null
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val vals = FloatArray(9)

    private val sd = ScaleGestureDetector(ctx, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(d: ScaleGestureDetector): Boolean {
            zoomBy(d.scaleFactor, d.focusX, d.focusY); return true
        }
    })
    private val gd = GestureDetector(ctx, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent): Boolean = true
        override fun onScroll(e1: MotionEvent?, e2: MotionEvent, dx: Float, dy: Float): Boolean {
            m.postTranslate(-dx, -dy); clamp(); invalidate(); return true
        }
        override fun onFling(e1: MotionEvent?, e2: MotionEvent, vx: Float, vy: Float): Boolean {
            if (scale <= fit * 1.02f && Math.abs(vx) > 1200 && Math.abs(vx) > Math.abs(vy)) {
                onSwipe?.invoke(if (vx < 0) 1 else -1); return true
            }
            return false
        }
        override fun onDoubleTap(e: MotionEvent): Boolean {
            if (scale > fit * 1.2f) reset() else zoomBy(2.5f, e.x, e.y)
            return true
        }
        override fun onSingleTapConfirmed(e: MotionEvent): Boolean { onTap?.invoke(); return true }
    })

    fun setBitmap(b: Bitmap?) { bmp = b; reset() }

    private fun reset() {
        val b = bmp ?: return
        if (width == 0) return
        fit = minOf(width.toFloat() / b.width, height.toFloat() / b.height)
        scale = fit
        m.reset()
        m.postScale(fit, fit)
        m.postTranslate((width - b.width * fit) / 2f, (height - b.height * fit) / 2f)
        invalidate()
    }

    private fun zoomBy(f: Float, fx: Float, fy: Float) {
        val ns = (scale * f).coerceIn(fit, fit * 8f)
        val k = ns / scale
        m.postScale(k, k, fx, fy)
        scale = ns
        clamp(); invalidate()
    }

    private fun clamp() {
        val b = bmp ?: return
        val r = RectF(0f, 0f, b.width.toFloat(), b.height.toFloat())
        m.mapRect(r)
        var dx = 0f
        var dy = 0f
        dx = if (r.width() <= width) (width - r.width()) / 2f - r.left else if (r.left > 0) -r.left else if (r.right < width) width - r.right else 0f
        dy = if (r.height() <= height) (height - r.height()) / 2f - r.top else if (r.top > 0) -r.top else if (r.bottom < height) height - r.bottom else 0f
        m.postTranslate(dx, dy)
    }

    override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) { super.onSizeChanged(w, h, ow, oh); reset() }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        sd.onTouchEvent(e)
        if (!sd.isInProgress) gd.onTouchEvent(e)
        return true
    }

    override fun onDraw(c: Canvas) {
        val b = bmp ?: return
        c.drawBitmap(b, m, paint)
    }
}

/** In-app media viewer for photos, video and audio, from the vault (decrypted on the fly) or from a plain file. */
class PnMediaFragment(private val items: List<Item>, private var index: Int, private val canShare: Boolean) : BaseFragment() {
    class Item(val name: String, val kind: String, val file: File?, val vaultId: String?)

    private var holder: FrameLayout? = null
    private var player: MediaPlayer? = null
    private var reader: PnVault.Reader? = null
    private var seek: SeekBar? = null
    private var timeView: TextView? = null
    private var playBtn: TextView? = null
    private var controls: View? = null
    private var ticker: Runnable? = null
    private var dead = false
    private var prepared = false

    override fun onFragmentCreate(): Boolean {
        PnVault.retain()
        return super.onFragmentCreate()
    }

    override fun onFragmentDestroy() {
        super.onFragmentDestroy()
        dead = true
        stopPlayer()
        PnVault.release()
    }

    override fun onPause() { super.onPause(); try { player?.pause() } catch (_: Throwable) {}; updatePlay() }

    private fun stopPlayer() {
        ticker?.let { AndroidUtilities.cancelRunOnUIThread(it) }
        try { player?.release() } catch (_: Throwable) {}
        player = null
        try { reader?.close() } catch (_: Throwable) {}
        reader = null
        prepared = false
    }

    override fun createView(context: Context): View {
        actionBar.setBackButtonImage(R.drawable.ic_ab_back)
        actionBar.setAllowOverlayTitle(true)
        actionBar.setActionBarMenuOnItemClick(object : ActionBar.ActionBarMenuOnItemClick() {
            override fun onItemClick(id: Int) {
                when (id) {
                    -1 -> finishFragment()
                    2 -> shareCurrent()
                }
            }
        })
        if (canShare) actionBar.createMenu().addItem(2, R.drawable.msg_share)
        val fl = FrameLayout(context)
        fl.setBackgroundColor(Color.BLACK)
        holder = fl
        fragmentView = fl
        show(context)
        return fl
    }

    private fun shareCurrent() {
        val act = parentActivity ?: return
        val it = items[index]
        Thread {
            try {
                val f = it.file ?: PnVault.toTemp(PnVault.get(it.vaultId!!)!!)
                AndroidUtilities.runOnUIThread { PnOpen.share(act, f, null) }
            } catch (e: Throwable) {
                android.util.Log.e("PnMedia", "share failed", e)
            }
        }.start()
    }

    private fun show(context: Context) {
        val h = holder ?: return
        stopPlayer()
        h.removeAllViews()
        val it = items[index]
        actionBar.setTitle(it.name)
        actionBar.setSubtitle(if (items.size > 1) "${index + 1} / ${items.size}" else null)
        when (it.kind) {
            "photo" -> showPhoto(context, h, it)
            else -> showPlayer(context, h, it)
        }
    }

    private fun showPhoto(context: Context, h: FrameLayout, it: Item) {
        val v = PnZoomImage(context)
        v.onSwipe = { d ->
            val ni = index + d
            if (ni in items.indices) { index = ni; show(context) }
        }
        h.addView(v, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT.toFloat()))
        val my = index
        Thread {
            var b: Bitmap? = null
            try {
                val bytes = if (it.file != null) it.file.readBytes() else {
                    val r = PnVault.reader(it.vaultId!!)
                    try { r.stream().readBytes() } finally { r.close() }
                }
                val o = BitmapFactory.Options()
                o.inJustDecodeBounds = true
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, o)
                var s = 1
                while (o.outWidth / s > 4096 || o.outHeight / s > 4096) s *= 2
                val o2 = BitmapFactory.Options()
                o2.inSampleSize = s
                b = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, o2)
                if (b != null) {
                    val deg = try {
                        when (android.media.ExifInterface(java.io.ByteArrayInputStream(bytes)).getAttributeInt(android.media.ExifInterface.TAG_ORIENTATION, 1)) {
                            3 -> 180; 6 -> 90; 8 -> 270; else -> 0
                        }
                    } catch (_: Throwable) { 0 }
                    if (deg != 0) {
                        val mx = Matrix()
                        mx.postRotate(deg.toFloat())
                        b = Bitmap.createBitmap(b, 0, 0, b.width, b.height, mx, true)
                    }
                }
            } catch (e: Throwable) {
                android.util.Log.e("PnMedia", "photo failed", e)
            }
            val bb = b
            AndroidUtilities.runOnUIThread { if (!dead && my == index) v.setBitmap(bb) }
        }.start()
    }

    private fun showPlayer(context: Context, h: FrameLayout, it: Item) {
        val isVideo = it.kind == "video"
        val tv = TextureView(context)
        if (isVideo) h.addView(tv, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT.toFloat()))
        else {
            val t = TextView(context)
            t.text = "\u266B"
            t.setTextColor(0xFF888888.toInt())
            t.textSize = 96f
            t.gravity = Gravity.CENTER
            h.addView(t, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT.toFloat()))
        }
        val bar = LinearLayout(context)
        bar.orientation = LinearLayout.HORIZONTAL
        bar.gravity = Gravity.CENTER_VERTICAL
        bar.setBackgroundColor(0xB0000000.toInt())
        bar.setPadding(AndroidUtilities.dp(8f), 0, AndroidUtilities.dp(12f), 0)
        val pb = TextView(context)
        pb.textSize = 24f
        pb.setTextColor(Color.WHITE)
        pb.gravity = Gravity.CENTER
        pb.setOnClickListener { toggle() }
        playBtn = pb
        bar.addView(pb, LinearLayout.LayoutParams(AndroidUtilities.dp(52f), AndroidUtilities.dp(52f)))
        val sb = SeekBar(context)
        sb.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar, p: Int, fromUser: Boolean) { if (fromUser && prepared) try { player?.seekTo(p) } catch (_: Throwable) {} }
            override fun onStartTrackingTouch(s: SeekBar) {}
            override fun onStopTrackingTouch(s: SeekBar) {}
        })
        seek = sb
        bar.addView(sb, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        val tt = TextView(context)
        tt.setTextColor(Color.WHITE)
        tt.textSize = 12f
        tt.setPadding(AndroidUtilities.dp(8f), 0, 0, 0)
        timeView = tt
        bar.addView(tt)
        controls = bar
        h.addView(bar, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT.toFloat(), 56f, Gravity.BOTTOM))
        if (isVideo) tv.setOnClickListener { bar.visibility = if (bar.visibility == View.VISIBLE) View.GONE else View.VISIBLE }
        updatePlay()

        val start: (android.view.Surface?) -> Unit = { surface ->
            try {
                val mp = MediaPlayer()
                player = mp
                if (it.file != null) mp.setDataSource(it.file.path)
                else {
                    val r = PnVault.reader(it.vaultId!!)
                    reader = r
                    mp.setDataSource(r)
                }
                if (surface != null) mp.setSurface(surface)
                mp.setOnPreparedListener { p ->
                    prepared = true
                    seek?.max = p.duration
                    if (isVideo) fitVideo(tv, p.videoWidth, p.videoHeight)
                    p.start()
                    updatePlay(); tick()
                }
                mp.setOnCompletionListener { updatePlay() }
                mp.setOnErrorListener { _, _, _ ->
                    android.widget.Toast.makeText(context, PnTx.t("Could not play this file", "تعذر تشغيل الملف"), android.widget.Toast.LENGTH_SHORT).show()
                    true
                }
                mp.prepareAsync()
            } catch (e: Throwable) {
                android.util.Log.e("PnMedia", "player failed", e)
                android.widget.Toast.makeText(context, PnTx.t("Could not play this file", "تعذر تشغيل الملف"), android.widget.Toast.LENGTH_SHORT).show()
            }
        }
        if (isVideo) {
            tv.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, hh: Int) { if (player == null) start(android.view.Surface(st)) }
                override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, hh: Int) {}
                override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean { return true }
                override fun onSurfaceTextureUpdated(st: SurfaceTexture) {}
            }
        } else start(null)
    }

    private fun fitVideo(tv: TextureView, vw: Int, vh: Int) {
        if (vw <= 0 || vh <= 0) return
        val w = tv.width.toFloat()
        val hh = tv.height.toFloat()
        if (w <= 0 || hh <= 0) return
        val s = minOf(w / vw, hh / vh)
        val m = Matrix()
        m.setScale(vw * s / w, vh * s / hh, w / 2f, hh / 2f)
        tv.setTransform(m)
    }

    private fun toggle() {
        val p = player ?: return
        if (!prepared) return
        try {
            if (p.isPlaying) p.pause() else { if (p.currentPosition >= p.duration - 200) p.seekTo(0); p.start(); tick() }
        } catch (_: Throwable) {}
        updatePlay()
    }

    private fun updatePlay() {
        val playing = try { player?.isPlaying == true } catch (_: Throwable) { false }
        playBtn?.text = if (playing) "\u275A\u275A" else "\u25B6"
    }

    private fun fmt(ms: Int): String {
        val s = ms / 1000
        return String.format(java.util.Locale.US, "%d:%02d", s / 60, s % 60)
    }

    private fun tick() {
        ticker?.let { AndroidUtilities.cancelRunOnUIThread(it) }
        val r = object : Runnable {
            override fun run() {
                if (dead) return
                val p = player ?: return
                try {
                    if (prepared) {
                        seek?.progress = p.currentPosition
                        timeView?.text = fmt(p.currentPosition) + " / " + fmt(p.duration)
                    }
                    updatePlay()
                    if (p.isPlaying) AndroidUtilities.runOnUIThread(this, 400)
                } catch (_: Throwable) {}
            }
        }
        ticker = r
        r.run()
    }
}
