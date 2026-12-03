package desu.inugram.helpers.privatenet

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.util.Base64
import com.google.gson.JsonObject
import org.telegram.messenger.ApplicationLoader
import org.telegram.tgnet.NativeByteBuffer
import org.telegram.tgnet.RequestDelegate
import org.telegram.tgnet.RequestDelegateTimestamp
import org.telegram.tgnet.TLObject
import org.telegram.tgnet.TLRPC
import org.telegram.tgnet.Vector
import org.telegram.tgnet.tl.TL_stars
import java.io.ByteArrayOutputStream
import java.io.File

/**
 * Telegram Stars on our own server: balance + history (Settings > My Stars), and a gift store whose catalog
 * is fetched live from the server (a gift added on the server shows up in the store without an app update).
 * Gift art is normalised to a small PNG and served to the stock UI as a Document stand-in.
 */
object PnStars {

    private const val DOC_BASE = 9_100_000_000_000L
    private const val PAGE = 20
    private const val FLAG_5 = 1 shl 5
    private const val FLAG_11 = 1 shl 11
    private const val FLAG_14 = 1 shl 14
    private const val FLAG_18 = 1 shl 18

    class Gift(val id: Long, val title: String, val emoji: String, val stars: Long, val total: Int, val sold: Int, val remains: Int, val ver: Long, val hasImage: Boolean)

    @Volatile
    private var catalog: List<Gift> = emptyList()

    private fun now() = (System.currentTimeMillis() / 1000).toInt()

    private fun peerUser(serverId: Long) = TLRPC.TL_peerUser().also { it.user_id = PnVirtualAccount.ID_BASE + serverId }

    private fun cacheFile(id: Long, ver: Long) =
        File(ApplicationLoader.applicationContext.cacheDir, "pn_gift_${id}_$ver.png")

    private fun parseGift(o: JsonObject): Gift = Gift(
        id = o.get("id").asLong,
        title = o.get("title")?.takeIf { !it.isJsonNull }?.asString ?: "",
        emoji = o.get("emoji")?.takeIf { !it.isJsonNull }?.asString ?: "",
        stars = o.get("stars").asLong,
        total = o.get("total")?.takeIf { !it.isJsonNull }?.asInt ?: 0,
        sold = o.get("sold")?.takeIf { !it.isJsonNull }?.asInt ?: 0,
        remains = o.get("remains")?.takeIf { !it.isJsonNull }?.asInt ?: -1,
        ver = o.get("ver")?.takeIf { !it.isJsonNull }?.asLong ?: 1L,
        hasImage = o.get("has_image")?.takeIf { !it.isJsonNull }?.asBoolean ?: false,
    )

    // ---------- gift art ----------

    private fun toPng(bmp: Bitmap): ByteArray {
        val side = 320
        val scale = minOf(side.toFloat() / bmp.width, side.toFloat() / bmp.height)
        val w = (bmp.width * scale).toInt().coerceAtLeast(1)
        val h = (bmp.height * scale).toInt().coerceAtLeast(1)
        val out = Bitmap.createBitmap(side, side, Bitmap.Config.ARGB_8888)
        val c = Canvas(out)
        c.drawBitmap(Bitmap.createScaledBitmap(bmp, w, h, true), ((side - w) / 2).toFloat(), ((side - h) / 2).toFloat(), null)
        val os = ByteArrayOutputStream()
        out.compress(Bitmap.CompressFormat.PNG, 100, os)
        return os.toByteArray()
    }

    fun renderEmoji(emoji: String): ByteArray {
        val side = 320
        val bmp = Bitmap.createBitmap(side, side, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        val p = Paint(Paint.ANTI_ALIAS_FLAG)
        p.textSize = 240f
        p.textAlign = Paint.Align.CENTER
        val fm = p.fontMetrics
        c.drawText(emoji.ifEmpty { "\uD83C\uDF81" }, side / 2f, side / 2f - (fm.ascent + fm.descent) / 2f, p)
        val os = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.PNG, 100, os)
        return os.toByteArray()
    }

