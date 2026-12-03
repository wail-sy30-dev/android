package desu.inugram.helpers.privatenet

import android.graphics.BitmapFactory
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import org.telegram.messenger.ApplicationLoader
import org.telegram.messenger.MessagesStorage
import org.telegram.tgnet.NativeByteBuffer
import org.telegram.tgnet.RequestDelegate
import org.telegram.tgnet.RequestDelegateTimestamp
import org.telegram.tgnet.TLObject
import org.telegram.tgnet.TLRPC
import java.io.File
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap

/**
 * Photos and files in chats (voice and video come later).
 *
 * Sending: stock uploads the file as parts (collected by PnAvatar), then calls messages.sendMedia. We PUT the bytes
 * to the server (/media, streamed to the file store), then send the message with the returned media id.
 * Receiving: a message carries a small descriptor {id, kind, name, mime, size, w, h}; we turn it into a stock
 * photo or document. The 32-hex media id travels in the TL photo/document id (first 16 hex) and access_hash
 * (last 16 hex), so a later upload.getFile can rebuild it without any lookup.
 * Downloads go to GET /media/<id> with the session token and are cached on disk.
 */
object PnMedia {

    private const val DC = 2
    private const val MAX_BYTES = 20L * 1024 * 1024
    private val locks = ConcurrentHashMap<String, Any>()

    private fun baseUrl(): String =
        PnClient.serverUrl.replaceFirst("wss://", "https://").replaceFirst("ws://", "http://").trimEnd('/')

    fun idsOf(mediaId: String): Pair<Long, Long> =
        java.lang.Long.parseUnsignedLong(mediaId.substring(0, 16), 16) to java.lang.Long.parseUnsignedLong(mediaId.substring(16, 32), 16)

    fun mediaIdOf(id: Long, hash: Long): String = String.format("%016x%016x", id, hash)

    private fun cacheFile(mediaId: String) = File(ApplicationLoader.applicationContext.cacheDir, "pn_media_$mediaId")

    private fun loc(volume: Long, local: Int): TLRPC.TL_fileLocationToBeDeprecated =
        TLRPC.TL_fileLocationToBeDeprecated().also {
            it.volume_id = volume
            it.local_id = local
        }

    /** Stock message media from the server's descriptor (JSON). Null when the descriptor is unusable. */
    @JvmStatic
    fun buildMedia(json: String): TLRPC.MessageMedia? {
        val o: JsonObject = try { JsonParser.parseString(json).asJsonObject } catch (_: Throwable) { return null }
        val mid = o.get("id")?.asString ?: return null
        if (mid.length != 32) return null
        val (id, hash) = try { idsOf(mid) } catch (_: Throwable) { return null }
        val kind = o.get("kind")?.asString ?: "file"
        val name = o.get("name")?.asString ?: "file"
        val mime = o.get("mime")?.asString ?: "application/octet-stream"
        val size = o.get("size")?.asLong ?: 0L
        val now = (System.currentTimeMillis() / 1000).toInt()
        if (kind == "photo") {
            val w = (o.get("w")?.asInt ?: 0).let { if (it > 0) it else 800 }
            val h = (o.get("h")?.asInt ?: 0).let { if (it > 0) it else 600 }
            val ph = TLRPC.TL_photo()
            ph.id = id
            ph.access_hash = hash
            ph.file_reference = ByteArray(0)
            ph.date = now
            ph.dc_id = DC
            val sizeInt = size.coerceIn(1L, Int.MAX_VALUE.toLong()).toInt()
            val sm = minOf(320f / w, 320f / h, 1f)
            val small = TLRPC.TL_photoSize()
            small.type = "m"
            small.w = (w * sm).toInt().coerceAtLeast(1)
            small.h = (h * sm).toInt().coerceAtLeast(1)
            small.size = sizeInt
            small.location = loc(id, 1)
            val big = TLRPC.TL_photoSize()
            big.type = "x"
            big.w = w
            big.h = h
            big.size = sizeInt
            big.location = loc(id, 2)
            ph.sizes.add(small)
            ph.sizes.add(big)
            val mm = TLRPC.TL_messageMediaPhoto()
            mm.flags = mm.flags or 1
            mm.photo = ph
            return mm
        }
        val doc = TLRPC.TL_document()
        doc.id = id
        doc.access_hash = hash
        doc.file_reference = ByteArray(0)
        doc.date = now
        doc.mime_type = mime
        doc.size = size
        doc.dc_id = DC
        val fn = TLRPC.TL_documentAttributeFilename()
        fn.file_name = name
        doc.attributes.add(fn)
        val mm = TLRPC.TL_messageMediaDocument()
        mm.flags = mm.flags or 1
        mm.document = doc
        return mm
    }

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")

