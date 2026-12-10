package desu.inugram.helpers.privatenet

import com.google.gson.JsonObject
import org.telegram.messenger.AndroidUtilities
import org.telegram.messenger.MessagesStorage
import org.telegram.tgnet.RequestDelegate
import org.telegram.tgnet.RequestDelegateTimestamp
import org.telegram.tgnet.TLObject
import org.telegram.tgnet.TLRPC
import org.telegram.tgnet.tl.TL_account

/**
 * Answers the MTProto requests the native UI makes for the virtual account
 * from the private server and the local store. Unknown requests fail locally.
 */
object PnApi {

    internal class Peer(val type: String, val id: Long)

    internal fun resolve(p: TLRPC.InputPeer?): Peer? = when (p) {
        is TLRPC.TL_inputPeerUser -> (p.user_id - PnVirtualAccount.ID_BASE).takeIf { it > 0 || it == -1L }?.let { Peer("user", it) }
        is TLRPC.TL_inputPeerSelf -> PnClient.me?.id?.let { Peer("user", it) }
        is TLRPC.TL_inputPeerChannel -> (p.channel_id - PnBridge.CHANNEL_ID_BASE).takeIf { it > 0 }?.let { Peer("channel", it) }
        else -> null
    }

    internal fun reply(onComplete: RequestDelegate?, ts: RequestDelegateTimestamp?, res: TLObject?, error: TLRPC.TL_error?) {
        AndroidUtilities.runOnUIThread {
            onComplete?.run(res, error)
            ts?.run(res, error, 0L)
        }
    }

    internal fun error(text: String): TLRPC.TL_error {
        val e = TLRPC.TL_error()
        e.code = 400
        e.text = text
        return e
    }

    private var changeNumber: String? = null

    /** The profile of a user as the stock UI wants it, built from a stored snapshot (no network). */
    private fun userFullFrom(sid: Long, snap: com.google.gson.JsonObject): TLRPC.TL_users_userFull {
        fun str(k: String) = snap.get(k)?.takeIf { !it.isJsonNull }?.asString ?: ""
        val full = TLRPC.TL_userFull()
        full.id = PnVirtualAccount.ID_BASE + sid
        val title = PnStore.userTitle(sid)
        val user = PnBridge.makeUser(sid, title, PnStore.userUsername(sid) ?: str("uname").ifEmpty { null }, "")
        full.user = user
        full.about = str("about")
        full.notify_settings = TLRPC.TL_peerNotifySettings()
        full.settings = TLRPC.TL_peerSettings()
        full.can_pin_message = true
        if (!PnStore.userDeleted(sid)) { full.phone_calls_available = true; full.flags = full.flags or 16 }   // 1:1 voice calls (call button in the chat header)
        full.flags = full.flags or 128
        full.blocked = snap.get("blocked")?.asBoolean ?: false
        if (full.blocked) full.flags = full.flags or 1
        snap.getAsJsonObject("status")?.let { try { PnBridge.applyStatus(user, it) } catch (_: Throwable) {} }
        val g = snap.get("gifts")?.asInt ?: 0
        if (g > 0) {
            full.stargifts_count = g
            full.flags2 = full.flags2 or (1 shl 18)
        }
        val r = TLRPC.TL_users_userFull()
        r.full_user = full
        r.users.add(user)
        return r
    }

    /** Ask the server for everything a profile shows, all four requests at once; fields that fail keep their old value. */
    private fun fetchUserSnap(sid: Long, old: com.google.gson.JsonObject?, done: (com.google.gson.JsonObject) -> Unit) {
        val snap = old?.deepCopy() ?: com.google.gson.JsonObject()
        var left = 4
        val one = {
            left--
            if (left == 0) done(snap)
        }
        PnClient.requestWhenReady("user.get", mapOf("ids" to listOf(sid))) { res ->
            try {
                if (PnClient.ok(res)) {
                    val u = res.getAsJsonArray("users")?.firstOrNull()?.asJsonObject
                    if (u?.get("id")?.asLong == sid) {
                        val user = PnClient.parseUser(u)
                        if (user != null) {
                            val name = user.name.trim()
                            if (user.deleted) PnStore.saveUser(user)
                            else if (name.isNotEmpty() && name != "User $sid" && name != "\u0645\u0633\u062a\u062e\u062f\u0645 $sid") {
                                PnStore.saveProfileName(sid, name)
                            }
                            // A verified blank is distinct from an old cache or a failed lookup.
                            snap.addProperty("nameChecked", true)
                        }
                        snap.addProperty("about", u.get("about")?.takeIf { !it.isJsonNull }?.asString ?: "")
                        u.get("username")?.takeIf { !it.isJsonNull }?.asString?.let { snap.addProperty("uname", it) }
                    }
                } else if (!snap.has("about")) snap.addProperty("about", "")
            } catch (_: Throwable) {
            }
            one()
        }
        PnClient.requestWhenReady("user.block_state", mapOf("user" to sid)) { br ->
            try {
                if (PnClient.ok(br)) {
                    snap.addProperty("blocked", br.get("by_me")?.asBoolean ?: false)
                    if (br.get("blocked_me")?.asBoolean == true) PnBridge.showBlockedNote(sid) else PnStore.removeNote(sid)
                }
            } catch (_: Throwable) {
            }
            one()
        }
        if (sid == PnStockLogin.SERVICE_ID) {
            one()
        } else {
            PnClient.requestWhenReady("user.status", mapOf("ids" to listOf(sid))) { sr ->
                try {
                    if (PnClient.ok(sr)) sr.getAsJsonObject("status")?.getAsJsonObject(sid.toString())?.let { snap.add("status", it) }
                } catch (_: Throwable) {
                }
                one()
            }
        }
        PnClient.requestWhenReady("stars.user_gifts", mapOf("user" to sid, "limit" to 1)) { gr ->
            try {
                if (PnClient.ok(gr)) snap.addProperty("gifts", gr.get("count")?.asInt ?: 0)
            } catch (_: Throwable) {
            }
            one()
        }
    }

    /** Members and admins count (and the invite link for admins), asked together from the server. */
    private fun fetchChannelSnap(sid: Long, old: com.google.gson.JsonObject?, done: (com.google.gson.JsonObject) -> Unit) {
        val snap = old?.deepCopy() ?: com.google.gson.JsonObject()
        val role = PnStore.getChannel(sid)?.role
        val admin = role == "owner" || role == "admin"
        var left = if (admin) 2 else 1
        val one = {
            left--
            if (left == 0) done(snap)
        }
        PnClient.requestWhenReady("channel.members", mapOf("channel" to sid)) { res ->
            try {
                if (PnClient.ok(res)) {
                    var n = 0
                    var admins = 0
                    res.getAsJsonArray("members")?.forEach {
                        n++
                        val r = it.asJsonObject.get("role")?.asString
                        if (r == "owner" || r == "admin") admins++
                    }
                    if (n > 0) PnStore.setMembers(sid, n)
                    snap.addProperty("n", n)
                    snap.addProperty("admins", admins)
                } else if (!snap.has("n")) {
                    snap.addProperty("n", 0)
                    snap.addProperty("admins", 0)
                }
            } catch (_: Throwable) {
            }
            one()
        }
        if (admin) {
            PnClient.requestWhenReady("channel.invite_ensure", mapOf("channel" to sid)) { ir ->
                try {
                    if (PnClient.ok(ir)) snap.addProperty("inv", ir.get("code").asString)
                } catch (_: Throwable) {
                }
                one()
            }
        }
    }

