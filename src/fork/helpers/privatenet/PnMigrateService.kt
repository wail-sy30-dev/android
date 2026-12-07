package desu.inugram.helpers.privatenet

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import org.telegram.messenger.ApplicationLoader
import org.telegram.messenger.R
import org.telegram.ui.LaunchActivity

/**
 * full54: keeps a migration alive and shows its progress. The in-app transfer (path 1) starts this service so
 * Android does not kill the app mid-copy; both paths update the same notification with the current step.
 */
class PnMigrateService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val text = intent?.getStringExtra(EXTRA_TEXT)?.takeIf { it.isNotEmpty() } ?: defaultText()
        lastText = text
        val n = build(this, text)
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTIFICATION_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIFICATION_ID, n)
        }
        return START_STICKY
    }

    override fun onDestroy() {
        active = false
        super.onDestroy()
    }

    companion object {
        const val NOTIFICATION_ID = 77051
        private const val CHANNEL_ID = "pn_migrate"
        private const val EXTRA_TEXT = "text"
        @Volatile var active = false
            private set
        private var lastText = ""

        fun defaultText(): String = PnReels.t("Copying posts in the background", "نقل المنشورات في الخلفية")

        /** Starts (or restarts) the foreground service. Safe to call again with newer text. */
        fun start(text: String) {
            val ctx = ApplicationLoader.applicationContext
            try {
                val i = Intent(ctx, PnMigrateService::class.java).putExtra(EXTRA_TEXT, text)
                if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i) else ctx.startService(i)
                active = true
            } catch (_: Throwable) { }
        }

        /** Updates the progress line; starts the service if it is not up yet. */
        fun update(text: String) {
            if (text == lastText) return
            lastText = text
            if (!active) { start(text); return }
            val ctx = ApplicationLoader.applicationContext
            try {
                (ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).notify(NOTIFICATION_ID, build(ctx, text))
            } catch (_: Throwable) { }
        }

        fun stop() {
            active = false
            lastText = ""
            val ctx = ApplicationLoader.applicationContext
            try { ctx.stopService(Intent(ctx, PnMigrateService::class.java)) } catch (_: Throwable) { }
            try { (ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).cancel(NOTIFICATION_ID) } catch (_: Throwable) { }
        }

        private fun build(ctx: Context, text: String): Notification {
            if (Build.VERSION.SDK_INT >= 26) {
                val manager = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                if (manager.getNotificationChannel(CHANNEL_ID) == null) {
                    manager.createNotificationChannel(NotificationChannel(CHANNEL_ID, PnReels.t("Migration", "النقل"), NotificationManager.IMPORTANCE_LOW))
                }
            }
            val pi = PendingIntent.getActivity(ctx, 0, Intent(ctx, LaunchActivity::class.java), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            return NotificationCompat.Builder(ctx, CHANNEL_ID)
                .setSmallIcon(R.drawable.notification)
                .setContentTitle(PnReels.t("Migrate from Telegram", "نقل من تلغرام"))
                .setContentText(text)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .setOngoing(true)
                .setContentIntent(pi)
                .setCategory(NotificationCompat.CATEGORY_SERVICE)
                .build()
        }
    }
}
