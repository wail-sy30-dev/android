package desu.inugram.ui.privatenet

import android.text.InputType
import android.view.View
import android.widget.EditText
import desu.inugram.helpers.InuUtils
import desu.inugram.helpers.privatenet.PnClient
import desu.inugram.helpers.privatenet.PnCtx
import desu.inugram.helpers.privatenet.PnSession
import desu.inugram.helpers.privatenet.PnVirtualAccount
import org.telegram.messenger.UserConfig
import desu.inugram.ui.settings.SettingsPageActivity
import org.telegram.messenger.AndroidUtilities
import org.telegram.messenger.LocaleController
import org.telegram.messenger.R
import org.telegram.ui.ActionBar.AlertDialog
import org.telegram.ui.Cells.NotificationsCheckCell
import org.telegram.ui.Components.BulletinFactory
import org.telegram.ui.Components.UItem
import org.telegram.ui.Components.UniversalAdapter

/**
 * Entry page of the private network: server address, sign-in with a
 * server-issued code, profile (number/username/name), and the door to the
 * chats screen. Arabic-first strings like the rest of aboOthmanGram.
 */
class PnLoginActivity @JvmOverloads constructor(private val startNumber: String? = null) : SettingsPageActivity(), PnClient.Events {

    private var started = false

    /** The server account this screen works on: the selected one, or a pending sign-in. */
    private val sess: PnSession = if (startNumber != null) PnSession(-1)
        else PnVirtualAccount.sessionFor(UserConfig.selectedAccount) ?: PnSession(-1)


    override fun getTitle(): CharSequence = LocaleController.getString(R.string.InuPnTitle)

    override fun onResume() {
        super.onResume()
        PnCtx.cur = sess
        PnClient.listener = this
        PnClient.connect()
        listView?.adapter?.update(true)
        if (!started && startNumber != null && PnClient.me == null) {
            started = true
            if (startNumber.length >= 3) requestCode(startNumber) else signInFlow(askNumber = true)
        }
    }

    override fun onPause() {
        super.onPause()
        PnCtx.with(sess) { if (PnClient.listener === this) PnClient.listener = null }
        PnCtx.cur = PnVirtualAccount.sessionFor(UserConfig.selectedAccount) ?: PnCtx.cur
    }

    override fun onConnectionChanged(connected: Boolean) {
        listView?.adapter?.update(true)
    }

    override fun fillItems(items: ArrayList<UItem>, adapter: UniversalAdapter) {
        val me = PnClient.me
        items.add(UItem.asHeader(LocaleController.getString(R.string.InuPnServer)))
        items.add(
            mkSubPageButton(
                BUTTON_SERVER,
                LocaleController.getString(R.string.InuPnServerAddress),
                PnClient.serverUrl.ifEmpty { LocaleController.getString(R.string.InuPnServerNotSet) },
            )
        )
        items.add(
            mkTwoLineCheckItem(
                TOGGLE_STATUS,
                R.string.InuPnConnection,
                if (PnClient.isConnected) R.string.InuPnConnected else R.string.InuPnDisconnected,
                PnClient.isConnected,
            )
        )
        items.add(UItem.asShadow(null))

        if (me == null) {
            items.add(UItem.asHeader(LocaleController.getString(R.string.InuPnSignIn)))
            items.add(UItem.asButton(BUTTON_SIGNIN, LocaleController.getString(R.string.InuPnSignInNew)))
            items.add(UItem.asButton(BUTTON_SIGNIN_EXISTING, LocaleController.getString(R.string.InuPnSignInExisting)))
            items.add(UItem.asShadow(LocaleController.getString(R.string.InuPnSignInInfo)))
        } else {
            items.add(UItem.asHeader(LocaleController.getString(R.string.InuPnAccount)))
            items.add(mkSubPageButton(BUTTON_NAME, LocaleController.getString(R.string.InuPnName), me.name))
            items.add(
                mkSubPageButton(
                    BUTTON_USERNAME,
                    LocaleController.getString(R.string.InuPnUsername),
                    me.username?.let { "@$it" } ?: LocaleController.getString(R.string.InuPnNotSet),
                )
            )
            items.add(mkSubPageButton(BUTTON_NUMBER, LocaleController.getString(R.string.InuPnNumber), "#" + me.number))
            if (PnClient.isAdmin) {
                items.add(UItem.asShadow(LocaleController.getString(R.string.InuPnAdminNote)))
            } else {
                items.add(UItem.asShadow(null))
            }
            items.add(UItem.asButton(BUTTON_CHATS, LocaleController.getString(R.string.InuPnOpenChats)))
            if (PnVirtualAccount.hasFreeSlot()) items.add(UItem.asButton(BUTTON_ADD, LocaleController.getString(R.string.InuPnAddAccount)))
            items.add(UItem.asButton(BUTTON_SIGNOUT, LocaleController.getString(R.string.InuPnSignOut)))
        }
    }