    private fun readAll(c: HttpURLConnection): String {
        val code = c.responseCode
        val st = if (code in 200..299) c.inputStream else c.errorStream
        return st?.readBytes()?.toString(Charsets.UTF_8) ?: ""
    }

    /** Upload bytes; returns the server's media descriptor object, or null on failure. Blocking. */
    private fun put(token: String, data: ByteArray, name: String, mime: String, w: Int, h: Int): JsonObject? {
        return try {
            val c = URL(baseUrl() + "/media?name=" + enc(name) + "&mime=" + enc(mime) + "&w=" + w + "&h=" + h).openConnection() as HttpURLConnection
            c.requestMethod = "PUT"
            c.doOutput = true
            c.connectTimeout = 30000
            c.readTimeout = 120000
            c.setFixedLengthStreamingMode(data.size)
            c.setRequestProperty("Authorization", "Bearer $token")
            c.outputStream.use { it.write(data) }
            val j = JsonParser.parseString(readAll(c)).asJsonObject
            if (j.get("ok")?.asBoolean == true) j.getAsJsonObject("media") else null
        } catch (_: Throwable) {
            null
        }
    }

    /** Make sure the file is in the disk cache. Blocking; one download per file at a time. */
    private fun ensureCached(token: String, mediaId: String): File? {
        val f = cacheFile(mediaId)
        if (f.exists() && f.length() > 0) return f
        val lock = locks.getOrPut(mediaId) { Any() }
        synchronized(lock) {
            if (f.exists() && f.length() > 0) return f
            val tmp = File(f.path + ".part")
            return try {
                val c = URL(baseUrl() + "/media/" + mediaId).openConnection() as HttpURLConnection
                c.connectTimeout = 30000
                c.readTimeout = 120000
                c.setRequestProperty("Authorization", "Bearer $token")
                if (c.responseCode !in 200..299) return null
                c.inputStream.use { ins -> tmp.outputStream().use { ins.copyTo(it) } }
                if (tmp.length() <= 0 || !tmp.renameTo(f)) null else f
            } catch (_: Throwable) {
                try { tmp.delete() } catch (_: Throwable) { }
                null
            }
        }
    }

    private fun serve(f: File, offset: Long, limit: Int, photo: Boolean, onComplete: RequestDelegate?, ts: RequestDelegateTimestamp?) {
        try {
            RandomAccessFile(f, "r").use { raf ->
                val from = offset.coerceAtMost(raf.length())
                val n = minOf(limit.toLong(), raf.length() - from).toInt().coerceAtLeast(0)
                val buf = ByteArray(n)
                raf.seek(from)
                raf.readFully(buf)
                val r = TLRPC.TL_upload_file()
                r.type = if (photo) TLRPC.TL_storage_fileJpeg() else TLRPC.TL_storage_fileUnknown()
                r.mtime = 0
                val nb = NativeByteBuffer(n)
                nb.writeBytes(buf, 0, n)
                nb.position(0)
                r.bytes = nb
                PnApi.reply(onComplete, ts, r, null)
            }
        } catch (_: Throwable) {
            PnApi.reply(onComplete, ts, null, PnApi.error("LOCATION_INVALID"))
        }
    }

    @JvmStatic
    fun handle(req: TLObject, onComplete: RequestDelegate?, ts: RequestDelegateTimestamp?): Boolean {
        when (req) {
            is TLRPC.TL_messages_sendMedia -> return sendMedia(req, onComplete, ts)
            is TLRPC.TL_upload_getFile -> {
                val photo: Boolean
                val id: Long
                val hash: Long
                when (val l = req.location) {
                    is TLRPC.TL_inputPhotoFileLocation -> {
                        if (l.access_hash == 1L) return false // avatar versions use access_hash 1
                        photo = true; id = l.id; hash = l.access_hash
                    }
                    is TLRPC.TL_inputDocumentFileLocation -> { photo = false; id = l.id; hash = l.access_hash }
                    else -> return false
                }
                val mediaId = mediaIdOf(id, hash)
                val token = PnCtx.cur.token
                val offset = req.offset
                val limit = req.limit
                val cached = cacheFile(mediaId)
                if (cached.exists() && cached.length() > 0) {
                    serve(cached, offset, limit, photo, onComplete, ts)
                    return true
                }
                if (token == null) {
                    PnApi.reply(onComplete, ts, null, PnApi.error("LOCATION_INVALID"))
                    return true
                }
                Thread {
                    val f = ensureCached(token, mediaId)
                    if (f == null) PnApi.reply(onComplete, ts, null, PnApi.error("LOCATION_INVALID"))
                    else serve(f, offset, limit, photo, onComplete, ts)
                }.start()
                return true
            }
        }
        return false
    }

