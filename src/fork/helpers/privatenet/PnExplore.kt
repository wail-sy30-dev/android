package desu.inugram.helpers.privatenet

import android.content.Context
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import desu.inugram.helpers.dialogs.MainTabsHelper
import org.telegram.messenger.AndroidUtilities
import org.telegram.messenger.ApplicationLoader
import org.telegram.messenger.MessagesController
import org.telegram.ui.ActionBar.BaseFragment
import org.telegram.ui.ActionBar.Theme

/**
 * Explore: public channels and public groups, biggest first. The list lives on the device (per server and account) and is shown
 * instantly; the server keeps it current with explore.add / explore.remove pushes. It is re-requested once after a reconnect,
 * never when the tab is opened and never on a timer. Only public directory fields are stored.
 */
object PnExplore {
    private const val PAGE = 10

    class Section(val items: JsonArray = JsonArray(), var more: Boolean = false)

    @Volatile private var loadedKey = ""
    private var channels = Section()
    private var groups = Section()
    @Volatile var stale = true
    @Volatile var listener: Runnable? = null
    private var busy = false

    private fun prefs() = ApplicationLoader.applicationContext.getSharedPreferences("pn_explore", Context.MODE_PRIVATE)
    private fun key(): String = "x_" + PnCtx.cur.slot + "_" + PnClient.serverUrl.hashCode()

    @JvmStatic
    fun createTab(): BaseFragment {
        PnVirtualAccount.ensureCtx()
        return ExploreFragment()
    }

    /** Called on connect: the next time the screen is visible it re-requests once. */
    @JvmStatic
    fun markStale() { stale = true }

    private fun ensureLoaded() {
        val k = key()
        if (k == loadedKey) return
        // other server or account: nothing from the previous one stays in memory
        channels = Section(); groups = Section()
        loadedKey = k
        stale = true
        try {
            val s = prefs().getString(k, null) ?: return
            val o = JsonParser.parseString(s).asJsonObject
            fun rd(n: String, into: Section) {
                val so = o.getAsJsonObject(n) ?: return
                so.getAsJsonArray("items")?.forEach { into.items.add(it) }
                into.more = so.get("more")?.asBoolean == true
            }
            rd("channels", channels); rd("groups", groups)
            stale = false
        } catch (_: Throwable) {}
    }

    private fun save() {
        try {
            val o = JsonObject()
            fun wr(n: String, s: Section) { val so = JsonObject(); so.add("items", s.items); so.addProperty("more", s.more); o.add(n, so) }
            wr("channels", channels); wr("groups", groups)
            prefs().edit().putString(loadedKey, o.toString()).apply()
        } catch (_: Throwable) {}
    }

    /** Wipe stored data (account removed or signed out). */
    @JvmStatic
    fun clear() { try { prefs().edit().clear().apply() } catch (_: Throwable) {}; channels = Section(); groups = Section(); loadedKey = ""; stale = true }

    private fun sec(kind: String) = if (kind == "group") groups else channels

    private fun fire() { listener?.let { AndroidUtilities.runOnUIThread(it) } }

    private fun slim(o: JsonObject): JsonObject {
        val n = JsonObject()
        for (k in listOf("id", "kind", "title", "username", "about", "members", "verified", "photo")) o.get(k)?.let { if (!it.isJsonNull) n.add(k, it) }
        return n
    }

    private fun sorted(s: Section) {
        val l = s.items.map { it.asJsonObject }.sortedWith(compareByDescending<JsonObject> { it.get("members")?.asLong ?: 0L }.thenByDescending { it.get("id")?.asLong ?: 0L })
        while (s.items.size() > 0) s.items.remove(0)
        l.forEach { s.items.add(it) }
    }

