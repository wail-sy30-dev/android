package desu.inugram.helpers.privatenet

import android.app.Activity
import org.telegram.messenger.AndroidUtilities
import org.telegram.messenger.DialogObject
import org.telegram.messenger.FileLoader
import org.telegram.messenger.MessageObject
import org.telegram.ui.ActionBar.AlertDialog
import org.telegram.ui.ActionBar.BaseFragment
import org.telegram.ui.LaunchActivity
import java.io.File

/** Entry points called from the small stock-code hooks (see patches/feature/privatenet-vault.patch). */
object PnVaultHooks {
    const val OPTION_SAVE = 9201

    /** Called from AndroidUtilities.openForView(File...): true when an in-app viewer took the file. */
    @JvmStatic
    fun openForView(f: File?, name: String?, mime: String?, act: Activity?, restrict: Boolean): Boolean {
        return try {
            if (f == null || !f.exists() || name == null) return false
            if (PnOpen.docKind(name, mime).isEmpty()) return false
            val frag = LaunchActivity.getSafeLastFragment() ?: return false
            PnOpen.open(frag, f, name, mime, restrict)
        } catch (e: Throwable) {
            android.util.Log.e("PnVault", "openForView hook failed", e)
            false
        }
    }

    @JvmStatic
    fun canSave(m: MessageObject?, dialogId: Long, blocked: Boolean): Boolean {
        return try {
            if (m == null || !PnVault.switchOn("vault")) return false
            if (m.type == MessageObject.TYPE_PAID_MEDIA) return false
            if (blocked && !DialogObject.isEncryptedDialog(dialogId)) return false // channel/group content protection stays respected; secret chats are allowed
            m.isPhoto || m.isVideo || m.isDocument || m.isMusic || m.isVoice || m.isRoundVideo || m.isGif
        } catch (_: Throwable) { false }
    }

    @JvmStatic
    fun saveFromChat(f: BaseFragment, sel: MessageObject?, group: MessageObject.GroupedMessages?) {
        val act = f.parentActivity ?: return
        val msgs = ArrayList<MessageObject>()
        if (group != null && group.messages.isNotEmpty()) msgs.addAll(group.messages) else if (sel != null) msgs.add(sel)
        if (msgs.isEmpty()) return
        if (!PnVault.hasPin()) {
            android.widget.Toast.makeText(act, PnTx.t("Create your vault PIN first, then save again", "أنشئ رمز الخزنة أولا ثم أعد الحفظ"), android.widget.Toast.LENGTH_LONG).show()
            f.presentFragment(PnVaultFragment())
            return
        }
        if (PnVault.isUnlocked()) { doSave(act, msgs, false); return }
        val et = android.widget.EditText(act)
        et.inputType = android.text.InputType.TYPE_CLASS_NUMBER or android.text.InputType.TYPE_NUMBER_VARIATION_PASSWORD
        et.hint = PnTx.t("Vault PIN", "رمز الخزنة")
        val b = AlertDialog.Builder(act)
        b.setTitle(PnTx.t("Unlock the vault to save", "افتح الخزنة للحفظ"))
        b.setView(et)
        b.setPositiveButton(PnTx.t("Save", "حفظ")) { _, _ ->
            when (PnVault.unlockWithPin(et.text.toString())) {
                0 -> doSave(act, msgs, true)
                2 -> android.widget.Toast.makeText(act, PnTx.t("Too many attempts, try later", "محاولات كثيرة، حاول لاحقا"), android.widget.Toast.LENGTH_SHORT).show()
                else -> android.widget.Toast.makeText(act, PnTx.t("Wrong PIN", "رمز خاطئ"), android.widget.Toast.LENGTH_SHORT).show()
            }
        }
        b.setNegativeButton(PnTx.t("Cancel", "إلغاء"), null)
        f.showDialog(b.create())
    }

    private fun toast(act: Activity, en: String, ar: String) {
        android.widget.Toast.makeText(act, PnTx.t(en, ar), android.widget.Toast.LENGTH_LONG).show()
    }

    private fun protectedMsg(m: MessageObject): Boolean = try {
        m.messageOwner?.noforwards == true ||
            org.telegram.messenger.MessagesController.getInstance(m.currentAccount).isPeerNoForwards(m.dialogId)
    } catch (_: Throwable) { false }

