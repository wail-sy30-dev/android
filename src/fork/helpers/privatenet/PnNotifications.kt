package desu.inugram.helpers.privatenet

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.google.gson.JsonObject
import desu.inugram.helpers.dialogs.MainTabsHelper
import org.telegram.messenger.AndroidUtilities
import org.telegram.ui.ActionBar.BaseFragment
import org.telegram.ui.ActionBar.Theme

/**
 * In-memory copy of the notifications list. Fetched once, then kept current by the server's "reel.notify" push, so opening
 * the tab never re-requests the list. It is only re-fetched after a reconnect (stale) or on first use.
 */
object PnNotifCache {
    @Volatile var list: com.google.gson.JsonArray? = null
    @Volatile var stale = true
    @Volatile var hasMore = false
    @Volatile var loadingMore = false
    @Volatile var listener: Runnable? = null

    @JvmStatic
    fun onPush(o: JsonObject) {
        val l = list ?: return
        val n = JsonObject()
        n.add("kind", o.get("kind")); n.add("reel_id", o.get("reel_id")); n.add("from", o.get("from"))
        if (o.has("thumb")) n.add("thumb", o.get("thumb"))
        if (o.has("text")) n.add("text", o.get("text"))
        n.addProperty("ts", System.currentTimeMillis())
        val grouped = o.get("kind")?.asString.let { it == "like" || it == "follow" }
        if (grouped) { n.addProperty("count", o.get("count")?.takeIf { !it.isJsonNull }?.asInt ?: 1) }
        val out = com.google.gson.JsonArray()
        out.add(n)
        val day = 86_400_000L
        val now = System.currentTimeMillis()
        // a pushed like/follow replaces the same group (same kind and reel, same day) instead of adding a second row
        l.forEach {
            val x = it.asJsonObject
            val same = grouped && x.get("kind")?.asString == o.get("kind")?.asString && (x.get("reel_id")?.asInt ?: 0) == (o.get("reel_id")?.asInt ?: 0) && now / day == (x.get("ts")?.asLong ?: 0L) / day
            if (!same && out.size() < 400) out.add(it)
        }
        list = out
        listener?.let { AndroidUtilities.runOnUIThread(it) }
    }
}

/** Likes, comments and new followers on my reels, as a Telegram-style list. Data: server reel.notifications. */
class PnNotifications(private val inTab: Boolean) : BaseFragment() {
    private lateinit var sess: PnSession
    private var box: LinearLayout? = null
    private var empty: TextView? = null
    private var seenAt = 0L
    private fun prefs() = org.telegram.messenger.ApplicationLoader.applicationContext.getSharedPreferences("pn_notif", Context.MODE_PRIVATE)

