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
import desu.inugram.InuConfig
import org.telegram.messenger.ApplicationLoader
import org.telegram.messenger.R
import org.telegram.ui.LaunchActivity

/**
 * Keeps the app process (and with it our own server socket) alive so an incoming call can ring while the app is in the background.
 * No Google push is involved. Limits: it does not survive a force stop, a reboot (until the app is opened once) or an aggressive vendor battery killer.
 */
class PnKeepAlive : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        try {
            val n = build(this)
            if (Build.VERSION.SDK_INT >= 34) startForeground(NOTIFICATION_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE) else startForeground(NOTIFICATION_ID, n)
        } catch (_: Throwable) { stopSelf(); return START_NOT_STICKY }
        return START_STICKY
    }

    companion object {
        const val NOTIFICATION_ID = 77052
        private const val CHANNEL_ID = "pn_keepalive"

        /** Start or stop according to the setting; safe to call often (from the foreground only). */
        @JvmStatic fun sync() {
            val ctx = ApplicationLoader.applicationContext
            try {
                val want = InuConfig.PN_KEEP_ALIVE.value && PnVirtualAccount.virtualSlot() >= 0
                if (want) {
                    val i = Intent(ctx, PnKeepAlive::class.java)
                    if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i) else ctx.startService(i)
                } else {
                    ctx.stopService(Intent(ctx, PnKeepAlive::class.java))
                }
            } catch (_: Throwable) {}
        }

        private fun build(ctx: Context): Notification {
            if (Build.VERSION.SDK_INT >= 26) {
                val m = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                if (m.getNotificationChannel(CHANNEL_ID) == null) {
                    m.createNotificationChannel(NotificationChannel(CHANNEL_ID, PnReels.t("Calls and connection", "المكالمات والاتصال"), NotificationManager.IMPORTANCE_MIN))
                }
            }
            val pi = PendingIntent.getActivity(ctx, 0, Intent(ctx, LaunchActivity::class.java), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            return NotificationCompat.Builder(ctx, CHANNEL_ID)
                .setSmallIcon(R.drawable.notification)
                .setContentTitle(PnReels.t("Connected for calls", "متصل لاستقبال المكالمات"))
                .setPriority(NotificationCompat.PRIORITY_MIN)
                .setOngoing(true)
                .setContentIntent(pi)
                .setCategory(NotificationCompat.CATEGORY_SERVICE)
                .build()
        }

        /** Opens the system page where the user can let the app ignore battery optimisation (needed on many phones for calls in the background). */
        @JvmStatic fun openBatterySettings(ctx: Context) {
            try { ctx.startActivity(Intent(android.provider.Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } catch (_: Throwable) {}
        }

        /** Android 14+: the full-screen call screen needs this permission; open its page if it is off. */
        @JvmStatic fun openFullScreenSettings(ctx: Context) {
            try {
                if (Build.VERSION.SDK_INT >= 34) {
                    val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                    if (!nm.canUseFullScreenIntent()) {
                        ctx.startActivity(Intent(android.provider.Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT, android.net.Uri.parse("package:" + ctx.packageName)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    }
                }
            } catch (_: Throwable) {}
        }
    }
}
