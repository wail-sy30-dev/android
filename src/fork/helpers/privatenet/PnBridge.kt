package desu.inugram.helpers.privatenet

import org.telegram.messenger.AndroidUtilities
import org.telegram.messenger.MessagesController
import org.telegram.tgnet.TLRPC

/**
 * Feeds the private-network chat list into the native dialogs of the virtual
 * account: stored conversations are turned into TLRPC dialogs/messages/users
 * and pushed through the stock dialog loader.
 */
object PnBridge {
    /** Display name for an account that has no name. Never the phone number: numbers are private. */
    fun anonName(id: Long): String = PnReels.t("User", "\u0645\u0633\u062a\u062e\u062f\u0645") + " " + id


    const val CHANNEL_ID_BASE = 7_800_000_000L

    private val pendingSlots = HashSet<Int>()

    fun userPeerId(serverUserId: Long) = PnVirtualAccount.ID_BASE + serverUserId
    fun channelChatId(serverChannelId: Long) = CHANNEL_ID_BASE + serverChannelId

    /**
     * full59: membership made on the server (migration, an admin tool) reaches the phone only via channel.my,
     * which runs on connect/resume. A channel that shows activity while we hold no role for it re-syncs roles here,
     * so the Join bar, the letter avatar and the blocked composer heal without waiting for a reconnect.
     */
    private var membershipSyncAt = 0L

    @JvmStatic
    fun membershipSync() {
        val now = System.currentTimeMillis()
        if (now - membershipSyncAt < 120_000L) return
        membershipSyncAt = now
        PnClient.requestWhenReady("channel.my") { cr ->
            if (!PnClient.ok(cr)) return@requestWhenReady
            try {
                PnStore.inTx { cr.getAsJsonArray("channels")?.forEach { PnStore.saveChannel(PnClient.parseChannel(it.asJsonObject)) } }
            } catch (_: Throwable) {}
            sync()
        }
    }

    /** Debounced per account: rebuild the native chat list from the local store. */
    /** A channel/group is gone for me (deleted, kicked, or missing from the server list): clear local data and the stock dialog. */
    @JvmStatic
    fun dropChannel(serverId: Long) {
        PnStore.purgeChannelLocal(serverId)
        val slot = PnVirtualAccount.virtualSlot()
        if (slot < 0) return
        val did = -channelChatId(serverId)
        AndroidUtilities.runOnUIThread {
            try {
                val mc = MessagesController.getInstance(slot)
                org.telegram.messenger.MessagesStorage.getInstance(slot).deleteDialog(did, 3)
                mc.deleteDialog(did, 0)
                org.telegram.messenger.NotificationCenter.getInstance(slot).postNotificationName(org.telegram.messenger.NotificationCenter.dialogsNeedReload)
            } catch (_: Throwable) {}
        }
    }

    /** Build and hand over the dialog list now (used right after a join so the new chat is in the list when the join answers). */
    fun syncNow() {
        val sess = PnCtx.cur
        if (sess.slot < 0) return
        try { PnCtx.with(sess) { doSync() } } catch (_: Throwable) {}
        sync()
    }

    fun sync() {
        val sess = PnCtx.cur
        val slot = sess.slot
        if (slot < 0) return
        if (!pendingSlots.add(slot)) return
        AndroidUtilities.runOnUIThread({
            pendingSlots.remove(slot)
            try {
                PnCtx.with(sess) { doSync() }
            } catch (_: Throwable) {
            }
        }, 250)
    }

    /**
     * Cold start: hand every cached user, channel and group (and the signed-in account) to the stock caches
     * before any request goes out, so nothing renders as "Deleted account" while the server is still unreachable.
     */
    /** Users and channels of the current account read from the local database (heavy: call off the main thread). */
    class Prime(val slot: Int, val users: ArrayList<TLRPC.User>, val chats: ArrayList<TLRPC.Chat>)

    fun computePrime(): Prime? {
        val slot = PnVirtualAccount.virtualSlot()
        if (slot < 0) return null
        try {
            val users = ArrayList<TLRPC.User>()
            val seen = HashSet<Long>()
            val me = PnClient.me
            if (me != null && seen.add(me.id)) users.add(makeUser(me.id, me.name.ifEmpty { me.number }, me.username, me.number))
            for (u in PnStore.allUsers()) {
                if (seen.add(u.id)) users.add(makeUser(u.id, u.name.ifEmpty { PnBridge.anonName(u.id) }, u.username, ""))
            }
            val chats = ArrayList<TLRPC.Chat>()
            for (c in PnStore.allChannels()) {
                chats.add(makeChannel(c.id, c.title, c.username))
            }
            return Prime(slot, users, chats)
        } catch (_: Throwable) {
            return null
        }
    }

    /** Hands the prepared users/channels to the Telegram core (cheap; main thread). */
    fun applyPrime(p: Prime?) {
        if (p == null) return
        try {
            val us = putUsersMerged(p.slot, p.users)
            val cs = putChatsMerged(p.slot, p.chats)
            org.telegram.messenger.MessagesStorage.getInstance(p.slot).putUsersAndChats(us, cs, true, true)
        } catch (_: Throwable) {
        }
    }

    /** Kept for callers that run on a worker already. */
    fun primeCache() = applyPrime(computePrime())

