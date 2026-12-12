package desu.inugram.helpers.privatenet

import org.telegram.tgnet.TLRPC
import java.util.concurrent.ConcurrentHashMap

/**
 * Admin rights as the server stores them: bits 1 change_info, 2 post, 4 edit, 8 delete, 16 ban, 32 invite, 64 pin,
 * 128 add_admins, 256 NO_CALL (inverse of the stock manage_call right, so old admins keep call rights).
 */
object PnRights {
    private val mine = ConcurrentHashMap<Long, Int>()
    private val others = ConcurrentHashMap<String, Int>()
    const val NO_CALL = 256
    const val DEFAULT_ADMIN = 255 and 128.inv()

    @JvmStatic fun setMine(ch: Long, mask: Int) { mine[ch] = mask }
    @JvmStatic fun setOther(ch: Long, uid: Long, mask: Int) { others["$ch:$uid"] = mask }
    private val roles = ConcurrentHashMap<String, String>()
    fun setRole(ch: Long, uid: Long, role: String) { roles["$ch:$uid"] = role }
    fun role(ch: Long, uid: Long): String? = roles["$ch:$uid"]
    fun mine(ch: Long): Int? = mine[ch]
    fun other(ch: Long, uid: Long): Int? = others["$ch:$uid"]

    fun toMask(r: TLRPC.TL_chatAdminRights?): Int {
        if (r == null) return 0
        var m = 0
        if (r.change_info) m = m or 1
        if (r.post_messages) m = m or 2
        if (r.edit_messages) m = m or 4
        if (r.delete_messages) m = m or 8
        if (r.ban_users) m = m or 16
        if (r.invite_users) m = m or 32
        if (r.pin_messages) m = m or 64
        if (r.add_admins) m = m or 128
        if (!r.manage_call) m = m or NO_CALL
        if (r.manage_direct_messages) m = m or 512
        if (r.manage_welcome_messages) m = m or 1024
        if (r.manage_ranks) m = m or 2048
        if (r.anonymous) m = m or 4096
        if (r.post_stories) m = m or 8192
        if (r.edit_stories) m = m or 16384
        if (r.delete_stories) m = m or 32768
        if (r.manage_topics) m = m or 65536
        return m
    }

    fun toTl(mask: Int): TLRPC.TL_chatAdminRights {
        val r = TLRPC.TL_chatAdminRights()
        r.change_info = mask and 1 != 0
        r.post_messages = mask and 2 != 0
        r.edit_messages = mask and 4 != 0
        r.delete_messages = mask and 8 != 0
        r.ban_users = mask and 16 != 0
        r.invite_users = mask and 32 != 0
        r.pin_messages = mask and 64 != 0
        r.add_admins = mask and 128 != 0
        r.manage_call = mask and NO_CALL == 0
        r.manage_direct_messages = mask and 512 != 0
        r.manage_welcome_messages = mask and 1024 != 0
        r.manage_ranks = mask and 2048 != 0
        r.anonymous = mask and 4096 != 0
        r.post_stories = mask and 8192 != 0
        r.edit_stories = mask and 16384 != 0
        r.delete_stories = mask and 32768 != 0
        r.manage_topics = mask and 65536 != 0
        return r
    }
}
