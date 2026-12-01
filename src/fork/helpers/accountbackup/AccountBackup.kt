package desu.inugram.helpers.accountbackup

import desu.inugram.InuConfig
import org.telegram.SQLite.SQLiteDatabase
import org.telegram.messenger.AndroidUtilities
import org.telegram.messenger.ApplicationLoader
import org.telegram.messenger.ChatObject
import org.telegram.messenger.FileLoader
import org.telegram.messenger.FileLog
import org.telegram.messenger.MessagesStorage
import org.telegram.messenger.NotificationCenter
import org.telegram.messenger.UserConfig
import org.telegram.messenger.UserObject
import org.telegram.messenger.Utilities
import org.telegram.tgnet.NativeByteBuffer
import org.telegram.tgnet.TLRPC
import java.io.BufferedWriter
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStreamWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object AccountBackup {
    const val CONTENT_OFF = 0
    const val CONTENT_MESSAGES = 1
    const val CONTENT_MEDIA = 2
    const val CONTENT_BOTH = 3

    const val KIND_PRIVATE = "private"
    const val KIND_GROUP = "group"
    const val KIND_CHANNEL = "channel"

    private const val PREFS = "aboothman_backup"

    class Result(val dir: File?, val chats: Int, val messages: Int, val error: String?)

    private val observer = object : NotificationCenter.NotificationCenterDelegate {
        override fun didReceivedNotification(id: Int, account: Int, vararg args: Any?) {
            if (id != NotificationCenter.appDidLogout) return
            if (!InuConfig.ACCT_BACKUP_AUTO.value) return
            try {
                run(account, true, null)
            } catch (e: Throwable) {
                FileLog.e(e)
            }
        }
    }

    @JvmStatic
    fun init() {
        for (a in 0 until UserConfig.MAX_ACCOUNT_COUNT) {
            NotificationCenter.getInstance(a).addObserver(observer, NotificationCenter.appDidLogout)
        }
        AndroidUtilities.runOnUIThread({ rememberLabels() }, 8000)
    }

    @JvmStatic
    fun rememberLabels() {
        val prefs = ApplicationLoader.applicationContext.getSharedPreferences(PREFS, 0)
        val edit = prefs.edit()
        for (a in 0 until UserConfig.MAX_ACCOUNT_COUNT) {
            val cfg = UserConfig.getInstance(a)
            if (!cfg.isClientActivated) continue
            val user = cfg.currentUser ?: continue
            val name = UserObject.getUserName(user)
            val phone = user.phone?.let { " +$it" } ?: ""
            edit.putString("label_$a", name + phone)
        }
        edit.apply()
    }

    fun labelFor(account: Int): String {
        val prefs = ApplicationLoader.applicationContext.getSharedPreferences(PREFS, 0)
        return prefs.getString("label_$account", null) ?: "account ${account + 1}"
    }

    fun root(): File = File(ApplicationLoader.applicationContext.filesDir, "aboOthmanGram/backups")

    fun list(): List<File> =
        (root().listFiles() ?: emptyArray()).filter { File(it, "meta.tsv").exists() }.sortedByDescending { it.name }

    private fun contentFor(kind: String): Int {
        val all = InuConfig.ACCT_BACKUP_ALL.value
        if (all != CONTENT_OFF) return all
        return when (kind) {
            KIND_PRIVATE -> InuConfig.ACCT_BACKUP_PRIVATE.value
            KIND_GROUP -> InuConfig.ACCT_BACKUP_GROUPS.value
            else -> InuConfig.ACCT_BACKUP_CHANNELS.value
        }
    }

    // entiny: the live database is copied on the storage queue, before logout cleanup runs on the same queue, so the copy is consistent and complete
    @JvmStatic
    fun run(account: Int, auto: Boolean, done: ((Result) -> Unit)?) {
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        val dir = File(root(), "$stamp-acc${account + 1}")
        val raw = File(dir, "raw")
        val label = labelFor(account)
        val storage = MessagesStorage.getInstance(account)
        val ok = storage.storageQueue.postRunnable {
            try {
                raw.mkdirs()
                var base = ApplicationLoader.getFilesDirFixed()
                if (account != 0) base = File(base, "account$account/")
                for (n in arrayOf("cache4.db", "cache4.db-wal", "cache4.db-shm")) {
                    val src = File(base, n)
                    if (src.exists()) src.copyTo(File(raw, n), true)
                }
            } catch (e: Throwable) {
                FileLog.e(e)
            }
            Utilities.globalQueue.postRunnable {
                val result = try {
                    export(account, dir, raw, label, auto)
                } catch (e: Throwable) {
                    FileLog.e(e)
                    Result(dir, 0, 0, e.toString())
                }
                if (done != null) AndroidUtilities.runOnUIThread { done(result) }
            }
        }
        if (!ok && done != null) done(Result(null, 0, 0, "queue"))
    }

    private fun esc(s: String?): String =
        (s ?: "").replace("\\", "\\\\").replace("\r", "").replace("\n", "\\n").replace("\t", "\\t")

    private class Dlg(val did: Long, val kind: String, val title: String)

    private fun export(account: Int, dir: File, raw: File, label: String, auto: Boolean): Result {
        val dbFile = File(raw, "cache4.db")
        if (!dbFile.exists()) return Result(dir, 0, 0, "no database")
        val db = SQLiteDatabase(dbFile.path)
        val users = HashMap<Long, String>()
        val chats = HashMap<Long, TLRPC.Chat>()
        try {
            val uc = db.queryFinalized("SELECT data FROM users WHERE 1")
            while (uc.next()) {
                try {
                    val data: NativeByteBuffer? = uc.byteBufferValue(0)
                    if (data != null) {
                        val u = TLRPC.User.TLdeserialize(data, data.readInt32(false), false)
                        data.reuse()
                        if (u != null) users[u.id] = UserObject.getUserName(u)
                    }
                } catch (e: Throwable) {
                    FileLog.e(e)
                }
            }
            uc.dispose()
            val cc = db.queryFinalized("SELECT data FROM chats WHERE 1")
            while (cc.next()) {
                try {
                    val data: NativeByteBuffer? = cc.byteBufferValue(0)
                    if (data != null) {
                        val c = TLRPC.Chat.TLdeserialize(data, data.readInt32(false), false)
                        data.reuse()
                        if (c != null) chats[c.id] = c
                    }
                } catch (e: Throwable) {
                    FileLog.e(e)
                }
            }
            cc.dispose()
        } catch (e: Throwable) {
            FileLog.e(e)
        }

        val dialogs = ArrayList<Dlg>()
        val dc = db.queryFinalized("SELECT did FROM dialogs WHERE 1")
        while (dc.next()) {
            val did = dc.longValue(0)
            if (did > 0) {
                dialogs.add(Dlg(did, KIND_PRIVATE, users[did] ?: did.toString()))
            } else if (did < 0) {
                val chat = chats[-did]
                if (chat == null) {
                    dialogs.add(Dlg(did, KIND_GROUP, did.toString()))
                } else {
                    val kind = if (ChatObject.isChannel(chat) && !chat.megagroup) KIND_CHANNEL else KIND_GROUP
                    dialogs.add(Dlg(did, kind, chat.title ?: did.toString()))
                }
            }
        }
        dc.dispose()

        val media = File(dir, "media")
        val limitBytes = InuConfig.ACCT_BACKUP_MEDIA_LIMIT.value.toLong().let { if (it <= 0) Long.MAX_VALUE else it * 1024L * 1024L }
        val loader = FileLoader.getInstance(account)
        val summary = StringBuilder()
        var chatCount = 0
        var msgCount = 0
        for (d in dialogs) {
            val mode = contentFor(d.kind)
            if (mode == CONTENT_OFF) continue
            val wantText = mode and CONTENT_MESSAGES != 0
            val wantMedia = mode and CONTENT_MEDIA != 0
            var count = 0
            var mediaCount = 0
            var lastDate = 0
            val file = File(dir, "chat_${d.did}.tsv")
            val out = BufferedWriter(OutputStreamWriter(FileOutputStream(file), Charsets.UTF_8))
            val mc = db.queryFinalized("SELECT data FROM messages_v2 WHERE uid = ${d.did} ORDER BY date ASC, mid ASC")
            while (mc.next()) {
                try {
                    val data: NativeByteBuffer = mc.byteBufferValue(0) ?: continue
                    val m = TLRPC.Message.TLdeserialize(data, data.readInt32(false), false)
                    if (m != null) m.readAttachPath(data, 0L)
                    data.reuse()
                    if (m == null) continue
                    val kind = mediaKind(m)
                    val hasMedia = kind.isNotEmpty()
                    if (!wantText && !hasMedia) continue
                    var rel = ""
                    if (wantMedia && hasMedia && (kind == "photo" || m.media is TLRPC.TL_messageMediaDocument)) {
                        try {
                            val src = loader.getPathToMessage(m)
                            if (src != null && src.exists() && src.length() in 1..limitBytes) {
                                media.mkdirs()
                                val name = "${Math.abs(d.did)}_${m.id}_" + src.name
                                src.copyTo(File(media, name), true)
                                rel = "media/$name"
                                mediaCount++
                            }
                        } catch (e: Throwable) {
                            FileLog.e(e)
                        }
                    }
                    val sender = senderName(m, users, chats, d)
                    val text = if (m is TLRPC.TL_messageService) "[service]" else (if (wantText) m.message else "")
                    out.write("${m.id}\t${m.date}\t${if (m.out) 1 else 0}\t${esc(sender)}\t$kind\t${esc(rel)}\t${esc(text)}\n")
                    count++
                    lastDate = m.date
                } catch (e: Throwable) {
                    FileLog.e(e)
                }
            }
            mc.dispose()
            out.close()
            if (count == 0) {
                file.delete()
                continue
            }
            chatCount++
            msgCount += count
            summary.append("${d.did}\t${d.kind}\t${esc(d.title)}\t$count\t$lastDate\t$mediaCount\n")
        }
        db.close()
        File(dir, "dialogs.tsv").writeText(summary.toString())
        val trigger = if (auto) "auto" else "manual"
        File(dir, "meta.tsv").writeText("${esc(label)}\t${account + 1}\t${System.currentTimeMillis()}\t$trigger\t$chatCount\t$msgCount\n")
        // entiny: the raw database copy only stays when nothing was exported, so a failed export can still be recovered
        if (chatCount > 0 || !auto) raw.deleteRecursively()
        return Result(dir, chatCount, msgCount, null)
    }

    private fun senderName(m: TLRPC.Message, users: Map<Long, String>, chats: Map<Long, TLRPC.Chat>, d: Dlg): String {
        val from = m.from_id
        if (from is TLRPC.TL_peerUser) return users[from.user_id] ?: from.user_id.toString()
        if (d.kind == KIND_CHANNEL) return d.title
        if (m.out) return ""
        return if (d.kind == KIND_PRIVATE) d.title else ""
    }

    private fun mediaKind(m: TLRPC.Message): String {
        val media = m.media ?: return ""
        if (media is TLRPC.TL_messageMediaPhoto) return "photo"
        if (media is TLRPC.TL_messageMediaDocument) {
            val doc = media.document ?: return "file"
            var kind = "file"
            for (attr in doc.attributes) {
                if (attr is TLRPC.TL_documentAttributeSticker) return "sticker"
                if (attr is TLRPC.TL_documentAttributeVideo) kind = "video"
                else if (attr is TLRPC.TL_documentAttributeAudio) kind = if (attr.voice) "voice" else "audio"
                else if (attr is TLRPC.TL_documentAttributeAnimated && kind != "video") kind = "gif"
            }
            return kind
        }
        return ""
    }
}