    /** full54: reads the local database on a worker thread and applies the result on the main thread (it used to read everything on the UI thread at launch). */
    fun primeCacheAsync(sess: PnSession, then: () -> Unit = {}) {
        Thread {
            val p = try { PnCtx.with(sess) { computePrime() } } catch (_: Throwable) { null }
            AndroidUtilities.runOnUIThread {
                try { PnCtx.with(sess) { applyPrime(p); then() } } catch (_: Throwable) { }
            }
        }.start()
    }

    private fun doSync() {
        val sess = PnCtx.cur
        val slot = sess.slot
        if (slot < 0) return
        // full54: build everything on a worker thread, only hand the result to the Telegram core on the main thread
        Thread {
            try {
                val p = PnCtx.with(sess) { computePrime() }
                val res = PnCtx.with(sess) { buildDialogs() }
                AndroidUtilities.runOnUIThread {
                    try {
                        PnCtx.with(sess) {
                            applyPrime(p)
                            MessagesController.getInstance(slot)
                                .processLoadedDialogs(res, null, null, 0, 0, res.dialogs.size, 3, false, false, false)
                        }
                    } catch (_: Throwable) { }
                }
            } catch (_: Throwable) { }
        }.start()
    }

    private class DialogBits(val d: TLRPC.TL_dialog, val msg: TLRPC.Message, val chat: TLRPC.Chat?, val user: TLRPC.User?)

    private fun dialogBits(peerType: String, peerId: Long, settings: PnStore.DSettings? = null): DialogBits? {
        val last = PnStore.history(peerType, peerId, 1).lastOrNull() ?: return null
        val isChannel = peerType == "channel"
        if (!isChannel && !PnStore.hasUser(peerId)) return null // unresolved peer: show it once its name arrives, never as "deleted account"
        val dialogId: Long
        val peer: TLRPC.Peer
        var chat: TLRPC.Chat? = null
        var user: TLRPC.User? = null
        if (isChannel) {
            dialogId = -channelChatId(peerId)
            peer = TLRPC.TL_peerChannel().also { it.channel_id = channelChatId(peerId) }
            chat = makeChannel(peerId, PnStore.channelTitle(peerId), PnStore.channelUsername(peerId))
        } else {
            dialogId = userPeerId(peerId)
            peer = TLRPC.TL_peerUser().also { it.user_id = dialogId }
            user = makeUser(peerId, PnStore.userTitle(peerId), PnStore.userUsername(peerId), "")
        }
        val msg = makeMessage(last, peerType, peerId, false)
        val d = TLRPC.TL_dialog()
        d.id = dialogId
        d.peer = peer
        d.top_message = msg.id
        d.last_message_date = msg.date
        val ds = settings ?: PnStore.dsettings(peerType, peerId)
        d.unread_count = ds.unread
        d.read_inbox_max_id = if (ds.unread > 0) 0 else msg.id
        d.read_outbox_max_id = PnStore.lastReadOutbox(peerType, peerId)
        d.notify_settings = TLRPC.TL_peerNotifySettings()
        if (ds.muteUntil > System.currentTimeMillis()) {
            d.notify_settings.mute_until = (minOf(ds.muteUntil, Int.MAX_VALUE.toLong() * 1000) / 1000).toInt()
            d.notify_settings.flags = d.notify_settings.flags or 4
        }
        if (ds.pinned) {
            d.pinned = true
            d.flags = d.flags or 4
        }
        if (ds.unreadMark) {
            d.unread_mark = true
            d.flags = d.flags or 8
        }
        return DialogBits(d, msg, chat, user)
    }

    fun buildDialogs(): TLRPC.TL_messages_dialogs {
        val res = TLRPC.TL_messages_dialogs()
        val seenUsers = HashSet<Long>()
        val me = PnClient.me
        if (me != null) {
            res.users.add(makeUser(me.id, me.name.ifEmpty { me.number }, me.username, me.number))
            seenUsers.add(me.id)
        }
        // Read each conversation's settings once, not during every sort comparison.
        val ordered = PnStore.conversations().map { it to PnStore.dsettings(it.peerType, it.peerId) }
            .sortedByDescending { it.second.pinRank }
        for ((c, settings) in ordered) {
            val b = dialogBits(c.peerType, c.peerId, settings) ?: continue
            b.chat?.let { res.chats.add(it) }
            if (b.user != null && seenUsers.add(c.peerId)) res.users.add(b.user)
            res.messages.add(b.msg)
            res.dialogs.add(b.d)
        }
        res.count = res.dialogs.size
        return res
    }

