package com.casamila.ime.lib;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;

/**
 * 资料库：一个独立于拼音词库的「聊天情景资料」仓库。
 *
 * 设计要点（沿用既有风格）：
 *   1. 零新增第三方依赖：索引与消息都用 org.json，存到 getFilesDir()/libraries/。
 *   2. 全部 public 方法吞异常并返回安全值，绝不让设置页/键盘闪退
 *      （吸取 M3.9 静态正则在 Android ICU 上崩溃掐断中文链路的教训）。
 *   3. 不用 java.util.regex，解析聊天记录一律手写逐行扫描。
 *   4. 资料库与「聊天对象」的绑定有两种方式：
 *      - pkg：EditorInfo.packageName，例如 com.tencent.mm（按 App 粗分）
 *      - kw ：关键词，例如 "张三,老板,项目A"；命中用户正在输入的文字时优先切库
 *      Android 输入法拿不到联系人名，因此同一 App 内靠 kw 文本命中来区分对象。
 */
public final class ChatLibrary {
    private static final String TAG = "MeiyanLib";
    private static final String DIR = "libraries";
    private static final String INDEX = "index.json";
    private static final String SP = "casamila_library";
    private static final String K_ACTIVE = "active";
    private static final String K_AUTO = "auto";
    private static final String K_PREVIEW = "preview";
    /** M6.6：个性化资料库在融合上下文里的权重（0~100）；其余权重归基础语料库 */
    private static final String K_WEIGHT = "weight";
    /** 内置基础语料库的固定 id，不写进索引、不可删除 */
    public static final String BASE_ID = "base";
    private static final int DEFAULT_LIB_WEIGHT = 60;

    /** 单个资料库最多保存多少条消息，防止聊天记录把内部存储撑爆 */
    private static final int MAX_MSGS = 4000;
    /** 单条消息最多字符（截屏识别解析时也要按这个截断） */
    public static final int MAX_MSG_CHARS = 500;
    /** 导入文本最多字符 */
    private static final int MAX_IMPORT_CHARS = 2_000_000;

    private ChatLibrary() {}

    // ------------------------------------------------------------------
    // M6.6 内置基础语料库
    // 随 APK 打包、常驻、不可删除。用户没导入任何聊天记录时，情景预演靠它工作；
    // 导入的资料库不是替代它，而是按权重叠加：基础库打底，个人库修正语气与偏好。
    // 这里只放静态语料，不写文件、不联网，团队后续可整段替换 BASE_RULES。
    // ------------------------------------------------------------------
    private static final class BaseRule {
        final String kw;
        final String desc;
        final String[] samples;   // 中性 / 正面反应
        final String[] risks;     // M6.7：言语失误可能导致的负面反应，用于风险提醒
        BaseRule(String kw, String desc, String[] samples, String[] risks) {
            this.kw = kw;
            this.desc = desc;
            this.samples = samples;
            this.risks = risks;
        }
    }

