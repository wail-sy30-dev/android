package org.telegram.ui;

import static org.telegram.messenger.AndroidUtilities.dp;
import static org.telegram.messenger.AndroidUtilities.lerp;
import static org.telegram.messenger.LocaleController.getString;
import static org.telegram.ui.Components.Premium.LimitReachedBottomSheet.TYPE_ACCOUNTS;

import org.telegram.messenger.FileLog;
import android.animation.Animator;
import android.content.Context;
import android.content.Intent;
import android.content.res.Configuration;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffColorFilter;
import android.graphics.RectF;
import android.graphics.drawable.ShapeDrawable;
import android.os.Build;
import android.os.Bundle;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.TextUtils;
import android.text.TextPaint;
import android.text.style.ReplacementSpan;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.accessibility.AccessibilityEvent;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.RequiresApi;
import androidx.core.graphics.ColorUtils;
import androidx.core.graphics.Insets;
import androidx.core.math.MathUtils;
import androidx.core.view.WindowInsetsCompat;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.ContactsController;
import org.telegram.messenger.BuildConfig;
import org.telegram.messenger.DialogObject;
import org.telegram.messenger.Emoji;
import org.telegram.messenger.FileLoader;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.MessagesStorage;
import org.telegram.messenger.NotificationCenter;
import org.telegram.messenger.R;
import org.telegram.messenger.SharedConfig;
import org.telegram.messenger.UserConfig;
import org.telegram.messenger.UserObject;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.ActionBar.ActionBarMenuSubItem;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.EdgeToEdgeSupportMode;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.ActionBar.ThemeBind;
import org.telegram.ui.ActionBar.ThemeDescription;
import org.telegram.ui.Components.AnimatedEmojiDrawable;
import org.telegram.ui.Components.AvatarDrawable;
import org.telegram.ui.Components.BackupImageView;
import org.telegram.ui.Components.Bulletin;
import org.telegram.ui.Components.CubicBezierInterpolator;
import org.telegram.ui.Components.FolderDrawable;
import org.telegram.ui.Components.HintsController;
import org.telegram.ui.Components.ItemOptions;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.Premium.LimitReachedBottomSheet;
import org.telegram.ui.Components.blur3.BlurredBackgroundDrawableViewFactory;
import org.telegram.ui.Components.blur3.BlurredBackgroundWithFadeDrawable;
import org.telegram.ui.Components.blur3.RenderNodeWithHash;
import org.telegram.ui.Components.blur3.capture.IBlur3Hash;
import org.telegram.ui.Components.blur3.drawable.BlurredBackgroundDrawable;
import org.telegram.ui.Components.blur3.drawable.color.impl.BlurredBackgroundProviderImpl;
import org.telegram.utils.glass.GlassEngine;
import org.telegram.utils.glass.GlassSettings;
import org.telegram.utils.glass.source.GlassSourceColor;
import org.telegram.utils.glass.source.GlassSourceRenderNode;
import org.telegram.ui.Components.chat.ViewPositionWatcher;
import org.telegram.ui.Components.glass.GlassTabView;
import org.telegram.ui.Stories.recorder.HintView2;
import org.telegram.ui.Wallet.WalletActivity;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.Collections;

import desu.inugram.helpers.dialogs.MainTabsHelper;
import desu.inugram.helpers.theme.M3MainTabsHelper;
import me.vkryl.android.animator.BoolAnimator;
import me.vkryl.android.animator.FactorAnimator;

public class MainTabsActivity extends ViewPagerActivity implements NotificationCenter.NotificationCenterDelegate, FactorAnimator.Target {

    public static final int TABS_COUNT = 4;

    private static final int INDEX_CHATS = 0;
    private static final int INDEX_CONTACTS = 1;
    private static final int INDEX_SETTINGS = 2;
    private static final int INDEX_CALLS = 3;
    private static final int INDEX_PROFILE = 4;
    private static final int inu_INDEX_FEED = 5;
    private static final int INDEX_SEARCH = 6;
    private static final int inu_INDEX_PLUGINS = desu.inugram.helpers.menu.MainTabsMenuConfig.Item.PLUGINS.getIndex();
    private static final int pn_INDEX_REELS = desu.inugram.helpers.menu.MainTabsMenuConfig.Item.REELS.getIndex();
    private static final int pn_INDEX_NOTIFS = desu.inugram.helpers.menu.MainTabsMenuConfig.Item.NOTIFICATIONS.getIndex();
    private static final int pn_INDEX_EXPLORE = desu.inugram.helpers.menu.MainTabsMenuConfig.Item.EXPLORE.getIndex();

    private static int indexToPosition(int index) {
        return MainTabsHelper.indexToPosition(index);
    }

    private static final int ANIMATOR_ID_TABS_VISIBLE = 0;
    private final BoolAnimator animatorTabsVisible = new BoolAnimator(ANIMATOR_ID_TABS_VISIBLE,
        this, CubicBezierInterpolator.EASE_OUT_QUINT, 380, true);


    private IUpdateLayout updateLayout;

    private UpdateLayoutWrapper updateLayoutWrapper;
    private FrameLayout tabsViewWrapper;
    public MainTabsLayout tabsView;
    private LinearLayout tabsBarContainer;
    private BlurredBackgroundDrawable tabsViewBackground;
    private FrameLayout searchTabContainer;
    private FrameLayout searchTabButton;
    private BlurredBackgroundDrawable searchTabBackground;
    private ImageView searchTabIcon;
    private View fadeView;

    public MainTabsActivity() {
        super();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            iBlur3SourceTabGlass = createTabSource(false);
            iBlur3SourceTabFrosted = createTabSource(true);
        } else {
            iBlur3SourceTabGlass = null;
            iBlur3SourceTabFrosted = null;
        }

        iBlur3SourceColor = new GlassSourceColor();

        Bulletin.Delegate delegate = new Bulletin.Delegate() {
            @Override
            public int getBottomOffset(int tag) {
                return navigationBarHeight + dp(DialogsActivity.MAIN_TABS_HEIGHT + DialogsActivity.MAIN_TABS_MARGIN);
            }
        };

