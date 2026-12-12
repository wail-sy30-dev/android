package desu.inugram.helpers.privatenet

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.util.LruCache
import android.util.TypedValue
import android.view.GestureDetector
import android.view.Gravity
import android.view.ScaleGestureDetector
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.google.gson.JsonArray
import org.telegram.tgnet.TLRPC
import com.google.gson.JsonObject
import desu.inugram.helpers.dialogs.MainTabsHelper
import org.telegram.messenger.AndroidUtilities
import org.telegram.messenger.R
import org.telegram.ui.ActionBar.AlertDialog
import org.telegram.ui.ActionBar.BaseFragment
import org.telegram.ui.ActionBar.BottomSheet
import org.telegram.ui.ActionBar.Theme
import java.io.File

private fun JsonObject.str(k: String): String = get(k)?.takeIf { !it.isJsonNull }?.asString ?: ""
private fun JsonObject.lng(k: String): Long = get(k)?.takeIf { !it.isJsonNull }?.asLong ?: 0L
private fun JsonObject.obj(k: String): JsonObject? = get(k)?.takeIf { it.isJsonObject }?.asJsonObject
private fun JsonObject.arr(k: String): com.google.gson.JsonArray? = get(k)?.takeIf { it.isJsonArray }?.asJsonArray
private fun JsonObject.bool(k: String): Boolean = get(k)?.takeIf { !it.isJsonNull }?.asBoolean ?: false

/**
 * Posts: short text (up to 500 characters) with an optional single image, over the server post.* API.
 * Two lists in the bottom tab: followed accounts (left) and public (right), both newest first, with pull to refresh.
 * Sync is counter driven: the server keeps one change counter, the open screen asks for it about once a minute
 * and reloads the list only when it moved (a deleted, hidden or banned post vanishes for everyone).
 */
object PnPosts {
    const val REQ_PICK_IMAGE = 7742
    const val MAX_CHARS = 500
    internal fun t(en: String, a: String) = PnReels.t(en, a)
    fun title() = t("Posts", "المنشورات")

    /** full53: scan the gallery in the background when the posts tab opens, so the attach sheet shows recent photos at once (the first scan of a big gallery took seconds). */
    @JvmStatic
    fun preloadGallery() {
        try {
            val ctx = org.telegram.messenger.ApplicationLoader.applicationContext
            val perm = if (android.os.Build.VERSION.SDK_INT >= 33) android.Manifest.permission.READ_MEDIA_IMAGES else android.Manifest.permission.READ_EXTERNAL_STORAGE
            if (ctx.checkSelfPermission(perm) != android.content.pm.PackageManager.PERMISSION_GRANTED) return
            if (org.telegram.messenger.MediaController.allMediaAlbumEntry == null) org.telegram.messenger.MediaController.loadGalleryPhotosAlbums(0)
        } catch (_: Throwable) { }
    }

    @JvmStatic
    fun createTab(): BaseFragment {
        PnVirtualAccount.ensureCtx()
        preloadGallery()
        return PostsFragment()
    }

    fun openUser(from: BaseFragment, sid: Long, name: String) {
        PnVirtualAccount.ensureCtx()
        from.presentFragment(UserPostsFragment(sid, name))
    }

    internal fun dp(v: Int) = AndroidUtilities.dp(v.toFloat())
    internal fun col(k: Int) = Theme.getColor(k)

    internal fun toast(act: Context?, s: String) = AndroidUtilities.runOnUIThread {
        try { Toast.makeText(act ?: org.telegram.messenger.ApplicationLoader.applicationContext, s, Toast.LENGTH_SHORT).show() } catch (_: Throwable) { }
    }

    internal fun call(sess: PnSession, op: String, p: Map<String, Any?> = emptyMap(), cb: (JsonObject) -> Unit = {}) {
        PnCtx.with(sess) {
            PnClient.requestWhenReady(op, p) { res -> AndroidUtilities.runOnUIThread { cb(res) } }
        }
    }

    private val images = LruCache<String, Bitmap>(24)

    /** Full post image by media id, decoded to at most about 1080 px wide. */
    internal fun loadImage(sess: PnSession, mediaId: String, cb: (Bitmap?) -> Unit) {
        images.get(mediaId)?.let { cb(it); return }
        val token = sess.token ?: run { cb(null); return }
        Thread {
            var bm: Bitmap? = null
            try {
                var f: File? = null
                PnCtx.with(sess) { f = PnMedia.cachedFile(token, mediaId) }
                val ff = f
                if (ff != null && ff.exists()) {
                    val o = BitmapFactory.Options()
                    o.inJustDecodeBounds = true
                    BitmapFactory.decodeFile(ff.absolutePath, o)
                    var s = 1
                    while (o.outWidth / (s * 2) >= 1080) s *= 2
                    val o2 = BitmapFactory.Options()
                    o2.inSampleSize = s
                    bm = BitmapFactory.decodeFile(ff.absolutePath, o2)
                }
            } catch (_: Throwable) { }
            AndroidUtilities.runOnUIThread { if (bm != null) images.put(mediaId, bm!!); cb(bm) }
        }.start()
    }

    internal fun name(u: JsonObject?): String {
        val n = u?.get("name")?.takeIf { !it.isJsonNull }?.asString ?: ""
        return if (n.isEmpty()) t("Deleted account", "حساب محذوف") else n
    }

    // ---------------------------------------------------------------- one post card

    class Card(val ctx: Context, val host: Host, val sess: PnSession) {
        interface Host {
            fun fragment(): BaseFragment?
            fun onRemoved(id: Long)
            fun openComments(post: JsonObject, onCount: (Int) -> Unit)
        }

        fun build(post: JsonObject): View {
            val root = LinearLayout(ctx)
            root.orientation = LinearLayout.VERTICAL
            root.setBackgroundColor(col(Theme.key_windowBackgroundWhite))
            val body = LinearLayout(ctx)
            body.orientation = LinearLayout.VERTICAL
            body.setPadding(dp(14), dp(12), dp(14), dp(4))
            val user = post.obj("user")
            val sid = user?.get("id")?.takeIf { !it.isJsonNull }?.asLong ?: 0L
            val nm = name(user)

            val head = LinearLayout(ctx)
            head.orientation = LinearLayout.HORIZONTAL
            head.gravity = Gravity.CENTER_VERTICAL
            val av = PnAvatarView(ctx)
            av.set(user, nm)
            head.addView(av, LinearLayout.LayoutParams(dp(42), dp(42)))
            val names = LinearLayout(ctx)
            names.orientation = LinearLayout.VERTICAL
            val l1 = TextView(ctx)
            l1.setTextColor(col(Theme.key_windowBackgroundWhiteBlackText))
            l1.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 16f)
            l1.setTypeface(AndroidUtilities.bold())
            l1.maxLines = 1
            l1.ellipsize = android.text.TextUtils.TruncateAt.END
            l1.text = nm
            val un = user?.get("username")?.takeIf { !it.isJsonNull }?.asString ?: ""
            val l2 = TextView(ctx)
            l2.setTextColor(col(Theme.key_windowBackgroundWhiteGrayText))
            l2.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13f)
            l2.maxLines = 1
            l2.text = (if (un.isEmpty()) "" else "@$un  \u00B7  ") + PnReels.ago(post.lng("ts"))
            names.addView(l1)
            names.addView(l2)
            head.addView(names, LinearLayout.LayoutParams(0, -2, 1f).also { it.marginStart = dp(10); it.marginEnd = dp(8) })
            val more = ImageView(ctx)
            more.setImageResource(R.drawable.pn_ic_more)
            more.setColorFilter(col(Theme.key_windowBackgroundWhiteGrayText))
            more.setPadding(dp(8), dp(8), dp(8), dp(8))
            more.setOnClickListener { menu(post) }
            head.addView(more, LinearLayout.LayoutParams(dp(40), dp(40)))
            if (sid > 0) {
                val open = View.OnClickListener { host.fragment()?.let { f -> PnProfile.openUser(f, sid, nm, un) } }
                av.setOnClickListener(open)
                names.setOnClickListener(open)
            }
            body.addView(head, LinearLayout.LayoutParams(-1, -2))

