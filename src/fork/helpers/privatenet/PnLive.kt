package desu.inugram.helpers.privatenet

import org.telegram.messenger.AndroidUtilities
import org.telegram.messenger.ApplicationLoader
import org.telegram.messenger.MessageObject
import org.telegram.messenger.MessagesController
import org.telegram.messenger.MessagesStorage
import org.telegram.messenger.NotificationCenter
import org.telegram.tgnet.TLRPC
import org.telegram.tgnet.tl.TL_update

/** Applies live server events (edits, deletes, reads, typing, reactions, profile changes) to the native UI. */
object PnLive {

    private fun slot() = PnVirtualAccount.virtualSlot()

    private fun peerOf(m: PnStore.StoredMessage) = m.peerType to m.peerId

    private fun dialogId(peerType: String, peerId: Long): Long =
        if (peerType == "channel") -PnBridge.channelChatId(peerId) else PnBridge.userPeerId(peerId)

    /** Only the reactions changed: use the stock live path (didUpdateReactions) so the open chat animates the new counts at once. */
    fun reactions(peerType: String, peerId: Long, id: Long) {
        val s = slot()
        if (s < 0) return
        val m = PnStore.getMessage(peerType, peerId, id) ?: return
        val msg = PnBridge.makeMessage(m, peerType, peerId, false)
        val r = msg.reactions as? TLRPC.TL_messageReactions ?: TLRPC.TL_messageReactions()
        AndroidUtilities.runOnUIThread {
            try {
                NotificationCenter.getInstance(s).postNotificationName(NotificationCenter.didUpdateReactions, dialogId(peerType, peerId), msg.id, r)
                NotificationCenter.getInstance(s).postNotificationName(NotificationCenter.dialogsNeedReload)
            } catch (_: Throwable) {
            }
        }
    }

    /** A stored message changed (text, reactions, pin, read state): replace it in the open chat. */
    fun replace(peerType: String, peerId: Long, id: Long) {
        val s = slot()
        if (s < 0) return
        val m = PnStore.getMessage(peerType, peerId, id) ?: return
        val msg = PnBridge.makeMessage(m, peerType, peerId, false)
        AndroidUtilities.runOnUIThread {
            try {
                val users = ArrayList<TLRPC.User>()
                val chats = ArrayList<TLRPC.Chat>()
                val du = androidx.collection.LongSparseArray<TLRPC.User>()
                val dc = androidx.collection.LongSparseArray<TLRPC.Chat>()
                if (peerType == "channel") {
                    val c = PnBridge.makeChannel(peerId, PnStore.channelTitle(peerId), PnStore.channelUsername(peerId))
                    chats.add(c); dc.put(c.id, c)
                }
                val u = PnBridge.makeUser(m.fromId, PnStore.userTitle(m.fromId), PnStore.userUsername(m.fromId), "")
                users.add(u); du.put(u.id, u)
                MessagesStorage.getInstance(s).replaceMessageIfExists(msg, users, chats, true)
                val obj = MessageObject(s, msg, du, dc, true, true)
                val list = ArrayList<MessageObject>()
                list.add(obj)
                NotificationCenter.getInstance(s).postNotificationName(NotificationCenter.replaceMessagesObjects, dialogId(peerType, peerId), list)
                NotificationCenter.getInstance(s).postNotificationName(NotificationCenter.dialogsNeedReload)
            } catch (_: Throwable) {
            }
        }
    }

    fun logDel(msg: String) {
        try {
            val f = java.io.File(ApplicationLoader.applicationContext.filesDir, "pn_del.log")
            if (f.length() > 20000) f.delete()
            f.appendText(System.currentTimeMillis().toString() + " " + msg + "\n")
        } catch (_: Throwable) {}
    }

    fun deleted(peerType: String, peerId: Long, ids: List<Long>) {
        val s = slot()
        if (s < 0 || ids.isEmpty()) return
        PnStore.deleteMessages(peerType, peerId, ids)
        AndroidUtilities.runOnUIThread {
            val list = ArrayList<Int>()
            for (i in ids) list.add(i.toInt())
            val did = dialogId(peerType, peerId)
            val chanId = if (peerType == "channel") PnBridge.channelChatId(peerId) else 0L
            val ms = MessagesStorage.getInstance(s)
            // each step on its own: a failure in one must never stop the live UI update (full44)
            try { ms.markMessagesAsDeleted(did, list, true, true, 0, 0, true) } catch (t: Throwable) { logDel("mark failed " + t) }
            try { ms.updateDialogsWithDeletedMessages(did, chanId, list, null) } catch (t: Throwable) { logDel("dialogs failed " + t) }
            try {
                val nc = NotificationCenter.getInstance(s)
                nc.postNotificationName(NotificationCenter.messagesDeleted, list, chanId, false, false, false, 0, null, true) // userInitiated: the fork's save-deleted archive must not keep it
                nc.postNotificationName(NotificationCenter.dialogsNeedReload)
                logDel("deleted " + peerType + " " + peerId + " n=" + list.size)
            } catch (t: Throwable) { logDel("notify failed " + t) }
        }
    }

