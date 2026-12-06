package desu.inugram.helpers.privatenet

import androidx.recyclerview.widget.RecyclerView
import org.telegram.messenger.LocaleController
import org.telegram.messenger.R
import org.telegram.ui.Cells.ChatMessageCell

/** "N of total" in the chat search bar while the query is empty. N counts from the newest message. */
object PnSearchCount {
    private val serverTotals = HashMap<String, Int>()

    @JvmStatic
    fun text(account: Int, dialogId: Long, list: RecyclerView?): String? {
        if (!PnVirtualAccount.isVirtual(account)) return null
        val peerType: String
        val peerId: Long
        if (dialogId < 0) {
            val cid = -dialogId - PnBridge.CHANNEL_ID_BASE
            if (cid <= 0) return null
            peerType = "channel"; peerId = cid
        } else {
            val uid = dialogId - PnVirtualAccount.ID_BASE
            if (uid <= 0) return null
            peerType = "user"; peerId = uid
        }
        val total = maxOf(PnStore.countMessages(peerType, peerId), serverTotals[peerType + peerId] ?: 0)
        if (total <= 0) return null
        var newest = 0L
        if (list != null) {
            for (i in 0 until list.childCount) {
                val id = (list.getChildAt(i) as? ChatMessageCell)?.messageObject?.id?.toLong() ?: continue
                if (id > newest) newest = id
            }
        }
        val pos = if (newest > 0) PnStore.rankFromNewest(peerType, peerId, newest).coerceIn(1, total) else 1
        return LocaleController.formatString(R.string.Of, pos, total)
    }

    @JvmStatic
    fun prefetch(account: Int, dialogId: Long) {
        if (!PnPolicy.SERVER_COUNT || !PnVirtualAccount.isVirtual(account)) return
        val isCh = dialogId < 0
        val id = if (isCh) -dialogId - PnBridge.CHANNEL_ID_BASE else dialogId - PnVirtualAccount.ID_BASE
        if (id <= 0) return
        val params = if (isCh) mapOf("channel" to id) else mapOf("peer" to id)
        PnClient.requestWhenReady("msg.count", params) { res ->
            if (PnClient.ok(res)) serverTotals[(if (isCh) "channel" else "user") + id] = res.get("count")?.asInt ?: 0
        }
    }
}
