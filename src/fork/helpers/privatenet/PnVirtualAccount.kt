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
 * A normal Telegram account slot backed by the private server instead of
 * MTProto. The slot shows in the account switcher; every MTProto request on
 * it is failed locally (see the ConnectionsManager hook).
 */
object PnVirtualAccount {

    const val ID_BASE = 7_700_000_000L
    private const val PREFS = "aboothmangram_pn_virtual"
    private const val KEY_SLOT = "slot"

    @Volatile
    private var slot = -2

    private fun prefs() = ApplicationLoader.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    @JvmStatic
    fun virtualSlot(): Int {
        if (slot == -2) {
            slot = try {
                prefs().getInt(KEY_SLOT, -1)
            } catch (_: Throwable) {
                return -1
            }
        }
        return slot
    }

    @JvmStatic
    fun isVirtual(account: Int): Boolean = account == virtualSlot()

    @JvmStatic
    fun onVirtualInit() = PnBridge.start()

    @JvmStatic
    fun handleRequest(req: org.telegram.tgnet.TLObject?, onComplete: RequestDelegate?, onCompleteTs: RequestDelegateTimestamp?) {
        try {
            if (req != null && PnApi.handle(req, onComplete, onCompleteTs)) return
        } catch (_: Throwable) {
        }
        failRequest(onComplete, onCompleteTs)
    }

    @JvmStatic
    fun failRequest(onComplete: RequestDelegate?, onCompleteTs: RequestDelegateTimestamp?) {
        val err = TLRPC.TL_error()
        err.code = 500
        err.text = "PN_VIRTUAL_ACCOUNT"
        AndroidUtilities.runOnUIThread {
            onComplete?.run(null, err)
            onCompleteTs?.run(null, err, 0L)
        }
    }

    /** Create or refresh the switcher entry from the signed-in private-network profile. */
    fun ensure() {
        val me = PnClient.me ?: return
        AndroidUtilities.runOnUIThread {
            var s = virtualSlot()
            if (s < 0) {
                s = (0 until UserConfig.MAX_ACCOUNT_COUNT).firstOrNull { !UserConfig.getInstance(it).isClientActivated }
                    ?: return@runOnUIThread
                slot = s
                prefs().edit().putInt(KEY_SLOT, s).commit()
            }
            val user = TLRPC.TL_user()
            user.id = ID_BASE + me.id
            user.first_name = me.name.ifEmpty { "#" + me.number }
            user.last_name = ""
            user.username = me.username
            user.phone = me.number
            user.self = true
            val cfg = UserConfig.getInstance(s)
            cfg.setCurrentUser(user)
            cfg.saveConfig(true)
            NotificationCenter.getGlobalInstance().postNotificationName(NotificationCenter.mainUserInfoChanged)
        }
    }
}
