package desu.inugram.helpers.privatenet

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import org.telegram.messenger.AndroidUtilities
import org.telegram.messenger.R
import org.telegram.ui.ActionBar.ActionBar
import org.telegram.ui.ActionBar.AlertDialog
import org.telegram.ui.ActionBar.BaseFragment
import org.telegram.ui.ActionBar.Theme
import org.telegram.ui.Components.LayoutHelper
import org.telegram.ui.LaunchActivity
import java.io.File

/** The vault screen: PIN / biometric gate, then a filterable list of saved files. */
class PnVaultFragment : BaseFragment() {
    private var root: FrameLayout? = null
    private var content: FrameLayout? = null
    private var list: RecyclerView? = null
    private var filter = "all"
    private var pausedAt = 0L
    private var empty: TextView? = null
    private var infoView: TextView? = null
    private var shown: List<PnVault.Entry> = emptyList()
    private var menuAdded = false
    private var childOpen = false

    override fun onFragmentCreate(): Boolean {
        PnVault.retain()
        return super.onFragmentCreate()
    }

    override fun onFragmentDestroy() {
        super.onFragmentDestroy()
        PnVault.release()
    }

    override fun onPause() { super.onPause(); pausedAt = System.currentTimeMillis() }

    override fun onResume() {
        super.onResume()
        val limit = if (childOpen) 600000L else 30000L
        childOpen = false
        if (pausedAt > 0 && System.currentTimeMillis() - pausedAt > limit && PnVault.isUnlocked()) {
            PnVault.lock()
            showGate()
        }
        pausedAt = 0
    }

