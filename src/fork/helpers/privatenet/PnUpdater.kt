package desu.inugram.helpers.privatenet

import android.app.Activity
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.util.Base64
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import desu.inugram.helpers.update.ApkInstaller
import org.telegram.messenger.AndroidUtilities
import org.telegram.messenger.ApplicationLoader
import org.telegram.messenger.Utilities
import org.telegram.ui.ActionBar.AlertDialog
import org.telegram.ui.LaunchActivity
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.Signature
import java.security.spec.X509EncodedKeySpec
import java.util.zip.InflaterInputStream

/**
 * In-app updates from OUR server only.
 *  - The manifest comes from our server (op update.get) and is signed offline with a release key whose public half is compiled in here.
 *    A changed server, a changed JSON or a changed host cannot make the app install anything: no valid signature, no update.
 *  - Downloads only from an allow-listed https host; sha256 of every file is checked; before the installer is called the package id,
 *    the signing certificate and a strictly newer versionCode of the downloaded file are checked against the installed app.
 *  - A delta patch is used only when its base hash equals the installed APK; any problem falls back to the full file.
 *  - Nothing is installed without the user's tap on "Update".
 */
object PnUpdater {
    // public half of the manifest signing key (P-256, X.509). The private half is never in the app or on the server.
    private const val PINNED_KEY = "MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAEr70FN8KuYjigL9bZ83090ckUWql+0yGUMN6uss9caXbTPW3S1A3DDYl4EHmZneuZaVXDoN3llb1cP1C17fzFkA=="
    private val HOSTS = setOf(
        "aboothmangram-server.aboothmangram.workers.dev",
        "github.com", "objects.githubusercontent.com", "release-assets.githubusercontent.com",
    )
    private const val CHECK_EVERY_MS = 6L * 60 * 60 * 1000
    private const val PATCH_MAGIC = "PNP1"

    @Volatile private var lastCheck = 0L
    @Volatile private var busy = false
    @Volatile private var shownCode = 0L

    class Info(
        val code: Long, val name: String, val notesEn: String, val notesAr: String,
        val fullUrl: String, val fullSha: String, val fullSize: Long,
        val patchUrl: String?, val patchSha: String?, val patchBase: String?, val patchFrom: Long, val patchSize: Long = 0L,
    )

    // ---- entry point -------------------------------------------------------------------------------------------------------

    @JvmStatic fun onResume(act: LaunchActivity) {
        val now = System.currentTimeMillis()
        if (busy || now - lastCheck < CHECK_EVERY_MS) return
        // v14.4: lastCheck is set only once the server really answered (see check), so a check that lost the race with the
        // connection at app start is retried on the next resume instead of being blocked for 6 hours.
        check(act)
    }

    /** Settings entry: check now and say so when there is nothing new. */
    @JvmStatic fun checkNow(act: Activity, whenDone: (String) -> Unit) {
        check(act, { r -> whenDone(r) })
    }

    private fun check(act: Activity, report: ((String) -> Unit)? = null, retry: Boolean = true) {
        if (busy) return
        busy = true
        try {
            // v14.4: wait for the server connection instead of failing at once with "not_connected"
            PnClient.requestWhenReady("update.get", emptyMap()) { res ->
                Utilities.globalQueue.postRunnable {
                    try {
                        val answered = res.get("ok")?.let { it.isJsonPrimitive && it.asBoolean } == true
                        if (!answered) {
                            // no real answer (offline / timeout): do not burn the 6 h gate; retry once shortly, else on the next resume
                            busy = false
                            if (report != null) report("error")
                            else if (retry) AndroidUtilities.runOnUIThread({ if (!busy) check(act, null, false) }, 15_000)
                            return@postRunnable
                        }
                        lastCheck = System.currentTimeMillis()
                        val info = verify(res)
                        if (info == null) { report?.invoke("none"); return@postRunnable }
                        AndroidUtilities.runOnUIThread {
                            if (report == null && shownCode == info.code) return@runOnUIThread
                            shownCode = info.code
                            // v14.2 (M4): never open a dialog on a screen that is closing (that throws and used to crash the app)
                            if (act.isFinishing || (Build.VERSION.SDK_INT >= 17 && act.isDestroyed)) { report?.invoke("none"); return@runOnUIThread }
                            try { offer(act, info) } catch (_: Throwable) { report?.invoke("error"); return@runOnUIThread }
                            report?.invoke("found")
                        }
                    } catch (_: Throwable) {
                        report?.invoke("error")
                    } finally { busy = false }
                }
            }
        } catch (_: Throwable) { busy = false }
    }

    // ---- manifest ----------------------------------------------------------------------------------------------------------

