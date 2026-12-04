package desu.inugram.helpers.privatenet

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.SurfaceTexture
import android.graphics.Typeface
import android.media.MediaMetadataRetriever
import android.media.MediaPlayer
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.GestureDetector
import android.view.Gravity
import android.view.MotionEvent
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.PagerSnapHelper
import androidx.recyclerview.widget.RecyclerView
import com.google.gson.JsonObject
import org.telegram.messenger.AndroidUtilities
import org.telegram.messenger.MediaController
import org.telegram.messenger.video.MediaCodecVideoConvertor
import org.telegram.messenger.VideoEditedInfo
import org.telegram.ui.ActionBar.ActionBar
import org.telegram.ui.ActionBar.BaseFragment
import java.io.ByteArrayOutputStream
import java.io.File

/** Reels: a full-screen vertical pager over the server reel.* API (random feed, likes, comments, saves, reposts, follows, posting with phone-side transcode). */
object PnReels {
    const val REQ_PICK = 7741
    private fun ar() = java.util.Locale.getDefault().language == "ar"
    internal fun t(en: String, a: String) = if (ar()) a else en
    fun title() = t("Reels", "ريلز")

    fun open(from: BaseFragment) {
        PnVirtualAccount.ensureCtx()
        from.presentFragment(ReelsFragment())
    }

    internal fun count(n: Int): String = when {
        n >= 1_000_000 -> String.format("%.1fM", n / 1_000_000.0)
        n >= 10_000 -> (n / 1000).toString() + "K"
        n >= 1000 -> String.format("%.1fK", n / 1000.0)
        else -> n.toString()
    }

    internal class Reel(var o: JsonObject) {
        val id: Int get() = o.get("id").asInt
        val mediaId: String? get() = o.getAsJsonObject("media")?.get("id")?.asString
        fun int(k: String) = o.get(k)?.takeIf { !it.isJsonNull }?.asInt ?: 0
        fun bool(k: String) = o.get(k)?.takeIf { !it.isJsonNull }?.asBoolean == true
        fun set(k: String, v: Int) = o.addProperty(k, v)
        fun set(k: String, v: Boolean) = o.addProperty(k, v)
        val authorId: Long get() = o.getAsJsonObject("user")?.get("id")?.asLong ?: 0L
        val author: String get() = o.getAsJsonObject("user")?.get("name")?.takeIf { !it.isJsonNull }?.asString ?: ""
        val caption: String get() = o.get("caption")?.takeIf { !it.isJsonNull }?.asString ?: ""
    }

    class ReelsFragment : BaseFragment() {
        private lateinit var sess: PnSession
        private val ui = Handler(Looper.getMainLooper())
        private val reels = ArrayList<Reel>()
        private val seen = HashSet<Int>()
        private var scope = "all"
        private var loading = false
        private var exhausted = false
        private var current = -1
        private var rv: RecyclerView? = null
        private var adapter: PageAdapter? = null
        private var empty: TextView? = null
        private var tabAll: TextView? = null
        private var tabFriends: TextView? = null
        private var player: MediaPlayer? = null
        private var playerPage: Page? = null
        private var pendingCaption = ""
        private val files = HashMap<String, File>()
        private val fetching = HashSet<String>()
        private var progressTick: Runnable? = null
        private var busy: TextView? = null

        override fun createActionBar(context: Context): ActionBar {
            val a = super.createActionBar(context)
            a.setAddToContainer(false)
            return a
        }

        override fun isSwipeBackEnabled(event: MotionEvent?): Boolean = false

        private fun call(op: String, p: Map<String, Any?> = emptyMap(), cb: (JsonObject) -> Unit = {}) {
            PnCtx.with(sess) {
                PnClient.requestWhenReady(op, p) { res -> AndroidUtilities.runOnUIThread { cb(res) } }
            }
        }

        private fun toast(s: String) = AndroidUtilities.runOnUIThread {
            try { Toast.makeText(parentActivity ?: context, s, Toast.LENGTH_SHORT).show() } catch (_: Throwable) { }
        }

