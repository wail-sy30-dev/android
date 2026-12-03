package desu.inugram.helpers.privatenet

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
import org.telegram.messenger.ApplicationLoader
import org.telegram.tgnet.NativeByteBuffer
import org.telegram.tgnet.RequestDelegate
import org.telegram.tgnet.RequestDelegateTimestamp
import org.telegram.tgnet.TLObject
import org.telegram.tgnet.TLRPC
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.util.TreeMap

/**
 * Profile photos for accounts, channels and groups (avatars only, no media sending).
 * Uploads arrive as stock file parts, are shrunk to a small JPEG and stored on the server.
 */
object PnAvatar {

    private const val DC = 2
    private const val SPILL_BYTES = 24 * 1024 * 1024 // past this, collection continues on disk (2 GB files would not fit in memory)
    private val parts = HashMap<Long, TreeMap<Int, ByteArray>>()
    private val spilledIds = HashSet<Long>()
    private val partSizes = HashMap<Long, Int>()

    private fun spillFile(id: Long) = File(ApplicationLoader.applicationContext.cacheDir, "pn_ul_$id")

    private fun writePart(id: Long, f: File, part: Int, bytes: ByteArray) {
        val size = synchronized(partSizes) { partSizes[id] } ?: bytes.size
        RandomAccessFile(f, "rw").use { raf ->
            raf.seek(part.toLong() * size)
            raf.write(bytes)
        }
    }

    /** Collect one uploaded part: in memory up to the spill threshold, on disk past it. */
    private fun collect(fileId: Long, part: Int, bytes: ByteArray) {
        if (part == 0) synchronized(partSizes) { partSizes[fileId] = bytes.size }
        if (spilledIds.contains(fileId)) {
            writePart(fileId, spillFile(fileId), part, bytes)
            return
        }
        val m = synchronized(parts) { parts.getOrPut(fileId) { TreeMap() }[part] = bytes; parts[fileId]!! }
        var total = 0
        for (e in m.values) total += e.size
        if (total > SPILL_BYTES) {
            synchronized(parts) { parts.remove(fileId) }
            spilledIds.add(fileId)
            val f = spillFile(fileId)
            for (e in m.entries) writePart(fileId, f, e.key, e.value)
        }
    }

    private fun loc(id: Long): TLRPC.TL_fileLocationToBeDeprecated =
        TLRPC.TL_fileLocationToBeDeprecated().also {
            it.volume_id = id
            it.local_id = 1
        }

    fun userPhoto(ver: Long): TLRPC.UserProfilePhoto? {
        if (ver <= 0) return null
        val p = TLRPC.TL_userProfilePhoto()
        p.photo_id = ver
        p.dc_id = DC
        p.photo_small = loc(ver)
        p.photo_big = loc(ver)
        return p
    }

    fun channelPhoto(ver: Long): TLRPC.ChatPhoto? {
        if (ver <= 0) return null
        val p = TLRPC.TL_chatPhoto()
        p.photo_id = ver
        p.dc_id = DC
        p.photo_small = loc(ver)
        p.photo_big = loc(ver)
        return p
    }

    private fun cacheFile(kind: String, id: Long, ver: Long) =
        File(ApplicationLoader.applicationContext.cacheDir, "pn_avatar_${kind}_${id}_$ver.jpg")

    private fun bytesOf(b: NativeByteBuffer?): ByteArray? {
        if (b == null) return null
        // The stock uploader fills this buffer and leaves position at the end; the wire format is "everything
        // from 0 to limit" (see NativeByteBuffer.writeByteBuffer), so read it the same way.
        val n = b.limit()
        if (n <= 0) return ByteArray(0)
        val out = ByteArray(n)
        val pos = b.position()
        b.rewind()
        b.readBytes(out, false)
        b.position(pos)
        return out
    }

    private fun shrink(raw: ByteArray): String? {
        val bmp = BitmapFactory.decodeByteArray(raw, 0, raw.size) ?: return null
        val side = 320
        val scale = minOf(side.toFloat() / bmp.width, side.toFloat() / bmp.height, 1f)
        val w = (bmp.width * scale).toInt().coerceAtLeast(1)
        val h = (bmp.height * scale).toInt().coerceAtLeast(1)
        val sm = if (scale < 1f) Bitmap.createScaledBitmap(bmp, w, h, true) else bmp
        val os = ByteArrayOutputStream()
        var q = 85
        sm.compress(Bitmap.CompressFormat.JPEG, q, os)
        while (os.size() * 4 / 3 > 140000 && q > 30) {
            os.reset()
            q -= 15
            sm.compress(Bitmap.CompressFormat.JPEG, q, os)
        }
        return Base64.encodeToString(os.toByteArray(), Base64.NO_WRAP)
    }