    private fun sendMedia(req: TLRPC.TL_messages_sendMedia, onComplete: RequestDelegate?, ts: RequestDelegateTimestamp?): Boolean {
        val peer = PnApi.resolve(req.peer) ?: return false
        val m = req.media
        val file: TLRPC.InputFile?
        val isPhoto: Boolean
        var mime = "application/octet-stream"
        var name = "file"
        when (m) {
            is TLRPC.TL_inputMediaUploadedPhoto -> { file = m.file; isPhoto = true; mime = "image/jpeg"; name = "photo.jpg" }
            is TLRPC.TL_inputMediaUploadedDocument -> {
                file = m.file; isPhoto = false
                m.mime_type?.takeIf { it.isNotEmpty() }?.let { mime = it }
                for (a in m.attributes) if (a is TLRPC.TL_documentAttributeFilename && !a.file_name.isNullOrEmpty()) name = a.file_name
            }
            else -> return false
        }
        val token = PnCtx.cur.token
        val caption = req.message ?: ""
        val replyTo = (req.reply_to as? TLRPC.TL_inputReplyToMessage)?.reply_to_msg_id?.toLong() ?: 0L
        val slot = PnVirtualAccount.virtualSlot()
        if (token == null) {
            PnApi.reply(onComplete, ts, null, PnApi.error("AUTH_KEY_UNREGISTERED"))
            return true
        }
        Thread {
            val raw = PnAvatar.takeParts(file)
            if (raw == null || raw.isEmpty()) {
                PnApi.reply(onComplete, ts, null, PnApi.error("FILE_PARTS_INVALID"))
                return@Thread
            }
            if (raw.size > MAX_BYTES) {
                PnApi.reply(onComplete, ts, null, PnApi.error("FILE_SIZE_EXTREMELY_BIG"))
                return@Thread
            }
            var w = 0
            var h = 0
            if (isPhoto) {
                val o = BitmapFactory.Options().also { it.inJustDecodeBounds = true }
                BitmapFactory.decodeByteArray(raw, 0, raw.size, o)
                w = o.outWidth.coerceAtLeast(0)
                h = o.outHeight.coerceAtLeast(0)
            }
            val desc = put(token, raw, name, mime, w, h)
            val mediaId = desc?.get("id")?.asString
            if (mediaId == null) {
                PnApi.reply(onComplete, ts, null, PnApi.error("MEDIA_EMPTY"))
                return@Thread
            }
            val done = { res: JsonObject ->
                if (PnClient.ok(res)) {
                    val msg = PnClient.parseMessage(res.getAsJsonObject("message"))
                    PnStore.saveMessage(msg)
                    val r = TLRPC.TL_updateShortSentMessage()
                    r.out = true
                    r.id = msg.id.toInt()
                    r.pts = MessagesStorage.getInstance(slot).lastPtsValue + 1
                    r.pts_count = 1
                    r.date = (msg.ts / 1000).toInt()
                    buildMedia(msg.media)?.let {
                        r.media = it
                        r.flags = r.flags or 512
                    }
                    try {
                        val tmp = TLRPC.TL_message()
                        tmp.message = msg.text
                        PnBridge.addEntities(tmp)
                        if (tmp.entities.isNotEmpty()) { r.entities.addAll(tmp.entities); r.flags = r.flags or 128 }
                    } catch (_: Throwable) {
                    }
                    PnApi.reply(onComplete, ts, r, null)
                } else {
                    PnApi.reply(onComplete, ts, null, PnApi.error(PnApi.tgError(PnClient.errorCode(res))))
                }
            }
            if (peer.type == "channel") {
                PnClient.requestWhenReady("channel.post", mapOf("channel" to peer.id, "text" to caption, "reply_to" to replyTo, "media_id" to mediaId), done)
            } else {
                PnClient.requestWhenReady("msg.send", mapOf("to" to peer.id, "text" to caption, "reply_to" to replyTo, "media_id" to mediaId), done)
            }
        }.start()
        return true
    }
}
