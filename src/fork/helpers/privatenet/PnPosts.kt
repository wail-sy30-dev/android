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
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.google.gson.JsonArray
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
            val media = post.obj("media")
            val mid = media?.get("id")?.takeIf { !it.isJsonNull }?.asString ?: ""
            if (mid.isNotEmpty()) {
                val mw = (media?.get("w")?.takeIf { !it.isJsonNull }?.asInt ?: 0).coerceAtLeast(1)
                val mh = (media?.get("h")?.takeIf { !it.isJsonNull }?.asInt ?: 0).coerceAtLeast(1)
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
                iv.setOnClickListener { viewImage(mid) }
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

        private fun viewImage(mid: String) {
            val act = host.fragment()?.parentActivity ?: return
            val d = android.app.Dialog(act, android.R.style.Theme_Black_NoTitleBar_Fullscreen)
            val iv = ImageView(act)
            iv.setBackgroundColor(Color.BLACK)
            iv.scaleType = ImageView.ScaleType.FIT_CENTER
            loadImage(sess, mid) { b -> if (b != null) iv.setImageBitmap(b) }
            iv.setOnClickListener { d.dismiss() }
            d.setContentView(iv)
            d.show()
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

    // ---------------------------------------------------------------- compose

    class Compose(private val f: BaseFragment, private val onPosted: () -> Unit) {
        private var sess: PnSession = PnCtx.cur
        private var imageFile: File? = null
        private var imageW = 0
        private var imageH = 0
        private var preview: ImageView? = null
        private var removeBtn: TextView? = null
        private var busy: TextView? = null
        private var posting = false
        private var draft = ""
        private var previewBm: Bitmap? = null
        private var inputRef: EditText? = null
        private var sheetRef: BottomSheet? = null
        private var holderRef: View? = null
        private var toolsRef: View? = null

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
            holder.visibility = if (imageFile != null) View.VISIBLE else View.GONE
            holderRef = holder
            val prev = ImageView(act)
            prev.scaleType = ImageView.ScaleType.CENTER_CROP
            prev.setBackgroundColor(0x11000000)
            prev.outlineProvider = object : android.view.ViewOutlineProvider() {
                override fun getOutline(v: View, o: android.graphics.Outline) { o.setRoundRect(0, 0, v.width, v.height, dp(12).toFloat()) }
            }
            prev.clipToOutline = true
            preview = prev
            previewBm?.let { if (imageFile != null) prev.setImageBitmap(it) }
            holder.addView(prev, FrameLayout.LayoutParams(-1, dp(240)))
            val btns = LinearLayout(act)
            btns.orientation = LinearLayout.HORIZONTAL
            fun roundBtn(res: Int, click: (View) -> Unit): ImageView {
                val v = ImageView(act)
                val g = GradientDrawable()
                g.shape = GradientDrawable.OVAL
                g.setColor(0xB0606060.toInt())
                v.background = g
                v.setImageResource(res)
                v.setColorFilter(Color.WHITE)
                v.scaleType = ImageView.ScaleType.CENTER
                v.setOnClickListener { click(it) }
                btns.addView(v, LinearLayout.LayoutParams(dp(40), dp(40)).also { it.rightMargin = dp(8) })
                return v
            }
            roundBtn(R.drawable.msg_delete) { clearImage() }
            holder.addView(btns, FrameLayout.LayoutParams(-2, -2).also { it.leftMargin = dp(10); it.topMargin = dp(10) })
            root.addView(holder, LinearLayout.LayoutParams(-1, -2).also { it.topMargin = dp(8) })
            val tools = LinearLayout(act)
            tools.orientation = LinearLayout.HORIZONTAL
            tools.gravity = Gravity.CENTER_VERTICAL
            tools.visibility = if (imageFile != null) View.GONE else View.VISIBLE
            toolsRef = tools
            val add = TextView(act)
            add.text = t("Add image", "إضافة صورة")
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
                if (s.isEmpty() && imageFile == null) { toast(act, t("Write something or add an image", "اكتب شيئًا أو أضف صورة")); return@setOnClickListener }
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
                alert.setMaxSelectedPhotos(1, false)
                org.telegram.ui.Components.ChatAttachAlertPhotoLayout.selectedPhotos.clear()
                org.telegram.ui.Components.ChatAttachAlertPhotoLayout.selectedPhotosOrder.clear()
                var done = false
                alert.setDelegate(object : org.telegram.ui.Components.ChatAttachAlert.ChatAttachViewDelegate {
                    override fun didPressedButton(button: Int, arg: Boolean, notify: Boolean, scheduleDate: Int, scheduleRepeatPeriod: Int, effectId: Long, invertMedia: Boolean, forceDocument: Boolean, payStars: Long) {
                        if (button != 7) return
                        val order = org.telegram.ui.Components.ChatAttachAlertPhotoLayout.selectedPhotosOrder
                        val photos = org.telegram.ui.Components.ChatAttachAlertPhotoLayout.selectedPhotos
                        val entry = (if (order.isEmpty()) null else photos[order[0]]) as? org.telegram.messenger.MediaController.PhotoEntry
                        // full53: try the edited file, the original path and the MediaStore uri in turn (a single path failed with "file not found")
                        val cands = ArrayList<android.net.Uri>()
                        fun addFile(p: String?) { if (!p.isNullOrEmpty()) { val fl = File(p); if (fl.exists() && fl.length() > 0) cands.add(android.net.Uri.fromFile(fl)) } }
                        addFile(entry?.imagePath); addFile(entry?.path)
                        if (entry != null && entry.imageId > 0 && !entry.isVideo) cands.add(android.content.ContentUris.withAppendedId(android.provider.MediaStore.Images.Media.EXTERNAL_CONTENT_URI, entry.imageId.toLong()))
                        val path = if (cands.isEmpty()) null else "x"
                        done = true
                        try { alert.dismiss() } catch (_: Throwable) { }
                        org.telegram.ui.Components.ChatAttachAlertPhotoLayout.selectedPhotos.clear()
                        org.telegram.ui.Components.ChatAttachAlertPhotoLayout.selectedPhotosOrder.clear()
                        if (path == null) { AndroidUtilities.runOnUIThread { show() }; return }
                        onImage(cands)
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
            pick.setMaxSelectedPhotos(1, false)
            pick.setDelegate(object : org.telegram.ui.PhotoAlbumPickerActivity.PhotoAlbumPickerActivityDelegate {
                override fun didSelectPhotos(photos: java.util.ArrayList<org.telegram.messenger.SendMessagesHelper.SendingMediaInfo>, notify: Boolean, scheduleDate: Int) {
                    // the picker closes itself after the delegate returns; finishing it here too popped the screen below it (the old crash-out)
                    picked = true
                    val info = photos.firstOrNull()
                    val uri = info?.path?.let { android.net.Uri.fromFile(File(it)) } ?: info?.uri
                    if (uri == null) { AndroidUtilities.runOnUIThread { show() }; return }
                    onImage(uri)
                }
                override fun startPhotoSelectActivity() {}
            })
            f.presentFragment(pick)
        }

        private fun clearImage() {
            previewBm = null
            try { imageFile?.delete() } catch (_: Throwable) { }
            imageFile = null
            holderRef?.visibility = View.GONE
            toolsRef?.visibility = View.VISIBLE
        }

        fun onImage(uri: android.net.Uri) = onImage(listOf(uri))

        fun onImage(uris: List<android.net.Uri>) {
            val act = f.parentActivity ?: return
            Thread {
                try {
                    // first candidate that actually opens and decodes
                    var uri: android.net.Uri? = null
                    for (u in uris) {
                        try {
                            val ob = BitmapFactory.Options()
                            ob.inJustDecodeBounds = true
                            act.contentResolver.openInputStream(u)!!.use { BitmapFactory.decodeStream(it, null, ob) }
                            if (ob.outWidth > 0) { uri = u; break }
                        } catch (_: Throwable) { }
                    }
                    if (uri == null) { toast(act, t("Could not read the image", "تعذر قراءة الصورة")); AndroidUtilities.runOnUIThread { show() }; return@Thread }
                    val o = BitmapFactory.Options()
                    o.inJustDecodeBounds = true
                    act.contentResolver.openInputStream(uri)!!.use { BitmapFactory.decodeStream(it, null, o) }
                    var s = 1
                    while (maxOf(o.outWidth, o.outHeight) / (s * 2) >= 1280) s *= 2
                    val o2 = BitmapFactory.Options()
                    o2.inSampleSize = s
                    var bm = act.contentResolver.openInputStream(uri)!!.use { BitmapFactory.decodeStream(it, null, o2) }
                    if (bm == null) { toast(act, t("Unreadable image", "صورة غير صالحة")); return@Thread }
                    var rot = 0
                    try {
                        act.contentResolver.openInputStream(uri)!!.use {
                            val ex = android.media.ExifInterface(it)
                            rot = when (ex.getAttributeInt(android.media.ExifInterface.TAG_ORIENTATION, 1)) { 6 -> 90; 3 -> 180; 8 -> 270; else -> 0 }
                        }
                    } catch (_: Throwable) { }
                    if (rot != 0) { val m = Matrix(); m.postRotate(rot.toFloat()); bm = Bitmap.createBitmap(bm!!, 0, 0, bm.width, bm.height, m, true) }
                    val out = File(act.cacheDir, "pn_post_img.jpg")
                    out.outputStream().use { bm!!.compress(Bitmap.CompressFormat.JPEG, 86, it) }
                    val w = bm!!.width
                    val h = bm.height
                    AndroidUtilities.runOnUIThread {
                        try { imageFile?.delete() } catch (_: Throwable) { }
                        imageFile = out; imageW = w; imageH = h
                        previewBm = bm
                        show()
                    }
                } catch (_: Throwable) { toast(act, t("Could not read the image", "تعذر قراءة الصورة")); AndroidUtilities.runOnUIThread { show() } }
            }.start()
        }

        private fun publish(text: String, done: (Boolean) -> Unit) {
            val act = f.parentActivity
            val file = imageFile
            val s = sess
            Thread {
                try {
                    var mid: String? = null
                    if (file != null) {
                        val token = s.token
                        if (token == null) { AndroidUtilities.runOnUIThread { toast(act, t("Not signed in", "غير مسجّل الدخول")); done(false) }; return@Thread }
                        val err = arrayOf("")
                        PnCtx.with(s) { mid = PnMedia.uploadLocalFile(token, file, "image/jpeg", "post.jpg", true, imageW, imageH, 0, err) }
                        if (mid == null) { AndroidUtilities.runOnUIThread { toast(act, t("Upload failed", "فشل الرفع") + " " + err[0]); done(false) }; return@Thread }
                    }
                    val p = HashMap<String, Any?>()
                    p["text"] = text
                    if (mid != null) p["media_id"] = mid
                    call(s, "post.create", p) { res ->
                        if (PnClient.ok(res)) {
                            try { file?.delete() } catch (_: Throwable) { }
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
