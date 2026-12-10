package desu.inugram.helpers.privatenet

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import java.util.concurrent.ConcurrentHashMap
import org.telegram.tgnet.RequestDelegate
import org.telegram.tgnet.RequestDelegateTimestamp
import org.telegram.tgnet.TLObject
import org.telegram.tgnet.TLRPC

/** Sticker packs from our own server: installed packs, pack contents, recents, favourites, install and uninstall. */
object PnStickers {
    private const val DC = 2
    private val shorts = ConcurrentHashMap<Long, String>()

    fun docOf(s: JsonObject, packId: Long, emoji: Boolean = false): TLRPC.TL_document? {
        val mid = s.get("media_id")?.asString ?: return null
        if (mid.length != 32) return null
        val (id, hash) = try { PnMedia.idsOf(mid) } catch (_: Throwable) { return null }
        val mime = s.get("mime")?.asString ?: "image/webp"
        val doc = TLRPC.TL_document()
        doc.id = id
        doc.access_hash = hash
        doc.file_reference = ByteArray(0)
        doc.date = (System.currentTimeMillis() / 1000).toInt()
        doc.mime_type = mime
        doc.size = s.get("size")?.asLong ?: 0L
        doc.dc_id = DC
        val w = s.get("w")?.asInt ?: 512
        val h = s.get("h")?.asInt ?: 512
        val sz = TLRPC.TL_documentAttributeImageSize()
        sz.w = w
        sz.h = h
        doc.attributes.add(sz)
        val set = TLRPC.TL_inputStickerSetID()
        set.id = packId
        set.access_hash = packId
        if (emoji) {
            // custom emoji of our own server: always free, so no Premium is needed to send or show them
            val ce = TLRPC.TL_documentAttributeCustomEmoji()
            ce.free = true
            ce.alt = s.get("emoji")?.asString?.takeUnless { it.isBlank() } ?: "\uD83D\uDE00"
            ce.stickerset = set
            doc.attributes.add(ce)
        } else {
            val st = TLRPC.TL_documentAttributeSticker()
            st.alt = s.get("emoji")?.asString ?: ""
            st.stickerset = set
            doc.attributes.add(st)
        }
        if (mime == "video/webm") {
            val v = TLRPC.TL_documentAttributeVideo()
            v.w = w
            v.h = h
            v.duration = 3.0
            doc.attributes.add(v)
        }
        val fn = TLRPC.TL_documentAttributeFilename()
        fn.file_name = if (mime == "application/x-tgsticker") "sticker.tgs" else if (mime == "video/webm") "sticker.webm" else "sticker.webp"
        doc.attributes.add(fn)
        if (doc.thumbs.isEmpty()) {
            val t = TLRPC.TL_photoSize()
            t.type = "m"
            t.w = w.coerceAtLeast(1)
            t.h = h.coerceAtLeast(1)
            t.size = 0
            t.location = TLRPC.TL_fileLocationToBeDeprecated().also { it.volume_id = id; it.local_id = 1 }
            doc.thumbs.add(t)
        }
        return doc
    }

    private fun setOf(p: JsonObject, thumb: Long?): TLRPC.TL_stickerSet {
        val id = p.get("id").asLong
        val s = TLRPC.TL_stickerSet()
        s.id = id
        s.access_hash = id
        s.title = p.get("title")?.asString ?: ""
        s.short_name = p.get("short")?.asString ?: ""
        s.count = p.get("count")?.asInt ?: 0
        s.hash = p.get("ver")?.asInt ?: 1
        s.emojis = p.get("emoji")?.asBoolean ?: false
        s.official = p.get("official")?.asBoolean ?: false
        s.installed = !s.emojis || p.get("installed")?.asBoolean != false
        if (s.installed) {
            s.installed_date = ((p.get("ts")?.asLong ?: 0L) / 1000).toInt().coerceAtLeast(1)
            s.flags = s.flags or 1
        }
        if (thumb != null) {
            s.thumb_document_id = thumb
            s.flags = s.flags or 256
        }
        shorts[id] = s.short_name
        return s
    }

    private fun thumbIdOf(p: JsonObject): Long? {
        val t = p.getAsJsonObject("thumb") ?: return null
        val mid = t.get("media_id")?.asString ?: return null
        return try { PnMedia.idsOf(mid).first } catch (_: Throwable) { null }
    }

    private fun packsFor(docs: List<Pair<TLRPC.TL_document, String>>): ArrayList<TLRPC.TL_stickerPack> {
        val by = LinkedHashMap<String, TLRPC.TL_stickerPack>()
        for ((d, e) in docs) {
            if (e.isEmpty()) continue
            by.getOrPut(e) { TLRPC.TL_stickerPack().also { it.emoticon = e } }.documents.add(d.id)
        }
        return ArrayList(by.values)
    }