    /** Dialogs for explicitly requested peers (stock messages.getPeerDialogs, e.g. opening a chat from search). */
    fun buildPeerDialogs(peers: List<Pair<String, Long>>): TLRPC.TL_messages_peerDialogs {
        val res = TLRPC.TL_messages_peerDialogs()
        val seenUsers = HashSet<Long>()
        val me = PnClient.me
        if (me != null) {
            res.users.add(makeUser(me.id, me.name.ifEmpty { me.number }, me.username, me.number))
            seenUsers.add(me.id)
        }
        for ((t, id) in peers) {
            val b = dialogBits(t, id)
            if (b == null) {
                // No stored message yet (a channel opened for the first time from Explore, or a chat with nobody written to).
                // Stock treats an EMPTY dialog list as "nothing to do" and never asks for the history: the chat then shows the loading
                // skeleton forever. Answer with a dialog that has top_message 0 so stock goes on to load the history itself.
                val isCh = t == "channel"
                if (!isCh && !PnStore.hasUser(id)) continue
                val d = TLRPC.TL_dialog()
                if (isCh) {
                    d.id = -channelChatId(id)
                    d.peer = TLRPC.TL_peerChannel().also { it.channel_id = channelChatId(id) }
                    res.chats.add(makeChannel(id, PnStore.channelTitle(id), PnStore.channelUsername(id)))
                } else {
                    d.id = userPeerId(id)
                    d.peer = TLRPC.TL_peerUser().also { it.user_id = d.id }
                    if (seenUsers.add(id)) res.users.add(makeUser(id, PnStore.userTitle(id), PnStore.userUsername(id), ""))
                }
                d.top_message = 0
                d.notify_settings = TLRPC.TL_peerNotifySettings()
                res.dialogs.add(d)
                continue
            }
            b.chat?.let { res.chats.add(it) }
            if (b.user != null && seenUsers.add(id)) res.users.add(b.user)
            res.messages.add(b.msg)
            res.dialogs.add(b.d)
        }
        val st = TLRPC.TL_updates_state()
        st.pts = org.telegram.messenger.MessagesStorage.getInstance(PnVirtualAccount.virtualSlot()).lastPtsValue
        st.qts = 0
        st.date = (System.currentTimeMillis() / 1000).toInt()
        st.seq = 0
        st.unread_count = 0
        res.state = st
        return res
    }

