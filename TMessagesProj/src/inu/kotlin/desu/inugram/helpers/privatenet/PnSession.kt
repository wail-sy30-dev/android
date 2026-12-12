package desu.inugram.helpers.privatenet

import android.content.Context
import android.os.Handler
import android.os.Looper
import com.google.gson.Gson
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import org.telegram.messenger.ApplicationLoader
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * Protocol layer over PnWs for the aboOthmanGram private network.
 * Speaks the JSON protocol documented in the server's PROTOCOL.md:
 * requests carry an incrementing id, responses echo it, events arrive
 * without one. Persists the server URL and session token so a reconnect
 * resumes silently with auth.resume.
 */
class PnSession(var slot: Int) {

    var listener: PnClient.Events? = null

    var me: PnClient.PnUser? = null
        private set

    fun updateMe(u: PnClient.PnUser) { me = u }
    /** Cached per account in prefs so the admin settings rows show right away, before the socket resumes. */
    var isAdmin: Boolean = if (slot >= 0 && PnClient.prefs.getString("acct_${slot}_token", null) != null)
        PnClient.prefs.getBoolean("acct_${slot}_admin", false) else false
        private set(v) {
            field = v
            if (slot >= 0) PnClient.prefs.edit().putBoolean("acct_${slot}_admin", v).apply()
        }
    /** Same caching pattern as isAdmin: server sends tg_migrate in auth responses (full58). */
    var tgMigrate: Boolean = if (slot >= 0 && PnClient.prefs.getString("acct_${slot}_token", null) != null)
        PnClient.prefs.getBoolean("acct_${slot}_tgmig", false) else false
        private set(v) {
            field = v
            if (slot >= 0) PnClient.prefs.edit().putBoolean("acct_${slot}_tgmig", v).apply()
        }
    val isConnected: Boolean get() = ws != null

    /** True once the socket is open and the session token was accepted. */
    @Volatile
    var isReady: Boolean = false
        private set
    private val waiting = java.util.ArrayList<Runnable>()

    /** Run [cb] with the response once the session is ready (connects if needed); fails after ~15 s. */
    fun requestWhenReady(type: String, params: Map<String, Any?> = emptyMap(), cb: (JsonObject) -> Unit) {
        if (isReady) {
            request(type, params, cb)
            return
        }
        var fired = false
        val run = Runnable {
            if (fired) return@Runnable
            fired = true
            if (isReady) request(type, params, cb) else cb(errObj("not_connected"))
        }
        main.post {
            synchronized(waiting) { waiting.add(run) }
            connect()
            main.postDelayed({
                synchronized(waiting) { waiting.remove(run) }
                run.run()
            }, 15_000)
        }
    }

    @Volatile
    private var syncing = false
    private val syncReset = Runnable { setSyncing(false) }

    /** Stock connection state shown in the chat-list header: 1 connecting, 3 connected, 5 updating. */
    fun connState(): Int = if (ws == null || !isReady) 1 else if (syncing) 5 else 3

    fun notifyConn() {
        main.post {
            try {
                if (slot >= 0) org.telegram.messenger.NotificationCenter.getInstance(slot)
                    .postNotificationName(org.telegram.messenger.NotificationCenter.didUpdateConnectionState)
            } catch (_: Throwable) {
            }
        }
    }

    private fun setSyncing(v: Boolean) {
        syncing = v
        main.removeCallbacks(syncReset)
        if (v) main.postDelayed(syncReset, 25000)
        notifyConn()
    }

    private fun setReady(v: Boolean) {
        isReady = v
        notifyConn()
        if (v) {
            val list = synchronized(waiting) { ArrayList(waiting).also { waiting.clear() } }
            for (r in list) main.post(r)
        }
    }

    private val gson = Gson()
    private val prefs = PnClient.prefs
    private val main = Handler(Looper.getMainLooper())

    private var ws: PnWs? = null
    private val nextId = AtomicInteger(1)
    private val pending = ConcurrentHashMap<Int, (JsonObject) -> Unit>()
    private var reconnectAttempts = 0
    private var manualClose = false

    private val serverUrl: String get() {
        val main = PnClient.serverUrl
        // After two failed attempts alternate with the pre-rename address.
        return if (main == PnClient.DEFAULT_SERVER_URL && reconnectAttempts % 4 in 2..3) PnClient.FALLBACK_SERVER_URL else main
    }

    private var tokenMem: String? = if (slot >= 0) prefs.getString("acct_${slot}_token", null) else null
    var token: String?
        get() = tokenMem
        set(v) {
            tokenMem = v
            if (slot >= 0) prefs.edit().putString("acct_${slot}_token", v).apply()
        }

    /** Give a pending (just signed in) session its account slot and persist its token. */
    fun bindSlot(newSlot: Int) {
        slot = newSlot
        token = tokenMem
    }

    val isSignedIn: Boolean get() = token != null

    // pending stock-login state (see PnStockLogin)
    var loginCode: String? = null
    /** true when the server delivers the code out of band (support chat) and did not return it */
    var codeHidden: Boolean = false
    var loginNumber: String = ""
    var loginIsNew: Boolean = false
    var loginName: String = ""
    var loginHint: String = ""

    // ---- connection ----

    private var resumeHooked = false
    private var lastResumeSync = 0L
    private var pausedAt = 0L