    private fun stickerList(res: JsonObject, key: String = "stickers", emoji: Boolean = false): List<Pair<TLRPC.TL_document, String>> {
        val out = ArrayList<Pair<TLRPC.TL_document, String>>()
        res.getAsJsonArray(key)?.forEach {
            val o = it.asJsonObject
            docOf(o, o.get("pack")?.asLong ?: 0L, emoji)?.let { d -> out.add(d to (o.get("emoji")?.asString ?: "")) }
        }
        return out
    }

    private fun idOf(set: TLRPC.InputStickerSet?): Pair<String, String>? = when (set) {
        is TLRPC.TL_inputStickerSetID -> "pack" to set.id.toString()
        is TLRPC.TL_inputStickerSetShortName -> "short" to (set.short_name ?: "")
        else -> null
    }

    /** Copy a Telegram pack into our network (server does it in steps), then hand back the finished pack. */
    fun importFrom(link: String, done: (JsonObject?) -> Unit) {
        PnClient.requestWhenReady("sticker.import", mapOf("link" to link)) { res ->
            if (!PnClient.ok(res)) { done(null); return@requestWhenReady }
            val pack = res.getAsJsonObject("pack")
            val id = pack.get("id").asLong
            val fin = {
                PnClient.requestWhenReady("sticker.pack", mapOf("pack" to id.toString())) { r2 ->
                    val p2 = if (PnClient.ok(r2)) r2.getAsJsonObject("pack") else null
                    done(p2?.takeIf { it.get("status")?.asString == "ready" && (it.get("count")?.asInt ?: 0) > 0 })
                }
            }
            if (res.get("done")?.asBoolean == true) { fin(); return@requestWhenReady }
            stepLoop(id, 0, fin)
        }
    }

    private fun stepLoop(id: Long, n: Int, fin: () -> Unit) {
        if (n > 30) { fin(); return }
        PnClient.requestWhenReady("sticker.import_step", mapOf("pack" to id.toString())) { r ->
            if (!PnClient.ok(r) || r.get("done")?.asBoolean == true) fin() else stepLoop(id, n + 1, fin)
        }
    }

    private fun ok(onComplete: RequestDelegate?, ts: RequestDelegateTimestamp?) = PnApi.reply(onComplete, ts, TLRPC.TL_boolTrue(), null)

