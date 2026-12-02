package desu.inugram.helpers.privatenet

import android.text.InputType
import android.widget.EditText
import com.google.gson.JsonObject
import org.telegram.messenger.AndroidUtilities
import org.telegram.messenger.LocaleController
import org.telegram.messenger.R
import org.telegram.tgnet.RequestDelegate
import org.telegram.tgnet.RequestDelegateTimestamp
import org.telegram.tgnet.TLObject
import org.telegram.tgnet.TLRPC

/**
 * Answers the stock LoginActivity requests (sendCode / signIn / signUp /
 * resendCode) from our server, so the original Telegram code screen works.
 * The 6-digit code shows as a 30 s banner; the account PIN is asked in a
 * dialog right after the code (the stock 2FA screen needs SRP).
 */
object PnStockLogin {

    private fun err(text: String): TLRPC.TL_error {
        val e = TLRPC.TL_error()
        e.code = 400
        e.text = text
        return e
    }

    private fun done(cb: RequestDelegate?, ts: RequestDelegateTimestamp?, res: TLObject?, e: TLRPC.TL_error?) {
        AndroidUtilities.runOnUIThread {
            cb?.run(res, e)
            ts?.run(res, e, 0L)
        }
    }

    private fun sentCode(len: Int): TLRPC.auth_SentCode {
        val t = TLRPC.TL_auth_sentCodeTypeApp()
        t.length = len
        val r = TLRPC.TL_auth_sentCode()
        r.type = t
        r.phone_code_hash = "pn"
        return r
    }

    fun handle(account: Int, sess: PnSession, req: TLObject, cb: RequestDelegate?, ts: RequestDelegateTimestamp?): Boolean {
        when (req) {
            is TLRPC.TL_auth_sendCode -> {
                requestCode(sess, req.phone_number ?: "", cb, ts)
                return true
            }
            is TLRPC.TL_auth_resendCode -> {
                requestCode(sess, req.phone_number ?: sess.loginNumber, cb, ts)
                return true
            }
            is TLRPC.TL_auth_cancelCode -> {
                done(cb, ts, TLRPC.TL_boolTrue(), null)
                return true
            }
            is TLRPC.TL_auth_signIn -> {
                val typed = req.phone_code ?: ""
                if (sess.loginCode == null || typed != sess.loginCode) {
                    done(cb, ts, null, err("PHONE_CODE_INVALID"))
                } else if (sess.loginIsNew) {
                    done(cb, ts, TLRPC.TL_auth_authorizationSignUpRequired(), null)
                } else {
                    askPin(false) { pin ->
                        if (pin == null) done(cb, ts, null, err("PHONE_CODE_EXPIRED"))
                        else finish(account, sess, pin, cb, ts)
                    }
                }
                return true
            }
            is TLRPC.TL_auth_signUp -> {
                sess.loginName = ((req.first_name ?: "") + " " + (req.last_name ?: "")).trim()
                askPin(true) { pin ->
                    if (pin == null) done(cb, ts, null, err("PHONE_CODE_EXPIRED"))
                    else finish(account, sess, pin, cb, ts)
                }
                return true
            }
        }
        return false
    }

    private fun requestCode(sess: PnSession, phone: String, cb: RequestDelegate?, ts: RequestDelegateTimestamp?, attempt: Int = 0) {
        val number = phone.replace(Regex("\\D"), "")
        sess.requestWhenReady("auth.request_code", if (number.isEmpty()) emptyMap() else mapOf("number" to number)) { res ->
            if (!PnClient.ok(res) && PnClient.errorCode(res) == "not_connected" && attempt < 2) {
                // connection missing or dropped: reconnect and try again instead of failing
                try { sess.disconnect() } catch (_: Throwable) {}
                requestCode(sess, phone, cb, ts, attempt + 1)
                return@requestWhenReady
            }
            if (!PnClient.ok(res)) {
                val c = PnClient.errorCode(res)
                done(cb, ts, null, err(if (c == "bad_number" || c == "invalid_number") "PHONE_NUMBER_INVALID" else "PN_" + c.uppercase()))
                return@requestWhenReady
            }
            val code = res.get("code").asString
            sess.loginCode = code
            sess.loginNumber = res.get("number").asString
            sess.loginIsNew = res.get("is_new").asBoolean
            showBanner(LocaleController.formatString(R.string.InuPnCodeIs, code))
            // Like real Telegram: the code also lands in the "Telegram" service chat of any account already signed in.
            for (other in PnVirtualAccount.allSessions()) {
                if (other.me != null && other.me?.number != sess.loginNumber) serviceMessage(other, code)
            }
            done(cb, ts, sentCode(code.length), null)
        }
    }

