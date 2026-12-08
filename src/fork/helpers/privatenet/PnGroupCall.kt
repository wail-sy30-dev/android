package desu.inugram.helpers.privatenet

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import org.telegram.messenger.AndroidUtilities
import org.telegram.messenger.MessagesController
import org.telegram.tgnet.RequestDelegate
import org.telegram.tgnet.RequestDelegateTimestamp
import org.telegram.tgnet.TLObject
import org.telegram.tgnet.TLRPC
import org.telegram.tgnet.tl.TL_phone
import org.telegram.tgnet.tl.TL_update

/** Group voice chats of channels and groups: stock UI on top of the server's gcall.* ops. All rights are enforced by the server. */
object PnGroupCall {
    private fun sidOf(c: TLRPC.InputGroupCall?): Long = (c as? TLRPC.TL_inputGroupCall)?.id ?: 0L
    private fun chanOf(p: TLRPC.InputPeer?): Long = ((p as? TLRPC.TL_inputPeerChannel)?.channel_id ?: 0L) - PnBridge.CHANNEL_ID_BASE

    private fun inputCall(sid: Long): TLRPC.TL_inputGroupCall {
        val c = TLRPC.TL_inputGroupCall(); c.id = sid; c.access_hash = 1L; return c
    }

    private fun callObj(sid: Long, count: Int, version: Int): TLRPC.TL_groupCall {
        val g = TLRPC.TL_groupCall()
        g.id = sid; g.access_hash = 1L; g.participants_count = count; g.version = version
        g.join_muted = true; g.can_change_join_muted = true
        g.unmuted_video_limit = 0; g.can_start_video = false
        return g
    }

    /** The stock call screen resolves a participant with MessagesController.getUser(id); a null there made mute/unmute do nothing and crashed the undo toast. Put every participant into the cache first. */
    private fun ensureUser(uid: Long) {
        try {
            val slot = PnCtx.slot
            val id = PnBridge.userPeerId(uid)
            org.telegram.messenger.AndroidUtilities.runOnUIThread {
                try {
                    val mc = org.telegram.messenger.MessagesController.getInstance(slot)
                    if (mc.getUser(id) == null) {
                        val l = ArrayList<TLRPC.User>(); l.add(PnBridge.makeUser(uid, PnStore.userTitle(uid), PnStore.userUsername(uid), ""))
                        PnBridge.putUsersMerged(slot, l)
                    }
                } catch (_: Throwable) {}
            }
        } catch (_: Throwable) {}
    }

    private fun participant(o: JsonObject, me: Long, left: Boolean = false): TLRPC.GroupCallParticipant {
        val uid = o.get("user_id").asLong
        val p = TLRPC.TL_groupCallParticipant()
        val peer = TLRPC.TL_peerUser(); peer.user_id = uid + PnVirtualAccount.ID_BASE
        p.peer = peer
        ensureUser(uid)
        val canSpeak = o.get("can_speak")?.asInt == 1
        val muted = o.get("muted")?.asInt == 1
        val smuted = o.get("smuted")?.asInt == 1
        // other people's own mic state is shown too (Telegram shows the muted icon for a participant who muted himself)
        p.muted = !canSpeak || muted || (smuted && uid != me)
        p.can_self_unmute = canSpeak && !muted
        p.self = uid == me
        p.source = uid.toInt()   // relay audio: the source id of a speaker is the server user id
        p.date = (System.currentTimeMillis() / 1000).toInt()
        p.active_date = p.date
        p.volume = 10000
        // not versioned: the server list is complete each time, version checks of the stock code would drop updates when the count shrinks
        p.versioned = false
        if (left) p.left = true
        if (o.get("hand")?.asInt == 1) { p.raise_hand_rating = 1L + uid; p.lastRaiseHandDate = System.currentTimeMillis() }
        return p
    }

    private fun updatesWith(sid: Long, parts: List<TLRPC.GroupCallParticipant>, extra: TLRPC.Update? = null): TLRPC.TL_updates {
        val u = TLRPC.TL_updates()
        val uc = TL_update.TL_updateGroupCall()
        uc.call = callObj(sid, parts.count { !it.left }, parts.size)
        val peer = TLRPC.TL_peerChannel(); peer.channel_id = sid + PnBridge.CHANNEL_ID_BASE
        uc.peer = peer
        u.updates.add(uc)
        val up = TL_update.TL_updateGroupCallParticipants()
        up.call = inputCall(sid); up.participants.addAll(parts); up.version = parts.size
        u.updates.add(up)
        if (extra != null) u.updates.add(extra)
        u.date = (System.currentTimeMillis() / 1000).toInt(); u.seq = 0
        return u
    }

