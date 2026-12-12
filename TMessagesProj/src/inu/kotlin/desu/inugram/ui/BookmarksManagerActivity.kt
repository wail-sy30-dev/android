package desu.inugram.ui

import android.content.Context
import android.view.View
import desu.inugram.InuConfig
import desu.inugram.SearchRegistry
import desu.inugram.helpers.InuUtils
import desu.inugram.helpers.chat.BookmarksHelper
import desu.inugram.helpers.dialogs.DrawerHelper
import desu.inugram.ui.settings.SettingsPageActivity
import org.telegram.messenger.AndroidUtilities
import org.telegram.messenger.ChatObject
import org.telegram.messenger.DialogObject
import org.telegram.messenger.FileLog
import org.telegram.messenger.LocaleController.getString
import org.telegram.messenger.MessagesController
import org.telegram.messenger.MessagesStorage
import org.telegram.messenger.R
import org.telegram.messenger.UserObject
import org.telegram.tgnet.TLObject
import org.telegram.tgnet.TLRPC
import org.telegram.ui.ActionBar.ActionBar
import org.telegram.ui.ActionBar.ActionBarMenuItem
import org.telegram.ui.ActionBar.AlertDialog
import org.telegram.ui.ActionBar.Theme
import org.telegram.ui.Cells.TextCheckCell
import org.telegram.ui.Components.ItemOptions
import org.telegram.ui.Components.UItem
import org.telegram.ui.Components.UniversalAdapter
import java.util.Locale

// entiny: inspired by NagramX bookmarks
class BookmarksManagerActivity : SettingsPageActivity() {

    private var query = ""
    private var tab = TAB_ALL
    private var chips: ChipsRow? = null
    private var searchAction: ActionBarMenuItem? = null
    private var clearAction: ActionBarMenuItem? = null
    private var actionsAvailable: Boolean? = null
    private val rows = HashMap<Int, Long>()

    override fun getTitle(): CharSequence = getString(R.string.InuBookmarks)

    override fun createView(context: Context): View {
        return super.createView(context).also {
            searchAction = addSearch(MENU_SEARCH, trim = true, onExpand = { expanded ->
                if (!expanded && query.isNotEmpty()) {
                    query = ""
                    listView?.adapter?.update(false)
                }
            }) { text ->
                query = text
                listView?.adapter?.update(false)
            }
            clearAction = simpleActionBar.createMenu().addItem(MENU_CLEAR, R.drawable.msg_delete)
            actionsAvailable = null
            updateActions(InuConfig.BOOKMARKS_ENABLED.value && BookmarksHelper.counts(currentAccount).isNotEmpty())
            simpleActionBar.setActionBarMenuOnItemClick(object : ActionBar.ActionBarMenuOnItemClick() {
                override fun onItemClick(id: Int) {
                    when (id) {
                        -1 -> finishFragment()
                        MENU_CLEAR -> confirmClear()
                    }
                }
            })
        }
    }

    override fun onResume() {
        super.onResume()
        listView?.adapter?.update(false)
        if (InuConfig.BOOKMARKS_ENABLED.value) loadBookmarkPeers()
    }

    private fun loadBookmarkPeers() {
        val account = currentAccount
        val storage = MessagesStorage.getInstance(account)
        val controller = MessagesController.getInstance(account)
        storage.storageQueue.postRunnable {
            val ids = BookmarksHelper.counts(account).keys
            val userIds = ArrayList(ids.filter { DialogObject.isUserDialog(it) && controller.getUser(it) == null })
            val chatIds = ids.filter { DialogObject.isChatDialog(it) && controller.getChat(-it) == null }.map { -it }
            val users = ArrayList<TLRPC.User>()
            val chats = ArrayList<TLRPC.Chat>()
            try {
                if (userIds.isNotEmpty()) storage.getUsersInternal(userIds, users)
                if (chatIds.isNotEmpty()) storage.getChatsInternal(chatIds.joinToString(","), chats)
            } catch (e: Exception) {
                FileLog.e(e)
            }
            AndroidUtilities.runOnUIThread {
                if (isFinished || currentAccount != account) return@runOnUIThread
                controller.putUsers(users, true)
                controller.putChats(chats, true)
                if (InuConfig.BOOKMARKS_ENABLED.value) listView?.adapter?.update(false)
            }
        }
    }

    private fun confirmClear() {
        val ctx = parentActivity ?: return
        AlertDialog.Builder(ctx, resourceProvider)
            .setTitle(getString(R.string.InuBookmarksClearAll))
            .setPositiveButton(getString(R.string.ClearButton).uppercase()) { _, _ ->
                BookmarksHelper.clearAll(currentAccount)
                listView?.adapter?.update(true)
            }
            .setNegativeButton(getString(R.string.Cancel), null)
            .makeRed(AlertDialog.BUTTON_POSITIVE)
            .show()
    }

    private fun updateActions(hasBookmarks: Boolean) {
        if (actionsAvailable == hasBookmarks) return
        actionsAvailable = hasBookmarks
        if (!hasBookmarks && searchAction?.isSearchFieldVisible2 == true) {
            query = ""
            simpleActionBar.closeSearchField()
        }
        val visibility = if (hasBookmarks) View.VISIBLE else View.GONE
        searchAction?.visibility = visibility
        clearAction?.visibility = visibility
    }

