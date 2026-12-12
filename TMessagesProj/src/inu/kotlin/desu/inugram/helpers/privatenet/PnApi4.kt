package desu.inugram.helpers.privatenet

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import org.telegram.messenger.MessagesStorage
import org.telegram.tgnet.RequestDelegate
import org.telegram.tgnet.RequestDelegateTimestamp
import org.telegram.tgnet.TLObject
import org.telegram.tgnet.TLRPC
import org.telegram.tgnet.Vector
import org.telegram.tgnet.tl.TL_account
import org.telegram.tgnet.tl.TL_update

/**
 * Fourth batch of stock requests: delete for me vs for both, clear history / delete chat, forward,
 * load messages by id (reply previews), users by id.
 */
object PnApi4 {

    private fun slot() = PnVirtualAccount.virtualSlot()

    /** Temporary on-device diagnostics while the forward failure is being pinned down. */
    private fun diagSend(text: String) {
        if (!PN_DIAG) return
        org.telegram.messenger.AndroidUtilities.runOnUIThread {
            try {
                android.widget.Toast.makeText(org.telegram.messenger.ApplicationLoader.applicationContext, text, android.widget.Toast.LENGTH_LONG).show()
            } catch (_: Throwable) {
            }
        }
    }

    fun handle(req: TLObject, onComplete: RequestDelegate?, ts: RequestDelegateTimestamp?): Boolean {
        when (req) {
            is TLRPC.TL_auth_logOut -> {
                val sl = slot()
                val tok = PnClient.token()
                if (tok == null) {
                    PnVirtualAccount.removeSession(sl)
                    PnApi.reply(onComplete, ts, TLRPC.TL_auth_loggedOut(), null)
                    return true
                }
                // the server must end this session; if it cannot be reached now, the token is revoked at the next connection
                PnRevoke.add(tok)
                PnClient.requestWhenReady("auth.logout", emptyMap<String, Any?>()) { res ->
                    if (PnClient.ok(res)) PnRevoke.done(tok)
                    PnVirtualAccount.removeSession(sl)
                    PnApi.reply(onComplete, ts, TLRPC.TL_auth_loggedOut(), null)
                }
                return true
            }
            is TLRPC.TL_messages_deleteMessages -> {
                val ids = req.id.map { it.toLong() }
                val byPeer = ids.groupBy { PnStore.dmPeerOf(it) }
                if (PnPolicy.LOCAL_DELETE_ONLY) {
                    for ((pid, list) in byPeer) if (pid != null) PnPolicy.localDelete("user", pid, list)
                    PnApi.reply(onComplete, ts, PnApi.affected(slot()), null)
                    return true
                }
                val both = true // DMs: always delete for both sides
                var left = byPeer.size
                if (left == 0) { PnApi.reply(onComplete, ts, PnApi.affected(slot()), null); return true }
                for ((pid, list) in byPeer) {
                    if (pid == null) {
                        // not in the local store: nothing to delete on the server we can address
                        if (--left <= 0) PnApi.reply(onComplete, ts, PnApi.affected(slot()), null)
                        continue
                    }
                    PnClient.requestWhenReady("msg.delete", mapOf("peer" to pid, "ids" to list, "both" to both)) { res ->
                        PnLive.logDel("send dm reply ok=" + PnClient.ok(res) + " ids=" + list.size)
                        if (PnClient.ok(res)) PnLive.deleted("user", pid, res.getAsJsonArray("ids")?.map { it.asLong } ?: list)
                        if (--left <= 0) PnApi.reply(onComplete, ts, PnApi.affected(slot()), null)
                    }
                }
                return true
            }
            is TLRPC.TL_messages_getMessagesViews -> {
                val peer = PnApi.resolve(req.peer) ?: return false
                if (peer.type != "channel") return false
                val ids = req.id.map { it.toLong() }
                fun build(): TLRPC.TL_messages_messageViews {
                    val r = TLRPC.TL_messages_messageViews()
                    for (id in ids) {
                        val mv = TLRPC.TL_messageViews()
                        mv.views = PnViews.get(peer.id, id)
                        mv.flags = mv.flags or 1
                        r.views.add(mv)
                    }
                    return r
                }
                if (!req.increment) {
                    PnApi.reply(onComplete, ts, build(), null)
                    return true
                }
                PnClient.requestWhenReady("msg.views", mapOf("channel" to peer.id, "mids" to ids)) { res ->
                    try {
                        val vo = res.getAsJsonObject("views")
                        if (vo != null) for (id in ids) vo.get(id.toString())?.takeIf { !it.isJsonNull }?.asInt?.let { PnViews.put(peer.id, id, it) }
                    } catch (_: Throwable) {
                    }
                    PnApi.reply(onComplete, ts, build(), null)
                }
                return true
            }
            is TLRPC.TL_messages_searchGlobal -> {
                val q = (req.q ?: "").trim()
                val out = TLRPC.TL_messages_messages()
                val me = PnClient.me
                if (q.isEmpty() || me == null) {
                    PnApi.reply(onComplete, ts, out, null)
                    return true
                }
                PnClient.requestWhenReady("msg.search", mapOf("query" to q, "limit" to 50)) { res ->
                    if (!PnClient.ok(res)) {
                        PnApi.reply(onComplete, ts, null, PnApi.error(PnApi.tgError(PnClient.errorCode(res))))
                        return@requestWhenReady
                    }
                    val seenU = HashSet<Long>()
                    val seenC = HashSet<Long>()
                    out.users.add(PnBridge.makeUser(me.id, me.name.ifEmpty { me.number }, me.username, me.number)); seenU.add(me.id)
                    val items = ArrayList<Pair<Long, TLRPC.Message>>()
                    try {
                        res.getAsJsonArray("messages")?.forEach {
                            val m = PnClient.parseMessage(it.asJsonObject)
                            m.from?.let { u -> PnStore.saveUser(u) }
                            PnStore.saveMessage(m)
                            val pid = if (m.fromId == me.id) m.toId else m.fromId
                            val st = PnStore.getMessage("user", pid, m.id) ?: return@forEach
                            if (seenU.add(pid)) out.users.add(PnBridge.makeUser(pid, PnStore.userTitle(pid), PnStore.userUsername(pid), ""))
                            if (seenU.add(m.fromId)) out.users.add(PnBridge.makeUser(m.fromId, PnStore.userTitle(m.fromId), PnStore.userUsername(m.fromId), ""))
                            items.add(m.ts to PnBridge.makeMessage(st, "user", pid, false))
                        }
                        res.getAsJsonArray("channel_hits")?.forEach {
                            val o = it.asJsonObject
                            val co = o.getAsJsonObject("channel")
                            val cid = co.get("id").asLong
                            val m = PnClient.parseMessage(o.getAsJsonObject("message"))
                            m.from?.let { u -> PnStore.saveUser(u) }
                            PnStore.saveMessage(m)
                            val st = PnStore.getMessage("channel", cid, m.id) ?: return@forEach
                            if (seenC.add(cid)) out.chats.add(PnBridge.makeChannel(cid, PnStore.channelTitle(cid).ifEmpty { co.get("title")?.asString ?: "" }, PnStore.channelUsername(cid) ?: co.get("username")?.takeIf { x -> !x.isJsonNull }?.asString))
                            if (m.fromId != 0L && seenU.add(m.fromId)) out.users.add(PnBridge.makeUser(m.fromId, PnStore.userTitle(m.fromId), PnStore.userUsername(m.fromId), ""))
                            items.add(m.ts to PnBridge.makeMessage(st, "channel", cid, false))
                        }
                    } catch (_: Throwable) {
                    }
                    for ((_, m) in items.sortedByDescending { it.first }) out.messages.add(m)
                    out.count = out.messages.size
                    PnApi.reply(onComplete, ts, out, null)
                }
                return true
            }
            is TLRPC.TL_messages_sendMessage -> {
                if (req.schedule_date != 0) {
                    val peer = PnApi.resolve(req.peer) ?: return false
                    val params = mutableMapOf<String, Any?>("text" to (req.message ?: ""), "due" to req.schedule_date.toLong() * 1000L,
                        "reply_to" to ((req.reply_to as? TLRPC.TL_inputReplyToMessage)?.reply_to_msg_id?.toLong() ?: 0L))
                    PnEnts.put(params, req.entities, req.message ?: "")
                    if (peer.type == "channel") params["channel"] = peer.id else params["to"] = peer.id
                    PnClient.requestWhenReady("sched.add", params) { res ->
                        if (!PnClient.ok(res)) {
                            PnApi.reply(onComplete, ts, null, PnApi.error(PnApi.tgError(PnClient.errorCode(res))))
                            return@requestWhenReady
                        }
                        val it0 = res.getAsJsonObject("item")
                        val upd = TLRPC.TL_updates()
                        upd.date = (System.currentTimeMillis() / 1000).toInt()
                        val idu = TL_update.TL_updateMessageID()
                        idu.id = (SCHED_BASE + it0.get("id").asLong).toInt()
                        idu.random_id = req.random_id
                        upd.updates.add(idu)
                        val u = TL_update.TL_updateNewScheduledMessage()
                        u.message = schedMessage(it0, peer)
                        upd.updates.add(u)
                        PnApi.reply(onComplete, ts, upd, null)
                    }
                    return true
                }
            }
            is TLRPC.TL_messages_getScheduledHistory -> {
                val peer = PnApi.resolve(req.peer) ?: return false
                val params = mutableMapOf<String, Any?>()
                if (peer.type == "channel") params["channel"] = peer.id else params["peer"] = peer.id
                PnClient.requestWhenReady("sched.list", params) { res ->
                    val out = TLRPC.TL_messages_messages()
                    val me = PnClient.me
                    if (me != null) out.users.add(PnBridge.makeUser(me.id, me.name.ifEmpty { me.number }, me.username, me.number))
                    if (peer.type == "channel") out.chats.add(PnBridge.makeChannel(peer.id, PnStore.channelTitle(peer.id), PnStore.channelUsername(peer.id)))
                    else out.users.add(PnBridge.makeUser(peer.id, PnStore.userTitle(peer.id), PnStore.userUsername(peer.id), ""))
                    if (PnClient.ok(res)) res.getAsJsonArray("items")?.forEach { out.messages.add(schedMessage(it.asJsonObject, peer)) }
                    out.count = out.messages.size
                    PnApi.reply(onComplete, ts, out, null)
                }
                return true
            }
            is TLRPC.TL_messages_getScheduledMessages -> {
                PnApi.reply(onComplete, ts, TLRPC.TL_messages_messages(), null)
                return true
            }
            is TLRPC.TL_messages_deleteScheduledMessages, is TLRPC.TL_messages_sendScheduledMessages -> {
                val isSend = req is TLRPC.TL_messages_sendScheduledMessages
                val rp = if (req is TLRPC.TL_messages_deleteScheduledMessages) req.peer else (req as TLRPC.TL_messages_sendScheduledMessages).peer
                val ids = if (req is TLRPC.TL_messages_deleteScheduledMessages) req.id else (req as TLRPC.TL_messages_sendScheduledMessages).id
                val peer = PnApi.resolve(rp) ?: return false
                val sids = ids.map { it.toLong() - SCHED_BASE }.filter { it > 0 }
                PnClient.requestWhenReady(if (isSend) "sched.send_now" else "sched.delete", mapOf("ids" to sids)) { _ ->
                    val upd = TLRPC.TL_updates()
                    upd.date = (System.currentTimeMillis() / 1000).toInt()
                    val du = TL_update.TL_updateDeleteScheduledMessages()
                    du.peer = if (peer.type == "channel") TLRPC.TL_peerChannel().also { it.channel_id = PnBridge.channelChatId(peer.id) }
                    else TLRPC.TL_peerUser().also { it.user_id = PnBridge.userPeerId(peer.id) }
                    du.messages.addAll(ids)
                    upd.updates.add(du)
                    PnApi.reply(onComplete, ts, upd, null)
                }
                return true
            }
            is TLRPC.TL_messages_sendMedia -> {
                if (req.media is TLRPC.TL_inputMediaPoll) return sendPoll(req, onComplete, ts)
            }
            is TLRPC.TL_messages_sendVote -> {
                val peer = PnApi.resolve(req.peer) ?: return false
                val opts = req.options.map { (it.firstOrNull() ?: 0).toInt() and 0xff }
                val params = mutableMapOf<String, Any?>("mid" to req.msg_id.toLong(), "options" to opts)
                if (peer.type == "channel") params["channel"] = peer.id else params["peer"] = peer.id
                PnClient.requestWhenReady("poll.vote", params) { res ->
                    if (!PnClient.ok(res)) {
                        PnApi.reply(onComplete, ts, null, PnApi.error(PnApi.tgError(PnClient.errorCode(res))))
                        return@requestWhenReady
                    }
                    PnStore.setEnts(peer.type, peer.id, req.msg_id.toLong(), res.getAsJsonObject("poll").toString())
                    PnLive.replace(peer.type, peer.id, req.msg_id.toLong())
                    val u = TLRPC.TL_updates()
                    u.date = (System.currentTimeMillis() / 1000).toInt()
                    PnApi.reply(onComplete, ts, u, null)
                }
                return true
            }
            is TLRPC.TL_messages_getPollResults -> {
                val u = TLRPC.TL_updates()
                u.date = (System.currentTimeMillis() / 1000).toInt()
                PnApi.reply(onComplete, ts, u, null)
                return true
            }
            is TLRPC.TL_messages_report -> {
                val peer = PnApi.resolve(req.peer)
                if (peer == null || (peer.type != "user" && peer.type != "channel")) return false
                val reason = if (req.option != null && req.option.isNotEmpty()) String(req.option, Charsets.UTF_8) else ""
                val p = mutableMapOf<String, Any?>("reason" to (reason + (if ((req.message ?: "").isNotEmpty()) ": " + req.message else "")), "msg_ids" to req.id.map { it.toLong() })
                if (peer.type == "channel") p["channel"] = peer.id else p["peer"] = peer.id
                PnClient.requestWhenReady("report.submit", p) { res ->
                    if (PnClient.ok(res)) PnApi.reply(onComplete, ts, TLRPC.TL_reportResultReported(), null)
                    else PnApi.reply(onComplete, ts, null, PnApi.error(PnApi.tgError(PnClient.errorCode(res))))
                }
                return true
            }
            is TL_account.updateStatus -> {
                PnApi.reply(onComplete, ts, TLRPC.TL_boolTrue(), null)
                return true
            }
            is TLRPC.TL_messages_setDefaultReaction -> {
                PnApi.reply(onComplete, ts, TLRPC.TL_boolTrue(), null)
                return true
            }
            is TLRPC.TL_messages_deleteHistory -> {
                val peer = PnApi.resolve(req.peer) ?: return false
                if (peer.type != "user") return false
                if (PnPolicy.LOCAL_DELETE_ONLY) {
                    PnPolicy.localDelete("user", peer.id, PnStore.storedIds("user", peer.id, req.max_id.toLong()))
                    val r0 = TLRPC.TL_messages_affectedHistory()
                    r0.pts = MessagesStorage.getInstance(slot()).lastPtsValue
                    r0.pts_count = 0
                    r0.offset = 0
                    PnApi.reply(onComplete, ts, r0, null)
                    return true
                }
                val params = mutableMapOf<String, Any?>("peer" to peer.id, "both" to req.revoke)
                if (req.max_id > 0) params["max_id"] = req.max_id.toLong()
                PnClient.requestWhenReady("msg.clear", params) { res ->
                    if (PnClient.ok(res)) {
                        val ids = res.getAsJsonArray("ids")?.map { it.asLong } ?: emptyList()
                        PnLive.deleted("user", peer.id, ids)
                        val r = TLRPC.TL_messages_affectedHistory()
                        r.pts = MessagesStorage.getInstance(slot()).lastPtsValue
                        r.pts_count = 0
                        r.offset = 0
                        PnApi.reply(onComplete, ts, r, null)
                    } else {
                        PnApi.reply(onComplete, ts, null, PnApi.error(PnApi.tgError(PnClient.errorCode(res))))
                    }
                }
                return true
            }
            is TLRPC.TL_channels_deleteHistory -> {
                val sid = PnApi.channelServerId(req.channel) ?: return false
                if (PnPolicy.LOCAL_DELETE_ONLY) {
                    PnPolicy.localDelete("channel", sid, PnStore.storedIds("channel", sid, req.max_id.toLong()))
                    val r0 = TLRPC.TL_messages_affectedHistory()
                    r0.pts = MessagesStorage.getInstance(slot()).lastPtsValue
                    r0.pts_count = 0
                    r0.offset = 0
                    PnApi.reply(onComplete, ts, r0, null)
                    return true
                }
                val params = mutableMapOf<String, Any?>("channel" to sid)
                if (req.max_id > 0) params["max_id"] = req.max_id.toLong()
                PnClient.requestWhenReady("channel.clear", params) { res ->
                    if (PnClient.ok(res)) {
                        val ids = res.getAsJsonArray("ids")?.map { it.asLong } ?: emptyList()
                        PnLive.deleted("channel", sid, ids)
                        val r = TLRPC.TL_messages_affectedHistory()
                        r.pts = MessagesStorage.getInstance(slot()).lastPtsValue
                        r.pts_count = 0
                        r.offset = 0
                        PnApi.reply(onComplete, ts, r, null)
                    } else {
                        PnApi.reply(onComplete, ts, null, PnApi.error(PnApi.tgError(PnClient.errorCode(res))))
                    }
                }
                return true
            }
            is TLRPC.TL_messages_forwardMessages -> {
                val from = PnApi.resolve(req.from_peer) ?: return false
                val to = PnApi.resolve(req.to_peer) ?: return false
                forward(from, to, req, onComplete, ts)
                return true
            }
            is TLRPC.TL_messages_getMessages -> {
                val rows = ArrayList<Pair<PnApi.Peer, PnStore.StoredMessage>>()
                for (id in req.id) {
                    val pid = PnStore.dmPeerOf(id.toLong()) ?: continue
                    PnStore.getMessage("user", pid, id.toLong())?.let { rows.add(PnApi.Peer("user", pid) to it) }
                }
                PnApi.reply(onComplete, ts, buildMixed(rows), null)
                return true
            }
            is TLRPC.TL_channels_getMessages -> {
                val sid = PnApi.channelServerId(req.channel) ?: return false
                val peer = PnApi.Peer("channel", sid)
                val want = req.id.map { it.toLong() }
                val missing = want.filter { PnStore.getMessage("channel", sid, it) == null }
                val finish = {
                    val rows = want.mapNotNull { PnStore.getMessage("channel", sid, it) }
                    PnApi.reply(onComplete, ts, PnApi.build(peer, rows), null)
                }
                if (missing.isEmpty() || !PnClient.isReady) finish()
                else PnClient.requestWhenReady("msg.get", mapOf("channel" to sid, "mids" to missing)) { res ->
                    if (PnClient.ok(res)) res.getAsJsonArray("messages")?.forEach { PnStore.saveMessage(PnClient.parseMessage(it.asJsonObject)) }
                    finish()
                }
                return true
            }
            is TLRPC.TL_messages_getPinnedDialogs -> {
                // Stock asks for the pinned dialogs after the list loads and unpins any local pin that is missing from
                // the answer, so this must return exactly the pinned conversations, top first.
                val pinned = if (req.folder_id != 0) emptyList() else PnStore.conversations()
                    .map { Triple(it.peerType, it.peerId, PnStore.dsettings(it.peerType, it.peerId).pinRank) }
                    .filter { it.third > 0 }
                    .sortedByDescending { it.third }
                    .map { it.first to it.second }
                PnApi.reply(onComplete, ts, PnBridge.buildPeerDialogs(pinned), null)
                return true
            }
            is TLRPC.TL_messages_getPeerDialogs -> {
                val peers = req.peers.mapNotNull { dp ->
                    (dp as? TLRPC.TL_inputDialogPeer)?.peer?.let { p -> PnApi.resolve(p) }
                }.map { it.type to it.id }
                // a channel with nothing stored yet: fetch its newest posts first so the dialog carries a real top message
                val missing = peers.filter { it.first == "channel" && PnStore.history("channel", it.second, 1).isEmpty() }
                if (missing.isEmpty()) {
                    PnApi.reply(onComplete, ts, PnBridge.buildPeerDialogs(peers), null)
                    return true
                }
                val left = java.util.concurrent.atomic.AtomicInteger(missing.size)
                for ((_, cid) in missing) {
                    PnClient.requestWhenReady("channel.history", mapOf("channel" to cid, "limit" to 30)) { res ->
                        try {
                            if (PnClient.ok(res)) PnStore.inTx { res.getAsJsonArray("messages")?.forEach { PnStore.saveMessage(PnClient.parseMessage(it.asJsonObject)) } }
                        } catch (_: Throwable) {}
                        if (left.decrementAndGet() <= 0) PnApi.reply(onComplete, ts, PnBridge.buildPeerDialogs(peers), null)
                    }
                }
                return true
            }
            is TLRPC.TL_messages_getUnreadMentions -> {
                val peer = PnApi.resolve(req.peer) ?: return false
                if (peer.type != "channel") {
                    val empty = TLRPC.TL_messages_messages()
                    empty.count = 0
                    PnApi.reply(onComplete, ts, empty, null)
                    return true
                }
                PnClient.requestWhenReady("channel.mentions", mapOf("channel" to peer.id, "limit" to req.limit)) { res ->
                    if (PnClient.ok(res)) {
                        res.getAsJsonArray("messages")?.forEach { PnStore.saveMessage(PnClient.parseMessage(it.asJsonObject)) }
                        val rows = res.getAsJsonArray("messages")?.mapNotNull {
                            PnStore.getMessage("channel", peer.id, it.asJsonObject.get("id").asLong)
                        } ?: emptyList()
                        PnApi.reply(onComplete, ts, PnApi.build(peer, rows), null)
                    } else {
                        PnApi.reply(onComplete, ts, null, PnApi.error(PnApi.tgError(PnClient.errorCode(res))))
                    }
                }
                return true
            }
            is TLRPC.TL_messages_getMessageReactionsList -> {
                val peer = PnApi.resolve(req.peer) ?: return false
                val params = mutableMapOf<String, Any?>("mid" to req.id.toLong(), "limit" to (if (req.limit > 0) req.limit else 50))
                if (peer.type == "channel") params["channel"] = peer.id else params["peer"] = peer.id
                (req.reaction as? TLRPC.TL_reactionEmoji)?.let { params["emoji"] = it.emoticon }
                PnClient.requestWhenReady("msg.reactors", params) { res ->
                    if (PnClient.ok(res)) {
                        val out = TLRPC.TL_messages_messageReactionsList()
                        val seen = HashSet<Long>()
                        res.getAsJsonArray("reactors")?.forEach {
                            val o = it.asJsonObject
                            val uid = o.get("user").asLong
                            if (seen.add(uid)) {
                                out.users.add(PnBridge.makeUser(uid, PnStore.userTitle(uid), PnStore.userUsername(uid), ""))
                            }
                            val pr = TLRPC.TL_messagePeerReaction()
                            pr.peer_id = TLRPC.TL_peerUser().also { x -> x.user_id = PnBridge.userPeerId(uid) }
                            pr.date = (System.currentTimeMillis() / 1000).toInt()
                            pr.reaction = TLRPC.TL_reactionEmoji().also { x -> x.emoticon = o.get("emoji").asString }
                            out.reactions.add(pr)
                        }
                        out.count = out.reactions.size
                        PnApi.reply(onComplete, ts, out, null)
                    } else {
                        PnApi.reply(onComplete, ts, null, PnApi.error(PnApi.tgError(PnClient.errorCode(res))))
                    }
                }
                return true
            }
            is TLRPC.TL_messages_getTopReactions, is TLRPC.TL_messages_getRecentReactions -> {
                val out = TLRPC.TL_messages_reactions()
                out.hash = 0
                for (e in listOf("\uD83D\uDC4D", "\u2764\uFE0F", "\uD83D\uDD25", "\uD83D\uDE02", "\uD83D\uDE2E", "\uD83D\uDE22", "\uD83D\uDC4E", "\uD83C\uDF89")) {
                    out.reactions.add(TLRPC.TL_reactionEmoji().also { x -> x.emoticon = e })
                }
                PnApi.reply(onComplete, ts, out, null)
                return true
            }
            is TLRPC.TL_messages_deleteExportedChatInvite -> {
                val code = (req.link ?: "").substringAfterLast("/").removePrefix("+")
                PnClient.requestWhenReady("channel.invite_delete", mapOf("code" to code)) { res ->
                    if (PnClient.ok(res)) PnApi.reply(onComplete, ts, TLRPC.TL_boolTrue(), null)
                    else PnApi.reply(onComplete, ts, null, PnApi.error(PnApi.tgError(PnClient.errorCode(res))))
                }
                return true
            }
            is TLRPC.TL_messages_deleteRevokedExportedChatInvites -> {
                val peer = PnApi.resolve(req.peer) ?: return false
                if (peer.type != "channel") return false
                val params = mutableMapOf<String, Any?>("channel" to peer.id)
                val adm = req.admin_id
                if (adm is TLRPC.TL_inputUser) params["admin"] = adm.user_id - PnVirtualAccount.ID_BASE
                else if (adm is TLRPC.TL_inputUserSelf) PnClient.me?.let { params["admin"] = it.id }
                PnClient.requestWhenReady("channel.invite_delete_revoked", params) { res ->
                    if (PnClient.ok(res)) PnApi.reply(onComplete, ts, TLRPC.TL_boolTrue(), null)
                    else PnApi.reply(onComplete, ts, null, PnApi.error(PnApi.tgError(PnClient.errorCode(res))))
                }
                return true
            }
            is TLRPC.TL_messages_getAdminsWithInvites -> {
                val peer = PnApi.resolve(req.peer) ?: return false
                if (peer.type != "channel") return false
                PnClient.requestWhenReady("channel.invite_admins", mapOf("channel" to peer.id)) { res ->
                    if (PnClient.ok(res)) {
                        val out = TLRPC.TL_messages_chatAdminsWithInvites()
                        res.getAsJsonArray("admins")?.forEach {
                            val o = it.asJsonObject
                            val uid = o.get("admin").asLong
                            val a = TLRPC.TL_chatAdminWithInvites()
                            a.admin_id = PnBridge.userPeerId(uid)
                            a.invites_count = o.get("active")?.asInt ?: 0
                            a.revoked_invites_count = o.get("revoked")?.asInt ?: 0
                            out.admins.add(a)
                            out.users.add(PnBridge.makeUser(uid, PnStore.userTitle(uid), PnStore.userUsername(uid), ""))
                        }
                        PnApi.reply(onComplete, ts, out, null)
                    } else {
                        PnApi.reply(onComplete, ts, null, PnApi.error(PnApi.tgError(PnClient.errorCode(res))))
                    }
                }
                return true
            }
            is TLRPC.TL_channels_getAdminLog -> {
                val sid = PnApi.channelServerId(req.channel) ?: return false
                val params = mutableMapOf<String, Any?>("channel" to sid, "limit" to (if (req.limit > 0) req.limit else 50))
                if (req.max_id > 0) params["max_id"] = req.max_id
                if (!req.q.isNullOrEmpty()) params["q"] = req.q
                val adm = req.admins.mapNotNull { (it as? TLRPC.TL_inputUser)?.let { u -> u.user_id - PnVirtualAccount.ID_BASE } }
                if (adm.isNotEmpty()) params["admins"] = adm
                PnClient.requestWhenReady("channel.admin_log", params) { res ->
                    if (PnClient.ok(res)) {
                        val out = TLRPC.TL_channels_adminLogResults()
                        out.chats.add(PnBridge.makeChannel(sid, PnStore.channelTitle(sid), PnStore.channelUsername(sid)))
                        val seen = HashSet<Long>()
                        fun addUser(uid: Long) {
                            if (uid > 0 && seen.add(uid)) out.users.add(PnBridge.makeUser(uid, PnStore.userTitle(uid), PnStore.userUsername(uid), ""))
                        }
                        res.getAsJsonArray("events")?.forEach {
                            val o = it.asJsonObject
                            val actor = o.get("user").asLong
                            val target = o.get("target")?.asLong ?: 0L
                            val extra = o.get("extra")?.asString ?: ""
                            val kind = o.get("action").asString
                            val action: TLRPC.ChannelAdminLogEventAction? = when (kind) {
                                "promote", "demote" -> TLRPC.TL_channelAdminLogEventActionParticipantToggleAdmin().also { a ->
                                    a.prev_participant = PnApi.participant(target, if (kind == "promote") "member" else "admin")
                                    a.new_participant = PnApi.participant(target, if (kind == "promote") "admin" else "member")
                                }
                                "ban", "kick", "unban" -> TLRPC.TL_channelAdminLogEventActionParticipantToggleBan().also { a ->
                                    val banned = TLRPC.TL_channelParticipantBanned().also { b ->
                                        b.peer = TLRPC.TL_peerUser().also { x -> x.user_id = PnBridge.userPeerId(target) }
                                        b.date = (o.get("ts").asLong / 1000).toInt()
                                        b.banned_rights = TLRPC.TL_chatBannedRights().also { r -> r.view_messages = true }
                                    }
                                    val plain = PnApi.participant(target, "member")
                                    a.prev_participant = if (kind == "unban") banned else plain
                                    a.new_participant = if (kind == "unban") plain else banned
                                }
                                "edit" -> TLRPC.TL_channelAdminLogEventActionChangeTitle().also { a ->
                                    a.prev_value = ""
                                    a.new_value = extra
                                }
                                else -> null
                            }
                            if (action != null) {
                                val ev = TLRPC.TL_channelAdminLogEvent()
                                ev.id = o.get("id").asLong
                                ev.date = (o.get("ts").asLong / 1000).toInt()
                                ev.user_id = PnBridge.userPeerId(actor)
                                ev.action = action
                                addUser(actor)
                                addUser(target)
                                out.events.add(ev)
                            }
                        }
                        PnApi.reply(onComplete, ts, out, null)
                    } else {
                        PnApi.reply(onComplete, ts, null, PnApi.error(PnApi.tgError(PnClient.errorCode(res))))
                    }
                }
                return true
            }
            is TLRPC.TL_channels_editCreator -> {
                val sid = PnApi.channelServerId(req.channel) ?: return false
                val target = (req.user_id as? TLRPC.TL_inputUser)?.let { it.user_id - PnVirtualAccount.ID_BASE } ?: return false
                PnClient.requestWhenReady("channel.transfer", mapOf("channel" to sid, "user" to target)) { res ->
                    if (PnClient.ok(res)) PnApi.reply(onComplete, ts, PnApi.emptyUpdates(), null)
                    else PnApi.reply(onComplete, ts, null, PnApi.error(PnApi.tgError(PnClient.errorCode(res))))
                }
                return true
            }
            is TLRPC.TL_channels_getGroupsForDiscussion -> {
                val out = TLRPC.TL_messages_chats()
                for (c in PnStore.myChannels()) {
                    if (c.kind == "group" && c.role == "owner" && c.linked == 0L) out.chats.add(PnBridge.makeChannel(c.id, c.title, c.username))
                }
                PnApi.reply(onComplete, ts, out, null)
                return true
            }
            is TLRPC.TL_channels_setDiscussionGroup -> {
                val sid = PnApi.channelServerId(req.broadcast) ?: return false
                val gid = (req.group as? TLRPC.TL_inputChannel)?.channel_id?.minus(PnBridge.CHANNEL_ID_BASE)?.takeIf { it > 0 }
                val op = if (gid != null) "comment.link" else "comment.unlink"
                val params = if (gid != null) mapOf("channel" to sid, "group" to gid) else mapOf("channel" to sid)
                PnClient.requestWhenReady(op, params) { res ->
                    if (PnClient.ok(res)) {
                        res.getAsJsonObject("channel")?.let { PnStore.saveChannel(PnClient.parseChannel(it).copy(role = PnStore.getChannel(sid)?.role)) }
                        res.getAsJsonObject("group")?.let { PnStore.saveChannel(PnClient.parseChannel(it).copy(role = PnStore.getChannel(it.get("id").asLong)?.role)) }
                        if (gid == null) PnComments.clearLinked(sid)
                        PnCache.channelChanged(sid)
                        PnBridge.onChannelChanged(sid)
                        PnApi.reply(onComplete, ts, TLRPC.TL_boolTrue(), null)
                    } else PnApi.reply(onComplete, ts, null, PnApi.error(PnApi.tgError(PnClient.errorCode(res))))
                }
                return true
            }
            is TLRPC.TL_channels_toggleSignatures -> {
                val sid = PnApi.channelServerId(req.channel) ?: return false
                PnClient.requestWhenReady("channel.settings", mapOf("channel" to sid, "signatures" to req.signatures_enabled)) { res ->
                    if (PnClient.ok(res)) {
                        res.getAsJsonObject("channel")?.let { PnStore.saveChannel(PnClient.parseChannel(it).copy(role = PnStore.getChannel(sid)?.role)) }
                        PnBridge.onChannelChanged(sid)
                        PnApi.reply(onComplete, ts, PnApi.emptyUpdates(), null)
                    } else PnApi.reply(onComplete, ts, null, PnApi.error(PnApi.tgError(PnClient.errorCode(res))))
                }
                return true
            }
            is TLRPC.TL_channels_togglePreHistoryHidden -> {
                val sid = PnApi.channelServerId(req.channel) ?: return false
                PnClient.requestWhenReady("channel.settings", mapOf("channel" to sid, "prehidden" to req.enabled)) { res ->
                    if (PnClient.ok(res)) {
                        res.getAsJsonObject("channel")?.let { PnStore.saveChannel(PnClient.parseChannel(it).copy(role = PnStore.getChannel(sid)?.role)) }
                        PnBridge.onChannelChanged(sid)
                        PnApi.reply(onComplete, ts, PnApi.emptyUpdates(), null)
                    } else PnApi.reply(onComplete, ts, null, PnApi.error(PnApi.tgError(PnClient.errorCode(res))))
                }
                return true
            }
            is TLRPC.TL_channels_toggleJoinToSend -> {
                val sid = PnApi.channelServerId(req.channel) ?: return false
                PnClient.requestWhenReady("channel.settings", mapOf("channel" to sid, "join_to_send" to req.enabled)) { res ->
                    if (PnClient.ok(res)) {
                        res.getAsJsonObject("channel")?.let { PnStore.saveChannel(PnClient.parseChannel(it).copy(role = PnStore.getChannel(sid)?.role)) }
                        PnBridge.onChannelChanged(sid)
                        PnApi.reply(onComplete, ts, PnApi.emptyUpdates(), null)
                    } else PnApi.reply(onComplete, ts, null, PnApi.error(PnApi.tgError(PnClient.errorCode(res))))
                }
                return true
            }
            is TLRPC.TL_messages_toggleNoForwards -> {
                val peer = PnApi.resolve(req.peer) ?: return false
                if (peer.type != "channel") return false
                PnClient.requestWhenReady("channel.settings", mapOf("channel" to peer.id, "noforwards" to req.enabled)) { res ->
                    if (PnClient.ok(res)) {
                        res.getAsJsonObject("channel")?.let { PnStore.saveChannel(PnClient.parseChannel(it).copy(role = PnStore.getChannel(peer.id)?.role)) }
                        PnBridge.onChannelChanged(peer.id)
                        PnApi.reply(onComplete, ts, PnApi.emptyUpdates(), null)
                    } else PnApi.reply(onComplete, ts, null, PnApi.error(PnApi.tgError(PnClient.errorCode(res))))
                }
                return true
            }
            is TLRPC.TL_messages_getCommonChats -> {
                val target = (req.user_id as? TLRPC.TL_inputUser)?.let { it.user_id - PnVirtualAccount.ID_BASE } ?: return false
                PnClient.requestWhenReady("user.common_groups", mapOf("user" to target, "limit" to (if (req.limit > 0) req.limit else 100))) { res ->
                    val out = TLRPC.TL_messages_chats()
                    if (PnClient.ok(res)) {
                        res.getAsJsonArray("channels")?.forEach {
                            val c = PnClient.parseChannel(it.asJsonObject)
                            PnStore.saveChannel(c)
                            out.chats.add(PnBridge.makeChannel(c.id, c.title, c.username))
                        }
                        PnApi.reply(onComplete, ts, out, null)
                    } else {
                        PnApi.reply(onComplete, ts, null, PnApi.error(PnApi.tgError(PnClient.errorCode(res))))
                    }
                }
                return true
            }
            is TLRPC.TL_messages_getOnlines -> {
                val peer = PnApi.resolve(req.peer) ?: return false
                if (peer.type != "channel") return false
                PnClient.requestWhenReady("channel.online_count", mapOf("channel" to peer.id)) { res ->
                    if (PnClient.ok(res)) {
                        val out = TLRPC.TL_chatOnlines()
                        out.onlines = res.get("online")?.asInt ?: 0
                        PnApi.reply(onComplete, ts, out, null)
                    } else {
                        PnApi.reply(onComplete, ts, null, PnApi.error(PnApi.tgError(PnClient.errorCode(res))))
                    }
                }
                return true
            }
            is TLRPC.TL_messages_reportSpam, is TLRPC.TL_messages_hidePeerSettingsBar -> {
                PnApi.reply(onComplete, ts, TLRPC.TL_boolTrue(), null)
                return true
            }
            is TL_account.getWebAuthorizations -> {
                PnApi.reply(onComplete, ts, TL_account.webAuthorizations(), null)
                return true
            }
            is TL_account.getContentSettings -> {
                val out = TL_account.contentSettings()
                out.sensitive_enabled = false
                out.sensitive_can_change = false
                PnApi.reply(onComplete, ts, out, null)
                return true
            }
            is TL_account.getGlobalPrivacySettings -> {
                PnApi.reply(onComplete, ts, TLRPC.TL_globalPrivacySettings(), null)
                return true
            }
            is TL_account.setGlobalPrivacySettings -> {
                PnApi.reply(onComplete, ts, req.settings ?: TLRPC.TL_globalPrivacySettings(), null)
                return true
            }
            is TL_account.setAuthorizationTTL, is TL_account.changeAuthorizationSettings -> {
                PnApi.reply(onComplete, ts, TLRPC.TL_boolTrue(), null)
                return true
            }
            is TL_account.getPassword -> {
                PnClient.requestWhenReady("user.pin_hint", emptyMap<String, Any?>()) { res ->
                    val hint = if (PnClient.ok(res)) (res.get("hint")?.takeIf { !it.isJsonNull }?.asString ?: "") else ""
                    PnSrpHook.clear()
                    PnApi.reply(onComplete, ts, PnSrpHook.passwordObject(true, hint), null)
                }
                return true
            }
            is TL_account.getPasswordSettings -> {
                // the gate and the setup verify step type the current password right before this
                // request: verify it against the server instead of letting any password through.
                // The hook is not cleared here: the change flow still needs the old password as a candidate.
                val pin = PnSrpHook.last()
                if (pin == null) {
                    PnApi.reply(onComplete, ts, null, PnApi.error("PASSWORD_HASH_INVALID"))
                    return true
                }
                PnClient.requestWhenReady("user.check_pin", mapOf("pin" to pin)) { res ->
                    if (PnClient.ok(res)) {
                        PnApi.reply(onComplete, ts, TL_account.passwordSettings(), null)
                        return@requestWhenReady
                    }
                    // fail closed on every error: a gate that cannot verify must not open
                    PnApi.reply(onComplete, ts, null, PnApi.error(when (PnClient.errorCode(res)) {
                        "wrong_pin" -> "PASSWORD_HASH_INVALID"
                        "too_many_attempts" -> "FLOOD_WAIT_3600"
                        // missing endpoint (deploy order violated) or no connection: clear retry/update message
                        else -> "Could not verify the password. Check your connection and try again; if it keeps failing, update the app."
                    }))
                }
                return true
            }
            is TL_account.updatePasswordSettings -> {
                val ns = req.new_settings
                // the setup screens hash the new password with currentPassword.new_algo, which is the
                // same object they put in new_settings.new_algo: match the capture by its salt so the
                // new password is picked deterministically, never an earlier (current) password
                val newSalt = (ns?.new_algo as? TLRPC.TL_passwordKdfAlgoSHA256SHA256PBKDF2HMACSHA512iter100000SHA256ModPow)?.salt1
                // fail closed: without a capture tagged with the new algo's salt we cannot tell which
                // typed password was meant as the new one, so refuse rather than risk re-setting the old one
                val newPw = PnSrpHook.forSalt(newSalt)
                if (ns == null || ns.new_algo == null || newPw == null) {
                    // turning the password off is not offered: the password is the account's login password
                    PnApi.reply(onComplete, ts, null, PnApi.error("NEW_SETTINGS_INVALID"))
                    return true
                }
                val hint = ns.hint ?: ""
                // never try the new password as the old one: a match would be a no-op change that
                // reports success while the password stays the same
                val candidates = PnSrpHook.others(newPw)
                fun attempt(i: Int) {
                    if (i >= candidates.size) {
                        PnSrpHook.clear()
                        PnApi.reply(onComplete, ts, null, PnApi.error("PASSWORD_HASH_INVALID"))
                        return
                    }
                    PnClient.requestWhenReady("user.change_pin", mapOf("old_pin" to candidates[i], "new_pin" to newPw, "hint" to hint)) { res ->
                        if (PnClient.ok(res)) {
                            PnSrpHook.clear()
                            PnApi.reply(onComplete, ts, TLRPC.TL_boolTrue(), null)
                        } else if (PnClient.errorCode(res) == "wrong_pin") {
                            attempt(i + 1)
                        } else {
                            PnSrpHook.clear()
                            PnApi.reply(onComplete, ts, null, PnApi.error(if (PnClient.errorCode(res) == "weak_pin") "PASSWORD_HASH_INVALID" else PnApi.tgError(PnClient.errorCode(res))))
                        }
                    }
                }
                attempt(0)
                return true
            }
            is TLRPC.TL_messages_readMentions -> {
                val peer = PnApi.resolve(req.peer) ?: return false
                if (peer.type == "channel") PnClient.requestWhenReady("channel.read_mentions", mapOf("channel" to peer.id)) { }
                val rm = TLRPC.TL_messages_affectedHistory()
                rm.pts = MessagesStorage.getInstance(slot()).lastPtsValue
                rm.pts_count = 0
                rm.offset = 0
                PnApi.reply(onComplete, ts, rm, null)
                return true
            }
            is TLRPC.TL_users_getUsers -> {
                val ids = req.id.mapNotNull {
                    when (it) {
                        is TLRPC.TL_inputUserSelf -> PnClient.me?.id
                        is TLRPC.TL_inputUser -> (it.user_id - PnVirtualAccount.ID_BASE).takeIf { v -> v > 0 || v == -1L }
                        else -> null
                    }
                }
                val out = Vector<TLRPC.User>(TLRPC.User::TLdeserialize)
                val mk = {
                    for (id in ids) {
                        val me = PnClient.me
                        if (me != null && me.id == id) out.objects.add(PnBridge.makeUser(me.id, me.name.ifEmpty { me.number }, me.username, me.number))
                        else if (PnStore.hasUser(id)) out.objects.add(PnBridge.makeUser(id, PnStore.userTitle(id), PnStore.userUsername(id), ""))
                    }
                    PnApi.reply(onComplete, ts, out, null)
                }
                val unknown = ids.filter { !PnStore.hasUser(it) && it != PnClient.me?.id }
                if (unknown.isEmpty() || !PnClient.isReady) mk()
                else PnClient.requestWhenReady("user.get", mapOf("ids" to unknown)) { res ->
                    if (PnClient.ok(res)) res.getAsJsonArray("users")?.forEach { PnClient.parseUser(it.asJsonObject)?.let { u -> PnStore.saveUser(u) } }
                    mk()
                }
                return true
            }
        }
        return false
    }

