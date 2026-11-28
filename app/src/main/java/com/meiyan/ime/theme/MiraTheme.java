package com.meiyan.ime.theme;

public final class MiraTheme {
    public static final int MIRA = 0;
    public static final int DUNHUANG = 1;
    public static final int MORANDI = 2;
    public static final int CLASSIC_WHITE = 3;

    public static int index = MIRA;
    public static boolean dark;
    public static boolean freqColor = true;

    public static int SETTINGS_BG;
    public static int SETTINGS_BAR;
    public static int SETTINGS_CARD;
    public static int SETTINGS_INSET;
    public static int SETTINGS_LINE;
    public static int SETTINGS_TEXT;
    public static int SETTINGS_SECONDARY;
    public static int BORDER_STRONG;
    public static int DECK_TOP;
    public static int DECK_BOTTOM;

    public static int KEY;
    public static int KEY_TEXT;
    public static int FUNC;
    public static int FUNC_TEXT;
    public static int SPACE;
    public static int ACTION;
    public static int ACCENT;
    public static int ON_ACCENT;
    public static int SELECTION;
    public static int SELECTION_LINE;
    public static int ORNAMENT_PRIMARY;
    public static int ORNAMENT_SECONDARY;
    public static int RIPPLE_COLOR;
    public static int ACTION_RIPPLE_COLOR;
    public static int TOUCH_SHADE;
    public static int SUCCESS;
    public static int PEN;
    private static int highFrequency;

    public static int maxTypingCount = 12;

    private static final double[] EN_FREQ = {
            8.2, 1.5, 2.8, 4.3, 12.7, 2.2, 2.0, 6.1, 7.0, 0.15,
            0.8, 4.0, 2.4, 6.7, 7.5, 1.9, 0.10, 6.0, 6.3, 9.1,
            2.8, 1.0, 2.4, 0.15, 2.0, 0.07
    };

    private MiraTheme() {
    }

    public static String name(int theme) {
        if (theme == DUNHUANG) return "敦煌";
        if (theme == MORANDI) return "莫兰迪";
        if (theme == CLASSIC_WHITE) return "经典";
        return "米拉之家";
    }

    public static void applyTheme(int theme) {
        applyTheme(theme, dark);
    }

    public static void applyTheme(int theme, boolean isDark) {
        index = theme;
        dark = isDark;
        if (theme == DUNHUANG) applyDunhuang();
        else if (theme == MORANDI) applyMorandi();
        else if (theme == CLASSIC_WHITE) applyClassicWhite();
        else applyMira();
        RIPPLE_COLOR = (ORNAMENT_PRIMARY & 0x00FFFFFF) | (dark ? 0x24000000 : 0x1F000000);
        ACTION_RIPPLE_COLOR = RIPPLE_COLOR;
        if (theme == CLASSIC_WHITE) {
            ACTION_RIPPLE_COLOR = dark ? 0x30000000 | (ON_ACCENT & 0x00FFFFFF) : 0x33FFFFFF;
        }
        TOUCH_SHADE = theme == CLASSIC_WHITE ? (ACCENT & 0x00FFFFFF) | 0x10000000 : 0x22000000;
        PEN = ACCENT;
    }

    private static void applyMira() {
        if (dark) {
            surfaces(0xFF192329, 0xFF202C31, 0xFF26343A, 0xFF1D292F, 0xFF28353A, 0xFF10232F);
            typeAndEdges(0xFFF6EDDF, 0xFFB7C7C7, 0xFF475759, 0xFF879A9B);
            keys(0xFF303B3E, 0xFF263E49, 0xFF3B4546, 0xFF59473E);
            accents(0xFFF3B994, 0xFFD8906B, 0xFF291C18, 0xFF483830, 0xFFBA846C,
                    0xFF85ACB6, 0xFFE8B087, 0xFFA4CCB7);
        } else {
            surfaces(0xFFF0ECE4, 0xFFF8F4EB, 0xFFFBF7EE, 0xFFE4ECEC, 0xFFEBE4D9, 0xFFC8D7D8);
            typeAndEdges(0xFF252D2D, 0xFF4B5E60, 0xFFC9C4B6, 0xFF748484);
            keys(0xFFFCF8EE, 0xFFD8E3E3, 0xFFF7EADB, 0xFFE8BAA4);
            accents(0xFF843E2C, 0xFF834633, 0xFFFFF9EF, 0xFFEFE0D0, 0xFFAD765F,
                    0xFF567986, 0xFF9B634A, 0xFF365C49);
        }
    }

