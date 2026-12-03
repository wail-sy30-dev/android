package desu.inugram.helpers.privatenet

/** Session tokens of accounts the user logged out of while the server could not be reached: revoked on the next connection. */
object PnRevoke {
    private const val KEY = "pn_revoke_tokens"

    @Synchronized
    fun add(token: String) {
        val set = HashSet(PnClient.prefs.getStringSet(KEY, emptySet()) ?: emptySet())
        set.add(token)
        PnClient.prefs.edit().putStringSet(KEY, set).apply()
    }

    @Synchronized
    fun done(token: String) {
        val set = HashSet(PnClient.prefs.getStringSet(KEY, emptySet()) ?: emptySet())
        if (set.remove(token)) PnClient.prefs.edit().putStringSet(KEY, set).apply()
    }

    /** Called when any socket opens: end every leftover session on the server. */
    fun flush(sess: PnSession) {
        val set = synchronized(this) { HashSet(PnClient.prefs.getStringSet(KEY, emptySet()) ?: emptySet()) }
        for (t in set) {
            if (t == sess.token) continue // still in use by this very session
            sess.request("auth.revoke_token", mapOf("token" to t)) { res -> if (PnClient.ok(res)) done(t) }
        }
    }
}
