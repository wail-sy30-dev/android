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
        p.get("site_name")?.asString?.takeIf { it.isNotEmpty() }?.let { w.site_name = if (it == "Reels") PnReels.t("Reels", "ريلز") else it; w.flags = w.flags or 2 }
        p.get("title")?.asString?.takeIf { it.isNotEmpty() }?.let { w.title = it; w.flags = w.flags or 4 }
        p.get("description")?.asString?.takeIf { it.isNotEmpty() }?.let { w.description = it; w.flags = w.flags or 8 }
        // reel cards: video type with an embed url makes the stock bubble draw the play badge on the photo; a tap is intercepted (EmbedBottomSheet patch) and opens the reel
        if (p.get("site_name")?.asString == "Reels") {
            w.type = "video"
            w.embed_url = url
            w.embed_type = "video"
            w.embed_width = (p.get("w")?.asInt ?: 0).takeIf { it > 0 } ?: 9
            w.embed_height = (p.get("h")?.asInt ?: 0).takeIf { it > 0 } ?: 16
            w.duration = p.get("duration")?.asInt ?: 0
            w.flags = w.flags or 32 or 64 or 128
        }
        // reel cards carry the poster frame as a media id: build the stock photo so the card shows the image on top
        val th = p.get("thumb")?.takeIf { !it.isJsonNull }?.asString ?: ""
        if (th.length == 32) {
            try {
                val (pid, hash) = PnMedia.idsOf(th)
                val rw = (p.get("w")?.asInt ?: 0).takeIf { it > 0 } ?: 9
                val rh = (p.get("h")?.asInt ?: 0).takeIf { it > 0 } ?: 16
                val tw = 320
                val tH = (tw * rh / rw.toFloat()).toInt().coerceIn(120, 560)
                val ph = TLRPC.TL_photo()
                ph.id = pid
                ph.access_hash = hash
                ph.file_reference = ByteArray(0)
                ph.date = (System.currentTimeMillis() / 1000).toInt()
                ph.dc_id = 2
                val sm = TLRPC.TL_photoSize()
                sm.type = "m"; sm.w = tw; sm.h = tH; sm.size = 1
                sm.location = TLRPC.TL_fileLocationToBeDeprecated().also { it.volume_id = pid; it.local_id = 1 }
                val bg = TLRPC.TL_photoSize()
                bg.type = "x"; bg.w = tw; bg.h = tH; bg.size = 1
                bg.location = TLRPC.TL_fileLocationToBeDeprecated().also { it.volume_id = pid; it.local_id = 2 }
                ph.sizes.add(sm); ph.sizes.add(bg)
                w.photo = ph
                w.flags = w.flags or 16
            } catch (_: Throwable) { }
        }
        return w
    }

    fun media(url: String, p: JsonObject): TLRPC.MessageMedia {
        val mm = TLRPC.TL_messageMediaWebPage()
        mm.webpage = webPage(url, p)
        return mm
    }
}
