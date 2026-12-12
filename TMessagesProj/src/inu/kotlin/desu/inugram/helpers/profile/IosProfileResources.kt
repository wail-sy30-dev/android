package desu.inugram.helpers.profile

import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.drawable.Drawable
import android.view.View
import androidx.core.graphics.ColorUtils
import desu.inugram.InuConfig
import org.telegram.messenger.MessagesController
import org.telegram.ui.ActionBar.Theme

class IosProfileResources private constructor(val base: Theme.ResourcesProvider?) : Theme.ResourcesProvider {
    private var gray = 0
    private var white = 0

    fun setPeerColor(peerColor: MessagesController.PeerColor?) {
        if (peerColor == null) {
            gray = 0
            white = 0
            return
        }
        val dark = isDark()
        val bg1 = peerColor.getBgColor1(dark)
        val bg2 = peerColor.getBgColor2(dark)
        gray = ColorUtils.blendARGB(baseColor(Theme.key_windowBackgroundGray), if (dark) bg2 else bg1, if (dark) 0.25f else 0.18f)
        white = ColorUtils.blendARGB(baseColor(Theme.key_windowBackgroundWhite), bg1, if (dark) 0.14f else 0.08f)
    }

    private fun baseColor(key: Int): Int = base?.getColor(key) ?: Theme.getColor(key)

    private fun tinted(key: Int): Int = when {
        key == Theme.key_windowBackgroundGray && gray != 0 -> gray
        key == Theme.key_windowBackgroundWhite && white != 0 -> white
        else -> 0
    }

    override fun getColor(key: Int): Int = tinted(key).takeIf { it != 0 } ?: baseColor(key)

    override fun getColorOrDefault(key: Int): Int = tinted(key).takeIf { it != 0 } ?: (base?.getColorOrDefault(key) ?: Theme.getColor(key))

    override fun getCurrentColor(key: Int): Int = tinted(key).takeIf { it != 0 } ?: (base?.getCurrentColor(key) ?: Theme.getColor(key))

    override fun setAnimatedColor(key: Int, color: Int) {
        base?.setAnimatedColor(key, color)
    }

    override fun getDrawable(drawableKey: String?): Drawable? = base?.getDrawable(drawableKey)

    override fun getPaint(paintKey: String?): Paint? = if (base != null) base.getPaint(paintKey) else Theme.getThemePaint(paintKey)

    override fun hasGradientService(): Boolean = base?.hasGradientService() ?: Theme.hasGradientService()

    override fun isDark(): Boolean = base?.isDark() ?: Theme.isCurrentThemeDark()

    override fun applyServiceShaderMatrix(w: Int, h: Int, translationX: Float, translationY: Float) {
        if (base != null) base.applyServiceShaderMatrix(w, h, translationX, translationY)
        else Theme.applyServiceShaderMatrix(w, h, translationX, translationY)
    }

    override fun getAnimatedEmojiColorFilter(): ColorFilter? = base?.getAnimatedEmojiColorFilter() ?: Theme.chat_animatedEmojiTextColorFilter

    override fun isCompactMode(): Boolean = base?.isCompactMode() ?: false

    companion object {
        @JvmStatic
        fun wrap(base: Theme.ResourcesProvider?): Theme.ResourcesProvider? {
            if (!InuConfig.IOS_PROFILE_TINTED_CARDS.value || base is IosProfileResources) return base
            return IosProfileResources(base)
        }

        @JvmStatic
        fun unwrap(provider: Theme.ResourcesProvider?): Theme.ResourcesProvider? =
            if (provider is IosProfileResources) provider.base else provider

        @JvmStatic
        fun apply(provider: Theme.ResourcesProvider?, peerColor: MessagesController.PeerColor?, vararg views: View?) {
            if (provider !is IosProfileResources) return
            provider.setPeerColor(peerColor)
            for (view in views) {
                if (view == null) continue
                if (view is org.telegram.ui.Components.RecyclerListView) {
                    view.setBackgroundColor(provider.getColor(Theme.key_windowBackgroundGray))
                }
                view.invalidate()
            }
        }
    }
}