    /** Cheap catch-up: the channel list (drops deleted/kicked channels) plus the newest 30 posts of the chat that was open. About 40 rows read, 0 writes. */
    private fun cheapResumeSync() {
        request("channel.my") { cr ->
            if (PnClient.ok(cr)) {
                val chans = ArrayList<PnClient.PnChannel>()
                PnStore.inTx {
                    cr.getAsJsonArray("channels")?.forEach {
                        val c = PnClient.parseChannel(it.asJsonObject)
                        PnStore.saveChannel(c)
                        chans.add(c)
                    }
                }
                try {
                    val alive = chans.map { it.id }.toHashSet()
                    for (lc in PnStore.allChannels()) if (!lc.role.isNullOrEmpty() && lc.id !in alive) PnBridge.dropChannel(lc.id)
                } catch (_: Throwable) {}
                PnBridge.sync()
                val need = ptsPlan(chans)
                if (need.isNotEmpty()) channelDiff(need)
            }
        }
        val t = PnResume.type ?: return
        val id = PnResume.id
        val params: Map<String, Any?> = if (t == "channel") mapOf("channel" to id, "limit" to 30) else mapOf("peer" to id, "limit" to 30)
        request(if (t == "channel") "channel.history" else "msg.history", params) { hr ->
            if (PnClient.ok(hr)) {
                val ids = HashSet<Long>()
                PnStore.inTx {
                    hr.getAsJsonArray("messages")?.forEach {
                        val m = PnClient.parseMessage(it.asJsonObject)
                        ids.add(m.id)
                        PnStore.saveMessage(m)
                    }
                    PnStore.reconcile(t, id, ids, 30)
                    PnStore.noteNewestPage(t, id, ids)
                }
                PnFresh.mark(t, id)
            }
        }
    }

    /** full43: when the app comes back to the foreground, catch up on deletes/edits/membership missed meanwhile (same reads as a reconnect, at most once a minute). */
    private fun hookResume() {
        if (resumeHooked) return
        resumeHooked = true
        try {
            (org.telegram.messenger.ApplicationLoader.applicationContext as? android.app.Application)?.registerActivityLifecycleCallbacks(object : android.app.Application.ActivityLifecycleCallbacks {
                override fun onActivityResumed(a: android.app.Activity) {
                    val now = System.currentTimeMillis()
                    val away = now - pausedAt
                    if (away < 60_000L || now - lastResumeSync < 240_000L) return
                    lastResumeSync = now
                    if (ws == null) { connect(); return }
                    if (isReady && token != null && !syncing) cheapResumeSync()
                }
                override fun onActivityCreated(a: android.app.Activity, b: android.os.Bundle?) {}
                override fun onActivityStarted(a: android.app.Activity) {}
                override fun onActivityPaused(a: android.app.Activity) { pausedAt = System.currentTimeMillis() }
                override fun onActivityStopped(a: android.app.Activity) {}
                override fun onActivitySaveInstanceState(a: android.app.Activity, b: android.os.Bundle) {}
                override fun onActivityDestroyed(a: android.app.Activity) {}
            })
        } catch (_: Throwable) {}
    }

    internal fun hostedConnectionReady(): Boolean = isReady && ws?.verifiedOfficialTls == true

    fun sendBinary(data: ByteArray): Boolean { val w = ws ?: return false; if (!isReady) return false; w.sendBinary(data); return true }

    fun connect() {
        // full43: no client-initiated resume sync (server-signal only)
        if (ws != null || serverUrl.isEmpty()) return
        manualClose = false
        var self: PnWs? = null
        val socket = PnWs(serverUrl, object : PnWs.Listener {
            override fun onOpen() {
                // v14.2 (M1): a socket that is no longer the current one must not act (it would flip state of the live one)
                if (ws !== self) { try { self?.close() } catch (_: Throwable) {}; return }
                reconnectAttempts = 0
                main.post { PnCtx.with(this@PnSession) { listener?.onConnectionChanged(true) } }
                val t = token
                PnRevoke.flush(this@PnSession)
                if (t != null) request("auth.resume", mapOf("token" to t, "device" to ("AboOthmanGram " + android.os.Build.MANUFACTURER + " " + android.os.Build.MODEL))) { res -> handleResume(res) }
                else main.post { setReady(true) } // no account yet: the open socket is enough for auth.request_code / auth.sign_in
            }

            override fun onMessage(text: String) { if (ws === self) safeRun("dispatch") { dispatch(text) } }
            override fun onBinary(data: ByteArray) { if (ws === self) safeRun("binary") { PnRelayAudio.onFrame(data) } }

            override fun onClosed(reason: String) {
                // v14.2 (M1): a late close from an OLD socket (ws already replaced by a newer one) is ignored
                if (ws != null && ws !== self) return
                ws = null
                isReady = false
                PnFresh.clear()
                notifyConn()
                for ((_, cb) in pending) cb(errObj("disconnected"))
                pending.clear()
                main.post { PnCtx.with(this@PnSession) { listener?.onConnectionChanged(false) } }
                if (!manualClose) scheduleReconnect()
            }
        })
        self = socket
        ws = socket
        socket.connect()
    }

    fun disconnect() {
        manualClose = true
        ws?.close()
        ws = null
    }