    fun makeMessage(m: PnStore.StoredMessage, peerType: String, peerId: Long, unread: Boolean): TLRPC.Message {
        val peer: TLRPC.Peer
        val dialogId: Long
        if (peerType == "channel") {
            dialogId = -channelChatId(peerId)
            peer = TLRPC.TL_peerChannel().also { it.channel_id = channelChatId(peerId) }
        } else {
            dialogId = userPeerId(peerId)
            peer = TLRPC.TL_peerUser().also { it.user_id = dialogId }
        }
        if (m.id >= PnStore.SVC_BASE) {
            val sm = TLRPC.TL_messageService()
            sm.id = m.id.toInt()
            sm.date = (m.ts / 1000).toInt()
            sm.action = TLRPC.TL_messageActionCustomAction().also { it.message = m.text }
            sm.peer_id = peer
            sm.dialog_id = dialogId
            if (peerType == "channel") {
                sm.from_id = TLRPC.TL_peerChannel().also { it.channel_id = channelChatId(peerId) }
            } else {
                sm.from_id = TLRPC.TL_peerUser().also { it.user_id = userPeerId(m.fromId) }
            }
            sm.flags = sm.flags or 256
            return sm
        }
        if (m.svc == "gift" && m.ents.isNotEmpty()) {
            try {
                val g = com.google.gson.JsonParser.parseString(m.ents).asJsonObject
                val sm = TLRPC.TL_messageService()
                sm.id = m.id.toInt()
                sm.date = (m.ts / 1000).toInt()
                sm.out = m.mine
                sm.peer_id = peer
                sm.dialog_id = dialogId
                sm.action = PnStars.giftAction(g, peerType, peerId, m)
                if (peerType == "channel") {
                    val anon = g.get("anon")?.asBoolean == true
                    sm.from_id = if (anon || m.fromId == 0L) TLRPC.TL_peerChannel().also { it.channel_id = channelChatId(peerId) }
                    else TLRPC.TL_peerUser().also { it.user_id = userPeerId(m.fromId) }
                } else {
                    sm.from_id = TLRPC.TL_peerUser().also { it.user_id = userPeerId(m.fromId) }
                }
                sm.flags = sm.flags or 256
                return sm
            } catch (_: Throwable) {
                // fall through: show the readable text
            }
        }
        if (m.svc == "poll" && m.ents.isNotEmpty()) {
            try {
                val pj = com.google.gson.JsonParser.parseString(m.ents).asJsonObject
                val msg0 = TLRPC.TL_message()
                msg0.id = m.id.toInt()
                msg0.date = (m.ts / 1000).toInt()
                msg0.message = ""
                msg0.out = m.mine
                msg0.unread = unread || (m.mine && !m.read)
                val poll = TLRPC.TL_poll()
                poll.id = pj.get("id").asLong + 5_000_000_000L
                poll.closed = pj.get("closed")?.asBoolean == true
                poll.multiple_choice = pj.get("multiple")?.asBoolean == true
                poll.quiz = pj.get("quiz")?.asBoolean == true
                poll.question = TLRPC.TL_textWithEntities().also { it.text = pj.get("question").asString }
                val res = TLRPC.TL_pollResults()
                res.flags = res.flags or 2 or 4
                val opts = pj.getAsJsonArray("options")
                for ((i, oe) in opts.withIndex()) {
                    val o = oe.asJsonObject
                    val ans = TLRPC.TL_pollAnswer()
                    ans.text = TLRPC.TL_textWithEntities().also { it.text = o.get("text").asString }
                    ans.option = byteArrayOf(i.toByte())
                    poll.answers.add(ans)
                    val v = TLRPC.TL_pollAnswerVoters()
                    v.option = ans.option
                    v.voters = o.get("voters")?.asInt ?: 0
                    v.chosen = o.get("chosen")?.takeIf { !it.isJsonNull }?.asBoolean == true
                    v.correct = o.get("correct")?.takeIf { !it.isJsonNull }?.asBoolean == true
                    res.results.add(v)
                }
                res.total_voters = pj.get("total")?.asInt ?: 0
                if (poll.quiz && pj.has("explanation") && !pj.get("explanation").isJsonNull && pj.get("explanation").asString.isNotEmpty()) {
                    res.solution = pj.get("explanation").asString
                    res.flags = res.flags or 16
                }
                val mm = TLRPC.TL_messageMediaPoll()
                mm.poll = poll
                mm.results = res
                msg0.media = mm
                msg0.flags = msg0.flags or 512
                if (m.edited > 0) { msg0.edit_date = (m.edited / 1000).toInt(); msg0.flags = msg0.flags or 32768 }
                msg0.peer_id = peer
                msg0.dialog_id = dialogId
                val bc = peerType == "channel" && PnStore.getChannel(peerId)?.kind != "group"
                if (bc) {
                    msg0.post = true
                    msg0.from_id = TLRPC.TL_peerChannel().also { it.channel_id = channelChatId(peerId) }
                    msg0.views = PnViews.get(peerId, m.id)
                    msg0.flags = msg0.flags or TLRPC.MESSAGE_FLAG_HAS_VIEWS
                } else {
                    msg0.from_id = TLRPC.TL_peerUser().also { it.user_id = userPeerId(m.fromId) }
                    msg0.flags = msg0.flags or TLRPC.MESSAGE_FLAG_HAS_FROM_ID
                }
                return msg0
            } catch (_: Throwable) {
                // fall through: show the readable text
            }
        }
        if (m.svc == "create" && peerType == "channel") {
            val sm = TLRPC.TL_messageService()
            sm.id = m.id.toInt()
            sm.date = (m.ts / 1000).toInt()
            sm.action = TLRPC.TL_messageActionChannelCreate().also { it.title = PnStore.channelTitle(peerId) }
            sm.peer_id = peer
            sm.dialog_id = dialogId
            sm.from_id = TLRPC.TL_peerChannel().also { it.channel_id = channelChatId(peerId) }
            sm.flags = sm.flags or 256
            sm.post = PnStore.getChannel(peerId)?.kind != "group"
            return sm
        }
        val msg = TLRPC.TL_message()
        msg.id = m.id.toInt()
        msg.date = (m.ts / 1000).toInt()
        msg.message = m.text
        msg.out = m.mine
        msg.unread = unread || (m.mine && !m.read)
        msg.media = TLRPC.TL_messageMediaEmpty()
        if (m.media.isNotEmpty()) {
            PnMedia.buildMedia(m.media)?.let {
                msg.media = it
                msg.flags = msg.flags or 512
            }
        }
        if (m.media.isEmpty() && m.svc.isEmpty()) {
            PnPreview.firstUrl(m.text)?.let { u ->
                val pv = PnPreview.cached(u)
                if (pv != null) {
                    msg.media = PnPreview.media(u, pv)
                    msg.flags = msg.flags or 512
                    // a bare reel link shows only the card (the link text stays on the server)
                    if (pv.get("site_name")?.asString == "Reels" && m.text.trim() == u) {
                        msg.message = "\u200B"
                        msg.entities.clear()
                    }
                } else {
                    PnPreview.want(u) { sync() }
                }
            }
        }
        if (m.grouped.isNotEmpty()) {
            msg.grouped_id = m.grouped.toLongOrNull() ?: 0L
            if (msg.grouped_id != 0L) msg.flags = msg.flags or 131072
        }
        if (m.replyTo > 0) {
            val rh = TLRPC.TL_messageReplyHeader()
            rh.reply_to_msg_id = m.replyTo.toInt()
            rh.flags = rh.flags or 16
            msg.reply_to = rh
            msg.flags = msg.flags or 8
        }
        if (m.fwdName.isNotEmpty() || m.fwdTs > 0) {
            val fh = TLRPC.TL_messageFwdHeader()
            fh.from_name = m.fwdName.ifEmpty { "?" }
            fh.flags = fh.flags or 32
            fh.date = (m.fwdTs / 1000).toInt()
            msg.fwd_from = fh
            msg.flags = msg.flags or TLRPC.MESSAGE_FLAG_FWD
        }
        if (m.edited > 0) {
            msg.edit_date = (m.edited / 1000).toInt()
            msg.flags = msg.flags or 32768
        }
        if (m.pinned) msg.pinned = true
        if (peerType == "channel" && m.svc.isEmpty() && PnStore.getChannel(peerId)?.kind != "group") {
            PnComments.replies(peerId, m.id)?.let {
                msg.replies = it
                msg.flags = msg.flags or 8388608
            }
        }
        applyStoredEntities(msg, m.ents)
        addEntities(msg)
        reactionsOf(m.reactions, peerType == "channel" && PnStore.getChannel(peerId)?.kind == "group")?.let { msg.reactions = it; msg.flags = msg.flags or 1048576 }
        msg.peer_id = peer
        msg.dialog_id = dialogId
        val broadcast = peerType == "channel" && PnStore.getChannel(peerId)?.kind != "group"
        if (broadcast) {
            msg.post = true
            msg.from_id = TLRPC.TL_peerChannel().also { it.channel_id = channelChatId(peerId) }
            msg.views = PnViews.get(peerId, m.id)
            msg.flags = msg.flags or TLRPC.MESSAGE_FLAG_HAS_VIEWS
        } else {
            msg.from_id = TLRPC.TL_peerUser().also { it.user_id = userPeerId(m.fromId) }
            msg.flags = msg.flags or TLRPC.MESSAGE_FLAG_HAS_FROM_ID
        }
        return msg
    }