    private fun askText(titleRes: Int, initial: String, inputType: Int, cb: (String) -> Unit) {
        val ctx = parentActivity ?: return
        val edit = EditText(ctx)
        edit.setText(initial)
        edit.inputType = inputType
        edit.setSelection(edit.text.length)
        AlertDialog.Builder(ctx)
            .setTitle(LocaleController.getString(titleRes))
            .setView(edit)
            .setPositiveButton(LocaleController.getString(R.string.OK)) { _, _ -> cb(edit.text.toString().trim()) }
            .setNegativeButton(LocaleController.getString(R.string.Cancel), null)
            .show()
    }

    private fun toast(text: String) {
        try {
            BulletinFactory.of(this).createSimpleBulletin(R.raw.info, text).show()
        } catch (_: Throwable) {
        }
    }

    private fun signInFlow(askNumber: Boolean) {
        if (PnClient.serverUrl.isEmpty()) {
            toast(LocaleController.getString(R.string.InuPnServerNotSet))
            return
        }
        PnClient.connect()
        if (askNumber) {
            askText(R.string.InuPnNumberPrompt, "", InputType.TYPE_CLASS_PHONE) { number -> requestCode(number) }
        } else {
            requestCode("")
        }
    }

    private fun requestCode(number: String) {
        val params = HashMap<String, String>()
        if (number.isNotEmpty()) params["number"] = number
        PnClient.deviceId().takeIf { it.isNotEmpty() }?.let { params["did"] = it }
        PnClient.requestWhenReady("auth.request_code", params) { res ->
            AndroidUtilities.runOnUIThread {
                if (!PnClient.ok(res)) {
                    val ec = PnClient.errorCode(res)
                    toast(if (ec == "device_limit") LocaleController.getString(R.string.InuPnOneAccount) else ec)
                    return@runOnUIThread
                }
                val code = res.get("code").asString
                val assigned = res.get("number").asString
                val isNew = res.get("is_new").asBoolean
                // No SMS exists on this network: the code appears as an
                // in-app banner for 30 s, he types it, then the PIN.
                toast(LocaleController.getString(R.string.InuPnCodeSent))
                showCodeBanner(LocaleController.formatString(R.string.InuPnCodeIs, code))
                askText(R.string.InuPnCodePrompt, "", InputType.TYPE_CLASS_NUMBER) { typed ->
                    if (typed != code) {
                        toast(LocaleController.getString(R.string.InuPnCodeWrong))
                        requestCode(assigned)
                        return@askText
                    }
                    if (isNew) {
                        askText(R.string.InuPnNamePrompt, "", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_WORDS) { name ->
                            askPin(true) { pin -> signIn(assigned, code, name, pin) }
                        }
                    } else {
                        askPin(false) { pin -> signIn(assigned, code, null, pin) }
                    }
                }
            }
        }
    }

