package desu.inugram.helpers.privatenet

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.media.MediaMetadataRetriever
import android.media.MediaPlayer
import android.net.Uri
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
import android.view.WindowManager
import android.view.animation.OvershootInterpolator
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.PagerSnapHelper
import androidx.recyclerview.widget.RecyclerView
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import desu.inugram.helpers.dialogs.MainTabsHelper
import org.telegram.messenger.AndroidUtilities
import org.telegram.messenger.ApplicationLoader
import org.telegram.messenger.MediaController
import org.telegram.messenger.R
import org.telegram.messenger.VideoEditedInfo
import org.telegram.messenger.video.MediaCodecVideoConvertor
import org.telegram.ui.ActionBar.ActionBar
import org.telegram.ui.ActionBar.BaseFragment
import org.telegram.ui.ActionBar.Theme
import java.io.ByteArrayOutputStream
import java.io.File

/** Reels: a full-screen vertical pager over the server reel.* API (random feed, likes, comments, saves, reposts, follows, posting with phone-side transcode). */
object PnReels {
    const val REQ_PICK = 7741
    private fun ar() = java.util.Locale.getDefault().language == "ar"
    internal fun t(en: String, a: String) = if (ar()) a else en
    fun title() = t("Reels", "ريلز")

    @Volatile
    internal var active: ReelsFragment? = null

    @JvmStatic
    fun createTab(): BaseFragment {
        PnVirtualAccount.ensureCtx()
        return ReelsFragment(0, true)
    }

    @JvmStatic
    fun createNotificationsTab(): BaseFragment {
        PnVirtualAccount.ensureCtx()
        return PnNotifications(true)
    }

    /** All reels of one account (server user id), as a pager. */
    fun openUser(from: BaseFragment, serverUserId: Long) {
        PnVirtualAccount.ensureCtx()
        from.presentFragment(ReelsFragment(0, false, serverUserId))
    }

    /** Story-camera entry: close the camera, show the reels screen and go straight to the video picker. */
    @JvmStatic
    fun openAndPost() {
        AndroidUtilities.runOnUIThread {
            try { org.telegram.ui.Stories.recorder.StoryRecorder.destroyInstance() } catch (_: Throwable) { }
            val f = org.telegram.ui.LaunchActivity.getLastFragment() ?: return@runOnUIThread
            PnVirtualAccount.ensureCtx()
            f.presentFragment(ReelsFragment(0, false, 0L, true))
        }
    }

    fun open(from: BaseFragment, startId: Int = 0) {
        PnVirtualAccount.ensureCtx()
        from.presentFragment(ReelsFragment(startId, false))
    }

    /** Our share links (https://t.<account>.workers.dev/reel/N) open the reel inside the app. */
    @JvmStatic
    fun handleUri(uri: Uri?): Boolean {
        try {
            val h = uri?.host?.lowercase() ?: return false
            if (!Regex("^(?:[tg]|aboothmangram-server)\\.[a-z0-9-]+\\.workers\\.dev$").matches(h)) return false
            if (PnPosts.handleUri(uri)) return true
            val m = Regex("^/reel/(\\d{1,9})/?$").matchEntire(uri.encodedPath ?: "") ?: return false
            if (!PnVirtualAccount.hasSession()) return false
            val id = m.groupValues[1].toInt()
            AndroidUtilities.runOnUIThread {
                val f = org.telegram.ui.LaunchActivity.getLastFragment() ?: return@runOnUIThread
                open(f, id)
            }
            return true
        } catch (_: Throwable) {
            return false
        }
    }

    internal fun count(n: Int): String = when {
        n >= 1_000_000 -> String.format("%.1fM", n / 1_000_000.0)
        n >= 10_000 -> (n / 1000).toString() + "K"
        n >= 1000 -> String.format("%.1fK", n / 1000.0)
        else -> n.toString()
    }

    internal fun ago(ts: Long): String {
        val s = ((System.currentTimeMillis() - ts) / 1000).coerceAtLeast(0)
        return when {
            s < 60 -> t("now", "الآن")
            s < 3600 -> (s / 60).toString() + t("m", "د")
            s < 86400 -> (s / 3600).toString() + t("h", "س")
            else -> (s / 86400).toString() + t("d", "ي")
        }
    }

    // ---- activity (likes / comments on my reels) ----
    private fun prefs() = ApplicationLoader.applicationContext.getSharedPreferences("pn_reels", Context.MODE_PRIVATE)

    private const val REEL_MEDIA_KEY = "reel_media_ids"
    private const val REEL_CACHE_DAYS = 14
    private var purged = false

    /** Once per process: delete reel files not used for 14 days. */
    internal fun purgeOldReelFiles() {
        if (purged) return
        purged = true
        Thread {
            try {
                val ids = prefs().getStringSet(REEL_MEDIA_KEY, emptySet()) ?: emptySet()
                if (ids.isEmpty()) return@Thread
                val keep = PnMedia.purgeOlderThan(ids.toSet(), REEL_CACHE_DAYS)
                prefs().edit().putStringSet(REEL_MEDIA_KEY, keep).apply()
            } catch (_: Throwable) { }
        }.start()
    }

    internal fun noteReelFile(mediaId: String) {
        try {
            synchronized(this) {
                val cur = HashSet(prefs().getStringSet(REEL_MEDIA_KEY, emptySet()) ?: emptySet())
                if (cur.add(mediaId)) prefs().edit().putStringSet(REEL_MEDIA_KEY, cur).apply()
            }
            PnMedia.touch(mediaId)
        } catch (_: Throwable) { }
    }

    internal fun forgetReelFile(mediaId: String?) {
        if (mediaId == null) return
        PnMedia.dropCached(mediaId)
        try {
            synchronized(this) {
                val cur = HashSet(prefs().getStringSet(REEL_MEDIA_KEY, emptySet()) ?: emptySet())
                if (cur.remove(mediaId)) prefs().edit().putStringSet(REEL_MEDIA_KEY, cur).apply()
            }
        } catch (_: Throwable) { }
    }

    internal fun activityLog(): List<JsonObject> {
        return try {
            val arr = JsonParser.parseString(prefs().getString("act_" + (PnCtx.cur.me?.id ?: 0L), "[]") ?: "[]").asJsonArray
            arr.map { it.asJsonObject }
        } catch (_: Throwable) {
            emptyList()
        }
    }

    private fun remember(o: JsonObject) {
        try {
            val cur = activityLog().toMutableList()
            val e = JsonObject()
            e.addProperty("kind", o.get("kind").asString)
            e.addProperty("reel_id", o.get("reel_id").asInt)
            e.addProperty("from", o.getAsJsonObject("from")?.get("name")?.takeIf { !it.isJsonNull }?.asString ?: "")
            e.addProperty("text", o.get("text")?.takeIf { !it.isJsonNull }?.asString ?: "")
            e.addProperty("ts", System.currentTimeMillis())
            cur.add(0, e)
            val arr = JsonArray()
            for (x in cur.take(40)) arr.add(x)
            prefs().edit().putString("act_" + (PnCtx.cur.me?.id ?: 0L), arr.toString()).apply()
        } catch (_: Throwable) {
        }
    }

    internal fun describe(e: JsonObject): String {
        val from = e.get("from")?.asString ?: ""
        return if (e.get("kind")?.asString == "like") from + t(" liked your video", " أعجب بالفيديو الخاص بك")
        else from + t(" commented: ", " علّق: ") + (e.get("text")?.asString ?: "")
    }

