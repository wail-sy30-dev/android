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
        val headSize = dp(desu.inugram.InuConfig.CHAT_HEADS_BUBBLE_SIZE.value.toFloat())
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
            params.x = if (desu.inugram.InuConfig.CHAT_HEADS_START_SIDE.value == 1) 0 else metrics.widthPixels - headSize
            params.y = (metrics.heightPixels * desu.inugram.InuConfig.CHAT_HEADS_START_HEIGHT.value / 100f).toInt() + stackIndex * (headSize + dp(12f))
            stackIndex++
            val view = ChatHeadView(this, windowManager, params, spec)
            view.callback = object : ChatHeadView.Callback {
                override fun onTap(head: ChatHeadsHelper.HeadSpec) = expandPanel(head)
                override fun onDragStart() { if (desu.inugram.InuConfig.CHAT_HEADS_CLOSE_ZONE.value) showCloseZone() }
                override fun onDrag(centerX: Float, centerY: Float): FloatArray? = updateCloseZone(centerX, centerY)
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
        if (desu.inugram.InuConfig.CHAT_HEADS_TAP_MODE.value == 0) {
            showPanel(head)
        } else {
            openRealChat(head)
        }
    }

    private fun showPanel(head: ChatHeadsHelper.HeadSpec) {
        val panel = FloatingChatView(this, head)
        panel.onClose = { collapsePanel(); applyState() }
        val metrics = resources.displayMetrics
        val width = (metrics.widthPixels * desu.inugram.InuConfig.CHAT_HEADS_WINDOW_WIDTH.value / 100f).toInt()
        val height = (metrics.heightPixels * desu.inugram.InuConfig.CHAT_HEADS_WINDOW_HEIGHT.value / 100f).toInt()
        val params = WindowManager.LayoutParams(
            width, height,
            overlayType(),
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH,
            PixelFormat.TRANSLUCENT,
        )
        when (desu.inugram.InuConfig.CHAT_HEADS_PANEL_POSITION.value) {
            1 -> params.gravity = Gravity.CENTER
            2 -> {
                params.gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
                params.y = (metrics.heightPixels * 0.04f).toInt()
            }
            else -> {
                params.gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
                params.y = (metrics.heightPixels * 0.06f).toInt()
            }
        }
        if (desu.inugram.InuConfig.CHAT_HEADS_DIM.value) {
            params.flags = params.flags or WindowManager.LayoutParams.FLAG_DIM_BEHIND
            params.dimAmount = 0.45f
        }
        params.softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
        try {
            windowManager.addView(panel, params)
            panelView = panel
            ChatHeadsHelper.dismissHead(head.account, head.dialogId)
        } catch (e: Throwable) {
            openRealChat(head)
        }
    }

    private fun openRealChat(head: ChatHeadsHelper.HeadSpec) {
        val metrics = resources.displayMetrics
        val width = (metrics.widthPixels * desu.inugram.InuConfig.CHAT_HEADS_WINDOW_WIDTH.value / 100f).toInt()
        val height = (metrics.heightPixels * desu.inugram.InuConfig.CHAT_HEADS_WINDOW_HEIGHT.value / 100f).toInt()
        val left = (metrics.widthPixels - width) / 2
        val top = (metrics.heightPixels - height) / 3
        val intent = Intent(this, LaunchActivity::class.java).apply {
            action = "com.tmessages.openchat" + Math.random() + Int.MAX_VALUE
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_LAUNCH_ADJACENT)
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
            dp(desu.inugram.InuConfig.CHAT_HEADS_CLOSE_ZONE_SIZE.value.toFloat()), dp(desu.inugram.InuConfig.CHAT_HEADS_CLOSE_ZONE_SIZE.value.toFloat()),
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

    private fun updateCloseZone(centerX: Float, centerY: Float): FloatArray? {
        val zone = closeZone ?: return null
        val hot = isOverCloseZone(centerX, centerY)
        if (hot != zone.hot && hot && desu.inugram.InuConfig.CHAT_HEADS_HAPTIC.value) zone.performHapticFeedback(android.view.HapticFeedbackConstants.CLOCK_TICK)
        zone.hot = hot
        if (!hot) return null
        val metrics = resources.displayMetrics
        return floatArrayOf(metrics.widthPixels / 2f, metrics.heightPixels - dp(48f) - dp(desu.inugram.InuConfig.CHAT_HEADS_CLOSE_ZONE_SIZE.value / 2f).toFloat())
    }

    private fun hideCloseZone() {
        closeZone?.let { removeViewQuietly(it) }
        closeZone = null
        closeZoneParams = null
    }

    private fun isOverCloseZone(centerX: Float, centerY: Float): Boolean {
        if (closeZone == null) return false
        val metrics = resources.displayMetrics
        val zoneX = metrics.widthPixels / 2f
        val zoneY = metrics.heightPixels - dp(48f) - dp(desu.inugram.InuConfig.CHAT_HEADS_CLOSE_ZONE_SIZE.value / 2f)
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
