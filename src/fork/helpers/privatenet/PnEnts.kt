package desu.inugram.helpers.privatenet

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import org.telegram.tgnet.TLRPC

/** Text formatting between the stock UI and our server: [{t,o,l,u?,g?,n?}]. */
object PnEnts {
    /** Stock entities -> our JSON. Kinds the server does not store (auto-detected links, tags) are left out: the viewer detects them again. */
    fun toJson(list: List<TLRPC.MessageEntity>?, textLen: Int): JsonArray? {
        if (list.isNullOrEmpty()) return null
        val arr = JsonArray()
        for (e in list) {
            if (e.offset < 0 || e.length <= 0 || e.offset + e.length > textLen) continue
            val o = JsonObject()
            when (e) {
                is TLRPC.TL_messageEntityBold -> o.addProperty("t", "b")
                is TLRPC.TL_messageEntityItalic -> o.addProperty("t", "i")
                is TLRPC.TL_messageEntityUnderline -> o.addProperty("t", "u")
                is TLRPC.TL_messageEntityStrike -> o.addProperty("t", "s")
                is TLRPC.TL_messageEntitySpoiler -> o.addProperty("t", "spoiler")
                is TLRPC.TL_messageEntityCode -> o.addProperty("t", "code")
                is TLRPC.TL_messageEntityPre -> { o.addProperty("t", "pre"); if (!e.language.isNullOrEmpty()) o.addProperty("g", e.language) }
                is TLRPC.TL_messageEntityBlockquote -> o.addProperty("t", "quote")
                is TLRPC.TL_messageEntityTextUrl -> { o.addProperty("t", "link"); o.addProperty("u", e.url ?: "") }
                is TLRPC.TL_inputMessageEntityMentionName -> {
                    val uid = (e.user_id as? TLRPC.TL_inputUser)?.user_id ?: continue
                    o.addProperty("t", "mention"); o.addProperty("n", uid - PnVirtualAccount.ID_BASE)
                }
                is TLRPC.TL_messageEntityCustomEmoji -> { o.addProperty("t", "emoji"); o.addProperty("d", String.format("%016x", e.document_id)) }
                is TLRPC.TL_messageEntityMentionName -> { o.addProperty("t", "mention"); o.addProperty("n", e.user_id - PnVirtualAccount.ID_BASE) }
                else -> continue
            }
            o.addProperty("o", e.offset)
            o.addProperty("l", e.length)
            arr.add(o)
        }
        return if (arr.size() == 0) null else arr
    }

    /** Adds the "ents" request field. An edit always sends it (even empty) so removed formatting is removed on the server too. */
    fun put(params: MutableMap<String, Any?>, list: List<TLRPC.MessageEntity>?, text: String, always: Boolean = false) {
        val j = toJson(list, text.length)
        if (j != null) params["ents"] = j else if (always) params["ents"] = JsonArray()
    }
}
