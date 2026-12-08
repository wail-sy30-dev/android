package desu.inugram.helpers.privatenet

import android.content.Context
import org.telegram.messenger.AndroidUtilities
import org.telegram.messenger.ApplicationLoader
import org.telegram.messenger.NotificationCenter
import org.telegram.messenger.UserConfig
import org.telegram.tgnet.RequestDelegate
import org.telegram.tgnet.RequestDelegateTimestamp
import org.telegram.tgnet.TLRPC

/**
 * Normal Telegram account slots backed by the private server instead of
 * MTProto. Every server account owns one slot (and one PnSession); each shows
 * in the account switcher and every MTProto request on it is answered locally
 * (see the ConnectionsManager hook).
 */
object PnVirtualAccount {

    const val ID_BASE = 7_700_000_000L
    private const val PREFS = "aboothmangram_pn_virtual"
    private const val KEY_SLOT = "slot"
    private const val KEY_SLOTS = "slots"

    private val sessions = LinkedHashMap<Int, PnSession>()
    private var loaded = false

    /** Lock-free copy of [sessions] for readers on the UI thread (the lock is held during disk writes). */
    @Volatile private var snap: Map<Int, PnSession> = emptyMap()
    private fun publish() { snap = HashMap(sessions) }
    fun peekSession(slot: Int): PnSession? {
        if (!loaded) load()
        return snap[slot]
    }

    private fun prefs() = ApplicationLoader.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    @Synchronized
    private fun load() {
        if (loaded) return
        loaded = true
        try {
            val p = prefs()
            val set = HashSet(p.getStringSet(KEY_SLOTS, emptySet()) ?: emptySet())
            // Migrate the single-account layout: one slot, one global token.
            val legacySlot = p.getInt(KEY_SLOT, -1)
            if (legacySlot >= 0 && !set.contains(legacySlot.toString())) {
                val legacyToken = PnClient.prefs.getString("token", null)
                if (legacyToken != null) {
                    PnClient.prefs.edit().putString("acct_${legacySlot}_token", legacyToken).apply()
                    set.add(legacySlot.toString())
                }
                p.edit().remove(KEY_SLOT).putStringSet(KEY_SLOTS, set).apply()
            }
            for (str in set) {
                val slot = str.toIntOrNull() ?: continue
                sessions[slot] = PnSession(slot); publish()
            }
        } catch (_: Throwable) {
        }
    }

    private fun saveSlots() {
        prefs().edit().putStringSet(KEY_SLOTS, sessions.keys.map { it.toString() }.toSet()).apply()
    }

    /** True when any account is signed in to our server, read from the saved sessions (no waiting for the async startup). */
    @JvmStatic
    @Synchronized
    fun anySignedIn(): Boolean {
        load()
        return sessions.values.any { it.isSignedIn } || PnCtx.cur.isSignedIn
    }

    /** Make sure screens act on a signed-in session even when the selected account is not set yet. */
    @JvmStatic
    @Synchronized
    fun ensureCtx() {
        load()
        // follow the selected account first; only when it has no signed-in session fall back to any signed-in one
        val sel = sessions[org.telegram.messenger.UserConfig.selectedAccount]
        if (sel != null && sel.isSignedIn) { PnCtx.cur = sel; return }
        if (PnCtx.cur.isSignedIn) return
        sessions.values.firstOrNull { it.isSignedIn }?.let { PnCtx.cur = it }
    }

    @JvmStatic
    @Synchronized
    fun hasSession(): Boolean {
        load()
        return sessions.values.any { it.isSignedIn }
    }

    /** Slot of the account in the current context (-1 for a pending sign-in). */
    @JvmStatic
    fun virtualSlot(): Int = PnCtx.slot

    /** Slots where the stock login screen runs against our server (box ticked). */
    private val pending = HashMap<Int, PnSession>()

    @JvmStatic
    @Synchronized
    fun beginPending(account: Int) {
        load()
        if (sessions.containsKey(account) || pending.containsKey(account)) return
        pending[account] = PnSession(-1)
    }

    /** The user logged out of this slot: end the server session and forget it. */
    @Synchronized
    fun removeSession(account: Int) {
        load()
        sessions[account]?.let { sess ->
            try { PnCtx.with(sess) { sess.signOut() } } catch (_: Throwable) {}
            sessions.remove(account); publish()
            saveSlots()
        }
    }

