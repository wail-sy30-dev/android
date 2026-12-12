package desu.inugram.ui.privatenet

import android.text.InputType
import android.view.View
import android.widget.EditText
import desu.inugram.helpers.InuUtils
import desu.inugram.helpers.privatenet.PnClient
import desu.inugram.helpers.privatenet.PnStore
import desu.inugram.ui.settings.SettingsPageActivity
import org.telegram.messenger.AndroidUtilities
import org.telegram.messenger.LocaleController
import org.telegram.messenger.R
import org.telegram.ui.ActionBar.AlertDialog
import org.telegram.ui.Components.BulletinFactory
import org.telegram.ui.Components.UItem
import org.telegram.ui.Components.UniversalAdapter

/**
 * Private-network chats: conversation list (local store), user search,
 * channel search/create/join. Opens PnChatActivity for a peer.
 */
class PnChatsActivity : SettingsPageActivity(), PnClient.Events {

    override fun getTitle(): CharSequence = LocaleController.getString(R.string.InuPnChats)

    private var convos: List<PnStore.Conversation> = emptyList()

    override fun onResume() {
        super.onResume()
        desu.inugram.helpers.privatenet.PnVirtualAccount.sessionFor(org.telegram.messenger.UserConfig.selectedAccount)?.let { desu.inugram.helpers.privatenet.PnCtx.cur = it }
        PnClient.listener = this
        PnClient.connect()
        syncChannels()
        refresh()
    }

    override fun onPause() {
        super.onPause()
        if (PnClient.listener === this) PnClient.listener = null
    }

    private fun refresh() {
        convos = PnStore.conversations()
        listView?.adapter?.update(true)
    }

    private fun syncChannels() {
        PnClient.request("channel.my") { res ->
            if (PnClient.ok(res)) {
                for (el in res.getAsJsonArray("channels") ?: return@request) {
                    val o = el.asJsonObject
                    PnStore.saveChannel(
                        PnClient.PnChannel(
                            o.get("id").asLong,
                            o.get("title").asString,
                            o.get("username").asString,
                            o.get("role")?.asString,
                        )
                    )
                }
            }
        }
    }

    override fun onNewMessage(msg: PnClient.PnMessage) {
        PnStore.saveMessage(msg)
        refresh()
    }

    override fun onNewChannelMessage(msg: PnClient.PnMessage, channel: PnClient.PnChannel) {
        PnStore.saveChannel(channel)
        PnStore.saveMessage(msg)
        refresh()
    }

    override fun fillItems(items: ArrayList<UItem>, adapter: UniversalAdapter) {
        if (!PnClient.isSignedIn) {
            items.add(UItem.asShadow(LocaleController.getString(R.string.InuPnNeedSignIn)))
            return
        }
        items.add(UItem.asButton(BUTTON_SEARCH_USER, LocaleController.getString(R.string.InuPnSearchUser)))
        items.add(UItem.asButton(BUTTON_SEARCH_CHANNEL, LocaleController.getString(R.string.InuPnSearchChannel)))
        items.add(UItem.asButton(BUTTON_NEW_CHANNEL, LocaleController.getString(R.string.InuPnNewChannel)))
        items.add(UItem.asShadow(null))
        if (convos.isEmpty()) {
            items.add(UItem.asShadow(LocaleController.getString(R.string.InuPnNoChats)))
            return
        }
        items.add(UItem.asHeader(LocaleController.getString(R.string.InuPnChats)))
        for ((i, c) in convos.withIndex()) {
            val icon = if (c.peerType == "channel") R.drawable.entiny_profile_accounts else R.drawable.entiny_profile_accounts
            val title = if (c.peerType == "channel" && c.username != null) "#${c.username} - ${c.title}" else c.title
            items.add(mkTwoLineEntry(BASE + i, icon, title, c.lastText, true))
        }
        items.add(UItem.asShadow(null))
    }

    private fun askText(titleRes: Int, inputType: Int, cb: (String) -> Unit) {
        val ctx = parentActivity ?: return
        val edit = EditText(ctx)
        edit.inputType = inputType
        AlertDialog.Builder(ctx)
            .setTitle(LocaleController.getString(titleRes))
            .setView(edit)
            .setPositiveButton(LocaleController.getString(R.string.OK)) { _, _ -> cb(edit.text.toString().trim()) }
            .setNegativeButton(LocaleController.getString(R.string.Cancel), null)
            .show()
    }

