package desu.inugram.helpers.profile

import android.graphics.Canvas
import android.graphics.Paint
import android.os.SystemClock
import android.view.View
import desu.inugram.InuConfig
import org.telegram.messenger.AndroidUtilities
import org.telegram.messenger.MediaController
import java.lang.ref.WeakReference
import kotlin.math.max

object IosProfileMusic {
    private const val BARS = 3
    private val target = FloatArray(BARS)
    private val shown = FloatArray(BARS)
    private var targetLevel = 0f
    private var shownLevel = 0f
    @Volatile
    private var lastDraw = 0L
    private val views = ArrayList<WeakReference<View>>()
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }

    @JvmStatic
    fun needsVisualizer(): Boolean =
        InuConfig.IOS_PROFILE_MUSIC_REACT.value && SystemClock.elapsedRealtime() - lastDraw < 2000

    @JvmStatic
    fun onVisualizer(playing: Boolean, values: FloatArray?) {
        if (!InuConfig.IOS_PROFILE_MUSIC_REACT.value) return
        if (!playing || values == null || values.size < 7) {
            target.fill(0f)
            targetLevel = 0f
        } else {
            target[0] = max(values[0], values[1])
            target[1] = max(values[2], values[3])
            target[2] = max(values[4], values[5])
            targetLevel = values[6].coerceIn(0f, 1f)
        }
        invalidateViews()
    }

    private fun isPlaying(documentId: Long): Boolean {
        if (documentId == 0L) return false
        val mc = MediaController.getInstance()
        val playing = mc.playingMessageObject ?: return false
        return !mc.isMessagePaused && playing.document?.id == documentId
    }

    private fun track(view: View) {
        lastDraw = SystemClock.elapsedRealtime()
        views.removeAll { it.get() == null }
        if (views.none { it.get() === view }) views.add(WeakReference(view))
    }

    private fun invalidateViews() {
        for (ref in views) ref.get()?.invalidate()
    }

    private fun step(): Boolean {
        var moving = false
        for (i in 0 until BARS) {
            shown[i] += (target[i] - shown[i]) * 0.35f
            if (kotlin.math.abs(target[i] - shown[i]) > 0.01f) moving = true
        }
        shownLevel += (targetLevel - shownLevel) * 0.3f
        if (kotlin.math.abs(targetLevel - shownLevel) > 0.005f) moving = true
        return moving
    }

    @JvmStatic
    fun drawEqualizer(canvas: Canvas, view: View, documentId: Long, size: Int, cy: Float, color: Int, alpha: Float): Boolean {
        if (!InuConfig.IOS_PROFILE_MUSIC_REACT.value) return false
        track(view)
        if (!isPlaying(documentId)) return false
        if (step()) view.invalidate()
        val barWidth = AndroidUtilities.dpf2(2f)
        val gap = (size - barWidth * BARS) / (BARS - 1)
        paint.strokeWidth = barWidth
        paint.color = color
        paint.alpha = (0xFF * alpha).toInt()
        for (i in 0 until BARS) {
            val h = size * (0.28f + 0.72f * shown[i].coerceIn(0f, 1f))
            val x = barWidth / 2f + i * (barWidth + gap)
            val half = max(0f, h / 2f - barWidth / 2f)
            canvas.drawLine(x, cy - half, x, cy + half, paint)
        }
        return true
    }

    @JvmStatic
    fun avatarPulse(view: View, documentId: Long, collapsed: Boolean): Float {
        if (documentId == 0L || !InuConfig.IOS_PROFILE_MUSIC_REACT.value || !InuConfig.IOS_PROFILE_AVATAR_PULSE.value) return 1f
        track(view)
        if (!collapsed || !isPlaying(documentId)) return 1f
        if (step()) view.invalidate()
        return 1f + 0.07f * shownLevel
    }
}
