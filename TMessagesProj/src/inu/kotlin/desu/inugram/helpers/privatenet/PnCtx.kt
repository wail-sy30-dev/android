package desu.inugram.helpers.privatenet

/**
 * Which server account the current code runs for. Requests, responses and
 * events all enter through [with], so the shared facades (PnClient, PnStore,
 * PnBridge) always act on the right account. [cur] is the default used by
 * screens: the selected account's session, or a pending sign-in session.
 */
object PnCtx {
    /** Fallback when no account is selected yet (pending sign-in). */
    @Volatile
    private var curField: PnSession = PnSession(-1)

    /** full54: the explicit with(session) scope belongs to ONE thread; other threads (UI) never see it. */
    private val override = ThreadLocal<PnSession?>()

    /**
     * The session screens act on: this thread's explicit with() scope, else the account selected in the app,
     * else the pending sign-in session. The lookup is lock-free (it runs on the UI thread all the time).
     */
    var cur: PnSession
        get() {
            override.get()?.let { return it }
            try {
                val sel = PnVirtualAccount.peekSession(org.telegram.messenger.UserConfig.selectedAccount)
                if (sel != null && sel.isSignedIn) return sel
            } catch (_: Throwable) { }
            return curField
        }
        set(v) { curField = v }

    val slot: Int get() = cur.slot

    fun <T> with(s: PnSession, f: () -> T): T {
        val prev = override.get()
        override.set(s)
        try {
            return f()
        } finally {
            override.set(prev)
        }
    }
}

/** Diagnostic toasts for the private-network client. Off in release builds. */
const val PN_DIAG = false
