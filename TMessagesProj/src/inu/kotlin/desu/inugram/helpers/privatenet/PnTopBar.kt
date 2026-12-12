package desu.inugram.helpers.privatenet

import android.os.Bundle
import android.view.View
import org.telegram.messenger.R
import org.telegram.ui.ActionBar.BaseFragment
import org.telegram.ui.DialogsActivity
import org.telegram.ui.SettingsActivity

/** Settings gear in the chats top bar, just left of the three-dots menu (Settings left the bottom bar). */
object PnTopBar {
    private const val GEAR_ID = 9421

    @JvmStatic
    fun install(fragment: BaseFragment) {
        if (fragment !is DialogsActivity) return
        val bar = fragment.actionBar ?: return
        val menu = bar.createMenu()
        if (menu.findViewWithTag<View>("pn_gear") != null) return
        val before = menu.childCount
        val item = menu.addItem(GEAR_ID, R.drawable.msg_settings)
        item.tag = "pn_gear"
        item.contentDescription = PnReels.t("Settings", "الإعدادات")
        // addItem appends on the far side; move it in front of the three dots
        if (before >= 1) {
            val lp = item.layoutParams
            menu.removeView(item)
            menu.addView(item, before - 1, lp)
        }
        item.setOnClickListener {
            val args = Bundle()
            fragment.presentFragment(SettingsActivity(args))
        }
    }
}
