package org.telegram.ui;

import android.content.ComponentName;
import android.content.Context;
import android.content.pm.PackageManager;

import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.R;

public class LauncherIconController {
    public static void tryFixLauncherIconIfNeeded() {
        for (LauncherIcon icon : LauncherIcon.values()) {
            if (isEnabled(icon)) {
                return;
            }
        }

        setIcon(LauncherIcon.DEFAULT);
    }

    public static boolean isEnabled(LauncherIcon icon) {
        Context ctx = ApplicationLoader.applicationContext;
        int i = ctx.getPackageManager().getComponentEnabledSetting(icon.getComponentName(ctx));
        return i == PackageManager.COMPONENT_ENABLED_STATE_ENABLED || i == PackageManager.COMPONENT_ENABLED_STATE_DEFAULT && icon == LauncherIcon.DEFAULT;
    }

    public static void setIcon(LauncherIcon icon) {
        Context ctx = ApplicationLoader.applicationContext;
        PackageManager pm = ctx.getPackageManager();
        for (LauncherIcon i : LauncherIcon.values()) {
            pm.setComponentEnabledSetting(i.getComponentName(ctx), i == icon ? PackageManager.COMPONENT_ENABLED_STATE_ENABLED :
                    PackageManager.COMPONENT_ENABLED_STATE_DISABLED, PackageManager.DONT_KILL_APP);
        }
        desu.inugram.helpers.SplashThemeHelper.apply(LaunchActivity.instance);
    }

    public enum LauncherIcon {
        DEFAULT("DefaultIcon", R.drawable.icon_background_inu, R.drawable.icon_foreground_inu, R.string.AppIconDefault),
        OLD("OldIcon", R.drawable.icon_background_old_inu, R.drawable.icon_foreground_old_inu, R.string.InuAppIconOldEntinygram),
        INU_TRIBUTE("InuTributeIcon", R.drawable.icon_bg_concept_inutribute, R.drawable.icon_foreground_blank, R.string.InuAppIconInuTribute, false, true),
        RADAR("RadarIcon", R.drawable.icon_bg_concept_radar, R.drawable.icon_foreground_blank, R.string.InuAppIconRadar, false, true),
        CONSTELLATION("ConstellationIcon", R.drawable.icon_bg_concept_constellation, R.drawable.icon_foreground_blank, R.string.InuAppIconConstellation, false, true),
        ORBIT("OrbitIcon", R.drawable.icon_bg_concept_orbit, R.drawable.icon_foreground_blank, R.string.InuAppIconOrbit, false, true),
        AVATAR("AvatarIcon", R.drawable.icon_bg_concept_avatar, R.drawable.icon_foreground_blank, R.string.InuAppIconAvatar, false, true),
        NOTHING("NothingIcon", R.drawable.icon_bg_concept_nothing, R.drawable.icon_foreground_blank, R.string.InuAppIconNothing, false, true),
        MONO("MonoIcon", R.drawable.icon_bg_concept_mono, R.drawable.icon_foreground_blank, R.string.InuAppIconMono, false, true),
        SUNSET("SunsetIcon", R.drawable.icon_bg_concept_sunset, R.drawable.icon_foreground_blank, R.string.InuAppIconSunset, false, true),
        AMETHYST("AmethystIcon", R.drawable.icon_bg_concept_amethyst, R.drawable.icon_foreground_blank, R.string.InuAppIconAmethyst, false, true),
        AURORA("AuroraIcon", R.drawable.icon_bg_concept_aurora, R.drawable.icon_foreground_blank, R.string.InuAppIconAurora, false, true),
        GOOGLE26("Google26Icon", R.drawable.icon_bg_concept_google26, R.drawable.icon_foreground_blank, R.string.InuAppIconGoogle26, false, true),
        LUNAR("LunarIcon", R.drawable.icon_bg_concept_lunar, R.drawable.icon_foreground_blank, R.string.InuAppIconLunar, false, true),
        MATHBOOK("MathBookIcon", R.drawable.icon_bg_concept_mathbook, R.drawable.icon_foreground_blank, R.string.InuAppIconMathBook, false, true),
        JUNGLE("JungleIcon", R.drawable.icon_bg_concept_jungle, R.drawable.icon_foreground_blank, R.string.InuAppIconJungle, false, true),
        GOLD("GoldIcon", R.drawable.icon_bg_concept_gold, R.drawable.icon_foreground_blank, R.string.InuAppIconGold, false, true),
        DISH("DishIcon", R.drawable.icon_bg_concept_dish, R.drawable.icon_foreground_blank, R.string.InuAppIconDish, false, true),
        BLUSH("BlushIcon", R.drawable.icon_bg_concept_blush, R.drawable.icon_foreground_blank, R.string.InuAppIconBlush, false, true),
        NOX_SKY("NoxSkyIcon", R.drawable.icon_bg_concept_noxsky, R.drawable.icon_foreground_blank, R.string.InuAppIconNoxSky, false, true),
        INVERSE("InverseIcon", R.drawable.icon_bg_concept_inverse, R.drawable.icon_foreground_blank, R.string.InuAppIconInverse, false, true),
        OSU("OsuIcon", R.drawable.icon_bg_concept_osu, R.drawable.icon_foreground_blank, R.string.InuAppIconOsu, false, true),
        AMONG_US("AmongUsIcon", R.drawable.icon_bg_concept_amongus, R.drawable.icon_foreground_blank, R.string.InuAppIconAmongUs, false, true),
        CRIMSON("CrimsonIcon", R.drawable.icon_bg_concept_crimson, R.drawable.icon_foreground_blank, R.string.InuAppIconCrimson, false, true),
        STOCK("StockIcon", R.drawable.icon_background_sa, R.mipmap.icon_foreground_sa, R.string.InuAppIconStock),
        VINTAGE("VintageIcon", R.drawable.icon_6_background_sa, R.mipmap.icon_6_foreground_sa, R.string.AppIconVintage),
        AQUA("AquaIcon", R.drawable.icon_4_background_sa, R.mipmap.icon_foreground_sa, R.string.AppIconAqua),
        PREMIUM("PremiumIcon", R.drawable.icon_3_background_sa, R.mipmap.icon_3_foreground_sa, R.string.AppIconPremium, true),
        TURBO("TurboIcon", R.drawable.icon_5_background_sa, R.mipmap.icon_5_foreground_sa, R.string.AppIconTurbo, true),
        NOX("NoxIcon", R.mipmap.icon_2_background_sa, R.mipmap.icon_foreground_sa, R.string.AppIconNox, true),
        DISGUISE("DisguiseIcon", R.drawable.icon_background_sa, R.mipmap.icon_foreground_sa, R.string.AppIconDefault);

        public final String key;
        public final int background;
        public final int foreground;
        public final int title;
        public final boolean premium;
        public final boolean concept;

        private ComponentName componentName;

        public ComponentName getComponentName(Context ctx) {
            if (componentName == null) {
                componentName = new ComponentName(ctx.getPackageName(), "org.telegram.messenger." + key);
            }
            return componentName;
        }

        LauncherIcon(String key, int background, int foreground, int title) {
            this(key, background, foreground, title, false);
        }

        LauncherIcon(String key, int background, int foreground, int title, boolean premium) {
            this(key, background, foreground, title, premium, false);
        }

        LauncherIcon(String key, int background, int foreground, int title, boolean premium, boolean concept) {
            this.concept = concept;
            this.key = key;
            this.background = background;
            this.foreground = foreground;
            this.title = title;
            this.premium = premium;
        }
    }
}
