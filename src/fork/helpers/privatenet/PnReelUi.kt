package desu.inugram.helpers.privatenet

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.drawable.GradientDrawable
import android.util.LruCache
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.gson.JsonObject
import org.telegram.messenger.AndroidUtilities
import org.telegram.messenger.R
import org.telegram.ui.ActionBar.ActionBar
import org.telegram.ui.ActionBar.BaseFragment
import org.telegram.ui.ActionBar.Theme

private fun dp(v: Int) = AndroidUtilities.dp(v.toFloat())
private fun tr(en: String, a: String) = PnReels.t(en, a)
private fun col(k: Int) = Theme.getColor(k)
private fun JsonObject.str(k: String): String = get(k)?.takeIf { !it.isJsonNull }?.asString ?: ""
private fun JsonObject.lng(k: String): Long = get(k)?.takeIf { !it.isJsonNull }?.asLong ?: 0L

/** Small in-memory image helpers for the profile/notification screens: avatars (one request per user) and light reel thumbnails. */
object PnImg {
    private val avatars = LruCache<Long, Bitmap>(80)
    private val none = HashSet<Long>()
    private val waiting = HashMap<Long, MutableList<(Bitmap?) -> Unit>>()
    private val thumbs = LruCache<String, Bitmap>(60)

    fun avatar(uid: Long, cb: (Bitmap?) -> Unit) {
        if (uid == 0L) { cb(null); return }
        avatars.get(uid)?.let { cb(it); return }
        if (none.contains(uid)) { cb(null); return }
        val list = waiting[uid]
        if (list != null) { list.add(cb); return }
        waiting[uid] = mutableListOf(cb)
        try {
            PnVirtualAccount.ensureCtx()
            val sess = PnCtx.cur
            PnCtx.with(sess) {
                PnClient.requestWhenReady("avatar.get", if (uid < 0) mapOf("channel" to -uid) else mapOf("user" to uid)) { res ->
                    var bm: Bitmap? = null
                    try {
                        val b64 = if (PnClient.ok(res)) res.str("data") else ""
                        if (b64.isNotEmpty()) {
                            val raw = android.util.Base64.decode(b64, android.util.Base64.NO_WRAP)
                            val o = BitmapFactory.Options(); o.inSampleSize = 2
                            bm = BitmapFactory.decodeByteArray(raw, 0, raw.size, o)
                        }
                    } catch (_: Throwable) {}
                    AndroidUtilities.runOnUIThread {
                        if (bm != null) avatars.put(uid, bm) else none.add(uid)
                        waiting.remove(uid)?.forEach { it(bm) }
                    }
                }
            }
        } catch (_: Throwable) { waiting.remove(uid)?.forEach { it(null) } }
    }

    /** Reel thumbnail by thumbnail media id, decoded at about 1/4 size. */
    fun thumb(tid: String, cb: (Bitmap?) -> Unit) {
        if (tid.length != 32) { cb(null); return }
        thumbs.get(tid)?.let { cb(it); return }
        val sess = try { PnVirtualAccount.ensureCtx(); PnCtx.cur } catch (_: Throwable) { cb(null); return }
        val token = sess.token ?: run { cb(null); return }
        Thread {
            var bm: Bitmap? = null
            try {
                var f: java.io.File? = null
                PnCtx.with(sess) { f = PnMedia.cachedFile(token, tid) }
                val ff = f
                if (ff != null && ff.exists()) {
                    val o = BitmapFactory.Options(); o.inSampleSize = 4
                    bm = BitmapFactory.decodeFile(ff.absolutePath, o)
                }
            } catch (_: Throwable) {}
            AndroidUtilities.runOnUIThread { if (bm != null) thumbs.put(tid, bm!!); cb(bm) }
        }.start()
    }
}

/** Round avatar: the user's photo when available, else a coloured circle with the initial (stock look). */
class PnAvatarView(c: Context) : View(c) {
    private var bm: Bitmap? = null
    private var initial = "?"
    private var color = 0xFF549CDD.toInt()
    private var uid = 0L
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    private val tp = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rect = RectF()

    /** Channel or group avatar (cached under the negative id). */
    fun setChannel(chId: Long, name: String, photo: Long) {
        val o = JsonObject()
        o.addProperty("id", -chId)
        o.addProperty("photo", photo)
        set(o, name)
    }

