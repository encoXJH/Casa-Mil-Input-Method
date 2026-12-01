package com.casamila.ime;

import android.content.Context;
import android.content.SharedPreferences;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 按键纠错学习模型（M3.2）。
 *
 * 只学「手指落在按键的什么位置」，不学你打的任何文字：
 *   1) 每个键记一组落点统计量（次数、偏移和、偏移平方和）；
 *   2) 用「按键 → 同行区域 → 全局」三级收缩，冷门键（q/z/x）从邻居借经验；
 *   3) 解码时由调用方先做「中心区锁定」，模型只处理模棱两可的落点；
 *   4) 删错重打：删了相邻键又改打另一个，记一次纠正，攒够后参与热区修正。
 *
 * 数据只存本机 SharedPreferences，可导出为 JSON 文件（纯数字，无输入内容）。
 * 密码框 / 无痕框由调用方跳过，不进入这里。
 */
public class TouchModel {
    public static final String VERSION = "1";

    private static final String SP = "casamila_touch";
    private static final String K_ON = "on";
    private static final String K_DATA = "data";

    /** QWERTY 三行，用于「键 → 行 → 全局」收缩 */
    private static final String[] ROWS = {"qwertyuiop", "asdfghjkl", "zxcvbnm"};

    /** 单个键的落点统计（归一化坐标：相对半键宽 / 半键高，半键 = 1） */
    public static class Stat {
        public double n, sx, sy, sxx, syy;
    }

    private static final Map<String, Stat> KEYS = new HashMap<>();
    /** "w>e" -> 次数：删了 w 改打 e */
    private static final Map<String, Integer> CORRECT = new HashMap<>();
    private static boolean enabled = true;
    private static Context app;

    private TouchModel() {}

    // ---------------- 生命周期 / 开关 ----------------

    public static synchronized void init(Context c) {
        if (c == null) return;
        app = c.getApplicationContext();
        SharedPreferences sp = app.getSharedPreferences(SP, Context.MODE_PRIVATE);
        enabled = sp.getBoolean(K_ON, true);
        // 设置页与键盘在同一进程：谁先初始化谁加载；已有内存数据就不再覆盖，
        // 避免刚学到、还没落盘的样本被旧数据盖掉。
        if (!KEYS.isEmpty() || !CORRECT.isEmpty()) return;
        String data = sp.getString(K_DATA, "");
        if (data != null && !data.isEmpty()) {
            KEYS.clear();
            CORRECT.clear();
            parseInto(data, KEYS, CORRECT);
        }
    }

    public static boolean isEnabled() { return enabled; }

    public static synchronized void setEnabled(Context c, boolean on) {
        enabled = on;
        Context ctx = (c != null) ? c.getApplicationContext() : app;
        if (ctx != null) {
            ctx.getSharedPreferences(SP, Context.MODE_PRIVATE)
                    .edit().putBoolean(K_ON, on).apply();
        }
    }

    // ---------------- 学习 ----------------

    /**
     * 记一次落点。nx / ny 是相对键中心的归一化偏移（半键宽 = 1，半键高 = 1）。
     * 归一化后仍在 ±1.4 以内才算「点在附近」；超出多半是滑到别的键，丢弃。
     */
    public static synchronized void record(String key, double nx, double ny) {
        if (!enabled || key == null || key.isEmpty()) return;
        if (nx < -1.4 || nx > 1.4 || ny < -1.4 || ny > 1.4) return;
        Stat s = KEYS.get(key);
        if (s == null) { s = new Stat(); KEYS.put(key, s); }
        s.n += 1;
        s.sx += nx;
        s.sy += ny;
        s.sxx += nx * nx;
        s.syy += ny * ny;
    }

    /**
     * 收缩后的个人偏移（归一化）。
     * 数据少的键向同行均值靠，同行再向全局均值靠；无数据时返回接近 0。
     */
    public static synchronized double[] offsetOf(String key) {
        double[] gm = mean(sumAll());
        if (key == null || key.isEmpty()) return new double[]{0, 0};
        Stat row = sumRow(rowOf(key));
        double[] rm = shrink(mean(row), row.n, gm, 6.0);
        Stat k = KEYS.get(key);
        double[] km = shrink(mean(k), (k == null) ? 0 : k.n, rm, 8.0);
        return km;
    }

    /** 删了 deleted、改打 typed，记一次纠正（供统计与后续调参）。 */
    public static synchronized void noteCorrection(String deleted, String typed) {
        if (!enabled || deleted == null || typed == null) return;
        if (deleted.equals(typed)) return;
        String k = deleted + ">" + typed;
        Integer v = CORRECT.get(k);
        CORRECT.put(k, (v == null) ? 1 : v + 1);
    }

    /**
     * 撤销一次「被用户否定的落点」。
     * 用户删掉某个字母又改打相邻键，说明那次按键判错了；把那次样本从统计里减掉，
     * 不让错误落点继续影响热区。坐标为该次落点相对该键的归一化偏移。
     */
    public static synchronized void discount(String key, double nx, double ny) {
        if (key == null || key.isEmpty()) return;
        Stat s = KEYS.get(key);
        if (s == null || s.n <= 0) return;
        s.n -= 1;
        s.sx -= nx;
        s.sy -= ny;
        s.sxx -= nx * nx;
        s.syy -= ny * ny;
        if (s.n <= 0) KEYS.remove(key);
    }

