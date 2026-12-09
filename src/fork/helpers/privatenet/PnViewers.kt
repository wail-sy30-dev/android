package desu.inugram.helpers.privatenet

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.text.Spannable
import android.text.SpannableString
import android.text.style.BackgroundColorSpan
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.FileProvider
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import org.telegram.messenger.AndroidUtilities
import org.telegram.messenger.ApplicationLoader
import org.telegram.messenger.R
import org.telegram.ui.ActionBar.ActionBar
import org.telegram.ui.ActionBar.ActionBarMenuItem
import org.telegram.ui.ActionBar.AlertDialog
import org.telegram.ui.ActionBar.BaseFragment
import org.telegram.ui.ActionBar.Theme
import org.telegram.ui.Components.LayoutHelper
import java.io.File
import java.util.zip.ZipFile

/** English / Arabic text helper (the fork keeps these strings in code, like PnUi). */
object PnTx {
    @JvmStatic fun ar(): Boolean = java.util.Locale.getDefault().language == "ar"
    @JvmStatic fun t(en: String, arabic: String): String = if (ar()) arabic else en
    fun size(b: Long): String = when {
        b < 1024 -> "$b B"
        b < 1024 * 1024 -> "${b / 1024} KB"
        b < 1024L * 1024 * 1024 -> String.format(java.util.Locale.US, "%.1f MB", b / 1048576.0)
        else -> String.format(java.util.Locale.US, "%.2f GB", b / 1073741824.0)
    }
}

object PnOpen {
    private val textExt = setOf("txt", "log", "md", "json", "xml", "csv", "tsv", "ini", "conf", "cfg", "yml", "yaml", "html", "htm", "css", "js", "java", "kt", "py", "c", "h", "cpp", "sh", "srt", "vtt", "sql", "properties", "rtf", "tex", "gradle", "toml", "bat", "lrc", "gpx", "kml")

    fun ext(name: String?): String {
        val n = name ?: return ""
        val i = n.lastIndexOf('.')
        return if (i < 0) "" else n.substring(i + 1).lowercase()
    }

    /** pdf, text, zip or "" when the in-app viewers do not handle it. */
    fun docKind(name: String?, mime: String?): String {
        val e = ext(name)
        val m = (mime ?: "").lowercase()
        return when {
            e == "pdf" || m == "application/pdf" -> "pdf"
            e == "zip" || m == "application/zip" || m == "application/x-zip-compressed" -> "zip"
            e in textExt || (m.startsWith("text/") && e != "vcf") -> "text"
            else -> ""
        }
    }

    /** Opens a plain file in the right in-app viewer. Returns false when no viewer handles it. */
    fun open(parent: BaseFragment, f: File, name: String, mime: String?, restrict: Boolean, tempOwned: Boolean = false): Boolean {
        return try {
            when (docKind(name, mime)) {
                "pdf" -> if (PnVault.switchOn("pdf")) { parent.presentFragment(PnPdfFragment(f, name, !restrict)); true } else false
                "text" -> if (PnVault.switchOn("text")) { parent.presentFragment(PnTextFragment(f, name, !restrict)); true } else false
                "zip" -> if (PnVault.switchOn("zip")) { parent.presentFragment(PnZipFragment(f, name, !restrict)); true } else false
                else -> {
                    val k = PnVault.kindOf(mime, name)
                    if (k == "photo" || k == "video" || k == "audio") {
                        parent.presentFragment(PnMediaFragment(listOf(PnMediaFragment.Item(name, k, f, null)), 0, !restrict)); true
                    } else false
                }
            }
        } catch (e: Throwable) {
            android.util.Log.e("PnOpen", "open failed", e)
            false
        }
    }

