package desu.inugram.helpers.privatenet

/**
 * Which server account the current code runs for. Requests, responses and
 * events all enter through [with], so the shared facades (PnClient, PnStore,
 * PnBridge) always act on the right account. [cur] is the default used by
 * screens: the selected account's session, or a pending sign-in session.
 */
object PnCtx {
    @Volatile
    private var curField: PnSession = PnSession(-1)
    @Volatile
    private var depth = 0

    /**
     * The session screens act on. Outside an explicit [with] scope it always follows the account selected in the
     * app (the old plain field kept whichever session was set last, so a post could go out under the other account).
     */
    var cur: PnSession
        get() {
            if (depth == 0) {
                try {
                    val sel = PnVirtualAccount.sessionFor(org.telegram.messenger.UserConfig.selectedAccount)
                    if (sel != null && sel.isSignedIn) return sel
                } catch (_: Throwable) { }
            }
            return curField
        }
        set(v) { curField = v }

    val slot: Int get() = cur.slot

    fun <T> with(s: PnSession, f: () -> T): T {
        val prev = curField
        curField = s
        depth++
        try {
            return f()
        } finally {
            depth--
            curField = prev
        }
    }
}

/** Diagnostic toasts for the private-network client. Off in release builds. */
const val PN_DIAG = false