    /** Make sure the PNG for this gift version is on disk, then call back (any thread). */
    private fun ensureArt(g: Gift, done: () -> Unit) {
        val f = cacheFile(g.id, g.ver)
        if (f.exists() && f.length() > 0) {
            done()
            return
        }
        val fallback = {
            try { f.writeBytes(renderEmoji(g.emoji)) } catch (_: Throwable) { }
            done()
        }
        if (!g.hasImage) {
            fallback()
            return
        }
        PnClient.requestWhenReady("stars.gift_image", mapOf("gift_id" to g.id)) { res ->
            try {
                val b64 = if (PnClient.ok(res)) res.get("data")?.asString ?: "" else ""
                val raw = if (b64.isEmpty()) null else Base64.decode(b64, Base64.NO_WRAP)
                val bmp = raw?.let { BitmapFactory.decodeByteArray(it, 0, it.size) }
                if (bmp == null) fallback() else {
                    f.writeBytes(toPng(bmp))
                    done()
                }
            } catch (_: Throwable) {
                fallback()
            }
        }
    }

    private fun sticker(g: Gift): TLRPC.Document {
        val d = TLRPC.TL_document()
        d.id = DOC_BASE + g.id
        d.access_hash = g.ver
        d.file_reference = ByteArray(0)
        d.date = now()
        d.mime_type = "image/png"
        d.size = cacheFile(g.id, g.ver).length()
        d.dc_id = 2
        val a = TLRPC.TL_documentAttributeImageSize()
        a.w = 320
        a.h = 320
        d.attributes.add(a)
        return d
    }

    /** Gift object from the JSON stored in a gift card message. Art is made at once (emoji) or fetched in the background. */
    fun giftFromJson(o: JsonObject): TL_stars.TL_starGift {
        val id = o.get("id")?.asLong ?: 0L
        val cat = catalog.firstOrNull { it.id == id }
        val g = Gift(
            id, o.get("title")?.takeIf { !it.isJsonNull }?.asString ?: (cat?.title ?: ""), o.get("emoji")?.takeIf { !it.isJsonNull }?.asString ?: "",
            o.get("stars")?.asLong ?: 0L, o.get("total")?.takeIf { !it.isJsonNull }?.asInt ?: 0, o.get("sold")?.takeIf { !it.isJsonNull }?.asInt ?: 0,
            -1, o.get("ver")?.takeIf { !it.isJsonNull }?.asLong ?: 1L, cat?.hasImage ?: false,
        )
        if (!cacheFile(g.id, g.ver).exists()) {
            try { cacheFile(g.id, g.ver).writeBytes(renderEmoji(g.emoji)) } catch (_: Throwable) { }
            if (g.hasImage) ensureArt(g) { }
        }
        return starGift(g)
    }

    /** The stock "gift" service message of a chat, from the gift card the server attached to the message. */
    fun giftAction(o: JsonObject, peerType: String, peerId: Long, m: PnStore.StoredMessage): TLRPC.TL_messageActionStarGift {
        val act = TLRPC.TL_messageActionStarGift()
        act.gift = giftFromJson(o)
        val stars = o.get("stars")?.asLong ?: 0L
        val note = o.get("note")?.takeIf { !it.isJsonNull }?.asString ?: ""
        val anon = o.get("anon")?.asBoolean == true
        act.name_hidden = anon
        if (note.isNotEmpty()) {
            act.message = TLRPC.TL_textWithEntities().also { it.text = note }
            act.flags = act.flags or 2
        }
        val converted = o.get("converted")?.asBoolean == true
        act.converted = converted
        act.saved = !(o.get("hidden")?.asBoolean ?: false)
        if (peerType == "user") {
            if (!m.mine && !converted) {
                act.convert_stars = stars * 85 / 100
                act.flags = act.flags or 16
            }
            act.from_id = peerUser(m.fromId)
            act.flags = act.flags or 2048
            act.to_id = peerUser(m.toId)
            act.flags = act.flags or 262144
            val inbox = o.get("inbox_id")?.takeIf { !it.isJsonNull }?.asInt ?: 0
            if (inbox > 0) {
                act.gift_msg_id = inbox
                act.flags = act.flags or 32768
            }
        } else {
            act.saved_id = o.get("inbox_id")?.takeIf { !it.isJsonNull }?.asLong ?: 0L
            act.peer = TLRPC.TL_peerChannel().also { it.channel_id = PnBridge.channelChatId(peerId) }
            act.flags = act.flags or 4096
            if (!anon && m.fromId != 0L) {
                act.from_id = peerUser(m.fromId)
                act.flags = act.flags or 2048
            }
        }
        return act
    }

