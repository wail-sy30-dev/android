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
                    if (d != null) fl.loadFile(d, r, FileLoader.PRIORITY_LOW, 0)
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

    private fun key(s: String) = s.replace("\uFE0F", "")

    /** Stock entries for the wanted emoji; any the stock catalogue lacks are built from the stock animated emoji sticker. */
    private fun restrict(real: Int, stock: List<TLRPC.TL_availableReaction>): List<TLRPC.TL_availableReaction> {
        val out = ArrayList<TLRPC.TL_availableReaction>()
        for (w in WANTED) {
            val hit = stock.firstOrNull { key(it.reaction ?: "") == key(w) }
            if (hit != null) { out.add(hit); continue }
            val doc = try { org.telegram.messenger.MediaDataController.getInstance(real).getEmojiAnimatedSticker(w) } catch (_: Throwable) { null } ?: continue
            val r = TLRPC.TL_availableReaction()
            r.reaction = key(w)
            r.title = w
            r.static_icon = doc
            r.appear_animation = doc
            r.select_animation = doc
            r.activate_animation = doc
            r.effect_animation = doc
            r.around_animation = doc
            r.center_icon = doc
            out.add(r)
        }
        return out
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

    fun handle(req: TLObject, onComplete: RequestDelegate?, ts: RequestDelegateTimestamp?): Boolean {
        val isList = req is TLRPC.TL_messages_getAvailableReactions
        val isTop = req is TLRPC.TL_messages_getTopReactions
        val isRecent = req is TLRPC.TL_messages_getRecentReactions
        if (!isList && !isTop && !isRecent) return false
        val slot = PnVirtualAccount.virtualSlot()
        val real = realAccount()
        if (real < 0) return if (isList) { retryLater(slot); PnApi.reply(onComplete, ts, null, PnApi.error("REACTIONS_UNAVAILABLE")); true } else false
        if (isTop || isRecent) {
            val o = TLRPC.TL_messages_reactions()
            o.hash = 0L
            for (w in resolved.ifEmpty { WANTED.map { key(it) } }) o.reactions.add(TLRPC.TL_reactionEmoji().also { x -> x.emoticon = w })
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
                retryLater(slot)
                PnApi.reply(onComplete, ts, null, err ?: PnApi.error("REACTIONS_UNAVAILABLE"))
            } else if (!PnApi4.handle(req, onComplete, ts)) {
                PnApi.reply(onComplete, ts, null, err ?: PnApi.error("REACTIONS_UNAVAILABLE"))
            }
        })
        return true
    }
}
