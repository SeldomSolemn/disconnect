package com.seldomsolemn.disconnect;

import android.app.Activity;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.res.Configuration;
import android.graphics.drawable.ColorDrawable;
import android.os.Build;

/**
 * The colours of the app: a theme, light or dark or as the phone has it, and pure black for dark screens. The
 * first theme is the one in res/values/colors.xml; the others replace its ten surface and accent colours and
 * keep the rest (red for danger, the colours of code). Everything that is drawn asks {@link Ui#color}, which asks
 * here. A screen is built in one theme: when the choice changes it is made again.
 */
final class Theme {
    /** Key and name, in the order they are offered. */
    static final String[][] ALL = {{"indigo", "Indigo"}, {"wallpaper", "Wallpaper"}, {"mono", "Mono"}, {"ocean", "Ocean"},
            {"forest", "Forest"}, {"ember", "Ember"}, {"orchid", "Orchid"}};
    private static final int[] ACCENTS = {R.style.AccentIndigo, R.style.AccentWallpaper, R.style.AccentMono, R.style.AccentOcean,
            R.style.AccentForest, R.style.AccentEmber, R.style.AccentOrchid};

    static final int BG = 0, SURFACE = 1, SURFACE2 = 2, BORDER = 3, TEXT = 4, MUTED = 5, ACCENT = 6, ON_ACCENT = 7, BUBBLE = 8, CODE = 9;
    private static final int[] ROLES = {R.color.bg, R.color.surface, R.color.surface2, R.color.border, R.color.text, R.color.muted,
            R.color.accent, R.color.on_accent, R.color.user_bubble, R.color.code_bg};

    // in the order of ROLES; light, then dark. Text on each surface has a contrast of 4.5 or more (check-contrast.py)
    static final int[][] MONO = {
            {0xFFFFFFFF, 0xFFFFFFFF, 0xFFF1F1F1, 0xFFDEDEDE, 0xFF0F0F0F, 0xFF666666, 0xFF0F0F0F, 0xFFFFFFFF, 0xFFEFEFEF, 0xFFF6F6F6},
            {0xFF000000, 0xFF0E0E0E, 0xFF1C1C1C, 0xFF2E2E2E, 0xFFF2F2F2, 0xFF9A9A9A, 0xFFF2F2F2, 0xFF0A0A0A, 0xFF202020, 0xFF101010}};
    static final int[][] OCEAN = {
            {0xFFF3F7FA, 0xFFFFFFFF, 0xFFE6EEF3, 0xFFD0DDE6, 0xFF142129, 0xFF566974, 0xFF00658F, 0xFFFFFFFF, 0xFFD5EAF5, 0xFFF0F5F8},
            {0xFF0B1216, 0xFF121C22, 0xFF1B2830, 0xFF273843, 0xFFE2EBF0, 0xFF95A8B3, 0xFF6CC7F2, 0xFF00263A, 0xFF163445, 0xFF0E171C}};
    static final int[][] FOREST = {
            {0xFFF5F8F3, 0xFFFFFFFF, 0xFFE9EFE5, 0xFFD5DFCF, 0xFF191F17, 0xFF5A6655, 0xFF2F6B3A, 0xFFFFFFFF, 0xFFDCEBD8, 0xFFF2F6F0},
            {0xFF0E130E, 0xFF161D16, 0xFF202920, 0xFF2E3A2E, 0xFFE4EAE2, 0xFF9BA997, 0xFF8FD39A, 0xFF06260E, 0xFF22361F, 0xFF121812}};
    static final int[][] EMBER = {
            {0xFFFBF6F2, 0xFFFFFFFF, 0xFFF4EAE2, 0xFFE6D7CB, 0xFF241A14, 0xFF6E5E54, 0xFFA8420E, 0xFFFFFFFF, 0xFFF9E1D3, 0xFFF9F3EE},
            {0xFF15100D, 0xFF1F1814, 0xFF2B211B, 0xFF3C2F27, 0xFFF1E7E1, 0xFFB3A197, 0xFFFFA36C, 0xFF3A1500, 0xFF3E2718, 0xFF19130F}};
    static final int[][] ORCHID = {
            {0xFFFAF5FA, 0xFFFFFFFF, 0xFFF2E8F2, 0xFFE2D3E3, 0xFF211A23, 0xFF6A5C6E, 0xFF8A3A9C, 0xFFFFFFFF, 0xFFF1DDF5, 0xFFF8F2F9},
            {0xFF130F15, 0xFF1C171F, 0xFF28212C, 0xFF392F3E, 0xFFECE4EF, 0xFFAA9DB0, 0xFFE0A3F0, 0xFF3A0A48, 0xFF3A2542, 0xFF17121A}};

    /** Goes up with every change: a screen that was built before it is made again. */
    static int version;
    private static final int[][] cache = new int[2][];
    private static int cached = -1;

    private Theme() {}

    private static SharedPreferences prefs(Context c) {
        return c.getApplicationContext() == null ? c.getSharedPreferences("app", Context.MODE_PRIVATE)
                : c.getApplicationContext().getSharedPreferences("app", Context.MODE_PRIVATE);
    }

    static String name(Context c) {
        String name = prefs(c).getString("theme", "indigo");
        return "wallpaper".equals(name) && !wallpaper() ? "indigo" : name;
    }

    static String label(Context c) {
        String name = name(c);
        for (String[] theme : ALL) if (theme[0].equals(name)) return theme[1];
        return ALL[0][1];
    }

