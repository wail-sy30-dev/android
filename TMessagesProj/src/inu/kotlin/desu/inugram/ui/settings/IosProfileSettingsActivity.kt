package desu.inugram.ui.settings

import android.view.View
import desu.inugram.InuConfig
import desu.inugram.SearchRegistry
import desu.inugram.helpers.InuUtils
import org.telegram.messenger.LocaleController
import org.telegram.messenger.R
import org.telegram.ui.Components.UItem
import org.telegram.ui.Components.UniversalAdapter

class IosProfileSettingsActivity : SettingsPageActivity() {

    override fun getTitle(): CharSequence = LocaleController.getString(R.string.InuIosProfile)

    override fun fillItems(items: ArrayList<UItem>, adapter: UniversalAdapter) {
        items.add(UItem.asHeader(LocaleController.getString(R.string.InuIosProfileBackdrop)))
        items.add(
            mkTwoLineCheckItem(
                TOGGLE_AVATAR_BACKDROP,
                R.string.InuIosProfileAvatarBackdrop,
                R.string.InuIosProfileAvatarBackdropInfo,
                InuConfig.IOS_PROFILE_AVATAR_BACKDROP.value,
            )
        )
        if (InuConfig.IOS_PROFILE_AVATAR_BACKDROP.value) {
            items.add(
                UItem.asButton(
                    BUTTON_PALETTE,
                    LocaleController.getString(R.string.InuIosProfilePalette),
                    LocaleController.getString(PALETTES[InuConfig.IOS_PROFILE_PALETTE.value.coerceIn(PALETTES.indices)]),
                )
            )
        }
        items.add(
            mkTwoLineCheckItem(
                TOGGLE_TINTED_CARDS,
                R.string.InuIosProfileTintedCards,
                R.string.InuIosProfileTintedCardsInfo,
                InuConfig.IOS_PROFILE_TINTED_CARDS.value,
            )
        )
        items.add(UItem.asShadow(LocaleController.getString(R.string.InuIosProfileBackdropFooter)))

        items.add(UItem.asHeader(LocaleController.getString(R.string.InuIosProfileActions)))
        items.add(
            mkTwoLineCheckItem(
                TOGGLE_ROUND_ACTIONS,
                R.string.InuIosProfileRoundActions,
                R.string.InuIosProfileRoundActionsInfo,
                InuConfig.IOS_PROFILE_ROUND_ACTIONS.value,
            )
        )
        if (InuConfig.IOS_PROFILE_ROUND_ACTIONS.value) {
            items.add(
                mkTwoLineCheckItem(
                    TOGGLE_LOWERCASE_LABELS,
                    R.string.InuIosProfileLowercaseLabels,
                    R.string.InuIosProfileLowercaseLabelsInfo,
                    InuConfig.IOS_PROFILE_LOWERCASE_LABELS.value,
                )
            )
        }
        items.add(UItem.asShadow(LocaleController.getString(R.string.InuIosProfileActionsFooter)))

        items.add(UItem.asHeader(LocaleController.getString(R.string.InuIosProfileMusic)))
        items.add(
            mkTwoLineCheckItem(
                TOGGLE_MUSIC_REACT,
                R.string.InuIosProfileMusicReact,
                R.string.InuIosProfileMusicReactInfo,
                InuConfig.IOS_PROFILE_MUSIC_REACT.value,
            )
        )
        if (InuConfig.IOS_PROFILE_MUSIC_REACT.value) {
            items.add(
                mkTwoLineCheckItem(
                    TOGGLE_AVATAR_PULSE,
                    R.string.InuIosProfileAvatarPulse,
                    R.string.InuIosProfileAvatarPulseInfo,
                    InuConfig.IOS_PROFILE_AVATAR_PULSE.value,
                )
            )
        }
        items.add(UItem.asShadow(LocaleController.getString(R.string.InuIosProfileMusicFooter)))

        items.add(UItem.asHeader(LocaleController.getString(R.string.InuIosProfileGifts)))
        items.add(
            mkTwoLineCheckItem(
                TOGGLE_GIFT_BUBBLES,
                R.string.InuIosProfileGiftBubbles,
                R.string.InuIosProfileGiftBubblesInfo,
                InuConfig.IOS_PROFILE_GIFT_BUBBLES.value,
            )
        )
        items.add(UItem.asShadow(LocaleController.getString(R.string.InuIosProfileGiftsFooter)))
    }

