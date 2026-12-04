package desu.inugram.helpers.privatenet

import android.app.AlertDialog
import android.content.Context
import com.google.gson.JsonObject
import org.telegram.messenger.AndroidUtilities
import org.telegram.ui.ActionBar.BaseFragment

/** Followers, following and Reels rows on server accounts' profiles (stock cells, hooked by privatenet-profile-rows.patch). */
object PnProfile {
    class Counts(val followers: Int, val following: Int, val reels: Int)

    private val cache = HashMap<Long, Counts>()
    private val loading = HashSet<Long>()
    private val cacheAt = HashMap<Long, Long>()

    /** Forget fetched counts (a follow push arrived or the connection was re-established). */
    @JvmStatic
    fun invalidate() { cacheAt.clear() }

    /** Server user id for a profile user id, or 0 when the profile is not a server account. */
    @JvmStatic
    fun serverId(userId: Long): Long = if (userId > PnVirtualAccount.ID_BASE) userId - PnVirtualAccount.ID_BASE else 0L

    @JvmStatic
    fun isOn(account: Int, userId: Long): Boolean = PnVirtualAccount.isVirtual(account) && serverId(userId) > 0 && PnVirtualAccount.hasSession()

    private fun t(en: String, a: String) = PnReels.t(en, a)

    @JvmStatic
    fun followersText(userId: Long): String = t("Followers", "المتابِعون")
    @JvmStatic
    fun followingText(userId: Long): String = t("Following", "يتابع")
    @JvmStatic
    fun reelsText(userId: Long): String = t("Reels", "ريلز")

    @JvmStatic
    fun followersValue(userId: Long): String = cache[serverId(userId)]?.followers?.toString() ?: ""
    @JvmStatic
    fun followingValue(userId: Long): String = cache[serverId(userId)]?.following?.toString() ?: ""
    @JvmStatic
    fun reelsValue(userId: Long): String = cache[serverId(userId)]?.reels?.toString() ?: ""

    /** Fetches the counts once per call; onDone runs on the UI thread when they changed. */
    @JvmStatic
    fun refresh(userId: Long, onDone: Runnable) {
        val sid = serverId(userId)
        if (sid <= 0) return
        // counts are kept current by pushes (follow) and invalidated on reconnect: no re-request within a minute
        val at = cacheAt[sid]
        if (at != null && cache[sid] != null && System.currentTimeMillis() - at < 60000) return
        if (!loading.add(sid)) return
        try {
            PnVirtualAccount.ensureCtx()
            val sess = PnCtx.cur
            PnCtx.with(sess) {
                PnClient.requestWhenReady("reel.user", mapOf("user_id" to sid)) { res ->
                    AndroidUtilities.runOnUIThread {
                        loading.remove(sid)
                        if (!PnClient.ok(res)) return@runOnUIThread
                        val c = Counts(res.get("followers")?.asInt ?: 0, res.get("following")?.asInt ?: 0, res.get("reel_count")?.asInt ?: 0)
                        val old = cache[sid]
                        cache[sid] = c
                        cacheAt[sid] = System.currentTimeMillis()
                        if (old == null || old.followers != c.followers || old.following != c.following || old.reels != c.reels) onDone.run()
                    }
                }
            }
        } catch (_: Throwable) { loading.remove(sid) }
    }

    @JvmStatic
    fun openReels(from: BaseFragment, userId: Long) {
        val sid = serverId(userId)
        if (sid > 0) PnReels.openUser(from, sid)
    }

    /** List of followers or following accounts; tapping a row toggles follow. */
    @JvmStatic
    fun openList(from: BaseFragment, userId: Long, followers: Boolean) {
        val sid = serverId(userId)
        val act = from.parentActivity ?: return
        if (sid <= 0) return
        PnVirtualAccount.ensureCtx()
        val sess = PnCtx.cur
        PnCtx.with(sess) {
            PnClient.requestWhenReady(if (followers) "reel.followers" else "reel.following", mapOf("user_id" to sid)) { res ->
                AndroidUtilities.runOnUIThread {
                    if (!PnClient.ok(res)) return@runOnUIThread
                    val arr = res.getAsJsonArray("users")
                    val title = if (followers) followersText(userId) else followingText(userId)
                    if (arr == null || arr.size() == 0) {
                        AlertDialog.Builder(act).setTitle(title).setMessage(t("No accounts yet", "لا توجد حسابات بعد")).setPositiveButton(android.R.string.ok, null).show()
                        return@runOnUIThread
                    }
                    val users = arr.map { it.asJsonObject }
                    fun label(u: JsonObject): String {
                        val nm = u.get("name")?.takeIf { !it.isJsonNull }?.asString?.ifEmpty { null } ?: "?"
                        val un = u.get("username")?.takeIf { !it.isJsonNull }?.asString
                        val mark = if (u.get("me")?.asBoolean == true) "" else if (u.get("following")?.asBoolean == true) "   \u2713 " + followingText(userId) else ""
                        return nm + (if (un.isNullOrEmpty()) "" else "  @$un") + mark
                    }
                    AlertDialog.Builder(act)
                        .setTitle(title)
                        .setItems(users.map { label(it) }.toTypedArray()) { _, i ->
                            val u = users[i]
                            val uid = u.get("id").asLong
                            if (u.get("me")?.asBoolean == true) return@setItems
                            val on = u.get("following")?.asBoolean != true
                            PnCtx.with(sess) {
                                PnClient.requestWhenReady("reel.follow", mapOf("user_id" to uid, "on" to on)) { _ ->
                                    AndroidUtilities.runOnUIThread {
                                        android.widget.Toast.makeText(act as Context, if (on) t("Following", "تتابعه الآن") else t("Unfollowed", "ألغيت المتابعة"), android.widget.Toast.LENGTH_SHORT).show()
                                    }
                                }
                            }
                        }
                        .show()
                }
            }
        }
    }
}