    private fun assemble(f: TLRPC.InputFile?, remove: Boolean = true): ByteArray? {
        val id = f?.id ?: return null
        val m = (if (remove) synchronized(parts) { parts.remove(id) } else synchronized(parts) { parts[id] }) ?: return null
        val os = ByteArrayOutputStream()
        for (e in m.values) os.write(e)
        return os.toByteArray()
    }

    /** Same as takeParts but keeps the bytes, so a failed send can be retried. Pair with discard after success. */
    internal fun peekParts(f: TLRPC.InputFile?): ByteArray? = assemble(f, remove = false)

    /** Same as takePartsFile but keeps the spill file for retries. The caller must NOT delete the file. */
    internal fun peekPartsFile(f: TLRPC.InputFile?): File? {
        val id = f?.id ?: return null
        if (!spilledIds.contains(id)) return null
        val file = spillFile(id)
        return if (file.exists()) file else null
    }

    /** Drop everything collected for an upload after its message was accepted by the server. */
    internal fun discard(f: TLRPC.InputFile?) {
        val id = f?.id ?: return
        synchronized(parts) { parts.remove(id) }
        spilledIds.remove(id)
        synchronized(partSizes) { partSizes.remove(id) }
        try { spillFile(id).delete() } catch (_: Throwable) {
        }
    }

    /** Upload parts of a finished stock upload (used by media sending). Removes them. Null for spilled uploads - take those with takePartsFile. */
    internal fun takeParts(f: TLRPC.InputFile?): ByteArray? = assemble(f)

    /** A spilled upload as a file (caller deletes it). Removes it from the collector. */
    internal fun takePartsFile(f: TLRPC.InputFile?): File? {
        val id = f?.id ?: return null
        if (!spilledIds.remove(id)) return null
        synchronized(partSizes) { partSizes.remove(id) }
        val file = spillFile(id)
        return if (file.exists()) file else null
    }

    private fun diag(text: String) {
        if (!PN_DIAG) return
        org.telegram.messenger.AndroidUtilities.runOnUIThread {
            try {
                android.widget.Toast.makeText(ApplicationLoader.applicationContext, text, android.widget.Toast.LENGTH_LONG).show()
            } catch (_: Throwable) {
            }
        }
    }

    private fun upload(inputFile: TLRPC.InputFile?, channelId: Long?, onDone: (Boolean, String) -> Unit) {
        val raw = assemble(inputFile)
        val b64 = raw?.let { shrink(it) }
        if (b64 == null) {
            diag("avatar: file " + (if (inputFile == null) "missing" else if (raw == null) "parts missing" else "not an image (" + raw.size + " bytes)"))
            onDone(false, "PHOTO_INVALID")
            return
        }
        val params = mutableMapOf<String, Any?>("data" to b64)
        if (channelId != null) params["channel"] = channelId
        PnClient.requestWhenReady("avatar.set", params) { res ->
            if (PnClient.ok(res)) {
                val ver = res.get("photo")?.asLong ?: 0L
                try {
                    val kind = if (channelId != null) "c" else "u"
                    val id = channelId ?: (PnClient.me?.id ?: 0L)
                    cacheFile(kind, id, ver).writeBytes(Base64.decode(b64, Base64.NO_WRAP))
                } catch (_: Throwable) {
                }
                if (channelId != null) {
                    PnStore.getChannel(channelId)?.let { PnStore.saveChannel(it.copy(photo = ver)) }
                    PnBridge.onChannelChanged(channelId)
                } else {
                    PnClient.me?.let { PnLive.userChanged(it.copy(photo = ver)) }
                }
                onDone(true, "")
            } else {
                diag("avatar: server refused (" + PnClient.errorCode(res) + ")")
                onDone(false, PnApi.tgError(PnClient.errorCode(res)))
            }
        }
    }

