package desu.inugram.helpers.profile

import android.graphics.Bitmap
import android.graphics.Color
import android.util.LruCache
import androidx.core.graphics.ColorUtils
import desu.inugram.InuConfig
import org.telegram.messenger.AndroidUtilities
import org.telegram.messenger.FileLog
import org.telegram.messenger.ImageReceiver
import org.telegram.messenger.LocaleController
import org.telegram.messenger.MessagesController
import org.telegram.tgnet.TLRPC
import org.telegram.ui.Components.AvatarDrawable
import org.telegram.ui.Components.VectorAvatarThumbDrawable
import java.util.Locale
import java.util.WeakHashMap

object IosProfileHelper {
    const val PALETTE_AUTO = 0
    const val PALETTE_VIVID = 1
    const val PALETTE_DARK = 2
    const val PALETTE_MUTED = 3

    private val peerColors = LruCache<Int, MessagesController.PeerColor>(32)
    private val bitmapColors = WeakHashMap<Bitmap, Int>()

    @JvmStatic
    fun avatarPeerColor(receiver: ImageReceiver?, avatarDrawable: AvatarDrawable?): MessagesController.PeerColor? {
        if (!InuConfig.IOS_PROFILE_AVATAR_BACKDROP.value) return null
        var base = receiver?.let { avatarColor(it) } ?: 0
        if (base == 0 && avatarDrawable != null) {
            base = ColorUtils.blendARGB(avatarDrawable.color, avatarDrawable.color2, 0.5f)
        }
        if (base == 0) return null
        val palette = InuConfig.IOS_PROFILE_PALETTE.value.coerceIn(PALETTE_AUTO, PALETTE_MUTED)
        val key = (quantize(base) shl 2) or palette
        return peerColors.get(key) ?: build(base, palette).also { peerColors.put(key, it) }
    }

    @JvmStatic
    fun chatAvatarPeerColor(receiver: ImageReceiver?, account: Int, chat: TLRPC.Chat?): MessagesController.PeerColor? {
        if (!InuConfig.IOS_PROFILE_AVATAR_BACKDROP.value) return null
        val hasBitmapColor = receiver?.let { avatarColor(it) != 0 } ?: false
        val seed = if (hasBitmapColor || chat == null) null else AvatarDrawable().apply { setInfo(account, chat) }
        return avatarPeerColor(receiver, seed)
    }

    @JvmStatic
    fun useRoundActions(): Boolean =
        InuConfig.IOS_PROFILE_ROUND_ACTIONS.value && !InuConfig.MATERIAL_PROFILE_ACTIONS.value

    @JvmStatic
    fun actionLabel(text: CharSequence?): CharSequence? {
        if (text == null || !useRoundActions() || !InuConfig.IOS_PROFILE_LOWERCASE_LABELS.value) return text
        return text.toString().lowercase(LocaleController.getInstance().currentLocale ?: Locale.getDefault())
    }

    @JvmStatic
    fun watchAvatar(receiver: ImageReceiver?, onChanged: Runnable) {
        if (receiver == null || !InuConfig.IOS_PROFILE_AVATAR_BACKDROP.value) return
        var last = -1
        receiver.setDelegate { r, set, _, _ ->
            if (!set) return@setDelegate
            val color = avatarColor(r)
            if (color == 0) return@setDelegate
            val q = quantize(color)
            if (q != last) {
                last = q
                AndroidUtilities.runOnUIThread(onChanged)
            }
        }
    }

    private fun avatarColor(receiver: ImageReceiver): Int {
        val drawable = receiver.drawable
        if (drawable is VectorAvatarThumbDrawable) return drawable.gradientTools.averageColor
        val bitmap = receiver.bitmap ?: return 0
        if (bitmap.isRecycled) return 0
        bitmapColors[bitmap]?.let { return it }
        val color = dominantColor(bitmap)
        if (color != 0) bitmapColors[bitmap] = color
        return color
    }

    private fun dominantColor(bitmap: Bitmap): Int {
        return try {
            val small = Bitmap.createScaledBitmap(bitmap, 12, 12, true)
            val hsv = FloatArray(3)
            var r = 0f
            var g = 0f
            var b = 0f
            var total = 0f
            for (y in 0 until small.height) {
                for (x in 0 until small.width) {
                    val px = small.getPixel(x, y)
                    if (Color.alpha(px) < 128) continue
                    Color.colorToHSV(px, hsv)
                    val w = 0.15f + hsv[1] * hsv[2]
                    r += Color.red(px) * w
                    g += Color.green(px) * w
                    b += Color.blue(px) * w
                    total += w
                }
            }
            if (small !== bitmap) small.recycle()
            if (total <= 0f) 0 else Color.rgb((r / total).toInt(), (g / total).toInt(), (b / total).toInt())
        } catch (e: Exception) {
            FileLog.e(e)
            0
        }
    }

    private fun quantize(color: Int): Int =
        ((Color.red(color) shr 4) shl 8) or ((Color.green(color) shr 4) shl 4) or (Color.blue(color) shr 4)

    private fun build(base: Int, palette: Int): MessagesController.PeerColor {
        val hsv = FloatArray(3)
        Color.colorToHSV(base, hsv)
        val h = hsv[0]
        var s = hsv[1]
        var v = hsv[2]
        when (palette) {
            PALETTE_VIVID -> {
                s = (maxOf(s, 0.5f) * 1.2f).coerceAtMost(0.9f)
                v = v.coerceIn(0.5f, 0.7f)
            }
            PALETTE_DARK -> {
                s = s.coerceIn(0.15f, 0.7f)
                v = v.coerceIn(0.22f, 0.4f)
            }
            PALETTE_MUTED -> {
                s = (s * 0.45f).coerceAtMost(0.35f)
                v = v.coerceIn(0.4f, 0.6f)
            }
            else -> {
                s = s.coerceIn(0.12f, 0.72f)
                v = v.coerceIn(0.38f, 0.66f)
            }
        }
        val light = colorsFor(h, s, v)
        val dark = colorsFor(h, s * 0.95f, v * 0.7f)
        return MessagesController.PeerColor.inu_fromColors(light, dark)
    }

    private fun colorsFor(h: Float, s: Float, v: Float): IntArray {
        val top = hsv(h, s, v)
        val bottom = hsv(h, s * 1.05f, v * 0.74f)
        val story1 = hsv(h, s * 0.85f, v * 1.25f)
        var story2 = hsv(h, s * 0.7f, v * 1.4f)
        val mid = ColorUtils.blendARGB(top, bottom, 0.5f)
        if (story2 == mid) story2 = story2 xor 1
        return intArrayOf(mid, story1, top, bottom, story1, story2)
    }

    private fun hsv(h: Float, s: Float, v: Float): Int =
        Color.HSVToColor(floatArrayOf(h, s.coerceIn(0f, 1f), v.coerceIn(0f, 1f)))
}
