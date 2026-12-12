package desu.inugram.helpers.chat

import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import desu.inugram.InuConfig
import desu.inugram.helpers.LongPressDragMenuHelper
import org.telegram.messenger.MessageObject
import org.telegram.messenger.Utilities
import org.telegram.ui.ActionBar.ActionBarPopupWindow
import org.telegram.ui.Components.ItemOptions
import org.telegram.ui.Components.ReactionsContainerLayout
import kotlin.math.abs

object MessageMenuGestureHelper {
    const val TRIGGER_TAP = 0
    const val TRIGGER_LONG_PRESS = 1
    const val TRIGGER_BOTH = 2

    private val trigger: Int
        get() = if (InuConfig.IOS_MESSAGE_MENU.value) InuConfig.IOS_MESSAGE_MENU_TRIGGER.value else TRIGGER_TAP

    @JvmStatic
    fun opensOnLongPress(): Boolean = trigger == TRIGGER_LONG_PRESS || trigger == TRIGGER_BOTH

    @JvmStatic
    fun opensOnTap(message: MessageObject?): Boolean =
        trigger != TRIGGER_LONG_PRESS || message == null || message.isSendError

    val swipeToPick: Boolean
        get() = InuConfig.IOS_MESSAGE_MENU.value && InuConfig.IOS_MESSAGE_MENU_SWIPE.value

    class Hover {
        private var item: View? = null

        fun move(root: View?, rawX: Float, rawY: Float) {
            val hit = root?.let { find(it, rawX, rawY) }
            if (hit === item) return
            cancel()
            item = hit
            if (hit != null) LongPressDragMenuHelper.setHover(hit, true)
        }

        fun release(root: View?, rawX: Float, rawY: Float) {
            move(root, rawX, rawY)
            val target = item ?: return
            cancel()
            target.performClick()
        }

        fun cancel() {
            item?.let { LongPressDragMenuHelper.setHover(it, false) }
            item = null
        }

        private fun find(root: View, rawX: Float, rawY: Float): View? {
            val hit = ItemOptions.findItemAt(root, rawX.toInt(), rawY.toInt()) ?: return null
            if (!hit.hasOnClickListeners()) return null
            // entiny: reactions are picked by their own list, a hover there must not send one
            var view: Any? = hit
            while (view is View) {
                if (view is ReactionsContainerLayout) return null
                view = view.parent
            }
            return hit
        }
    }

    class Session {
        private val hover = Hover()
        private var armed = false
        private var childrenCancelled = false
        private var moved = false
        private var startX = Float.NaN
        private var startY = Float.NaN

        fun arm() {
            reset()
            armed = true
        }

        fun dispatch(
            host: View,
            event: MotionEvent,
            popup: ActionBarPopupWindow?,
            cancelChildren: Utilities.Callback<MotionEvent>,
        ): Boolean {
            if (!armed) return false
            val action = event.actionMasked
            if (action == MotionEvent.ACTION_DOWN) {
                reset()
                return false
            }
            if (!childrenCancelled) {
                childrenCancelled = true
                host.parent?.requestDisallowInterceptTouchEvent(true)
                val cancel = MotionEvent.obtain(event)
                cancel.action = MotionEvent.ACTION_CANCEL
                cancelChildren.run(cancel)
                cancel.recycle()
            }
            if (startX.isNaN()) {
                startX = event.rawX
                startY = event.rawY
            }
            if (!moved) {
                val slop = ViewConfiguration.get(host.context).scaledTouchSlop
                moved = abs(event.rawX - startX) > slop || abs(event.rawY - startY) > slop
            }
            val pick = moved && swipeToPick
            val root = popup?.takeIf { it.isShowing }?.contentView
            when (action) {
                MotionEvent.ACTION_MOVE -> if (pick) hover.move(root, event.rawX, event.rawY)
                MotionEvent.ACTION_UP -> {
                    if (pick) hover.release(root, event.rawX, event.rawY)
                    reset()
                }

                MotionEvent.ACTION_CANCEL -> reset()
            }
            return true
        }

        private fun reset() {
            hover.cancel()
            armed = false
            childrenCancelled = false
            moved = false
            startX = Float.NaN
            startY = Float.NaN
        }
    }
}