            val text = post.str("text")
            if (text.isNotEmpty()) {
                val tv = TextView(ctx)
                tv.setTextColor(col(Theme.key_windowBackgroundWhiteBlackText))
                tv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 16f)
                tv.text = text
                tv.textDirection = View.TEXT_DIRECTION_FIRST_STRONG
                tv.textAlignment = View.TEXT_ALIGNMENT_VIEW_START
                tv.setLineSpacing(0f, 1.1f)
                tv.setTextIsSelectable(false)
                body.addView(tv, LinearLayout.LayoutParams(-1, -2).also { it.topMargin = dp(10) })
            }
            // full54: media_list for multi-image posts, media (first image) as the fallback for old posts
            val mlist = ArrayList<JsonObject>()
            post.arr("media_list")?.forEach { if (it.isJsonObject) mlist.add(it.asJsonObject) }
            if (mlist.isEmpty()) post.obj("media")?.let { mlist.add(it) }
            val mids = mlist.map { it.get("id")?.takeIf { x -> !x.isJsonNull }?.asString ?: "" }.filter { it.isNotEmpty() }
            if (mids.size == 1) {
                val media = mlist[0]
                val mid = mids[0]
                val mw = (media.get("w")?.takeIf { !it.isJsonNull }?.asInt ?: 0).coerceAtLeast(1)
                val mh = (media.get("h")?.takeIf { !it.isJsonNull }?.asInt ?: 0).coerceAtLeast(1)
                val iv = ImageView(ctx)
                iv.scaleType = ImageView.ScaleType.CENTER_CROP
                iv.setBackgroundColor(col(Theme.key_windowBackgroundGray))
                iv.outlineProvider = object : android.view.ViewOutlineProvider() {
                    override fun getOutline(v: View, o: android.graphics.Outline) { o.setRoundRect(0, 0, v.width, v.height, dp(10).toFloat()) }
                }
                iv.clipToOutline = true
                val sw = ctx.resources.displayMetrics.widthPixels - dp(28)
                val hh = (sw.toLong() * mh / mw).toInt().coerceIn(dp(120), dp(420))
                body.addView(iv, LinearLayout.LayoutParams(-1, hh).also { it.topMargin = dp(10) })
                loadImage(sess, mid) { b -> if (b != null) iv.setImageBitmap(b) }
                iv.setOnClickListener { viewImages(mids, 0) }
            } else if (mids.size > 1) {
                // full54: swipe gallery inside the card with a position badge, tap opens the viewer at that image
                val sw = ctx.resources.displayMetrics.widthPixels - dp(28)
                val hh = dp(320)
                val wrap = FrameLayout(ctx)
                val gal = object : HorizontalScrollView(ctx) {
                    private var pw = 0
                    var badge: TextView? = null
                    init { isHorizontalScrollBarEnabled = false; overScrollMode = View.OVER_SCROLL_NEVER }
                    override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) {
                        super.onSizeChanged(w, h, ow, oh)
                        pw = w
                        val r = getChildAt(0) as? LinearLayout ?: return
                        for (i in 0 until r.childCount) r.getChildAt(i).layoutParams = LinearLayout.LayoutParams(w, h)
                    }
                    override fun onScrollChanged(l: Int, t: Int, ol: Int, ot: Int) {
                        super.onScrollChanged(l, t, ol, ot)
                        if (pw > 0) badge?.text = "${(l + pw / 2) / pw + 1}/${mids.size}"
                    }
                    override fun onTouchEvent(ev: MotionEvent): Boolean {
                        if ((ev.actionMasked == MotionEvent.ACTION_UP || ev.actionMasked == MotionEvent.ACTION_CANCEL) && pw > 0) {
                            val p = ((scrollX + pw / 2) / pw).coerceIn(0, mids.size - 1)
                            post { smoothScrollTo(p * pw, 0) }
                        }
                        return super.onTouchEvent(ev)
                    }
                }
                val row = LinearLayout(ctx)
                row.orientation = LinearLayout.HORIZONTAL
                gal.addView(row, FrameLayout.LayoutParams(-2, -1))
                for (i in mids.indices) {
                    val iv = ImageView(ctx)
                    iv.scaleType = ImageView.ScaleType.CENTER_CROP
                    iv.setBackgroundColor(col(Theme.key_windowBackgroundGray))
                    loadImage(sess, mids[i]) { b -> if (b != null) iv.setImageBitmap(b) }
                    iv.setOnClickListener { viewImages(mids, i) }
                    row.addView(iv)
                }
                wrap.addView(gal, FrameLayout.LayoutParams(-1, -1))
                val badge = TextView(ctx)
                badge.setTextColor(Color.WHITE)
                badge.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12f)
                val bg = GradientDrawable()
                bg.cornerRadius = dp(10).toFloat()
                bg.setColor(0x99000000.toInt())
                badge.background = bg
                badge.setPadding(dp(8), dp(3), dp(8), dp(3))
                badge.text = "1/${mids.size}"
                gal.badge = badge
                wrap.addView(badge, FrameLayout.LayoutParams(-2, -2, Gravity.END or Gravity.BOTTOM).also { it.rightMargin = dp(10); it.bottomMargin = dp(10) })
                wrap.outlineProvider = object : android.view.ViewOutlineProvider() {
                    override fun getOutline(v: View, o: android.graphics.Outline) { o.setRoundRect(0, 0, v.width, v.height, dp(10).toFloat()) }
                }
                wrap.clipToOutline = true
                body.addView(wrap, LinearLayout.LayoutParams(-1, hh).also { it.topMargin = dp(10) })
            }

            val actions = LinearLayout(ctx)
            actions.orientation = LinearLayout.HORIZONTAL
            actions.gravity = Gravity.CENTER_VERTICAL
            val like = actionItem(if (post.bool("liked")) R.drawable.pn_ic_heart_filled else R.drawable.pn_ic_heart_outline, post.lng("likes").toInt(), if (post.bool("liked")) 0xFFE53935.toInt() else col(Theme.key_windowBackgroundWhiteGrayText))
            val comment = actionItem(R.drawable.pn_ic_comment, post.lng("comments").toInt(), col(Theme.key_windowBackgroundWhiteGrayText))
            val share = actionItem(R.drawable.msg_share, -1, col(Theme.key_windowBackgroundWhiteGrayText))
            actions.addView(like.first)
            actions.addView(comment.first)
            actions.addView(share.first)
            like.first.setOnClickListener {
                val was = post.bool("liked")
                val n = post.lng("likes").toInt()
                post.addProperty("liked", !was)
                post.addProperty("likes", (if (was) n - 1 else n + 1).coerceAtLeast(0))
                setAction(like, post.bool("liked"), post.lng("likes").toInt())
                call(sess, "post.like", mapOf("post_id" to post.lng("id"), "on" to !was)) { res ->
                    if (PnClient.ok(res)) {
                        val p = res.obj("post")
                        if (p != null) {
                            post.addProperty("liked", p.bool("liked"))
                            post.addProperty("likes", p.lng("likes"))
                            setAction(like, post.bool("liked"), post.lng("likes").toInt())
                        }
                    } else {
                        post.addProperty("liked", was)
                        post.addProperty("likes", n)
                        setAction(like, was, n)
                        if (PnClient.errorCode(res) == "post_not_found") host.onRemoved(post.lng("id"))
                    }
                }
            }
            comment.first.setOnClickListener {
                host.openComments(post) { c ->
                    post.addProperty("comments", c)
                    (comment.second).text = if (c > 0) PnReels.count(c) else ""
                }
            }
            share.first.setOnClickListener { sharePost(post) }
            body.addView(actions, LinearLayout.LayoutParams(-1, dp(44)).also { it.topMargin = dp(4) })
            root.addView(body, LinearLayout.LayoutParams(-1, -2))
            val div = View(ctx)
            div.setBackgroundColor(col(Theme.key_windowBackgroundGray))
            root.addView(div, LinearLayout.LayoutParams(-1, dp(8)))
            return root
        }

        private fun actionItem(icon: Int, count: Int, tint: Int): Pair<LinearLayout, TextView> {
            val l = LinearLayout(ctx)
            l.orientation = LinearLayout.HORIZONTAL
            l.gravity = Gravity.CENTER_VERTICAL
            l.setPadding(0, 0, dp(18), 0)
            val i = ImageView(ctx)
            i.setImageResource(icon)
            i.setColorFilter(tint)
            i.tag = "icon"
            l.addView(i, LinearLayout.LayoutParams(dp(24), dp(24)))
            val c = TextView(ctx)
            c.setTextColor(col(Theme.key_windowBackgroundWhiteGrayText))
            c.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14f)
            c.text = if (count > 0) PnReels.count(count) else ""
            l.addView(c, LinearLayout.LayoutParams(-2, -2).also { it.marginStart = dp(6) })
            return Pair(l, c)
        }

        private fun setAction(a: Pair<LinearLayout, TextView>, liked: Boolean, count: Int) {
            val i = a.first.findViewWithTag<ImageView>("icon") ?: return
            i.setImageResource(if (liked) R.drawable.pn_ic_heart_filled else R.drawable.pn_ic_heart_outline)
            i.setColorFilter(if (liked) 0xFFE53935.toInt() else col(Theme.key_windowBackgroundWhiteGrayText))
            a.second.text = if (count > 0) PnReels.count(count) else ""
        }

        private fun sharePost(post: JsonObject) {
            val f = host.fragment() ?: return
            val act = f.parentActivity ?: return
            val l = postLink(post.lng("id"))
            try {
                // the stock in-app chat picker (same as sharing a reel), then the post link is sent from the private-network account
                val slot = sess.slot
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
                    toast(act, t("Sent", "تم الإرسال"))
                    true
                }
                f.presentFragment(picker)
            } catch (_: Throwable) {
                try {
                    val i = Intent(Intent.ACTION_SEND)
                    i.type = "text/plain"
                    i.putExtra(Intent.EXTRA_TEXT, l)
                    act.startActivity(Intent.createChooser(i, t("Share", "مشاركة")))
                } catch (_: Throwable) { }
            }
        }

        private fun viewImages(mids: List<String>, index: Int) {
            val act = host.fragment()?.parentActivity ?: return
            Viewer(act, sess, mids, index).show()
        }

        private fun menu(post: JsonObject) {
            val f = host.fragment() ?: return
            val act = f.parentActivity ?: return
            val mine = post.bool("mine")
            val labels = ArrayList<CharSequence>()
            val acts = ArrayList<() -> Unit>()
            if (post.str("text").isNotEmpty()) {
                labels.add(t("Copy text", "نسخ النص"))
                acts.add {
                    try {
                        val cm = act.getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                        cm.setPrimaryClip(android.content.ClipData.newPlainText("post", post.str("text")))
                        toast(act, t("Copied", "تم النسخ"))
                    } catch (_: Throwable) { }
                }
            }
            if (mine) {
                labels.add(t("Delete", "حذف"))
                acts.add { confirm(f, t("Delete this post?", "حذف هذا المنشور؟"), t("Delete", "حذف")) { delete(post) } }
            } else {
                labels.add(t("Report", "إبلاغ"))
                acts.add { confirm(f, t("Report this post?", "الإبلاغ عن هذا المنشور؟"), t("Report", "إبلاغ")) { report(post) } }
            }
            val b = AlertDialog.Builder(act)
            b.setItems(labels.toTypedArray()) { _, i -> acts[i]() }
            f.showDialog(b.create())
        }

        private fun confirm(f: BaseFragment, msg: String, ok: String, run: () -> Unit) {
            val act = f.parentActivity ?: return
            val b = AlertDialog.Builder(act)
            b.setMessage(msg)
            b.setPositiveButton(ok) { _, _ -> run() }
            b.setNegativeButton(t("Cancel", "إلغاء"), null)
            f.showDialog(b.create())
        }

        private fun delete(post: JsonObject) {
            call(sess, "post.delete", mapOf("post_id" to post.lng("id"))) { res ->
                if (PnClient.ok(res) || PnClient.errorCode(res) == "post_not_found") host.onRemoved(post.lng("id"))
                else toast(host.fragment()?.parentActivity, t("Could not delete", "تعذر الحذف"))
            }
        }

        private fun report(post: JsonObject) {
            call(sess, "post.report", mapOf("post_id" to post.lng("id"))) { res ->
                toast(host.fragment()?.parentActivity, if (PnClient.ok(res)) t("Reported, thank you", "تم الإبلاغ، شكرًا") else t("Could not send the report", "تعذر إرسال البلاغ"))
            }
        }
    }

    // ---------------------------------------------------------------- pull to refresh scroll

    internal class PullScroll(c: Context, private val onPull: () -> Unit) : ScrollView(c) {
        private var startY = 0f
        private var pulling = false
        private val hint = TextView(c)

        init {
            hint.setTextColor(col(Theme.key_windowBackgroundWhiteGrayText))
            hint.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13f)
            hint.gravity = Gravity.CENTER
            hint.visibility = View.GONE
        }

        fun hintView(): TextView = hint

        override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
            if (ev.actionMasked == MotionEvent.ACTION_DOWN) { startY = ev.rawY; pulling = false }
            return super.dispatchTouchEvent(ev)
        }

        override fun onTouchEvent(ev: MotionEvent): Boolean {
            when (ev.actionMasked) {
                MotionEvent.ACTION_MOVE -> {
                    val dy = ev.rawY - startY
                    if (scrollY == 0 && dy > dp(12)) {
                        pulling = true
                        val shown = (dy * 0.4f).coerceAtMost(dp(80).toFloat())
                        getChildAt(0)?.translationY = shown
                        hint.visibility = View.VISIBLE
                        hint.text = if (dy > dp(150)) t("Release to refresh", "اترك للتحديث") else t("Pull to refresh", "اسحب للتحديث")
                        return true
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (pulling) {
                        val go = ev.rawY - startY > dp(150) && ev.actionMasked == MotionEvent.ACTION_UP
                        getChildAt(0)?.animate()?.translationY(0f)?.setDuration(150)?.start()
                        hint.visibility = View.GONE
                        pulling = false
                        if (go) onPull()
                        return true
                    }
                }
            }
            return super.onTouchEvent(ev)
        }
    }

    // ---------------------------------------------------------------- a list of posts (one scope)

    internal class PostList(val ctx: Context, val owner: Card.Host, private val scope: String, private val userId: Long, private val bottomPad: Int) {
        val root = FrameLayout(ctx)
        private val lin = LinearLayout(ctx)
        private val scroll: PullScroll
        private val empty = TextView(ctx)
        private val footer = TextView(ctx)
        private val items = ArrayList<JsonObject>()
        private var more = false
        private var loading = false
        private var loaded = false
        private var failed = false
        var seq = -1L
        var sess: PnSession = PnCtx.cur
        private var gen = 0

        init {
            scroll = PullScroll(ctx) { refresh(true) }
            lin.orientation = LinearLayout.VERTICAL
            scroll.addView(lin, FrameLayout.LayoutParams(-1, -2))
            scroll.clipToPadding = false
            scroll.setPadding(0, 0, 0, bottomPad)
            scroll.isVerticalScrollBarEnabled = false
            root.addView(scroll, FrameLayout.LayoutParams(-1, -1))
            val hv = scroll.hintView()
            root.addView(hv, FrameLayout.LayoutParams(-1, dp(28), Gravity.TOP))
            empty.setTextColor(col(Theme.key_windowBackgroundWhiteGrayText))
            empty.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15f)
            empty.gravity = Gravity.CENTER
            empty.setPadding(dp(32), 0, dp(32), 0)
            empty.visibility = View.GONE
            root.addView(empty, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER))
            footer.setTextColor(col(Theme.key_windowBackgroundWhiteGrayText))
            footer.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13f)
            footer.gravity = Gravity.CENTER
            scroll.viewTreeObserver.addOnScrollChangedListener {
                val child = scroll.getChildAt(0) ?: return@addOnScrollChangedListener
                if (more && !loading && child.bottom - (scroll.height + scroll.scrollY) < dp(500)) loadMore()
            }
        }

        fun setSession(s: PnSession) {
            if (s !== sess) { sess = s; items.clear(); loaded = false; more = false; seq = -1L; gen++; render() }
        }

        private fun emptyText(): String = when (scope) {
            "follow" -> t("No posts from the people you follow yet.\nFollow people or look in Public.", "لا توجد منشورات من الذين تتابعهم بعد.\nتابع أشخاصًا أو انظر في عامة.")
            "user" -> t("No posts yet", "لا توجد منشورات بعد")
            else -> t("No posts yet. Be the first.", "لا توجد منشورات بعد. كن الأول.")
        }

        fun refresh(userInitiated: Boolean) {
            if (loading) return
            loading = true
            val g = gen
            val p = HashMap<String, Any?>()
            p["limit"] = 20
            if (scope == "user") p["user_id"] = userId else p["scope"] = scope
            call(sess, if (scope == "user") "post.user" else "post.feed", p) { res ->
                if (g != gen) { loading = false; return@call }
                loading = false
                if (!PnClient.ok(res)) {
                    failed = true
                    if (items.isEmpty()) render()
                    if (userInitiated) toast(ctx, t("Could not refresh", "تعذر التحديث"))
                    return@call
                }
                failed = false
                loaded = true
                items.clear()
                res.arr("posts")?.forEach { if (it.isJsonObject) items.add(it.asJsonObject) }
                more = res.bool("more")
                seq = res.get("seq")?.takeIf { !it.isJsonNull }?.asLong ?: seq
                val y = scroll.scrollY
                render()
                if (!userInitiated) scroll.post { scroll.scrollTo(0, y) }
            }
        }

        private fun loadMore() {
            if (loading || !more || items.isEmpty()) return
            loading = true
            val g = gen
            val p = HashMap<String, Any?>()
            p["limit"] = 20
            p["before"] = items.last().lng("id")
            if (scope == "user") p["user_id"] = userId else p["scope"] = scope
            call(sess, if (scope == "user") "post.user" else "post.feed", p) { res ->
                loading = false
                if (g != gen || !PnClient.ok(res)) return@call
                val have = items.map { it.lng("id") }.toHashSet()
                res.arr("posts")?.forEach { if (!it.isJsonObject) return@forEach; val o = it.asJsonObject; if (have.add(o.lng("id"))) items.add(o) }
                more = res.bool("more")
                render()
            }
        }

        /** Counter check: one tiny call; the list reloads only when the server counter moved. */
        fun poll() {
            if (!loaded || loading || seq < 0) return
            call(sess, "post.poll", mapOf("seq" to seq)) { res ->
                if (PnClient.ok(res) && res.bool("changed")) refresh(false)
            }
        }

        fun remove(id: Long) {
            items.removeAll { it.lng("id") == id }
            render()
        }

        fun ensureLoaded() { if (!loaded && !loading) refresh(false) }

        fun render() {
            lin.removeAllViews()
            if (items.isEmpty()) {
                empty.text = if (failed) t("Could not load posts.\nPull down to try again.", "تعذر تحميل المنشورات.\nاسحب للأسفل للمحاولة مجددًا.") else if (loaded) emptyText() else t("Loading...", "جارٍ التحميل...")
                empty.visibility = View.VISIBLE
                // keep the list pullable even when empty
                val pad = View(ctx)
                lin.addView(pad, LinearLayout.LayoutParams(-1, ctx.resources.displayMetrics.heightPixels))
                return
            }
            empty.visibility = View.GONE
            val card = Card(ctx, owner, sess)
            items.forEach { lin.addView(card.build(it)) }
            if (more) {
                footer.text = t("Loading...", "جارٍ التحميل...")
                (footer.parent as? ViewGroup)?.removeView(footer)
                lin.addView(footer, LinearLayout.LayoutParams(-1, dp(40)))
            }
        }
    }

    // ---------------------------------------------------------------- comments sheet

    internal fun showComments(f: BaseFragment, sess: PnSession, post: JsonObject, onCount: (Int) -> Unit) {
        val act = f.parentActivity ?: return
        val sheet = BottomSheet(act, true)
        val root = LinearLayout(act)
        root.orientation = LinearLayout.VERTICAL
        root.setPadding(dp(16), dp(14), dp(16), dp(12))
        val title = TextView(act)
        title.text = t("Comments", "التعليقات")
        title.setTextColor(col(Theme.key_dialogTextBlack))
        title.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 19f)
        title.setTypeface(AndroidUtilities.bold())
        root.addView(title, LinearLayout.LayoutParams(-1, -2).also { it.bottomMargin = dp(8) })
        val listBox = LinearLayout(act)
        listBox.orientation = LinearLayout.VERTICAL
        val sv = ScrollView(act)
        sv.addView(listBox, FrameLayout.LayoutParams(-1, -2))
        root.addView(sv, LinearLayout.LayoutParams(-1, dp(320)))
        val emptyTv = TextView(act)
        emptyTv.setTextColor(col(Theme.key_dialogTextGray2))
        emptyTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14f)
        emptyTv.gravity = Gravity.CENTER
        emptyTv.setPadding(0, dp(24), 0, dp(24))
        var total = post.lng("comments").toInt()
        val pid = post.lng("id")

        fun addRow(c: JsonObject, atTop: Boolean) {
            val line = LinearLayout(act)
            line.orientation = LinearLayout.HORIZONTAL
            line.setPadding(0, dp(8), 0, dp(8))
            val u = c.obj("user")
            val av = PnAvatarView(act)
            av.set(u, name(u))
            line.addView(av, LinearLayout.LayoutParams(dp(34), dp(34)))
            val col1 = LinearLayout(act)
            col1.orientation = LinearLayout.VERTICAL
            val n = TextView(act)
            n.setTextColor(col(Theme.key_dialogTextBlack))
            n.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14f)
            n.setTypeface(AndroidUtilities.bold())
            n.text = name(u) + "  \u00B7  " + PnReels.ago(c.lng("ts"))
            val x = TextView(act)
            x.setTextColor(col(Theme.key_dialogTextBlack))
            x.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15f)
            x.textDirection = View.TEXT_DIRECTION_FIRST_STRONG
            x.textAlignment = View.TEXT_ALIGNMENT_VIEW_START
            x.text = c.str("text")
            col1.addView(n)
            col1.addView(x)
            line.addView(col1, LinearLayout.LayoutParams(0, -2, 1f).also { it.marginStart = dp(10) })
            if (c.bool("can_delete")) {
                line.setOnLongClickListener {
                    val b = AlertDialog.Builder(act)
                    b.setMessage(t("Delete this comment?", "حذف هذا التعليق؟"))
                    b.setPositiveButton(t("Delete", "حذف")) { _, _ ->
                        call(sess, "post.comment_delete", mapOf("comment_id" to c.lng("id"))) { res ->
                            if (PnClient.ok(res)) {
                                listBox.removeView(line)
                                total = (total - 1).coerceAtLeast(0)
                                onCount(total)
                                emptyTv.visibility = if (listBox.childCount == 0) View.VISIBLE else View.GONE
                            } else toast(act, t("Could not delete", "تعذر الحذف"))
                        }
                    }
                    b.setNegativeButton(t("Cancel", "إلغاء"), null)
                    f.showDialog(b.create())
                    true
                }
            }
            if (atTop) listBox.addView(line, 0) else listBox.addView(line)
        }

        emptyTv.text = t("No comments yet", "لا توجد تعليقات بعد")
        emptyTv.visibility = View.GONE
        listBox.addView(emptyTv)
        call(sess, "post.comments", mapOf("post_id" to pid, "limit" to 50)) { res ->
            if (PnClient.ok(res)) {
                val arr = res.arr("comments")
                arr?.forEach { if (it.isJsonObject) addRow(it.asJsonObject, false) }
                if (arr == null || arr.size() == 0) emptyTv.visibility = View.VISIBLE
            } else emptyTv.visibility = View.VISIBLE
        }
        val inRow = LinearLayout(act)
        inRow.orientation = LinearLayout.HORIZONTAL
        inRow.gravity = Gravity.CENTER_VERTICAL
        val input = EditText(act)
        input.hint = t("Write a comment...", "اكتب تعليقًا...")
        input.setTextColor(col(Theme.key_dialogTextBlack))
        input.setHintTextColor(col(Theme.key_dialogTextHint))
        input.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 16f)
        input.background = Theme.createEditTextDrawable(act, true)
        input.filters = arrayOf(android.text.InputFilter.LengthFilter(MAX_CHARS))
        input.textDirection = View.TEXT_DIRECTION_FIRST_STRONG
        inRow.addView(input, LinearLayout.LayoutParams(0, dp(48), 1f))
        val send = TextView(act)
        send.text = t("Send", "إرسال")
        send.setTextColor(col(Theme.key_featuredStickers_addButton))
        send.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 16f)
        send.setTypeface(AndroidUtilities.bold())
        send.setPadding(dp(14), 0, dp(4), 0)
        send.gravity = Gravity.CENTER
        send.setOnClickListener {
            val s = input.text.toString().trim()
            if (s.isEmpty()) return@setOnClickListener
            send.isEnabled = false
            call(sess, "post.comment", mapOf("post_id" to pid, "text" to s)) { res ->
                send.isEnabled = true
                if (PnClient.ok(res)) {
                    input.setText("")
                    emptyTv.visibility = View.GONE
                    res.obj("comment")?.let { addRow(it, true) }
                    total = res.get("comments")?.takeIf { !it.isJsonNull }?.asInt ?: (total + 1)
                    onCount(total)
                } else toast(act, t("Could not send", "تعذر الإرسال") + " " + PnClient.errorCode(res))
            }
        }
        inRow.addView(send, LinearLayout.LayoutParams(-2, dp(48)))
        root.addView(inRow, LinearLayout.LayoutParams(-1, -2).also { it.topMargin = dp(8) })
        sheet.setCustomView(root)
        f.showDialog(sheet)
    }

    // ---------------------------------------------------------------- full56: post-image viewer (stock Telegram viewer + legacy fallback)
    /**
     * Post images open in the STOCK Telegram photo viewer, album style (swipe between the post's images,
     * "n of N" in the title, full zoom). The images are downloaded to the local media cache first and handed
     * to the viewer through the stock local-photo mechanism (ImageLoader.fileToSize, the same one the send
     * flow uses), so they open as local, view-only entries. Our own save button floats in the top corner and
     * saves the current image to the gallery. If anything fails (exception, missing file, failed download,
     * the viewer refuses to open) the legacy viewer below opens instead: single image, fit to screen, tap to
     * close, with a small bar (prev/next, n/N, save).
     */
    class Viewer(private val act: android.app.Activity, private val sess: PnSession, private val mids: List<String>, startIndex: Int) {
        private val start = startIndex.coerceIn(0, (mids.size - 1).coerceAtLeast(0))
        private val bitmaps = HashMap<Int, Bitmap>()
        private var dialog: android.app.Dialog? = null
        private var image: ImageView? = null
        private var label: TextView? = null
        private var index = start
        private var saveOverlay: View? = null

        fun show() {
            Thread {
                val prepared = prepareStock()
                AndroidUtilities.runOnUIThread {
                    if (prepared == null || !openStock(prepared)) showLegacy()
                }
            }.start()
        }

        private class Stock(val files: ArrayList<File>, val msgs: ArrayList<org.telegram.messenger.MessageObject>)

        /**
         * Downloads every image of the post to the local cache and builds local view-only message entries.
         * full56: uses the STOCK local-photo mechanism (ImageLoader.fileToSize), the same one the send flow uses
         * for gallery photos. full55 built a synthetic file location + FileLoader.setLocalPathTo, which the
         * viewer's load path never resolves (it looks for the computed cache file, misses it and starts a
         * download that can never succeed) - that is why his phone showed a black viewer.
         */
        private fun prepareStock(): Stock? {
            return try {
                val token = sess.token ?: return null
                val slot = sess.slot
                val files = ArrayList<File>()
                val msgs = ArrayList<org.telegram.messenger.MessageObject>()
                val now = (System.currentTimeMillis() / 1000).toInt()
                for ((k, m) in mids.withIndex()) {
                    var f: File? = null
                    PnCtx.with(sess) { f = PnMedia.cachedFile(token, m) }
                    val ff = f
                    if (ff == null || !ff.exists() || ff.length() <= 0) return null
                    // fileToSize MOVES the file into the image cache, so hand it a throwaway copy
                    val tmp = File(act.cacheDir, "pn_pv_" + System.currentTimeMillis() + "_" + k + ".jpg")
                    ff.inputStream().use { inp -> tmp.outputStream().use { inp.copyTo(it) } }
                    val sz = org.telegram.messenger.ImageLoader.fileToSize(tmp.absolutePath, true)
                    if (sz == null || sz.size <= 0) { tmp.delete(); return null }
                    val photo = TLRPC.TL_photo()
                    photo.id = 7_900_000_000L + k
                    photo.date = now
                    photo.sizes.add(sz)
                    photo.file_reference = ByteArray(0)
                    val msg = TLRPC.TL_message()
                    msg.id = k + 1
                    msg.date = now
                    msg.message = ""
                    msg.out = false
                    msg.peer_id = TLRPC.TL_peerUser()
                    msg.from_id = TLRPC.TL_peerUser()
                    val media = TLRPC.TL_messageMediaPhoto()
                    media.photo = photo
                    media.flags = media.flags or 1
                    msg.media = media
                    msgs.add(org.telegram.messenger.MessageObject(slot, msg, false, false))
                    files.add(org.telegram.messenger.FileLoader.getInstance(slot).getPathToAttach(sz, true))
                }
                Stock(files, msgs)
            } catch (e: Throwable) {
                org.telegram.messenger.FileLog.e("pn56: stock viewer prepare failed, using the legacy viewer", e)
                null
            }
        }

        private fun openStock(s: Stock): Boolean {
            return try {
                val pv = org.telegram.ui.PhotoViewer.getInstance()
                pv.setParentActivity(act)
                val n = s.msgs.size
                val cur = intArrayOf(start)
                val provider = object : org.telegram.ui.PhotoViewer.EmptyPhotoViewerProvider() {
                    override fun getTitleFor(i: Int): CharSequence? =
                        if (n > 1) "${i + 1} " + t("of", "\u0645\u0646") + " $n" else null
                    override fun updatePhotoAtIndex(i: Int) { cur[0] = i }
                    override fun willHidePhotoViewer() { removeSaveOverlay() }
                    override fun onClose() { removeSaveOverlay() }
                }
                val ok = pv.openPhoto(s.msgs, start, 0L, 0L, 0L, provider)
                if (ok) addSaveOverlay(s.files, cur)
                ok
            } catch (e: Throwable) {
                org.telegram.messenger.FileLog.e("pn56: stock viewer open failed, using the legacy viewer", e)
                removeSaveOverlay()
                false
            }
        }

        /** Our own save button, floating below the action bar in the top corner so it covers no stock control. */
        private fun addSaveOverlay(files: ArrayList<File>, cur: IntArray) {
            try {
                if (saveOverlay != null) return
                val iv = ImageView(act)
                iv.setImageResource(R.drawable.msg_download)
                iv.setColorFilter(Color.WHITE)
                iv.setPadding(dp(10), dp(10), dp(10), dp(10))
                val bg = GradientDrawable()
                bg.setColor(0x66000000)
                bg.cornerRadius = dp(24).toFloat()
                iv.background = bg
                iv.setOnClickListener {
                    val f = files.getOrNull(cur[0]) ?: return@setOnClickListener
                    saveFileToGallery(f)
                }
                val p = android.view.WindowManager.LayoutParams(
                    dp(44), dp(44), android.view.WindowManager.LayoutParams.LAST_APPLICATION_WINDOW,
                    android.view.WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or android.view.WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
                    android.graphics.PixelFormat.TRANSLUCENT)
                p.gravity = Gravity.TOP or Gravity.END
                p.x = dp(14)
                p.y = dp(64)
                act.windowManager.addView(iv, p)
                saveOverlay = iv
            } catch (_: Throwable) { }
        }

        private fun removeSaveOverlay() {
            val v = saveOverlay ?: return
            saveOverlay = null
            try { act.windowManager.removeView(v) } catch (_: Throwable) { }
        }

        /** Saves an already-downloaded local file to the gallery without recompressing it. */
        private fun saveFileToGallery(f: File) {
            try {
                val name = "AboOthmanGram_" + System.currentTimeMillis() + ".jpg"
                if (android.os.Build.VERSION.SDK_INT >= 29) {
                    val v = android.content.ContentValues()
                    v.put(android.provider.MediaStore.Images.Media.DISPLAY_NAME, name)
                    v.put(android.provider.MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                    v.put(android.provider.MediaStore.Images.Media.RELATIVE_PATH, "Pictures/AboOthmanGram")
                    val uri = act.contentResolver.insert(android.provider.MediaStore.Images.Media.getContentUri(android.provider.MediaStore.VOLUME_EXTERNAL_PRIMARY), v)
                    if (uri != null) act.contentResolver.openOutputStream(uri)?.use { out -> f.inputStream().use { it.copyTo(out) } } else throw java.io.IOException("no uri")
                } else {
                    val dir = File(android.os.Environment.getExternalStoragePublicDirectory(android.os.Environment.DIRECTORY_PICTURES), "AboOthmanGram")
                    dir.mkdirs()
                    val fl = File(dir, name)
                    f.inputStream().use { inp -> fl.outputStream().use { inp.copyTo(it) } }
                    android.media.MediaScannerConnection.scanFile(act, arrayOf(fl.absolutePath), null, null)
                }
                toast(act, t("Saved to gallery", "\u062A\u0645 \u0627\u0644\u062D\u0641\u0638 \u0641\u064A \u0627\u0644\u0645\u0639\u0631\u0636"))
            } catch (_: Throwable) {
                toast(act, t("Could not save the image", "\u062A\u0639\u0630\u0631 \u062D\u0641\u0638 \u0627\u0644\u0635\u0648\u0631\u0629"))
            }
        }

        // ------------------------------------------------ legacy viewer (fallback): one fit-to-screen image, tap to close, bar with prev/next + n/N + save
        private fun showLegacy() {
            val dlg = android.app.Dialog(act, android.R.style.Theme_Black_NoTitleBar_Fullscreen)
            dialog = dlg
            val root = FrameLayout(act)
            root.setBackgroundColor(Color.BLACK)
            val iv = ImageView(act)
            iv.setBackgroundColor(Color.BLACK)
            iv.scaleType = ImageView.ScaleType.FIT_CENTER
            iv.setOnClickListener { dlg.dismiss() }
            image = iv
            root.addView(iv, FrameLayout.LayoutParams(-1, -1))

            val bar = LinearLayout(act)
            bar.orientation = LinearLayout.HORIZONTAL
            bar.gravity = Gravity.CENTER_VERTICAL
            bar.setPadding(dp(8), dp(6), dp(8), dp(6))
            val barBg = GradientDrawable()
            barBg.setColor(0x66000000)
            bar.background = barBg

            fun arrow(txt: String, delta: Int): TextView {
                val a = TextView(act)
                a.text = txt
                a.setTextColor(Color.WHITE)
                a.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 26f)
                a.gravity = Gravity.CENTER
                a.setPadding(dp(10), 0, dp(10), 0)
                a.setOnClickListener { go(index + delta) }
                return a
            }
            val lbl = TextView(act)
            lbl.setTextColor(Color.WHITE)
            lbl.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15f)
            lbl.gravity = Gravity.CENTER
            label = lbl

            if (mids.size > 1) bar.addView(arrow("\u2039", -1), LinearLayout.LayoutParams(dp(48), dp(48)))
            bar.addView(lbl, LinearLayout.LayoutParams(0, -2, 1f))
            val save = ImageView(act)
            save.setImageResource(R.drawable.msg_download)
            save.setColorFilter(Color.WHITE)
            save.setPadding(dp(10), dp(10), dp(10), dp(10))
            save.setOnClickListener {
                val b = bitmaps[index]
                if (b != null) saveToGallery(b) else load(index) { bm -> if (bm != null) saveToGallery(bm) }
            }
            bar.addView(save, LinearLayout.LayoutParams(dp(44), dp(44)))
            if (mids.size > 1) bar.addView(arrow("\u203A", +1), LinearLayout.LayoutParams(dp(48), dp(48)))
            root.addView(bar, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))

            dlg.setContentView(root)
            dlg.show()
            dlg.window?.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            upd()
            load(index) { b -> if (b != null) image?.setImageBitmap(b) }
        }

        private fun upd() {
            label?.text = if (mids.size > 1) "${index + 1} / ${mids.size}" else ""
        }

        private fun go(i: Int) {
            if (i !in mids.indices || i == index) return
            index = i
            upd()
            image?.setImageBitmap(bitmaps[i])
            load(i) { b -> if (b != null && index == i) image?.setImageBitmap(b) }
        }

        private fun load(i: Int, cb: (Bitmap?) -> Unit) {
            bitmaps[i]?.let { cb(it); return }
            loadImage(sess, mids[i]) { b -> if (b != null) bitmaps[i] = b; cb(b) }
        }

        private fun saveToGallery(bm: Bitmap) {
            try {
                val name = "AboOthmanGram_" + System.currentTimeMillis() + ".jpg"
                if (android.os.Build.VERSION.SDK_INT >= 29) {
                    val v = android.content.ContentValues()
                    v.put(android.provider.MediaStore.Images.Media.DISPLAY_NAME, name)
                    v.put(android.provider.MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                    v.put(android.provider.MediaStore.Images.Media.RELATIVE_PATH, "Pictures/AboOthmanGram")
                    val uri = act.contentResolver.insert(android.provider.MediaStore.Images.Media.getContentUri(android.provider.MediaStore.VOLUME_EXTERNAL_PRIMARY), v)
                    if (uri != null) act.contentResolver.openOutputStream(uri)?.use { bm.compress(Bitmap.CompressFormat.JPEG, 95, it) } else throw java.io.IOException("no uri")
                } else {
                    val dir = File(android.os.Environment.getExternalStoragePublicDirectory(android.os.Environment.DIRECTORY_PICTURES), "AboOthmanGram")
                    dir.mkdirs()
                    val fl = File(dir, name)
                    fl.outputStream().use { bm.compress(Bitmap.CompressFormat.JPEG, 95, it) }
                    android.media.MediaScannerConnection.scanFile(act, arrayOf(fl.absolutePath), null, null)
                }
                toast(act, t("Saved to gallery", "\u062A\u0645 \u0627\u0644\u062D\u0641\u0638 \u0641\u064A \u0627\u0644\u0645\u0639\u0631\u0636"))
            } catch (_: Throwable) {
                toast(act, t("Could not save the image", "\u062A\u0639\u0630\u0631 \u062D\u0641\u0638 \u0627\u0644\u0635\u0648\u0631\u0629"))
            }
        }
    }

    // ---------------------------------------------------------------- compose

    class Compose(private val f: BaseFragment, private val onPosted: () -> Unit) {
        private var sess: PnSession = PnCtx.cur
        // full54: up to 10 images per post
        private class Img(val file: File, val w: Int, val h: Int, val bm: Bitmap)
        private val images = ArrayList<Img>()
        private var busy: TextView? = null
        private var posting = false
        private var draft = ""
        private var inputRef: EditText? = null
        private var sheetRef: BottomSheet? = null
        private var holderRef: View? = null
        private var toolsRef: View? = null
        private var stripRef: LinearLayout? = null

        fun show() {
            val act = f.parentActivity ?: return
            PnVirtualAccount.ensureCtx()
            preloadGallery()
            sess = PnCtx.cur
            val sheet = BottomSheet(act, true)
            val root = LinearLayout(act)
            root.orientation = LinearLayout.VERTICAL
            root.setPadding(dp(20), dp(16), dp(20), dp(16))
            val title = TextView(act)
            title.text = t("New post", "منشور جديد")
            title.setTextColor(col(Theme.key_dialogTextBlack))
            title.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 20f)
            title.setTypeface(AndroidUtilities.bold())
            root.addView(title, LinearLayout.LayoutParams(-1, -2).also { it.bottomMargin = dp(10) })
            val input = EditText(act)
            inputRef = input
            input.hint = t("What's new?", "ماذا تريد أن تقول؟")
            input.setTextColor(col(Theme.key_dialogTextBlack))
            input.setHintTextColor(col(Theme.key_dialogTextHint))
            input.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 17f)
            input.background = null
            input.gravity = Gravity.TOP or Gravity.START
            input.minLines = 4
            input.maxLines = 8
            input.inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE or android.text.InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            input.filters = arrayOf(android.text.InputFilter.LengthFilter(MAX_CHARS))
            input.textDirection = View.TEXT_DIRECTION_FIRST_STRONG
            input.textAlignment = View.TEXT_ALIGNMENT_VIEW_START
            root.addView(input, LinearLayout.LayoutParams(-1, -2))
            if (draft.isNotEmpty()) input.setText(draft)
            val cnt = TextView(act)
            cnt.setTextColor(col(Theme.key_dialogTextGray2))
            cnt.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13f)
            cnt.gravity = Gravity.END
            cnt.text = draft.length.toString() + "/$MAX_CHARS"
            input.addTextChangedListener(object : android.text.TextWatcher {
                override fun beforeTextChanged(a: CharSequence?, b: Int, c: Int, d: Int) {}
                override fun onTextChanged(a: CharSequence?, b: Int, c: Int, d: Int) { cnt.text = (a?.length ?: 0).toString() + "/$MAX_CHARS" }
                override fun afterTextChanged(e: android.text.Editable?) {}
            })
            root.addView(cnt, LinearLayout.LayoutParams(-1, -2))
            val holder = FrameLayout(act)
            holder.visibility = if (images.isNotEmpty()) View.VISIBLE else View.GONE
            holderRef = holder
            val scroll = HorizontalScrollView(act)
            scroll.isHorizontalScrollBarEnabled = false
            val strip = LinearLayout(act)
            strip.orientation = LinearLayout.HORIZONTAL
            stripRef = strip
            scroll.addView(strip, FrameLayout.LayoutParams(-2, -2))
            holder.addView(scroll, FrameLayout.LayoutParams(-1, -2))
            fun rebuildStrip() {
                strip.removeAllViews()
                for (i in images.indices) {
                    val img = images[i]
                    val card = FrameLayout(act)
                    val iv = ImageView(act)
                    iv.scaleType = ImageView.ScaleType.CENTER_CROP
                    iv.setBackgroundColor(0x11000000)
                    iv.outlineProvider = object : android.view.ViewOutlineProvider() {
                        override fun getOutline(v: View, o: android.graphics.Outline) { o.setRoundRect(0, 0, v.width, v.height, dp(12).toFloat()) }
                    }
                    iv.clipToOutline = true
                    iv.setImageBitmap(img.bm)
                    card.addView(iv, FrameLayout.LayoutParams(dp(220), dp(180)))
                    val del = ImageView(act)
                    val g = GradientDrawable()
                    g.shape = GradientDrawable.OVAL
                    g.setColor(0xB0606060.toInt())
                    del.background = g
                    del.setImageResource(R.drawable.msg_delete)
                    del.setColorFilter(Color.WHITE)
                    del.scaleType = ImageView.ScaleType.CENTER
                    del.setOnClickListener {
                        try { img.file.delete() } catch (_: Throwable) { }
                        images.remove(img)
                        rebuildStrip()
                        holder.visibility = if (images.isNotEmpty()) View.VISIBLE else View.GONE
                    }
                    card.addView(del, FrameLayout.LayoutParams(dp(36), dp(36)).also { it.leftMargin = dp(8); it.topMargin = dp(8) })
                    strip.addView(card, LinearLayout.LayoutParams(-2, -2).also { it.rightMargin = dp(10) })
                }
            }
            rebuildStrip()
            root.addView(holder, LinearLayout.LayoutParams(-1, -2).also { it.topMargin = dp(8) })
            val tools = LinearLayout(act)
            tools.orientation = LinearLayout.HORIZONTAL
            tools.gravity = Gravity.CENTER_VERTICAL
            tools.visibility = if (images.size >= 10) View.GONE else View.VISIBLE
            toolsRef = tools
            val add = TextView(act)
            add.text = t("Add images (up to 10)", "إضافة صور (حتى 10)")
            add.setTextColor(col(Theme.key_windowBackgroundWhiteBlueHeader))
            add.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15f)
            add.setTypeface(AndroidUtilities.bold())
            add.setPadding(0, dp(10), dp(16), dp(10))
            add.setOnClickListener { openStockPicker() }
            tools.addView(add)
            root.addView(tools, LinearLayout.LayoutParams(-1, -2))
            val b = TextView(act)
            b.setTextColor(col(Theme.key_dialogTextGray2))
            b.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13f)
            b.visibility = View.GONE
            busy = b
            root.addView(b, LinearLayout.LayoutParams(-1, -2))
            val post = TextView(act)
            post.text = t("Post", "نشر")
            post.setTextColor(Color.WHITE)
            post.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 16f)
            post.setTypeface(AndroidUtilities.bold())
            post.gravity = Gravity.CENTER
            val bg = GradientDrawable()
            bg.cornerRadius = dp(8).toFloat()
            bg.setColor(col(Theme.key_featuredStickers_addButton))
            post.background = bg
            post.setOnClickListener {
                if (posting) return@setOnClickListener
                val s = input.text.toString().trim()
                if (s.isEmpty() && images.isEmpty()) { toast(act, t("Write something or add an image", "اكتب شيئًا أو أضف صورة")); return@setOnClickListener }
                posting = true
                b.text = t("Posting...", "جارٍ النشر...")
                b.visibility = View.VISIBLE
                publish(s) { ok ->
                    posting = false
                    if (ok) { sheet.dismiss(); onPosted() } else b.visibility = View.GONE
                }
            }
            root.addView(post, LinearLayout.LayoutParams(-1, dp(48)).also { it.topMargin = dp(12) })
            sheet.setCustomView(root)
            sheetRef = sheet
            f.showDialog(sheet)
        }

        /** The stock Telegram gallery (albums, photo grid with select circles, camera). One photo; the sheet comes back with the image under the text. */
        private fun openStockPicker() {
            draft = inputRef?.text?.toString() ?: draft
            try { sheetRef?.dismiss() } catch (_: Throwable) { }
            if (openAttachSheet()) return
            openAlbumPicker()
        }

        /** The chat attach sheet (recent photos grid, one photo, arrow to continue), hosted without a chat screen. */
        private fun openAttachSheet(): Boolean {
            return try {
                val act = f.parentActivity ?: return false
                val alert = org.telegram.ui.Components.ChatAttachAlert(act, f, false, false)
                alert.setStoryMediaPicker()
                alert.setAllowEnterCaption(false)
                alert.setMaxSelectedPhotos(10 - images.size, false)
                org.telegram.ui.Components.ChatAttachAlertPhotoLayout.selectedPhotos.clear()
                org.telegram.ui.Components.ChatAttachAlertPhotoLayout.selectedPhotosOrder.clear()
                var done = false
                alert.setDelegate(object : org.telegram.ui.Components.ChatAttachAlert.ChatAttachViewDelegate {
                    override fun didPressedButton(button: Int, arg: Boolean, notify: Boolean, scheduleDate: Int, scheduleRepeatPeriod: Int, effectId: Long, invertMedia: Boolean, forceDocument: Boolean, payStars: Long) {
                        if (button != 7) return
                        val order = org.telegram.ui.Components.ChatAttachAlertPhotoLayout.selectedPhotosOrder
                        val photos = org.telegram.ui.Components.ChatAttachAlertPhotoLayout.selectedPhotos
                        // full54: every selected photo in order; full53: try the edited file, the original path and the MediaStore uri in turn
                        val all = ArrayList<List<android.net.Uri>>()
                        for (key in order) {
                            val entry = photos[key] as? org.telegram.messenger.MediaController.PhotoEntry ?: continue
                            if (entry.isVideo) continue
                            val cands = ArrayList<android.net.Uri>()
                            fun addFile(p: String?) { if (!p.isNullOrEmpty()) { val fl = File(p); if (fl.exists() && fl.length() > 0) cands.add(android.net.Uri.fromFile(fl)) } }
                            addFile(entry.imagePath); addFile(entry.path)
                            if (entry.imageId > 0) cands.add(android.content.ContentUris.withAppendedId(android.provider.MediaStore.Images.Media.EXTERNAL_CONTENT_URI, entry.imageId.toLong()))
                            if (cands.isNotEmpty()) all.add(cands)
                        }
                        done = true
                        try { alert.dismiss() } catch (_: Throwable) { }
                        org.telegram.ui.Components.ChatAttachAlertPhotoLayout.selectedPhotos.clear()
                        org.telegram.ui.Components.ChatAttachAlertPhotoLayout.selectedPhotosOrder.clear()
                        if (all.isEmpty()) { AndroidUtilities.runOnUIThread { show() }; return }
                        onImages(all)
                    }
                })
                alert.setOnDismissListener(android.content.DialogInterface.OnDismissListener { if (!done) AndroidUtilities.runOnUIThread { show() } })
                alert.init()
                try {
                    // full53: no caption box in the photo viewer (a post has its own text field)
                    val fld = org.telegram.ui.Components.ChatAttachAlert::class.java.getDeclaredField("photoLayout")
                    fld.isAccessible = true
                    val pl = fld.get(alert) as? org.telegram.ui.Components.ChatAttachAlertPhotoLayout
                    val orig = pl?.photoViewerProvider
                    if (pl != null && orig != null) {
                        pl.photoViewerProvider = object : org.telegram.ui.PhotoViewer.PhotoViewerProvider by orig {
                            override fun allowCaption(): Boolean = false
                        }
                    }
                } catch (_: Throwable) { }
                alert.show()
                true
            } catch (_: Throwable) {
                false
            }
        }

        private fun openAlbumPicker() {
            var picked = false
            val pick = object : org.telegram.ui.PhotoAlbumPickerActivity(org.telegram.ui.PhotoAlbumPickerActivity.SELECT_TYPE_ALL, false, false, null) {
                override fun onFragmentDestroy() {
                    super.onFragmentDestroy()
                    // back or cancel from the gallery: bring the compose sheet back with the same text
                    if (!picked) AndroidUtilities.runOnUIThread { show() }
                }
            }
            pick.setMaxSelectedPhotos(10 - images.size, false)
            pick.setDelegate(object : org.telegram.ui.PhotoAlbumPickerActivity.PhotoAlbumPickerActivityDelegate {
                override fun didSelectPhotos(photos: java.util.ArrayList<org.telegram.messenger.SendMessagesHelper.SendingMediaInfo>, notify: Boolean, scheduleDate: Int) {
                    // the picker closes itself after the delegate returns; finishing it here too popped the screen below it (the old crash-out)
                    picked = true
                    val all = ArrayList<List<android.net.Uri>>()
                    for (info in photos) {
                        val uri = info.path?.let { android.net.Uri.fromFile(File(it)) } ?: info.uri ?: continue
                        all.add(listOf(uri))
                    }
                    if (all.isEmpty()) { AndroidUtilities.runOnUIThread { show() }; return }
                    onImages(all)
                }
                override fun startPhotoSelectActivity() {}
            })
            f.presentFragment(pick)
        }

        fun onImage(uri: android.net.Uri) = onImages(listOf(listOf(uri)))

        fun onImage(uris: List<android.net.Uri>) = onImages(listOf(uris))

        /** full54: one candidate list per selected image (the first candidate that decodes wins, as in full53). */
        fun onImages(all: List<List<android.net.Uri>>) {
            val act = f.parentActivity ?: return
            Thread {
                try {
                    val room = 10 - images.size
                    val added = ArrayList<Img>()
                    for (cands in all.take(room.coerceAtLeast(0))) {
                        // first candidate that actually opens and decodes
                        var uri: android.net.Uri? = null
                        for (u in cands) {
                            try {
                                val ob = BitmapFactory.Options()
                                ob.inJustDecodeBounds = true
                                act.contentResolver.openInputStream(u)!!.use { BitmapFactory.decodeStream(it, null, ob) }
                                if (ob.outWidth > 0) { uri = u; break }
                            } catch (_: Throwable) { }
                        }
                        if (uri == null) continue
                        val o = BitmapFactory.Options()
                        o.inJustDecodeBounds = true
                        act.contentResolver.openInputStream(uri)!!.use { BitmapFactory.decodeStream(it, null, o) }
                        var s = 1
                        while (maxOf(o.outWidth, o.outHeight) / (s * 2) >= 1280) s *= 2
                        val o2 = BitmapFactory.Options()
                        o2.inSampleSize = s
                        var bm = act.contentResolver.openInputStream(uri)!!.use { BitmapFactory.decodeStream(it, null, o2) } ?: continue
                        var rot = 0
                        try {
                            act.contentResolver.openInputStream(uri)!!.use {
                                val ex = android.media.ExifInterface(it)
                                rot = when (ex.getAttributeInt(android.media.ExifInterface.TAG_ORIENTATION, 1)) { 6 -> 90; 3 -> 180; 8 -> 270; else -> 0 }
                            }
                        } catch (_: Throwable) { }
                        if (rot != 0) { val m = Matrix(); m.postRotate(rot.toFloat()); bm = Bitmap.createBitmap(bm, 0, 0, bm.width, bm.height, m, true) }
                        val out = File(act.cacheDir, "pn_post_img_" + System.currentTimeMillis() + "_" + added.size + ".jpg")
                        out.outputStream().use { bm.compress(Bitmap.CompressFormat.JPEG, 86, it) }
                        added.add(Img(out, bm.width, bm.height, bm))
                    }
                    if (added.isEmpty()) { toast(act, t("Could not read the image", "تعذر قراءة الصورة")); AndroidUtilities.runOnUIThread { show() }; return@Thread }
                    AndroidUtilities.runOnUIThread {
                        images.addAll(added)
                        show()
                    }
                } catch (_: Throwable) { toast(act, t("Could not read the image", "تعذر قراءة الصورة")); AndroidUtilities.runOnUIThread { show() } }
            }.start()
        }

        private fun publish(text: String, done: (Boolean) -> Unit) {
            val act = f.parentActivity
            val imgs = ArrayList(images)
            val s = sess
            Thread {
                try {
                    val mids = ArrayList<String>()
                    for (img in imgs) {
                        val token = s.token
                        if (token == null) { AndroidUtilities.runOnUIThread { toast(act, t("Not signed in", "غير مسجّل الدخول")); done(false) }; return@Thread }
                        val err = arrayOf("")
                        var mid: String? = null
                        PnCtx.with(s) { mid = PnMedia.uploadLocalFile(token, img.file, "image/jpeg", "post.jpg", true, img.w, img.h, 0, err) }
                        if (mid == null) { AndroidUtilities.runOnUIThread { toast(act, t("Upload failed", "فشل الرفع") + " " + err[0]); done(false) }; return@Thread }
                        mids.add(mid!!)
                    }
                    val p = HashMap<String, Any?>()
                    p["text"] = text
                    if (mids.size == 1) p["media_id"] = mids[0]
                    if (mids.size > 1) p["media_ids"] = mids
                    call(s, "post.create", p) { res ->
                        if (PnClient.ok(res)) {
                            for (img in imgs) try { img.file.delete() } catch (_: Throwable) { }
                            images.clear()
                            toast(act, t("Posted", "تم النشر"))
                            done(true)
                        } else {
                            val code = PnClient.errorCode(res)
                            toast(act, if (code == "slow_down") t("Please wait a few seconds and try again", "انتظر بضع ثوانٍ ثم حاول مجددًا") else t("Could not post", "تعذر النشر") + " " + code)
                            done(false)
                        }
                    }
                } catch (_: Throwable) { AndroidUtilities.runOnUIThread { toast(act, t("Could not post", "تعذر النشر")); done(false) } }
            }.start()
        }
    }

    @Volatile internal var pending: Compose? = null

    internal fun handleResult(requestCode: Int, resultCode: Int, data: Intent?) {
        if (requestCode != REQ_PICK_IMAGE || resultCode != Activity.RESULT_OK) return
        val uri = data?.data ?: return
        pending?.onImage(uri)
    }

    fun postLink(id: Long): String {
        var u = PnClient.serverUrl.replace("wss://", "https://").replace("ws://", "http://").trimEnd('/')
        u = u.replace("://aboothmangram-server.", "://t.")
        return u + "/post/" + id
    }

    /** Opens a shared post link (https://t.<account>.workers.dev/post/N) inside the app. */
    @JvmStatic
    fun handleUri(uri: android.net.Uri?): Boolean {
        try {
            val h = uri?.host?.lowercase() ?: return false
            if (!Regex("^(?:[tg]|aboothmangram-server)\\.[a-z0-9-]+\\.workers\\.dev$").matches(h)) return false
            val m = Regex("^/post/(\\d{1,12})/?$").matchEntire(uri.encodedPath ?: "") ?: return false
            if (!PnVirtualAccount.hasSession()) return false
            val id = m.groupValues[1].toLong()
            AndroidUtilities.runOnUIThread {
                val fr = org.telegram.ui.LaunchActivity.getLastFragment() ?: return@runOnUIThread
                PnVirtualAccount.ensureCtx()
                fr.presentFragment(SinglePostFragment(id))
            }
            return true
        } catch (_: Throwable) {
            return false
        }
    }

    class SinglePostFragment(private val postId: Long) : BaseFragment(), Card.Host {
        private var box: LinearLayout? = null
        private var cur: JsonObject? = null
        override fun fragment(): BaseFragment? = this
        override fun onRemoved(id: Long) { finishFragment() }
        override fun openComments(post: JsonObject, onCount: (Int) -> Unit) = showComments(this, PnCtx.cur, post, onCount)

        override fun createView(context: Context): View {
            PnVirtualAccount.ensureCtx()
            actionBar.setBackButtonImage(R.drawable.ic_ab_back)
            actionBar.setAllowOverlayTitle(true)
            actionBar.setTitle(t("Post", "منشور"))
            actionBar.setActionBarMenuOnItemClick(object : org.telegram.ui.ActionBar.ActionBar.ActionBarMenuOnItemClick() {
                override fun onItemClick(id: Int) { if (id == -1) finishFragment() }
            })
            val sv = android.widget.ScrollView(context)
            sv.setBackgroundColor(col(Theme.key_windowBackgroundWhite))
            val b = LinearLayout(context)
            b.orientation = LinearLayout.VERTICAL
            sv.addView(b, FrameLayout.LayoutParams(-1, -2))
            box = b
            val msg = TextView(context)
            msg.setTextColor(col(Theme.key_windowBackgroundWhiteGrayText))
            msg.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15f)
            msg.gravity = Gravity.CENTER
            msg.setPadding(dp(20), dp(40), dp(20), dp(40))
            msg.text = t("Loading...", "جارٍ التحميل...")
            b.addView(msg, LinearLayout.LayoutParams(-1, -2))
            val s = PnCtx.cur
            val p = HashMap<String, Any?>()
            p["post_id"] = postId
            PnCtx.with(s) {
                PnClient.requestWhenReady("post.get", p) { res ->
                    AndroidUtilities.runOnUIThread {
                        val post = res.obj("post")
                        b.removeAllViews()
                        if (!PnClient.ok(res) || post == null) {
                            msg.text = t("This post is no longer available", "هذا المنشور لم يعد متاحاً")
                            b.addView(msg, LinearLayout.LayoutParams(-1, -2))
                        } else {
                            cur = post
                            b.addView(Card(context, this@SinglePostFragment, s).build(post), LinearLayout.LayoutParams(-1, -2))
                        }
                    }
                }
            }
            fragmentView = sv
            return sv
        }
    }

    // ---------------------------------------------------------------- the tab

    class PostsFragment : BaseFragment(), Card.Host {
        private var follow: PostList? = null
        private var pub: PostList? = null
        private var tabs: Array<TextView>? = null
        private var underline: View? = null
        private var cur = 0
        private val h = Handler(Looper.getMainLooper())
        private var resumed = false
        private val ticker = object : Runnable {
            override fun run() {
                if (!resumed) return
                (if (cur == 0) follow else pub)?.poll()
                h.postDelayed(this, 60_000L)
            }
        }

        override fun fragment(): BaseFragment? = this
        override fun onRemoved(id: Long) { follow?.remove(id); pub?.remove(id) }
        override fun openComments(post: JsonObject, onCount: (Int) -> Unit) {
            val s = (if (cur == 0) follow else pub)?.sess ?: PnCtx.cur
            showComments(this, s, post, onCount)
        }

        override fun isSwipeBackEnabled(event: MotionEvent?): Boolean = false

        override fun createView(context: Context): View {
            PnVirtualAccount.ensureCtx()
            val root = FrameLayout(context)
            root.setBackgroundColor(col(Theme.key_windowBackgroundWhite))
            actionBar.setTitle(title())
            actionBar.setBackgroundColor(col(Theme.key_actionBarDefault))
            actionBar.setTitleColor(col(Theme.key_actionBarDefaultTitle))
            var bottom = try { AndroidUtilities.navigationBarHeight } catch (_: Throwable) { 0 }
            if (!MainTabsHelper.isHidden) bottom += dp(MainTabsHelper.mainTabsHeightWithMargins)
            val top = dp(56) + AndroidUtilities.statusBarHeight
            val stripBox = FrameLayout(context)
            stripBox.layoutDirection = View.LAYOUT_DIRECTION_LTR
            stripBox.setBackgroundColor(col(Theme.key_windowBackgroundWhite))
            val strip = LinearLayout(context)
            strip.orientation = LinearLayout.HORIZONTAL
            val labels = arrayOf(t("Followed", "المتابَعون"), t("Public", "عامة"))
            val tv = Array(2) { TextView(context) }
            for (i in 0..1) {
                tv[i].text = labels[i]
                tv[i].setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15f)
                tv[i].setTypeface(AndroidUtilities.bold())
                tv[i].gravity = Gravity.CENTER
                tv[i].setOnClickListener { select(i) }
                strip.addView(tv[i], LinearLayout.LayoutParams(0, dp(44), 1f))
            }
            tabs = tv
            stripBox.addView(strip, FrameLayout.LayoutParams(-1, dp(44)))
            val line = View(context)
            line.setBackgroundColor(col(Theme.key_windowBackgroundWhiteBlueHeader))
            underline = line
            stripBox.addView(line, FrameLayout.LayoutParams(0, dp(3)).also { it.topMargin = dp(41) })
            root.addView(stripBox, FrameLayout.LayoutParams(-1, dp(44)).also { it.topMargin = top })
            val body = FrameLayout(context)
            val f = PostList(context, this, "follow", 0L, bottom + dp(80))
            val p = PostList(context, this, "all", 0L, bottom + dp(80))
            follow = f; pub = p
            body.addView(f.root, FrameLayout.LayoutParams(-1, -1))
            body.addView(p.root, FrameLayout.LayoutParams(-1, -1))
            root.addView(body, FrameLayout.LayoutParams(-1, -1).also { it.topMargin = top + dp(44) })
            val fab = FrameLayout(context)
            val bg = GradientDrawable()
            bg.shape = GradientDrawable.OVAL
            bg.setColor(col(Theme.key_featuredStickers_addButton))
            fab.background = bg
            fab.elevation = dp(4).toFloat()
            val plus = ImageView(context)
            plus.setImageResource(R.drawable.msg_add)
            plus.setColorFilter(Color.WHITE)
            fab.addView(plus, FrameLayout.LayoutParams(dp(26), dp(26), Gravity.CENTER))
            fab.setOnClickListener { Compose(this) { follow?.refresh(false); pub?.refresh(false) }.show() }
            root.addView(fab, FrameLayout.LayoutParams(dp(56), dp(56), Gravity.BOTTOM or Gravity.END).also { it.rightMargin = dp(18); it.leftMargin = dp(18); it.bottomMargin = bottom + dp(16) })
            fragmentView = root
            select(1)
            return root
        }

        private fun select(i: Int) {
            cur = i
            val t0 = tabs ?: return
            for (k in 0..1) t0[k].setTextColor(if (k == i) col(Theme.key_windowBackgroundWhiteBlueHeader) else col(Theme.key_windowBackgroundWhiteGrayText))
            follow?.root?.visibility = if (i == 0) View.VISIBLE else View.GONE
            pub?.root?.visibility = if (i == 1) View.VISIBLE else View.GONE
            val u = underline
            val w = (fragmentView?.width ?: 0).let { if (it > 0) it else (context?.resources?.displayMetrics?.widthPixels ?: 0) } / 2
            if (u != null) {
                val lp = u.layoutParams as FrameLayout.LayoutParams
                lp.width = w
                lp.leftMargin = if (i == 0) 0 else w
                u.layoutParams = lp
            }
            (if (i == 0) follow else pub)?.ensureLoaded()
        }

        override fun onResume() {
            super.onResume()
            resumed = true
            PnVirtualAccount.ensureCtx()
            val s = PnCtx.cur
            follow?.setSession(s); pub?.setSession(s)
            (if (cur == 0) follow else pub)?.let { it.ensureLoaded(); it.poll() }
            h.removeCallbacks(ticker)
            h.postDelayed(ticker, 60_000L)
        }

        override fun onPause() { super.onPause(); resumed = false; h.removeCallbacks(ticker) }

        override fun onActivityResultFragment(requestCode: Int, resultCode: Int, data: Intent?) {
            handleResult(requestCode, resultCode, data)
        }
    }

    // ---------------------------------------------------------------- one account's posts (profile)

    class UserPostsFragment(private val sid: Long, private val title: String) : BaseFragment(), Card.Host {
        private var list: PostList? = null
        override fun fragment(): BaseFragment? = this
        override fun onRemoved(id: Long) { list?.remove(id) }
        override fun openComments(post: JsonObject, onCount: (Int) -> Unit) = showComments(this, list?.sess ?: PnCtx.cur, post, onCount)

        override fun createView(context: Context): View {
            PnVirtualAccount.ensureCtx()
            actionBar.setBackButtonImage(R.drawable.ic_ab_back)
            actionBar.setAllowOverlayTitle(true)
            actionBar.setTitle(title)
            actionBar.setActionBarMenuOnItemClick(object : org.telegram.ui.ActionBar.ActionBar.ActionBarMenuOnItemClick() {
                override fun onItemClick(id: Int) { if (id == -1) finishFragment() }
            })
            val root = FrameLayout(context)
            root.setBackgroundColor(col(Theme.key_windowBackgroundWhite))
            val l = PostList(context, this, "user", sid, dp(24))
            list = l
            root.addView(l.root, FrameLayout.LayoutParams(-1, -1))
            fragmentView = root
            l.ensureLoaded()
            return root
        }

        override fun onResume() { super.onResume(); list?.poll() }
    }
}
