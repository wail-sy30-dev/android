package desu.inugram.helpers.privatenet

import android.content.Context
import com.google.gson.JsonObject
import org.telegram.messenger.ApplicationLoader

/**
 * Facade over the session of the CURRENT account context (PnCtx). Sessions
 * are per server account; every callback and event runs under its own
 * session, so the old call sites keep working unchanged.
 */
object PnClient {

    data class PnUser(val id: Long, val number: String, val name: String, val username: String?, val created: Long = 0, val photo: Long = 0, val verified: Boolean = false, val deleted: Boolean = false)
    data class PnMessage(
        val id: Long, val fromId: Long, val toId: Long, val channelId: Long, val text: String, val ts: Long, val from: PnUser?,
        val replyTo: Long = 0, val edited: Long = 0, val pinned: Boolean = false, val read: Boolean = true,
        val expireAt: Long = 0, val reactions: String = "",
        val fwdName: String = "", val fwdTs: Long = 0,
        val media: String = "", val groupId: String = "", val svc: String = "", val ents: String = "",
    )
    data class PnChannel(
        val id: Long, val title: String, val username: String, val role: String?,
        val about: String = "", val kind: String = "channel", val members: Int = 0, val photo: Long = 0,
        val defaultBanned: Int = 0, val slowSeconds: Int = 0, val welcome: String = "", val verified: Boolean = false, val cflags: Int = 0,
        val linked: Long = 0, val pts: Long = 0,
    )

    interface Events {
        fun onNewMessage(msg: PnMessage) {}
        fun onNewChannelMessage(msg: PnMessage, channel: PnChannel) {}
        fun onConnectionChanged(connected: Boolean) {}
    }

    /** Live aboOthmanGram server (Cloudflare Workers edition). */
    const val DEFAULT_SERVER_URL = "wss://aboothmangram-server.aboothmangram.workers.dev"

    /** Single live address (the old workers.dev subdomain no longer exists). */
    const val FALLBACK_SERVER_URL = DEFAULT_SERVER_URL

    val prefs by lazy {
        ApplicationLoader.applicationContext.getSharedPreferences("aboOthmanGram_privatenet", Context.MODE_PRIVATE)
    }

    var serverUrl: String
        get() {
            val v = prefs.getString("server_url", DEFAULT_SERVER_URL) ?: DEFAULT_SERVER_URL
            // a value saved before the move still points at the dead subdomain
            return if (v.contains(".aboothman.workers.dev")) DEFAULT_SERVER_URL else v
        }
        set(v) = prefs.edit().putString("server_url", v).apply()

    private val s: PnSession get() = PnCtx.cur

    var listener: Events?
        get() = s.listener
        set(v) { s.listener = v }

    val me: PnUser? get() = s.me
    val isAdmin: Boolean get() = s.isAdmin
    val tgMigrate: Boolean get() = s.tgMigrate
    val isConnected: Boolean get() = s.isConnected
    val isReady: Boolean get() = s.isReady
    val isSignedIn: Boolean get() = s.token != null

    fun requestWhenReady(type: String, params: Map<String, Any?> = emptyMap(), cb: (JsonObject) -> Unit) = s.requestWhenReady(type, params, cb)
    fun request(type: String, params: Map<String, Any?> = emptyMap(), cb: (JsonObject) -> Unit) = s.request(type, params, cb)
    fun sendBinary(data: ByteArray): Boolean = s.sendBinary(data)
    fun connect() = s.connect()
    fun disconnect() = s.disconnect()
    fun signOut() = s.signOut()
    fun token(): String? = s.token
    fun saveSessionFromResponse(res: JsonObject) = s.saveSessionFromResponse(res)
    fun refreshMe(username: String? = null, name: String? = null) = s.refreshMe(username, name)
    fun syncFromServer() = s.syncFromServer()

    // ---- parsing helpers ----

    fun parseChannel(o: JsonObject): PnChannel {
        fun str(k: String): String? = o.get(k)?.takeIf { !it.isJsonNull }?.asString
        o.get("my_rights")?.takeIf { !it.isJsonNull }?.let { PnRights.setMine(o.get("id").asLong, it.asInt) }
        return PnChannel(
            id = o.get("id").asLong,
            title = str("title") ?: "",
            username = str("username") ?: "",
            role = str("role"),
            about = str("about") ?: "",
            kind = str("kind") ?: "channel",
            members = o.get("members")?.takeIf { !it.isJsonNull }?.asInt ?: 0,
            photo = o.get("photo")?.takeIf { !it.isJsonNull }?.asLong ?: 0,
            defaultBanned = o.get("default_banned")?.takeIf { !it.isJsonNull }?.asInt ?: 0,
            slowSeconds = o.get("slow_seconds")?.takeIf { !it.isJsonNull }?.asInt ?: 0,
            welcome = o.get("welcome")?.takeIf { !it.isJsonNull }?.asString ?: "",
            verified = o.get("verified")?.takeIf { !it.isJsonNull }?.let { it.asInt != 0 } ?: false,
            cflags = o.get("cflags")?.takeIf { !it.isJsonNull }?.asInt ?: 0,
            linked = o.get("linked_id")?.takeIf { !it.isJsonNull }?.asLong ?: 0,
            pts = o.get("pts")?.takeIf { !it.isJsonNull }?.asLong ?: 0,
        ).also { c ->
            if (c.linked > 0 && c.kind != "group") PnComments.setLinked(c.id, c.linked)
        }
    }

