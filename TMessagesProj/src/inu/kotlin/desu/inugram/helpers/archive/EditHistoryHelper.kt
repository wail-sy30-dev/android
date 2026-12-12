package desu.inugram.helpers.archive

import org.telegram.messenger.MessageObject
import org.telegram.tgnet.TLRPC
import org.telegram.ui.ChatActivity

@Suppress("UNUSED_PARAMETER")
object EditHistoryHelper {
    data class EditEntry(
        val timestamp: Long,
        val text: String,
        val mediaPath: String? = null,
        val entities: ArrayList<TLRPC.MessageEntity>? = null,
        val media: TLRPC.MessageMedia? = null,
        val originalMessageId: Int = 0,
        val fromId: Long = 0L,
        val message: TLRPC.Message? = null,
        val rowId: Long = 0L,
    )

    @JvmStatic fun isSaveEditedEnabled() = false
    @JvmStatic fun isEdited(msg: MessageObject?) = false
    @JvmStatic fun isHistoryPreview(msg: MessageObject?) = false
    @JvmStatic fun hasEditHistory(account: Int, dialogId: Long, msgId: Int) = false
    @JvmStatic fun showEditHistoryDialog(context: android.content.Context?, activity: ChatActivity?, msgObj: MessageObject) = Unit
}
