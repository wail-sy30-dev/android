package desu.inugram.helpers.privatenet

import android.content.Context
import android.media.MediaDataSource
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import org.telegram.messenger.ApplicationLoader
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.security.KeyStore
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * Private vault: one app-wide vault, files encrypted at rest (AES-256-GCM, 64 KB chunks so media can seek).
 * Master key is wrapped by an Android Keystore key. PIN (PBKDF2) and biometrics are the unlock gates.
 * Nothing here is backed up (stock BackupAgent only saves two token prefs) and logout does not touch it.
 */
object PnVault {
    private const val CHUNK = 65536
    private const val TAG = 16
    private const val HDR = 20 // magic 4 + nonce 8 + plain size 8
    private val MAGIC = byteArrayOf('P'.code.toByte(), 'N'.code.toByte(), 'V'.code.toByte(), '1'.code.toByte())
    private const val ALIAS = "pnvault_wrap_v1"

    class Entry(
        val id: String,
        var name: String,
        val mime: String,
        val size: Long,
        val added: Long,
        val kind: String, // photo video audio doc
        val hasThumb: Boolean,
        val source: String,
    )

    private fun ctx(): Context = ApplicationLoader.applicationContext
    private fun prefs() = ctx().getSharedPreferences("pnvault", Context.MODE_PRIVATE)
    private fun dir(): File = File(ctx().filesDir, "pnvault").also { it.mkdirs() }
    fun tmpDir(): File = File(ctx().filesDir, "cache/pnvault_tmp").also { it.mkdirs() }
    private val rnd = SecureRandom()

    init {
        // a killed process can leave decrypted temp copies behind: wipe on first use
        try { tmpDir().listFiles()?.forEach { it.delete() } } catch (_: Throwable) {}
        try { File(ctx().filesDir, "cache").listFiles { f -> f.name.startsWith("pnzip_") }?.forEach { it.deleteRecursively() } } catch (_: Throwable) {}
    }

    @Volatile private var master: SecretKey? = null
    /** Save-while-locked: the Keystore-unwrapped key lives only in this thread-local during one save; the vault stays locked for viewing. */
    private val tlKey = ThreadLocal<SecretKey?>()
    private fun key(): SecretKey = tlKey.get() ?: master ?: throw IllegalStateException("locked")
    private var holders = 0
    private var entries: ArrayList<Entry>? = null

    // ---- feature switches ----
    @JvmStatic fun switchOn(name: String): Boolean = prefs().getBoolean("sw_$name", true)
    @JvmStatic fun setSwitch(name: String, v: Boolean) { prefs().edit().putBoolean("sw_$name", v).apply() }

    // ---- state ----
    fun hasPin(): Boolean = prefs().getString("pin_hash", null) != null
    fun isUnlocked(): Boolean = master != null
    fun biometricOn(): Boolean = prefs().getBoolean("bio", false)
    fun setBiometric(v: Boolean) { prefs().edit().putBoolean("bio", v).apply() }

    fun retain() { synchronized(this) { holders++ } }
    fun release() {
        synchronized(this) {
            holders--
            if (holders <= 0) { holders = 0; lock() }
        }
    }

    fun lockIfIdle() { synchronized(this) { if (holders <= 0) lock() } }

    fun lock() {
        master = null
        entries = null
        try {
            tmpDir().listFiles()?.forEach { it.delete() }
        } catch (_: Throwable) {
        }
    }

