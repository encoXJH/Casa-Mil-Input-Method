package com.casamila.ime;

import android.content.Context;
import android.content.SharedPreferences;

/**
 * 全 App 统一主题色板（M6.3）。
 *
 * 四套主题：米拉之家（默认）、敦煌、莫兰迪、经典。
 * 全 App 所有窗口——键盘、候选/拼音栏、各面板、设置页 MainActivity、
 * AI 改写悬浮框——都从这里的静态字段取色，保证一致、切换一处全生效。
 *
 * 实现要点：所有色值字段是【可变静态字段】（不是 final），applyTheme() 按
 * 当前主题给它们重新赋值；业务代码里的 MiraTheme.XXX 引用点一行都不用改。
 * 主题索引、深浅模式偏好都存在 SharedPreferences，键盘进程与设置页进程各自启动都会读取。
 *
 * 2.7：新增第 4 套「经典」主题；深色色板按用户给的 4 张参考图重配为冷色调
 *      （经典=近黑蓝、莫兰迪=紫灰、敦煌=藏青青绿、米拉之家=墨绿青+橙点缀）；
 *      新增「深浅模式」偏好：跟随系统 / 强制浅色 / 强制深色，后台可手动切换。
 */
public final class MiraTheme {
    private MiraTheme() {}

    public static final int THEME_MILA = 0;      // 米拉之家（默认）
    public static final int THEME_DUNHUANG = 1;  // 敦煌
    public static final int THEME_MORANDI = 2;   // 莫兰迪
    public static final int THEME_CLASSIC = 3;   // 经典（2.7 新增）
    private static final String PREFS = "casamila_theme";
    private static final String KEY_IDX = "theme_idx";
    private static final String KEY_FREQ = "freq_color";
    private static final String KEY_MODE = "dark_mode";   // 2.7 深浅模式偏好

    // 2.7 深浅模式三态
    public static final int MODE_FOLLOW = 0;   // 跟随系统（默认，自动适配）
    public static final int MODE_LIGHT = 1;   // 强制浅色
    public static final int MODE_DARK  = 2;   // 强制深色

    public static int current = THEME_MILA;
    public static boolean freqColorOn = true;   // 字母键按打击次数深浅上色
    /** 当前是否处于深色（applyTheme 每次按偏好/系统重算）；键盘据此判断是否换肤 */
    public static boolean isDark = false;
    /** 2.7 当前深浅模式偏好 */
    public static int darkMode = MODE_FOLLOW;

    // ============ 当前生效色（可变，applyTheme 会重填）============
    // 键盘场景
    public static int KB_BG, KEY, KEY_TEXT, FUNC, FUNC_TEXT, ACCENT, ACCENT_TEXT;
    public static int ICON_BG, ICON_TEXT;
    // 候选/拼音卡片
    public static int CARD, CARD_INK, CARD_SUB, CARD_HI, CARD_CELL, STROKE;
    // 页面/设置场景
    public static int PAGE_BG, PAGE_SURFACE, PAGE_TITLE, PAGE_INK, PAGE_SUB;
    public static int PAGE_OK, PAGE_ERR, PAGE_LINE, PAGE_CHIP;
    // AI 改写悬浮框
    public static int RW_GLASS, RW_BORDER, RW_INK, RW_BTN_BG, RW_BTN_INK, RW_BTN_ON, RW_BTN_ON_I;
    // 其它
    public static int BUBBLE_BG, BUBBLE_TEXT, SHIFT_TEMP_BG, SHIFT_TEMP_I, PEN;
    // 频次深浅渐变端点（字母键按次数上色）
    public static int FREQ_LOW, FREQ_MID, FREQ_HIGH;