    init { tp.color = Color.WHITE; tp.textAlign = Paint.Align.CENTER; tp.typeface = AndroidUtilities.bold() }

    fun set(user: JsonObject?, name: String) {
        val id = user?.lng("id") ?: 0L
        uid = id
        bm = null
        initial = name.trim().take(1).uppercase().ifEmpty { "?" }
        val colors = intArrayOf(0xFFE56555.toInt(), 0xFFF28C48.toInt(), 0xFF8E85EE.toInt(), 0xFF76C84D.toInt(), 0xFF5FBED5.toInt(), 0xFF549CDD.toInt(), 0xFFF2749A.toInt())
        color = colors[Math.abs((if (id != 0L) id.toString() else name).hashCode()) % colors.size]
        invalidate()
        val hasPhoto = user == null || !user.has("photo") || user.get("photo").let { !it.isJsonNull && it.asLong != 0L }
        if (id != 0L && hasPhoto) PnImg.avatar(id) { b -> if (uid == id && b != null) { bm = b; invalidate() } }
    }

    override fun onDraw(cv: Canvas) {
        val w = width.toFloat(); val h = height.toFloat()
        rect.set(0f, 0f, w, h)
        val b = bm
        if (b != null) {
            val sh = BitmapShader(b, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
            val m = android.graphics.Matrix()
            val s = Math.max(w / b.width, h / b.height)
            m.setScale(s, s); m.postTranslate((w - b.width * s) / 2, (h - b.height * s) / 2)
            sh.setLocalMatrix(m)
            p.shader = sh
            cv.drawCircle(w / 2, h / 2, w / 2, p)
            p.shader = null
        } else {
            p.color = color
            cv.drawCircle(w / 2, h / 2, w / 2, p)
            tp.textSize = w * 0.42f
            cv.drawText(initial, w / 2, h / 2 - (tp.descent() + tp.ascent()) / 2, tp)
        }
    }
}

/** Rounded reel thumbnail. */
class PnThumbView(c: Context, private val radius: Int) : View(c) {
    private var bm: Bitmap? = null
    private var tid = ""
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rect = RectF()
    private val bg = Paint(Paint.ANTI_ALIAS_FLAG)

    private var noPoster = false
    private val tri = android.graphics.Path()

    fun set(thumb: String) {
        tid = thumb; bm = null; noPoster = thumb.length != 32; invalidate()
        PnImg.thumb(thumb) { b -> if (tid == thumb) { if (b != null) { bm = b; noPoster = false } else noPoster = true; invalidate() } }
    }

    override fun onDraw(cv: Canvas) {
        val w = width.toFloat(); val h = height.toFloat()
        rect.set(0f, 0f, w, h)
        val r = radius.toFloat()
        val b = bm
        if (b == null) {
            // no stored poster (old reels): dark tile with a play mark instead of an empty box
            bg.color = if (noPoster) 0xFF2B2F36.toInt() else col(Theme.key_windowBackgroundGray)
            cv.drawRoundRect(rect, r, r, bg)
            if (noPoster) {
                val cx = w / 2; val cy = h / 2; val u = Math.min(w, h) * 0.18f
                tri.reset(); tri.moveTo(cx - u * 0.7f, cy - u); tri.lineTo(cx - u * 0.7f, cy + u); tri.lineTo(cx + u * 1.1f, cy); tri.close()
                bg.color = 0xCCFFFFFF.toInt()
                cv.drawPath(tri, bg)
            }
            return
        }
        val sh = BitmapShader(b, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
        val m = android.graphics.Matrix()
        val s = Math.max(w / b.width, h / b.height)
        m.setScale(s, s); m.postTranslate((w - b.width * s) / 2, (h - b.height * s) / 2)
        sh.setLocalMatrix(m)
        p.shader = sh
        cv.drawRoundRect(rect, r, r, p)
        p.shader = null
    }
}

private fun header(c: Context, fragment: BaseFragment, title: String) {
    fragment.actionBar.setBackButtonImage(R.drawable.ic_ab_back)
    fragment.actionBar.setAllowOverlayTitle(true)
    fragment.actionBar.setTitle(title)
    fragment.actionBar.setActionBarMenuOnItemClick(object : ActionBar.ActionBarMenuOnItemClick() {
        override fun onItemClick(id: Int) { if (id == -1) fragment.finishFragment() }
    })
}

private fun followPill(c: Context, following: Boolean): TextView {
    val tv = TextView(c)
    tv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14f)
    tv.setTypeface(AndroidUtilities.bold())
    tv.gravity = Gravity.CENTER
    tv.setPadding(dp(14), 0, dp(14), 0)
    stylePill(tv, following)
    return tv
}

private fun stylePill(tv: TextView, following: Boolean) {
    val g = GradientDrawable()
    g.cornerRadius = dp(16).toFloat()
    if (following) {
        g.setColor(col(Theme.key_windowBackgroundGray))
        tv.setTextColor(col(Theme.key_windowBackgroundWhiteBlackText))
        tv.text = tr("Following", "تتابعه")
    } else {
        g.setColor(col(Theme.key_featuredStickers_addButton))
        tv.setTextColor(col(Theme.key_featuredStickers_buttonText))
        tv.text = tr("Follow", "متابعة")
    }
    tv.background = g
}

/** Followers / following of one server account: stock-style rows (avatar, name, @username, follow button), 30 per page. */
class PnUserListFragment(private val sid: Long, private val followers: Boolean) : BaseFragment() {
    private val rows = ArrayList<JsonObject>()
    private var loading = false
    private var done = false
    private var empty: TextView? = null
    private var adapter: RecyclerView.Adapter<RecyclerView.ViewHolder>? = null