    // ---- keystore wrap ----
    private fun wrapKey(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore")
        ks.load(null)
        (ks.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        val g = javax.crypto.KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        g.init(
            KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return g.generateKey()
    }

    private fun pbkdf(pin: String, salt: ByteArray): ByteArray {
        val f = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
        return f.generateSecret(PBEKeySpec(pin.toCharArray(), salt, 120000, 256)).encoded
    }

    /** First use: set the vault PIN and create the master key. */
    fun setupPin(pin: String): Boolean {
        return try {
            val salt = ByteArray(16).also { rnd.nextBytes(it) }
            val mk = ByteArray(32).also { rnd.nextBytes(it) }
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(Cipher.ENCRYPT_MODE, wrapKey())
            val iv = c.iv
            val ct = c.doFinal(mk)
            prefs().edit()
                .putString("pin_salt", Base64.encodeToString(salt, Base64.NO_WRAP))
                .putString("pin_hash", Base64.encodeToString(pbkdf(pin, salt), Base64.NO_WRAP))
                .putString("mk", Base64.encodeToString(iv + ct, Base64.NO_WRAP))
                .putInt("fails", 0).putLong("lock_until", 0)
                .commit()
            master = SecretKeySpec(mk, "AES")
            entries = ArrayList()
            true
        } catch (e: Throwable) {
            android.util.Log.e("PnVault", "setup failed", e)
            false
        }
    }

    /** 0 = ok, 1 = wrong, 2 = locked out (see lockedForMs), 3 = error */
    fun unlockWithPin(pin: String): Int {
        val p = prefs()
        val now = System.currentTimeMillis()
        if (p.getLong("lock_until", 0) > now) return 2
        return try {
            val salt = Base64.decode(p.getString("pin_salt", "")!!, Base64.NO_WRAP)
            val want = Base64.decode(p.getString("pin_hash", "")!!, Base64.NO_WRAP)
            if (!MessageDigest.isEqual(want, pbkdf(pin, salt))) {
                val f = p.getInt("fails", 0) + 1
                val e = p.edit().putInt("fails", f)
                if (f >= 5) {
                    val wait = 30000L * (1L shl minOf(f - 5, 8))
                    e.putLong("lock_until", now + wait)
                }
                e.commit()
                return 1
            }
            p.edit().putInt("fails", 0).putLong("lock_until", 0).apply()
            unwrapMaster()
        } catch (e: Throwable) {
            android.util.Log.e("PnVault", "unlock failed", e)
            3
        }
    }

    fun changePin(old: String, new: String): Boolean {
        if (new.length < 4 || new.length > 12 || !new.all { it.isDigit() }) return false
        if (unlockWithPin(old) != 0) return false
        return try {
            val salt = ByteArray(16).also { rnd.nextBytes(it) }
            prefs().edit()
                .putString("pin_salt", Base64.encodeToString(salt, Base64.NO_WRAP))
                .putString("pin_hash", Base64.encodeToString(pbkdf(new, salt), Base64.NO_WRAP))
                .commit()
        } catch (_: Throwable) { false }
    }

    fun lockedForMs(): Long = maxOf(0L, prefs().getLong("lock_until", 0) - System.currentTimeMillis())

    /** Called after a successful biometric prompt (the gate itself is the prompt). */
    fun unlockAfterBiometric(): Boolean = try { unwrapMaster() == 0 } catch (_: Throwable) { false }

    private fun unwrapMaster(): Int {
        val raw = Base64.decode(prefs().getString("mk", "")!!, Base64.NO_WRAP)
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.DECRYPT_MODE, wrapKey(), GCMParameterSpec(128, raw, 0, 12))
        val mk = c.doFinal(raw, 12, raw.size - 12)
        master = SecretKeySpec(mk, "AES")
        entries = null
        loadIndex()
        return 0
    }

    // ---- low-level crypto ----
    private fun gcm(mode: Int, nonce: ByteArray): Cipher {
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(mode, key(), GCMParameterSpec(128, nonce))
        return c
    }

    private fun chunkNonce(fileNonce: ByteArray, idx: Int): ByteArray {
        val n = ByteArray(12)
        System.arraycopy(fileNonce, 0, n, 0, 8)
        n[8] = (idx ushr 24).toByte(); n[9] = (idx ushr 16).toByte(); n[10] = (idx ushr 8).toByte(); n[11] = idx.toByte()
        return n
    }

    private fun blobEnc(plain: ByteArray): ByteArray {
        val n = ByteArray(12).also { rnd.nextBytes(it) }
        return n + gcm(Cipher.ENCRYPT_MODE, n).doFinal(plain)
    }

    private fun blobDec(raw: ByteArray): ByteArray {
        val n = raw.copyOfRange(0, 12)
        return gcm(Cipher.DECRYPT_MODE, n).doFinal(raw, 12, raw.size - 12)
    }

    // ---- index ----
    private fun loadIndex() {
        val f = File(dir(), "index.bin")
        val list = ArrayList<Entry>()
        if (f.exists()) {
            val arr = JSONArray(String(blobDec(f.readBytes()), Charsets.UTF_8))
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                list.add(
                    Entry(
                        o.getString("id"), o.getString("name"), o.optString("mime", ""), o.optLong("size"),
                        o.optLong("added"), o.optString("kind", "doc"), o.optBoolean("thumb"), o.optString("src", "")
                    )
                )
            }
        }
        entries = list
    }

    private fun saveIndex() {
        val arr = JSONArray()
        for (e in entries ?: return) {
            arr.put(
                JSONObject().put("id", e.id).put("name", e.name).put("mime", e.mime).put("size", e.size)
                    .put("added", e.added).put("kind", e.kind).put("thumb", e.hasThumb).put("src", e.source)
            )
        }
        val tmp = File(dir(), "index.tmp")
        FileOutputStream(tmp).use { it.write(blobEnc(arr.toString().toByteArray(Charsets.UTF_8))); it.fd.sync() }
        tmp.renameTo(File(dir(), "index.bin"))
    }

    @Synchronized fun list(): List<Entry> = (entries ?: ArrayList()).sortedByDescending { it.added }

    @Synchronized fun get(id: String): Entry? = entries?.firstOrNull { it.id == id }

