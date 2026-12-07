package desu.inugram.helpers.privatenet

import com.google.gson.JsonObject
import org.telegram.tgnet.RequestDelegate
import org.telegram.tgnet.RequestDelegateTimestamp
import org.telegram.tgnet.TLObject
import org.telegram.tgnet.TLRPC
import org.telegram.tgnet.Vector
import org.telegram.tgnet.tl.TL_stories
import org.telegram.tgnet.tl.TL_update

/** Stock stories mapped onto the server story.* API: public stories, 1h to 7d, viewer list for the author only. */
object PnStories {
    private val activeUsers = java.util.concurrent.ConcurrentHashMap.newKeySet<Long>()

    /** True when this server account has an active story (from the story feed the app already fetches). */
    @JvmStatic
    fun hasActive(serverId: Long): Boolean = activeUsers.contains(serverId)

    private fun peerUser(serverId: Long): TLRPC.Peer = TLRPC.TL_peerUser().also { it.user_id = PnBridge.userPeerId(serverId) }

    private fun userOf(o: JsonObject?): TLRPC.User? {
        if (o == null) return null
        val id = o.get("id")?.asLong ?: return null
        if (id <= 0) return null
        return PnBridge.makeUser(id, o.get("name")?.asString ?: "", o.get("username")?.takeIf { !it.isJsonNull }?.asString, "")
    }

    private val HOURS = intArrayOf(1, 3, 6, 12, 24, 48, 72, 120, 168)

    private fun capPrefs() = org.telegram.messenger.ApplicationLoader.applicationContext.getSharedPreferences("pn_story", android.content.Context.MODE_PRIVATE)

    /** Live-story limit on this phone: 0 = unlimited (the server keeps its own safety limit). */
    @JvmStatic fun capValue(): Int = capPrefs().getInt("cap", 1000)

    @JvmStatic
    fun capTitle(): String {
        val ar = java.util.Locale.getDefault().language == "ar"
        val v = capValue()
        val s = if (v <= 0) (if (ar) "بلا حد" else "Unlimited") else v.toString()
        return (if (ar) "حد القصص: " else "Story limit: ") + s
    }

    @JvmStatic
    fun applyCap() {
        try {
            val slot = PnVirtualAccount.virtualSlot()
            if (slot < 0) return
            val v = capValue(); val cap = if (v <= 0) Int.MAX_VALUE else v
            val mc = org.telegram.messenger.MessagesController.getInstance(slot)
            mc.storyExpiringLimitDefault = cap; mc.storyExpiringLimitPremium = cap
        } catch (_: Throwable) {}
    }

    /** Picker: 5, 100, 1000, unlimited. The server also keeps a safety limit per user (200 live, 20 per hour at present). */
    @JvmStatic
    fun pickCap(ctx: android.content.Context, done: Runnable) {
        val ar = java.util.Locale.getDefault().language == "ar"
        val vals = intArrayOf(5, 100, 1000, 0)
        val labels = arrayOf("5", "100", "1000", if (ar) "بلا حد" else "Unlimited")
        org.telegram.ui.ActionBar.AlertDialog.Builder(ctx)
            .setTitle(if (ar) "الحد الأقصى للقصص النشطة" else "Most live stories at once")
            .setItems(labels) { _, i -> capPrefs().edit().putInt("cap", vals[i]).apply(); applyCap(); done.run() }
            .setNegativeButton(if (ar) "إلغاء" else "Cancel", null)
            .show()
    }

    /** Asks how long the story stays up (1 hour to 7 days). Blocks the worker thread; returns 0 when canceled. */
    private fun askHours(): Int {
        val ar = java.util.Locale.getDefault().language == "ar"
        val labels = HOURS.map { h ->
            if (h < 24) (if (ar) (if (h == 1) "ساعة واحدة" else "$h ساعات") else (if (h == 1) "1 hour" else "$h hours"))
            else { val d = h / 24; if (ar) (if (d == 1) "يوم واحد" else if (d == 2) "يومان" else "$d أيام") else (if (d == 1) "1 day" else "$d days") }
        }.toTypedArray()
        val latch = java.util.concurrent.CountDownLatch(1)
        val res = java.util.concurrent.atomic.AtomicInteger(0)
        org.telegram.messenger.AndroidUtilities.runOnUIThread {
            try {
                val act = org.telegram.ui.LaunchActivity.instance
                if (act == null) { res.set(24); latch.countDown(); return@runOnUIThread }
                val b = org.telegram.ui.ActionBar.AlertDialog.Builder(act)
                b.setTitle(if (ar) "مدة بقاء القصة" else "Keep the story for")
                b.setItems(labels) { _, i -> res.set(HOURS[i]); latch.countDown() }
                val dlg = b.create()
                dlg.setOnCancelListener { latch.countDown() }
                dlg.show()
            } catch (_: Throwable) { res.set(24); latch.countDown() }
        }
        try { latch.await(300, java.util.concurrent.TimeUnit.SECONDS) } catch (_: InterruptedException) {}
        return res.get()
    }

