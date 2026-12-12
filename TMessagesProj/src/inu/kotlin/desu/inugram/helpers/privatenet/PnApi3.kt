package desu.inugram.helpers.privatenet

import com.google.gson.JsonObject
import org.telegram.tgnet.RequestDelegate
import org.telegram.tgnet.RequestDelegateTimestamp
import org.telegram.tgnet.TLObject
import org.telegram.tgnet.TLRPC
import org.telegram.tgnet.tl.TL_account

/** Third batch: per-chat settings (pin, mute, slow mode, disappearing timer, default rights). */
object PnApi3 {

    private fun ack(res: JsonObject, onComplete: RequestDelegate?, ts: RequestDelegateTimestamp?, ok: () -> Unit = {}, result: TLObject = TLRPC.TL_boolTrue()) {
        if (PnClient.ok(res)) {
            ok()
            PnApi.reply(onComplete, ts, result, null)
        } else {
            PnApi.reply(onComplete, ts, null, PnApi.error(PnApi.tgError(PnClient.errorCode(res))))
        }
    }

    private fun updates(): TLRPC.TL_updates {
        val u = TLRPC.TL_updates()
        u.date = (System.currentTimeMillis() / 1000).toInt()
        u.seq = 0
        return u
    }

    fun linkHost(): String {
        var host = PnClient.serverUrl.replace(Regex("^[a-z]+://"), "").substringBefore("/")
        if (host.startsWith("aboothmangram-server.") && host.endsWith(".workers.dev")) host = "t." + host.removePrefix("aboothmangram-server.")
        return host
    }

    /** Link prefix the stock client should use for this account: our own host on private-network accounts, else the given default. */
    @JvmStatic
    fun prefixFor(account: Int, def: String): String {
        return try {
            if (PnVirtualAccount.isVirtual(account)) linkHost().ifEmpty { def } else def
        } catch (_: Throwable) {
            def
        }
    }

    fun inviteFor(code: String): TLRPC.TL_chatInviteExported = inviteOf(code, 0, false, System.currentTimeMillis())

    private fun inviteOf(code: String, uses: Int, revoked: Boolean, created: Long): TLRPC.TL_chatInviteExported {
        var host = PnClient.serverUrl.replace(Regex("^[a-z]+://"), "").substringBefore("/")
        if (host.startsWith("aboothmangram-server.") && host.endsWith(".workers.dev")) host = "t." + host.removePrefix("aboothmangram-server.")
        val i = TLRPC.TL_chatInviteExported()
        i.link = "https://$host/+$code"
        i.admin_id = PnBridge.userPeerId(PnClient.me?.id ?: 0L)
        i.date = (created / 1000).toInt()
        i.usage = uses
        i.revoked = revoked
        i.permanent = true
        return i
    }

    private fun peerParams(p: PnApi.Peer): MutableMap<String, Any?> =
        if (p.type == "channel") mutableMapOf("channel" to p.id) else mutableMapOf("peer" to p.id)

