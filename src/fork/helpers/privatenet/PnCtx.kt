package desu.inugram.helpers.privatenet

/**
 * Which server account the current code runs for. Requests, responses and
 * events all enter through [with], so the shared facades (PnClient, PnStore,
 * PnBridge) always act on the right account. [cur] is the default used by
 * screens: the selected account's session, or a pending sign-in session.
 */
object PnCtx {
    @Volatile
    var cur: PnSession = PnSession(-1)

    val slot: Int get() = cur.slot

    fun <T> with(s: PnSession, f: () -> T): T {
        val prev = cur
        cur = s
        try {
            return f()
        } finally {
            cur = prev
        }
    }
}

/** Diagnostic toasts for the private-network client. Off in release builds. */
const val PN_DIAG = false
