package com.casamila.ime;

import android.content.Context;
import android.content.SharedPreferences;

import java.util.ArrayList;
import java.util.List;

/**
 * M5.0 序号联想状态机（格式驱动，独立于语义联想）。
 *
 * 循环：序号("1、") → 句末标点(；/。) → 下一个序号("2、") → …
 *
 * 设计底线（吸取 M3.9 正则崩溃教训）：
 *  - 绝不使用 java.util.regex；序号识别全部手写逐字扫描；
 *  - 序号状态存 SharedPreferences，独立于 PinyinEngine 的搭配表，
 *    打标点触发的 breakContext() 不会清掉它；
 *  - 所有公共方法吞异常，失败返回空，绝不拖垮输入主链。
 *
 * 支持样式：
 *  数字+分隔符  1、 1， 1. 1- 1－ (1) （1）
 *  "第X"式      第一， 第二步、
 *  中文数字     一、 二、
 *  字母式       A、 a)
 */
public final class SeqAssoc {
    private static final String TAG = "SeqAssoc";
    private static final String PREFS = "casamila_seq";
    private static final String K_ACTIVE = "active";
    private static final String K_STYLE = "style";     // 0=数字 1=第X 2=中文数字 3=字母
    private static final String K_SEP = "sep";         // 分隔符
    private static final String K_NUM = "num";         // 当前序号数值（数字式）
    private static final String K_PUNCT = "punct";     // 上次选的句末标点

    private static final String[] END_PUNCT = { "；", "。", "，" };

    private SeqAssoc() {}

    /**
     * 用户刚上屏了一段文本，判断它是不是"序号"并激活/推进状态机。
     * @param committed 刚上屏的文本（可能整段，取末尾判断）
     * @return 若识别为序号，返回应提示的句末标点候选；否则返回空列表
     */
    public static List<String> onCommit(String committed, Context ctx) {
        List<String> out = new ArrayList<>();
        try {
            if (committed == null || committed.isEmpty() || ctx == null) return out;
            String s = committed.trim();
            Seq seq = parseSeq(s);
            if (seq == null) return out;

            SharedPreferences sp = ctx.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
            sp.edit()
                    .putBoolean(K_ACTIVE, true)
                    .putInt(K_STYLE, seq.style)
                    .putString(K_SEP, seq.sep)
                    .putInt(K_NUM, seq.num)
                    .apply();
            // 识别到序号 → 给句末标点候选
            String favPunct = sp.getString(K_PUNCT, "");
            if (favPunct != null && !favPunct.isEmpty() && END_PUNCT.length > 0) {
                out.add(favPunct);   // 上次爱用的排最前
            }
            for (String p : END_PUNCT) {
                if (!out.contains(p)) out.add(p);
            }
        } catch (Throwable t) {
            android.util.Log.w(TAG, "onCommit 异常", t);
        }
        return out;
    }

    /**
     * 用户刚上屏了句末标点（；。），若处于列举中 → 给出下一个序号候选。
     * @return 下一个序号列表（第一个是"下一个"，其后是再下一个、换行提示）；未激活返回空
     */
    public static List<String> onEndPunct(String punct, Context ctx) {
        List<String> out = new ArrayList<>();
        try {
            if (ctx == null || punct == null) return out;
            SharedPreferences sp = ctx.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
            if (!sp.getBoolean(K_ACTIVE, false)) return out;
            // 记住用户爱用的句末标点
            if (punct.equals("；") || punct.equals("。") || punct.equals("，")) {
                sp.edit().putString(K_PUNCT, punct).apply();
            }
            int style = sp.getInt(K_STYLE, 0);
            String sep = sp.getString(K_SEP, "、");
            int num = sp.getInt(K_NUM, 1);

            String next = formatNext(style, sep, num + 1);
            if (next == null || next.isEmpty()) return out;
            out.add(next);

            // 再往后两个，方便连续点选
            String n2 = formatNext(style, sep, num + 2);
            String n3 = formatNext(style, sep, num + 3);
            if (n2 != null && !out.contains(n2)) out.add(n2);
            if (n3 != null && !out.contains(n3)) out.add(n3);

            // 推进当前序号
            sp.edit().putInt(K_NUM, num + 1).apply();
        } catch (Throwable t) {
            android.util.Log.w(TAG, "onEndPunct 异常", t);
        }
        return out;
    }

    /** 是否处于列举状态（供"换行退出"判断） */
    public static boolean isActive(Context ctx) {
        try {
            if (ctx == null) return false;
            return ctx.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    .getBoolean(K_ACTIVE, false);
        } catch (Throwable ignored) { return false; }
    }

    /** 换行 / 结束输入 → 退出列举 */
    public static void deactivate(Context ctx) {
        try {
            if (ctx == null) return;
            ctx.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    .edit().putBoolean(K_ACTIVE, false).apply();
        } catch (Throwable ignored) {}
    }

    /** 格式化下一个序号 */
    private static String formatNext(int style, String sep, int num) {
        switch (style) {
            case 0:  return num + safeSep(sep, "、");
            case 1:  return "第" + numToCn(num) + safeSep(sep, "，");
            case 2:  return numToCn(num) + safeSep(sep, "、");
            case 3:  return numToLetter(num) + safeSep(sep, "、");
            default: return num + "、";
        }
    }

