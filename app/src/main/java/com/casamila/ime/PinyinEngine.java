package com.casamila.ime;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Log;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * 「米拉之家」纯 Java 拼音引擎（M2.3）。
 *
 * 词典来源（三层，全部纯文本）：
 *   1) 内置基表 assets/pinyin/{single,word,abbr,assoc,syll}.txt
 *   2) 内置扩展包 assets/pinyin/dict/*.txt      —— 打包新词库时直接丢进来
 *   3) 用户导入 files/dicts/*.txt               —— App 内「导入词库」写入
 *
 * 支持的文本格式（自动识别，无需改代码）：
 *   a. liaotian<TAB>聊天|聊天室               （引擎原生：拼音在前）
 *   b. 聊天<TAB>liao tian                     （rime 词典：词在前，拼音空格分隔）
 *   c. 聊天 liao tian 1000                    （空格分隔，词频可选）
 *   d. 聊天                                   （只有词，用单字表自动注音）
 *   e. # 开头为注释，空行忽略
 *
 * 检索能力（M2.3 新增 ⑥ ⑦）：
 *   ① 全拼精确    liaotian  → 聊天
 *   ② 首字母简拼  lt        → 聊天 / 论坛 / 流通
 *   ③ 前缀补全    liaot     → 聊天
 *   ④ 多音节首字  nihao     → 你好
 *   ⑤ 尾音节单字  ni        → 你 / 尼 / 泥
 *   ⑥ 模糊容错    pyin      → 拼音（漏打字母、跨音节错位）
 *                zang      → 张（zh/z 不分）
 *                nimen     → 你们（n/l 不分时也能反向命中）
 *   ⑦ 用户记忆    常用词自动前移（lx：联系 ⇄ 联想，按你实际选择重排）
 */
public final class PinyinEngine {

    private static final String TAG = "MeiyanDict";
    private static final String SP_NAME = "casamila_memory";
    private static final String SP_HITS = "hits";
    private static final String SP_FUZZY = "fuzzy";
    private static final String SP_TRANS = "trans";       // 上下文搭配：前词 -> 后词
    private static final String SP_LASTUSE = "lastuse";    // 词 -> 最后使用毫秒（时间衰减用）
    private static final String SP_TRANS2 = "trans2";      // 二阶搭配：前两词 -> 后词
    private static final String SP_AI_SUG = "ai_sug";     // AI 共给出多少次建议
    private static final String SP_AI_ACC = "ai_acc";     // 其中被采纳多少次
    /** 自造词文件：用户采纳的新词写在这里，格式「拼音<TAB>词」 */
    static final String AUTO_DICT = "auto.txt";

    public static volatile boolean loaded = false;
    public static volatile String loadError = "";
    public static volatile int builtinWords = 0;
    public static volatile int userWords = 0;
    public static volatile long loadCostMs = 0;
    /** 是否用了编译进代码的兜底字典（assets 读取失败时） */
    public static volatile boolean builtinFallback = false;
    /** 加载后自检结果：用「ni」跑一遍候选，空表示没跑或失败 */
    public static volatile String selfTest = "";
    /** 应用上下文（写自造词文件用） */
    private static Context appCtx;

    /** 全部中文词的快速查询集合（导入文本时判断"是不是新词"用，O(1)） */
    private static final Set<String> ALL_WORDS = new HashSet<>();

    /** 字频：每个汉字出现在词库的多少个词里。九键 T9 用它判断同音读法哪个更像常用字 */
    private static final Map<Character, Integer> CHAR_FREQ = new HashMap<>();

    /** 内置词库里拼音首次出现的顺序（≈词的常用度）。只给九键排多字读法用，加载完即释放 */
    private static List<String> PY_ORDER = new ArrayList<>();

    /** 音节 -> 候选字串（按常用度） */
    private static final Map<String, String> SINGLE = new LinkedHashMap<>();
    /** 全拼连写 -> 词组（按词频降序，TreeMap 支持前缀查询） */
    private static final TreeMap<String, String[]> WORDS = new TreeMap<>();
    /** 首字母串 -> 词组 */
    private static final Map<String, String[]> ABBR = new HashMap<>();
    /** 首字 -> 后续常用词 */
    private static final Map<Character, String[]> ASSOC = new HashMap<>();
    /** 合法音节 */
    private static final Set<String> SYLLABLES = new HashSet<>();
    /** 合法音节的所有前缀（滑行解码剪枝用，仅几千条，内存可忽略） */
    private static final Set<String> SYL_PREFIX = new HashSet<>();
    /** 单字 -> 最常用读音（给无拼音的词库自动注音） */
    private static final Map<Character, String> CHAR_PY = new HashMap<>();

    // ---------- 模糊容错索引 ----------
    /** 全部词条，按加载顺序（即词频降序） */
    private static final List<PyGroup> GROUPS = new ArrayList<>();
    /** 归一化首字母 -> 该字母开头的词条（顺序同 GROUPS） */
    private static final Map<Character, List<PyGroup>> BY_HEAD = new HashMap<>();
    /** 音节 -> 模糊变体（缓存） */
    private static final Map<String, String[]> VARIANT_CACHE = new HashMap<>();

    /** 一个"拼音串 -> 词"的条目，只存模糊匹配需要的两个字段 */
    private static final class PyGroup {
        final String py;        // 全拼连写
        final byte[] lens;      // 每音节长度，null 表示音节过多不参与模糊匹配

        PyGroup(String py, byte[] lens) {
            this.py = py;
            this.lens = lens;
        }
    }

    // ---------- 用户记忆 ----------
    /** 词 -> 上屏次数 */
    private static final Map<String, Integer> USER_HITS = new LinkedHashMap<>();
    /** 词 -> 最后上屏时间(ms)：用于个人词频时间衰减，越久没用权重越低 */
    private static final Map<String, Long> LAST_USE = new LinkedHashMap<>();
    private static SharedPreferences sp;
    private static int pendingWrites = 0;
    private static volatile boolean fuzzyEnabled = true;

    // ---------- 上下文搭配（AI 教出来的本地经验） ----------
    /**
     * 前词 -> (后词 -> 权重)。
     * AI 每次给建议、用户做出选择后，这里就会长出一条记录；
     * 攒够之后即使关掉 AI，也能按"你平时这个词后面接什么"来预测。
     */
    private static final Map<String, Map<String, Integer>> TRANS = new LinkedHashMap<>();
    /** 二阶搭配：前两个词拼成的键 -> (后词 -> 权重)。P1：看前文两个词猜下一个 */
    private static final Map<String, Map<String, Integer>> TRANS2 = new LinkedHashMap<>();
    /** 当前待判定的 AI 建议：它属于哪个前词、猜的是什么词 */
    private static String pendPrev = null;
    private static String pendWord = null;
    /** AI 累计建议次数 / 被采纳次数（用于算命中率、提示何时可以关 AI） */
    private static int aiSuggested = 0;
    private static int aiAccepted = 0;
    private static int transWrites = 0;

    private PinyinEngine() {}

    // =========================================================
    // 初始化 / 加载
    // =========================================================
    /** 在 Application 或输入法 onCreate 里调用一次，用于恢复用户记忆与开关 */
    public static synchronized void init(Context ctx) {
        if (ctx == null) return;
        try {
            appCtx = ctx.getApplicationContext();
            if (sp == null) {
                sp = ctx.getApplicationContext()
                    .getSharedPreferences(SP_NAME, Context.MODE_PRIVATE);
                loadMemory();
                loadTrans();
            }
        } catch (Throwable t) {
            log("记忆初始化失败: " + t);
        }
    }

    public static synchronized void load(Context ctx) {
        if (loaded) return;
        init(ctx);
        long t0 = System.currentTimeMillis();
        StringBuilder err = new StringBuilder();
        // 每个数据文件单独兜住。
        // 以前是一个 try 包住全部：word.txt 一旦读失败（坏包 / 内存不足 / 被裁剪），
        // 整个 load 直接失败，连单字都打不出来，表现就是「中文完全不能用」。
        try { ingestSingle(readAssetLines(ctx, "pinyin/single.txt")); }
        catch (Throwable t) { err.append("single(").append(t.getClass().getSimpleName()).append(") "); }

        try { ingestSyllables(readAssetLines(ctx, "pinyin/syll.txt")); }
        catch (Throwable t) { err.append("syll(").append(t.getClass().getSimpleName()).append(") "); }

        try { ingestPoly(readAssetLines(ctx, "pinyin/poly.txt")); }
        catch (Throwable t) { err.append("poly(").append(t.getClass().getSimpleName()).append(") "); }

        try { builtinWords = ingestWordLines(ctx.getAssets().open("pinyin/word.txt"), false); }
        catch (Throwable t) { err.append("word(").append(t.getClass().getSimpleName()).append(") "); }

        try { ingestAbbr(readAssetLines(ctx, "pinyin/abbr.txt")); }
        catch (Throwable t) { err.append("abbr(").append(t.getClass().getSimpleName()).append(") "); }

        try { ingestAssoc(readAssetLines(ctx, "pinyin/assoc.txt")); }
        catch (Throwable t) { err.append("assoc(").append(t.getClass().getSimpleName()).append(") "); }

        // ---- 2. 内置扩展包 assets/pinyin/dict/*.txt ----
        try {
            String[] packs = ctx.getAssets().list("pinyin/dict");
            if (packs != null) {
                for (String name : packs) {
                    if (!name.toLowerCase(Locale.ROOT).endsWith(".txt")) continue;
                    try {
                        builtinWords += ingestWordLines(
                            ctx.getAssets().open("pinyin/dict/" + name), false);
                    } catch (Throwable t) {
                        err.append(name).append("(").append(t.getClass().getSimpleName()).append(") ");
                    }
                }
            }
        } catch (Throwable t) { err.append("dict(").append(t.getClass().getSimpleName()).append(") "); }

        // ---- 3. 用户导入 files/dicts/*.txt ----
        try {
            File dir = new File(ctx.getFilesDir(), "dicts");
            File[] files = dir.listFiles();
            if (files != null) {
                for (File f : files) {
                    if (isTxt(f)) userWords += ingestWordLines(new FileInputStream(f), true);
                }
            }
        } catch (Throwable ignored) {}

        // ---- 4. 兜底：编译进 dex 的极简字典 ----
        // assets 读不出来时（打包被裁剪、低内存、IO 异常），退回内置音节表 + 单字表，
        // 保证「拼音切分 + 单字上屏」这两项最基本的能力永远在。
        if (SINGLE.isEmpty() || SYLLABLES.isEmpty()) {
            try {
                ingestSyllables(linesOf(BuiltinDict.SYLLABLES));
                ingestSingle(linesOf(BuiltinDict.SINGLE));
                builtinFallback = true;
                // 内置字典不经过 ingestWordLines，词数要自己算，状态行才不会显示「0 词」
                int n = 0;
                for (String[] ws : WORDS.values()) n += (ws == null ? 0 : ws.length);
                if (n > builtinWords) builtinWords = n;
            } catch (Throwable t) {
                err.append("builtin(").append(t.getClass().getSimpleName()).append(") ");
            }
        }

        loadError = err.toString().trim();
        // 只要音节表 / 词表 / 单字表有一个成功加载，就认为可用：
        // 能打单字也比「整个中文都用不了」强，缺的部分写进 loadError 供自检查看。
        if (!SINGLE.isEmpty() || !WORDS.isEmpty() || !SYLLABLES.isEmpty()) {
            finishLoad(t0);
            if (!loadError.isEmpty()) log("词典部分文件加载失败: " + loadError);
        } else {
            if (loadError.isEmpty()) loadError = "词库文件为空或缺失";
            log("词典加载失败: " + loadError + " / assets=" + assetsOf(ctx, "pinyin"));
        }
    }

