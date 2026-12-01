package desu.inugram.helpers.chatheads

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Choreographer
import android.view.Gravity
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.ViewConfiguration
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.TextView
import kotlin.math.abs
import kotlin.math.sqrt
import org.telegram.messenger.AndroidUtilities.dp
import org.telegram.messenger.ImageLocation
import org.telegram.messenger.MessagesController
import org.telegram.ui.Components.AvatarDrawable
import org.telegram.ui.Components.BackupImageView

@SuppressLint("ViewConstructor")
class ChatHeadView(
    context: Context,
    private val windowManager: WindowManager,
    private val params: WindowManager.LayoutParams,
    private var head: ChatHeadsHelper.HeadSpec,
) : FrameLayout(context) {

    interface Callback {
        fun onTap(head: ChatHeadsHelper.HeadSpec)
        fun onDragStart()
        fun onDrag(centerX: Float, centerY: Float)
        fun onDragEnd(centerX: Float, centerY: Float): Boolean
        fun onDismiss(head: ChatHeadsHelper.HeadSpec)
    }

    var callback: Callback? = null

    private val avatarView = BackupImageView(context)
    private val badgeView = TextView(context)

    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private val minFlingVelocity = ViewConfiguration.get(context).scaledMinimumFlingVelocity

    private var downRawX = 0f
    private var downRawY = 0f
    private var startX = 0
    private var startY = 0
    private var dragging = false
    private var tracker: VelocityTracker? = null

    private var springX: SpringAnimator? = null
    private var springY: SpringAnimator? = null
    private var fx = 0f
    private var fy = 0f

    init {
        fx = params.x.toFloat()
        fy = params.y.toFloat()
        avatarView.setRoundRadius(dp(28f))
        addView(avatarView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        badgeView.setTextColor(Color.WHITE)
        badgeView.textSize = 11f
        badgeView.gravity = Gravity.CENTER
        badgeView.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(0xFFE53935.toInt())
            setStroke(dp(1.5f), Color.WHITE)
        }
        addView(badgeView, LayoutParams(dp(22f), dp(22f)).apply {
            gravity = Gravity.TOP or Gravity.END
        })
        updateHead(head)
    }

    fun updateHead(spec: ChatHeadsHelper.HeadSpec) {
        head = spec
        val user = MessagesController.getInstance(spec.account).getUser(spec.dialogId)
        if (user != null) {
            val placeholder = AvatarDrawable().apply { setInfo(spec.account, user) }
            avatarView.setImage(ImageLocation.getForUser(user, ImageLocation.TYPE_SMALL), "50_50", placeholder)
        } else {
            avatarView.setImage(null, null, AvatarDrawable().apply { setInfo(spec.dialogId, null, null) })
        }
        val unread = spec.messages.size
        badgeView.visibility = if (unread > 0) VISIBLE else GONE
        badgeView.text = if (unread > 9) "9+" else unread.toString()
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                cancelSprings()
                downRawX = event.rawX
                downRawY = event.rawY
                startX = params.x
                startY = params.y
                dragging = false
                tracker = VelocityTracker.obtain().apply { addMovement(event) }
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                tracker?.addMovement(event)
                val dx = event.rawX - downRawX
                val dy = event.rawY - downRawY
                if (!dragging && abs(dx) + abs(dy) > touchSlop) {
                    dragging = true
                    callback?.onDragStart()
                }
                if (dragging) {
                    fx = (startX + dx).coerceIn(0f, maxX().toFloat())
                    fy = (startY + dy).coerceIn(0f, maxY().toFloat())
                    applyPosition()
                    callback?.onDrag(centerX(), centerY())
                }
                return true
            }
            MotionEvent.ACTION_UP -> {
                tracker?.addMovement(event)
                if (!dragging) {
                    recycleTracker()
                    callback?.onTap(head)
                    return true
                }
                val overCloseZone = callback?.onDragEnd(centerX(), centerY())
                if (overCloseZone) {
                    recycleTracker()
                    callback?.onDismiss(head)
                    return true
                }
                tracker?.computeCurrentVelocity(1000)
                val vx = tracker?.xVelocity ?: 0f
                val vy = tracker?.yVelocity ?: 0f
                recycleTracker()
                settleWithFling(vx, vy)
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                recycleTracker()
                callback?.onDragEnd(centerX(), centerY())
                settleWithFling(0f, 0f)
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    private fun settleWithFling(vx: Float, vy: Float) {
        val targetX = if (centerX() + vx * 0.15f < resources.displayMetrics.widthPixels / 2f) 0f else maxX().toFloat()
        springTo(targetX, flingTarget(fy, vy, maxY()), if (abs(vx) > minFlingVelocity) vx else 0f, if (abs(vy) > minFlingVelocity) vy else 0f)
    }

    private fun flingTarget(value: Float, velocity: Float, max: Int): Float =
        (value + velocity * 0.18f).coerceIn(0f, max.toFloat())

    private fun springTo(targetX: Float, targetY: Float, vx: Float, vy: Float) {
        springX = SpringAnimator(fx, targetX, vx,
            onUpdate = { fx = it; applyPosition() },
            onEnd = { fx = targetX; applyPosition() })
        springY = SpringAnimator(fy, targetY, vy,
            onUpdate = { fy = it; applyPosition() },
            onEnd = { fy = targetY; applyPosition() })
        springX?.start()
        springY?.start()
    }

    private fun cancelSprings() {
        springX?.cancel()
        springY?.cancel()
        springX = null
        springY = null
    }

    private fun applyPosition() {
        params.x = fx.toInt()
        params.y = fy.toInt()
        try {
            if (isAttachedToWindow) windowManager.updateViewLayout(this, params)
        } catch (e: Throwable) {
            // entiny: view detached mid-animation
        }
    }

    private fun centerX() = fx + width / 2f
    private fun centerY() = fy + height / 2f
    private fun maxX() = resources.displayMetrics.widthPixels - width
    private fun maxY() = resources.displayMetrics.heightPixels - height

    private fun recycleTracker() {
        tracker?.recycle()
        tracker = null
    }

    override fun onDetachedFromWindow() {
        cancelSprings()
        recycleTracker()
        super.onDetachedFromWindow()
    }

    private class SpringAnimator(
        start: Float,
        private val target: Float,
        initialVelocity: Float,
        private val onUpdate: (Float) -> Unit,
        private val onEnd: () -> Unit,
    ) {
        private val stiffness = 650f
        private val damping = 2f * 0.72f * sqrt(stiffness)
        private var value = start
        private var velocity = initialVelocity
        private var running = false

        private val frameCallback = object : Choreographer.FrameCallback {
            private var lastTime = -1L

            override fun doFrame(frameTimeNanos: Long) {
                if (!running) return
                if (lastTime < 0) {
                    lastTime = frameTimeNanos
                    Choreographer.getInstance().postFrameCallback(this)
                    return
                }
                val dt = ((frameTimeNanos - lastTime) / 1_000_000_000f).coerceAtMost(0.05f)
                lastTime = frameTimeNanos
                val acceleration = -stiffness * (value - target) - damping * velocity
                velocity += acceleration * dt
                value += velocity * dt
                onUpdate(value)
                if (abs(value - target) < 0.5f && abs(velocity) < 8f) {
                    running = false
                    onEnd()
                    return
                }
                Choreographer.getInstance().postFrameCallback(this)
            }
        }

        fun start() {
            running = true
            Choreographer.getInstance().postFrameCallback(frameCallback)
        }

        fun cancel() {
            running = false
            Choreographer.getInstance().removeFrameCallback(frameCallback)
        }
    }
}