    /** The channel info page the stock UI wants, built from a stored snapshot plus the local store (no network). */
    private fun channelFullFrom(sid: Long, snap: com.google.gson.JsonObject): TLRPC.TL_messages_chatFull {
        val n = snap.get("n")?.asInt ?: 0
        val admins = snap.get("admins")?.asInt ?: 0
        val chat = PnBridge.makeChannel(sid, PnStore.channelTitle(sid), PnStore.channelUsername(sid))
        val full = TLRPC.TL_channelFull()
        full.id = chat.id
        full.about = PnStore.getChannel(sid)?.about ?: ""
        full.chat_photo = TLRPC.TL_photoEmpty()
        full.notify_settings = TLRPC.TL_peerNotifySettings()
        full.participants_count = if (n > 0) n else (PnStore.getChannel(sid)?.members?.takeIf { it > 0 } ?: 1)
        full.admins_count = admins
        val myRole = PnStore.getChannel(sid)?.role
        val privileged = myRole == "owner" || myRole == "admin"
        full.can_view_participants = privileged || PnStore.getChannel(sid)?.kind == "group"
        full.can_set_username = myRole == "owner"
        full.available_reactions = TLRPC.TL_chatReactionsAll()
        PnGroupCall.applyTo(sid, full)
        full.flags = full.flags or (1 shl 18)
        if (PnStore.getChannel(sid)?.kind != "group") {
            full.paid_reactions_available = true
            full.flags2 = full.flags2 or (1 shl 16)
        }
        PnStore.getChannel(sid)?.let { ci ->
            if (ci.slowSeconds > 0) {
                full.slowmode_seconds = ci.slowSeconds
                full.flags = full.flags or 131072
            }
        }
        val ds = PnStore.dsettings("channel", sid)
        if (ds.ttl > 0) {
            full.ttl_period = ds.ttl
            full.flags = full.flags or 16777216
        }
        if (ds.muteUntil > System.currentTimeMillis()) {
            full.notify_settings.mute_until = (minOf(ds.muteUntil, Int.MAX_VALUE.toLong() * 1000) / 1000).toInt()
            full.notify_settings.flags = full.notify_settings.flags or 4
        }
        val code = snap.get("inv")?.takeIf { !it.isJsonNull }?.asString
        if (privileged && code != null) {
            full.exported_invite = PnApi3.inviteFor(code)
            full.flags = full.flags or 8388608
        }
        val lk = PnComments.linkedOf(sid)
        if (lk > 0 && PnStore.getChannel(sid)?.kind != "group") {
            full.linked_chat_id = PnBridge.channelChatId(lk)
            full.flags = full.flags or 16384
        }
        val r = TLRPC.TL_messages_chatFull()
        r.full_chat = full
        r.chats.add(chat)
        if (lk > 0 && PnStore.getChannel(sid)?.kind != "group") r.chats.add(PnBridge.makeChannel(lk, PnStore.channelTitle(lk).ifEmpty { PnStore.channelTitle(sid) + " \uD83D\uDCAC" }, ""))
        return r
    }