    fun signOut() {
        try { PnNotifCache.clearFor(me?.id ?: 0L) } catch (_: Throwable) {}
        tokenMem = null
        if (slot >= 0) prefs.edit().remove("acct_${slot}_token").apply()
        me = null
        isAdmin = false
        tgMigrate = false
        isReady = false
        disconnect()
    }

    private fun scheduleReconnect() {
        reconnectAttempts++
        val delayMs = minOf(5_000L, 500L shl minOf(reconnectAttempts, 4))
        main.postDelayed({ if (!manualClose && ws == null) connect() }, delayMs)
    }

    /** Persist token + profile from a successful auth.sign_in response. */
    fun saveSessionFromResponse(res: JsonObject) {
        if (!PnClient.ok(res)) return
        res.get("token")?.asString?.let { token = it }
        me = PnClient.parseUser(res.getAsJsonObject("user"))
        isAdmin = res.get("is_admin")?.asBoolean ?: false
        tgMigrate = res.get("tg_migrate")?.asBoolean ?: false
        PnVirtualAccount.ensure()
        setReady(true)
        syncFromServer()
    }

    /** Update the cached profile after user.set_username / user.set_name. */
    fun refreshMe(username: String? = null, name: String? = null) {
        me = me?.copy(
            username = username ?: me?.username,
            name = name ?: me?.name ?: "",
        )
    }

    private fun handleResume(res: JsonObject) {
        if (res.get("ok").asBoolean) {
            me = PnClient.parseUser(res.getAsJsonObject("user"))
            isAdmin = res.get("is_admin")?.asBoolean ?: false
            tgMigrate = res.get("tg_migrate")?.asBoolean ?: false
            PnVirtualAccount.ensure()
            setReady(true)
            try {
                val myId = me?.id ?: 0L
                if (myId != 0L) request("user.get", mapOf("ids" to listOf(myId))) { ur ->
                    val u = if (ur.get("ok")?.asBoolean == true) ur.getAsJsonArray("users")?.firstOrNull()?.asJsonObject else null
                    PnClient.parseUser(u)?.let { fresh ->
                        me = fresh
                        PnVirtualAccount.ensure()
                    }
                }
            } catch (_: Throwable) {
            }
            syncFromServer()
            try { PnGroupCall.onResumed(this); PnRelayAudio.onResumed(this); PnCall.onResumed(this) } catch (_: Throwable) {}
        } else if (res.getAsJsonObject("error")?.get("code")?.asString == "bad_token") {
            token = null // session gone on the server: really sign this account out of the app
            PnApi2.localLogout()
        }
    }

    // ---- requests ----

    /** Lists, maps and arrays go out as real JSON (full45/46); anything else as text. */
    private fun toJsonEl(v: Any?): com.google.gson.JsonElement = when (v) {
        null -> com.google.gson.JsonNull.INSTANCE
        is com.google.gson.JsonElement -> v
        is String -> com.google.gson.JsonPrimitive(v)
        is Number -> com.google.gson.JsonPrimitive(v)
        is Boolean -> com.google.gson.JsonPrimitive(v)
        is Map<*, *> -> JsonObject().also { o -> for ((kk, vv) in v) o.add(kk.toString(), toJsonEl(vv)) }
        is Collection<*> -> com.google.gson.JsonArray().also { a -> for (x in v) a.add(toJsonEl(x)) }
        is LongArray -> com.google.gson.JsonArray().also { a -> for (x in v) a.add(x) }
        is IntArray -> com.google.gson.JsonArray().also { a -> for (x in v) a.add(x) }
        else -> com.google.gson.JsonPrimitive(v.toString())
    }

    fun request(type: String, params: Map<String, Any?> = emptyMap(), cb: (JsonObject) -> Unit) {
        val socket = ws
        if (socket == null || (type.startsWith("hosted.") && (!isReady || !socket.verifiedOfficialTls))) {
            safeRun("cb:$type") { cb(errObj("not_connected")) }
            return
        }
        val id = nextId.getAndIncrement()
        // v14.2 (H3): one broken/null field in a reply must never take the whole app down. The callback runs inside a catch-all.
        val wrapped: (JsonObject) -> Unit = { r -> main.post { safeRun("cb:$type") { PnCtx.with(this) { cb(r) } } } }
        pending[id] = wrapped
        val sentAt = System.currentTimeMillis()
        val obj = JsonObject()
        obj.addProperty("id", id)
        obj.addProperty("type", type)
        for ((k, v) in params) {
            when (v) {
                is String -> obj.addProperty(k, v)
                is Number -> obj.addProperty(k, v)
                is Boolean -> obj.addProperty(k, v)
                null -> obj.add(k, null)
                is com.google.gson.JsonElement -> obj.add(k, v)
                // full45: a List/array must go out as a JSON array. It used to be sent as the text "[1, 2]", which the server rejects (bad_request): that was why deletes never worked
                is Collection<*>, is Map<*, *> -> obj.add(k, toJsonEl(v))
                is LongArray -> { val ja = com.google.gson.JsonArray(); for (x in v) ja.add(x); obj.add(k, ja) }
                is IntArray -> { val ja = com.google.gson.JsonArray(); for (x in v) ja.add(x); obj.add(k, ja) }
                else -> obj.addProperty(k, v.toString())
            }
        }
        socket.send(obj.toString())
        // v14.2 (M2): every request gets a timeout (auth 20 s as before, the rest 45 s), so a half-open connection can never leave a screen or callback waiting forever.
        main.postDelayed({
            val p = pending.remove(id)
            if (p != null) {
                p(errObj("timeout"))
                // nothing at all came back since this request went out: after two such timeouts in a row the socket is dead, so reconnect
                if (lastRx < sentAt) {
                    if (++timeoutStreak >= 2) { timeoutStreak = 0; if (ws === socket) try { socket.close(1000, "timeout") } catch (_: Throwable) {} }
                }
            }
        }, if (type.startsWith("auth.")) 20_000L else 45_000L)
    }