    private fun starGift(g: Gift): TL_stars.TL_starGift {
        val s = TL_stars.TL_starGift()
        s.id = g.id
        s.sticker = sticker(g)
        s.stars = g.stars
        s.convert_stars = 0
        s.title = g.title
        s.flags = s.flags or FLAG_5
        if (g.total > 0) {
            s.limited = true
            s.availability_total = g.total
            s.availability_remains = g.remains.coerceAtLeast(0)
            if (g.remains <= 0) {
                s.sold_out = true
                s.first_sale_date = now()
                s.last_sale_date = now()
            }
        }
        return s
    }

    /** A gift object for history rows, even if the gift was later removed from the catalog. */
    private fun giftForHistory(refId: Long, title: String, stars: Long): TL_stars.TL_starGift {
        val g = catalog.firstOrNull { it.id == refId } ?: Gift(refId, title, "", stars, 0, 0, -1, 1L, false)
        if (!cacheFile(g.id, g.ver).exists()) try { cacheFile(g.id, g.ver).writeBytes(renderEmoji(g.emoji)) } catch (_: Throwable) { }
        return starGift(g)
    }

    private fun loadCatalog(cb: (List<Gift>?) -> Unit) {
        PnClient.requestWhenReady("stars.gifts") { res ->
            if (!PnClient.ok(res)) {
                cb(null)
                return@requestWhenReady
            }
            val list = ArrayList<Gift>()
            res.getAsJsonArray("gifts")?.forEach { list.add(parseGift(it.asJsonObject)) }
            catalog = list
            if (list.isEmpty()) {
                cb(list)
                return@requestWhenReady
            }
            val left = java.util.concurrent.atomic.AtomicInteger(list.size)
            for (g in list) ensureArt(g) { if (left.decrementAndGet() == 0) cb(list) }
        }
    }

    // ---------- users ----------

    private fun usersOf(res: JsonObject): ArrayList<TLRPC.User> {
        val out = ArrayList<TLRPC.User>()
        res.getAsJsonArray("users")?.forEach {
            val u = PnClient.parseUser(it.asJsonObject) ?: return@forEach
            PnStore.saveUser(u)
            out.add(PnBridge.makeUser(u.id, u.name.ifEmpty { u.number }, u.username, ""))
        }
        return out
    }

    // ---------- status + history ----------

    private fun transaction(o: JsonObject): TL_stars.TL_starsTransaction {
        val t = TL_stars.TL_starsTransaction()
        val amount = o.get("amount").asLong
        val kind = o.get("kind")?.takeIf { !it.isJsonNull }?.asString ?: "credit"
        val note = o.get("note")?.takeIf { !it.isJsonNull }?.asString ?: ""
        val peer = o.get("peer")?.takeIf { !it.isJsonNull }?.asLong ?: 0L
        t.id = o.get("id").asLong.toString()
        t.amount = TL_stars.StarsAmount.ofStars(amount)
        t.date = ((o.get("ts")?.asLong ?: 0L) / 1000).toInt()
        val tp = TL_stars.TL_starsTransactionPeer()
        tp.peer = peerUser(if (peer == 0L) PnStockLogin.SERVICE_ID else peer)
        t.peer = tp
        if (kind == "gift_out") {
            val ref = o.get("ref")?.takeIf { !it.isJsonNull }?.asString?.toLongOrNull() ?: 0L
            t.stargift = giftForHistory(ref, note.removePrefix("Gift: "), -amount)
            t.flags = t.flags or FLAG_14
        } else {
            t.title = note.ifEmpty { if (amount >= 0) "Stars" else "Stars" }
            t.flags = t.flags or 1
        }
        return t
    }

    private fun statusFrom(res: JsonObject, withHistory: Boolean, dir: Boolean?): TL_stars.TL_payments_starsStatus {
        val st = TL_stars.TL_payments_starsStatus()
        st.balance = TL_stars.StarsAmount.ofStars(res.get("balance")?.asLong ?: 0L)
        val rows = res.getAsJsonArray("transactions")
        var last = 0L
        var n = 0
        // gift rows need their art on disk before the UI looks for it
        rows?.forEach {
            val o = it.asJsonObject
            if (withHistory) {
                st.history.add(transaction(o))
                n++
                last = o.get("id").asLong
            }
        }
        if (withHistory) {
            st.flags = st.flags or 8
            if (n >= PAGE) {
                st.flags = st.flags or 1
                st.next_offset = last.toString()
            }
        }
        st.users.addAll(usersOf(res))
        val sys = PnBridge.makeUser(PnStockLogin.SERVICE_ID, "Support", null, "")
        if (st.users.none { it.id == sys.id }) st.users.add(sys)
        return st
    }

