package desu.inugram.helpers.privatenet

import org.telegram.messenger.FileLoader
import org.telegram.messenger.UserConfig
import org.telegram.tgnet.ConnectionsManager
import org.telegram.tgnet.RequestDelegate
import org.telegram.tgnet.RequestDelegateTimestamp
import org.telegram.tgnet.TLObject
import org.telegram.tgnet.TLRPC

/**
 * Stock reaction catalogue for private-network chats. The stock popup bar, animations and default
 * order come from Telegram's own catalogue (animated stickers per reaction). The virtual account has no
 * Telegram connection, so these three requests are forwarded to the first real signed-in account and its
 * answer is returned unchanged. The animation files are then fetched by the real account into the shared
 * file cache, which the virtual account reads without any network.
 */
object PnReactions {

    private fun realAccount(): Int {
        for (i in 0 until UserConfig.MAX_ACCOUNT_COUNT) {
            try {
                if (!PnVirtualAccount.isVirtual(i) && UserConfig.getInstance(i).isClientActivated) return i
            } catch (_: Throwable) {
            }
        }
        return -1
    }

    private fun warm(real: Int, list: List<TLRPC.TL_availableReaction>) {
        try {
            val fl = FileLoader.getInstance(real)
            for (r in list) {
                for (d in listOf(r.static_icon, r.appear_animation, r.select_animation, r.activate_animation, r.effect_animation, r.around_animation, r.center_icon)) {
                    if (d != null && d.id < RX_BASE) fl.loadFile(d, r, FileLoader.PRIORITY_LOW, 0)
                }
            }
        } catch (_: Throwable) {
        }
    }

    /** The user's reaction set, in this order. Everything else from the stock catalogue is hidden. */
    val WANTED = listOf(
        "\u2764\uFE0F",
        "\u2764\uFE0F\u200D\uD83D\uDD25",
        "\uD83D\uDC4D",
        "\uD83D\uDD25",
        "\uD83D\uDE0E",
        "\uD83D\uDE01",
        "\uD83E\uDD23",
        "\uD83D\uDC4F",
        "\uD83E\uDD1D",
        "\uD83D\uDE2E",
        "\uD83D\uDE31",
        "\uD83E\uDD14",
        "\uD83D\uDE22",
        "\uD83D\uDE14",
        "\uD83D\uDC94",
        "\uD83D\uDE21",
        "\uD83E\uDD2C",
    )

    /** Reactions on messages are shown only when the picker's catalogue has them; otherwise stock draws an empty slot. */
    fun visible(e: String): Boolean = !blocked(e) && (resolved.isEmpty() || resolved.any { key(it) == key(e) })

    private fun key(s: String) = s.replace("\uFE0F", "")

    /** Emoji the user removed from the reaction set (base code points; skin tones and gender variants match too). */
    private val BLOCKED_CP = setOf(
        0x1F34C, 0x1F37E, 0x1F48B, 0x1F4A9, 0x1F921, 0x1F47B, 0x1F54A, 0x1F595, 0x1F384, 0x2603, 0x26C4,
        0x1F485, 0x1F5FF, 0x1F47E, 0x1F937, 0x1F383, 0x1F984, 0x1F608,
    )

    private fun blocked(s: String?): Boolean {
        if (s.isNullOrEmpty()) return false
        val cp = s.codePointAt(0)
        return cp in BLOCKED_CP
    }

    /** More built-in reactions (drawn on the phone) so the picker is a full grid even with no Telegram account. */
    private val EXTRA = listOf(
        "\uD83D\uDE02", "\uD83D\uDE0D", "\uD83E\uDD70", "\uD83D\uDE18", "\uD83D\uDE0A", "\uD83D\uDE09", "\uD83D\uDE0B", "\uD83D\uDE0C",
        "\uD83E\uDD29", "\uD83E\uDD73", "\uD83D\uDE0F", "\uD83D\uDE12", "\uD83D\uDE44", "\uD83D\uDE2D", "\uD83D\uDE24", "\uD83D\uDE33",
        "\uD83E\uDD2F", "\uD83D\uDE28", "\uD83D\uDE2C", "\uD83E\uDD7A", "\uD83D\uDE34", "\uD83E\uDD2E", "\uD83E\uDD2D", "\uD83E\uDD73",
        "\uD83D\uDC4E", "\uD83D\uDC4C", "\u270C\uFE0F", "\uD83D\uDE4F", "\uD83D\uDCAA", "\uD83D\uDC4B", "\uD83E\uDD1E", "\uD83D\uDE4C",
        "\uD83D\uDC40", "\uD83D\uDCAF", "\uD83C\uDF89", "\uD83C\uDF81", "\u2B50", "\u26A1", "\uD83C\uDF39", "\uD83C\uDF4C",
        "\uD83C\uDF53", "\uD83C\uDF7E", "\uD83D\uDC8B", "\uD83D\uDCA9", "\uD83E\uDD21", "\uD83D\uDC7B", "\uD83D\uDE08", "\uD83D\uDC80",
    ).distinct()