    /** Server push: a public channel/group appeared or changed (explore.add) or went away (explore.remove). */
    @JvmStatic
    fun onPush(obj: JsonObject) {
        ensureLoaded()
        when (obj.get("event")?.asString) {
            "explore.add" -> {
                val it = obj.getAsJsonObject("item") ?: return
                val s = sec(it.get("kind")?.asString ?: "channel")
                val id = it.get("id")?.asLong ?: return
                val idx = s.items.indexOfFirst { x -> x.asJsonObject.get("id")?.asLong == id }
                if (idx >= 0) s.items.set(idx, slim(it)) else {
                    val last = if (s.items.size() > 0) s.items.get(s.items.size() - 1).asJsonObject.get("members")?.asLong ?: 0L else 0L
                    // a small new one beyond the loaded part appears when the user pages further
                    if (!(s.more && (it.get("members")?.asLong ?: 0L) < last)) s.items.add(slim(it))
                }
                sorted(s)
            }
            "explore.remove" -> {
                val id = obj.get("id")?.asLong ?: return
                for (s in listOf(channels, groups)) {
                    val i = s.items.indexOfFirst { x -> x.asJsonObject.get("id")?.asLong == id }
                    if (i >= 0) s.items.remove(i)
                }
            }
            else -> return
        }
        save(); fire()
    }

    /** One request for both sections (first page each). Used for the first fill and once after a reconnect. */
    fun resync() {
        ensureLoaded()
        if (busy) return
        busy = true
        PnVirtualAccount.ensureCtx()
        val sess = PnCtx.cur
        PnCtx.with(sess) {
            PnClient.requestWhenReady("explore.list", mapOf("limit" to PAGE)) { res ->
                AndroidUtilities.runOnUIThread {
                    busy = false
                    if (!PnClient.ok(res)) return@runOnUIThread
                    fun fill(n: String, s: Section) {
                        val so = res.getAsJsonObject(n) ?: return
                        while (s.items.size() > 0) s.items.remove(0)
                        so.getAsJsonArray("items")?.forEach { s.items.add(slim(it.asJsonObject)) }
                        s.more = so.get("has_more")?.asBoolean == true
                    }
                    fill("channels", channels); fill("groups", groups)
                    stale = false
                    save(); fire()
                }
            }
        }
    }

    fun more(kind: String) {
        ensureLoaded()
        val s = sec(kind)
        if (busy || !s.more || s.items.size() == 0) return
        busy = true
        val last = s.items.get(s.items.size() - 1).asJsonObject
        PnVirtualAccount.ensureCtx()
        val sess = PnCtx.cur
        PnCtx.with(sess) {
            PnClient.requestWhenReady("explore.list", mapOf("kind" to kind, "limit" to PAGE, "after_m" to (last.get("members")?.asLong ?: 0L), "after_id" to (last.get("id")?.asLong ?: 0L))) { res ->
                AndroidUtilities.runOnUIThread {
                    busy = false
                    if (!PnClient.ok(res)) return@runOnUIThread
                    val so = res.getAsJsonObject(if (kind == "group") "groups" else "channels") ?: return@runOnUIThread
                    so.getAsJsonArray("items")?.forEach { x ->
                        val id = x.asJsonObject.get("id")?.asLong
                        if (s.items.none { y -> y.asJsonObject.get("id")?.asLong == id }) s.items.add(slim(x.asJsonObject))
                    }
                    s.more = so.get("has_more")?.asBoolean == true
                    save(); fire()
                }
            }
        }
    }

    class ExploreFragment : BaseFragment() {
        private var box: LinearLayout? = null
        private var query = ""
        private fun dp(v: Int) = AndroidUtilities.dp(v.toFloat())
        private fun t(en: String, a: String) = PnReels.t(en, a)
        private fun col(k: Int) = Theme.getColor(k)

