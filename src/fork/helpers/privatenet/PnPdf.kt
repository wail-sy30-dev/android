package desu.inugram.helpers.privatenet

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.os.ParcelFileDescriptor
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.widget.OverScroller
import io.legere.pdfiumandroid.PdfDocument
import io.legere.pdfiumandroid.PdfiumCore
import org.telegram.messenger.AndroidUtilities
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/** One search hit: page index plus fractional rects (0..1 of page width and height). */
class PnPdfHit(val page: Int, val rects: List<RectF>)

/** Opened PDF: owns the pdfium document and a single worker thread (all pdfium calls run there). */
class PnPdfDoc private constructor(val doc: PdfDocument, val pfd: ParcelFileDescriptor, val pages: Int) {
    val exec = Executors.newSingleThreadExecutor()
    val searchExec = Executors.newSingleThreadExecutor()
    val closed = AtomicBoolean(false)
    val cancelSearch = AtomicBoolean(false)

    fun close() {
        if (!closed.compareAndSet(false, true)) return
        cancelSearch.set(true)
        searchExec.shutdown()
        exec.execute {
            try { searchExec.awaitTermination(3, java.util.concurrent.TimeUnit.SECONDS) } catch (_: Throwable) {}
            try { doc.close() } catch (_: Throwable) {}
            try { pfd.close() } catch (_: Throwable) {}
        }
        exec.shutdown()
    }

    /** Runs a search on its own thread; onHit is called on the UI thread, onDone when finished. */
    fun search(q: String, onHit: (PnPdfHit) -> Unit, onDone: (Boolean) -> Unit) {
        cancelSearch.set(true)
        val my = AtomicBoolean(false)
        cancelSearch.set(false)
        searchExec.execute {
            var ok = true
            try {
                for (i in 0 until pages) {
                    if (cancelSearch.get() || closed.get()) { ok = false; break }
                    val page = doc.openPage(i)
                    try {
                        val wp = page.getPageWidthPoint().coerceAtLeast(1)
                        val hp = page.getPageHeightPoint().coerceAtLeast(1)
                        val tp = page.openTextPage()
                        try {
                            if (tp.textPageCountChars() <= 0) continue
                            val fr = tp.findStart(q, emptySet(), 0) ?: continue
                            try {
                                while (fr.findNext()) {
                                    val idx = fr.getSchResultIndex()
                                    val cnt = fr.getSchCount()
                                    val rs = tp.textPageGetRectsForRanges(intArrayOf(idx, cnt)) ?: continue
                                    val list = ArrayList<RectF>()
                                    for (wr in rs) {
                                        val d = page.mapRectToDevice(0, 0, wp * 10, hp * 10, 0, wr.rect)
                                        val l = minOf(d.left, d.right) / (wp * 10f)
                                        val r = maxOf(d.left, d.right) / (wp * 10f)
                                        val t = minOf(d.top, d.bottom) / (hp * 10f)
                                        val b = maxOf(d.top, d.bottom) / (hp * 10f)
                                        list.add(RectF(l, t, r, b))
                                    }
                                    if (list.isNotEmpty()) {
                                        val hit = PnPdfHit(i, list)
                                        AndroidUtilities.runOnUIThread { if (!cancelSearch.get()) onHit(hit) }
                                    }
                                }
                            } finally {
                                try { fr.close() } catch (_: Throwable) {}
                            }
                        } finally {
                            try { tp.close() } catch (_: Throwable) {}
                        }
                    } finally {
                        try { page.close() } catch (_: Throwable) {}
                    }
                }
            } catch (e: Throwable) {
                android.util.Log.e("PnPdf", "search failed", e)
                ok = false
            }
            val fin = ok
            AndroidUtilities.runOnUIThread { onDone(fin) }
        }
    }

    companion object {
        class OpenError(val password: Boolean, cause: Throwable?) : Exception(cause)

        fun open(ctx: Context, f: File, password: String?): PnPdfDoc {
            val pfd = ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY)
            try {
                val core = PdfiumCore(ctx)
                val d = core.newDocument(pfd, password)
                val n = d.getPageCount()
                if (n <= 0) throw OpenError(false, null)
                return PnPdfDoc(d, pfd, n)
            } catch (e: io.legere.pdfiumandroid.PdfPasswordException) {
                try { pfd.close() } catch (_: Throwable) {}
                throw OpenError(true, e)
            } catch (e: OpenError) {
                try { pfd.close() } catch (_: Throwable) {}
                throw e
            } catch (e: Throwable) {
                try { pfd.close() } catch (_: Throwable) {}
                throw OpenError(false, e)
            }
        }
    }
}