    /** Whether Android makes colours from the wallpaper (12 and later). */
    static boolean wallpaper() {
        return Build.VERSION.SDK_INT >= 31;
    }

    /** "" as the phone has it, "light" or "dark". */
    static String light(Context c) {
        return prefs(c).getString("theme.light", "");
    }

    static boolean black(Context c) {
        return prefs(c).getBoolean("theme.black", false);
    }

    static void set(Context c, String key, Object value) {
        SharedPreferences.Editor e = prefs(c).edit();
        if (value instanceof Boolean) e.putBoolean(key, (Boolean) value);
        else e.putString(key, (String) value);
        e.apply();
        version++;
    }

    static boolean night(Context c) {
        return (c.getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES;
    }

    /** What a chosen light or dark changes about a context's configuration; null when the phone decides. */
    static Configuration override(Context base) {
        String light = light(base);
        if (light.isEmpty()) return null;
        Configuration config = new Configuration();
        config.fontScale = 0; // nothing but the mode is said
        config.uiMode = base.getResources().getConfiguration().uiMode & ~Configuration.UI_MODE_NIGHT_MASK
                | ("dark".equals(light) ? Configuration.UI_MODE_NIGHT_YES : Configuration.UI_MODE_NIGHT_NO);
        return config;
    }

    /** For a service, which has no attachBaseContext of its own to speak of. */
    static Context wrap(Context c) {
        Configuration config = override(c);
        return config == null ? c : c.createConfigurationContext(config);
    }

    /** Call in onCreate before any view is made. {@code opaque}: the screen has a background of its own. */
    static void apply(Activity a, boolean opaque) {
        String name = name(a);
        for (int i = 0; i < ALL.length; i++) if (ALL[i][0].equals(name)) a.getTheme().applyStyle(ACCENTS[i], true);
        if (!opaque) return;
        int bg = color(a, R.color.bg);
        a.getWindow().setBackgroundDrawable(new ColorDrawable(bg));
        a.getWindow().setStatusBarColor(bg);
        a.getWindow().setNavigationBarColor(bg);
    }

    static int color(Context c, int res) {
        int role = 0;
        while (role < ROLES.length && ROLES[role] != res) role++;
        if (role == ROLES.length) return c.getColor(res);
        if (cached != version) {
            cache[0] = cache[1] = null;
            cached = version;
        }
        int night = night(c) ? 1 : 0;
        if ("wallpaper".equals(name(c))) return palette(c, "wallpaper", night == 1, black(c))[role]; // the wallpaper may have changed
        if (cache[night] == null) cache[night] = palette(c, name(c), night == 1, black(c));
        return cache[night][role];
    }

    /** The ten colours of a theme, in the order of ROLES. */
    static int[] palette(Context c, String name, boolean night, boolean black) {
        int[] p;
        switch (name) {
            case "mono": p = MONO[night ? 1 : 0].clone(); break;
            case "ocean": p = OCEAN[night ? 1 : 0].clone(); break;
            case "forest": p = FOREST[night ? 1 : 0].clone(); break;
            case "ember": p = EMBER[night ? 1 : 0].clone(); break;
            case "orchid": p = ORCHID[night ? 1 : 0].clone(); break;
            case "wallpaper":
                if (wallpaper()) {
                    p = fromWallpaper(c, night);
                    break;
                }
                // fall through
            default: {
                Configuration config = new Configuration();
                config.fontScale = 0;
                config.uiMode = night ? Configuration.UI_MODE_NIGHT_YES : Configuration.UI_MODE_NIGHT_NO;
                Context own = night(c) == night ? c : c.createConfigurationContext(config);
                p = new int[ROLES.length];
                for (int i = 0; i < p.length; i++) p[i] = own.getColor(ROLES[i]);
            }
        }
        if (night && black) {
            p[BG] = 0xFF000000;
            p[CODE] = Ui.blend(p[CODE], 0xFF000000, 0.5f);
            p[SURFACE] = Ui.blend(p[SURFACE], 0xFF000000, 0.45f);
            p[SURFACE2] = Ui.blend(p[SURFACE2], 0xFF000000, 0.2f);
        }
        return p;
    }

    private static int[] fromWallpaper(Context c, boolean night) {
        if (Build.VERSION.SDK_INT < 31) return null;
        int n900 = c.getColor(android.R.color.system_neutral1_900), n800 = c.getColor(android.R.color.system_neutral1_800);
        if (!night) return new int[]{c.getColor(android.R.color.system_neutral1_10), 0xFFFFFFFF, c.getColor(android.R.color.system_neutral1_50),
                c.getColor(android.R.color.system_neutral2_200), n900, c.getColor(android.R.color.system_neutral2_600),
                c.getColor(android.R.color.system_accent1_600), 0xFFFFFFFF, c.getColor(android.R.color.system_accent1_100),
                Ui.blend(c.getColor(android.R.color.system_neutral1_50), 0xFFFFFFFF, 0.4f)};
        return new int[]{Ui.blend(n900, 0xFF000000, 0.25f), Ui.blend(n900, n800, 0.15f), Ui.blend(n800, n900, 0.25f),
                c.getColor(android.R.color.system_neutral1_700), c.getColor(android.R.color.system_neutral1_100),
                c.getColor(android.R.color.system_neutral2_300), c.getColor(android.R.color.system_accent1_200),
                c.getColor(android.R.color.system_accent1_800), c.getColor(android.R.color.system_accent2_700),
                Ui.blend(n900, 0xFF000000, 0.12f)};
    }
}
