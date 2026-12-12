package desu.inugram.ui.settings

import android.view.View
import desu.inugram.InuConfig
import desu.inugram.helpers.InuUtils
import desu.inugram.helpers.accountbackup.AccountBackup
import org.telegram.messenger.AndroidUtilities
import org.telegram.messenger.LocaleController
import org.telegram.messenger.R
import org.telegram.messenger.UserConfig
import org.telegram.ui.ActionBar.AlertDialog
import org.telegram.ui.Cells.NotificationsCheckCell
import org.telegram.ui.Components.BulletinFactory
import org.telegram.ui.Components.UItem
import org.telegram.ui.Components.UniversalAdapter

class AccountBackupActivity : SettingsPageActivity() {

    override fun getTitle(): CharSequence = LocaleController.getString(R.string.InuAcctBackupTitle)

    override fun onResume() {
        super.onResume()
        AccountBackup.rememberLabels()
        listView?.adapter?.update(true)
    }

    private fun contentLabel(value: Int): String = LocaleController.getString(
        when (value) {
            AccountBackup.CONTENT_MESSAGES -> R.string.InuAcctContentMessages
            AccountBackup.CONTENT_MEDIA -> R.string.InuAcctContentMedia
            AccountBackup.CONTENT_BOTH -> R.string.InuAcctContentBoth
            else -> R.string.InuAcctContentOff
        }
    )

    private fun limitLabel(mb: Int): String =
        if (mb <= 0) LocaleController.getString(R.string.InuAcctLimitNone) else "$mb MB"

    override fun fillItems(items: ArrayList<UItem>, adapter: UniversalAdapter) {
        items.add(UItem.asHeader(LocaleController.getString(R.string.InuAcctBackupWhat)))
        items.add(mkSubPageButton(BUTTON_ALL, LocaleController.getString(R.string.InuAcctBackupAll), contentLabel(InuConfig.ACCT_BACKUP_ALL.value)))
        items.add(UItem.asShadow(LocaleController.getString(R.string.InuAcctBackupAllInfo)))
        items.add(mkSubPageButton(BUTTON_PRIVATE, LocaleController.getString(R.string.InuAcctBackupPrivate), contentLabel(InuConfig.ACCT_BACKUP_PRIVATE.value)))
        items.add(mkSubPageButton(BUTTON_GROUPS, LocaleController.getString(R.string.InuAcctBackupGroups), contentLabel(InuConfig.ACCT_BACKUP_GROUPS.value)))
        items.add(mkSubPageButton(BUTTON_CHANNELS, LocaleController.getString(R.string.InuAcctBackupChannels), contentLabel(InuConfig.ACCT_BACKUP_CHANNELS.value)))
        items.add(UItem.asShadow(null))
        items.add(UItem.asHeader(LocaleController.getString(R.string.InuAcctBackupOptions)))
        items.add(
            mkTwoLineCheckItem(
                TOGGLE_AUTO,
                R.string.InuAcctBackupAuto,
                R.string.InuAcctBackupAutoInfo,
                InuConfig.ACCT_BACKUP_AUTO.value,
            )
        )
        items.add(mkSubPageButton(BUTTON_LIMIT, LocaleController.getString(R.string.InuAcctBackupMediaLimit), limitLabel(InuConfig.ACCT_BACKUP_MEDIA_LIMIT.value)))
        items.add(UItem.asShadow(null))
        val label = AccountBackup.labelFor(UserConfig.selectedAccount)
        items.add(UItem.asButton(BUTTON_NOW, LocaleController.getString(R.string.InuAcctBackupNow), label))
        items.add(mkSubPageButton(BUTTON_SAVED, LocaleController.getString(R.string.InuAcctBackupSaved), AccountBackup.list().size.toString()))
        items.add(UItem.asShadow(LocaleController.getString(R.string.InuAcctBackupNote)))
    }

