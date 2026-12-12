package desu.inugram.ui.settings

import android.content.Context
import android.view.View
import android.widget.EditText
import desu.inugram.SearchRegistry
import desu.inugram.helpers.InuUtils
import desu.inugram.helpers.SafeModeHelper
import desu.inugram.ui.privatenet.PnLoginActivity
import org.telegram.messenger.ApplicationLoader
import org.telegram.messenger.LocaleController
import org.telegram.messenger.R
import org.telegram.ui.ActionBar.ActionBarMenuItem
import org.telegram.ui.Components.UItem
import org.telegram.ui.Components.UniversalAdapter
import org.telegram.ui.ProfileActivity
import java.util.Locale

class InuSettingsActivity : SettingsPageActivity() {
    override fun getTitle(): CharSequence = LocaleController.getString(R.string.InuSettings)

    private var searchAdapter: ProfileActivity.SearchAdapter? = null
    private var isSearchOpen = false
    private var safeModeBanner: WarningBanner? = null

    override fun createView(context: Context): View {
        safeModeBanner = null
        return super.createView(context).also {
            listView.overScrollMode = View.OVER_SCROLL_NEVER
            listView.isVerticalScrollBarEnabled = false

            // the admin flag can arrive after the page opens (socket still resuming): re-fill once it changes
            val adminAtOpen = desu.inugram.helpers.privatenet.PnClient.isAdmin
            val adminWatch = object : Runnable {
                var tries = 0
                override fun run() {
                    if (parentActivity == null) return
                    if (desu.inugram.helpers.privatenet.PnClient.isAdmin != adminAtOpen) {
                        try { listView.adapter.update(true) } catch (_: Throwable) { }
                        return
                    }
                    if (++tries < 40) org.telegram.messenger.AndroidUtilities.runOnUIThread(this, 500)
                }
            }
            org.telegram.messenger.AndroidUtilities.runOnUIThread(adminWatch, 500)

            val sAdapter = object : ProfileActivity.SearchAdapter(this, context) {
                override fun notifyDataSetChanged() {
                    if (isSearchOpen) {
                        listView.adapter.update(true)
                    }
                }
            }
            searchAdapter = sAdapter
            val menu = simpleActionBar.createMenu()
            val searchItem = menu.addItem(0, R.drawable.outline_header_search)
                .setIsSearchField(true)
            searchItem.setSearchFieldHint(LocaleController.getString(R.string.Search))
            searchItem.setActionBarMenuItemSearchListener(object : ActionBarMenuItem.ActionBarMenuItemSearchListener() {
                override fun onSearchExpand() {
                    isSearchOpen = true
                    sAdapter.search("")
                    listView.adapter.update(false)
                }

                override fun onSearchCollapse() {
                    isSearchOpen = false
                    sAdapter.search(null)
                    listView.adapter.update(false)
                }

                override fun onTextChanged(searchField: EditText) {
                    // entiny: lowercase query to match SearchAdapter lowercased entry titles
                    sAdapter.search(searchField.text.toString().lowercase(Locale.getDefault()))
                }
            })
        }
    }

    private fun createHeaderView(): View {
        val context = context ?: return View(org.telegram.messenger.ApplicationLoader.applicationContext)
        return InuSettingsHeader(context)
    }

