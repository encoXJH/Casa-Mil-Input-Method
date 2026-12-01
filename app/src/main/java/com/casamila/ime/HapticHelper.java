package com.casamila.ime;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;
import android.os.VibrationEffect;
import android.os.Vibrator;

/**
 * M6.18 按键震动反馈（纯本地、可在后台开关）。
 * - 开关存 SharedPreferences，默认开。
 * - 短震约 15ms，按键落下时触发。
 * - 任何异常都静默吞掉，绝不影响输入。
 */
public final class HapticHelper {
    private static final String PREFS = "casamila_haptic";
    private static final String KEY_ON = "on";
    private static final long DURATION_MS = 15L;

    private HapticHelper() {}

    private static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    /** 是否开启（默认开） */
    public static boolean isEnabled(Context c) {
        try { return prefs(c).getBoolean(KEY_ON, true); }
        catch (Throwable t) { return true; }
    }

    public static void setEnabled(Context c, boolean on) {
        try { prefs(c).edit().putBoolean(KEY_ON, on).apply(); } catch (Throwable ignored) {}
    }

    /** 触发一次短震（开才震） */
    public static void tick(Context c) {
        try {
            if (!isEnabled(c)) return;
            Vibrator v = (Vibrator) c.getSystemService(Context.VIBRATOR_SERVICE);
            if (v == null || !v.hasVibrator()) return;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                v.vibrate(VibrationEffect.createOneShot(DURATION_MS,
                    VibrationEffect.DEFAULT_AMPLITUDE));
            } else {
                //noinspection deprecation
                v.vibrate(DURATION_MS);
            }
        } catch (Throwable ignored) {}
    }
}