    private fun finish(account: Int, sess: PnSession, pin: String, cb: RequestDelegate?, ts: RequestDelegateTimestamp?) {
        val params = mutableMapOf("number" to sess.loginNumber, "code" to (sess.loginCode ?: ""), "pin" to pin, "device" to ("entinyGram " + android.os.Build.MANUFACTURER + " " + android.os.Build.MODEL))
        if (sess.loginIsNew && sess.loginName.isNotEmpty()) params["name"] = sess.loginName
        sess.request("auth.sign_in", params) { res: JsonObject ->
            sess.loginCode = null
            if (!PnClient.ok(res)) {
                val c = PnClient.errorCode(res)
                if (c == "wrong_pin" || c == "pin_required") toast(LocaleController.getString(R.string.InuPnWrongPin))
                else toast(c)
                done(cb, ts, null, err("PHONE_CODE_EXPIRED"))
                return@request
            }
            val uid = PnClient.parseUser(res.getAsJsonObject("user"))?.id
            val dup = uid?.let { PnVirtualAccount.findByServerUserId(it) }
            if (dup != null) {
                toast(LocaleController.getString(R.string.InuPnAlreadyAdded))
                done(cb, ts, null, err("PHONE_CODE_EXPIRED"))
                return@request
            }
            PnVirtualAccount.adopt(account, sess)
            PnCtx.with(sess) { sess.saveSessionFromResponse(res) }
            val me = sess.me
            val shown = if (me == null) "" else me.name.ifEmpty { me.number }
            val u = PnBridge.makeUser(me?.id ?: 0, shown, me?.username, me?.number ?: "")
            u.self = true
            val auth = TLRPC.TL_auth_authorization()
            auth.user = u
            done(cb, ts, auth, null)
            // The stock sign-in wipes config and storage right after this reply: re-apply the account,
            // switch to it, refresh the drawer and reload chats once the stock code has finished.
            AndroidUtilities.runOnUIThread({ reconcile(sess, true) }, 700)
            AndroidUtilities.runOnUIThread({ reconcile(sess, false) }, 2800)
            AndroidUtilities.runOnUIThread({ reconcile(sess, false) }, 6000)
            AndroidUtilities.runOnUIThread({ reconcile(sess, false) }, 12000)
        }
    }

    private fun reconcile(sess: PnSession, first: Boolean) {
        try {
            val slot = sess.slot
            if (slot < 0) return
            PnCtx.with(sess) {
                PnVirtualAccount.ensure()
                if (first) serviceMessage(sess, "welcome")
                sess.syncFromServer()
            }
            AndroidUtilities.runOnUIThread({
                try {
                    if (org.telegram.messenger.UserConfig.selectedAccount != slot) {
                        org.telegram.ui.LaunchActivity.instance?.switchToAccount(slot, true)
                    }
                    desu.inugram.helpers.dialogs.DrawerHelper.notifyDataChanged()
                    org.telegram.messenger.NotificationCenter.getInstance(slot).postNotificationName(org.telegram.messenger.NotificationCenter.mainUserInfoChanged)
                    org.telegram.messenger.NotificationCenter.getInstance(slot).postNotificationName(org.telegram.messenger.NotificationCenter.dialogsNeedReload)
                    PnBridge.sync()
                } catch (_: Throwable) {
                }
            }, 300)
        } catch (_: Throwable) {
        }
    }

    const val SERVICE_ID = -1L

    /** A message from the local verified "Telegram" service chat (code = login code, or "welcome"). */
    fun serviceMessage(target: PnSession, code: String) {
        // The service chat now lives on the server (login codes, new-device alerts); nothing is injected locally.
        return // the single service chat lives on the server (name, verified badge, codes, welcome)
    }

    @Suppress("unused")
    private fun serviceMessageLegacy(target: PnSession, code: String) {
        try {
            PnCtx.with(target) {
                val me = PnClient.me ?: return@with
                val ar = java.util.Locale.getDefault().language == "ar"
                val text = if (code == "welcome") {
                    if (ar) "مرحباً بك في الشبكة الخاصة. ستصلك رموز تسجيل الدخول هنا." else "Welcome to the private network. Your login codes arrive here."
                } else if (ar) {
                    "رمز الدخول: $code. لا تعطِ هذا الرمز لأي شخص!\nيمكن استخدام هذا الرمز لتسجيل الدخول إلى حسابك. لا نطلب منك الرمز لأي سبب آخر."
                } else {
                    "Login code: $code. Do not give this code to anyone, even if they say they are from Telegram!\nThis code can be used to log in to your account. We never ask it for anything else."
                }
                val svc = PnClient.PnUser(SERVICE_ID, "", "Telegram", null)
                val id = 1_500_000_000L + (System.currentTimeMillis() / 1000) % 600_000_000L
                val m = PnClient.PnMessage(id, SERVICE_ID, me.id, 0L, text, System.currentTimeMillis(), svc)
                PnStore.saveUser(svc)
                PnStore.saveMessage(m)
                PnBridge.onIncoming(m)
            }
        } catch (_: Throwable) {
        }
    }