    private val urlRe = Regex("(https?://[^\\s<>]+|\\b[tg]\\.[a-z0-9-]+\\.workers\\.dev/[^\\s<>]*)", RegexOption.IGNORE_CASE)
    private val mentionRe = Regex("(?<![A-Za-z0-9_])@[A-Za-z][A-Za-z0-9_]{2,31}")

    /** Our server sends plain text; mark links and @mentions client-side so the stock UI makes them blue and tappable. */
    fun addEntities(msg: TLRPC.Message) {
        try {
            val t = msg.message ?: return
            if (t.isEmpty()) return
            for (mt in urlRe.findAll(t)) {
                var len = mt.value.length
                while (len > 0 && ".,;:!?)\u060c\u061b".indexOf(mt.value[len - 1]) >= 0) len--
                if (len <= 0) continue
                val us = mt.range.first
                if (msg.entities.any { it.offset < us + len && us < it.offset + it.length }) continue
                val e = TLRPC.TL_messageEntityUrl()
                e.offset = mt.range.first
                e.length = len
                msg.entities.add(e)
            }
            for (mt in mentionRe.findAll(t)) {
                if (msg.entities.any { it.offset <= mt.range.first && mt.range.first < it.offset + it.length }) continue
                val e = TLRPC.TL_messageEntityMention()
                e.offset = mt.range.first
                e.length = mt.value.length
                msg.entities.add(e)
            }
            if (msg.entities.isNotEmpty()) msg.flags = msg.flags or 128
        } catch (_: Throwable) {
        }
    }

    /** Text formatting kept by the server as [{t,o,l,u?,g?}]: bold, italic, underline, strike, spoiler, code, pre, link, quote. */
    fun applyStoredEntities(msg: TLRPC.Message, json: String) {
        if (json.isEmpty()) return
        try {
            val len = (msg.message ?: "").length
            for (e in com.google.gson.JsonParser.parseString(json).asJsonArray) {
                val o = e.asJsonObject
                val off = o.get("o").asInt
                val l = o.get("l").asInt
                if (off < 0 || l <= 0 || off + l > len) continue
                val ent: TLRPC.MessageEntity = when (o.get("t").asString) {
                    "b" -> TLRPC.TL_messageEntityBold()
                    "i" -> TLRPC.TL_messageEntityItalic()
                    "u" -> TLRPC.TL_messageEntityUnderline()
                    "s" -> TLRPC.TL_messageEntityStrike()
                    "spoiler" -> TLRPC.TL_messageEntitySpoiler()
                    "code" -> TLRPC.TL_messageEntityCode()
                    "pre" -> TLRPC.TL_messageEntityPre().also { it.language = o.get("g")?.asString ?: "" }
                    "quote" -> TLRPC.TL_messageEntityBlockquote()
                    "link" -> TLRPC.TL_messageEntityTextUrl().also { it.url = o.get("u")?.asString ?: "" }
                    "emoji" -> TLRPC.TL_messageEntityCustomEmoji().also { it.document_id = try { java.lang.Long.parseUnsignedLong(o.get("d")?.asString ?: "", 16) } catch (_: Throwable) { 0L } }
                    "mention" -> TLRPC.TL_messageEntityMentionName().also { it.user_id = userPeerId(o.get("n")?.asLong ?: 0L) }
                    else -> continue
                }
                ent.offset = off
                ent.length = l
                msg.entities.add(ent)
            }
            if (msg.entities.isNotEmpty()) msg.flags = msg.flags or 128
        } catch (_: Throwable) {
        }
    }

    fun reactionsOf(json: String, who: Boolean = false): TLRPC.TL_messageReactions? {
        if (json.isEmpty()) return null
        return try {
            val arr = com.google.gson.JsonParser.parseString(json).asJsonArray
            if (arr.size() == 0) return null
            val r = TLRPC.TL_messageReactions()
            for (e in arr) {
                val o = e.asJsonObject
                if (o.get("paid")?.asBoolean == true) {
                    val prc = TLRPC.TL_reactionCount()
                    prc.reaction = TLRPC.TL_reactionPaid()
                    prc.count = o.get("count").asInt
                    if (o.get("mine")?.asBoolean == true) { prc.chosen = true; prc.flags = prc.flags or 1 }
                    r.results.add(prc)
                    o.get("top")?.takeIf { it.isJsonArray }?.asJsonArray?.forEach { t ->
                        val to = t.asJsonObject
                        val mr = TLRPC.TL_messageReactor()
                        mr.top = true
                        mr.count = to.get("stars")?.asInt ?: 0
                        mr.anonymous = to.get("anon")?.asBoolean == true || (to.get("user")?.asLong ?: 0L) == 0L
                        if (!mr.anonymous) {
                            mr.peer_id = TLRPC.TL_peerUser().also { x -> x.user_id = userPeerId(to.get("user").asLong) }
                            mr.flags = mr.flags or 8
                        }
                        r.top_reactors.add(mr)
                        r.flags = r.flags or 16
                    }
                    continue
                }
                if (!PnReactions.visible(o.get("emoji").asString)) continue // no catalogue entry would draw a blank slot
                val rc = TLRPC.TL_reactionCount()
                val re = TLRPC.TL_reactionEmoji()
                re.emoticon = o.get("emoji").asString
                rc.reaction = re
                rc.count = o.get("count").asInt
                if (o.get("mine")?.asBoolean == true) { rc.chosen = true; rc.flags = rc.flags or 1 }
                r.results.add(rc)
                if (who) {
                    o.get("by")?.takeIf { it.isJsonArray }?.asJsonArray?.forEach { u ->
                        val pr = TLRPC.TL_messagePeerReaction()
                        pr.peer_id = TLRPC.TL_peerUser().also { x -> x.user_id = userPeerId(u.asLong) }
                        pr.date = (System.currentTimeMillis() / 1000).toInt()
                        pr.reaction = TLRPC.TL_reactionEmoji().also { x -> x.emoticon = re.emoticon }
                        r.recent_reactions.add(pr)
                    }
                }
            }
            if (who && r.recent_reactions.isNotEmpty()) { r.flags = r.flags or 2 or 4; r.can_see_list = true }
            if (r.results.isEmpty()) null else r
        } catch (_: Throwable) {
            null
        }
    }