    // ============ 四套浅色主题定义（字段顺序与 assign 一致，均 39 项）============
    private static final int[][] T = {
        /* ---- 0 米拉之家：奶油米白底 + 浅米→赭橙石片 + 墨绿铁艺（参考图）---- */
        {
            0xFFF1EADB, 0xFFEDE2CD, 0xFF4A3F33, 0xFFC27242, 0xFFFBF4E6, 0xFF3E5149, 0xFFFBF4E6,
            0xFFD9CBB1, 0xFF4A3F33,
            0xFFFFFCF4, 0xFF4A3F33, 0xFF7E7364, 0xFFB5651E, 0xFFF1EADB, 0x334A3F33,
            0xFFFBF7EC, 0xFFFFFCF4, 0xFFAE5B1C, 0xFF4A3F33, 0xFF7E7364,
            0xFF3E5149, 0xFFB23A2E, 0xFFD9CBB1, 0xFFF0DCC6,
            0xEBFFFCF4, 0x33D9CBB1, 0xFF4A3F33,
            0x14C27242, 0xFF6F6250, 0x33C27242, 0xFFB5651E,
            0xE63E4A42, 0xFFFBF4E6, 0xFFB9AA90, 0xFF4A3F33, 0xFF4A3F33,
            0xFFEFE5D2, 0xFFD9A869, 0xFFAE5B1C
        },
        /* ---- 1 敦煌：砂岩米底 + 土红/赭石/石青/石绿/金黄 ---- */
        {
            0xFFEFE0C4, 0xFFEAD2A6, 0xFF4A2E1E, 0xFF9E3B24, 0xFFFBEACF, 0xFF2E6B62, 0xFFF7E9CB,
            0xFFD8BE8E, 0xFF4A2E1E,
            0xFFFBF0D9, 0xFF4A2E1E, 0xFF8A6647, 0xFFB03A1E, 0xFFF0DDB6, 0x334A2E1E,
            0xFFF7EBD2, 0xFFFFF7E6, 0xFF93331B, 0xFF4A2E1E, 0xFF8A6647,
            0xFF2E6B62, 0xFFA6311C, 0xFFD8BE8E, 0xFFF0DDB6,
            0xEBFFF7E6, 0x33D8BE8E, 0xFF4A2E1E,
            0x149E3B24, 0xFF6E4E33, 0x339E3B24, 0xFFB03A1E,
            0xE6583A24, 0xFFFBEACF, 0xFFC2A273, 0xFF4A2E1E, 0xFF4A2E1E,
            0xFFF0DCB0, 0xFFD79A4E, 0xFF93331B
        },
        /* ---- 2 莫兰迪：高级灰米底 + 雾蓝/雾绿/雾粉低饱和 ---- */
        {
            0xFFE8E6E1, 0xFFE2DFDA, 0xFF4A4B4A, 0xFF8C9B92, 0xFFF7F6F3, 0xFF7D8C94, 0xFFF7F6F3,
            0xFFCFCBC4, 0xFF4A4B4A,
            0xFFF6F5F1, 0xFF4A4B4A, 0xFF84837E, 0xFF9C7B6B, 0xFFEAE7E1, 0x334A4B4A,
            0xFFF2F0EB, 0xFFFFFFFD, 0xFF7C6A5C, 0xFF4A4B4A, 0xFF84837E,
            0xFF7D8C94, 0xFFA9736A, 0xFFCFCBC4, 0xFFE3DED4,
            0xEBFFFDFB, 0x33CFCBC4, 0xFF4A4B4A,
            0x148C9B92, 0xFF6E6F6B, 0x338C9B92, 0xFF9C7B6B,
            0xE670726F, 0xFFF7F6F3, 0xFFB0ADA6, 0xFF4A4B4A, 0xFF4A4B4A,
            0xFFE4E1DB, 0xFFB9A79A, 0xFF8C7A6E
        },
        /* ---- 3 经典（2.7 新增）：冷灰白底 + 白键 + 蓝灰强调 ---- */
        {
            0xFFEEF1F6, 0xFFFFFFFF, 0xFF2A3240, 0xFF3A6098, 0xFFFFFFFF, 0xFFDCE3ED, 0xFF3A4455,
            0xFFDCE3ED, 0xFF3A4455,
            0xFFF7F9FC, 0xFF2A3240, 0xFF7A8699, 0xFF2C5AA0, 0xFFE8EDF4, 0x333A6098,
            0xFFE7EBF2, 0xFFF7F9FC, 0xFF1E2838, 0xFF2A3240, 0xFF7A8699,
            0xFF2E8B62, 0xFFC0452E, 0xFFD4DCE8, 0xFFE8EDF4,
            0xEBF7F9FC, 0x333A6098, 0xFF2A3240,
            0x143A6098, 0xFFDCE3ED, 0x333A6098, 0xFF3A6098,
            0xE63A4455, 0xFFFFFFFF, 0xFFCBD9EC, 0xFF2A3240, 0xFF2A3240,
            0xFFFFFFFF, 0xFFCBD9EC, 0xFF9DB8DC
        }
    };