        private fun dp(v: Int) = AndroidUtilities.dp(v.toFloat())

        override fun createView(context: Context): View {
            PnVirtualAccount.ensureCtx()
            sess = PnCtx.cur
            val root = FrameLayout(context)
            root.setBackgroundColor(Color.BLACK)
            val lm = LinearLayoutManager(context, RecyclerView.VERTICAL, false)
            val list = RecyclerView(context)
            list.layoutManager = lm
            list.overScrollMode = View.OVER_SCROLL_NEVER
            val snap = PagerSnapHelper()
            snap.attachToRecyclerView(list)
            val ad = PageAdapter()
            adapter = ad
            list.adapter = ad
            list.addOnScrollListener(object : RecyclerView.OnScrollListener() {
                override fun onScrollStateChanged(rv: RecyclerView, newState: Int) {
                    if (newState == RecyclerView.SCROLL_STATE_IDLE) {
                        val v = snap.findSnapView(lm) ?: return
                        val pos = lm.getPosition(v)
                        if (pos != current) activate(pos)
                    }
                }
            })
            rv = list
            root.addView(list, FrameLayout.LayoutParams(-1, -1))

            val e = TextView(context)
            e.setTextColor(Color.WHITE)
            e.textSize = 16f
            e.gravity = Gravity.CENTER
            e.visibility = View.GONE
            root.addView(e, FrameLayout.LayoutParams(-1, -2, Gravity.CENTER))
            empty = e

            val top = FrameLayout(context)
            val topPad = AndroidUtilities.statusBarHeight
            top.setPadding(dp(8), topPad + dp(4), dp(8), dp(4))
            val back = TextView(context)
            back.text = "\u2190"
            back.textSize = 26f
            back.setTextColor(Color.WHITE)
            back.setPadding(dp(10), 0, dp(10), 0)
            back.setOnClickListener { finishFragment() }
            top.addView(back, FrameLayout.LayoutParams(-2, -2, Gravity.START or Gravity.CENTER_VERTICAL))
            val tabs = LinearLayout(context)
            tabs.orientation = LinearLayout.HORIZONTAL
            val all = tab(context, title(), true)
            val fr = tab(context, t("Friends", "الأصدقاء"), false)
            all.setOnClickListener { setScope("all") }
            fr.setOnClickListener { setScope("friends") }
            tabAll = all; tabFriends = fr
            tabs.addView(all); tabs.addView(fr)
            top.addView(tabs, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER))
            val plus = TextView(context)
            plus.text = "+"
            plus.textSize = 30f
            plus.setTextColor(Color.WHITE)
            plus.setPadding(dp(12), 0, dp(12), 0)
            plus.setOnClickListener { pick() }
            top.addView(plus, FrameLayout.LayoutParams(-2, -2, Gravity.END or Gravity.CENTER_VERTICAL))
            root.addView(top, FrameLayout.LayoutParams(-1, -2, Gravity.TOP))

            val b = TextView(context)
            b.setTextColor(Color.WHITE)
            b.setBackgroundColor(0xCC202020.toInt())
            b.setPadding(dp(16), dp(10), dp(16), dp(10))
            b.visibility = View.GONE
            root.addView(b, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER_HORIZONTAL or Gravity.BOTTOM).also { it.bottomMargin = dp(80) })
            busy = b

