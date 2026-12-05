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

    fun showDialog(ctx: Context) {
        val input = EditText(ctx)
        input.hint = t("@channel or t.me/channel", "@القناة أو t.me/القناة")
        input.setSingleLine(true)
        input.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
        input.textSize = 16f
        input.setTextColor(Theme.getColor(Theme.key_dialogTextBlack))
        input.setHintTextColor(Theme.getColor(Theme.key_dialogTextHint))
        input.background = Theme.createEditTextDrawable(ctx, true)
        input.setPadding(0, AndroidUtilities.dp(8f), 0, AndroidUtilities.dp(8f))
        input.gravity = if (ar()) Gravity.RIGHT else Gravity.LEFT
        val box = FrameLayout(ctx)
        box.addView(input, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, 48f, Gravity.TOP, 24f, 0f, 24f, 0f))
        val d = AlertDialog.Builder(ctx)
            .setTitle(title())
            .setMessage(t("Copies a public Telegram channel or group into a new one on this server. The copy runs on the server side through a stored read-only Telegram session, so you can close the app; progress appears here while the dialog is open and a system message arrives when it finishes.", "ينسخ قناة أو مجموعة تلغرام عامة إلى قناة جديدة على هذا الخادم. يتم النسخ من جهة الخادم عبر جلسة تلغرام محفوظة للقراءة فقط، لذا يمكنك إغلاق التطبيق؛ يظهر التقدم هنا ما دام هذا المربع مفتوحًا وتصلك رسالة نظام عند الانتهاء."))
            .setView(box)
            .setPositiveButton(t("Start", "ابدأ"), null)
            .setNegativeButton(t("Close", "إغلاق"), null)
            .create()
        d.setDismissDialogByButtons(false)
        d.show()
        fun neg() = d.getButton(android.content.DialogInterface.BUTTON_NEGATIVE) as android.widget.TextView
        fun pos() = d.getButton(android.content.DialogInterface.BUTTON_POSITIVE) as android.widget.TextView
        fun setMsg(s: String) = AndroidUtilities.runOnUIThread { try { d.setMessage(s) } catch (_: Throwable) { } }
        fun closeMode() {
            AndroidUtilities.runOnUIThread {
                try {
                    pos().isEnabled = true
                    neg().text = t("Close", "إغلاق")
                    neg().setOnClickListener { polling = false; d.dismiss() }
                } catch (_: Throwable) { }
            }
        }
        neg().setOnClickListener { polling = false; d.dismiss() }
        pos().setOnClickListener {
            val link = input.text.toString().trim()
            if (link.isEmpty()) return@setOnClickListener
            pos().isEnabled = false
            setMsg(t("Starting...", "جارٍ البدء..."))
            PnClient.requestWhenReady("migrate.start", mapOf("link" to link)) { res ->
                if (!PnClient.ok(res)) {
                    val em = res.getAsJsonObject("error")?.get("message")?.asString
                        ?: t("could not start", "تعذّر البدء")
                    setMsg(t("Failed to start: ", "فشل البدء: ") + em)
                    AndroidUtilities.runOnUIThread { try { pos().isEnabled = true } catch (_: Throwable) { } }
                    return@requestWhenReady
                }
                val job = res.getAsJsonObject("job")
                if (job == null) {
                    setMsg(t("Started, but no job came back.", "بدأ، لكن لم يعد أي job."))
                    AndroidUtilities.runOnUIThread { try { pos().isEnabled = true } catch (_: Throwable) { } }
                    return@requestWhenReady
                }
                val jobId = job.get("id")?.asLong ?: 0L
                setMsg(statusText(job))
                AndroidUtilities.runOnUIThread {
                    try {
                        neg().text = t("Cancel migration", "إلغاء النقل")
                        neg().setOnClickListener {
                            neg().isEnabled = false
                            PnClient.requestWhenReady("migrate.cancel", mapOf("job" to jobId)) { _ ->
                                AndroidUtilities.runOnUIThread { try { neg().isEnabled = true } catch (_: Throwable) { } }
                            }
                        }
                    } catch (_: Throwable) { }
                }
                if (polling) return@requestWhenReady
                polling = true
                Thread {
                    var active = true
                    while (polling && active) {
                        Thread.sleep(6000)
                        if (!polling) break
                        PnClient.requestWhenReady("migrate.status", mapOf("job" to jobId)) { sr ->
                            val j = if (PnClient.ok(sr)) sr.getAsJsonObject("job") else null
                            if (j != null) {
                                setMsg(statusText(j))
                                val st = j.get("status")?.asString ?: ""
                                if (st == "done" || st == "failed" || st == "cancelled") {
                                    active = false
                                    polling = false
                                    closeMode()
                                }
                            }
                        }
                    }
                }.start()
            }
        }
    }
}