    /** Gift art for history rows must be on disk before the UI asks for it. */
    private fun prepareHistory(res: JsonObject, cb: () -> Unit) {
        val refs = ArrayList<Long>()
        res.getAsJsonArray("transactions")?.forEach {
            val o = it.asJsonObject
            if (o.get("kind")?.takeIf { k -> !k.isJsonNull }?.asString == "gift_out") o.get("ref")?.takeIf { r -> !r.isJsonNull }?.asString?.toLongOrNull()?.let { r -> refs.add(r) }
        }
        if (refs.isEmpty()) { cb(); return }
        if (catalog.isEmpty()) { loadCatalog { cb() }; return }
        val need = catalog.filter { refs.contains(it.id) }
        if (need.isEmpty()) { cb(); return }
        val left = java.util.concurrent.atomic.AtomicInteger(need.size)
        for (g in need) ensureArt(g) { if (left.decrementAndGet() == 0) cb() }
    }

    private fun history(offset: String?, inbound: Boolean, outbound: Boolean, cb: (JsonObject) -> Unit) {
        val p = mutableMapOf<String, Any?>("limit" to PAGE)
        val before = offset?.toLongOrNull() ?: 0L
        if (before > 0) p["before"] = before
        if (inbound) p["dir"] = "in" else if (outbound) p["dir"] = "out"
        PnClient.requestWhenReady("stars.history", p, cb)
    }

    private fun starsError(code: String): String = when (code) {
        "insufficient_stars" -> "BALANCE_TOO_LOW"
        "gift_sold_out" -> "STARGIFT_USAGE_LIMITED"
        "gift_not_found" -> "STARGIFT_INVALID"
        "user_not_found" -> "PEER_ID_INVALID"
        else -> PnApi.tgError(code)
    }

    /** Called from the user-full handler: fills the gift counter so the profile shows the Gifts tab. */
    @JvmStatic
    fun withGifts(serverId: Long, full: TLRPC.UserFull, done: () -> Unit) {
        PnClient.requestWhenReady("stars.user_gifts", mapOf("user" to serverId, "limit" to 1)) { res ->
            try {
                if (PnClient.ok(res)) {
                    val n = res.get("count")?.asInt ?: 0
                    if (n > 0) {
                        full.stargifts_count = n
                        full.flags2 = full.flags2 or FLAG_18
                    }
                }
            } catch (_: Throwable) {
            }
            done()
        }
    }

    /** Server push: balance changed (owner credit, gift sent). Refresh the stock controller. */
    @JvmStatic
    fun onChanged(slot: Int) {
        try {
            val c = org.telegram.ui.Stars.StarsController.getInstance(slot)
            c.invalidateBalance()
            c.invalidateTransactions(true)
        } catch (_: Throwable) {
        }
    }

    @JvmStatic
    fun onGiftReceived(slot: Int, userId: Long) {
        try {
            val c = org.telegram.ui.Stars.StarsController.getInstance(slot)
            c.invalidateProfileGifts(PnVirtualAccount.ID_BASE + userId)
        } catch (_: Throwable) {
        }
        // a received gift changes the profile (gift count, gifts tab): drop the cached snapshot and refresh an open profile now
        try { PnCache.userChanged(userId) } catch (_: Throwable) {}
    }

