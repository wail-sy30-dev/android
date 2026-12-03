package desu.inugram.helpers.privatenet

import com.google.gson.JsonObject
import org.telegram.tgnet.TLRPC
import java.util.concurrent.ConcurrentHashMap

/** Link previews: text-only cards (site, title, description) fetched by the server and cached here. */
object PnPreview {
    private val cache = ConcurrentHashMap<String, JsonObject>()
    private val pending = ConcurrentHashMap.newKeySet<String>()
    private val failed = ConcurrentHashMap.newKeySet<String>()
    private val urlRe = Regex("https?://[^\\s<>\"']+")

    fun firstUrl(text: String?): String? {
        if (text.isNullOrEmpty()) return null
        val m = urlRe.find(text) ?: return null
        return m.value.trimEnd('.', ',', ')', ';', '!', '?', ':')
    }

    fun put(url: String, p: JsonObject) { cache[url] = p }

    fun cached(url: String): JsonObject? = cache[url]

    /** Fetch in the background once per url; calls done on success so the chat can redraw. */
    fun want(url: String, done: () -> Unit) {
        if (cache.containsKey(url) || failed.contains(url) || !pending.add(url)) return
        PnClient.requestWhenReady("web.preview", mapOf("url" to url)) { res ->
            pending.remove(url)
            val p = if (PnClient.ok(res)) res.getAsJsonObject("preview") else null
            if (p != null) {
                cache[url] = p
                done()
            } else {
                failed.add(url)
            }
        }
    }

    fun webPage(url: String, p: JsonObject): TLRPC.WebPage {
        val w = TLRPC.TL_webPage()
        w.id = (url.hashCode().toLong() and 0xffffffffL) + 7_000_000_000L
        w.url = p.get("url")?.asString ?: url
        w.display_url = p.get("display_url")?.asString ?: url
        w.hash = 0
        w.type = "article"
        w.flags = w.flags or 1
        p.get("site_name")?.asString?.takeIf { it.isNotEmpty() }?.let { w.site_name = it; w.flags = w.flags or 2 }
        p.get("title")?.asString?.takeIf { it.isNotEmpty() }?.let { w.title = it; w.flags = w.flags or 4 }
        p.get("description")?.asString?.takeIf { it.isNotEmpty() }?.let { w.description = it; w.flags = w.flags or 8 }
        return w
    }

    fun media(url: String, p: JsonObject): TLRPC.MessageMedia {
        val mm = TLRPC.TL_messageMediaWebPage()
        mm.webpage = webPage(url, p)
        return mm
    }
}
