package desu.inugram.helpers.privatenet

import android.graphics.BitmapFactory
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import org.telegram.messenger.ApplicationLoader
import org.telegram.messenger.MessagesStorage
import org.telegram.tgnet.NativeByteBuffer
import org.telegram.tgnet.RequestDelegate
import org.telegram.tgnet.RequestDelegateTimestamp
import org.telegram.tgnet.TLObject
import org.telegram.tgnet.TLRPC
import org.telegram.tgnet.tl.TL_update
import java.io.File
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap

/**
 * Photos, files, voice notes and videos in chats.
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
    private const val REF_PREFIX = "PNM1" // file_reference marker for media uploaded through our pipeline
    private val HEX32 = Regex("[0-9a-f]{32}")
    private const val MAX_BYTES = 20L * 1024 * 1024
    private const val MAX_TOTAL = 2L * 1024 * 1024 * 1024 // Telegram's own limit; big uploads spill to disk in PnAvatar
    private val locks = ConcurrentHashMap<String, Any>()

    private fun baseUrl(): String =
        PnClient.serverUrl.replaceFirst("wss://", "https://").replaceFirst("ws://", "http://").trimEnd('/')

    fun idsOf(mediaId: String): Pair<Long, Long> =
        java.lang.Long.parseUnsignedLong(mediaId.substring(0, 16), 16) to java.lang.Long.parseUnsignedLong(mediaId.substring(16, 32), 16)

    fun mediaIdOf(id: Long, hash: Long): String = String.format("%016x%016x", id, hash)

    private fun cacheFile(mediaId: String) = File(ApplicationLoader.applicationContext.cacheDir, "pn_media_$mediaId")

    private val thumbs = ConcurrentHashMap<String, String>()
    private var thumbsLoaded = false
    private fun thumbStore() = File(ApplicationLoader.applicationContext.cacheDir, "pn_thumbs.json")

    @Synchronized
    private fun loadThumbs() {
        if (thumbsLoaded) return
        thumbsLoaded = true
        try {
            val o = JsonParser.parseString(thumbStore().readText()).asJsonObject
            for (k in o.keySet()) thumbs[k] = o.get(k).asString
        } catch (_: Throwable) {
        }
    }

    @Synchronized
    private fun putThumb(doc: String, thumb: String) {
        loadThumbs()
        if (thumbs[doc] == thumb) return
        thumbs[doc] = thumb
        try {
            val o = JsonObject()
            for ((k, v) in thumbs) o.addProperty(k, v)
            thumbStore().writeText(o.toString())
        } catch (_: Throwable) {
        }
    }

    private fun thumbFor(doc: String): String? {
        loadThumbs()
        return thumbs[doc]
    }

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
        if (mime.startsWith("video/")) {
            val vd = TLRPC.TL_documentAttributeVideo()
            vd.duration = o.get("duration")?.asDouble ?: 0.0
            vd.w = o.get("w")?.asInt ?: 0
            vd.h = o.get("h")?.asInt ?: 0
            vd.supports_streaming = true
            vd.round_message = o.get("round")?.asBoolean ?: false
            doc.attributes.add(vd)
            o.get("thumb")?.asString?.takeIf { it.length == 32 }?.let { tid ->
                try {
                    val (tloc, _) = idsOf(tid)
                    putThumb(mid, tid)
                    val tw = vd.w.let { if (it > 0) it else 320 }
                    val th = vd.h.let { if (it > 0) it else 240 }
                    val sm = minOf(320f / tw, 320f / th, 1f)
                    val t = TLRPC.TL_photoSize()
                    t.type = "m"
                    t.w = (tw * sm).toInt().coerceAtLeast(1)
                    t.h = (th * sm).toInt().coerceAtLeast(1)
                    t.size = 0
                    t.location = loc(tloc, 1)
                    doc.thumbs.add(t)
                } catch (_: Throwable) {
                }
            }
        }
        if (kind == "sticker") {
            val sk = o.getAsJsonObject("sticker")
            val sz = TLRPC.TL_documentAttributeImageSize()
            sz.w = o.get("w")?.asInt ?: 512
            sz.h = o.get("h")?.asInt ?: 512
            doc.attributes.add(sz)
            val st = TLRPC.TL_documentAttributeSticker()
            st.alt = sk?.get("emoji")?.asString ?: ""
            val set = TLRPC.TL_inputStickerSetID()
            set.id = sk?.get("pack")?.asLong ?: 0L
            set.access_hash = set.id
            st.stickerset = set
            doc.attributes.add(st)
            // Stock only treats an animated (tgs) sticker as a sticker when its document has a thumb; without one it shows a file.
            if (doc.thumbs.isEmpty()) {
                val t = TLRPC.TL_photoSize()
                t.type = "m"
                t.w = sz.w.coerceAtLeast(1)
                t.h = sz.h.coerceAtLeast(1)
                t.size = 0
                t.location = loc(id, 1)
                doc.thumbs.add(t)
            }
        }
        val fn = TLRPC.TL_documentAttributeFilename()
        fn.file_name = name
        doc.attributes.add(fn)
        val dur = o.get("duration")?.asInt ?: 0
        val voice = o.get("voice")?.asBoolean ?: false
        if (dur > 0 || voice) {
            val au = TLRPC.TL_documentAttributeAudio()
            au.duration = dur.toDouble()
            au.voice = voice
            o.get("wave")?.asString?.takeIf { it.isNotEmpty() }?.let {
                try {
                    au.waveform = android.util.Base64.decode(it, android.util.Base64.NO_WRAP)
                    au.flags = au.flags or 4
                } catch (_: Throwable) {
                }
            }
            // full54: music title and performer (the stock audio cell shows them; flags are recomputed on save)
            o.get("title")?.takeIf { !it.isJsonNull }?.asString?.takeIf { it.isNotEmpty() }?.let { au.title = it }
            o.get("performer")?.takeIf { !it.isJsonNull }?.asString?.takeIf { it.isNotEmpty() }?.let { au.performer = it }
            doc.attributes.add(au)
        }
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

    @Volatile internal var lastFail: String = ""

    /** Remembers why an upload failed, logs it and appends it to cache/pn_upload.log. */
    internal fun noteFail(msg: String) {
        lastFail = msg
        try { android.util.Log.e("PnUpload", msg) } catch (_: Throwable) {}
        try { java.io.File(org.telegram.messenger.ApplicationLoader.applicationContext.cacheDir, "pn_upload.log").appendText(java.text.SimpleDateFormat("MM-dd HH:mm:ss", java.util.Locale.US).format(java.util.Date()) + " " + msg + "\n") } catch (_: Throwable) {}
    }

    /** Upload bytes; returns the server's media descriptor object, or null on failure. Blocking. */
    private fun put(token: String, data: ByteArray, ex: Extract, w: Int, h: Int, thumbId: String? = null): JsonObject? {
        return try {
            var u = baseUrl() + "/media?name=" + enc(ex.name) + "&mime=" + enc(ex.mime) + "&w=" + w + "&h=" + h
            if (ex.voice) u += "&voice=1"
            if (ex.round) u += "&round=1"
            if (ex.duration > 0) u += "&duration=" + ex.duration
            if (ex.wave.isNotEmpty()) u += "&wave=" + enc(ex.wave)
            if (thumbId != null) u += "&thumb=" + thumbId
            if (ex.title.isNotEmpty()) u += "&title=" + enc(ex.title)
            if (ex.performer.isNotEmpty()) u += "&performer=" + enc(ex.performer)
            val c = URL(u).openConnection() as HttpURLConnection
            c.requestMethod = "PUT"
            c.doOutput = true
            c.connectTimeout = 30000
            c.readTimeout = 120000
            c.setFixedLengthStreamingMode(data.size)
            c.setRequestProperty("Authorization", "Bearer $token")
            c.outputStream.use { it.write(data) }
            val body = readAll(c)
            val j = JsonParser.parseString(body).asJsonObject
            if (j.get("ok")?.asBoolean == true) j.getAsJsonObject("media") else { noteFail("PUT /media http=" + c.responseCode + " " + ex.mime + " " + data.size + "B: " + body.take(160)); null }
        } catch (e: Throwable) {
            noteFail("PUT /media " + ex.mime + " " + data.size + "B: " + e.javaClass.simpleName + " " + (e.message ?: "").take(120)); null
        }
    }

    /** E: download one sealed history page (JSON, same shape as channel.history). Blocking, call off the UI thread. Null on any failure. */
    fun fetchSnapPage(mediaId: String): String? {
        if (!HEX32.matches(mediaId)) return null
        val tok = PnClient.token() ?: return null
        return try {
            val c = URL(baseUrl() + "/media/" + mediaId).openConnection() as HttpURLConnection
            c.connectTimeout = 15000
            c.readTimeout = 30000
            c.setRequestProperty("Authorization", "Bearer $tok")
            if (c.responseCode != 200) { c.disconnect(); return null }
            val b = c.inputStream.use { it.readBytes() }
            if (b.isEmpty() || b.size > 4 * 1024 * 1024) null else String(b, Charsets.UTF_8)
        } catch (_: Throwable) {
            null
        }
    }

    /** Upload a finished sticker image (png/webp); returns the media id or null. Blocking, call off the UI thread. */
    fun uploadSticker(data: ByteArray, mime: String, w: Int, h: Int): String? {
        val tok = PnClient.token() ?: return null
        val ext = if (mime == "image/png") "png" else "webp"
        val m = put(tok, data, Extract(null, false, mime, "sticker.$ext"), w, h) ?: return null
        return m.get("id")?.asString
    }

    /** Upload one slice (max 20 MB); returns the store file id and size, or null. Blocking. */
    private fun putSlice(token: String, data: ByteArray, off: Int, len: Int, name: String, mime: String): Pair<String, Int>? {
        return try {
            val c = URL(baseUrl() + "/media?slice=1&name=" + enc(name) + "&mime=" + enc(mime)).openConnection() as HttpURLConnection
            c.requestMethod = "PUT"
            c.doOutput = true
            c.connectTimeout = 30000
            c.readTimeout = 120000
            c.setFixedLengthStreamingMode(len)
            c.setRequestProperty("Authorization", "Bearer $token")
            c.outputStream.use { it.write(data, off, len) }
            val body = readAll(c)
            val j = JsonParser.parseString(body).asJsonObject
            if (j.get("ok")?.asBoolean == true) j.get("file_id").asString to len else { noteFail("PUT slice http=" + c.responseCode + " " + len + "B: " + body.take(160)); null }
        } catch (e: Throwable) {
            noteFail("PUT slice " + len + "B: " + e.javaClass.simpleName + " " + (e.message ?: "").take(120)); null
        }
    }

    /** Upload a file in 20 MB slices, two at a time, retrying each slice up to 3 times. Returns the parts in order, or null. Blocking. */
    private fun uploadFileSliced(token: String, file: File, total: Long, name: String, mime: String): List<Pair<String, Int>>? {
        val n = ((total + MAX_BYTES - 1) / MAX_BYTES).toInt()
        val out = arrayOfNulls<Pair<String, Int>>(n)
        val next = java.util.concurrent.atomic.AtomicInteger(0)
        val failed = java.util.concurrent.atomic.AtomicBoolean(false)
        val workers = (0 until minOf(2, n)).map {
            Thread {
                try {
                    val buf = ByteArray(MAX_BYTES.toInt())
                    RandomAccessFile(file, "r").use { raf ->
                        while (!failed.get()) {
                            val i = next.getAndIncrement()
                            if (i >= n) break
                            val off = i * MAX_BYTES
                            val len = minOf(MAX_BYTES, total - off).toInt()
                            raf.seek(off)
                            raf.readFully(buf, 0, len)
                            var res: Pair<String, Int>? = null
                            for (attempt in 0 until 3) {
                                res = putSlice(token, buf, 0, len, name, mime)
                                if (res != null) break
                                try { Thread.sleep(800L * (attempt + 1)) } catch (_: InterruptedException) {}
                            }
                            if (res == null) { failed.set(true); break }
                            out[i] = res
                        }
                    }
                } catch (_: Throwable) {
                    failed.set(true)
                }
            }.also { it.start() }
        }
        workers.forEach { it.join() }
        if (failed.get() || out.any { it == null }) return null
        return out.map { it!! }
    }

    /** Tie uploaded slices into one media record; returns the descriptor, or null. Blocking. */
    private fun commitSlices(token: String, ex: Extract, w: Int, h: Int, parts: List<Pair<String, Int>>, thumbId: String? = null): JsonObject? {
        return try {
            val c = URL(baseUrl() + "/media/commit").openConnection() as HttpURLConnection
            c.requestMethod = "POST"
            c.doOutput = true
            c.connectTimeout = 30000
            c.readTimeout = 30000
            c.setRequestProperty("Authorization", "Bearer $token")
            c.setRequestProperty("Content-Type", "application/json")
            val body = JsonObject()
            body.addProperty("name", ex.name)
            body.addProperty("mime", ex.mime)
            body.addProperty("w", w)
            body.addProperty("h", h)
            if (ex.voice) body.addProperty("voice", true)
            if (ex.round) body.addProperty("round", true)
            if (ex.duration > 0) body.addProperty("duration", ex.duration)
            if (ex.wave.isNotEmpty()) body.addProperty("wave", ex.wave)
            if (thumbId != null) body.addProperty("thumb", thumbId)
            if (ex.title.isNotEmpty()) body.addProperty("title", ex.title)
            if (ex.performer.isNotEmpty()) body.addProperty("performer", ex.performer)
            val pa = JsonArray()
            val sa = JsonArray()
            for (part in parts) {
                pa.add(part.first)
                sa.add(part.second)
            }
            body.add("parts", pa)
            body.add("sizes", sa)
            val bytes = body.toString().toByteArray(Charsets.UTF_8)
            c.setFixedLengthStreamingMode(bytes.size)
            c.outputStream.use { it.write(bytes) }
            val j = JsonParser.parseString(readAll(c)).asJsonObject
            if (j.get("ok")?.asBoolean == true) j.getAsJsonObject("media") else null
        } catch (_: Throwable) {
            null
        }
    }

    /** One running download: bytes written so far, so stock can be answered part by part and its progress bar is real. */
    private class Dl {
        @Volatile var got = 0L
        @Volatile var done = false
        @Volatile var fail = false
        val lock = Object()
    }

    private val dls = ConcurrentHashMap<String, Dl>()

    private fun partFile(mediaId: String) = File(cacheFile(mediaId).path + ".part")

    /** Start (or join) the download of a file in the background. Null when the file is already cached. */
    private fun startDownload(token: String, mediaId: String): Dl? {
        val f = cacheFile(mediaId)
        if (f.exists() && f.length() > 0) return null
        synchronized(dls) {
            dls[mediaId]?.let { return it }
            if (f.exists() && f.length() > 0) return null
            val d = Dl()
            dls[mediaId] = d
            Thread {
                val tmp = partFile(mediaId)
                try {
                    var expected = -1L
                    var attempt = 0
                    while (true) {
                        try {
                            val resume = d.got
                            val c = URL(baseUrl() + "/media/" + mediaId).openConnection() as HttpURLConnection
                            c.connectTimeout = 30000
                            c.readTimeout = 120000
                            c.setRequestProperty("Authorization", "Bearer $token")
                            if (resume > 0) c.setRequestProperty("Range", "bytes=$resume-")
                            val code = c.responseCode
                            if (code !in 200..299) throw java.io.IOException("http $code")
                            val skip = if (resume > 0 && code != 206) resume else 0L
                            if (expected < 0) expected = (if (skip > 0) 0L else resume) + c.contentLengthLong.let { if (it < 0) 0L else it }
                            c.inputStream.use { ins ->
                                var sk = skip
                                while (sk > 0) { val k = ins.skip(sk); if (k <= 0) throw java.io.IOException("skip"); sk -= k }
                                java.io.FileOutputStream(tmp, resume > 0).use { out ->
                                    val buf = ByteArray(64 * 1024)
                                    while (true) {
                                        val n = ins.read(buf)
                                        if (n < 0) break
                                        out.write(buf, 0, n)
                                        d.got += n
                                        synchronized(d.lock) { d.lock.notifyAll() }
                                    }
                                }
                            }
                            if (expected > 0 && d.got < expected) throw java.io.IOException("short")
                            break
                        } catch (e: Throwable) {
                            attempt++
                            if (attempt > 6 || (d.got > 0 && !tmp.exists())) throw e
                            try { Thread.sleep(700L * attempt) } catch (_: InterruptedException) { }
                        }
                    }
                    if (tmp.length() <= 0 || !tmp.renameTo(f)) throw java.io.IOException("empty")
                    d.done = true
                } catch (_: Throwable) {
                    d.fail = true
                    try { tmp.delete() } catch (_: Throwable) { }
                } finally {
                    synchronized(d.lock) { d.lock.notifyAll() }
                    dls.remove(mediaId)
                }
            }.start()
            return d
        }
    }

    /** One HTTP Range read of [offset, offset+limit) from the server; null when the server cannot answer it. */
    private fun rangeBytes(token: String, mediaId: String, offset: Long, limit: Int): ByteArray? {
        return try {
            val c = URL(baseUrl() + "/media/" + mediaId).openConnection() as HttpURLConnection
            c.connectTimeout = 30000
            c.readTimeout = 60000
            c.setRequestProperty("Authorization", "Bearer $token")
            c.setRequestProperty("Range", "bytes=$offset-${offset + limit - 1}")
            if (c.responseCode != 206) { c.disconnect(); return null }
            c.inputStream.use { it.readBytes() }.takeIf { it.isNotEmpty() }
        } catch (_: Throwable) {
            null
        }
    }

    /** Wait until bytes [0, upTo) exist (or the download ended). Returns the file to read from, or null on failure. */
    private fun fileWithBytes(token: String, mediaId: String, upTo: Long): File? {
        val f = cacheFile(mediaId)
        if (f.exists() && f.length() > 0) return f
        val d = startDownload(token, mediaId) ?: return f.takeIf { it.exists() && it.length() > 0 }
        var lastGot = -1L
        var lastMove = System.currentTimeMillis()
        while (true) {
            if (f.exists() && f.length() > 0) return f
            if (d.fail) return null
            if (d.got >= upTo) return partFile(mediaId).takeIf { it.exists() } ?: f.takeIf { it.exists() }
            if (d.got != lastGot) { lastGot = d.got; lastMove = System.currentTimeMillis() }
            if (System.currentTimeMillis() - lastMove > 120000) return null
            synchronized(d.lock) { if (!d.done && !d.fail && d.got < upTo) d.lock.wait(200) }
        }
    }

    /** Make sure the whole file is in the disk cache. Blocking. */
    private fun ensureCached(token: String, mediaId: String): File? = fileWithBytes(token, mediaId, Long.MAX_VALUE)

    private fun serve(f: File, offset: Long, limit: Int, photo: Boolean, onComplete: RequestDelegate?, ts: RequestDelegateTimestamp?) {
        try {
            val src = if (!f.exists() && f.path.endsWith(".part")) File(f.path.removeSuffix(".part")) else f
            RandomAccessFile(src, "r").use { raf ->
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
            is TLRPC.TL_messages_uploadMedia -> return uploadMedia(req, onComplete, ts)
            is TLRPC.TL_messages_sendMedia -> return sendMedia(req, onComplete, ts)
            is TLRPC.TL_messages_sendMultiMedia -> return sendMultiMedia(req, onComplete, ts)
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
                var mediaId = mediaIdOf(id, hash)
                val wantThumb = (req.location as? TLRPC.TL_inputDocumentFileLocation)?.thumb_size?.isNotEmpty() == true
                if (wantThumb) thumbFor(mediaId)?.let { mediaId = it }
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
                    // answer as soon as THIS part has arrived, so stock's download progress follows the real transfer
                    // a part far ahead of the running download (a video seeking to its end index, or playing before the file is in) is fetched by HTTP Range instead of waiting for everything before it
                    val ahead = !photo && offset > (dls[mediaId]?.got ?: 0L) + 2L * 1024 * 1024
                    if (ahead) {
                        startDownload(token, mediaId)
                        val bytes = rangeBytes(token, mediaId, offset, limit)
                        if (bytes != null) {
                            val r = TLRPC.TL_upload_file()
                            r.type = TLRPC.TL_storage_fileUnknown()
                            r.mtime = 0
                            val nb = NativeByteBuffer(bytes.size)
                            nb.writeBytes(bytes, 0, bytes.size)
                            nb.position(0)
                            r.bytes = nb
                            PnApi.reply(onComplete, ts, r, null)
                            return@Thread
                        }
                    }
                    val f = fileWithBytes(token, mediaId, offset + limit)
                    if (f == null) PnApi.reply(onComplete, ts, null, PnApi.error("LOCATION_INVALID"))
                    else serve(f, offset, limit, photo, onComplete, ts)
                }.start()
                return true
            }
        }
        return false
    }

    /** Upload a spilled (on-disk) file in 20 MB slices; the file is deleted afterwards. Blocking. */
    private fun uploadSpilled(token: String, ex: Extract, file: File, err: Array<String>): String? {
        try {
            val total = file.length()
            if (total <= 0) {
                err[0] = "FILE_PARTS_INVALID"
                return null
            }
            if (total > MAX_TOTAL) {
                err[0] = "FILE_SIZE_EXTREMELY_BIG"
                return null
            }
            var w = ex.width
            var h = ex.height
            if (ex.isPhoto) {
                val o = BitmapFactory.Options().also { it.inJustDecodeBounds = true }
                BitmapFactory.decodeFile(file.path, o)
                w = o.outWidth.coerceAtLeast(0)
                h = o.outHeight.coerceAtLeast(0)
            }
            var thumbId: String? = null
            if (ex.thumb != null) {
                val tRaw = PnAvatar.peekParts(ex.thumb)
                if (tRaw != null && tRaw.isNotEmpty() && tRaw.size <= MAX_BYTES) {
                    var tw = 0
                    var th = 0
                    val o = BitmapFactory.Options().also { it.inJustDecodeBounds = true }
                    BitmapFactory.decodeByteArray(tRaw, 0, tRaw.size, o)
                    tw = o.outWidth.coerceAtLeast(0)
                    th = o.outHeight.coerceAtLeast(0)
                    thumbId = put(token, tRaw, Extract(ex.thumb, true, "image/jpeg", "thumb.jpg"), tw, th)?.get("id")?.asString
                }
            }
            val parts = uploadFileSliced(token, file, total, ex.name, ex.mime)
            if (parts == null) {
                err[0] = "MEDIA_EMPTY"
                return null
            }
            val desc = commitSlices(token, ex, w, h, parts, thumbId)
            val mediaId = desc?.get("id")?.asString
            if (mediaId == null) err[0] = "MEDIA_EMPTY"
            return mediaId
        } catch (_: Throwable) {
            err[0] = "MEDIA_EMPTY"
            return null
        }
    }

    /** Full-size profile photo or video: same pipeline as chat media. Blocking; keeps the collected bytes (caller discards). */
    internal fun uploadProfileFile(token: String, f: TLRPC.InputFile?, video: Boolean, err: Array<String>): String? =
        uploadOne(token, Extract(f, !video, if (video) "video/mp4" else "image/jpeg", if (video) "profile.mp4" else "profile.jpg"), err)

    /** Upload a local file (migration tool). Up to 20 MB in one request, bigger ones in slices. Blocking. */
    internal fun uploadLocalFile(token: String, file: File, mime: String, name: String, isPhoto: Boolean, w: Int, h: Int, duration: Int, err: Array<String>, voice: Boolean = false, wave: ByteArray? = null, round: Boolean = false, thumbJpeg: ByteArray? = null, title: String = "", performer: String = ""): String? {
        try {
            val waveB64 = if (wave != null && wave.isNotEmpty()) android.util.Base64.encodeToString(wave, android.util.Base64.NO_WRAP) else ""
            val ex = Extract(null, isPhoto, mime, name, voice, duration, waveB64, null, w, h, null, round, title, performer)
            var thumbId: String? = null
            if (thumbJpeg != null && thumbJpeg.isNotEmpty() && thumbJpeg.size <= MAX_BYTES) {
                val o = BitmapFactory.Options().also { it.inJustDecodeBounds = true }
                BitmapFactory.decodeByteArray(thumbJpeg, 0, thumbJpeg.size, o)
                thumbId = put(token, thumbJpeg, Extract(null, true, "image/jpeg", "thumb.jpg"), o.outWidth.coerceAtLeast(0), o.outHeight.coerceAtLeast(0))?.get("id")?.asString
            }
            val total = file.length()
            if (total <= 0) { err[0] = "FILE_EMPTY"; return null }
            val desc: JsonObject?
            if (total <= MAX_BYTES) {
                desc = put(token, file.readBytes(), ex, w, h, thumbId)
            } else {
                val parts = uploadFileSliced(token, file, total, name, mime)
                if (parts == null) { err[0] = "UPLOAD_FAILED"; return null }
                desc = commitSlices(token, ex, w, h, parts, thumbId)
            }
            val id = desc?.get("id")?.asString
            if (id == null) err[0] = "UPLOAD_FAILED: " + lastFail
            return id
        } catch (e: Throwable) {
            noteFail("uploadLocalFile " + e.javaClass.simpleName + " " + (e.message ?: "").take(120))
            err[0] = "UPLOAD_FAILED: " + lastFail
            return null
        }
    }

    /** Downloaded copy of a media file (public profile media included). Blocking. */
    internal fun cachedFile(token: String, mediaId: String): File? = ensureCached(token, mediaId)

    /** Reel files only: remove a cached copy (and partial) of one media id. */
    internal fun dropCached(mediaId: String) {
        try { cacheFile(mediaId).delete(); partFile(mediaId).delete() } catch (_: Throwable) { }
    }

    /** Remove cached reel files not used for [days] days. [ids] are the reel media ids we recorded. Returns the ids kept. */
    internal fun purgeOlderThan(ids: Set<String>, days: Int): Set<String> {
        val cut = System.currentTimeMillis() - days * 86400000L
        val keep = HashSet<String>()
        for (id in ids) {
            try {
                val f = cacheFile(id)
                if (!f.exists()) { partFile(id).delete(); continue }
                if (f.lastModified() < cut) { f.delete(); partFile(id).delete() } else keep.add(id)
            } catch (_: Throwable) { }
        }
        return keep
    }

    internal fun touch(mediaId: String) { try { val f = cacheFile(mediaId); if (f.exists()) f.setLastModified(System.currentTimeMillis()) } catch (_: Throwable) { } }

    private class Extract(val file: TLRPC.InputFile?, val isPhoto: Boolean, val mime: String, val name: String, val voice: Boolean = false, val duration: Int = 0, val wave: String = "", val thumb: TLRPC.InputFile? = null, val width: Int = 0, val height: Int = 0, val refMediaId: String? = null, val round: Boolean = false, val title: String = "", val performer: String = "")

    /** Temporary on-device diagnostics while the send failure is being pinned down. */
    private fun diagSend(text: String) {
        if (!PN_DIAG) return
        org.telegram.messenger.AndroidUtilities.runOnUIThread {
            try {
                android.widget.Toast.makeText(org.telegram.messenger.ApplicationLoader.applicationContext, text, android.widget.Toast.LENGTH_LONG).show()
            } catch (_: Throwable) {
            }
        }
    }

    /** File reference and display metadata of an uploaded-media input, or null for inputs we do not handle. */
    private fun extract(m: TLRPC.InputMedia?): Extract? {
        if (m is TLRPC.TL_inputMediaUploadedPhoto) return Extract(m.file, true, "image/jpeg", "photo.jpg")
        if (m is TLRPC.TL_inputMediaUploadedDocument) {
            var mime = "application/octet-stream"
            var name = "file"
            var voice = false
            var duration = 0
            var wave = ""
            var width = 0
            var height = 0
            m.mime_type?.takeIf { it.isNotEmpty() }?.let { mime = it }
            for (a in m.attributes) {
                if (a is TLRPC.TL_documentAttributeFilename && !a.file_name.isNullOrEmpty()) name = a.file_name
                if (a is TLRPC.TL_documentAttributeAudio) {
                    duration = a.duration.coerceAtLeast(0.0).toInt()
                    voice = a.voice
                    a.waveform?.takeIf { it.isNotEmpty() }?.let { wave = android.util.Base64.encodeToString(it, android.util.Base64.NO_WRAP) }
                }
                if (a is TLRPC.TL_documentAttributeVideo) {
                    duration = a.duration.coerceAtLeast(0.0).toInt()
                    width = a.w.coerceAtLeast(0)
                    height = a.h.coerceAtLeast(0)
                }
            }
            return Extract(m.file, false, mime, name, voice, duration, wave, m.thumb, width, height)
        }
        // Already-uploaded reference (album items after messages.uploadMedia, forwards, re-sends): no bytes to upload.
        val ref = refOf(m)
        if (ref != null) return Extract(null, m is TLRPC.TL_inputMediaPhoto, "", "", refMediaId = ref)
        return null
    }

    /** Media id carried by an already-uploaded reference input: the file_reference marker first, the id+access_hash pair as fallback. */
    private fun refOf(m: TLRPC.InputMedia?): String? {
        val id: Long
        val hash: Long
        val ref: ByteArray?
        when (m) {
            is TLRPC.TL_inputMediaPhoto -> { val p = m.id ?: return null; id = p.id; hash = p.access_hash; ref = p.file_reference }
            is TLRPC.TL_inputMediaDocument -> { val d = m.id ?: return null; id = d.id; hash = d.access_hash; ref = d.file_reference }
            else -> return null
        }
        if (ref != null && ref.size == REF_PREFIX.length + 32) {
            val s = String(ref, Charsets.UTF_8)
            if (s.startsWith(REF_PREFIX) && HEX32.matches(s.substring(REF_PREFIX.length))) return s.substring(REF_PREFIX.length)
        }
        return mediaIdOf(id, hash)
    }

    /** Answers already given for a file id, so a retried messages.uploadMedia does not re-upload discarded bytes. */
    private val uploadedRefs = ConcurrentHashMap<Long, String>()

    /** Synthesized messages.uploadMedia answer: a messageMedia whose id/access_hash/file_reference all carry the media id, like stock gets from a real DC. */
    private fun descriptorFor(orig: TLRPC.InputMedia?, mediaId: String): TLRPC.MessageMedia {
        val (pid, hash) = idsOf(mediaId)
        val ref = (REF_PREFIX + mediaId).toByteArray(Charsets.UTF_8)
        val now = (System.currentTimeMillis() / 1000).toInt()
        val spoiler = orig?.spoiler == true
        if (orig is TLRPC.TL_inputMediaUploadedDocument || orig is TLRPC.TL_inputMediaDocument) {
            val d = TLRPC.TL_document()
            d.id = pid
            d.access_hash = hash
            d.file_reference = ref
            d.date = now
            d.dc_id = DC
            d.mime_type = (orig as? TLRPC.TL_inputMediaUploadedDocument)?.mime_type ?: "application/octet-stream"
            d.size = 0L
            d.thumbs = ArrayList()
            d.attributes = (orig as? TLRPC.TL_inputMediaUploadedDocument)?.attributes ?: ArrayList()
            val md = TLRPC.TL_messageMediaDocument()
            md.document = d
            md.flags = md.flags or 1
            md.spoiler = spoiler
            for (a in d.attributes) {
                if (a is TLRPC.TL_documentAttributeAudio) { md.voice = a.voice }
                if (a is TLRPC.TL_documentAttributeVideo) { md.video = true; md.round = a.round_message }
            }
            return md
        }
        val p = TLRPC.TL_photo()
        p.id = pid
        p.access_hash = hash
        p.file_reference = ref
        p.date = now
        p.dc_id = DC
        p.sizes = ArrayList()
        val mp = TLRPC.TL_messageMediaPhoto()
        mp.photo = p
        mp.flags = mp.flags or 1
        mp.spoiler = spoiler
        return mp
    }

    /**
     * messages.uploadMedia: stock converts every uploaded album item (and live-photo/cover flows) through this before
     * sending, replacing the Uploaded input with a reference. Missing this call is what killed albums: the request
     * fell through to a generic failure and stock marked every item as an error. Run it through our pipeline and
     * answer with a reference descriptor that sendMultiMedia later resolves back to the same media id.
     */
    private fun uploadMedia(req: TLRPC.TL_messages_uploadMedia, onComplete: RequestDelegate?, ts: RequestDelegateTimestamp?): Boolean {
        refOf(req.media)?.let {
            PnApi.reply(onComplete, ts, descriptorFor(req.media, it), null)
            return true
        }
        val ex = extract(req.media) ?: return false
        val sess = PnCtx.cur
        val token = sess.token
        if (token == null) {
            PnApi.reply(onComplete, ts, null, PnApi.error("AUTH_KEY_UNREGISTERED"))
            return true
        }
        Thread {
            PnCtx.with(sess) ctx@{
                val fid = ex.file?.id ?: 0L
                val cached = uploadedRefs[fid]
                if (cached != null) {
                    PnApi.reply(onComplete, ts, descriptorFor(req.media, cached), null)
                    return@ctx
                }
                val err = arrayOf("")
                val mediaId = uploadOne(token, ex, err)
                if (mediaId == null) {
                    diagSend("pn upload failed: " + err[0])
                    PnApi.reply(onComplete, ts, null, PnApi.error(err[0]))
                    return@ctx
                }
                if (uploadedRefs.size > 500) uploadedRefs.clear()
                uploadedRefs[fid] = mediaId
                PnAvatar.discard(ex.file)
                ex.thumb?.let { PnAvatar.discard(it) }
                PnApi.reply(onComplete, ts, descriptorFor(req.media, mediaId), null)
            }
        }.start()
        return true
    }

    /** Upload one file to the store, sliced into 20 MB parts when it is over the single-request limit; returns the media id, or null with err[0] set. Blocking. */
    fun uploadStoryMedia(token: String, m: TLRPC.InputMedia?, err: Array<String>): String? {
        val ex = extract(m) ?: run { err[0] = "MEDIA_INVALID"; return null }
        return uploadOne(token, ex, err)
    }

    private fun uploadOne(token: String, ex: Extract, err: Array<String>): String? {
        if (ex.refMediaId != null) return ex.refMediaId // reference to media already on the server: nothing to upload
        val spilled = PnAvatar.peekPartsFile(ex.file)
        if (spilled != null) return uploadSpilled(token, ex, spilled, err)
        val raw = PnAvatar.peekParts(ex.file)
        if (raw == null || raw.isEmpty()) {
            err[0] = "FILE_PARTS_INVALID"
            return null
        }
        if (raw.size > MAX_TOTAL) {
            err[0] = "FILE_SIZE_EXTREMELY_BIG"
            return null
        }
        var w = ex.width
        var h = ex.height
        if (ex.isPhoto) {
            val o = BitmapFactory.Options().also { it.inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(raw, 0, raw.size, o)
            w = o.outWidth.coerceAtLeast(0)
            h = o.outHeight.coerceAtLeast(0)
        }
        var thumbId: String? = null
        if (ex.thumb != null) {
            val tRaw = PnAvatar.peekParts(ex.thumb)
            if (tRaw != null && tRaw.isNotEmpty() && tRaw.size <= MAX_BYTES) {
                var tw = 0
                var th = 0
                val o = BitmapFactory.Options().also { it.inJustDecodeBounds = true }
                BitmapFactory.decodeByteArray(tRaw, 0, tRaw.size, o)
                tw = o.outWidth.coerceAtLeast(0)
                th = o.outHeight.coerceAtLeast(0)
                thumbId = put(token, tRaw, Extract(ex.thumb, true, "image/jpeg", "thumb.jpg"), tw, th)?.get("id")?.asString
            }
        }
        val desc: JsonObject?
        if (raw.size <= MAX_BYTES) {
            desc = put(token, raw, ex, w, h, thumbId)
        } else {
            val parts = ArrayList<Pair<String, Int>>()
            var off = 0
            var failed = false
            while (off < raw.size) {
                val n = minOf(MAX_BYTES, (raw.size - off).toLong()).toInt()
                val slice = putSlice(token, raw, off, n, ex.name, ex.mime)
                if (slice == null) {
                    failed = true
                    break
                }
                parts.add(slice)
                off += n
            }
            desc = if (failed) null else commitSlices(token, ex, w, h, parts, thumbId)
        }
        val mediaId = desc?.get("id")?.asString
        if (mediaId == null) err[0] = "MEDIA_EMPTY"
        return mediaId
    }

    private fun sendMedia(req: TLRPC.TL_messages_sendMedia, onComplete: RequestDelegate?, ts: RequestDelegateTimestamp?): Boolean {
        val peer = PnApi.resolve(req.peer) ?: return false
        val ex = extract(req.media) ?: return false
        val token = PnCtx.cur.token
        val caption = req.message ?: ""
        val replyTo = (req.reply_to as? TLRPC.TL_inputReplyToMessage)?.reply_to_msg_id?.toLong() ?: 0L
        val slot = PnVirtualAccount.virtualSlot()
        if (token == null) {
            PnApi.reply(onComplete, ts, null, PnApi.error("AUTH_KEY_UNREGISTERED"))
            return true
        }
        val sess = PnCtx.cur
        Thread {
            PnCtx.with(sess) ctx@{
            val err = arrayOf("")
            val mediaId = uploadOne(token, ex, err)
            if (mediaId == null) {
                diagSend("pn upload failed: " + err[0])
                PnApi.reply(onComplete, ts, null, PnApi.error(err[0]))
                return@ctx
            }
            val done = { res: JsonObject ->
                if (PnClient.ok(res)) {
                    PnAvatar.discard(ex.file)
                    ex.thumb?.let { PnAvatar.discard(it) }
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
                        PnBridge.applyStoredEntities(tmp, msg.ents)
                        PnBridge.addEntities(tmp)
                        if (tmp.entities.isNotEmpty()) { r.entities.addAll(tmp.entities); r.flags = r.flags or 128 }
                    } catch (_: Throwable) {
                    }
                    PnApi.reply(onComplete, ts, r, null)
                } else {
                    diagSend("pn send failed: " + PnClient.errorCode(res))
                    PnApi.reply(onComplete, ts, null, PnApi.error(PnApi.tgError(PnClient.errorCode(res))))
                }
            }
            if (peer.type == "channel") {
                val cp = mutableMapOf<String, Any?>("channel" to peer.id, "text" to caption, "reply_to" to replyTo, "media_id" to mediaId)
                PnEnts.put(cp, req.entities, caption)
                PnClient.requestWhenReady("channel.post", cp, done)
            } else {
                val cp = mutableMapOf<String, Any?>("to" to peer.id, "text" to caption, "reply_to" to replyTo, "media_id" to mediaId)
                PnEnts.put(cp, req.entities, caption)
                PnClient.requestWhenReady("msg.send", cp, done)
            }
            }
        }.start()
        return true
    }

    /**
     * Albums (stock messages.sendMultiMedia): every item uploads on its own, then each becomes one message
     * sharing one server group_id, and the reply is the new messages as updates (like forwardMessages).
     */
    private fun sendMultiMedia(req: TLRPC.TL_messages_sendMultiMedia, onComplete: RequestDelegate?, ts: RequestDelegateTimestamp?): Boolean {
        val peer = PnApi.resolve(req.peer) ?: return false
        val singles = req.multi_media
        if (singles.isEmpty()) return false
        if (extract(singles[0].media) == null) {
            diagSend("pn album: unsupported item " + singles[0].media?.javaClass?.simpleName)
            return false
        }
        val token = PnCtx.cur.token
        val replyTo = (req.reply_to as? TLRPC.TL_inputReplyToMessage)?.reply_to_msg_id?.toLong() ?: 0L
        val slot = PnVirtualAccount.virtualSlot()
        if (token == null) {
            PnApi.reply(onComplete, ts, null, PnApi.error("AUTH_KEY_UNREGISTERED"))
            return true
        }
        val sess = PnCtx.cur
        Thread {
            PnCtx.with(sess) ctx@{
            val groupId = java.util.concurrent.ThreadLocalRandom.current().nextLong(1L, Long.MAX_VALUE).toString()
            val uploads = ArrayList<Triple<TLRPC.TL_inputSingleMedia, String, Extract>>()
            val err = arrayOf("")
            for (single in singles) {
                val ex = extract(single.media)
                if (ex == null) {
                    err[0] = "MEDIA_INVALID"
                    break
                }
                val mediaId = uploadOne(token, ex, err)
                if (mediaId == null) break
                uploads.add(Triple(single, mediaId, ex))
            }
            if (uploads.isEmpty()) {
                diagSend("pn upload failed: " + err[0].ifEmpty { "MEDIA_EMPTY" })
                PnApi.reply(onComplete, ts, null, PnApi.error(err[0].ifEmpty { "MEDIA_EMPTY" }))
                return@ctx
            }
            val upd = TLRPC.TL_updates()
            upd.date = (System.currentTimeMillis() / 1000).toInt()
            upd.seq = 0
            val me = PnClient.me
            if (me != null) upd.users.add(PnBridge.makeUser(me.id, me.name.ifEmpty { me.number }, me.username, me.number))
            if (peer.type == "channel") upd.chats.add(PnBridge.makeChannel(peer.id, PnStore.channelTitle(peer.id), PnStore.channelUsername(peer.id)))
            else upd.users.add(PnBridge.makeUser(peer.id, PnStore.userTitle(peer.id), PnStore.userUsername(peer.id), ""))
            val pts = MessagesStorage.getInstance(slot).lastPtsValue
            var failed: String? = null

            fun next(k: Int) {
                if (k >= uploads.size) {
                    if (upd.updates.isEmpty()) {
                        diagSend("pn send failed: " + (failed ?: "unknown"))
                        PnApi.reply(onComplete, ts, null, PnApi.error(PnApi.tgError(failed ?: "unknown")))
                    } else PnApi.reply(onComplete, ts, upd, null)
                    return
                }
                val (single, mediaId, ex) = uploads[k]
                val params = mutableMapOf<String, Any?>(
                    "text" to (single.message ?: ""),
                    "media_id" to mediaId,
                    "group_id" to groupId,
                    "reply_to" to (if (k == 0) replyTo else 0L),
                )
                PnEnts.put(params, single.entities, single.message ?: "")
                val type: String
                if (peer.type == "channel") {
                    type = "channel.post"; params["channel"] = peer.id
                } else {
                    type = "msg.send"; params["to"] = peer.id
                }
                PnClient.requestWhenReady(type, params) { res ->
                    if (PnClient.ok(res)) {
                        PnAvatar.discard(ex.file)
                        ex.thumb?.let { PnAvatar.discard(it) }
                        val m = PnClient.parseMessage(res.getAsJsonObject("message"))
                        PnStore.saveMessage(m)
                        val stored = PnStore.getMessage(peer.type, peer.id, m.id)
                        if (stored != null) {
                            val idu = TL_update.TL_updateMessageID()
                            idu.id = m.id.toInt()
                            idu.random_id = single.random_id
                            upd.updates.add(idu)
                            val tm = PnBridge.makeMessage(stored, peer.type, peer.id, false)
                            if (peer.type == "channel") {
                                val u = TL_update.TL_updateNewChannelMessage()
                                u.message = tm; u.pts = pts + upd.updates.size; u.pts_count = 1
                                upd.updates.add(u)
                            } else {
                                val u = TL_update.TL_updateNewMessage()
                                u.message = tm; u.pts = pts + upd.updates.size; u.pts_count = 1
                                upd.updates.add(u)
                            }
                        }
                    } else if (failed == null) {
                        failed = PnClient.errorCode(res)
                    }
                    next(k + 1)
                }
            }
            next(0)
            }
        }.start()
        return true
    }
}