    @JvmStatic
    fun handle(req: TLObject, onComplete: RequestDelegate?, ts: RequestDelegateTimestamp?): Boolean {
        when (req) {
            is TLRPC.TL_messages_toggleDialogPin -> {
                val peer = PnApi.resolve((req.peer as? TLRPC.TL_inputDialogPeer)?.peer) ?: return false
                val p = peerParams(peer)
                p["pinned"] = req.pinned
                // Save the pin locally first: stock re-asks getPinnedDialogs right after and unpins whatever is missing there.
                val before = PnStore.dsettings(peer.type, peer.id).pinRank
                PnStore.saveDsettings(peer.type, peer.id, pinned = req.pinned)
                PnClient.requestWhenReady("dialog.settings", p) { res ->
                    if (PnClient.ok(res)) {
                        val rk = res.getAsJsonObject("settings")?.get("pinned")?.asInt
                        if (rk != null) PnStore.saveDsettings(peer.type, peer.id, pinRank = rk)
                    } else PnStore.saveDsettings(peer.type, peer.id, pinRank = before)
                    ack(res, onComplete, ts, { PnBridge.sync() })
                }
                return true
            }
            is TL_account.getWebPagePreview -> {
                val u = PnPreview.firstUrl(req.message)
                if (u == null) {
                    PnApi.reply(onComplete, ts, null, PnApi.error(PnApi.tgError("bad_request")))
                    return true
                }
                val hit = PnPreview.cached(u)
                if (hit != null) {
                    val r = TL_account.webPagePreview()
                    r.media = PnPreview.media(u, hit)
                    PnApi.reply(onComplete, ts, r, null)
                    return true
                }
                PnClient.requestWhenReady("web.preview", mapOf("url" to u)) { res ->
                    val p = if (PnClient.ok(res)) res.getAsJsonObject("preview") else null
                    val r = TL_account.webPagePreview()
                    if (p != null) {
                        PnPreview.put(u, p)
                        r.media = PnPreview.media(u, p)
                    } else {
                        r.media = TLRPC.TL_messageMediaEmpty()
                    }
                    PnApi.reply(onComplete, ts, r, null)
                }
                return true
            }
            is TLRPC.TL_messages_reorderPinnedDialogs -> {
                // full46: stock sends NO toggleDialogPin from the chat list (pinDialog(..., taskId = -1)); a pin or unpin reaches us only as this
                // call (force = true, order = every pinned dialog, top first). So: pin what is new, unpin what is missing, then store the order.
                val peers = ArrayList<PnApi.Peer>()
                for (dp in req.order) {
                    val peer = PnApi.resolve((dp as? TLRPC.TL_inputDialogPeer)?.peer) ?: continue
                    peers.add(peer)
                }
                val rank = HashMap<String, Int>()
                peers.forEachIndexed { i, p -> rank[p.type + ":" + p.id] = peers.size - i }
                val wanted = peers.map { it.type + ":" + it.id }.toHashSet()
                val toPin = peers.filter { PnStore.dsettings(it.type, it.id).pinRank <= 0 }
                val toUnpin = if (req.force) PnStore.conversations()
                    .filter { PnStore.dsettings(it.peerType, it.peerId).pinRank > 0 && (it.peerType + ":" + it.peerId) !in wanted }
                    .map { PnApi.Peer(it.peerType, it.peerId) } else emptyList()
                PnLive.logDel("pin reorder order=" + peers.size + " pin=" + toPin.size + " unpin=" + toUnpin.size)
                // local state first, so the getPinnedDialogs stock asks next already agrees
                for (p in toPin) PnStore.saveDsettings(p.type, p.id, pinRank = rank[p.type + ":" + p.id] ?: 1)
                for (p in toUnpin) PnStore.saveDsettings(p.type, p.id, pinRank = 0)
                val steps = ArrayList<Pair<PnApi.Peer, Boolean>>()
                toPin.forEach { steps.add(it to true) }
                toUnpin.forEach { steps.add(it to false) }
                fun finish() {
                    val items = ArrayList<Map<String, Any?>>()
                    peers.forEach { items.add(peerParams(it)) }
                    PnClient.requestWhenReady("dialog.reorder_pins", mutableMapOf<String, Any?>("items" to items)) { res ->
                        ack(res, onComplete, ts, {
                            peers.forEach { p -> PnStore.saveDsettings(p.type, p.id, pinRank = rank[p.type + ":" + p.id]) }
                            PnBridge.sync()
                        })
                    }
                }
                fun next(i: Int) {
                    if (i >= steps.size) { finish(); return }
                    val (p, on) = steps[i]
                    val q = peerParams(p)
                    q["pinned"] = on
                    PnClient.requestWhenReady("dialog.settings", q) { _ -> next(i + 1) }
                }
                next(0)
                return true
            }
            is TLRPC.TL_messages_markDialogUnread -> {
                val peer = PnApi.resolve((req.peer as? TLRPC.TL_inputDialogPeer)?.peer) ?: return false
                val p = peerParams(peer)
                p["unread_mark"] = req.unread
                PnClient.requestWhenReady("dialog.settings", p) { res ->
                    if (PnClient.ok(res)) {
                        PnStore.saveDsettings(peer.type, peer.id, unreadMark = req.unread)
                        PnBridge.sync()
                        PnApi.reply(onComplete, ts, TLRPC.TL_boolTrue(), null)
                    } else {
                        PnApi.reply(onComplete, ts, null, PnApi.error(PnApi.tgError(PnClient.errorCode(res))))
                    }
                }
                return true
            }
            is TL_account.updateNotifySettings -> {
                val peer = PnApi.resolve((req.peer as? TLRPC.TL_inputNotifyPeer)?.peer) ?: return false
                val until = req.settings?.mute_until ?: 0
                val ms = if (until <= 0) 0L else until.toLong() * 1000L
                val p = peerParams(peer)
                p["mute_until"] = ms
                PnClient.requestWhenReady("dialog.settings", p) { res ->
                    ack(res, onComplete, ts, {
                        PnStore.saveDsettings(peer.type, peer.id, mute = ms)
                        PnBridge.sync()
                    })
                }
                return true
            }
            is TLRPC.TL_channels_toggleSlowMode -> {
                val sid = (req.channel as? TLRPC.TL_inputChannel)?.let { it.channel_id - PnBridge.CHANNEL_ID_BASE } ?: return false
                PnClient.requestWhenReady("channel.settings", mapOf("channel" to sid, "slow_seconds" to req.seconds)) { res ->
                    ack(res, onComplete, ts, {
                        res.getAsJsonObject("channel")?.let { PnStore.saveChannel(PnClient.parseChannel(it).copy(role = PnStore.getChannel(sid)?.role)) }
                        PnBridge.onChannelChanged(sid)
                    }, updates())
                }
                return true
            }
            is TLRPC.TL_messages_setHistoryTTL -> {
                val peer = PnApi.resolve(req.peer) ?: return false
                val p = peerParams(peer)
                p["ttl"] = req.period
                PnClient.requestWhenReady("dialog.settings", p) { res ->
                    ack(res, onComplete, ts, { PnStore.saveDsettings(peer.type, peer.id, ttl = req.period) }, updates())
                }
                return true
            }
            is TLRPC.TL_channels_exportMessageLink -> {
                val sid = (req.channel as? TLRPC.TL_inputChannel)?.channel_id?.minus(PnBridge.CHANNEL_ID_BASE)?.takeIf { it > 0 } ?: return false
                val un = PnStore.channelUsername(sid) ?: ""
                val l = TLRPC.TL_exportedMessageLink()
                val priv = un.isEmpty() || Regex("^pv[0-9a-f]{8}$").matches(un)
                l.link = "https://" + linkHost() + "/" + (if (priv) "c/$sid" else un) + "/" + req.id
                l.html = l.link
                PnApi.reply(onComplete, ts, l, null)
                return true
            }
            is TLRPC.TL_messages_exportChatInvite -> {
                val peer = PnApi.resolve(req.peer) ?: return false
                if (peer.type != "channel") return false
                PnClient.requestWhenReady("channel.invite_create", mapOf("channel" to peer.id)) { res ->
                    if (PnClient.ok(res)) {
                        PnApi.reply(onComplete, ts, inviteOf(res.get("code").asString, 0, false, System.currentTimeMillis()), null)
                    } else {
                        PnApi.reply(onComplete, ts, null, PnApi.error(PnApi.tgError(PnClient.errorCode(res))))
                    }
                }
                return true
            }
            is TLRPC.TL_messages_getExportedChatInvites -> {
                val peer = PnApi.resolve(req.peer) ?: return false
                if (peer.type != "channel") return false
                val listInvites = {
                    PnClient.requestWhenReady("channel.invite_list", mapOf("channel" to peer.id)) { res ->
                        val out = TLRPC.TL_messages_exportedChatInvites()
                        if (PnClient.ok(res)) {
                            res.getAsJsonArray("invites")?.forEach {
                                val o = it.asJsonObject
                                val revoked = (o.get("revoked")?.asInt ?: 0) == 1
                                if (revoked == req.revoked) {
                                    out.invites.add(inviteOf(o.get("code").asString, o.get("uses")?.asInt ?: 0, revoked, o.get("created")?.asLong ?: 0L))
                                }
                            }
                        }
                        out.count = out.invites.size
                        PnClient.me?.let { out.users.add(PnBridge.makeUser(it.id, it.name, it.username, it.number)) }
                        if (!PnClient.ok(res) || (!req.revoked && out.invites.isEmpty())) {
                            // stock reads invites.get(0): never answer a non-revoked list with nothing
                            PnApi.reply(onComplete, ts, null, PnApi.error("CHAT_ADMIN_REQUIRED"))
                        } else {
                            PnApi.reply(onComplete, ts, out, null)
                        }
                    }
                }
                if (req.revoked) listInvites()
                else PnClient.requestWhenReady("channel.invite_ensure", mapOf("channel" to peer.id)) { _ -> listInvites() }
                return true
            }
            is TLRPC.TL_messages_editExportedChatInvite -> {
                val code = (req.link ?: "").substringAfterLast("/").removePrefix("+")
                PnClient.requestWhenReady("channel.invite_revoke", mapOf("code" to code)) { res ->
                    if (PnClient.ok(res)) {
                        val out = TLRPC.TL_messages_exportedChatInvite()
                        out.invite = inviteOf(code, 0, true, System.currentTimeMillis())
                        PnClient.me?.let { out.users.add(PnBridge.makeUser(it.id, it.name, it.username, it.number)) }
                        PnApi.reply(onComplete, ts, out, null)
                    } else {
                        PnApi.reply(onComplete, ts, null, PnApi.error(PnApi.tgError(PnClient.errorCode(res))))
                    }
                }
                return true
            }
            is TLRPC.TL_messages_checkChatInvite -> {
                PnClient.requestWhenReady("channel.invite_info", mapOf("code" to req.hash)) { res ->
                    try {
                        val co = if (PnClient.ok(res)) res.getAsJsonObject("channel") else null
                        if (co == null) {
                            PnApi.reply(onComplete, ts, null, PnApi.error("INVITE_HASH_EXPIRED"))
                        } else {
                            val c = PnClient.parseChannel(co)
                            if (!c.role.isNullOrEmpty()) {
                                // already a member: open the chat
                                PnStore.saveChannel(c)
                                val out = TLRPC.TL_chatInviteAlready()
                                out.chat = PnBridge.makeChannel(c.id, c.title, c.username)
                                PnApi.reply(onComplete, ts, out, null)
                            } else {
                                // not a member yet: the stock join dialog (title, member count, Join button); nothing is saved until the user joins
                                val out = TLRPC.TL_chatInvite()
                                out.channel = true
                                out.broadcast = c.kind != "group"
                                out.megagroup = c.kind == "group"
                                out.title = c.title
                                out.about = c.about
                                out.photo = TLRPC.TL_photoEmpty()
                                out.participants_count = c.members
                                PnApi.reply(onComplete, ts, out, null)
                            }
                        }
                    } catch (t: Throwable) {
                        PnApi.reply(onComplete, ts, null, PnApi.error("INVITE_HASH_EXPIRED"))
                    }
                }
                return true
            }
            is TLRPC.TL_messages_importChatInvite -> {
                PnClient.requestWhenReady("channel.join_code", mapOf("code" to req.hash)) { res ->
                    try {
                        val co = if (PnClient.ok(res)) res.getAsJsonObject("channel") else null
                        if (co == null) {
                            PnApi.reply(onComplete, ts, null, PnApi.error(if (PnClient.errorCode(res) == "banned_from_channel") "USER_BANNED_IN_CHANNEL" else "INVITE_HASH_EXPIRED"))
                        } else {
                            val parsed = PnClient.parseChannel(co)
                            // the server answers with the caller's role; never keep a null role (that would mark the chat as left)
                            val c = if (parsed.role.isNullOrEmpty()) parsed.copy(role = "member") else parsed
                            PnStore.saveChannel(c)
                            val u = updates()
                            u.chats.add(PnBridge.makeChannel(c.id, c.title, c.username))
                            // newer stock clients expect messages.chatInviteJoinResult here, not plain updates (the v11 crash: ClassCastException in JoinGroupAlert)
                            val jr = TLRPC.TL_chatInviteJoinResultOk()
                            jr.updates = u
                            PnApi.reply(onComplete, ts, jr, null)
                            try { PnBridge.sync() } catch (_: Throwable) {}
                        }
                    } catch (t: Throwable) {
                        PnApi.reply(onComplete, ts, null, PnApi.error("INVITE_HASH_EXPIRED"))
                    }
                }
                return true
            }
            is TLRPC.TL_messages_editChatDefaultBannedRights -> {
                val peer = PnApi.resolve(req.peer) ?: return false
                if (peer.type != "channel") return false
                val r = req.banned_rights
                var bits = 0
                if (r != null) {
                    if (r.send_messages) bits = bits or 1
                    if (r.invite_users) bits = bits or 2
                    if (r.pin_messages) bits = bits or 4
                    if (r.change_info) bits = bits or 8
                }
                PnClient.requestWhenReady("channel.settings", mapOf("channel" to peer.id, "default_banned" to bits)) { res ->
                    ack(res, onComplete, ts, {
                        res.getAsJsonObject("channel")?.let { PnStore.saveChannel(PnClient.parseChannel(it).copy(role = PnStore.getChannel(peer.id)?.role)) }
                        PnBridge.onChannelChanged(peer.id)
                    }, updates())
                }
                return true
            }
        }
        return false
    }
}
