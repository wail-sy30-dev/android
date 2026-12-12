package desu.inugram.ui.settings

import android.content.Context
import android.content.Intent
import android.view.View
import android.webkit.MimeTypeMap
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.FileProvider
import androidx.recyclerview.widget.RecyclerView
import desu.inugram.helpers.accountbackup.AccountBackup
import org.telegram.messenger.AndroidUtilities.dp
import org.telegram.messenger.ApplicationLoader
import org.telegram.messenger.LocaleController
import org.telegram.messenger.R
import org.telegram.ui.ActionBar.AlertDialog
import org.telegram.ui.ActionBar.Theme
import org.telegram.ui.Components.LayoutHelper
import org.telegram.ui.Components.RecyclerListView
import org.telegram.ui.Components.UItem
import org.telegram.ui.Components.UniversalAdapter
import org.telegram.ui.Components.UniversalRecyclerView
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

internal object BackupFormat {
    fun unesc(s: String): String {
        val sb = StringBuilder()
        var i = 0
        while (i < s.length) {
            val c = s[i]
            if (c == '\\' && i + 1 < s.length) {
                when (s[i + 1]) {
                    'n' -> sb.append('\n')
                    't' -> sb.append('\t')
                    else -> sb.append(s[i + 1])
                }
                i += 2
            } else {
                sb.append(c)
                i++
            }
        }
        return sb.toString()
    }

    fun rows(file: File): List<List<String>> =
        if (!file.exists()) emptyList() else file.readLines(Charsets.UTF_8).filter { it.isNotEmpty() }.map { it.split("\t") }

    fun date(seconds: Long, pattern: String = "yyyy-MM-dd HH:mm"): String =
        SimpleDateFormat(pattern, Locale.getDefault()).format(Date(seconds * 1000L))
}

class BackupMessageCell(context: Context) : LinearLayout(context) {
    private val head = TextView(context)
    private val body = TextView(context)

    init {
        orientation = VERTICAL
        layoutParams = RecyclerView.LayoutParams(RecyclerView.LayoutParams.MATCH_PARENT, RecyclerView.LayoutParams.WRAP_CONTENT)
        setPadding(dp(18f), dp(8f), dp(18f), dp(8f))
        head.textSize = 13f
        head.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlueText))
        body.textSize = 16f
        body.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText))
        addView(head, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT))
        addView(body, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT))
    }

    fun set(headText: CharSequence?, bodyText: CharSequence?) {
        head.text = headText
        body.text = bodyText
        body.visibility = if (bodyText.isNullOrEmpty()) GONE else VISIBLE
    }

    class Factory : UItem.UItemFactory<BackupMessageCell>() {
        override fun createView(
            context: Context,
            listView: RecyclerListView?,
            currentAccount: Int,
            classGuid: Int,
            resourcesProvider: Theme.ResourcesProvider?,
        ): BackupMessageCell = BackupMessageCell(context)

        override fun bindView(view: View, item: UItem, divider: Boolean, adapter: UniversalAdapter?, listView: UniversalRecyclerView?) {
            view.id = item.id
            (view as BackupMessageCell).set(item.text, item.subtext)
        }

        companion object {
            private var ready = false

            @JvmStatic
            fun of(id: Int, head: CharSequence, body: CharSequence): UItem {
                if (!ready) {
                    UItem.UItemFactory.setup(Factory())
                    ready = true
                }
                return UItem.ofFactory(Factory::class.java).also {
                    it.id = id
                    it.text = head
                    it.subtext = body
                }
            }
        }
    }
}

class SavedBackupsActivity : SettingsPageActivity() {
    override fun getTitle(): CharSequence = LocaleController.getString(R.string.InuAcctBackupSaved)

    private var dirs: List<File> = emptyList()

    override fun onResume() {
        super.onResume()
        listView?.adapter?.update(true)
    }

    override fun fillItems(items: ArrayList<UItem>, adapter: UniversalAdapter) {
        dirs = AccountBackup.list()
        if (dirs.isEmpty()) {
            items.add(UItem.asShadow(LocaleController.getString(R.string.InuAcctBackupEmpty)))
            return
        }
        for ((i, dir) in dirs.withIndex()) {
            val meta = BackupFormat.rows(File(dir, "meta.tsv")).firstOrNull() ?: continue
            val label = BackupFormat.unesc(meta.getOrElse(0) { dir.name })
            val at = (meta.getOrNull(2)?.toLongOrNull() ?: 0L) / 1000L
            val info = BackupFormat.date(at) + " · " +
                LocaleController.formatString(R.string.InuAcctBackupCounts, meta.getOrElse(4) { "0" }.toIntOrNull() ?: 0, meta.getOrElse(5) { "0" }.toIntOrNull() ?: 0)
            items.add(mkTwoLineEntry(BASE + i, R.drawable.entiny_profile_accounts, label, info, true))
        }
        items.add(UItem.asShadow(LocaleController.getString(R.string.InuAcctBackupViewOnly)))
    }

    override fun onClick(item: UItem, view: View, position: Int, x: Float, y: Float) {
        val idx = item.id - BASE
        if (idx in dirs.indices) presentFragment(BackupChatsActivity(dirs[idx]))
    }

    companion object {
        private const val BASE = 100000
    }
}