    override fun createView(context: Context): View {
        actionBar.setBackButtonImage(R.drawable.ic_ab_back)
        actionBar.setAllowOverlayTitle(true)
        actionBar.setTitle(PnTx.t("Vault", "الخزنة"))
        actionBar.setActionBarMenuOnItemClick(object : ActionBar.ActionBarMenuOnItemClick() {
            override fun onItemClick(id: Int) {
                when (id) {
                    -1 -> finishFragment()
                    1 -> pickFiles()
                    20 -> settingsDialog()
                    21 -> { PnVault.lock(); showGate() }
                }
            }
        })
        val fl = FrameLayout(context)
        fl.setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundWhite))
        root = fl
        fragmentView = fl
        showGate()
        return fl
    }

    private fun clearContent() {
        content?.let { root?.removeView(it) }
        content = null
    }

    private fun showGate() {
        val ctx = fragmentView?.context ?: return
        clearContent()
        actionBar.createMenu().clearItems()
        menuAdded = false
        actionBar.setSubtitle(null)
        val c = FrameLayout(ctx)
        content = c
        root?.addView(c, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT.toFloat()))
        if (PnVault.isUnlocked()) { showList(); return }
        val col = LinearLayout(ctx)
        col.orientation = LinearLayout.VERTICAL
        col.gravity = Gravity.CENTER_HORIZONTAL
        col.setPadding(AndroidUtilities.dp(28f), AndroidUtilities.dp(40f), AndroidUtilities.dp(28f), 0)
        val setup = !PnVault.hasPin()
        val title = TextView(ctx)
        title.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 20f)
        title.typeface = AndroidUtilities.bold()
        title.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText))
        title.gravity = Gravity.CENTER
        title.text = if (setup) PnTx.t("Create a vault PIN", "أنشئ رمز PIN للخزنة") else PnTx.t("Enter the vault PIN", "أدخل رمز PIN للخزنة")
        col.addView(title)
        val note = TextView(ctx)
        note.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14f)
        note.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText))
        note.gravity = Gravity.CENTER
        note.setLineSpacing(AndroidUtilities.dp(2f).toFloat(), 1f)
        note.setPadding(0, AndroidUtilities.dp(10f), 0, AndroidUtilities.dp(20f))
        note.text = if (setup)
            PnTx.t("This PIN is separate from the app passcode. Files are encrypted on this phone. Clearing app data, uninstalling or resetting the phone deletes the vault and it cannot be recovered. A forgotten PIN cannot be reset.",
                "هذا الرمز مستقل عن رمز قفل التطبيق. الملفات مشفّرة على هذا الهاتف. مسح بيانات التطبيق أو حذفه أو إعادة ضبط الهاتف يحذف الخزنة ولا يمكن استرجاعها. لا يمكن إعادة تعيين الرمز إذا نُسي.")
        else ""
        col.addView(note)
        val pin = EditText(ctx)
        pin.inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
        pin.hint = PnTx.t("PIN (4 to 12 digits)", "الرمز (4 إلى 12 رقما)")
        pin.gravity = Gravity.CENTER
        pin.filters = arrayOf(android.text.InputFilter.LengthFilter(12))
        stylePin(pin)
        col.addView(pin, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        var pin2: EditText? = null
        if (setup) {
            val p2 = EditText(ctx)
            p2.inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
            p2.hint = PnTx.t("Repeat the PIN", "أعد كتابة الرمز")
            p2.gravity = Gravity.CENTER
            p2.filters = arrayOf(android.text.InputFilter.LengthFilter(12))
            stylePin(p2)
            col.addView(p2, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            pin2 = p2
        }
        val msg = TextView(ctx)
        msg.setTextColor(Theme.getColor(Theme.key_text_RedRegular))
        msg.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14f)
        msg.gravity = Gravity.CENTER
        msg.setPadding(0, AndroidUtilities.dp(8f), 0, 0)
        col.addView(msg)
        val ok = Button(ctx)
        styleMainButton(ok)
        ok.text = if (setup) PnTx.t("Create vault", "إنشاء الخزنة") else PnTx.t("Unlock", "فتح")
        ok.setOnClickListener {
            val p = pin.text.toString()
            if (p.length < 4) { msg.text = PnTx.t("PIN must be at least 4 digits", "الرمز 4 أرقام على الأقل"); return@setOnClickListener }
            if (setup) {
                if (p != pin2?.text.toString()) { msg.text = PnTx.t("The two PINs do not match", "الرمزان غير متطابقين"); return@setOnClickListener }
                if (PnVault.setupPin(p)) showGate() else msg.text = PnTx.t("Could not create the vault on this phone", "تعذر إنشاء الخزنة على هذا الهاتف")
            } else {
                when (PnVault.unlockWithPin(p)) {
                    0 -> showGate()
                    1 -> { msg.text = PnTx.t("Wrong PIN", "رمز خاطئ"); pin.setText("") }
                    2 -> msg.text = PnTx.t("Too many attempts. Try again in ${PnVault.lockedForMs() / 1000 + 1} s", "محاولات كثيرة. حاول بعد ${PnVault.lockedForMs() / 1000 + 1} ثانية")
                    else -> msg.text = PnTx.t("Could not unlock the vault", "تعذر فتح الخزنة")
                }
            }
        }
        col.addView(ok, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, AndroidUtilities.dp(48f)).also { it.topMargin = AndroidUtilities.dp(16f) })
        if (!setup && PnVault.biometricOn()) {
            val bio = Button(ctx)
            styleTextButton(bio)
            bio.text = PnTx.t("Use biometrics", "استخدام البصمة")
            bio.setOnClickListener { promptBiometric { showGate() } }
            col.addView(bio, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, AndroidUtilities.dp(48f)).also { it.topMargin = AndroidUtilities.dp(8f) })
        }
        c.addView(col, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.TOP))
    }

    private fun stylePin(e: EditText) {
        e.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 22f)
        e.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText))
        e.setHintTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteHintText))
        e.letterSpacing = 0.15f
        e.setSingleLine(true)
        e.setPadding(0, AndroidUtilities.dp(12f), 0, AndroidUtilities.dp(12f))
        try {
            e.background?.mutate()?.setColorFilter(Theme.getColor(Theme.key_windowBackgroundWhiteInputField), android.graphics.PorterDuff.Mode.SRC_IN)
        } catch (_: Throwable) {}
    }

    private fun styleMainButton(b: Button) {
        b.isAllCaps = false
        b.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15f)
        b.typeface = AndroidUtilities.bold()
        b.setTextColor(Theme.getColor(Theme.key_featuredStickers_buttonText))
        b.stateListAnimator = null
        b.background = Theme.createSimpleSelectorRoundRectDrawable(AndroidUtilities.dp(8f), Theme.getColor(Theme.key_featuredStickers_addButton), Theme.getColor(Theme.key_featuredStickers_addButtonPressed))
    }

    private fun styleTextButton(b: Button) {
        b.isAllCaps = false
        b.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15f)
        b.stateListAnimator = null
        b.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlueText))
        b.background = Theme.getSelectorDrawable(false)
    }

    private fun promptBiometric(onOk: () -> Unit) {
        val act = LaunchActivity.instance ?: return
        try {
            if (BiometricManager.from(act).canAuthenticate(BiometricManager.Authenticators.BIOMETRIC_WEAK) != BiometricManager.BIOMETRIC_SUCCESS) {
                android.widget.Toast.makeText(act, PnTx.t("Biometrics are not available", "البصمة غير متاحة"), android.widget.Toast.LENGTH_SHORT).show()
                return
            }
            val p = BiometricPrompt(act, ContextCompat.getMainExecutor(act), object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                    if (PnVault.unlockAfterBiometric()) onOk()
                }
            })
            val info = BiometricPrompt.PromptInfo.Builder()
                .setTitle(PnTx.t("Unlock the vault", "فتح الخزنة"))
                .setNegativeButtonText(PnTx.t("Use PIN", "استخدام الرمز"))
                .setAllowedAuthenticators(BiometricManager.Authenticators.BIOMETRIC_WEAK)
                .build()
            p.authenticate(info)
        } catch (e: Throwable) {
            android.util.Log.e("PnVault", "biometric failed", e)
        }
    }

    private fun showList() {
        val ctx = fragmentView?.context ?: return
        val c = content ?: return
        if (!menuAdded) {
            val menu = actionBar.createMenu()
            menu.addItem(1, R.drawable.msg_add)
            val more = menu.addItem(2, R.drawable.ic_ab_other)
            more.addSubItem(20, R.drawable.msg_settings, PnTx.t("Settings", "الإعدادات"))
            more.addSubItem(21, R.drawable.msg_archive, PnTx.t("Lock now", "قفل الآن"))
            menuAdded = true
        }
        val col = LinearLayout(ctx)
        col.orientation = LinearLayout.VERTICAL
        val tabs = LinearLayout(ctx)
        tabs.orientation = LinearLayout.HORIZONTAL
        val tabDefs = listOf("all" to PnTx.t("All", "الكل"), "photo" to PnTx.t("Photos", "صور"), "video" to PnTx.t("Videos", "فيديو"), "audio" to PnTx.t("Audio", "صوت"), "doc" to PnTx.t("Files", "ملفات"))
        val tabViews = ArrayList<TextView>()
        for ((k, label) in tabDefs) {
            val t = TextView(ctx)
            t.text = label
            t.gravity = Gravity.CENTER
            t.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14f)
            t.setPadding(AndroidUtilities.dp(6f), AndroidUtilities.dp(12f), AndroidUtilities.dp(6f), AndroidUtilities.dp(12f))
            t.tag = k
            t.setOnClickListener { filter = k; refresh(); for (v in tabViews) styleTab(v) }
            tabViews.add(t)
            tabs.addView(t, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        }
        for (v in tabViews) styleTab(v)
        col.addView(tabs)
        val div = View(ctx)
        div.setBackgroundColor(Theme.getColor(Theme.key_divider))
        col.addView(div, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1))
        val info = TextView(ctx)
        info.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13f)
        info.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlueHeader))
        info.typeface = AndroidUtilities.bold()
        info.setPadding(AndroidUtilities.dp(20f), AndroidUtilities.dp(14f), AndroidUtilities.dp(20f), AndroidUtilities.dp(6f))
        infoView = info
        col.addView(info)
        val rv = RecyclerView(ctx)
        rv.layoutManager = LinearLayoutManager(ctx)
        rv.adapter = Adapter()
        list = rv
        col.addView(rv, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        c.addView(col, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT.toFloat()))
        val e = TextView(ctx)
        e.text = PnTx.t("The vault is empty.\nLong-press a photo, video or file in any chat and choose Save to vault, or tap + to add from the phone.",
            "الخزنة فارغة.\nاضغط مطولا على صورة أو فيديو أو ملف في أي محادثة واختر حفظ في الخزنة، أو اضغط + للإضافة من الهاتف.")
        e.gravity = Gravity.CENTER
        e.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15f)
        e.setLineSpacing(AndroidUtilities.dp(3f).toFloat(), 1f)
        e.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText))
        e.setPadding(AndroidUtilities.dp(32f), 0, AndroidUtilities.dp(32f), 0)
        empty = e
        c.addView(e, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER))
        refresh()
    }

    private fun styleTab(t: TextView) {
        val on = t.tag == filter
        t.setTextColor(if (on) Theme.getColor(Theme.key_windowBackgroundWhiteBlueText) else Theme.getColor(Theme.key_windowBackgroundWhiteGrayText))
        t.typeface = if (on) AndroidUtilities.bold() else android.graphics.Typeface.DEFAULT
    }

    private fun refresh() {
        if (!PnVault.isUnlocked()) return
        val all = PnVault.list()
        shown = if (filter == "all") all else all.filter { it.kind == filter }
        list?.adapter?.notifyDataSetChanged()
        empty?.visibility = if (all.isEmpty()) View.VISIBLE else View.GONE
        infoView?.text = PnTx.t("${all.size} files, ${PnTx.size(PnVault.totalBytes())}. Encrypted on this phone, not backed up.", "${all.size} ملف، ${PnTx.size(PnVault.totalBytes())}. مشفّرة على هذا الهاتف وبدون نسخ احتياطي.")
    }

    // ---- actions ----
    private fun openEntry(e: PnVault.Entry) {
        val act = parentActivity ?: return
        childOpen = true
        if (e.kind == "photo" || e.kind == "video" || e.kind == "audio") {
            val same = shown.filter { it.kind == e.kind }
            val items = same.map { PnMediaFragment.Item(it.name, it.kind, null, it.id) }
            presentFragment(PnMediaFragment(items, same.indexOfFirst { it.id == e.id }.coerceAtLeast(0), true))
            return
        }
        Thread {
            try {
                val f = PnVault.toTemp(e)
                AndroidUtilities.runOnUIThread {
                    if (!PnOpen.open(this, f, e.name, e.mime, false)) {
                        PnOpen.openExternal(act, f, e.mime.ifEmpty { null })
                    }
                }
            } catch (ex: Throwable) {
                android.util.Log.e("PnVault", "open failed", ex)
                AndroidUtilities.runOnUIThread { android.widget.Toast.makeText(act, PnTx.t("Could not open this file", "تعذر فتح الملف"), android.widget.Toast.LENGTH_SHORT).show() }
            }
        }.start()
    }

    private fun entryMenu(e: PnVault.Entry) {
        val act = parentActivity ?: return
        val labels = arrayOf<CharSequence>(
            PnTx.t("Open", "فتح"), PnTx.t("Rename", "إعادة تسمية"), PnTx.t("Share", "مشاركة"),
            PnTx.t("Save to phone (Downloads)", "حفظ في الهاتف (التنزيلات)"), PnTx.t("Delete from vault", "حذف من الخزنة")
        )
        val b = AlertDialog.Builder(act)
        b.setTitle(e.name)
        b.setItems(labels) { _, which ->
            when (which) {
                0 -> openEntry(e)
                1 -> rename(e)
                2 -> Thread {
                    try {
                        val f = PnVault.toTemp(e)
                        AndroidUtilities.runOnUIThread { PnOpen.share(act, f, e.mime.ifEmpty { null }) }
                    } catch (_: Throwable) {}
                }.start()
                3 -> exportToDownloads(e)
                4 -> {
                    val d = AlertDialog.Builder(act)
                    d.setTitle(PnTx.t("Delete from vault?", "حذف من الخزنة؟"))
                    d.setMessage(PnTx.t("The encrypted copy is deleted permanently. The original in the chat is not touched.", "تُحذف النسخة المشفّرة نهائيا. الأصل في المحادثة لا يتأثر."))
                    d.setPositiveButton(PnTx.t("Delete", "حذف")) { _, _ -> PnVault.remove(e.id); refresh() }
                    d.setNegativeButton(PnTx.t("Cancel", "إلغاء"), null)
                    showDialog(d.create())
                }
            }
        }
        showDialog(b.create())
    }

    private fun rename(e: PnVault.Entry) {
        val act = parentActivity ?: return
        val et = EditText(act)
        et.setText(e.name)
        val b = AlertDialog.Builder(act)
        b.setTitle(PnTx.t("Rename", "إعادة تسمية"))
        b.setView(et)
        b.setPositiveButton(PnTx.t("Save", "حفظ")) { _, _ ->
            val n = et.text.toString().trim()
            if (n.isNotEmpty()) { PnVault.rename(e.id, n); refresh() }
        }
        b.setNegativeButton(PnTx.t("Cancel", "إلغاء"), null)
        showDialog(b.create())
    }

    private fun exportToDownloads(e: PnVault.Entry) {
        val act = parentActivity ?: return
        Thread {
            var ok = true
            try {
                val r = PnVault.reader(e.id)
                try {
                    if (android.os.Build.VERSION.SDK_INT >= 29) {
                        val cv = android.content.ContentValues()
                        cv.put(android.provider.MediaStore.Downloads.DISPLAY_NAME, e.name)
                        if (e.mime.isNotEmpty()) cv.put(android.provider.MediaStore.Downloads.MIME_TYPE, e.mime)
                        val uri = act.contentResolver.insert(android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv)!!
                        act.contentResolver.openOutputStream(uri)!!.use { o -> r.stream().copyTo(o) }
                    } else {
                        val dir = android.os.Environment.getExternalStoragePublicDirectory(android.os.Environment.DIRECTORY_DOWNLOADS)
                        dir.mkdirs()
                        File(dir, e.name.replace('/', '_')).outputStream().use { o -> r.stream().copyTo(o) }
                    }
                } finally { r.close() }
            } catch (ex: Throwable) {
                android.util.Log.e("PnVault", "export failed", ex)
                ok = false
            }
            AndroidUtilities.runOnUIThread {
                android.widget.Toast.makeText(act, if (ok) PnTx.t("Saved to Downloads", "تم الحفظ في التنزيلات") else PnTx.t("Could not save the file", "تعذر حفظ الملف"), android.widget.Toast.LENGTH_SHORT).show()
            }
        }.start()
    }

    private fun pickFiles() {
        try {
            val i = Intent(Intent.ACTION_OPEN_DOCUMENT)
            i.addCategory(Intent.CATEGORY_OPENABLE)
            i.type = "*/*"
            i.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
            startActivityForResult(i, 9301)
        } catch (e: Throwable) {
            android.util.Log.e("PnVault", "picker failed", e)
        }
    }

    override fun onActivityResultFragment(requestCode: Int, resultCode: Int, data: Intent?) {
        if (requestCode != 9301 || resultCode != Activity.RESULT_OK || data == null) return
        val act = parentActivity ?: return
        val uris = ArrayList<android.net.Uri>()
        data.data?.let { uris.add(it) }
        data.clipData?.let { cd -> for (k in 0 until cd.itemCount) uris.add(cd.getItemAt(k).uri) }
        Thread {
            var n = 0
            for (u in uris) {
                try {
                    var name = "file"
                    act.contentResolver.query(u, null, null, null, null)?.use { c ->
                        val ix = c.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                        if (ix >= 0 && c.moveToFirst()) name = c.getString(ix) ?: "file"
                    }
                    val tmp = File(PnVault.tmpDir(), "in_" + System.nanoTime())
                    act.contentResolver.openInputStream(u)!!.use { i -> tmp.outputStream().use { o -> i.copyTo(o) } }
                    try { PnVault.addFile(tmp, name, act.contentResolver.getType(u), "") ; n++ } finally { tmp.delete() }
                } catch (ex: Throwable) {
                    android.util.Log.e("PnVault", "import failed", ex)
                }
            }
            AndroidUtilities.runOnUIThread {
                refresh()
                android.widget.Toast.makeText(act, PnTx.t("Added $n of ${uris.size}", "أُضيف $n من ${uris.size}"), android.widget.Toast.LENGTH_SHORT).show()
            }
        }.start()
    }

    private fun settingsDialog() {
        val act = parentActivity ?: return
        val sw = listOf("pdf" to PnTx.t("PDF viewer", "عارض PDF"), "text" to PnTx.t("Text viewer", "عارض النصوص"), "zip" to PnTx.t("ZIP viewer", "عارض ZIP"), "vault" to PnTx.t("Save to vault option in chats", "خيار الحفظ في الخزنة داخل المحادثات"))
        val labels = ArrayList<CharSequence>()
        labels.add(PnTx.t("Biometric unlock: ", "الفتح بالبصمة: ") + (if (PnVault.biometricOn()) PnTx.t("on", "مفعّل") else PnTx.t("off", "معطّل")))
        labels.add(PnTx.t("Change PIN", "تغيير الرمز"))
        for ((k, l) in sw) labels.add(l + ": " + (if (PnVault.switchOn(k)) PnTx.t("on", "مفعّل") else PnTx.t("off", "معطّل")))
        val b = AlertDialog.Builder(act)
        b.setTitle(PnTx.t("Vault settings", "إعدادات الخزنة"))
        b.setItems(labels.toTypedArray()) { _, which ->
            when {
                which == 0 -> {
                    if (PnVault.biometricOn()) { PnVault.setBiometric(false); settingsDialog() }
                    else promptBiometric { PnVault.setBiometric(true); settingsDialog() }
                }
                which == 1 -> changePin()
                else -> { val k = sw[which - 2].first; PnVault.setSwitch(k, !PnVault.switchOn(k)); settingsDialog() }
            }
        }
        showDialog(b.create())
    }

    private fun changePin() {
        val act = parentActivity ?: return
        val old = EditText(act)
        old.inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
        old.hint = PnTx.t("Current PIN", "الرمز الحالي")
        val nw = EditText(act)
        nw.inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
        nw.hint = PnTx.t("New PIN (4 to 12 digits)", "الرمز الجديد (4 إلى 12 رقما)")
        val l = LinearLayout(act)
        l.orientation = LinearLayout.VERTICAL
        l.setPadding(AndroidUtilities.dp(20f), 0, AndroidUtilities.dp(20f), 0)
        l.addView(old)
        l.addView(nw)
        val b = AlertDialog.Builder(act)
        b.setTitle(PnTx.t("Change PIN", "تغيير الرمز"))
        b.setView(l)
        b.setPositiveButton(PnTx.t("Change", "تغيير")) { _, _ ->
            val r = PnVault.changePin(old.text.toString(), nw.text.toString())
            android.widget.Toast.makeText(act, if (r) PnTx.t("PIN changed", "تم تغيير الرمز") else PnTx.t("Could not change the PIN (check the current PIN)", "تعذر تغيير الرمز (تحقق من الرمز الحالي)"), android.widget.Toast.LENGTH_LONG).show()
        }
        b.setNegativeButton(PnTx.t("Cancel", "إلغاء"), null)
        showDialog(b.create())
    }

    private inner class Adapter : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
        override fun getItemCount(): Int = shown.size
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            val c = parent.context
            val row = LinearLayout(c)
            row.orientation = LinearLayout.HORIZONTAL
            row.gravity = Gravity.CENTER_VERTICAL
            row.layoutParams = RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            row.setPadding(AndroidUtilities.dp(20f), AndroidUtilities.dp(8f), AndroidUtilities.dp(20f), AndroidUtilities.dp(8f))
            row.background = Theme.getSelectorDrawable(false)
            val iv = ImageView(c)
            iv.clipToOutline = true
            iv.outlineProvider = object : android.view.ViewOutlineProvider() {
                override fun getOutline(v: View, o: android.graphics.Outline) { o.setRoundRect(0, 0, v.width, v.height, AndroidUtilities.dp(8f).toFloat()) }
            }
            iv.scaleType = ImageView.ScaleType.CENTER_CROP
            iv.setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundGray))
            row.addView(iv, LinearLayout.LayoutParams(AndroidUtilities.dp(56f), AndroidUtilities.dp(56f)))
            val col = LinearLayout(c)
            col.orientation = LinearLayout.VERTICAL
            col.setPadding(AndroidUtilities.dp(14f), 0, 0, 0)
            val a = TextView(c)
            a.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 16f)
            a.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText))
            a.maxLines = 1
            a.ellipsize = android.text.TextUtils.TruncateAt.MIDDLE
            val b = TextView(c)
            b.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13f)
            b.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText))
            col.addView(a)
            col.addView(b)
            row.addView(col, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            return object : RecyclerView.ViewHolder(row) {}
        }

        override fun onBindViewHolder(h: RecyclerView.ViewHolder, pos: Int) {
            val e = shown[pos]
            val row = h.itemView as LinearLayout
            val iv = row.getChildAt(0) as ImageView
            val col = row.getChildAt(1) as LinearLayout
            (col.getChildAt(0) as TextView).text = e.name
            val d = java.text.DateFormat.getDateInstance(java.text.DateFormat.MEDIUM).format(java.util.Date(e.added))
            (col.getChildAt(1) as TextView).text = PnTx.size(e.size) + "  " + d
            val bmp = PnVault.thumbBitmap(e)
            if (bmp != null) iv.setImageBitmap(bmp) else iv.setImageDrawable(null)
            row.setOnClickListener { openEntry(e) }
            row.setOnLongClickListener { entryMenu(e); true }
        }
    }
}