    @JvmStatic
    fun handle(req: TLObject, onComplete: RequestDelegate?, ts: RequestDelegateTimestamp?): Boolean {
        val slot = PnVirtualAccount.virtualSlot()
        if (PnReactions.handle(req, onComplete, ts)) return true
        if (PnComments.handle(req, onComplete, ts)) return true
        if (PnStickers.handle(req, onComplete, ts)) return true
        if (PnStories.handle(req, onComplete, ts)) return true
        if (PnContacts.handle(req, onComplete, ts)) return true
        if (PnGroupCall.handle(req, onComplete, ts)) return true
        if (PnCall.handle(req, onComplete, ts)) return true
        if (PnApi4.handle(req, onComplete, ts)) return true
        if (PnStars.handle(req, onComplete, ts)) return true
        if (PnMedia.handle(req, onComplete, ts)) return true
        if (PnApi2.handle(req, onComplete, ts)) return true
        when (req) {
            is TLRPC.TL_messages_getMessageEditData -> {
                // stock asks this before opening the edit field; without an answer it shows "you can't edit this message" (rights are enforced by the server on msg.edit)
                if (resolve(req.peer) == null) return false
                reply(onComplete, ts, TLRPC.TL_messages_messageEditData(), null)
                return true
            }
            is TLRPC.TL_messages_editMessage -> {
                val peer = resolve(req.peer) ?: return false
                if (PnPolicy.OWN_EDIT_LOCAL_ONLY) {
                    val text0 = req.message ?: ""
                    val ep = mutableMapOf<String, Any?>()
                    PnEnts.put(ep, req.entities, text0, true)
                    val ents0 = (ep["ents"] as? com.google.gson.JsonArray)?.takeIf { it.size() > 0 }?.toString() ?: ""
                    PnStore.editLocal(peer.type, peer.id, req.id.toLong(), text0, ents0)
                    PnLive.replace(peer.type, peer.id, req.id.toLong())
                    reply(onComplete, ts, emptyUpdates(), null)
                    return true
                }
                val params = mutableMapOf<String, Any?>("mid" to req.id.toLong(), "text" to (req.message ?: ""))
                if (peer.type == "channel") params["channel"] = peer.id
                PnEnts.put(params, req.entities, req.message ?: "", true)
                PnClient.requestWhenReady("msg.edit", params) { res ->
                    if (PnClient.ok(res)) {
                        val m = PnClient.parseMessage(res.getAsJsonObject("message"))
                        PnStore.saveMessage(m)
                        PnLive.replace(peer.type, peer.id, m.id)
                        reply(onComplete, ts, emptyUpdates(), null)
                    } else {
                        val code = PnClient.errorCode(res)
                        // the server no longer has this post: it was a stale local copy, drop it so it cannot stay on screen
                        if (code == "message_not_found") PnLive.deleted(peer.type, peer.id, listOf(req.id.toLong()))
                        reply(onComplete, ts, null, error(tgError(code)))
                    }
                }
                return true
            }
            is TLRPC.TL_messages_deleteMessages -> {
                val ids = req.id.map { it.toLong() }
                val byPeer = ids.groupBy { PnStore.dmPeerOf(it) }
                val first = byPeer.keys.firstOrNull() ?: return false
                var left = byPeer.size
                for ((pid, list) in byPeer) {
                    if (pid == null) { left--; continue }
                    PnClient.requestWhenReady("msg.delete", mapOf("peer" to pid, "ids" to list, "both" to true)) { res ->
                        if (PnClient.ok(res)) PnLive.deleted("user", pid, res.getAsJsonArray("ids")?.map { it.asLong } ?: list)
                        if (--left <= 0) reply(onComplete, ts, affected(slot), null)
                    }
                }
                if (left <= 0) reply(onComplete, ts, affected(slot), null)
                return true
            }
            is TLRPC.TL_channels_deleteMessages -> {
                val sid = channelServerId(req.channel) ?: return false
                val ids = req.id.map { it.toLong() }
                if (PnPolicy.LOCAL_DELETE_ONLY) {
                    PnPolicy.localDelete("channel", sid, ids)
                    reply(onComplete, ts, affected(slot), null)
                    return true
                }
                PnClient.requestWhenReady("msg.delete", mapOf("channel" to sid, "ids" to ids)) { res ->
                    PnLive.logDel("send channel reply ok=" + PnClient.ok(res) + " ids=" + ids.size + " done=" + (res.getAsJsonArray("ids")?.size() ?: -1))
                    if (PnClient.ok(res)) {
                        val done = res.getAsJsonArray("ids")?.map { it.asLong } ?: emptyList()
                        if (done.isEmpty()) {
                            // full43: the server deleted nothing: show an error, never hide the post only on this device
                            reply(onComplete, ts, null, error("MESSAGE_DELETE_FORBIDDEN"))
                            return@requestWhenReady
                        }
                        PnLive.deleted("channel", sid, done)
                        reply(onComplete, ts, affected(slot), null)
                    } else {
                        reply(onComplete, ts, null, error(tgError(PnClient.errorCode(res))))
                    }
                }
                return true
            }
            is TLRPC.TL_channels_readHistory -> {
                channelServerId(req.channel)?.let { sid -> PnStore.saveDsettings("channel", sid, unreadMark = false) }
                reply(onComplete, ts, TLRPC.TL_boolTrue(), null)
                return true
            }
            is TLRPC.TL_messages_setTyping -> {
                val peer = resolve(req.peer) ?: return false
                if (req.action is TLRPC.TL_sendMessageTypingAction) {
                    val params = if (peer.type == "channel") mapOf("channel" to peer.id) else mapOf("peer" to peer.id)
                    PnClient.requestWhenReady("msg.typing", params) { }
                }
                reply(onComplete, ts, TLRPC.TL_boolTrue(), null)
                return true
            }
            is TLRPC.TL_messages_updatePinnedMessage -> {
                val peer = resolve(req.peer) ?: return false
                val params = mutableMapOf<String, Any?>("mid" to req.id.toLong(), "on" to !req.unpin)
                if (peer.type == "channel") params["channel"] = peer.id else params["peer"] = peer.id
                PnClient.requestWhenReady("msg.pin", params) { res ->
                    if (PnClient.ok(res)) {
                        PnStore.setPinned(peer.type, peer.id, req.id.toLong(), !req.unpin)
                        PnLive.replace(peer.type, peer.id, req.id.toLong())
                        reply(onComplete, ts, emptyUpdates(), null)
                    } else {
                        reply(onComplete, ts, null, error(tgError(PnClient.errorCode(res))))
                    }
                }
                return true
            }
            is TLRPC.TL_messages_unpinAllMessages -> {
                val peer = resolve(req.peer) ?: return false
                val params = mutableMapOf<String, Any?>()
                if (peer.type == "channel") params["channel"] = peer.id else params["peer"] = peer.id
                PnClient.requestWhenReady("msg.unpin_all", params) { res ->
                    if (PnClient.ok(res)) {
                        PnStore.setAllPinned(peer.type, peer.id, false)
                        PnLive.unpinnedAll(peer.type, peer.id)
                        reply(onComplete, ts, emptyUpdates(), null)
                    } else {
                        reply(onComplete, ts, null, error(tgError(PnClient.errorCode(res))))
                    }
                }
                return true
            }
            is TLRPC.TL_messages_sendPaidReaction -> {
                val peer = resolve(req.peer)
                if (peer == null || peer.type != "channel") { reply(onComplete, ts, null, error("PEER_ID_INVALID")); return true }
                val anon = req.privacy is org.telegram.tgnet.tl.TL_stars.paidReactionPrivacyAnonymous
                val params = mapOf("channel" to peer.id, "mid" to req.msg_id.toLong(), "amount" to req.count.toLong(), "anonymous" to anon)
                PnClient.requestWhenReady("msg.react_paid", params) { res ->
                    if (PnClient.ok(res)) {
                        try {
                            res.getAsJsonObject("message")?.let { PnStore.saveMessage(PnClient.parseMessage(it)) }
                        } catch (_: Throwable) {
                        }
                        PnLive.replace(peer.type, peer.id, req.msg_id.toLong())
                        // second read a moment later: the chip must show the server total, never an older one
                        AndroidUtilities.runOnUIThread({
                            PnClient.requestWhenReady("msg.get", mapOf("channel" to peer.id, "mids" to listOf(req.msg_id.toLong()))) { gr ->
                                if (PnClient.ok(gr)) gr.getAsJsonArray("messages")?.forEach { PnStore.saveMessage(PnClient.parseMessage(it.asJsonObject)) }
                                PnLive.replace(peer.type, peer.id, req.msg_id.toLong())
                            }
                        }, 1200)
                        reply(onComplete, ts, emptyUpdates(), null)
                    } else {
                        reply(onComplete, ts, null, error(when (PnClient.errorCode(res)) {
                            "insufficient_stars" -> "BALANCE_TOO_LOW"
                            "bad_amount" -> "STARS_AMOUNT_INVALID"
                            else -> tgError(PnClient.errorCode(res))
                        }))
                    }
                }
                return true
            }
            is TLRPC.TL_messages_sendReaction -> {
                val peer = resolve(req.peer) ?: return false
                val emoji = (req.reaction.firstOrNull() as? TLRPC.TL_reactionEmoji)?.emoticon ?: ""
                val params = mutableMapOf<String, Any?>("mid" to req.msg_id.toLong(), "emoji" to emoji)
                if (peer.type == "channel") params["channel"] = peer.id else params["peer"] = peer.id
                PnStore.setMyReaction(peer.type, peer.id, req.msg_id.toLong(), emoji)
                PnLive.replace(peer.type, peer.id, req.msg_id.toLong())
                PnClient.requestWhenReady("msg.react", params) { res ->
                    if (PnClient.ok(res)) {
                        val gp = if (peer.type == "channel") mapOf("channel" to peer.id, "mids" to listOf(req.msg_id.toLong()))
                        else mapOf("peer" to peer.id, "mids" to listOf(req.msg_id.toLong()))
                        PnClient.requestWhenReady("msg.get", gp) { gr ->
                            if (PnClient.ok(gr)) gr.getAsJsonArray("messages")?.forEach {
                                PnStore.saveMessage(PnClient.parseMessage(it.asJsonObject))
                            }
                            PnLive.replace(peer.type, peer.id, req.msg_id.toLong())
                        }
                        reply(onComplete, ts, emptyUpdates(), null)
                    } else {
                        val gp2 = if (peer.type == "channel") mapOf("channel" to peer.id, "mids" to listOf(req.msg_id.toLong()))
                        else mapOf("peer" to peer.id, "mids" to listOf(req.msg_id.toLong()))
                        PnClient.requestWhenReady("msg.get", gp2) { gr ->
                            if (PnClient.ok(gr)) gr.getAsJsonArray("messages")?.forEach { PnStore.saveMessage(PnClient.parseMessage(it.asJsonObject)) }
                            PnLive.replace(peer.type, peer.id, req.msg_id.toLong())
                        }
                        reply(onComplete, ts, null, error(tgError(PnClient.errorCode(res))))
                    }
                }
                return true
            }
            is TLRPC.TL_messages_search -> {
                val peer = resolve(req.peer) ?: return false
                val pinned = req.filter is TLRPC.TL_inputMessagesFilterPinned
                val q = req.q ?: ""
                if (!pinned && q.isEmpty()) {
                    reply(onComplete, ts, build(peer, emptyList()), null)
                    return true
                }
                val type = if (pinned) "msg.pins" else "msg.search"
                val params = mutableMapOf<String, Any?>()
                if (peer.type == "channel") params["channel"] = peer.id else params["peer"] = peer.id
                if (!pinned) params["query"] = q
                PnClient.requestWhenReady(type, params) { res ->
                    if (PnClient.ok(res)) {
                        val rows = ArrayList<PnStore.StoredMessage>()
                        res.getAsJsonArray("messages")?.forEach {
                            val m = PnClient.parseMessage(it.asJsonObject)
                            PnStore.saveMessage(m)
                            PnStore.getMessage(peer.type, peer.id, m.id)?.let { r -> rows.add(r) }
                        }
                        reply(onComplete, ts, build(peer, rows.sortedByDescending { it.id }), null)
                    } else {
                        reply(onComplete, ts, null, error(tgError(PnClient.errorCode(res))))
                    }
                }
                return true
            }
            is TLRPC.TL_messages_getDialogs -> {
                reply(onComplete, ts, PnBridge.buildDialogs(), null)
                return true
            }
            is TLRPC.TL_messages_getHistory -> {
                val peer = resolve(req.peer) ?: return false
                history(peer, req, onComplete, ts)
                return true
            }
            is TLRPC.TL_messages_sendMessage -> {
                val peer = resolve(req.peer) ?: return false
                send(slot, peer, req.message ?: "", (req.reply_to as? TLRPC.TL_inputReplyToMessage)?.reply_to_msg_id?.toLong() ?: 0L, req.entities, onComplete, ts)
                return true
            }
            is TLRPC.TL_messages_readHistory -> {
                val rp = resolve(req.peer) ?: return false
                PnStore.saveDsettings(rp.type, rp.id, unreadMark = false)
                if (rp.type == "user") {
                    val upTo = if (req.max_id > 0) req.max_id.toLong() else (PnStore.history("user", rp.id, 1).lastOrNull()?.id ?: 0L)
                    if (upTo > 0) PnClient.requestWhenReady("msg.read", mapOf("peer" to rp.id, "up_to" to upTo)) { }
                }
                val r = TLRPC.TL_messages_affectedMessages()
                r.pts = MessagesStorage.getInstance(slot).lastPtsValue
                r.pts_count = 0
                reply(onComplete, ts, r, null)
                return true
            }
            is TLRPC.TL_contacts_search -> {
                search(req.q ?: "", onComplete, ts)
                return true
            }
            is TLRPC.TL_contacts_resolveUsername -> {
                resolveUsername(req.username ?: "", onComplete, ts)
                return true
            }
            is TLRPC.TL_channels_joinChannel -> {
                val ic = req.channel as? TLRPC.TL_inputChannel ?: return false
                val sid = ic.channel_id - PnBridge.CHANNEL_ID_BASE
                val uname = PnStore.channelUsername(sid) ?: return false
                PnClient.requestWhenReady("channel.join", mapOf("channel" to "@$uname")) { res ->
                    if (PnClient.ok(res)) {
                        res.getAsJsonObject("channel")?.let {
                            val prev = PnStore.getChannel(sid)?.role?.takeIf { r -> r.isNotEmpty() }
                            val pc = PnClient.parseChannel(it).copy(role = prev ?: "member")
                            PnStore.saveChannel(pc)
                            if (pc.welcome.isNotEmpty() && pc.role == "member") PnStore.saveChannelNote(sid, pc.welcome)
                        }
                        PnClient.requestWhenReady("channel.history", mapOf("channel" to sid, "limit" to 100)) { hr ->
                            if (PnClient.ok(hr)) {
                                val ids = HashSet<Long>()
                                PnStore.inTx { hr.getAsJsonArray("messages")?.forEach { m -> val pm = PnClient.parseMessage(m.asJsonObject); ids.add(pm.id); PnStore.saveMessage(pm) } }
                                PnFresh.mark("channel", sid)
                            }
                            PnBridge.syncNow()
                            reply(onComplete, ts, updatesWithChannel(sid), null)
                        }
                    } else {
                        reply(onComplete, ts, null, error(tgError(PnClient.errorCode(res))))
                    }
                }
                return true
            }
            is TLRPC.TL_users_getFullUser -> {
                val sid: Long = when (val iu = req.id) {
                    is TLRPC.TL_inputUser -> iu.user_id - PnVirtualAccount.ID_BASE
                    is TLRPC.TL_inputUserSelf -> PnClient.me?.id ?: return false
                    else -> return false
                }
                if (sid == 0L || sid < -1L) return false
                val slot = PnCtx.slot
                val key = PnCache.userKey(sid)
                val cached = PnCache.get(key)
                if (cached != null) {
                    // cache-first: answer at once from the stored copy; ask the server again in the background only when it is old
                    reply(onComplete, ts, userFullFrom(sid, cached.first), null)
                    val previousTitle = PnStore.userTitle(sid)
                    // A snapshot can be recent even though a previous version never wrote the missing name.
                    val needsName = !PnStore.userDeleted(sid) && PnBridge.isPlaceholderName(previousTitle) && !cached.first.has("nameChecked")
                    if (needsName || !PnCache.isFresh(cached.second)) {
                        fetchUserSnap(sid, cached.first) { snap ->
                            val changed = snap.toString() != cached.first.toString() || PnStore.userTitle(sid) != previousTitle
                            PnCache.put(key, snap)
                            if (changed) PnCache.refreshOpenUser(slot, sid)
                        }
                    }
                } else {
                    fetchUserSnap(sid, null) { snap ->
                        PnCache.put(key, snap)
                        reply(onComplete, ts, userFullFrom(sid, snap), null)
                    }
                }
                return true
            }
            is TLRPC.TL_channels_getAdminedPublicChannels -> {
                reply(onComplete, ts, TLRPC.TL_messages_chats(), null)
                return true
            }
            is TLRPC.TL_channels_getFullChannel -> {
                val ic = req.channel as? TLRPC.TL_inputChannel ?: return false
                val sid = ic.channel_id - PnBridge.CHANNEL_ID_BASE
                if (sid <= 0) return false
                val slot = PnCtx.slot
                val key = PnCache.channelKey(sid)
                val cached = PnCache.get(key)
                if (cached != null) {
                    // cache-first: the stored copy answers at once, the server is asked again in the background when it is old
                    reply(onComplete, ts, channelFullFrom(sid, cached.first), null)
                    if (!PnCache.isFresh(cached.second)) {
                        fetchChannelSnap(sid, cached.first) { snap ->
                            val changed = snap.toString() != cached.first.toString()
                            PnCache.put(key, snap)
                            if (changed) PnCache.refreshOpenChannel(slot, sid)
                        }
                    }
                } else {
                    fetchChannelSnap(sid, null) { snap ->
                        PnCache.put(key, snap)
                        reply(onComplete, ts, channelFullFrom(sid, snap), null)
                    }
                }
                return true
            }
            is TL_account.sendChangePhoneCode -> {
                val number = (req.phone_number ?: "").replace(Regex("\\D"), "")
                PnClient.requestWhenReady("user.request_number_code", if (number.isEmpty()) emptyMap() else mapOf("number" to number)) { res ->
                    if (PnClient.ok(res)) {
                        val code = res.get("code").asString
                        changeNumber = res.get("number").asString
                        PnStockLogin.showBanner(org.telegram.messenger.LocaleController.formatString(org.telegram.messenger.R.string.InuPnCodeIs, code))
                        val t = TLRPC.TL_auth_sentCodeTypeApp()
                        t.length = code.length
                        val r = TLRPC.TL_auth_sentCode()
                        r.type = t
                        r.phone_code_hash = "pn"
                        reply(onComplete, ts, r, null)
                    } else {
                        val c = PnClient.errorCode(res)
                        reply(onComplete, ts, null, error(if (c == "number_taken") "PHONE_NUMBER_OCCUPIED" else "PHONE_NUMBER_INVALID"))
                    }
                }
                return true
            }
            is TL_account.changePhone -> {
                val number = changeNumber ?: (req.phone_number ?: "").replace(Regex("\\D"), "")
                PnClient.requestWhenReady("user.change_number", mapOf("number" to number, "code" to (req.phone_code ?: ""))) { res ->
                    if (PnClient.ok(res)) {
                        PnClient.parseUser(res.getAsJsonObject("user"))?.let { PnCtx.cur.updateMe(it) }
                        PnVirtualAccount.ensure()
                        changeNumber = null
                        reply(onComplete, ts, selfUser(), null)
                    } else {
                        reply(onComplete, ts, null, error("PHONE_CODE_INVALID"))
                    }
                }
                return true
            }
            is TL_account.updateUsername -> {
                val uname = (req.username ?: "").removePrefix("@")
                PnClient.requestWhenReady("user.set_username", mapOf("username" to uname)) { res ->
                    if (PnClient.ok(res)) {
                        PnClient.refreshMe(username = uname)
                        PnVirtualAccount.ensure()
                        reply(onComplete, ts, selfUser(), null)
                    } else {
                        reply(onComplete, ts, null, error(tgError(PnClient.errorCode(res))))
                    }
                }
                return true
            }
            is TL_account.updateProfile -> {
                val name = ((req.first_name ?: "") + " " + (req.last_name ?: "")).trim()
                val aboutSet = (req.flags and 4) != 0
                val doName = name.isNotEmpty()
                if (!aboutSet && !doName) {
                    reply(onComplete, ts, selfUser(), null)
                    return true
                }
                fun finish() {
                    PnVirtualAccount.ensure()
                    reply(onComplete, ts, selfUser(), null)
                }
                fun doNameStep() {
                    if (!doName) { finish(); return }
                    PnClient.requestWhenReady("user.set_name", mapOf("name" to name)) { res ->
                        if (PnClient.ok(res)) {
                            PnClient.refreshMe(name = name)
                            finish()
                        } else {
                            reply(onComplete, ts, null, error(tgError(PnClient.errorCode(res))))
                        }
                    }
                }
                if (aboutSet) {
                    PnClient.requestWhenReady("user.set_about", mapOf("about" to (req.about ?: ""))) { res ->
                        if (PnClient.ok(res)) {
                            PnClient.me?.id?.let { PnCache.patchUserAbout(it, req.about ?: "") }
                            doNameStep()
                        } else {
                            reply(onComplete, ts, null, error(tgError(PnClient.errorCode(res))))
                        }
                    }
                } else {
                    doNameStep()
                }
                return true
            }
            is TL_account.checkUsername -> {
                reply(onComplete, ts, TLRPC.TL_boolTrue(), null)
                return true
            }
            is TLRPC.TL_channels_createChannel -> {
                val title = req.title ?: ""
                val group = req.megagroup
                val temp = "pv" + java.lang.Long.toString(java.util.concurrent.ThreadLocalRandom.current().nextLong(16L * 16 * 16 * 16 * 16 * 16 * 16 * 16), 16).padStart(8, '0')
                val params = mapOf("title" to title, "username" to temp, "about" to (req.about ?: ""), "kind" to if (group) "group" else "channel")
                PnClient.requestWhenReady("channel.create", params) { res ->
                    if (PnClient.ok(res)) {
                        val c = PnClient.parseChannel(res.getAsJsonObject("channel"))
                        PnStore.saveChannel(c.copy(role = "owner"))
                        // the server wrote the creation service message: fetch it first, because a chat-list row needs a stored last message
                        PnClient.requestWhenReady("channel.history", mapOf("channel" to c.id, "limit" to 20)) { hr ->
                            if (PnClient.ok(hr)) PnStore.inTx { hr.getAsJsonArray("messages")?.forEach { PnStore.saveMessage(PnClient.parseMessage(it.asJsonObject)) } }
                            PnFresh.mark("channel", c.id)
                            PnBridge.sync()
                            reply(onComplete, ts, updatesWithChannel(c.id), null)
                        }
                    } else {
                        reply(onComplete, ts, null, error(tgError(PnClient.errorCode(res))))
                    }
                }
                return true
            }
            is TLRPC.TL_channels_updateUsername -> {
                val sid = channelServerId(req.channel) ?: return false
                val uname = (req.username ?: "").removePrefix("@")
                editChannel(sid, mapOf("username" to uname), onComplete, ts) { TLRPC.TL_boolTrue() }
                return true
            }
            is TLRPC.TL_channels_editTitle -> {
                val sid = channelServerId(req.channel) ?: return false
                editChannel(sid, mapOf("title" to (req.title ?: "")), onComplete, ts) { updatesWithChannel(sid) }
                return true
            }
            is TLRPC.TL_messages_editChatAbout -> {
                val p = resolve(req.peer) ?: return false
                if (p.type != "channel") return false
                editChannel(p.id, mapOf("about" to (req.about ?: "")), onComplete, ts) { TLRPC.TL_boolTrue() }
                return true
            }
            is TLRPC.TL_channels_checkUsername -> {
                val sid = channelServerId(req.channel)
                val uname = (req.username ?: "").removePrefix("@")
                if (uname.length < 3) {
                    reply(onComplete, ts, null, error("USERNAME_INVALID"))
                    return true
                }
                PnClient.requestWhenReady("channel.search", mapOf("query" to uname)) { res ->
                    val taken = try { PnClient.ok(res) && parseChannels(res).any { it.username.equals(uname, true) && it.id != sid } } catch (_: Throwable) { false }
                    if (taken) reply(onComplete, ts, null, error("USERNAME_OCCUPIED")) else reply(onComplete, ts, TLRPC.TL_boolTrue(), null)
                }
                return true
            }
            is TLRPC.TL_channels_leaveChannel -> {
                val sid = channelServerId(req.channel) ?: return false
                PnClient.requestWhenReady("channel.leave", mapOf("channel" to sid)) { res ->
                    if (PnClient.ok(res)) {
                        PnStore.getChannel(sid)?.let { PnStore.saveChannel(it.copy(role = "")) }
                        reply(onComplete, ts, updatesWithChannel(sid), null)
                    } else {
                        reply(onComplete, ts, null, error(tgError(PnClient.errorCode(res))))
                    }
                }
                return true
            }
            is TLRPC.TL_channels_deleteChannel -> {
                val sid = channelServerId(req.channel) ?: return false
                PnClient.requestWhenReady("channel.delete", mapOf("channel" to sid)) { res ->
                    if (PnClient.ok(res)) {
                        PnBridge.dropChannel(sid)
                        reply(onComplete, ts, TLRPC.TL_updates(), null)
                    } else {
                        reply(onComplete, ts, null, error(tgError(PnClient.errorCode(res))))
                    }
                }
                return true
            }
            is TLRPC.TL_channels_getChannels -> {
                val r = TLRPC.TL_messages_chats()
                for (ic in req.id) {
                    val sid = (ic as? TLRPC.TL_inputChannel)?.channel_id?.minus(PnBridge.CHANNEL_ID_BASE) ?: continue
                    if (sid <= 0) continue
                    r.chats.add(PnBridge.makeChannel(sid, PnStore.channelTitle(sid), PnStore.channelUsername(sid)))
                }
                reply(onComplete, ts, r, null)
                return true
            }
            is TLRPC.TL_channels_editAdmin -> {
                val sid = channelServerId(req.channel) ?: return false
                val uid = (req.user_id as? TLRPC.TL_inputUser)?.user_id?.minus(PnVirtualAccount.ID_BASE) ?: return false
                val ar = req.admin_rights
                val mask = PnRights.toMask(ar)
                // any right ticked (manage_call counts, it is the inverse bit) makes an admin; all unticked removes the admin
                val isAdmin = ar != null && (mask and PnRights.NO_CALL.inv() != 0 || ar.manage_call)
                PnClient.requestWhenReady("channel.set_role", mapOf("channel" to sid, "user" to uid, "role" to (if (isAdmin) "admin" else "member"), "rights" to mask)) { res ->
                    if (PnClient.ok(res)) {
                        PnRights.setRole(sid, uid, if (isAdmin) "admin" else "member")
                        if (isAdmin) PnRights.setOther(sid, uid, mask)
                        reply(onComplete, ts, updatesWithChannel(sid), null)
                    }
                    else reply(onComplete, ts, null, error(tgError(PnClient.errorCode(res))))
                }
                return true
            }
            is TLRPC.TL_channels_editBanned -> {
                val sid = channelServerId(req.channel) ?: return false
                val uid = (req.participant as? TLRPC.TL_inputPeerUser)?.user_id?.minus(PnVirtualAccount.ID_BASE) ?: return false
                val kick = req.banned_rights?.view_messages == true
                val params = mapOf("channel" to sid, "user" to uid, "ban" to kick)
                val action = if (kick || req.banned_rights?.send_messages == true) "channel.kick" else "channel.unban"
                PnClient.requestWhenReady(action, params) { res ->
                    if (PnClient.ok(res)) reply(onComplete, ts, updatesWithChannel(sid), null)
                    else reply(onComplete, ts, null, error(tgError(PnClient.errorCode(res))))
                }
                return true
            }
            is TLRPC.TL_channels_inviteToChannel -> {
                val sid = channelServerId(req.channel) ?: return false
                val ids = req.users.mapNotNull { (it as? TLRPC.TL_inputUser)?.user_id?.minus(PnVirtualAccount.ID_BASE) }
                if (ids.isEmpty()) return false
                var left = ids.size
                var failure: String? = null
                for (uid in ids) {
                    PnClient.requestWhenReady("channel.add_member", mapOf("channel" to sid, "user" to uid)) { res ->
                        if (!PnClient.ok(res)) failure = PnClient.errorCode(res)
                        if (--left == 0) {
                            val f = failure
                            if (f == null) {
                                val r = TLRPC.TL_messages_invitedUsers()
                                r.updates = updatesWithChannel(sid)
                                reply(onComplete, ts, r, null)
                            } else reply(onComplete, ts, null, error(tgError(f)))
                        }
                    }
                }
                return true
            }
            is TLRPC.TL_channels_getParticipants -> {
                val sid = channelServerId(req.channel) ?: return false
                val filter = req.filter
                val banned = filter is TLRPC.TL_channelParticipantsKicked || filter is TLRPC.TL_channelParticipantsBanned
                val query = (filter as? TLRPC.TL_channelParticipantsSearch)?.q?.trim()?.lowercase() ?: ""
                val onlyAdmins = filter is TLRPC.TL_channelParticipantsAdmins
                val none = filter is TLRPC.TL_channelParticipantsBots
                val type = if (banned) "channel.bans" else "channel.members"
                PnClient.requestWhenReady(type, mapOf("channel" to sid)) { res ->
                    if (!PnClient.ok(res) && PnClient.errorCode(res) == "not_channel_admin") {
                        reply(onComplete, ts, null, error("CHAT_ADMIN_REQUIRED"))
                        return@requestWhenReady
                    }
                    val r = TLRPC.TL_channels_channelParticipants()
                    r.chats.add(PnBridge.makeChannel(sid, PnStore.channelTitle(sid), PnStore.channelUsername(sid)))
                    if (PnClient.ok(res) && !none) {
                        res.getAsJsonArray(if (banned) "users" else "members")?.forEach {
                            val o = it.asJsonObject
                            val u = PnClient.parseUser(o) ?: return@forEach
                            val role = o.get("role")?.takeIf { x -> !x.isJsonNull }?.asString ?: "member"
                            PnRights.setRole(sid, u.id, role)
                            o.get("rights")?.takeIf { x -> !x.isJsonNull }?.let { x -> PnRights.setOther(sid, u.id, x.asInt) }
                            if (onlyAdmins && role != "owner" && role != "admin") return@forEach
                            if (query.isNotEmpty() && !(u.name.lowercase().contains(query) || (u.username ?: "").lowercase().contains(query) || u.number.contains(query))) return@forEach
                            PnStore.saveUser(u)
                            r.users.add(PnBridge.makeUser(u.id, u.name.ifEmpty { PnBridge.anonName(u.id) }, u.username, ""))
                            if (banned) {
                                val bp = TLRPC.TL_channelParticipantBanned()
                                bp.peer = TLRPC.TL_peerUser().also { x -> x.user_id = PnVirtualAccount.ID_BASE + u.id }
                                bp.kicked_by = 0
                                bp.date = (System.currentTimeMillis() / 1000).toInt()
                                bp.banned_rights = TLRPC.TL_chatBannedRights().also { x -> x.view_messages = true }
                                r.participants.add(bp)
                            } else {
                                r.participants.add(participant(u.id, role, sid))
                            }
                        }
                    }
                    r.count = r.participants.size
                    reply(onComplete, ts, r, null)
                }
                return true
            }
            is TLRPC.TL_channels_getParticipant -> {
                val sid = channelServerId(req.channel) ?: return false
                val uid = when (val pp = req.participant) {
                    is TLRPC.TL_inputPeerUser -> pp.user_id - PnVirtualAccount.ID_BASE
                    is TLRPC.TL_inputPeerSelf -> PnClient.me?.id ?: return false
                    else -> return false
                }
                val role = if (uid == PnClient.me?.id) (PnStore.getChannel(sid)?.role ?: "member") else (PnRights.role(sid, uid) ?: "member")
                val r = TLRPC.TL_channels_channelParticipant()
                r.participant = participant(uid, role, sid)
                r.chats.add(PnBridge.makeChannel(sid, PnStore.channelTitle(sid), PnStore.channelUsername(sid)))
                r.users.add(PnBridge.makeUser(uid, PnStore.userTitle(uid), PnStore.userUsername(uid), ""))
                reply(onComplete, ts, r, null)
                return true
            }
            is TLRPC.TL_messages_getPeerSettings -> {
                val r = TLRPC.TL_messages_peerSettings()
                r.settings = TLRPC.TL_peerSettings()
                reply(onComplete, ts, r, null)
                return true
            }
        }
        return false
    }

