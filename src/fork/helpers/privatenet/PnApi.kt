package desu.inugram.helpers.privatenet

import com.google.gson.JsonObject
import org.telegram.messenger.AndroidUtilities
import org.telegram.messenger.MessagesStorage
import org.telegram.tgnet.RequestDelegate
import org.telegram.tgnet.RequestDelegateTimestamp
import org.telegram.tgnet.TLObject
import org.telegram.tgnet.TLRPC

/**
 * Answers the MTProto requests the native UI makes for the virtual account
 * from the private server and the local store. Unknown requests fail locally.
 */
object PnApi {

    private class Peer(val type: String, val id: Long)

    private fun resolve(p: TLRPC.InputPeer?): Peer? = when (p) {
        is TLRPC.TL_inputPeerUser -> (p.user_id - PnVirtualAccount.ID_BASE).takeIf { it > 0 }?.let { Peer("user", it) }
        is TLRPC.TL_inputPeerChannel -> (p.channel_id - PnBridge.CHANNEL_ID_BASE).takeIf { it > 0 }?.let { Peer("channel", it) }
        else -> null
    }

    private fun reply(onComplete: RequestDelegate?, ts: RequestDelegateTimestamp?, res: TLObject?, error: TLRPC.TL_error?) {
        AndroidUtilities.runOnUIThread {
            onComplete?.run(res, error)
            ts?.run(res, error, 0L)
        }
    }

    private fun error(text: String): TLRPC.TL_error {
        val e = TLRPC.TL_error()
        e.code = 400
        e.text = text
        return e
    }

    @JvmStatic
    fun handle(req: TLObject, onComplete: RequestDelegate?, ts: RequestDelegateTimestamp?): Boolean {
        val slot = PnVirtualAccount.virtualSlot()
        when (req) {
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
                send(slot, peer, req.message ?: "", onComplete, ts)
                return true
            }
            is TLRPC.TL_messages_readHistory -> {
                if (resolve(req.peer) == null) return false
                val r = TLRPC.TL_messages_affectedMessages()
                r.pts = MessagesStorage.getInstance(slot).lastPtsValue
                r.pts_count = 0
                reply(onComplete, ts, r, null)
                return true
            }
            is TLRPC.TL_channels_readHistory -> {
                reply(onComplete, ts, TLRPC.TL_boolTrue(), null)
                return true
            }
        }
        return false
    }

    private fun history(peer: Peer, req: TLRPC.TL_messages_getHistory, onComplete: RequestDelegate?, ts: RequestDelegateTimestamp?) {
        val limit = req.limit.coerceIn(1, 100)
        val respond = {
            if (req.add_offset < 0) {
                reply(onComplete, ts, build(peer, emptyList()), null)
            } else {
                val before = if (req.offset_id > 0) req.offset_id.toLong() else 0L
                val rows = PnStore.history(peer.type, peer.id, limit, before).reversed()
                reply(onComplete, ts, build(peer, rows), null)
            }
        }
        val merge = { res: JsonObject ->
            if (PnClient.ok(res)) {
                res.getAsJsonArray("messages")?.forEach { PnStore.saveMessage(PnClient.parseMessage(it.asJsonObject)) }
            }
            respond()
        }
        if (!PnClient.isConnected) {
            respond()
        } else if (peer.type == "channel") {
            PnClient.request("channel.history", mapOf("channel" to peer.id, "limit" to 100), merge)
        } else {
            PnClient.request("msg.history", mapOf("peer" to peer.id, "limit" to 100), merge)
        }
    }

    private fun build(peer: Peer, rows: List<PnStore.StoredMessage>): TLRPC.messages_Messages {
        val res: TLRPC.messages_Messages = if (peer.type == "channel") {
            TLRPC.TL_messages_channelMessages().also { it.pts = 1 }
        } else {
            TLRPC.TL_messages_messages()
        }
        val seen = HashSet<Long>()
        val me = PnClient.me
        if (me != null) {
            res.users.add(PnBridge.makeUser(me.id, me.name.ifEmpty { "#" + me.number }, me.username, me.number))
            seen.add(me.id)
        }
        if (peer.type == "channel") {
            res.chats.add(PnBridge.makeChannel(peer.id, PnStore.channelTitle(peer.id), PnStore.channelUsername(peer.id)))
        } else if (seen.add(peer.id)) {
            res.users.add(PnBridge.makeUser(peer.id, PnStore.userTitle(peer.id), PnStore.userUsername(peer.id), ""))
        }
        for (m in rows) {
            if (seen.add(m.fromId)) {
                res.users.add(PnBridge.makeUser(m.fromId, PnStore.userTitle(m.fromId), PnStore.userUsername(m.fromId), ""))
            }
            res.messages.add(PnBridge.makeMessage(m, peer.type, peer.id, false))
        }
        res.count = rows.size
        return res
    }

    private fun send(slot: Int, peer: Peer, text: String, onComplete: RequestDelegate?, ts: RequestDelegateTimestamp?) {
        if (!PnClient.isConnected) PnClient.connect()
        val done = { res: JsonObject ->
            if (PnClient.ok(res)) {
                val msg = PnClient.parseMessage(res.getAsJsonObject("message"))
                PnStore.saveMessage(msg)
                val r = TLRPC.TL_updateShortSentMessage()
                r.out = true
                r.id = msg.id.toInt()
                r.pts = MessagesStorage.getInstance(slot).lastPtsValue + 1
                r.pts_count = 1
                r.date = msg.ts.toInt()
                reply(onComplete, ts, r, null)
            } else {
                reply(onComplete, ts, null, error(PnClient.errorCode(res)))
            }
        }
        if (peer.type == "channel") {
            PnClient.request("channel.post", mapOf("channel" to peer.id, "text" to text), done)
        } else {
            PnClient.request("msg.send", mapOf("to" to peer.id, "text" to text), done)
        }
    }
}