    private fun pickContent(title: Int, current: Int, set: (Int) -> Unit) {
        val ctx = parentActivity ?: return
        val values = intArrayOf(
            AccountBackup.CONTENT_OFF,
            AccountBackup.CONTENT_BOTH,
            AccountBackup.CONTENT_MESSAGES,
            AccountBackup.CONTENT_MEDIA,
        )
        val names = Array<CharSequence>(values.size) { contentLabel(values[it]) }
        AlertDialog.Builder(ctx)
            .setTitle(LocaleController.getString(title))
            .setItems(names) { _, which ->
                set(values[which])
                listView?.adapter?.update(true)
            }
            .setNegativeButton(LocaleController.getString(R.string.Cancel), null)
            .show()
    }

    private fun toast(text: String) {
        try {
            BulletinFactory.of(this).createSimpleBulletin(R.raw.info, text).show()
        } catch (_: Throwable) {
        }
    }

    override fun onClick(item: UItem, view: View, position: Int, x: Float, y: Float) {
        when (item.id) {
            BUTTON_ALL -> pickContent(R.string.InuAcctBackupAll, InuConfig.ACCT_BACKUP_ALL.value) { InuConfig.ACCT_BACKUP_ALL.value = it }
            BUTTON_PRIVATE -> pickContent(R.string.InuAcctBackupPrivate, InuConfig.ACCT_BACKUP_PRIVATE.value) { InuConfig.ACCT_BACKUP_PRIVATE.value = it }
            BUTTON_GROUPS -> pickContent(R.string.InuAcctBackupGroups, InuConfig.ACCT_BACKUP_GROUPS.value) { InuConfig.ACCT_BACKUP_GROUPS.value = it }
            BUTTON_CHANNELS -> pickContent(R.string.InuAcctBackupChannels, InuConfig.ACCT_BACKUP_CHANNELS.value) { InuConfig.ACCT_BACKUP_CHANNELS.value = it }
            TOGGLE_AUTO -> (view as? NotificationsCheckCell)?.isChecked = InuConfig.ACCT_BACKUP_AUTO.toggle()
            BUTTON_LIMIT -> {
                val ctx = parentActivity ?: return
                val values = intArrayOf(10, 50, 200, 0)
                val names = Array<CharSequence>(values.size) { limitLabel(values[it]) }
                AlertDialog.Builder(ctx)
                    .setTitle(LocaleController.getString(R.string.InuAcctBackupMediaLimit))
                    .setItems(names) { _, which ->
                        InuConfig.ACCT_BACKUP_MEDIA_LIMIT.value = values[which]
                        listView?.adapter?.update(true)
                    }
                    .setNegativeButton(LocaleController.getString(R.string.Cancel), null)
                    .show()
            }
            BUTTON_NOW -> {
                AccountBackup.rememberLabels()
                toast(LocaleController.getString(R.string.InuAcctBackupStarted))
                AccountBackup.run(UserConfig.selectedAccount, false) { result ->
                    if (result.error != null && result.chats == 0) {
                        toast(LocaleController.getString(R.string.InuAcctBackupFailed))
                    } else {
                        toast(LocaleController.formatString(R.string.InuAcctBackupDone, result.chats, result.messages))
                    }
                    listView?.adapter?.update(true)
                }
            }
            BUTTON_SAVED -> presentFragment(SavedBackupsActivity())
        }
    }

    companion object {
        private val BUTTON_ALL = InuUtils.generateId()
        private val BUTTON_PRIVATE = InuUtils.generateId()
        private val BUTTON_GROUPS = InuUtils.generateId()
        private val BUTTON_CHANNELS = InuUtils.generateId()
        private val TOGGLE_AUTO = InuUtils.generateId()
        private val BUTTON_LIMIT = InuUtils.generateId()
        private val BUTTON_NOW = InuUtils.generateId()
        private val BUTTON_SAVED = InuUtils.generateId()
    }
}
