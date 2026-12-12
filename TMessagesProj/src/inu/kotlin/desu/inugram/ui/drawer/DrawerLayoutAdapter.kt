package desu.inugram.ui.drawer

import android.content.Context
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import desu.inugram.InuConfig
import desu.inugram.helpers.dialogs.DialogsFabHelper
import desu.inugram.helpers.dialogs.DrawerHelper
import desu.inugram.helpers.dialogs.PullActionHelper
import desu.inugram.helpers.feed.FeedHelper
import desu.inugram.helpers.menu.DrawerMenuConfig



import desu.inugram.helpers.security.GhostHelper
import org.telegram.messenger.AndroidUtilities
import org.telegram.messenger.LocaleController
import org.telegram.messenger.MediaDataController
import org.telegram.messenger.R
import org.telegram.messenger.SharedConfig
import org.telegram.messenger.UserConfig
import org.telegram.tgnet.TLRPC
import org.telegram.ui.ActionBar.Theme
import org.telegram.ui.Cells.DividerCell
import org.telegram.ui.Components.RecyclerListView

class DrawerLayoutAdapter(
    private val mContext: Context,
    private val header: View?,
    private val onSwitchToggled: (itemId: Int, switchView: View, checked: Boolean) -> Unit,
) : RecyclerListView.SelectionAdapter() {

    private val items = ArrayList<Item?>(11)

    init {
        Theme.createCommonDialogResources(mContext)
        resetItems()
    }

    private val headerCount get() = if (header != null) 1 else 0

    override fun getItemCount(): Int = items.size + headerCount

    override fun notifyDataSetChanged() {
        resetItems()
        super.notifyDataSetChanged()
    }

    override fun isEnabled(holder: RecyclerView.ViewHolder): Boolean {
        val t = holder.itemViewType
        return t == 3 || t == 7
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val view: View = when (viewType) {
            TYPE_HEADER -> header!!
            3 -> DrawerActionCell(mContext)
            7 -> DrawerSwitchCell(mContext)
            else -> DividerCell(mContext) { Theme.getColor(if (it == Theme.key_divider) Theme.key_dialogGrayLine else it) }.apply { setPadding(AndroidUtilities.dp(16f), AndroidUtilities.dp(8f), AndroidUtilities.dp(16f), AndroidUtilities.dp(8f)) }
        }
        view.layoutParams = RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        return RecyclerListView.Holder(view)
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        when (holder.itemViewType) {
            3 -> {
                val cell = holder.itemView as DrawerActionCell
                items[position - headerCount]!!.bind(cell)
                cell.setPadding(0, 0, 0, 0)
            }

            7 -> {
                val cell = holder.itemView as DrawerSwitchCell
                val item = items[position - headerCount]!!
                val ghostOn = item.id == ITEM_GHOST && GhostHelper.isGhostActive()
                cell.bind(item.text ?: "", if (ghostOn) R.drawable.inu_ghost_filled else item.icon)
                cell.setSwitchVisible(item.id != ITEM_PROXY || SharedConfig.proxyList.isNotEmpty())
                cell.setChecked(
                    when (item.id) {
                        ITEM_PROXY -> SharedConfig.isProxyEnabled()
                        ITEM_GHOST -> ghostOn
                        else -> Theme.isCurrentThemeDark()
                    }
                )
                cell.onSwitchToggled = { switchView, checked -> onSwitchToggled(item.id, switchView, checked) }
            }
        }
    }

    override fun getItemViewType(i: Int): Int {
        if (i < headerCount) return TYPE_HEADER
        val id = items.getOrNull(i - headerCount)?.id ?: return 2
        if (id == ITEM_PROXY || id == ITEM_NIGHT_MODE || id == ITEM_GHOST) return 7
        return 3
    }

    fun getId(position: Int): Int = items.getOrNull(position - headerCount)?.id ?: -1

    fun getAttachMenuBot(position: Int): TLRPC.TL_attachMenuBot? = items.getOrNull(position - headerCount)?.bot

    private fun resetItems() {
        items.clear()
        if (!UserConfig.getInstance(UserConfig.selectedAccount).isClientActivated()) return

        for (entry in InuConfig.DRAWER_MENU_ITEMS.value) {
            if (!entry.enabled) continue
            when (entry.item) {
                DrawerMenuConfig.Item.MY_PROFILE ->
                    items.add(Item(16, LocaleController.getString(R.string.MyProfile), R.drawable.left_status_profile))
                DrawerMenuConfig.Item.BOTS -> {
                    val menuBots = MediaDataController.getInstance(UserConfig.selectedAccount).getAttachMenuBots()
                    menuBots?.bots?.forEach { bot -> if (bot.show_in_side_menu) items.add(Item(bot)) }
                }
                DrawerMenuConfig.Item.DIVIDER_1,
                DrawerMenuConfig.Item.DIVIDER_2,
                DrawerMenuConfig.Item.DIVIDER_3,
                DrawerMenuConfig.Item.DIVIDER_4,
                DrawerMenuConfig.Item.DIVIDER_5,
                DrawerMenuConfig.Item.DIVIDER_6,
                DrawerMenuConfig.Item.DIVIDER_7,
                DrawerMenuConfig.Item.DIVIDER_8 -> if (items.isNotEmpty() && items[items.size - 1] != null) items.add(null)
                DrawerMenuConfig.Item.COMPOSE ->
                    if (DialogsFabHelper.hasNewMessage()) {
                        items.add(Item(17, LocaleController.getString(R.string.NewMessageTitle), R.drawable.menu_topic_add))
                    } else {
                        items.add(Item(2, LocaleController.getString(R.string.NewGroup), R.drawable.msg_groups))
                    }
                DrawerMenuConfig.Item.NEW_CHANNEL ->
                    items.add(Item(ITEM_NEW_CHANNEL, LocaleController.getString(R.string.NewChannel), R.drawable.msg_channel))
                DrawerMenuConfig.Item.CONTACTS ->
                    items.add(Item(6, LocaleController.getString(R.string.Contacts), R.drawable.msg_contacts))
                DrawerMenuConfig.Item.CALLS ->
                    items.add(Item(10, LocaleController.getString(R.string.Calls), R.drawable.msg_calls))
                DrawerMenuConfig.Item.SAVED_MESSAGES ->
                    items.add(Item(11, LocaleController.getString(R.string.SavedMessages), R.drawable.msg_saved))
                DrawerMenuConfig.Item.RECENT_CHATS ->
                    items.add(Item(ITEM_RECENT_CHATS, LocaleController.getString(R.string.InuRecentChats), R.drawable.msg_recent))
                DrawerMenuConfig.Item.BOOKMARKS ->
                    if (entry.item.isFeatureOn) items.add(Item(ITEM_BOOKMARKS, LocaleController.getString(R.string.InuBookmarks), R.drawable.msg_fave))
                DrawerMenuConfig.Item.FEED ->
                    if (FeedHelper.isEnabled()) items.add(Item(ITEM_FEED, LocaleController.getString(R.string.InuFeed), R.drawable.msg_channel))
                DrawerMenuConfig.Item.ARCHIVE ->
                    if (PullActionHelper.shouldShowArchiveEntry(UserConfig.selectedAccount)) {
                        items.add(Item(ITEM_ARCHIVE, LocaleController.getString(R.string.ArchivedChats), R.drawable.msg_archive))
                    }
                DrawerMenuConfig.Item.PROXY ->
                    items.add(Item(ITEM_PROXY, LocaleController.getString(R.string.ProxySettings), R.drawable.outline_shield_check))
                DrawerMenuConfig.Item.NIGHT_MODE -> if (InuConfig.DRAWER_BOTTOM_ACCOUNTS.value)
                    items.add(Item(ITEM_NIGHT_MODE, LocaleController.getString(R.string.InuDrawerMenuNightMode), R.drawable.menu_night_mode_24))
                DrawerMenuConfig.Item.GHOST_MODE ->
                    items.add(Item(ITEM_GHOST, LocaleController.getString(R.string.InuGhostMode), R.drawable.inu_ghost))
                DrawerMenuConfig.Item.SETTINGS ->
                    items.add(Item(8, LocaleController.getString(R.string.Settings), R.drawable.msg_settings))
                DrawerMenuConfig.Item.ENTINY_SETTINGS ->
                    items.add(Item(ITEM_ENTINY_SETTINGS, LocaleController.getString(R.string.InuSettings), R.drawable.icon_settings_inu))
                DrawerMenuConfig.Item.PLUGIN_SETTINGS -> {



                }
                DrawerMenuConfig.Item.RESTART_APP ->
                    items.add(Item(ITEM_RESTART_APP, LocaleController.getString(R.string.InuRestartApp), R.drawable.msg_retry))
            }
        }









        while (items.isNotEmpty() && items[items.size - 1] == null) items.removeAt(items.size - 1)
    }

    private fun addDivider() {
        if (items.isNotEmpty() && items.last() != null) items.add(null)
    }

    companion object {
        private const val TYPE_HEADER = 0
        const val ITEM_PROXY = 9
        const val ITEM_ARCHIVE = 18
        const val ITEM_GHOST = 19
        const val ITEM_NEW_CHANNEL = 20
        const val ITEM_FEED = 21
        const val ITEM_RECENT_CHATS = 22
        const val ITEM_ENTINY_SETTINGS = 23
        const val ITEM_RESTART_APP = 24
        const val ITEM_BOOKMARKS = 25
        const val ITEM_PLUGIN_SETTINGS = 26
        const val ITEM_NIGHT_MODE = 27
    }

    class Item private constructor(
        val id: Int,
        val text: CharSequence?,
        val icon: Int,
        val bot: TLRPC.TL_attachMenuBot?,
    ) {
        constructor(id: Int, text: CharSequence, icon: Int) : this(id, text, icon, null)
        constructor(bot: TLRPC.TL_attachMenuBot) : this((100 + (bot.bot_id shr 16)).toInt(), null, 0, bot)

        fun bind(actionCell: DrawerActionCell) {
            if (bot != null) actionCell.setBot(bot)
            else actionCell.setTextAndIcon(id, text!!, icon)
        }
    }
}
