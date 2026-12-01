package com.casamila.ime;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * 九键 T9 解析器：数字串 → 拼音假设。
 *
 * 为什么要有这个类：
 * 老九键是「多点按」——按 6 两下才出 n，字母在按键那一刻就被定死了，词库完全没参与。
 * 现在改成 T9：一次点击 = 一个字母位，数字串交给词库消歧。
 * 6-4-4-2-6 既可能是 ni+hao，也可能是 mi+hao，由词库里有没有词来决定谁排前面。
 *
 * 纯 Java，不依赖 Android，可以直接用 JVM + 真实词库跑（见 tools/NineKeyTest.java）。
 * 数据结构全部由 PinyinEngine 在词库加载完成后注入，本类自己不读文件、不碰 Context。
 */
public final class NineKey {

    private NineKey() {}

    /** 数字键 → 字母，与键盘上的印字一致 */
    private static final String[] KEY_LETTERS =
            {"", "", "abc", "def", "ghi", "jkl", "mno", "pqrs", "tuv", "wxyz"};

    /** 字母 → 数字，用于把拼音反推成数字串 */
    private static final char[] DIGIT_OF = new char['z' + 1];

    static {
        for (int d = 2; d <= 9; d++) {
            String s = KEY_LETTERS[d];
            for (int i = 0; i < s.length(); i++) DIGIT_OF[s.charAt(i)] = (char) ('0' + d);
        }
    }

    private static volatile boolean ready = false;

    /** 按首个字母所在键分组的音节表，index 2..9 */
    private static List<String>[] byKey;

    private static Set<String> syllables = Collections.emptySet();
    private static Set<String> sylPrefix = new HashSet<>();
    private static TreeMap<String, String[]> words;          // 拼音 → 词
    private static Map<String, String> single = Collections.emptyMap();  // 音节 → 同音字串
    private static String[] abbr = new String[0];            // 简拼键，升序，二分查前缀

    /**
     * 字频：每个字出现在词库的多少个词里。
     * 这是九键消歧的主信号——「426」是 hao(好 841) 还是 gan(干 314)，
     * 靠这个才分得出来；同音字个数、音节表顺序都做不到。
     */
    private static Map<Character, Integer> charFreq = Collections.emptyMap();

    /** 词库里排在前面的读音（升序的键 + 对应的语料名次），只留前 2 万名次，够用了 */
    private static String[] rankKeys = new String[0];
    private static int[] rankVal = new int[0];

    /**
     * 由 PinyinEngine 在词库就绪后调用一次。只持有引用，不复制词表本体。
     *
     * @param freq  字频表，可为 null
     * @param order 内置词库里拼音首次出现的顺序，约等于词的常用度；可为 null
     */
    public static synchronized void init(Set<String> syls, TreeMap<String, String[]> w,
                                         Map<String, String> s, Set<String> abbrKeys,
                                         Map<Character, Integer> freq, List<String> order) {
        if (syls == null || syls.isEmpty() || w == null) return;
        words = w;
        single = (s == null) ? Collections.emptyMap() : s;
        charFreq = (freq == null) ? Collections.emptyMap() : freq;

        abbr = (abbrKeys == null) ? new String[0] : abbrKeys.toArray(new String[0]);
        Arrays.sort(abbr);

        // 语料名次：TreeMap 的键本身有序，直接拿来二分定位，再填名次数组。
        // 只算前 2 万名，再往后加的分也归零，多算无益（也省掉一半启动开销）。
        String[] keys = w.keySet().toArray(new String[0]);
        int[] rank = new int[keys.length];
        Arrays.fill(rank, Integer.MAX_VALUE);
        if (order != null && !order.isEmpty()) {
            int end = Math.min(order.size(), 20000);
            for (int i = 0; i < end; i++) {
                int idx = Arrays.binarySearch(keys, order.get(i));
                if (idx >= 0 && rank[idx] == Integer.MAX_VALUE) rank[idx] = i;
            }
        }
        rankKeys = keys;
        rankVal = rank;

        @SuppressWarnings("unchecked")
        List<String>[] arr = new List[10];
        for (int i = 2; i <= 9; i++) arr[i] = new ArrayList<>(48);

        Set<String> prefix = new HashSet<>(syls.size() * 4);
        Set<String> keep = new HashSet<>(syls.size() * 2);
        for (String syl : syls) {
            if (syl == null || syl.isEmpty()) continue;
            int d = digitOf(syl.charAt(0));
            if (d < 2) continue;
            arr[d].add(syl);
            keep.add(syl);
            for (int i = 1; i <= syl.length(); i++) prefix.add(syl.substring(0, i));
        }
        // 长音节优先：DFS 时先吃掉 fang 再考虑 fan+gan，减少无谓分支
        for (int i = 2; i <= 9; i++) {
            Collections.sort(arr[i], (a, b) -> b.length() - a.length());
        }
        byKey = arr;
        sylPrefix = prefix;
        syllables = keep;
        ready = true;
    }