    fun share(act: Activity, f: File, mime: String?) {
        try {
            val i = Intent(Intent.ACTION_SEND)
            i.type = if (mime.isNullOrEmpty()) "*/*" else mime
            i.putExtra(Intent.EXTRA_STREAM, FileProvider.getUriForFile(act, ApplicationLoader.getApplicationId() + ".provider", f))
            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            act.startActivity(Intent.createChooser(i, null))
        } catch (e: Throwable) {
            android.widget.Toast.makeText(act, PnTx.t("Could not share this file", "تعذرت مشاركة الملف"), android.widget.Toast.LENGTH_SHORT).show()
        }
    }

    fun openExternal(act: Activity, f: File, mime: String?) {
        try {
            val i = Intent(Intent.ACTION_VIEW)
            i.setDataAndType(FileProvider.getUriForFile(act, ApplicationLoader.getApplicationId() + ".provider", f), if (mime.isNullOrEmpty()) "*/*" else mime)
            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            act.startActivity(i)
        } catch (e: Throwable) {
            android.widget.Toast.makeText(act, PnTx.t("No app can open this file", "لا يوجد تطبيق لفتح هذا الملف"), android.widget.Toast.LENGTH_SHORT).show()
        }
    }
}

/** Bottom search bar shared by the PDF and text viewers: counter plus previous and next. */
class PnSearchBar(ctx: Context, val onPrev: () -> Unit, val onNext: () -> Unit) : LinearLayout(ctx) {
    private val label = TextView(ctx)

    init {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundWhite))
        label.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15f)
        label.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText))
        label.setPadding(AndroidUtilities.dp(16f), 0, 0, 0)
        addView(label, LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        for (up in listOf(true, false)) {
            val b = ImageView(ctx)
            b.setImageResource(if (up) R.drawable.msg_go_up else R.drawable.msg_go_down)
            b.setColorFilter(Theme.getColor(Theme.key_windowBackgroundWhiteGrayIcon))
            b.scaleType = ImageView.ScaleType.CENTER
            b.setOnClickListener { if (up) onPrev() else onNext() }
            addView(b, LayoutParams(AndroidUtilities.dp(52f), AndroidUtilities.dp(48f)))
        }
        visibility = View.GONE
    }

    fun setState(pos: Int, total: Int, searching: Boolean) {
        label.text = when {
            total == 0 && searching -> PnTx.t("Searching…", "جارٍ البحث…")
            total == 0 -> PnTx.t("No results", "لا نتائج")
            searching -> "${pos + 1} / $total…"
            else -> "${pos + 1} / $total"
        }
    }
}

/** Telegram-style PDF viewer: zoom, page navigation, in-file search, share. */
class PnPdfFragment(private val file: File, private val title: String, private val canShare: Boolean) : BaseFragment() {
    private var pd: PnPdfDoc? = null
    private var view: PnPdfView? = null
    private var root: FrameLayout? = null
    private var bar: PnSearchBar? = null
    private val hits = ArrayList<PnPdfHit>()
    private var cur = 0
    private var searching = false
    private var searchRun: Runnable? = null
    private var lastQuery = ""

    override fun onFragmentCreate(): Boolean {
        PnVault.retain()
        return super.onFragmentCreate()
    }

    override fun onFragmentDestroy() {
        super.onFragmentDestroy()
        view?.release()
        pd?.close()
        pd = null
        PnVault.release()
    }