    private fun installedCode(): Long {
        val ctx = ApplicationLoader.applicationContext
        val pi = ctx.packageManager.getPackageInfo(ctx.packageName, 0)
        return if (Build.VERSION.SDK_INT >= 28) pi.longVersionCode else @Suppress("DEPRECATION") pi.versionCode.toLong()
    }

    /** Returns the update when the signed manifest is valid, for this app, and strictly newer. */
    private fun verify(res: JsonObject): Info? {
        if (res.get("ok")?.asBoolean != true) return null
        val text = res.get("manifest")?.asString ?: return null
        val sig = res.get("sig")?.asString ?: return null
        val kf = KeyFactory.getInstance("EC")
        val pub = kf.generatePublic(X509EncodedKeySpec(Base64.decode(PINNED_KEY, Base64.DEFAULT)))
        val s = Signature.getInstance("SHA256withECDSA")
        s.initVerify(pub); s.update(text.toByteArray(Charsets.UTF_8))
        if (!s.verify(Base64.decode(sig, Base64.DEFAULT))) return null
        val m = JsonParser.parseString(text).asJsonObject
        if (m.get("package")?.asString != ApplicationLoader.applicationContext.packageName) return null
        val code = m.get("versionCode")?.asLong ?: return null
        if (code <= installedCode()) return null
        val full = m.get("full")?.takeIf { it.isJsonObject }?.asJsonObject ?: return null
        val fullUrl = full.get("url").asString
        if (!urlOk(fullUrl)) return null
        var pUrl: String? = null; var pSha: String? = null; var pBase: String? = null; var pFrom = 0L; var pSize = 0L
        m.get("patch")?.takeIf { it.isJsonObject }?.asJsonObject?.let { p ->
            val u = p.get("url")?.asString
            if (u != null && urlOk(u)) { pUrl = u; pSha = p.get("sha256").asString; pBase = p.get("base_sha256").asString; pFrom = p.get("from_code").asLong; pSize = (p.get("size")?.takeIf { it.isJsonPrimitive }?.asLong ?: 0L) }
        }
        return Info(
            code, m.get("versionName")?.asString ?: code.toString(),
            m.get("notes_en")?.asString ?: "", m.get("notes_ar")?.asString ?: "",
            fullUrl, full.get("sha256").asString.lowercase(), full.get("size")?.asLong ?: 0L,
            pUrl, pSha?.lowercase(), pBase?.lowercase(), pFrom, pSize,
        )
    }

    private fun urlOk(u: String): Boolean = try {
        val x = URL(u); x.protocol == "https" && x.host.lowercase() in HOSTS
    } catch (_: Throwable) { false }

    // ---- dialog ------------------------------------------------------------------------------------------------------------

    private fun ar(): Boolean = try { org.telegram.messenger.LocaleController.getInstance().currentLocale.language == "ar" } catch (_: Throwable) { false }

    private fun offer(act: Activity, info: Info) {
        val a = ar()
        val notes = (if (a) info.notesAr.ifEmpty { info.notesEn } else info.notesEn.ifEmpty { info.notesAr })
        val b = AlertDialog.Builder(act)
        b.setTitle(if (a) "تحديث جديد متوفر" else "Update available")
        // v14.6: show the download size (patch size when the patch path applies, else the full file)
        val willPatch = info.patchUrl != null && info.patchFrom == installedCode() && info.patchSize > 0
        val sz = if (willPatch) info.patchSize else info.fullSize
        val mb = if (sz > 0) String.format(java.util.Locale.US, "%.1f", sz / 1048576.0) else null
        val sizeLine = if (mb != null) (if (a) "\nحجم التنزيل: $mb ميغابايت" else "\nDownload size: $mb MB") else ""
        b.setMessage((if (a) "الإصدار " else "Version ") + info.name + sizeLine + (if (notes.isNotEmpty()) "\n\n$notes" else ""))
        b.setPositiveButton(if (a) "تحديث" else "Update") { _, _ -> download(act, info) }
        b.setNegativeButton(if (a) "لاحقاً" else "Later", null)
        b.show()
    }

