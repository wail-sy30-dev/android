package desu.inugram.helpers.privatenet

import org.telegram.tgnet.TLRPC
import org.telegram.tgnet.tl.TL_account
import java.security.SecureRandom

/**
 * Two-step skin without real SRP. The stock password screens compute the SRP proof from the typed password;
 * a one-line hook in SRPHelper.getX hands us the typed password bytes (memory only, never logged or stored),
 * and the app sends that password to our own server over the existing sign-in connection.
 */
object PnSrpHook {
    // Telegram's well-known 2048-bit safe prime, so the stock isGoodPrime check accepts the algorithm.
    private const val P_HEX =
        "C71CAEB9C6B1C9048E6C522F70F13F73980D40238E3E21C14934D037563D930F48198A0AA7C14058229493D22530F4DBFA336F6E0AC925139543AED44CCE7C3720FD51F69458705AC68CD4FE6B6B13ABDC9746512969328454F18FAF8C595F642477FE96BB2A941D5BCD1D4AC8CC49880708FA9B378E3C4F3A9060BEE67CF9A4A4A695811051907E162753B56B0F6B410DBA74D8A84B2A14B3144E0EF1284754FD17ED950D5965B4B9DD46582DB1178D169C6BC465B0D6FF9CA3928FEF5B9AE4E418FC15E83EBEA0F87FA9FF5EED70050DED2849F47BF959D956850CE929851F0D8115F635B105EE2E4E15D04B2454BF6F4FADF034B10403119CD8E3B92FCC5B"

    private val rnd = SecureRandom()

    private class Entry(val password: String, val salt: ByteArray?)

    private val recent = ArrayList<Entry>()

    @JvmStatic
    fun capture(bytes: ByteArray?, salt: ByteArray?) {
        if (bytes == null) return
        val s = try { String(bytes, Charsets.UTF_8) } catch (_: Throwable) { return }
        synchronized(recent) {
            recent.add(Entry(s, salt?.copyOf()))
            while (recent.size > 8) recent.removeAt(0)
        }
    }

    /** Most recently typed password, or null. */
    fun last(): String? = synchronized(recent) { recent.lastOrNull()?.password }

    /**
     * Most recently typed password whose SRP x was computed against this salt, or null.
     * The setup screens compute the new password's hash with currentPassword.new_algo, so this
     * picks exactly the password meant as the new one, regardless of capture order.
     */
    fun forSalt(salt: ByteArray?): String? = synchronized(recent) {
        if (salt == null) return null
        recent.asReversed().firstOrNull { it.salt != null && it.salt.contentEquals(salt) }?.password
    }

    /** Earlier typed passwords (newest first) that differ from [exclude]. */
    fun others(exclude: String?): List<String> = synchronized(recent) {
        recent.reversed().map { it.password }.filter { it != exclude }.distinct()
    }

    fun clear() = synchronized(recent) { recent.clear() }

    private fun hex(s: String): ByteArray = ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

    private fun algo(): TLRPC.TL_passwordKdfAlgoSHA256SHA256PBKDF2HMACSHA512iter100000SHA256ModPow {
        val a = TLRPC.TL_passwordKdfAlgoSHA256SHA256PBKDF2HMACSHA512iter100000SHA256ModPow()
        a.salt1 = ByteArray(32).also { rnd.nextBytes(it) }
        a.salt2 = ByteArray(32).also { rnd.nextBytes(it) }
        a.g = 3 // this prime is a safe prime with p mod 8 = 3 and p mod 3 = 2: stock isGoodPrime accepts it only with g = 3 (g = 2 gave ALGO_INVALID)
        a.p = hex(P_HEX)
        return a
    }

    /** What the stock screens read: has_password, a hint, no recovery email, no email confirmation, no pending reset. */
    fun passwordObject(hasPassword: Boolean, hint: String): TL_account.Password {
        val p = TL_account.TL_password()
        p.has_password = hasPassword
        p.has_recovery = false
        p.has_secure_values = false
        if (hasPassword) {
            p.current_algo = algo()
            p.srp_B = ByteArray(256).also { rnd.nextBytes(it); it[0] = (it[0].toInt() or 0x40).toByte() }
            p.srp_id = (rnd.nextLong() and Long.MAX_VALUE) or 1L
            if (hint.isNotEmpty()) {
                p.hint = hint
                p.flags = p.flags or 8
            }
        }
        p.new_algo = algo()
        // stock canHandleCurrentPassword rejects an Unknown secure algo ("your app is old" dialog), so give a known one
        p.new_secure_algo = TLRPC.TL_securePasswordKdfAlgoPBKDF2HMACSHA512iter100000().also { it.salt = ByteArray(32).also { b -> rnd.nextBytes(b) } }
        p.secure_random = ByteArray(32).also { rnd.nextBytes(it) }
        return p
    }
}