    private static final BaseRule[] BASE_RULES = new BaseRule[] {
        new BaseRule("老板,领导,上司,经理,主管,张总,项目,汇报,方案,进度,评审,周报,总结",
            "职场汇报：对方看重结论和依据，常用追问数据、压缩范围、明确截止时间来回应。",
            new String[] {"追问：这个结论的数据依据是什么？", "认可：思路可以，按这个方向细化吧。",
                          "犹豫：时间有点紧，能先压缩一下范围吗？", "催促：下班前能给我一版吗？"},
            new String[] {"不满：这不是我要的，拿回去重做。", "冷淡：先放着吧，我忙完再说。",
                          "发火：说了半天一句重点都没有，你到底准备没准备？",
                          "翻脸：别的组都做完了就你拖，自己想想怎么交代。"}),
        new BaseRule("同事,协作,对接,排期,需求,联调,群里,会议,同步,负责",
            "同事协作：对方习惯先确认责任人与时间点，回复简短、偏执行。",
            new String[] {"认可：收到，我这边同步一下。", "追问：具体由谁来负责？",
                          "关心：会不会影响其他模块的排期？", "认可：行，那就这么定。"},
            new String[] {"不满：你这时候说，大家都被你带偏了。", "质疑：之前不是已经定过了吗？",
                          "生气：这点事推来推去，你到底想不想干？", "疏远：以后这种事别找我了。"}),
        new BaseRule("客户,甲方,报价,合同,交付,商务,上线,验收,方案确认",
            "客户商务：对方措辞礼貌但谨慎，会反复确认报价、交付时间与风险。",
            new String[] {"追问：报价明细能再发我一份吗？", "犹豫：我这边还要跟团队确认一下。",
                          "关心：交付时间会影响上线吗？", "认可：可以，就按这个来。"},
            new String[] {"拒绝：这个方案我们没法接受。", "不满：已经影响到我们的进度了。",
                          "发火：合同都快签了你还改，有没有一点专业？",
                          "警告：再这样我们要考虑换合作方了。"}),
        new BaseRule("妈,妈妈,爸,爸爸,父母,家人,家里,吃饭,回家,身体,照顾",
            "家人沟通：对方更关心你的状态和安全，常以叮嘱、追问回家时间回应。",
            new String[] {"关心：最近是不是太累了，注意休息。", "追问：周末回来吃饭吗？",
                          "认可：好，听你的安排。", "叮嘱：记得按时吃饭，别熬夜。"},
            new String[] {"失望：你多久没给家里打电话了？", "冷淡：嗯，随便你吧。",
                          "生气：你眼里还有这个家吗？", "翻脸：你忙你忙，以后别回来了。"}),
        new BaseRule("老婆,老公,女朋友,男朋友,对象,亲爱的,约会,纪念日,想你",
            "伴侣沟通：对方在意语气和情绪，容易调侃或追问你是不是有事。",
            new String[] {"关心：怎么突然这么正式呀？", "调侃：你是不是有什么事瞒着我？",
                          "认可：好呀，我陪你。", "追问：那我们几点见？"},
            new String[] {"冷淡：哦。", "失望：你根本没在听我说话。",
                          "发火：你每次都这样，我受够了！", "翻脸：那就这样吧，别联系了。"}),
        new BaseRule("朋友,哥们,同学,室友,兄弟,周末,聚一下,玩,喝酒,吃饭",
            "朋友之间：对方语气随意，常用调侃、爽快答应或改天再约回应。",
            new String[] {"调侃：行啊你，这么讲究。", "赞同：可以啊，我这边没问题。",
                          "追问：那具体什么时候去？", "拒绝：今天有点事，改天行吗？"},
            new String[] {"嘲讽：你可真行啊，放我鸽子。", "疏远：算了，不打扰你了。",
                          "生气：我等你两小时，你就一句忘了？", "翻脸：行，以后你的事别找我。"}),
        new BaseRule("约,见面,几点,什么时候,有空,时间,下午,明天,周末,定一下",
            "约时间：对方要么直接给时间，要么先看自己的安排，很少含糊答应。",
            new String[] {"追问：几点合适？", "认可：行，那就这么定。",
                          "犹豫：我看看安排，晚点回你。", "催促：你先定个时间呗。"},
            new String[] {"冷淡：再说吧。", "不满：每次都是临时通知，我很忙的。",
                          "生气：你到底有没有把我当回事？", "翻脸：不用约了，我没空。"}),
        new BaseRule("抱歉,对不起,不好意思,迟到,耽误,失误,我的错",
            "道歉解释：对方多数会先安抚，但也可能指出这次造成的影响。",
            new String[] {"关心：没事，别太在意。", "认可：能理解，下次注意就好。",
                          "反驳：这次确实有点影响。", "沉默：……（暂时没回）"},
            new String[] {"冷漠：没事。（已读不回）", "失望：你每次都这样说，然后照旧。",
                          "发火：道歉有用的话还要规则干嘛？", "翻脸：第几次了？不想再听解释。"}),
        new BaseRule("谢谢,感谢,辛苦,麻烦你,多亏,费心",
            "被感谢时：对方通常客气收回，关系亲近时会开玩笑。",
            new String[] {"认可：不客气，应该的。", "调侃：跟我还客气啥。",
                          "关心：你也要早点休息。", "赞同：小事，别放心上。"},
            new String[] {"嘲讽：谢什么谢，反正也指望不上你。", "冷淡：不用谢，应该的。",
                          "生气：说得好听，上次的事呢？", "疏远：别跟我客气，我们没那么熟。"}),
        new BaseRule("不行,没办法,拒绝,不方便,算了,不去了,去不了",
            "拒绝推脱：对方可能追问原因、表示遗憾，或翻旧账。",
            new String[] {"犹豫：那我再想想。", "追问：是有什么难处吗？",
                          "认可：行吧，听你的。", "反驳：之前不是这么说好的吗？"},
            new String[] {"翻脸：你这是什么意思？", "疏远：行，那以后就别找我了。",
                          "生气：帮你是情分不是本分，你倒好意思？", "警告：你再这样，以后别开口。"}),
        new BaseRule("快点,催,尽快,赶紧,很急,还没好,什么时候能,等着用",
            "被催促时：对方要么加快节奏，要么要求给个明确时间。",
            new String[] {"催促：我这边等着用呢。", "犹豫：再给我一点时间。",
                          "认可：马上，马上处理。", "反驳：别急，按顺序来。"},
            new String[] {"不耐烦：你当我闲着没事干？", "冷淡：急什么，排队。",
                          "发火：催什么催！我又不是只给你一个人干！", "翻脸：再催我就不做了。"}),
        new BaseRule("客服,售后,退款,订单,快递,投诉,维修,发票,退货",
            "售后沟通：对方会先索要凭证和订单信息，再给处理方案。",
            new String[] {"追问：请问具体是哪个订单？", "追问：能提供一下截图吗？",
                          "认可：已反馈，会尽快处理。", "拒绝：这个超出保修范围了。"},
            new String[] {"拒绝：很抱歉，不符合退货条件。", "不满：这是你第三次问同一个问题了。",
                          "发火：我说过了不能退，你听不懂吗？", "警告：再投诉就按流程走，别浪费时间。"}),
        // 最后一条是通用兜底：任何输入都能用，保证预演永不空手
        new BaseRule("",
            "通用日常沟通：对方常先确认细节，再说是否可行；语气偏中性、简短。",
            new String[] {"追问：能再具体说说吗？", "认可：好的，我知道了。",
                          "犹豫：我再想想，稍后回你。", "关心：你先忙，回头聊。"},
            new String[] {"冷淡：嗯。", "质疑：你这话是什么意思？",
                          "生气：你说话能不能过过脑子？", "疏远：算了，跟你聊不明白。"})
    };

    /** 是不是内置基础库 */
    public static boolean isBaseId(String id) { return BASE_ID.equals(id); }

    /** 基础库的元信息；不写索引，随时可取 */
    public static Lib baseLib() {
        Lib l = new Lib();
        l.id = BASE_ID;
        l.name = "基础语料库";
        l.kw = "通用";
        l.summary = "内置通用语料，覆盖职场、家人、伴侣、朋友、客户、邀约、道歉、催促、售后等日常场景；"
                + "每类都含「言语失误后的负面反应」，用于提醒风险。未导入聊天记录时独立工作；"
                + "导入后按权重与个人资料库融合。";
        int n = 0;
        for (BaseRule r : BASE_RULES) n += r.samples.length + r.risks.length;
        l.count = n;
        return l;
    }

    /**
     * 按命中分排序取前 limit 条基础规则。
     * M7.1：基础权重越高，允许带进提示词的语料类别越多（1~3 类），
     * 让权重真的能改变模型看到的内容量，而不是只改一句声明。
     */
    private static List<BaseRule> rankedRules(String text, int limit) {
        List<BaseRule> out = new ArrayList<>();
        String t = text == null ? "" : text;
        int n = BASE_RULES.length;
        int[] score = new int[n];
        boolean[] used = new boolean[n];
        for (int i = 0; i < n; i++) {
            if (BASE_RULES[i].kw.isEmpty()) continue;      // 兜底规则不参与打分
            score[i] = keywordScore(BASE_RULES[i].kw, t);
        }
        for (int k = 0; k < limit; k++) {
            int best = -1, bestScore = 0;
            for (int i = 0; i < n; i++) {
                if (used[i] || BASE_RULES[i].kw.isEmpty() || score[i] <= bestScore) continue;
                bestScore = score[i];
                best = i;
            }
            if (best < 0) break;
            used[best] = true;
            out.add(BASE_RULES[best]);
        }
        if (out.isEmpty()) out.add(BASE_RULES[n - 1]);      // 通用兜底，永远不空手
        return out;
    }

    /** 基础语料库的情景底稿 */
    public static String baseSummary(String text) {
        return baseSummary(text, 2);
    }

