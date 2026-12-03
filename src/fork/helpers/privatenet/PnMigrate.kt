package desu.inugram.helpers.privatenet

import android.content.Context
import android.widget.EditText
import android.widget.TextView
import com.google.gson.JsonObject
import org.telegram.messenger.AndroidUtilities
import org.telegram.messenger.ApplicationLoader
import org.telegram.messenger.FileLoader
import org.telegram.messenger.ImageLocation
import org.telegram.messenger.UserConfig
import org.telegram.tgnet.ConnectionsManager
import org.telegram.tgnet.TLObject
import org.telegram.tgnet.TLRPC
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * TEMPORARY migration tool (first wave of trusted users only; remove before the public release).
 * Reads a Telegram channel/group through the user's real Telegram account (read-only) and recreates it, with the same
 * posts in the same order, as a new channel/group on our server owned by the user's private-network account.
 * Not transferred: original dates, views, reactions, members.
 * To disable: set ENABLED to false (the settings row disappears and nothing else references this file).
 */
object PnMigrate {
    const val ENABLED = true

    private const val MAX_POSTS = 3000
    private const val MAX_FILE_BYTES = 100L * 1024 * 1024
    private const val PAUSE_PAGE_MS = 1500L
    private const val PAUSE_MEDIA_MS = 1500L
    private const val PREFS = "pn_migrate"

    @Volatile private var running = false
    @Volatile private var stop = false

    private fun prefs() = ApplicationLoader.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun realAccount(): Int {
        for (i in 0 until UserConfig.MAX_ACCOUNT_COUNT) {
            if (UserConfig.getInstance(i).isClientActivated && !PnVirtualAccount.isVirtual(i)) return i
        }
        return -1
    }

    private fun virtualSession(): PnSession? {
        val cur = PnCtx.cur
        if (cur.slot >= 0 && PnVirtualAccount.sessionFor(cur.slot) != null) return cur
        return PnVirtualAccount.allSessions().firstOrNull()
    }

    private fun parseUsername(input: String): String? {
        var s = input.trim()
        s = s.removePrefix("https://").removePrefix("http://").removePrefix("www.")
        s = s.removePrefix("t.me/").removePrefix("telegram.me/").removePrefix("@")
        s = s.substringBefore('?').substringBefore('/').trim()
        if (s.startsWith("+") || s.startsWith("joinchat")) return null
        return if (Regex("[A-Za-z][A-Za-z0-9_]{3,31}").matches(s)) s else null
    }

    /** One real-Telegram request, blocking, with flood-wait handling. */
    private fun tg(acc: Int, req: TLObject, status: (String) -> Unit): Pair<TLObject?, String?> {
        var attempt = 0
        while (attempt < 6 && !stop) {
            val latch = CountDownLatch(1)
            var res: TLObject? = null
            var errText: String? = null
            ConnectionsManager.getInstance(acc).sendRequest(req) { r, e ->
                res = r
                errText = e?.text
                latch.countDown()
            }
            if (!latch.await(90, TimeUnit.SECONDS)) return null to "TIMEOUT"
            val et = errText
            if (et == null) return res to null
            if (et.startsWith("FLOOD_WAIT_") || et.startsWith("SLOWMODE_WAIT_")) {
                val secs = et.substringAfterLast('_').toIntOrNull() ?: 30
                status("Telegram asked to wait $secs s, waiting (this protects the account)...")
                var left = secs + 2
                while (left > 0 && !stop) { Thread.sleep(1000); left-- }
                attempt++
                continue
            }
            return null to et
        }
        return null to "STOPPED"
    }

    private fun ours(sess: PnSession, type: String, params: Map<String, Any?>): JsonObject? {
        val latch = CountDownLatch(1)
        var out: JsonObject? = null
        PnCtx.with(sess) {
            PnClient.requestWhenReady(type, params) { r -> out = r; latch.countDown() }
        }
        latch.await(120, TimeUnit.SECONDS)
        return out
    }

