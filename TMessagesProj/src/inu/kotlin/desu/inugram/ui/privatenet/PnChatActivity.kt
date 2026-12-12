package desu.inugram.ui.privatenet

import android.graphics.Color
import android.text.InputType
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import desu.inugram.helpers.privatenet.PnClient
import desu.inugram.helpers.privatenet.PnStore
import desu.inugram.ui.settings.BackupMessageCell
import desu.inugram.ui.settings.SettingsPageActivity
import org.telegram.messenger.AndroidUtilities
import org.telegram.messenger.AndroidUtilities.dp
import org.telegram.messenger.LocaleController
import org.telegram.messenger.R
import org.telegram.ui.ActionBar.Theme
import org.telegram.ui.Components.LayoutHelper
import org.telegram.ui.Components.UItem
import org.telegram.ui.Components.UniversalAdapter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * One private-network conversation (1:1 or channel). Messages render with
 * the same simple cell the backup viewer uses; a sticky composer at the
 * bottom sends through PnClient. History comes from the local store and is
 * topped up from the server on open.
 */
class PnChatActivity(
    private val peerType: String, // "user" or "channel"
    private val peerId: Long,
    private val chatTitle: String,
) : SettingsPageActivity(), PnClient.Events {

    override fun getTitle(): CharSequence = chatTitle

    override fun onClick(item: UItem, view: View, position: Int, x: Float, y: Float) {}

    private var messages: List<PnStore.StoredMessage> = emptyList()
    private var input: EditText? = null

    override fun onResume() {
        super.onResume()
        desu.inugram.helpers.privatenet.PnVirtualAccount.sessionFor(org.telegram.messenger.UserConfig.selectedAccount)?.let { desu.inugram.helpers.privatenet.PnCtx.cur = it }
        PnClient.listener = this
        PnClient.connect()
        loadFromServer()
        refresh()
    }

    override fun onPause() {
        super.onPause()
        if (PnClient.listener === this) PnClient.listener = null
    }

    override fun createView(context: android.content.Context): View {
        val root = super.createView(context)
        val composer = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(12f), dp(6f), dp(12f), dp(6f))
            setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundWhite))
        }
        val edit = EditText(context).apply {
            hint = LocaleController.getString(R.string.InuPnMessageHint)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            maxLines = 4
            setBackgroundColor(Color.TRANSPARENT)
        }
        input = edit
        val send = TextView(context).apply {
            text = LocaleController.getString(R.string.InuPnSend)
            setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlueText))
            textSize = 16f
            setPadding(dp(12f), dp(8f), dp(4f), dp(8f))
            setOnClickListener { sendCurrent() }
        }
        composer.addView(edit, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f))
        composer.addView(send, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT))
        attachStickyButton(root, composer)
        return root
    }

    private fun refresh() {
        messages = PnStore.history(peerType, peerId, 200)
        listView?.adapter?.update(true)
        if (messages.isNotEmpty()) listView?.scrollToPosition(messages.size - 1)
    }

    private fun loadFromServer() {
        if (peerType == "channel") {
            PnClient.request("channel.history", mapOf("channel" to peerId, "limit" to 100)) { res -> mergeHistory(res) }
        } else {
            PnClient.request("msg.history", mapOf("peer" to peerId, "limit" to 100)) { res -> mergeHistory(res) }
        }
    }

    private fun mergeHistory(res: com.google.gson.JsonObject) {
        if (!PnClient.ok(res)) return
        val arr = res.getAsJsonArray("messages") ?: return
        for (el in arr) {
            PnStore.saveMessage(PnClient.parseMessage(el.asJsonObject))
        }
        AndroidUtilities.runOnUIThread { refresh() }
    }

    private fun sendCurrent() {
        val text = input?.text?.toString()?.trim().orEmpty()
        if (text.isEmpty()) return
        input?.setText("")
        if (peerType == "channel") {
            PnClient.request("channel.post", mapOf("channel" to peerId, "text" to text)) { res ->
                AndroidUtilities.runOnUIThread {
                    if (!PnClient.ok(res)) toastErr(res)
                }
            }
        } else {
            PnClient.request("msg.send", mapOf("to" to peerId, "text" to text)) { res ->
                AndroidUtilities.runOnUIThread {
                    if (!PnClient.ok(res)) toastErr(res)
                }
            }
        }
    }

    private fun toastErr(res: com.google.gson.JsonObject) {
        try {
            org.telegram.ui.Components.BulletinFactory.of(this)
                .createSimpleBulletin(R.raw.info, PnClient.errorCode(res)).show()
        } catch (_: Throwable) {
        }
    }

    private fun belongsHere(msg: PnClient.PnMessage): Boolean =
        if (peerType == "channel") msg.channelId == peerId
        else msg.channelId == 0L && (msg.fromId == peerId || msg.toId == peerId)

    override fun onNewMessage(msg: PnClient.PnMessage) {
        PnStore.saveMessage(msg)
        if (belongsHere(msg)) refresh()
    }

    override fun onNewChannelMessage(msg: PnClient.PnMessage, channel: PnClient.PnChannel) {
        PnStore.saveChannel(channel)
        PnStore.saveMessage(msg)
        if (belongsHere(msg)) refresh()
    }

    override fun fillItems(items: ArrayList<UItem>, adapter: UniversalAdapter) {
        val fmt = SimpleDateFormat("HH:mm", Locale.getDefault())
        for ((i, m) in messages.withIndex()) {
            val head = (if (m.mine) LocaleController.getString(R.string.InuPnYou) else PnStore.userTitle(m.fromId)) +
                " · " + fmt.format(Date(m.ts))
            items.add(BackupMessageCell.Factory.of(BASE + i, head, m.text))
        }
        if (messages.isEmpty()) {
            items.add(UItem.asShadow(LocaleController.getString(R.string.InuPnNoMessages)))
        }
    }

    companion object {
        private const val BASE = 100000
    }
}