    @Volatile private var lastRx = 0L
    @Volatile private var timeoutStreak = 0

    /** v14.2 (H3): runs a callback; any Throwable is logged and swallowed instead of crashing the process. */
    private fun safeRun(tag: String, f: () -> Unit) {
        try { f() } catch (t: Throwable) { android.util.Log.e("PnSession", "guarded $tag: ${t.javaClass.simpleName}: ${t.message}", t) }
    }

    private fun dispatch(text: String) {
        val obj = try {
            gson.fromJson(text, JsonObject::class.java)
        } catch (_: Exception) {
            return
        }
        lastRx = System.currentTimeMillis(); timeoutStreak = 0
        if (obj == null) return
        if (obj.has("event")) {
            main.post { safeRun("event") { PnCtx.with(this) { deliverEvent(obj) } } }
            return
        }
        val id = try { obj.get("id")?.takeIf { it.isJsonPrimitive }?.asInt } catch (_: Throwable) { null } ?: return
        pending.remove(id)?.invoke(obj)
    }

    // ---- full60: Telegram-style channel difference sync (pts) ----
    @Volatile private var replaying = false
    private val diffAt = ConcurrentHashMap<Long, Long>()

    private fun eventChannelId(obj: JsonObject): Long {
        val c = obj.get("channel") ?: return 0L
        return try { if (c.isJsonObject) c.asJsonObject.get("id").asLong else c.asLong } catch (_: Throwable) { 0L }
    }

    /** Live event carrying a pts: advance the stored counter; a skipped number means a missed event, so ask the server for the difference. */
    private fun notePtsFromEvent(obj: JsonObject) {
        try {
            val pts = obj.get("pts")?.takeIf { !it.isJsonNull }?.asLong ?: return
            val cid = eventChannelId(obj)
            if (cid <= 0L) return
            if (!PnStore.noteLivePts(cid, pts) && !replaying) {
                val now = System.currentTimeMillis()
                if (now - (diffAt[cid] ?: 0L) > 5_000L) { diffAt[cid] = now; channelDiff(listOf(cid)) }
            }
        } catch (_: Throwable) {}
    }

    /** One batched request: the server returns the channel events missed since our stored pts. Gap, error or an old server fall back to a history refetch. */
    private fun channelDiff(ids: List<Long>) {
        val items = ArrayList<Map<String, Any?>>()
        for (id in ids.take(50)) {
            val p = PnStore.channelPts(id)
            if (p > 0L) items.add(mapOf("channel" to id, "pts" to p))
        }
        if (items.isEmpty()) return
        request("channel.diff", mapOf("items" to items)) { res ->
            if (!PnClient.ok(res)) {
                for (it in items) prefetchChannel(it["channel"] as Long, true)
                return@request
            }
            res.getAsJsonArray("results")?.forEach { e ->
                try {
                    val r = e.asJsonObject
                    val cid = r.get("channel").asLong
                    val newPts = r.get("pts")?.takeIf { x -> !x.isJsonNull }?.asLong ?: 0L
                    if (r.get("error") != null || r.get("gap")?.asBoolean == true) {
                        if (newPts > 0L) PnStore.setChannelPts(cid, newPts)
                        prefetchChannel(cid, true)
                    } else {
                        replaying = true
                        try {
                            r.getAsJsonArray("events")?.forEach { ev -> try { deliverEvent(ev.asJsonObject) } catch (_: Throwable) {} }
                        } finally { replaying = false }
                        if (newPts > 0L) PnStore.setChannelPts(cid, newPts)
                    }
                } catch (_: Throwable) {}
            }
            PnBridge.sync()
        }
    }

    /** From a channel.my list: baseline unknown pts, collect channels whose server pts moved past ours. Returns the ids to diff. */
    private fun ptsPlan(chans: List<PnClient.PnChannel>): List<Long> {
        val need = ArrayList<Long>()
        for (c in chans) {
            if (c.pts <= 0L) continue
            val cur = PnStore.channelPts(c.id)
            if (cur == 0L) PnStore.setChannelPts(c.id, c.pts)
            else if (c.pts > cur) need.add(c.id)
        }
        return need
    }