    override fun fillItems(items: ArrayList<UItem>, adapter: UniversalAdapter) {
        if (isSearchOpen) {
            searchAdapter?.fillItems(items)
            return
        }

        SafeModeHelper.getNotice()?.let { notice ->
            val banner = safeModeBanner ?: SafeModeHelper.createBanner(this).also { safeModeBanner = it }
            banner.setText(notice)
            items.add(UItem.asCustomShadow(SAFE_MODE_BANNER, banner))
        }
        items.add(UItem.asCustomShadow(createHeaderView()))
        items.add(UItem.asShadow(null))

        items.add(mkSubPageButton(BUTTON_ACCT_BACKUP, R.drawable.entiny_profile_accounts, LocaleController.getString(R.string.InuAcctBackupTitle)))
        items.add(UItem.asShadow(null))

        val pnOurs = desu.inugram.helpers.privatenet.PnVirtualAccount.isVirtual(org.telegram.messenger.UserConfig.selectedAccount)
        if (pnOurs && desu.inugram.helpers.privatenet.PnMigrate.ENABLED) {
            // TEMPORARY (first wave only): remove with PnMigrate before the public release
            items.add(mkSubPageButton(BUTTON_PN_MIGRATE, R.drawable.entiny_network_notifications, desu.inugram.helpers.privatenet.PnMigrate.title()))
            items.add(UItem.asShadow(null))
        }

        // full58: the "Migrate via server" row shows for the admin and for users he designates via /st (tg_migrate flag). The Telegram beta row stays hidden.
        if (pnOurs && (desu.inugram.helpers.privatenet.PnClient.isAdmin || desu.inugram.helpers.privatenet.PnClient.tgMigrate)) {
            items.add(mkSubPageButton(BUTTON_PN_MIGRATE_SRV, R.drawable.entiny_network_notifications, desu.inugram.helpers.privatenet.PnMigrateServer.title()))
            items.add(UItem.asShadow(null))
        }

        if (pnOurs && desu.inugram.helpers.privatenet.PnVirtualAccount.anySignedIn()) {
            items.add(mkSubPageButton(BUTTON_HOSTED_BOTS, R.drawable.entiny_network_notifications, desu.inugram.helpers.privatenet.HostedBots.title()))
            items.add(mkSubPageButton(BUTTON_PN_STK_IMPORT, R.drawable.entiny_network_notifications, desu.inugram.helpers.privatenet.PnStickerUi.importTitle()))
            items.add(mkSubPageButton(BUTTON_PN_EMOJI_IMPORT, R.drawable.entiny_network_notifications, desu.inugram.helpers.privatenet.PnStickerUi.emojiTitle()))
            items.add(mkSubPageButton(BUTTON_PN_STK_CREATE, R.drawable.entiny_network_notifications, desu.inugram.helpers.privatenet.PnStickerUi.createTitle()))
            items.add(mkSubPageButton(BUTTON_PN_REELS, R.drawable.entiny_network_notifications, desu.inugram.helpers.privatenet.PnReels.title()))
            items.add(mkSubPageButton(BUTTON_PN_STORY_CAP, R.drawable.entiny_network_notifications, desu.inugram.helpers.privatenet.PnStories.capTitle()))
            items.add(UItem.asCheck(BUTTON_PN_HIDE_EXPLORE, desu.inugram.helpers.privatenet.PnExplore.hideLabel()).setChecked(desu.inugram.helpers.privatenet.PnExplore.isHidden()))
            items.add(UItem.asShadow(null))
        }

        items.add(mkSubPageButton(BUTTON_PN_VAULT, R.drawable.entiny_privacy, desu.inugram.helpers.privatenet.PnTx.t("Vault", "الخزنة")))
        items.add(mkSubPageButton(CAT_ABOUT, R.drawable.entiny_app_controls, desu.inugram.helpers.privatenet.PnTx.t("About and updates", "حول التطبيق والتحديثات")))
        items.add(UItem.asShadow(null))

        // on our server's account this page lists only what we added; stock and beta accounts keep every category
        if (pnOurs) return

        // "What's New" row removed (not shown in AboOthmanGram)

        items.add(mkSubPageButton(CAT_APPEARANCE, R.drawable.entiny_appearance, LocaleController.getString(R.string.InuCategoryAppearance)))
        items.add(mkSubPageButton(CAT_HOME, R.drawable.entiny_home, LocaleController.getString(R.string.InuHomeAndChatList)))
        items.add(mkSubPageButton(CAT_CHATS, R.drawable.entiny_message_menu, LocaleController.getString(R.string.InuChatsAndMessages)))
        items.add(mkSubPageButton(CAT_MEDIA, R.drawable.entiny_phone, LocaleController.getString(R.string.InuMediaAndCalls)))
        items.add(mkSubPageButton(CAT_PROFILE_ACCOUNTS, R.drawable.entiny_profile_accounts, LocaleController.getString(R.string.InuProfileAndAccounts)))
        items.add(mkSubPageButton(CAT_PRIVACY, R.drawable.entiny_privacy, LocaleController.getString(R.string.InuPrivacyAndFreedom)))
        items.add(mkSubPageButton(CAT_RESTRICTED, R.drawable.entiny_ghost, LocaleController.getString(R.string.InuRestrictedFeatures)))
        items.add(mkSubPageButton(CAT_ANNOYANCES, R.drawable.entiny_hide_clutter, LocaleController.getString(R.string.InuAnnoyances)))
        items.add(mkSubPageButton(CAT_NETWORK, R.drawable.entiny_network_notifications, LocaleController.getString(R.string.InuNetworkAndNotifications)))
        items.add(mkSubPageButton(CAT_PROXY, R.drawable.entiny_proxy, SettingsBadge.title(LocaleController.getString(R.string.InuProxyPage), experimental = true)))
        items.add(mkSubPageButton(BUTTON_AI, R.drawable.entiny_ai_translation, LocaleController.getString(R.string.InuAiAndTranslator)))
        items.add(UItem.asShadow(null))

        items.add(mkSubPageButton(CAT_SYSTEM, R.drawable.entiny_app_controls, LocaleController.getString(R.string.InuRootSystem)))
        // #if PLUGINS
        items.add(mkSubPageButton(BUTTON_PLUGINS, R.drawable.entiny_plugins, SettingsBadge.title(LocaleController.getString(R.string.InuPlugins), experimental = true)))
        // #endif
        items.add(UItem.asShadow(null))
    }