    override fun createView(context: Context): View {
        actionBar.setBackButtonImage(R.drawable.ic_ab_back)
        actionBar.setAllowOverlayTitle(true)
        actionBar.setTitle(title)
        val menu = actionBar.createMenu()
        val search = menu.addItem(1, R.drawable.msg_search).setIsSearchField(true).setActionBarMenuItemSearchListener(object : ActionBarMenuItem.ActionBarMenuItemSearchListener() {
            override fun onSearchCollapse() { clearSearch() }
            override fun onTextChanged(editText: EditText) {
                val q = editText.text.toString().trim()
                searchRun?.let { AndroidUtilities.cancelRunOnUIThread(it) }
                if (q.isEmpty()) { clearSearch(); return }
                val r = Runnable { runSearch(q) }
                searchRun = r
                AndroidUtilities.runOnUIThread(r, 450)
            }
            override fun onSearchPressed(editText: EditText) {
                val q = editText.text.toString().trim()
                if (q.isNotEmpty() && q != lastQuery) runSearch(q) else step(1)
            }
        })
        search.setSearchFieldHint(PnTx.t("Search in PDF", "بحث في الملف"))
        if (canShare) menu.addItem(2, R.drawable.msg_share)
        val more = menu.addItem(3, R.drawable.ic_ab_other)
        more.addSubItem(10, R.drawable.msg_go_down, PnTx.t("Go to page", "الانتقال إلى صفحة"))
        if (canShare) more.addSubItem(11, R.drawable.msg_openin, PnTx.t("Open in another app", "فتح في تطبيق آخر"))
        actionBar.setActionBarMenuOnItemClick(object : ActionBar.ActionBarMenuOnItemClick() {
            override fun onItemClick(id: Int) {
                when (id) {
                    -1 -> finishFragment()
                    2 -> parentActivity?.let { PnOpen.share(it, file, "application/pdf") }
                    10 -> askPage()
                    11 -> parentActivity?.let { PnOpen.openExternal(it, file, "application/pdf") }
                }
            }
        })
        val fl = FrameLayout(context)
        fl.setBackgroundColor(0xFF3A3A3A.toInt())
        root = fl
        fragmentView = fl
        openDoc(context, null)
        return fl
    }

    private fun openDoc(context: Context, password: String?) {
        try {
            val d = PnPdfDoc.open(context, file, password)
            pd = d
            val v = PnPdfView(context, d)
            view = v
            v.onPillTap = { askPage() }
            root?.addView(v, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT.toFloat()))
            val b = PnSearchBar(context, { step(-1) }, { step(1) })
            bar = b
            root?.addView(b, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT.toFloat(), 48f, Gravity.BOTTOM))
            actionBar.setSubtitle(PnTx.t("${d.pages} pages", "${d.pages} صفحة"))
        } catch (e: PnPdfDoc.Companion.OpenError) {
            if (e.password) askPassword(context, password != null) else showError(context, PnTx.t("This PDF could not be opened", "تعذر فتح ملف PDF هذا"))
        } catch (e: Throwable) {
            android.util.Log.e("PnPdf", "open failed", e)
            showError(context, PnTx.t("This PDF could not be opened", "تعذر فتح ملف PDF هذا"))
        }
    }

    private fun showError(context: Context, msg: String) {
        val t = TextView(context)
        t.text = msg
        t.setTextColor(Color.WHITE)
        t.gravity = Gravity.CENTER
        root?.addView(t, LayoutHelper.createFrame(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER))
    }

    private fun askPassword(context: Context, wrong: Boolean) {
        val act = parentActivity ?: return
        val et = EditText(act)
        et.inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
        val b = AlertDialog.Builder(act)
        b.setTitle(if (wrong) PnTx.t("Wrong password", "كلمة مرور خاطئة") else PnTx.t("Password required", "كلمة المرور مطلوبة"))
        b.setView(et)
        b.setPositiveButton(PnTx.t("Open", "فتح")) { _, _ -> openDoc(context, et.text.toString()) }
        b.setNegativeButton(PnTx.t("Cancel", "إلغاء")) { _, _ -> finishFragment() }
        showDialog(b.create())
    }

    private fun askPage() {
        val act = parentActivity ?: return
        val d = pd ?: return
        val et = EditText(act)
        et.inputType = android.text.InputType.TYPE_CLASS_NUMBER
        et.hint = "1 - ${d.pages}"
        val b = AlertDialog.Builder(act)
        b.setTitle(PnTx.t("Go to page", "الانتقال إلى صفحة"))
        b.setView(et)
        b.setPositiveButton(PnTx.t("Go", "انتقال")) { _, _ ->
            val p = et.text.toString().toIntOrNull()
            if (p != null) view?.goToPage(p - 1)
        }
        b.setNegativeButton(PnTx.t("Cancel", "إلغاء"), null)
        showDialog(b.create())
    }

    private fun clearSearch() {
        pd?.cancelSearch?.set(true)
        hits.clear(); cur = 0; searching = false; lastQuery = ""
        view?.setHits(emptyList()); view?.showHit(-1)
        bar?.visibility = View.GONE
    }

    private fun runSearch(q: String) {
        val d = pd ?: return
        lastQuery = q
        hits.clear(); cur = 0; searching = true
        view?.setHits(emptyList())
        bar?.visibility = View.VISIBLE
        bar?.setState(0, 0, true)
        d.search(q, { h ->
            if (lastQuery == q) {
                hits.add(h)
                view?.setHits(ArrayList(hits))
                if (hits.size == 1) { cur = 0; view?.showHit(0) }
                bar?.setState(cur, hits.size, true)
            }
        }, {
            if (lastQuery == q) {
                searching = false
                bar?.setState(cur, hits.size, false)
            }
        })
    }

    private fun step(dir: Int) {
        if (hits.isEmpty()) return
        cur = (cur + dir + hits.size) % hits.size
        view?.showHit(cur)
        bar?.setState(cur, hits.size, searching)
    }
}