    // ---------------- 统计 ----------------

    /** M6.3：单个键的落点次数（用于按键频次深浅上色） */
    public static synchronized long countOf(String key) {
        Stat s = KEYS.get(key);
        return s == null ? 0 : (long) s.n;
    }

    public static synchronized int learnedKeys() {
        int n = 0;
        for (Stat s : KEYS.values()) if (s.n >= 3) n++;
        return n;
    }

    public static synchronized long totalSamples() {
        long n = 0;
        for (Stat s : KEYS.values()) n += (long) s.n;
        return n;
    }

    public static synchronized int correctionCount() {
        int n = 0;
        for (Integer v : CORRECT.values()) n += (v == null) ? 0 : v;
        return n;
    }

    /** 最常出现的几条纠正，形如 "w → e ×7" */
    public static synchronized List<String> topCorrections(int max) {
        List<Map.Entry<String, Integer>> list = new ArrayList<>(CORRECT.entrySet());
        list.sort((a, b) -> Integer.compare(b.getValue(), a.getValue()));
        List<String> out = new ArrayList<>();
        for (Map.Entry<String, Integer> e : list) {
            if (out.size() >= max) break;
            String[] p = e.getKey().split(">");
            if (p.length == 2) out.add(p[0] + " → " + p[1] + "  ×" + e.getValue());
        }
        return out;
    }

    // ---------------- 持久化 / 导出导入 ----------------

    public static synchronized void clear() {
        KEYS.clear();
        CORRECT.clear();
        save();
    }

    public static synchronized void save() {
        if (app == null) return;
        app.getSharedPreferences(SP, Context.MODE_PRIVATE)
                .edit().putString(K_DATA, exportToJson()).apply();
    }

    /** 导出为 JSON 文本（纯数字，不含任何输入内容）。 */
    public static synchronized String exportToJson() {
        StringBuilder sb = new StringBuilder(1024);
        sb.append("{\"v\":").append(VERSION).append(",\"keys\":{");
        boolean first = true;
        for (Map.Entry<String, Stat> e : KEYS.entrySet()) {
            if (!first) sb.append(',');
            first = false;
            Stat s = e.getValue();
            sb.append('"').append(e.getKey()).append("\":{")
              .append("\"n\":").append(fmt(s.n)).append(',')
              .append("\"sx\":").append(fmt(s.sx)).append(',')
              .append("\"sy\":").append(fmt(s.sy)).append(',')
              .append("\"sxx\":").append(fmt(s.sxx)).append(',')
              .append("\"syy\":").append(fmt(s.syy)).append('}');
        }
        sb.append("},\"corr\":{");
        first = true;
        for (Map.Entry<String, Integer> e : CORRECT.entrySet()) {
            if (!first) sb.append(',');
            first = false;
            sb.append('"').append(e.getKey()).append("\":").append(e.getValue());
        }
        sb.append("}}");
        return sb.toString();
    }

    /** 从 JSON 导入；成功返回 true。会覆盖现有数据。 */
    public static synchronized boolean importFromJson(String json) {
        if (json == null || !json.contains("\"keys\"")) return false;
        Map<String, Stat> keys = new HashMap<>();
        Map<String, Integer> corr = new HashMap<>();
        parseInto(json, keys, corr);
        if (keys.isEmpty() && corr.isEmpty()) return false;
        KEYS.clear(); KEYS.putAll(keys);
        CORRECT.clear(); CORRECT.putAll(corr);
        save();
        return true;
    }

    /** 供设置页展示：把每个键学到的偏移说成人话。 */
    public static synchronized List<String> describe(int max) {
        List<String> out = new ArrayList<>();
        List<Map.Entry<String, Stat>> list = new ArrayList<>(KEYS.entrySet());
        list.sort((a, b) -> Double.compare(b.getValue().n, a.getValue().n));
        for (Map.Entry<String, Stat> e : list) {
            if (out.size() >= max) break;
            Stat s = e.getValue();
            if (s.n < 1) continue;
            double[] m = mean(s);
            out.add(String.format(Locale.US, "%s  点了%d次  偏(%+.2f, %+.2f)",
                    e.getKey().toUpperCase(), (int) s.n, m[0], m[1]));
        }
        return out;
    }

    // ---------------- 内部算法 ----------------

    /**
     * 极简 JSON 扫描器（M3.9）。
     *
     * 为什么要手写而不用java.util.regex.Pattern：
     *   真机 Android 用的是 ICU 版正则引擎，比桌面 JDK 的引擎严格得多。
     *   原先那条正则末尾的 `}` 没转义，桌面 JDK 能编译、真机直接抛
     *   PatternSyntaxException —— 而它又是静态字段，导致整个 TouchModel 类
     *   初始化失败，此后所有调用都变 NoClassDefFoundError，中文输入链路被彻底掐断。
     *   手写扫描器不依赖任何正则引擎，所有 Android 版本行为一致；且只认识本类
     *   exportToJson() 导出的那一种固定格式，逻辑更简单、更可控。
     */
    private static final class Js {
        final String s;
        int p;
        Js(String s) { this.s = s; }