        Bulletin.addDelegate(this, delegate);
        Bulletin.addDelegate(contentView, delegate);
    }

    /** The pages under the tabs: an intermediate node over one or two of them, their glass or their frosted glass. */
    @RequiresApi(api = Build.VERSION_CODES.S)
    private GlassSourceRenderNode createTabSource(boolean frosted) {
        final GlassSourceRenderNode source = new GlassSourceRenderNode(null);
        source.setupRenderer(new RenderNodeWithHash.Renderer() {
            @Override
            public void renderNodeCalculateHash(IBlur3Hash hash) {
                hash.add(getThemedColor(Theme.key_windowBackgroundWhite));
                hash.add(SharedConfig.chatBlurEnabled());

                for (int a = 0, N = fragmentsArr.size(); a < N; a++) {
                    final FragmentState state = fragmentsArr.valueAt(a);
                    final BaseFragment fragment = state.fragment;
                    if (fragment.fragmentView == null) {
                        continue;
                    }
                    if (!ViewPositionWatcher.computeRectInParent(fragment.fragmentView, contentView, fragmentPosition)) {
                        continue;
                    }
                    if (fragmentPosition.right <= 0 || fragmentPosition.left >= fragmentView.getMeasuredWidth()) {
                        continue;
                    }

                    if (fragment instanceof TabFragmentDelegate) {
                        TabFragmentDelegate delegate = (TabFragmentDelegate) fragment;
                        final GlassSourceRenderNode pageSource = frosted ? delegate.getFrostedGlassSource() : delegate.getGlassSource();
                        if (pageSource != null) {
                            hash.addF(fragmentPosition.left);
                            hash.addF(fragmentPosition.top);
                            hash.add(fragment.getClassGuid());
                        }
                    }
                }
            }

            @Override
            public void renderNodeUpdateDisplayList(Canvas canvas) {
                final int width = fragmentView.getMeasuredWidth();
                final int height = fragmentView.getMeasuredHeight();

                canvas.drawColor(getThemedColor(Theme.key_windowBackgroundWhite));

                for (int a = 0, N = fragmentsArr.size(); a < N; a++) {
                    final FragmentState state = fragmentsArr.valueAt(a);
                    final BaseFragment fragment = state.fragment;
                    if (fragment.fragmentView == null) {
                        continue;
                    }
                    if (!ViewPositionWatcher.computeRectInParent(fragment.fragmentView, contentView, fragmentPosition)) {
                        continue;
                    }
                    if (fragmentPosition.right <= 0 || fragmentPosition.left >= fragmentView.getMeasuredWidth()) {
                        continue;
                    }

                    if (fragment instanceof TabFragmentDelegate) {
                        TabFragmentDelegate delegate = (TabFragmentDelegate) fragment;
                        final GlassSourceRenderNode pageSource = frosted ? delegate.getFrostedGlassSource() : delegate.getGlassSource();
                        if (pageSource != null) {
                            canvas.save();
                            canvas.translate(fragmentPosition.left, fragmentPosition.top);
                            pageSource.draw(canvas, 0, 0, width, height);
                            canvas.restore();
                        }
                    }
                }
            }
        });
        return source;
    }

    @Override
    protected FrameLayout createContentView(Context context) {
        return new FrameLayout(context) {
            @Override
            protected void onLayout(boolean changed, int left, int top, int right, int bottom) {
                super.onLayout(changed, left, top, right, bottom);
                checkUi_tabsPosition();
                checkUi_fadeView();
                blur3_updateFragmentsGlass();
            }

            @Override
            protected void dispatchDraw(@NonNull Canvas canvas) {
                final int color = getEstBackgroundColor();
                if (insetLeft != 0) {
                    canvas.drawRect(0, 0, insetLeft, getHeight(), Theme.fillingPaint(color));
                }
                if (insetRight != 0) {
                    canvas.drawRect(getWidth() - insetRight, 0, getWidth(), getHeight(), Theme.fillingPaint(color));
                }

                super.dispatchDraw(canvas);
                blur3_invalidateBlur();
                blur3_updateFadeColors();
            }
        };
    }

    private int getEstBackgroundColor() {
        return ColorUtils.blendARGB(
                getThemedColor(Theme.key_windowBackgroundGray),
                (dialogsActivity != null ? dialogsActivity : this).getThemedColor(Theme.key_windowBackgroundWhite),
                viewPager != null ? viewPager.getPositionVisibility(0) : 1);
    }

    /** The fade over the content behind the tabs; a menu's item lifted out of the content passes under it too. */
    private static class FadeView extends View implements ItemOptions.ScrimOverlay {
        FadeView(Context context) {
            super(context);
        }
    }

    private boolean tabletLayout;
    public void updateLayout() {
//        if (tabletLayout == AndroidUtilities.isTablet()) return;
//        tabletLayout = AndroidUtilities.isTablet();
//
//        final boolean isUpdateLayoutVisible = updateLayoutWrapper.isUpdateLayoutVisible();
//        final int updateLayoutHeight = isUpdateLayoutVisible ? dp(UpdateLayoutWrapper.HEIGHT) : 0;
//        int bottomMargin = isUpdateLayoutVisible ? (navigationBarHeight + updateLayoutHeight) : 0;
//        if (tabletLayout) {
//            bottomMargin = Math.max(bottomMargin, navigationBarHeight + dp(DialogsActivity.MAIN_TABS_HEIGHT_WITH_MARGINS));
//        }
//        final FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT, Gravity.FILL);
//        if (tabletLayout) {
//            lp.leftMargin = dp(6);
//            lp.rightMargin = dp(6);
//            lp.topMargin = dp(6);
//        }
//        lp.bottomMargin = bottomMargin;
//
//        viewPager.setLayoutParams(lp);
//        viewPager.setTabletLayout(tabletLayout);
//        checkUi_fadeView();
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        updateLayout();
    }

    @Override
    public void onResume() {
        super.onResume();
        blur3_updateColors();
        checkContactsTabBadge();
        checkUnreadCount(true);

        Bulletin.Delegate delegate = new Bulletin.Delegate() {
            @Override
            public int getBottomOffset(int tag) {
                final BaseFragment inu_fragment = getCurrentVisibleFragment();
                final int inu_folderTabs = inu_fragment instanceof DialogsActivity ? ((DialogsActivity) inu_fragment).inu_getBottomFilterTabsHeight() : 0;
                if (MainTabsHelper.isHidden()) return navigationBarHeight + inu_folderTabs;
                return navigationBarHeight + inu_folderTabs + dp(MainTabsHelper.getMainTabsHeight() + MainTabsHelper.getMainTabsMargin() + MainTabsHelper.getBottomLiftDp());
            }
        };

        Bulletin.addDelegate(this, delegate);
        Bulletin.addDelegate(contentView, delegate);

        showAccountChangeHint();
    }

    private void checkContactsTabBadge() {
        if (tabsView == null || tabs[INDEX_CONTACTS] == null) {
            return;
        }
        final boolean hasPermission = ContactsController.hasContactsPermission();
        if (hasPermission) {
            MessagesController.getGlobalNotificationsSettings().edit().putBoolean("askAboutContacts2", true).apply();
        }
        if (UserConfig.getInstance(currentAccount).syncContacts && !hasPermission && MessagesController.getGlobalNotificationsSettings().getBoolean("askAboutContacts2", true)) {
            tabs[INDEX_CONTACTS].setCounter("!", true, true);
        } else {
            tabs[INDEX_CONTACTS].setCounter(null, true, true);
        }
    }

    @Override
    public void onPause() {
        super.onPause();
        if (accountSwitchHint != null) {
            accountSwitchHint.hide();
        }
    }

    @Override
    public View createView(Context context) {
        super.createView(context);
        tabletLayout = false;
        searchTabContainer = null;

        final boolean separateSearchTab = MainTabsHelper.isSearchTabSeparate();
        final int mainTabsMargin = MainTabsHelper.getMainTabsMargin();
        final int tabsViewWidth = MainTabsHelper.getTabsViewWidth();

        tabsView = new MainTabsLayout(context, resourceProvider);
        tabsView.setClipChildren(false);
        final int paddingH = dp(mainTabsMargin + 4);
        final int paddingV = dp(MainTabsHelper.getTabsInnerPaddingVertical());
        tabsView.setPadding(paddingH, paddingV, paddingH, paddingV);
        tabsView.setMaxWidth(dp(tabsViewWidth));
        M3MainTabsHelper.applyTabsLayout(tabsView);
        MainTabsHelper.applyIosTabsLayout(tabsView);
        desu.inugram.helpers.theme.MainTabsV2Helper.applyTabsLayout(tabsView);

        final desu.inugram.helpers.menu.MainTabsMenuConfig.Item[] inu_items = desu.inugram.helpers.menu.MainTabsMenuConfig.Item.values();
        tabs = new GlassTabView[inu_items.length];
        for (desu.inugram.helpers.menu.MainTabsMenuConfig.Item item : inu_items) {
            tabs[item.getIndex()] = MainTabsHelper.createTab(context, resourceProvider, currentAccount, item);
        }
        MainTabsHelper.applyWidth(tabsView);
        final boolean[] searchLongPressHandled = {false};
        tabs[INDEX_SEARCH].setOnTouchListener((v, event) -> {
            if (event.getActionMasked() == MotionEvent.ACTION_DOWN) {
                searchLongPressHandled[0] = false;
            }
            return false;
        });
        tabs[INDEX_SEARCH].setOnLongClickListener(v -> {
            searchLongPressHandled[0] = true;
            Bundle args = new Bundle();
            args.putLong("user_id", UserConfig.getInstance(currentAccount).clientUserId);
            presentFragment(new ChatActivity(args));
            return true;
        });
        tabs[INDEX_CONTACTS].setOnLongClickListener(this::openContactsSelector);
        tabs[INDEX_CALLS].setOnLongClickListener(this::openCallsSelector);
        desu.inugram.helpers.LongPressDragMenuHelper.attach(tabs[INDEX_PROFILE], this::openAccountSelector);
        desu.inugram.helpers.LongPressDragMenuHelper.attach(tabs[INDEX_CHATS], v -> desu.inugram.helpers.dialogs.MainTabsHelper.openChatsLongPressMenu(this, v));

        tabsView.addTabToIgnoreClick(tabs[INDEX_CHATS]);
        tabsView.addTabToIgnoreClick(tabs[INDEX_CONTACTS]);
        tabsView.addTabToIgnoreClick(tabs[INDEX_PROFILE]);
        tabsView.addTabToIgnoreClick(tabs[INDEX_CALLS]);

        final int[] inu_visualOrder = MainTabsHelper.visualOrder();
        for (int inu_oi = 0; inu_oi < inu_visualOrder.length; inu_oi++) {
            final int index = inu_visualOrder[inu_oi];
            final GlassTabView view = tabs[index];

            final int position = indexToPosition(index);
            final int tabIndex = index;
            tabs[index].setOnClickListener(v -> {
                if (tabIndex == INDEX_PROFILE && MainTabsHelper.onProfileTabTap()) {
                    return;
                }
                if (viewPager.isManualScrolling() || viewPager.isTouch()) {
                    return;
                }

                if (MainTabsHelper.openShortcut(this, tabIndex)) return;

                if (tabIndex == INDEX_SEARCH) {
                    if (searchLongPressHandled[0]) {
                        searchLongPressHandled[0] = false;
                        return;
                    }
                    if (viewPager.getCurrentPosition() != MainTabsHelper.chatsPosition()) {
                        selectTab(MainTabsHelper.chatsPosition(), true);
                        viewPager.scrollToPosition(MainTabsHelper.chatsPosition());
                    }
                    if (dialogsActivity != null && dialogsActivity.searchItem != null) {
                        dialogsActivity.searchItem.performClick();
                    }
                    return;
                }

                if (MainTabsHelper.isIos()) {
                    view.inu_flashSelection();
                }
                if (viewPager.getCurrentPosition() == position) {
                    final BaseFragment fragment = getCurrentVisibleFragment();
                    if (fragment instanceof MainTabsActivity.TabFragmentDelegate) {
                        ((MainTabsActivity.TabFragmentDelegate) fragment).onParentScrollToTop();
                    }
                    return;
                }

                selectTab(position, true);
                viewPager.scrollToPosition(position);
            });

            if (index != INDEX_SEARCH || !separateSearchTab) {
                tabsView.addView(tabs[index]);
                tabsView.setViewVisible(view, MainTabsHelper.isEnabled(index), false);
            }
        }

        selectTab(viewPager.getCurrentPosition(), false);

        iBlur3SourceColor.setColor(getThemedColor(Theme.key_windowBackgroundWhite));

        final ViewPositionWatcher viewPositionWatcher = new ViewPositionWatcher(contentView);

        BlurredBackgroundDrawableViewFactory iBlur3FactoryGlass = new BlurredBackgroundDrawableViewFactory(
            iBlur3SourceTabGlass != null ? iBlur3SourceTabGlass : iBlur3SourceColor,
            iBlur3SourceTabFrosted != null ? iBlur3SourceTabFrosted : iBlur3SourceColor,
            iBlur3SourceColor);
        iBlur3FactoryGlass.setSourceRootView(viewPositionWatcher, contentView);
        iBlur3FactoryGlass.setLiquidGlassEffectAllowed(true);

        tabsViewBackground = iBlur3FactoryGlass.create(tabsView, BlurredBackgroundProviderImpl.inu_mainTabs(resourceProvider, MainTabsHelper.isIos()));
        tabsViewBackground.setRadius(dp(MainTabsHelper.getMainTabsHeight() / 2f));
        tabsViewBackground.setPadding(dp(mainTabsMargin - 0.334f));
        M3MainTabsHelper.applyTabsBackground(tabsViewBackground);
        tabsView.setBackground(M3MainTabsHelper.wrapTabsBackground(tabsViewBackground, this::inu_getChatsOwnTabsSpan));

        if (separateSearchTab) {
            searchTabContainer = new FrameLayout(context);
            searchTabContainer.setClipChildren(false);
            searchTabContainer.setClipToPadding(false);
            searchTabButton = new FrameLayout(context);
            searchTabButton.setClipChildren(false);
            searchTabButton.setClipToPadding(false);
            searchTabBackground = iBlur3FactoryGlass.create(searchTabButton, BlurredBackgroundProviderImpl.inu_mainTabs(resourceProvider, MainTabsHelper.isIos()));
            searchTabBackground.setRadius(dp(26));
            searchTabBackground.setPadding(dp(0.334f));
            searchTabButton.setBackground(searchTabBackground);
            searchTabIcon = new ImageView(context);
            searchTabIcon.setImageResource(R.drawable.outline_header_search);
            searchTabIcon.setPadding(dp(13), dp(13), dp(13), dp(13));
            searchTabIcon.setColorFilter(new PorterDuffColorFilter(Theme.getColor(Theme.key_glass_tabUnselected, resourceProvider), PorterDuff.Mode.SRC_IN));
            searchTabButton.addView(searchTabIcon, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT));
            searchTabButton.setClickable(true);
            searchTabButton.setContentDescription(getString(R.string.Search));
            searchTabButton.setOnClickListener(v -> tabs[INDEX_SEARCH].performClick());
            searchTabButton.setOnLongClickListener(v -> tabs[INDEX_SEARCH].performLongClick());
            searchTabContainer.addView(searchTabButton, LayoutHelper.createFrame(52, 52, Gravity.CENTER));
        }

        BlurredBackgroundDrawableViewFactory iBlur3FactoryFade = new BlurredBackgroundDrawableViewFactory(iBlur3SourceColor);
        iBlur3FactoryFade.setSourceRootView(viewPositionWatcher, contentView);

        fadeView = new FadeView(context);
        BlurredBackgroundWithFadeDrawable fadeDrawable = new BlurredBackgroundWithFadeDrawable(iBlur3FactoryFade.create(fadeView, null));
        fadeDrawable.setFadeHeight(dp(60), true);
        fadeView.setBackground(fadeDrawable);

        contentView.addView(fadeView, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, 0, Gravity.BOTTOM));
        desu.inugram.helpers.player.Md3PlayerHelper.attachMini(this, contentView);

        tabsViewWrapper = new FrameLayout(context) {
            @Override
            public boolean onTouchEvent(android.view.MotionEvent event) {
                if (MainTabsHelper.getHideFade()) return false;
                return super.onTouchEvent(event);
            }
        };
        tabsViewWrapper.setOnClickListener(v -> {});
        tabsBarContainer = new LinearLayout(context);
        tabsBarContainer.setOrientation(LinearLayout.HORIZONTAL);
        tabsBarContainer.setGravity(Gravity.CENTER_VERTICAL);
        tabsBarContainer.setClipChildren(false);
        tabsBarContainer.setClipToPadding(false);
        tabsBarContainer.setPadding(dp(2), 0, dp(2), 0);
        M3MainTabsHelper.applyTabsBar(tabsBarContainer);
        tabsBarContainer.addView(tabsView, desu.inugram.helpers.theme.MainTabsV2Helper.tabsLayoutParams(M3MainTabsHelper.tabsLayoutParams(new LinearLayout.LayoutParams(MainTabsHelper.getHasCustomWidth() ? LayoutHelper.WRAP_CONTENT : dp(tabsViewWidth), LayoutHelper.MATCH_PARENT))));
        if (searchTabContainer != null) {
            LinearLayout.LayoutParams searchParams = new LinearLayout.LayoutParams(dp(52), dp(52));
            searchParams.setMarginStart(-dp(Math.max(0, mainTabsMargin - 4)));
            searchParams.setMarginEnd(dp(4));
            searchParams.height = LayoutHelper.MATCH_PARENT;
            tabsBarContainer.addView(searchTabContainer, searchParams);
        }
        tabsBarContainer.addOnLayoutChangeListener((v, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom) -> repositionSearchButton());
        tabsViewWrapper.addView(tabsBarContainer, LayoutHelper.createFrame(M3MainTabsHelper.isEnabled() ? LayoutHelper.MATCH_PARENT : LayoutHelper.WRAP_CONTENT, MainTabsHelper.getMainTabsHeight() + MainTabsHelper.getMainTabsMargin() * 2, Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL));
        tabsViewWrapper.addOnLayoutChangeListener((v, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom) -> repositionSearchButton());
        tabsViewWrapper.setClipToPadding(false);
        M3MainTabsHelper.applyTabsWrapper(tabsViewWrapper);
        contentView.addView(tabsViewWrapper, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.BOTTOM));

        updateLayoutWrapper = new UpdateLayoutWrapper(context);
        contentView.addView(updateLayoutWrapper, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.BOTTOM));

        updateLayout = desu.inugram.InuConfig.NAVIGATION_DRAWER.getValue() ? null : ApplicationLoader.applicationLoaderInstance.takeUpdateLayout(getParentActivity(), updateLayoutWrapper);
        if (updateLayout != null) {
            updateLayout.updateAppUpdateViews(currentAccount, false);
        }

        updateLayout();
        checkUnreadCount(false);
        return contentView;
    }

    private void checkUnreadCount(boolean animated) {
        if (tabsView == null) {
            return;
        }

        desu.inugram.helpers.feed.FeedHelper.updateUnreadCounter(currentAccount, tabs[inu_INDEX_FEED], animated);
        tabs[INDEX_CHATS].setCounter(MainTabsHelper.chatsBadge(currentAccount), false, animated);
    }

    public boolean openContactsSelector(View anchor) {
        if (getContext() == null || getParentActivity() == null) return false;
        final ItemOptions o = ItemOptions.makeOptions(this, anchor);
        o.add(R.drawable.msg_contact_add, getString(R.string.NewContact), () -> {
            new NewContactBottomSheet(this, getContext()).show();
        });
        o.add(R.drawable.msg_calls, getString(R.string.VoipChatRecentCalls), () -> {
            Bundle args = new Bundle();
            args.putBoolean("needFinishFragment", false);
            presentFragment(new CallLogActivity(args));
        });
        o.setBlur(true);
        o.translate(0, -dp(4));
        o.setGravity(Gravity.LEFT);
        final android.graphics.drawable.Drawable bg = MainTabsHelper.createTabScrimBackground(anchor, getThemedColor(Theme.key_windowBackgroundWhite));
        o.setScrimViewBackground(bg);
        o.show();
        return true;
    }

    public boolean openCallsSelector(View anchor) {
        if (getContext() == null || getParentActivity() == null) return false;
        final ItemOptions o = ItemOptions.makeOptions(this, anchor);
        o.add(R.drawable.menu_call_create, getString(R.string.GroupCallCreate2), () -> CallLogActivity.openCreateCall(this));
        o.setBlur(true);
        o.translate(0, -dp(4));
        final android.graphics.drawable.Drawable bg = MainTabsHelper.createTabScrimBackground(anchor, getThemedColor(Theme.key_windowBackgroundWhite));
        o.setScrimViewBackground(bg);
        o.show();
        return true;
    }

    private Integer pendingFolderId;

    private boolean openFoldersSelector(View anchor) {
        if (getContext() == null || getParentActivity() == null) return false;
        final ArrayList<MessagesController.DialogFilter> filters = getMessagesController().getDialogFilters();
        if (filters == null || filters.size() <= 1) return false;

        final ItemOptions o = ItemOptions.makeOptions(this, anchor);
        for (int i = 0; i < filters.size(); i++) {
            final MessagesController.DialogFilter folder = filters.get(i);
            final ActionBarMenuSubItem folderItem = new ActionBarMenuSubItem(getParentActivity(), 2, false, false, getResourceProvider());
            folderItem.setPadding(dp(18), 0, dp(18), 0);
            CharSequence title = folder.isDefault() ? getString(R.string.FilterAllChats) : folder.name;
            title = Emoji.replaceEmoji(title, folderItem.getTextView().getPaint().getFontMetricsInt(), false);
            if (!folder.isDefault()) {
                title = MessageObject.replaceAnimatedEmoji(title, folder.entities, folderItem.getTextView().getPaint().getFontMetricsInt());
            }
            final int unreadCount = folder.isDefault()
                    ? MessagesStorage.getInstance(currentAccount).getMainUnreadCount()
                    : folder.unreadCount;
            if (unreadCount > 0) {
                final SpannableStringBuilder titleWithCounter = new SpannableStringBuilder(title);
                final int counterStart = titleWithCounter.length();
                titleWithCounter.append(String.valueOf(unreadCount));
                titleWithCounter.setSpan(
                        new FolderCounterSpan(unreadCount, hasUnmutedUnreadDialogs(folder)),
                        counterStart,
                        titleWithCounter.length(),
                        Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                );
                title = titleWithCounter;
                folderItem.setContentDescription(
                        TextUtils.concat(
                                folder.isDefault() ? getString(R.string.FilterAllChats) : folder.name,
                                "\n",
                                LocaleController.formatPluralString("AccDescrUnreadCount", unreadCount)
                        )
                );
            }
            folderItem.setEmojiCacheType(folder.title_noanimate ? AnimatedEmojiDrawable.CACHE_TYPE_NOANIMATE_FOLDER : AnimatedEmojiDrawable.CACHE_TYPE_MESSAGES);
            final int color = getMessagesController().folderTags ? folder.color : -1;
            folderItem.setTextAndIcon(title, 0, new FolderDrawable(getContext(), R.drawable.msg_folders, color));
            folderItem.getTextView().setEmojiColor(getThemedColor(Theme.key_featuredStickers_addButton));
            folderItem.setMinimumWidth(160);
            folderItem.setOnClickListener(e -> {
                o.dismiss();
                openFolder(folder.id);
            });
            o.addView(folderItem, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        }
//        o.setBlur(true);
        o.translate(-dp(8), -dp(4));
        o.setMaxHeight(dp(400));
        final android.graphics.drawable.Drawable bg = MainTabsHelper.createTabScrimBackground(anchor, getThemedColor(Theme.key_windowBackgroundWhite));
        o.setScrimViewBackground(bg);
        o.setGravity(Gravity.LEFT);
        o.show();

        return true;
    }

    private boolean hasUnmutedUnreadDialogs(MessagesController.DialogFilter folder) {
        final MessagesController messagesController = getMessagesController();
        final ArrayList<TLRPC.Dialog> dialogs = folder.isDefault()
                ? messagesController.getDialogs(0)
                : messagesController.getAllDialogs();
        for (int i = 0; i < dialogs.size(); i++) {
            final TLRPC.Dialog dialog = dialogs.get(i);
            if (!folder.isDefault()) {
                long dialogId = dialog.id;
                if (DialogObject.isEncryptedDialog(dialogId)) {
                    final TLRPC.EncryptedChat encryptedChat = messagesController.getEncryptedChat(DialogObject.getEncryptedChatId(dialogId));
                    if (encryptedChat != null) {
                        dialogId = encryptedChat.user_id;
                    }
                }
                if (!folder.includesDialog(getAccountInstance(), dialogId, dialog)) {
                    continue;
                }
            }
            if ((messagesController.getDialogUnreadCount(dialog) > 0 || dialog.unread_mark)
                    && !messagesController.isDialogMuted(dialog.id, 0)) {
                return true;
            }
        }
        return false;
    }

    private class FolderCounterSpan extends ReplacementSpan {

        private static final float HEIGHT_DP = 17.333f;
        private final String count;
        private final boolean hasUnmutedUnreadDialogs;
        private final TextPaint textPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
        private final Paint backgroundPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final float counterWidth;

        FolderCounterSpan(int count, boolean hasUnmutedUnreadDialogs) {
            this.count = String.valueOf(count);
            this.hasUnmutedUnreadDialogs = hasUnmutedUnreadDialogs;
            textPaint.setTextSize(AndroidUtilities.dpf2(11));
            textPaint.setTypeface(AndroidUtilities.bold());
            counterWidth = Math.max(dp(HEIGHT_DP - 10), textPaint.measureText(this.count)) + dp(10);
        }

        @Override
        public int getSize(@NonNull Paint paint, CharSequence text, int start, int end, @Nullable Paint.FontMetricsInt fm) {
            return (int) Math.ceil(dp(5) + counterWidth);
        }

        @Override
        public void draw(@NonNull Canvas canvas, CharSequence text, int start, int end, float x, int top, int y, int bottom, @NonNull Paint paint) {
            final float left = x + dp(5);
            final float centerY = (top + bottom) / 2f + dp(1);
            final float halfHeight = dp(HEIGHT_DP) / 2f;
            backgroundPaint.setColor(getThemedColor(
                hasUnmutedUnreadDialogs ?
                    Theme.key_featuredStickers_addButton :
                    Theme.key_chats_tabUnreadUnactiveBackground
            ));
            textPaint.setColor(getThemedColor(Theme.key_actionBarDefault));
            AndroidUtilities.rectTmp.set(left, centerY - halfHeight, left + counterWidth, centerY + halfHeight);
            canvas.drawRoundRect(AndroidUtilities.rectTmp, halfHeight, halfHeight, backgroundPaint);
            final Paint.FontMetrics fontMetrics = textPaint.getFontMetrics();
            final float baseline = centerY - (fontMetrics.ascent + fontMetrics.descent) / 2f;
            canvas.drawText(count, left + (counterWidth - textPaint.measureText(count)) / 2f, baseline, textPaint);
        }
    }

    private void openFolder(int folderId) {
        if (viewPager.getCurrentPosition() == MainTabsHelper.chatsPosition() && dialogsActivity != null) {
            dialogsActivity.scrollToFolder(folderId);
        } else {
            if (dialogsActivity == null) {
                prepareDialogsActivity(null);
            }
            pendingFolderId = folderId;
            selectTab(MainTabsHelper.chatsPosition(), true);
            viewPager.scrollToPosition(MainTabsHelper.chatsPosition());
        }
    }

    public ItemOptions openAccountSelector(View button) {
        final ArrayList<Integer> accountNumbers = new ArrayList<>();

        accountNumbers.clear();
        for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
            if (UserConfig.getInstance(a).isClientActivated() && !desu.inugram.helpers.security.PasscodeHelper.isAccountHidden(a)) {
                accountNumbers.add(a);
            }
        }
        desu.inugram.helpers.dialogs.AccountOrderHelper.sort(accountNumbers);

        ItemOptions o = ItemOptions.makeOptions(this, button);
        if (UserConfig.getActivatedAccountsCount() < UserConfig.MAX_ACCOUNT_COUNT) {
            o.add(R.drawable.msg_addbot, getString(R.string.AddAccount), () -> {
                int freeAccounts = 0;
                Integer availableAccount = null;
                for (int a = UserConfig.MAX_ACCOUNT_COUNT - 1; a >= 0; a--) {
                    if (!UserConfig.getInstance(a).isClientActivated()) {
                        freeAccounts++;
                        if (availableAccount == null) {
                            availableAccount = a;
                        }
                    }
                }
                if (!UserConfig.hasPremiumOnAccounts()) {
                    freeAccounts -= (UserConfig.MAX_ACCOUNT_COUNT - UserConfig.MAX_ACCOUNT_DEFAULT_COUNT);
                }
                if (freeAccounts > 0 && availableAccount != null) {
                    presentFragment(new LoginActivity(availableAccount));
                } else if (!UserConfig.hasPremiumOnAccounts()) {
                    showDialog(new LimitReachedBottomSheet(this, getContext(), TYPE_ACCOUNTS, currentAccount, null));
                }
            });
        }

        if (BuildConfig.DEBUG_PRIVATE_VERSION) {
            o.add(R.drawable.menu_feature_paid, "Test", () -> presentFragment(new NestedRecyclerCoordinatorTestActivity()));
        }

        if (accountNumbers.size() > 0) {
            if (o.getItemsCount() > 0) o.addGap();
            for (int acc : accountNumbers) {
                final int account = acc;
                final View btn = accountView(acc, currentAccount == acc);
                btn.setOnClickListener(v -> {
                    if (currentAccount == account) return;
                    o.dismiss();
                    if (LaunchActivity.instance != null) {
                        LaunchActivity.instance.switchToAccount(account, true);
                    }
                });
                o.addView(btn, LayoutHelper.createLinear(230, 48));
            }
        }

        o.setBlur(true);
        o.translate(0, -dp(4));
        final android.graphics.drawable.Drawable bg = MainTabsHelper.createTabScrimBackground(button, getThemedColor(Theme.key_windowBackgroundWhite));
        o.setScrimViewBackground(bg);

        HintsController.Hint.AccountSwitchHint.doNotShowAgain();

        return o;
    }

    public LinearLayout accountView(int account, boolean selected) {
        final LinearLayout btn = new LinearLayout(getContext());
        btn.setOrientation(LinearLayout.HORIZONTAL);
        ThemeBind.selectorBackground(btn, Theme.createRadSelectorDrawable(getThemedColor(Theme.key_listSelector), 0, 0), null, ThemeBind.of(Theme.key_listSelector), getResourceProvider());

        final TLRPC.User user = UserConfig.getInstance(account).getCurrentUser();

        final AvatarDrawable avatarDrawable = new AvatarDrawable();
        avatarDrawable.setInfo(user);

        final FrameLayout avatarContainer = new FrameLayout(getContext()) {
            private final Paint selectedPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
            @Override
            protected void dispatchDraw(@NonNull Canvas canvas) {
                if (selected) {
                    selectedPaint.setStyle(Paint.Style.STROKE);
                    selectedPaint.setStrokeWidth(dp(1.33f));
                    selectedPaint.setColor(getThemedColor(Theme.key_featuredStickers_addButton));
                    canvas.drawCircle(getWidth() / 2.0f, getHeight() / 2.0f, dp(16), selectedPaint);
                }
                super.dispatchDraw(canvas);
            }
        };
        btn.addView(avatarContainer, LayoutHelper.createLinear(34, 34, Gravity.CENTER_VERTICAL, 12, 0, 0, 0));

        final BackupImageView avatarView = new BackupImageView(getContext());
        if (selected) {
            avatarView.setScaleX(0.833f);
            avatarView.setScaleY(0.833f);
        }
        avatarView.setRoundRadius(dp(16));
        avatarView.getImageReceiver().setCurrentAccount(account);
        avatarView.setForUserOrChat(user, avatarDrawable);
        avatarContainer.addView(avatarView, LayoutHelper.createLinear(32, 32, Gravity.CENTER, 1, 1, 1, 1));

        final TextView textView = new TextView(getContext());
        textView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 16);
        ThemeBind.textColor(textView, Theme.key_dialogTextBlack, getResourceProvider());
        textView.setText(Emoji.replaceEmoji(UserObject.getUserName(user), textView.getPaint().getFontMetricsInt(), false));
        textView.setMaxLines(2);
        textView.setEllipsize(TextUtils.TruncateAt.END);
        NotificationCenter.listenEmojiLoading(textView);
        btn.addView(textView, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f, Gravity.CENTER_VERTICAL, 13, 0, 14, 0));

        return btn;
    }

    @Override
    protected void onViewPagerScrollEnd() {
        if (tabsView != null) {
            selectTab(viewPager.getCurrentPosition(), true);
            setGestureSelectedOverride(0, false);
        }
        blur3_invalidateBlur();

        if (viewPager != null) {
            final int currentPosition = viewPager.getCurrentPosition();
            final int profile = MainTabsHelper.indexToPosition(INDEX_PROFILE);
            if (currentPosition != profile) {
                dropFragmentAtPosition(profile);
            }
            if (currentPosition != MainTabsHelper.chatsPosition() && dialogsActivity != null) {
                dialogsActivity.inu_setMainTabsScrollHidden(false);
            }
            if (pendingFolderId != null && currentPosition == MainTabsHelper.chatsPosition() && dialogsActivity != null) {
                dialogsActivity.scrollToFolder(pendingFolderId);
                pendingFolderId = null;
            }
        }

    }

    @Override
    protected void onViewPagerTabAnimationUpdate(boolean manual) {
        final boolean isDragByGesture = !manual;

        if (tabsView != null) {
            final float position = viewPager.getPositionAnimated();
            setGestureSelectedOverride(position, isDragByGesture);
            if (isDragByGesture) {
                selectTab(Math.round(position), true);
            }
        }

        if (MainTabsHelper.isHideOnScroll()) {
            checkUi_tabsPosition();
        }
        checkUi_fadeView();
        blur3_invalidateBlur();
        contentView.invalidate();
    }


    @Override
    protected int getFragmentsCount() {
        return MainTabsHelper.getFragmentsCount();
    }

    @Override
    protected int getStartPosition() {
        return MainTabsHelper.startPosition();
    }

    private DialogsActivity dialogsActivity;

    @Override
    public boolean onBackPressed(boolean invoked) {
        final boolean result = super.onBackPressed(invoked);
        if (result) {
            final int startPosition = getStartPosition();
            if (viewPager.getCurrentPosition() != startPosition) {
                if (invoked) {
                    viewPager.scrollToPosition(startPosition);
                }
                return false;
            }
        }
        return result;
    }

    public DialogsActivity prepareDialogsActivity(Bundle bundle) {
        if (bundle == null) {
            bundle = new Bundle();
        }

        bundle.putBoolean("hasMainTabs", true);
        dialogsActivity = new DialogsActivity(bundle);
        dialogsActivity.setMainTabsActivityController(new MainTabsActivityControllerImpl());
        putFragmentAtPosition(MainTabsHelper.chatsPosition(), dialogsActivity);
        return dialogsActivity;
    }

    @Override
    protected BaseFragment createBaseFragmentAt(int position) {
        final int index = MainTabsHelper.indexAtPosition(position);
        if (index == INDEX_CONTACTS) {
            Bundle args = new Bundle();
            args.putBoolean("needPhonebook", true);
            args.putBoolean("needFinishFragment", false);
            args.putBoolean("hasMainTabs", true);
            return new ContactsActivity(args);
        } else if (index == INDEX_SETTINGS) {
            Bundle args = new Bundle();
            args.putBoolean("hasMainTabs", true);
            return new SettingsActivity(args);
        } else if (index == INDEX_CALLS) {
            Bundle args = new Bundle();
            args.putBoolean("needFinishFragment", false);
            args.putBoolean("hasMainTabs", true);
            return new CallLogActivity(args);
        } else if (index == INDEX_CHATS) {
            Bundle args = new Bundle();
            args.putBoolean("hasMainTabs", true);
            dialogsActivity = new DialogsActivity(args);
            dialogsActivity.setMainTabsActivityController(new MainTabsActivityControllerImpl());
            return dialogsActivity;
        } else if (index == inu_INDEX_FEED) {
            return prepareTabFragment(new desu.inugram.ui.feed.FeedActivity(desu.inugram.helpers.feed.FeedScope.Global.INSTANCE, true));
        } else if (index == inu_INDEX_PLUGINS) {
            return prepareTabFragment(MainTabsHelper.createPluginsTab());
        } else if (index == pn_INDEX_REELS) {
            return prepareTabFragment(desu.inugram.helpers.privatenet.PnReels.createTab());
        } else if (index == pn_INDEX_NOTIFS) {
            return prepareTabFragment(desu.inugram.helpers.privatenet.PnReels.createNotificationsTab());
        } else if (index == pn_INDEX_EXPLORE) {
            return prepareTabFragment(desu.inugram.helpers.privatenet.PnExplore.createTab());
        } else if (index == INDEX_PROFILE) {
            Bundle args = new Bundle();
            args.putLong("user_id", UserConfig.getInstance(currentAccount).getClientUserId());
            args.putBoolean("my_profile", true);
            // args.putBoolean("expandPhoto", true);
            args.putBoolean("hasMainTabs", true);
            return new ProfileActivity(args);
        }
        return null;
    }

    public DialogsActivity getDialogsActivity() {
        return dialogsActivity;
    }

    @Override
    public void onActivityResultFragment(int requestCode, int resultCode, Intent data) {
        super.onActivityResultFragment(requestCode, resultCode, data);
        final BaseFragment fragment = getCurrentVisibleFragment();
        if (fragment != null && (MainTabsHelper.indexAtPosition(viewPager.getCurrentPosition()) == inu_INDEX_PLUGINS || MainTabsHelper.indexAtPosition(viewPager.getCurrentPosition()) == pn_INDEX_REELS)) {
            fragment.onActivityResultFragment(requestCode, resultCode, data);
        }
    }

    /* */

    public GlassTabView[] tabs;

    public void selectTab(int position, boolean animated) {
        for (int a = 0; a < tabs.length; a++) {
            GlassTabView tab = tabs[a];
            tab.setSelected(indexToPosition(a) == position, animated);
        }
    }

    public void inu_openChatsAtFilter(int filterIndex) {
        if (viewPager.getCurrentPosition() != MainTabsHelper.chatsPosition()) {
            selectTab(MainTabsHelper.chatsPosition(), true);
            viewPager.scrollToPosition(MainTabsHelper.chatsPosition());
        }
        if (dialogsActivity != null) {
            dialogsActivity.inu_setActiveFilter(filterIndex);
        }
    }

    public void setGestureSelectedOverride(float animatedPosition, boolean allow) {
        for (int index = 0; index < tabs.length; index++) {
            final int position = indexToPosition(index);
            final float visibility = Math.max(0, 1f - Math.abs(position - animatedPosition));
            tabs[index].setGestureSelectedOverride(visibility, allow);
        }
        tabsView.invalidate();
    }


    /* * */

    public interface TabFragmentDelegate {
        default boolean canParentTabsSlide(MotionEvent ev, boolean forward) {
            return false;
        }

        default void onParentScrollToTop() {

        }

        default void onParentTabAppear() {

        }

        default GlassSourceRenderNode getGlassSource() {
            return null;
        }

        default GlassSourceRenderNode getFrostedGlassSource() {
            return null;
        }

        default void onParentBecomeFullyVisible() {

        }

        default void setParentTabsGlassInvalidationCallback(Runnable callback) {

        }
    }

    private <T extends BaseFragment> T prepareTabFragment(T fragment) {
        if (fragment instanceof TabFragmentDelegate) {
            ((TabFragmentDelegate) fragment).setParentTabsGlassInvalidationCallback(this::invalidateTabsGlass);
        }
        return fragment;
    }

    @Override
    public void onBecomeFullyVisible() {
        super.onBecomeFullyVisible();
        final BaseFragment fragment = getCurrentVisibleFragment();
        if (fragment instanceof TabFragmentDelegate) {
            ((TabFragmentDelegate) fragment).onParentBecomeFullyVisible();
        }
    }

    @Override
    protected boolean canScrollForward(MotionEvent ev) {
        return canScrollInternal(ev, true);
    }

    @Override
    protected boolean canScrollBackward(MotionEvent ev) {
        return canScrollInternal(ev, false);
    }

    private boolean canScrollInternal(MotionEvent ev, boolean forward) {
        if (MainTabsHelper.isHidden()) return false;
        final BaseFragment fragment = getCurrentVisibleFragment();
        if (fragment instanceof TabFragmentDelegate) {
            final TabFragmentDelegate delegate = (TabFragmentDelegate) fragment;
            return delegate.canParentTabsSlide(ev, forward);

        }

        return false;
    }


    /* * */

    private int navigationBarHeight;
    private int insetLeft;
    private int insetRight;

    @NonNull
    @Override
    protected WindowInsetsCompat onApplyWindowInsets(@NonNull View v, @NonNull WindowInsetsCompat insets) {
        final Insets systemInsets = AndroidUtilities.getDefaultWindowInsets(insets, false);

        insetLeft = systemInsets.left;
        insetRight = systemInsets.right;

        navigationBarHeight = systemInsets.bottom;
        final boolean isUpdateLayoutVisible = updateLayoutWrapper.isUpdateLayoutVisible();
        final int updateLayoutHeight = isUpdateLayoutVisible ? dp(UpdateLayoutWrapper.HEIGHT) : 0;
        updateLayoutWrapper.setPadding(0, 0, 0, navigationBarHeight);

        ViewGroup.MarginLayoutParams lp;
        {
            int height = navigationBarHeight + updateLayoutHeight;
            if (!MainTabsHelper.isHidden()) height += dp(MainTabsHelper.getMainTabsHeightWithMargins());
            lp = (ViewGroup.MarginLayoutParams) fadeView.getLayoutParams();
            if (lp.height != height) {
                lp.height = height;
                fadeView.setLayoutParams(lp);
            }
        }
        {
            int bottomMargin = isUpdateLayoutVisible ? (navigationBarHeight + updateLayoutHeight) : 0;
            if (tabletLayout) {
                bottomMargin = Math.max(bottomMargin, navigationBarHeight + dp(DialogsActivity.MAIN_TABS_HEIGHT_WITH_MARGINS));
            }
            lp = (ViewGroup.MarginLayoutParams) viewPager.getLayoutParams();
            if (lp.bottomMargin != bottomMargin || lp.leftMargin != systemInsets.left || lp.rightMargin != systemInsets.right) {
                lp.leftMargin = systemInsets.left;
                lp.rightMargin = systemInsets.right;
                lp.bottomMargin = bottomMargin;
                viewPager.setLayoutParams(lp);
            }
        }

        if (!M3MainTabsHelper.applyTabsInsets(tabsViewWrapper, tabsView, systemInsets.left, systemInsets.right, navigationBarHeight)) {
            final int iosSidePadding = MainTabsHelper.getIosSidePaddingExtra();
            tabsViewWrapper.setPadding(systemInsets.left + iosSidePadding, 0, systemInsets.right + iosSidePadding, navigationBarHeight + MainTabsHelper.getBottomLiftPx());
        } else {
            ViewGroup.LayoutParams barLp = tabsBarContainer.getLayoutParams();
            final int barHeight = dp(MainTabsHelper.getMainTabsHeight()) + navigationBarHeight;
            if (barLp.height != barHeight) {
                barLp.height = barHeight;
                tabsBarContainer.setLayoutParams(barLp);
            }
            if (searchTabContainer != null) {
                searchTabContainer.setPadding(0, 0, 0, navigationBarHeight);
                ViewGroup.LayoutParams searchLp = searchTabContainer.getLayoutParams();
                if (searchLp.height != barHeight) {
                    searchLp.height = barHeight;
                    searchTabContainer.setLayoutParams(searchLp);
                }
            }
        }
        repositionSearchButton();

        final WindowInsetsCompat consumed = isUpdateLayoutVisible ?
            insets.inset(0, 0, 0, navigationBarHeight) : insets;

        checkUi_tabsPosition();
        checkUi_fadeView();

        return super.onApplyWindowInsets(v, consumed);
    }

    @Override
    public void didReceivedNotification(int id, int account, Object... args) {
        if (id == NotificationCenter.notificationsCountUpdated || id == NotificationCenter.updateInterfaces) {
            checkUnreadCount(fragmentView != null && fragmentView.isAttachedToWindow());
        } else if (id == NotificationCenter.appUpdateLoading) {
            if (updateLayout != null) {
                updateLayout.updateFileProgress(null);
                updateLayout.updateAppUpdateViews(currentAccount, true);
            }
        } else if (id == NotificationCenter.fileLoaded) {
            String path = (String) args[0];
            if (SharedConfig.isAppUpdateAvailable()) {
                String name = FileLoader.getAttachFileName(SharedConfig.pendingAppUpdate.document);
                if (name.equals(path) && updateLayout != null) {
                    updateLayout.updateAppUpdateViews(currentAccount, true);
                }
            }
        } else if (id == NotificationCenter.fileLoadFailed) {
            String path = (String) args[0];
            if (SharedConfig.isAppUpdateAvailable()) {
                String name = FileLoader.getAttachFileName(SharedConfig.pendingAppUpdate.document);
                if (name.equals(path) && updateLayout != null) {
                    updateLayout.updateAppUpdateViews(currentAccount, true);
                }
            }
        } else if (id == NotificationCenter.fileLoadProgressChanged) {
            if (updateLayout != null) {
                updateLayout.updateFileProgress(args);
            }
        } else if (id == NotificationCenter.appUpdateAvailable) {
            if (updateLayout != null && LaunchActivity.instance != null) {
                updateLayout.updateAppUpdateViews(currentAccount, LaunchActivity.instance.getMainFragmentsStackSize() == 1);
            }
        } else if (id == NotificationCenter.needSetDayNightTheme) {
            clearAllHiddenFragments();
        } else if (id == NotificationCenter.mainUserInfoChanged) {
            if (tabs != null && tabs[INDEX_PROFILE] != null) {
                tabs[INDEX_PROFILE].updateUserAvatar(currentAccount);
            }
        } else if (id == NotificationCenter.contactsPermissionBadgeCheck) {
            checkContactsTabBadge();
        }
    }

    private NotificationCenter.ObserversGroup observersGroup;

    @Override
    public boolean onFragmentCreate() {
        observersGroup = NotificationCenter.getInstance(currentAccount)
            .createObserversGroup(this)
            .add(NotificationCenter.fileLoaded)
            .add(NotificationCenter.fileLoadProgressChanged)
            .add(NotificationCenter.fileLoadFailed)
            .add(NotificationCenter.notificationsCountUpdated)
            .add(NotificationCenter.updateInterfaces)
            .add(NotificationCenter.mainUserInfoChanged)
            .add(NotificationCenter.contactsPermissionBadgeCheck)
            .addGlobal(NotificationCenter.appUpdateAvailable)
            .addGlobal(NotificationCenter.appUpdateLoading)
            .addGlobal(NotificationCenter.needSetDayNightTheme);

        return super.onFragmentCreate();
    }

    @Override
    public void onFragmentDestroy() {
        Bulletin.removeDelegate(this);
        Bulletin.removeDelegate(contentView);

        if (observersGroup != null) {
            observersGroup.removeAllObservers();
            observersGroup = null;
        }

        super.onFragmentDestroy();
    }

    @Override
    public void onFactorChanged(int id, float factor, float fraction, FactorAnimator callee) {
        if (id == ANIMATOR_ID_TABS_VISIBLE) {
            checkUi_tabsPosition();
            checkUi_fadeView();
        }
    }

    private final RectF inu_tabsRect = new RectF();

    private boolean inu_getChatsOwnTabsSpan(RectF out) {
        if (dialogsActivity == null || dialogsActivity.fragmentView == null || !dialogsActivity.inu_drawsMainTabsBackground()) {
            return false;
        }
        if (!ViewPositionWatcher.computeRectInParent(dialogsActivity.fragmentView, contentView, out) || !ViewPositionWatcher.computeRectInParent(tabsView, contentView, inu_tabsRect)) {
            return false;
        }
        out.offset(-inu_tabsRect.left, -inu_tabsRect.top);
        return true;
    }

    private float inu_getTabsVisibleFactor() {
        final float visible = animatorTabsVisible.getFloatValue();
        if (dialogsActivity == null || viewPager == null) {
            return visible;
        }
        return visible * (1f - dialogsActivity.inu_getMainTabsScrollHiddenFactor() * viewPager.getPositionVisibility(MainTabsHelper.chatsPosition()));
    }

    private void inu_checkUi_tabsDivider() {
        if (viewPager == null || tabsViewWrapper == null) {
            return;
        }
        tabsView.invalidate();
        final float strip = dialogsActivity != null ? dialogsActivity.inu_getClassicBottomFilterTabsVisibility() : 0f;
        M3MainTabsHelper.setTabsDividerAlpha(tabsViewWrapper, (1f - strip * viewPager.getPositionVisibility(MainTabsHelper.chatsPosition())) * inu_getTabsVisibleFactor());
    }

    private void checkUi_fadeView() {
        inu_checkUi_tabsDivider();
        if (viewPager != null && updateLayoutWrapper != null) desu.inugram.helpers.player.Md3PlayerHelper.layoutMini(this, navigationBarHeight, updateLayoutWrapper.isUpdateLayoutVisible(), animatorTabsVisible.getFloatValue(), viewPager.getPositionAnimated());
        if (viewPager == null || fadeView == null || MainTabsHelper.isHidden()) {
            return;
        }
        if (MainTabsHelper.getHideFade()) {
            fadeView.setVisibility(View.GONE);
            return;
        }

        final float animatedPosition = viewPager.getPositionAnimated();
        final float isProfile = 1f - MathUtils.clamp(Math.abs(MainTabsHelper.indexToPosition(INDEX_PROFILE) - animatedPosition), 0, 1);
        final float hide = 1f - AndroidUtilities.getNavigationBarThirdButtonsFactor(0, 1f, navigationBarHeight);
        float alpha = (1f - isProfile * hide) * inu_getTabsVisibleFactor();
        if (tabletLayout) {
            alpha = 0.0f;
        }

        fadeView.setAlpha(alpha);
        fadeView.setTranslationY(isProfile * dp(48));
        fadeView.setVisibility(alpha > 0 ? View.VISIBLE : View.GONE);
    }

    private void checkUi_tabsPosition() {
        if (tabsView == null) return;
        if (MainTabsHelper.isHidden()) {
            tabsViewWrapper.setVisibility(View.GONE);
            if (tabsBarContainer != null) tabsBarContainer.setVisibility(View.GONE);
            fadeView.setVisibility(View.GONE);
            return;
        }
        final boolean isUpdateLayoutVisible = updateLayoutWrapper.isUpdateLayoutVisible();
        final int updateLayoutHeight = isUpdateLayoutVisible ? dp(UpdateLayoutWrapper.HEIGHT) : 0;
        final int normalY = -(updateLayoutHeight);
        final int hiddenY = normalY + dp(MainTabsHelper.isCompact() ? 30 : 40);

        final float factor = inu_getTabsVisibleFactor();
        final float scale = lerp(0.85f, 1f, factor);

        tabsViewWrapper.setTranslationY(lerp(hiddenY, normalY, factor));
        tabsView.setClickable(factor > 0);
        tabsView.setEnabled(factor > 0);
        tabsView.setAlpha(factor);
        tabsView.setVisibility(factor > 0 ? View.VISIBLE : View.GONE);
        if (searchTabContainer != null) {
            searchTabButton.setClickable(factor > 0);
            searchTabButton.setEnabled(factor > 0);
            searchTabContainer.setAlpha(factor);
            searchTabContainer.setVisibility(factor > 0 ? View.VISIBLE : View.GONE);
        }
    }

    private void repositionSearchButton() {
        if (tabsView == null || tabsViewWrapper == null || tabsBarContainer == null) return;
        if (M3MainTabsHelper.isEnabled()) {
            tabsBarContainer.setTranslationX(0f);
            return;
        }
        final ViewGroup.LayoutParams baseTabsLp = tabsView.getLayoutParams();
        if (!(baseTabsLp instanceof LinearLayout.LayoutParams)) return;
        final LinearLayout.LayoutParams tabsLp = (LinearLayout.LayoutParams) baseTabsLp;
        final int wrapperWidth = tabsViewWrapper.getWidth() - tabsViewWrapper.getPaddingLeft() - tabsViewWrapper.getPaddingRight();
        if (wrapperWidth <= 0) return;
        final boolean showSearch = searchTabContainer != null && searchTabContainer.getVisibility() != View.GONE;
        final int searchWidth = showSearch ? searchTabContainer.getLayoutParams().width : 0;
        final int searchStartMargin = showSearch ? -dp(Math.max(0, MainTabsHelper.getMainTabsMargin() - 4)) : 0;
        final int searchEndMargin = showSearch ? dp(4) : 0;
        final int containerPadding = tabsBarContainer.getPaddingLeft() + tabsBarContainer.getPaddingRight();
        final int outerInset = dp(Math.min(DialogsActivity.MAIN_TABS_MARGIN, 6));
        final int availableWidth = Math.max(0, wrapperWidth - containerPadding - searchWidth - searchStartMargin - searchEndMargin - outerInset * 2);
        final int tabsWidth = tabsView.inu_widthMode != 0 ? availableWidth : Math.min(dp(MainTabsHelper.getTabsViewWidth()), availableWidth);
        if (tabsLp.width != tabsWidth) {
            tabsLp.width = tabsWidth;
            tabsView.setLayoutParams(tabsLp);
        }
        if (showSearch) {
            final int backgroundPadding = dp(MainTabsHelper.getMainTabsMargin() - 0.334f);
            final int leftVisualPadding = tabsBarContainer.getPaddingLeft() + backgroundPadding;
            final int rightVisualPadding = tabsBarContainer.getPaddingRight() + searchEndMargin;
            tabsBarContainer.setTranslationX((rightVisualPadding - leftVisualPadding) / 2f);
        } else {
            tabsBarContainer.setTranslationX(0f);
        }
    }

    @Override
    public ArrayList<ThemeDescription> getThemeDescriptions() {
        ArrayList<ThemeDescription> themeDescriptions = super.getThemeDescriptions();

        ThemeDescription.ThemeDescriptionDelegate cellDelegate = this::blur3_updateColors;
        themeDescriptions.add(new ThemeDescription(null, 0, null, null, null, cellDelegate, Theme.key_glass_tabUnselected));

        return themeDescriptions;
    }

    /* * */

    private class MainTabsActivityControllerImpl implements MainTabsActivityController {
        @Override
        public void setTabsVisible(boolean visible) {
            animatorTabsVisible.setValue(visible, true);
        }

        @Override
        public void inu_onBottomFilterTabsChanged() {
            inu_checkUi_tabsDivider();
        }

        @Override
        public void inu_onTabsScrollHiddenChanged() {
            checkUi_tabsPosition();
            checkUi_fadeView();
        }
    }


    /* Slide */

    @Override
    public boolean canBeginSlide() {
        final BaseFragment fragment = getCurrentVisibleFragment();
        return fragment != null && fragment.canBeginSlide();
    }

    @Override
    public void onBeginSlide() {
        super.onBeginSlide();
        final BaseFragment fragment = getCurrentVisibleFragment();
        if (fragment != null) {
            fragment.onBeginSlide();
        }
    }

    @Override
    public void onSlideProgress(boolean isOpen, float progress) {
        final BaseFragment fragment = getCurrentVisibleFragment();
        if (fragment != null) {
            fragment.onSlideProgress(isOpen, progress);
        }
    }

    @Override
    public Animator getCustomSlideTransition(boolean topFragment, boolean backAnimation, float distanceToMove) {
        final BaseFragment fragment = getCurrentVisibleFragment();
        return fragment != null ? fragment.getCustomSlideTransition(topFragment, backAnimation, distanceToMove) : null;
    }

    @Override
    public void prepareFragmentToSlide(boolean topFragment, boolean beginSlide) {
        final BaseFragment fragment = getCurrentVisibleFragment();
        if (fragment != null) {
            fragment.prepareFragmentToSlide(topFragment, beginSlide);
        }
    }


    private HintView2 accountSwitchHint;
    private boolean accountSwitchHintShown;

    private void showAccountChangeHint() {
        if (accountSwitchHintShown || MainTabsHelper.isHidden()) return;

        if (accountSwitchHint == null && HintsController.Hint.AccountSwitchHint.show()) {
            AndroidUtilities.runOnUIThread(() -> {
                if (getContext() == null || tabs == null) return;

                final View v = tabs[INDEX_PROFILE];
                final float translate = (contentView.getWidth() - ((tabsView.getX() + v.getX()) + v.getWidth()) + v.getWidth() / 2f) / AndroidUtilities.density;

                accountSwitchHint = new HintView2(getContext(), HintView2.DIRECTION_BOTTOM);
                accountSwitchHint.setTranslationY(-navigationBarHeight + dp(4));
                accountSwitchHint.setPadding(dp(7.33f), 0, dp(7.33f), 0);
                accountSwitchHint.setMultilineText(false);
                accountSwitchHint.setCloseButton(true);
                accountSwitchHint.setText(getString(R.string.SwitchAccountHint));
                accountSwitchHint.setJoint(1, -translate + 7.33f);
                contentView.addView(accountSwitchHint, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, 100, Gravity.BOTTOM | Gravity.FILL_HORIZONTAL, 0, 0, 0, DialogsActivity.MAIN_TABS_HEIGHT_WITH_MARGINS));
                accountSwitchHint.setOnHiddenListener(() -> AndroidUtilities.removeFromParent(accountSwitchHint));
                accountSwitchHint.setDuration(8000);
                accountSwitchHint.show();

                HintsController.Hint.AccountSwitchHint.increment();
            }, 1500);
        }

        accountSwitchHintShown = true;
    }


    /* * */

    private final @NonNull GlassSourceColor iBlur3SourceColor;
    private final @Nullable GlassSourceRenderNode iBlur3SourceTabGlass;
    private final @Nullable GlassSourceRenderNode iBlur3SourceTabFrosted;

    /** The one the tabs draw now; null with the blur off, they are on the color then. */
    @Nullable
    private GlassSourceRenderNode getActiveTabSource() {
        final GlassSettings settings = GlassEngine.getCurrentGlassSettings();
        if (!settings.isBlurEnabled) {
            return null;
        }
        return settings.isLiquidGlassEnabled && Build.VERSION.SDK_INT >= 33 ? iBlur3SourceTabGlass : iBlur3SourceTabFrosted;
    }

    private final RectF fragmentPosition = new RectF();

    private void invalidateTabsGlass() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S || iBlur3SourceTabGlass == null) {
            return;
        }
        iBlur3SourceTabGlass.invalidateDisplayListForDrawables();
        blur3_invalidateBlur();
        if (tabsView != null) {
            tabsView.invalidate();
        }
        if (tabsViewWrapper != null) {
            tabsViewWrapper.invalidate();
        }
    }

    private final RectF tabsCapturePosition = new RectF();
    private final Runnable onFragmentGlassCaptured = this::blur3_onFragmentGlassCaptured;

    private void blur3_onFragmentGlassCaptured() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && iBlur3SourceTabGlass != null) {
            iBlur3SourceTabGlass.invalidateRenderer();
            iBlur3SourceTabFrosted.invalidateRenderer();
            blur3_invalidateBlur();
        }
    }

    /** The tabs go to the capture of the page under them: the full width, the place of the shown tabs whatever they do. */
    private void blur3_updateFragmentsGlass() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S || iBlur3SourceTabGlass == null || contentView == null) {
            return;
        }

        final int updateLayoutHeight = updateLayoutWrapper != null && updateLayoutWrapper.isUpdateLayoutVisible() ? dp(UpdateLayoutWrapper.HEIGHT) : 0;
        final int bottom = contentView.getHeight() - updateLayoutHeight - MainTabsHelper.getMainTabsBottomOffset(navigationBarHeight);
        final int top = bottom - MainTabsHelper.getMainTabsBlurHeight(navigationBarHeight);

        for (int a = 0, N = fragmentsArr.size(); a < N; a++) {
            final BaseFragment fragment = fragmentsArr.valueAt(a).fragment;
            final View view = fragment.fragmentView;
            if (view == null || view.getWidth() <= 0 || !(fragment instanceof TabFragmentDelegate)) {
                continue;
            }
            if (top >= view.getHeight()) {
                fragment.setParentGlass(null, null);
            } else {
                tabsCapturePosition.set(0, top - dp(1), view.getWidth(), bottom + dp(1));
                fragment.setParentGlass(tabsCapturePosition, onFragmentGlassCaptured);
            }
        }
    }

    private void blur3_invalidateBlur() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S || iBlur3SourceTabGlass == null || fragmentView == null) {
            return;
        }

        final int width = fragmentView.getMeasuredWidth();
        final int height = fragmentView.getMeasuredHeight();

        blur3_updateFragmentsGlass();
        final GlassSourceRenderNode source = getActiveTabSource();
        if (source != null) {
            source.setSize(width, height);
            source.updateDisplayListIfNeeded();
        }
    }

    private void blur3_updateFadeColors() {
        iBlur3SourceColor.setColor(getEstBackgroundColor());
        if (fadeView != null) {
            fadeView.invalidate();
        }
    }

    private void blur3_updateColors() {
        blur3_updateFadeColors();
        if (tabsViewBackground != null) {
            tabsViewBackground.updateColors();
        }
        if (searchTabBackground != null) {
            searchTabBackground.updateColors();
        }
        if (searchTabIcon != null) {
            searchTabIcon.setColorFilter(new PorterDuffColorFilter(Theme.getColor(Theme.key_glass_tabUnselected, resourceProvider), PorterDuff.Mode.SRC_IN));
        }
        blur3_invalidateBlur();
        if (fadeView != null) {
            fadeView.invalidate();
        }
        if (tabsView != null) {
            tabsView.invalidate();
        }
        if (tabsViewWrapper != null) {
            tabsViewWrapper.invalidate();
        }
        if (tabs != null) {
            for (GlassTabView tabView : tabs) {
                tabView.updateColorsLottie();
            }
        }
    }

    @Override
    public EdgeToEdgeSupportMode getEdgeToEdgeSupportMode() {
        return EdgeToEdgeSupportMode.FULL;
    }

    @Override
    public void onThemeColorsChanged() {
        try {
            super.onThemeColorsChanged();
            blur3_updateColors();
        } catch (Exception e) {
            FileLog.e(e);
        }
    }

    /** theme editor: colors this page shows (former ThemeDescription keys) */
    @Override
    public void addThemeColorKeys(HashSet<Integer> keys) {
        super.addThemeColorKeys(keys);
        keys.add(Theme.key_dialogBackground);
        keys.add(Theme.key_windowBackgroundWhite);
    }
}