    private static String baseSummary(String text, int ruleLimit) {
        StringBuilder sb = new StringBuilder("通用沟通底稿（内置）：\n");
        for (BaseRule r : rankedRules(text, ruleLimit)) {
            sb.append('·').append(r.desc).append('\n');
            if (r.risks.length > 0) sb.append("·风险提醒：这句话若说得不合适，对方可能").append(r.risks[0]).append('\n');
        }
        String s = sb.toString();
        return s.length() > 1500 ? s.substring(0, 1500) : s;
    }

    /** 把基础语料样本伪装成会话片段，便于和真实聊天记录一起送进模型 */
    public static String baseExcerpt(String text, int maxChars) {
        return baseExcerpt(text, maxChars, 2);
    }

    private static String baseExcerpt(String text, int maxChars, int ruleLimit) {
        List<BaseRule> pick = rankedRules(text, ruleLimit);
        StringBuilder sb = new StringBuilder("常见反应样本（对方）：\n");
        for (BaseRule r : pick) {
            for (String sample : r.samples) sb.append("对方：").append(sample).append('\n');
        }
        sb.append("言语失误后的负面反应（必须至少体现一条）：\n");
        for (BaseRule r : pick) {
            for (String risk : r.risks) sb.append("对方：").append(risk).append('\n');
        }
        if (sb.length() > maxChars) sb.setLength(maxChars);
        return sb.toString();
    }

    /** 个性化资料库的融合权重（0~100），剩余权重归基础语料库 */
    public static int libWeight(Context c) {
        try {
            int w = sp(c).getInt(K_WEIGHT, DEFAULT_LIB_WEIGHT);
            return w < 0 ? 0 : (w > 100 ? 100 : w);
        } catch (Throwable t) { return DEFAULT_LIB_WEIGHT; }
    }

    public static void setLibWeight(Context c, int weight) {
        int w = weight < 0 ? 0 : (weight > 100 ? 100 : weight);
        try { sp(c).edit().putInt(K_WEIGHT, w).apply(); } catch (Throwable ignored) {}
    }

    /** 一次预演要用的全部上下文：基础库 + 个人库 + 权重 */
    public static final class PromptContext {
        public String baseSummary = "";
        public String baseExcerpt = "";
        public String libSummary = "";
        public String libExcerpt = "";
        public int baseWeight = 100;
        public int libWeight = 0;
        public boolean hasLib = false;
        public String label = "基础语料库";
    }

    /**
     * 组装加权上下文；没有导入资料库时 hasLib=false、基础库权重 100。
     *
     * M7.1：权重不再只是提示词里的一句「权重 60%」声明——那样模型其实没有可操作的手柄。
     * 现在权重直接决定两路语料占的篇幅预算：
     *   基础权重高 → 通用样本给足，个人库只留少量修正；
     *   个人权重高 → 多塞这个对象的真实原话，基础样本压到最低限度。
     * 这样调滑块是能看见效果变化的，而不是心理安慰。
     */
    public static PromptContext promptContext(Context c, String id, String myText) {
        PromptContext p = new PromptContext();
        String text = myText == null ? "" : myText.trim();
        p.hasLib = !isBaseId(id) && get(c, id) != null;

        Lib l = p.hasLib ? get(c, id) : null;
        if (p.hasLib) {
            p.libWeight = libWeight(c);
            p.baseWeight = 100 - p.libWeight;
            p.label = l == null ? "资料库" : l.label();
        }

        // 篇幅预算：基础 900~3000 字，个人 400~3000 字
        int baseBudget = 900 + (2100 * p.baseWeight) / 100;
        int libBudget = 400 + (2600 * p.libWeight) / 100;
        // 语料类别数 1~3、取几条历史 6~24：权重同时决定"看多宽"和"看多深"，
        // 只调字数预算是没用的——库里内容再多，条数不放开也取不到。
        int baseRules = 1 + (2 * p.baseWeight + 50) / 100;
        int libMsgs = 6 + (18 * p.libWeight) / 100;

        p.baseSummary = baseSummary(text, baseRules);
        p.baseExcerpt = baseExcerpt(text, baseBudget, baseRules);
        if (p.hasLib) {
            // 没做过 AI 分析时用本地统计画像兜底，别让资料库只剩几行原文在起作用
            String sum = l == null ? "" : l.summary;
            if (sum == null || sum.trim().isEmpty()) sum = localProfile(c, id);
            p.libSummary = clipHead(sum, 500 + (1500 * p.libWeight) / 100);
            p.libExcerpt = excerptFor(c, id, text, libBudget, libMsgs);
        }
        return p;
    }

    /**
     * 本地「说话习惯」画像：没做过 AI 分析时的兜底，让资料库导入即生效。
     *
     * 很多人导完聊天记录不会再去点「AI 分析」，此时 libSummary 是空的，
     * 资料库就只剩几行原文在起作用。这里用纯统计给一段确定性的画像：
     * 对方平均说多长、问句比例、常不常用感叹号、高频口头语。
     * 这些话模型一看就懂，比空着强得多，而且零成本、不联网。
     */
    public static String localProfile(Context c, String id) {
        List<Msg> all = messages(c, id);
        if (all.isEmpty()) return "";
        try {
            int otherCount = 0, otherChars = 0, questions = 0, exclaims = 0;
            java.util.HashMap<String, Integer> freq = new java.util.HashMap<>();
            for (Msg m : all) {
                if (m == null || m.text == null || !"other".equals(m.role)) continue;
                String t = m.text.trim();
                if (t.isEmpty()) continue;
                otherCount++;
                otherChars += t.length();
                if (t.endsWith("？") || t.endsWith("?")) questions++;
                if (t.endsWith("！") || t.endsWith("!")) exclaims++;
                if (t.length() >= 2 && t.length() <= 8) {
                    Integer v = freq.get(t);
                    freq.put(t, v == null ? 1 : v + 1);
                }
            }
            if (otherCount == 0) return "";
            int avg = Math.round(otherChars / (float) otherCount);
            StringBuilder sb = new StringBuilder("说话习惯（本地统计，未经 AI 分析）：");
            sb.append("对方共 ").append(otherCount).append(" 条，平均每条 ").append(avg).append(" 字");
            if (avg <= 8) sb.append("，说话很短");
            else if (avg >= 20) sb.append("，习惯一次说一大段");
            int qr = questions * 100 / otherCount;
            int er = exclaims * 100 / otherCount;
            if (qr >= 15) sb.append("；").append(qr).append("% 是问句，爱追问");
            if (er >= 5) sb.append("；").append(er).append("% 带感叹号，情绪外露");
            // 高频短语：出现 2 次以上、按次数取前 3
            List<String> tops = new ArrayList<>();
            for (int i = 0; i < 3; i++) {
                String best = null;
                int bestN = 1;
                for (java.util.Map.Entry<String, Integer> e : freq.entrySet()) {
                    if (e.getValue() <= bestN) continue;
                    if (tops.contains(e.getKey())) continue;
                    bestN = e.getValue();
                    best = e.getKey();
                }
                if (best == null) break;
                tops.add(best);
            }
            if (!tops.isEmpty()) {
                sb.append("；口头语：");
                for (int i = 0; i < tops.size(); i++) {
                    if (i > 0) sb.append("、");
                    sb.append("「").append(tops.get(i)).append("」");
                }
            }
            sb.append("。");
            return sb.toString();
        } catch (Throwable t) {
            return "";
        }
    }