    internal fun tgError(code: String): String = when (code) {
        "username_taken" -> "USERNAME_OCCUPIED"
        "bad_username" -> "USERNAME_INVALID"
        "not_channel_admin", "not_channel_owner" -> "CHAT_ADMIN_REQUIRED"
        "channel_not_found" -> "CHANNEL_INVALID"
        "bad_title" -> "CHAT_TITLE_EMPTY"
        "blocked" -> "USER_IS_BLOCKED"
        "privacy_restricted" -> "USER_PRIVACY_RESTRICTED"
        "send_not_allowed" -> "CHAT_WRITE_FORBIDDEN"
        "not_allowed" -> "CHAT_ADMIN_REQUIRED"
        "message_not_found" -> "MESSAGE_ID_INVALID"
        "slow_mode" -> "SLOWMODE_WAIT_30"
        "user_deleted" -> "USER_DEACTIVATED"
        else -> code.uppercase()
    }

    private fun createdText(group: Boolean): String {
        val ar = java.util.Locale.getDefault().language == "ar"
        return if (ar) { if (group) "تم إنشاء المجموعة" else "تم إنشاء القناة" } else { if (group) "Group created" else "Channel created" }
    }

    private fun selfUser(): TLRPC.User {
        val me = PnClient.me
        val shown = if (me == null) "" else me.name.ifEmpty { me.number }
        val u = PnBridge.makeUser(me?.id ?: 0, shown, me?.username, me?.number ?: "")
        u.self = true
        return u
    }