    fun parseUser(o: JsonObject?): PnUser? {
        if (o == null) return null
        return PnUser(
            id = o.get("id").asLong,
            number = o.get("number")?.asString ?: "",
            name = o.get("name")?.asString ?: "",
            username = if (o.has("username") && !o.get("username").isJsonNull) o.get("username").asString else null,
            created = o.get("created")?.takeIf { !it.isJsonNull }?.asLong ?: 0,
            photo = o.get("photo")?.takeIf { !it.isJsonNull }?.asLong ?: 0,
            verified = o.get("verified")?.takeIf { !it.isJsonNull }?.asBoolean ?: false,
            deleted = o.get("deleted")?.takeIf { !it.isJsonNull }?.asBoolean ?: false,
        )
    }

    fun parseMessage(o: JsonObject): PnMessage {
        try {
            val v = o.get("views")?.takeIf { !it.isJsonNull }?.asInt ?: 0
            val ch = o.get("channel_id")?.takeIf { !it.isJsonNull }?.asLong ?: 0L
            if (v > 0 && ch > 0) PnViews.put(ch, o.get("id").asLong, v)
            val cm = o.get("comments")?.takeIf { !it.isJsonNull }?.asInt
            if (cm != null && ch > 0) PnComments.put(ch, o.get("id").asLong, cm)
        } catch (_: Throwable) {
        }
        return parseMessageRaw(o)
    }

    private fun parseMessageRaw(o: JsonObject): PnMessage = PnMessage(
        id = o.get("id").asLong,
        fromId = o.get("from_id")?.asLong ?: 0,
        toId = o.get("to_id")?.asLong ?: 0,
        channelId = o.get("channel_id")?.asLong ?: 0,
        text = o.get("text")?.asString ?: "",
        ts = o.get("ts")?.asLong ?: 0,
        from = parseUser(o.getAsJsonObject("from")),
        replyTo = o.get("reply_to")?.takeIf { !it.isJsonNull }?.asLong ?: 0,
        edited = o.get("edited")?.takeIf { !it.isJsonNull }?.asLong ?: 0,
        pinned = o.get("pinned")?.takeIf { !it.isJsonNull }?.asBoolean ?: false,
        read = o.get("read")?.takeIf { !it.isJsonNull }?.asBoolean ?: true,
        expireAt = o.get("expire_at")?.takeIf { !it.isJsonNull }?.asLong ?: 0,
        reactions = reactionsWithPaid(o),
        fwdName = o.getAsJsonObject("fwd")?.get("name")?.takeIf { !it.isJsonNull }?.asString ?: "",
        fwdTs = o.getAsJsonObject("fwd")?.get("ts")?.takeIf { !it.isJsonNull }?.asLong ?: 0,
        media = o.get("media")?.takeIf { it.isJsonObject }?.toString() ?: "",
        groupId = o.get("group_id")?.takeIf { !it.isJsonNull }?.asString ?: "",
        svc = o.get("svc")?.takeIf { !it.isJsonNull && it.isJsonPrimitive }?.asString ?: "",
        ents = if (o.get("svc")?.takeIf { !it.isJsonNull && it.isJsonPrimitive }?.asString in setOf("gift", "poll")) (o.get("gift")?.takeIf { it.isJsonObject }?.toString() ?: "")
        else (o.get("ents")?.takeIf { it.isJsonArray }?.toString() ?: ""),
    )

    /** Emoji reactions plus the star ("paid") reaction of a channel post, as one JSON array the bridge turns into stock reactions. */
    private fun reactionsWithPaid(o: JsonObject): String {
        val base = o.get("reactions")?.takeIf { !it.isJsonNull }
        val paid = o.get("paid")?.takeIf { it.isJsonObject }?.asJsonObject
        if (paid == null) return base?.toString() ?: ""
        val arr = if (base != null && base.isJsonArray) base.asJsonArray.deepCopy() else com.google.gson.JsonArray()
        val e = JsonObject()
        e.addProperty("emoji", "\u2B50")
        e.addProperty("paid", true)
        e.addProperty("count", paid.get("total")?.asInt ?: 0)
        e.addProperty("mine", (paid.get("mine")?.asInt ?: 0) > 0)
        paid.get("top")?.takeIf { it.isJsonArray }?.let { e.add("top", it) }
        arr.add(e)
        return arr.toString()
    }

    /** Anonymous per-device id (hash of ANDROID_ID) so the server can limit accounts per device. */
    fun deviceId(): String = try {
        val raw = android.provider.Settings.Secure.getString(org.telegram.messenger.ApplicationLoader.applicationContext.contentResolver, android.provider.Settings.Secure.ANDROID_ID) ?: ""
        if (raw.isEmpty()) "" else java.security.MessageDigest.getInstance("SHA-256").digest(("abg:" + raw).toByteArray()).joinToString("") { "%02x".format(it) }.take(32)
    } catch (_: Throwable) { "" }

    fun ok(res: JsonObject): Boolean = res.get("ok")?.asBoolean ?: false
    fun errorCode(res: JsonObject): String = res.getAsJsonObject("error")?.get("code")?.asString ?: "unknown"
}