    /** Poll creation: the poll is a normal message plus a poll record on the server (votes are anonymous). */
    private fun sendPoll(req: TLRPC.TL_messages_sendMedia, onComplete: RequestDelegate?, ts: RequestDelegateTimestamp?): Boolean {
        val peer = PnApi.resolve(req.peer) ?: return false
        val im = req.media as TLRPC.TL_inputMediaPoll
        val poll = im.poll
        val answers = poll.answers.map { it.text.text }
        val params = mutableMapOf<String, Any?>(
            "question" to poll.question.text, "options" to answers,
            "multiple" to poll.multiple_choice, "quiz" to poll.quiz,
        )
        if (poll.quiz) params["correct"] = (im.correct_answers.firstOrNull() ?: 0)
        if (!im.solution.isNullOrEmpty()) params["explanation"] = im.solution
        val replyTo = (req.reply_to as? TLRPC.TL_inputReplyToMessage)?.reply_to_msg_id?.toLong() ?: 0L
        if (replyTo > 0) params["reply_to"] = replyTo
        if (peer.type == "channel") params["channel"] = peer.id else params["to"] = peer.id
        val pts = MessagesStorage.getInstance(slot()).lastPtsValue
        PnClient.requestWhenReady("poll.send", params) { res ->
            if (!PnClient.ok(res)) {
                PnApi.reply(onComplete, ts, null, PnApi.error(PnApi.tgError(PnClient.errorCode(res))))
                return@requestWhenReady
            }
            val m = PnClient.parseMessage(res.getAsJsonObject("message"))
            PnStore.saveMessage(m)
            val stored = PnStore.getMessage(peer.type, peer.id, m.id)
            val upd = TLRPC.TL_updates()
            upd.date = (System.currentTimeMillis() / 1000).toInt()
            val me = PnClient.me
            if (me != null) upd.users.add(PnBridge.makeUser(me.id, me.name.ifEmpty { me.number }, me.username, me.number))
            if (peer.type == "channel") upd.chats.add(PnBridge.makeChannel(peer.id, PnStore.channelTitle(peer.id), PnStore.channelUsername(peer.id)))
            else upd.users.add(PnBridge.makeUser(peer.id, PnStore.userTitle(peer.id), PnStore.userUsername(peer.id), ""))
            if (stored != null) {
                val idu = TL_update.TL_updateMessageID()
                idu.id = m.id.toInt()
                idu.random_id = req.random_id
                upd.updates.add(idu)
                val tm = PnBridge.makeMessage(stored, peer.type, peer.id, false)
                if (peer.type == "channel") {
                    val u = TL_update.TL_updateNewChannelMessage()
                    u.message = tm; u.pts = pts + 2; u.pts_count = 1
                    upd.updates.add(u)
                } else {
                    val u = TL_update.TL_updateNewMessage()
                    u.message = tm; u.pts = pts + 2; u.pts_count = 1
                    upd.updates.add(u)
                }
            }
            PnApi.reply(onComplete, ts, upd, null)
        }
        return true
    }

