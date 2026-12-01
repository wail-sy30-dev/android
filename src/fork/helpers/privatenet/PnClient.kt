package desu.inugram.helpers.privatenet

import android.content.Context
import android.os.Handler
import android.os.Looper
import com.google.gson.Gson
import com.google.gson.JsonObject
import org.telegram.messenger.ApplicationLoader
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * Protocol layer over PnWs for the aboOthmanGram private network.
 * Speaks the JSON protocol documented in the server's PROTOCOL.md:
 * requests carry an incrementing id, responses echo it, events arrive
 * without one. Persists the server URL and session token so a reconnect
 * resumes silently with auth.resume.
 */
object PnClient {

    data class PnUser(val id: Long, val number: String, val name: String, val username: String?)
    data class PnMessage(val id: Long, val fromId: Long, val toId: Long, val channelId: Long, val text: String, val ts: Long, val from: PnUser?)
    data class PnChannel(
        val id: Long, val title: String, val username: String, val role: String?,
        val about: String = "", val kind: String = "channel", val members: Int = 0,
    )

    interface Events {
        fun onNewMessage(msg: PnMessage) {}
        fun onNewChannelMessage(msg: PnMessage, channel: PnChannel) {}
        fun onConnectionChanged(connected: Boolean) {}
    }

    var listener: Events? = null

    var me: PnUser? = null
        private set
    var isAdmin: Boolean = false
        private set
    val isConnected: Boolean get() = ws != null

    /** True once the socket is open and the session token was accepted. */
    @Volatile
    var isReady: Boolean = false
        private set
    private val waiting = java.util.ArrayList<Runnable>()

    /** Run [cb] with the response once the session is ready (connects if needed); fails after ~15 s. */
    fun requestWhenReady(type: String, params: Map<String, Any?> = emptyMap(), cb: (JsonObject) -> Unit) {
        if (isReady) {
            request(type, params, cb)
            return
        }
        var fired = false
        val run = Runnable {
            if (fired) return@Runnable
            fired = true
            if (isReady) request(type, params, cb) else cb(errObj("not_connected"))
        }
        main.post {
            synchronized(waiting) { waiting.add(run) }
            connect()
            main.postDelayed({
                synchronized(waiting) { waiting.remove(run) }
                run.run()
            }, 15_000)
        }
    }

    private fun setReady(v: Boolean) {
        isReady = v
        if (v) {
            val list = synchronized(waiting) { ArrayList(waiting).also { waiting.clear() } }
            for (r in list) main.post(r)
        }
    }

    private val gson = Gson()
    private val prefs by lazy {
        ApplicationLoader.applicationContext.getSharedPreferences("aboOthmanGram_privatenet", Context.MODE_PRIVATE)
    }

    /** Live aboOthmanGram server (Cloudflare Workers edition). */
    const val DEFAULT_SERVER_URL = "wss://aboothmangram-server.aboothmangram.workers.dev"
    private val main = Handler(Looper.getMainLooper())

    private var ws: PnWs? = null
    private val nextId = AtomicInteger(1)
    private val pending = ConcurrentHashMap<Int, (JsonObject) -> Unit>()
    private var reconnectAttempts = 0
    private var manualClose = false

    var serverUrl: String
        get() = prefs.getString("server_url", DEFAULT_SERVER_URL) ?: DEFAULT_SERVER_URL
        set(v) = prefs.edit().putString("server_url", v).apply()

    private var token: String?
        get() = prefs.getString("token", null)
        set(v) = prefs.edit().putString("token", v).apply()

    val isSignedIn: Boolean get() = token != null

    // ---- connection ----

    fun connect() {
        if (ws != null || serverUrl.isEmpty()) return
        manualClose = false
        val socket = PnWs(serverUrl, object : PnWs.Listener {
            override fun onOpen() {
                reconnectAttempts = 0
                main.post { listener?.onConnectionChanged(true) }
                token?.let { t -> request("auth.resume", mapOf("token" to t)) { res -> handleResume(res) } }
            }

            override fun onMessage(text: String) = dispatch(text)

            override fun onClosed(reason: String) {
                ws = null
                isReady = false
                for ((_, cb) in pending) cb(errObj("disconnected"))
                pending.clear()
                main.post { listener?.onConnectionChanged(false) }
                if (!manualClose) scheduleReconnect()
            }
        })
        ws = socket
        socket.connect()
    }

    fun disconnect() {
        manualClose = true
        ws?.close()
        ws = null
    }

    fun signOut() {
        token = null
        me = null
        isAdmin = false
        isReady = false
        disconnect()
    }

    private fun scheduleReconnect() {
        reconnectAttempts++
        val delayMs = minOf(30_000L, 1000L shl minOf(reconnectAttempts, 5))
        main.postDelayed({ if (!manualClose && ws == null) connect() }, delayMs)
    }

    /** Persist token + profile from a successful auth.sign_in response. */
    fun saveSessionFromResponse(res: JsonObject) {
        if (!ok(res)) return
        res.get("token")?.asString?.let { token = it }
        me = parseUser(res.getAsJsonObject("user"))
        isAdmin = res.get("is_admin")?.asBoolean ?: false
        PnVirtualAccount.ensure()
        setReady(true)
        syncFromServer()
    }

    /** Update the cached profile after user.set_username / user.set_name. */
    fun refreshMe(username: String? = null, name: String? = null) {
        me = me?.copy(
            username = username ?: me?.username,
            name = name ?: me?.name ?: "",
        )
    }