    /** 从头截断到不超过 max 字，尽量在行末断开，避免把一句话切成半截 */
    private static String clipHead(String s, int max) {
        if (s == null) return "";
        String t = s.trim();
        if (t.length() <= max) return t;
        int cut = t.lastIndexOf('\n', max);
        return cut > max / 2 ? t.substring(0, cut) : t.substring(0, max);
    }

    /**
     * 无网络 / 未配置 Key 时的本地预测。
     *
     * M7.2：实现整体挪到 LocalPredictor —— 原来是「固定样本池 + 取模挑一条」，
     * 同一个输入永远同一句话，而且样本是通用语料，换谁来问都成立，等于没预测。
     * 现在改为「意图识别 + 对方画像 + 历史配对检索 + 模板合成 + 排序」，
     * 输出格式与 AI 完全一致（「类型：内容」），调用方不需要改。
     */
    public static String[] localPredict(Context c, String id, String myText) {
        return LocalPredictor.predict(c, id, myText);
    }

    /** 资料库元信息 */
    public static final class Lib {
        public String id = "";
        public String name = "";
        public String pkg = "";
        public String kw = "";
        public String summary = "";
        public int count = 0;
        public long created = 0L;
        public long updated = 0L;

        public String label() {
            return name == null || name.isEmpty() ? "未命名资料库" : name;
        }
    }

    /** 一条聊天消息：role = me / other / sys */
    public static final class Msg {
        public String role = "sys";
        public String text = "";
        public long time = 0L;
        public Msg() {}
        public Msg(String role, String text, long time) {
            this.role = role;
            this.text = text;
            this.time = time;
        }
    }

    // ------------------------------------------------------------------
    // 基础存取
    // ------------------------------------------------------------------
    private static SharedPreferences sp(Context c) {
        return c.getApplicationContext().getSharedPreferences(SP, Context.MODE_PRIVATE);
    }

    private static File dir(Context c) {
        File d = new File(c.getApplicationContext().getFilesDir(), DIR);
        if (!d.exists()) { try { d.mkdirs(); } catch (Throwable ignored) {} }
        return d;
    }

    private static File indexFile(Context c) { return new File(dir(c), INDEX); }
    private static File libFile(Context c, String id) {
        return new File(dir(c), sanitizeId(id) + ".json");
    }

