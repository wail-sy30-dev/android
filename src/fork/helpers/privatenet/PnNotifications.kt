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

/** Likes, comments and new followers on my reels, as a Telegram-style list. Data: server reel.notifications. */
class PnNotifications(private val inTab: Boolean) : BaseFragment() {
    private lateinit var sess: PnSession
    private var box: LinearLayout? = null
    private var empty: TextView? = null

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
        fragmentView = root
        return root
    }

    override fun onResume() { super.onResume(); load() }

    private fun load() {
        if (!::sess.isInitialized) return
        PnCtx.with(sess) {
            PnClient.requestWhenReady("reel.notifications", mapOf("limit" to 100)) { res ->
                AndroidUtilities.runOnUIThread {
                    if (!PnClient.ok(res)) return@runOnUIThread
                    val arr = res.getAsJsonArray("notifications")
                    val lin = box ?: return@runOnUIThread
                    lin.removeAllViews()
                    val ctx = lin.context
                    if (arr == null || arr.size() == 0) { empty?.visibility = View.VISIBLE; return@runOnUIThread }
                    empty?.visibility = View.GONE
                    arr.forEach { lin.addView(row(ctx, it.asJsonObject)) }
                }
            }
        }
    }

    private fun row(c: Context, n: JsonObject): View {
        val from = n.getAsJsonObject("from")
        val name = from?.get("name")?.takeIf { !it.isJsonNull }?.asString?.ifEmpty { null } ?: t("Someone", "شخص ما")
        val kind = n.get("kind")?.asString ?: ""
        val reelId = n.get("reel_id")?.asInt ?: 0
        val ts = n.get("ts")?.asLong ?: 0L
        val r = LinearLayout(c)
        r.orientation = LinearLayout.HORIZONTAL
        r.gravity = Gravity.CENTER_VERTICAL
        r.setPadding(dp(16), dp(10), dp(16), dp(10))
        val av = TextView(c)
        val g = GradientDrawable(); g.shape = GradientDrawable.OVAL
        val colors = intArrayOf(0xFFE56555.toInt(), 0xFFF28C48.toInt(), 0xFF8E85EE.toInt(), 0xFF76C84D.toInt(), 0xFF5FBED5.toInt(), 0xFF549CDD.toInt(), 0xFFF2749A.toInt())
        g.setColor(colors[Math.abs(name.hashCode()) % colors.size])
        av.background = g
        av.gravity = Gravity.CENTER
        av.setTextColor(Color.WHITE)
        av.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 18f)
        av.text = name.trim().take(1).uppercase()
        r.addView(av, LinearLayout.LayoutParams(dp(46), dp(46)))
        val tx = LinearLayout(c)
        tx.orientation = LinearLayout.VERTICAL
        val l1 = TextView(c)
        l1.setTextColor(col(Theme.key_windowBackgroundWhiteBlackText))
        l1.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 16f)
        l1.setTypeface(AndroidUtilities.bold())
        l1.maxLines = 1
        l1.text = name
        val l2 = TextView(c)
        l2.setTextColor(col(Theme.key_windowBackgroundWhiteGrayText))
        l2.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14f)
        l2.maxLines = 2
        l2.text = when (kind) {
            "like" -> t("liked your reel", "أعجبه الريل الخاص بك")
            "comment" -> t("commented: ", "علّق: ") + (n.get("text")?.takeIf { !it.isJsonNull }?.asString ?: "")
            "follow" -> t("started following you", "بدأ بمتابعتك")
            else -> ""
        }
        tx.addView(l1); tx.addView(l2)
        r.addView(tx, LinearLayout.LayoutParams(0, -2, 1f).also { it.marginStart = dp(14); it.marginEnd = dp(10) })
        val tm = TextView(c)
        tm.setTextColor(col(Theme.key_windowBackgroundWhiteGrayText))
        tm.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13f)
        tm.text = PnReels.ago(ts)
        r.addView(tm)
        r.setBackgroundResource(android.R.drawable.list_selector_background)
        if (reelId > 0) r.setOnClickListener { PnReels.open(this, reelId) }
        return r
    }
}