/** Continuous vertical PDF view: pinch zoom, double-tap, pan, fling, fast-scroll thumb, page pill, search highlights. */
class PnPdfView(ctx: Context, private val pd: PnPdfDoc) : View(ctx) {
    private val n = pd.pages
    private val aspect = FloatArray(n) { 1.4142f }
    private var tops = FloatArray(n + 1)
    private val gap = AndroidUtilities.dp(8f).toFloat()
    private var zoom = 1f
    private var sx = 0f
    private var sy = 0f
    private val scroller = OverScroller(ctx)
    private val base = object : android.util.LruCache<Int, Bitmap>(48 * 1024 * 1024) {
        override fun sizeOf(key: Int, value: Bitmap): Int = value.byteCount
    }
    private val pending = HashSet<Int>()
    private class Tile(val bmp: Bitmap, val cl: Float, val ct: Float, val zoom: Float)
    private val tiles = HashMap<Int, Tile>()
    private val tilePending = HashSet<Int>()
    private var hits: List<PnPdfHit> = emptyList()
    private var cur = -1
    private val paintBmp = Paint(Paint.FILTER_BITMAP_FLAG)
    private val paintPage = Paint().apply { color = Color.WHITE }
    private val paintHit = Paint().apply { color = 0x66FFD400 }
    private val paintCur = Paint().apply { color = 0x88FF7A00.toInt() }
    private val paintPill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xB0000000.toInt() }
    private val paintText = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE; textSize = AndroidUtilities.dp(14f).toFloat(); textAlign = Paint.Align.CENTER
    }
    private val paintThumb = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xB0808080.toInt() }
    private var thumbUntil = 0L
    private var draggingThumb = false
    var onTap: (() -> Unit)? = null
    var onPillTap: (() -> Unit)? = null
    var onPageChanged: ((Int) -> Unit)? = null
    private var lastPage = -1
    private val pillRect = RectF()
    private var sizesDone = false

    private val scaleDet = ScaleGestureDetector(ctx, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(d: ScaleGestureDetector): Boolean {
            setZoom(zoom * d.scaleFactor, d.focusX, d.focusY)
            return true
        }
    })
    private val gestDet = GestureDetector(ctx, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent): Boolean { scroller.forceFinished(true); return true }
        override fun onScroll(e1: MotionEvent?, e2: MotionEvent, dx: Float, dy: Float): Boolean {
            pan(dx, dy); return true
        }
        override fun onFling(e1: MotionEvent?, e2: MotionEvent, vx: Float, vy: Float): Boolean {
            scroller.fling(sx.toInt(), sy.toInt(), -vx.toInt(), -vy.toInt(), 0, maxX().toInt(), 0, maxY().toInt())
            postInvalidateOnAnimation(); return true
        }
        override fun onDoubleTap(e: MotionEvent): Boolean {
            val target = if (zoom > 1.2f) 1f else 2.5f
            val from = zoom
            ValueAnimator.ofFloat(from, target).apply {
                duration = 200
                addUpdateListener { setZoom(it.animatedValue as Float, e.x, e.y) }
                start()
            }
            return true
        }
        override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
            if (pillRect.contains(e.x, e.y)) onPillTap?.invoke() else onTap?.invoke()
            return true
        }
    })

    init {
        recalcTops()
        loadSizes()
    }

    private fun recalcTops() {
        var y = gap
        for (i in 0 until n) { tops[i] = y; y += aspect[i] * baseW() + gap }
        tops[n] = y
    }

    private fun baseW(): Float = if (width > 0) width.toFloat() else AndroidUtilities.displaySize.x.toFloat()
    private fun contentH(): Float = tops[n] * zoom
    private fun maxX(): Float = maxOf(0f, baseW() * zoom - width)
    private fun maxY(): Float = maxOf(0f, contentH() - height)

    private fun loadSizes() {
        pd.exec.execute {
            try {
                var i = 0
                while (i < n && !pd.closed.get()) {
                    val page = pd.doc.openPage(i)
                    try {
                        val w = page.getPageWidthPoint().coerceAtLeast(1)
                        val h = page.getPageHeightPoint().coerceAtLeast(1)
                        aspect[i] = h.toFloat() / w
                    } finally {
                        try { page.close() } catch (_: Throwable) {}
                    }
                    i++
                    if (i % 50 == 0 || i == n) {
                        val last = i == n
                        post { relayout(last) }
                    }
                }
            } catch (e: Throwable) {
                android.util.Log.e("PnPdf", "sizes failed", e)
            }
        }
    }

    private fun relayout(done: Boolean) {
        val p = currentPage()
        val off = if (p in 0 until n) (sy / zoom - tops[p]) / maxOf(1f, aspect[p] * baseW()) else 0f
        recalcTops()
        if (p in 0 until n && p > 0) {
            sy = (tops[p] + off * aspect[p] * baseW()) * zoom
            clampScroll()
        }
        sizesDone = done
        invalidate()
    }

    override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) {
        super.onSizeChanged(w, h, ow, oh)
        if (w != ow) {
            base.evictAll(); tiles.clear(); pending.clear(); tilePending.clear()
            recalcTops(); clampScroll()
        }
    }

    private fun clampScroll() {
        sx = sx.coerceIn(0f, maxX())
        sy = sy.coerceIn(0f, maxY())
    }

    private fun setZoom(z: Float, fx: Float, fy: Float) {
        val nz = z.coerceIn(1f, 6f)
        val cx = (sx + fx) / zoom
        val cy = (sy + fy) / zoom
        zoom = nz
        sx = cx * nz - fx
        sy = cy * nz - fy
        clampScroll()
        tiles.clear(); tilePending.clear()
        invalidate()
    }

    private fun pan(dx: Float, dy: Float) {
        sx += dx; sy += dy
        clampScroll()
        invalidate()
    }

    fun currentPage(): Int {
        val cy = (sy + height / 2f) / zoom
        var lo = 0
        var hi = n - 1
        while (lo < hi) {
            val mid = (lo + hi + 1) / 2
            if (tops[mid] <= cy + 1) lo = mid else hi = mid - 1
        }
        return lo
    }

    fun goToPage(p: Int) {
        val i = p.coerceIn(0, n - 1)
        scroller.forceFinished(true)
        sy = (tops[i] - gap) * zoom
        clampScroll()
        invalidate()
    }

    fun setHits(h: List<PnPdfHit>) { hits = h; invalidate() }

    fun showHit(idx: Int) {
        cur = idx
        val h = hits.getOrNull(idx) ?: run { invalidate(); return }
        val r = h.rects.first()
        val pageH = aspect[h.page] * baseW()
        val y = (tops[h.page] + (r.top + r.bottom) / 2f * pageH) * zoom
        val x = (r.left + r.right) / 2f * baseW() * zoom
        scroller.forceFinished(true)
        sy = y - height / 2f
        if (zoom > 1f) sx = x - width / 2f
        clampScroll()
        invalidate()
    }

    override fun computeScroll() {
        if (scroller.computeScrollOffset()) {
            sx = scroller.currX.toFloat(); sy = scroller.currY.toFloat()
            clampScroll()
            postInvalidateOnAnimation()
        }
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        parent?.requestDisallowInterceptTouchEvent(true)
        if (e.actionMasked == MotionEvent.ACTION_DOWN && e.x > width - AndroidUtilities.dp(40f) && System.currentTimeMillis() < thumbUntil) {
            draggingThumb = true
        }
        if (draggingThumb) {
            if (e.actionMasked == MotionEvent.ACTION_UP || e.actionMasked == MotionEvent.ACTION_CANCEL) draggingThumb = false
            val th = AndroidUtilities.dp(44f)
            val f = ((e.y - th / 2f) / maxOf(1f, height - th.toFloat())).coerceIn(0f, 1f)
            scroller.forceFinished(true)
            sy = f * maxY()
            thumbUntil = System.currentTimeMillis() + 1200
            invalidate()
            return true
        }
        scaleDet.onTouchEvent(e)
        if (!scaleDet.isInProgress) gestDet.onTouchEvent(e)
        if (e.actionMasked == MotionEvent.ACTION_UP) invalidate()
        return true
    }

    private val failed = java.util.Collections.synchronizedSet(HashSet<Int>())

    private fun requestBase(i: Int) {
        if (failed.contains(i)) return
        if (!pending.add(i)) return
        val w = width
        val h = (aspect[i] * w).toInt().coerceAtLeast(1)
        pd.exec.execute {
            var bmp: Bitmap? = null
            try {
                if (!pd.closed.get() && w > 0 && isRelevant(i, 2)) {
                    if (h > 12000) throw IllegalStateException("page too tall")
                    bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                    val page = pd.doc.openPage(i)
                    try {
                        page.renderPageBitmap(bmp, 0, 0, w, h)
                    } finally {
                        try { page.close() } catch (_: Throwable) {}
                    }
                }
            } catch (e: Throwable) {
                android.util.Log.e("PnPdf", "render failed", e)
                failed.add(i)
                bmp = null
            }
            val b = bmp
            post {
                pending.remove(i)
                if (b != null && width == w) base.put(i, b)
                invalidate()
            }
        }
    }

    private fun isRelevant(i: Int, slack: Int): Boolean {
        val c = currentPage()
        return i >= c - slack - 1 && i <= c + slack + 1
    }

    private fun requestTile(i: Int, cl: Float, ct: Float, cr: Float, cb: Float) {
        val tw = (cr - cl).toInt()
        val th = (cb - ct).toInt()
        if (tw <= 0 || th <= 0 || tw > 4096 || th > 4096) return
        if (!tilePending.add(i)) return
        val z = zoom
        val pageL = 0f
        val pageT = tops[i] * z
        val pw = (baseW() * z).toInt()
        val ph = (aspect[i] * baseW() * z).toInt()
        pd.exec.execute {
            var t: Tile? = null
            try {
                if (!pd.closed.get()) {
                    val bmp = Bitmap.createBitmap(tw, th, Bitmap.Config.ARGB_8888)
                    val page = pd.doc.openPage(i)
                    try {
                        page.renderPageBitmap(bmp, (pageL - cl).toInt(), (pageT - ct).toInt(), pw, ph)
                    } finally {
                        try { page.close() } catch (_: Throwable) {}
                    }
                    t = Tile(bmp, cl, ct, z)
                }
            } catch (e: Throwable) {
                android.util.Log.e("PnPdf", "tile failed", e)
            }
            val tt = t
            post {
                tilePending.remove(i)
                if (tt != null && tt.zoom == zoom) tiles[i] = tt
                invalidate()
            }
        }
    }

    private val tileRunnable = Runnable {
        if (zoom <= 1.05f) return@Runnable
        val c = currentPage()
        for (i in maxOf(0, c - 1)..minOf(n - 1, c + 1)) {
            val pt = tops[i] * zoom
            val pb = pt + aspect[i] * baseW() * zoom
            val ct = maxOf(pt, sy)
            val cb = minOf(pb, sy + height)
            if (cb <= ct) continue
            val t = tiles[i]
            if (t != null && t.zoom == zoom && t.cl <= sx + 1 && t.ct <= ct + 1 &&
                t.cl + t.bmp.width >= sx + width - 1 && t.ct + t.bmp.height >= cb - 1) continue
            requestTile(i, sx, ct, sx + width, cb)
        }
    }

    override fun onDraw(canvas: Canvas) {
        canvas.drawColor(0xFF3A3A3A.toInt())
        val w = baseW()
        val pageW = w * zoom
        val c = currentPage()
        if (c != lastPage) { lastPage = c; onPageChanged?.invoke(c) }
        var i = maxOf(0, c - 3)
        while (i < n) {
            val top = tops[i] * zoom - sy
            val bottom = top + aspect[i] * w * zoom
            if (top > height) break
            if (bottom >= 0) {
                val left = -sx
                val dst = RectF(left, top, left + pageW, bottom)
                val b = base.get(i)
                if (b != null && !b.isRecycled) canvas.drawBitmap(b, null, dst, paintBmp)
                else { canvas.drawRect(dst, paintPage); requestBase(i) }
                val t = tiles[i]
                if (t != null && t.zoom == zoom) canvas.drawBitmap(t.bmp, t.cl - sx, t.ct - sy, null)
                for ((hi, h) in hits.withIndex()) {
                    if (h.page != i) continue
                    val p = if (hi == cur) paintCur else paintHit
                    for (r in h.rects) {
                        canvas.drawRect(dst.left + r.left * dst.width(), dst.top + r.top * dst.height(),
                            dst.left + r.right * dst.width(), dst.top + r.bottom * dst.height(), p)
                    }
                }
            }
            i++
        }
        // prefetch neighbours
        for (k in c - 1..c + 2) if (k in 0 until n && base.get(k) == null) requestBase(k)
        removeCallbacks(tileRunnable)
        if (zoom > 1.05f && scroller.isFinished) postDelayed(tileRunnable, 140)
        // page pill
        val label = "${c + 1} / $n"
        val tw = paintText.measureText(label)
        val ph = AndroidUtilities.dp(28f)
        pillRect.set(width / 2f - tw / 2 - AndroidUtilities.dp(12f), AndroidUtilities.dp(10f).toFloat(),
            width / 2f + tw / 2 + AndroidUtilities.dp(12f), AndroidUtilities.dp(10f).toFloat() + ph)
        canvas.drawRoundRect(pillRect, ph / 2f, ph / 2f, paintPill)
        canvas.drawText(label, width / 2f, pillRect.centerY() + paintText.textSize / 3f, paintText)
        // thumb
        if (maxY() > 0 && (System.currentTimeMillis() < thumbUntil || !scroller.isFinished || draggingThumb)) {
            val th = AndroidUtilities.dp(44f)
            val y = sy / maxY() * (height - th)
            canvas.drawRoundRect(width - AndroidUtilities.dp(8f).toFloat(), y, width - AndroidUtilities.dp(3f).toFloat(), y + th, 8f, 8f, paintThumb)
            postInvalidateDelayed(200)
        }
        if (sy != lastScrollY) { thumbUntil = System.currentTimeMillis() + 1200; lastScrollY = sy }
    }

    private var lastScrollY = 0f

    fun release() {
        removeCallbacks(tileRunnable)
        base.evictAll()
        tiles.clear()
    }
}
