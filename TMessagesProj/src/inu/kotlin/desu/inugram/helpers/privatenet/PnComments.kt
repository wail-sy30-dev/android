package desu.inugram.helpers.privatenet

import com.google.gson.JsonObject
import java.util.concurrent.ConcurrentHashMap
import org.telegram.tgnet.RequestDelegate
import org.telegram.tgnet.RequestDelegateTimestamp
import org.telegram.tgnet.TLObject
import org.telegram.tgnet.TLRPC

/** Comments on channel posts: a linked discussion group per channel, one root message per post, comments are its replies. */
object PnComments {
    private val counts = ConcurrentHashMap<String, Int>()
    private val linked = ConcurrentHashMap<Long, Long>()

    private fun key(channel: Long, id: Long) = "$channel:$id"
    fun put(channel: Long, id: Long, n: Int) { if (channel > 0) counts[key(channel, id)] = n }
    fun count(channel: Long, id: Long): Int = counts[key(channel, id)] ?: 0
    fun setLinked(channel: Long, group: Long) { if (group > 0) linked[channel] = group }
    fun clearLinked(channel: Long) { linked.remove(channel) }
    fun linkedOf(channel: Long): Long = linked[channel] ?: 0L

    /** Stock reads post.replies to draw the "Leave a comment" button. */
    fun replies(channel: Long, postId: Long): TLRPC.TL_messageReplies? {
        val g = linkedOf(channel)
        if (g <= 0) return null
        val r = TLRPC.TL_messageReplies()
        r.comments = true
        r.replies = count(channel, postId)
        r.replies_pts = 1
        r.channel_id = PnBridge.channelChatId(g)
        r.flags = r.flags or 1
        return r
    }

    private fun saveGroup(o: JsonObject?) {
        if (o == null) return
        val id = o.get("id").asLong
        val title = o.get("title")?.asString ?: ""
        if (PnStore.getChannel(id) == null) PnStore.saveChannel(PnClient.PnChannel(id, title, "", "member", "", "group", 0, 0))
    }

    private fun buildThread(group: Long, rows: List<PnStore.StoredMessage>): TLRPC.messages_Messages =
        PnApi.build(PnApi.Peer("channel", group), rows)

    fun handle(req: TLObject, onComplete: RequestDelegate?, ts: RequestDelegateTimestamp?): Boolean {
        when (req) {
            is TLRPC.TL_messages_getDiscussionMessage -> {
                val peer = PnApi.resolve(req.peer) ?: return false
                if (peer.type != "channel") return false
                PnClient.requestWhenReady("comment.thread", mapOf("channel" to peer.id, "post" to req.msg_id.toLong())) { res ->
                    if (!PnClient.ok(res)) {
                        PnApi.reply(onComplete, ts, null, PnApi.error("MSG_ID_INVALID"))
                        return@requestWhenReady
                    }
                    val g = res.getAsJsonObject("group")
                    val gid = g.get("id").asLong
                    val root = res.get("root_id").asLong
                    saveGroup(g)
                    setLinked(peer.id, gid)
                    put(peer.id, req.msg_id.toLong(), res.get("count")?.asInt ?: 0)
                    PnClient.requestWhenReady("comment.list", mapOf("group" to gid, "root" to root, "limit" to 100)) { lr ->
                        if (PnClient.ok(lr)) PnStore.inTx { lr.getAsJsonArray("messages")?.forEach { PnStore.saveMessage(PnClient.parseMessage(it.asJsonObject)) } }
                        val rootMsg = PnStore.getMessage("channel", gid, root)
                        val out = TLRPC.TL_messages_discussionMessage()
                        if (rootMsg != null) {
                            val built = buildThread(gid, listOf(rootMsg))
                            out.messages.addAll(built.messages)
                            out.users.addAll(built.users)
                            out.chats.addAll(built.chats)
                        }
                        out.chats.add(PnBridge.makeChannel(peer.id, PnStore.channelTitle(peer.id), PnStore.channelUsername(peer.id)))
                        out.max_id = root.toInt()
                        out.read_inbox_max_id = root.toInt()
                        out.read_outbox_max_id = root.toInt()
                        out.unread_count = 0
                        out.flags = out.flags or 7
                        PnApi.reply(onComplete, ts, out, null)
                    }
                }
                return true
            }
            is TLRPC.TL_messages_getReplies -> {
                val peer = PnApi.resolve(req.peer) ?: return false
                if (peer.type != "channel") return false
                val root = req.msg_id.toLong()
                val params = mutableMapOf<String, Any?>("group" to peer.id, "root" to root, "limit" to req.limit.coerceIn(1, 100))
                if (req.offset_id > 0) params["before_id"] = req.offset_id.toLong()
                PnClient.requestWhenReady("comment.list", params) { lr ->
                    val rows = ArrayList<PnStore.StoredMessage>()
                    if (PnClient.ok(lr)) {
                        PnStore.inTx {
                            lr.getAsJsonArray("messages")?.forEach {
                                val m = PnClient.parseMessage(it.asJsonObject)
                                PnStore.saveMessage(m)
                            }
                        }
                        lr.getAsJsonArray("messages")?.forEach {
                            PnStore.getMessage("channel", peer.id, it.asJsonObject.get("id").asLong)?.let { sm -> rows.add(sm) }
                        }
                    }
                    // newest first, root excluded: the stock thread view shows the root from the discussion message
                    val desc = rows.filter { it.id != root }.sortedByDescending { it.id }
                    PnApi.reply(onComplete, ts, buildThread(peer.id, desc), null)
                }
                return true
            }
        }
        return false
    }
}