    public static boolean isReady() {
        return ready;
    }

    /** 拼音 → 数字串；遇到非字母返回空串（调用方据此退回原样） */
    public static String digitsOf(String letters) {
        if (letters == null || letters.isEmpty()) return "";
        StringBuilder sb = new StringBuilder(letters.length());
        for (int i = 0; i < letters.length(); i++) {
            char c = Character.toLowerCase(letters.charAt(i));
            char d = (c < DIGIT_OF.length) ? DIGIT_OF[c] : 0;
            if (d == 0) return "";
            sb.append(d);
        }
        return sb.toString();
    }

    /**
     * 数字串 → 拼音假设，按可信度降序。
     * 只做「有哪些读法 + 谁更像词」，不查候选；候选仍由 PinyinEngine.candidates 出。
     */
    public static List<String> decode(String digits, int max) {
        List<String> out = new ArrayList<>();
        if (!ready || digits == null || digits.isEmpty() || digits.length() > 20) return out;
        for (int i = 0; i < digits.length(); i++) {
            char c = digits.charAt(i);
            if (c < '2' || c > '9') return out;
        }

        // 完整的读法与「还差几个字母」的半截读法分开收：只要有完整读法，半截的就不许掺进来，
        // 否则按 6-4 时 og/oh 这种残片会挤到候选里（哦 就冒出来了）。
        Map<String, Integer> full = new HashMap<>();
        Map<String, Integer> fullSegs = new HashMap<>();
        Map<String, Integer> part = new HashMap<>();
        Map<String, Integer> partSegs = new HashMap<>();
        int[] budget = {8000};
        dfs(digits, 0, new StringBuilder(), 0, 0,
                full, fullSegs, part, partSegs, budget, digits.length());

        Map<String, Integer> best = full.isEmpty() ? part : full;
        Map<String, Integer> segsOf = full.isEmpty() ? partSegs : fullSegs;

        List<String> all = new ArrayList<>(best.keySet());
        Collections.sort(all, (a, b) -> {
            int sa = best.get(a), sb = best.get(b);
            if (sa != sb) return sb - sa;
            int ga = segsOf.get(a), gb = segsOf.get(b);
            if (ga != gb) return ga - gb;
            return a.length() - b.length();
        });
        for (int i = 0; i < all.size() && i < max; i++) out.add(all.get(i));
        return out;
    }

    private static void dfs(String digits, int pos, StringBuilder path, int segs, int fsum,
                            Map<String, Integer> full, Map<String, Integer> fullSegs,
                            Map<String, Integer> part, Map<String, Integer> partSegs,
                            int[] budget, int digitLen) {
        if (budget[0]-- <= 0) return;
        if (pos == digits.length()) {
            String py = path.toString();
            put(full, fullSegs, py, score(py, segs, fsum, digitLen), segs);
            return;
        }

        List<String> cand = byKey[digits.charAt(pos) - '0'];
        if (cand == null) return;

        String tail = digits.substring(pos);
        for (String syl : cand) {
            String ds = digitsOf(syl);
            if (ds.isEmpty()) continue;
            int end = pos + ds.length();
            int segFreq = cappedRepFreq(syl);

            if (end > digits.length()) {
                // 半截拼音：只补「已经按下的那几个字母」，绝不补整个音节。
                // 按 5-4-4 时补成 li+h，候选才不会冒出「理会」这种多出来的读音；
                // 拼音行显示 lih 也诚实——用户自己知道还没打完。
                if (pos > 0 && ds.startsWith(tail)) {
                    String py = path.toString() + syl.substring(0, Math.min(tail.length(), syl.length()));
                    put(part, partSegs, py,
                            score(py, segs + 1, fsum + segFreq, digitLen) - 320, segs + 1);
                }
                continue;
            }

            if (!digits.startsWith(ds, pos)) continue;

            path.append(syl);
            if (end == digits.length() || hasPrefix(path.toString())) {
                dfs(digits, end, path, segs + 1, fsum + segFreq,
                        full, fullSegs, part, partSegs, budget, digitLen);
            }
            path.setLength(path.length() - syl.length());
        }
    }

    /** 同一个读音可能由多种切分得到（xian / xi+an），取分高的那次 */
    private static void put(Map<String, Integer> best, Map<String, Integer> segsOf,
                            String py, int sc, int segs) {
        Integer old = best.get(py);
        if (old == null || sc > old) {
            best.put(py, sc);
            segsOf.put(py, segs);
        }
    }

    /** 这一节最常用字的字频：同音字串的第一个字就是词库给的「首选字」 */
    private static int repFreq(String syl) {
        String ch = single.get(syl);
        if (ch == null || ch.isEmpty()) return 0;
        Integer f = charFreq.get(ch.charAt(0));
        return f == null ? 0 : f;
    }

