package desu.inugram.helpers.privatenet

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import org.telegram.messenger.AndroidUtilities
import org.telegram.messenger.MessagesController

/**
 * Cache-first info for profiles and channels: the stored copy answers at once, the server is asked again in the
 * background only when the copy is older than TTL, and a real change (own edit, server push) marks it stale.
 */
object PnCache {
    const val TTL_MS = 10 * 60 * 1000L

    fun userKey(id: Long) = "u$id"
    fun channelKey(id: Long) = "c$id"

    fun get(key: String): Pair<JsonObject, Long>? {
        val e = PnStore.cacheGet(key) ?: return null
        return try { Pair(JsonParser.parseString(e.first).asJsonObject, e.second) } catch (_: Throwable) { null }
    }

    fun put(key: String, o: JsonObject) = PnStore.cachePut(key, o.toString(), System.currentTimeMillis())

    fun isFresh(ts: Long) = System.currentTimeMillis() - ts < TTL_MS

    /** Own edit of the profile text: patch the stored copy so the next open is already right. */
    fun patchUserAbout(id: Long, about: String) {
        val c = get(userKey(id)) ?: return
        c.first.addProperty("about", about)
        PnStore.cachePut(userKey(id), c.first.toString(), c.second)
    }

    /** The user blocked or unblocked someone: patch the stored copy so the profile is right at once. */
    fun patchUserBlocked(id: Long, blocked: Boolean) {
        val c = get(userKey(id)) ?: return
        c.first.addProperty("blocked", blocked)
        PnStore.cachePut(userKey(id), c.first.toString(), c.second)
    }

    /** The server says this user changed (or the user changed it): keep serving the copy but revalidate on the next open, and refresh an open screen. */
    fun userChanged(id: Long) {
        PnStore.cacheStale(userKey(id))
        refreshOpenUser(PnCtx.slot, id)
    }

    fun channelChanged(id: Long) {
        PnStore.cacheStale(channelKey(id))
        refreshOpenChannel(PnCtx.slot, id)
    }

    fun refreshOpenUser(slot: Int, id: Long) {
        if (slot < 0) return
        AndroidUtilities.runOnUIThread {
            try {
                val mc = MessagesController.getInstance(slot)
                val uid = PnVirtualAccount.ID_BASE + id
                val u = mc.getUser(uid)
                if (u != null && mc.getUserFull(uid) != null) mc.loadFullUser(u, 0, true)
            } catch (_: Throwable) {
            }
        }
    }

    fun refreshOpenChannel(slot: Int, id: Long) {
        if (slot < 0) return
        AndroidUtilities.runOnUIThread {
            try {
                val mc = MessagesController.getInstance(slot)
                val cid = PnBridge.CHANNEL_ID_BASE + id
                if (mc.getChatFull(cid) != null) mc.loadFullChat(cid, 0, true)
            } catch (_: Throwable) {
            }
        }
    }
}