    /** The peer read our messages up to [upTo]: show double ticks. */
    fun outboxRead(peerId: Long, upTo: Long) {
        val s = slot()
        if (s < 0) return
        PnStore.markReadUpTo(peerId, upTo)
        AndroidUtilities.runOnUIThread {
            try {
                val did = PnBridge.userPeerId(peerId)
                val outbox = org.telegram.messenger.support.LongSparseIntArray()
                outbox.put(did, upTo.toInt())
                MessagesStorage.getInstance(s).markMessagesAsRead(null, outbox, null, true)
                MessagesController.getInstance(s).dialogs_read_outbox_max.put(did, upTo.toInt())
                NotificationCenter.getInstance(s).postNotificationName(NotificationCenter.messagesRead, null, outbox)
            } catch (_: Throwable) {
            }
        }
    }

    private fun shortUpdate(u: TLRPC.Update) {
        val s = slot()
        if (s < 0) return
        AndroidUtilities.runOnUIThread {
            try {
                val up = TLRPC.TL_updateShort()
                up.update = u
                up.date = (System.currentTimeMillis() / 1000).toInt()
                MessagesController.getInstance(s).processUpdates(up, false)
            } catch (_: Throwable) {
            }
        }
    }

    fun typing(userId: Long, channelId: Long) {
        if (channelId != 0L) {
            val u = TL_update.TL_updateChannelUserTyping()
            u.channel_id = PnBridge.channelChatId(channelId)
            u.from_id = TLRPC.TL_peerUser().also { it.user_id = PnBridge.userPeerId(userId) }
            u.action = TLRPC.TL_sendMessageTypingAction()
            shortUpdate(u)
        } else {
            val u = TL_update.TL_updateUserTyping()
            u.user_id = PnBridge.userPeerId(userId)
            u.action = TLRPC.TL_sendMessageTypingAction()
            shortUpdate(u)
        }
    }


    /** Every pin of the chat was removed: refresh the local flags and the open banner. */
    fun unpinnedAll(peerType: String, peerId: Long) {
        PnStore.setAllPinned(peerType, peerId, false)
        val u: TLRPC.Update = if (peerType == "channel") {
            TL_update.TL_updatePinnedChannelMessages().also {
                it.channel_id = PnBridge.channelChatId(peerId)
                it.flags = 0
                it.pinned = false
                it.messages = ArrayList()
                it.pts = 0
                it.pts_count = 0
            }
        } else {
            TL_update.TL_updatePinnedMessages().also {
                it.peer = TLRPC.TL_peerUser().also { p -> p.user_id = PnBridge.userPeerId(peerId) }
                it.flags = 0
                it.pinned = false
                it.messages = ArrayList()
                it.pts = 0
                it.pts_count = 0
            }
        }
        shortUpdate(u)
    }

    /** A user's profile (name, username, about, number, status) changed. */
    fun userChanged(u: PnClient.PnUser) {
        val s = slot()
        if (s < 0) return
        PnStore.saveUser(u)
        AndroidUtilities.runOnUIThread {
            try {
                val users = ArrayList<TLRPC.User>()
                users.add(PnBridge.makeUser(u.id, u.name.ifEmpty { PnBridge.anonName(u.id) }, u.username, ""))
                MessagesController.getInstance(s).putUsers(users, false)
                MessagesStorage.getInstance(s).putUsersAndChats(users, null, true, true)
                val nc = NotificationCenter.getInstance(s)
                nc.postNotificationName(NotificationCenter.updateInterfaces, MessagesController.UPDATE_MASK_NAME or MessagesController.UPDATE_MASK_STATUS)
                nc.postNotificationName(NotificationCenter.dialogsNeedReload)
            } catch (_: Throwable) {
            }
        }
    }
}