    private fun showCodeBanner(text: String) {
        val act = parentActivity ?: return
        val decor = act.window.decorView as? android.view.ViewGroup ?: return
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

    private fun askPin(isNew: Boolean, cb: (String) -> Unit) {
        askText(
            if (isNew) R.string.InuPnPinPromptNew else R.string.InuPnPinPrompt,
            "",
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD,
        ) { pin ->
            if (!pin.matches(Regex("[A-Za-z0-9]{4,32}"))) {
                toast(LocaleController.getString(R.string.InuPnWeakPin))
                askPin(isNew, cb)
            } else {
                cb(pin)
            }
        }
    }

    private fun signIn(number: String, code: String, name: String?, pin: String) {
        val params = mutableMapOf("number" to number, "code" to code, "pin" to pin, "device" to ("AboOthmanGram " + android.os.Build.MANUFACTURER + " " + android.os.Build.MODEL))
        if (name != null) params["name"] = name
        PnClient.deviceId().takeIf { it.isNotEmpty() }?.let { params["did"] = it }
        PnClient.requestWhenReady("auth.sign_in", params) { res ->
            AndroidUtilities.runOnUIThread {
                if (PnClient.ok(res)) {
                    val uid = PnClient.parseUser(res.getAsJsonObject("user"))?.id
                    val dup = uid?.let { PnVirtualAccount.findByServerUserId(it) }
                    if (dup != null && dup !== sess) {
                        toast(LocaleController.getString(R.string.InuPnAlreadyAdded))
                        return@runOnUIThread
                    }
                    if (sess.slot < 0 && !PnVirtualAccount.hasFreeSlot()) {
                        toast(LocaleController.getString(R.string.InuPnNoSlot))
                        return@runOnUIThread
                    }
                    val wasPending = sess.slot < 0
                    PnCtx.cur = sess
                    PnClient.saveSessionFromResponse(res)
                    toast(LocaleController.getString(R.string.InuPnSignedIn))
                    if (sess.slot >= 0 && (startNumber != null || wasPending)) {
                        val slot = sess.slot
                        finishFragment()
                        try {
                            org.telegram.ui.LaunchActivity.instance?.switchToAccount(slot, true)
                        } catch (_: Throwable) {
                        }
                    } else {
                        listView?.adapter?.update(true)
                    }
                } else {
                    val errCode = PnClient.errorCode(res)
                    if (errCode == "wrong_pin" || errCode == "pin_required") {
                        // The code is consumed on every attempt: start over
                        // with a fresh code and ask for the PIN again.
                        toast(LocaleController.getString(R.string.InuPnWrongPin))
                        requestCode(number)
                    } else if (errCode == "device_limit") {
                        toast(LocaleController.getString(R.string.InuPnOneAccount))
                    } else {
                        toast(errCode)
                    }
                }
            }
        }
    }

    override fun onClick(item: UItem, view: View, position: Int, x: Float, y: Float) {
        when (item.id) {
            BUTTON_SERVER -> askText(R.string.InuPnServerAddress, PnClient.serverUrl, InputType.TYPE_TEXT_VARIATION_URI) { url ->
                PnClient.serverUrl = url
                PnClient.disconnect()
                PnClient.connect()
                listView?.adapter?.update(true)
            }
            TOGGLE_STATUS -> {
                if (PnClient.isConnected) PnClient.disconnect() else PnClient.connect()
                (view as? NotificationsCheckCell)?.isChecked = PnClient.isConnected
                listView?.adapter?.update(true)
            }
            BUTTON_SIGNIN -> signInFlow(askNumber = false)
            BUTTON_SIGNIN_EXISTING -> signInFlow(askNumber = true)
            BUTTON_NAME -> askText(R.string.InuPnNamePrompt, PnClient.me?.name ?: "", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_WORDS) { name ->
                PnClient.request("user.set_name", mapOf("name" to name)) { }
                listView?.adapter?.update(true)
            }
            BUTTON_USERNAME -> askText(R.string.InuPnUsernamePrompt, PnClient.me?.username ?: "", InputType.TYPE_CLASS_TEXT) { uname ->
                PnClient.request("user.set_username", mapOf("username" to uname.removePrefix("@"))) { res ->
                    AndroidUtilities.runOnUIThread {
                        if (PnClient.ok(res)) {
                            PnClient.refreshMe(uname)
                            listView?.adapter?.update(true)
                        } else {
                            toast(PnClient.errorCode(res))
                        }
                    }
                }
            }
            BUTTON_CHATS -> presentFragment(PnChatsActivity())
            BUTTON_ADD -> presentFragment(PnLoginActivity(""))
            BUTTON_SIGNOUT -> {
                PnVirtualAccount.remove(sess)
                finishFragment()
            }
        }
    }

    companion object {
        private val BUTTON_SERVER = InuUtils.generateId()
        private val TOGGLE_STATUS = InuUtils.generateId()
        private val BUTTON_SIGNIN = InuUtils.generateId()
        private val BUTTON_SIGNIN_EXISTING = InuUtils.generateId()
        private val BUTTON_NAME = InuUtils.generateId()
        private val BUTTON_USERNAME = InuUtils.generateId()
        private val BUTTON_NUMBER = InuUtils.generateId()
        private val BUTTON_CHATS = InuUtils.generateId()
        private val BUTTON_SIGNOUT = InuUtils.generateId()
        private val BUTTON_ADD = InuUtils.generateId()
    }
}
