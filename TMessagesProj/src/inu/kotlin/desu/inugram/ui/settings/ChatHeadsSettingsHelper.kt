package desu.inugram.ui.settings

import android.content.Intent
import android.net.Uri
import android.provider.Settings
import android.view.View
import desu.inugram.InuConfig
import desu.inugram.helpers.chatheads.ChatHeadsHelper
import org.telegram.messenger.ApplicationLoader
import org.telegram.messenger.LocaleController
import org.telegram.messenger.R
import org.telegram.ui.ActionBar.AlertDialog
import org.telegram.ui.Cells.NotificationsCheckCell

object ChatHeadsSettingsHelper {
    fun toggleChatHeads(page: SchemaPageActivity, view: View) {
        if (InuConfig.CHAT_HEADS.value) {
            ChatHeadsHelper.setEnabled(false)
            (view as? NotificationsCheckCell)?.isChecked = false
            return
        }
        if (!ChatHeadsHelper.canDrawOverlays()) {
            val ctx = page.parentActivity ?: return
            AlertDialog.Builder(ctx, page.resourceProvider)
                .setTitle(LocaleController.getString(R.string.InuChatHeadsPermissionTitle))
                .setMessage(LocaleController.getString(R.string.InuChatHeadsPermissionText))
                .setPositiveButton(LocaleController.getString(R.string.InuChatHeadsPermissionOpen)) { _, _ ->
                    openOverlaySettings()
                }
                .setNegativeButton(LocaleController.getString(R.string.Cancel), null)
                .show()
            return
        }
        ChatHeadsHelper.setEnabled(true)
        (view as? NotificationsCheckCell)?.isChecked = true
    }

    fun openOverlaySettings() {
        val ctx = ApplicationLoader.applicationContext
        val intent = Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:${ctx.packageName}"))
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { ctx.startActivity(intent) }
    }
}