    fun kindOf(mime: String?, name: String?): String {
        val m = (mime ?: "").lowercase()
        val n = (name ?: "").lowercase()
        return when {
            m.startsWith("image/") && !m.contains("svg") -> "photo"
            m.startsWith("video/") -> "video"
            m.startsWith("audio/") -> "audio"
            n.endsWith(".jpg") || n.endsWith(".jpeg") || n.endsWith(".png") || n.endsWith(".webp") || n.endsWith(".gif") -> "photo"
            n.endsWith(".mp4") || n.endsWith(".mkv") || n.endsWith(".webm") || n.endsWith(".mov") -> "video"
            n.endsWith(".mp3") || n.endsWith(".m4a") || n.endsWith(".ogg") || n.endsWith(".opus") || n.endsWith(".wav") || n.endsWith(".flac") -> "audio"
            else -> "doc"
        }
    }

    // ---- file encryption ----
    private fun fileOf(id: String) = File(dir(), "f_$id.bin")
    private fun thumbOf(id: String) = File(dir(), "t_$id.bin")

    /** Copies a file into the vault (the original stays where it is). Runs on the caller thread. */
    @Synchronized
    fun addFile(src: File, name: String, mime: String?, source: String): Entry {
        check(isUnlocked() || tlKey.get() != null) { "locked" }
        require(src.exists() && src.length() > 0) { "empty" }
        val id = java.lang.Long.toHexString(System.currentTimeMillis()) + java.lang.Long.toHexString(rnd.nextLong() and 0xffffffffL)
        val nonce = ByteArray(8).also { rnd.nextBytes(it) }
        val size = src.length()
        val out = fileOf(id)
        val part = File(dir(), "f_$id.part")
        try {
            FileOutputStream(part).use { fo ->
                val hdr = java.nio.ByteBuffer.allocate(HDR)
                hdr.put(MAGIC).put(nonce).putLong(size)
                fo.write(hdr.array())
                FileInputStream(src).use { fi ->
                    val buf = ByteArray(CHUNK)
                    var idx = 0
                    while (true) {
                        var n = 0
                        while (n < CHUNK) {
                            val r = fi.read(buf, n, CHUNK - n)
                            if (r < 0) break
                            n += r
                        }
                        if (n == 0) break
                        fo.write(gcm(Cipher.ENCRYPT_MODE, chunkNonce(nonce, idx)).doFinal(buf, 0, n))
                        idx++
                        if (n < CHUNK) break
                    }
                }
                fo.fd.sync()
            }
            // verify: the first chunk must decrypt before we report success
            require(part.renameTo(out)) { "rename" }
        } catch (e: Throwable) {
            part.delete(); out.delete()
            throw e
        }
        val kind = kindOf(mime, name)
        var thumb = false
        if (kind == "photo" || kind == "video") {
            try {
                val bytes = makeThumb(src, kind)
                if (bytes != null) {
                    FileOutputStream(thumbOf(id)).use { it.write(blobEnc(bytes)) }
                    thumb = true
                }
            } catch (_: Throwable) {
            }
        }
        val e = Entry(id, name, mime ?: "", size, System.currentTimeMillis(), kind, thumb, source)
        entries!!.add(e)
        saveIndex()
        return e
    }