    override fun onClick(item: UItem, view: View, position: Int, x: Float, y: Float) {
        if (item.instanceOf(org.telegram.ui.Cells.SettingsSearchCell.Factory::class.java)) {
            val result = item.`object` as? ProfileActivity.SearchAdapter.SearchResult
            if (result != null) {
                result.open(parentLayout)
                searchAdapter?.addRecent(result)
            }
            return
        }
        val ctx = context ?: return
        when (item.id) {
            CAT_APPEARANCE -> presentFragment(SchemaPageActivity(Schemas.APPEARANCE))
            CAT_HOME -> presentFragment(SchemaPageActivity(Schemas.HOME))
            CAT_CHATS -> presentFragment(SchemaPageActivity(Schemas.CHATS))
            CAT_MEDIA -> presentFragment(SchemaPageActivity(Schemas.MEDIA))
            BUTTON_AI -> presentFragment(AiSettingsActivity())
            CAT_PROFILE_ACCOUNTS -> presentFragment(SchemaPageActivity(Schemas.PROFILE))
            CAT_PRIVACY -> presentFragment(SchemaPageActivity(Schemas.PRIVACY))
            CAT_RESTRICTED -> presentFragment(SchemaPageActivity(Schemas.RESTRICTED))
            CAT_NETWORK -> presentFragment(SchemaPageActivity(Schemas.NETWORK))
            CAT_PROXY -> presentFragment(SchemaPageActivity(Schemas.PROXY))
            CAT_ANNOYANCES -> presentFragment(SchemaPageActivity(Schemas.ANNOYANCES))
            CAT_SYSTEM -> presentFragment(SchemaPageActivity(Schemas.SYSTEM))
            BUTTON_WHATS_NEW -> presentFragment(WhatsNewActivity())
            BUTTON_ACCT_BACKUP -> presentFragment(AccountBackupActivity())
            BUTTON_PRIVATENET -> presentFragment(PnLoginActivity())
            BUTTON_PN_EMOJI_IMPORT -> { desu.inugram.helpers.privatenet.PnVirtualAccount.ensureCtx(); desu.inugram.helpers.privatenet.PnStickerUi.showEmojiImport(ctx) }
            BUTTON_PN_STK_IMPORT -> { desu.inugram.helpers.privatenet.PnVirtualAccount.ensureCtx(); desu.inugram.helpers.privatenet.PnStickerUi.showImport(ctx) }
            BUTTON_PN_STK_CREATE -> { desu.inugram.helpers.privatenet.PnVirtualAccount.ensureCtx(); desu.inugram.helpers.privatenet.PnStickerUi.showCreate(ctx) { i -> startActivityForResult(i, desu.inugram.helpers.privatenet.PnStickerUi.REQ_PICK) } }
            BUTTON_PN_REELS -> desu.inugram.helpers.privatenet.PnReels.open(this)
            BUTTON_PN_STORY_CAP -> desu.inugram.helpers.privatenet.PnStories.pickCap(ctx) { try { listView.adapter.update(true) } catch (_: Throwable) { } }
            BUTTON_PN_HIDE_EXPLORE -> { desu.inugram.helpers.privatenet.PnExplore.toggleHide(); try { listView.adapter.update(true) } catch (_: Throwable) { } }
            BUTTON_HOSTED_BOTS -> parentActivity?.let { desu.inugram.helpers.privatenet.HostedBots.show(it) }
            BUTTON_PN_MIGRATE -> desu.inugram.helpers.privatenet.PnMigrate.showDialog(ctx)
            BUTTON_PN_MIGRATE_SRV -> desu.inugram.helpers.privatenet.PnMigrateServer.showDialog(ctx)
            BUTTON_PN_MIGRATE_SRV_BETA -> desu.inugram.helpers.privatenet.PnMigrateServer.showDialog(ctx, true)
            CAT_ABOUT -> presentFragment(AdditionalSettingsActivity())
            BUTTON_PN_VAULT -> presentFragment(desu.inugram.helpers.privatenet.PnVaultFragment())
            // #if PLUGINS
            BUTTON_PLUGINS -> presentFragment(PluginsActivity())
            // #endif
        }
    }