    fun makeChannel(serverId: Long, title: String, username: String?): TLRPC.Chat {
        val info = PnStore.getChannel(serverId)
        val ch = TLRPC.TL_channel()
        ch.id = channelChatId(serverId)
        ch.title = title
        ch.username = username?.takeIf { it.isNotEmpty() && !Regex("^pv[0-9a-f]{8}$").matches(it) }
        val group = info?.kind == "group"
        ch.broadcast = !group
        ch.verified = PnStore.channelVerified(serverId)
        ch.megagroup = group
        ch.access_hash = 1L
        ch.photo = PnAvatar.channelPhoto(info?.photo ?: 0L) ?: TLRPC.TL_chatPhotoEmpty()
        ch.date = (System.currentTimeMillis() / 1000).toInt()
        ch.default_banned_rights = TLRPC.TL_chatBannedRights().also {
            // a broadcast channel bans everything for plain members (stock: otherwise a subscriber is offered pin/edit)
            val b = if (group) (info?.defaultBanned ?: 0) else 15
            it.send_messages = (b and 1) != 0
            it.invite_users = (b and 2) != 0
            it.pin_messages = (b and 4) != 0
            it.change_info = (b and 8) != 0
        }
        ch.flags = ch.flags or 262144
        val cf = info?.cflags ?: 0
        ch.signatures = (cf and 1) != 0
        ch.noforwards = (cf and 2) != 0
        ch.join_to_send = (cf and 8) != 0
        ch.participants_count = if (info != null && info.members > 0) info.members else 1
        when (info?.role) {
            "owner" -> {
                ch.creator = true
                ch.admin_rights = fullRights()
            }
            "admin" -> ch.admin_rights = PnRights.mine(serverId)?.let { PnRights.toTl(it) } ?: fullRights().also { it.add_admins = false }
            null, "" -> ch.left = true
        }
        return ch
    }

    /**
     * full55 name-flicker guard: a placeholder user/chat (empty or id-fallback name/title) never replaces a fuller
     * object already in the stock cache. Stock putUsers REPLACES the cached object reference, so one degraded put used
     * to blank the name everywhere until the next full put arrived. The stress rule: omitting or degrading a user in a
     * response can never demote what the phone already shows.
     */
    /** full57: true for placeholder names (empty, id-like, or the anonName fallback) - used by the name-heal pass. */
    fun isPlaceholderName(name: String?): Boolean = degradedName(name)

    private fun degradedName(name: String?): Boolean {
        if (name.isNullOrEmpty()) return true
        val n = name.removePrefix("#")
        if (n.all { it.isDigit() }) return true
        if (name.startsWith("User ") || name.startsWith("\u0645\u0633\u062A\u062E\u062F\u0645 ")) {
            val tail = name.substringAfter(' ')
            if (tail.isNotEmpty() && tail.all { it.isDigit() }) return true
        }
        return false
    }

    private fun degradedTitle(title: String?): Boolean {
        if (title.isNullOrEmpty()) return true
        val n = title.removePrefix("#")
        return n.all { it.isDigit() }
    }

    /** putUsers that keeps the fuller cached object when the incoming one is a placeholder (and is not a real deletion). */
    fun putUsersMerged(slot: Int, users: ArrayList<TLRPC.User>): ArrayList<TLRPC.User> {
        if (users.isEmpty()) return users
        val mc = MessagesController.getInstance(slot)
        val out = ArrayList<TLRPC.User>()
        for (u in users) {
            val old = try { mc.getUser(u.id) } catch (_: Throwable) { null }
            if (!u.deleted && old != null && !old.deleted && degradedName(u.first_name) && !degradedName(old.first_name)) {
                org.telegram.messenger.FileLog.e("pn55: kept fuller user object for id " + u.id)
                continue
            }
            out.add(u)
        }
        if (out.isNotEmpty()) mc.putUsers(out, false)
        return out
    }

    /** putChats that keeps the fuller cached chat when the incoming one is a placeholder. */
    fun putChatsMerged(slot: Int, chats: ArrayList<TLRPC.Chat>): ArrayList<TLRPC.Chat> {
        if (chats.isEmpty()) return chats
        val mc = MessagesController.getInstance(slot)
        val out = ArrayList<TLRPC.Chat>()
        for (c in chats) {
            val old = try { mc.getChat(c.id) } catch (_: Throwable) { null }
            if (old != null && degradedTitle(c.title) && !degradedTitle(old.title)) {
                org.telegram.messenger.FileLog.e("pn55: kept fuller chat object for id " + c.id)
                continue
            }
            out.add(c)
        }
        if (out.isNotEmpty()) mc.putChats(out, false)
        return out
    }

