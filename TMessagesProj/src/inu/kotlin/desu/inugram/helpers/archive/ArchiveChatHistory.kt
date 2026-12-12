package desu.inugram.helpers.archive

import android.os.Bundle
import org.telegram.ui.ActionBar.ActionBarMenuItem
import org.telegram.messenger.MessageObject
import org.telegram.ui.ChatActivity
import org.telegram.ui.Components.BackupImageView

// Compatibility surface for stock ChatActivity. No legacy archive is opened or loaded.
@Suppress("UNUSED_PARAMETER")
object ArchiveChatHistory {
    @JvmStatic fun attach(activity: ChatActivity, arguments: Bundle) = false
    @JvmStatic fun onDestroyed(activity: ChatActivity) = Unit
    @JvmStatic fun onMenuItemClick(activity: ChatActivity, id: Int) = false
    @JvmStatic fun hasMenu(activity: ChatActivity) = false
    fun filterMessageMenu(activity: ChatActivity, selected: MessageObject, items: ArrayList<CharSequence>, options: ArrayList<Int>, icons: ArrayList<Int>) = Unit
    fun processMenuOption(activity: ChatActivity, option: Int, selected: MessageObject, group: MessageObject.GroupedMessages?) = false
    @JvmStatic fun fillMenu(activity: ChatActivity, item: ActionBarMenuItem) = Unit
    @JvmStatic fun applyAvatar(activity: ChatActivity, view: BackupImageView) = Unit
    @JvmStatic fun onButtonClick(activity: ChatActivity) = Unit
    @JvmStatic fun load(activity: ChatActivity, loadIndex: Int) = Unit
    @JvmStatic fun reload(activity: ChatActivity, loadIndex: Int) = Unit
    @JvmStatic fun title(activity: ChatActivity): CharSequence = ""
    @JvmStatic fun buttonText(activity: ChatActivity): CharSequence? = null
    @JvmStatic fun showsAvatars(activity: ChatActivity) = false
}
