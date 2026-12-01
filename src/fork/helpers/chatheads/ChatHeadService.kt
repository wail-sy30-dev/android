package desu.inugram.helpers.chatheads

import android.app.ActivityOptions
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.PixelFormat
import android.os.Build
import android.os.IBinder
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import androidx.core.app.NotificationCompat
import org.telegram.messenger.AndroidUtilities
import org.telegram.messenger.AndroidUtilities.dp
import org.telegram.messenger.LocaleController
import org.telegram.messenger.R
import org.telegram.ui.LaunchActivity

class ChatHeadService : Service() {
    companion object {
        private const val NOTIFICATION_ID = 4101
        private const val CHANNEL_ID = "inu_chat_heads_service"

        var instance: ChatHeadService? = null
            private set
    }

    private val windowManager by lazy { getSystemService(Context.WINDOW_SERVICE) as WindowManager }
    private val heads = LinkedHashMap<String, ChatHeadView>()
    private var panelView: FloatingChatView? = null
    private var closeZone: CloseZoneView? = null
    private var closeZoneParams: WindowManager.LayoutParams? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
        moveToForeground()
        AndroidUtilities.runOnUIThread { applyState() }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        moveToForeground()
        AndroidUtilities.runOnUIThread { applyState() }
        return START_STICKY
    }

    override fun onDestroy() {
        instance = null
        for (view in heads.values) {
            removeViewQuietly(view)
        }
        heads.clear()
        collapsePanel()
        hideCloseZone()
        super.onDestroy()
    }

    fun shutdown() {
        instance = null
        collapsePanel()
        for (view in heads.values) {
            removeViewQuietly(view)
        }
        heads.clear()
        stopForeground(true)
        stopSelf()
    }

    private fun moveToForeground() {
        if (Build.VERSION.SDK_INT >= 26) {
            val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (manager.getNotificationChannel(CHANNEL_ID) == null) {
                manager.createNotificationChannel(
                    NotificationChannel(CHANNEL_ID, LocaleController.getString(R.string.InuChatHeads), NotificationManager.IMPORTANCE_MIN)
                )
            }
        }
        val notification: Notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.notification)
            .setContentTitle(LocaleController.getString(R.string.InuChatHeads))
            .setContentText(LocaleController.getString(R.string.InuChatHeadsServiceNotification))
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .setOngoing(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .build()
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    @Synchronized
    fun applyState() {
        if (!ChatHeadsHelper.canDrawOverlays()) return
        val specs = ChatHeadsHelper.lastHeads
        val keys = HashSet<String>()
        val metrics = resources.displayMetrics
        val headSize = dp(56f)
        var stackIndex = heads.size
        for (spec in specs) {
            keys.add(spec.key)
            val existing = heads[spec.key]
            if (existing != null) {
                existing.updateHead(spec)
                continue
            }
            val params = WindowManager.LayoutParams(
                headSize, headSize,
                overlayType(),
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
                PixelFormat.TRANSLUCENT,
            )
            params.gravity = Gravity.TOP or Gravity.LEFT
            params.x = metrics.widthPixels - headSize
            params.y = metrics.heightPixels / 3 + stackIndex * (headSize + dp(12f))
            stackIndex++
            val view = ChatHeadView(this, windowManager, params, spec)
            view.callback = object : ChatHeadView.Callback {
                override fun onTap(head: ChatHeadsHelper.HeadSpec) = expandPanel(head)
                override fun onDragStart() = showCloseZone()
                override fun onDrag(centerX: Float, centerY: Float) = updateCloseZone(centerX, centerY)
                override fun onDragEnd(centerX: Float, centerY: Float): Boolean {
                    val over = isOverCloseZone(centerX, centerY)
                    hideCloseZone()
                    return over
                }
                override fun onDismiss(head: ChatHeadsHelper.HeadSpec) = ChatHeadsHelper.dismissHead(head.account, head.dialogId)
            }
            try {
                windowManager.addView(view, params)
                heads[spec.key] = view
            } catch (e: Throwable) {
                // entiny: overlay revoked between check and add
            }
        }
        val stale = heads.keys.filter { it !in keys }
        for (key in stale) {
            heads.remove(key)?.let { removeViewQuietly(it) }
        }
        if (heads.isEmpty() && panelView == null) {
            shutdown()
        }
    }

    private fun overlayType(): Int =
        if (Build.VERSION.SDK_INT >= 26) WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        else @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_PHONE

    fun expandPanel(head: ChatHeadsHelper.HeadSpec) {
        collapsePanel()
        val metrics = resources.displayMetrics
        val width = Math.min(metrics.widthPixels - dp(24f), dp(400f))
        val height = (metrics.heightPixels * 0.7f).toInt()
        val left = (metrics.widthPixels - width) / 2
        val top = (metrics.heightPixels - height) / 3
        val intent = Intent(this, LaunchActivity::class.java).apply {
            action = "com.tmessages.openchat" + Math.random() + Int.MAX_VALUE
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            putExtra("userId", head.dialogId)
            putExtra("currentAccount", head.account)
        }
        val options = ActivityOptions.makeBasic()
        options.setLaunchBounds(Rect(left, top, left + width, top + height))
        try {
            // entiny: freeform windowing mode only takes effect on devices with freeform enabled
            ActivityOptions::class.java.getMethod("setLaunchWindowingMode", Int::class.javaPrimitiveType).invoke(options, 5)
        } catch (e: Throwable) {
        }
        try {
            startActivity(intent, options.toBundle())
        } catch (e: Throwable) {
            try {
                startActivity(intent)
            } catch (e2: Throwable) {
            }
        }
        ChatHeadsHelper.dismissHead(head.account, head.dialogId)
    }

    fun collapsePanel() {
        panelView?.let { removeViewQuietly(it) }
        panelView = null
    }

    private fun showCloseZone() {
        if (closeZone != null) return
        val zone = CloseZoneView(this)
        val params = WindowManager.LayoutParams(
            dp(72f), dp(72f),
            overlayType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
            PixelFormat.TRANSLUCENT,
        )
        params.gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
        params.y = dp(48f)
        try {
            windowManager.addView(zone, params)
            closeZone = zone
            closeZoneParams = params
        } catch (e: Throwable) {
            // entiny: overlay revoked between check and add
        }
    }

    private fun updateCloseZone(centerX: Float, centerY: Float) {
        closeZone?.hot = isOverCloseZone(centerX, centerY)
    }

    private fun hideCloseZone() {
        closeZone?.let { removeViewQuietly(it) }
        closeZone = null
        closeZoneParams = null
    }

    private fun isOverCloseZone(centerX: Float, centerY: Float): Boolean {
        val metrics = resources.displayMetrics
        val zoneX = metrics.widthPixels / 2f
        val zoneY = metrics.heightPixels - dp(48f) - dp(36f)
        val dx = centerX - zoneX
        val dy = centerY - zoneY
        val radius = dp(64f).toFloat()
        return dx * dx + dy * dy < radius * radius
    }

    private fun removeViewQuietly(view: View) {
        try {
            windowManager.removeView(view)
        } catch (e: Throwable) {
            // entiny: view already detached
        }
    }

    private class CloseZoneView(context: Context) : View(context) {
        var hot = false
            set(value) {
                field = value
                invalidate()
            }

        private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
        private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            strokeWidth = dp(2.5f).toFloat()
            strokeCap = Paint.Cap.ROUND
        }

        override fun onDraw(canvas: Canvas) {
            val cx = width / 2f
            val cy = height / 2f
            val r = (if (hot) 0.46f else 0.40f) * width
            fill.color = if (hot) 0xFFE53935.toInt() else 0xCC222222.toInt()
            canvas.drawCircle(cx, cy, r, fill)
            val arm = r * 0.32f
            canvas.drawLine(cx - arm, cy - arm, cx + arm, cy + arm, stroke)
            canvas.drawLine(cx - arm, cy + arm, cx + arm, cy - arm, stroke)
        }
    }
}
