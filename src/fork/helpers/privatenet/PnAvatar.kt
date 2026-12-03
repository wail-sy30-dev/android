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

    internal fun shrink(raw: ByteArray): String? {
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

    /** First frame of a video as JPEG bytes (the avatar thumbnail). */
    internal fun firstFrame(path: String): ByteArray? = try {
        val r = android.media.MediaMetadataRetriever()
        try {
            r.setDataSource(path)
            val bmp = r.getFrameAtTime(0, android.media.MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
            if (bmp == null) null else ByteArrayOutputStream().also { bmp.compress(Bitmap.CompressFormat.JPEG, 90, it) }.toByteArray()
        } finally {
            try { r.release() } catch (_: Throwable) { }
        }
    } catch (_: Throwable) {
        null
    }

    /**
     * Set a profile photo or video. The small avatar (what chat lists show) goes through avatar.set; the full-size photo
     * or the video goes through the media pipeline and is listed with profile.add, readable by everyone on the network.
     */
    private fun upload(inputFile: TLRPC.InputFile?, videoFile: TLRPC.InputFile?, channelId: Long?, onDone: (Boolean, String) -> Unit) {
        val sess = PnCtx.cur
        val token = sess.token
        Thread {
            PnCtx.with(sess) {
                val err = arrayOf("")
                var rawPhoto = peekParts(inputFile)
                var videoMediaId: String? = null
                if (videoFile != null) {
                    if (token == null) { onDone(false, "AUTH_KEY_UNREGISTERED"); return@with }
                    if (rawPhoto == null) {
                        var vf = peekPartsFile(videoFile)
                        var tmp: File? = null
                        if (vf == null) {
                            val vb = peekParts(videoFile)
                            if (vb != null) { tmp = File(ApplicationLoader.applicationContext.cacheDir, "pn_pv_" + videoFile.id); tmp.writeBytes(vb); vf = tmp }
                        }
                        if (vf != null) rawPhoto = firstFrame(vf.path)
                        try { tmp?.delete() } catch (_: Throwable) { }
                    }
                    videoMediaId = PnMedia.uploadProfileFile(token, videoFile, true, err)
                    if (videoMediaId == null) { discard(videoFile); discard(inputFile); onDone(false, "VIDEO_FILE_INVALID"); return@with }
                }
                val b64 = rawPhoto?.let { shrink(it) }
                if (b64 == null) {
                    diag("avatar: file " + (if (inputFile == null && videoFile == null) "missing" else "not an image"))
                    discard(inputFile); discard(videoFile)
                    onDone(false, "PHOTO_INVALID")
                    return@with
                }
                var photoMediaId: String? = null
                if (videoMediaId == null && token != null && rawPhoto != null) {
                    photoMediaId = PnMedia.uploadProfileFile(token, inputFile, false, arrayOf(""))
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
                        val mid = videoMediaId ?: photoMediaId
                        if (mid != null) {
                            val pp = mutableMapOf<String, Any?>("media_id" to mid)
                            if (channelId != null) pp["channel"] = channelId
                            PnClient.requestWhenReady("profile.add", pp) { pr ->
                                if (!PnClient.ok(pr)) diag("profile: " + PnClient.errorCode(pr))
                                discard(inputFile); discard(videoFile)
                                onDone(true, "")
                            }
                        } else {
                            discard(inputFile); discard(videoFile)
                            onDone(true, "")
                        }
                    } else {
                        diag("avatar: server refused (" + PnClient.errorCode(res) + ")")
                        discard(inputFile); discard(videoFile)
                        onDone(false, PnApi.tgError(PnClient.errorCode(res)))
                    }
                }
            }
        }.start()
    }

    // ---- profile photo / video list (full-size items; ids offset so they never collide with avatar versions) ----

    private const val PROFILE_BASE = 1_000_000_000_000_000L
    private class ProfileItem(val pid: Long, val mediaId: String, val video: Boolean, val ts: Long)
    private val profileItems = java.util.concurrent.ConcurrentHashMap<Long, ProfileItem>()

    private fun profilePhoto(it: ProfileItem): TLRPC.TL_photo {
        val ph = TLRPC.TL_photo()
        ph.id = PROFILE_BASE + it.pid
        ph.date = (it.ts / 1000).toInt()
        ph.dc_id = DC
        ph.access_hash = 1L
        ph.file_reference = ByteArray(0)
        for ((t, s) in listOf("a" to 160, "c" to 320, "x" to 800)) {
            val ps = TLRPC.TL_photoSize()
            ps.type = t; ps.w = s; ps.h = s; ps.size = 1
            ps.location = loc(ph.id)
            ph.sizes.add(ps)
        }
        if (it.video) {
            val vs = TLRPC.TL_videoSize()
            vs.type = "u"; vs.w = 800; vs.h = 800; vs.size = 1
            ph.video_sizes.add(vs)
            ph.flags = ph.flags or 2
        }
        return ph
    }

    /** Serve a profile item's file: the photo itself, the video, or a first-frame image for a video item. */
    private fun serveProfile(pid: Long, sizeType: String, offset: Long, limit: Int, onComplete: RequestDelegate?, ts: RequestDelegateTimestamp?) {
        val item = profileItems[pid]
        val sess = PnCtx.cur
        val token = sess.token
        if (item == null || token == null) { PnApi.reply(onComplete, ts, null, PnApi.error("LOCATION_INVALID")); return }
        Thread {
            PnCtx.with(sess) {
                var file = PnMedia.cachedFile(token, item.mediaId)
                val type: TLRPC.storage_FileType = if (item.video && sizeType == "u") TLRPC.TL_storage_fileMp4() else TLRPC.TL_storage_fileJpeg()
                if (file != null && item.video && sizeType != "u") {
                    val fr = File(ApplicationLoader.applicationContext.cacheDir, "pn_pframe_" + item.mediaId + ".jpg")
                    if (!fr.exists() || fr.length() == 0L) firstFrame(file.path)?.let { fr.writeBytes(it) }
                    file = if (fr.exists() && fr.length() > 0) fr else null
                }
                if (file == null) { PnApi.reply(onComplete, ts, null, PnApi.error("LOCATION_INVALID")); return@with }
                try {
                    RandomAccessFile(file, "r").use { raf ->
                        val from = offset.coerceAtMost(raf.length())
                        val n = minOf(limit.toLong(), raf.length() - from).toInt().coerceAtLeast(0)
                        val buf = ByteArray(n)
                        raf.seek(from); raf.readFully(buf)
                        val r = TLRPC.TL_upload_file()
                        r.type = type; r.mtime = 0
                        val nb = NativeByteBuffer(n); nb.writeBytes(buf, 0, n); nb.position(0)
                        r.bytes = nb
                        PnApi.reply(onComplete, ts, r, null)
                    }
                } catch (_: Throwable) {
                    PnApi.reply(onComplete, ts, null, PnApi.error("LOCATION_INVALID"))
                }
            }
        }.start()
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
                upload(req.file, req.video, null) { ok, err ->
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
                upload(up.file, up.video, sid) { ok, err ->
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
                PnClient.requestWhenReady("profile.list", mapOf("user" to uid)) { res ->
                    val r = TLRPC.TL_photos_photos()
                    val items = ArrayList<ProfileItem>()
                    if (PnClient.ok(res)) {
                        for (e in res.getAsJsonArray("items") ?: com.google.gson.JsonArray()) {
                            val o = e.asJsonObject
                            val it = ProfileItem(o.get("id").asLong, o.get("media_id").asString, o.get("video")?.asBoolean == true, o.get("ts")?.asLong ?: 0L)
                            profileItems[it.pid] = it
                            items.add(it)
                        }
                    }
                    if (items.isNotEmpty()) {
                        for (it in items.drop(req.offset).take(if (req.limit > 0) req.limit else 80)) r.photos.add(profilePhoto(it))
                        r.count = items.size
                    } else {
                        // photo set before profile lists existed: only the small avatar
                        if (ver > 0 && req.offset == 0) r.photos.add(photoResult(ver, 0L).photo)
                        r.count = r.photos.size
                    }
                    r.users.add(PnBridge.makeUser(uid, PnStore.userTitle(uid), PnStore.userUsername(uid), ""))
                    PnApi.reply(onComplete, ts, r, null)
                }
                return true
            }
            is TLRPC.TL_photos_deletePhotos -> {
                val me = PnClient.me ?: return false
                val pids = req.id.mapNotNull { (it as? TLRPC.TL_inputPhoto)?.id }.filter { it >= PROFILE_BASE }.map { it - PROFILE_BASE }
                if (pids.isNotEmpty()) {
                    // removing listed profile items; the small avatar follows the newest remaining one on the next list
                    fun del(k: Int) {
                        if (k >= pids.size) { PnApi.reply(onComplete, ts, TLRPC.TL_boolTrue(), null); return }
                        PnClient.requestWhenReady("profile.delete", mapOf("pid" to pids[k])) { del(k + 1) }
                    }
                    del(0)
                    return true
                }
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
                if (pl != null && pl.id >= PROFILE_BASE) {
                    serveProfile(pl.id - PROFILE_BASE, pl.thumb_size ?: "", req.offset, req.limit, onComplete, ts)
                    return true
                }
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