    internal fun channelServerId(c: TLRPC.InputChannel?): Long? =
        (c as? TLRPC.TL_inputChannel)?.channel_id?.minus(PnBridge.CHANNEL_ID_BASE)?.takeIf { it > 0 }

    private fun updatesWithChannel(sid: Long): TLRPC.TL_updates {
        val u = TLRPC.TL_updates()
        u.chats.add(PnBridge.makeChannel(sid, PnStore.channelTitle(sid), PnStore.channelUsername(sid)))
        u.date = (System.currentTimeMillis() / 1000).toInt()
        u.seq = 0
        return u
    }

    internal fun participant(userId: Long, role: String, ch: Long = 0L): TLRPC.ChannelParticipant {
        val uid = PnVirtualAccount.ID_BASE + userId
        val p: TLRPC.ChannelParticipant = when (role) {
            "owner" -> TLRPC.TL_channelParticipantCreator().also { it.admin_rights = PnBridge.fullRights() }
            "admin" -> TLRPC.TL_channelParticipantAdmin().also {
                val m = if (ch > 0) (if (userId == PnClient.me?.id) PnRights.mine(ch) else PnRights.other(ch, userId)) else null
                it.admin_rights = if (m != null) PnRights.toTl(m) else PnBridge.fullRights()
                it.can_edit = true
            }
            else -> TLRPC.TL_channelParticipant()
        }
        // do NOT set p.user_id: the stock admin/member lists drop any participant whose legacy user_id equals the signed-in user
        p.peer = TLRPC.TL_peerUser().also { it.user_id = uid }
        p.date = (System.currentTimeMillis() / 1000).toInt()
        return p
    }