    /** PhotoViewer "Save to vault" item: saves the message media that is open. */
    @JvmStatic
    fun saveFromViewer(act: Activity?, m: MessageObject?) {
        if (act == null) return
        if (m == null || !PnVault.switchOn("vault")) { toast(act, "Save to vault is only for chat media", "الحفظ في الخزنة لوسائط المحادثات فقط"); return }
        if (!canSave(m, m.dialogId, protectedMsg(m))) { toast(act, "This file cannot be saved to the vault", "لا يمكن حفظ هذا الملف في الخزنة"); return }
        saveGeneric(act, listOf(m), { d -> d.show() }, null)
    }

    /** Shared media / search selection: saves every selected message that is allowed. */
    @JvmStatic
    fun saveSel(f: BaseFragment, sel: Array<android.util.SparseArray<MessageObject>>) {
        val act = f.parentActivity ?: return
        val all = ArrayList<MessageObject>()
        for (a in sel) for (i in 0 until a.size()) all.add(a.valueAt(i))
        val ok = all.filter { canSave(it, it.dialogId, protectedMsg(it)) }
        if (ok.isEmpty()) { toast(act, "Nothing here can be saved to the vault", "لا يوجد ما يمكن حفظه في الخزنة"); return }
        saveGeneric(act, ok, { d -> f.showDialog(d) }, { f.presentFragment(PnVaultFragment()) })
    }

    /** Multi-select action bar: saves every selected message that is allowed. */
    @JvmStatic
    fun saveMany(f: BaseFragment, list: List<MessageObject>, noforwards: Boolean) {
        val act = f.parentActivity ?: return
        val ok = list.filter { canSave(it, it.dialogId, noforwards) }
        if (ok.isEmpty()) { toast(act, "Nothing here can be saved to the vault", "لا يوجد ما يمكن حفظه في الخزنة"); return }
        saveGeneric(act, ok, { d -> f.showDialog(d) }, { f.presentFragment(PnVaultFragment()) })
    }

    private fun saveGeneric(act: Activity, msgs: List<MessageObject>, show: (AlertDialog) -> Unit, openVault: (() -> Unit)?) {
        if (!PnVault.hasPin()) {
            toast(act, "Create your vault PIN first (Settings > Vault), then save again", "أنشئ رمز الخزنة أولا (الإعدادات > الخزنة) ثم أعد الحفظ")
            openVault?.invoke()
            return
        }
        if (PnVault.isUnlocked()) { doSave(act, msgs, false); return }
        val et = android.widget.EditText(act)
        et.inputType = android.text.InputType.TYPE_CLASS_NUMBER or android.text.InputType.TYPE_NUMBER_VARIATION_PASSWORD
        et.hint = PnTx.t("Vault PIN", "رمز الخزنة")
        val b = AlertDialog.Builder(act)
        b.setTitle(PnTx.t("Unlock the vault to save", "افتح الخزنة للحفظ"))
        b.setView(et)
        b.setPositiveButton(PnTx.t("Save", "حفظ")) { _, _ ->
            when (PnVault.unlockWithPin(et.text.toString())) {
                0 -> doSave(act, msgs, true)
                2 -> toast(act, "Too many attempts, try later", "محاولات كثيرة، حاول لاحقا")
                else -> toast(act, "Wrong PIN", "رمز خاطئ")
            }
        }
        b.setNegativeButton(PnTx.t("Cancel", "إلغاء"), null)
        show(b.create())
    }

    private fun doSave(act: Activity, msgs: List<MessageObject>, relock: Boolean) {
        PnVault.retain()
        Thread {
            var ok = 0
            var missing = 0
            var failed = 0
            for (m in msgs) {
                try {
                    var file: File? = null
                    val ap = m.messageOwner?.attachPath
                    if (!ap.isNullOrEmpty()) file = File(ap)
                    if (file == null || !file.exists()) file = FileLoader.getInstance(m.currentAccount).getPathToMessage(m.messageOwner)
                    if (file == null || !file.exists() || file.length() == 0L) { missing++; continue }
                    var name = m.fileName ?: file.name
                    if (name.isNullOrEmpty()) name = file.name
                    PnVault.addFile(file, name, m.mimeType, "")
                    ok++
                } catch (e: Throwable) {
                    android.util.Log.e("PnVault", "save failed", e)
                    failed++
                }
            }
            AndroidUtilities.runOnUIThread {
                PnVault.release()
                if (relock) PnVault.lockIfIdle()
                var t = PnTx.t("Saved $ok to the vault", "تم حفظ $ok في الخزنة")
                if (missing > 0) t += PnTx.t(". $missing not downloaded yet, open them first", ". $missing لم تُنزَّل بعد، افتحها أولا")
                if (failed > 0) t += PnTx.t(". $failed failed", ". فشل $failed")
                android.widget.Toast.makeText(act, t, android.widget.Toast.LENGTH_LONG).show()
            }
        }.start()
    }
}