    private const val SCHED_BASE = 1_900_000_000L

    /** A scheduled (not yet sent) message as the stock UI expects it: our own text, dated in the future. */
    private fun schedMessage(o: JsonObject, peer: PnApi.Peer): TLRPC.Message {
        val m = TLRPC.TL_message()
        m.id = (SCHED_BASE + o.get("id").asLong).toInt()
        m.date = (o.get("due").asLong / 1000).toInt()
        m.message = o.get("text").asString
        m.out = true
        m.media = TLRPC.TL_messageMediaEmpty()
        val me = PnClient.me
        m.from_id = TLRPC.TL_peerUser().also { it.user_id = PnBridge.userPeerId(me?.id ?: 0L) }
        m.flags = m.flags or TLRPC.MESSAGE_FLAG_HAS_FROM_ID
        if (peer.type == "channel") {
            m.peer_id = TLRPC.TL_peerChannel().also { it.channel_id = PnBridge.channelChatId(peer.id) }
            m.dialog_id = -PnBridge.channelChatId(peer.id)
        } else {
            m.peer_id = TLRPC.TL_peerUser().also { it.user_id = PnBridge.userPeerId(peer.id) }
            m.dialog_id = PnBridge.userPeerId(peer.id)
        }
        PnBridge.addEntities(m)
        return m
    }