    private fun waitFile(acc: Int, m: TLRPC.Message): File? {
        val fl = FileLoader.getInstance(acc)
        val media = m.media
        if (media is TLRPC.TL_messageMediaPhoto && media.photo != null) {
            val size = FileLoader.getClosestPhotoSizeWithSize(media.photo.sizes, 2560) ?: return null
            fl.loadFile(ImageLocation.getForPhoto(size, media.photo), m, "jpg", FileLoader.PRIORITY_NORMAL, 0)
        } else if (media is TLRPC.TL_messageMediaDocument && media.document != null) {
            if (media.document.size > MAX_FILE_BYTES) return null
            fl.loadFile(media.document, m, FileLoader.PRIORITY_NORMAL, 0)
        } else return null
        val deadline = System.currentTimeMillis() + 5 * 60_000
        while (System.currentTimeMillis() < deadline && !stop) {
            val f = fl.getPathToMessage(m)
            if (f != null && f.exists() && f.length() > 0 && !f.name.endsWith(".temp")) {
                Thread.sleep(300)
                return f
            }
            Thread.sleep(700)
        }
        return null
    }

    /** Runs the whole migration on a background thread; [status] gets progress lines (called off the UI thread). */
    fun start(link: String, status: (String) -> Unit, done: (Boolean) -> Unit) {
        if (!ENABLED) { done(false); return }
        if (running) { status("A migration is already running."); return }
        running = true; stop = false
        Thread {
            var ok = false
            try {
                ok = work(link, status)
            } catch (t: Throwable) {
                status("Failed: " + t.javaClass.simpleName + " " + (t.message ?: ""))
            } finally {
                running = false
                done(ok)
            }
        }.start()
    }

    fun cancel() { stop = true }

    private fun work(link: String, status: (String) -> Unit): Boolean {
        val uname = parseUsername(link) ?: run { status("Enter a public channel or group username or t.me link (private invite links are not supported)."); return false }
        val acc = realAccount()
        if (acc < 0) { status("No real Telegram account is logged in on this app."); return false }
        val sess = virtualSession() ?: run { status("No private-network account is logged in."); return false }
        val token = sess.token ?: run { status("Private-network session is not ready."); return false }

        status("Looking up @$uname ...")
        val rq = TLRPC.TL_contacts_resolveUsername().also { it.username = uname }
        val (rr, re) = tg(acc, rq, status)
        val resolved = rr as? TLRPC.TL_contacts_resolvedPeer
        if (resolved == null) { status("Could not find @$uname (" + (re ?: "unknown") + ")."); return false }
        val chat = resolved.chats.firstOrNull() as? TLRPC.TL_channel ?: run { status("@$uname is not a channel or group."); return false }
        val input = TLRPC.TL_inputPeerChannel().also { it.channel_id = chat.id; it.access_hash = chat.access_hash }

        // 1) read the whole history, newest first, then order oldest first
        val all = ArrayList<TLRPC.Message>()
        var offsetId = 0
        while (!stop && all.size < MAX_POSTS) {
            val h = TLRPC.TL_messages_getHistory()
            h.peer = input; h.offset_id = offsetId; h.limit = 100
            val (hr, he) = tg(acc, h, status)
            val msgs = (hr as? TLRPC.messages_Messages)?.messages
            if (msgs == null) { status("Reading history failed (" + (he ?: "unknown") + ")."); return false }
            if (msgs.isEmpty()) break
            for (m in msgs) if (m !is TLRPC.TL_messageService && m !is TLRPC.TL_messageEmpty) all.add(m)
            offsetId = msgs.minOf { it.id }
            status("Reading history: " + all.size + " posts so far")
            Thread.sleep(PAUSE_PAGE_MS)
        }
        if (stop) { status("Stopped. Progress is saved; run again to continue."); return false }
        all.sortBy { it.id }
        if (all.isEmpty()) { status("The source has no posts to copy."); return false }

        // 2) the new channel on our server (created once; resume reuses it)
        val key = "src_" + chat.id
        val saved = prefs().getString(key, null)
        var newId = saved?.substringBefore('|')?.toLongOrNull() ?: 0L
        var lastDone = saved?.substringAfter('|', "0")?.toIntOrNull() ?: 0
        if (newId == 0L) {
            val temp = "pv" + java.lang.Long.toString(java.util.concurrent.ThreadLocalRandom.current().nextLong(16L * 16 * 16 * 16 * 16 * 16 * 16 * 16), 16).padStart(8, '0')
            val cr = ours(sess, "channel.create", mapOf("title" to (chat.title ?: uname), "username" to temp, "about" to "", "kind" to if (chat.megagroup) "group" else "channel"))
            if (cr == null || !PnClient.ok(cr)) { status("Could not create the channel on the server (" + (cr?.let { PnClient.errorCode(it) } ?: "no answer") + ")."); return false }
            val c = PnClient.parseChannel(cr.getAsJsonObject("channel"))
            PnCtx.with(sess) { PnStore.saveChannel(c.copy(role = "owner")) }
            newId = c.id
            prefs().edit().putString(key, "$newId|0").apply()
        }

        // 3) copy posts in order
        var copied = 0
        var skipped = 0
        val todo = all.filter { it.id > lastDone }
        for ((i, m) in todo.withIndex()) {
            if (stop) { status("Stopped after $copied posts. Progress is saved; run again to continue."); return false }
            val text = m.message ?: ""
            var mediaId: String? = null
            val media = m.media
            if (media is TLRPC.TL_messageMediaPhoto || media is TLRPC.TL_messageMediaDocument) {
                status("Post " + (i + 1) + " of " + todo.size + ": downloading media")
                val f = waitFile(acc, m)
                if (f != null) {
                    val err = arrayOf("")
                    var mime = "image/jpeg"; var name = "photo.jpg"; var w = 0; var h = 0; var dur = 0
                    val isPhoto = media is TLRPC.TL_messageMediaPhoto
                    if (media is TLRPC.TL_messageMediaDocument) {
                        val d = media.document
                        mime = d.mime_type ?: "application/octet-stream"; name = "file"
                        for (a in d.attributes) {
                            if (a is TLRPC.TL_documentAttributeFilename && !a.file_name.isNullOrEmpty()) name = a.file_name
                            if (a is TLRPC.TL_documentAttributeVideo) { w = a.w; h = a.h; dur = a.duration.toInt() }
                            if (a is TLRPC.TL_documentAttributeAudio) dur = a.duration.toInt()
                        }
                    }
                    mediaId = PnMedia.uploadLocalFile(token, f, mime, name, isPhoto, w, h, dur, err)
                    if (mediaId == null) status("Media of post " + m.id + " could not be uploaded (" + err[0] + "), copying the text only.")
                    try { f.delete() } catch (_: Throwable) { }
                } else {
                    skipped++
                }
                Thread.sleep(PAUSE_MEDIA_MS)
            }
            if (text.isEmpty() && mediaId == null) { lastDone = m.id; continue }
            val params = mutableMapOf<String, Any?>("channel" to newId, "text" to text)
            if (mediaId != null) params["media_id"] = mediaId
            val pr = ours(sess, "channel.post", params)
            if (pr == null || !PnClient.ok(pr)) {
                status("Posting failed (" + (pr?.let { PnClient.errorCode(it) } ?: "no answer") + "). Progress is saved; run again to continue.")
                return false
            }
            copied++
            lastDone = m.id
            prefs().edit().putString(key, "$newId|$lastDone").apply()
            status("Copied " + (i + 1) + " of " + todo.size)
            Thread.sleep(300)
        }
        PnCtx.with(sess) { PnBridge.sync() }
        status("Done: $copied posts copied" + (if (skipped > 0) ", $skipped media files skipped (too large or failed)" else "") + ". Dates, views, reactions and members are not copied.")
        return true
    }