    private fun deliverEvent(obj: JsonObject) {
        val l = listener
        notePtsFromEvent(obj)
        when (obj.get("event").asString) {
            "msg.new" -> {
                val m = PnClient.parseMessage(obj.getAsJsonObject("message"))
                m.from?.let { u -> PnStore.saveUser(u) }
                PnStore.saveMessage(m)
                l?.onNewMessage(m)
                PnBridge.onIncoming(m)
            }
            "stars.changed" -> PnStars.onChanged(slot)
            "reel.notify" -> {
                if (obj.get("kind")?.asString == "follow") PnProfile.invalidate()
                PnReels.onNotify(slot, obj)
            }
            "reel.notify.remove" -> PnNotifCache.onRemove(obj)
            "story.new" -> {
                // someone posted a story: let the stock stories bar reload now instead of on a timer
                try { org.telegram.messenger.MessagesController.getInstance(slot).getStoriesController().loadStories() } catch (_: Throwable) {}
            }
            "explore.add", "explore.remove" -> PnExplore.onPush(obj)
            "call.incoming", "call.ringing", "call.accepted", "call.confirmed", "call.ended" -> PnCall.onPush(obj.get("event").asString, obj)
            "gcall.participants" -> PnGroupCall.onPush(obj)
            "gcall.started" -> PnGroupCall.onState(obj, true)
            "gcall.ended" -> PnGroupCall.onState(obj, false)
            "gcall.relay_drop" -> PnRelayAudio.onDrop(obj.get("reason")?.asString ?: "?")
            "gift.received" -> PnStars.onGiftReceived(slot, me?.id ?: 0L)
            "channel.msg.new" -> {
                val ch = obj.getAsJsonObject("channel")
                val m = PnClient.parseMessage(obj.getAsJsonObject("message"))
                val c = PnClient.parseChannel(ch)
                PnStore.saveChannel(c)
                PnStore.saveMessage(m)
                // full59: posts arriving for a channel we hold no role for means our membership state is stale
                if (c.role.isNullOrEmpty()) PnBridge.membershipSync()
                l?.onNewChannelMessage(m, c)
                PnBridge.onIncoming(m)
            }
            "channel.updated" -> {
                val c = PnClient.parseChannel(obj.getAsJsonObject("channel"))
                PnStore.saveChannel(c)
                if (c.role.isNullOrEmpty()) PnBridge.membershipSync()
                PnBridge.onChannelChanged(c.id)
                PnCache.channelChanged(c.id)
            }
            "channel.member" -> {
                // full59: server pushed our membership (role inside the event); heals Join-bar/avatar/composer at once
                val c = PnClient.parseChannel(obj.getAsJsonObject("channel"))
                val role = obj.get("role")?.takeIf { !it.isJsonNull }?.asString
                PnStore.saveChannel(c.copy(role = role ?: c.role))
                PnBridge.onChannelChanged(c.id)
                PnBridge.sync()
            }
            "msg.edited" -> {
                val m = PnClient.parseMessage(obj.getAsJsonObject("message"))
                m.from?.let { u -> PnStore.saveUser(u) }
                PnStore.saveMessage(m)
                val peer = if (m.fromId == me?.id) m.toId else m.fromId
                PnLive.replace("user", peer, m.id)
            }
            "poll.updated" -> {
                try {
                    val mid = obj.get("mid").asLong
                    val isCh = obj.has("channel")
                    val pid = if (isCh) obj.get("channel").asLong else obj.get("peer").asLong
                    val ptype = if (isCh) "channel" else "user"
                    val st = PnStore.getMessage(ptype, pid, mid)
                    if (st != null && st.ents.isNotEmpty()) {
                        val cur = JsonParser.parseString(st.ents).asJsonObject
                        val inc = obj.getAsJsonObject("poll")
                        cur.add("total", inc.get("total")); cur.add("closed", inc.get("closed"))
                        val co = cur.getAsJsonArray("options"); val io = inc.getAsJsonArray("options")
                        for (i in 0 until minOf(co.size(), io.size())) co[i].asJsonObject.add("voters", io[i].asJsonObject.get("voters"))
                        PnStore.setEnts(ptype, pid, mid, cur.toString())
                        PnLive.replace(ptype, pid, mid)
                    }
                } catch (_: Throwable) {}
            }
            "comment.count" -> {
                val cid = obj.getAsJsonObject("channel").get("id").asLong
                val pid = obj.get("post_id").asLong
                PnComments.put(cid, pid, obj.get("count").asInt)
                PnLive.replace("channel", cid, pid)
            }
            "channel.msg.edited" -> {
                val m = PnClient.parseMessage(obj.getAsJsonObject("message"))
                PnStore.saveMessage(m)
                PnLive.replace("channel", m.channelId, m.id)
            }
            "msg.deleted" -> {
                PnLive.logDel("event recv msg.deleted " + obj.toString().take(120))
                if (PnPolicy.KEEP_REMOTE_DELETES) return
                val peer = obj.get("peer").asLong
                PnLive.deleted("user", peer, obj.getAsJsonArray("ids").map { it.asLong })
            }
            "msg.cleared" -> {
                if (PnPolicy.KEEP_REMOTE_DELETES) return
                val peer = obj.get("peer").asLong
                PnLive.deleted("user", peer, obj.getAsJsonArray("ids")?.map { it.asLong } ?: emptyList())
            }
            "channel.msg.deleted" -> {
                PnLive.logDel("event recv channel.msg.deleted " + obj.toString().take(120))
                if (PnPolicy.KEEP_REMOTE_DELETES) return
                val cid = obj.getAsJsonObject("channel").get("id").asLong
                PnLive.deleted("channel", cid, obj.getAsJsonArray("ids").map { it.asLong })
            }
            "channel.cleared" -> {
                if (PnPolicy.KEEP_REMOTE_DELETES) return
                val cid = obj.getAsJsonObject("channel").get("id").asLong
                PnLive.deleted("channel", cid, obj.getAsJsonArray("ids")?.map { it.asLong } ?: emptyList())
            }
            "msg.read" -> PnLive.outboxRead(obj.get("peer").asLong, obj.get("up_to").asLong)
            "typing" -> PnLive.typing(
                obj.get("user")?.takeIf { !it.isJsonNull }?.asLong ?: obj.get("peer").asLong,
                obj.get("channel")?.takeIf { !it.isJsonNull }?.asLong ?: 0L,
            )
            "msg.pinned" -> refreshOne(obj)
            "msg.reactions" -> {
                // full55: new servers carry the full reactions in the event - apply them right away, no extra round trip
                val arr = obj.get("reactions")?.takeIf { it.isJsonArray }?.asJsonArray
                val chId = obj.get("channel")?.takeIf { !it.isJsonNull }?.asLong
                if (arr != null) {
                    val mid = obj.get("id").asLong
                    val my = me?.id ?: 0L
                    for (e in arr) {
                        val eo = e.asJsonObject
                        val by = eo.getAsJsonArray("by")
                        var mine = false
                        if (by != null) for (b in by) { if (b.asLong == my) { mine = true; break } }
                        eo.addProperty("mine", mine)
                        eo.remove("by")
                    }
                    if (chId != null) {
                        PnStore.setReactions("channel", chId, mid, arr.toString())
                        PnLive.replace("channel", chId, mid)
                        PnLive.reactions("channel", chId, mid)
                    } else {
                        val peer = obj.get("peer").asLong
                        PnStore.setReactions("user", peer, mid, arr.toString())
                        PnLive.replace("user", peer, mid)
                        PnLive.reactions("user", peer, mid)
                    }
                } else refreshOne(obj)
            }
            "msg.unpinned_all" -> {
                val ch = obj.get("channel")?.takeIf { !it.isJsonNull }?.asLong
                if (ch != null) PnLive.unpinnedAll("channel", ch)
                else obj.get("peer")?.takeIf { !it.isJsonNull }?.asLong?.let { PnLive.unpinnedAll("user", it) }
            }
            "user.updated" -> {
                val u = PnClient.parseUser(obj.getAsJsonObject("user"))
                if (u != null) {
                    if (u.id == me?.id) updateMe(u)
                    PnLive.userChanged(u)
                    PnCache.userChanged(u.id)
                }
            }
            "session.terminated", "account.deleted" -> { signOut(); PnApi2.localLogout() }
            "user.deleted" -> {
                val did = obj.getAsJsonObject("user")?.get("id")?.takeIf { !it.isJsonNull }?.asLong
                if (did != null) PnLive.userChanged(PnClient.PnUser(did, "", "", null, deleted = true))
                PnBridge.sync()
            }
            "dialog.updated" -> PnBridge.sync()
            "channel.deleted" -> {
                val id = obj.getAsJsonObject("channel").get("id").asLong
                PnBridge.dropChannel(id)
                PnBridge.sync()
            }
        }
    }