    /** 单节字频封顶 900：不封顶的话「一」(2722) 一个音节就能压死整串。 */
    private static int cappedRepFreq(String syl) {
        return Math.min(900, repFreq(syl));
    }

    /**
     * 这套读法像不像人话：
     * ① 整词命中 → 这是真词；② 各音节「首选字」的字频之和 → 越常用越靠前；
     * ③ 音节数惩罚 → 9426 的「小」要压过「一按」，短数字串更可能只是一个音节；
     * ④ 简拼单独加分。
     */
    private static int score(String py, int segs, int fsum, int digitLen) {
        int s = 0;
        // 词库里真有这套拼音的词，比「单字凑起来像话」可靠得多：
        // 943943 是 谢谢(xiexie，词库有) 还是 这这(字频更高但不成词)，全靠这一条。
        if (words.get(py) != null) s += 600;
        if (segs > 1) s += 40;
        // 4 位以内几乎都是单音节，多切一节代价就该大；长串本来就是词，罚轻一点。
        s -= (segs - 1) * (digitLen <= 4 ? 900 : 500);
        // 不用封顶：一封顶，「你好」(好 846) 和「你高」(高 797) 就并列了，
        // 排序退回随机。除以 2 只是把量级压回和词命中同档。
        s += fsum / 2;
        // 多字词再按语料名次加分：单音节靠字频就够了，
        // 多字词得靠「这词在不在常用词里」——喜欢(xihuan 501) 才能压过 一环(yihuan 17029)。
        if (segs > 1) s += rankBonus(py);
        if (isAbbr(py)) s += 150;
        return s;
    }

    /** 语料名次 → 0~900 的加分；没进前 2 万名或者查不到，一律 0 */
    private static int rankBonus(String py) {
        if (rankKeys.length == 0) return 0;
        int idx = Arrays.binarySearch(rankKeys, py);
        if (idx < 0) return 0;
        int r = rankVal[idx];
        if (r >= 20000) return 0;
        return 900 - r * 900 / 20000;
    }

    /** 这个字母串还能不能接出东西：音节前缀、词拼音前缀、简拼前缀，任一命中即可继续 */
    private static boolean hasPrefix(String py) {
        if (py == null || py.isEmpty()) return false;
        if (sylPrefix.contains(py)) return true;
        if (words != null) {
            String k = words.ceilingKey(py);
            if (k != null && k.startsWith(py)) return true;
        }
        if (abbr.length > 0) {
            int i = lowerBound(abbr, py);
            return i < abbr.length && abbr[i].startsWith(py);
        }
        return false;
    }

    private static boolean isAbbr(String py) {
        if (abbr.length == 0) return false;
        int i = lowerBound(abbr, py);
        return i < abbr.length && abbr[i].equals(py);
    }

    private static int lowerBound(String[] arr, String key) {
        int lo = 0, hi = arr.length;
        while (lo < hi) {
            int mid = (lo + hi) >>> 1;
            if (arr[mid].compareTo(key) < 0) lo = mid + 1;
            else hi = mid;
        }
        return lo;
    }

    /**
     * 显示用拼音：ni'hao / fang'an。
     * 只影响拼音行怎么分组，不参与候选计算；切不准也只是一撇的位置，不影响上屏。
     */
    public static String pretty(String py) {
        if (!ready || py == null || py.length() < 2) return py == null ? "" : py;
        StringBuilder out = new StringBuilder(py.length() + 4);
        int i = 0;
        while (i < py.length()) {
            int len = 0;
            for (int L = Math.min(6, py.length() - i); L >= 1; L--) {
                String sub = py.substring(i, i + L);
                if (syllables.contains(sub)) { len = L; break; }
            }
            if (len == 0) {
                out.append(py.charAt(i));
                i++;
                continue;
            }
            if (out.length() > 0) out.append('\'');
            out.append(py, i, i + len);
            i += len;
        }
        return out.toString();
    }

    /** 兜底：解析不出任何读法时，每个数字取该键第一个字母（6→m、4→g、2→a），至少能出候选 */
    public static String greedy(String digits) {
        if (digits == null || digits.isEmpty()) return "";
        StringBuilder sb = new StringBuilder(digits.length());
        for (int i = 0; i < digits.length(); i++) {
            int d = digits.charAt(i) - '0';
            if (d < 2 || d > 9) continue;
            sb.append(KEY_LETTERS[d].charAt(0));
        }
        return sb.toString();
    }

    private static int digitOf(char c) {
        char d = (c < DIGIT_OF.length) ? DIGIT_OF[Character.toLowerCase(c)] : 0;
        return d == 0 ? -1 : (d - '0');
    }
}