        void ws() {
            while (p < s.length() && Character.isWhitespace(s.charAt(p))) p++;
        }

        /** 吃掉一个字符（跳过前导空白）；存在则 true */
        boolean eat(char c) {
            ws();
            if (p < s.length() && s.charAt(p) == c) { p++; return true; }
            return false;
        }

        /** 读一个 JSON 字符串（含两端引号），失败返回 null */
        String str() {
            ws();
            if (p >= s.length() || s.charAt(p) != '"') return null;
            int st = ++p;
            StringBuilder sb = new StringBuilder();
            while (p < s.length()) {
                char c = s.charAt(p++);
                if (c == '"') return sb.toString();
                if (c == '\\' && p < s.length()) {
                    char e = s.charAt(p++);
                    sb.append(e == 'n' ? '\n' : e == 't' ? '\t' : e == 'r' ? '\r' : e);
                } else {
                    sb.append(c);
                }
            }
            return null;
        }

        /** 读一个数字字面量，失败返回 null */
        String num() {
            ws();
            int st = p;
            while (p < s.length()) {
                char c = s.charAt(p);
                if ((c >= '0' && c <= '9') || c == '-' || c == '+'
                        || c == '.' || c == 'e' || c == 'E') p++;
                else break;
            }
            return p > st ? s.substring(st, p) : null;
        }
    }

    /** 从 JSON 还原统计。全程无正则、无静态初始化风险；任何格式异常都只导致「不加载」，绝不崩溃。 */
    private static void parseInto(String json, Map<String, Stat> keys, Map<String, Integer> corr) {
        if (json == null) return;
        try {
            Js j = new Js(json);
            if (!j.eat('{')) return;
            while (j.p < json.length()) {
                String field = j.str();
                if (field == null) break;
                if (!j.eat(':')) break;
                if ("keys".equals(field)) {
                    if (!j.eat('{')) break;
                    while (j.p < json.length()) {
                        if (j.eat('}')) break;
                        String key = j.str();
                        if (key == null) break;
                        if (!j.eat(':') || !j.eat('{')) break;
                        Stat st = new Stat();
                        while (j.p < json.length()) {
                            if (j.eat('}')) break;
                            String f = j.str();
                            if (f == null) break;
                            if (!j.eat(':')) break;
                            double dv = d(j.num());
                            if ("n".equals(f)) st.n = dv;
                            else if ("sx".equals(f)) st.sx = dv;
                            else if ("sy".equals(f)) st.sy = dv;
                            else if ("sxx".equals(f)) st.sxx = dv;
                            else if ("syy".equals(f)) st.syy = dv;
                            j.eat(',');
                        }
                        if (st.n > 0 && key.length() == 1
                                && key.charAt(0) >= 'a' && key.charAt(0) <= 'z') {
                            keys.put(key, st);
                        }
                        j.eat(',');
                    }
                } else if ("corr".equals(field)) {
                    if (!j.eat('{')) break;
                    while (j.p < json.length()) {
                        if (j.eat('}')) break;
                        String key = j.str();
                        if (key == null) break;
                        if (!j.eat(':')) break;
                        String v = j.num();
                        try { if (v != null) corr.put(key, Integer.parseInt(v)); }
                        catch (Throwable ignored) {}
                        j.eat(',');
                    }
                } else {
                    // 未知字段（如顶层 "v":1）：跳过它的值
                    if (j.num() == null) j.str();
                }
                j.eat(',');
            }
        } catch (Throwable ignored) {}
    }

    private static double d(String s) {
        try { return Double.parseDouble(s); } catch (Throwable t) { return 0; }
    }

    private static String fmt(double v) {
        return String.format(Locale.US, "%.4f", v);
    }

    private static double[] mean(Stat s) {
        if (s == null || s.n <= 0) return new double[]{0, 0};
        return new double[]{s.sx / s.n, s.sy / s.n};
    }

    private static double[] shrink(double[] self, double n, double[] prior, double lam) {
        if (n <= 0) return prior;
        double w = n / (n + lam);
        return new double[]{
            w * self[0] + (1 - w) * prior[0],
            w * self[1] + (1 - w) * prior[1]
        };
    }

    private static String rowOf(String k) {
        for (String r : ROWS) if (r.indexOf(k) >= 0) return r;
        return "";
    }

    private static Stat sumRow(String row) {
        Stat t = new Stat();
        if (row == null || row.isEmpty()) return t;
        for (int i = 0; i < row.length(); i++) {
            addStat(t, KEYS.get(String.valueOf(row.charAt(i))));
        }
        return t;
    }

    private static Stat sumAll() {
        Stat t = new Stat();
        for (Stat s : KEYS.values()) addStat(t, s);
        return t;
    }

    private static void addStat(Stat t, Stat s) {
        if (s == null) return;
        t.n += s.n;
        t.sx += s.sx;
        t.sy += s.sy;
        t.sxx += s.sxx;
        t.syy += s.syy;
    }
}