    private fun download(act: Activity, info: Info) {
        val a = ar()
        val bar = ProgressBar(act, null, android.R.attr.progressBarStyleHorizontal).apply { max = 1000 }
        val label = TextView(act).apply { text = if (a) "جارٍ التنزيل..." else "Downloading..."; setPadding(0, 0, 0, AndroidUtilities.dp(8f)) }
        val box = LinearLayout(act).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(AndroidUtilities.dp(24f), AndroidUtilities.dp(8f), AndroidUtilities.dp(24f), AndroidUtilities.dp(8f))
            addView(label); addView(bar)
        }
        val d = AlertDialog.Builder(act).setTitle(if (a) "تحديث" else "Update").setView(box).create()
        d.setCancelable(false)
        if (act.isFinishing || (Build.VERSION.SDK_INT >= 17 && act.isDestroyed)) return
        try { d.show() } catch (_: Throwable) { return }
        val progress = { p: Float -> AndroidUtilities.runOnUIThread {
            val q = p.coerceIn(0f, 1f)
            bar.progress = (q * 1000).toInt()
            label.text = (q * 100).toInt().toString() + "%"
        } }
        Utilities.globalQueue.postRunnable {
            var out: File? = null
            var err: String? = null
            try { out = fetch(info, progress) { msg -> AndroidUtilities.runOnUIThread { label.text = msg } } } catch (t: Throwable) { err = t.message ?: t.javaClass.simpleName }
            AndroidUtilities.runOnUIThread {
                try { d.dismiss() } catch (_: Throwable) {}
                // v14.2 (M4): the screen may be gone by now; then there is nothing to show (the file stays valid for the next try)
                if (act.isFinishing || (Build.VERSION.SDK_INT >= 17 && act.isDestroyed)) return@runOnUIThread
                try {
                    if (out != null) ApkInstaller.installFromFile(act, out)
                    else AlertDialog.Builder(act).setTitle(if (a) "فشل التحديث" else "Update failed")
                        .setMessage((if (a) "لم يتم تغيير التطبيق. " else "Nothing was changed. ") + (err ?: "")).setPositiveButton("OK", null).show()
                } catch (_: Throwable) {}
            }
        }
    }

    // ---- download, patch, checks -------------------------------------------------------------------------------------------

    private fun dir(): File = File(ApplicationLoader.applicationContext.cacheDir, "pn_update").also { it.mkdirs() }

    private fun fetch(info: Info, progress: (Float) -> Unit, say: (String) -> Unit): File {
        val ar = ar()
        // v14.2 (M5): clear every leftover from earlier tries / installs before downloading
        try { dir().listFiles()?.forEach { it.delete() } } catch (_: Throwable) {}
        val dest = File(dir(), "new-${info.code}.apk")
        dest.delete()
        var done = false
        if (info.patchUrl != null && info.patchSha != null && info.patchBase != null && info.patchFrom == installedCode()) {
            try {
                val base = File(ApplicationLoader.applicationContext.applicationInfo.sourceDir)
                if (sha256(base) == info.patchBase) {
                    say("0%")
                    val pf = File(dir(), "patch.pnp"); pf.delete()
                    get(info.patchUrl, pf, info.patchSha, progress, 120L * 1024 * 1024, info.patchSize)
                    say(if (ar) "تطبيق الفرق..." else "Applying the patch...")
                    applyPatch(base, pf, dest)
                    pf.delete()
                    if (sha256(dest) == info.fullSha) done = true else dest.delete()
                }
            } catch (_: Throwable) { dest.delete() }
        }
        if (!done) {
            say("0%")
            get(info.fullUrl, dest, info.fullSha, progress, if (info.fullSize > 0) info.fullSize + 1024 else 400L * 1024 * 1024, info.fullSize)
        }
        checkApk(dest, info.code)
        return dest
    }

    /** https GET with manual redirects; every hop must stay on an allowed host. sha256 must match. */
    private fun get(url: String, to: File, sha: String, progress: (Float) -> Unit, maxBytes: Long, expected: Long = 0L) {
        var u = url
        for (hop in 0..5) {
            if (!urlOk(u)) throw IllegalStateException("host not allowed")
            val c = URL(u).openConnection() as HttpURLConnection
            c.instanceFollowRedirects = false; c.connectTimeout = 15000; c.readTimeout = 30000
            try {
                val code = c.responseCode
                if (code in 300..399) { u = c.getHeaderField("Location") ?: throw IllegalStateException("bad redirect"); continue }
                if (code != 200) throw IllegalStateException("http $code")
                val total = c.contentLengthLong.let { if (it > 0) it else expected }
                if (total > maxBytes) throw IllegalStateException("file too large")
                val md = MessageDigest.getInstance("SHA-256")
                c.inputStream.use { ins ->
                    FileOutputStream(to).use { os ->
                        val buf = ByteArray(64 * 1024); var n = 0L
                        while (true) {
                            val r = ins.read(buf); if (r < 0) break
                            os.write(buf, 0, r); md.update(buf, 0, r); n += r
                            if (n > maxBytes) { to.delete(); throw IllegalStateException("file too large") }
                            if (total > 0) progress(n.toFloat() / total)
                        }
                    }
                }
                if (hex(md.digest()) != sha) { to.delete(); throw IllegalStateException("hash mismatch") }
                return
            } finally { c.disconnect() }
        }
        throw IllegalStateException("too many redirects")
    }

    private fun sha256(f: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        FileInputStream(f).use { s -> val b = ByteArray(64 * 1024); while (true) { val r = s.read(b); if (r < 0) break; md.update(b, 0, r) } }
        return hex(md.digest())
    }

    private fun hex(b: ByteArray): String = b.joinToString("") { "%02x".format(it) }

    /** Package id, signing certificate and a strictly newer versionCode of the downloaded file, against the installed app. */
    private fun checkApk(f: File, code: Long) {
        val ctx = ApplicationLoader.applicationContext
        val pm = ctx.packageManager
        val flags = if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES else @Suppress("DEPRECATION") PackageManager.GET_SIGNATURES
        val n = pm.getPackageArchiveInfo(f.absolutePath, flags) ?: throw IllegalStateException("not an apk")
        if (n.packageName != ctx.packageName) throw IllegalStateException("wrong package")
        val nc = if (Build.VERSION.SDK_INT >= 28) n.longVersionCode else @Suppress("DEPRECATION") n.versionCode.toLong()
        if (nc != code || nc <= installedCode()) throw IllegalStateException("version check failed")
        val mine = certs(pm.getPackageInfo(ctx.packageName, flags))
        val theirs = certs(n)
        if (mine.isEmpty() || theirs.isEmpty() || mine != theirs) throw IllegalStateException("signature differs")
    }

    @Suppress("DEPRECATION")
    private fun certs(p: android.content.pm.PackageInfo): Set<String> {
        val sigs = if (Build.VERSION.SDK_INT >= 28) p.signingInfo?.apkContentsSigners else p.signatures
        return sigs?.map { hex(MessageDigest.getInstance("SHA-256").digest(it.toByteArray())) }?.toSet() ?: emptySet()
    }

    // ---- delta patch (PNP1: bsdiff blocks, each zlib-deflated) ----------------------------------------------------------------

    private fun applyPatch(oldFile: File, patch: File, out: File) {
        FileInputStream(patch).use { head ->
            val h = ByteArray(12); readFully(head, h)
            if (String(h, 0, 4, Charsets.US_ASCII) != PATCH_MAGIC) throw IllegalStateException("bad patch")
            val newSize = ByteBuffer.wrap(h, 4, 8).long
            val lens = LongArray(3); val offs = LongArray(3)
            var pos = 12L
            for (i in 0..2) {
                val l = ByteArray(4); readFully(head, l); val n = ByteBuffer.wrap(l).int.toLong() and 0xffffffffL
                lens[i] = n; offs[i] = pos + 4; pos += 4 + n
                var left = n; while (left > 0) { val s = head.skip(left); if (s <= 0) throw IllegalStateException("short patch"); left -= s }
            }
            val ctl = section(patch, offs[0]).use { it.readBytes() }
            section(patch, offs[1]).use { diff ->
                section(patch, offs[2]).use { extra ->
                    RandomAccessFile(oldFile, "r").use { old ->
                        FileOutputStream(out).use { os ->
                            val bb = ByteBuffer.wrap(ctl)
                            var opos = 0L; var written = 0L
                            val a = ByteArray(64 * 1024); val b = ByteArray(64 * 1024)
                            while (bb.remaining() >= 24) {
                                val x = bb.long; val y = bb.long; val z = bb.long
                                var left = x
                                while (left > 0) {
                                    val n = minOf(left, a.size.toLong()).toInt()
                                    readFully(diff, b, n)
                                    java.util.Arrays.fill(a, 0, n, 0)
                                    // old bytes outside the file count as zero
                                    if (opos < old.length() && opos + n > 0) {
                                        val from = maxOf(opos, 0L); val skip = (from - opos).toInt()
                                        old.seek(from)
                                        val want = minOf((n - skip).toLong(), old.length() - from).toInt()
                                        if (want > 0) old.readFully(a, skip, want)
                                    }
                                    for (i in 0 until n) a[i] = (a[i] + b[i]).toByte()
                                    os.write(a, 0, n); written += n; opos += n; left -= n
                                }
                                left = y
                                while (left > 0) {
                                    val n = minOf(left, b.size.toLong()).toInt()
                                    readFully(extra, b, n); os.write(b, 0, n); written += n; left -= n
                                }
                                opos += z
                            }
                            if (written != newSize) throw IllegalStateException("patch size mismatch")
                        }
                    }
                }
            }
        }
    }

    private fun section(f: File, off: Long): InputStream {
        val fi = FileInputStream(f)
        fi.channel.position(off)
        return InflaterInputStream(java.io.BufferedInputStream(fi, 64 * 1024))
    }

    private fun readFully(s: InputStream, b: ByteArray, n: Int = b.size) {
        var r = 0
        while (r < n) { val k = s.read(b, r, n - r); if (k < 0) throw IllegalStateException("short read"); r += k }
    }
}