    /** A pin or reaction changed: fetch that message again and refresh it in the open chat. */
    /**
     * full57 root fix for stale "User N" titles: whatever path failed to deliver a user object, any dialog whose
     * stored title is still a placeholder gets its user fetched by id and saved, then the chat list re-primes.
     */
    private fun healNames() {
        try {
            val bad = ArrayList<Long>()
            for (c in PnStore.conversations()) {
                if (c.peerType == "user" && PnBridge.isPlaceholderName(c.title)) bad.add(c.peerId)
            }
            if (bad.isEmpty()) return
            org.telegram.messenger.FileLog.e("pn57: healing " + bad.size + " placeholder user names")
            for (chunk in bad.take(100).chunked(50)) {
                request("user.get", mapOf("ids" to chunk)) { res ->
                    if (!PnClient.ok(res)) return@request
                    res.getAsJsonArray("users")?.forEach { u ->
                        try { PnClient.parseUser(u.asJsonObject)?.let { PnStore.saveUser(it) } } catch (_: Throwable) {}
                    }
                    PnBridge.sync()
                }
            }
        } catch (_: Throwable) {}
    }

    private fun refreshOne(obj: JsonObject) {
        val id = obj.get("id").asLong
        val ch = obj.get("channel")?.takeIf { !it.isJsonNull }?.asLong
        val params = if (ch != null) mapOf("channel" to ch, "mids" to listOf(id)) else mapOf("peer" to obj.get("peer").asLong, "mids" to listOf(id))
        request("msg.get", params) { res ->
            if (PnClient.ok(res)) {
                res.getAsJsonArray("messages")?.forEach {
                    val m = PnClient.parseMessage(it.asJsonObject)
                    PnStore.saveMessage(m)
                    if (ch != null) PnLive.replace("channel", ch, m.id) else PnLive.replace("user", obj.get("peer").asLong, m.id)
                    if (obj.get("event")?.asString == "msg.reactions") { if (ch != null) PnLive.reactions("channel", ch, m.id) else PnLive.reactions("user", obj.get("peer").asLong, m.id) }
                }
            }
        }
    }