    private fun buildMixed(rows: List<Pair<PnApi.Peer, PnStore.StoredMessage>>): TLRPC.messages_Messages {
        val res = TLRPC.TL_messages_messages()
        val seen = HashSet<Long>()
        val me = PnClient.me
        if (me != null) {
            res.users.add(PnBridge.makeUser(me.id, me.name.ifEmpty { me.number }, me.username, me.number))
            seen.add(me.id)
        }
        for ((peer, m) in rows) {
            if (seen.add(peer.id)) res.users.add(PnBridge.makeUser(peer.id, PnStore.userTitle(peer.id), PnStore.userUsername(peer.id), ""))
            if (seen.add(m.fromId)) res.users.add(PnBridge.makeUser(m.fromId, PnStore.userTitle(m.fromId), PnStore.userUsername(m.fromId), ""))
            res.messages.add(PnBridge.makeMessage(m, peer.type, peer.id, false))
        }
        res.count = rows.size
        return res
    }

    /** Send the originals one by one (keeps order), then answer with the new messages as updates. */
    private fun forward(from: PnApi.Peer, to: PnApi.Peer, req: TLRPC.TL_messages_forwardMessages, onComplete: RequestDelegate?, ts: RequestDelegateTimestamp?) {
        val skipped = ArrayList<Long>()
        val items = req.id.mapIndexedNotNull { i, id ->
            val m = PnStore.getMessage(from.type, from.id, id.toLong())
            if (m == null || m.id >= PnStore.SVC_BASE || m.svc.isNotEmpty()) { skipped.add(id.toLong()); null } else Triple(m, req.random_id.getOrNull(i) ?: 0L, i)
        }
        if (skipped.isNotEmpty()) diagSend("pn fwd: " + skipped.size + " of " + req.id.size + " not in local store")
        if (items.isEmpty()) {
            PnApi.reply(onComplete, ts, null, PnApi.error("MESSAGE_ID_INVALID"))
            return
        }
        val upd = TLRPC.TL_updates()
        upd.date = (System.currentTimeMillis() / 1000).toInt()
        upd.seq = 0
        val me = PnClient.me
        if (me != null) upd.users.add(PnBridge.makeUser(me.id, me.name.ifEmpty { me.number }, me.username, me.number))
        if (to.type == "channel") upd.chats.add(PnBridge.makeChannel(to.id, PnStore.channelTitle(to.id), PnStore.channelUsername(to.id)))
        else upd.users.add(PnBridge.makeUser(to.id, PnStore.userTitle(to.id), PnStore.userUsername(to.id), ""))
        val pts = MessagesStorage.getInstance(slot()).lastPtsValue
        var failed: String? = null

        fun next(k: Int) {
            if (k >= items.size) {
                if (upd.updates.isEmpty()) PnApi.reply(onComplete, ts, null, PnApi.error(PnApi.tgError(failed ?: "unknown")))
                else PnApi.reply(onComplete, ts, upd, null)
                return
            }
            val (src, rid, _) = items[k]
            // Original author for the "Forwarded from" header. A channel post shows the channel, a message of a chat shows its sender.
            val author = if (src.peerType == "channel" && PnStore.getChannel(src.peerId)?.kind != "group") PnStore.channelTitle(src.peerId)
            else PnStore.userTitle(src.fromId)
            val params = mutableMapOf<String, Any?>("text" to (if (req.drop_media_captions) "" else src.text))
            // Media travels as a reference to the already-uploaded file; the server lets any participant re-attach it.
            if (src.media.isNotEmpty()) {
                try {
                    val mid = JsonParser.parseString(src.media).asJsonObject?.get("id")?.asString
                    if (!mid.isNullOrEmpty()) params["media_id"] = mid
                } catch (_: Throwable) {}
            }
            if (src.grouped.isNotEmpty()) params["group_id"] = src.grouped
            if (src.svc.isEmpty() && src.ents.isNotEmpty()) try { params["ents"] = JsonParser.parseString(src.ents) } catch (_: Throwable) {}
            if (!req.drop_author) params["fwd"] = mapOf("name" to author, "ts" to (if (src.fwdTs > 0) src.fwdTs else src.ts))
            if (src.fwdName.isNotEmpty() && !req.drop_author) params["fwd"] = mapOf("name" to src.fwdName, "ts" to src.fwdTs)
            if (k == 0) diagSend("pn fwd: drop_author=" + req.drop_author + " attribution=" + ((params["fwd"] as? Map<*, *>)?.get("name") ?: "none"))
            val type: String
            if (to.type == "channel") {
                type = "channel.post"; params["channel"] = to.id
            } else {
                type = "msg.send"; params["to"] = to.id
            }
            PnClient.requestWhenReady(type, params) { res ->
                if (PnClient.ok(res)) {
                    val m = PnClient.parseMessage(res.getAsJsonObject("message"))
                    PnStore.saveMessage(m)
                    val stored = PnStore.getMessage(to.type, to.id, m.id)
                    if (stored != null) {
                        val idu = TL_update.TL_updateMessageID()
                        idu.id = m.id.toInt()
                        idu.random_id = rid
                        upd.updates.add(idu)
                        val tm = PnBridge.makeMessage(stored, to.type, to.id, false)
                        if (to.type == "channel") {
                            val u = TL_update.TL_updateNewChannelMessage()
                            u.message = tm; u.pts = pts + upd.updates.size; u.pts_count = 1
                            upd.updates.add(u)
                        } else {
                            val u = TL_update.TL_updateNewMessage()
                            u.message = tm; u.pts = pts + upd.updates.size; u.pts_count = 1
                            upd.updates.add(u)
                        }
                    }
                } else if (failed == null) {
                    failed = PnClient.errorCode(res)
                    diagSend("pn fwd failed: " + failed)
                }
                next(k + 1)
            }
        }
        next(0)
    }
}
