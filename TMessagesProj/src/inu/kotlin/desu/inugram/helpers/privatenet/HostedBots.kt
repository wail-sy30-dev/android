package desu.inugram.helpers.privatenet

import android.app.Activity
import android.app.AlertDialog
import android.text.InputFilter
import android.text.InputType
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.google.gson.JsonObject
import org.telegram.messenger.UserConfig
import java.util.Locale
import java.util.UUID

/** Dedicated own-network inbox. It never reads or writes ordinary chats. */
object HostedBots {
    private fun ar() = Locale.getDefault().language == "ar"
    private fun t(en: String, arabic: String) = if (ar()) arabic else en
    fun title() = t("BotFather (experimental)", "BotFather (تجريبي)")
    private fun JsonObject.string(k: String) = get(k)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString
    private fun JsonObject.long(k: String) = get(k)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }?.asLong
    private fun JsonObject.yes(k: String) = get(k)?.takeIf { it.isJsonPrimitive }?.asString in setOf("true", "1")
    private fun JsonObject.obj(k: String) = get(k)?.takeIf { it.isJsonObject }?.asJsonObject
    private fun JsonObject.rows(k: String) = get(k)?.takeIf { it.isJsonArray }?.asJsonArray?.mapNotNull { it.takeIf { e -> e.isJsonObject }?.asJsonObject }.orEmpty()

    private class Wire(val s: PnSession, val id: Long) {
        fun selected() = s.slot == UserConfig.selectedAccount && PnVirtualAccount.peekSession(s.slot) === s && s.me?.id == id
        fun request(op: String, args: Map<String, Any?> = emptyMap(), done: (JsonObject) -> Unit) {
            if (!selected() || !s.hostedConnectionReady()) {
                done(JsonObject()); return
            }
            s.request("hosted.$op", args) { if (selected()) done(it) else done(JsonObject()) }
        }
    }

    private fun field(activity: Activity, hint: String, max: Int, secret: Boolean = false) = EditText(activity).apply {
        this.hint = hint
        filters = arrayOf(InputFilter.LengthFilter(max))
        inputType = InputType.TYPE_CLASS_TEXT or (if (secret) InputType.TYPE_TEXT_VARIATION_PASSWORD else InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS)
        if (android.os.Build.VERSION.SDK_INT >= 26) importantForAutofill = android.view.View.IMPORTANT_FOR_AUTOFILL_NO
        isSingleLine = true
    }

    private class Screen(private val activity: Activity, title: String) {
        val root = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL; setPadding(24, 14, 24, 14) }
        val dialog = AlertDialog.Builder(activity).setTitle(title).setView(ScrollView(activity).apply { addView(root) })
            .setNegativeButton(android.R.string.cancel, null).create()
        val visible get() = dialog.isShowing
        fun label(text: String = "") = TextView(activity).apply { this.text = text; root.addView(this) }
        fun button(label: String, onTap: () -> Unit) = Button(activity).apply { text = label; setOnClickListener { onTap() }; root.addView(this) }
        fun show() { dialog.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE); dialog.show() }
    }

    fun show(activity: Activity) {
        val slot = UserConfig.selectedAccount
        if (!PnVirtualAccount.isVirtual(slot)) return
        val s = PnVirtualAccount.peekSession(slot) ?: return
        val wire = Wire(s, s.me?.id ?: return)
        val screen = Screen(activity, title())
        screen.label(t("Create bots you host yourself, or open a direct bot inbox by username. This is not the Telegram Bot API.", "أنشئ بوتات وتولّى استضافتها بنفسك، أو افتح صندوق بوت خاص باسم المستخدم. هذه ليست واجهة بوتات تلغرام."))
        val name = field(activity, t("Bot username, ending in bot", "اسم البوت، ينتهي بـ bot"), 30)
        screen.root.addView(name)
        val status = screen.label()
        val owners = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL; screen.root.addView(this) }
        fun unavailable() = t("Unavailable. Check your own-network connection and try again.", "الميزة غير متاحة. تأكّد من اتصالك بسيرفر التطبيق وحاول مجدداً.")
        fun list() = wire.request("owner.list") { r ->
            if (!screen.visible) return@request
            owners.removeAllViews()
            if (!r.yes("ok")) { status.text = unavailable(); return@request }
            for (row in r.rows("bots")) {
                val id = row.long("id") ?: continue
                val bot = row.string("username") ?: continue
                val active = row.yes("active")
                owners.addView(Button(activity).apply {
                    text = "@$bot"
                    setOnClickListener { manage(activity, wire, id, bot, active) }
                })
            }
        }
        screen.button(t("Open bot inbox", "افتح صندوق البوت")) {
            wire.request("find", mapOf("username" to name.text.toString(), "chat_kind" to "direct")) { r ->
                if (screen.visible && wire.selected()) {
                    val id = r.long("bot")
                    val bot = r.string("username")
                    if (r.yes("ok") && id != null && bot != null) inbox(activity, wire, id, bot)
                    else status.text = t("No active bot found, or the service is unavailable.", "لم نجد بوتاً مفعّلاً أو الخدمة غير متاحة.")
                }
            }
        }
        screen.button(t("Create my bot", "أنشئ بوتي")) {
            wire.request("owner.create", mapOf("username" to name.text.toString().trim())) { r ->
                if (screen.visible && wire.selected()) {
                    val id = r.long("bot")
                    val bot = r.string("username")
                    if (r.yes("ok") && id != null && bot != null) { list(); manage(activity, wire, id, bot, false) }
                    else status.text = t("Could not create the bot. Check its name or the experiment limit.", "تعذّر إنشاء البوت. تحقّق من الاسم أو حدّ التجربة.")
                }
            }
        }
        screen.button(t("Refresh my bots", "حدّث بوتاتي")) { list() }
        screen.show()
        list()
    }

    private fun manage(activity: Activity, wire: Wire, id: Long, username: String, active: Boolean) {
        val screen = Screen(activity, "@$username")
        screen.label(t("Your current account PIN is required. Replacing or revoking the token stops access immediately. Users will have to tap Start again.", "يلزم رمز حسابك الحالي. استبدال التوكن أو إلغاؤه يوقف الوصول فوراً، وعلى المستخدمين الضغط على ابدأ من جديد."))
        val pin = field(activity, t("Account PIN", "رمز الحساب"), 32, secret = true)
        screen.root.addView(pin)
        val status = screen.label()
        var busy = false
        fun submit(revoke: Boolean) {
            if (busy || !screen.visible || !wire.selected()) return
            val entered = pin.text.toString()
            pin.text.clear()
            if (entered.isEmpty()) { status.text = pin.hint; return }
            busy = true
            wire.request(if (revoke) "owner.revoke" else "owner.rotate", mapOf("bot" to id, "pin" to entered)) { r ->
                busy = false
                if (!screen.visible || !wire.selected()) return@request
                if (!r.yes("ok")) {
                    status.text = t("Not confirmed. Check your account PIN and connection.", "العملية غير مؤكدة. تحقّق من رمز حسابك والاتصال.")
                    return@request
                }
                if (revoke) { status.text = t("Token revoked.", "أُلغي التوكن."); return@request }
                val token = r.string("token") ?: return@request
                val secret = AlertDialog.Builder(activity).setTitle(t("Bot token (shown once)", "توكن البوت (يظهر مرة واحدة)"))
                    .setMessage(token).setPositiveButton(android.R.string.ok, null).create()
                secret.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
                secret.show()
                secret.findViewById<TextView>(android.R.id.message)?.setTextIsSelectable(true)
                secret.setOnDismissListener { secret.setMessage("") }
                screen.dialog.setOnDismissListener { secret.dismiss(); pin.text.clear() }
                status.text = t("Token issued. Keep it private.", "صدر التوكن. احتفظ به سراً.")
            }
        }
        fun confirm(revoke: Boolean) {
            val text = if (revoke) t("Revoke this token?", "تلغي هالتوكن؟") else t("Issue or replace this bot's token?", "تصدر أو تستبدل توكن هالبوت؟")
            AlertDialog.Builder(activity).setMessage(text).setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(android.R.string.ok) { _, _ -> submit(revoke) }.show()
        }
        screen.button(if (active) t("Replace token", "استبدال التوكن") else t("Issue token", "إصدار توكن")) { confirm(false) }
        screen.button(t("Revoke token", "إلغاء التوكن")) { confirm(true) }
        screen.dialog.setOnDismissListener { pin.text.clear() }
        screen.show()
    }

    private fun inbox(activity: Activity, wire: Wire, bot: Long, username: String) {
        val screen = Screen(activity, "@$username")
        val notice = screen.label()
        val reply = screen.label()
        val input = field(activity, t("Message for this bot", "رسالة لهالبوت"), 500).also { screen.root.addView(it) }
        val args = mapOf("bot" to bot, "chat_kind" to "direct")
        val state = HostedBotConsent(wire.s.slot, bot)
        val key = "hosted_stop_${wire.s.slot}_${wire.id}_$bot"
        val prefs = PnClient.prefs
        fun pending() = prefs.getBoolean(key, false)
        var busy = false
        var nonce = ""
        var lastDraft = ""
        lateinit var start: Button
        lateinit var send: Button
        fun render() {
            val ready = !busy && !pending() && state.canCompose && wire.selected()
            input.isEnabled = ready; send.isEnabled = ready
            start.isEnabled = !busy && !pending() && state.phase == HostedBotConsent.Phase.OFFER && wire.selected()
        }
        fun flushStop(done: (Boolean) -> Unit) {
            if (busy || !pending()) { done(false); return }
            busy = true; render()
            wire.request("stop", args) { r ->
                busy = false
                val cleared = r.yes("ok") && prefs.edit().remove(key).commit()
                if (cleared) state.resetAfterConfirmedStop()
                if (screen.visible) done(cleared)
            }
        }
        fun refresh() {
            if (!screen.visible || busy) return
            val scope = state.checkConnection(wire.selected()); render()
            if (pending()) {
                flushStop { ok -> notice.text = if (ok) t("Stopped. Refresh to see the Start notice.", "تم الإيقاف. حدّث الصفحة لرؤية تنبيه البدء.") else t("Stop not confirmed. Tap Stop to retry.", "لم يتأكد الإيقاف. اضغط إيقاف للمحاولة مجدداً.") }; return
            }
            wire.request("info", args) { r ->
                if (!screen.visible) return@request
                val d = r.obj("consent")
                val version = d?.long("version")?.toInt()
                val text = d?.string(if (ar()) "ar" else "en")
                state.applyInfo(scope, if (r.yes("ok") && version != null && text != null) HostedBotConsent.Disclosure(version, text) else null, r.yes("started"))
                notice.text = state.disclosure?.text ?: t("Bot unavailable.", "البوت غير متاح.")
                render()
                if (state.canCompose) wire.request("inbox", args) { rows ->
                    if (screen.visible && state.acceptReply(scope) && !pending() && wire.selected()) reply.text = rows.rows("replies").mapNotNull { it.string("text") }.joinToString("\n")
                }
            }
        }
        start = screen.button(t("Start", "ابدأ")) {
            val startState = if (!busy && !pending()) state.beginStart() else null
            if (startState != null) {
                busy = true; render()
                wire.request("start", args + ("consent_version" to startState.second)) { r ->
                    busy = false
                    state.finishStart(startState.first, r.yes("ok"))
                    if (pending()) flushStop { refresh() } else refresh()
                }
            }
        }
        screen.button(t("Stop", "إيقاف")) {
            state.beginStop(); reply.text = ""; input.text.clear(); nonce = ""; lastDraft = ""
            val saved = prefs.edit().putBoolean(key, true).commit()
            render()
            if (!saved) notice.text = t("Couldn't save the Stop request. Tap Stop to retry.", "تعذّر حفظ طلب الإيقاف. اضغط إيقاف للمحاولة مجدداً.")
            else if (!busy) flushStop { ok ->
                if (ok) refresh() else notice.text = t("Stop not confirmed. Tap Stop to retry.", "لم يتأكد الإيقاف. اضغط إيقاف للمحاولة مجدداً.")
            }
        }
        send = screen.button(t("Send", "إرسال")) {
            val scope = state.composeScope()
            val draft = input.text.toString()
            if (scope != null && !pending() && !busy && draft.isNotBlank() && wire.selected()) {
                if (nonce.isEmpty() || draft != lastDraft) { nonce = UUID.randomUUID().toString(); lastDraft = draft }
                busy = true; render()
                wire.request("send", args + mapOf("text" to draft, "nonce" to nonce)) { r ->
                    busy = false
                    if (pending()) { flushStop { refresh() }; return@request }
                    if (!screen.visible || !state.acceptReply(scope) || !wire.selected()) return@request
                    if (r.yes("ok")) { input.text.clear(); nonce = ""; lastDraft = ""; refresh() }
                    else { notice.text = t("Send not confirmed. Refresh and retry.", "لم يتأكد الإرسال. حدّث الصفحة وحاول مجدداً."); state.checkConnection(false); render() }
                }
            }
        }
        screen.button(t("Refresh replies", "حدّث الردود")) { refresh() }
        screen.dialog.setOnDismissListener { input.text.clear(); reply.text = ""; state.checkConnection(false) }
        screen.show(); refresh()
    }
}