    private fun parse(res: JsonObject, me: Long): List<TLRPC.GroupCallParticipant> =
        res.getAsJsonArray("participants")?.map { participant(it.asJsonObject, me) } ?: emptyList()

    private fun fail(onComplete: RequestDelegate?, ts: RequestDelegateTimestamp?, text: String) {
        dbg("error " + text)
        val e = TLRPC.TL_error(); e.code = 400; e.text = text
        PnApi.reply(onComplete, ts, null, e)
    }

    /** Own server id. The session profile is only filled after the websocket resumed, so it can still be null when the stock UI asks; fall back to the id stored in the account entry (ID_BASE + server id). */
    @Volatile private var joinChecked = false

    /** Call invite link for the running call of channel [chatId] (stock channel chat id); null when no call runs. */
    @JvmStatic fun requestInvite(chatId: Long, cb: java.util.function.Consumer<String?>) {
        val sid = chatId - PnBridge.CHANNEL_ID_BASE
        if (sid <= 0) { cb.accept(null); return }
        PnClient.requestWhenReady("gcall.invite", mapOf("channel" to sid)) { res ->
            val code = if (PnClient.ok(res)) res.get("code")?.asString else null
            cb.accept(if (code.isNullOrEmpty()) null else "https://" + PnApi3.linkHost() + "/c/" + sid + "?voicechat=" + code)
        }
    }

    @JvmStatic fun selfId(): Long = me()

    private fun me(): Long {
        val m = try { PnCtx.cur.me?.id ?: 0L } catch (_: Throwable) { 0L }
        if (m > 0) return m
        val slots = LinkedHashSet<Int>()
        try { slots.add(PnCtx.slot) } catch (_: Throwable) {}
        try { slots.add(org.telegram.messenger.UserConfig.selectedAccount) } catch (_: Throwable) {}
        for (a in 0 until org.telegram.messenger.UserConfig.MAX_ACCOUNT_COUNT) { try { if (PnVirtualAccount.isVirtual(a)) slots.add(a) } catch (_: Throwable) {} }
        for (a in slots) {
            if (a < 0) continue
            try {
                val id = org.telegram.messenger.UserConfig.getInstance(a).getClientUserId() - PnVirtualAccount.ID_BASE
                if (id > 0) return id
            } catch (_: Throwable) {}
        }
        return 0L
    }

    /** Diagnosis build (v8): one short toast per call request so a stop in the flow is visible. Remove once calls work. */
    @JvmStatic
    fun dbg(text: String) {
        AndroidUtilities.runOnUIThread {
            try { android.widget.Toast.makeText(org.telegram.messenger.ApplicationLoader.applicationContext, "gc: " + text, android.widget.Toast.LENGTH_SHORT).show() } catch (_: Throwable) {}
        }
    }

    private val lastIds = java.util.concurrent.ConcurrentHashMap<Long, Set<Long>>()

    private fun leftParticipant(uid: Long): TLRPC.GroupCallParticipant {
        val o = JsonObject(); o.addProperty("user_id", uid)
        return participant(o, -1L, true)
    }

    /** Push from the server: participants of a call changed. Everyone who was in the previous list and is not in this one is sent as left, so the stock list drops them. */
    fun onPush(obj: JsonObject) {
        val ch = obj.get("channel")?.asLong ?: return
        val parts = parse(obj, me()).toMutableList()
        val now = parts.map { it.peer.user_id - PnVirtualAccount.ID_BASE }.toSet()
        val before = lastIds.put(ch, now) ?: emptySet()
        for (u in before) if (u !in now) parts.add(leftParticipant(u))
        post(updatesWith(ch, parts))
    }

    private val active = java.util.concurrent.ConcurrentHashMap.newKeySet<Long>()
    private val probed = java.util.concurrent.ConcurrentHashMap<Long, Long>()

