package com.casamila.ime;

import android.content.Context;
import android.content.SharedPreferences;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;

/**
 * M5.0 中英混排：英文词表 + 片段识别。
 *
 * 纯逻辑类，不碰任何 View，不依赖词库加载状态。
 * 设计底线（吸取 M3.9 正则崩溃教训）：
 *  - 绝不使用 java.util.regex，全部手写逐字扫描；
 *  - 所有公共方法内部吞掉异常，失败返回"没有英文候选"，绝不拖垮中文主链路；
 *  - 只做"给出英文候选"，不改变中文拼音候选本身的顺序。
 *
 * 三层分流由调用方（CasamilaIME.recomputeCandidates）决定：
 *  - A 类 非拼音英文词（ok/no/the…）：中文无精确全拼词 → 英文词可提前；
 *  - B 类 拼音英文同形（ai/an/man…）：中文有精确全拼词 → 英文词追加在后；
 *  - C 类 单字母（n/a/o）：调用方不加英文，本类不受理 length<2。
 */
public final class MixedInput {
    private static final String TAG = "MixedInput";
    private static final String PREFS = "casamila_en_words";
    private static final String KEY_FREQ = "freq";

    /** 内置高频英文词（小写，按常用度大致排序）。长度均 >= 2；单字母不收。 */
    private static final String[] BUILTIN = {
        // 用户最常夹在中文里的短词
        "ok", "no", "yes", "hi", "go", "up", "on", "in", "is", "it", "am", "are",
        "we", "us", "me", "my", "you", "your", "the", "and", "for", "not", "but",
        "can", "have", "has", "had", "do", "does", "did", "this", "that", "these",
        "those", "with", "from", "to", "of", "at", "by", "or", "so", "if", "then",
        "than", "when", "where", "what", "how", "why", "who", "which", "all", "any",
        "some", "more", "most", "much", "many", "very", "just", "now", "well", "good",
        "bad", "better", "best", "hello", "bye", "thanks", "thank", "please", "sorry",
        "love", "work", "time", "day", "week", "month", "year", "name", "phone",
        "email", "wifi", "app", "logo", "top", "new", "old", "free", "hot", "cool",
        "nice", "great", "wow", "okay", "sure", "maybe", "really", "today", "tomorrow",
        "yesterday", "here", "there", "home", "go", "come", "want", "need", "like",
        "know", "think", "feel", "make", "take", "give", "get", "put", "see", "look",
        "use", "used", "using", "one", "two", "three", "first", "last", "next",
        // 常见 AI / 科技词
        "ai", "app", "ai", "id", "ip", "ui", "ux", "api", "cpu", "gps", "pdf", "sql",
        "html", "http", "json", "deepseek", "chatgpt", "bot",
        "robot", "model", "data", "code", "bug", "test", "file", "link", "web", "net",
        // 常见同形拼音串（B 类，故意收录，便于验证 ai/an/man 混排）
        "an", "man", "fan", "in", "on", "up", "us", "no"
    };

    private MixedInput() {}