/** Text viewer: wrapped lines, pinch to change text size, search with next/previous, copy by selection, share. */
class PnTextFragment(private val file: File, private val title: String, private val canShare: Boolean) : BaseFragment() {
    private var lines: List<String> = emptyList()
    private var textSp = 15f
    private var list: RecyclerView? = null
    private var matches = IntArray(0)
    private var cur = 0
    private var query = ""
    private var bar: PnSearchBar? = null
    private var mono = false
    private var rtlHint = false

    private fun decode(b: ByteArray): String {
        if (b.size >= 3 && b[0] == 0xEF.toByte() && b[1] == 0xBB.toByte() && b[2] == 0xBF.toByte()) return String(b, 3, b.size - 3, Charsets.UTF_8)
        if (b.size >= 2 && b[0] == 0xFF.toByte() && b[1] == 0xFE.toByte()) return String(b, 2, b.size - 2, Charsets.UTF_16LE)
        if (b.size >= 2 && b[0] == 0xFE.toByte() && b[1] == 0xFF.toByte()) return String(b, 2, b.size - 2, Charsets.UTF_16BE)
        return try {
            val dec = Charsets.UTF_8.newDecoder()
                .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
            dec.decode(java.nio.ByteBuffer.wrap(b)).toString()
        } catch (_: Throwable) {
            try { String(b, java.nio.charset.Charset.forName("windows-1256")) } catch (_: Throwable) { String(b, Charsets.ISO_8859_1) }
        }
    }

