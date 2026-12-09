package desu.inugram.helpers.privatenet

import android.content.Context
import android.text.InputType
import android.view.Gravity
import android.widget.EditText
import android.widget.FrameLayout
import org.telegram.messenger.AndroidUtilities
import org.telegram.messenger.LocaleController
import org.telegram.ui.ActionBar.AlertDialog
import org.telegram.ui.ActionBar.Theme
import org.telegram.ui.Components.LayoutHelper

/**
 * Admin-only server-side migration: asks the server to queue a migrate job for a public
 * Telegram channel/group link. The actual copying runs on the migration runner (stored
 * Telegram session, read-only); this dialog only starts, watches and cancels the job.
 * The settings row is visible only when PnClient.isAdmin.
 */
object PnMigrateServer {

    @Volatile private var polling = false

    private fun ar(): Boolean = try {
        (LocaleController.getInstance().currentLocaleInfo?.shortName ?: "").startsWith("ar") ||
            java.util.Locale.getDefault().language == "ar"
    } catch (_: Throwable) { false }

    private fun t(en: String, arabic: String): String = if (ar()) arabic else en

    fun title(): String = t("Migrate via server (admin)", "نقل عبر الخادم (مشرف)")

    fun titleBeta(): String = t("Migrate via server (Telegram beta)", "نقل عبر الخادم (تلغرام بيتا)")

    private fun statusText(job: com.google.gson.JsonObject): String {
        val status = job.get("status")?.asString ?: "?"
        val done = job.get("done")?.asLong ?: 0
        val total = job.get("total")?.asLong ?: 0
        val skipped = job.get("skipped")?.asLong ?: 0
        val note = job.get("note")?.takeIf { !it.isJsonNull }?.asString ?: ""
        val error = job.get("error")?.takeIf { !it.isJsonNull }?.asString ?: ""
        val src = job.get("src")?.asString ?: ""
        val sb = StringBuilder()
        when (status) {
            "queued" -> sb.append(t("Queued, waiting for the runner...", "في الانتظار، بانتظار المنفّذ..."))
            "running" -> sb.append(t("Running", "جارٍ النقل"))
            "cancel" -> sb.append(t("Cancelling...", "جارٍ الإلغاء..."))
            "cancelled" -> sb.append(t("Cancelled.", "تم الإلغاء."))
            "done" -> sb.append(t("Done!", "تم!"))
            "failed" -> sb.append(t("Failed.", "فشل."))
            else -> sb.append(status)
        }
        sb.append("  @").append(src)
        if (total > 0) sb.append("\n").append(done).append(" / ").append(total)
            .append(if (skipped > 0) t(", skipped ", "، تم تخطي ") + skipped else "")
        if (note.isNotEmpty()) sb.append("\n").append(note)
        if (error.isNotEmpty()) sb.append("\n").append(error)
        if (status == "done") {
            val un = job.get("channel_username")?.takeIf { !it.isJsonNull }?.asString ?: ""
            if (un.isNotEmpty()) sb.append("\n").append(t("New channel: ", "القناة الجديدة: ")).append("@").append(un)
        }
        return sb.toString()
    }

    private fun field(ctx: Context, hint: String, type: Int): EditText {
        val e = EditText(ctx)
        e.hint = hint
        e.setSingleLine(true)
        e.inputType = type
        e.textSize = 16f
        e.setTextColor(Theme.getColor(Theme.key_dialogTextBlack))
        e.setHintTextColor(Theme.getColor(Theme.key_dialogTextHint))
        e.background = Theme.createEditTextDrawable(ctx, true)
        e.setPadding(0, AndroidUtilities.dp(8f), 0, AndroidUtilities.dp(8f))
        e.gravity = if (ar()) Gravity.RIGHT else Gravity.LEFT
        return e
    }

    private fun jstr(o: com.google.gson.JsonObject?, k: String): String = o?.get(k)?.takeIf { !it.isJsonNull }?.asString ?: ""