    private static void applyDunhuang() {
        if (dark) {
            surfaces(0xFF141E2D, 0xFF192636, 0xFF233344, 0xFF253F3B, 0xFF29394B, 0xFF112529);
            typeAndEdges(0xFFF6EBCF, 0xFFC2C8AF, 0xFF535D5A, 0xFF958463);
            keys(0xFF303E4D, 0xFF27483F, 0xFF3D493E, 0xFF5B4B32);
            accents(0xFFB0D6BB, 0xFFA7C9AC, 0xFF152F28, 0xFF29483F, 0xFFB99A63,
                    0xFFDCB46D, 0xFF789BC4, 0xFFC0D8AC);
        } else {
            surfaces(0xFFF2E9D6, 0xFFFAF0DB, 0xFFFBF1D9, 0xFFE4E8D5, 0xFFF2E6CB, 0xFFC5CDBA);
            typeAndEdges(0xFF252C25, 0xFF4C5847, 0xFFC9BD97, 0xFF788168);
            keys(0xFFFAEFCF, 0xFFCDDFC9, 0xFFEFE1BC, 0xFFDCC08D);
            accents(0xFF20564B, 0xFF215A52, 0xFFFCF2D5, 0xFFE0E8D3, 0xFF9C783D,
                    0xFF9B7131, 0xFF386780, 0xFF325C46);
        }
    }

    private static void applyMorandi() {
        if (dark) {
            surfaces(0xFF23242D, 0xFF2C2D37, 0xFF33343E, 0xFF2B3135, 0xFF2E3039, 0xFF282830);
            typeAndEdges(0xFFEEE9E8, 0xFFC4C0CA, 0xFF555661, 0xFF8F8D9B);
            keys(0xFF373840, 0xFF333E3D, 0xFF413742, 0xFF534651);
            accents(0xFFC8C2D9, 0xFFAFAABD, 0xFF262431, 0xFF454253, 0xFF9491A6,
                    0xFF9A9FAF, 0xFFB59BA8, 0xFFB6CBBF);
        } else {
            surfaces(0xFFEAE7E4, 0xFFF3EFEB, 0xFFF1EEEB, 0xFFE5E6E0, 0xFFE8E6E3, 0xFFDFDAD8);
            typeAndEdges(0xFF34323A, 0xFF54555E, 0xFFCBC7C5, 0xFF807C85);
            keys(0xFFF5F2EE, 0xFFDCE3DD, 0xFFEBE4E6, 0xFFE0CDD1);
            accents(0xFF4A5367, 0xFF535C71, 0xFFFEF9F6, 0xFFE3DEE5, 0xFF797B87,
                    0xFF697486, 0xFF957984, 0xFF40594E);
        }
    }

    private static void applyClassicWhite() {
        if (dark) {
            surfaces(0xFF000000, 0xFF000000, 0xFF141619, 0xFF1D2127, 0xFF101317, 0xFF000000);
            typeAndEdges(0xFFF1F4F8, 0xFFB1BBC6, 0xFF323840, 0xFF84909E);
            keys(0xFF1B1F24, 0xFF282F37, 0xFF21262D, 0xFF293641);
            accents(0xFFD7E5F4, 0xFFDFE7F1, 0xFF151B23, 0xFF283442, 0xFF758AA2,
                    0xFFB5C8DE, 0xFF8595A7, 0xFFA2C8B9);
            return;
        }
        surfaces(0xFFF6F8FB, 0xFFFFFFFF, 0xFFFFFFFF, 0xFFF1F4F8, 0xFFF5F7FA, 0xFFE9EEF4);
        typeAndEdges(0xFF242A31, 0xFF505B68, 0xFFD8E0E8, 0xFF768390);
        keys(0xFFFFFFFF, 0xFFE6EDF5, 0xFFF6F8FC, 0xFFEAF0F7);
        accents(0xFF34495F, 0xFF2C3744, 0xFFFFFFFF, 0xFFEDF3FA, 0xFF75899E,
                0xFF34495F, 0xFF8C9AAC, 0xFF305D4E);
    }