    @Synchronized
    fun dropStale(account: Int) {
        load()
        if (sessions.remove(account) != null) {
            publish()
            saveSlots()
            diag("login: dropped stale session of slot $account")
        }
    }

    @JvmStatic
    @Synchronized
    fun endPending(account: Int) {
        pending.remove(account)?.disconnect()
    }

    @Synchronized
    fun pendingFor(account: Int): PnSession? = pending[account]

    /** A pending login succeeded: the session becomes the account of this slot. */
    @Synchronized
    fun adopt(account: Int, sess: PnSession) {
        pending.remove(account)
        sess.bindSlot(account)
        sessions[account] = sess
        publish()
        saveSlots()
    }

    @JvmStatic
    @Synchronized
    fun isVirtual(account: Int): Boolean {
        load()
        return sessions.containsKey(account) || pending.containsKey(account)
    }

    @JvmStatic
    @Synchronized
    fun connectionState(account: Int): Int {
        load()
        val s = sessions[account] ?: pending[account] ?: return 1
        return s.connState()
    }

    @Synchronized
    fun sessionFor(slot: Int): PnSession? {
        load()
        return sessions[slot]
    }

    @Synchronized
    fun allSessions(): List<PnSession> {
        load()
        return ArrayList(sessions.values)
    }

    @Synchronized
    fun findByServerUserId(id: Long): PnSession? {
        load()
        return sessions.values.firstOrNull { it.me?.id == id }
    }

    @JvmStatic
    fun onVirtualInit(account: Int) {
        val s = sessionFor(account) ?: return
        PnBridge.primeCacheAsync(s) { PnBridge.sync(); s.connect() }
    }

    @JvmStatic
    fun handleRequest(account: Int, req: org.telegram.tgnet.TLObject?, onComplete: RequestDelegate?, onCompleteTs: RequestDelegateTimestamp?) {
        var ps = pendingFor(account)
        if (ps == null && req is org.telegram.tgnet.TLRPC.TL_auth_sendCode) {
            // The stock UI only asks for a code on a slot that has no signed-in account. A session still registered
            // for that slot is a leftover (for example from a deleted account): drop it so a fresh login can start.
            dropStale(account)
            beginPending(account)
            ps = pendingFor(account)
        }
        if (ps != null) {
            try {
                if (req != null && PnStockLogin.handle(account, ps, req, onComplete, onCompleteTs)) return
            } catch (t: Throwable) {
                diag("login: " + t.javaClass.simpleName + " " + (t.message ?: ""))
            }
            failLogin(req, onComplete, onCompleteTs)
            return
        }
        if (req is org.telegram.tgnet.TLRPC.TL_auth_sendCode) {
            diag("login: no session for slot " + account)
            failLogin(req, onComplete, onCompleteTs)
            return
        }
        val s = sessionFor(account)
        if (s != null) {
            try {
                if (req != null && PnCtx.with(s) { PnApi.handle(req, onComplete, onCompleteTs) }) return
            } catch (_: Throwable) {
            }
        }
        if (req != null && req.javaClass.name.contains("TL_phone")) PnGroupCall.dbg("unsupported " + req.javaClass.simpleName)
        failRequest(onComplete, onCompleteTs)
    }

    private fun diag(text: String) {
        if (!PN_DIAG) return
        AndroidUtilities.runOnUIThread {
            try {
                android.widget.Toast.makeText(org.telegram.messenger.ApplicationLoader.applicationContext, text, android.widget.Toast.LENGTH_LONG).show()
            } catch (_: Throwable) {
            }
        }
    }

    /** Login requests that cannot be served must show a visible error (code 406 is ignored silently by the stock UI). */
    private fun failLogin(req: org.telegram.tgnet.TLObject?, onComplete: RequestDelegate?, onCompleteTs: RequestDelegateTimestamp?) {
        if (req is org.telegram.tgnet.TLRPC.TL_auth_sendCode || req is org.telegram.tgnet.TLRPC.TL_auth_resendCode || req is org.telegram.tgnet.TLRPC.TL_auth_signIn) {
            val err = TLRPC.TL_error()
            err.code = 400
            err.text = "PN_LOGIN_UNAVAILABLE"
            AndroidUtilities.runOnUIThread {
                onComplete?.run(null, err)
                onCompleteTs?.run(null, err, 0L)
            }
        } else failRequest(onComplete, onCompleteTs)
    }