    /* ============ 四套深色主题（2.7 按 4 张参考图重配为冷色调，字段顺序与 T 完全一致）============ */
    private static final int[][] T_DARK = {
        /* ---- 0 米拉之家深色：墨绿青底 + 暖米字 + 赭橙石片/点缀（参考图4）---- */
        {
            0xFF1B2930, 0xFF2A3A3E, 0xFFECE6D8, 0xFFC8764F, 0xFFFFFFFF, 0xFF2E4042, 0xFFDED6C4,
            0xFF2E4042, 0xFFDED6C4,
            0xFF203038, 0xFFECE6D8, 0xFFA6B2AC, 0xFFE0A878, 0xFF2A3A3E, 0x33B0B8AC,
            0xFF16232A, 0xFF203038, 0xFFF2EADB, 0xFFE0D6C2, 0xFFA2AEA8,
            0xFF8FC4A0, 0xFFE08C72, 0xFF2E4042, 0xFF2A3A3E,
            0xE6203038, 0x33C8764F, 0xFFECE6D8,
            0x33C8764F, 0xFF2E4042, 0xFFC8764F, 0xFFFFFFFF,
            0xE62E4042, 0xFFF2EADB, 0xFF8FA8A0, 0xFFFFFFFF, 0xFFECE6D8,
            0xFF2A3A3E, 0xFF3E5A54, 0xFFC8764F
        },
        /* ---- 1 敦煌深色：藏青底 + 冷白字 + 石青绿点缀（参考图3）---- */
        {
            0xFF1C2A3A, 0xFF283848, 0xFFE4EEF0, 0xFF4E9088, 0xFFFFFFFF, 0xFF2C4050, 0xFFD2E2E4,
            0xFF2C4050, 0xFFD2E2E4,
            0xFF203040, 0xFFE4EEF0, 0xFF9CB4BC, 0xFF8FD0B8, 0xFF283848, 0x337FA8A0,
            0xFF151E2D, 0xFF203040, 0xFFEDF5F2, 0xFFD6E6E4, 0xFF98B0B8,
            0xFF8FD0B8, 0xFFE08C72, 0xFF2E4252, 0xFF283848,
            0xE6203040, 0x334E9088, 0xFFE4EEF0,
            0x334E9088, 0xFF2C4050, 0xFF4E9088, 0xFFFFFFFF,
            0xE62C4050, 0xFFEDF5F2, 0xFF6FA0A8, 0xFFFFFFFF, 0xFFE4EEF0,
            0xFF283848, 0xFF34586A, 0xFF4E9088
        },
        /* ---- 2 莫兰迪深色：紫灰底 + 雾紫点缀（参考图2）---- */
        {
            0xFF2A2A34, 0xFF383840, 0xFFE6E2EA, 0xFF8A7AA8, 0xFFFFFFFF, 0xFF3C3A46, 0xFFD6D0DC,
            0xFF3C3A46, 0xFFD6D0DC,
            0xFF303038, 0xFFE6E2EA, 0xFFA9A2B2, 0xFFB9A6DC, 0xFF383840, 0x33B0A8BC,
            0xFF24242E, 0xFF303038, 0xFFEFECF2, 0xFFDAD4E0, 0xFFA29CAC,
            0xFF9FC9AC, 0xFFD98E88, 0xFF3E3C48, 0xFF383840,
            0xE6303038, 0x338A7AA8, 0xFFE6E2EA,
            0x338A7AA8, 0xFF3C3A46, 0xFF8A7AA8, 0xFFFFFFFF,
            0xE63C3A46, 0xFFEFECF2, 0xFF9A93A8, 0xFFFFFFFF, 0xFFE6E2EA,
            0xFF383840, 0xFF4E4A62, 0xFF8A7AA8
        },
        /* ---- 3 经典深色（2.7 新增）：近黑蓝底 + 冷白字 + 蓝灰点缀（参考图1）---- */
        {
            0xFF101018, 0xFF1C1E28, 0xFFE8ECF5, 0xFF4A6FA5, 0xFFFFFFFF, 0xFF22252F, 0xFFD8DEEA,
            0xFF22252F, 0xFFD8DEEA,
            0xFF171921, 0xFFE8ECF5, 0xFF9AA3B5, 0xFF7FB0FF, 0xFF1C1E28, 0x333A4255,
            0xFF0B0D13, 0xFF171921, 0xFFF0F3FA, 0xFFDDE3EF, 0xFF98A1B4,
            0xFF7FD1A0, 0xFFE8836F, 0xFF2A2E3A, 0xFF22252F,
            0xE6171921, 0x334A6FA5, 0xFFE8ECF5,
            0x334A6FA5, 0xFF22252F, 0xFF4A6FA5, 0xFFFFFFFF,
            0xE622252F, 0xFFF0F3FA, 0xFF8894A8, 0xFFFFFFFF, 0xFFE8ECF5,
            0xFF1C1E28, 0xFF2E3550, 0xFF4A6FA5
        }
    };