    /**
     * 找出以 prefix 开头的英文词候选。
     * @param lowerPrefix 已输入的小写字母串（长度须 >= 2）
     * @param ctx 用于读用户词频（可为 null）
     * @param limit 最多返回几个
     * @return 英文词列表（小写），按"完整词优先 + 用户频率 + 短词优先"排序；无匹配返回空
     */
    public static List<String> match(String lowerPrefix, Context ctx, int limit) {
        List<String> out = new ArrayList<>();
        try {
            if (lowerPrefix == null || lowerPrefix.length() < 2 || !isLetters(lowerPrefix)) return out;
            String p = lowerPrefix.toLowerCase(java.util.Locale.ROOT);

            LinkedHashSet<String> found = new LinkedHashSet<>();
            // 内置词：前缀匹配
            for (String w : BUILTIN) {
                if (w.length() >= p.length() && w.startsWith(p)) found.add(w);
            }
            // 用户自建词：从 SharedPreferences 的词频表里找前缀匹配
            try {
                SharedPreferences sp = ctx == null ? null
                        : ctx.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
                if (sp != null) {
                    String all = sp.getString(KEY_FREQ, "");
                    if (all != null && !all.isEmpty()) {
                        for (String line : all.split("\n")) {
                            String w = line.trim().toLowerCase(java.util.Locale.ROOT);
                            if (w.length() >= 2 && w.startsWith(p)) found.add(w);
                        }
                    }
                }
            } catch (Throwable ignored) {}

            if (found.isEmpty()) return out;

            // 排序：完整词(长度==p)优先 → 用户频率高优先 → 词短优先 → 表内顺序(LinkedHashSet 保序)
            final SharedPreferences spf = ctx == null ? null
                    : ctx.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
            List<String> list = new ArrayList<>(found);
            list.sort((a, b) -> {
                boolean ea = a.length() == p.length(), eb = b.length() == p.length();
                if (ea != eb) return ea ? -1 : 1;
                int fa = freq(spf, a), fb = freq(spf, b);
                if (fa != fb) return Integer.compare(fb, fa);
                if (a.length() != b.length()) return Integer.compare(a.length(), b.length());
                return 0;
            });
            for (String w : list) {
                if (out.size() >= limit) break;
                out.add(w);
            }
        } catch (Throwable t) {
            android.util.Log.w(TAG, "match 异常", t);
            return new ArrayList<>();
        }
        return out;
    }

    /** prefix 是否是某个内置/自建英文词的完整拼写（A 类判定用） */
    public static boolean isCompleteWord(String lower, Context ctx) {
        try {
            if (lower == null || lower.length() < 2 || !isLetters(lower)) return false;
            String p = lower.toLowerCase(java.util.Locale.ROOT);
            for (String w : BUILTIN) if (w.equals(p)) return true;
            SharedPreferences sp = ctx == null ? null
                    : ctx.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
            if (sp != null) {
                String all = sp.getString(KEY_FREQ, "");
                if (all != null) {
                    for (String line : all.split("\n")) {
                        if (line.trim().equalsIgnoreCase(p)) return true;
                    }
                }
            }
        } catch (Throwable ignored) {}
        return false;
    }

    /** 用户采纳了某个英文词 → 记一次频，下次排更前 */
    public static void noteUse(String word, Context ctx) {
        try {
            if (word == null || word.length() < 2 || !isLetters(word) || ctx == null) return;
            SharedPreferences sp = ctx.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
            String all = sp.getString(KEY_FREQ, "");
            LinkedHashSet<String> set = new LinkedHashSet<>();
            if (all != null && !all.isEmpty()) {
                for (String line : all.split("\n")) {
                    String w = line.trim().toLowerCase(java.util.Locale.ROOT);
                    if (w.length() >= 2) set.add(w);
                }
            }
            // 放到最前 = 频率最高（简单有效的"最近最常用"）
            set.remove(word.toLowerCase(java.util.Locale.ROOT));
            StringBuilder sb = new StringBuilder(word.toLowerCase(java.util.Locale.ROOT)).append('\n');
            for (String w : set) sb.append(w).append('\n');
            sp.edit().putString(KEY_FREQ, sb.toString()).apply();
        } catch (Throwable ignored) {}
    }

    private static int freq(SharedPreferences sp, String word) {
        if (sp == null) return 0;
        try {
            String all = sp.getString(KEY_FREQ, "");
            if (all == null) return 0;
            int n = 0, rank = 0;
            for (String line : all.split("\n")) {
                if (line.trim().equalsIgnoreCase(word)) { n = Math.max(n, 1000 - rank); }
                rank++;
            }
            return n;
        } catch (Throwable ignored) { return 0; }
    }

    /** 纯字母判断，不用正则 */
    private static boolean isLetters(String s) {
        if (s == null || s.isEmpty()) return false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (!((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z'))) return false;
        }
        return true;
    }
}