    override fun onClick(item: UItem, view: View, position: Int, x: Float, y: Float) {
        when (item.id) {
            TOGGLE_AVATAR_BACKDROP -> {
                setCellChecked(view, InuConfig.IOS_PROFILE_AVATAR_BACKDROP.toggle())
                listView.adapter.update(true)
            }

            TOGGLE_ROUND_ACTIONS -> {
                val on = InuConfig.IOS_PROFILE_ROUND_ACTIONS.toggle()
                if (on) InuConfig.MATERIAL_PROFILE_ACTIONS.value = false
                setCellChecked(view, on)
                listView.adapter.update(true)
            }

            TOGGLE_LOWERCASE_LABELS -> setCellChecked(view, InuConfig.IOS_PROFILE_LOWERCASE_LABELS.toggle())

            TOGGLE_TINTED_CARDS -> setCellChecked(view, InuConfig.IOS_PROFILE_TINTED_CARDS.toggle())

            TOGGLE_MUSIC_REACT -> {
                setCellChecked(view, InuConfig.IOS_PROFILE_MUSIC_REACT.toggle())
                listView.adapter.update(true)
            }

            TOGGLE_AVATAR_PULSE -> setCellChecked(view, InuConfig.IOS_PROFILE_AVATAR_PULSE.toggle())

            TOGGLE_GIFT_BUBBLES -> setCellChecked(view, InuConfig.IOS_PROFILE_GIFT_BUBBLES.toggle())

            BUTTON_PALETTE -> {
                val ctx = context ?: return
                showDialog(
                    RadioDialogBuilder(ctx, getResourceProvider())
                        .setTitle(LocaleController.getString(R.string.InuIosProfilePalette))
                        .setItems(
                            PALETTES.map { RadioDialogBuilder.Item(LocaleController.getString(it)) },
                            InuConfig.IOS_PROFILE_PALETTE.value,
                        ) { _, which ->
                            if (InuConfig.IOS_PROFILE_PALETTE.value == which) return@setItems
                            InuConfig.IOS_PROFILE_PALETTE.value = which
                            listView.adapter.update(true)
                        }.create()
                )
            }
        }
    }

    companion object {
        private val TOGGLE_AVATAR_BACKDROP = InuUtils.generateId()
        private val BUTTON_PALETTE = InuUtils.generateId()
        private val TOGGLE_ROUND_ACTIONS = InuUtils.generateId()
        private val TOGGLE_LOWERCASE_LABELS = InuUtils.generateId()
        private val TOGGLE_TINTED_CARDS = InuUtils.generateId()
        private val TOGGLE_MUSIC_REACT = InuUtils.generateId()
        private val TOGGLE_AVATAR_PULSE = InuUtils.generateId()
        private val TOGGLE_GIFT_BUBBLES = InuUtils.generateId()

        private val PALETTES = intArrayOf(
            R.string.InuIosProfilePaletteAuto,
            R.string.InuIosProfilePaletteVivid,
            R.string.InuIosProfilePaletteDark,
            R.string.InuIosProfilePaletteMuted,
        )

        @JvmField
        val PAGE = SearchRegistry.Page(
            slug = "ios-profile",
            titleRes = R.string.InuIosProfile,
            iconRes = R.drawable.menu_profile_colors,
            factory = ::IosProfileSettingsActivity,
            entries = listOf(
                SearchRegistry.Entry("ios-profile-avatar-backdrop", R.string.InuIosProfileAvatarBackdrop, TOGGLE_AVATAR_BACKDROP),
                SearchRegistry.Entry("ios-profile-palette", R.string.InuIosProfilePalette, BUTTON_PALETTE),
                SearchRegistry.Entry("ios-profile-tinted-cards", R.string.InuIosProfileTintedCards, TOGGLE_TINTED_CARDS),
                SearchRegistry.Entry("ios-profile-round-actions", R.string.InuIosProfileRoundActions, TOGGLE_ROUND_ACTIONS),
                SearchRegistry.Entry("ios-profile-lowercase-labels", R.string.InuIosProfileLowercaseLabels, TOGGLE_LOWERCASE_LABELS),
                SearchRegistry.Entry("ios-profile-music-react", R.string.InuIosProfileMusicReact, TOGGLE_MUSIC_REACT),
                SearchRegistry.Entry("ios-profile-avatar-pulse", R.string.InuIosProfileAvatarPulse, TOGGLE_AVATAR_PULSE),
                SearchRegistry.Entry("ios-profile-gift-bubbles", R.string.InuIosProfileGiftBubbles, TOGGLE_GIFT_BUBBLES),
            ),
        )
    }
}