    /**
     * Pull the chat list from the server so a fresh install or second device has every chat.
     * The three list requests go out together and the chat list is repainted as each answer lands,
     * not once at the very end.
     */
    fun syncFromServer() {
        setSyncing(true)
        PnNotifCache.stale = true
        PnExplore.markStale()
        PnProfile.invalidate()
        try { PnContacts.refresh() } catch (_: Throwable) {}
        var left = 3
        val doneOne = {
            left--
            if (left == 0) {
                PnBridge.sync()
                setSyncing(false)
            }
        }
        request("dialog.list_settings") { sr ->
            if (PnClient.ok(sr)) {
                val myId = me?.id ?: 0L
                PnStore.inTx {
                    sr.getAsJsonArray("settings")?.forEach {
                        val o = it.asJsonObject
                        val chat = o.get("chat").asString
                        val mute = o.get("mute_until")?.asLong ?: 0L
                        val pinRank = o.get("pinned")?.asInt ?: 0
                        val pin = pinRank > 0
                        val ttl = o.get("ttl")?.asInt ?: 0
                        val unreadMark = (o.get("unread_mark")?.asInt ?: 0) == 1
                        if (chat.startsWith("c")) {
                            chat.substring(1).toLongOrNull()?.let { id -> PnStore.saveDsettings("channel", id, mute, pin, ttl, unreadMark = unreadMark, pinRank = pinRank) }
                        } else if (chat.startsWith("u")) {
                            val ids = chat.substring(1).split("_").mapNotNull { s -> s.toLongOrNull() }
                            val other = ids.firstOrNull { id -> id != myId }
                            if (other != null) PnStore.saveDsettings("user", other, mute, pin, ttl, unreadMark = unreadMark, pinRank = pinRank)
                        }
                    }
                }
            }
            PnBridge.sync()
            doneOne()
        }
        request("msg.dialogs") { res ->
            val changedDm = ArrayList<Long>()
            if (PnClient.ok(res)) {
                PnStore.inTx {
                    res.getAsJsonArray("messages")?.forEach {
                        // full57: one bad row must not roll back the whole batch (that left names stale forever)
                        try {
                            val o = it.asJsonObject
                            val unread = o.get("unread")?.takeIf { x -> !x.isJsonNull }?.asInt
                            if (unread != null) {
                                val myId = me?.id ?: 0L
                                val from = o.get("from_id")?.asLong ?: 0L
                                val to = o.get("to_id")?.asLong ?: 0L
                                try {
                                    val sq = o.get("chg_seq")?.takeIf { x -> !x.isJsonNull }?.asLong
                                    val other0 = if (from == myId) to else from
                                    if (other0 > 0L && PnSeq.changed(slot, "u", other0, sq)) changedDm.add(other0)
                                } catch (_: Throwable) {}
                                PnStore.saveDsettings("user", if (from == myId) to else from, unread = unread)
                            }
                            PnClient.parseUser(o.getAsJsonObject("to"))?.let { u -> PnStore.saveUser(u) }
                            PnClient.parseUser(o.getAsJsonObject("from"))?.let { u -> PnStore.saveUser(u) }
                            PnStore.saveMessage(PnClient.parseMessage(o))
                        } catch (t: Throwable) {
                            org.telegram.messenger.FileLog.e("pn57: a dialogs row was skipped", t)
                        }
                    }
                }
            }
            PnBridge.sync()
            healNames()
            prefetchTop(res)
            for (p in changedDm.take(12)) prefetchDm(p)
            doneOne()
        }
        request("channel.my") { cr ->
            val chans = ArrayList<PnClient.PnChannel>()
            val changedCh = ArrayList<Long>()
            if (PnClient.ok(cr)) {
                PnStore.inTx {
                    cr.getAsJsonArray("channels")?.forEach {
                        val c = PnClient.parseChannel(it.asJsonObject)
                        PnStore.saveChannel(c)
                        chans.add(c)
                        try {
                            val sq = it.asJsonObject.get("chg_seq")?.takeIf { x -> !x.isJsonNull }?.asLong
                            if (PnSeq.changed(slot, "c", c.id, sq)) changedCh.add(c.id)
                        } catch (_: Throwable) {}
                    }
                }
                // full40 heal: a channel I was a member of that the server no longer lists (deleted or kicked while I was offline) is dropped now
                try {
                    val alive = chans.map { it.id }.toHashSet()
                    for (lc in PnStore.allChannels()) if (!lc.role.isNullOrEmpty() && lc.id !in alive) PnBridge.dropChannel(lc.id)
                } catch (_: Throwable) {}
            }
            PnBridge.sync()
            if (chans.isEmpty()) {
                doneOne()
                return@request
            }
            var pending = chans.size
            // full60: channels whose pts matched our stored one are already current; only the others are fetched/diffed
            val upToDate = HashSet<Long>()
            for (c in chans) if (c.pts > 0L && PnStore.channelPts(c.id) == c.pts && PnStore.historyFloor("channel", c.id) != 0L) upToDate.add(c.id)
            val need = ptsPlan(chans)
            if (need.isNotEmpty()) channelDiff(need)
            for (c in chans.take(8)) if (c.id !in upToDate && c.id !in need) prefetchChannel(c.id)
            // full43: chats whose server change counter moved while we were away (deleted/edited posts) and that are not already prefetched above
            val pre = chans.take(8).map { it.id }.toHashSet()
            for (id in changedCh) if (id !in need && id !in upToDate) prefetchChannel(id, true)
            for (c in chans) {
                request("channel.history", mapOf("channel" to c.id, "limit" to 1)) { hr ->
                    if (PnClient.ok(hr)) PnStore.inTx { hr.getAsJsonArray("messages")?.forEach { PnStore.saveMessage(PnClient.parseMessage(it.asJsonObject)) } }
                    PnBridge.sync()
                    pending--
                    if (pending == 0) doneOne()
                }
            }
        }
    }

