package com.casamila.ime;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 改写按钮各自独立的资料库（0~3 四个按钮，互不混用）。
 *
 * 老版本是「一个共享资料池 + 每个按钮勾选」；这里改成「四个独立的库」：
 * 添加资料时必须指定归到哪个按钮，改写某按钮时只带它自己库里的资料，
 * 不同按钮的资料不会混在一起。
 *
 * 升级时把老资料按原勾选关系分发到各按钮库；没被任何按钮勾选的默认放按钮 0，
 * 避免老用户升级后资料丢失。迁移只做一次。
 *
 * 按钮自带的旧资料（casamila_rewrite 里的 d0~d3）继续有效，
 * mergedFor() 会把「旧 doc + 该按钮自己库里的文档」合并后发给 AI。
 * 全部本地存储，不联网、不上传。
 */
public final class DocBank {
    private static final String PREFS = "casamila_docbank";
    private static final String K_DOCS = "docs_";       // docs_0 .. docs_3：各按钮自己的库
    private static final String K_NEXT = "next";        // 全局 id 计数器，保证跨库 id 唯一
    private static final String K_MIGRATED = "migrated_v2";
    public static final int BTN = 4;
    public static final int MAX_DOC_CHARS = 20000;      // 单份资料上限
    public static final int MAX_MERGE_CHARS = 20000;    // 合并后总上限

    private DocBank() {}

    private static SharedPreferences sp(Context c) {
        return c.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    /** 一份资料：id + 名称 + 全文 */
    public static final class Doc {
        public final int id;
        public final String name;
        public final String text;
        public Doc(int id, String name, String text) {
            this.id = id;
            this.name = name == null ? "" : name;
            this.text = text == null ? "" : text;
        }
    }

    private static String clip(String s, int max) {
        if (s == null) return "";
        String t = s.trim();
        return t.length() > max ? t.substring(0, max) : t;
    }

    private static int idx(int i) { return (i < 0 || i >= BTN) ? 0 : i; }

    /** 底层写入：不触发迁移，id 用全局计数器，返回新 id（失败 -1） */
    private static int addRaw(SharedPreferences p, int b, String name, String text) {
        try {
            JSONArray arr = new JSONArray(p.getString(K_DOCS + b, "[]"));
            int id = p.getInt(K_NEXT, 1);
            if (id < 1) id = 1;
            JSONObject o = new JSONObject();
            o.put("id", id);
            o.put("name", clip(name, 40));
            o.put("text", clip(text, MAX_DOC_CHARS));
            arr.put(o);
            p.edit().putString(K_DOCS + b, arr.toString()).putInt(K_NEXT, id + 1).apply();
            return id;
        } catch (Throwable ignored) {
            return -1;
        }
    }

    /** 老数据一次性迁移：共享池 + 勾选 → 四个独立库 */
    private static void migrate(Context c) {
        try {
            SharedPreferences p = sp(c);
            if (p.getBoolean(K_MIGRATED, false)) return;
            List<Doc> oldDocs = new ArrayList<>();
            try {
                JSONArray arr = new JSONArray(p.getString("docs", "[]"));
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject o = arr.optJSONObject(i);
                    if (o == null) continue;
                    oldDocs.add(new Doc(o.optInt("id", 0), o.optString("name", ""), o.optString("text", "")));
                }
            } catch (Throwable ignored) {}
            if (!oldDocs.isEmpty()) {
                Set<Integer>[] sels = new Set[BTN];
                for (int b = 0; b < BTN; b++) {
                    sels[b] = new LinkedHashSet<Integer>();
                    String s = p.getString("sel" + b, "");
                    if (s != null && !s.trim().isEmpty()) {
                        for (String part : s.split(",")) {
                            try { int v = Integer.parseInt(part.trim()); if (v > 0) sels[b].add(v); }
                            catch (Throwable ignored) {}
                        }
                    }
                }
                for (Doc d : oldDocs) {
                    boolean any = false;
                    for (int b = 0; b < BTN; b++) {
                        if (sels[b].contains(d.id)) {
                            addRaw(p, b, d.name, d.text);   // 被勾选的按钮各复制一份
                            any = true;
                        }
                    }
                    if (!any) addRaw(p, 0, d.name, d.text);  // 没被勾选 → 默认按钮 0，避免丢失
                }
            }
            p.edit().putBoolean(K_MIGRATED, true).apply();
        } catch (Throwable ignored) {}
    }