    override fun createView(context: Context): View {
        header(context, this, if (followers) tr("Followers", "المتابِعون") else tr("Following", "يتابع"))
        val root = FrameLayout(context)
        root.setBackgroundColor(col(Theme.key_windowBackgroundWhite))
        val rv = RecyclerView(context)
        rv.layoutManager = LinearLayoutManager(context)
        val ad = object : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
            override fun getItemCount() = rows.size
            override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
                val r = LinearLayout(context)
                r.orientation = LinearLayout.HORIZONTAL
                r.gravity = Gravity.CENTER_VERTICAL
                r.setPadding(dp(16), dp(8), dp(16), dp(8))
                r.layoutParams = RecyclerView.LayoutParams(-1, dp(64))
                r.addView(PnAvatarView(context), LinearLayout.LayoutParams(dp(46), dp(46)))
                val tx = LinearLayout(context); tx.orientation = LinearLayout.VERTICAL
                val n = TextView(context); n.setTextColor(col(Theme.key_windowBackgroundWhiteBlackText)); n.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 16f); n.setTypeface(AndroidUtilities.bold()); n.maxLines = 1; n.ellipsize = android.text.TextUtils.TruncateAt.END
                val u = TextView(context); u.setTextColor(col(Theme.key_windowBackgroundWhiteGrayText)); u.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14f); u.maxLines = 1
                tx.addView(n); tx.addView(u)
                r.addView(tx, LinearLayout.LayoutParams(0, -2, 1f).also { it.marginStart = dp(12); it.marginEnd = dp(8) })
                r.addView(followPill(context, false), LinearLayout.LayoutParams(-2, dp(32)))
                return object : RecyclerView.ViewHolder(r) {}
            }
            override fun onBindViewHolder(h: RecyclerView.ViewHolder, pos: Int) {
                val o = rows[pos]
                val r = h.itemView as LinearLayout
                val name = o.str("name").ifEmpty { "?" }
                (r.getChildAt(0) as PnAvatarView).set(o, name)
                val tx = r.getChildAt(1) as LinearLayout
                (tx.getChildAt(0) as TextView).text = name
                val un = o.str("username")
                val ut = tx.getChildAt(1) as TextView
                ut.text = if (un.isEmpty()) "" else "@$un"
                ut.visibility = if (un.isEmpty()) View.GONE else View.VISIBLE
                val pill = r.getChildAt(2) as TextView
                val isMe = o.get("me")?.asBoolean == true
                pill.visibility = if (isMe) View.GONE else View.VISIBLE
                stylePill(pill, o.get("following")?.asBoolean == true)
                pill.setOnClickListener {
                    val on = o.get("following")?.asBoolean != true
                    o.addProperty("following", on)
                    stylePill(pill, on)
                    val sess = PnCtx.cur
                    PnCtx.with(sess) { PnClient.requestWhenReady("reel.follow", mapOf("user_id" to o.lng("id"), "on" to on)) { } }
                    PnProfile.invalidate()
                }
                r.setOnClickListener { PnProfile.openUser(this@PnUserListFragment, o.lng("id"), name, o.str("username")) }
                r.setBackgroundResource(android.R.drawable.list_selector_background)
            }
        }
        adapter = ad
        rv.adapter = ad
        rv.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(v: RecyclerView, dx: Int, dy: Int) {
                val lm = v.layoutManager as LinearLayoutManager
                if (lm.findLastVisibleItemPosition() >= rows.size - 5) loadMore()
            }
        })
        root.addView(rv, FrameLayout.LayoutParams(-1, -1))
        val e = TextView(context)
        e.setTextColor(col(Theme.key_windowBackgroundWhiteGrayText)); e.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15f)
        e.text = tr("No accounts yet", "لا توجد حسابات بعد")
        e.visibility = View.GONE
        root.addView(e, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER))
        empty = e
        fragmentView = root
        loadMore()
        return root
    }

    private fun loadMore() {
        if (loading || done) return
        loading = true
        val before = if (rows.isEmpty()) 0L else rows.last().lng("ts")
        PnVirtualAccount.ensureCtx()
        val sess = PnCtx.cur
        val p = HashMap<String, Any?>()
        p["user_id"] = sid; p["limit"] = 30
        if (before > 0) p["before"] = before
        PnCtx.with(sess) {
            PnClient.requestWhenReady(if (followers) "reel.followers" else "reel.following", p) { res ->
                AndroidUtilities.runOnUIThread {
                    loading = false
                    if (!PnClient.ok(res)) return@runOnUIThread
                    val arr = res.getAsJsonArray("users")
                    val start = rows.size
                    arr?.forEach { rows.add(it.asJsonObject) }
                    if (arr == null || arr.size() < 30) done = true
                    adapter?.notifyItemRangeInserted(start, rows.size - start)
                    empty?.visibility = if (rows.isEmpty()) View.VISIBLE else View.GONE
                }
            }
        }
    }
}