    /** Warm the newest chats right after connecting so opening them is instant. */
    private fun prefetchTop(res: JsonObject) {
        if (!PnClient.ok(res)) return
        val myId = me?.id ?: 0L
        val seen = LinkedHashSet<Long>()
        res.getAsJsonArray("messages")?.forEach {
            val o = it.asJsonObject
            val from = o.get("from_id")?.asLong ?: 0L
            val to = o.get("to_id")?.asLong ?: 0L
            val other = if (from == myId) to else from
            if (other > 0L) seen.add(other)
        }
        for (peer in seen.take(12)) {
            request("msg.history", mapOf("peer" to peer, "limit" to 100)) { hr ->
                if (PnClient.ok(hr)) {
                    val ids = HashSet<Long>()
                    PnStore.inTx {
                        hr.getAsJsonArray("messages")?.forEach {
                            val m = PnClient.parseMessage(it.asJsonObject)
                            ids.add(m.id)
                            PnStore.saveMessage(m)
                        }
                        PnStore.reconcile("user", peer, ids, 100)
                        PnStore.noteNewestPage("user", peer, ids)
                    }
                    PnFresh.mark("user", peer)
                }
            }
        }
    }

    private fun prefetchDm(peer: Long) {
        request("msg.history", mapOf("peer" to peer, "limit" to 30)) { hr ->
            if (PnClient.ok(hr)) {
                val ids = HashSet<Long>()
                PnStore.inTx {
                    hr.getAsJsonArray("messages")?.forEach {
                        val m = PnClient.parseMessage(it.asJsonObject)
                        ids.add(m.id)
                        PnStore.saveMessage(m)
                    }
                    PnStore.reconcile("user", peer, ids, 30)
                    PnStore.noteNewestPage("user", peer, ids)
                }
                // changed chat: edits made while we were away must reach the stock cache too
                hr.getAsJsonArray("messages")?.forEach { try { val m = PnClient.parseMessage(it.asJsonObject); if (m.edited > 0L) PnLive.replace("user", peer, m.id) } catch (_: Throwable) {} }
                PnFresh.mark("user", peer)
            }
        }
    }

    private fun prefetchChannel(id: Long, replaceEdited: Boolean = false) {
        request("channel.history", mapOf("channel" to id, "limit" to (if (replaceEdited) 30 else 100))) { hr ->
            if (PnClient.ok(hr)) {
                val ids = HashSet<Long>()
                PnStore.inTx {
                    hr.getAsJsonArray("messages")?.forEach {
                        val m = PnClient.parseMessage(it.asJsonObject)
                        ids.add(m.id)
                        PnStore.saveMessage(m)
                    }
                    PnStore.reconcile("channel", id, ids, 100)
                    PnStore.noteNewestPage("channel", id, ids)
                }
                if (replaceEdited) hr.getAsJsonArray("messages")?.forEach { try { val m = PnClient.parseMessage(it.asJsonObject); if (m.edited > 0L) PnLive.replace("channel", id, m.id) } catch (_: Throwable) {} }
                PnFresh.mark("channel", id)
            }
        }
    }

    // ---- parsing helpers (also used by UI screens) ----

    private fun errObj(code: String): JsonObject {
        val e = JsonObject()
        e.addProperty("code", code)
        val o = JsonObject()
        o.addProperty("ok", false)
        o.add("error", e)
        return o
    }
}

/** The chat the user opened last: the only one the resume catch-up re-reads. */
object PnResume {
    @Volatile var type: String? = null
    @Volatile var id: Long = 0L
}

/** Server change counters (channels.chg_seq, dm_seq): remembered per account, compared on connect so only changed chats are re-read. A missing counter (old server) never triggers anything. */
object PnSeq {
    /** Forget the stored counters of a slot (its local database was reset for another user). */
    fun reset(slot: Int) {
        val p = sp()
        val e = p.edit()
        for (k in p.all.keys) if (k.startsWith("u$slot" + "_") || k.startsWith("c$slot" + "_")) e.remove(k)
        e.apply()
    }
    private fun sp() = org.telegram.messenger.ApplicationLoader.applicationContext.getSharedPreferences("pn_chgseq", android.content.Context.MODE_PRIVATE)
    /** true when a stored value exists and differs from [seq]; always stores [seq]. */
    fun changed(slot: Int, kind: String, id: Long, seq: Long?): Boolean {
        if (seq == null) return false
        val k = "$kind$slot" + "_" + id
        val p = sp()
        val old = if (p.contains(k)) p.getLong(k, 0L) else null
        if (old == seq) return false
        p.edit().putLong(k, seq).apply()
        return old != null
    }
}