    private static void surfaces(int canvas, int bar, int card, int inset, int deckTop, int deckBottom) {
        SETTINGS_BG = canvas;
        SETTINGS_BAR = bar;
        SETTINGS_CARD = card;
        SETTINGS_INSET = inset;
        DECK_TOP = deckTop;
        DECK_BOTTOM = deckBottom;
    }

    private static void typeAndEdges(int text, int secondary, int edge, int strongerEdge) {
        SETTINGS_TEXT = text;
        SETTINGS_SECONDARY = secondary;
        KEY_TEXT = text;
        FUNC_TEXT = text;
        SETTINGS_LINE = edge;
        BORDER_STRONG = strongerEdge;
    }

    private static void keys(int letter, int function, int space, int frequent) {
        KEY = letter;
        FUNC = function;
        SPACE = space;
        highFrequency = frequent;
    }

    private static void accents(int accentInk, int action, int actionInk, int selection, int selectedEdge,
                                int ornament, int secondaryOrnament, int success) {
        ACCENT = accentInk;
        ACTION = action;
        ON_ACCENT = actionInk;
        SELECTION = selection;
        SELECTION_LINE = selectedEdge;
        ORNAMENT_PRIMARY = ornament;
        ORNAMENT_SECONDARY = secondaryOrnament;
        SUCCESS = success;
    }

    public static int keyRadius() {
        if (index == DUNHUANG) return 8;
        if (index == MORANDI) return 10;
        if (index == CLASSIC_WHITE) return 12;
        return 14;
    }

    public static int panelRadius(int miraRadius) {
        if (index == DUNHUANG) return Math.max(7, miraRadius - 4);
        if (index == MORANDI) return Math.max(8, miraRadius - 2);
        if (index == CLASSIC_WHITE) return Math.max(8, miraRadius - 1);
        return miraRadius;
    }

    public static int freqColorFor(int typingCount, int fallbackIndex) {
        if (!freqColor) return KEY;
        double t;
        if (typingCount <= 0) {
            int idx = fallbackIndex - 'a';
            if (idx < 0 || idx >= EN_FREQ.length) idx = Math.abs(fallbackIndex) % EN_FREQ.length;
            double f = EN_FREQ[idx] / 12.7;
            t = Math.pow(f, 1.55);
        } else {
            double max = Math.max(12, maxTypingCount);
            double raw = Math.log1p(typingCount) / Math.log1p(max);
            t = Math.pow(Math.min(1.0, Math.max(0.0, raw)), 1.55);
        }
        return blend(KEY, highFrequency, t);
    }

    public static int blend(int c1, int c2, double t) {
        if (t <= 0) return c1;
        if (t >= 1) return c2;
        int a1 = (c1 >> 24) & 0xFF, r1 = (c1 >> 16) & 0xFF, g1 = (c1 >> 8) & 0xFF, b1 = c1 & 0xFF;
        int a2 = (c2 >> 24) & 0xFF, r2 = (c2 >> 16) & 0xFF, g2 = (c2 >> 8) & 0xFF, b2 = c2 & 0xFF;
        int a = (int) (a1 + (a2 - a1) * t);
        int r = (int) (r1 + (r2 - r1) * t);
        int g = (int) (g1 + (g2 - g1) * t);
        int b = (int) (b1 + (b2 - b1) * t);
        return (a << 24) | (r << 16) | (g << 8) | b;
    }
}