    /** 文件名安全化：只留字母数字下划线和中划线，防止路径穿越 */
    private static String sanitizeId(String id) {
        if (id == null) return "";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < id.length() && sb.length() < 40; i++) {
            char ch = id.charAt(i);
            if ((ch >= 'a' && ch <= 'z') || (ch >= 'A' && ch <= 'Z')
                    || (ch >= '0' && ch <= '9') || ch == '_' || ch == '-') sb.append(ch);
        }
        return sb.toString();
    }

    private static String readFile(File f, int maxChars) {
        if (f == null || !f.exists()) return "";
        StringBuilder sb = new StringBuilder();
        try (BufferedReader br = new BufferedReader(
                new InputStreamReader(new FileInputStream(f), "UTF-8"), 8192)) {
            String line;
            while ((line = br.readLine()) != null) {
                sb.append(line).append('\n');
                if (sb.length() >= maxChars) break;
            }
        } catch (Throwable ignored) {}
        return sb.toString();
    }

    private static void writeFile(File f, String text) {
        if (f == null) return;
        try {
            File tmp = new File(f.getParentFile(), f.getName() + ".tmp");
            try (FileOutputStream fos = new FileOutputStream(tmp)) {
                fos.write(text.getBytes("UTF-8"));
                fos.flush();
            }
            // renameTo 在部分机型会失败，失败时退化为直接写目标文件
            if (!tmp.renameTo(f)) {
                try (FileOutputStream fos = new FileOutputStream(f)) {
                    fos.write(text.getBytes("UTF-8"));
                }
            }
        } catch (Throwable ignored) {}
    }

    // ------------------------------------------------------------------
    // 索引（资料库清单）
    // ------------------------------------------------------------------
    public static void init(Context c) {
        try {
            dir(c);
            // 首次使用时建一个空索引，避免每次 list 都读不到文件
            if (!indexFile(c).exists()) writeFile(indexFile(c), "{\"libs\":[],\"active\":\"\"}");
        } catch (Throwable ignored) {}
    }

    private static JSONObject loadIndex(Context c) {
        try {
            String s = readFile(indexFile(c), 2_000_000);
            if (s.trim().isEmpty()) return new JSONObject();
            return new JSONObject(s);
        } catch (Throwable t) {
            return new JSONObject();
        }
    }

    private static void saveIndex(Context c, JSONObject idx) {
        try { writeFile(indexFile(c), idx.toString()); } catch (Throwable ignored) {}
    }

    private static JSONArray libsArray(JSONObject idx) {
        try {
            JSONArray a = idx.optJSONArray("libs");
            return a == null ? new JSONArray() : a;
        } catch (Throwable t) { return new JSONArray(); }
    }

    private static JSONObject libJson(Lib l) {
        JSONObject o = new JSONObject();
        try {
            o.put("id", l.id);
            o.put("name", l.name);
            o.put("pkg", l.pkg);
            o.put("kw", l.kw);
            o.put("summary", l.summary);
            o.put("count", l.count);
            o.put("created", l.created);
            o.put("updated", l.updated);
        } catch (Throwable ignored) {}
        return o;
    }

    private static Lib libFromJson(JSONObject o) {
        Lib l = new Lib();
        if (o == null) return l;
        try {
            l.id = o.optString("id", "");
            l.name = o.optString("name", "");
            l.pkg = o.optString("pkg", "");
            l.kw = o.optString("kw", "");
            l.summary = o.optString("summary", "");
            l.count = o.optInt("count", 0);
            l.created = o.optLong("created", 0L);
            l.updated = o.optLong("updated", 0L);
        } catch (Throwable ignored) {}
        return l;
    }

    /** 全部资料库，按创建时间从新到旧 */
    public static List<Lib> list(Context c) {
        List<Lib> out = new ArrayList<>();
        try {
            JSONArray arr = libsArray(loadIndex(c));
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o != null) out.add(libFromJson(o));
            }
            Collections.sort(out, new Comparator<Lib>() {
                @Override public int compare(Lib a, Lib b) {
                    return Long.compare(b.created, a.created);
                }
            });
        } catch (Throwable ignored) {}
        return out;
    }

    public static Lib get(Context c, String id) {
        if (isBaseId(id)) return baseLib();
        if (id == null || id.isEmpty()) return null;
        try {
            JSONArray arr = libsArray(loadIndex(c));
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o != null && id.equals(o.optString("id", ""))) return libFromJson(o);
            }
        } catch (Throwable ignored) {}
        return null;
    }

    public static Lib create(Context c, String name, String pkg, String kw) {
        Lib l = new Lib();
        l.id = "lib_" + System.currentTimeMillis() + "_" + (int) (Math.random() * 1000);
        l.name = name == null || name.trim().isEmpty() ? "新建资料库" : name.trim();
        l.pkg = pkg == null ? "" : pkg.trim();
        l.kw = kw == null ? "" : kw.trim();
        l.created = System.currentTimeMillis();
        l.updated = l.created;
        try {
            JSONObject idx = loadIndex(c);
            JSONArray arr = libsArray(idx);
            arr.put(libJson(l));
            idx.put("libs", arr);
            if (idx.optString("active", "").isEmpty()) idx.put("active", l.id);
            saveIndex(c, idx);
            writeFile(libFile(c, l.id), "{\"messages\":[]}");
        } catch (Throwable ignored) {}
        return l;
    }

    public static boolean rename(Context c, String id, String name) {
        if (id == null || id.isEmpty() || name == null || name.trim().isEmpty()) return false;
        try {
            JSONObject idx = loadIndex(c);
            JSONArray arr = libsArray(idx);
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o != null && id.equals(o.optString("id", ""))) {
                    o.put("name", name.trim().substring(0, Math.min(40, name.trim().length())));
                    o.put("updated", System.currentTimeMillis());
                    idx.put("libs", arr);
                    saveIndex(c, idx);
                    return true;
                }
            }
        } catch (Throwable ignored) {}
        return false;
    }

    /** 修改绑定的 App 包名与对象关键词 */
    public static boolean setBinding(Context c, String id, String pkg, String kw) {
        if (id == null || id.isEmpty()) return false;
        try {
            JSONObject idx = loadIndex(c);
            JSONArray arr = libsArray(idx);
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o != null && id.equals(o.optString("id", ""))) {
                    o.put("pkg", pkg == null ? "" : pkg.trim());
                    o.put("kw", kw == null ? "" : kw.trim());
                    o.put("updated", System.currentTimeMillis());
                    idx.put("libs", arr);
                    saveIndex(c, idx);
                    return true;
                }
            }
        } catch (Throwable ignored) {}
        return false;
    }

    public static boolean setSummary(Context c, String id, String summary) {
        if (id == null || id.isEmpty()) return false;
        try {
            JSONObject idx = loadIndex(c);
            JSONArray arr = libsArray(idx);
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o != null && id.equals(o.optString("id", ""))) {
                    String s = summary == null ? "" : summary.trim();
                    if (s.length() > 4000) s = s.substring(0, 4000);
                    o.put("summary", s);
                    o.put("updated", System.currentTimeMillis());
                    idx.put("libs", arr);
                    saveIndex(c, idx);
                    return true;
                }
            }
        } catch (Throwable ignored) {}
        return false;
    }

    public static boolean remove(Context c, String id) {
        if (id == null || id.isEmpty() || isBaseId(id)) return false;   // 基础语料库不可删除
        try {
            JSONObject idx = loadIndex(c);
            JSONArray arr = libsArray(idx);
            JSONArray kept = new JSONArray();
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o != null && id.equals(o.optString("id", ""))) continue;
                kept.put(o);
            }
            idx.put("libs", kept);
            if (id.equals(idx.optString("active", ""))) {
                idx.put("active", kept.length() > 0
                        ? kept.optJSONObject(0).optString("id", "") : "");
            }
            saveIndex(c, idx);
            File f = libFile(c, id);
            if (f.exists()) { try { f.delete(); } catch (Throwable ignored) {} }
            return true;
        } catch (Throwable ignored) {}
        return false;
    }

    // ------------------------------------------------------------------
    // 消息
    // ------------------------------------------------------------------
    private static JSONObject loadLib(Context c, String id) {
        try {
            String s = readFile(libFile(c, id), MAX_IMPORT_CHARS + 20000);
            if (s.trim().isEmpty()) return new JSONObject();
            return new JSONObject(s);
        } catch (Throwable t) { return new JSONObject(); }
    }

    public static List<Msg> messages(Context c, String id) {
        List<Msg> out = new ArrayList<>();
        if (id == null || id.isEmpty()) return out;
        try {
            JSONArray arr = loadLib(c, id).optJSONArray("messages");
            if (arr == null) return out;
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null) continue;
                Msg m = new Msg();
                m.role = o.optString("r", "sys");
                m.text = o.optString("t", "");
                m.time = o.optLong("ts", 0L);
                out.add(m);
            }
        } catch (Throwable ignored) {}
        return out;
    }

    public static int messageCount(Context c, String id) {
        return messages(c, id).size();
    }

    /** 追加消息；超出 MAX_MSGS 时丢掉最早的，只保留最近的一段会话 */
    public static boolean append(Context c, String id, List<Msg> add) {
        if (id == null || id.isEmpty() || add == null || add.isEmpty()) return false;
        try {
            List<Msg> all = messages(c, id);
            for (Msg m : add) {
                if (m == null || m.text == null) continue;
                String t = m.text.trim();
                if (t.isEmpty()) continue;
                if (t.length() > MAX_MSG_CHARS) t = t.substring(0, MAX_MSG_CHARS);
                all.add(new Msg(m.role, t, m.time == 0 ? System.currentTimeMillis() : m.time));
            }
            while (all.size() > MAX_MSGS) all.remove(0);

            JSONArray arr = new JSONArray();
            for (Msg m : all) {
                arr.put(new JSONObject()
                        .put("r", m.role)
                        .put("t", m.text)
                        .put("ts", m.time));
            }
            JSONObject data = loadLib(c, id);
            data.put("messages", arr);
            writeFile(libFile(c, id), data.toString());

            // 同步索引里的条数
            JSONObject idx = loadIndex(c);
            JSONArray libs = libsArray(idx);
            for (int i = 0; i < libs.length(); i++) {
                JSONObject o = libs.optJSONObject(i);
                if (o != null && id.equals(o.optString("id", ""))) {
                    o.put("count", all.size());
                    o.put("updated", System.currentTimeMillis());
                    break;
                }
            }
            idx.put("libs", libs);
            saveIndex(c, idx);
            return true;
        } catch (Throwable ignored) {}
        return false;
    }

    /** 清空某个资料库的全部记录，资料库本身保留（base 不可清空） */
    public static boolean clear(Context c, String id) {
        if (id == null || id.isEmpty() || isBaseId(id)) return false;
        try {
            JSONObject data = loadLib(c, id);
            data.put("messages", new JSONArray());
            writeFile(libFile(c, id), data.toString());
            JSONObject idx = loadIndex(c);
            JSONArray libs = libsArray(idx);
            for (int i = 0; i < libs.length(); i++) {
                JSONObject o = libs.optJSONObject(i);
                if (o != null && id.equals(o.optString("id", ""))) {
                    o.put("count", 0);
                    o.put("updated", System.currentTimeMillis());
                    break;
                }
            }
            idx.put("libs", libs);
            saveIndex(c, idx);
            return true;
        } catch (Throwable ignored) {}
        return false;
    }

    /** 取最近 n 条，用于拼给大模型的会话片段 */
    public static List<Msg> recent(Context c, String id, int n) {
        List<Msg> all = messages(c, id);
        if (n <= 0 || all.size() <= n) return all;
        return new ArrayList<>(all.subList(all.size() - n, all.size()));
    }

    /**
     * M7.1 去重追加：截屏识别常常一次导入同一段聊天的多张截图（内容重叠），
     * 直接 append 会让资料库塞满重复消息，把真正有效的最新内容挤掉。
     * 这里只跟「最后 60 条 + 本批已收」比对，重复的整条跳过，返回真正新增的条数。
     */
    public static int appendDedup(Context c, String id, List<Msg> add) {
        if (id == null || id.isEmpty() || add == null || add.isEmpty()) return 0;
        try {
            List<Msg> all = messages(c, id);
            int from = Math.max(0, all.size() - 60);
            List<Msg> fresh = new ArrayList<>();
            int added = 0;
            for (Msg m : add) {
                if (m == null || m.text == null) continue;
                String t = m.text.trim();
                if (t.isEmpty()) continue;
                String role = m.role == null ? "sys" : m.role;
                boolean dup = false;
                for (int i = from; i < all.size(); i++) {
                    Msg o = all.get(i);
                    if (t.equals(o.text) && role.equals(o.role)) { dup = true; break; }
                }
                if (!dup) {
                    for (Msg f : fresh) {
                        if (t.equals(f.text) && role.equals(f.role)) { dup = true; break; }
                    }
                }
                if (dup) continue;
                fresh.add(new Msg(role, t, m.time));
                added++;
            }
            if (fresh.isEmpty()) return 0;
            append(c, id, fresh);
            return added;
        } catch (Throwable t) { return 0; }
    }

    /**
     * M7.1 相关性取片：预演要用的是「跟当前这句话有关」的历史，而不是无脑最近 N 条。
     *
     * 做法（不引入分词库）：
     *   1. 最近 1/2 的槽位固定留给最新消息，保证时间线连贯、语气是当下的；
     *   2. 剩下的槽位用「2 字滑窗重叠」在历史里挑分最高的几条——中文双字组合足以
     *      把「方案/预算/明天」这类话题词对上，不需要 jieba；
     *   3. 全部按时间顺序拼回去，超长从最旧的开始丢。
     *
     * 效果：资料库塞了几百条之后，预演仍然能捞到跟当前话题相关的旧对话，
     * 而不是被一堆「嗯」「好的」占满上下文。
     */
    public static String excerptFor(Context c, String id, String myText, int maxChars, int maxMsgs) {
        if (isBaseId(id)) return baseExcerpt(myText, maxChars);
        List<Msg> all = messages(c, id);
        if (all.isEmpty()) return "";
        try {
            int slots = Math.max(2, maxMsgs);
            int keepRecent = Math.max(2, (slots + 1) / 2);
            // 自适应：最近这几条如果跟当前这句话一点都不沾（比如刚在聊晚饭），
            // 就只留 2 条保证时间线，其余槽位全给相关性召回。
            // 固定五五开在「最近在聊别的」这种最常见的场景下会浪费一半上下文。
            if (slots >= 6 && myText != null) {
                int recentHits = 0;
                for (int i = Math.max(0, all.size() - keepRecent); i < all.size(); i++) {
                    recentHits += bigramScore(myText, all.get(i).text);
                }
                if (recentHits == 0) keepRecent = 2;
            }
            int keepRel = slots - keepRecent;
            boolean[] pick = new boolean[all.size()];
            // 已选中的原文，用于 O(1) 去重：库里几千条时不能再做 O(n²) 字符串比对
            java.util.HashSet<String> pickedTexts = new java.util.HashSet<>();
            int start = Math.max(0, all.size() - keepRecent);
            for (int i = start; i < all.size(); i++) {
                pick[i] = true;
                pickedTexts.add(all.get(i).text);
            }

            if (keepRel > 0 && myText != null && myText.trim().length() >= 2) {
                int[] score = new int[all.size()];
                for (int i = 0; i < all.size(); i++) {
                    if (pick[i]) continue;
                    score[i] = bigramScore(myText, all.get(i).text);
                }
                for (int k = 0; k < keepRel; k++) {
                    int best = -1, bestScore = 0;
                    for (int i = 0; i < all.size(); i++) {
                        if (pick[i] || score[i] <= bestScore) continue;
                        // 同一句话在库里重复出现时不要连刷进去，否则 20 行里 3 行是同一句
                        if (pickedTexts.contains(all.get(i).text)) continue;
                        bestScore = score[i];
                        best = i;
                    }
                    if (best < 0) break;
                    pick[best] = true;
                    pickedTexts.add(all.get(best).text);
                }
            }

            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < all.size(); i++) {
                if (!pick[i]) continue;
                Msg m = all.get(i);
                String who = "other".equals(m.role) ? "对方" : ("me".equals(m.role) ? "我" : "");
                String line = who.isEmpty() ? m.text : (who + "：" + m.text);
                sb.append(line).append('\n');
            }
            if (sb.length() > maxChars) {
                // 超长从最旧的一行开始丢，保证最新对话完整
                int cut = sb.length() - maxChars;
                int nl = sb.indexOf("\n", cut);
                return nl >= 0 ? sb.substring(nl + 1) : sb.substring(cut);
            }
            return sb.toString();
        } catch (Throwable t) {
            return excerpt(c, id, maxChars, maxMsgs);
        }
    }



    /**
     * 无信息量的回复：只占槽位、不提供任何语气线索。
     * 短于此长度且是这些词的，直接跳过（"好的" 4 字以内）。
     */
    static boolean isLowValue(String t) {
        if (t == null) return true;
        String s = t.trim();
        if (s.isEmpty()) return true;
        if (s.length() >= 6) return false;
        return s.equals("嗯") || s.equals("嗯嗯") || s.equals("哦") || s.equals("噢")
                || s.equals("好") || s.equals("好的") || s.equals("好吧") || s.equals("行")
                || s.equals("行吧") || s.equals("在") || s.equals("在的") || s.equals("收到")
                || s.equalsIgnoreCase("ok") || s.equalsIgnoreCase("okay")
                || s.equals("？") || s.equals("?") || s.equals("。") || s.equals("...")
                || s.equals("[图片]") || s.equals("[表情]") || s.equals("[语音]");
    }

    /** 中文双字滑窗命中数：query 的每个双字组合在 text 里出现就 +1 */
    private static int bigramScore(String query, String text) {
        if (query == null || text == null) return 0;
        String q = query.trim();
        String t = text;
        int score = 0;
        for (int i = 0; i + 1 < q.length(); i++) {
            char a = q.charAt(i), b = q.charAt(i + 1);
            if (!isHan(a) || !isHan(b)) continue;   // 只看汉字，避免英文/数字噪声
            if (t.indexOf(q.substring(i, i + 2)) >= 0) score++;
        }
        return score;
    }

    private static boolean isHan(char c) {
        return c >= 0x4E00 && c <= 0x9FFF;
    }
    /** 把最近若干条拼成可读文本；maxChars 控制长度 */
    public static String excerpt(Context c, String id, int maxChars, int maxMsgs) {
        if (isBaseId(id)) return baseExcerpt("", maxChars);
        StringBuilder sb = new StringBuilder();
        try {
            List<Msg> list = recent(c, id, maxMsgs);
            for (Msg m : list) {
                String who = "other".equals(m.role) ? "对方" : ("me".equals(m.role) ? "我" : "");
                String line = who.isEmpty() ? m.text : (who + "：" + m.text);
                sb.append(line).append('\n');
                if (sb.length() >= maxChars) break;
            }
            if (sb.length() > maxChars) sb.setLength(maxChars);
        } catch (Throwable ignored) {}
        return sb.toString();
    }

    // ------------------------------------------------------------------
    // 自动切库 / 预演开关
    // ------------------------------------------------------------------
    public static String activeId(Context c) {
        String id = sp(c).getString(K_ACTIVE, "");
        if (isBaseId(id)) return BASE_ID;
        List<Lib> libs = list(c);
        if (id != null && !id.isEmpty()) {
            for (Lib l : libs) if (l.id.equals(id)) return id;
        }
        return libs.isEmpty() ? "" : libs.get(0).id;
    }

    public static boolean setActiveId(Context c, String id) {
        try { sp(c).edit().putString(K_ACTIVE, id == null ? "" : id).apply(); return true; }
        catch (Throwable t) { return false; }
    }

    public static boolean isAuto(Context c) {
        try { return sp(c).getBoolean(K_AUTO, false); }
        catch (Throwable t) { return false; }
    }

    public static void setAuto(Context c, boolean on) {
        try { sp(c).edit().putBoolean(K_AUTO, on).apply(); } catch (Throwable ignored) {}
    }

    public static boolean isPreview(Context c) {
        try { return sp(c).getBoolean(K_PREVIEW, true); }
        catch (Throwable t) { return true; }
    }

    public static void setPreview(Context c, boolean on) {
        try { sp(c).edit().putBoolean(K_PREVIEW, on).apply(); } catch (Throwable ignored) {}
    }

    /**
     * 根据当前输入框所在 App 与用户正在输入的文字，决定使用哪个资料库。
     * 优先级：关键词命中 > App 包名命中 > 手动指定的默认库。
     * M6.6：没有导入资料库时回落到内置基础语料库，永远不返回空串，
     *       因此"没上传聊天记录"不会再让预演失效。
     *
     * @param pkg        当前输入框的 packageName，可为 null
     * @param contextText 光标前的文字（用于关键词命中），可为 null
     * @return 资料库 id（可能是 BASE_ID）
     */
    public static String resolve(Context c, String pkg, String contextText) {
        List<Lib> libs = list(c);
        String fallback = activeId(c);
        if (fallback.isEmpty()) fallback = libs.isEmpty() ? BASE_ID : libs.get(0).id;
        if (!isAuto(c)) return fallback;

        try {
            String text = contextText == null ? "" : contextText;
            if (!text.isEmpty()) {
                Lib best = null;
                int bestScore = 0;
                for (Lib l : libs) {
                    int score = keywordScore(l.kw, text);
                    if (score > bestScore) { bestScore = score; best = l; }
                }
                if (best != null) return best.id;
            }
            if (pkg != null && !pkg.trim().isEmpty()) {
                String p = pkg.trim();
                for (Lib l : libs) {
                    if (!l.pkg.isEmpty() && p.equals(l.pkg)) return l.id;
                }
            }
        } catch (Throwable ignored) {}
        return fallback;
    }

    /** 关键词命中打分：命中越多、词越长，分越高。纯 indexOf，不用正则。 */
    private static int keywordScore(String kw, String text) {
        if (kw == null || kw.isEmpty() || text == null) return 0;
        int score = 0;
        // 兼容中英文逗号、空格、顿号分隔
        StringBuilder token = new StringBuilder();
        for (int i = 0; i <= kw.length(); i++) {
            char ch = i == kw.length() ? ',' : kw.charAt(i);
            boolean sep = ch == ',' || ch == '，' || ch == ' ' || ch == '、' || ch == ';';
            if (sep) {
                String t = token.toString().trim();
                token.setLength(0);
                if (t.length() >= 1 && text.indexOf(t) >= 0) {
                    score += 10 + Math.min(20, t.length() * 2);
                }
            } else {
                token.append(ch);
            }
        }
        return score;
    }

    /**
     * 把用户上传的聊天记录文本解析成消息列表。
     * 支持常见导出的几种行首：
     *   「我：内容」「对方：内容」
     *   「张三 2024-01-01 12:00:00」下一行是内容
     *   「2024-01-01 12:00 张三：内容」
     * 解析不出来时退化为按行交替（我/对方）。
     */
    public static List<Msg> parseChatText(String text) {
        List<Msg> out = new ArrayList<>();
        if (text == null || text.trim().isEmpty()) return out;
        String src = text;
        if (src.length() > MAX_IMPORT_CHARS) src = src.substring(0, MAX_IMPORT_CHARS);
        try {
            String[] lines = src.split("\n");
            String pendingSpeaker = "";
            boolean pendingIsMe = false;
            boolean lastWasHeader = false;

            for (String raw : lines) {
                String line = raw == null ? "" : raw.trim();
                if (line.isEmpty()) continue;

                int colon = lastColon(line);
                Header h = (colon >= 0) ? parseHeader(line, colon) : null;

                if (h != null && h.timeLike) {
                    // 冒号前是数字 => 冒号属于时间（如 12:00:00），这行只是 speaker，正文在下一行；
                    // 否则是「2024-01-01 12:00 张三：内容」这种同一行就带正文的格式。
                    boolean colonInTime = colon > 0
                            && Character.isDigit(line.charAt(colon - 1));
                    String body = colonInTime ? "" : line.substring(colon + 1).trim();
                    if (!body.isEmpty()) {
                        out.add(new Msg(h.me ? "me" : "other", body, 0L));
                        lastWasHeader = false;
                        pendingSpeaker = "";
                    } else {
                        pendingSpeaker = h.name;
                        pendingIsMe = h.me;
                        lastWasHeader = true;
                    }
                    continue;
                }
                if (h != null && h.name.length() >= 1 && h.name.length() <= 16 && !h.timeLike) {
                    // 形如「我：内容」「张三：内容」
                    String body = line.substring(colon + 1).trim();
                    if (body.isEmpty()) {
                        pendingSpeaker = h.name;
                        pendingIsMe = h.me;
                        lastWasHeader = true;
                    } else {
                        out.add(new Msg(h.me ? "me" : "other", body, 0L));
                        lastWasHeader = false;
                    }
                    continue;
                }
                if (lastWasHeader && !pendingSpeaker.isEmpty()) {
                    out.add(new Msg(pendingIsMe ? "me" : "other", line, 0L));
                    lastWasHeader = false;
                    pendingSpeaker = "";
                    continue;
                }
                // 兜底：普通一行文字，按「我 / 对方」交替
                String who = (out.size() % 2 == 0) ? "me" : "other";
                out.add(new Msg(who, line, 0L));
            }
        } catch (Throwable ignored) {}
        if (out.size() > MAX_MSGS) {
            return new ArrayList<>(out.subList(out.size() - MAX_MSGS, out.size()));
        }
        return out;
    }

    /** 找最后一个冒号（兼容全角），手写扫描 */
    private static int lastColon(String s) {
        int idx = -1;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == ':' || c == '：') idx = i;
        }
        return idx;
    }

    private static final class Header {
        String name = "";
        boolean me = false;
        boolean timeLike = false;
    }

    private static Header parseHeader(String line, int colon) {
        Header h = new Header();
        String head = line.substring(0, colon).trim();
        if (head.isEmpty()) return h;
        //「我」/「me」/「自己」都算我方；其余按对方处理
        h.me = head.equals("我") || head.equalsIgnoreCase("me")
                || head.equals("自己") || head.equals("本人");
        // 统计数字与横杠，像时间/日期的头部就当成 speaker 行
        int digits = 0, dashes = 0, colons = 0;
        for (int i = 0; i < head.length(); i++) {
            char c = head.charAt(i);
            if (c >= '0' && c <= '9') digits++;
            else if (c == '-' || c == '/' || c == '年' || c == '月' || c == '日') dashes++;
            else if (c == ':' || c == '：') colons++;
        }
        h.timeLike = digits >= 4 && (dashes >= 2 || colons >= 1);
        if (h.timeLike) {
            // 去掉日期时间，剩下的当名字，例如「张三 2024-01-01 12:00:00」
            StringBuilder nm = new StringBuilder();
            for (int i = 0; i < head.length(); i++) {
                char c = head.charAt(i);
                if (!(c >= '0' && c <= '9') && c != '-' && c != '/' && c != ':'
                        && c != '：' && c != ' ' && c != '年' && c != '月' && c != '日') {
                    nm.append(c);
                }
            }
            h.name = nm.toString().trim();
            if (h.name.isEmpty()) h.name = "对方";
            h.me = h.name.equals("我") || h.name.equalsIgnoreCase("me");
        } else {
            h.name = head;
        }
        return h;
    }

    /** 诊断文本，设置页展示用 */
    public static String describe(Context c) {
        List<Lib> libs = list(c);
        int w = libWeight(c);
        StringBuilder sb = new StringBuilder();
        sb.append("● 基础语料库（内置）· ").append(baseLib().count).append(" 条通用样本 · 权重 ")
          .append(100 - w).append("%\n");
        if (libs.isEmpty()) {
            sb.append("尚未导入聊天记录，预演目前只使用基础语料库。");
            return sb.toString();
        }
        sb.append("共 ").append(libs.size()).append(" 个导入资料库 · 融合权重 ").append(w).append("%\n");
        String act = activeId(c);
        for (Lib l : libs) {
            sb.append(l.id.equals(act) ? "● " : "○ ");
            sb.append(l.label()).append(" · ").append(l.count).append(" 条");
            if (!l.pkg.isEmpty()) sb.append(" · App:").append(l.pkg);
            if (!l.kw.isEmpty()) sb.append(" · 关键词:").append(l.kw);
            if (!l.summary.isEmpty()) {
                String s = l.summary.length() > 40 ? l.summary.substring(0, 40) + "…" : l.summary;
                sb.append("\n   ").append(s.replace('\n', ' '));
            }
            sb.append('\n');
        }
        return sb.toString();
    }
}