    private fun resolve(dialogId: Long): TLObject? {
        val controller = MessagesController.getInstance(currentAccount)
        return when {
            DialogObject.isChatDialog(dialogId) -> controller.getChat(-dialogId)
            DialogObject.isUserDialog(dialogId) -> controller.getUser(dialogId)
            else -> null
        }
    }

    private fun tabOf(obj: TLObject): Int = when {
        obj is TLRPC.Chat && ChatObject.isChannel(obj) && !obj.megagroup -> TAB_CHANNELS
        obj is TLRPC.Chat -> TAB_GROUPS
        obj is TLRPC.User && obj.bot -> TAB_BOTS
        else -> TAB_USERS
    }

    private fun titleOf(obj: TLObject): String = when (obj) {
        is TLRPC.Chat -> obj.title ?: ""
        is TLRPC.User -> UserObject.getUserName(obj)
        else -> ""
    }

    override fun fillItems(items: ArrayList<UItem>, adapter: UniversalAdapter) {
        rows.clear()
        val enabled = InuConfig.BOOKMARKS_ENABLED.value
        items.add(UItem.asRippleCheck(TOGGLE_MASTER, getString(R.string.Enable)).setChecked(enabled))
        items.add(UItem.asShadow(null))
        if (!enabled) {
            updateActions(false)
            return
        }

        val counts = BookmarksHelper.counts(currentAccount)
        updateActions(counts.isNotEmpty())
        val all = counts.keys.map { id -> id to resolve(id) }
        val byTab = all.groupBy { (_, peer) -> peer?.let(::tabOf) ?: TAB_ALL }.filterKeys { it != TAB_ALL }
        if (byTab.size < 2 || tab != TAB_ALL && tab !in byTab) tab = TAB_ALL
        if (byTab.size > 1) {
            val ctx = context ?: return
            val chipsRow = chips ?: ChipsRow(ctx).also { chips = it }
            val tabs = TAB_LABELS.indices.filter { it == TAB_ALL || it in byTab }
            val labels = tabs.map { id ->
                val size = if (id == TAB_ALL) all.size else byTab.getValue(id).size
                "${getString(TAB_LABELS[id])} ($size)"
            }
            chipsRow.bind(labels, tabs.indexOf(tab)) { index ->
                tab = tabs[index]
                listView?.adapter?.update(true)
            }
            items.add(UItem(UniversalAdapter.VIEW_TYPE_CUSTOM, true).also { it.view = chipsRow; it.intValue = 52 })
            items.add(UItem.asShadow(null))
        }

        val selected = if (tab == TAB_ALL) all else byTab.getValue(tab)
        val shown = selected.filter { (dialogId, obj) ->
            query.isEmpty() || (obj?.let(::titleOf) ?: dialogId.toString()).lowercase(Locale.getDefault()).contains(query)
        }
        if (shown.isEmpty()) {
            items.add(UItem.asShadow(getString(R.string.InuBookmarksEmpty)))
            return
        }
        for ((index, pair) in shown.withIndex()) {
            val id = ROW_BASE + index
            rows[id] = pair.first
            val row = pair.second?.let { UItem.asProfileCell(it) } ?: UItem.asButton(id, pair.first.toString())
            row.id = id
            items.add(row)
        }
    }

    override fun onClick(item: UItem, view: View, position: Int, x: Float, y: Float) {
        if (item.id == TOGGLE_MASTER) {
            val enabled = InuConfig.BOOKMARKS_ENABLED.toggle()
            if (enabled) loadBookmarkPeers()
            (view as? TextCheckCell)?.apply {
                setChecked(enabled)
                setBackgroundColorAnimated(
                    enabled,
                    Theme.getColor(if (enabled) Theme.key_windowBackgroundChecked else Theme.key_windowBackgroundUnchecked),
                )
            }
            DrawerHelper.notifyDataChanged()
            return
        }
        if (chips != null && item.view === chips) {
            chips?.tap(x)
            return
        }
        val dialogId = rows[item.id] ?: return
        presentFragment(BookmarksActivity(dialogId))
    }

    override fun onLongClick(item: UItem, view: View, position: Int, x: Float, y: Float): Boolean {
        val dialogId = rows[item.id] ?: return false
        ItemOptions.makeOptions(this, view)
            .add(R.drawable.msg_delete, getString(R.string.Remove), true) {
                for (id in BookmarksHelper.ids(currentAccount, dialogId)) BookmarksHelper.remove(currentAccount, dialogId, id)
                listView?.adapter?.update(true)
            }
            .show()
        return true
    }

    companion object {
        private const val TAB_ALL = 0
        private const val TAB_CHANNELS = 1
        private const val TAB_GROUPS = 2
        private const val TAB_USERS = 3
        private const val TAB_BOTS = 4
        private const val TOGGLE_MASTER = 1
        private const val ROW_BASE = 30_000
        private val TAB_LABELS = intArrayOf(
            R.string.FilterAllChats, R.string.FilterChannels, R.string.FilterGroups,
            R.string.InuRecentChatsUsers, R.string.FilterBots,
        )
        private val MENU_SEARCH = InuUtils.generateId()
        private val MENU_CLEAR = InuUtils.generateId()

        val PAGE = SearchRegistry.Page(
            slug = "bookmarks",
            titleRes = R.string.InuBookmarks,
            iconRes = R.drawable.entiny_bookmarks,
            factory = ::BookmarksManagerActivity,
            entries = listOf(SearchRegistry.Entry("bookmarks-master", R.string.InuBookmarks, TOGGLE_MASTER)),
            autoCollect = false,
        )
    }
}