    private val ALL: List<String> by lazy { (WANTED + EXTRA.filter { e -> !blocked(e) && WANTED.none { key(it) == key(e) } }) }

    /** Stock entries for the wanted emoji; any the stock catalogue lacks are built from the stock animated emoji sticker. */
    private fun restrict(real: Int, stock: List<TLRPC.TL_availableReaction>): List<TLRPC.TL_availableReaction> {
        val out = ArrayList<TLRPC.TL_availableReaction>()
        val seen = HashSet<String>()
        for (w in WANTED) {
            val hit = stock.firstOrNull { key(it.reaction ?: "") == key(w) }
            if (hit != null) { out.add(hit); seen.add(key(w)); continue }
            out.add(localReaction(rxIndex(w)))
            seen.add(key(w))
        }
        // then every other free stock reaction, so the picker is a full grid
        for (r in stock) {
            val k = key(r.reaction ?: "")
            if (k.isEmpty() || r.premium || blocked(k) || !seen.add(k)) continue
            out.add(r)
        }
        return out
    }

    private fun localReaction(i: Int): TLRPC.TL_availableReaction {
        val doc = rxDoc(i)
        val r = TLRPC.TL_availableReaction()
        r.reaction = key(ALL[i])
        r.title = ALL[i]
        r.static_icon = doc
        r.appear_animation = doc
        r.select_animation = doc
        r.activate_animation = doc
        r.effect_animation = doc
        r.around_animation = doc
        r.center_icon = doc
        return r
    }

    @Volatile private var resolved: List<String> = emptyList()

    private var retries = 0

    /** The real account may not be connected yet when the virtual one starts: ask again a few times. */
    private fun retryLater(slot: Int) {
        if (retries >= 4) return
        retries++
        org.telegram.messenger.AndroidUtilities.runOnUIThread({
            try {
                org.telegram.messenger.MediaDataController.getInstance(slot).loadReactions(false, 0)
            } catch (_: Throwable) {
            }
        }, 15000L)
    }

    // ---- built-in fallback: no Telegram account needed. Each reaction is the emoji drawn on the phone, served as a local image document. ----

    private const val STATIC_ONLY = true

    private const val RX_BASE = 9_200_000_000_000L

    private fun rxIndex(w: String) = ALL.indexOfFirst { key(it) == key(w) }

    private fun rxFile(i: Int) = java.io.File(org.telegram.messenger.ApplicationLoader.applicationContext.cacheDir, "pn_rx_$i.png")

    private fun rxDoc(i: Int): TLRPC.Document {
        val f = rxFile(i)
        if (!f.exists() || f.length() == 0L) try { f.writeBytes(PnStars.renderEmoji(ALL[i])) } catch (_: Throwable) {}
        val d = TLRPC.TL_document()
        d.id = RX_BASE + i
        d.access_hash = 1L
        d.file_reference = ByteArray(0)
        d.date = (System.currentTimeMillis() / 1000).toInt()
        d.mime_type = "image/png"
        d.size = f.length()
        d.dc_id = 2
        d.attributes.add(TLRPC.TL_documentAttributeImageSize().also { it.w = 320; it.h = 320 })
        return d
    }

    private fun fallbackCatalog(): TLRPC.TL_messages_availableReactions {
        val o = TLRPC.TL_messages_availableReactions()
        o.hash = 0
        for (i in ALL.indices) o.reactions.add(localReaction(i))
        resolved = o.reactions.mapNotNull { it.reaction }
        return o
    }

