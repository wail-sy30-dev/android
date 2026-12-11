package desu.inugram.helpers.privatenet

import com.google.gson.JsonArray
import com.google.gson.JsonObject

/** One fixed fake participant, an in-process protocol peer, no network or actual session. */
internal class HostedBotSyntheticPeer : HostedBotPilotTransport {
    override val slot = 0
    override fun active() = true
    private var started = false
    private val replies = linkedMapOf<String, String>()
    override fun send(type: String, params: Map<String, Any?>, cb: (JsonObject) -> Unit) {
        val r = JsonObject()
        val valid = params["bot"] == 9L && params["chat_kind"] == "direct"
        val ok = valid && when (type) {
            "hosted.info" -> {
                r.addProperty("started", started)
                r.add("consent", JsonObject().apply {
                    addProperty("version", 1)
                    addProperty("en", "An outside developer may keep copies of messages already received.")
                    addProperty("ar", "المطوّر الخارجي ممكن يحتفظ بنسخ من الرسائل اللي وصلته.")
                }); true
            }
            "hosted.start" -> (params["consent_version"] == 1).also { if (it) started = true }
            "hosted.stop" -> { started = false; replies.clear(); true }
            "hosted.send" -> {
                val id = params["nonce"] as? String
                val text = params["text"] as? String
                if (!started || id == null || text.isNullOrBlank()) false
                else { if (!replies.containsKey(id)) replies[id] = "Echo: $text"; true }
            }
            "hosted.inbox" -> if (!started) false else {
                r.add("replies", JsonArray().apply { replies.values.forEach { t -> add(JsonObject().apply { addProperty("text",t) }) } }); true
            }
            else -> false
        }
        r.addProperty("ok",ok)
        cb(r)
    }
}