class BackupChatsActivity(private val dir: File) : SettingsPageActivity() {
    override fun getTitle(): CharSequence {
        val meta = BackupFormat.rows(File(dir, "meta.tsv")).firstOrNull()
        return meta?.getOrNull(0)?.let { BackupFormat.unesc(it) } ?: dir.name
    }

    private class Row(val did: Long, val kind: String, val title: String, val count: Int, val last: Long, val media: Int)

    private var rows: List<Row> = emptyList()

    override fun fillItems(items: ArrayList<UItem>, adapter: UniversalAdapter) {
        rows = BackupFormat.rows(File(dir, "dialogs.tsv")).mapNotNull { r ->
            val did = r.getOrNull(0)?.toLongOrNull() ?: return@mapNotNull null
            Row(
                did,
                r.getOrElse(1) { "" },
                BackupFormat.unesc(r.getOrElse(2) { did.toString() }),
                r.getOrNull(3)?.toIntOrNull() ?: 0,
                r.getOrNull(4)?.toLongOrNull() ?: 0L,
                r.getOrNull(5)?.toIntOrNull() ?: 0,
            )
        }.sortedByDescending { it.last }
        val sections = listOf(
            AccountBackup.KIND_PRIVATE to R.string.InuAcctBackupPrivate,
            AccountBackup.KIND_GROUP to R.string.InuAcctBackupGroups,
            AccountBackup.KIND_CHANNEL to R.string.InuAcctBackupChannels,
        )
        for ((kind, titleRes) in sections) {
            val part = rows.withIndex().filter { it.value.kind == kind }
            if (part.isEmpty()) continue
            items.add(UItem.asHeader(LocaleController.getString(titleRes)))
            for ((i, r) in part) {
                items.add(mkSubPageButton(BASE + i, r.title, r.count.toString()))
            }
            items.add(UItem.asShadow(null))
        }
        items.add(UItem.asButton(BUTTON_DELETE, LocaleController.getString(R.string.InuAcctBackupDelete)))
        items.add(UItem.asShadow(null))
    }

    override fun onClick(item: UItem, view: View, position: Int, x: Float, y: Float) {
        if (item.id == BUTTON_DELETE) {
            val ctx = parentActivity ?: return
            AlertDialog.Builder(ctx)
                .setTitle(LocaleController.getString(R.string.InuAcctBackupDelete))
                .setMessage(LocaleController.getString(R.string.InuAcctBackupDeleteConfirm))
                .setPositiveButton(LocaleController.getString(R.string.Delete)) { _, _ ->
                    dir.deleteRecursively()
                    finishFragment()
                }
                .setNegativeButton(LocaleController.getString(R.string.Cancel), null)
                .show()
            return
        }
        val idx = item.id - BASE
        if (idx in rows.indices) presentFragment(BackupMessagesActivity(dir, rows[idx].did, rows[idx].title))
    }

    companion object {
        private const val BASE = 100000
        private const val BUTTON_DELETE = 99999
    }
}

class BackupMessagesActivity(private val dir: File, private val did: Long, private val chatTitle: String) : SettingsPageActivity() {
    override fun getTitle(): CharSequence = chatTitle

    private var media: List<String> = emptyList()

    override fun fillItems(items: ArrayList<UItem>, adapter: UniversalAdapter) {
        val rows = BackupFormat.rows(File(dir, "chat_$did.tsv"))
        val files = ArrayList<String>(rows.size)
        for ((i, r) in rows.withIndex()) {
            val date = BackupFormat.date(r.getOrNull(1)?.toLongOrNull() ?: 0L)
            val sender = BackupFormat.unesc(r.getOrElse(3) { "" })
            val kind = r.getOrElse(4) { "" }
            val rel = BackupFormat.unesc(r.getOrElse(5) { "" })
            val text = BackupFormat.unesc(r.getOrElse(6) { "" })
            val head = if (sender.isEmpty()) date else "$sender · $date"
            val mediaLine = when {
                rel.isNotEmpty() -> "[" + kind + "] " + LocaleController.getString(R.string.InuAcctBackupTapOpen)
                kind.isNotEmpty() -> "[" + kind + "] " + LocaleController.getString(R.string.InuAcctBackupMediaMissing)
                else -> ""
            }
            val body = if (mediaLine.isEmpty()) text else if (text.isEmpty()) mediaLine else text + "\n" + mediaLine
            items.add(BackupMessageCell.Factory.of(BASE + i, head, body))
            files.add(rel)
        }
        media = files
        if (rows.isEmpty()) items.add(UItem.asShadow(LocaleController.getString(R.string.InuAcctBackupEmpty)))
    }

    override fun onClick(item: UItem, view: View, position: Int, x: Float, y: Float) {
        val idx = item.id - BASE
        val rel = media.getOrNull(idx) ?: return
        if (rel.isEmpty()) return
        val file = File(dir, rel)
        val ctx = parentActivity ?: return
        if (!file.exists()) return
        try {
            val uri = FileProvider.getUriForFile(ctx, ApplicationLoader.getApplicationId() + ".provider", file)
            val ext = file.extension.lowercase(Locale.US)
            val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "*/*"
            val intent = Intent(Intent.ACTION_VIEW)
            intent.setDataAndType(uri, mime)
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            ctx.startActivity(Intent.createChooser(intent, chatTitle))
        } catch (_: Throwable) {
        }
    }

    companion object {
        private const val BASE = 100000
    }
}
