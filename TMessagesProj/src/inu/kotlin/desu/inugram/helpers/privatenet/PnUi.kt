package desu.inugram.helpers.privatenet

import org.telegram.tgnet.RequestDelegate
import org.telegram.tgnet.tl.TL_account
import org.telegram.ui.ActionBar.BaseFragment

/** Small UI helpers used by hook patches on the private-network account. */
object PnUi {
    private fun ar() = java.util.Locale.getDefault().language == "ar"

    @JvmStatic
    fun greetingText(): String = "\u0627\u0644\u0633\u0644\u0627\u0645 \u0639\u0644\u064a\u0643\u0645 \u0648\u0631\u062d\u0645\u0629 \u0627\u0644\u0644\u0647 \u0648\u0628\u0631\u0643\u0627\u062a\u0647"

    @JvmStatic
    fun greetingLabel(): String = (if (ar()) "اضغط لإرسال: " else "Tap to send: ") + greetingText()

    @JvmStatic
    fun readOnlyText(): String = if (ar()) "هذه المحادثة للقراءة فقط" else "This chat is read-only"

    @JvmStatic
    fun deleteLabel(): String = if (ar()) "حذف حسابي نهائياً" else "Delete my account"

    @JvmStatic
    fun deleteHelp(): String =
        if (ar()) "يحذف حسابك وكل رسائلك وقنواتك نهائياً من الخادم. يلزم رمز PIN."
        else "Permanently deletes your account, messages and owned channels from the server. Your PIN is required."

    @JvmStatic
    fun confirmDelete(f: BaseFragment) {
        val act = f.parentActivity ?: return
        val b = org.telegram.ui.ActionBar.AlertDialog.Builder(act)
        b.setTitle(deleteLabel())
        b.setMessage(if (ar()) "هل أنت متأكد؟ لا يمكن التراجع." else "Are you sure? This cannot be undone.")
        b.setPositiveButton(if (ar()) "حذف" else "Delete") { _, _ ->
            val req = TL_account.deleteAccount()
            req.reason = "user"
            f.connectionsManager.sendRequest(req, RequestDelegate { _, err ->
                if (err != null) {
                    org.telegram.messenger.AndroidUtilities.runOnUIThread {
                        android.widget.Toast.makeText(act, if (ar()) "تعذر حذف الحساب" else "Could not delete the account", android.widget.Toast.LENGTH_LONG).show()
                    }
                }
            })
        }
        b.setNegativeButton(org.telegram.messenger.LocaleController.getString(org.telegram.messenger.R.string.Cancel), null)
        b.show()
    }
}