    /** A like or comment on one of my reels arrived over the live connection. */
    @JvmStatic
    fun onNotify(slot: Int, o: JsonObject) {
        try {
            PnNotifCache.onPush(o)
            remember(o)
            val msg = describe(activityLog().first())
            val f = active
            if (f != null && f.isOnScreen()) {
                AndroidUtilities.runOnUIThread { f.pill(msg, false) }
                return
            }
            val rid = o.get("reel_id").asInt
            val like = o.get("kind").asString == "like"
            val ctx = ApplicationLoader.applicationContext
            val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as android.app.NotificationManager
            if (android.os.Build.VERSION.SDK_INT >= 26) {
                nm.createNotificationChannel(android.app.NotificationChannel("pn_reels", title(), android.app.NotificationManager.IMPORTANCE_DEFAULT))
            }
            val launch = ctx.packageManager.getLaunchIntentForPackage(ctx.packageName) ?: return
            val pi = android.app.PendingIntent.getActivity(ctx, rid, launch, android.app.PendingIntent.FLAG_IMMUTABLE or android.app.PendingIntent.FLAG_UPDATE_CURRENT)
            val b = if (android.os.Build.VERSION.SDK_INT >= 26) android.app.Notification.Builder(ctx, "pn_reels") else android.app.Notification.Builder(ctx)
            b.setSmallIcon(R.drawable.notification).setContentTitle(title()).setContentText(msg).setAutoCancel(true).setContentIntent(pi)
            nm.notify(910000 + rid * 2 + (if (like) 0 else 1), b.build())
        } catch (_: Throwable) {
        }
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

    class ReelsFragment(private val startId: Int = 0, private val inTab: Boolean = false, private val userId: Long = 0L, private var autoPick: Boolean = false) : BaseFragment() {
        private lateinit var sess: PnSession
        private val ui = Handler(Looper.getMainLooper())
        private val reels = ArrayList<Reel>()
        private val seen = HashSet<Int>()
        private var scope = if (userId > 0) "user" else "all"
        private var loading = false
        private var exhausted = false
        private var current = -1
        private var rv: RecyclerView? = null
        private var adapter: PageAdapter? = null
        private var empty: TextView? = null
        private val avatarCache = HashMap<Long, Bitmap?>()
        private val posterCache = HashMap<String, Pair<Bitmap, Bitmap>?>()
        private var tabBar: View? = null
        private var tabAll: TextView? = null
        private var tabFriends: TextView? = null
        private var player: MediaPlayer? = null
        private var playerPage: Page? = null
        private var userPaused = false
        private var muted = false

        private fun setMuted(m: Boolean) {
            muted = m
            try { player?.setVolume(if (m) 0f else 1f, if (m) 0f else 1f) } catch (_: Throwable) {}
            playerPage?.updateMuteIcon()
        }
        private var pendingCaption = ""
        private val files = HashMap<String, File>()
        private val fetching = HashSet<String>()
        private var progressTick: Runnable? = null
        private var busy: TextView? = null
        private var pillView: LinearLayout? = null
        private var pillIcon: ImageView? = null
        private var pillText: TextView? = null
        private var pillHide: Runnable? = null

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

        /** Space the floating bottom bar and the system navigation bar take. */
        internal fun bottomInset(): Int {
            var b = try { AndroidUtilities.navigationBarHeight } catch (_: Throwable) { 0 }
            if (inTab && !MainTabsHelper.isHidden) b += dp(MainTabsHelper.mainTabsHeightWithMargins)
            return b
        }

        internal fun isOnScreen(): Boolean {
            val v = fragmentView ?: return false
            val r = Rect()
            return v.isShown && v.width > 0 && v.getGlobalVisibleRect(r) && r.width() > v.width * 0.9f
        }

        override fun createView(context: Context): View {
            PnVirtualAccount.ensureCtx()
            sess = PnCtx.cur
            val root = FrameLayout(context)
            root.setBackgroundColor(Color.BLACK)
            val lm = LinearLayoutManager(context, RecyclerView.VERTICAL, false)
            val list = RecyclerView(context)
            list.layoutManager = lm
            list.itemAnimator = null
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

                override fun onScrolled(rv: RecyclerView, dx: Int, dy: Int) {
                    // the page fades slightly while a swipe is in flight
                    val h = rv.height.toFloat()
                    if (h <= 0f) return
                    for (i in 0 until rv.childCount) {
                        val c = rv.getChildAt(i)
                        val off = Math.abs(c.top) / h
                        c.alpha = (1f - 0.55f * off.coerceIn(0f, 1f))
                    }
                }
            })
            rv = list
            root.addView(list, FrameLayout.LayoutParams(-1, -1))

            val e = TextView(context)
            e.setTextColor(Color.WHITE)
            e.textSize = 16f
            e.gravity = Gravity.CENTER
            e.setPadding(dp(32), 0, dp(32), 0)
            e.visibility = View.GONE
            root.addView(e, FrameLayout.LayoutParams(-1, -2, Gravity.CENTER))
            empty = e

            val top = FrameLayout(context)
            val topPad = AndroidUtilities.statusBarHeight
            top.setPadding(dp(8), topPad + dp(4), dp(8), dp(4))
            if (!inTab) {
                val back = ImageView(context)
                back.setImageResource(R.drawable.pn_ic_back)
                back.setPadding(dp(10), dp(10), dp(10), dp(10))
                back.setOnClickListener { finishFragment() }
                top.addView(back, FrameLayout.LayoutParams(dp(44), dp(44), Gravity.START or Gravity.CENTER_VERTICAL))
            }
            val tabs = LinearLayout(context)
            tabs.orientation = LinearLayout.HORIZONTAL
            val all = tab(context, title(), true)
            val fr = tab(context, t("Friends", "الأصدقاء"), false)
            all.setOnClickListener { setScope("all") }
            fr.setOnClickListener { setScope("friends") }
            tabAll = all; tabFriends = fr
            tabs.addView(all)
            tabs.visibility = View.GONE
            tabBar = tabs
            top.addView(tabs, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER))
            val plus = ImageView(context)
            plus.setImageResource(R.drawable.pn_ic_plus)
            plus.setPadding(dp(8), dp(8), dp(8), dp(8))
            plus.setOnClickListener { pick() }
            top.addView(plus, FrameLayout.LayoutParams(dp(44), dp(44), Gravity.END or Gravity.CENTER_VERTICAL))
            root.addView(top, FrameLayout.LayoutParams(-1, -2, Gravity.TOP))