    private fun hoursFor(period: Int): Int {
        if (period <= 0 || period == Int.MAX_VALUE) return if (period == Int.MAX_VALUE) 168 else 24
        return ((period + 3599) / 3600).coerceIn(1, 168)
    }

    private fun item(o: JsonObject, authorId: Long): TL_stories.StoryItem {
        val si = TL_stories.TL_storyItem()
        si.id = o.get("id").asInt
        si.date = (o.get("ts").asLong / 1000).toInt()
        si.expire_date = (o.get("expires_at").asLong / 1000).toInt()
        si.isPublic = true
        val cap = o.get("caption")?.takeIf { !it.isJsonNull }?.asString ?: ""
        if (cap.isNotEmpty()) { si.caption = cap; si.flags = si.flags or 1 }
        val mine = o.get("mine")?.asBoolean == true
        si.out = mine
        si.dialogId = PnBridge.userPeerId(authorId)
        val mj = o.get("media")?.takeIf { it.isJsonObject }?.asJsonObject
        si.media = (mj?.let { PnMedia.buildMedia(it.toString()) }) ?: TLRPC.TL_messageMediaEmpty()
        if (mine) {
            val v = TL_stories.TL_storyViews()
            v.views_count = o.get("views")?.asInt ?: 0
            v.flags = v.flags or 1
            si.views = v
            si.flags = si.flags or 8
        }
        return si
    }

    private fun peerStories(authorId: Long, list: List<JsonObject>): TL_stories.PeerStories {
        val ps = TL_stories.TL_peerStories()
        ps.peer = peerUser(authorId)
        var maxRead = 0
        for (s in list) {
            val id = s.get("id").asInt
            ps.stories.add(item(s, authorId))
            val read = s.get("mine")?.asBoolean == true || s.get("seen")?.asBoolean == true
            if (read && id > maxRead) maxRead = id
        }
        if (maxRead > 0) { ps.max_read_id = maxRead; ps.flags = ps.flags or 1 }
        return ps
    }

    private fun fail(res: JsonObject, onComplete: RequestDelegate?, ts: RequestDelegateTimestamp?) =
        PnApi.reply(onComplete, ts, null, PnApi.error(PnApi.tgError(PnClient.errorCode(res))))

    private fun each(ids: List<Int>, op: String, onDone: () -> Unit) {
        if (ids.isEmpty()) { onDone(); return }
        val left = java.util.concurrent.atomic.AtomicInteger(ids.size)
        for (i in ids) PnClient.requestWhenReady(op, mapOf("story_id" to i.toLong())) { _ -> if (left.decrementAndGet() == 0) onDone() }
    }