    fun fullRights(): TLRPC.TL_chatAdminRights {
        val r = TLRPC.TL_chatAdminRights()
        r.change_info = true
        r.post_messages = true
        r.edit_messages = true
        r.delete_messages = true
        r.ban_users = true
        r.invite_users = true
        r.pin_messages = true
        r.add_admins = true
        r.manage_call = true
        // the stock rights screen only lets an editor switch on rights the editor has himself, so the owner needs all of them
        r.manage_direct_messages = true
        r.manage_welcome_messages = true
        r.manage_ranks = true
        r.manage_topics = true
        r.post_stories = true
        r.edit_stories = true
        r.delete_stories = true
        return r
    }

    /** A channel's title/username/about changed (here or on another device): refresh native objects. */
    fun onChannelChanged(serverId: Long) {
        val slot = PnVirtualAccount.virtualSlot()
        if (slot < 0) return
        val info = PnStore.getChannel(serverId) ?: return
        AndroidUtilities.runOnUIThread {
            try {
                val chat = makeChannel(serverId, info.title, info.username)
                val chats = ArrayList<TLRPC.Chat>()
                chats.add(chat)
                val cs = putChatsMerged(slot, chats)
                org.telegram.messenger.MessagesStorage.getInstance(slot).putUsersAndChats(null, cs, true, true)
                val nc = org.telegram.messenger.NotificationCenter.getInstance(slot)
                nc.postNotificationName(
                    org.telegram.messenger.NotificationCenter.updateInterfaces,
                    MessagesController.UPDATE_MASK_CHAT or MessagesController.UPDATE_MASK_CHAT_NAME,
                )
                nc.postNotificationName(org.telegram.messenger.NotificationCenter.dialogsNeedReload)
            } catch (_: Throwable) {
            }
        }
    }

    fun blockedNoteText(): String =
        if (java.util.Locale.getDefault().language == "ar") "هذا المستخدم قام بحظرك" else "This user has blocked you"

    /** Show the local "blocked you" note in a DM, once. */
    fun showBlockedNote(peerId: Long) {
        if (PnStore.hasNote(peerId)) return
        PnStore.saveNote(peerId, blockedNoteText())
        val st = PnStore.StoredMessage(PnStore.SVC_BASE + peerId, "user", peerId, peerId, PnClient.me?.id ?: 0L, blockedNoteText(), System.currentTimeMillis(), false)
        pushLocal(st, "user", peerId)
    }

    private fun pushLocal(stored: PnStore.StoredMessage, peerType: String, peerId: Long) {
        val slot = PnVirtualAccount.virtualSlot()
        if (slot < 0) return
        val msg = makeMessage(stored, peerType, peerId, false)
        val users = ArrayList<TLRPC.User>()
        users.add(makeUser(peerId, PnStore.userTitle(peerId), null, ""))
        AndroidUtilities.runOnUIThread {
            try {
                val mc = MessagesController.getInstance(slot)
                val us = putUsersMerged(slot, users)
                val ms = org.telegram.messenger.MessagesStorage.getInstance(slot)
                ms.putUsersAndChats(us, null, true, true)
                val list = ArrayList<TLRPC.Message>()
                list.add(msg)
                ms.putMessages(list, true, true, false, 0, 0, 0L)
                val du = androidx.collection.LongSparseArray<TLRPC.User>()
                for (u in users) du.put(u.id, u)
                val obj = org.telegram.messenger.MessageObject(slot, msg, du, androidx.collection.LongSparseArray<TLRPC.Chat>(), true, true)
                val objs = ArrayList<org.telegram.messenger.MessageObject>()
                objs.add(obj)
                mc.updateInterfaceWithMessages(msg.dialog_id, objs, 0)
            } catch (_: Throwable) {
            }
        }
    }

    /** A live incoming message: write it into the native storage and refresh the UI. */
    fun onIncoming(m: PnClient.PnMessage) {
        val slot = PnVirtualAccount.virtualSlot()
        if (slot < 0) return
        val myId = PnClient.me?.id ?: return
        if (m.fromId == myId) return
        val peerType = if (m.channelId != 0L) "channel" else "user"
        val peerId = if (m.channelId != 0L) m.channelId else m.fromId
        if (peerType == "channel") PnStore.removeChannelNote(peerId)
        val stored = PnStore.StoredMessage(m.id, peerType, peerId, m.fromId, m.toId, m.text, m.ts, false, m.replyTo, m.edited, m.pinned, true, m.expireAt, m.reactions, m.fwdName, m.fwdTs, m.media, m.groupId, m.svc, m.ents)
        val msg = makeMessage(stored, peerType, peerId, true)
        val users = ArrayList<TLRPC.User>()
        val chats = ArrayList<TLRPC.Chat>()
        users.add(makeUser(m.fromId, m.from?.name?.ifEmpty { null } ?: PnStore.userTitle(m.fromId), m.from?.username, ""))
        if (peerType == "channel") chats.add(makeChannel(peerId, PnStore.channelTitle(peerId), PnStore.channelUsername(peerId)))
        AndroidUtilities.runOnUIThread {
            try {
                val mc = MessagesController.getInstance(slot)
                val us = putUsersMerged(slot, users)
                val cs = putChatsMerged(slot, chats)
                val ms = org.telegram.messenger.MessagesStorage.getInstance(slot)
                ms.putUsersAndChats(us, cs, true, true)
                val list = ArrayList<TLRPC.Message>()
                list.add(msg)
                ms.putMessages(list, true, true, false, 0, 0, 0L)
                val du = androidx.collection.LongSparseArray<TLRPC.User>()
                for (u in users) du.put(u.id, u)
                val dc = androidx.collection.LongSparseArray<TLRPC.Chat>()
                for (c in chats) dc.put(c.id, c)
                val obj = org.telegram.messenger.MessageObject(slot, msg, du, dc, true, true)
                val objs = ArrayList<org.telegram.messenger.MessageObject>()
                objs.add(obj)
                mc.updateInterfaceWithMessages(msg.dialog_id, objs, 0)
                org.telegram.messenger.NotificationCenter.getInstance(slot)
                    .postNotificationName(org.telegram.messenger.NotificationCenter.dialogsNeedReload)
            } catch (_: Throwable) {
            }
        }
    }