    private fun photoResult(ver: Long, userId: Long): TLRPC.TL_photos_photo {
        val ph = TLRPC.TL_photo()
        ph.id = ver
        ph.date = (System.currentTimeMillis() / 1000).toInt()
        ph.dc_id = DC
        ph.access_hash = 1L
        ph.file_reference = ByteArray(0)
        for ((t, s) in listOf("a" to 160, "c" to 320)) {
            val ps = TLRPC.TL_photoSize()
            ps.type = t
            ps.w = s
            ps.h = s
            ps.size = 1
            ps.location = loc(ver)
            ph.sizes.add(ps)
        }
        val r = TLRPC.TL_photos_photo()
        r.photo = ph
        if (userId != 0L) r.users.add(PnBridge.makeUser(userId, PnStore.userTitle(userId), PnStore.userUsername(userId), ""))
        return r
    }

    @JvmStatic
    fun handle(req: TLObject, onComplete: RequestDelegate?, ts: RequestDelegateTimestamp?): Boolean {
        when (req) {
            is TLRPC.TL_upload_saveFilePart -> {
                val b = bytesOf(req.bytes) ?: return false
                collect(req.file_id, req.file_part, b)
                PnApi.reply(onComplete, ts, TLRPC.TL_boolTrue(), null)
                return true
            }
            is TLRPC.TL_upload_saveBigFilePart -> {
                val b = bytesOf(req.bytes) ?: return false
                collect(req.file_id, req.file_part, b)
                PnApi.reply(onComplete, ts, TLRPC.TL_boolTrue(), null)
                return true
            }
            is TLRPC.TL_photos_uploadProfilePhoto -> {
                upload(req.file, null) { ok, err ->
                    val me = PnClient.me
                    if (ok && me != null) PnApi.reply(onComplete, ts, photoResult(PnStore.userPhoto(me.id), me.id), null)
                    else PnApi.reply(onComplete, ts, null, PnApi.error(err))
                }
                return true
            }
            is TLRPC.TL_channels_editPhoto -> {
                val sid = (req.channel as? TLRPC.TL_inputChannel)?.let { it.channel_id - PnBridge.CHANNEL_ID_BASE } ?: return false
                val up = req.photo as? TLRPC.TL_inputChatUploadedPhoto
                if (up == null) {
                    PnClient.requestWhenReady("avatar.set", mapOf("channel" to sid, "data" to "")) { res ->
                        if (PnClient.ok(res)) {
                            PnStore.getChannel(sid)?.let { PnStore.saveChannel(it.copy(photo = 0L)) }
                            PnBridge.onChannelChanged(sid)
                            PnApi.reply(onComplete, ts, TLRPC.TL_updates().also { it.date = (System.currentTimeMillis() / 1000).toInt() }, null)
                        } else {
                            PnApi.reply(onComplete, ts, null, PnApi.error(PnApi.tgError(PnClient.errorCode(res))))
                        }
                    }
                    return true
                }
                upload(up.file, sid) { ok, err ->
                    if (ok) PnApi.reply(onComplete, ts, TLRPC.TL_updates().also { it.date = (System.currentTimeMillis() / 1000).toInt() }, null)
                    else PnApi.reply(onComplete, ts, null, PnApi.error(err))
                }
                return true
            }
            is TLRPC.TL_photos_getUserPhotos -> {
                val uid: Long = when (val iu = req.user_id) {
                    is TLRPC.TL_inputUserSelf -> PnClient.me?.id ?: return false
                    is TLRPC.TL_inputUser -> iu.user_id - PnVirtualAccount.ID_BASE
                    else -> return false
                }
                val ver = if (PnClient.me?.id == uid) maxOf(PnStore.userPhoto(uid), PnClient.me?.photo ?: 0L) else PnStore.userPhoto(uid)
                val r = TLRPC.TL_photos_photos()
                if (ver > 0 && req.offset == 0) r.photos.add(photoResult(ver, 0L).photo)
                r.count = r.photos.size
                r.users.add(PnBridge.makeUser(uid, PnStore.userTitle(uid), PnStore.userUsername(uid), ""))
                PnApi.reply(onComplete, ts, r, null)
                return true
            }
            is TLRPC.TL_photos_deletePhotos -> {
                val me = PnClient.me ?: return false
                PnClient.requestWhenReady("avatar.set", mapOf("data" to "")) { res ->
                    if (PnClient.ok(res)) {
                        PnLive.userChanged(me.copy(photo = 0L))
                        PnApi.reply(onComplete, ts, TLRPC.TL_boolTrue(), null)
                    } else {
                        PnApi.reply(onComplete, ts, null, PnApi.error(PnApi.tgError(PnClient.errorCode(res))))
                    }
                }
                return true
            }
            is TLRPC.TL_photos_updateProfilePhoto -> {
                // "remove photo": an empty input photo
                PnClient.requestWhenReady("avatar.set", mapOf("data" to "")) { res ->
                    if (PnClient.ok(res)) {
                        PnClient.me?.let { PnLive.userChanged(it.copy(photo = 0L)) }
                        PnApi.reply(onComplete, ts, TLRPC.TL_photos_photo(), null)
                    } else {
                        PnApi.reply(onComplete, ts, null, PnApi.error(PnApi.tgError(PnClient.errorCode(res))))
                    }
                }
                return true
            }
            is TLRPC.TL_upload_getFile -> {
                val pl = req.location as? TLRPC.TL_inputPhotoFileLocation
                if (pl != null) {
                    // full-size view from a photo list: the photo id is the avatar version
                    val serveBytes = { data: ByteArray ->
                        val from = req.offset.toInt().coerceAtMost(data.size)
                        val to = (from + req.limit).coerceAtMost(data.size)
                        val r = TLRPC.TL_upload_file()
                        r.type = TLRPC.TL_storage_fileJpeg()
                        r.mtime = 0
                        val nb = NativeByteBuffer(to - from)
                        nb.writeBytes(data, from, to - from)
                        nb.position(0)
                        r.bytes = nb
                        PnApi.reply(onComplete, ts, r, null)
                    }
                    val cached = ApplicationLoader.applicationContext.cacheDir.listFiles { f -> f.name.startsWith("pn_avatar_") && f.name.endsWith("_" + pl.id + ".jpg") }?.firstOrNull()
                    if (cached != null) {
                        serveBytes(cached.readBytes())
                    } else {
                        PnClient.requestWhenReady("avatar.get", mapOf("ver" to pl.id)) { res ->
                            val b64 = if (PnClient.ok(res)) res.get("data")?.asString ?: "" else ""
                            if (b64.isEmpty()) PnApi.reply(onComplete, ts, null, PnApi.error("LOCATION_INVALID"))
                            else serveBytes(Base64.decode(b64, Base64.NO_WRAP))
                        }
                    }
                    return true
                }
                val l = req.location as? TLRPC.TL_inputPeerPhotoFileLocation ?: return false
                val kind: String
                val id: Long
                when (val p = l.peer) {
                    is TLRPC.TL_inputPeerUser -> { kind = "u"; id = p.user_id - PnVirtualAccount.ID_BASE }
                    is TLRPC.TL_inputPeerSelf -> { kind = "u"; id = PnClient.me?.id ?: return false }
                    is TLRPC.TL_inputPeerChannel -> { kind = "c"; id = p.channel_id - PnBridge.CHANNEL_ID_BASE }
                    else -> return false
                }
                val ver = l.photo_id
                val f = cacheFile(kind, id, ver)
                val serve = { data: ByteArray ->
                    val from = req.offset.toInt().coerceAtMost(data.size)
                    val to = (from + req.limit).coerceAtMost(data.size)
                    val r = TLRPC.TL_upload_file()
                    r.type = TLRPC.TL_storage_fileJpeg()
                    r.mtime = 0
                    val nb = NativeByteBuffer(to - from)
                    nb.writeBytes(data, from, to - from)
                    nb.position(0)
                    r.bytes = nb
                    PnApi.reply(onComplete, ts, r, null)
                }
                if (f.exists()) {
                    serve(f.readBytes())
                } else {
                    val params = if (kind == "c") mapOf("channel" to id) else mapOf("user" to id)
                    PnClient.requestWhenReady("avatar.get", params) { res ->
                        val b64 = if (PnClient.ok(res)) res.get("data")?.asString ?: "" else ""
                        if (b64.isEmpty()) {
                            PnApi.reply(onComplete, ts, null, PnApi.error("LOCATION_INVALID"))
                        } else {
                            val bytes = Base64.decode(b64, Base64.NO_WRAP)
                            try { f.writeBytes(bytes) } catch (_: Throwable) { }
                            serve(bytes)
                        }
                    }
                }
                return true
            }
        }
        return false
    }
}