    private fun toast(text: String) {
        try {
            BulletinFactory.of(this).createSimpleBulletin(R.raw.info, text).show()
        } catch (_: Throwable) {
        }
    }

    private fun pickFrom(titleRes: Int, labels: List<String>, cb: (Int) -> Unit) {
        val ctx = parentActivity ?: return
        if (labels.isEmpty()) {
            toast(LocaleController.getString(R.string.InuPnNothingFound))
            return
        }
        AlertDialog.Builder(ctx)
            .setTitle(LocaleController.getString(titleRes))
            .setItems(labels.toTypedArray()) { _, which -> cb(which) }
            .setNegativeButton(LocaleController.getString(R.string.Cancel), null)
            .show()
    }

    private fun searchUsers() {
        askText(R.string.InuPnSearchUser, InputType.TYPE_CLASS_TEXT) { q ->
            PnClient.request("user.search", mapOf("query" to q.removePrefix("@"))) { res ->
                AndroidUtilities.runOnUIThread {
                    if (!PnClient.ok(res)) {
                        toast(PnClient.errorCode(res))
                        return@runOnUIThread
                    }
                    val users = res.getAsJsonArray("users").map { PnClient.parseUser(it.asJsonObject)!! }
                    pickFrom(R.string.InuPnSearchUser, users.map { "${it.name} (@${it.username ?: "-"}, #${it.number})" }) { which ->
                        val u = users[which]
                        PnStore.saveUser(u)
                        presentFragment(PnChatActivity("user", u.id, u.name.ifEmpty { "#" + u.number }))
                    }
                }
            }
        }
    }

    private fun searchChannels() {
        askText(R.string.InuPnSearchChannel, InputType.TYPE_CLASS_TEXT) { q ->
            PnClient.request("channel.search", mapOf("query" to q.removePrefix("@"))) { res ->
                AndroidUtilities.runOnUIThread {
                    if (!PnClient.ok(res)) {
                        toast(PnClient.errorCode(res))
                        return@runOnUIThread
                    }
                    val channels = res.getAsJsonArray("channels").map {
                        val o = it.asJsonObject
                        PnClient.PnChannel(o.get("id").asLong, o.get("title").asString, o.get("username").asString, null)
                    }
                    pickFrom(R.string.InuPnSearchChannel, channels.map { "#${it.username} - ${it.title}" }) { which ->
                        joinAndOpen(channels[which])
                    }
                }
            }
        }
    }

    private fun joinAndOpen(ch: PnClient.PnChannel) {
        PnClient.request("channel.join", mapOf("channel" to "@${ch.username}")) { res ->
            AndroidUtilities.runOnUIThread {
                if (PnClient.ok(res)) {
                    PnStore.saveChannel(ch)
                    presentFragment(PnChatActivity("channel", ch.id, ch.title))
                } else {
                    toast(PnClient.errorCode(res))
                }
            }
        }
    }

    private fun createChannel() {
        askText(R.string.InuPnChannelTitlePrompt, InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_WORDS) { title ->
            askText(R.string.InuPnChannelUsernamePrompt, InputType.TYPE_CLASS_TEXT) { uname ->
                PnClient.request("channel.create", mapOf("title" to title, "username" to uname.removePrefix("@"))) { res ->
                    AndroidUtilities.runOnUIThread {
                        if (PnClient.ok(res)) {
                            val o = res.getAsJsonObject("channel")
                            val ch = PnClient.PnChannel(o.get("id").asLong, o.get("title").asString, o.get("username").asString, "owner")
                            PnStore.saveChannel(ch)
                            presentFragment(PnChatActivity("channel", ch.id, ch.title))
                        } else {
                            toast(PnClient.errorCode(res))
                        }
                    }
                }
            }
        }
    }

    override fun onClick(item: UItem, view: View, position: Int, x: Float, y: Float) {
        when (item.id) {
            BUTTON_SEARCH_USER -> searchUsers()
            BUTTON_SEARCH_CHANNEL -> searchChannels()
            BUTTON_NEW_CHANNEL -> createChannel()
            else -> {
                val idx = item.id - BASE
                val c = convos.getOrNull(idx) ?: return
                presentFragment(PnChatActivity(c.peerType, c.peerId, c.title))
            }
        }
    }

    companion object {
        private const val BASE = 100000
        private val BUTTON_SEARCH_USER = InuUtils.generateId()
        private val BUTTON_SEARCH_CHANNEL = InuUtils.generateId()
        private val BUTTON_NEW_CHANNEL = InuUtils.generateId()
    }
}
