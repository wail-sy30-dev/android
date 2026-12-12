package desu.inugram.helpers.privatenet

import android.app.Activity
import org.telegram.messenger.AndroidUtilities
import org.telegram.messenger.DialogObject
import org.telegram.messenger.FileLoader
import org.telegram.messenger.ImageLocation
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
            if (m.isVoiceOnce() || m.isRoundOnce()) return false // view-once media stays out, as stock blocks saving it
            m.isPhoto || m.isVideo || m.isDocument || m.isMusic || m.isVoice || m.isRoundVideo || m.isGif
        } catch (_: Throwable) { false }
    }

    /** Same rule the menus use: content protection is respected, secret chats are allowed. */
    @JvmStatic
    fun canSaveAuto(m: MessageObject?): Boolean = m != null && canSave(m, m.dialogId, protectedMsg(m))

    @JvmStatic
    fun saveFromChat(f: BaseFragment, sel: MessageObject?, group: MessageObject.GroupedMessages?) {
        val act = f.parentActivity ?: return
        val msgs = ArrayList<MessageObject>()
        if (group != null && group.messages.isNotEmpty()) msgs.addAll(group.messages) else if (sel != null) msgs.add(sel)
        val ok = msgs.filter { canSaveAuto(it) }
        if (ok.isEmpty()) { toast(act, "Nothing here can be saved to the vault", "لا يوجد ما يمكن حفظه في الخزنة"); return }
        saveGeneric(act, ok) { f.presentFragment(PnVaultFragment()) }
    }

    private fun toast(act: Activity, en: String, ar: String) {
        android.widget.Toast.makeText(act, PnTx.t(en, ar), android.widget.Toast.LENGTH_LONG).show()
    }

    private fun protectedMsg(m: MessageObject): Boolean = try {
        m.messageOwner?.noforwards == true ||
            org.telegram.messenger.MessagesController.getInstance(m.currentAccount).isPeerNoForwards(m.dialogId)
    } catch (_: Throwable) { false }

    /** Viewer, audio players, bookmarks: saves the one message that is open. */
    @JvmStatic
    fun saveFromViewer(act: Activity?, m: MessageObject?) {
        if (act == null) return
        if (m == null || !PnVault.switchOn("vault")) { toast(act, "Save to vault is only for chat media", "الحفظ في الخزنة لوسائط المحادثات فقط"); return }
        if (!canSaveAuto(m)) { toast(act, "This file cannot be saved to the vault", "لا يمكن حفظ هذا الملف في الخزنة"); return }
        saveGeneric(act, listOf(m), null)
    }

    /** Messages built by a hook (rich-document blocks): saves them the same way. */
    @JvmStatic
    fun saveMessages(act: Activity?, list: List<MessageObject>) {
        if (act == null) return
        val ok = list.filter { canSaveAuto(it) }
        if (ok.isEmpty()) { toast(act, "Nothing here can be saved to the vault", "لا يوجد ما يمكن حفظه في الخزنة"); return }
        saveGeneric(act, ok, null)
    }

    /** Shared media selection: saves every selected message that is allowed. */
    @JvmStatic
    fun saveSel(f: BaseFragment, sel: Array<android.util.SparseArray<MessageObject>>) {
        val all = ArrayList<MessageObject>()
        for (a in sel) for (i in 0 until a.size()) all.add(a.valueAt(i))
        saveCollection(f, all)
    }

    /** Search results selection and similar: saves every message that is allowed. */
    @JvmStatic
    fun saveCollection(f: BaseFragment, list: Collection<MessageObject>) {
        val act = f.parentActivity ?: return
        val ok = list.filter { canSaveAuto(it) }
        if (ok.isEmpty()) { toast(act, "Nothing here can be saved to the vault", "لا يوجد ما يمكن حفظه في الخزنة"); return }
        saveGeneric(act, ok) { f.presentFragment(PnVaultFragment()) }
    }

    /** Multi-select action bar. */
    @JvmStatic
    fun saveMany(f: BaseFragment, list: List<MessageObject>, noforwards: Boolean) {
        val act = f.parentActivity ?: return
        val ok = list.filter { canSave(it, it.dialogId, noforwards) }
        if (ok.isEmpty()) { toast(act, "Nothing here can be saved to the vault", "لا يوجد ما يمكن حفظه في الخزنة"); return }
        saveGeneric(act, ok) { f.presentFragment(PnVaultFragment()) }
    }

    /** No PIN is asked: only viewing the vault needs it. The vault PIN must exist once (first-time setup). */
    private fun saveGeneric(act: Activity, msgs: List<MessageObject>, openVault: (() -> Unit)?) {
        if (!PnVault.hasPin()) {
            toast(act, "Create your vault PIN first (Settings > Vault), then save again", "أنشئ رمز الخزنة أولا (الإعدادات > الخزنة) ثم أعد الحفظ")
            openVault?.invoke()
            return
        }
        doSave(act, msgs)
    }

    private fun pathOf(m: MessageObject): File? {
        val ap = m.messageOwner?.attachPath
        if (!ap.isNullOrEmpty()) { val f = File(ap); if (f.exists() && f.length() > 0) return f }
        return FileLoader.getInstance(m.currentAccount).getPathToMessage(m.messageOwner)
    }

    /** Starts the normal Telegram download and waits for the finished file (null on failure or after 60 min). */
    private fun download(m: MessageObject): File? {
        val fl = FileLoader.getInstance(m.currentAccount)
        val doc = m.document
        val enc = if (m.shouldEncryptPhotoOrVideo()) 2 else 0
        val fileName: String?
        if (doc != null) {
            fileName = FileLoader.getAttachFileName(doc)
            AndroidUtilities.runOnUIThread { fl.loadFile(doc, m, FileLoader.PRIORITY_HIGH, enc) }
        } else {
            val sz = FileLoader.getClosestPhotoSizeWithSize(m.photoThumbs, AndroidUtilities.getPhotoSize()) ?: return null
            fileName = FileLoader.getAttachFileName(sz)
            AndroidUtilities.runOnUIThread { fl.loadFile(ImageLocation.getForObject(sz, m.photoThumbsObject), m, "jpg", FileLoader.PRIORITY_HIGH, enc) }
        }
        val start = System.currentTimeMillis()
        var idle = 0
        while (System.currentTimeMillis() - start < 3600_000L) {
            Thread.sleep(500)
            val f = pathOf(m)
            if (f != null && f.exists() && f.length() > 0) return f
            if (!fl.isLoadingFile(fileName)) { idle++; if (idle >= 10) return null } else idle = 0
        }
        return null
    }

    private fun doSave(act: Activity, msgs: List<MessageObject>) {
        Thread {
            var ok = 0
            var failed = 0
            var notified = false
            for (m in msgs) {
                try {
                    var file = pathOf(m)
                    if (file == null || !file.exists() || file.length() == 0L) {
                        if (!notified) {
                            notified = true
                            AndroidUtilities.runOnUIThread { toast(act, "Downloading to the vault...", "جارٍ التنزيل إلى الخزنة...") }
                        }
                        file = download(m)
                    }
                    if (file == null || !file.exists() || file.length() == 0L) { failed++; continue }
                    var name = m.fileName ?: file.name
                    if (name.isNullOrEmpty()) name = file.name
                    PnVault.addFileAny(file, name, m.mimeType, "")
                    ok++
                } catch (e: Throwable) {
                    android.util.Log.e("PnVault", "save failed", e)
                    failed++
                }
            }
            AndroidUtilities.runOnUIThread {
                var t = PnTx.t("Saved $ok to the vault", "تم حفظ $ok في الخزنة")
                if (failed > 0) t += PnTx.t(". $failed failed (download did not finish)", ". فشل $failed (لم يكتمل التنزيل)")
                android.widget.Toast.makeText(act, t, android.widget.Toast.LENGTH_LONG).show()
            }
        }.start()
    }
}