            fragmentView = root
            loadMore()
            return root
        }

        private fun tab(c: Context, s: String, on: Boolean): TextView {
            val v = TextView(c)
            v.text = s
            v.textSize = 17f
            v.setTypeface(null, if (on) Typeface.BOLD else Typeface.NORMAL)
            v.setTextColor(if (on) Color.WHITE else 0x99FFFFFF.toInt())
            v.setPadding(dp(12), dp(6), dp(12), dp(6))
            return v
        }

        private fun setScope(s: String) {
            if (s == scope) return
            scope = s
            releasePlayer()
            reels.clear(); seen.clear(); exhausted = false; current = -1
            adapter?.notifyDataSetChanged()
            tabAll?.setTypeface(null, if (s == "all") Typeface.BOLD else Typeface.NORMAL)
            tabAll?.setTextColor(if (s == "all") Color.WHITE else 0x99FFFFFF.toInt())
            tabFriends?.setTypeface(null, if (s == "friends") Typeface.BOLD else Typeface.NORMAL)
            tabFriends?.setTextColor(if (s == "friends") Color.WHITE else 0x99FFFFFF.toInt())
            loadMore()
        }

        private fun loadMore() {
            if (loading || exhausted) return
            loading = true
            val sc = scope
            call("reel.feed", mapOf("exclude" to seen.toList().takeLast(250), "scope" to sc, "limit" to 10)) { res ->
                loading = false
                if (sc != scope) return@call
                if (!PnClient.ok(res)) {
                    if (reels.isEmpty()) showEmpty(t("Could not load reels", "تعذر تحميل الريلز"))
                    return@call
                }
                val arr = res.getAsJsonArray("reels")
                var added = 0
                arr?.forEach {
                    val r = Reel(it.asJsonObject)
                    if (seen.add(r.id)) { reels.add(r); added++ }
                }
                if (added == 0) exhausted = true
                if (reels.isEmpty()) showEmpty(if (sc == "friends") t("No reels from people you follow yet", "لا توجد ريلز ممن تتابعهم بعد") else t("No reels yet. Tap + to post the first one", "لا توجد ريلز بعد. اضغط + لنشر أول ريل"))
                else empty?.visibility = View.GONE
                val from = reels.size - added
                adapter?.notifyItemRangeInserted(from, added)
                if (current < 0 && reels.isNotEmpty()) rv?.post { activate(0) }
            }
        }

        private fun showEmpty(s: String) { empty?.text = s; empty?.visibility = View.VISIBLE }

        private fun fetch(r: Reel, then: (File?) -> Unit) {
            val mid = r.mediaId ?: return then(null)
            files[mid]?.let { if (it.exists()) return then(it) }
            val token = sess.token
            if (token == null) return then(null)
            if (!fetching.add(mid)) {
                ui.postDelayed({ fetch(r, then) }, 400)
                return
            }
            Thread {
                var f: File? = null
                try { PnCtx.with(sess) { f = PnMedia.cachedFile(token, mid) } } catch (_: Throwable) { }
                AndroidUtilities.runOnUIThread {
                    fetching.remove(mid)
                    if (f != null) files[mid] = f!!
                    then(f)
                }
            }.start()
        }

        private fun activate(pos: Int) {
            if (pos < 0 || pos >= reels.size) return
            current = pos
            releasePlayer()
            val holder = rv?.findViewHolderForAdapterPosition(pos) as? PageHolder
            if (holder != null) startPage(holder.page, reels[pos])
            if (pos + 2 >= reels.size) loadMore()
            if (pos + 1 < reels.size) fetch(reels[pos + 1]) { }
        }

        private fun startPage(p: Page, r: Reel) {
            playerPage = p
            fetch(r) { f ->
                if (playerPage !== p || p.reel !== r) return@fetch
                if (f == null) { p.status.text = t("Could not load the video", "تعذر تحميل الفيديو"); p.status.visibility = View.VISIBLE; return@fetch }
                p.status.visibility = View.GONE
                p.whenSurface { st ->
                    if (playerPage !== p) return@whenSurface
                    try {
                        val mp = MediaPlayer()
                        mp.setDataSource(f.absolutePath)
                        mp.setSurface(Surface(st))
                        mp.isLooping = true
                        mp.setVideoScalingMode(MediaPlayer.VIDEO_SCALING_MODE_SCALE_TO_FIT_WITH_CROPPING)
                        mp.setOnPreparedListener { it.start(); startTick() }
                        mp.setOnErrorListener { _, _, _ -> p.status.text = t("Could not play the video", "تعذر تشغيل الفيديو"); p.status.visibility = View.VISIBLE; true }
                        mp.prepareAsync()
                        player = mp
                        call("reel.view", mapOf("reel_id" to r.id)) { }
                    } catch (_: Throwable) {
                        p.status.text = t("Could not play the video", "تعذر تشغيل الفيديو"); p.status.visibility = View.VISIBLE
                    }
                }
            }
        }

        private fun startTick() {
            progressTick?.let { ui.removeCallbacks(it) }
            val r = object : Runnable {
                override fun run() {
                    val mp = player
                    val p = playerPage
                    if (mp != null && p != null) {
                        try {
                            val d = mp.duration
                            if (d > 0) p.setProgress(mp.currentPosition.toFloat() / d)
                        } catch (_: Throwable) { }
                        ui.postDelayed(this, 80)
                    }
                }
            }
            progressTick = r
            ui.post(r)
        }

        private fun releasePlayer() {
            progressTick?.let { ui.removeCallbacks(it) }
            try { player?.release() } catch (_: Throwable) { }
            player = null
            playerPage?.setProgress(0f)
            playerPage = null
        }

        override fun onPause() { super.onPause(); try { player?.pause() } catch (_: Throwable) { } }
        override fun onResume() { super.onResume(); try { player?.start() } catch (_: Throwable) { } }
        override fun onFragmentDestroy() { super.onFragmentDestroy(); releasePlayer() }

        // ---- actions ----
        private fun toggleLike(r: Reel, p: Page) {
            val on = !r.bool("liked")
            r.set("liked", on); r.set("likes", (r.int("likes") + if (on) 1 else -1).coerceAtLeast(0))
            p.bindCounts()
            call("reel.like", mapOf("reel_id" to r.id, "on" to on)) { res -> if (!PnClient.ok(res)) { r.set("liked", !on); r.set("likes", (r.int("likes") + if (on) -1 else 1).coerceAtLeast(0)); p.bindCounts() } }
        }

        private fun toggleSave(r: Reel, p: Page) {
            val on = !r.bool("saved")
            r.set("saved", on)
            p.bindCounts()
            toast(if (on) t("Saved", "تم الحفظ") else t("Removed from saved items", "تمت الإزالة من العناصر المحفوظة"))
            call("reel.save", mapOf("reel_id" to r.id, "on" to on)) { res -> if (!PnClient.ok(res)) { r.set("saved", !on); p.bindCounts() } }
        }

        private fun toggleRepost(r: Reel, p: Page) {
            val on = !r.bool("reposted")
            r.set("reposted", on); r.set("reposts", (r.int("reposts") + if (on) 1 else -1).coerceAtLeast(0))
            p.bindCounts()
            call("reel.repost", mapOf("reel_id" to r.id, "on" to on)) { res -> if (!PnClient.ok(res)) { r.set("reposted", !on); r.set("reposts", (r.int("reposts") + if (on) -1 else 1).coerceAtLeast(0)); p.bindCounts() } }
        }

        private fun toggleFollow(r: Reel) {
            val on = !r.bool("following")
            val uid = r.authorId
            for (x in reels) if (x.authorId == uid) x.set("following", on)
            rv?.let { for (i in 0 until it.childCount) (it.getChildViewHolder(it.getChildAt(i)) as? PageHolder)?.page?.bindCounts() }
            call("reel.follow", mapOf("user_id" to uid, "on" to on)) { }
        }

        private fun share(r: Reel) {
            val i = Intent(Intent.ACTION_SEND)
            i.type = "text/plain"
            i.putExtra(Intent.EXTRA_TEXT, PnClient.serverUrl.replace("wss://", "https://").replace("ws://", "http://").trimEnd('/') + "/reel/" + r.id)
            (parentActivity ?: return).startActivity(Intent.createChooser(i, t("Share", "مشاركة")))
        }

        private fun comments(r: Reel, p: Page) {
            val act = parentActivity ?: return
            val b = android.app.AlertDialog.Builder(act)
            val box = LinearLayout(act)
            box.orientation = LinearLayout.VERTICAL
            box.setPadding(dp(16), dp(8), dp(16), 0)
            val listTv = TextView(act)
            listTv.text = t("Loading...", "جارٍ التحميل...")
            val sv = android.widget.ScrollView(act)
            sv.addView(listTv)
            box.addView(sv, LinearLayout.LayoutParams(-1, dp(260)))
            val input = EditText(act)
            input.hint = t("Add a comment", "أضف تعليقاً")
            input.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            box.addView(input, LinearLayout.LayoutParams(-1, -2))
            fun load() = call("reel.comments", mapOf("reel_id" to r.id, "limit" to 50)) { res ->
                if (!PnClient.ok(res)) { listTv.text = t("Could not load comments", "تعذر تحميل التعليقات"); return@call }
                val sb = StringBuilder()
                res.getAsJsonArray("comments")?.forEach {
                    val c = it.asJsonObject
                    val u = c.getAsJsonObject("user")?.get("name")?.takeIf { x -> !x.isJsonNull }?.asString ?: ""
                    sb.append(u).append(": ").append(c.get("text")?.asString ?: "").append("\n\n")
                }
                listTv.text = if (sb.isEmpty()) t("No comments yet", "لا توجد تعليقات بعد") else sb.toString()
            }
            load()
            b.setView(box)
            b.setPositiveButton(t("Send", "إرسال")) { _, _ ->
                val txt = input.text.toString().trim()
                if (txt.isNotEmpty()) call("reel.comment", mapOf("reel_id" to r.id, "text" to txt)) { res ->
                    if (PnClient.ok(res)) { r.set("comments", r.int("comments") + 1); p.bindCounts() } else toast(t("Could not send", "تعذر الإرسال"))
                }
            }
            b.setNegativeButton(android.R.string.cancel, null)
            b.show()
        }

        private fun more(r: Reel) {
            if (!r.bool("mine")) return
            val act = parentActivity ?: return
            android.app.AlertDialog.Builder(act)
                .setMessage(t("Delete this reel?", "حذف هذا الريل؟"))
                .setPositiveButton(t("Delete", "حذف")) { _, _ ->
                    call("reel.delete", mapOf("reel_id" to r.id)) { res ->
                        if (PnClient.ok(res)) {
                            val i = reels.indexOf(r)
                            if (i >= 0) { releasePlayer(); reels.removeAt(i); adapter?.notifyItemRemoved(i); current = -1; rv?.post { activate(i.coerceAtMost(reels.size - 1)) } }
                            if (reels.isEmpty()) showEmpty(t("No reels yet. Tap + to post the first one", "لا توجد ريلز بعد. اضغط + لنشر أول ريل"))
                        } else toast(t("Could not delete", "تعذر الحذف"))
                    }
                }
                .setNegativeButton(android.R.string.cancel, null).show()
        }

        // ---- posting ----
        private fun pick() {
            val i = Intent(Intent.ACTION_GET_CONTENT)
            i.type = "video/*"
            i.addCategory(Intent.CATEGORY_OPENABLE)
            startActivityForResult(i, REQ_PICK)
        }

        override fun onActivityResultFragment(requestCode: Int, resultCode: Int, data: Intent?) {
            if (requestCode != REQ_PICK || resultCode != Activity.RESULT_OK) return
            val uri = data?.data ?: return
            val act = parentActivity ?: return
            setBusy(t("Preparing the video...", "جارٍ تجهيز الفيديو..."))
            Thread {
                try {
                    val src = File(act.cacheDir, "pn_reel_src.mp4")
                    act.contentResolver.openInputStream(uri)!!.use { i -> src.outputStream().use { o -> i.copyTo(o) } }
                    val mr = MediaMetadataRetriever()
                    mr.setDataSource(src.absolutePath)
                    val durMs = mr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
                    mr.release()
                    if (durMs <= 0) { fail(t("Unreadable video", "فيديو غير صالح")); return@Thread }
                    if (durMs > 90_500) { fail(t("A reel can be at most 90 seconds", "الحد الأقصى للريل 90 ثانية")); return@Thread }
                    AndroidUtilities.runOnUIThread { askCaption(src, durMs) }
                } catch (_: Throwable) { fail(t("Could not read the video", "تعذر قراءة الفيديو")) }
            }.start()
        }

        private fun askCaption(src: File, durMs: Long) {
            setBusy(null)
            val act = parentActivity ?: return
            val input = EditText(act)
            input.hint = t("Write a caption", "اكتب وصفاً")
            input.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            val box = FrameLayout(act)
            box.setPadding(dp(20), dp(8), dp(20), 0)
            box.addView(input)
            android.app.AlertDialog.Builder(act)
                .setTitle(t("New reel", "ريل جديد"))
                .setView(box)
                .setPositiveButton(t("Post", "نشر")) { _, _ -> pendingCaption = input.text.toString().trim(); publish(src, durMs) }
                .setNegativeButton(android.R.string.cancel, null).show()
        }

        private fun fail(s: String) { AndroidUtilities.runOnUIThread { setBusy(null); toast(s) } }

        private fun setBusy(s: String?) = AndroidUtilities.runOnUIThread {
            busy?.text = s ?: ""
            busy?.visibility = if (s == null) View.GONE else View.VISIBLE
        }

        private fun publish(src: File, durMs: Long) {
            val act = parentActivity ?: return
            val caption = pendingCaption
            val token = sess.token ?: return toast(t("Not signed in", "غير مسجل الدخول"))
            setBusy(t("Compressing...", "جارٍ الضغط..."))
            Thread {
                try {
                    val mr = MediaMetadataRetriever()
                    mr.setDataSource(src.absolutePath)
                    val ow = mr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toInt() ?: 0
                    val oh = mr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toInt() ?: 0
                    val rot = mr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
                    val obr = mr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_BITRATE)?.toIntOrNull() ?: 0
                    val frame: Bitmap? = try { mr.getFrameAtTime(0) } catch (_: Throwable) { null }
                    mr.release()
                    if (ow <= 0 || oh <= 0) { fail(t("Unreadable video", "فيديو غير صالح")); return@Thread }
                    val dw = if (rot == 90 || rot == 270) oh else ow
                    val dh = if (rot == 90 || rot == 270) ow else oh
                    val shortSide = minOf(dw, dh)
                    val scale = if (shortSide > 540) 540f / shortSide else 1f
                    var rw = (dw * scale).toInt() / 2 * 2
                    var rh = (dh * scale).toInt() / 2 * 2
                    if (rw < 2) rw = 2
                    if (rh < 2) rh = 2
                    val bitrate = if (obr in 1..1_400_000) obr else 1_400_000
                    val out = File(act.cacheDir, "pn_reel_out.mp4")
                    if (out.exists()) out.delete()
                    val info = VideoEditedInfo()
                    info.originalPath = src.absolutePath
                    val cb = object : MediaController.VideoConvertorListener {
                        override fun checkConversionCanceled() = false
                        override fun didWriteData(availableSize: Long, progress: Float) { setBusy(t("Compressing...", "جارٍ الضغط...") + " " + (progress * 100).toInt() + "%") }
                    }
                    // stock swaps the result size itself for rotated sources before encoding
                    val ew = if (rot == 90 || rot == 270) rh else rw
                    val eh = if (rot == 90 || rot == 270) rw else rh
                    val params = MediaCodecVideoConvertor.ConvertVideoParams.of(
                        src.absolutePath, out, 0L, rot, false, ow, oh, ew, eh, 30, bitrate, obr,
                        -1L, -1L, -1L, true, durMs, cb, info
                    )
                    val okConv = MediaCodecVideoConvertor().convertVideo(params)
                    if (!out.exists() || out.length() <= 0) { fail(t("Compression failed", "فشل الضغط") + if (okConv) "" else " (1)"); return@Thread }
                    setBusy(t("Uploading...", "جارٍ الرفع..."))
                    var thumb: ByteArray? = null
                    if (frame != null) {
                        val bo = ByteArrayOutputStream()
                        val tw = 320
                        val th = (frame.height * (tw / frame.width.toFloat())).toInt().coerceAtLeast(1)
                        Bitmap.createScaledBitmap(frame, tw, th, true).compress(Bitmap.CompressFormat.JPEG, 80, bo)
                        thumb = bo.toByteArray()
                    }
                    val err = arrayOf("")
                    var mid: String? = null
                    PnCtx.with(sess) { mid = PnMedia.uploadLocalFile(token, out, "video/mp4", "reel.mp4", false, rw, rh, ((durMs + 500) / 1000).toInt(), err, thumbJpeg = thumb) }
                    if (mid == null) { fail(t("Upload failed", "فشل الرفع") + " " + err[0]); return@Thread }
                    val p = HashMap<String, Any?>()
                    p["media_id"] = mid
                    if (caption.isNotEmpty()) p["caption"] = caption
                    call("reel.post", p) { res ->
                        setBusy(null)
                        if (PnClient.ok(res)) {
                            val r = Reel(res.getAsJsonObject("reel"))
                            if (seen.add(r.id)) {
                                reels.add(0, r)
                                adapter?.notifyItemInserted(0)
                                empty?.visibility = View.GONE
                                rv?.scrollToPosition(0)
                                current = -1
                                rv?.post { activate(0) }
                            }
                            toast(t("Reel posted", "تم نشر الريل"))
                        } else toast(t("Could not post the reel", "تعذر نشر الريل") + " " + PnClient.errorCode(res))
                    }
                    src.delete(); out.delete()
                } catch (e: Throwable) { fail(t("Could not post the reel", "تعذر نشر الريل")) }
            }.start()
        }

        // ---- pages ----
        private inner class PageHolder(val page: Page) : RecyclerView.ViewHolder(page)

        private inner class PageAdapter : RecyclerView.Adapter<PageHolder>() {
            override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): PageHolder {
                val p = Page(parent.context)
                p.layoutParams = RecyclerView.LayoutParams(-1, -1)
                return PageHolder(p)
            }
            override fun getItemCount() = reels.size
            override fun onBindViewHolder(h: PageHolder, position: Int) {
                h.page.bind(reels[position])
                if (position == current && playerPage == null) startPage(h.page, reels[position])
            }
            override fun onViewRecycled(h: PageHolder) {
                if (playerPage === h.page) releasePlayer()
                h.page.recycle()
            }
        }

        private inner class Page(c: Context) : FrameLayout(c) {
            var reel: Reel? = null
            val tex = TextureView(c)
            val status = TextView(c)
            private val bar = View(c)
            private val like = action(c, "\u2661")
            private val comment = action(c, "\uD83D\uDCAC")
            private val repost = action(c, "\u21BB")
            private val share = action(c, "\u27A4")
            private val save = action(c, "\uD83D\uDD16")
            private val name = TextView(c)
            private val follow = TextView(c)
            private val cap = TextView(c)
            private var surface: SurfaceTexture? = null
            private var waiting: ((SurfaceTexture) -> Unit)? = null
            private val gd = GestureDetector(c, object : GestureDetector.SimpleOnGestureListener() {
                override fun onDown(e: MotionEvent) = true
                override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                    val mp = player
                    if (playerPage === this@Page && mp != null) try { if (mp.isPlaying) mp.pause() else mp.start() } catch (_: Throwable) { }
                    return true
                }
                override fun onDoubleTap(e: MotionEvent): Boolean {
                    val r = reel ?: return true
                    if (!r.bool("liked")) toggleLike(r, this@Page)
                    return true
                }
            })

            init {
                setBackgroundColor(Color.BLACK)
                tex.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                    override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) { surface = st; waiting?.let { waiting = null; it(st) } }
                    override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) {}
                    override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean { surface = null; return true }
                    override fun onSurfaceTextureUpdated(st: SurfaceTexture) {}
                }
                addView(tex, LayoutParams(-1, -1))
                status.setTextColor(Color.WHITE); status.gravity = Gravity.CENTER; status.visibility = View.GONE
                addView(status, LayoutParams(-1, -2, Gravity.CENTER))
                bar.setBackgroundColor(Color.WHITE)
                addView(bar, LayoutParams(0, dp(2), Gravity.BOTTOM or Gravity.START))
                val col = LinearLayout(c)
                col.orientation = LinearLayout.VERTICAL
                col.gravity = Gravity.CENTER_HORIZONTAL
                for (v in listOf(like, comment, repost, share, save)) col.addView(v, LinearLayout.LayoutParams(dp(64), -2))
                addView(col, LayoutParams(-2, -2, Gravity.END or Gravity.BOTTOM).also { it.bottomMargin = dp(90); it.marginEnd = dp(6) })
                val info = LinearLayout(c)
                info.orientation = LinearLayout.VERTICAL
                val row = LinearLayout(c)
                row.orientation = LinearLayout.HORIZONTAL
                row.gravity = Gravity.CENTER_VERTICAL
                name.setTextColor(Color.WHITE); name.setTypeface(null, Typeface.BOLD); name.textSize = 15f
                follow.setTextColor(Color.WHITE); follow.textSize = 13f
                follow.setPadding(dp(10), dp(3), dp(10), dp(3))
                follow.setBackgroundColor(0x55FFFFFF)
                row.addView(name); row.addView(follow, LinearLayout.LayoutParams(-2, -2).also { it.marginStart = dp(10) })
                cap.setTextColor(Color.WHITE); cap.textSize = 14f; cap.maxLines = 3
                info.addView(row); info.addView(cap, LinearLayout.LayoutParams(-2, -2).also { it.topMargin = dp(6) })
                addView(info, LayoutParams(-2, -2, Gravity.START or Gravity.BOTTOM).also { it.bottomMargin = dp(40); it.marginStart = dp(14); it.marginEnd = dp(80) })
                like.setOnClickListener { reel?.let { toggleLike(it, this) } }
                comment.setOnClickListener { reel?.let { comments(it, this) } }
                repost.setOnClickListener { reel?.let { toggleRepost(it, this) } }
                share.setOnClickListener { reel?.let { share(it) } }
                save.setOnClickListener { reel?.let { toggleSave(it, this) } }
                follow.setOnClickListener { reel?.let { toggleFollow(it) } }
                name.setOnLongClickListener { reel?.let { more(it) }; true }
                setOnTouchListener { _, e -> gd.onTouchEvent(e); false }
                tex.setOnTouchListener { _, e -> gd.onTouchEvent(e); true }
            }

            private fun action(c: Context, glyph: String): TextView {
                val v = TextView(c)
                v.text = glyph
                v.setTextColor(Color.WHITE)
                v.textSize = 22f
                v.gravity = Gravity.CENTER
                v.setPadding(0, dp(8), 0, dp(8))
                return v
            }

            fun whenSurface(f: (SurfaceTexture) -> Unit) { val s = surface; if (s != null) f(s) else waiting = f }

            fun setProgress(f: Float) {
                val w = (width * f).toInt()
                val lp = bar.layoutParams
                if (lp.width != w) { lp.width = w; bar.layoutParams = lp }
            }

            fun bind(r: Reel) {
                reel = r
                status.visibility = View.GONE
                name.text = r.author
                cap.text = r.caption
                cap.visibility = if (r.caption.isEmpty()) View.GONE else View.VISIBLE
                bindCounts()
                setProgress(0f)
            }

            fun bindCounts() {
                val r = reel ?: return
                fun lab(g: String, n: Int, on: Boolean) = g + "\n" + count(n) .also { }
                like.text = (if (r.bool("liked")) "\u2665" else "\u2661") + "\n" + count(r.int("likes"))
                like.setTextColor(if (r.bool("liked")) 0xFFFF3040.toInt() else Color.WHITE)
                comment.text = "\uD83D\uDCAC\n" + count(r.int("comments"))
                repost.text = "\u21BB\n" + count(r.int("reposts"))
                repost.setTextColor(if (r.bool("reposted")) 0xFF4DA3FF.toInt() else Color.WHITE)
                share.text = "\u27A4"
                save.text = "\uD83D\uDD16"
                save.setTextColor(if (r.bool("saved")) 0xFFFFD34D.toInt() else Color.WHITE)
                follow.visibility = if (r.bool("mine")) View.GONE else View.VISIBLE
                follow.text = if (r.bool("following")) t("Following", "تتابعه") else t("Follow", "متابعة")
            }

            fun recycle() { reel = null; waiting = null }
        }
    }
}