/** 3-column grid of one account's reel thumbnails (18 per page, thumbnails lazy). A tap opens the player at that reel. */
class PnReelGridFragment(private val sid: Long, private val title: String) : BaseFragment(), PnPosts.Card.Host {
    private var postList: PnPosts.PostList? = null
    override fun fragment(): BaseFragment? = this
    override fun onRemoved(id: Long) { postList?.remove(id) }
    override fun openComments(post: JsonObject, onCount: (Int) -> Unit) = PnPosts.showComments(this, postList?.sess ?: PnCtx.cur, post, onCount)
    private val items = ArrayList<JsonObject>()
    private var loading = false
    private var done = false
    private var empty: TextView? = null
    private var adapter: RecyclerView.Adapter<RecyclerView.ViewHolder>? = null

    override fun createView(context: Context): View {
        header(context, this, title)
        val root = FrameLayout(context)
        root.setBackgroundColor(col(Theme.key_windowBackgroundWhite))
        val rv = RecyclerView(context)
        val lm = GridLayoutManager(context, 3)
        rv.layoutManager = lm
        val gap = dp(1)
        rv.addItemDecoration(object : RecyclerView.ItemDecoration() {
            override fun getItemOffsets(out: android.graphics.Rect, v: View, parent: RecyclerView, s: RecyclerView.State) { out.set(gap / 2, gap / 2, gap / 2, gap / 2) }
        })
        val ad = object : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
            override fun getItemCount() = items.size
            override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
                val side = (parent.width.coerceAtLeast(context.resources.displayMetrics.widthPixels)) / 3
                val f = FrameLayout(context)
                f.layoutParams = RecyclerView.LayoutParams(-1, side * 16 / 12)
                f.addView(PnThumbView(context, 0), FrameLayout.LayoutParams(-1, -1))
                val d = TextView(context)
                d.setTextColor(Color.WHITE); d.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12f); d.setTypeface(AndroidUtilities.bold())
                d.setShadowLayer(dp(2).toFloat(), 0f, 0f, 0xAA000000.toInt())
                d.setPadding(dp(6), 0, dp(6), dp(5))
                f.addView(d, FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.START))
                return object : RecyclerView.ViewHolder(f) {}
            }
            override fun onBindViewHolder(h: RecyclerView.ViewHolder, pos: Int) {
                val o = items[pos]
                val f = h.itemView as FrameLayout
                (f.getChildAt(0) as PnThumbView).set(o.str("thumb"))
                val dur = o.lng("duration")
                val tv = f.getChildAt(1) as TextView
                tv.text = if (dur > 0) "\u25B6 " + (dur / 60).toString() + ":" + (dur % 60).toString().padStart(2, '0') else "\u25B6"
                f.setOnClickListener { presentFragment(PnReels.ReelsFragment(o.lng("id").toInt(), false, sid)) }
            }
        }
        adapter = ad
        rv.adapter = ad
        rv.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(v: RecyclerView, dx: Int, dy: Int) {
                if (lm.findLastVisibleItemPosition() >= items.size - 6) loadMore()
            }
        })
        val barH = dp(44)
        root.addView(rv, FrameLayout.LayoutParams(-1, -1).also { it.topMargin = barH })
        val bar = LinearLayout(context)
        bar.orientation = LinearLayout.HORIZONTAL
        bar.layoutDirection = View.LAYOUT_DIRECTION_LTR
        bar.setBackgroundColor(col(Theme.key_windowBackgroundWhite))
        val tabR = TextView(context); val tabP = TextView(context)
        for ((i, t) in listOf(tabR, tabP).withIndex()) {
            t.text = if (i == 0) tr("Reels", "ريلز") else tr("Posts", "المنشورات")
            t.gravity = Gravity.CENTER
            t.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15f)
            t.setTypeface(AndroidUtilities.bold())
            bar.addView(t, LinearLayout.LayoutParams(0, -1, 1f))
        }
        val postsHolder = FrameLayout(context)
        postsHolder.visibility = View.GONE
        postsHolder.setBackgroundColor(col(Theme.key_windowBackgroundWhite))
        fun select(posts: Boolean) {
            tabR.setTextColor(col(if (!posts) Theme.key_windowBackgroundWhiteBlueHeader else Theme.key_windowBackgroundWhiteGrayText))
            tabP.setTextColor(col(if (posts) Theme.key_windowBackgroundWhiteBlueHeader else Theme.key_windowBackgroundWhiteGrayText))
            rv.visibility = if (posts) View.GONE else View.VISIBLE
            postsHolder.visibility = if (posts) View.VISIBLE else View.GONE
            if (posts) {
                if (postList == null) {
                    PnVirtualAccount.ensureCtx()
                    val l = PnPosts.PostList(context, this, "user", sid, dp(24))
                    postList = l
                    postsHolder.addView(l.root, FrameLayout.LayoutParams(-1, -1))
                }
                postList?.ensureLoaded()
            }
        }
        tabR.setOnClickListener { select(false) }
        tabP.setOnClickListener { select(true) }
        select(false)
        root.addView(postsHolder, FrameLayout.LayoutParams(-1, -1).also { it.topMargin = barH })
        root.addView(bar, FrameLayout.LayoutParams(-1, barH))
        val e = TextView(context)
        e.setTextColor(col(Theme.key_windowBackgroundWhiteGrayText)); e.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15f)
        e.text = tr("No reels yet", "لا توجد ريلز بعد")
        e.visibility = View.GONE
        root.addView(e, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER))
        empty = e
        fragmentView = root
        loadMore()
        return root
    }

    private fun loadMore() {
        if (loading || done) return
        loading = true
        PnVirtualAccount.ensureCtx()
        val sess = PnCtx.cur
        val p = HashMap<String, Any?>()
        p["user_id"] = sid; p["grid"] = true; p["limit"] = 18
        if (items.isNotEmpty()) p["before_id"] = items.last().lng("id")
        PnCtx.with(sess) {
            PnClient.requestWhenReady("reel.user", p) { res ->
                AndroidUtilities.runOnUIThread {
                    loading = false
                    if (!PnClient.ok(res)) return@runOnUIThread
                    val arr = res.getAsJsonArray("items")
                    val start = items.size
                    arr?.forEach { items.add(it.asJsonObject) }
                    if (res.get("has_more")?.asBoolean != true) done = true
                    adapter?.notifyItemRangeInserted(start, items.size - start)
                    empty?.visibility = if (items.isEmpty()) View.VISIBLE else View.GONE
                }
            }
        }
    }
}