    @JvmStatic
    fun failRequest(onComplete: RequestDelegate?, onCompleteTs: RequestDelegateTimestamp?) {
        val err = TLRPC.TL_error()
        err.code = 406
        err.text = "PN_VIRTUAL_ACCOUNT"
        AndroidUtilities.runOnUIThread {
            onComplete?.run(null, err)
            onCompleteTs?.run(null, err, 0L)
        }
    }

    /** Give a free Telegram slot to a freshly signed-in session. Returns false when all slots are used. */
    @Synchronized
    private fun register(sess: PnSession): Boolean {
        load()
        val s = (0 until UserConfig.MAX_ACCOUNT_COUNT).firstOrNull {
            !sessions.containsKey(it) && !UserConfig.getInstance(it).isClientActivated
        } ?: return false
        sess.bindSlot(s)
        sessions[s] = sess; publish()
        saveSlots()
        return true
    }

    /** True if a new server account can still be added. One Abu Othman account per device: once any
        private-network session or pending login exists, no further account can be added (signing the
        existing account out and back in is unaffected). Official Telegram accounts are not limited. */
    fun hasFreeSlot(): Boolean {
        load()
        if (sessions.isNotEmpty() || pending.isNotEmpty()) return false
        return (0 until UserConfig.MAX_ACCOUNT_COUNT).any {
            !isVirtual(it) && !UserConfig.getInstance(it).isClientActivated
        }
    }

    /** True when another Abu Othman account is already signed in on this device (one per device). */
    @JvmStatic
    @Synchronized
    fun otherAccountExists(account: Int): Boolean {
        load()
        return sessions.keys.any { it != account }
    }

    /** Sign the account out: forget the session and clear its Telegram slot. */
    fun remove(sess: PnSession) {
        try { PnNotifCache.clearFor(sess.me?.id ?: 0L) } catch (_: Throwable) {}
        val slot = sess.slot
        PnCtx.with(sess) { sess.signOut() }
        synchronized(this) {
            sessions.remove(slot); publish()
            saveSlots()
        }
        if (slot >= 0) {
            AndroidUtilities.runOnUIThread {
                try {
                    UserConfig.getInstance(slot).clearConfig()
                    NotificationCenter.getGlobalInstance().postNotificationName(NotificationCenter.mainUserInfoChanged)
                } catch (_: Throwable) {
                }
            }
        }
    }

    /** Create or refresh the switcher entry of the CURRENT account from its signed-in profile. */
    fun ensure() {
        val sess = PnCtx.cur
        val me = sess.me ?: return
        if (sess.slot < 0 && !register(sess)) return
        val s = sess.slot
        AndroidUtilities.runOnUIThread {
            val user = TLRPC.TL_user()
            user.id = ID_BASE + me.id
            user.first_name = me.name.ifEmpty { me.number }
            user.last_name = ""
            user.username = me.username
            user.phone = me.number
            user.self = true
            try {
                var host = PnClient.serverUrl.replace(Regex("^[a-z]+://"), "").substringBefore("/")
                if (host.startsWith("aboothmangram-server.") && host.endsWith(".workers.dev")) host = "t." + host.removePrefix("aboothmangram-server.")
                if (host.isNotEmpty()) org.telegram.messenger.MessagesController.getInstance(s).linkPrefix = host
                val mcs = org.telegram.messenger.MessagesController.getInstance(s)
                // full40: stories are open to everyone (no Premium gate) and the client-side caps are lifted; the server keeps its own safety cap.
                mcs.storiesPosting = "enabled"
                val capPref = org.telegram.messenger.ApplicationLoader.applicationContext.getSharedPreferences("pn_story", android.content.Context.MODE_PRIVATE).getInt("cap", 1000)
                val cap = if (capPref <= 0) Int.MAX_VALUE else capPref
                mcs.storyExpiringLimitDefault = cap; mcs.storyExpiringLimitPremium = cap
                mcs.storiesSentWeeklyLimitDefault = Int.MAX_VALUE; mcs.storiesSentWeeklyLimitPremium = Int.MAX_VALUE
                mcs.storiesSentMonthlyLimitDefault = Int.MAX_VALUE; mcs.storiesSentMonthlyLimitPremium = Int.MAX_VALUE
            } catch (_: Throwable) {
            }
            val cfg = UserConfig.getInstance(s)
            cfg.setCurrentUser(user)
            cfg.saveConfig(true)
            NotificationCenter.getGlobalInstance().postNotificationName(NotificationCenter.mainUserInfoChanged)
        }
    }
}