    private static String safeSep(String sep, String def) {
        return (sep == null || sep.isEmpty()) ? def : sep;
    }

    // ---------- 手写识别：不碰正则 ----------
    private static final class Seq {
        int style;      // 0=数字 1=第X 2=中文数字 3=字母
        String sep;     // 分隔符
        int num;        // 数值
    }

    /** 解析末尾是否是序号，手写逐字扫描 */
    private static Seq parseSeq(String s) {
        try {
            if (s == null || s.isEmpty() || s.length() > 24) return null;
            // 取末尾一段（去掉可能的括号包裹）
            String t = s;
            // (1) / （1）
            if (t.length() >= 3) {
                char first = t.charAt(t.length() - 3), last = t.charAt(t.length() - 1);
                if ((first == '(' && last == ')') || (first == '（' && last == '）')) {
                    String inner = t.substring(t.length() - 2, t.length() - 1);
                    if (isDigit(inner.charAt(0))) {
                        Seq q = new Seq();
                        q.style = 0; q.sep = ""; q.num = inner.charAt(0) - '0';
                        // 括号式下一个仍带括号，用特殊 sep 前缀标记
                        q.sep = ")" ;
                        return q;
                    }
                }
            }
            // "第X" 式：第 + 中文数字 + [可选量词] + 分隔符
            // 例：第一， / 第二步、 / 第三点： —— 量词（步/点/条/项/章/部分）要跳过
            int idx = t.lastIndexOf('第');
            if (idx >= 0 && idx + 1 < t.length()) {
                char nc = t.charAt(idx + 1);
                int v = cnToNum(nc);
                if (v > 0) {
                    int sepIdx = idx + 2;
                    // 跳过一个可选量词字（如"步/点/条/项"）
                    if (sepIdx < t.length() && isQuantifier(t.charAt(sepIdx))) sepIdx++;
                    String sep = trailingSep(t, sepIdx);
                    if (sep != null) {
                        Seq q = new Seq(); q.style = 1; q.sep = sep; q.num = v; return q;
                    }
                }
            }
            // 纯中文数字式：一、 二、
            if (t.length() >= 2) {
                char c0 = t.charAt(t.length() - 2);
                int v = cnToNum(c0);
                if (v > 0) {
                    String sep = String.valueOf(t.charAt(t.length() - 1));
                    if (isSep(sep)) {
                        Seq q = new Seq(); q.style = 2; q.sep = sep; q.num = v; return q;
                    }
                }
            }
            // 数字式：1、 12. 等（取末尾连续数字 + 其后分隔符）
            int end = t.length();
            if (end < 2) return null;
            char sepChar = t.charAt(end - 1);
            if (!isSepChar(sepChar)) return null;
            int d = end - 2;
            while (d >= 0 && isDigit(t.charAt(d))) d--;
            String digits = t.substring(d + 1, end - 1);
            if (digits.isEmpty() || digits.length() > 3) return null;
            Seq q = new Seq();
            q.style = 0; q.sep = String.valueOf(sepChar);
            try { q.num = Integer.parseInt(digits); } catch (Throwable e) { q.num = 1; }
            return q;
        } catch (Throwable ignored) { return null; }
    }

    /** 取 idx 之后是否紧跟一个分隔符 */
    private static String trailingSep(String s, int idx) {
        if (idx >= s.length()) return null;
        String sep = String.valueOf(s.charAt(idx));
        return isSep(sep) ? sep : null;
    }

    /** "第X"式里的可选量词字 */
    private static boolean isQuantifier(char c) {
        return c == '步' || c == '点' || c == '条' || c == '项' || c == '章'
                || c == '节' || c == '部' || c == '个' || c == '次' || c == '件';
    }

    private static boolean isSep(String s) {
        return s.length() == 1 && isSepChar(s.charAt(0));
    }

    private static boolean isSepChar(char c) {
        return c == '、' || c == '，' || c == ',' || c == '.' || c == '．'
                || c == '-' || c == '－' || c == ':' || c == '：';
    }

    private static boolean isDigit(char c) { return c >= '0' && c <= '9'; }

    private static int cnToNum(char c) {
        switch (c) {
            case '一': return 1;
            case '二': return 2;
            case '三': return 3;
            case '四': return 4;
            case '五': return 5;
            case '六': return 6;
            case '七': return 7;
            case '八': return 8;
            case '九': return 9;
            case '十': return 10;
            default: return -1;
        }
    }

    private static String numToCn(int n) {
        String[] cn = {"", "一", "二", "三", "四", "五", "六", "七", "八", "九", "十"};
        if (n >= 1 && n <= 10) return cn[n];
        if (n > 10 && n < 20) return "十" + cn[n - 10];
        if (n == 20) return "二十";
        if (n > 20 && n < 30) return "二十" + cn[n - 20];
        return String.valueOf(n);
    }

    private static String numToLetter(int n) {
        if (n >= 1 && n <= 26) return String.valueOf((char) ('A' + n - 1));
        return String.valueOf(n);
    }
}