    /** Apply a channel.edit on the server, refresh the local copy, then answer with [result]. */
    private fun editChannel(
        sid: Long, patch: Map<String, Any?>, onComplete: RequestDelegate?, ts: RequestDelegateTimestamp?,
        result: () -> TLObject,
    ) {
        PnClient.requestWhenReady("channel.edit", patch + mapOf("channel" to sid)) { res ->
            if (PnClient.ok(res)) {
                val c = PnClient.parseChannel(res.getAsJsonObject("channel"))
                PnStore.saveChannel(c)
                PnBridge.onChannelChanged(sid)
                reply(onComplete, ts, result(), null)
            } else {
                val code = PnClient.errorCode(res)
                AndroidUtilities.runOnUIThread { try { android.widget.Toast.makeText(org.telegram.messenger.ApplicationLoader.applicationContext, "\u26a0 $code", android.widget.Toast.LENGTH_LONG).show() } catch (_: Throwable) {} }
                reply(onComplete, ts, null, error(tgError(code)))
            }
        }
    }

    private fun history(peer: Peer, req: TLRPC.TL_messages_getHistory, onComplete: RequestDelegate?, ts: RequestDelegateTimestamp?) {
        // full59: a channel we can read but hold no role for (membership made server-side) re-syncs roles in the background
        if (peer.type == "channel" && PnStore.getChannel(peer.id)?.role.isNullOrEmpty()) PnBridge.membershipSync()
        val limit = req.limit.coerceIn(1, 100)
        val offsetId = if (req.offset_id > 0) req.offset_id.toLong() else 0L
        val addOffset = req.add_offset
        // Same rule as Telegram: newest-first list, start at the first message older than offset_id, then shift by add_offset.
        fun slice(): Pair<List<PnStore.StoredMessage>, Boolean> {
            // full59: below the floor the store is sparse (old orphan blocks); never serve it as contiguous history
            val floor = PnStore.historyFloor(peer.type, peer.id)
            val desc = PnStore.history(peer.type, peer.id, 3000).filter { floor <= 0 || it.id >= floor || it.id >= PnStore.SVC_BASE }.reversed()
            val p = if (offsetId > 0) desc.indexOfFirst { it.id < offsetId }.let { if (it < 0) desc.size else it } else 0
            val start = (p + addOffset).coerceAtLeast(0)
            val sub = desc.drop(start).take(limit)
            return sub to (start + limit > desc.size)
        }
        var exhausted = false
        fun finish() {
            reply(onComplete, ts, build(peer, slice().first), null)
        }
        fun more() {
            val (sub, needMore) = slice()
            val floor = PnStore.historyFloor(peer.type, peer.id)
            if (!needMore || exhausted || floor == -1L || !PnClient.isReady) {
                reply(onComplete, ts, build(peer, sub), null)
                return
            }
            // full59: continue right below the contiguous newest block (the floor), never below an old orphan block
            val oldest = if (floor > 0) floor
            else sub.filter { it.id < PnStore.SVC_BASE }.minOfOrNull { it.id }
                ?: PnStore.history(peer.type, peer.id, 3000).filter { it.id < PnStore.SVC_BASE }.minOfOrNull { it.id } ?: 0L
            val params = if (peer.type == "channel") mapOf("channel" to peer.id, "limit" to 100, "before_id" to oldest) else mapOf("peer" to peer.id, "limit" to 100, "before_id" to oldest)
            val live = {
                PnClient.requestWhenReady(if (peer.type == "channel") "channel.history" else "msg.history", params) { res ->
                    var n = 0
                    var minId = Long.MAX_VALUE
                    if (PnClient.ok(res)) PnStore.inTx { res.getAsJsonArray("messages")?.forEach { val m = PnClient.parseMessage(it.asJsonObject); PnStore.saveMessage(m); if (m.id < PnStore.SVC_BASE) minId = minOf(minId, m.id); n++ } }
                    if (n == 0) { PnStore.setHistoryFloor(peer.type, peer.id, -1L); exhausted = true }
                    else if (minId != Long.MAX_VALUE) PnStore.setHistoryFloor(peer.type, peer.id, minId)
                    more()
                }
            }
            if (peer.type != "channel" || oldest <= 0L) { live(); return }
            // E: try a sealed static page first (one file instead of 100 DB reads); any doubt falls back to channel.history
            PnClient.requestWhenReady("snap.page", mapOf("channel" to peer.id, "before_id" to oldest)) { sr ->
                val mid = if (PnClient.ok(sr)) sr.get("media_id")?.takeIf { !it.isJsonNull }?.asString else null
                if (mid == null) { live(); return@requestWhenReady }
                Thread {
                    var n = 0
                    var minId = Long.MAX_VALUE
                    try {
                        val body = PnMedia.fetchSnapPage(mid)
                        if (body != null) {
                            val arr = com.google.gson.JsonParser.parseString(body).asJsonObject.getAsJsonArray("messages")
                            PnStore.inTx {
                                arr?.forEach {
                                    val m = PnClient.parseMessage(it.asJsonObject)
                                    if (m.id < oldest) { PnStore.saveMessage(m); if (m.id < PnStore.SVC_BASE) minId = minOf(minId, m.id); n++ }
                                }
                            }
                        }
                    } catch (_: Throwable) { n = 0 }
                    if (n == 0) live() else { if (minId != Long.MAX_VALUE) PnStore.setHistoryFloor(peer.type, peer.id, minId); more() }
                }.start()
            }
        }
        val merge = { res: JsonObject ->
            // full40 diagnostics: one line per history reply for a channel I am not a member of (file pn_f1.log in the app files folder)
            if (peer.type == "channel" && PnStore.getChannel(peer.id)?.role.isNullOrEmpty()) {
                try {
                    val f = java.io.File(org.telegram.messenger.ApplicationLoader.applicationContext.filesDir, "pn_f1.log")
                    if (f.length() > 20000) f.delete()
                    f.appendText(System.currentTimeMillis().toString() + " history ch=" + peer.id + " ok=" + PnClient.ok(res) + " n=" + (res.getAsJsonArray("messages")?.size() ?: -1) + " err=" + (if (PnClient.ok(res)) "" else PnClient.errorCode(res)) + " stored=" + PnStore.history("channel", peer.id, 5).size + "\n")
                } catch (_: Throwable) {}
            }
            if (PnClient.ok(res)) {
                PnResume.type = peer.type; PnResume.id = peer.id
                val ids = HashSet<Long>()
                PnStore.inTx {
                    res.getAsJsonArray("messages")?.forEach {
                        val m = PnClient.parseMessage(it.asJsonObject)
                        ids.add(m.id)
                        PnStore.saveMessage(m)
                    }
                    PnStore.reconcile(peer.type, peer.id, ids, 100)
                    PnStore.noteNewestPage(peer.type, peer.id, ids)
                }
                PnFresh.mark(peer.type, peer.id)
            }
            more()
        }
        if (!PnClient.isReady) PnClient.connect()
        if (!PnClient.isReady && slice().first.isNotEmpty()) {
            // Offline or still connecting: show what is stored. With nothing stored, wait for the socket and fetch instead of
            // answering "empty" (that is what made a channel look empty on its first open right after login).
            finish()
        } else if (PnClient.isReady && offsetId == 0L && PnFresh.isFresh(peer.type, peer.id) && !slice().second) {
            // History for this chat was fetched since the socket connected and live pushes keep it current: answer from the store now.
            finish()
        } else if (peer.type == "channel") {
            PnClient.requestWhenReady("channel.history", mapOf("channel" to peer.id, "limit" to 100), merge)
        } else {
            PnClient.requestWhenReady("msg.history", mapOf("peer" to peer.id, "limit" to 100), merge)
        }
    }