    private fun topOrRecent(onComplete: RequestDelegate?, ts: RequestDelegateTimestamp?) {
        val o = TLRPC.TL_messages_reactions()
        o.hash = 0L
        for (w in resolved.ifEmpty { ALL.map { key(it) } }) o.reactions.add(TLRPC.TL_reactionEmoji().also { x -> x.emoticon = w })
        PnApi.reply(onComplete, ts, o, null)
    }

    /** The built-in reaction images are read by the stock file loader through upload.getFile. */
    private fun serveFile(req: TLRPC.TL_upload_getFile, onComplete: RequestDelegate?, ts: RequestDelegateTimestamp?): Boolean {
        val loc = req.location as? TLRPC.TL_inputDocumentFileLocation ?: return false
        if (loc.id < RX_BASE || loc.id >= RX_BASE + 1000) return false
        val i = (loc.id - RX_BASE).toInt()
        if (i !in ALL.indices) return false
        val f = rxFile(i)
        if (!f.exists()) try { f.writeBytes(PnStars.renderEmoji(ALL[i])) } catch (_: Throwable) {}
        val data = f.readBytes()
        val from = req.offset.toInt().coerceAtMost(data.size)
        val to = (from + req.limit).coerceAtMost(data.size)
        val r = TLRPC.TL_upload_file()
        r.type = TLRPC.TL_storage_filePng()
        r.mtime = 0
        val nb = org.telegram.tgnet.NativeByteBuffer(to - from)
        nb.writeBytes(data, from, to - from)
        nb.position(0)
        r.bytes = nb
        PnApi.reply(onComplete, ts, r, null)
        return true
    }

    fun handle(req: TLObject, onComplete: RequestDelegate?, ts: RequestDelegateTimestamp?): Boolean {
        if (req is TLRPC.TL_upload_getFile) return serveFile(req, onComplete, ts)
        val isList = req is TLRPC.TL_messages_getAvailableReactions
        val isTop = req is TLRPC.TL_messages_getTopReactions
        val isRecent = req is TLRPC.TL_messages_getRecentReactions
        if (!isList && !isTop && !isRecent) return false
        val slot = PnVirtualAccount.virtualSlot()
        // Static emoji only: the stock animated stickers need files from a real Telegram account and drew blank slots when absent.
        val real = if (STATIC_ONLY) -1 else realAccount()
        if (real < 0) {
            // no Telegram account on this phone: answer from the built-in catalogue
            if (isList) PnApi.reply(onComplete, ts, fallbackCatalog(), null) else topOrRecent(onComplete, ts)
            return true
        }
        if (isTop || isRecent) {
            val o = TLRPC.TL_messages_reactions()
            o.hash = 0L
            for (w in resolved.ifEmpty { ALL.map { key(it) } }) o.reactions.add(TLRPC.TL_reactionEmoji().also { x -> x.emoticon = w })
            PnApi.reply(onComplete, ts, o, null)
            return true
        }
        // Ask the real account for the full answer, never "not modified".
        when (req) {
            is TLRPC.TL_messages_getAvailableReactions -> req.hash = 0
            is TLRPC.TL_messages_getTopReactions -> req.hash = 0L
            is TLRPC.TL_messages_getRecentReactions -> req.hash = 0L
        }
        ConnectionsManager.getInstance(real).sendRequest(req, RequestDelegate { res, err ->
            if (res != null && err == null) {
                if (res is TLRPC.TL_messages_availableReactions) {
                    // Drop its hash: a stale hash on the virtual account must never answer "not modified" with no data.
                    res.hash = 0
                    val mine = restrict(real, res.reactions)
                    res.reactions.clear()
                    res.reactions.addAll(mine)
                    resolved = mine.mapNotNull { it.reaction }
                    warm(real, res.reactions)
                }
                PnApi.reply(onComplete, ts, res, null)
            } else if (isList) {
                PnApi.reply(onComplete, ts, fallbackCatalog(), null)
            } else if (!PnApi4.handle(req, onComplete, ts)) {
                PnApi.reply(onComplete, ts, null, err ?: PnApi.error("REACTIONS_UNAVAILABLE"))
            }
        })
        return true
    }
}