    @JvmStatic
    fun handle(req: TLObject, onComplete: RequestDelegate?, ts: RequestDelegateTimestamp?): Boolean {
        when (req) {
            is TL_stars.TL_payments_getStarsStatus -> {
                if (req.ton) {
                    val st = TL_stars.TL_payments_starsStatus()
                    st.balance = TL_stars.StarsAmount.ofStars(0)
                    PnApi.reply(onComplete, ts, st, null)
                    return true
                }
                history(null, false, false) { res ->
                    if (PnClient.ok(res)) prepareHistory(res) { PnApi.reply(onComplete, ts, statusFrom(res, true, null), null) }
                    else PnApi.reply(onComplete, ts, null, PnApi.error(starsError(PnClient.errorCode(res))))
                }
                return true
            }
            is TL_stars.TL_payments_getStarsTransactions -> {
                if (req.ton) {
                    PnApi.reply(onComplete, ts, TL_stars.TL_payments_starsStatus().also { it.balance = TL_stars.StarsAmount.ofStars(0) }, null)
                    return true
                }
                history(req.offset, req.inbound, req.outbound) { res ->
                    if (PnClient.ok(res)) prepareHistory(res) { PnApi.reply(onComplete, ts, statusFrom(res, true, null), null) }
                    else PnApi.reply(onComplete, ts, null, PnApi.error(starsError(PnClient.errorCode(res))))
                }
                return true
            }
            is TL_stars.TL_payments_getStarsTopupOptions -> {
                PnApi.reply(onComplete, ts, Vector<TL_stars.TL_starsTopupOption>(TL_stars.TL_starsTopupOption::TLdeserialize), null)
                return true
            }
            is TL_stars.TL_getStarsSubscriptions -> {
                val st = TL_stars.TL_payments_starsStatus()
                st.balance = TL_stars.StarsAmount.ofStars(0)
                PnApi.reply(onComplete, ts, st, null)
                return true
            }
            is TL_stars.getStarGifts -> {
                loadCatalog { list ->
                    if (list == null) {
                        PnApi.reply(onComplete, ts, null, PnApi.error("STARGIFT_INVALID"))
                        return@loadCatalog
                    }
                    val r = TL_stars.TL_starGifts()
                    var h = 17
                    for (g in list) {
                        r.gifts.add(starGift(g))
                        h = h * 31 + (g.id.toInt() * 7 + g.ver.toInt() * 13 + g.stars.toInt() + g.remains)
                    }
                    r.hash = h and 0x7fffffff
                    PnApi.reply(onComplete, ts, r, null)
                }
                return true
            }
            is TLRPC.TL_payments_getPaymentForm -> {
                val inv = req.invoice as? TLRPC.TL_inputInvoiceStarGift ?: return false
                val g = catalog.firstOrNull { it.id == inv.gift_id }
                if (g == null) {
                    loadCatalog { _ ->
                        val g2 = catalog.firstOrNull { it.id == inv.gift_id }
                        if (g2 == null) PnApi.reply(onComplete, ts, null, PnApi.error("STARGIFT_INVALID"))
                        else PnApi.reply(onComplete, ts, giftForm(g2), null)
                    }
                } else {
                    PnApi.reply(onComplete, ts, giftForm(g), null)
                }
                return true
            }
            is TL_stars.TL_payments_sendStarsForm -> {
                val inv = req.invoice as? TLRPC.TL_inputInvoiceStarGift ?: return false
                val peer = PnApi.resolve(inv.peer)
                if (peer == null || (peer.type != "user" && peer.type != "channel")) {
                    PnApi.reply(onComplete, ts, null, PnApi.error("PEER_ID_INVALID"))
                    return true
                }
                val p = mutableMapOf<String, Any?>("gift_id" to inv.gift_id, "anonymous" to inv.hide_name)
                if (peer.type == "channel") p["channel"] = peer.id else p["to"] = peer.id
                if (inv.message != null && !inv.message.text.isNullOrEmpty()) p["text"] = inv.message.text
                PnClient.requestWhenReady("stars.send_gift", p) { res ->
                    if (PnClient.ok(res)) {
                        val r = TLRPC.TL_payments_paymentResult()
                        val upd = PnApi.emptyUpdates()
                        // the sent gift card must appear in the sender's own chat at once
                        try {
                            val mj = res.getAsJsonObject("message")
                            if (mj != null) {
                                val gm = PnClient.parseMessage(mj)
                                gm.from?.let { u -> PnStore.saveUser(u) }
                                PnStore.saveMessage(gm)
                                val stored = PnStore.getMessage(peer.type, peer.id, gm.id)
                                if (stored != null) {
                                    val me = PnClient.me
                                    if (me != null) upd.users.add(PnBridge.makeUser(me.id, me.name.ifEmpty { me.number }, me.username, me.number))
                                    if (peer.type == "channel") upd.chats.add(PnBridge.makeChannel(peer.id, PnStore.channelTitle(peer.id), PnStore.channelUsername(peer.id)))
                                    else upd.users.add(PnBridge.makeUser(peer.id, PnStore.userTitle(peer.id), PnStore.userUsername(peer.id), ""))
                                    val tm = PnBridge.makeMessage(stored, peer.type, peer.id, false)
                                    val pts = org.telegram.messenger.MessagesStorage.getInstance(PnVirtualAccount.virtualSlot()).lastPtsValue
                                    if (peer.type == "channel") {
                                        val u = org.telegram.tgnet.tl.TL_update.TL_updateNewChannelMessage()
                                        u.message = tm; u.pts = pts + 1; u.pts_count = 1
                                        upd.updates.add(u)
                                    } else {
                                        val u = org.telegram.tgnet.tl.TL_update.TL_updateNewMessage()
                                        u.message = tm; u.pts = pts + 1; u.pts_count = 1
                                        upd.updates.add(u)
                                    }
                                }
                            }
                        } catch (_: Throwable) {
                        }
                        if (peer.type == "user") try { PnCache.userChanged(peer.id) } catch (_: Throwable) {}
                        r.updates = upd
                        PnApi.reply(onComplete, ts, r, null)
                    } else {
                        PnApi.reply(onComplete, ts, null, PnApi.error(starsError(PnClient.errorCode(res))))
                    }
                }
                return true
            }
            is TL_stars.getSavedStarGifts -> {
                val peer = PnApi.resolve(req.peer)
                if (peer == null || (peer.type != "user" && peer.type != "channel")) {
                    PnApi.reply(onComplete, ts, TL_stars.TL_payments_savedStarGifts(), null)
                    return true
                }
                val isChan = peer.type == "channel"
                val p = mutableMapOf<String, Any?>("limit" to PAGE)
                if (isChan) p["channel"] = peer.id else { p["user"] = peer.id; p["sort"] = if (req.sort_by_value) "value" else "date" }
                val before = req.offset?.toLongOrNull() ?: 0L
                if (before > 0) p["before"] = before
                PnClient.requestWhenReady(if (isChan) "stars.channel_gifts" else "stars.user_gifts_sorted", p) { res ->
                    if (!PnClient.ok(res)) {
                        PnApi.reply(onComplete, ts, null, PnApi.error(starsError(PnClient.errorCode(res))))
                        return@requestWhenReady
                    }
                    val rows = res.getAsJsonArray("gifts")?.map { it.asJsonObject } ?: emptyList()
                    val cat = catalog
                    // art for every gift shown, then build the reply
                    val needed = rows.mapNotNull { o ->
                        val gid = o.get("gift_id").asLong
                        val ver = o.get("ver")?.asLong ?: 1L
                        Gift(gid, o.get("title")?.asString ?: "", o.get("emoji")?.asString ?: "", o.get("stars").asLong, 0, 0, -1, ver, cat.firstOrNull { it.id == gid }?.hasImage ?: false)
                    }.distinctBy { it.id to it.ver }
                    val left = java.util.concurrent.atomic.AtomicInteger(needed.size)
                    val build = {
                        val r = TL_stars.TL_payments_savedStarGifts()
                        r.count = res.get("count")?.asInt ?: rows.size
                        for (o in rows) {
                            val sg = TL_stars.TL_savedStarGift()
                            val gid = o.get("gift_id").asLong
                            val live = cat.firstOrNull { it.id == gid }
                            val base = live ?: needed.first { it.id == gid }
                            sg.gift = starGift(Gift(base.id, o.get("title")?.asString ?: base.title, o.get("emoji")?.asString ?: "", o.get("stars").asLong, base.total, base.sold, base.remains, o.get("ver")?.asLong ?: base.ver, base.hasImage))
                            sg.date = ((o.get("ts")?.asLong ?: 0L) / 1000).toInt()
                            val from = o.get("from")?.takeIf { !it.isJsonNull }?.asLong ?: 0L
                            if (from != 0L) {
                                sg.from_id = peerUser(from)
                                sg.flags = sg.flags or 2
                            }
                            sg.name_hidden = o.get("anonymous")?.asBoolean ?: false
                            val text = o.get("text")?.takeIf { !it.isJsonNull }?.asString ?: ""
                            if (text.isNotEmpty()) {
                                sg.message = TLRPC.TL_textWithEntities().also { it.text = text }
                                sg.flags = sg.flags or 4
                            }
                            sg.saved_id = o.get("id").asLong
                            sg.flags = sg.flags or FLAG_11
                            sg.unsaved = o.get("hidden")?.asBoolean ?: false
                            if (!isChan) {
                                sg.msg_id = o.get("id").asInt
                                sg.flags = sg.flags or 8
                                val cs = o.get("convert_stars")?.takeIf { !it.isJsonNull }?.asLong ?: 0L
                                if (cs > 0) { sg.convert_stars = cs; sg.flags = sg.flags or 16 }
                                if (o.get("pinned")?.asBoolean == true) { sg.pinned_to_top = true; sg.flags = sg.flags or 4096 }
                            } else sg.convert_stars = 0
                            r.gifts.add(sg)
                        }
                        if (rows.size >= PAGE) {
                            r.flags = r.flags or 1
                            r.next_offset = rows.last().get("id").asLong.toString()
                        }
                        r.users.addAll(usersOf(res))
                        PnApi.reply(onComplete, ts, r, null)
                    }
                    if (needed.isEmpty()) {
                        build()
                    } else {
                        for (g in needed) ensureArt(g) { if (left.decrementAndGet() == 0) build() }
                    }
                }
                return true
            }
            is TL_stars.saveStarGift -> {
                val inbox = (req.stargift as? TL_stars.TL_inputSavedStarGiftUser)?.msg_id?.toLong() ?: 0L
                if (inbox <= 0) { PnApi.reply(onComplete, ts, null, PnApi.error("STARGIFT_INVALID")); return true }
                PnClient.requestWhenReady("stars.gift_hide", mapOf("inbox_id" to inbox, "hidden" to req.unsave)) { res ->
                    if (PnClient.ok(res)) PnApi.reply(onComplete, ts, TLRPC.TL_boolTrue(), null)
                    else PnApi.reply(onComplete, ts, null, PnApi.error(starsError(PnClient.errorCode(res))))
                }
                return true
            }
            is TL_stars.convertStarGift -> {
                val inbox = (req.stargift as? TL_stars.TL_inputSavedStarGiftUser)?.msg_id?.toLong() ?: 0L
                if (inbox <= 0) { PnApi.reply(onComplete, ts, null, PnApi.error("STARGIFT_INVALID")); return true }
                PnClient.requestWhenReady("stars.gift_convert", mapOf("inbox_id" to inbox)) { res ->
                    if (PnClient.ok(res)) PnApi.reply(onComplete, ts, TLRPC.TL_boolTrue(), null)
                    else PnApi.reply(onComplete, ts, null, PnApi.error(if (PnClient.errorCode(res) == "already_converted") "STARGIFT_CONVERT_TOO_OLD" else starsError(PnClient.errorCode(res))))
                }
                return true
            }
            is TL_stars.toggleStarGiftsPinnedToTop -> {
                val ids = req.stargift.mapNotNull { (it as? TL_stars.TL_inputSavedStarGiftUser)?.msg_id?.toLong() }
                PnClient.requestWhenReady("stars.gift_pin_set", mapOf("inbox_ids" to ids)) { res ->
                    if (PnClient.ok(res)) PnApi.reply(onComplete, ts, TLRPC.TL_boolTrue(), null)
                    else PnApi.reply(onComplete, ts, null, PnApi.error(starsError(PnClient.errorCode(res))))
                }
                return true
            }
            is TLRPC.TL_upload_getFile -> {
                val loc = req.location as? TLRPC.TL_inputDocumentFileLocation ?: return false
                if (loc.id < DOC_BASE || loc.id >= DOC_BASE + 1_000_000_000L) return false
                val f = cacheFile(loc.id - DOC_BASE, loc.access_hash)
                if (!f.exists()) {
                    PnApi.reply(onComplete, ts, null, PnApi.error("LOCATION_INVALID"))
                    return true
                }
                val data = f.readBytes()
                val from = req.offset.toInt().coerceAtMost(data.size)
                val to = (from + req.limit).coerceAtMost(data.size)
                val r = TLRPC.TL_upload_file()
                r.type = TLRPC.TL_storage_filePng()
                r.mtime = 0
                val nb = NativeByteBuffer(to - from)
                nb.writeBytes(data, from, to - from)
                nb.position(0)
                r.bytes = nb
                PnApi.reply(onComplete, ts, r, null)
                return true
            }
        }
        return false
    }

    private fun giftForm(g: Gift): TLRPC.TL_payments_paymentFormStarGift {
        val f = TLRPC.TL_payments_paymentFormStarGift()
        f.form_id = g.id
        val inv = TLRPC.TL_invoice()
        inv.currency = "XTR"
        val price = TLRPC.TL_labeledPrice()
        price.label = g.title
        price.amount = g.stars
        inv.prices.add(price)
        f.invoice = inv
        return f
    }
}