    /** A user we hold no row for must not go out as a stub named by its id: the stock cache would keep that name over the good one. */
    private fun addStoredUser(res: TLRPC.messages_Messages, id: Long) {
        if (!PnStore.hasUser(id)) {
            val known = try { org.telegram.messenger.MessagesController.getInstance(PnCtx.slot).getUser(PnBridge.userPeerId(id)) != null } catch (_: Throwable) { false }
            if (known) return
        }
        res.users.add(PnBridge.makeUser(id, PnStore.userTitle(id), PnStore.userUsername(id), ""))
    }

    internal fun build(peer: Peer, rows: List<PnStore.StoredMessage>): TLRPC.messages_Messages {
        val res: TLRPC.messages_Messages = if (peer.type == "channel") {
            TLRPC.TL_messages_channelMessages().also { it.pts = 1 }
        } else {
            TLRPC.TL_messages_messages()
        }
        val seen = HashSet<Long>()
        val me = PnClient.me
        if (me != null) {
            res.users.add(PnBridge.makeUser(me.id, me.name.ifEmpty { me.number }, me.username, me.number))
            seen.add(me.id)
        }
        if (peer.type == "channel") {
            res.chats.add(PnBridge.makeChannel(peer.id, PnStore.channelTitle(peer.id), PnStore.channelUsername(peer.id)))
        } else if (seen.add(peer.id)) {
            addStoredUser(res, peer.id)
        }
        for (m in rows) {
            if (seen.add(m.fromId)) addStoredUser(res, m.fromId)
            res.messages.add(PnBridge.makeMessage(m, peer.type, peer.id, false))
        }
        res.count = rows.size
        return res
    }