    /** Put a message the user just sent (e.g. a gift card) into their own chat, the same way an incoming one is shown. */
    fun deliverOwn(stored: PnStore.StoredMessage, peerType: String, peerId: Long) {
        val slot = PnVirtualAccount.virtualSlot()
        if (slot < 0) return
        val me = PnClient.me ?: return
        val msg = makeMessage(stored, peerType, peerId, false)
        val users = ArrayList<TLRPC.User>()
        val chats = ArrayList<TLRPC.Chat>()
        users.add(makeUser(me.id, me.name.ifEmpty { me.number }, me.username, me.number))
        if (peerType == "channel") chats.add(makeChannel(peerId, PnStore.channelTitle(peerId), PnStore.channelUsername(peerId)))
        else users.add(makeUser(peerId, PnStore.userTitle(peerId), PnStore.userUsername(peerId), ""))
        AndroidUtilities.runOnUIThread {
            try {
                val mc = MessagesController.getInstance(slot)
                val us = putUsersMerged(slot, users)
                val cs = putChatsMerged(slot, chats)
                val ms = org.telegram.messenger.MessagesStorage.getInstance(slot)
                ms.putUsersAndChats(us, cs, true, true)
                val list = ArrayList<TLRPC.Message>()
                list.add(msg)
                ms.putMessages(list, true, true, false, 0, 0, 0L)
                val du = androidx.collection.LongSparseArray<TLRPC.User>()
                for (u in users) du.put(u.id, u)
                val dc = androidx.collection.LongSparseArray<TLRPC.Chat>()
                for (c in chats) dc.put(c.id, c)
                val objs = ArrayList<org.telegram.messenger.MessageObject>()
                objs.add(org.telegram.messenger.MessageObject(slot, msg, du, dc, true, true))
                mc.updateInterfaceWithMessages(msg.dialog_id, objs, 0)
                org.telegram.messenger.NotificationCenter.getInstance(slot)
                    .postNotificationName(org.telegram.messenger.NotificationCenter.dialogsNeedReload)
            } catch (_: Throwable) {
            }
        }
    }

    /** Show the real online / last-seen state (server already applies the target's privacy). */
    fun applyStatus(u: TLRPC.User, st: com.google.gson.JsonObject) {
        val online = st.get("online")?.asBoolean == true
        val hidden = st.get("hidden")?.asBoolean == true
        val last = st.get("last_seen")?.takeIf { !it.isJsonNull }?.asLong ?: 0L
        if (online) {
            val s = TLRPC.TL_userStatusOnline()
            s.expires = (System.currentTimeMillis() / 1000).toInt() + 300
            u.status = s
        } else if (hidden || last <= 0L) {
            u.status = TLRPC.TL_userStatusRecently()
        } else {
            val s = TLRPC.TL_userStatusOffline()
            s.expires = (last / 1000).toInt()
            u.status = s
        }
    }

    fun makeUser(serverId: Long, name: String, username: String?, phone: String): TLRPC.User {
        val u = TLRPC.TL_user()
        u.id = userPeerId(serverId)
        if (PnStore.userDeleted(serverId)) {
            // stock deleted-account look: no name, no photo, no phone; the UI shows "Deleted Account" and its placeholder avatar
            u.first_name = ""; u.last_name = ""; u.deleted = true; u.username = null; u.phone = ""
            u.status = TLRPC.TL_userStatusEmpty(); u.access_hash = 1L
            return u
        }
        u.first_name = name.ifEmpty { phone.ifEmpty { PnStore.userNumber(serverId).ifEmpty { anonName(serverId) } } }
        u.last_name = ""
        if (PnContacts.isContact(serverId)) {
            u.contact = true
            PnContacts.first(serverId)?.let { u.first_name = it; u.last_name = PnContacts.last(serverId) }
        }
        u.deleted = false
        u.username = username
        u.phone = phone.ifEmpty { if (serverId == PnStockLogin.SERVICE_ID) "" else PnStore.userNumber(serverId) }
        u.status = TLRPC.TL_userStatusRecently()
        u.access_hash = 1L
        PnAvatar.userPhoto(PnStore.userPhoto(serverId))?.let { u.photo = it; u.flags = u.flags or 32 }
        if (serverId == PnStockLogin.SERVICE_ID || PnStore.userVerified(serverId)) { u.verified = true }
        try {
            val m = PnCtx.cur.me
            if (m != null && m.id == serverId) {
                u.self = true
                u.phone = m.number
                if (m.name.isNotEmpty()) u.first_name = m.name
                if (!m.username.isNullOrEmpty()) u.username = m.username
            }
        } catch (_: Throwable) {
        }
        return u
    }
}
