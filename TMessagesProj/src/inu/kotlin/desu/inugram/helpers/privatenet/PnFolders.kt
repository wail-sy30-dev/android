package desu.inugram.helpers.privatenet

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import org.telegram.tgnet.RequestDelegate
import org.telegram.tgnet.RequestDelegateTimestamp
import org.telegram.tgnet.TLObject
import org.telegram.tgnet.TLRPC

/** Chat folders stored on our server (folders.list / folders.save / folders.delete / folders.order). */
object PnFolders {

    private fun peersToJson(list: List<TLRPC.InputPeer>): JsonArray {
        val a = JsonArray()
        for (p in list) {
            val r = PnApi.resolve(p) ?: continue
            val o = JsonObject()
            o.addProperty("t", r.type)
            o.addProperty("i", r.id)
            a.add(o)
        }
        return a
    }

    private fun peersFromJson(a: JsonArray?, into: ArrayList<TLRPC.InputPeer>) {
        a?.forEach {
            val o = it.asJsonObject
            val id = o.get("i").asLong
            if (o.get("t").asString == "channel") {
                into.add(TLRPC.TL_inputPeerChannel().also { p -> p.channel_id = PnBridge.CHANNEL_ID_BASE + id; p.access_hash = 1 })
            } else {
                into.add(TLRPC.TL_inputPeerUser().also { p -> p.user_id = PnVirtualAccount.ID_BASE + id; p.access_hash = 1 })
            }
        }
    }

    fun toFilter(id: Int, title: String, data: JsonObject): TLRPC.TL_dialogFilter {
        val f = TLRPC.TL_dialogFilter()
        f.id = id
        f.title = TLRPC.TL_textWithEntities()
        f.title.text = title
        val flags = data.get("flags")?.asInt ?: 0
        f.flags = flags
        f.contacts = flags and 1 != 0
        f.non_contacts = flags and 2 != 0
        f.groups = flags and 4 != 0
        f.broadcasts = flags and 8 != 0
        f.bots = flags and 16 != 0
        f.exclude_muted = flags and 2048 != 0
        f.exclude_read = flags and 4096 != 0
        f.exclude_archived = flags and 8192 != 0
        f.emoticon = data.get("emo")?.takeIf { !it.isJsonNull }?.asString
        peersFromJson(data.getAsJsonArray("pinned"), f.pinned_peers)
        peersFromJson(data.getAsJsonArray("include"), f.include_peers)
        peersFromJson(data.getAsJsonArray("exclude"), f.exclude_peers)
        return f
    }

    @JvmStatic
    fun handle(req: TLObject, onComplete: RequestDelegate?, ts: RequestDelegateTimestamp?): Boolean {
        when (req) {
            is TLRPC.TL_messages_getDialogFilters -> {
                PnClient.requestWhenReady("folders.list") { res ->
                    val out = TLRPC.TL_messages_dialogFilters()
                    if (PnClient.ok(res)) {
                        val rows = res.getAsJsonArray("folders")
                        if (rows != null && rows.size() > 0) out.filters.add(TLRPC.TL_dialogFilterDefault())
                        rows?.forEach {
                            val o = it.asJsonObject
                            val data = try { JsonParser.parseString(o.get("data").asString).asJsonObject } catch (_: Throwable) { JsonObject() }
                            out.filters.add(toFilter(o.get("id").asInt, o.get("title").asString, data))
                        }
                    }
                    PnApi.reply(onComplete, ts, out, null)
                }
                return true
            }
            is TLRPC.TL_messages_updateDialogFilter -> {
                val f = req.filter
                if (f == null) {
                    PnClient.requestWhenReady("folders.delete", mapOf("fid" to req.id)) { res ->
                        if (PnClient.ok(res)) PnApi.reply(onComplete, ts, TLRPC.TL_boolTrue(), null)
                        else PnApi.reply(onComplete, ts, null, PnApi.error(PnApi.tgError(PnClient.errorCode(res))))
                    }
                    return true
                }
                var flags = 0
                if (f.contacts) flags = flags or 1
                if (f.non_contacts) flags = flags or 2
                if (f.groups) flags = flags or 4
                if (f.broadcasts) flags = flags or 8
                if (f.bots) flags = flags or 16
                if (f.exclude_muted) flags = flags or 2048
                if (f.exclude_read) flags = flags or 4096
                if (f.exclude_archived) flags = flags or 8192
                val data = JsonObject()
                data.addProperty("flags", flags)
                if (f.emoticon != null) data.addProperty("emo", f.emoticon)
                data.add("pinned", peersToJson(f.pinned_peers))
                data.add("include", peersToJson(f.include_peers))
                data.add("exclude", peersToJson(f.exclude_peers))
                PnClient.requestWhenReady("folders.save", mapOf("fid" to req.id, "title" to (f.title?.text ?: ""), "data" to data.toString())) { res ->
                    if (PnClient.ok(res)) PnApi.reply(onComplete, ts, TLRPC.TL_boolTrue(), null)
                    else PnApi.reply(onComplete, ts, null, PnApi.error(PnApi.tgError(PnClient.errorCode(res))))
                }
                return true
            }
            is TLRPC.TL_messages_updateDialogFiltersOrder -> {
                val arr = JsonArray()
                req.order.forEach { if (it > 1) arr.add(it) }
                PnClient.requestWhenReady("folders.order", mapOf("ids" to arr)) { res ->
                    if (PnClient.ok(res)) PnApi.reply(onComplete, ts, TLRPC.TL_boolTrue(), null)
                    else PnApi.reply(onComplete, ts, null, PnApi.error(PnApi.tgError(PnClient.errorCode(res))))
                }
                return true
            }
        }
        return false
    }
}