    /** Marks the channel's full info with the running call so the stock UI offers Join. If this app does not know yet (restart, missed push), ask the server once per 30 s. */
    fun applyTo(sid: Long, full: TLRPC.TL_channelFull) {
        if (active.contains(sid)) { full.call = inputCall(sid); full.flags = full.flags or 2097152; return }
        val t = System.currentTimeMillis()
        if (t - (probed[sid] ?: 0L) < 30000) return
        probed[sid] = t
        try {
            PnClient.requestWhenReady("gcall.state", mapOf("channel" to sid)) { res ->
                if (PnClient.ok(res) && res.get("active")?.asBoolean == true && active.add(sid)) PnCache.channelChanged(sid)
            }
        } catch (_: Throwable) {}
    }

    /** After a (re)connect: learn which of my channels have a running call (missed starts and ends while offline). */
    fun onResumed(s: PnSession) {
        s.request("gcall.active", emptyMap()) { res ->
            if (!PnClient.ok(res)) return@request
            val now = res.getAsJsonArray("channels")?.mapNotNull { try { it.asLong } catch (_: Throwable) { null } }?.toSet() ?: return@request
            for (c in now) if (active.add(c)) PnCache.channelChanged(c)
            for (c in active.toList()) if (c !in now) { active.remove(c); PnCache.channelChanged(c) }
        }
    }

    fun onState(obj: JsonObject, on: Boolean) {
        val ch = obj.get("channel")?.asLong ?: return
        if (on) active.add(ch) else active.remove(ch)
        if (!on) endCall(ch)
        PnCache.channelChanged(ch)
    }

    /** A call was ended: tell the stock code (discarded call, everyone left) and stop the relay audio. */
    private fun endCall(ch: Long) {
        try {
            val u = TLRPC.TL_updates()
            val uc = TL_update.TL_updateGroupCall()
            val d = TLRPC.TL_groupCallDiscarded(); d.id = ch; d.access_hash = 1L; d.duration = 0
            uc.call = d
            val peer = TLRPC.TL_peerChannel(); peer.channel_id = ch + PnBridge.CHANNEL_ID_BASE
            uc.peer = peer
            u.updates.add(uc)
            val up = TL_update.TL_updateGroupCallParticipants()
            up.call = inputCall(ch)
            for (x in (lastIds.remove(ch) ?: emptySet())) up.participants.add(leftParticipant(x))
            up.version = 0
            if (up.participants.isNotEmpty()) u.updates.add(up)
            u.date = (System.currentTimeMillis() / 1000).toInt(); u.seq = 0
            post(u)
        } catch (_: Throwable) {}
        PnRelayAudio.onEnded(ch)
    }

    private fun post(u: TLRPC.Updates) {
        val s = PnVirtualAccount.virtualSlot()
        if (s < 0) return
        AndroidUtilities.runOnUIThread { try { MessagesController.getInstance(s).processUpdates(u, false) } catch (_: Throwable) {} }
    }

    fun handle(req: TLObject, onComplete: RequestDelegate?, ts: RequestDelegateTimestamp?): Boolean {
        if (req.javaClass.name.contains("TL_phone")) dbg("req " + req.javaClass.simpleName)
        try { return handle0(req, onComplete, ts) } catch (t: Throwable) { dbg("ERR " + req.javaClass.simpleName + " " + t.javaClass.simpleName); return false }
    }