    fun handle(req: TLObject, onComplete: RequestDelegate?, ts: RequestDelegateTimestamp?): Boolean {
        when (req) {
            is TL_stories.TL_stories_canSendStory -> {
                PnApi.reply(onComplete, ts, TLRPC.TL_boolTrue(), null)
                return true
            }
            is TL_stories.TL_stories_sendStory -> {
                val peer = PnApi.resolve(req.peer) ?: return false
                if (peer.type != "user") return false
                val token = PnCtx.cur.token
                if (token == null) {
                    PnApi.reply(onComplete, ts, null, PnApi.error("AUTH_KEY_UNREGISTERED"))
                    return true
                }
                val sess = PnCtx.cur
                Thread {
                    PnCtx.with(sess) ctx@{
                        val err = arrayOf("")
                        val chosenHours = askHours()
                        if (chosenHours <= 0) {
                            PnApi.reply(onComplete, ts, null, PnApi.error("STORY_SEND_CANCELED"))
                            return@ctx
                        }
                        val mid = PnMedia.uploadStoryMedia(token, req.media, err)
                        if (mid == null) {
                            PnApi.reply(onComplete, ts, null, PnApi.error(err[0].ifEmpty { "MEDIA_INVALID" }))
                            return@ctx
                        }
                        val p = mutableMapOf<String, Any?>("media_id" to mid, "hours" to chosenHours)
                        if (!req.caption.isNullOrEmpty()) p["caption"] = req.caption
                        PnClient.requestWhenReady("story.post", p) { res ->
                            if (PnClient.ok(res)) {
                                val so = res.getAsJsonObject("story")
                                val me = PnClient.me
                                val u = TLRPC.TL_updates()
                                u.date = (System.currentTimeMillis() / 1000).toInt()
                                u.seq = 0
                                if (me != null) u.users.add(PnBridge.makeUser(me.id, me.name.ifEmpty { me.number }, me.username, me.number))
                                val idu = TL_update.TL_updateStoryID()
                                idu.id = so.get("id").asInt
                                idu.random_id = req.random_id
                                u.updates.add(idu)
                                val us = TL_stories.TL_updateStory()
                                us.peer = peerUser(me?.id ?: peer.id)
                                us.story = item(so, me?.id ?: peer.id)
                                u.updates.add(us)
                                PnApi.reply(onComplete, ts, u, null)
                            } else fail(res, onComplete, ts)
                        }
                    }
                }.start()
                return true
            }
            is TL_stories.TL_stories_getAllStories -> {
                if (req.next) {
                    val a = TL_stories.TL_stories_allStories()
                    a.count = 0; a.state = req.state ?: ""; a.has_more = false
                    a.stealth_mode = TL_stories.TL_storiesStealthMode()
                    PnApi.reply(onComplete, ts, a, null)
                    return true
                }
                PnClient.requestWhenReady("story.feed", emptyMap()) { res ->
                    if (!PnClient.ok(res)) { fail(res, onComplete, ts); return@requestWhenReady }
                    val a = TL_stories.TL_stories_allStories()
                    a.state = "s" + System.currentTimeMillis()
                    a.has_more = false
                    a.stealth_mode = TL_stories.TL_storiesStealthMode()
                    val seen = HashSet<Long>()
                    activeUsers.clear()
                    res.getAsJsonArray("groups")?.forEach { g ->
                        try { if (g.asJsonObject.getAsJsonArray("stories").size() > 0) activeUsers.add(g.asJsonObject.getAsJsonObject("user").get("id").asLong) } catch (_: Throwable) {}
                        val go = g.asJsonObject
                        val uo = go.getAsJsonObject("user")
                        val uid = uo.get("id").asLong
                        val list = go.getAsJsonArray("stories").map { it.asJsonObject }
                        if (list.isEmpty()) return@forEach
                        a.peer_stories.add(peerStories(uid, list))
                        userOf(uo)?.let { if (seen.add(uid)) a.users.add(it) }
                    }
                    a.count = a.peer_stories.size
                    PnApi.reply(onComplete, ts, a, null)
                }
                return true
            }
            is TL_stories.TL_stories_getPeerStories -> {
                val peer = PnApi.resolve(req.peer) ?: return false
                if (peer.type != "user") return false
                PnClient.requestWhenReady("story.user", mapOf("user_id" to peer.id)) { res ->
                    if (!PnClient.ok(res)) { fail(res, onComplete, ts); return@requestWhenReady }
                    val r = TL_stories.TL_stories_peerStories()
                    val list = res.getAsJsonArray("stories").map { it.asJsonObject }
                    r.stories = peerStories(peer.id, list)
                    userOf(res.getAsJsonObject("user"))?.let { r.users.add(it) }
                    PnApi.reply(onComplete, ts, r, null)
                }
                return true
            }
            is TL_stories.TL_stories_getStoriesByID -> {
                val peer = PnApi.resolve(req.peer) ?: return false
                if (peer.type != "user") return false
                PnClient.requestWhenReady("story.user", mapOf("user_id" to peer.id)) { res ->
                    if (!PnClient.ok(res)) { fail(res, onComplete, ts); return@requestWhenReady }
                    val r = TL_stories.TL_stories_stories()
                    val want = req.id.toSet()
                    res.getAsJsonArray("stories").forEach {
                        val o = it.asJsonObject
                        if (o.get("id").asInt in want) r.stories.add(item(o, peer.id))
                    }
                    r.count = r.stories.size
                    userOf(res.getAsJsonObject("user"))?.let { r.users.add(it) }
                    PnApi.reply(onComplete, ts, r, null)
                }
                return true
            }
            is TL_stories.TL_stories_readStories -> {
                val peer = PnApi.resolve(req.peer) ?: return false
                if (peer.type != "user") return false
                PnClient.requestWhenReady("story.user", mapOf("user_id" to peer.id)) { res ->
                    val ids = if (PnClient.ok(res)) res.getAsJsonArray("stories").map { it.asJsonObject.get("id").asInt }.filter { it <= req.max_id } else emptyList()
                    each(ids, "story.view") { PnApi.reply(onComplete, ts, TLRPC.TL_boolTrue(), null) }
                }
                return true
            }
            is TL_stories.TL_stories_incrementStoryViews -> {
                each(req.id.toList(), "story.view") { PnApi.reply(onComplete, ts, TLRPC.TL_boolTrue(), null) }
                return true
            }
            is TL_stories.TL_stories_deleteStories -> {
                each(req.id.toList(), "story.delete") { PnApi.reply(onComplete, ts, TLRPC.TL_boolTrue(), null) }
                return true
            }
            is TL_stories.TL_stories_getPeerMaxIDs -> {
                PnClient.requestWhenReady("story.feed", emptyMap()) { res ->
                    val maxBy = HashMap<Long, Int>()
                    if (PnClient.ok(res)) res.getAsJsonArray("groups")?.forEach { g ->
                        val go = g.asJsonObject
                        val uid = go.getAsJsonObject("user").get("id").asLong
                        maxBy[uid] = go.getAsJsonArray("stories").maxOfOrNull { it.asJsonObject.get("id").asInt } ?: 0
                    }
                    val out = Vector<TLRPC.TL_recentStory>(TLRPC.TL_recentStory::TLdeserialize)
                    for (ip in req.id) {
                        val p = PnApi.resolve(ip)
                        val rs = TLRPC.TL_recentStory()
                        val m = if (p != null && p.type == "user") maxBy[p.id] ?: 0 else 0
                        if (m > 0) { rs.max_id = m; rs.flags = rs.flags or 2 }
                        out.objects.add(rs)
                    }
                    PnApi.reply(onComplete, ts, out, null)
                }
                return true
            }
            is TL_stories.TL_stories_getStoriesViews -> {
                PnClient.requestWhenReady("story.mine", emptyMap()) { res ->
                    val byId = HashMap<Int, Int>()
                    if (PnClient.ok(res)) res.getAsJsonArray("stories")?.forEach {
                        val o = it.asJsonObject
                        byId[o.get("id").asInt] = o.get("views")?.asInt ?: 0
                    }
                    val r = TL_stories.TL_stories_storyViews()
                    for (i in req.id) {
                        val v = TL_stories.TL_storyViews()
                        v.views_count = byId[i] ?: 0
                        v.flags = v.flags or 1
                        r.views.add(v)
                    }
                    PnApi.reply(onComplete, ts, r, null)
                }
                return true
            }
            is TL_stories.TL_stories_getStoryViewsList -> {
                PnClient.requestWhenReady("story.viewers", mapOf("story_id" to req.id.toLong())) { res ->
                    if (!PnClient.ok(res)) { fail(res, onComplete, ts); return@requestWhenReady }
                    val r = TL_stories.TL_storyViewsList()
                    res.getAsJsonArray("viewers")?.forEach {
                        val o = it.asJsonObject
                        val uo = o.getAsJsonObject("user")
                        val uid = uo.get("id").asLong
                        val v = TL_stories.TL_storyView()
                        v.user_id = PnBridge.userPeerId(uid)
                        v.date = (o.get("ts").asLong / 1000).toInt()
                        r.views.add(v)
                        userOf(uo)?.let { u -> r.users.add(u) }
                    }
                    r.count = res.get("count")?.asInt ?: r.views.size
                    r.views_count = r.count
                    r.next_offset = ""
                    PnApi.reply(onComplete, ts, r, null)
                }
                return true
            }
        }
        return false
    }
}