    /** Settings dialog: username/link in, progress out. */
    fun showDialog(ctx: Context) {
        if (!ENABLED) return
        val input = EditText(ctx)
        input.hint = "@channel or t.me/channel"
        val b = android.app.AlertDialog.Builder(ctx)
            .setTitle("Migrate from Telegram")
            .setMessage("Copies the posts of a public Telegram channel or group into a new one on this server, owned by you. Original dates, views, reactions and members are not copied. Read-only on Telegram; it paces itself to protect your account.")
            .setView(input)
            .setPositiveButton("Start", null)
            .setNegativeButton("Close", null)
        val d = b.create()
        d.show()
        d.getButton(android.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val link = input.text.toString()
            val btn = d.getButton(android.app.AlertDialog.BUTTON_POSITIVE)
            btn.isEnabled = false
            d.getButton(android.app.AlertDialog.BUTTON_NEGATIVE).text = "Stop"
            d.getButton(android.app.AlertDialog.BUTTON_NEGATIVE).setOnClickListener { cancel() }
            start(link, { msg -> AndroidUtilities.runOnUIThread { try { d.setMessage(msg) } catch (_: Throwable) { } } }) { _ ->
                AndroidUtilities.runOnUIThread {
                    try {
                        btn.isEnabled = true
                        d.getButton(android.app.AlertDialog.BUTTON_NEGATIVE).text = "Close"
                        d.getButton(android.app.AlertDialog.BUTTON_NEGATIVE).setOnClickListener { d.dismiss() }
                    } catch (_: Throwable) { }
                }
            }
        }
    }
}