    private fun handle0(req: TLObject, onComplete: RequestDelegate?, ts: RequestDelegateTimestamp?): Boolean {
        when (req) {
            is TL_phone.getGroupCallJoinAs -> {
                // the stock UI asks this before starting or joining: we always join as ourselves (no anonymous or channel identities)
                val me = me(); if (me <= 0) { dbg("joinAs no user id slot=" + (try { PnCtx.slot } catch (_: Throwable) { -9 }) + " sel=" + org.telegram.messenger.UserConfig.selectedAccount); return false }
                val r = TL_phone.joinAsPeers()
                val peer = TLRPC.TL_peerUser(); peer.user_id = me + PnVirtualAccount.ID_BASE
                r.peers.add(peer)
                r.users.add(PnBridge.makeUser(me, PnStore.userTitle(me), PnStore.userUsername(me), ""))
                PnApi.reply(onComplete, ts, r, null)
                return true
            }
            is TL_phone.saveDefaultGroupCallJoinAs -> {
                PnApi.reply(onComplete, ts, TLRPC.TL_boolTrue(), null)
                return true
            }
            is TL_phone.toggleGroupCallSettings, is TL_phone.editGroupCallTitle -> {
                // settings that the server does not keep: accept silently so the screen does not show an error
                PnApi.reply(onComplete, ts, PnApi.emptyUpdates(), null)
                return true
            }
            is TL_phone.createGroupCall -> {
                val ch = chanOf(req.peer); if (ch <= 0) return false
                // a scheduled voice chat is not supported: do not start a live call by mistake
                if ((req.flags and 2) != 0 && req.schedule_date != 0) { fail(onComplete, ts, "GROUPCALL_FORBIDDEN"); return true }
                PnClient.requestWhenReady("gcall.start", mapOf("channel" to ch)) { res ->
                    if (PnClient.ok(res)) { active.add(ch); PnApi.reply(onComplete, ts, updatesWith(ch, emptyList()), null) }
                    else fail(onComplete, ts, "GROUPCALL_FORBIDDEN")
                }
                return true
            }
            is TL_phone.checkGroupCall -> {
                // stock asks every 4 s whether our source is still in the call; answer from the server list (a missing source makes the stock code rejoin)
                val ch = sidOf(req.call); if (ch <= 0) return false
                val asked = ArrayList(req.sources)
                PnClient.requestWhenReady("gcall.state", mapOf("channel" to ch)) { res ->
                    if (!PnClient.ok(res)) { fail(onComplete, ts, "GROUPCALL_INVALID"); return@requestWhenReady }
                    val ids = HashSet<Int>()
                    res.getAsJsonArray("participants")?.forEach { ids.add(it.asJsonObject.get("user_id").asInt) }
                    val v = org.telegram.tgnet.Vector<org.telegram.tgnet.Vector.Int>(org.telegram.tgnet.Vector.Int::TLDeserialize)
                    for (x in asked) if (ids.contains(x)) v.objects.add(org.telegram.tgnet.Vector.Int(x))
                    PnApi.reply(onComplete, ts, v, null)
                }
                return true
            }
            is TL_phone.inviteToGroupCall -> {
                // members already see the running call in the channel banner; nothing to send
                PnApi.reply(onComplete, ts, PnApi.emptyUpdates(), null)
                return true
            }
            is TL_phone.toggleGroupCallRecord, is TL_phone.startScheduledGroupCall, is TL_phone.toggleGroupCallStartSubscription,
            is TL_phone.joinGroupCallPresentation, is TL_phone.leaveGroupCallPresentation, is TL_phone.getGroupCallStreamChannels,
            is TL_phone.getGroupCallStreamRtmpUrl -> {
                // not offered on the private network (no recording, scheduling, screen share or RTMP): answer a clean error, never leave the request hanging
                fail(onComplete, ts, "GROUPCALL_FORBIDDEN")
                return true
            }
            is TL_phone.exportGroupCallInvite -> {
                val ch = sidOf(req.call); if (ch <= 0) return false
                requestInvite(ch + PnBridge.CHANNEL_ID_BASE) { link ->
                    if (link == null) fail(onComplete, ts, "GROUPCALL_INVALID")
                    else {
                        val r = TL_phone.exportedGroupCallInvite(); r.link = link
                        PnApi.reply(onComplete, ts, r, null)
                    }
                }
                return true
            }
            is TL_phone.joinGroupCall -> {
                val ch = sidOf(req.call); if (ch <= 0) return false
                val hash = req.invite_hash
                if (!hash.isNullOrEmpty() && !joinChecked) {
                    // a call invite link only works while the call it was made for is running
                    PnClient.requestWhenReady("gcall.resolve", mapOf("code" to hash)) { rr ->
                        if (!PnClient.ok(rr)) { fail(onComplete, ts, "GROUPCALL_INVALID"); return@requestWhenReady }
                        joinChecked = true
                        try { handle(req, onComplete, ts) } finally { joinChecked = false }
                    }
                    return true
                }
                val join = try { JsonParser.parseString(req.params?.data ?: "").asJsonObject } catch (_: Throwable) { null } ?: return false
                val relay = join.get("relay")?.asBoolean == true
                val jp: Map<String, Any?> = if (relay) mapOf("channel" to ch, "relay" to true) else mapOf("channel" to ch, "join" to join)
                PnClient.requestWhenReady("gcall.join", jp) { res ->
                    if (!PnClient.ok(res)) { fail(onComplete, ts, "GROUPCALL_FORBIDDEN"); return@requestWhenReady }
                    val me = me()
                    val self = JsonObject()
                    self.addProperty("user_id", me)
                    self.addProperty("can_speak", if (res.get("can_speak")?.asBoolean == true) 1 else 0)
                    self.addProperty("muted", if (res.get("muted")?.asBoolean == true) 1 else 0)
                    self.addProperty("ssrc", me)
                    val conn = TL_update.TL_updateGroupCallConnection()
                    conn.params = TLRPC.TL_dataJSON(); conn.params.data = (res.get("reply")?.takeIf { it.isJsonObject })?.toString() ?: "{}"
                    PnApi.reply(onComplete, ts, updatesWith(ch, listOf(participant(self, me)), conn), null)
                }
                return true
            }
            is TL_phone.getGroupCall -> {
                val ch = sidOf(req.call); if (ch <= 0) return false
                PnClient.requestWhenReady("gcall.state", mapOf("channel" to ch)) { res ->
                    val parts = parse(res, me())
                    val r = TL_phone.groupCall()
                    r.call = callObj(ch, parts.size, parts.size); r.participants.addAll(parts)
                    r.participants_next_offset = ""
                    PnApi.reply(onComplete, ts, r, null)
                }
                return true
            }
            is TL_phone.getCallConfig -> {
                // ICE/limits config of the stock call stack: the stock values are kept, an empty object is a valid answer
                val d = TLRPC.TL_dataJSON(); d.data = "{}"
                PnApi.reply(onComplete, ts, d, null)
                return true
            }
            is TL_phone.getGroupParticipants -> {
                val ch = sidOf(req.call)
                if (ch <= 0) {
                    // the stock screen asks before it knows the call id: answer with an empty list instead of an error
                    val r0 = TL_phone.groupParticipants(); r0.count = 0; r0.next_offset = ""; r0.version = 0
                    PnApi.reply(onComplete, ts, r0, null)
                    return true
                }
                PnClient.requestWhenReady("gcall.state", mapOf("channel" to ch)) { res ->
                    val parts = parse(res, me())
                    val r = TL_phone.groupParticipants()
                    r.count = parts.size; r.participants.addAll(parts); r.next_offset = ""; r.version = parts.size
                    PnApi.reply(onComplete, ts, r, null)
                }
                return true
            }
            is TL_phone.editGroupCallParticipant -> {
                val ch = sidOf(req.call); if (ch <= 0) return false
                val uid = ((req.participant as? TLRPC.TL_inputPeerUser)?.user_id ?: 0L) - PnVirtualAccount.ID_BASE
                val myId = me()
                val hasMuted = (req.flags and 1) != 0
                val hasHand = (req.flags and 4) != 0
                val isSelf = uid == myId || uid <= 0
                // only real permission changes go to the server; volume-only and own mute toggles are local
                val pair: Pair<String, Map<String, Any?>>? = when {
                    isSelf && hasHand -> "gcall.raise_hand" to (if (req.raise_hand) mapOf("channel" to ch) else mapOf("channel" to ch, "on" to false))
                    isSelf -> null
                    hasMuted && !req.muted -> "gcall.allow" to mapOf("channel" to ch, "user" to uid, "allow" to true)
                    hasMuted && req.muted -> "gcall.mute" to mapOf("channel" to ch, "user" to uid, "muted" to true)
                    else -> null
                }
                if (pair == null) { PnApi.reply(onComplete, ts, updatesWith(ch, emptyList()), null); return true }
                PnClient.requestWhenReady(pair.first, pair.second) { res ->
                    if (PnClient.ok(res)) PnApi.reply(onComplete, ts, updatesWith(ch, emptyList()), null)
                    else fail(onComplete, ts, "GROUPCALL_FORBIDDEN")
                }
                return true
            }
            is TL_phone.leaveGroupCall -> {
                val ch = sidOf(req.call); if (ch <= 0) return false
                PnClient.requestWhenReady("gcall.leave", mapOf("channel" to ch)) { _ -> PnApi.reply(onComplete, ts, updatesWith(ch, emptyList()), null) }
                return true
            }
            is TL_phone.discardGroupCall -> {
                val ch = sidOf(req.call); if (ch <= 0) return false
                PnClient.requestWhenReady("gcall.end", mapOf("channel" to ch)) { _ -> PnApi.reply(onComplete, ts, updatesWith(ch, emptyList()), null) }
                return true
            }
        }
        return false
    }
}
