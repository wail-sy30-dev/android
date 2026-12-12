package desu.inugram.helpers.profile

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.ViewConfiguration
import android.view.animation.AnimationUtils
import desu.inugram.InuConfig
import org.telegram.messenger.AndroidUtilities
import org.telegram.messenger.LiteMode
import org.telegram.ui.ActionBar.Theme
import org.telegram.ui.Stars.ProfileGiftsView
import java.util.WeakHashMap
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin
import kotlin.math.sqrt

object IosGiftBubbles {
    private const val STIFFNESS = 90f
    private val DAMPING = 2f * 0.28f * sqrt(STIFFNESS)
    private const val MAX_SPEED = 4000f

    private class Body(val phase: Float) {
        var ox = 0f
        var oy = 0f
        var vx = 0f
        var vy = 0f
        var lastStep = 0L
    }

    private class State {
        val bodies = HashMap<Long, Body>()
        var dragGift: ProfileGiftsView.Gift? = null
        var dragging = false
        var downX = 0f
        var downY = 0f
        var lastX = 0f
        var lastY = 0f
        var tracker: VelocityTracker? = null
        var moving = false
        var visible = false
    }

    private val states = WeakHashMap<ProfileGiftsView, State>()
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rim = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val glare = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val arc = RectF()

    @JvmStatic
    fun enabled(): Boolean = InuConfig.IOS_PROFILE_GIFT_BUBBLES.value

    private fun state(view: ProfileGiftsView): State = states.getOrPut(view) { State() }

    @JvmStatic
    fun move(view: ProfileGiftsView, giftId: Long, gx: Float, gy: Float, collapse: Float, alpha: Float, out: FloatArray) {
        val st = state(view)
        if (alpha > 0f) st.visible = true
        val body = st.bodies.getOrPut(giftId) { Body(((giftId % 997 + 997) % 997) / 997f * 6.2832f) }
        val now = AnimationUtils.currentAnimationTimeMillis()
        val dragged = st.dragging && st.dragGift?.id == giftId
        if (body.lastStep != now) {
            val dt = if (body.lastStep == 0L) 0f else ((now - body.lastStep) / 1000f).coerceIn(0f, 0.05f)
            body.lastStep = now
            if (!dragged && dt > 0f) {
                body.vx += (-STIFFNESS * body.ox - DAMPING * body.vx) * dt
                body.vy += (-STIFFNESS * body.oy - DAMPING * body.vy) * dt
                body.ox += body.vx * dt
                body.oy += body.vy * dt
            }
        }
        var x = gx + body.ox
        var y = gy + body.oy
        if (floating()) {
            val t = now / 1000f
            x += sin(t * 0.9f + body.phase) * AndroidUtilities.dpf2(3f) * collapse
            y += cos(t * 0.7f + body.phase * 1.3f) * AndroidUtilities.dpf2(4f) * collapse
        }
        val r = AndroidUtilities.dpf2(22f)
        if (!dragged && view.width > 0) {
            if (x < r || x > view.width - r) {
                val cx = x.coerceIn(r, view.width - r)
                body.ox += cx - x
                body.vx = -body.vx * 0.6f
                x = cx
            }
            if (y < r) {
                body.oy += r - y
                body.vy = -body.vy * 0.6f
                y = r
            }
        }
        if (dragged || kotlin.math.abs(body.ox) > 0.5f || kotlin.math.abs(body.oy) > 0.5f || kotlin.math.abs(body.vx) > 1f || kotlin.math.abs(body.vy) > 1f) {
            st.moving = true
        }
        out[0] = x
        out[1] = y
    }

    @JvmStatic
    fun afterDraw(view: ProfileGiftsView) {
        val st = states[view] ?: return
        if (st.visible && (st.moving || floating())) view.postInvalidateOnAnimation()
        st.moving = false
        st.visible = false
    }

    private fun floating(): Boolean = LiteMode.isEnabled(LiteMode.FLAG_PARTICLES)

    @JvmStatic
    fun drawBubble(canvas: Canvas, size: Float, color: Int, alpha: Float) {
        val radius = size / 2f * 0.92f
        fill.color = Theme.multAlpha(color, 0.32f * alpha)
        canvas.drawCircle(0f, 0f, radius, fill)
        rim.strokeWidth = AndroidUtilities.dpf2(1.2f)
        rim.color = Theme.multAlpha(Color.WHITE, 0.45f * alpha)
        canvas.drawCircle(0f, 0f, radius, rim)
        glare.strokeWidth = AndroidUtilities.dpf2(2f)
        glare.color = Theme.multAlpha(Color.WHITE, 0.5f * alpha)
        val inset = radius * 0.62f
        arc.set(-inset, -inset, inset, inset)
        canvas.drawArc(arc, 200f, 50f, false, glare)
    }

    @JvmStatic
    fun onTouch(view: ProfileGiftsView, event: MotionEvent): Boolean {
        val st = state(view)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val hit = view.getGiftUnder(event.x, event.y) ?: return false
                st.dragGift = hit
                st.dragging = false
                st.downX = event.x
                st.downY = event.y
                st.lastX = event.x
                st.lastY = event.y
                st.tracker?.recycle()
                st.tracker = VelocityTracker.obtain().also { it.addMovement(event) }
                hit.bounce.setPressed(true)
                view.parent?.requestDisallowInterceptTouchEvent(true)
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                val gift = st.dragGift ?: return false
                st.tracker?.addMovement(event)
                if (!st.dragging && hypot(event.x - st.downX, event.y - st.downY) > ViewConfiguration.get(view.context).scaledTouchSlop) {
                    st.dragging = true
                    gift.bounce.setPressed(false)
                    view.parent?.requestDisallowInterceptTouchEvent(true)
                }
                if (st.dragging) {
                    val body = st.bodies[gift.id]
                    if (body != null) {
                        body.ox += event.x - st.lastX
                        body.oy += event.y - st.lastY
                        body.vx = 0f
                        body.vy = 0f
                    }
                    view.invalidate()
                }
                st.lastX = event.x
                st.lastY = event.y
                return true
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                val gift = st.dragGift ?: return false
                gift.bounce.setPressed(false)
                if (event.actionMasked == MotionEvent.ACTION_UP) {
                    if (!st.dragging) {
                        view.onGiftClick(gift)
                    } else {
                        val tracker = st.tracker
                        val body = st.bodies[gift.id]
                        if (tracker != null && body != null) {
                            tracker.computeCurrentVelocity(1000)
                            body.vx = tracker.xVelocity.coerceIn(-MAX_SPEED, MAX_SPEED) * 0.6f
                            body.vy = tracker.yVelocity.coerceIn(-MAX_SPEED, MAX_SPEED) * 0.6f
                        }
                    }
                }
                st.tracker?.recycle()
                st.tracker = null
                st.dragGift = null
                st.dragging = false
                view.invalidate()
                return true
            }
        }
        return st.dragGift != null
    }
}