        override fun createView(context: Context): View {
            PnVirtualAccount.ensureCtx()
            val root = FrameLayout(context)
            root.setBackgroundColor(col(Theme.key_windowBackgroundWhite))
            // stock-style blue top bar: title, then a rounded search field under it
            val bar = LinearLayout(context)
            bar.orientation = LinearLayout.VERTICAL
            bar.setBackgroundColor(col(Theme.key_actionBarDefault))
            val title = TextView(context)
            title.text = t("Explore channels and groups", "استكشاف القنوات والمجموعات")
            title.setTextColor(col(Theme.key_actionBarDefaultTitle))
            title.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 20f)
            title.setTypeface(AndroidUtilities.bold())
            title.gravity = Gravity.CENTER_VERTICAL
            title.maxLines = 1
            title.ellipsize = android.text.TextUtils.TruncateAt.END
            title.setPadding(dp(20), 0, dp(20), 0)
            bar.addView(title, LinearLayout.LayoutParams(-1, dp(56)))
            val et = android.widget.EditText(context)
            et.hint = t("Search", "بحث")
            et.setHintTextColor(0xB3FFFFFF.toInt())
            et.setTextColor(col(Theme.key_actionBarDefaultTitle))
            et.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 16f)
            et.maxLines = 1
            et.isSingleLine = true
            et.setPadding(dp(16), 0, dp(16), 0)
            val sg = GradientDrawable(); sg.cornerRadius = dp(10).toFloat(); sg.setColor(0x33FFFFFF)
            et.background = sg
            et.addTextChangedListener(object : android.text.TextWatcher {
                override fun beforeTextChanged(x: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun onTextChanged(x: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun afterTextChanged(x: android.text.Editable?) { query = x?.toString()?.trim()?.lowercase() ?: ""; render() }
            })
            bar.addView(et, LinearLayout.LayoutParams(-1, dp(42)).also { it.setMargins(dp(12), 0, dp(12), dp(10)) })
            bar.setPadding(0, AndroidUtilities.statusBarHeight, 0, 0)
            val barH = AndroidUtilities.statusBarHeight + dp(56) + dp(42) + dp(10)
            root.addView(bar, FrameLayout.LayoutParams(-1, barH, Gravity.TOP))
            val sv = ScrollView(context)
            val lin = LinearLayout(context)
            lin.orientation = LinearLayout.VERTICAL
            sv.addView(lin, FrameLayout.LayoutParams(-1, -2))
            var bottom = try { AndroidUtilities.navigationBarHeight } catch (_: Throwable) { 0 }
            if (!MainTabsHelper.isHidden) bottom += dp(MainTabsHelper.mainTabsHeightWithMargins)
            sv.clipToPadding = false
            sv.setPadding(0, 0, 0, bottom)
            root.addView(sv, FrameLayout.LayoutParams(-1, -1).also { it.topMargin = barH })
            box = lin
            fragmentView = root
            return root
        }

        override fun onResume() {
            super.onResume()
            ensureLoaded()
            listener = Runnable { render() }
            render()
            // one request only when nothing is stored yet or after a reconnect
            if (stale && PnVirtualAccount.hasSession()) resync()
        }

        override fun onPause() { super.onPause(); listener = null }

        private fun render() {
            val lin = box ?: return
            lin.removeAllViews()
            val c = lin.context
            lin.addView(header(c, t("Channels", "القنوات"), channels, "channel"))
            lin.addView(row(c, channels, "channel"))
            lin.addView(header(c, t("Public groups", "المجموعات العامة"), groups, "group"))
            lin.addView(row(c, groups, "group"))
        }

        private fun header(c: Context, s: String, sc: Section, kind: String): View {
            val f = LinearLayout(c)
            f.orientation = LinearLayout.HORIZONTAL
            f.gravity = Gravity.CENTER_VERTICAL
            f.setPadding(dp(16), dp(18), dp(16), dp(6))
            val tv = TextView(c)
            tv.text = s
            tv.setTextColor(col(Theme.key_windowBackgroundWhiteBlueHeader))
            tv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15f)
            tv.setTypeface(AndroidUtilities.bold())
            f.addView(tv, LinearLayout.LayoutParams(0, -2, 1f))
            if (sc.more && query.isEmpty()) {
                val b = TextView(c)
                b.text = t("Show more", "عرض المزيد")
                b.setTextColor(col(Theme.key_windowBackgroundWhiteBlueText))
                b.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14f)
                b.setPadding(dp(8), dp(4), dp(8), dp(4))
                b.setOnClickListener { more(kind) }
                f.addView(b, LinearLayout.LayoutParams(-2, -2))
            }
            return f
        }

        private fun row(c: Context, s: Section, kind: String): View {
            val hs = HorizontalScrollView(c)
            hs.isHorizontalScrollBarEnabled = false
            val r = LinearLayout(c)
            r.orientation = LinearLayout.HORIZONTAL
            r.setPadding(dp(8), dp(4), dp(8), dp(8))
            hs.addView(r, FrameLayout.LayoutParams(-2, -2))
            if (s.items.size() == 0 || (query.isNotEmpty() && s.items.none { x -> val o = x.asJsonObject; (o.get("title")?.takeIf { !it.isJsonNull }?.asString ?: "").lowercase().contains(query) || (o.get("username")?.takeIf { !it.isJsonNull }?.asString ?: "").lowercase().contains(query) })) {
                val e = TextView(c)
                e.text = t("Nothing here yet", "لا شيء هنا بعد")
                e.setTextColor(col(Theme.key_windowBackgroundWhiteGrayText))
                e.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14f)
                e.setPadding(dp(8), dp(16), dp(8), dp(16))
                r.addView(e)
                return hs
            }
            val shown = s.items.map { it.asJsonObject }.filter { o ->
                query.isEmpty() || (o.get("title")?.takeIf { !it.isJsonNull }?.asString ?: "").lowercase().contains(query) ||
                    (o.get("username")?.takeIf { !it.isJsonNull }?.asString ?: "").lowercase().contains(query)
            }
            shown.forEach { r.addView(card(c, it)) }
            return hs
        }

        private fun card(c: Context, o: JsonObject): View {
            val name = o.get("title")?.takeIf { !it.isJsonNull }?.asString ?: "?"
            val id = o.get("id")?.asLong ?: 0L
            val un = o.get("username")?.takeIf { !it.isJsonNull }?.asString ?: ""
            val n = o.get("members")?.asLong ?: 0L
            val v = LinearLayout(c)
            v.orientation = LinearLayout.VERTICAL
            v.gravity = Gravity.CENTER_HORIZONTAL
            v.setPadding(dp(6), dp(6), dp(6), dp(6))
            val av = PnAvatarView(c)
            av.setChannel(id, name, o.get("photo")?.asLong ?: 0L)
            v.addView(av, LinearLayout.LayoutParams(dp(64), dp(64)))
            val tv = TextView(c)
            tv.text = name
            tv.setTextColor(col(Theme.key_windowBackgroundWhiteBlackText))
            tv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13f)
            tv.maxLines = 1
            tv.gravity = Gravity.CENTER
            tv.ellipsize = android.text.TextUtils.TruncateAt.END
            v.addView(tv, LinearLayout.LayoutParams(dp(78), -2).also { it.topMargin = dp(6) })
            val sub = TextView(c)
            sub.text = PnReels.count(n.toInt()) + " " + t("members", "عضو")
            sub.setTextColor(col(Theme.key_windowBackgroundWhiteGrayText))
            sub.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11f)
            sub.gravity = Gravity.CENTER
            v.addView(sub, LinearLayout.LayoutParams(dp(78), -2))
            v.setBackgroundResource(android.R.drawable.list_selector_background)
            v.setOnClickListener {
                // the server decides: a channel that went private since this card was stored answers channel_not_found
                if (un.isNotEmpty()) MessagesController.getInstance(PnCtx.cur.slot).openByUserName(un, this, 0)
            }
            return v
        }

        private fun moreCard(c: Context, kind: String): View {
            val v = LinearLayout(c)
            v.orientation = LinearLayout.VERTICAL
            v.gravity = Gravity.CENTER_HORIZONTAL
            v.setPadding(dp(6), dp(6), dp(6), dp(6))
            val circle = TextView(c)
            circle.text = "\u2192"
            circle.gravity = Gravity.CENTER
            circle.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 26f)
            circle.setTextColor(col(Theme.key_featuredStickers_addButton))
            val g = GradientDrawable(); g.shape = GradientDrawable.OVAL; g.setColor(col(Theme.key_windowBackgroundGray))
            circle.background = g
            v.addView(circle, LinearLayout.LayoutParams(dp(64), dp(64)))
            val tv = TextView(c)
            tv.text = t("Show more", "عرض المزيد")
            tv.setTextColor(col(Theme.key_windowBackgroundWhiteBlueText))
            tv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13f)
            tv.gravity = Gravity.CENTER
            v.addView(tv, LinearLayout.LayoutParams(dp(78), -2).also { it.topMargin = dp(6) })
            v.setOnClickListener { more(kind) }
            return v
        }
    }
}
