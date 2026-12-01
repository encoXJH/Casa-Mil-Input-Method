package com.casamila.ime;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * M6.19 分享收件箱：记录「通过系统分享送进来的资料」，方便用户确认收到了什么。
 * 真正的资料正文存 DocBank；这里只留一条可看的记录（名称 + 字数 + 时间）。
 */
public final class ShareInbox {
    private static final String PREFS = "casamila_shared";
    private static final String KEY = "inbox";
    private static final int MAX = 30;

    private ShareInbox() {}

    private static SharedPreferences sp(Context c) {
        return c.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    public static void add(Context c, String name, int chars) {
        try {
            SharedPreferences p = sp(c);
            JSONArray arr;
            try {
                String raw = p.getString(KEY, "[]");
                arr = new JSONArray(raw == null ? "[]" : raw);
            } catch (Throwable t) {
                arr = new JSONArray();
            }
            JSONObject o = new JSONObject();
            o.put("name", name == null ? "分享内容" : name);
            o.put("chars", chars);
            o.put("time", new SimpleDateFormat("MM-dd HH:mm", Locale.CHINA).format(new Date()));
            arr.put(o);
            while (arr.length() > MAX) arr.remove(0);
            p.edit().putString(KEY, arr.toString()).apply();
        } catch (Throwable ignored) {}
    }

    /** 供设置页展示的可读文本 */
    public static String raw(Context c) {
        StringBuilder sb = new StringBuilder();
        try {
            String s = sp(c).getString(KEY, "[]");
            JSONArray arr = new JSONArray(s == null ? "[]" : s);
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null) continue;
                sb.append("• ").append(o.optString("time", "")).append("  ")
                  .append(o.optString("name", "")).append("（")
                  .append(o.optInt("chars", 0)).append(" 字）\n");
            }
        } catch (Throwable ignored) {}
        return sb.toString();
    }

    public static void clear(Context c) {
        try { sp(c).edit().putString(KEY, "[]").apply(); } catch (Throwable ignored) {}
    }
}