    override fun createView(context: Context): View {
        actionBar.setBackButtonImage(R.drawable.ic_ab_back)
        actionBar.setAllowOverlayTitle(true)
        actionBar.setTitle(title)
        val menu = actionBar.createMenu()
        menu.addItem(1, R.drawable.msg_search).setIsSearchField(true).setActionBarMenuItemSearchListener(object : ActionBarMenuItem.ActionBarMenuItemSearchListener() {
            override fun onSearchCollapse() { query = ""; matches = IntArray(0); bar?.visibility = View.GONE; list?.adapter?.notifyDataSetChanged() }
            override fun onTextChanged(editText: EditText) { search(editText.text.toString()) }
            override fun onSearchPressed(editText: EditText) { step(1) }
        }).setSearchFieldHint(PnTx.t("Search in file", "بحث في الملف"))
        if (canShare) menu.addItem(2, R.drawable.msg_share)
        actionBar.setActionBarMenuOnItemClick(object : ActionBar.ActionBarMenuOnItemClick() {
            override fun onItemClick(id: Int) {
                when (id) {
                    -1 -> finishFragment()
                    2 -> parentActivity?.let { PnOpen.share(it, file, "text/plain") }
                }
            }
        })
        val scaleDet = android.view.ScaleGestureDetector(context, object : android.view.ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(d: android.view.ScaleGestureDetector): Boolean {
                textSp = (textSp * d.scaleFactor).coerceIn(10f, 40f)
                list?.adapter?.notifyDataSetChanged()
                return true
            }
        })
        val root = object : FrameLayout(context) {
            override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
                scaleDet.onTouchEvent(ev)
                return super.dispatchTouchEvent(ev)
            }
        }
        root.setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundWhite))
        val rv = RecyclerView(context)
        rv.layoutManager = LinearLayoutManager(context)
        rv.adapter = Adapter()
        list = rv
        root.addView(rv, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT.toFloat()))
        val b = PnSearchBar(context, { step(-1) }, { step(1) })
        bar = b
        root.addView(b, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT.toFloat(), 48f, Gravity.BOTTOM))
        fragmentView = root
        mono = PnOpen.ext(title) in setOf("json", "xml", "log", "csv", "yml", "yaml", "ini", "conf", "js", "java", "kt", "py", "c", "h", "cpp", "sh", "sql", "css", "html", "htm")
        Thread {
            try {
                if (file.length() > 40L * 1024 * 1024) throw java.io.IOException("too big")
                val txt = decode(file.readBytes())
                val ls = txt.replace("\r\n", "\n").replace('\r', '\n').split('\n')
                val capped = if (ls.size > 400000) ls.subList(0, 400000) else ls
                AndroidUtilities.runOnUIThread {
                    lines = capped
                    actionBar.setSubtitle(PnTx.t("${capped.size} lines", "${capped.size} سطر"))
                    list?.adapter?.notifyDataSetChanged()
                }
            } catch (e: Throwable) {
                AndroidUtilities.runOnUIThread {
                    lines = listOf(PnTx.t("This file could not be read as text (too large or unreadable).", "تعذرت قراءة الملف كنص (كبير جدا أو غير مقروء)."))
                    list?.adapter?.notifyDataSetChanged()
                }
            }
        }.start()
        return root
    }

    private fun search(q: String) {
        query = q.trim()
        if (query.isEmpty()) { matches = IntArray(0); bar?.visibility = View.GONE; list?.adapter?.notifyDataSetChanged(); return }
        val ls = lines
        val qq = query
        Thread {
            val out = ArrayList<Int>()
            for (i in ls.indices) {
                if (ls[i].contains(qq, ignoreCase = true)) { out.add(i); if (out.size >= 20000) break }
            }
            AndroidUtilities.runOnUIThread {
                if (qq != query) return@runOnUIThread
                matches = out.toIntArray()
                cur = 0
                bar?.visibility = View.VISIBLE
                bar?.setState(0, matches.size, false)
                list?.adapter?.notifyDataSetChanged()
                if (matches.isNotEmpty()) scrollTo(matches[0])
            }
        }.start()
    }

    private fun scrollTo(line: Int) {
        (list?.layoutManager as? LinearLayoutManager)?.scrollToPositionWithOffset(line, AndroidUtilities.dp(80f))
    }

    private fun step(d: Int) {
        if (matches.isEmpty()) return
        cur = (cur + d + matches.size) % matches.size
        bar?.setState(cur, matches.size, false)
        scrollTo(matches[cur])
        list?.adapter?.notifyDataSetChanged()
    }

    private inner class Adapter : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
        override fun getItemCount(): Int = lines.size
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            val t = TextView(parent.context)
            t.layoutParams = RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            t.setPadding(AndroidUtilities.dp(14f), AndroidUtilities.dp(1f), AndroidUtilities.dp(14f), AndroidUtilities.dp(1f))
            t.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText))
            t.textDirection = View.TEXT_DIRECTION_FIRST_STRONG
            t.setTextIsSelectable(true)
            return object : RecyclerView.ViewHolder(t) {}
        }

        override fun onBindViewHolder(h: RecyclerView.ViewHolder, pos: Int) {
            val t = h.itemView as TextView
            t.setTextSize(TypedValue.COMPLEX_UNIT_SP, textSp)
            t.typeface = if (mono) Typeface.MONOSPACE else Typeface.DEFAULT
            val s = lines[pos]
            if (query.isNotEmpty() && s.contains(query, ignoreCase = true)) {
                val sp = SpannableString(if (s.isEmpty()) " " else s)
                var from = 0
                val isCur = matches.isNotEmpty() && matches[cur] == pos
                while (true) {
                    val i = s.indexOf(query, from, ignoreCase = true)
                    if (i < 0) break
                    sp.setSpan(BackgroundColorSpan(if (isCur) 0xAAFF7A00.toInt() else 0x66FFD400), i, i + query.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                    from = i + maxOf(1, query.length)
                }
                t.text = sp
            } else {
                t.text = if (s.isEmpty()) " " else s
            }
        }
    }
}