            val b = TextView(context)
            b.setTextColor(Color.WHITE)
            b.background = round(0xCC202020.toInt(), 22)
            b.setPadding(dp(16), dp(10), dp(16), dp(10))
            b.visibility = View.GONE
            root.addView(b, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER_HORIZONTAL or Gravity.BOTTOM).also { it.bottomMargin = bottomInset() + dp(80) })
            busy = b

            // the toast pill (saved, notifications)
            val pl = LinearLayout(context)
            pl.orientation = LinearLayout.HORIZONTAL
            pl.gravity = Gravity.CENTER_VERTICAL
            pl.background = round(0xEE262626.toInt(), 24)
            pl.setPadding(dp(14), dp(10), dp(18), dp(10))
            pl.visibility = View.GONE
            val pi = ImageView(context)
            pi.setImageResource(R.drawable.pn_ic_bookmark_filled)
            pl.addView(pi, LinearLayout.LayoutParams(dp(20), dp(20)))
            val pt = TextView(context)
            pt.setTextColor(Color.WHITE)
            pt.textSize = 14f
            pl.addView(pt, LinearLayout.LayoutParams(-2, -2).also { it.marginStart = dp(8) })
            root.addView(pl, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER_HORIZONTAL or Gravity.BOTTOM).also { it.bottomMargin = bottomInset() + dp(24) })
            pillView = pl; pillIcon = pi; pillText = pt

            fragmentView = root
            if (!sess.isSignedIn) {
                showEmpty(t("Reels need an account on the Abu Othman server", "الريلز تحتاج حساباً على خادم أبو عثمان"))
            } else if (startId > 0) {
                call("reel.get", mapOf("reel_id" to startId)) { res ->
                    if (PnClient.ok(res) && res.has("reel")) {
                        val r = Reel(res.getAsJsonObject("reel"))
                        if (seen.add(r.id)) { reels.add(0, r); adapter?.notifyItemInserted(0); empty?.visibility = View.GONE; rv?.post { activate(0) } }
                    } else toast(t("This reel is no longer available", "هذا الريل لم يعد متاحاً"))
                    loadMore()
                }
            } else loadMore()
            return root
        }

        override fun onBecomeFullyVisible() { super.onBecomeFullyVisible(); active = this }
        override fun onResume() { super.onResume(); active = this; if (autoPick) { autoPick = false; ui.postDelayed({ pick() }, 250) }; if (current >= 0) prefetchAhead(current); if (!userPaused) try { if (isOnScreen()) player?.start() } catch (_: Throwable) { } }
        override fun onPause() { super.onPause(); prefetchGen++; if (active === this) active = null; try { player?.pause() } catch (_: Throwable) { } }

        private fun round(color: Int, r: Int): GradientDrawable {
            val g = GradientDrawable()
            g.setColor(color)
            g.cornerRadius = dp(r).toFloat()
            return g
        }

        internal fun pill(s: String, bookmark: Boolean) {
            val v = pillView ?: return
            pillText?.text = s
            pillIcon?.visibility = if (bookmark) View.VISIBLE else View.GONE
            pillHide?.let { ui.removeCallbacks(it) }
            v.animate().cancel()
            v.visibility = View.VISIBLE
            v.alpha = 0f
            v.translationY = dp(14).toFloat()
            v.animate().alpha(1f).translationY(0f).setDuration(180).start()
            val h = Runnable { v.animate().alpha(0f).translationY(dp(8).toFloat()).setDuration(220).withEndAction { v.visibility = View.GONE }.start() }
            pillHide = h
            ui.postDelayed(h, 1800)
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

        private fun scopeName(s: String) = when (s) {
            "mine" -> t("My reels", "ريلزي")
            "saved" -> t("Saved", "المحفوظة")
            else -> title()
        }

        private fun setScope(s: String) {
            if (s == scope && s != "all") return
            if (s == scope) return
            scope = s
            releasePlayer()
            reels.clear(); seen.clear(); exhausted = false; current = -1
            adapter?.notifyDataSetChanged()
            val special = s == "mine" || s == "saved"
            tabBar?.visibility = if (special) View.VISIBLE else View.GONE
            tabAll?.text = scopeName(s)
            tabAll?.setTypeface(null, if (s == "all" || special) Typeface.BOLD else Typeface.NORMAL)
            tabAll?.setTextColor(if (s == "all" || special) Color.WHITE else 0x99FFFFFF.toInt())
            tabFriends?.setTypeface(null, if (s == "friends") Typeface.BOLD else Typeface.NORMAL)
            tabFriends?.setTextColor(if (s == "friends") Color.WHITE else 0x99FFFFFF.toInt())
            empty?.visibility = View.GONE
            loadMore()
        }

        private fun emptyText(sc: String) = when (sc) {
            "friends" -> t("No reels from people you follow yet", "لا توجد ريلز ممن تتابعهم بعد")
            "mine" -> t("You have not posted any reels yet. Tap + to post one", "لم تنشر أي ريل بعد. اضغط + لنشر ريل")
            "saved" -> t("Nothing saved yet. Tap the bookmark on a reel to keep it here", "لا توجد عناصر محفوظة. اضغط على علامة الحفظ في أي ريل")
            else -> t("No reels yet. Tap + to post the first one", "لا توجد ريلز بعد. اضغط + لنشر أول ريل")
        }

        private fun loadMore() {
            if (loading || exhausted || !sess.isSignedIn) return
            loading = true
            val sc = scope
            val cb: (JsonObject) -> Unit = { res ->
                loading = false
                if (sc == scope) {
                    if (!PnClient.ok(res)) {
                        if (reels.isEmpty()) showEmpty(t("Could not load reels", "تعذر تحميل الريلز"))
                    } else {
                        val arr = res.getAsJsonArray("reels")
                        var added = 0
                        arr?.forEach {
                            val r = Reel(it.asJsonObject)
                            if (seen.add(r.id)) { reels.add(r); added++ }
                        }
                        if (added == 0 || sc == "mine" || sc == "saved" || sc == "user") exhausted = true
                        if (reels.isEmpty()) showEmpty(emptyText(sc)) else empty?.visibility = View.GONE
                        val from = reels.size - added
                        adapter?.notifyItemRangeInserted(from, added)
                        if (current < 0 && reels.isNotEmpty()) rv?.post { activate(0) }
                    }
                }
            }
            when (sc) {
                "mine" -> call("reel.user", emptyMap(), cb)
                "user" -> call("reel.user", mapOf("user_id" to userId), cb)
                "saved" -> call("reel.saved", emptyMap(), cb)
                else -> call("reel.feed", mutableMapOf<String, Any?>("exclude" to seen.toList().takeLast(250), "scope" to sc, "limit" to 10).also { m -> seen.minOrNull()?.let { m["before"] = it } }, cb)
            }
        }

        private fun showEmpty(s: String) { empty?.text = s; empty?.visibility = View.VISIBLE }

        private fun fetch(r: Reel, then: (File?) -> Unit) {
            val mid = r.mediaId ?: return then(null)
            files[mid]?.let { if (it.exists()) return then(it) }
            purgeOldReelFiles()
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
                    if (f != null) { files[mid] = f!!; noteReelFile(mid) } else forgetReelFile(mid)
                    then(f)
                }
            }.start()
        }

        private var prefetchGen = 0

        /** Downloads the next 5 reels one after another (nearest first). Stops when the screen is left or the user moves on. */
        private fun prefetchAhead(pos: Int) {
            val gen = ++prefetchGen
            fun step(k: Int) {
                if (gen != prefetchGen || active !== this) return
                val i = pos + k
                if (k > 5 || i >= reels.size) { trimReelCache(pos); return }
                fetch(reels[i]) { _ -> step(k + 1) }
            }
            step(1)
        }

        /** Keeps downloaded reel files under about 300 MB, dropping the ones farthest from the current position. */
        private fun trimReelCache(pos: Int) {
            try {
                var total = files.values.sumOf { it.length() }
                if (total <= 300L * 1024 * 1024) return
                val keep = HashSet<String>()
                for (i in (pos - 3)..(pos + 6)) reels.getOrNull(i)?.mediaId?.let { keep.add(it) }
                val order = reels.mapIndexedNotNull { i, r -> r.mediaId?.takeIf { files.containsKey(it) && it !in keep }?.let { it to Math.abs(i - pos) } }.sortedByDescending { it.second }
                for ((mid, _) in order) {
                    if (total <= 200L * 1024 * 1024) break
                    val f = files[mid] ?: continue
                    total -= f.length(); f.delete(); files.remove(mid)
                }
            } catch (_: Throwable) {}
        }

        private fun activate(pos: Int) {
            if (pos < 0 || pos >= reels.size) return
            current = pos
            userPaused = false
            releasePlayer()
            val holder = rv?.findViewHolderForAdapterPosition(pos) as? PageHolder
            if (holder != null) startPage(holder.page, reels[pos])
            if (pos + 2 >= reels.size) loadMore()
            prefetchAhead(pos)
        }

        private fun startPage(p: Page, r: Reel) {
            playerPage = p
            p.showLoading(true)
            fetch(r) { f ->
                if (playerPage !== p || p.reel !== r) return@fetch
                if (f == null) { p.showLoading(false); p.status.text = t("Could not load the video", "تعذر تحميل الفيديو"); p.status.visibility = View.VISIBLE; return@fetch }
                p.status.visibility = View.GONE
                p.whenSurface { st ->
                    if (playerPage !== p) return@whenSurface
                    try {
                        val mp = MediaPlayer()
                        mp.setDataSource(f.absolutePath)
                        mp.setSurface(Surface(st))
                        mp.isLooping = true
                        mp.setVideoScalingMode(MediaPlayer.VIDEO_SCALING_MODE_SCALE_TO_FIT_WITH_CROPPING)
                        mp.setOnInfoListener { _, what, _ ->
                            if (what == MediaPlayer.MEDIA_INFO_VIDEO_RENDERING_START) AndroidUtilities.runOnUIThread { p.posterSharp.visibility = View.GONE }
                            false
                        }
                        mp.setOnPreparedListener {
                            p.showLoading(false)
                            try {
                                val vw = it.videoWidth; val vh = it.videoHeight
                                if (vw > 0 && vh > 0) p.post {
                                    val pw = p.width; val ph = p.height
                                    if (pw > 0 && ph > 0) {
                                        val lp = p.tex.layoutParams as FrameLayout.LayoutParams
                                        if (vw.toFloat() / vh > 0.75f) {
                                            // landscape or square: keep the true aspect (no stretch or zoom), centered
                                            lp.width = pw; lp.height = minOf(ph, (pw.toFloat() * vh / vw).toInt()); lp.gravity = Gravity.CENTER
                                        } else {
                                            // near 9:16: fill the screen with a center crop
                                            lp.width = -1; lp.height = -1; lp.gravity = Gravity.NO_GRAVITY
                                        }
                                        p.tex.layoutParams = lp
                                    }
                                }
                            } catch (_: Throwable) {}
                            try { it.setVolume(if (muted) 0f else 1f, if (muted) 0f else 1f) } catch (_: Throwable) {}
                            if (isOnScreen() && !userPaused) it.start()
                            startTick()
                        }
                        mp.setOnErrorListener { _, _, _ -> p.showLoading(false); p.status.text = t("Could not play the video", "تعذر تشغيل الفيديو"); p.status.visibility = View.VISIBLE; true }
                        mp.prepareAsync()
                        player = mp
                        call("reel.view", mapOf("reel_id" to r.id)) { }
                    } catch (_: Throwable) {
                        p.showLoading(false)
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
                            val on = isOnScreen()
                            if (!on && mp.isPlaying) mp.pause()
                            else if (on && !userPaused && !mp.isPlaying) mp.start()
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
            playerPage?.showLoading(false)
            playerPage = null
        }

        override fun onFragmentDestroy() { super.onFragmentDestroy(); releasePlayer(); if (active === this) active = null }

        private fun togglePause(p: Page) {
            val mp = player
            if (playerPage !== p || mp == null) return
            try {
                if (mp.isPlaying) { mp.pause(); userPaused = true; p.flash(R.drawable.pn_ic_pause); p.showMute(true) } else { mp.start(); userPaused = false; p.flash(R.drawable.pn_ic_play); p.showMute(false) }
            } catch (_: Throwable) { }
        }

        // ---- actions ----
        private fun toggleLike(r: Reel, p: Page) {
            val on = !r.bool("liked")
            r.set("liked", on); r.set("likes", (r.int("likes") + if (on) 1 else -1).coerceAtLeast(0))
            p.bindCounts()
            if (on) p.popLike()
            call("reel.like", mapOf("reel_id" to r.id, "on" to on)) { res -> if (!PnClient.ok(res)) { r.set("liked", !on); r.set("likes", (r.int("likes") + if (on) -1 else 1).coerceAtLeast(0)); p.bindCounts() } }
        }

        private fun toggleSave(r: Reel, p: Page) {
            val on = !r.bool("saved")
            r.set("saved", on)
            p.bindCounts()
            p.popSave()
            pill(if (on) t("Saved", "تم الحفظ") else t("Removed from saved items", "تمت الإزالة من العناصر المحفوظة"), true)
            call("reel.save", mapOf("reel_id" to r.id, "on" to on)) { res -> if (!PnClient.ok(res)) { r.set("saved", !on); p.bindCounts() } }
        }

        private fun toggleRepost(r: Reel, p: Page) {
            val on = !r.bool("reposted")
            r.set("reposted", on); r.set("reposts", (r.int("reposts") + if (on) 1 else -1).coerceAtLeast(0))
            p.bindCounts()
            p.popRepost()
            call("reel.repost", mapOf("reel_id" to r.id, "on" to on)) { res -> if (!PnClient.ok(res)) { r.set("reposted", !on); r.set("reposts", (r.int("reposts") + if (on) -1 else 1).coerceAtLeast(0)); p.bindCounts() } }
        }

        private fun toggleFollow(r: Reel) {
            val on = !r.bool("following")
            val uid = r.authorId
            for (x in reels) if (x.authorId == uid) x.set("following", on)
            rv?.let { for (i in 0 until it.childCount) (it.getChildViewHolder(it.getChildAt(i)) as? PageHolder)?.page?.bindCounts() }
            call("reel.follow", mapOf("user_id" to uid, "on" to on)) { PnProfile.invalidate() }
        }

        private fun link(r: Reel): String {
            // same host rule as the rest of the app (the main host is remapped to the t. one)
            var u = PnClient.serverUrl.replace("wss://", "https://").replace("ws://", "http://").trimEnd('/')
            u = u.replace("://aboothmangram-server.", "://t.")
            return u + "/reel/" + r.id
        }

        private fun share(r: Reel) {
            val act = parentActivity ?: return
            val l = link(r)
            try {
                // stock chat picker bound to the private-server account (the stock share sheet always listed the real account), then the link is sent through that account
                val slot = PnCtx.cur.slot
                val args = android.os.Bundle().apply {
                    putBoolean("onlySelect", true)
                    putInt("dialogsType", org.telegram.ui.DialogsActivity.DIALOGS_TYPE_FORWARD)
                    putBoolean("canSelectTopics", false)
                    putBoolean("allowSwitchAccount", false)
                }
                val picker = org.telegram.ui.DialogsActivity(args)
                picker.setCurrentAccount(slot)
                picker.setDelegate { fragment, dids, _, _, _, _, _, _ ->
                    val helper = org.telegram.messenger.SendMessagesHelper.getInstance(slot)
                    for (key in dids) helper.sendMessage(org.telegram.messenger.SendMessagesHelper.SendMessageParams.of(l, key.dialogId, null, null, null, true, null, null, null, true, 0, 0, null, false))
                    fragment.finishFragment()
                    toast(t("Sent", "تم الإرسال"))
                    true
                }
                presentFragment(picker)
            } catch (_: Throwable) {
                val i = Intent(Intent.ACTION_SEND)
                i.type = "text/plain"
                i.putExtra(Intent.EXTRA_TEXT, l)
                act.startActivity(Intent.createChooser(i, t("Share", "مشاركة")))
            }
        }

        private fun circleInitial(c: Context, name: String, size: Int): TextView {
            val tv = TextView(c)
            val g = GradientDrawable()
            g.shape = GradientDrawable.OVAL
            val colors = intArrayOf(0xFFE1306C.toInt(), 0xFF833AB4.toInt(), 0xFFF77737.toInt(), 0xFF405DE6.toInt(), 0xFF2AA198.toInt(), 0xFFC13584.toInt())
            g.setColor(colors[Math.abs(name.hashCode()) % colors.size])
            tv.background = g
            tv.gravity = Gravity.CENTER
            tv.setTextColor(Color.WHITE)
            tv.setTypeface(null, Typeface.BOLD)
            tv.textSize = size * 0.45f
            tv.text = name.trim().take(1).uppercase()
            return tv
        }

        private fun comments(r: Reel, p: Page) {
            val act = parentActivity ?: return
            val dlg = android.app.Dialog(act, android.R.style.Theme_DeviceDefault_Dialog_NoActionBar)
            val root = LinearLayout(act)
            root.orientation = LinearLayout.VERTICAL
            val bg = GradientDrawable()
            bg.setColor(0xFF1C1C1E.toInt())
            bg.cornerRadii = floatArrayOf(dp(18).toFloat(), dp(18).toFloat(), dp(18).toFloat(), dp(18).toFloat(), 0f, 0f, 0f, 0f)
            root.background = bg
            val handle = View(act)
            handle.background = round(0x55FFFFFF, 3)
            root.addView(handle, LinearLayout.LayoutParams(dp(36), dp(4)).also { it.gravity = Gravity.CENTER_HORIZONTAL; it.topMargin = dp(8) })
            val head = TextView(act)
            head.text = t("Comments", "التعليقات")
            head.setTextColor(Color.WHITE)
            head.setTypeface(null, Typeface.BOLD)
            head.textSize = 16f
            head.gravity = Gravity.CENTER
            head.setPadding(0, dp(12), 0, dp(12))
            root.addView(head, LinearLayout.LayoutParams(-1, -2))
            val listBox = LinearLayout(act)
            listBox.orientation = LinearLayout.VERTICAL
            listBox.setPadding(dp(16), 0, dp(16), dp(8))
            val sv = ScrollView(act)
            sv.addView(listBox)
            root.addView(sv, LinearLayout.LayoutParams(-1, 0, 1f))
            val row = LinearLayout(act)
            row.orientation = LinearLayout.HORIZONTAL
            row.gravity = Gravity.CENTER_VERTICAL
            row.setPadding(dp(12), dp(6), dp(8), dp(6) + try { AndroidUtilities.navigationBarHeight } catch (_: Throwable) { 0 })
            val input = EditText(act)
            input.hint = t("Add a comment", "أضف تعليقاً")
            input.setHintTextColor(0x88FFFFFF.toInt())
            input.setTextColor(Color.WHITE)
            input.background = round(0xFF2C2C2E.toInt(), 22)
            input.setPadding(dp(16), dp(10), dp(16), dp(10))
            input.maxLines = 4
            input.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            row.addView(input, LinearLayout.LayoutParams(0, -2, 1f))
            val send = ImageView(act)
            send.setImageResource(R.drawable.pn_ic_send)
            send.setColorFilter(0xFF3897F0.toInt())
            send.setPadding(dp(10), dp(10), dp(10), dp(10))
            row.addView(send, LinearLayout.LayoutParams(dp(46), dp(46)))
            root.addView(row, LinearLayout.LayoutParams(-1, -2))

            fun addRow(c: JsonObject) {
                val u = c.getAsJsonObject("user")?.get("name")?.takeIf { x -> !x.isJsonNull }?.asString ?: ""
                val line = LinearLayout(act)
                line.orientation = LinearLayout.HORIZONTAL
                line.setPadding(0, dp(8), 0, dp(8))
                line.addView(circleInitial(act, u, 34), LinearLayout.LayoutParams(dp(34), dp(34)))
                val col = LinearLayout(act)
                col.orientation = LinearLayout.VERTICAL
                val nm = TextView(act)
                nm.setTextColor(Color.WHITE); nm.setTypeface(null, Typeface.BOLD); nm.textSize = 13f
                nm.text = u + "  " + ago(c.get("ts")?.asLong ?: 0L)
                val tx = TextView(act)
                tx.setTextColor(Color.WHITE); tx.textSize = 14f
                tx.text = c.get("text")?.asString ?: ""
                col.addView(nm); col.addView(tx)
                line.addView(col, LinearLayout.LayoutParams(0, -2, 1f).also { it.marginStart = dp(10); it.marginEnd = dp(10) })
                val cuid = c.getAsJsonObject("user")?.get("id")?.takeIf { x -> !x.isJsonNull }?.asLong ?: 0L
                if (cuid > 0) line.setOnClickListener { dlg.dismiss(); PnProfile.openUser(this@ReelsFragment, cuid, u) }
                if (c.get("can_delete")?.asBoolean == true) {
                    line.setOnLongClickListener {
                        org.telegram.ui.ActionBar.AlertDialog.Builder(act)
                            .setMessage(t("Delete this comment?", "حذف هذا التعليق؟"))
                            .setPositiveButton(t("Delete", "حذف")) { _, _ ->
                                call("reel.comment_delete", mapOf("comment_id" to c.get("id").asInt)) { res ->
                                    if (PnClient.ok(res)) { listBox.removeView(line); r.set("comments", (r.int("comments") - 1).coerceAtLeast(0)); p.bindCounts() } else toast(t("Could not delete", "تعذر الحذف"))
                                }
                            }.setNegativeButton(org.telegram.messenger.LocaleController.getString(org.telegram.messenger.R.string.Cancel), null).show()
                        true
                    }
                }
                listBox.addView(line, if (c.get("fresh")?.asBoolean == true) 0 else listBox.childCount)
            }

            val note = TextView(act)
            note.setTextColor(0xAAFFFFFF.toInt()); note.gravity = Gravity.CENTER; note.setPadding(0, dp(30), 0, dp(30))
            note.text = t("Loading...", "جارٍ التحميل...")
            listBox.addView(note)
            call("reel.comments", mapOf("reel_id" to r.id, "limit" to 60)) { res ->
                listBox.removeView(note)
                if (!PnClient.ok(res)) { note.text = t("Could not load comments", "تعذر تحميل التعليقات"); listBox.addView(note); return@call }
                val arr = res.getAsJsonArray("comments")
                if (arr == null || arr.size() == 0) { note.text = t("No comments yet", "لا توجد تعليقات بعد"); listBox.addView(note) }
                else arr.forEach { addRow(it.asJsonObject) }
            }
            send.setOnClickListener {
                val txt = input.text.toString().trim()
                if (txt.isEmpty()) return@setOnClickListener
                input.setText("")
                call("reel.comment", mapOf("reel_id" to r.id, "text" to txt)) { res ->
                    if (PnClient.ok(res)) {
                        listBox.removeView(note)
                        val c = res.getAsJsonObject("comment")
                        c.addProperty("fresh", true)
                        addRow(c)
                        sv.post { sv.fullScroll(View.FOCUS_UP) }
                        r.set("comments", r.int("comments") + 1); p.bindCounts()
                    } else toast(t("Could not send", "تعذر الإرسال"))
                }
            }
            dlg.setContentView(root)
            dlg.window?.let { w ->
                w.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
                w.setLayout(WindowManager.LayoutParams.MATCH_PARENT, (act.resources.displayMetrics.heightPixels * 0.72f).toInt())
                w.setGravity(Gravity.BOTTOM)
                w.setDimAmount(0.45f)
                w.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
            }
            dlg.show()
        }

        private fun menu(r: Reel?) {
            val act = parentActivity ?: return
            val labels = ArrayList<String>()
            val acts = ArrayList<() -> Unit>()
            if (r != null) {
                labels.add(t("Copy link", "نسخ الرابط")); acts.add {
                    try { (act.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("reel", link(r))) } catch (_: Throwable) { }
                    toast(t("Link copied", "تم نسخ الرابط"))
                }
                if (r.bool("mine")) { labels.add(t("Delete reel", "حذف الريل")); acts.add { confirmDelete(r) } }
            }
            if (scope != "all") { labels.add(title()); acts.add { setScope("all") } }
            if (scope != "mine") { labels.add(t("My reels", "ريلزي")); acts.add { setScope("mine") } }
            if (scope != "saved") { labels.add(t("Saved", "المحفوظة")); acts.add { setScope("saved") } }
            labels.add(t("Activity", "النشاط")); acts.add { activity() }
            org.telegram.ui.ActionBar.AlertDialog.Builder(act)
                .setItems(labels.toTypedArray()) { _, i -> acts[i]() }
                .show()
        }

        private fun activity() {
            val act = parentActivity ?: return
            val log = activityLog()
            if (log.isEmpty()) { org.telegram.ui.ActionBar.AlertDialog.Builder(act).setMessage(t("No activity yet", "لا يوجد نشاط بعد")).setPositiveButton(org.telegram.messenger.LocaleController.getString(org.telegram.messenger.R.string.OK), null).show(); return }
            val labels = log.map { describe(it) + "  (" + ago(it.get("ts").asLong) + ")" }.toTypedArray()
            org.telegram.ui.ActionBar.AlertDialog.Builder(act)
                .setTitle(t("Activity", "النشاط"))
                .setItems(labels) { _, i -> open(this, log[i].get("reel_id").asInt) }
                .show()
        }

        private fun confirmDelete(r: Reel) {
            val act = parentActivity ?: return
            org.telegram.ui.ActionBar.AlertDialog.Builder(act)
                .setMessage(t("Delete this reel?", "حذف هذا الريل؟"))
                .setPositiveButton(t("Delete", "حذف")) { _, _ ->
                    call("reel.delete", mapOf("reel_id" to r.id)) { res ->
                        if (PnClient.ok(res)) {
                            forgetReelFile(r.mediaId); r.mediaId?.let { files.remove(it) }
                            val i = reels.indexOf(r)
                            if (i >= 0) { releasePlayer(); reels.removeAt(i); adapter?.notifyItemRemoved(i); current = -1; rv?.post { activate(i.coerceAtMost(reels.size - 1)) } }
                            if (reels.isEmpty()) showEmpty(emptyText(scope))
                        } else toast(t("Could not delete", "تعذر الحذف"))
                    }
                }
                .setNegativeButton(org.telegram.messenger.LocaleController.getString(org.telegram.messenger.R.string.Cancel), null).show()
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
            // stock-style bottom sheet: round video preview, caption field with counter, full-width Post button
            val sheet = org.telegram.ui.ActionBar.BottomSheet(act, true)
            val root = LinearLayout(act)
            root.orientation = LinearLayout.VERTICAL
            root.setPadding(dp(20), dp(16), dp(20), dp(16))
            val title = TextView(act)
            title.text = t("New reel", "ريل جديد")
            title.setTextColor(Theme.getColor(Theme.key_dialogTextBlack))
            title.setTextSize(android.util.TypedValue.COMPLEX_UNIT_DIP, 20f)
            title.setTypeface(AndroidUtilities.bold())
            root.addView(title, LinearLayout.LayoutParams(-1, -2).also { it.bottomMargin = dp(14) })
            val row = LinearLayout(act)
            row.orientation = LinearLayout.HORIZONTAL
            val prev = ImageView(act)
            prev.scaleType = ImageView.ScaleType.CENTER_CROP
            prev.setBackgroundColor(0xFF1B1B1B.toInt())
            prev.outlineProvider = object : android.view.ViewOutlineProvider() {
                override fun getOutline(v: View, o: android.graphics.Outline) { o.setRoundRect(0, 0, v.width, v.height, dp(10).toFloat()) }
            }
            prev.clipToOutline = true
            row.addView(prev, LinearLayout.LayoutParams(dp(84), dp(132)))
            Thread {
                try {
                    val mr = MediaMetadataRetriever()
                    mr.setDataSource(src.absolutePath)
                    val fr = mr.getFrameAtTime(0)
                    mr.release()
                    if (fr != null) AndroidUtilities.runOnUIThread { prev.setImageBitmap(fr) }
                } catch (_: Throwable) { }
            }.start()
            val col = LinearLayout(act)
            col.orientation = LinearLayout.VERTICAL
            val input = EditText(act)
            input.hint = t("Write a caption...", "اكتب وصفاً...")
            input.setHintTextColor(Theme.getColor(Theme.key_dialogTextGray2))
            input.setTextColor(Theme.getColor(Theme.key_dialogTextBlack))
            input.setTextSize(android.util.TypedValue.COMPLEX_UNIT_DIP, 17f)
            input.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            input.gravity = Gravity.TOP or Gravity.START
            input.background = null
            input.setPadding(dp(12), dp(4), dp(4), dp(4))
            input.filters = arrayOf(android.text.InputFilter.LengthFilter(2200))
            col.addView(input, LinearLayout.LayoutParams(-1, 0, 1f))
            val cnt = TextView(act)
            cnt.setTextColor(Theme.getColor(Theme.key_dialogTextGray2))
            cnt.setTextSize(android.util.TypedValue.COMPLEX_UNIT_DIP, 13f)
            cnt.gravity = Gravity.END
            cnt.setPadding(0, 0, dp(4), 0)
            cnt.text = "0/2200"
            input.addTextChangedListener(object : android.text.TextWatcher {
                override fun beforeTextChanged(a: CharSequence?, b: Int, c: Int, d: Int) {}
                override fun onTextChanged(a: CharSequence?, b: Int, c: Int, d: Int) { cnt.text = (a?.length ?: 0).toString() + "/2200" }
                override fun afterTextChanged(e: android.text.Editable?) {}
            })
            col.addView(cnt, LinearLayout.LayoutParams(-1, -2))
            row.addView(col, LinearLayout.LayoutParams(0, dp(132), 1f).also { it.marginStart = dp(8) })
            root.addView(row, LinearLayout.LayoutParams(-1, -2))
            val post = TextView(act)
            post.text = t("Post", "نشر")
            post.setTextColor(Color.WHITE)
            post.setTextSize(android.util.TypedValue.COMPLEX_UNIT_DIP, 16f)
            post.setTypeface(AndroidUtilities.bold())
            post.gravity = Gravity.CENTER
            val bg = GradientDrawable()
            bg.cornerRadius = dp(8).toFloat()
            bg.setColor(Theme.getColor(Theme.key_featuredStickers_addButton))
            post.background = bg
            post.setOnClickListener {
                pendingCaption = input.text.toString().trim()
                sheet.dismiss()
                publish(src, durMs)
            }
            root.addView(post, LinearLayout.LayoutParams(-1, dp(48)).also { it.topMargin = dp(16) })
            sheet.setCustomView(root)
            showDialog(sheet)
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
                } catch (e: Throwable) { PnMedia.noteFail("reel post " + e.javaClass.simpleName + " " + (e.message ?: "").take(120)); fail(t("Could not post the reel", "تعذر نشر الريل") + " (" + e.javaClass.simpleName + ")") }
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

        private inner class Cell(c: Context, res: Int) : LinearLayout(c) {
            val img = ImageView(c)
            val tv = TextView(c)
            init {
                orientation = VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                img.setImageResource(res)
                img.setPadding(dp(3), dp(3), dp(3), dp(3))
                addView(img, LayoutParams(dp(28), dp(28)))
                tv.setTextColor(Color.WHITE)
                tv.textSize = 11f
                tv.setTypeface(null, Typeface.BOLD)
                tv.setShadowLayer(dp(2).toFloat(), 0f, 0f, 0x99000000.toInt())
                tv.gravity = Gravity.CENTER
                addView(tv, LayoutParams(-2, -2))
                setPadding(0, dp(5), 0, dp(5))
            }
            fun set(res: Int, tint: Int, label: String?) {
                img.setImageResource(res)
                img.setColorFilter(tint)
                tv.text = label ?: ""
                tv.visibility = if (label == null) View.GONE else View.VISIBLE
            }
            fun pop() {
                img.animate().cancel()
                img.scaleX = 0.55f; img.scaleY = 0.55f
                img.animate().scaleX(1f).scaleY(1f).setDuration(320).setInterpolator(OvershootInterpolator(3.2f)).start()
            }
        }

        private inner class Page(c: Context) : FrameLayout(c) {
            var reel: Reel? = null
            val tex = TextureView(c)
            val bgBlur = ImageView(c)
            val posterSharp = ImageView(c)
            val status = TextView(c)
            private val bar = View(c)
            private val spinner = android.widget.ProgressBar(c)
            private val like = Cell(c, R.drawable.pn_ic_heart_outline)
            private val comment = Cell(c, R.drawable.pn_ic_comment)
            private val repost = Cell(c, R.drawable.pn_ic_repost)
            private val share = Cell(c, R.drawable.pn_ic_send)
            private val save = Cell(c, R.drawable.pn_ic_bookmark_outline)
            private val more = Cell(c, R.drawable.pn_ic_more)
            private val col = LinearLayout(c)
            private val info = LinearLayout(c)
            private val avatar: TextView
            private val ring = View(c)
            private val muteBtn = ImageView(c)
            private val name = TextView(c)
            private val follow = TextView(c)
            private val cap = TextView(c)
            private val bigHeart = ImageView(c)
            private val flashIcon = ImageView(c)
            private val scrim = View(c)
            private var surface: SurfaceTexture? = null
            private var waiting: ((SurfaceTexture) -> Unit)? = null
            private var capOpen = false
            private val gd = GestureDetector(c, object : GestureDetector.SimpleOnGestureListener() {
                override fun onDown(e: MotionEvent) = true
                override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                    togglePause(this@Page)
                    return true
                }
                override fun onDoubleTap(e: MotionEvent): Boolean {
                    val r = reel ?: return true
                    heartAt(e.x, e.y)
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
                bgBlur.scaleType = ImageView.ScaleType.CENTER_CROP
                posterSharp.scaleType = ImageView.ScaleType.FIT_CENTER
                addView(bgBlur, LayoutParams(-1, -1))
                addView(posterSharp, LayoutParams(-1, -1))
                addView(tex, LayoutParams(-1, -1))
                val sg = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(0x00000000, 0xCC000000.toInt()))
                scrim.background = sg
                addView(scrim, LayoutParams(-1, dp(340), Gravity.BOTTOM))
                status.setTextColor(Color.WHITE); status.gravity = Gravity.CENTER; status.visibility = View.GONE
                addView(status, LayoutParams(-1, -2, Gravity.CENTER))
                spinner.visibility = View.GONE
                spinner.indeterminateTintList = android.content.res.ColorStateList.valueOf(Color.WHITE)
                addView(spinner, LayoutParams(dp(36), dp(36), Gravity.CENTER))
                bar.setBackgroundColor(Color.WHITE)
                addView(bar, LayoutParams(0, dp(2), Gravity.BOTTOM or Gravity.START))
                col.orientation = LinearLayout.VERTICAL
                col.gravity = Gravity.CENTER_HORIZONTAL
                for (v in listOf(like, comment, share, save, more)) col.addView(v, LinearLayout.LayoutParams(dp(48), -2))
                addView(col, LayoutParams(-2, -2, Gravity.LEFT or Gravity.BOTTOM))
                info.orientation = LinearLayout.VERTICAL
                val row = LinearLayout(c)
                row.orientation = LinearLayout.HORIZONTAL
                row.gravity = Gravity.CENTER_VERTICAL
                // The app renders LTR everywhere (supportsRtl is off), so add in visual order:
                // a spacer eats the free space on the left; follow pill, name and avatar pack at the right edge.
                info.gravity = Gravity.RIGHT
                avatar = circleInitial(c, "?", 44)
                val box = FrameLayout(c)
                val rg = GradientDrawable(); rg.shape = GradientDrawable.OVAL; rg.setColor(0); rg.setStroke(dp(2), 0xFF2AABEE.toInt())
                ring.background = rg
                ring.visibility = View.INVISIBLE
                box.addView(ring, LayoutParams(dp(52), dp(52)))
                box.addView(avatar, LayoutParams(dp(44), dp(44), Gravity.CENTER))
                val spacer = View(c)
                row.addView(spacer, LinearLayout.LayoutParams(0, 1, 1f))
                row.addView(follow, LinearLayout.LayoutParams(-2, -2).also { it.marginEnd = dp(10) })
                row.addView(name, LinearLayout.LayoutParams(-2, -2).also { it.marginEnd = dp(10) })
                row.addView(box, LinearLayout.LayoutParams(dp(52), dp(52)))
                name.setTextColor(Color.WHITE); name.setTypeface(null, Typeface.BOLD); name.textSize = 16f; name.maxLines = 1; name.ellipsize = android.text.TextUtils.TruncateAt.END; name.maxWidth = AndroidUtilities.displaySize.x - dp(266)
                name.setShadowLayer(dp(2).toFloat(), 0f, 0f, 0x99000000.toInt())
                follow.setTextColor(Color.WHITE); follow.textSize = 13f; follow.setTypeface(null, Typeface.BOLD)
                follow.setPadding(dp(16), dp(6), dp(16), dp(6))
                cap.setTextColor(Color.WHITE); cap.textSize = 14f; cap.maxLines = 2; cap.gravity = Gravity.RIGHT; cap.textAlignment = View.TEXT_ALIGNMENT_VIEW_START; cap.layoutDirection = View.LAYOUT_DIRECTION_RTL
                cap.setShadowLayer(dp(2).toFloat(), 0f, 0f, 0x99000000.toInt())
                info.addView(row, LinearLayout.LayoutParams(-1, -2)); info.addView(cap, LinearLayout.LayoutParams(-2, -2).also { it.topMargin = dp(8) })
                addView(info, LayoutParams(-1, -2, Gravity.BOTTOM))
                bigHeart.setImageResource(R.drawable.pn_ic_heart_filled)
                bigHeart.visibility = View.GONE
                addView(bigHeart, LayoutParams(dp(110), dp(110)))
                flashIcon.visibility = View.GONE
                flashIcon.background = round(0x66000000, 40)
                flashIcon.setPadding(dp(15), dp(15), dp(15), dp(15))
                addView(flashIcon, LayoutParams(dp(64), dp(64), Gravity.CENTER))
                muteBtn.background = round(0x66000000, 40)
                muteBtn.setPadding(dp(8), dp(8), dp(8), dp(8))
                muteBtn.visibility = View.GONE
                addView(muteBtn, LayoutParams(dp(36), dp(36), Gravity.CENTER).also { it.bottomMargin = dp(96) })
                muteBtn.setOnClickListener { setMuted(!muted) }
                like.setOnClickListener { reel?.let { toggleLike(it, this) } }
                comment.setOnClickListener { reel?.let { comments(it, this) } }
                repost.setOnClickListener { reel?.let { toggleRepost(it, this) } }
                share.setOnClickListener { reel?.let { share(it) } }
                save.setOnClickListener { reel?.let { toggleSave(it, this) } }
                more.setOnClickListener { menu(reel) }
                follow.setOnClickListener { reel?.let { toggleFollow(it) } }
                val toProfile = View.OnClickListener { reel?.let { r -> if (r.authorId > 0) PnProfile.openUser(this@ReelsFragment, r.authorId, r.author) } }
                avatar.setOnClickListener(toProfile); name.setOnClickListener(toProfile)
                cap.setOnClickListener { capOpen = !capOpen; cap.maxLines = if (capOpen) 12 else 2 }
                setOnTouchListener { _, e -> gd.onTouchEvent(e); false }
                tex.setOnTouchListener { _, e -> gd.onTouchEvent(e); true }
            }

            private fun layoutInsets() {
                val inset = bottomInset()
                (col.layoutParams as LayoutParams).also { it.bottomMargin = inset + dp(44); it.leftMargin = dp(4) }
                (info.layoutParams as LayoutParams).also { it.bottomMargin = inset + dp(18); it.leftMargin = dp(76); it.rightMargin = dp(14) }
                (bar.layoutParams as LayoutParams).also { it.bottomMargin = inset }
                (scrim.layoutParams as LayoutParams).also { it.bottomMargin = 0 }
            }

            fun showMute(on: Boolean) { updateMuteIcon(); muteBtn.visibility = if (on) View.VISIBLE else View.GONE }
            fun updateMuteIcon() { muteBtn.setImageResource(if (muted) R.drawable.pn_ic_volume_off else R.drawable.pn_ic_volume_on) }

            fun showLoading(on: Boolean) { spinner.visibility = if (on) View.VISIBLE else View.GONE }

            fun flash(res: Int) {
                flashIcon.setImageResource(res)
                flashIcon.animate().cancel()
                flashIcon.visibility = View.VISIBLE
                flashIcon.alpha = 0f
                flashIcon.scaleX = 0.7f; flashIcon.scaleY = 0.7f
                flashIcon.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(120).withEndAction {
                    flashIcon.animate().alpha(0f).setStartDelay(260).setDuration(220).withEndAction { flashIcon.visibility = View.GONE; flashIcon.animate().setStartDelay(0) }.start()
                }.start()
            }

            private fun heartAt(x: Float, y: Float) {
                bigHeart.animate().cancel()
                bigHeart.visibility = View.VISIBLE
                bigHeart.translationX = x - dp(55)
                bigHeart.translationY = y - dp(55)
                bigHeart.rotation = (Math.random() * 30 - 15).toFloat()
                bigHeart.alpha = 1f
                bigHeart.scaleX = 0.2f; bigHeart.scaleY = 0.2f
                bigHeart.animate().scaleX(1f).scaleY(1f).setDuration(260).setInterpolator(OvershootInterpolator(2.6f)).withEndAction {
                    bigHeart.animate().alpha(0f).scaleX(1.25f).scaleY(1.25f).translationYBy(-dp(40).toFloat()).setStartDelay(220).setDuration(320).withEndAction { bigHeart.visibility = View.GONE; bigHeart.animate().setStartDelay(0) }.start()
                }.start()
            }

            fun popLike() = like.pop()
            fun popSave() = save.pop()
            fun popRepost() = repost.pop()

            fun whenSurface(f: (SurfaceTexture) -> Unit) { val s = surface; if (s != null) f(s) else waiting = f }

            fun setProgress(f: Float) {
                val w = (width * f).toInt()
                val lp = bar.layoutParams
                if (lp.width != w) { lp.width = w; bar.layoutParams = lp }
            }

            private fun bindPoster(r: Reel) {
                bgBlur.setImageDrawable(null); posterSharp.setImageDrawable(null); posterSharp.visibility = View.VISIBLE
                val tid = r.o.getAsJsonObject("media")?.get("thumb")?.takeIf { !it.isJsonNull }?.asString ?: ""
                if (tid.length != 32) return
                fun apply(pair: Pair<Bitmap, Bitmap>?) {
                    if (pair == null || reel !== r) return
                    posterSharp.setImageBitmap(pair.first)
                    bgBlur.setImageBitmap(pair.second)
                }
                if (posterCache.containsKey(tid)) { apply(posterCache[tid]); return }
                val token = sess.token ?: return
                Thread {
                    var pair: Pair<Bitmap, Bitmap>? = null
                    try {
                        var f: File? = null
                        PnCtx.with(sess) { f = PnMedia.cachedFile(token, tid) }
                        val ff = f
                        if (ff != null && ff.exists()) {
                            val o = android.graphics.BitmapFactory.Options(); o.inSampleSize = 1
                            val sharp = android.graphics.BitmapFactory.decodeFile(ff.absolutePath, o)
                            if (sharp != null) {
                                val bw = 24
                                val bh = (sharp.height * (bw / sharp.width.toFloat())).toInt().coerceAtLeast(2)
                                var small = Bitmap.createScaledBitmap(sharp, bw, bh, true)
                                // two blur passes by scaling up and down, then darken
                                small = Bitmap.createScaledBitmap(Bitmap.createScaledBitmap(small, 12, (bh / 2).coerceAtLeast(2), true), bw, bh, true)
                                val blur = Bitmap.createScaledBitmap(small, 96, (bh * 4).coerceAtLeast(8), true)
                                val cv = android.graphics.Canvas(blur)
                                cv.drawColor(0x88000000.toInt())
                                pair = sharp to blur
                            }
                        }
                    } catch (_: Throwable) {}
                    AndroidUtilities.runOnUIThread { posterCache[tid] = pair; apply(pair) }
                }.start()
            }

            private fun bindAvatar(r: Reel) {
                val uid = r.authorId
                if (uid <= 0) return
                fun apply(bm: Bitmap?) {
                    if (bm == null || reel?.authorId != uid) return
                    val d = android.graphics.drawable.BitmapDrawable(avatar.resources, bm)
                    avatar.background = d
                    avatar.text = ""
                }
                if (avatarCache.containsKey(uid)) { apply(avatarCache[uid]); return }
                call("avatar.get", mapOf("user" to uid)) { res ->
                    var bm: Bitmap? = null
                    try {
                        val b64 = if (PnClient.ok(res)) res.get("data")?.asString ?: "" else ""
                        if (b64.isNotEmpty()) {
                            val raw = android.util.Base64.decode(b64, android.util.Base64.NO_WRAP)
                            val src = android.graphics.BitmapFactory.decodeByteArray(raw, 0, raw.size)
                            if (src != null) {
                                val sz = dp(88)
                                val side = minOf(src.width, src.height)
                                val sq = Bitmap.createBitmap(src, (src.width - side) / 2, (src.height - side) / 2, side, side)
                                val scaled = Bitmap.createScaledBitmap(sq, sz, sz, true)
                                val out = Bitmap.createBitmap(sz, sz, Bitmap.Config.ARGB_8888)
                                val cv = android.graphics.Canvas(out)
                                val pt = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
                                cv.drawCircle(sz / 2f, sz / 2f, sz / 2f - dp(2), pt)
                                pt.xfermode = android.graphics.PorterDuffXfermode(android.graphics.PorterDuff.Mode.SRC_IN)
                                cv.drawBitmap(scaled, 0f, 0f, pt)
                                val ring = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
                                ring.style = android.graphics.Paint.Style.STROKE; ring.strokeWidth = dp(2).toFloat(); ring.color = Color.WHITE
                                cv.drawCircle(sz / 2f, sz / 2f, sz / 2f - dp(1), ring)
                                bm = out
                            }
                        }
                    } catch (_: Throwable) {}
                    ui.post { avatarCache[uid] = bm; apply(bm) }
                }
            }

            fun bind(r: Reel) {
                reel = r
                status.visibility = View.GONE
                alpha = 1f
                capOpen = false
                cap.maxLines = 2
                name.text = r.author
                (avatar.background as? GradientDrawable)?.let { g ->
                    val colors = intArrayOf(0xFFE1306C.toInt(), 0xFF833AB4.toInt(), 0xFFF77737.toInt(), 0xFF405DE6.toInt(), 0xFF2AA198.toInt(), 0xFFC13584.toInt())
                    g.setColor(colors[Math.abs(r.author.hashCode()) % colors.size])
                }
                avatar.text = r.author.trim().take(1).uppercase()
                avatar.setCompoundDrawables(null, null, null, null)
                bindAvatar(r)
                bindPoster(r)
                cap.text = r.caption
                cap.visibility = if (r.caption.isEmpty()) View.GONE else View.VISIBLE
                muteBtn.visibility = View.GONE
                layoutInsets()
                bindCounts()
                setProgress(0f)
            }

            fun bindCounts() {
                val r = reel ?: return
                val liked = r.bool("liked")
                like.set(if (liked) R.drawable.pn_ic_heart_filled else R.drawable.pn_ic_heart_outline, if (liked) 0xFFFF3040.toInt() else Color.WHITE, count(r.int("likes")))
                comment.set(R.drawable.pn_ic_comment, Color.WHITE, count(r.int("comments")))
                val rp = r.bool("reposted")
                repost.set(R.drawable.pn_ic_repost, if (rp) 0xFF4DA3FF.toInt() else Color.WHITE, count(r.int("reposts")))
                share.set(R.drawable.pn_ic_send, Color.WHITE, null)
                val sv = r.bool("saved")
                save.set(if (sv) R.drawable.pn_ic_bookmark_filled else R.drawable.pn_ic_bookmark_outline, if (sv) 0xFFFFD34D.toInt() else Color.WHITE, null)
                more.set(R.drawable.pn_ic_more, Color.WHITE, null)
                follow.visibility = if (r.bool("mine")) View.GONE else View.VISIBLE
                ring.visibility = if (PnStories.hasActive(r.authorId)) View.VISIBLE else View.INVISIBLE
                val fo = r.bool("following")
                follow.text = if (fo) t("Following", "تتابعه") else t("Follow", "متابعة")
                val g = GradientDrawable()
                g.cornerRadius = dp(18).toFloat()
                g.setStroke(dp(1), 0xCCFFFFFF.toInt())
                g.setColor(if (fo) 0x33000000 else 0x00000000)
                follow.setTextColor(Color.WHITE)
                follow.background = g
            }

            fun recycle() { reel = null; waiting = null }
        }
    }
}