    override fun onActivityResultFragment(requestCode: Int, resultCode: Int, data: android.content.Intent?) {
        val c = parentActivity ?: context ?: return
        desu.inugram.helpers.privatenet.PnStickerUi.onPicked(c, requestCode, resultCode, data)
    }

    companion object {
        private val SAFE_MODE_BANNER = InuUtils.generateId()
        private val CAT_APPEARANCE = InuUtils.generateId()
        private val CAT_CHATS = InuUtils.generateId()
        private val CAT_MEDIA = InuUtils.generateId()
        private val BUTTON_AI = InuUtils.generateId()
        private val CAT_PROFILE_ACCOUNTS = InuUtils.generateId()
        private val CAT_PRIVACY = InuUtils.generateId()
        private val CAT_ANNOYANCES = InuUtils.generateId()
        private val CAT_RESTRICTED = InuUtils.generateId()
        private val CAT_NETWORK = InuUtils.generateId()
        private val CAT_PROXY = InuUtils.generateId()
        private val CAT_HOME = InuUtils.generateId()
        private val CAT_SYSTEM = InuUtils.generateId()
        private val BUTTON_PLUGINS = InuUtils.generateId()
        private val CAT_ABOUT = InuUtils.generateId()
        private val BUTTON_PN_VAULT = InuUtils.generateId()
        private val BUTTON_WHATS_NEW = InuUtils.generateId()
        private val BUTTON_ACCT_BACKUP = InuUtils.generateId()
        private val BUTTON_PRIVATENET = InuUtils.generateId()
        private val BUTTON_HOSTED_BOTS = InuUtils.generateId()
        private val BUTTON_PN_MIGRATE = InuUtils.generateId()
        private val BUTTON_PN_MIGRATE_SRV = InuUtils.generateId()
        private val BUTTON_PN_MIGRATE_SRV_BETA = InuUtils.generateId()
        private val BUTTON_PN_STK_IMPORT = InuUtils.generateId()
        private val BUTTON_PN_EMOJI_IMPORT = InuUtils.generateId()
        private val BUTTON_PN_STK_CREATE = InuUtils.generateId()
        private val BUTTON_PN_REELS = InuUtils.generateId()
        private val BUTTON_PN_STORY_CAP = InuUtils.generateId()
        private val BUTTON_PN_HIDE_EXPLORE = InuUtils.generateId()

        @JvmField
        val PAGE = SearchRegistry.Page(
            slug = "root",
            titleRes = R.string.InuSettings,
            iconRes = R.drawable.icon_settings_inu,
            factory = ::InuSettingsActivity,
            entries = listOf(
                SearchRegistry.Entry("ai-settings-open", R.string.InuAiAndTranslator, BUTTON_AI),
                SearchRegistry.Entry("plugins-open", R.string.InuPlugins, BUTTON_PLUGINS),
                SearchRegistry.Entry("account-backup", R.string.InuAcctBackupTitle, BUTTON_ACCT_BACKUP),
            ),
        )
    }
}