    private static String assetsOf(Context ctx, String dir) {
        try {
            String[] a = ctx.getAssets().list(dir);
            return a == null ? "null" : String.join(",", a);
        } catch (Throwable t) { return "?"; }
    }

    /**
     * 离线测试 / 调试用：直接从目录加载，不依赖 Android Context。
     * 目录里应有 single.txt / syll.txt / word.txt / abbr.txt / assoc.txt。
     */
    public static synchronized void loadFromDir(File dir) {
        if (loaded) return;
        long t0 = System.currentTimeMillis();
        try {
            ingestSingle(readLines(new FileInputStream(new File(dir, "single.txt"))));
            ingestSyllables(readLines(new FileInputStream(new File(dir, "syll.txt"))));
            try {
                ingestPoly(readLines(new FileInputStream(new File(dir, "poly.txt"))));
            } catch (Throwable ignored) {}
            builtinWords = ingestWordLines(new FileInputStream(new File(dir, "word.txt")), false);
            ingestAbbr(readLines(new FileInputStream(new File(dir, "abbr.txt"))));
            ingestAssoc(readLines(new FileInputStream(new File(dir, "assoc.txt"))));
            finishLoad(t0);
        } catch (Throwable t) {
            loadError = t.getClass().getSimpleName() + ": " + t.getMessage();
        }
    }

    private static void finishLoad(long t0) {
        // 构建音节前缀索引：滑行解码要频繁判断"这个字母串还可能是不是拼音"
        try {
            SYL_PREFIX.clear();
            for (String syl : SYLLABLES) {
                for (int i = 1; i <= syl.length(); i++) SYL_PREFIX.add(syl.substring(0, i));
            }
        } catch (Throwable ignored) {}
        // 九键 T9：把音节表 / 词表 / 简拼键 / 字频交给解析器，之后数字串才能反查读音。
        // 只传引用不复制，失败也不影响候选主链路（九键会退回按数字兜底）。
        try {
            NineKey.init(SYLLABLES, WORDS, SINGLE, ABBR.keySet(), CHAR_FREQ, PY_ORDER);
        } catch (Throwable ignored) {}
        PY_ORDER = null;   // 已折算成两列定长数组，这份 99k 的顺序表不必再留
        loadCostMs = System.currentTimeMillis() - t0;
        loaded = true;
        // 自检：真的跑一遍候选，而不是「相信」加载成功。
        // 结果会显示在键盘空闲行上，装没装上、引擎通不通一眼就能看出来。
        selfTest = runSelfTest();
        log("词典就绪：内置 " + builtinWords + " 词 / 导入 " + userWords
            + " 词 / 简拼 " + ABBR.size() + " 组 / 记忆 " + USER_HITS.size()
            + " 词 / 耗时 " + loadCostMs + "ms / 自检 " + selfTest
            + (builtinFallback ? " / 使用内置兜底字典" : ""));
    }