    private fun section(c: Context, s: String): View {
        val tv = TextView(c)
        tv.text = s
        tv.setTextColor(col(Theme.key_windowBackgroundWhiteBlueHeader))
        tv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15f)
        tv.setTypeface(AndroidUtilities.bold())
        tv.setBackgroundColor(col(Theme.key_windowBackgroundGray))
        tv.gravity = Gravity.CENTER_VERTICAL
        tv.setPadding(dp(16), 0, dp(16), 0)
        tv.layoutParams = LinearLayout.LayoutParams(-1, dp(36))
        return tv
    }

    private fun dp(v: Int) = AndroidUtilities.dp(v.toFloat())
    private fun t(en: String, a: String) = PnReels.t(en, a)
    private fun col(k: Int) = Theme.getColor(k)

    override fun createView(context: Context): View {
        PnVirtualAccount.ensureCtx()
        sess = PnCtx.cur
        val root = FrameLayout(context)
        root.setBackgroundColor(col(Theme.key_windowBackgroundWhite))
        val title = TextView(context)
        title.text = t("Notifications", "الإشعارات")
        title.setTextColor(col(Theme.key_windowBackgroundWhiteBlackText))
        title.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 20f)
        title.setTypeface(AndroidUtilities.bold())
        title.gravity = Gravity.CENTER_VERTICAL
        title.setPadding(dp(20), AndroidUtilities.statusBarHeight, dp(20), 0)
        root.addView(title, FrameLayout.LayoutParams(-1, dp(56) + AndroidUtilities.statusBarHeight, Gravity.TOP))
        val sv = ScrollView(context)
        val lin = LinearLayout(context)
        lin.orientation = LinearLayout.VERTICAL
        sv.addView(lin, FrameLayout.LayoutParams(-1, -2))
        var bottom = try { AndroidUtilities.navigationBarHeight } catch (_: Throwable) { 0 }
        if (inTab && !MainTabsHelper.isHidden) bottom += dp(MainTabsHelper.mainTabsHeightWithMargins)
        sv.clipToPadding = false
        sv.setPadding(0, 0, 0, bottom)
        root.addView(sv, FrameLayout.LayoutParams(-1, -1).also { it.topMargin = dp(56) + AndroidUtilities.statusBarHeight })
        val e = TextView(context)
        e.text = context.getString(org.telegram.messenger.R.string.PnNotifsEmpty)
        e.setTextColor(col(Theme.key_windowBackgroundWhiteGrayText))
        e.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15f)
        e.gravity = Gravity.CENTER
        e.visibility = View.GONE
        root.addView(e, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER))
        box = lin; empty = e
        // paging: when the scroll nears the end, ask the server for the next page older than the oldest loaded row (one indexed range read)
        sv.viewTreeObserver.addOnScrollChangedListener {
            val child = sv.getChildAt(0) ?: return@addOnScrollChangedListener
            if (PnNotifCache.hasMore && !PnNotifCache.loadingMore && child.bottom - (sv.height + sv.scrollY) < dp(400)) loadMore()
        }
        fragmentView = root
        return root
    }

    override fun onResume() {
        super.onResume()
        seenAt = prefs().getLong("seen", 0L)
        PnNotifCache.listener = Runnable { render(PnNotifCache.list) }
        load()
    }

    override fun onPause() { super.onPause(); PnNotifCache.listener = null; prefs().edit().putLong("seen", System.currentTimeMillis()).apply() }

    private fun render(arr: com.google.gson.JsonArray?) {
        val lin = box ?: return
        lin.removeAllViews()
        val ctx = lin.context
        if (arr == null || arr.size() == 0) { empty?.visibility = View.VISIBLE; return }
        empty?.visibility = View.GONE
        val seen = seenAt
        val fresh = arr.map { it.asJsonObject }.filter { (it.get("ts")?.asLong ?: 0L) > seen }
        val older = arr.map { it.asJsonObject }.filter { (it.get("ts")?.asLong ?: 0L) <= seen }
        if (fresh.isNotEmpty()) { lin.addView(section(ctx, t("New", "جديد"))); fresh.forEach { lin.addView(row(ctx, it, true)) } }
        if (older.isNotEmpty()) { lin.addView(section(ctx, if (fresh.isEmpty()) t("Earlier", "سابقاً") else t("Earlier", "سابقاً"))); older.forEach { lin.addView(row(ctx, it, false)) } }
    }

    private fun load() {
        if (!::sess.isInitialized) return
        val cached = PnNotifCache.list
        if (cached != null && !PnNotifCache.stale) { render(cached); return }
        PnCtx.with(sess) {
            PnClient.requestWhenReady("reel.notifications", mapOf("limit" to 20)) { res ->
                AndroidUtilities.runOnUIThread {
                    if (!PnClient.ok(res)) return@runOnUIThread
                    val arr = res.getAsJsonArray("notifications")
                    PnNotifCache.list = arr ?: com.google.gson.JsonArray()
                    PnNotifCache.stale = false
                    PnNotifCache.hasMore = res.get("has_more")?.asBoolean ?: false
                    render(PnNotifCache.list)
                }
            }
        }
    }

    private fun loadMore() {
        val cur = PnNotifCache.list ?: return
        if (cur.size() == 0 || !::sess.isInitialized) return
        val oldest = cur[cur.size() - 1].asJsonObject.get("ts")?.asLong ?: return
        PnNotifCache.loadingMore = true
        PnCtx.with(sess) {
            PnClient.requestWhenReady("reel.notifications", mapOf("limit" to 20, "before" to oldest)) { res ->
                AndroidUtilities.runOnUIThread {
                    PnNotifCache.loadingMore = false
                    if (!PnClient.ok(res)) return@runOnUIThread
                    val add = res.getAsJsonArray("notifications") ?: com.google.gson.JsonArray()
                    val l = PnNotifCache.list ?: return@runOnUIThread
                    add.forEach { l.add(it) }
                    PnNotifCache.hasMore = res.get("has_more")?.asBoolean ?: false
                    render(l)
                }
            }
        }
    }

    private fun row(c: Context, n: JsonObject, unread: Boolean): View {
        val from = n.getAsJsonObject("from")
        val name = from?.get("name")?.takeIf { !it.isJsonNull }?.asString?.ifEmpty { null } ?: t("Someone", "شخص ما")
        val un = from?.get("username")?.takeIf { !it.isJsonNull }?.asString ?: ""
        val kind = n.get("kind")?.asString ?: ""
        val reelId = n.get("reel_id")?.asInt ?: 0
        val ts = n.get("ts")?.asLong ?: 0L
        val thumb = n.get("thumb")?.takeIf { !it.isJsonNull }?.asString ?: ""
        val r = LinearLayout(c)
        r.orientation = LinearLayout.HORIZONTAL
        r.gravity = Gravity.CENTER_VERTICAL
        r.setPadding(dp(16), dp(10), dp(16), dp(10))
        val av = PnAvatarView(c)
        av.set(from, name)
        r.addView(av, LinearLayout.LayoutParams(dp(48), dp(48)))
        val tx = LinearLayout(c)
        tx.orientation = LinearLayout.VERTICAL
        val l1 = TextView(c)
        l1.setTextColor(col(Theme.key_windowBackgroundWhiteBlackText))
        l1.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 16f)
        l1.setTypeface(AndroidUtilities.bold())
        l1.maxLines = 1
        l1.ellipsize = android.text.TextUtils.TruncateAt.END
        l1.text = if (un.isEmpty() || others > 0) name else "$name  @$un"
        val l2 = TextView(c)
        l2.setTextColor(col(Theme.key_windowBackgroundWhiteGrayText))
        l2.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14f)
        l2.maxLines = 2
        l2.ellipsize = android.text.TextUtils.TruncateAt.END
        val cnt = n.get("count")?.takeIf { !it.isJsonNull }?.asInt ?: 1
        val others = cnt - 1
        val act = if (others > 0 && kind == "like") t("and $others others liked your video", "و$others آخرون أعجبهم الفيديو الخاص بك")
        else if (others > 0 && kind == "follow") t("and $others others followed you", "و$others آخرون تابعوك")
        else when (kind) {
            "like" -> t("liked your video", "أعجبه الفيديو الخاص بك")
            "comment" -> t("commented: ", "علّق: ") + (n.get("text")?.takeIf { !it.isJsonNull }?.asString ?: "")
            "follow" -> t("started following you", "بدأ بمتابعتك")
            else -> ""
        }
        l2.text = act + "  \u00B7  " + PnReels.ago(ts)
        tx.addView(l1); tx.addView(l2)
        r.addView(tx, LinearLayout.LayoutParams(0, -2, 1f).also { it.marginStart = dp(12); it.marginEnd = dp(10) })
        if (kind != "follow") {
            val th = PnThumbView(c, dp(6))
            th.set(thumb)
            r.addView(th, LinearLayout.LayoutParams(dp(44), dp(56)))
        }
        if (unread) r.setBackgroundColor(0x1A2A8BDB) else r.setBackgroundResource(android.R.drawable.list_selector_background)
        val sid = from?.get("id")?.takeIf { !it.isJsonNull }?.asLong ?: 0L
        r.setOnClickListener {
            if (kind == "follow" && others > 0) PnProfile.openList(this, org.telegram.messenger.UserConfig.getInstance(PnCtx.cur.slot).getClientUserId(), true)
            else if (kind == "follow" && sid > 0) presentFragment(PnReelGridFragment(sid, name))
            else if (reelId > 0) PnReels.open(this, reelId)
        }
        return r
    }
}
