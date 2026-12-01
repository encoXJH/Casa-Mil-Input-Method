package com.casamila.ime;

import android.content.Context;
import android.content.SharedPreferences;

/** Output settings are scoped to an endpoint and model, and never affect other AI features. */
public final class ProjectAnalysisSettings {
    private static final String PREFS = "casamila_project_analysis";
    private ProjectAnalysisSettings() {}

    public static String loadText(Context context, String endpoint, String model) {
        try {
            String raw = context.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    .getString(ProjectAnalysisTokenPolicy.settingKey(endpoint, model), "");
            Integer value = ProjectAnalysisTokenPolicy.parseOverride(endpoint, model, raw);
            return value == null ? "" : Integer.toString(value);
        } catch (RuntimeException invalidSavedSetting) {
            // A stale or corrupt setting must not reintroduce an unsupported forced output limit.
            return "";
        }
    }

    public static Integer outputTokens(Context context, String endpoint, String model) {
        return ProjectAnalysisTokenPolicy.parseOverride(endpoint, model, loadText(context, endpoint, model));
    }

    public static void save(Context context, String endpoint, String model, String raw) {
        Integer value = ProjectAnalysisTokenPolicy.parseOverride(endpoint, model, raw);
        String settingKey = ProjectAnalysisTokenPolicy.settingKey(endpoint, model);
        SharedPreferences.Editor editor = context.getApplicationContext()
                .getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit();
        if (value == null) editor.remove(settingKey);
        else editor.putString(settingKey, Integer.toString(value));
        if (!editor.commit()) throw new IllegalStateException("截图分析额度未能保存，请重试");
    }
}