/** Zip viewer: browse folders, open entries in the right viewer. Entries are read as streams; names never become paths. */
class PnZipFragment(private val file: File, private val title: String, private val canShare: Boolean) : BaseFragment() {
    private class Row(val label: String, val full: String, val dir: Boolean, val size: Long)

    private var zip: ZipFile? = null
    private var prefix = ""
    private var rows: List<Row> = emptyList()
    private var all: List<Pair<String, java.util.zip.ZipEntry>> = emptyList()
    private var list: RecyclerView? = null
    private val workDir = File(ApplicationLoader.applicationContext.filesDir, "cache/pnzip_" + System.nanoTime())

    override fun onFragmentDestroy() {
        super.onFragmentDestroy()
        try { zip?.close() } catch (_: Throwable) {}
        try { workDir.deleteRecursively() } catch (_: Throwable) {}
    }

    override fun onBackPressed(invoked: Boolean): Boolean {
        if (prefix.isNotEmpty()) {
            if (invoked) goUp()
            return false
        }
        return super.onBackPressed(invoked)
    }

    private fun goUp() {
        val p = prefix.trimEnd('/')
        val i = p.lastIndexOf('/')
        prefix = if (i < 0) "" else p.substring(0, i + 1)
        refresh()
    }

    override fun createView(context: Context): View {
        actionBar.setBackButtonImage(R.drawable.ic_ab_back)
        actionBar.setAllowOverlayTitle(true)
        actionBar.setTitle(title)
        val menu = actionBar.createMenu()
        if (canShare) menu.addItem(2, R.drawable.msg_share)
        actionBar.setActionBarMenuOnItemClick(object : ActionBar.ActionBarMenuOnItemClick() {
            override fun onItemClick(id: Int) {
                when (id) {
                    -1 -> if (prefix.isNotEmpty()) goUp() else finishFragment()
                    2 -> parentActivity?.let { PnOpen.share(it, file, "application/zip") }
                }
            }
        })
        val root = FrameLayout(context)
        root.setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundWhite))
        val rv = RecyclerView(context)
        rv.layoutManager = LinearLayoutManager(context)
        rv.adapter = Adapter()
        list = rv
        root.addView(rv, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT.toFloat()))
        fragmentView = root
        try {
            val z = try { ZipFile(file) } catch (_: Throwable) { ZipFile(file, java.nio.charset.Charset.forName("windows-1256")) }
            zip = z
            val out = ArrayList<Pair<String, java.util.zip.ZipEntry>>()
            val en = z.entries()
            while (en.hasMoreElements() && out.size < 50000) {
                val e = en.nextElement()
                out.add(Pair(e.name.replace('\\', '/').trimStart('/'), e))
            }
            all = out
            actionBar.setSubtitle(PnTx.t("${out.count { !it.second.isDirectory }} files", "${out.count { !it.second.isDirectory }} ملف"))
            refresh()
        } catch (e: Throwable) {
            android.util.Log.e("PnZip", "open failed", e)
            rows = listOf(Row(PnTx.t("This archive could not be opened", "تعذر فتح الأرشيف"), "", false, -1))
        }
        return root
    }

    private fun refresh() {
        val dirs = LinkedHashMap<String, Row>()
        val files = ArrayList<Row>()
        for ((name, e) in all) {
            if (!name.startsWith(prefix) || name == prefix) continue
            val rest = name.substring(prefix.length)
            val slash = rest.indexOf('/')
            if (slash >= 0) {
                val d = rest.substring(0, slash)
                if (d.isNotEmpty() && !dirs.containsKey(d)) dirs[d] = Row(d, prefix + d + "/", true, -1)
            } else if (!e.isDirectory) {
                files.add(Row(rest, name, false, e.size))
            }
        }
        rows = dirs.values.sortedBy { it.label.lowercase() } + files.sortedBy { it.label.lowercase() }
        actionBar.setTitle(if (prefix.isEmpty()) title else prefix.trimEnd('/'))
        list?.adapter?.notifyDataSetChanged()
    }

    private fun openRow(r: Row) {
        if (r.size == -1L && !r.dir) return
        if (r.dir) { prefix = r.full; refresh(); return }
        val z = zip ?: return
        val entry = z.getEntry(r.full) ?: return
        if (entry.size > 300L * 1024 * 1024) {
            android.widget.Toast.makeText(parentActivity, PnTx.t("File too large to open here", "الملف كبير جدا"), android.widget.Toast.LENGTH_SHORT).show()
            return
        }
        Thread {
            var ok = true
            var out: File? = null
            try {
                workDir.mkdirs()
                // the entry name is never used as a path: only a sanitized last segment under our own folder
                val safe = r.label.replace(Regex("[^A-Za-z0-9._ -]"), "_").take(80).ifEmpty { "file" }
                out = File(workDir, System.nanoTime().toString() + "_" + safe)
                z.getInputStream(entry).use { ins -> out!!.outputStream().use { os -> ins.copyTo(os) } }
            } catch (e: Throwable) {
                ok = false
            }
            AndroidUtilities.runOnUIThread {
                val act = parentActivity ?: return@runOnUIThread
                if (!ok || out == null) {
                    android.widget.Toast.makeText(act, PnTx.t("Could not extract this file (maybe encrypted)", "تعذر استخراج الملف (ربما مشفّر)"), android.widget.Toast.LENGTH_LONG).show()
                } else if (!PnOpen.open(this, out!!, r.label, null, !canShare)) {
                    PnOpen.openExternal(act, out!!, android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(PnOpen.ext(r.label)))
                }
            }
        }.start()
    }

    private inner class Adapter : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
        override fun getItemCount(): Int = rows.size
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            val c = parent.context
            val l = LinearLayout(c)
            l.orientation = LinearLayout.VERTICAL
            l.layoutParams = RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            l.setPadding(AndroidUtilities.dp(16f), AndroidUtilities.dp(10f), AndroidUtilities.dp(16f), AndroidUtilities.dp(10f))
            val a = TextView(c)
            a.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 16f)
            a.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText))
            a.textDirection = View.TEXT_DIRECTION_FIRST_STRONG
            val b = TextView(c)
            b.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13f)
            b.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText))
            l.addView(a)
            l.addView(b)
            return object : RecyclerView.ViewHolder(l) {}
        }

        override fun onBindViewHolder(h: RecyclerView.ViewHolder, pos: Int) {
            val r = rows[pos]
            val l = h.itemView as LinearLayout
            (l.getChildAt(0) as TextView).text = (if (r.dir) "\uD83D\uDCC1 " else "") + r.label
            (l.getChildAt(1) as TextView).text = if (r.dir) PnTx.t("Folder", "مجلد") else if (r.size >= 0) PnTx.size(r.size) else ""
            l.setOnClickListener { openRow(r) }
        }
    }
}