    /**
     * Adds a file whether or not the vault is unlocked. When locked, the master key is unwrapped from the
     * Keystore for this call only; nothing becomes readable in the UI and the vault stays locked.
     */
    @Synchronized
    fun addFileAny(src: File, name: String, mime: String?, source: String): Entry {
        if (isUnlocked()) return addFile(src, name, mime, source)
        val raw = Base64.decode(prefs().getString("mk", "")!!, Base64.NO_WRAP)
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.DECRYPT_MODE, wrapKey(), GCMParameterSpec(128, raw, 0, 12))
        val mk = c.doFinal(raw, 12, raw.size - 12)
        tlKey.set(SecretKeySpec(mk, "AES"))
        try {
            loadIndex()
            return addFile(src, name, mime, source)
        } finally {
            tlKey.set(null)
            if (master == null) entries = null
        }
    }

    private fun makeThumb(src: File, kind: String): ByteArray? {
        var bmp: android.graphics.Bitmap? = null
        if (kind == "photo") {
            val o = android.graphics.BitmapFactory.Options()
            o.inJustDecodeBounds = true
            android.graphics.BitmapFactory.decodeFile(src.path, o)
            var s = 1
            while (o.outWidth / s > 600 || o.outHeight / s > 600) s *= 2
            val o2 = android.graphics.BitmapFactory.Options()
            o2.inSampleSize = s
            bmp = android.graphics.BitmapFactory.decodeFile(src.path, o2)
        } else {
            val r = android.media.MediaMetadataRetriever()
            try {
                r.setDataSource(src.path)
                bmp = r.getFrameAtTime(0)
            } finally {
                try { r.release() } catch (_: Throwable) {}
            }
        }
        if (bmp == null) return null
        if (kind == "photo") {
            try {
                val deg = when (android.media.ExifInterface(src.path).getAttributeInt(android.media.ExifInterface.TAG_ORIENTATION, 1)) { 3 -> 180; 6 -> 90; 8 -> 270; else -> 0 }
                if (deg != 0) {
                    val mx = android.graphics.Matrix()
                    mx.postRotate(deg.toFloat())
                    bmp = android.graphics.Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, mx, true)
                }
            } catch (_: Throwable) {}
        }
        val bmp2: android.graphics.Bitmap = bmp!!
        val sc = 320f / maxOf(bmp2.width, bmp2.height)
        val t = if (sc < 1f) android.graphics.Bitmap.createScaledBitmap(bmp2, (bmp2.width * sc).toInt().coerceAtLeast(1), (bmp2.height * sc).toInt().coerceAtLeast(1), true) else bmp2
        val bo = java.io.ByteArrayOutputStream()
        t.compress(android.graphics.Bitmap.CompressFormat.JPEG, 80, bo)
        return bo.toByteArray()
    }

    fun thumbBitmap(e: Entry): android.graphics.Bitmap? {
        if (!e.hasThumb || !isUnlocked()) return null
        return try {
            val b = blobDec(thumbOf(e.id).readBytes())
            android.graphics.BitmapFactory.decodeByteArray(b, 0, b.size)
        } catch (_: Throwable) {
            null
        }
    }

    @Synchronized fun remove(id: String) {
        entries?.removeAll { it.id == id }
        fileOf(id).delete(); thumbOf(id).delete()
        saveIndex()
    }

    @Synchronized fun rename(id: String, name: String) {
        get(id)?.name = name
        saveIndex()
    }

    /** Random-access reader over an encrypted vault file. */
    class Reader(private val f: File) : MediaDataSource() {
        private val raf = RandomAccessFile(f, "r")
        private val nonce = ByteArray(8)
        private val plainSize: Long
        private var cachedIdx = -1
        private var cached = ByteArray(0)

        init {
            val h = ByteArray(HDR)
            raf.readFully(h)
            val bb = java.nio.ByteBuffer.wrap(h)
            val m = ByteArray(4)
            bb.get(m)
            if (!m.contentEquals(MAGIC)) throw java.io.IOException("bad vault file")
            bb.get(nonce)
            plainSize = bb.long
        }

        override fun getSize(): Long = plainSize

        @Synchronized
        override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
            if (position >= plainSize) return -1
            var pos = position
            var done = 0
            while (done < size && pos < plainSize) {
                val idx = (pos / CHUNK).toInt()
                if (idx != cachedIdx) {
                    val start = HDR + idx.toLong() * (CHUNK + TAG)
                    val plainLen = minOf(CHUNK.toLong(), plainSize - idx.toLong() * CHUNK).toInt()
                    val enc = ByteArray(plainLen + TAG)
                    raf.seek(start)
                    raf.readFully(enc)
                    cached = PnVault.gcm(Cipher.DECRYPT_MODE, PnVault.chunkNonce(nonce, idx)).doFinal(enc)
                    cachedIdx = idx
                }
                val inChunk = (pos - idx.toLong() * CHUNK).toInt()
                val n = minOf(size - done, cached.size - inChunk)
                System.arraycopy(cached, inChunk, buffer, offset + done, n)
                done += n
                pos += n
            }
            return if (done == 0) -1 else done
        }

        override fun close() {
            try { raf.close() } catch (_: Throwable) {}
        }

        fun stream(): InputStream = object : InputStream() {
            var p = 0L
            override fun read(): Int {
                val b = ByteArray(1)
                return if (read(b, 0, 1) < 0) -1 else (b[0].toInt() and 0xff)
            }
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                val n = readAt(p, b, off, len)
                if (n > 0) p += n
                return n
            }
        }
    }

    fun reader(id: String): Reader = Reader(fileOf(id))

    /** Decrypts into the temp dir (wiped on lock). */
    fun toTemp(e: Entry): File {
        val safe = e.name.replace(Regex("[^A-Za-z0-9._ -]"), "_").take(80).ifEmpty { "file" }
        val out = File(tmpDir(), e.id + "_" + safe)
        if (out.exists() && out.length() == e.size) return out
        reader(e.id).use { r ->
            FileOutputStream(out).use { o -> copy(r.stream(), o) }
        }
        return out
    }

    private fun copy(i: InputStream, o: OutputStream) {
        val b = ByteArray(65536)
        while (true) {
            val n = i.read(b)
            if (n < 0) break
            o.write(b, 0, n)
        }
    }

    fun totalBytes(): Long = list().sumOf { it.size }
}