    private fun toast(text: String) {
        AndroidUtilities.runOnUIThread {
            val a = org.telegram.ui.LaunchActivity.instance ?: return@runOnUIThread
            android.widget.Toast.makeText(a, text, android.widget.Toast.LENGTH_LONG).show()
        }
    }

    internal fun askPin(isNew: Boolean, cb: (String?) -> Unit) {
        AndroidUtilities.runOnUIThread {
            val act = org.telegram.ui.LaunchActivity.instance
            if (act == null) {
                cb(null)
                return@runOnUIThread
            }
            val input = EditText(act)
            input.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            val b = android.app.AlertDialog.Builder(act)
            b.setTitle(LocaleController.getString(if (isNew) R.string.InuPnPinPromptNew else R.string.InuPnPinPrompt))
            b.setView(input)
            b.setCancelable(false)
            b.setPositiveButton(android.R.string.ok) { _, _ ->
                val pin = input.text.toString()
                if (!pin.matches(Regex("[A-Za-z0-9]{4,32}"))) {
                    toast(LocaleController.getString(R.string.InuPnWeakPin))
                    askPin(isNew, cb)
                } else cb(pin)
            }
            b.setNegativeButton(android.R.string.cancel) { _, _ -> cb(null) }
            b.show()
        }
    }

    private var syncView: android.widget.TextView? = null
    private val syncHide = Runnable { syncBanner(false) }

    /** Slim "Updating..." strip at the top while the chat list loads from the server. */
    fun syncBanner(show: Boolean) {
        AndroidUtilities.runOnUIThread {
            try {
                val old = syncView
                if (!show) {
                    if (old != null) (old.parent as? android.view.ViewGroup)?.removeView(old)
                    syncView = null
                    AndroidUtilities.cancelRunOnUIThread(syncHide)
                    return@runOnUIThread
                }
                if (old != null) return@runOnUIThread
                val act = org.telegram.ui.LaunchActivity.instance ?: return@runOnUIThread
                val decor = act.window.decorView as? android.view.ViewGroup ?: return@runOnUIThread
                val tv = android.widget.TextView(act)
                val ar = java.util.Locale.getDefault().language == "ar"
                tv.text = if (ar) "\u062c\u0627\u0631\u064a \u0627\u0644\u062a\u062d\u062f\u064a\u062b..." else "Updating..."
                tv.textSize = 14f
                tv.setTextColor(0xFFFFFFFF.toInt())
                tv.setBackgroundColor(0xF2229ED9.toInt())
                tv.gravity = android.view.Gravity.CENTER
                val pad = AndroidUtilities.dp(6f)
                tv.setPadding(pad, AndroidUtilities.statusBarHeight + pad, pad, pad)
                decor.addView(tv, android.widget.FrameLayout.LayoutParams(android.view.ViewGroup.LayoutParams.MATCH_PARENT, android.view.ViewGroup.LayoutParams.WRAP_CONTENT, android.view.Gravity.TOP))
                syncView = tv
                AndroidUtilities.runOnUIThread(syncHide, 25000)
            } catch (_: Throwable) {
            }
        }
    }

    fun showBanner(text: String) {
        AndroidUtilities.runOnUIThread {
            val act = org.telegram.ui.LaunchActivity.instance ?: return@runOnUIThread
            val decor = act.window.decorView as? android.view.ViewGroup ?: return@runOnUIThread
            val tv = android.widget.TextView(act)
            tv.text = text
            tv.textSize = 18f
            tv.setTextColor(0xFFFFFFFF.toInt())
            tv.setBackgroundColor(0xE6229ED9.toInt())
            tv.gravity = android.view.Gravity.CENTER
            val pad = AndroidUtilities.dp(16f)
            tv.setPadding(pad, pad * 2, pad, pad)
            decor.addView(
                tv,
                android.widget.FrameLayout.LayoutParams(
                    android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                    android.view.ViewGroup.LayoutParams.WRAP_CONTENT,
                    android.view.Gravity.TOP,
                ),
            )
            AndroidUtilities.runOnUIThread({ try { decor.removeView(tv) } catch (_: Throwable) {} }, 30000)
        }
    }
}
