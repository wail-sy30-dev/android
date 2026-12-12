package desu.inugram.helpers.archive

import org.telegram.SQLite.SQLiteDatabase
import org.telegram.messenger.MessageObject
import org.telegram.messenger.MessagesStorage
import org.telegram.tgnet.TLRPC
import org.telegram.ui.ChatActivity

@Suppress("UNUSED_PARAMETER")
object DeletedMessagesHelper {
    @JvmStatic fun isSaveDeletedEnabled() = false
    @JvmStatic fun isKept(account: Int, dialogId: Long, msgId: Int) = false
    @JvmStatic fun isKept(msg: MessageObject?) = false
    @JvmStatic fun getDeletedDate(account: Int, dialogId: Long, msgId: Int) = 0L
    @JvmStatic fun markAsPreview(msg: MessageObject) = Unit
    @JvmStatic fun showDeletionTimeBulletin(context: android.content.Context?, activity: ChatActivity?, msg: MessageObject) = Unit
    @JvmStatic fun resumePendingMedia(account: Int, db: SQLiteDatabase) = Unit
    @JvmStatic fun purgeInStorage(account: Int, storage: MessagesStorage, db: SQLiteDatabase, dialogId: Long, msgIds: List<Int>) = Unit
    internal fun archiveText(text: String?, message: TLRPC.Message?) = ""
    internal fun mediaLabel(media: TLRPC.MessageMedia?) = ""
}