    fun handle(req: TLObject, onComplete: RequestDelegate?, ts: RequestDelegateTimestamp?): Boolean {
        when (req) {
            is TLRPC.TL_messages_getAllStickers -> {
                PnClient.requestWhenReady("sticker.my_packs", emptyMap()) { res ->
                    val all = TLRPC.TL_messages_allStickers()
                    var h = 0L
                    res.getAsJsonArray("packs")?.forEach {
                        val p = it.asJsonObject
                        if (p.get("emoji")?.asBoolean == true) return@forEach
                        all.sets.add(setOf(p, thumbIdOf(p)))
                        h = h * 31 + (p.get("ver")?.asLong ?: 1L) + p.get("id").asLong
                    }
                    all.hash2 = if (all.sets.isEmpty()) 0L else h
                    PnApi.reply(onComplete, ts, all, null)
                }
                return true
            }
            is TLRPC.TL_messages_getEmojiStickers -> {
                PnClient.requestWhenReady("sticker.my_packs", emptyMap()) { res ->
                    val all = TLRPC.TL_messages_allStickers()
                    var h = 0L
                    res.getAsJsonArray("packs")?.forEach {
                        val p = it.asJsonObject
                        if (p.get("emoji")?.asBoolean != true) return@forEach
                        all.sets.add(setOf(p, thumbIdOf(p)))
                        h = h * 31 + (p.get("ver")?.asLong ?: 1L) + p.get("id").asLong
                    }
                    all.hash2 = if (all.sets.isEmpty()) 0L else h
                    PnApi.reply(onComplete, ts, all, null)
                }
                return true
            }
            is TLRPC.TL_messages_getCustomEmojiDocuments -> {
                val ids = req.document_id.map { String.format("%016x", it) }
                PnClient.requestWhenReady("emoji.docs", mapOf("ids" to ids)) { res ->
                    val out = org.telegram.tgnet.Vector<TLRPC.Document>(TLRPC.Document::TLdeserialize)
                    stickerList(res, "stickers", true).forEach { out.objects.add(it.first) }
                    PnApi.reply(onComplete, ts, out, null)
                }
                return true
            }
            is TLRPC.TL_messages_getMaskStickers -> {
                PnApi.reply(onComplete, ts, TLRPC.TL_messages_allStickers(), null)
                return true
            }
            is TLRPC.TL_messages_getStickerSet -> {
                val k = idOf(req.stickerset) ?: return false
                val answer = { p: JsonObject? ->
                    if (p == null) {
                        PnApi.reply(onComplete, ts, null, PnApi.error("STICKERSET_INVALID"))
                    } else {
                        val docs = stickerList(p, "stickers", p.get("emoji")?.asBoolean == true)
                        val r = TLRPC.TL_messages_stickerSet()
                        r.set = setOf(p, thumbIdOf(p))
                        r.packs = packsFor(docs)
                        docs.forEach { r.documents.add(it.first) }
                        PnApi.reply(onComplete, ts, r, null)
                    }
                }
                PnClient.requestWhenReady("sticker.pack", mapOf(k.first to k.second)) { res ->
                    val p = if (PnClient.ok(res)) res.getAsJsonObject("pack") else null
                    if (p != null || k.first != "short") {
                        answer(p)
                        return@requestWhenReady
                    }
                    // not one of ours: treat the name as a Telegram pack and import it into our network
                    importFrom(k.second) { pk -> answer(pk) }
                }
                return true
            }
            is TLRPC.TL_messages_installStickerSet -> {
                val k = idOf(req.stickerset) ?: return false
                PnClient.requestWhenReady("sticker.install", mapOf(k.first to k.second)) { res ->
                    if (PnClient.ok(res)) PnApi.reply(onComplete, ts, TLRPC.TL_messages_stickerSetInstallResultSuccess(), null)
                    else PnApi.reply(onComplete, ts, null, PnApi.error("STICKERSET_INVALID"))
                }
                return true
            }
            is TLRPC.TL_messages_uninstallStickerSet -> {
                val k = idOf(req.stickerset) ?: return false
                PnClient.requestWhenReady("sticker.install", mapOf(k.first to k.second, "off" to true)) { res ->
                    if (PnClient.ok(res)) ok(onComplete, ts)
                    else PnApi.reply(onComplete, ts, null, PnApi.error("STICKERSET_INVALID"))
                }
                return true
            }
            is TLRPC.TL_messages_reorderStickerSets -> {
                val ids = req.order.map { it as Long }
                PnClient.requestWhenReady("sticker.reorder", mapOf("packs" to ids)) { _ -> ok(onComplete, ts) }
                return true
            }
            is TLRPC.TL_messages_getRecentStickers -> {
                PnClient.requestWhenReady("sticker.recent", emptyMap()) { res ->
                    val r = TLRPC.TL_messages_recentStickers()
                    val docs = stickerList(res)
                    r.packs = packsFor(docs)
                    docs.forEach { r.stickers.add(it.first); r.dates.add((System.currentTimeMillis() / 1000).toInt()) }
                    r.hash = if (docs.isEmpty()) 0L else docs.fold(7L) { a, d -> a * 31 + d.first.id }
                    PnApi.reply(onComplete, ts, r, null)
                }
                return true
            }
            is TLRPC.TL_messages_saveRecentSticker -> {
                ok(onComplete, ts)
                return true
            }
            is TLRPC.TL_messages_getFavedStickers -> {
                PnClient.requestWhenReady("sticker.faved", emptyMap()) { res ->
                    val r = TLRPC.TL_messages_favedStickers()
                    val docs = stickerList(res)
                    r.packs = packsFor(docs)
                    docs.forEach { r.stickers.add(it.first) }
                    r.hash = if (docs.isEmpty()) 0L else docs.fold(11L) { a, d -> a * 31 + d.first.id }
                    PnApi.reply(onComplete, ts, r, null)
                }
                return true
            }
            is TLRPC.TL_messages_faveSticker -> {
                val d = (req.id as? TLRPC.TL_inputDocument) ?: return false
                val mid = PnMedia.mediaIdOf(d.id, d.access_hash)
                PnClient.requestWhenReady("sticker.fave_media", mapOf("media_id" to mid, "off" to req.unfave)) { _ -> ok(onComplete, ts) }
                return true
            }
            is TLRPC.TL_messages_getStickers -> {
                PnClient.requestWhenReady("sticker.by_emoji", mapOf("emoji" to (req.emoticon ?: ""))) { res ->
                    val r = TLRPC.TL_messages_stickers()
                    stickerList(res).forEach { r.stickers.add(it.first) }
                    r.hash = if (r.stickers.isEmpty()) 0L else r.stickers.fold(13L) { a, d -> a * 31 + d.id }
                    PnApi.reply(onComplete, ts, r, null)
                }
                return true
            }
            is TLRPC.TL_messages_getArchivedStickers -> {
                PnApi.reply(onComplete, ts, TLRPC.TL_messages_archivedStickers(), null)
                return true
            }
        }
        return false
    }
}