    fun showDialog(ctx: Context, beta: Boolean = false) {
        val e1 = field(ctx, "", InputType.TYPE_CLASS_TEXT)
        val e2 = field(ctx, "", InputType.TYPE_CLASS_TEXT)
        val e3 = field(ctx, "", InputType.TYPE_CLASS_TEXT)
        val box = android.widget.LinearLayout(ctx)
        box.orientation = android.widget.LinearLayout.VERTICAL
        for (e in listOf(e1, e2, e3)) box.addView(e, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 48, 24f, 0f, 24f, 0f))
        val d = AlertDialog.Builder(ctx)
            .setTitle(if (beta) titleBeta() else title())
            .setMessage(t("Loading...", "جارٍ التحميل..."))
            .setView(box)
            .setPositiveButton("-", null)
            .setNegativeButton(t("Close", "إغلاق"), null)
            .setNeutralButton(t("Log out and delete", "تسجيل الخروج والحذف"), null)
            .create()
        d.setDismissDialogByButtons(false)
        d.show()
        fun neg() = d.getButton(android.content.DialogInterface.BUTTON_NEGATIVE) as android.widget.TextView
        fun pos() = d.getButton(android.content.DialogInterface.BUTTON_POSITIVE) as android.widget.TextView
        fun neu() = d.getButton(android.content.DialogInterface.BUTTON_NEUTRAL) as android.widget.TextView
        var mode = "loading"
        var jobId = 0L
        var jobActive = false
        var lastLoginMsg = ""
        var lastJobMsg = ""
        var statusFails = 0
        var queuedSince = 0L
        fun ui(f: () -> Unit) = AndroidUtilities.runOnUIThread { try { f() } catch (_: Throwable) { } }
        fun show(e: EditText, hint: String, type: Int, vis: Boolean) {
            e.visibility = if (vis) android.view.View.VISIBLE else android.view.View.GONE
            if (vis) { e.hint = hint; e.inputType = InputType.TYPE_CLASS_TEXT or type }
        }
        fun msg(login: String, job: String) {
            lastLoginMsg = login; lastJobMsg = job
            ui { d.setMessage(if (job.isNotEmpty()) login + "\n\n" + job else login) }
        }
        fun errMsg(res: com.google.gson.JsonObject, def: String): String =
            res.getAsJsonObject("error")?.get("message")?.asString ?: def
        fun render(login: com.google.gson.JsonObject) {
            val st = jstr(login, "state")
            val err = jstr(login, "error")
            val errLine = if (err.isNotEmpty()) "\n" + t("Last error: ", "آخر خطأ: ") + err else ""
            val runner = login.get("runner_online")?.asBoolean ?: false
            val loginTest = login.get("test")?.takeIf { !it.isJsonNull }?.asBoolean ?: false
            val rn = if (!runner && st != "none") "\n" + t("(executor offline: it is restarted automatically within a few minutes, keep waiting)", "(المنفّذ غير متصل: يُعاد تشغيله تلقائيًا خلال دقائق، انتظر)") else ""
            ui {
                when (st) {
                    "none", "error", "" -> {
                        mode = "setup"
                        // full58: api_id/api_hash are pre-set on the server; only the phone is asked
                        show(e1, "", 0, false); show(e2, "", 0, false)
                        show(e3, t("Phone number with country code", "رقم الهاتف مع رمز الدولة"), InputType.TYPE_CLASS_PHONE, true)
                        pos().text = t("I agree, connect", "أوافق، اتصال"); pos().isEnabled = true
                        neu().visibility = android.view.View.GONE
                        if (beta) msg(t("IMPORTANT: logging in gives our server a full-access session of your Telegram account. It is stored ENCRYPTED on our server, used only to read the public channel you choose and copy it, and deleted when you tap Log out and delete. Telegram may flag logins from a server. Only continue if you accept this. " + "Telegram BETA (test servers): enter a test-environment phone number. No api_id or api_hash needed. The session stays saved on the server, encrypted.", "مهم: تسجيل الدخول يمنح خادمنا جلسة بصلاحيات كاملة على حسابك في تلغرام. تُخزَّن مشفّرة على خادمنا، وتُستخدم فقط لقراءة القناة العامة التي تختارها ونسخها، وتُحذف عند الضغط على تسجيل الخروج والحذف. قد يعتبر تلغرام الدخول من خادم مشبوهًا. تابع فقط إذا كنت موافقًا. " + "تلغرام بيتا (الخوادم التجريبية): أدخل رقم هاتف حساب تجريبي. لا حاجة إلى api_id أو api_hash. تبقى الجلسة محفوظة ومشفّرة على الخادم.") + errLine, lastJobMsg)
                        else msg(t("IMPORTANT: logging in gives our server a full-access session of your Telegram account. It is stored ENCRYPTED on our server, stays saved until you tap Log out and delete, and is used only to read the public channel you choose and copy it. Telegram may flag logins from a server. Only continue if you accept this. Log in to your Telegram account once: enter its phone number, then the login code Telegram sends you.", "مهم: تسجيل الدخول يمنح خادمنا جلسة بصلاحيات كاملة على حسابك في تلغرام. تُخزَّن مشفّرة على خادمنا، وتبقى محفوظة حتى تضغط تسجيل الخروج والحذف، وتُستخدم فقط لقراءة القناة العامة التي تختارها ونسخها. قد يعتبر تلغرام الدخول من خادم مشبوهًا. تابع فقط إذا كنت موافقًا. سجّل الدخول إلى حسابك في تلغرام مرة واحدة: أدخل رقم هاتفه ثم رمز الدخول الذي يرسله تلغرام.") + errLine, lastJobMsg)
                    }
                    "start", "code_given", "pw_given" -> {
                        mode = "wait"
                        show(e1, "", 0, false); show(e2, "", 0, false); show(e3, "", 0, false)
                        pos().isEnabled = false
                        neu().visibility = android.view.View.GONE
                        msg(t("Talking to Telegram...", "جارٍ التواصل مع تلغرام...") + rn, lastJobMsg)
                    }
                    "code_sent" -> {
                        mode = "code"
                        show(e1, t("Login code", "رمز الدخول"), InputType.TYPE_CLASS_NUMBER, true); show(e2, "", 0, false); show(e3, "", 0, false)
                        pos().text = t("Send code", "إرسال الرمز"); pos().isEnabled = true
                        neu().visibility = android.view.View.VISIBLE
                        msg(t("Telegram sent a login code to your account (check the Telegram app). Enter it here.", "أرسل تلغرام رمز الدخول إلى حسابك (راجع تطبيق تلغرام). أدخله هنا.") + errLine, lastJobMsg)
                    }
                    "need_2fa" -> {
                        mode = "pw"
                        show(e1, t("Two-step password", "كلمة مرور التحقق بخطوتين"), InputType.TYPE_TEXT_VARIATION_PASSWORD, true); show(e2, "", 0, false); show(e3, "", 0, false)
                        pos().text = t("Send password", "إرسال كلمة المرور"); pos().isEnabled = true
                        neu().visibility = android.view.View.VISIBLE
                        msg(t("Enter your Telegram two-step verification password.", "أدخل كلمة مرور التحقق بخطوتين لحسابك في تلغرام.") + errLine, lastJobMsg)
                    }
                    "ready" -> {
                        if (loginTest != beta) {
                            mode = "mismatch"
                            show(e1, "", 0, false); show(e2, "", 0, false); show(e3, "", 0, false)
                            pos().isEnabled = false
                            neu().visibility = android.view.View.VISIBLE
                            msg(if (loginTest) t("A Telegram BETA (test) login is active. Log out and delete it first to use this button.", "يوجد تسجيل دخول تلغرام بيتا (تجريبي) نشط. سجّل الخروج واحذفه أولًا لاستخدام هذا الزر.")
                                else t("A real Telegram login is active. Log out and delete it first to use the beta button.", "يوجد تسجيل دخول حقيقي إلى تلغرام. سجّل الخروج واحذفه أولًا لاستخدام زر البيتا."), lastJobMsg)
                        } else {
                        if (mode == "mismatch") mode = "loading"
                        if (mode != "ready" && mode != "migrating") {
                            show(e1, t("@channel or t.me/channel", "@القناة أو t.me/القناة"), InputType.TYPE_TEXT_VARIATION_URI, true); show(e2, "", 0, false); show(e3, "", 0, false)
                            pos().text = t("Start migration", "ابدأ النقل"); pos().isEnabled = true
                            mode = "ready"
                        }
                        // full58: a shared server account can not be logged out from here
                        val sharedLogin = login.get("shared")?.takeIf { !it.isJsonNull }?.asBoolean ?: false
                        neu().visibility = if (sharedLogin) android.view.View.GONE else android.view.View.VISIBLE
                        msg((if (sharedLogin) t("Ready via the server account (", "جاهز عبر حساب الخادم (") + jstr(login, "display") + ")"
                            else t("Connected as ", "متصل باسم ") + jstr(login, "display") + (if (loginTest) t(" (test servers)", " (الخوادم التجريبية)") else "")) + rn, lastJobMsg)
                        }
                    }
                    "logout" -> {
                        mode = "wait"
                        show(e1, "", 0, false); show(e2, "", 0, false); show(e3, "", 0, false)
                        pos().isEnabled = false
                        msg(t("Logging out of Telegram and deleting the session...", "جارٍ تسجيل الخروج وحذف الجلسة...") + rn, lastJobMsg)
                    }
                }
            }
        }
        fun call(type: String, params: Map<String, Any?>, after: (com.google.gson.JsonObject) -> Unit = {}) {
            PnClient.requestWhenReady(type, params) { res ->
                if (!PnClient.ok(res)) {
                    msg(errMsg(res, t("request failed", "فشل الطلب")), lastJobMsg)
                    ui { pos().isEnabled = true }
                } else {
                    val lg = res.getAsJsonObject("login")
                    if (lg != null) render(lg)
                    after(res)
                }
            }
        }
        fun refreshLogin() = call("tg.login.status", emptyMap())
        neg().setOnClickListener {
            if (jobActive) {
                neg().isEnabled = false
                PnClient.requestWhenReady("migrate.cancel", mapOf("job" to jobId)) { _ -> ui { neg().isEnabled = true } }
            } else { polling = false; d.dismiss() }
        }
        neu().setOnClickListener {
            neu().isEnabled = false
            call("tg.logout", emptyMap()) { _ -> ui { neu().isEnabled = true } }
        }
        pos().setOnClickListener {
            when (mode) {
                "setup" -> {
                    if (beta) {
                        pos().isEnabled = false
                        call("tg.login.start", mapOf("consent" to true, "test" to true, "phone" to e3.text.toString().trim()))
                        return@setOnClickListener
                    }
                    // full58: api creds come from the server; keep:true asks for a persistent saved session
                    pos().isEnabled = false
                    call("tg.login.start", mapOf("consent" to true, "keep" to true, "phone" to e3.text.toString().trim()))
                }
                "code" -> { val c = e1.text.toString(); e1.setText(""); pos().isEnabled = false; call("tg.login.code", mapOf("code" to c)) }
                "pw" -> { val p = e1.text.toString(); e1.setText(""); pos().isEnabled = false; call("tg.login.password", mapOf("password" to p)) }
                "ready" -> {
                    val link = e1.text.toString().trim()
                    if (link.isEmpty()) return@setOnClickListener
                    pos().isEnabled = false
                    PnClient.requestWhenReady("migrate.start", mapOf("link" to link)) { res ->
                        if (!PnClient.ok(res)) {
                            msg(lastLoginMsg, t("Failed to start: ", "فشل البدء: ") + errMsg(res, "?"))
                            ui { pos().isEnabled = true }
                        } else {
                            val job = res.getAsJsonObject("job")
                            if (job != null) {
                                jobId = job.get("id")?.asLong ?: 0L
                                jobActive = true
                                mode = "migrating"
                                msg(lastLoginMsg, statusText(job))
                                PnMigrateService.update(statusText(job))
                                ui {
                                    neg().text = t("Cancel migration", "إلغاء النقل")
                                    // full54: Hide closes the dialog; the server job keeps running and reports in the notification
                                    neu().text = t("Hide", "إخفاء")
                                    neu().setOnClickListener { d.dismiss() }
                                }
                            }
                        }
                    }
                }
            }
        }
        refreshLogin()
        polling = true
        Thread {
            while (polling) {
                Thread.sleep(4000)
                if (!polling) break
                refreshLogin()
                if (jobId != 0L) {
                    PnClient.requestWhenReady("migrate.status", mapOf("job" to jobId)) { sr ->
                        val j = if (PnClient.ok(sr)) sr.getAsJsonObject("job") else null
                        if (j == null) {
                            statusFails++
                            if (statusFails >= 3) {
                                val w = t("Can't reach the server, retrying. The transfer keeps running on the server.", "تعذّر الاتصال بالخادم، نعيد المحاولة. النقل مستمر على الخادم.")
                                msg(lastLoginMsg, w)
                                PnMigrateService.update(w)
                            }
                        } else {
                            statusFails = 0
                            if (jstr(j, "status") == "queued") {
                                if (queuedSince == 0L) queuedSince = System.currentTimeMillis()
                            } else queuedSince = 0L
                            val slow = if (queuedSince != 0L && System.currentTimeMillis() - queuedSince > 10 * 60_000L)
                                "\n" + t("Still queued after 10 minutes: the executor is not picking it up. Tell the admin.", "ما زال في الانتظار بعد 10 دقائق: المنفّذ لا يلتقط المهمة. أبلغ المشرف.") else ""
                            msg(lastLoginMsg, statusText(j) + slow)
                            PnMigrateService.update(statusText(j) + slow)
                            val st = jstr(j, "status")
                            if (st == "done" || st == "failed" || st == "cancelled") {
                                jobActive = false; jobId = 0L; mode = "ready"
                                PnMigrateService.stop()
                                ui {
                                    neg().text = t("Close", "إغلاق"); pos().isEnabled = true
                                    neu().text = t("Log out and delete", "تسجيل الخروج والحذف")
                                    neu().setOnClickListener {
                                        neu().isEnabled = false
                                        call("tg.logout", emptyMap()) { _ -> ui { neu().isEnabled = true } }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }.start()
    }
}
