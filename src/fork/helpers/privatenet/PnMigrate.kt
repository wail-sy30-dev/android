package desu.inugram.helpers.privatenet

import android.content.Context
import android.text.InputType
import android.view.Gravity
import android.widget.EditText
import android.widget.FrameLayout
import org.telegram.messenger.LocaleController
import org.telegram.ui.ActionBar.AlertDialog
import org.telegram.ui.ActionBar.Theme
import org.telegram.ui.Components.LayoutHelper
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

    /** Arabic when the app (or the system) language is Arabic, English otherwise. */
    private fun ar(): Boolean = try {
        (LocaleController.getInstance().currentLocaleInfo?.shortName ?: "").startsWith("ar") ||
            java.util.Locale.getDefault().language == "ar"
    } catch (_: Throwable) { false }

    private fun t(en: String, arabic: String): String = if (ar()) arabic else en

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
                status(t("Telegram asked to wait $secs s, waiting (this protects the account)...", "طلب تلغرام الانتظار $secs ثانية، جارٍ الانتظار (لحماية حسابك)..."))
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

    /** Downloads an audio document's cover art and returns it as JPEG bytes (null when there is none or it fails). */
    private fun waitThumb(acc: Int, m: TLRPC.Message, ps: TLRPC.PhotoSize): ByteArray? {
        return try {
            val fl = FileLoader.getInstance(acc)
            val doc = (m.media as? TLRPC.TL_messageMediaDocument)?.document ?: return null
            fl.loadFile(ImageLocation.getForDocument(ps, doc), m, "jpg", FileLoader.PRIORITY_NORMAL, 1)
            val deadline = System.currentTimeMillis() + 60_000
            while (System.currentTimeMillis() < deadline && !stop) {
                val tf = fl.getPathToAttach(ps, true)
                if (tf != null && tf.exists() && tf.length() > 0 && !tf.name.endsWith(".temp")) return tf.readBytes()
                Thread.sleep(500)
            }
            null
        } catch (_: Throwable) { null }
    }

    /** Runs the whole migration on a background thread; [status] gets progress lines (called off the UI thread). */
    private var wakeLock: android.os.PowerManager.WakeLock? = null

    fun start(link: String, status: (String) -> Unit, done: (Boolean) -> Unit) {
        if (!ENABLED) { done(false); return }
        if (running) { status(t("A migration is already running.", "هناك عملية نقل قيد التنفيذ بالفعل.")); return }
        running = true; stop = false
        // full54: foreground service + wake lock so the copy survives the screen going off; progress goes to the notification
        PnMigrateService.start(PnMigrateService.defaultText())
        try {
            val pm = ApplicationLoader.applicationContext.getSystemService(Context.POWER_SERVICE) as android.os.PowerManager
            wakeLock = pm.newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "aboothmangram:migrate").also { it.acquire(6 * 60 * 60 * 1000L) }
        } catch (_: Throwable) { }
        val wrapped: (String) -> Unit = { msg -> PnMigrateService.update(msg); status(msg) }
        Thread {
            var ok = false
            try {
                ok = work(link, wrapped)
            } catch (t: Throwable) {
                wrapped(t("Failed: ", "فشلت العملية: ") + t.javaClass.simpleName + " " + (t.message ?: ""))
            } finally {
                running = false
                try { wakeLock?.let { if (it.isHeld) it.release() } } catch (_: Throwable) { }
                wakeLock = null
                PnMigrateService.stop()
                done(ok)
            }
        }.start()
    }

    fun cancel() { stop = true }

    private fun work(link: String, status: (String) -> Unit): Boolean {
        val uname = parseUsername(link) ?: run { status(t("Enter a public channel or group username or t.me link (private invite links are not supported).", "أدخل معرّف قناة أو مجموعة عامة أو رابط t.me (روابط الدعوة الخاصة غير مدعومة).")); return false }
        val acc = realAccount()
        if (acc < 0) { status(t("No real Telegram account is logged in on this app.", "لا يوجد حساب تلغرام حقيقي مسجّل الدخول في هذا التطبيق.")); return false }
        val sess = virtualSession() ?: run { status(t("No private-network account is logged in.", "لا يوجد حساب في الشبكة الخاصة مسجّل الدخول.")); return false }
        val token = sess.token ?: run { status(t("Private-network session is not ready.", "جلسة الشبكة الخاصة غير جاهزة بعد.")); return false }

        status(t("Looking up @$uname ...", "جارٍ البحث عن @$uname ..."))
        val rq = TLRPC.TL_contacts_resolveUsername().also { it.username = uname }
        val (rr, re) = tg(acc, rq, status)
        val resolved = rr as? TLRPC.TL_contacts_resolvedPeer
        if (resolved == null) { status(t("Could not find @$uname (", "تعذّر العثور على @$uname (") + (re ?: "unknown") + ")."); return false }
        val chat = resolved.chats.firstOrNull() as? TLRPC.TL_channel ?: run { status(t("@$uname is not a channel or group.", "@$uname ليس قناة أو مجموعة.")); return false }
        val input = TLRPC.TL_inputPeerChannel().also { it.channel_id = chat.id; it.access_hash = chat.access_hash }

        // 1) read the whole history, newest first, then order oldest first
        val all = ArrayList<TLRPC.Message>()
        var offsetId = 0
        while (!stop && all.size < MAX_POSTS) {
            val h = TLRPC.TL_messages_getHistory()
            h.peer = input; h.offset_id = offsetId; h.limit = 100
            val (hr, he) = tg(acc, h, status)
            val msgs = (hr as? TLRPC.messages_Messages)?.messages
            if (msgs == null) { status(t("Reading history failed (", "فشلت قراءة السجل (") + (he ?: "unknown") + ")."); return false }
            if (msgs.isEmpty()) break
            for (m in msgs) if (m !is TLRPC.TL_messageService && m !is TLRPC.TL_messageEmpty) all.add(m)
            offsetId = msgs.minOf { it.id }
            status(t("Reading history: " + all.size + " posts so far", "قراءة السجل: " + all.size + " منشور حتى الآن"))
            Thread.sleep(PAUSE_PAGE_MS)
        }
        if (stop) { status(t("Stopped. Progress is saved; run again to continue.", "تم الإيقاف. التقدّم محفوظ، شغّل النقل مرة أخرى للمتابعة.")); return false }
        all.sortBy { it.id }
        if (all.isEmpty()) { status(t("The source has no posts to copy.", "لا توجد منشورات في المصدر لنقلها.")); return false }

        // 2) the new channel on our server (created once; resume reuses it)
        // full54: progress belongs to one server account (a second account must not resume into the first account's channel)
        val key = "src_" + (sess.me?.id ?: 0L) + "_" + chat.id
        val saved = prefs().getString(key, null)
        var newId = saved?.substringBefore('|')?.toLongOrNull() ?: 0L
        var lastDone = saved?.substringAfter('|', "0")?.toIntOrNull() ?: 0
        if (newId == 0L) {
            val temp = "pv" + java.lang.Long.toString(java.util.concurrent.ThreadLocalRandom.current().nextLong(16L * 16 * 16 * 16 * 16 * 16 * 16 * 16), 16).padStart(8, '0')
            var about = ""
            try {
                val gf = TLRPC.TL_channels_getFullChannel().also { it.channel = input2(chat) }
                val (fr, _) = tg(acc, gf, status)
                about = ((fr as? TLRPC.TL_messages_chatFull)?.full_chat?.about ?: "").take(255)
            } catch (_: Throwable) { }
            val kindName = if (chat.megagroup) "group" else "channel"
            // the source's own @username first; the random temp one only when it is taken here
            var cr = ours(sess, "channel.create", mapOf("title" to (chat.title ?: uname), "username" to uname, "about" to about, "kind" to kindName))
            if (cr == null || !PnClient.ok(cr)) cr = ours(sess, "channel.create", mapOf("title" to (chat.title ?: uname), "username" to temp, "about" to about, "kind" to kindName))
            if (cr == null || !PnClient.ok(cr)) { status(t("Could not create the channel on the server (", "تعذّر إنشاء القناة على الخادم (") + (cr?.let { PnClient.errorCode(it) } ?: "no answer") + ")."); return false }
            val c = PnClient.parseChannel(cr.getAsJsonObject("channel"))
            PnCtx.with(sess) { PnStore.saveChannel(c.copy(role = "owner")) }
            newId = c.id
            prefs().edit().putString(key, "$newId|0").apply()
            copyChannelPhoto(acc, sess, chat, newId, status)
        }

        // 3) copy posts in order
        var copied = 0
        var skipped = 0
        val todo = all.filter { it.id > lastDone }
        for ((i, m) in todo.withIndex()) {
            if (stop) { status(t("Stopped after $copied posts. Progress is saved; run again to continue.", "تم الإيقاف بعد نقل $copied منشور. التقدّم محفوظ، شغّل النقل مرة أخرى للمتابعة.")); return false }
            val text = m.message ?: ""
            var mediaId: String? = null
            val media = m.media
            if (media is TLRPC.TL_messageMediaPhoto || media is TLRPC.TL_messageMediaDocument) {
                status(t("Post " + (i + 1) + " of " + todo.size + ": downloading media", "المنشور " + (i + 1) + " من " + todo.size + ": جارٍ تنزيل الوسائط"))
                val f = waitFile(acc, m)
                if (f != null) {
                    val err = arrayOf("")
                    var mime = "image/jpeg"; var name = "photo.jpg"; var w = 0; var h = 0; var dur = 0
                    var voice = false; var wave: ByteArray? = null; var round = false; var video = false
                    var title = ""; var performer = ""; var cover: ByteArray? = null
                    val isPhoto = media is TLRPC.TL_messageMediaPhoto
                    if (media is TLRPC.TL_messageMediaDocument) {
                        val d = media.document
                        mime = d.mime_type ?: "application/octet-stream"; name = "file"
                        for (a in d.attributes) {
                            if (a is TLRPC.TL_documentAttributeFilename && !a.file_name.isNullOrEmpty()) name = a.file_name
                            if (a is TLRPC.TL_documentAttributeVideo) { w = a.w; h = a.h; dur = a.duration.toInt(); round = a.round_message; video = true }
                            if (a is TLRPC.TL_documentAttributeAudio) { dur = a.duration.toInt(); voice = a.voice; val wf = a.waveform; if (wf != null && wf.isNotEmpty() && wf.size <= 384) wave = wf; if (!a.voice) { title = a.title ?: ""; performer = a.performer ?: "" } }
                        }
                    }
                    val thumb = if (video || mime.startsWith("video/")) try { PnAvatar.firstFrame(f.absolutePath) } catch (_: Throwable) { null } else null
                    // full54: music keeps its title/performer and the cover art (the document thumb, re-uploaded as an image)
                    if (mime.startsWith("audio/") && !voice && media is TLRPC.TL_messageMediaDocument) {
                        try {
                            val ps = FileLoader.getClosestPhotoSizeWithSize(media.document.thumbs, 640)
                            if (ps != null) cover = waitThumb(acc, m, ps)
                        } catch (_: Throwable) { }
                    }
                    mediaId = PnMedia.uploadLocalFile(token, f, mime, name, isPhoto, w, h, dur, err, voice, wave, round, thumb ?: cover, title, performer)
                    if (mediaId == null) status(t("Media of post " + m.id + " could not be uploaded (" + err[0] + "), copying the text only.", "تعذّر رفع وسائط المنشور " + m.id + " (" + err[0] + ")، سيتم نقل النص فقط."))
                    try { f.delete() } catch (_: Throwable) { }
                } else {
                    skipped++
                }
                Thread.sleep(PAUSE_MEDIA_MS)
            }
            if (text.isEmpty() && mediaId == null) { lastDone = m.id; continue }
            val params = mutableMapOf<String, Any?>("channel" to newId, "text" to text)
            if (mediaId != null) params["media_id"] = mediaId
            entsJson(m)?.let { params["ents"] = com.google.gson.JsonParser.parseString(it) }
            if (m.grouped_id != 0L) params["group_id"] = java.lang.Long.toUnsignedString(m.grouped_id)
            val pr = ours(sess, "channel.post", params)
            if (pr == null || !PnClient.ok(pr)) {
                status(t("Posting failed (", "فشل النشر (") + (pr?.let { PnClient.errorCode(it) } ?: "no answer") + t("). Progress is saved; run again to continue.", "). التقدّم محفوظ، شغّل النقل مرة أخرى للمتابعة."))
                return false
            }
            copied++
            lastDone = m.id
            prefs().edit().putString(key, "$newId|$lastDone").apply()
            status(t("Copied " + (i + 1) + " of " + todo.size, "تم نقل " + (i + 1) + " من " + todo.size))
            Thread.sleep(300)
        }
        PnCtx.with(sess) { PnBridge.sync() }
        status(t("Done: $copied posts copied" + (if (skipped > 0) ", $skipped media files skipped (too large or failed)" else "") + ". Dates, views, reactions and members are not copied.", "تم: نُقل $copied منشور" + (if (skipped > 0) "، وتم تخطي $skipped ملف وسائط (كبير جدًا أو فشل)" else "") + ". لا يتم نقل التواريخ والمشاهدات والتفاعلات والأعضاء."))
        return true
    }

    private fun input2(chat: TLRPC.TL_channel) = TLRPC.TL_inputChannel().also { it.channel_id = chat.id; it.access_hash = chat.access_hash }

    private fun copyChannelPhoto(acc: Int, sess: PnSession, chat: TLRPC.TL_channel, newId: Long, status: (String) -> Unit) {
        try {
            val big = chat.photo?.photo_big ?: return
            val fl = FileLoader.getInstance(acc)
            fl.loadFile(ImageLocation.getForChat(chat, ImageLocation.TYPE_BIG), chat, null, FileLoader.PRIORITY_NORMAL, 1)
            val deadline = System.currentTimeMillis() + 60_000
            var f: File? = null
            while (System.currentTimeMillis() < deadline && !stop) {
                val p = fl.getPathToAttach(big, true)
                if (p != null && p.exists() && p.length() > 0 && !p.name.endsWith(".temp")) { Thread.sleep(300); f = p; break }
                Thread.sleep(500)
            }
            if (f == null) return
            val b64 = PnAvatar.shrink(f.readBytes()) ?: return
            ours(sess, "avatar.set", mapOf("channel" to newId, "data" to b64))
        } catch (_: Throwable) { }
    }

    /** Source entities -> our JSON [{t,o,l,u?,g?}]; unsupported kinds are dropped. */
    private fun entsJson(m: TLRPC.Message): String? {
        if (m.entities.isNullOrEmpty()) return null
        val arr = com.google.gson.JsonArray()
        for (e in m.entities) {
            val o = com.google.gson.JsonObject()
            when (e) {
                is TLRPC.TL_messageEntityBold -> o.addProperty("t", "b")
                is TLRPC.TL_messageEntityItalic -> o.addProperty("t", "i")
                is TLRPC.TL_messageEntityUnderline -> o.addProperty("t", "u")
                is TLRPC.TL_messageEntityStrike -> o.addProperty("t", "s")
                is TLRPC.TL_messageEntitySpoiler -> o.addProperty("t", "spoiler")
                is TLRPC.TL_messageEntityCode -> o.addProperty("t", "code")
                is TLRPC.TL_messageEntityPre -> { o.addProperty("t", "pre"); if (!e.language.isNullOrEmpty()) o.addProperty("g", e.language) }
                is TLRPC.TL_messageEntityBlockquote -> o.addProperty("t", "quote")
                is TLRPC.TL_messageEntityTextUrl -> { o.addProperty("t", "link"); o.addProperty("u", e.url ?: "") }
                else -> continue
            }
            o.addProperty("o", e.offset); o.addProperty("l", e.length)
            arr.add(o)
        }
        return if (arr.size() == 0) null else arr.toString()
    }

    /** Settings dialog: username/link in, progress out. */
    fun title(): String = t("Migrate from Telegram", "نقل من تلغرام")

    fun showDialog(ctx: Context) {
        if (!ENABLED) return
        val input = EditText(ctx)
        input.hint = t("@channel or t.me/channel", "@القناة أو t.me/القناة")
        input.setSingleLine(true)
        input.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
        input.textSize = 16f
        input.setTextColor(Theme.getColor(Theme.key_dialogTextBlack))
        input.setHintTextColor(Theme.getColor(Theme.key_dialogTextHint))
        input.background = Theme.createEditTextDrawable(ctx, true)
        input.setPadding(0, AndroidUtilities.dp(8f), 0, AndroidUtilities.dp(8f))
        input.gravity = if (ar()) Gravity.RIGHT else Gravity.LEFT
        val box = FrameLayout(ctx)
        box.addView(input, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, 48f, Gravity.TOP, 24f, 0f, 24f, 0f))
        val d = AlertDialog.Builder(ctx)
            .setTitle(title())
            .setMessage(t("Copies the posts of a public Telegram channel or group into a new one on this server, owned by you, with the same name, description, photo and username when free. Original dates, views, reactions and members are not copied. Read-only on Telegram; it paces itself to protect your account.", "ينسخ منشورات قناة أو مجموعة تلغرام عامة إلى قناة جديدة على هذا الخادم تملكها أنت، بنفس الاسم والوصف والصورة والمعرّف إن كان متاحًا. لا يتم نقل التواريخ الأصلية والمشاهدات والتفاعلات والأعضاء. القراءة من تلغرام فقط، وهو يتمهّل لحماية حسابك."))
            .setView(box)
            .setPositiveButton(t("Start", "ابدأ"), null)
            .setNegativeButton(t("Close", "إغلاق"), null)
            .setNeutralButton(t("Help", "مساعدة"), null)
            .create()
        d.setDismissDialogByButtons(false)
        d.show()
        try { (d.getButton(android.content.DialogInterface.BUTTON_NEUTRAL) as android.widget.TextView).setOnClickListener { showHelp(ctx) } } catch (_: Throwable) { }
        fun neg() = d.getButton(android.content.DialogInterface.BUTTON_NEGATIVE) as android.widget.TextView
        fun pos() = d.getButton(android.content.DialogInterface.BUTTON_POSITIVE) as android.widget.TextView
        neg().setOnClickListener { d.dismiss() }
        fun neu() = d.getButton(android.content.DialogInterface.BUTTON_NEUTRAL) as android.widget.TextView
        pos().setOnClickListener {
            val link = input.text.toString()
            pos().isEnabled = false
            neg().text = t("Stop", "إيقاف")
            neg().setOnClickListener { cancel() }
            // full54: Hide closes the dialog; the copy keeps running and reports in the notification
            neu().text = t("Hide", "إخفاء")
            neu().setOnClickListener { d.dismiss() }
            start(link, { msg -> AndroidUtilities.runOnUIThread { try { d.setMessage(msg) } catch (_: Throwable) { } } }) { _ ->
                AndroidUtilities.runOnUIThread {
                    try {
                        pos().isEnabled = true
                        neg().text = t("Close", "إغلاق")
                        neg().setOnClickListener { d.dismiss() }
                        neu().text = t("Help", "مساعدة")
                        neu().setOnClickListener { showHelp(ctx) }
                    } catch (_: Throwable) { }
                }
            }
        }
    }

    /** Short step-by-step help, shown from the Help button of the transfer screen. Matches how the transfer really works. */
    private fun showHelp(ctx: Context) {
        val en = "What you need\n" +
            "1) A real Telegram account added in this app (Settings > Add account > log in with the Telegram account that can see the source channel). Only used to read, nothing is posted on Telegram.\n" +
            "2) Your private-network account selected (this screen only shows on it).\n" +
            "3) A PUBLIC channel or group. Private invite links are not supported.\n\n" +
            "How to run\n" +
            "1) Type the channel as @name or t.me/name, then press Start.\n" +
            "2) Keep the screen on and the app open. It reads the history, creates a new channel on this server (same name, description, photo and @username if it is free), then copies the posts one by one, oldest first, with their photos, videos, voice and files.\n" +
            "3) It pauses between posts to protect your Telegram account, so a big channel takes a long time.\n\n" +
            "What to expect\n" +
            "- The new channel appears in your chats on the private-network account, owned by you.\n" +
            "- Up to 3000 posts per channel. Files bigger than 100 MB are skipped.\n" +
            "- Original dates, views, reactions and members are not copied.\n\n" +
            "Stop and resume\n" +
            "Press Stop at any time. Progress is saved after every post. Run again with the same channel and it continues where it stopped, in the same new channel."
        val ar = "ما تحتاجه\n" +
            "١) حساب تلغرام حقيقي مضاف في هذا التطبيق (الإعدادات > إضافة حساب > سجّل الدخول بحساب تلغرام الذي يرى القناة المصدر). يُستخدم للقراءة فقط ولا يُنشر شيء على تلغرام.\n" +
            "٢) حسابك في الشبكة الخاصة محدد (هذه الشاشة تظهر عليه فقط).\n" +
            "٣) قناة أو مجموعة عامة. روابط الدعوة الخاصة غير مدعومة.\n\n" +
            "طريقة التشغيل\n" +
            "١) اكتب القناة بصيغة @الاسم أو t.me/الاسم ثم اضغط ابدأ.\n" +
            "٢) أبقِ الشاشة مضاءة والتطبيق مفتوحًا. يقرأ السجل وينشئ قناة جديدة على هذا الخادم (بنفس الاسم والوصف والصورة والمعرّف إن كان متاحًا) ثم ينسخ المنشورات واحدًا واحدًا من الأقدم، مع الصور والفيديو والصوت والملفات.\n" +
            "٣) يتمهّل بين المنشورات لحماية حسابك في تلغرام، لذلك تأخذ القناة الكبيرة وقتًا طويلًا.\n\n" +
            "ما الذي ستراه\n" +
            "- تظهر القناة الجديدة في محادثات حسابك في الشبكة الخاصة، وأنت مالكها.\n" +
            "- حتى ٣٠٠٠ منشور لكل قناة. الملفات الأكبر من ١٠٠ ميغابايت تُتجاوز (يُذكر عددها في النهاية).\n" +
            "- لا تُنقل التواريخ الأصلية ولا المشاهدات ولا التفاعلات ولا الأعضاء.\n\n" +
            "الإيقاف والاستئناف\n" +
            "اضغط إيقاف في أي وقت. يُحفظ التقدّم بعد كل منشور. شغّل النقل مرة أخرى بنفس القناة فيكمل من حيث توقّف في نفس القناة الجديدة."
        try {
            val h = AlertDialog.Builder(ctx)
                .setTitle(t("How to transfer", "طريقة النقل"))
                .setMessage(t(en, ar))
                .setPositiveButton(t("Got it", "حسنًا"), null)
                .create()
            h.show()
        } catch (_: Throwable) { }
    }
}
