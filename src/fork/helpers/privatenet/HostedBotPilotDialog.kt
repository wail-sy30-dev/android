package desu.inugram.helpers.privatenet

import android.app.Activity
import android.app.AlertDialog
import android.content.pm.ApplicationInfo
import android.text.InputFilter
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import java.util.Locale
import java.util.UUID

/** Local debug entry only, for a separate package on a disposable device. */
object HostedBotPilotDialog {
    fun show(activity: Activity, bot: Long) {
        if ((activity.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) == 0 ||
            !activity.packageName.endsWith(".botpilot") || PnClient.serverUrl != "ws://127.0.0.1:8787/") return
        val s = PnCtx.cur
        val user = s.me?.id ?: return
        val transport = object : HostedBotPilotTransport {
            override val slot get() = s.slot
            override fun active() = s.slot >= 0 && s.isReady && s.me?.id == user && PnCtx.cur === s && PnClient.serverUrl == "ws://127.0.0.1:8787/"
            override fun send(type: String, params: Map<String, Any?>, cb: (com.google.gson.JsonObject) -> Unit) = s.request(type, params, cb)
        }
        render(activity, HostedBotPilotController(transport, user, bot))
    }
    @JvmStatic fun showSynthetic(activity: Activity) {
        if ((activity.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) == 0 || activity.packageName != "ua.entaytion.entinygram.botpilot") return
        if (activity.checkPermission(android.Manifest.permission.INTERNET, android.os.Process.myPid(), android.os.Process.myUid()) == android.content.pm.PackageManager.PERMISSION_GRANTED) return
        render(activity, HostedBotPilotController(HostedBotSyntheticPeer(), 7001, 9))
    }
    private fun render(activity: Activity, c: HostedBotPilotController) {
        val ar = Locale.getDefault().language == "ar"
        fun t(en: String, arabic: String) = if (ar) arabic else en
        val root = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL; setPadding(24, 12, 24, 12) }
        fun button(label: String, fn: () -> Unit) = Button(activity).apply { text = label; setOnClickListener { fn() }; root.addView(this) }
        val notice = TextView(activity).also { root.addView(it) }
        val input = EditText(activity).apply { filters = arrayOf(InputFilter.LengthFilter(500)); isEnabled = false }
        val reply = TextView(activity).also { root.addView(it) }
        root.addView(input)
        var start: Button? = null
        var send: Button? = null
        var phase = HostedBotConsent.Phase.CHECKING
        var secretDialog: AlertDialog? = null
        fun refresh() {
            input.isEnabled = false
            start?.isEnabled = false
            send?.isEnabled = false
            c.refresh(ar) { p, disclosure ->
                phase = p
                notice.text = disclosure ?: t("Unavailable or Stop unconfirmed. Try Stop again.", "الميزة غير متاحة أو لم يتأكد الإيقاف. جرّب الإيقاف مجددًا.")
                val ready = p == HostedBotConsent.Phase.READY
                start?.isEnabled = p == HostedBotConsent.Phase.OFFER && !disclosure.isNullOrBlank()
                input.isEnabled = ready; send?.isEnabled = ready
                if (ready) c.inbox { r ->
                    val rows = r.getAsJsonArray("replies")
                    reply.text = rows?.mapNotNull { it.asJsonObject.get("text")?.asString }?.joinToString("\n").orEmpty()
                }
            }
        }
        start = button(t("Start", "ابدأ")) { if (phase == HostedBotConsent.Phase.OFFER) { start?.isEnabled = false; c.start { refresh() } } }
        button(t("Stop", "إيقاف")) {
            start?.isEnabled = false; send?.isEnabled = false; input.isEnabled = false; reply.text = ""
            c.stop { stopped ->
                if (stopped) refresh() else notice.text = t("Stop not confirmed. Tap Stop to retry.", "لم يتأكد الإيقاف. اضغط إيقاف للمحاولة مجددًا.")
            }
        }
        send = button(t("Send", "إرسال")) {
            val draft = input.text.toString()
            if (draft.isNotBlank()) c.send(draft, UUID.randomUUID().toString()) { ok -> if (ok) input.text.clear(); refresh() }
        }
        button(t("Refresh replies", "تحديث الردود")) { refresh() }
        button(t("Rotate test token", "تجديد التوكن التجريبي")) {
            AlertDialog.Builder(activity).setMessage(t("Replace the test token? Users must tap Start again.", "تستبدل التوكن التجريبي؟ لازم المستخدمين يضغطوا ابدأ من جديد."))
                .setNegativeButton(android.R.string.cancel, null).setPositiveButton(android.R.string.ok) { _, _ ->
                    c.ownerRotate { ok ->
                        if (ok) c.takeIssuedFixtureToken()?.let { token ->
                            val secret = AlertDialog.Builder(activity).setTitle(t("Test token, shown once", "توكن تجريبي، يظهر مرة واحدة"))
                                .setMessage(token).setPositiveButton(android.R.string.ok, null).create()
                            secret.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
                            secretDialog?.dismiss()
                            secretDialog = secret
                            secret.show()
                        }
                        refresh()
                    }
                }.show()
        }
        button(t("Revoke test token", "إلغاء التوكن التجريبي")) {
            AlertDialog.Builder(activity).setMessage(t("Revoke this bot's test token?", "تلغي توكن هالبوت التجريبي؟"))
                .setNegativeButton(android.R.string.cancel, null).setPositiveButton(android.R.string.ok) { _, _ -> c.ownerRevoke { refresh() } }.show()
        }
        val scroll = android.widget.ScrollView(activity).apply { addView(root) }
        val dialog = AlertDialog.Builder(activity).setTitle(t("Hosted bot pilot", "تجربة البوت الخارجي"))
            .setView(scroll).setNegativeButton(android.R.string.cancel, null).create()
        dialog.setOnDismissListener { secretDialog?.dismiss(); secretDialog = null; c.close() }
        dialog.show()
        refresh()
    }
}