    /** 字段在 T 中的顺序，applyTheme 按此顺序一一赋值（共 39 项） */
    private static void assign(int[] a) {
        int i = 0;
        KB_BG=a[i++]; KEY=a[i++]; KEY_TEXT=a[i++]; FUNC=a[i++]; FUNC_TEXT=a[i++];
        ACCENT=a[i++]; ACCENT_TEXT=a[i++]; ICON_BG=a[i++]; ICON_TEXT=a[i++];
        CARD=a[i++]; CARD_INK=a[i++]; CARD_SUB=a[i++]; CARD_HI=a[i++]; CARD_CELL=a[i++]; STROKE=a[i++];
        PAGE_BG=a[i++]; PAGE_SURFACE=a[i++]; PAGE_TITLE=a[i++]; PAGE_INK=a[i++]; PAGE_SUB=a[i++];
        PAGE_OK=a[i++]; PAGE_ERR=a[i++]; PAGE_LINE=a[i++]; PAGE_CHIP=a[i++];
        RW_GLASS=a[i++]; RW_BORDER=a[i++]; RW_INK=a[i++];
        RW_BTN_BG=a[i++]; RW_BTN_INK=a[i++]; RW_BTN_ON=a[i++]; RW_BTN_ON_I=a[i++];
        BUBBLE_BG=a[i++]; BUBBLE_TEXT=a[i++]; SHIFT_TEMP_BG=a[i++]; SHIFT_TEMP_I=a[i++]; PEN=a[i++];
        FREQ_LOW=a[i++]; FREQ_MID=a[i++]; FREQ_HIGH=a[i++];
    }

    /** 按系统 uiMode 判断当前明暗（仅「跟随系统」模式用） */
    private static boolean detectDark(Context c) {
        try {
            if (c != null) {
                int ui = c.getResources().getConfiguration().uiMode
                        & android.content.res.Configuration.UI_MODE_NIGHT_MASK;
                return ui == android.content.res.Configuration.UI_MODE_NIGHT_YES;
            }
        } catch (Throwable ignored) {}
        return false;
    }

    /** 按当前深浅模式偏好算出是否深色 */
    private static boolean resolveDark(Context c) {
        if (darkMode == MODE_LIGHT) return false;
        if (darkMode == MODE_DARK)  return true;
        return detectDark(c);   // MODE_FOLLOW：自动适配手机深浅色
    }

    /** 根据当前主题索引与明暗状态取对应色表并赋值 */
    private static void applyCurrentTable() {
        int[][] table = isDark ? T_DARK : T;
        assign(table[current]);
    }

    /** 读取偏好并应用；任何异常都回退默认米拉主题 + 跟随系统，绝不影响启动 */
    public static void applyTheme(Context c) {
        try {
            if (c != null) {
                SharedPreferences sp = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
                current = sp.getInt(KEY_IDX, THEME_MILA);
                freqColorOn = sp.getBoolean(KEY_FREQ, true);
                darkMode = sp.getInt(KEY_MODE, MODE_FOLLOW);
            }
        } catch (Throwable ignored) { current = THEME_MILA; freqColorOn = true; darkMode = MODE_FOLLOW; }
        if (current < 0 || current >= T.length) current = THEME_MILA;
        if (darkMode < MODE_FOLLOW || darkMode > MODE_DARK) darkMode = MODE_FOLLOW;
        isDark = resolveDark(c);
        applyCurrentTable();
    }