    private fun handleResume(res: JsonObject) {
        if (res.get("ok").asBoolean) {
            me = parseUser(res.getAsJsonObject("user"))
            isAdmin = res.get("is_admin")?.asBoolean ?: false
            PnVirtualAccount.ensure()
            setReady(true)
            syncFromServer()
        } else if (res.getAsJsonObject("error")?.get("code")?.asString == "bad_token") {
            token = null // session gone; UI should offer sign-in again
        }
    }

    // ---- requests ----

    fun request(type: String, params: Map<String, Any?> = emptyMap(), cb: (JsonObject) -> Unit) {
        val socket = ws
        if (socket == null) {
            cb(errObj("not_connected"))
            return
        }
        val id = nextId.getAndIncrement()
        pending[id] = cb
        val obj = JsonObject()
        obj.addProperty("id", id)
        obj.addProperty("type", type)
        for ((k, v) in params) {
            when (v) {
                is String -> obj.addProperty(k, v)
                is Number -> obj.addProperty(k, v)
                is Boolean -> obj.addProperty(k, v)
                null -> obj.add(k, null)
                else -> obj.addProperty(k, v.toString())
            }
        }
        socket.send(obj.toString())
    }

    private fun dispatch(text: String) {
        val obj = try {
            gson.fromJson(text, JsonObject::class.java)
        } catch (_: Exception) {
            return
        }
        if (obj.has("event")) {
            main.post { deliverEvent(obj) }
            return
        }
        val id = obj.get("id")?.asInt ?: return
        pending.remove(id)?.invoke(obj)
    }

    private fun deliverEvent(obj: JsonObject) {
        val l = listener
        when (obj.get("event").asString) {
            "msg.new" -> {
                val m = parseMessage(obj.getAsJsonObject("message"))
                PnStore.saveMessage(m)
                l?.onNewMessage(m)
                PnBridge.onIncoming(m)
            }
            "channel.msg.new" -> {
                val ch = obj.getAsJsonObject("channel")
                val m = parseMessage(obj.getAsJsonObject("message"))
                val c = parseChannel(ch)
                PnStore.saveChannel(c)
                PnStore.saveMessage(m)
                l?.onNewChannelMessage(m, c)
                PnBridge.onIncoming(m)
            }
            "channel.updated" -> {
                val c = parseChannel(obj.getAsJsonObject("channel"))
                PnStore.saveChannel(c)
                PnBridge.onChannelChanged(c.id)
            }
            "channel.deleted" -> {
                val id = obj.getAsJsonObject("channel").get("id").asLong
                PnStore.removeChannel(id)
                PnBridge.sync()
            }
        }
    }

    fun parseChannel(o: JsonObject): PnChannel {
        fun str(k: String): String? = o.get(k)?.takeIf { !it.isJsonNull }?.asString
        return PnChannel(
            id = o.get("id").asLong,
            title = str("title") ?: "",
            username = str("username") ?: "",
            role = str("role"),
            about = str("about") ?: "",
            kind = str("kind") ?: "channel",
            members = o.get("members")?.takeIf { !it.isJsonNull }?.asInt ?: 0,
        )
    }

    /** Pull the chat list from the server so a fresh install or second device has every chat. */
    fun syncFromServer() {
        request("msg.dialogs") { res ->
            if (ok(res)) {
                res.getAsJsonArray("messages")?.forEach {
                    val o = it.asJsonObject
                    parseUser(o.getAsJsonObject("to"))?.let { u -> PnStore.saveUser(u) }
                    PnStore.saveMessage(parseMessage(o))
                }
            }
            request("channel.my") { cr ->
                val chans = ArrayList<PnChannel>()
                if (ok(cr)) {
                    cr.getAsJsonArray("channels")?.forEach {
                        val c = parseChannel(it.asJsonObject)
                        PnStore.saveChannel(c)
                        chans.add(c)
                    }
                }
                if (chans.isEmpty()) {
                    PnBridge.sync()
                    return@request
                }
                var left = chans.size
                for (c in chans) {
                    request("channel.history", mapOf("channel" to c.id, "limit" to 1)) { hr ->
                        if (ok(hr)) hr.getAsJsonArray("messages")?.forEach { PnStore.saveMessage(parseMessage(it.asJsonObject)) }
                        left--
                        if (left == 0) PnBridge.sync()
                    }
                }
            }
        }
    }

    // ---- parsing helpers (also used by UI screens) ----

    fun parseUser(o: JsonObject?): PnUser? {
        if (o == null) return null
        return PnUser(
            id = o.get("id").asLong,
            number = o.get("number")?.asString ?: "",
            name = o.get("name")?.asString ?: "",
            username = if (o.has("username") && !o.get("username").isJsonNull) o.get("username").asString else null,
        )
    }

    fun parseMessage(o: JsonObject): PnMessage = PnMessage(
        id = o.get("id").asLong,
        fromId = o.get("from_id")?.asLong ?: 0,
        toId = o.get("to_id")?.asLong ?: 0,
        channelId = o.get("channel_id")?.asLong ?: 0,
        text = o.get("text")?.asString ?: "",
        ts = o.get("ts")?.asLong ?: 0,
        from = parseUser(o.getAsJsonObject("from")),
    )

    fun ok(res: JsonObject): Boolean = res.get("ok")?.asBoolean ?: false
    fun errorCode(res: JsonObject): String = res.getAsJsonObject("error")?.get("code")?.asString ?: "unknown"

    private fun errObj(code: String): JsonObject {
        val e = JsonObject()
        e.addProperty("code", code)
        val o = JsonObject()
        o.addProperty("ok", false)
        o.add("error", e)
        return o
    }
}