    internal fun emptyUpdates(): TLRPC.TL_updates {
        val u = TLRPC.TL_updates()
        u.date = (System.currentTimeMillis() / 1000).toInt()
        u.seq = 0
        return u
    }

    internal fun affected(slot: Int): TLRPC.TL_messages_affectedMessages {
        val r = TLRPC.TL_messages_affectedMessages()
        r.pts = MessagesStorage.getInstance(slot).lastPtsValue
        r.pts_count = 0
        return r
    }

    private fun send(slot: Int, peer: Peer, text: String, replyTo: Long, entities: List<TLRPC.MessageEntity>?, onComplete: RequestDelegate?, ts: RequestDelegateTimestamp?) {
        val done = { res: JsonObject ->
            if (PnClient.ok(res)) {
                val msg = PnClient.parseMessage(res.getAsJsonObject("message"))
                PnStore.saveMessage(msg)
                val r = TLRPC.TL_updateShortSentMessage()
                r.out = true
                r.id = msg.id.toInt()
                r.pts = MessagesStorage.getInstance(slot).lastPtsValue + 1
                r.pts_count = 1
                r.date = (msg.ts / 1000).toInt()
                try {
                    val tmp = TLRPC.TL_message()
                    tmp.message = msg.text
                    PnBridge.applyStoredEntities(tmp, msg.ents)
                    PnBridge.addEntities(tmp)
                    if (tmp.entities.isNotEmpty()) { r.entities.addAll(tmp.entities); r.flags = r.flags or 128 }
                } catch (_: Throwable) {
                }
                reply(onComplete, ts, r, null)
            } else {
                if (peer.type == "user" && PnClient.errorCode(res) == "blocked") PnBridge.showBlockedNote(peer.id)
                reply(onComplete, ts, null, error(tgError(PnClient.errorCode(res))))
            }
        }
        val sp = mutableMapOf<String, Any?>("text" to text, "reply_to" to replyTo)
        PnEnts.put(sp, entities, text)
        if (peer.type == "channel") {
            sp["channel"] = peer.id
            PnClient.requestWhenReady("channel.post", sp, done)
        } else {
            sp["to"] = peer.id
            PnClient.requestWhenReady("msg.send", sp, done)
        }
    }

    private fun peerUser(id: Long) = TLRPC.TL_peerUser().also { it.user_id = PnVirtualAccount.ID_BASE + id }
    private fun peerChannel(id: Long) = TLRPC.TL_peerChannel().also { it.channel_id = PnBridge.CHANNEL_ID_BASE + id }

    private fun parseChannels(res: JsonObject): List<PnClient.PnChannel> =
        res.getAsJsonArray("channels")?.map {
            val o = it.asJsonObject
            PnClient.PnChannel(
                o.get("id").asLong,
                o.get("title")?.takeIf { !it.isJsonNull }?.asString ?: "",
                o.get("username")?.takeIf { !it.isJsonNull }?.asString ?: "",
                null,
            )
        } ?: emptyList()

    private fun parseUsers(res: JsonObject): List<PnClient.PnUser> =
        res.getAsJsonArray("users")?.mapNotNull { PnClient.parseUser(it.asJsonObject) } ?: emptyList()

    private fun search(q: String, onComplete: RequestDelegate?, ts: RequestDelegateTimestamp?) {
        val query = q.removePrefix("@").trim()
        val out = TLRPC.TL_contacts_found()
        if (query.length < 2) {
            reply(onComplete, ts, out, null)
            return
        }
        PnClient.requestWhenReady("user.search", mapOf("query" to query)) { ur ->
            PnClient.requestWhenReady("channel.search", mapOf("query" to query)) { cr ->
                if (PnClient.ok(ur)) {
                    for (u in parseUsers(ur)) {
                        if (u.id == PnClient.me?.id) continue
                        PnStore.saveUser(u)
                        out.users.add(PnBridge.makeUser(u.id, u.name.ifEmpty { PnBridge.anonName(u.id) }, u.username, ""))
                        out.results.add(peerUser(u.id))
                    }
                }
                if (PnClient.ok(cr)) {
                    for (c in parseChannels(cr)) {
                        PnStore.saveChannel(c)
                        out.chats.add(PnBridge.makeChannel(c.id, c.title, c.username))
                        out.results.add(peerChannel(c.id))
                    }
                }
                reply(onComplete, ts, out, null)
            }
        }
    }

    private fun resolveUsername(name: String, onComplete: RequestDelegate?, ts: RequestDelegateTimestamp?) {
        val uname = name.removePrefix("@").trim()
        if (uname.isEmpty()) {
            reply(onComplete, ts, null, error("USERNAME_NOT_OCCUPIED"))
            return
        }
        PnClient.requestWhenReady("user.search", mapOf("query" to uname)) { ur ->
            val u = if (PnClient.ok(ur)) parseUsers(ur).firstOrNull { it.username.equals(uname, true) } else null
            if (u != null) {
                PnStore.saveUser(u)
                val r = TLRPC.TL_contacts_resolvedPeer()
                r.peer = peerUser(u.id)
                r.users.add(PnBridge.makeUser(u.id, u.name.ifEmpty { PnBridge.anonName(u.id) }, u.username, ""))
                reply(onComplete, ts, r, null)
            } else {
                PnClient.requestWhenReady("channel.search", mapOf("query" to uname)) { cr ->
                    val c = if (PnClient.ok(cr)) parseChannels(cr).firstOrNull { it.username.equals(uname, true) } else null
                    if (c != null) {
                        PnStore.saveChannel(c)
                        val r = TLRPC.TL_contacts_resolvedPeer()
                        r.peer = peerChannel(c.id)
                        r.chats.add(PnBridge.makeChannel(c.id, c.title, c.username))
                        reply(onComplete, ts, r, null)
                    } else {
                        reply(onComplete, ts, null, error("USERNAME_NOT_OCCUPIED"))
                    }
                }
            }
        }
    }
}