    /** 切换主题并持久化（明暗状态沿用当前，不在此重算） */
    public static void setTheme(Context c, int idx) {
        if (idx < 0 || idx >= T.length) idx = THEME_MILA;
        current = idx;
        try {
            if (c != null) c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    .edit().putInt(KEY_IDX, idx).apply();
        } catch (Throwable ignored) {}
        applyCurrentTable();
    }

    /** 2.7 手动切换深浅模式（跟随系统 / 浅色 / 深色），持久化并立即重算配色 */
    public static void setDarkMode(Context c, int mode) {
        if (mode < MODE_FOLLOW || mode > MODE_DARK) mode = MODE_FOLLOW;
        darkMode = mode;
        try {
            if (c != null) c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    .edit().putInt(KEY_MODE, mode).apply();
        } catch (Throwable ignored) {}
        isDark = resolveDark(c);
        applyCurrentTable();
    }

    public static void setFreqColor(Context c, boolean on) {
        freqColorOn = on;
        try {
            if (c != null) c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    .edit().putBoolean(KEY_FREQ, on).apply();
        } catch (Throwable ignored) {}
    }

    public static String name(int idx) {
        if (idx == THEME_DUNHUANG) return "敦煌";
        if (idx == THEME_MORANDI) return "莫兰迪";
        if (idx == THEME_CLASSIC) return "经典";
        return "米拉之家";
    }

    /** 2.7 深浅模式名称（设置页显示当前项用） */
    public static String darkModeName(int mode) {
        if (mode == MODE_LIGHT) return "浅色";
        if (mode == MODE_DARK)  return "深色";
        return "跟随系统";
    }

    /** 内置英文字母频率兜底（相对画像分布），新用户没学习数据时也有深浅层次 */
    private static final int[] BASE_FREQ = {
        714,116,95,202,345,77,418,373,878,160,54,102,108,740,308,37,90,69,177,109,524,5,120,181,230,163
    }; // a b c d e f g h i j k l m n o p q r s t u v w x y z
    private static final String ALPHA = "abcdefghijklmnopqrstuvwxyz";

    /** 字母的频次：优先用本机学习数据，否则用内置频率 */
    public static long letterFreq(String letter, long learned) {
        if (letter == null || letter.length() != 1) return 100;
        char ch = Character.toLowerCase(letter.charAt(0));
        int idx = ALPHA.indexOf(ch);
        long base = idx >= 0 ? BASE_FREQ[idx] : 100;
        return learned > 0 ? learned : base;
    }

    private static int mix(int a, int b, float t) {
        int ar=(a>>16)&255, ag=(a>>8)&255, ab=a&255;
        int br=(b>>16)&255, bg=(b>>8)&255, bb=b&255;
        int r=(int)(ar+(br-ar)*t), g=(int)(ag+(bg-ag)*t), bl=(int)(ab+(bb-ab)*t);
        return 0xFF000000 | (r<<16) | (g<<8) | bl;
    }

    /** 按打击次数算字母键底色：浅 → 中 → 深三段插值 */
    public static int freqColor(long n) {
        if (!freqColorOn) return KEY;
        double lo = Math.log(6), hi = Math.log(879);
        double t = (Math.log(Math.max(1, n) + 1) - lo) / (hi - lo);
        t = Math.max(0, Math.min(1, t));
        t = Math.pow(t, 1.55);
        if (t < 0.5) return mix(FREQ_LOW, FREQ_MID, (float)(t / 0.5));
        return mix(FREQ_MID, FREQ_HIGH, (float)((t - 0.5) / 0.5));
    }

    /** 深浅底上的字色自动反相，保证看清 */
    public static int freqText(long n) {
        if (!freqColorOn) return KEY_TEXT;
        double lo = Math.log(6), hi = Math.log(879);
        double t = (Math.log(Math.max(1, n) + 1) - lo) / (hi - lo);
        t = Math.pow(Math.max(0, Math.min(1, t)), 1.55);
        return t > 0.52 ? ACCENT_TEXT : KEY_TEXT;
    }
}