    /** 列出某按钮库里的全部资料（按添加顺序） */
    public static List<Doc> list(Context c, int index) {
        migrate(c);
        List<Doc> out = new ArrayList<>();
        try {
            String raw = sp(c).getString(K_DOCS + idx(index), "[]");
            JSONArray arr = new JSONArray(raw == null ? "[]" : raw);
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null) continue;
                out.add(new Doc(o.optInt("id", 0), o.optString("name", ""), o.optString("text", "")));
            }
        } catch (Throwable ignored) {}
        return out;
    }

    public static int count(Context c, int index) { return list(c, index).size(); }

    /** 往某按钮的库新增一份资料，返回 id；失败 -1 */
    public static int add(Context c, int index, String name, String text) {
        migrate(c);
        return addRaw(sp(c), idx(index), name, text);
    }

    /** 从某按钮的库删除一份资料 */
    public static void remove(Context c, int index, int id) {
        migrate(c);
        try {
            int b = idx(index);
            SharedPreferences p = sp(c);
            JSONArray arr = new JSONArray(p.getString(K_DOCS + b, "[]"));
            JSONArray next = new JSONArray();
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null || o.optInt("id", 0) == id) continue;
                next.put(o);
            }
            p.edit().putString(K_DOCS + b, next.toString()).apply();
        } catch (Throwable ignored) {}
    }

    /** 把某份资料从一个按钮库移到另一个（分享内容重新归属用） */
    public static void move(Context c, int from, int to, int id) {
        migrate(c);
        try {
            int f = idx(from), t = idx(to);
            if (f == t) return;
            SharedPreferences p = sp(c);
            JSONArray fa = new JSONArray(p.getString(K_DOCS + f, "[]"));
            Doc found = null;
            JSONArray keep = new JSONArray();
            for (int i = 0; i < fa.length(); i++) {
                JSONObject o = fa.optJSONObject(i);
                if (o == null) continue;
                if (o.optInt("id", 0) == id) {
                    found = new Doc(id, o.optString("name", ""), o.optString("text", ""));
                } else {
                    keep.put(o);
                }
            }
            if (found == null) return;
            JSONArray ta = new JSONArray(p.getString(K_DOCS + t, "[]"));
            JSONObject o = new JSONObject();
            o.put("id", found.id);
            o.put("name", found.name);
            o.put("text", found.text);
            ta.put(o);
            p.edit().putString(K_DOCS + f, keep.toString())
                    .putString(K_DOCS + t, ta.toString()).apply();
        } catch (Throwable ignored) {}
    }

    /**
     * 某按钮改写时要带的全部资料：该按钮旧 doc + 它自己库里的全部文档。
     * 只取这个按钮的库，绝不混入其他按钮的资料。用「资料名」分段方便 AI 区分来源。
     */
    public static String mergedFor(Context c, int index) {
        int b = idx(index);
        StringBuilder sb = new StringBuilder();
        try {
            String old = DeepSeekClient.rwDoc(c, b);
            if (old != null && !old.trim().isEmpty()) sb.append(old.trim());
            for (Doc d : list(c, b)) {
                if (d.text.trim().isEmpty()) continue;
                if (sb.length() > 0) sb.append("\n\n");
                sb.append("【资料：").append(d.name.isEmpty() ? "未命名" : d.name).append("】\n")
                  .append(d.text.trim());
                if (sb.length() >= MAX_MERGE_CHARS) break;
            }
        } catch (Throwable ignored) {}
        String out = sb.toString();
        return out.length() > MAX_MERGE_CHARS ? out.substring(0, MAX_MERGE_CHARS) : out;
    }
}