    /** 加载后自检：用「ni」跑一遍候选，返回前三个，空串表示不可用 */
    private static String runSelfTest() {
        try {
            List<String> c = candidates("ni");
            if (c == null || c.isEmpty()) return "无候选";
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < c.size() && i < 3; i++) sb.append(c.get(i));
            return sb.toString();
        } catch (Throwable t) {
            return "异常:" + t.getClass().getSimpleName();
        }
    }

    /** 把「多行字符串」切成行列表（内置字典用） */
    private static List<String> linesOf(String block) {
        List<String> out = new ArrayList<>();
        if (block == null || block.isEmpty()) return out;
        int start = 0;
        while (start < block.length()) {
            int nl = block.indexOf('\n', start);
            String line = (nl < 0) ? block.substring(start) : block.substring(start, nl);
            start = (nl < 0) ? block.length() : nl + 1;
            if (!line.isEmpty() && line.charAt(0) != '#') out.add(line);
        }
        return out;
    }

    /** 重新加载用户词库（导入后调用，不重建整个进程） */
    public static synchronized void reloadUserDicts(Context ctx) {
        try {
            File dir = new File(ctx.getFilesDir(), "dicts");
            File[] files = dir.listFiles();
            if (files == null) return;
            int before = userWords;
            for (File f : files) {
                if (isTxt(f)) userWords += ingestWordLines(new FileInputStream(f), true);
            }
            log("用户词库重载：+" + (userWords - before));
        } catch (Throwable t) {
            log("重载失败: " + t);
        }
    }

    private static boolean isTxt(File f) {
        return f.isFile() && f.getName().toLowerCase(Locale.ROOT).endsWith(".txt");
    }

    private static void ingestSingle(List<String> lines) {
        for (String line : lines) {
            int t = line.indexOf('\t');
            if (t <= 0) continue;
            String syl = line.substring(0, t).trim();
            String chars = line.substring(t + 1).trim();
            if (syl.isEmpty() || chars.isEmpty()) continue;
            SINGLE.put(syl, chars);
            SYLLABLES.add(syl);
            for (int i = 0; i < chars.length(); i++) {
                char c = chars.charAt(i);
                if (!CHAR_PY.containsKey(c)) CHAR_PY.put(c, syl);
                // 单字也进词表与模糊索引，否则「zong」「zang」这类输入出不了「中」「张」
                addWord(syl, String.valueOf(c), false);
            }
        }
    }

    private static void ingestSyllables(List<String> lines) {
        for (String line : lines) {
            String s = line.trim();
            if (!s.isEmpty()) SYLLABLES.add(s);
        }
    }

    /** 多音字补充：把非主读音的字插到该音节候选的第 4 位（这些字通常很常用） */
    private static void ingestPoly(List<String> lines) {
        for (String line : lines) {
            int t = line.indexOf('\t');
            if (t <= 0) continue;
            String syl = line.substring(0, t).trim();
            String chars = line.substring(t + 1).trim();
            if (syl.isEmpty() || chars.isEmpty() || !SYLLABLES.contains(syl)) continue;
            for (int i = 0; i < chars.length(); i++) addPolyWord(syl, chars.charAt(i));
        }
    }

    private static void addPolyWord(String syl, char ch) {
        String w = String.valueOf(ch);
        String[] old = WORDS.get(syl);
        if (old == null) {
            WORDS.put(syl, new String[]{w});
            indexGroup(syl);
            return;
        }
        for (String x : old) if (x.equals(w)) return;
        int pos = Math.min(3, old.length);
        String[] merged = new String[old.length + 1];
        System.arraycopy(old, 0, merged, 0, pos);
        merged[pos] = w;
        System.arraycopy(old, pos, merged, pos + 1, old.length - pos);
        WORDS.put(syl, merged);
    }

    private static void ingestAbbr(List<String> lines) {
        for (String line : lines) {
            int t = line.indexOf('\t');
            if (t <= 0) continue;
            ABBR.put(line.substring(0, t).trim(), line.substring(t + 1).split("\\|"));
        }
    }

    private static void ingestAssoc(List<String> lines) {
        for (String line : lines) {
            int t = line.indexOf('\t');
            if (t <= 0) continue;
            ASSOC.put(line.charAt(0), line.substring(t + 1).split("\\|"));
        }
    }

    private static List<String> readAssetLines(Context ctx, String path) throws Exception {
        return readLines(ctx.getAssets().open(path));
    }

    private static List<String> readLines(InputStream is) throws Exception {
        List<String> out = new ArrayList<>();
        BufferedReader br = new BufferedReader(new InputStreamReader(is, "UTF-8"), 8192);
        try {
            String line;
            while ((line = br.readLine()) != null) {
                if (line.isEmpty() || line.charAt(0) == '#') continue;
                out.add(line);
            }
        } finally {
            try { br.close(); } catch (Throwable ignored) {}
            try { is.close(); } catch (Throwable ignored) {}
        }
        return out;
    }

    // =========================================================
    // 词典文件解析（多格式自适应）
    // =========================================================
    private static int ingestWordLines(InputStream is, boolean userTier) {
        int n = 0;
        try {
            for (String raw : readLines(is)) {
                try {
                    if (parseWordLine(raw, userTier)) n++;
                } catch (Throwable ignored) {}
            }
        } catch (Throwable t) {
            log("词库文件解析失败: " + t);
        }
        return n;
    }

    /** @return 是否成功加入一条词（同包可见，便于离线单测） */
    static boolean parseWordLine(String raw, boolean userTier) {
        String line = raw.trim();
        if (line.isEmpty() || line.charAt(0) == '#') return false;

        // 原生格式：拼音<TAB>词|词|词（单词条没有 | 也必须收）
        int tab = line.indexOf('\t');
        if (tab > 0) {
            String first = line.substring(0, tab).trim();
            String rest = line.substring(tab + 1).trim();
            // 用户词库额外允许英文/中英混排词（Kallen、ChatGPT 这类自造词）
            if (isPinyinToken(first) && (containsChinese(rest)
                    || (userTier && isAsciiWord(rest)))) {
                String py = joinPinyin(first);
                int added = 0;
                for (String w : rest.split("\\|")) {
                    if (addWord(py, w.trim(), userTier)) added++;
                }
                return added > 0;
            }
            // 词在前：词<TAB>liao tian[<TAB>词频]
            String[] cols = line.split("\\t");
            if (cols.length >= 2 && !isAscii(cols[0]) && isPinyinToken(cols[1])) {
                return addWord(joinPinyin(cols[1]), cols[0].trim(), userTier);
            }
            return false;
        }

        // 空格分隔：词 拼音 [词频]  /  拼音 词 [词频]
        String[] parts = line.split("\\s+");
        if (parts.length == 1) {
            return addAutoPinyin(parts[0], userTier);
        }
        if (isPinyinToken(parts[0]) && !isAscii(parts[1])) {
            return addWord(joinPinyin(parts[0]), parts[1], userTier);
        }
        if (!isAscii(parts[0])) {
            StringBuilder py = new StringBuilder();
            for (int i = 1; i < parts.length; i++) {
                if (!isPinyinToken(parts[i])) break;
                py.append(parts[i]);
            }
            if (py.length() > 0) return addWord(py.toString(), parts[0], userTier);
            return addAutoPinyin(parts[0], userTier);
        }
        return false;
    }

    private static boolean isAscii(String s) {
        for (int i = 0; i < s.length(); i++) if (s.charAt(i) > 127) return false;
        return true;
    }

    /** 英文/数字组成的外部词（Kallen、ChatGPT、5G），2~24 字符 */
    private static boolean isAsciiWord(String s) {
        if (s == null) return false;
        int n = s.length();
        if (n < 2 || n > 24) return false;
        for (int i = 0; i < n; i++) {
            char c = s.charAt(i);
            boolean ok = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')
                      || (c >= '0' && c <= '9') || c == '_' || c == '-';
            if (!ok) return false;
        }
        return true;
    }

    private static boolean containsChinese(String s) {
        if (s == null) return false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c >= 0x4E00 && c <= 0x9FFF) return true;
        }
        return false;
    }

    private static boolean isPinyinToken(String s) {
        if (s == null || s.isEmpty()) return false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == ' ' || c == '\'') continue;
            if (c < 'a' || c > 'z') return false;
        }
        return true;
    }

    /** 把 "liao tian" / "liao'tian" 统一成 "liaotian" */
    private static String joinPinyin(String s) {
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == ' ' || c == '\'') continue;
            sb.append(Character.toLowerCase(c));
        }
        return sb.toString();
    }

    /** 无拼音词条：用单字常用读音拼接（多音字可能不准，可显式给拼音覆盖） */
    private static boolean addAutoPinyin(String word, boolean userTier) {
        if (word.isEmpty() || word.length() > 8) return false;
        StringBuilder py = new StringBuilder();
        for (int i = 0; i < word.length(); i++) {
            String s = CHAR_PY.get(word.charAt(i));
            if (s == null) return false;
            py.append(s);
        }
        return addWord(py.toString(), word, userTier);
    }

    /** 入库：词组表 + 简拼表 + 首字联想表 + 模糊索引 */
    static boolean addWord(String pinyinJoined, String word, boolean userTier) {
        if (pinyinJoined == null || pinyinJoined.isEmpty()) return false;
        if (word == null) return false;
        word = word.trim();
        if (word.isEmpty()) return false;
        // 中文词组最多 8 字；英文/中英混排的自造词（人名、术语）放宽到 24
        int maxLen = isAscii(word) ? 24 : 8;
        if (word.length() > maxLen) return false;

        // 词组表
        String[] old = WORDS.get(pinyinJoined);
        if (old == null) {
            WORDS.put(pinyinJoined, new String[]{word});
            indexGroup(pinyinJoined);
            // 记首次出现顺序：词库文件是按常用度整理的（nihao 第 53 行、nigao 第 72280 行），
            // 九键靠它把「喜欢(501)」排在「一环(17029)」前面。
            if (!userTier && PY_ORDER != null) PY_ORDER.add(pinyinJoined);
        } else {
            for (String w : old) if (w.equals(word)) return false;  // 已存在，保持原优先级
            String[] merged = new String[old.length + 1];
            if (userTier) {         // 用户导入的词优先
                merged[0] = word;
                System.arraycopy(old, 0, merged, 1, old.length);
            } else {
                System.arraycopy(old, 0, merged, 0, old.length);
                merged[old.length] = word;
            }
            WORDS.put(pinyinJoined, merged);
        }

        // 字频：这个词里的每个字各记一次（同词内不重复计，免得长词把字频拉偏）。
        // 九键 T9 用「首选字字频之和」判断同音读法：好(841) 压过 干(314)，
        // 所以 426 出「好」不出「干」，64426 出「你好」不出「你搞」。
        if (!isAscii(word)) {
            char prev = 0;
            for (int i = 0; i < word.length(); i++) {
                char ch = word.charAt(i);
                if (ch < 0x4E00 || ch > 0x9FFF || ch == prev) continue;
                Integer v = CHAR_FREQ.get(ch);
                CHAR_FREQ.put(ch, v == null ? 1 : v + 1);
                prev = ch;
            }
        }

        // 简拼表（2~6 字的中文词才进，避免噪音；英文词不参与简拼）
        if (!isAscii(word) && word.length() >= 2 && word.length() <= 6) {
            String abbr = abbrOf(pinyinJoined, word.length());
            if (abbr != null) {
                String[] a = ABBR.get(abbr);
                if (a == null) {
                    ABBR.put(abbr, new String[]{word});
                } else if (a.length < 24) {
                    boolean dup = false;
                    for (String x : a) if (x.equals(word)) { dup = true; break; }
                    if (!dup) {
                        String[] merged = new String[a.length + 1];
                        if (userTier) {
                            merged[0] = word;
                            System.arraycopy(a, 0, merged, 1, a.length);
                        } else {
                            System.arraycopy(a, 0, merged, 0, a.length);
                            merged[a.length] = word;
                        }
                        ABBR.put(abbr, merged);
                    }
                }
            }
        }

        // 首字联想表（英文词不参与，避免中文联想里混进英文）
        if (!isAscii(word) && word.length() >= 2) {
            char head = word.charAt(0);
            String[] a = ASSOC.get(head);
            if (a == null) {
                ASSOC.put(head, new String[]{word});
            } else if (a.length < 16) {
                boolean dup = false;
                for (String x : a) if (x.equals(word)) { dup = true; break; }
                if (!dup) {
                    String[] merged = new String[a.length + 1];
                    System.arraycopy(a, 0, merged, 0, a.length);
                    merged[a.length] = word;
                    ASSOC.put(head, merged);
                }
            }
        }
        if (containsChinese(word)) ALL_WORDS.add(word);
        return true;
    }

    /** 由全拼串取每音节首字母；音节切分数须与词长一致 */
    private static String abbrOf(String pinyinJoined, int wordLen) {
        List<String> segs = split(pinyinJoined);
        if (segs.size() != wordLen) return null;
        StringBuilder sb = new StringBuilder(segs.size());
        for (String s : segs) {
            if (s.isEmpty()) return null;
            sb.append(s.charAt(0));
        }
        return sb.toString();
    }

    // =========================================================
    // 模糊索引
    // =========================================================
    private static void indexGroup(String py) {
        if (py.length() > 24) return;
        byte[] lens = segLens(py);
        if (lens == null || lens.length > 8) return;
        PyGroup g = new PyGroup(py, lens);
        GROUPS.add(g);
        char head = normHead(py.charAt(0));
        List<PyGroup> bucket = BY_HEAD.get(head);
        if (bucket == null) {
            bucket = new ArrayList<>();
            BY_HEAD.put(head, bucket);
        }
        bucket.add(g);
    }

    /** 首字母归并：n/l、f/h、r/l 同桶，便于互相命中 */
    private static char normHead(char c) {
        if (c == 'n' || c == 'r') return 'l';
        if (c == 'f') return 'h';
        return c;
    }

    /** 把全拼切成音节长度数组；音节数超过 8 返回 null */
    private static byte[] segLens(String py) {
        byte[] buf = new byte[8];
        int n = 0, i = 0;
        while (i < py.length()) {
            int maxLen = Math.min(6, py.length() - i);
            int hit = 0;
            for (int len = maxLen; len >= 1; len--) {
                if (SYLLABLES.contains(py.substring(i, i + len))) { hit = len; break; }
            }
            if (hit == 0) hit = 1;
            if (n >= 8) return null;
            buf[n++] = (byte) hit;
            i += hit;
        }
        return Arrays.copyOf(buf, n);
    }

    /** 生成音节的模糊变体（声母、韵母各替换一次，不做组合爆炸） */
    private static String[] variantsOf(String syl) {
        String[] cached = VARIANT_CACHE.get(syl);
        if (cached != null) return cached;

        LinkedHashSet<String> set = new LinkedHashSet<>();
        set.add(syl);

        String[][] iniPairs = {
            {"zh", "z"}, {"ch", "c"}, {"sh", "s"},
            {"n", "l"}, {"l", "n"}, {"f", "h"}, {"h", "f"}, {"r", "l"}
        };
        for (String[] p : iniPairs) {
            if (syl.length() > p[0].length() && syl.startsWith(p[0])) {
                set.add(p[1] + syl.substring(p[0].length()));
            }
        }

        String[][] finPairs = {
            {"iang", "ian"}, {"ian", "iang"}, {"uang", "uan"}, {"uan", "uang"},
            {"ang", "an"}, {"an", "ang"}, {"eng", "en"}, {"en", "eng"},
            {"ing", "in"}, {"in", "ing"}, {"iong", "ion"}, {"ong", "on"}
        };
        for (String[] p : finPairs) {
            if (syl.length() > p[0].length() && syl.endsWith(p[0])) {
                set.add(syl.substring(0, syl.length() - p[0].length()) + p[1]);
            }
        }

        String[] arr = set.toArray(new String[0]);
        if (VARIANT_CACHE.size() < 2000) VARIANT_CACHE.put(syl, arr);
        return arr;
    }

    /**
     * 音节级模糊匹配。
     * 思路：把输入按顺序"贴"到词的每个音节上，允许一个音节只吃到一部分字母
     * （漏打 / 跨音节错位），也允许整个音节没被输入覆盖。
     *
     * @return 漏掉的字母数（0 最精确），-1 表示不匹配
     */
    private static int matchGroup(PyGroup g, String input) {
        byte[] lens = g.lens;
        String py = g.py;
        int pos = 0, skipped = 0, idx = 0;
        for (int k = 0; k < lens.length; k++) {
            int len = lens[k];
            String syl = py.substring(idx, idx + len);
            idx += len;
            if (pos >= input.length()) { skipped += len; continue; }

            String[] vars = variantsOf(syl);
            int best = 0;
            for (String v : vars) {
                int l = commonPrefixLen(v, input, pos);
                if (l > best) best = l;
                if (best == v.length()) break;
            }
            if (best == 0) { skipped += len; continue; }
            pos += best;
            skipped += len - best;
        }
        return pos == input.length() ? skipped : -1;
    }

    private static int commonPrefixLen(String v, String input, int from) {
        int n = Math.min(v.length(), input.length() - from);
        int i = 0;
        while (i < n && v.charAt(i) == input.charAt(from + i)) i++;
        return i;
    }

    /** 字符级模糊音归一：n/l、r/l、f/h 视为同一个字母 */
    private static char normChar(char c) {
        if (c == 'n' || c == 'r') return 'l';
        if (c == 'f') return 'h';
        return c;
    }

    /** 廉价粗筛：输入字符（按模糊音归一后）必须按顺序出现在全拼里 */
    private static boolean isSubsequence(String py, String input) {
        int p = 0;
        for (int i = 0; i < input.length(); i++) {
            char want = normChar(input.charAt(i));
            boolean found = false;
            while (p < py.length()) {
                char c = normChar(py.charAt(p));
                p++;
                if (c == want) { found = true; break; }
            }
            if (!found) return false;
        }
        return true;
    }

    /** 模糊检索：返回最多 limit 个词，按"漏字母数"从小到大；maxSkip<0 表示不限 */
    private static List<String> fuzzyFind(String input, int limit, int maxSkip, Set<String> exclude) {
        List<String> out = new ArrayList<>();
        List<PyGroup> pool = BY_HEAD.get(normHead(input.charAt(0)));
        if (pool == null) return out;

        int minLen = Math.max(1, input.length() - 1);
        int maxLen = input.length() + 10;

        List<int[]> ranks = new ArrayList<>();   // [poolIndex, skipped]
        for (int i = 0; i < pool.size(); i++) {
            PyGroup g = pool.get(i);
            int L = g.py.length();
            if (L < minLen || L > maxLen) continue;
            if (!isSubsequence(g.py, input)) continue;
            int s = matchGroup(g, input);
            if (s < 0) continue;
            if (maxSkip >= 0 && s > maxSkip) continue;
            ranks.add(new int[]{i, s});
        }
        if (ranks.isEmpty()) return out;

        Collections.sort(ranks, new Comparator<int[]>() {
            @Override public int compare(int[] a, int[] b) {
                int d = Integer.compare(a[1], b[1]);
                return d != 0 ? d : Integer.compare(a[0], b[0]);
            }
        });

        for (int[] r : ranks) {
            String[] ws = WORDS.get(pool.get(r[0]).py);
            if (ws == null) continue;
            for (String w : ws) {
                if (w == null || w.isEmpty()) continue;
                if (exclude != null && exclude.contains(w)) continue;
                out.add(w);
                if (out.size() >= limit) return out;
            }
        }
        return out;
    }

    // =========================================================
    // 切分
    // =========================================================
    private static List<String> split(String pinyin) {
        List<String> out = new ArrayList<>();
        int i = 0;
        while (i < pinyin.length()) {
            boolean hit = false;
            int maxLen = Math.min(6, pinyin.length() - i);
            for (int len = maxLen; len >= 1; len--) {
                String seg = pinyin.substring(i, i + len);
                if (SYLLABLES.contains(seg)) {
                    out.add(seg);
                    i += len;
                    hit = true;
                    break;
                }
            }
            if (!hit) {
                out.add(pinyin.substring(i, i + 1));
                i += 1;
            }
        }
        return out;
    }

    // =========================================================
    // 滑行解码：从划过的字母序列里按词库挑出正确拼音
    // 例：x→f→g→h→i 轨迹 "xfghi" → "xi"（中间的 f/g/h 不是合法拼音，自动丢弃）
    // =========================================================

    /** 该拼音在词库里是否有词（用于判断滑行抬手能否直接上屏） */
    public static synchronized boolean hasWords(String py) {
        return py != null && WORDS.containsKey(py.toLowerCase(Locale.ROOT));
    }

    /** s 能否完整切成若干合法音节 */
    private static boolean isFullPinyin(String s) {
        int n = s.length();
        if (n == 0) return false;
        boolean[] full = new boolean[n + 1];
        full[0] = true;
        for (int i = 0; i < n; i++) {
            if (!full[i]) continue;
            for (int len = 1; len <= 6 && i + len <= n; len++) {
                if (SYLLABLES.contains(s.substring(i, i + len))) full[i + len] = true;
            }
        }
        return full[n];
    }

    /** "full"=完整拼音；"prefix"=仍可能是拼音前缀；"no"=不可能（可剪枝） */
    private static String pinyinStatus(String s) {
        int n = s.length();
        if (n == 0) return "prefix";
        boolean[] full = new boolean[n + 1];
        full[0] = true;
        for (int i = 0; i < n; i++) {
            if (!full[i]) continue;
            for (int len = 1; len <= 6 && i + len <= n; len++) {
                if (SYLLABLES.contains(s.substring(i, i + len))) full[i + len] = true;
            }
        }
        if (full[n]) return "full";
        for (int i = 0; i < n; i++) {
            if (full[i] && SYL_PREFIX.contains(s.substring(i))) return "prefix";
        }
        return "no";
    }

    /**
     * 把滑行轨迹解码成拼音。
     * 从轨迹中按顺序挑字母组成子序列，只保留是完整合法拼音的，
     * 再按「词库命中 + 首尾对齐 + 覆盖长度」打分割掉中间夹杂的键。
     */
    public static synchronized String decodeSwipe(String trace) {
        if (trace == null || trace.isEmpty()) return "";
        String t = trace.toLowerCase(Locale.ROOT);
        // 注意：不能因"轨迹本身能切成音节"就直接返回——中间若混了误触
        // （如 nimahao 里的 ma）会切出错词。统一交给下面的打分竞争处理。
        List<String> cand = new ArrayList<>();
        swipeDfs(t, 0, new StringBuilder(), cand);
        if (cand.isEmpty()) return t;   // 兜底：退回原始轨迹，不崩
        String best = cand.get(0);
        int bestScore = -1;
        for (String c : cand) {
            int sc = 0;
            if (WORDS.containsKey(c)) sc += 500;              // 词库里有词优先
            if (c.charAt(0) == t.charAt(0)) sc += 200;         // 起点对齐
            if (c.charAt(c.length() - 1) == t.charAt(t.length() - 1)) sc += 200; // 终点对齐
            sc += c.length() * 20;                              // 覆盖更多轨迹
            if (sc > bestScore) { bestScore = sc; best = c; }
        }
        return best;
    }

    private static void swipeDfs(String trace, int idx, StringBuilder cur, List<String> out) {
        if (idx >= trace.length() || cur.length() >= 12) return;
        for (int i = idx; i < trace.length(); i++) {
            cur.append(trace.charAt(i));
            String s = cur.toString();
            String st = pinyinStatus(s);
            if (!"no".equals(st)) {
                if ("full".equals(st) && out.size() < 256) out.add(s);
                swipeDfs(trace, i + 1, cur, out);
            }
            cur.deleteCharAt(cur.length() - 1);
        }
    }

    // =========================================================
    // 候选
    // =========================================================
    // M6.10：从 30 提到 64 —— 多音节要「词语候选 + 第一个字的全部同音字」，
    // 像 lian 有 26 个同音字，30 会在追加首字时被二次截断，看起来仍是「词太少」。
    private static final int MAX_CANDIDATES = 64;

    /**
     * 候选查询。加 synchronized 与 load() 互斥：
     * 词库还在加载（或加载失败后在重试）时，UI 线程读到半成品 Map 会抛
     * ConcurrentModificationException，候选直接变空 —— 看起来就像「打不出中文」。
     */
    public static synchronized List<String> candidates(String composing) {
        List<String> out = new ArrayList<>();
        if (!loaded || composing == null || composing.isEmpty()) return out;
        String py = composing.toLowerCase(Locale.ROOT);
        if (!isPureLetters(py)) return out;
        // 单个字母单独处理：w -> w / 我 / 我们 …
        if (py.length() == 1) return singleLetterCandidates(py.charAt(0));

        LinkedHashSet<String> set = new LinkedHashSet<>();

        // ① 全拼精确
        // M6.16 A2：截断 12→24。多音节全拼桶词普遍偏少（xuexi 仅 2、shijie 7），
        // 放宽后能把稍多的词全部留下（如 shijie/xiaoming），无副作用、不塞垃圾词。
        addAll(set, WORDS.get(py), 24);

        // ② 多音节：词语优先 → 首音节单字 →（不推尾音节字，等首字定了再推第二字）
        //    xiaoming -> 小明 / 小名 / 校名（词）→ 小 / 笑 / 校（首字）
        //    绝不在这里塞"明/命"这类尾音节字：用户的顺序是先定 xiao，再定 ming。
        List<String> segs = split(py);
        if (segs.size() >= 2) {
            // 整词组合（各音节取首字拼成）属于"词"，排在首字之前
            StringBuilder sb = new StringBuilder();
            boolean ok = true;
            for (String s : segs) {
                String chars = SINGLE.get(s);
                if (chars != null && !chars.isEmpty()) sb.append(chars.charAt(0));
                else { ok = false; break; }
            }
            if (ok && sb.length() > 0) set.add(sb.toString());
            // 首音节单字：小 / 笑 / 校 …
            // M6.10：原来只取前 8 个，导致 lianxiang 这类多字拼音「候选词太少」。
            // 现在在已有词语候选基础上，追加【第一个字的全部同音字】，候选栏横滑即可遍历。
            // 顺序仍是「词语在前、首字在后」，单字不参与个人词频跨组重排（hitsOf 保序）。
            String firstChars = SINGLE.get(segs.get(0));
            if (firstChars != null) {
                for (int i = 0; i < firstChars.length(); i++) {
                    set.add(String.valueOf(firstChars.charAt(i)));
                }
            }
        }

        // ③ 首字母简拼：lt -> 聊天（多取一些，给用户记忆留出前移空间）
        if (py.length() >= 2) addAll(set, ABBR.get(py), 24);

        // ④ 前缀补全：liaot -> 聊天（仅在候选不足时补充，避免噪音）
        if (set.size() < 10 && py.length() >= 3) {
            int added = 0;
            try {
                for (Map.Entry<String, String[]> e
                        : WORDS.subMap(py, py + '\uffff').entrySet()) {
                    String key = e.getKey();
                    if (key.length() - py.length() > 4) continue;   // 只补 4 个字母以内
                    for (String w : e.getValue()) {
                        if (set.add(w) && ++added >= 8) break;
                    }
                    if (added >= 8) break;
                }
            } catch (Throwable ignored) {}
        }

        // ⑤ 模糊容错：pyin -> 拼音 / zang -> 张 / nianxi -> 联系
        //    必须放在单字兜底之前，否则候选会被单字占满而失效。
        if (fuzzyEnabled && py.length() >= 2) {
            boolean roomy = set.size() < 10;      // 前面没打出东西，允许更宽松
            int maxSkip = roomy ? 4 : 1;          // 已有结果时只收"只漏一两个字母"的
            int limit = roomy ? 16 : 10;
            try {
                for (String w : fuzzyFind(py, limit, maxSkip, set)) set.add(w);
            } catch (Throwable ignored) {}
        }

        // ⑥ 单字兜底：只有「单音节」输入才补该音节单字（ming -> 名/明/命）。
        //    多音节（xiaoming）绝不在这里补尾音节字，否则会抢在首字确认之前推出"明/命"。
        if (segs.size() == 1) {
            String chars = SINGLE.get(segs.get(0));
            if (chars != null) {
                for (int i = 0; i < chars.length() && set.size() < MAX_CANDIDATES; i++) {
                    set.add(String.valueOf(chars.charAt(i)));
                }
            }
        }

        // ⑦ M6.17 简拼首字：zg/sf/ky 这类首字母缩写，首段是单个字母（z/g），
        //    单字表查不到，导致首字同音字缺失——补上该字母开头的高频单字。
        //    放在简拼词之后（LinkedHashSet 保序），词语仍在前、首字在后。
        //    全拼多音节（lian/xiang 首段是多字母）不触发，避免重复补首字。
        if (segs.size() >= 2 && segs.get(0).length() == 1) {
            for (String c : abbrFirstChars(py.charAt(0), 24)) {
                if (set.size() >= MAX_CANDIDATES) break;
                set.add(c);
            }
        }

        out.addAll(set);
        if (out.size() > MAX_CANDIDATES) out = new ArrayList<>(out.subList(0, MAX_CANDIDATES));
        applyUserFreq(out);
        return out;
    }

    // =========================================================
    // 渐进组词：先定第一个音节，再定后面的
    // doubao 输入中，用户先选「豆」→ 只吃掉 dou，剩余 bao 继续候选。
    // =========================================================
    /** 输入串的第一音节；切不出返回 null */
    public static synchronized String firstSeg(String pinyin) {
        if (!loaded || pinyin == null || pinyin.isEmpty()) return null;
        List<String> segs = split(pinyin.toLowerCase(Locale.ROOT));
        return segs.isEmpty() ? null : segs.get(0);
    }

    /** 去掉第一音节后剩下的拼音（已上屏的字不重复参与） */
    public static synchronized String restAfterFirstSeg(String pinyin) {
        String f = firstSeg(pinyin);
        if (f == null || pinyin.length() <= f.length()) return "";
        return pinyin.substring(f.length());
    }

    /**
     * 是否是「第一音节的单字候选」。
     * 只有这种情况才允许"只吃掉一段拼音"，避免把普通单字候选也拆开。
     */
    public static synchronized boolean isFirstSegChar(String pinyin, String word) {
        if (pinyin == null || word == null || word.length() != 1) return false;
        if (pinyin.length() < 2) return false;
        List<String> segs = split(pinyin.toLowerCase(Locale.ROOT));
        if (segs.size() < 2) return false;
        String first = segs.get(0);
        if (first.length() >= pinyin.length()) return false;
        String chars = SINGLE.get(first);
        return chars != null && chars.indexOf(word.charAt(0)) >= 0;
    }

    /**
     * 首字确认后的「第二字候选」：先给剩余串的简拼词，再给剩余拼音的单字，
     * 并按"已选首字 + 候选"是否为词库常用词重排。
     * 例：首字选「校」、剩余 ming → 名 / 明 / 命 …，其中「校名」成词，故「名」排最前。
     * 例：首字选「还」、剩余 ky（keyi 的简拼）→ 可以 / 科研 / 可用 …（M6.15 补）。
     * 稳定排序，不改动原单字表顺序；只做查询，异常时退回原始顺序。
     */
    public static synchronized List<String> secondCharCandidates(String rest, String firstChar) {
        List<String> out = new ArrayList<>();
        if (!loaded || rest == null || rest.isEmpty()) return out;
        String py = rest.toLowerCase(Locale.ROOT);

        // M6.15 P0：剩余串本身就是「简拼」时先查简拼词表。
        // 例：haiky 选「还」后剩 ky —— split 会把它切成非法的 k + y，
        // 单字表查不到，原来的实现就彻底没候选；而 ABBR["ky"] 明明有
        // 「可以/科研/可用…」12 个词。先整串查简拼，让这类词出得来。
        // 用 LinkedHashSet 保序去重：简拼词在前，单字在后。
        LinkedHashSet<String> set = new LinkedHashSet<>();
        String[] abbrWords = ABBR.get(py);
        if (abbrWords != null) {
            for (String w : abbrWords) if (w != null && !w.isEmpty()) set.add(w);
        }

        // 剩余也可能仍是合法多音节，取第一音节的候选字作为"下一字"
        List<String> segs = split(py);
        String key = segs.isEmpty() ? py : segs.get(0);
        String chars = SINGLE.get(key);
        if (chars == null || chars.isEmpty()) {
            // 兜底：走一次常规候选，只保留单字
            for (String c : candidates(py)) if (c.length() == 1) set.add(c);
        } else {
            // 单字候选全部放出，交给候选栏横向滑动翻页遍历（如 di → 地…迪…镝，共 36 字）。
            // 不再截断到 16，否则排在第 18 位的「迪」这类字永远出不来。
            for (int i = 0; i < chars.length(); i++) set.add(String.valueOf(chars.charAt(i)));
        }
        out.addAll(set);
        final String first = firstChar;
        if (first != null && !first.isEmpty() && out.size() > 1) {
            // 稳定插入排序：能与首字组成常用词的字提前
            List<String> ranked = new ArrayList<>();
            List<String> plain = new ArrayList<>();
            try {
                for (String c : out) {
                    if (hasWord(first + c)) ranked.add(c); else plain.add(c);
                }
            } catch (Throwable ignored) {
                return out;
            }
            out.clear();
            out.addAll(ranked);
            out.addAll(plain);
        }
        return out;
    }

    /** 词库里是否已有这个词（导入文本时过滤"真新词"） */
    public static synchronized boolean hasWord(String word) {
        return word != null && ALL_WORDS.contains(word.trim());
    }

    /**
     * M5.0 中英混排 A/B 类判定：该拼音串是否有"精确全拼词条"或"合法单音节"。
     * 有 → B 类同形（ai/an/man），中文候选可信，英文词应追加在后；
     * 无 → A 类（ok/no/the），中文无正经词，英文词可提前。
     * 纯查询、异常吞掉，不影响主链。
     */
    public static synchronized boolean hasExactPinyin(String py) {
        try {
            if (py == null || py.isEmpty() || !isPureLetters(py)) return false;
            String p = py.toLowerCase(Locale.ROOT);
            if (WORDS.containsKey(p)) return true;
            // 合法单音节（SINGLE 里能切出完整音节）
            List<String> segs = split(p);
            if (segs.size() == 1 && segs.get(0).equals(p) && SINGLE.containsKey(p)) return true;
            return false;
        } catch (Throwable ignored) {
            return false;
        }
    }

    /**
     * 导出全部词库，格式与导入一致：拼音 TAB 词，一行一条。
     * @return 导出条数
     */
    public static synchronized int exportTo(java.io.Writer w) throws Exception {
        int n = 0;
        for (Map.Entry<String, String[]> e : WORDS.entrySet()) {
            String py = e.getKey();
            if (py == null || py.isEmpty()) continue;
            String[] arr = e.getValue();
            if (arr == null) continue;
            for (String word : arr) {
                if (word == null || word.isEmpty()) continue;
                w.write(py);
                w.write('\t');
                w.write(word);
                w.write('\n');
                n++;
            }
        }
        // 单字表也带走一部分：换设备后单字候选不会变空
        for (Map.Entry<String, String> e : SINGLE.entrySet()) {
            String py = e.getKey();
            String chars = e.getValue();
            if (py == null || py.isEmpty() || chars == null) continue;
            int lim = Math.min(chars.length(), 6);
            for (int i = 0; i < lim; i++) {
                w.write(py);
                w.write('\t');
                w.write(chars.charAt(i));
                w.write('\n');
                n++;
            }
        }
        return n;
    }

    // =========================================================
    // 单字母候选：w -> w / 我 / 我们 …
    // 词库里只有 a、n、e、o 等合法音节才有单字母桶，其余字母必须单独兜底。
    // =========================================================
    private static final Map<Character, String> HEAD_HINT = new HashMap<>();
    static {
        HEAD_HINT.put('a', "啊 阿 哎 唉 爱");
        HEAD_HINT.put('b', "不 吧 把 被 边 表 别 帮 半");
        HEAD_HINT.put('c', "才 从 次 村 参 层 错 场 车");
        HEAD_HINT.put('d', "的 地 大 多 都 东 道 点 得");
        HEAD_HINT.put('e', "额 饿 恶 恩 而 二 儿");
        HEAD_HINT.put('f', "发 法 反 房 飞 非 放 分 风");
        HEAD_HINT.put('g', "个 给 该 高 工 关 国 过 干");
        HEAD_HINT.put('h', "好 还 和 会 很 后 话 化 海");
        HEAD_HINT.put('i', "一 以 已 衣 医");
        HEAD_HINT.put('j', "就 家 见 今 近 进 间 交 叫");
        HEAD_HINT.put('k', "看 可 快 卡 考 空 口 课");
        HEAD_HINT.put('l', "了 来 老 里 两 聊 李 路 呢");
        HEAD_HINT.put('m', "吗 么 没 妈 慢 面 每 名 明");
        HEAD_HINT.put('n', "呢 你 那 拿 能 年 念 难 女");
        HEAD_HINT.put('o', "哦 欧 偶 呕");
        HEAD_HINT.put('p', "平 片 票 品 跑 排 胖 朋 怕");
        HEAD_HINT.put('q', "去 起 钱 前 请 群 青 清 球");
        HEAD_HINT.put('r', "人 日 让 热 仍 如果 然 认");
        HEAD_HINT.put('s', "是 说 谁 事 上 什 么 时 手 水");
        HEAD_HINT.put('t', "他 她 它 太 天 听 谈 特 提");
        HEAD_HINT.put('u', "无 五 午 物 务 雾");
        HEAD_HINT.put('v', "女 绿 律 旅");
        HEAD_HINT.put('w', "我 我们 玩 万 为 问 位 晚 完 望 网 忘");
        HEAD_HINT.put('x', "下 小 想 学 新 行 些 心 信 香");
        HEAD_HINT.put('y', "一 有 要 也 以 用 又 在 眼 音");
        HEAD_HINT.put('z', "在 这 中 着 走 做 张 只 知 真");
    }

    /** 单字母：字母本身 + 该字母开头的高频字词 + 词库兜底，不参与用户记忆重排 */
    /**
     * 单字母候选：w → 我 / 我们 / 玩 … 最后才是字母 w 本身。
     *
     * M3.7 改：字母必须排最后。
     * 以前它排第一，空格上屏取候选[0]，等于把拼音原样打成英文 ——
     * 用户看到的现象就是「中文输入法只能打英文」。
     */
    private static List<String> singleLetterCandidates(char c) {
        LinkedHashSet<String> set = new LinkedHashSet<>();
        String letter = String.valueOf(c);
        String hint = HEAD_HINT.get(c);
        if (hint != null) {
            for (String w : hint.split(" ")) if (!w.isEmpty()) set.add(w);
        }
        // 从词组表补短词
        int added = 0;
        try {
            for (Map.Entry<String, String[]> e : WORDS.entrySet()) {
                if (e.getKey().isEmpty() || e.getKey().charAt(0) != c) continue;
                for (String w : e.getValue()) {
                    if (w == null || w.length() > 3) continue;
                    if (set.add(w) && ++added >= 8) break;
                }
                if (added >= 8) break;
            }
        } catch (Throwable ignored) {}
        // 从单字表补首字
        try {
            for (Map.Entry<String, String> e : SINGLE.entrySet()) {
                if (e.getKey().isEmpty() || e.getKey().charAt(0) != c) continue;
                String chars = e.getValue();
                for (int i = 0; i < chars.length() && i < 2; i++) {
                    set.add(String.valueOf(chars.charAt(i)));
                }
                if (set.size() >= 20) break;
            }
        } catch (Throwable ignored) {}
        set.remove(letter);          // 字母永远放最后一个
        set.add(letter);
        List<String> out = new ArrayList<>(set);
        if (out.size() > 20) out = new ArrayList<>(out.subList(0, 20));
        return out;
    }

    /**
     * M6.17：简拼（如 zg/sf/ky）首字候选。
     * 简拼被切成单字母（z/g），单字表没有 z 这个键，导致首字同音字进不来。
     * 这里补「该首字母开头的高频单字」：先用 HEAD_HINT 精选字，再按单字表顺序补，
     * 全部读音以该字母开头，不是垃圾词；上限 limit 个。
     */
    private static List<String> abbrFirstChars(char letter, int limit) {
        List<String> out = new ArrayList<>();
        String hint = HEAD_HINT.get(letter);
        if (hint != null) {
            for (String c : hint.split(" ")) {
                if (!c.isEmpty() && !out.contains(c)) out.add(c);
            }
        }
        try {
            for (Map.Entry<String, String> e : SINGLE.entrySet()) {
                String k = e.getKey();
                if (k == null || k.isEmpty() || k.charAt(0) != letter) continue;
                String chars = e.getValue();
                if (chars != null && !chars.isEmpty()) {
                    String c = String.valueOf(chars.charAt(0));
                    if (!out.contains(c)) out.add(c);
                }
                if (out.size() >= limit) break;
            }
        } catch (Throwable ignored) {}
        return out.size() > limit ? new ArrayList<>(out.subList(0, limit)) : out;
    }

    private static boolean isPureLetters(String s) {
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < 'a' || c > 'z') return false;
        }
        return true;
    }

    private static void addAll(Set<String> set, String[] arr, int limit) {
        if (arr == null) return;
        int n = 0;
        for (String w : arr) {
            if (w == null || w.isEmpty()) continue;
            set.add(w);
            if (++n >= limit) break;
        }
    }

    /** 上屏后联想：以 lastChar 开头的常用词 */
    public static synchronized List<String> assoc(char lastChar) {
        List<String> out = new ArrayList<>();
        if (!loaded) return out;
        String[] arr = ASSOC.get(lastChar);
        if (arr != null) {
            for (String w : arr) {
                if (w != null && w.length() >= 2 && w.charAt(0) == lastChar) out.add(w);
                if (out.size() >= 12) break;
            }
        }
        // 用户自己用过、但内置联想表里没有的词也要能想起来
        // （AI 教出来并被采纳的新词就走这条路，用久了就成了本地词）
        try {
            for (String w : USER_HITS.keySet()) {
                if (w != null && w.length() >= 2 && w.charAt(0) == lastChar && !out.contains(w)) {
                    out.add(w);
                    if (out.size() >= 16) break;
                }
            }
        } catch (Throwable ignored) {}
        applyUserFreq(out);
        if (out.size() > 10) out = new ArrayList<>(out.subList(0, 10));
        return out;
    }

    // =========================================================
    // 用户记忆
    // =========================================================
    private static void loadMemory() {
        if (sp == null) return;
        String raw = sp.getString(SP_HITS, "");
        if (raw == null || raw.isEmpty()) return;
        for (String line : raw.split("\n")) {
            int t = line.indexOf('\t');
            if (t <= 0) continue;
            try {
                String w = line.substring(0, t);
                int n = Integer.parseInt(line.substring(t + 1).trim());
                if (!w.isEmpty() && n > 0) USER_HITS.put(w, n);
            } catch (Throwable ignored) {}
        }
        // 词最后使用时间（M6.12 时间衰减）；格式「词\t毫秒」
        try {
            String rawT = sp.getString(SP_LASTUSE, "");
            if (rawT != null && !rawT.isEmpty()) {
                for (String line : rawT.split("\n")) {
                    int t = line.indexOf('\t');
                    if (t <= 0) continue;
                    try {
                        String w = line.substring(0, t);
                        long ts = Long.parseLong(line.substring(t + 1).trim());
                        if (!w.isEmpty() && ts > 0) LAST_USE.put(w, ts);
                    } catch (Throwable ignored) {}
                }
            }
        } catch (Throwable ignored) {}
    }

    /** 记录一次上屏；只学中文词（标点、字母、数字不学） */
    public static synchronized void noteCommit(String word) {
        if (word == null) return;
        String w = word.trim();
        if (w.isEmpty() || w.length() > 8) return;
        if (!containsChinese(w)) return;
        Integer old = USER_HITS.get(w);
        USER_HITS.put(w, old == null ? 1 : old + 1);
        LAST_USE.put(w, System.currentTimeMillis());        // M6.12 时间衰减
        // 上下文搭配：上一个词 → 这个词（关掉 AI 也一直在学）
        if (lastCommitted != null && !lastCommitted.equals(w)) {
            bumpTrans(lastCommitted, w, 1);
            // P1 二阶：上上个词 + 上个词 → 这个词
            if (prevCommitted != null && !prevCommitted.isEmpty()) {
                bumpTrans2(keyOf(prevCommitted) + "|" + keyOf(lastCommitted), w, 1);
            }
            if (++transWrites >= 5) flushTrans();
        }
        prevCommitted = lastCommitted;                       // P1 维护二阶链
        lastCommitted = w;
        if (++pendingWrites >= 6) flush();
    }

    /** 落盘（异步，不阻塞输入） */
    public static synchronized void flush() {
        pendingWrites = 0;
        if (sp == null) return;
        try {
            if (USER_HITS.size() > 800) trimMemory();
            StringBuilder sb = new StringBuilder();
            for (Map.Entry<String, Integer> e : USER_HITS.entrySet()) {
                sb.append(e.getKey()).append('\t').append(e.getValue()).append('\n');
            }
            sp.edit().putString(SP_HITS, sb.toString()).apply();
            // M6.12：词最后使用时间单独落盘
            StringBuilder sbT = new StringBuilder();
            for (Map.Entry<String, Long> e : LAST_USE.entrySet()) {
                sbT.append(e.getKey()).append('\t').append(e.getValue()).append('\n');
            }
            sp.edit().putString(SP_LASTUSE, sbT.toString()).apply();
        } catch (Throwable ignored) {}
    }

    private static void trimMemory() {
        List<Map.Entry<String, Integer>> list =
            new ArrayList<>(USER_HITS.entrySet());
        Collections.sort(list, new Comparator<Map.Entry<String, Integer>>() {
            @Override public int compare(Map.Entry<String, Integer> a,
                                        Map.Entry<String, Integer> b) {
                return Integer.compare(b.getValue(), a.getValue());
            }
        });
        Map<String, Integer> keep = new LinkedHashMap<>();
        for (int i = 0; i < list.size() && i < 600; i++) {
            keep.put(list.get(i).getKey(), list.get(i).getValue());
        }
        USER_HITS.clear();
        USER_HITS.putAll(keep);
    }

    /** 用户词频重排：用过的词前移，未用过的保持原有的词频顺序 */
    private static void applyUserFreq(List<String> list) {
        if (list.size() < 2 || USER_HITS.isEmpty()) return;
        try {
            Collections.sort(list, new Comparator<String>() {
                @Override public int compare(String a, String b) {
                    // M6.12：综合分 = 个人词频(含时间衰减) + 上下文契合分(纯本地)
                    int sa = hitsOf(a) + contextBoost(a);
                    int sb = hitsOf(b) + contextBoost(b);
                    if (sa == sb) return 0;          // 稳定排序：保持词频序
                    return sa > sb ? -1 : 1;
                }
            });
        } catch (Throwable ignored) {}
    }

    private static int hitsOf(String w) {
        // 单字不参与个人词频跨组重排：多音节候选里首音节字（连/脸/练）必须稳定排在
        // 尾音节字（想/相/像）之前，否则用户常打某个尾字就会把首字顶到后面，
        // 破坏"先定第一个字"的输入手感。多字词仍照常按词频提前。
        if (w.length() <= 1) return 0;
        Integer v = USER_HITS.get(w);
        if (v == null || v <= 0) return 0;
        // M6.12 P0 时间衰减：30 天线性淡出到 25%，越久没用的习惯权重越低。
        Long ts = LAST_USE.get(w);
        if (ts == null) return v;
        long days = (System.currentTimeMillis() - ts) / 86400000L;
        if (days <= 0) return v;
        double decay = Math.max(0.25, 1.0 - days * 0.025);
        return Math.max(1, (int) Math.round(v * decay));
    }

    /**
     * M6.12 P0 上下文契合分：候选词若是「刚上屏词」的高频后续，则加权提前。
     * 纯本地查询 TRANS（一阶）+ TRANS2（二阶），不做任何联网。
     * 只对多字词生效（单字仍靠 hitsOf=0 保持稳定顺序）。返回加权值。
     */
    private static int contextBoost(String w) {
        if (w == null || w.length() <= 1 || lastCommitted == null || lastCommitted.isEmpty()) return 0;
        try {
            String key = keyOf(lastCommitted);
            int b = 0;
            Map<String, Integer> m1 = TRANS.get(key);
            if (m1 != null) {
                Integer v = m1.get(keyOf(w));
                if (v != null && v > 0) b += Math.min(v, 12);
            }
            if (prevCommitted != null && !prevCommitted.isEmpty()) {
                String k2 = keyOf(prevCommitted) + "|" + key;
                Map<String, Integer> m2 = TRANS2.get(k2);
                if (m2 != null) {
                    Integer v2 = m2.get(keyOf(w));
                    if (v2 != null && v2 > 0) b += Math.min(v2, 12) * 2;   // 二阶更精准，权重更高
                }
            }
            return b;
        } catch (Throwable ignored) {
            return 0;
        }
    }

    /** M6.12 P0 删除降权：用户"选了词又马上删掉"时，把该词的个人习惯分下调。 */
    public static synchronized void noteDeleteRecent(String w) {
        if (w == null) return;
        String k = w.trim();
        if (k.isEmpty()) return;
        // USER_HITS 存的是完整词；先用完整词命中，长词再用末 4 字兜底。
        if (!USER_HITS.containsKey(k)) {
            String kk = keyOf(k);
            if (USER_HITS.containsKey(kk)) k = kk;
        }
        Integer v = USER_HITS.get(k);
        if (v != null && v > 0) {
            int nv = v - 2;
            if (nv <= 0) { USER_HITS.remove(k); LAST_USE.remove(k); }
            else USER_HITS.put(k, nv);
            flush();
        }
    }

    public static synchronized void clearMemory() {
        USER_HITS.clear();
        LAST_USE.clear();
        pendingWrites = 0;
        if (sp != null) {
            try {
                sp.edit().remove(SP_HITS).remove(SP_LASTUSE).apply();
            } catch (Throwable ignored) {}
        }
    }

    public static synchronized int memorySize() { return USER_HITS.size(); }

    /** 最常用的前 n 个词（给设置页展示"我都学了什么"） */
    public static synchronized List<String> topWords(int n) {
        List<Map.Entry<String, Integer>> list = new ArrayList<>(USER_HITS.entrySet());
        Collections.sort(list, new Comparator<Map.Entry<String, Integer>>() {
            @Override public int compare(Map.Entry<String, Integer> a,
                                        Map.Entry<String, Integer> b) {
                return Integer.compare(b.getValue(), a.getValue());
            }
        });
        List<String> out = new ArrayList<>();
        for (int i = 0; i < list.size() && i < n; i++) out.add(list.get(i).getKey());
        return out;
    }

    /** 某个词被用过几次（调试/展示用） */
    public static synchronized int hitsOfWord(String w) { return hitsOf(w); }

    // =========================================================
    // AI 反馈学习：把 AI 的"猜"沉淀成本地的"习惯"
    // =========================================================
    // 三条规则：
    // 1) 用户每次上屏，都记一条「上一个词 → 这个词」的搭配（有没有 AI 都在记）；
    // 2) AI 猜对时，这条搭配额外加权（说明这个组合确实是用户习惯）；
    // 3) AI 猜错时，给它的那个答案减权，以后本地不会再优先推它。
    // 因此搭配表是独立于 AI 的资产：关掉 AI 后 predictLocal() 直接用它。

    /** 取词的"身份"：太长只保留末 4 字，避免上下文键爆炸 */
    private static String keyOf(String w) {
        if (w == null) return "";
        String s = w.trim();
        if (s.isEmpty()) return "";
        return s.length() > 4 ? s.substring(s.length() - 4) : s;
    }

    /** 上一次上屏的中文词，用于串起搭配 */
    private static String lastCommitted = null;
    private static String prevCommitted = null;   // P1 二阶：上上个词
    private static long pendTime = 0;

    /** 遇到标点/换行/切输入框：一句话结束，断开上下文链 */
    public static synchronized void breakContext() {
        lastCommitted = null;
        prevCommitted = null;
        pendPrev = null;
        pendWord = null;
        pendTime = 0;
    }

    /** AI 给出一次建议（prevWord 是建议时的前文末词） */
    public static synchronized void noteAiSuggestion(String prevWord, String pred) {
        String p = keyOf(prevWord);
        String n = keyOf(pred);
        if (p.isEmpty() || n.isEmpty()) return;
        pendPrev = p;
        pendWord = n;
        pendTime = System.currentTimeMillis();
        aiSuggested++;
        saveAiStat();
    }

    /**
     * 用户上屏后对账：AI 猜对了就强化，猜错了就按用户真实选择记。
     * 由输入法在每次上屏后调用。
     */
    public static synchronized void noteAiFeedback(String committed) {
        String w = keyOf(committed);
        String prev = pendPrev, sug = pendWord;
        long t = pendTime;
        pendPrev = null;
        pendWord = null;
        pendTime = 0;
        if (w.isEmpty() || prev == null || prev.isEmpty()) return;

        if (sug != null && sug.equals(w)) {
            aiAccepted++;                       // 命中
            bumpTrans(prev, w, 2);              // 这条搭配额外加权
        } else {
            // 用户没选 AI 的建议：先确保「前词→用户真实选择」有记录（noteCommit 通常已记，
            // 这里只兜底，避免因上下文不同步丢掉这条经验），再给 AI 的错误答案减权。
            Map<String, Integer> m = TRANS.get(prev);
            if (m == null || !m.containsKey(w)) bumpTrans(prev, w, 1);
            if (sug != null && !sug.isEmpty() && System.currentTimeMillis() - t < 60000L) {
                bumpTrans(prev, sug, -1);
            }
        }
        saveAiStat();
    }

    /** 记一条二阶搭配（P1） */
    private static void bumpTrans2(String prev2, String next, int delta) {
        String p = prev2 == null ? "" : prev2.trim();
        String n = keyOf(next);
        if (p.isEmpty() || n.isEmpty() || p.equals(n)) return;
        Map<String, Integer> m = TRANS2.get(p);
        if (m == null) {
            if (delta <= 0) return;
            if (TRANS2.size() >= 2000) trimTrans2();
            m = new LinkedHashMap<>();
            TRANS2.put(p, m);
        }
        Integer old = m.get(n);
        int v = (old == null ? 0 : old) + delta;
        if (v <= 0) m.remove(n); else m.put(n, Math.min(v, 999));
        if (m.isEmpty()) TRANS2.remove(p);
    }

    private static void trimTrans2() {
        List<Map.Entry<String, Map<String, Integer>>> list =
            new ArrayList<>(TRANS2.entrySet());
        Collections.sort(list, new Comparator<Map.Entry<String, Map<String, Integer>>>() {
            @Override public int compare(Map.Entry<String, Map<String, Integer>> a,
                                         Map.Entry<String, Map<String, Integer>> b) {
                int sa = 0, sb = 0;
                for (Integer v : a.getValue().values()) sa += v;
                for (Integer v : b.getValue().values()) sb += v;
                return Integer.compare(sb, sa);
            }
        });
        Map<String, Map<String, Integer>> keep = new LinkedHashMap<>();
        for (int i = 0; i < list.size() && i < 1200; i++) keep.put(list.get(i).getKey(), list.get(i).getValue());
        TRANS2.clear(); TRANS2.putAll(keep);
    }

    /** 记一条搭配（权重 +delta，最低归零即删除） */
    private static void bumpTrans(String prev, String next, int delta) {
        String p = keyOf(prev), n = keyOf(next);
        if (p.isEmpty() || n.isEmpty() || p.equals(n)) return;
        Map<String, Integer> m = TRANS.get(p);
        if (m == null) {
            if (delta <= 0) return;
            if (TRANS.size() >= 1500) trimTrans();
            m = new LinkedHashMap<>();
            TRANS.put(p, m);
        }
        Integer old = m.get(n);
        int v = (old == null ? 0 : old) + delta;
        if (v <= 0) m.remove(n);
        else m.put(n, Math.min(v, 999));
        if (m.isEmpty()) TRANS.remove(p);
    }

    /**
     * 本地上下文预测（关掉 AI 也能用）：给定刚上屏的词，猜下一个。
     * 先按整词查，查不到再用末两字兜底。
     */
    public static synchronized List<String> predictLocal(String prevWord) {
        List<String> out = new ArrayList<>();
        String p = keyOf(prevWord);
        if (p.isEmpty()) return out;
        Map<String, Integer> m = TRANS.get(p);
        if (m == null || m.isEmpty()) {
            if (p.length() > 2) m = TRANS.get(p.substring(p.length() - 2));
            if (m == null || m.isEmpty()) return out;
        }
        List<Map.Entry<String, Integer>> list = new ArrayList<>(m.entrySet());
        Collections.sort(list, new Comparator<Map.Entry<String, Integer>>() {
            @Override public int compare(Map.Entry<String, Integer> a,
                                        Map.Entry<String, Integer> b) {
                int c = Integer.compare(b.getValue(), a.getValue());
                return c != 0 ? c : a.getKey().compareTo(b.getKey());
            }
        });
        for (Map.Entry<String, Integer> e : list) {
            if (e.getValue() <= 0) continue;
            if (e.getKey().equals(p)) continue;
            out.add(e.getKey());
            if (out.size() >= 6) break;
        }
        return out;
    }

    // ---------- 统计（给设置页展示） ----------
    public static synchronized int aiSuggested() { return aiSuggested; }
    public static synchronized int aiAccepted() { return aiAccepted; }
    public static synchronized int aiAccuracy() {
        return aiSuggested <= 0 ? 0 : (int) Math.round(aiAccepted * 100.0 / aiSuggested);
    }
    public static synchronized int transSize() {
        int n = 0;
        for (Map<String, Integer> m : TRANS.values()) n += m.size();
        return n;
    }
    public static synchronized int transPrevCount() { return TRANS.size(); }

    /** 是否已经"学够了"：可以关掉 AI 也不影响手感 */
    public static synchronized boolean readyToDisableAi() {
        return aiSuggested >= 20 && aiAccuracy() >= 50 && transSize() >= 15;
    }

    /** 最近学到的搭配，形如「今天→天气(3)」，供设置页展示 */
    public static synchronized String topPairs(int n) {
        StringBuilder sb = new StringBuilder();
        int shown = 0;
        for (Map.Entry<String, Integer> kv : flatPairs(20)) {
            if (shown++ > 0) sb.append(" · ");
            sb.append(kv.getKey()).append("(").append(kv.getValue()).append(")");
            if (shown >= n) break;
        }
        return sb.toString();
    }

    private static List<Map.Entry<String, Integer>> flatPairs(int cap) {
        List<Map.Entry<String, Integer>> all = new ArrayList<>();
        for (Map.Entry<String, Map<String, Integer>> e : TRANS.entrySet()) {
            for (Map.Entry<String, Integer> kv : e.getValue().entrySet()) {
                all.add(new java.util.AbstractMap.SimpleEntry<>(
                        e.getKey() + "→" + kv.getKey(), kv.getValue()));
            }
        }
        Collections.sort(all, new Comparator<Map.Entry<String, Integer>>() {
            @Override public int compare(Map.Entry<String, Integer> a,
                                        Map.Entry<String, Integer> b) {
                return Integer.compare(b.getValue(), a.getValue());
            }
        });
        return all.size() > cap ? new ArrayList<>(all.subList(0, cap)) : all;
    }

    // ---------- 落盘 ----------
    private static void saveAiStat() {
        if (sp == null) return;
        try {
            sp.edit().putInt(SP_AI_SUG, aiSuggested).putInt(SP_AI_ACC, aiAccepted).apply();
        } catch (Throwable ignored) {}
    }

    private static void loadTrans() {
        if (sp == null) return;
        try {
            aiSuggested = sp.getInt(SP_AI_SUG, 0);
            aiAccepted = sp.getInt(SP_AI_ACC, 0);
            parseTrans(sp.getString(SP_TRANS, ""));
            parseTrans2(sp.getString(SP_TRANS2, ""));
        } catch (Throwable t) {
            log("搭配表恢复失败: " + t);
        }
    }

    /** 搭配表序列化：每行「前词\\t后词\\t权重」（包内可见，供诊断/测试） */
    static String dumpTrans() {
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, Map<String, Integer>> e : TRANS.entrySet()) {
            for (Map.Entry<String, Integer> kv : e.getValue().entrySet()) {
                sb.append(e.getKey()).append('\t').append(kv.getKey())
                  .append('\t').append(kv.getValue()).append('\n');
            }
        }
        return sb.toString();
    }

    /** 从文本恢复搭配表（会先清空现有内容） */
    static String dumpTrans2() {
        StringBuilder sb = new StringBuilder();
        try {
            for (Map.Entry<String, Map<String, Integer>> e : TRANS2.entrySet()) {
                for (Map.Entry<String, Integer> n : e.getValue().entrySet()) {
                    sb.append(e.getKey()).append('\t').append(n.getKey())
                      .append('\t').append(n.getValue()).append('\n');
                }
            }
        } catch (Throwable ignored) {}
        return sb.toString();
    }

    static void parseTrans2(String raw) {
        if (raw == null || raw.isEmpty()) return;
        for (String line : raw.split("\n")) {
            String[] p = line.split("\t");
            if (p.length != 3) continue;
            try {
                int v = Integer.parseInt(p[2].trim());
                if (v <= 0) continue;
                Map<String, Integer> m = TRANS2.get(p[0]);
                if (m == null) { m = new LinkedHashMap<>(); TRANS2.put(p[0], m); }
                m.put(p[1], v);
            } catch (Throwable ignored) {}
        }
    }

    static void parseTrans(String raw) {
        TRANS.clear();
        if (raw == null || raw.isEmpty()) return;
        for (String line : raw.split("\n")) {
            String[] f = line.split("\t");
            if (f.length < 3) continue;
            try {
                String p = f[0], n = f[1];
                int c = Integer.parseInt(f[2].trim());
                if (p.isEmpty() || n.isEmpty() || c <= 0) continue;
                Map<String, Integer> m = TRANS.get(p);
                if (m == null) { m = new LinkedHashMap<>(); TRANS.put(p, m); }
                m.put(n, c);
            } catch (Throwable ignored) {}
        }
    }

    private static void flushTrans() {
        transWrites = 0;
        if (sp == null) return;
        try {
            if (TRANS.size() > 800) trimTrans();
            sp.edit().putString(SP_TRANS, dumpTrans()).apply();
            sp.edit().putString(SP_TRANS2, dumpTrans2()).apply();
        } catch (Throwable ignored) {}
    }

    /** 超量时保留"最常用"的前词，防止越用越大 */
    private static void trimTrans() {
        List<Map.Entry<String, Map<String, Integer>>> list = new ArrayList<>(TRANS.entrySet());
        Collections.sort(list, new Comparator<Map.Entry<String, Map<String, Integer>>>() {
            @Override public int compare(Map.Entry<String, Map<String, Integer>> a,
                                        Map.Entry<String, Map<String, Integer>> b) {
                return Integer.compare(sumOf(b.getValue()), sumOf(a.getValue()));
            }
        });
        Map<String, Map<String, Integer>> keep = new LinkedHashMap<>();
        for (int i = 0; i < list.size() && i < 600; i++) keep.put(list.get(i).getKey(), list.get(i).getValue());
        TRANS.clear();
        TRANS.putAll(keep);
    }

    private static int sumOf(Map<String, Integer> m) {
        int s = 0;
        for (Integer v : m.values()) s += v == null ? 0 : v;
        return s;
    }

    /** 清空 AI 学习成果（搭配表 + 命中统计） */
    public static synchronized void clearAiLearning() {
        TRANS.clear();
        TRANS2.clear();
        aiSuggested = 0;
        aiAccepted = 0;
        transWrites = 0;
        breakContext();
        if (sp != null) {
            try {
                sp.edit().remove(SP_TRANS).remove(SP_TRANS2)
                        .remove(SP_AI_SUG).remove(SP_AI_ACC).apply();
            } catch (Throwable ignored) {}
        }
    }

    // =========================================================
    // 自造词：给新词注音，写进词库，从此能用拼音打出来
    // =========================================================
    // 之前 AI 教的新词只能"被联想出来"，不能主动打。
    // 这里补上最后一环：注音 → 入库 → 落盘（dicts/auto.txt），重启后仍在。

    /** 按单字常用读音拼接拼音；有字查不到就返回 null。英文词原样返回小写。 */
    public static synchronized String pinyinOf(String word) {
        if (word == null) return null;
        String w = word.trim();
        if (w.isEmpty()) return null;
        if (isAscii(w)) return w.toLowerCase(Locale.ROOT);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < w.length(); i++) {
            String s = CHAR_PY.get(w.charAt(i));
            if (s == null) return null;
            sb.append(s);
        }
        return sb.length() == 0 ? null : sb.toString();
    }

    /** 规范拼音：只留小写字母和数字，去掉空格与分隔符 */
    private static String normalizePinyin(String py) {
        if (py == null) return null;
        String s = py.trim().toLowerCase(Locale.ROOT)
                .replace(" ", "").replace("'", "").replace("-", "");
        if (s.isEmpty()) return null;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if ((c < 'a' || c > 'z') && (c < '0' || c > '9')) return null;
        }
        return s;
    }

    /**
     * 新增一个自造词。
     * @param word   词（中文 2~8 字，英文 2~24 字符）
     * @param pinyin 拼音连写；传 null/空 时按单字读音兜底
     * @return true 表示这次真的加进词库了（已存在则返回 false）
     */
    public static synchronized boolean addUserWord(String word, String pinyin) {
        if (word == null) return false;
        String w = word.trim();
        if (w.isEmpty()) return false;
        int maxLen = isAscii(w) ? 24 : 8;
        if (w.length() < 2 || w.length() > maxLen) return false;
        if (!containsChinese(w) && !isAsciiWord(w)) return false;

        String py = normalizePinyin(pinyin);
        if (py == null || py.isEmpty()) py = pinyinOf(w);
        if (py == null || py.isEmpty()) return false;

        String[] old = WORDS.get(py);
        if (old != null) {
            for (String x : old) if (x.equalsIgnoreCase(w)) return false;   // 已有，不重复
        }
        if (!addWord(py, w, true)) return false;
        appendAutoDict(py, w);
        return true;
    }

    /** 追加写自造词文件（同拼音同词不重复） */
    private static void appendAutoDict(String py, String word) {
        if (appCtx == null) return;
        try {
            File dir = new File(appCtx.getFilesDir(), "dicts");
            if (!dir.exists()) dir.mkdirs();
            appendAutoLine(new File(dir, AUTO_DICT), py, word);
        } catch (Throwable t) {
            log("自造词写入失败: " + t);
        }
    }

    /** 追加一行「拼音\t词」，已存在则不写；返回是否真的写入 */
    static boolean appendAutoLine(File f, String py, String word) throws Exception {
        if (f.exists()) {
            for (String line : readLines(new FileInputStream(f))) {
                String[] c = line.trim().split("\t");
                if (c.length >= 2 && c[0].equals(py) && c[1].equalsIgnoreCase(word)) return false;
            }
        }
        File parent = f.getParentFile();
        if (parent != null && !parent.exists()) parent.mkdirs();
        FileOutputStream fos = new FileOutputStream(f, true);
        try {
            fos.write((py + "\t" + word + "\n").getBytes("UTF-8"));
        } finally {
            fos.close();
        }
        return true;
    }

    /** 读自造词文件，每项 {词, 拼音}，按写入顺序 */
    static List<String[]> readAutoLines(File f) throws Exception {
        List<String[]> out = new ArrayList<>();
        if (!f.exists()) return out;
        for (String line : readLines(new FileInputStream(f))) {
            String t = line.trim();
            if (t.isEmpty() || t.charAt(0) == '#') continue;
            String[] c = t.split("\t");
            if (c.length >= 2 && !c[0].isEmpty() && !c[1].isEmpty()) {
                out.add(new String[]{c[1], c[0]});
            }
        }
        return out;
    }

    /** 从文件里删掉某个词的所有行；返回是否真的删了 */
    static boolean rewriteWithout(File f, String word) throws Exception {
        if (!f.exists()) return false;
        List<String> keep = new ArrayList<>();
        boolean removed = false;
        for (String line : readLines(new FileInputStream(f))) {
            String t = line.trim();
            if (t.isEmpty()) continue;
            String[] c = t.split("\t");
            if (c.length >= 2 && c[1].equalsIgnoreCase(word)) { removed = true; continue; }
            keep.add(t);
        }
        if (removed) {
            FileOutputStream fos = new FileOutputStream(f, false);
            try {
                for (String k : keep) fos.write((k + "\n").getBytes("UTF-8"));
            } finally {
                fos.close();
            }
        }
        return removed;
    }

    /** 自造词列表，每项 {词, 拼音}，按写入顺序 */
    public static synchronized List<String[]> autoWords() {
        if (appCtx == null) return new ArrayList<>();
        try {
            File f = new File(new File(appCtx.getFilesDir(), "dicts"), AUTO_DICT);
            return readAutoLines(f);
        } catch (Throwable ignored) {
            return new ArrayList<>();
        }
    }

    public static int autoWordCount() { return autoWords().size(); }

    /** 删除自造词：文件删行 + 内存索引摘掉，立即生效 */
    public static synchronized boolean removeAutoWord(String word) {
        if (appCtx == null || word == null) return false;
        String w = word.trim();
        if (w.isEmpty()) return false;
        boolean removed = false;
        String py = null;
        try {
            File f = new File(new File(appCtx.getFilesDir(), "dicts"), AUTO_DICT);
            if (f.exists()) {
                for (String line : readLines(new FileInputStream(f))) {
                    String[] c = line.trim().split("\t");
                    if (c.length >= 2 && c[1].equalsIgnoreCase(w)) { py = c[0]; break; }
                }
            }
            removed = rewriteWithout(f, w);
            if (py == null) py = pinyinOf(w);
            if (py != null) unindexWord(py, w);
        } catch (Throwable t) {
            log("自造词删除失败: " + t);
        }
        return removed;
    }

    /** 从内存各索引里摘掉一个词（模糊索引留着空条目无副作用） */
    private static void unindexWord(String py, String word) {
        String[] arr = WORDS.get(py);
        if (arr != null) {
            List<String> keep = new ArrayList<>();
            for (String x : arr) if (!x.equalsIgnoreCase(word)) keep.add(x);
            if (keep.isEmpty()) WORDS.remove(py);
            else WORDS.put(py, keep.toArray(new String[0]));
        }
        List<String> abbrKeys = new ArrayList<>(ABBR.keySet());
        for (String k : abbrKeys) {
            String[] a = ABBR.get(k);
            if (a == null) continue;
            List<String> keep = new ArrayList<>();
            for (String x : a) if (!x.equalsIgnoreCase(word)) keep.add(x);
            if (keep.size() != a.length) {
                if (keep.isEmpty()) ABBR.remove(k);
                else ABBR.put(k, keep.toArray(new String[0]));
            }
        }
        List<Character> assocKeys = new ArrayList<>(ASSOC.keySet());
        for (Character k : assocKeys) {
            String[] a = ASSOC.get(k);
            if (a == null) continue;
            List<String> keep = new ArrayList<>();
            for (String x : a) if (!x.equalsIgnoreCase(word)) keep.add(x);
            if (keep.size() != a.length) {
                if (keep.isEmpty()) ASSOC.remove(k);
                else ASSOC.put(k, keep.toArray(new String[0]));
            }
        }
    }

    // ---------- 模糊开关 ----------
    public static synchronized void initFuzzy(Context ctx) {
        init(ctx);
        if (sp != null) {
            try { fuzzyEnabled = sp.getBoolean(SP_FUZZY, true); } catch (Throwable ignored) {}
        }
    }

    public static boolean isFuzzyEnabled() { return fuzzyEnabled; }

    public static synchronized void setFuzzy(Context ctx, boolean on) {
        fuzzyEnabled = on;
        init(ctx);
        if (sp != null) {
            try { sp.edit().putBoolean(SP_FUZZY, on).apply(); } catch (Throwable ignored) {}
        }
    }

    // =========================================================
    // 统计
    // =========================================================
    public static synchronized int size() { return SYLLABLES.size(); }

    public static synchronized int abbrGroups() { return ABBR.size(); }

    public static synchronized int wordBuckets() { return WORDS.size(); }

    public static synchronized int fuzzyGroups() { return GROUPS.size(); }

    public static synchronized String stats() {
        return "内置 " + builtinWords + " 词 · 导入 " + userWords + " 词 · 简拼 "
            + ABBR.size() + " 组 · 记忆 " + USER_HITS.size() + " 词";
    }

    private static void log(String msg) {
        try { Log.i(TAG, msg); } catch (Throwable ignored) {}
    }
}
