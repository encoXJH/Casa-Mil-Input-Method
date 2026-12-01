package com.casamila.ime.lib;

import android.content.Context;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;

/**
 * M7.2 本地预演引擎：不联网，但要「像真的」。
 *
 * 为什么重写：M7.1 的 localPredict 只是从固定样本池里按取模挑一条，
 * 同一个输入永远同一句话，而且样本是通用语料——「追问：这个结论的数据依据是什么？」
 * 换谁来问都成立，等于没预测。用户看到的就是一堆模板。
 *
 * 这一版按大模型的推理链路拆成四步，全部在本地跑：
 *
 *   ① 读懂我这句话      analyze()  : 意图（拖延/拒绝/道歉/承诺…）+ 风险（无期限拖延、空口承诺…）
 *   ② 摸清对方这个人    personaOf() : 平均句长、问句率、感叹号率、负面词率、口头语
 *   ③ 找历史相似场景    fromPairs(): 资料库里「我说过类似的话 → 对方当时怎么回」的配对检索
 *   ④ 合成并排序         pick()     : 真实原话优先，模板补足；有风险时风险排第一
 *
 * 其中 ③ 是最接近 AI 的一环：对方的真实回复就是 ground truth，
 * 比任何模板都准。只有检索不到相似场景时，才退回 ④ 的模板合成。
 *
 * 输出格式与 DeepSeekClient.predictReactions 完全一致：「类型：内容」。
 */
public final class LocalPredictor {

    private LocalPredictor() {}

    /** 一次预演最多给几条 */
    private static final int MAX_ITEMS = 3;
    /** 配对检索只看最近多少条（太老的对话语境早已翻篇） */
    private static final int PAIR_WINDOW = 400;
    /**
     * 配对检索的相似度门槛。
     * 8 分太高：中文同义不同字很常见（「抱歉」vs「对不起」、「不行」vs「去不了」），
     * 字面重合为 0 但意图完全一致，正是最该命中的场景。所以降到 5，
     * 让「意图相同」单独就能过线，字面重合只作为加分。
     */
    private static final int PAIR_MIN_SIM = 5;

    // ==================================================================
    // 对外入口
    // ==================================================================

    /**
     * 本地预测。任何异常都吞掉并返回安全结果，绝不让键盘闪退。
     * @return 2~3 条「类型：内容」；理论上不会返回空数组
     */
    public static String[] predict(Context c, String libId, String myText) {
        String text = myText == null ? "" : myText.trim();
        List<ChatLibrary.Msg> all = new ArrayList<>();
        int weight = 60;
        try {
            if (libId != null && !libId.isEmpty() && !ChatLibrary.isBaseId(libId)) {
                List<ChatLibrary.Msg> got = ChatLibrary.messages(c, libId);
                if (got != null) all = got;
            }
            weight = ChatLibrary.libWeight(c);
        } catch (Throwable ignored) {}

        try {
            Say say = analyze(text);
            Persona per = personaOf(all);
            String rel = relationOf(text, all);
            String topic = topicOf(text);

            List<Item> cands = new ArrayList<>();
            // 资料库权重高时才值得重度依赖历史原话
            cands.addAll(fromPairs(all, text, say, weight));
            cands.addAll(fromTemplates(say, per, rel, topic, text));

            String[] out = pick(cands, say, per, rel);
            if (out.length > 0) return out;
        } catch (Throwable t) {
            // 落到最底下的兜底
        }
        return new String[] {
                "追问：能再说具体点吗？",
                "犹豫：我想想，晚点回你。",
                "认可：好，我知道了。"
        };
    }

    /**
     * 这句话命中的风险点（只读提示，不改原文、不产出替代文本）。
     * 例：「拖延没给期限」「态度敷衍」。无风险返回空数组。
     */
    public static String[] risksOf(String myText) {
        try {
            Say s = analyze(myText == null ? "" : myText);
            return s.risks.toArray(new String[0]);
        } catch (Throwable t) {
            return new String[0];
        }
    }

    /** 引擎把这句话读成了什么意图（最多 2 个），用于让用户看到判断依据。 */
    public static String[] intentsOf(String myText) {
        try {
            Say s = analyze(myText == null ? "" : myText);
            return s.intents.toArray(new String[0]);
        } catch (Throwable t) {
            return new String[0];
        }
    }

    // ==================================================================
    // ① 读懂我这句话
    // ==================================================================

    /** 我对这句话的解析结果 */
    private static final class Say {
        String text = "";
        /** 意图标签，最多 2 个，按命中强度排序 */
        final List<String> intents = new ArrayList<>();
        /** 风险标签；为空表示这句话本身没什么问题 */
        final List<String> risks = new ArrayList<>();
        /** 是否提到了时间（决定"拖延"是不是真的没期限） */
        boolean hasTime = false;
        /** 是否给了具体时间点（明天/周三/几点/下班前） */
        boolean hasExactTime = false;
        /** 「明天再说吧」这类：即使提到时间，本质仍是拖 */
        boolean vagueStall = false;
        int len = 0;
    }

    /** 意图关键词表：命中越多，说明意图越明确 */
    private static final String[][] INTENT_KW = {
        //  key        关键词（逗号分隔，命中任一即可）
        {"收尾", "先挂了,晚点聊,回头聊,不说了,先这样,改天聊,我忙去了,先撤"},
        {"拖延", "还没,没弄,没做,没写完,明天再说,晚点,改天,下次,回头,再等等,尽快,马上弄,过两天,考虑一下,再想想"},
        {"汇报", "方案,进度,汇报,初稿,结果,数据,报表,交付,做完了,改完,发你,给你一版,整理好,报告"},
        {"请求", "能不能,可以帮,帮忙,拜托,麻烦你,帮我,求你,拉我,借我,支持下"},
        {"拒绝", "不行,没办法,去不了,不能,不去了,做不了,不参加,来不了,做不完,完不成,搞不定,找别人"},
        {"道歉", "抱歉,对不起,不好意思,我的错,是我,疏忽,忘了,疏忽了,没看到消息,刚看到"},
        {"催促", "快点,赶紧,尽快,很急,还没好,什么时候能,等着用,催,急用"},
        {"邀约", "约,见面,几点,有空,一起,出来,聚,吃个饭,喝一杯"},
        {"关心", "注意,休息,身体,早点睡,别累,照顾,多穿,喝热水,注意安全"},
        {"感谢", "谢谢,感谢,辛苦,多亏,费心,麻烦了"},
        {"亲密", "想你,喜欢你,爱你,宝贝,老婆,老公,亲爱的,想见你"},
        {"抱怨", "你怎么,每次都,总是,凭什么,烦,受不了,搞什么,搞不懂"},
        {"承诺", "保证,一定,肯定,包在我,放心,绝对,说到做到"},
        {"敷衍", "随便,都行,你看着办,再说吧,呵呵,无所谓,看情况"},
        {"问候", "在吗,忙吗,睡了吗,在不在,有空吗"},
        {"谈判", "再谈,便宜,优惠,降价,打折,价格,砍价,让点,压价"},
        {"到达", "到了,在楼下,在门口,马上到,出发了,路上了,到楼"},
        {"通知", "开会,会议,改到,定在,提醒,记得,通知,别迟到"},
        {"请教", "不太懂,怎么做,教我,怎么弄,不会做,求教,请教,看不懂"},
        {"确认", "确认一下,是不是,对不对,核实,核对,对一下,有没有"},
        {"授权", "你定,听你的,依你,你决定,按你说的,都可以"},
        {"催款", "到账,打款,付款,结款,回款,转账,欠款,尾款,什么时候到"}
    };

    private static Say analyze(String text) {
        Say s = new Say();
        s.text = text == null ? "" : text;
        s.len = s.text.length();
        String t = stripPoliteness(s.text);

        // 意图打分：命中的关键词越多越靠前
        final HashMap<String, Integer> score = new HashMap<>();
        for (String[] row : INTENT_KW) {
            int n = 0;
            for (String w : split(row[1])) if (t.contains(w)) n++;
            if (n > 0) score.put(row[0], n);
        }
        // 「我先挂了，晚点聊」是正常收尾，不该被当成拖延工作。
        // 拖延表里有「晚点」，会先命中，所以这里做一次覆盖。
        if (score.containsKey("收尾")) score.remove("拖延");
        // 「我这边没问题，你定就行」是明确授权，不是敷衍；
        // 「随便吧，你看着办」才是敷衍。两者都含「你定/都行」，靠有无表态词区分。
        if (score.containsKey("授权")) score.remove("敷衍");
        // 「钱什么时候能到账」同时命中「催促」（什么时候能）和「催款」，
        // 后者更具体，优先用它，否则会预测成「你几点要？」
        if (score.containsKey("催款")) score.remove("催促");

        List<String> keys = new ArrayList<>(score.keySet());
        Collections.sort(keys, new Comparator<String>() {
            public int compare(String a, String b) {
                return score.get(b) - score.get(a);
            }
        });
        for (int i = 0; i < keys.size() && i < 2; i++) s.intents.add(keys.get(i));
        if (s.intents.isEmpty()) s.intents.add("通用");

        // 时间线索：区分「明天」和「明天下午三点」
        s.hasTime = has(t, "明天", "今天", "后天", "周一", "周二", "周三", "周四", "周五",
                "周六", "周日", "下周", "这周", "本周", "上午", "下午", "晚上", "中午",
                "下班", "晚点", "回头", "尽快", "过两天", "改天");
        // 注意不能用单字「点」：晚点、有点、一点点都含「点」，
        // 会把「明天再说吧，晚点给你」误判成给了具体时间，风险就漏掉了
        s.hasExactTime = has(t, "几点", "点钟", "点前", "点后", "上午", "下午", "中午",
                "晚上", "下班前", "上班前", "半小时", "一小时", "今天之内", "马上",
                "现在就", "号", "日", "明天", "今天", "后天", "下周", "这周");
        // 「明天给你」是给了时间，「明天再说吧」是继续拖，两者必须分开，
        // 否则要么把承诺误判成空话，要么把拖延放过。
        s.vagueStall = has(t, "再说吧", "再说", "再看", "随后", "之后再说", "晚点说", "再议");
        if (!s.hasExactTime) {
            String digits = "0123456789一二三四五六七八九十";
            for (int i = 0; i < digits.length(); i++) {
                if (t.indexOf(digits.charAt(i) + "点") >= 0) { s.hasExactTime = true; break; }
            }
        }

        // 风险：每条都要求「有触发 + 缺修复」才算真风险
        boolean stalling = s.intents.contains("拖延");
        if (stalling && (!s.hasExactTime || s.vagueStall)) s.risks.add("拖延没给期限");
        if (s.intents.contains("承诺") && !s.hasExactTime) s.risks.add("空口承诺无时间点");
        if (s.intents.contains("汇报") && !has(t, "完成", "搞定", "好了", "已经", "可以",
                "没问题", "结论", "通过", "发你", "给你", "提交", "交给你", "放你桌上", "下班前")) {
            s.risks.add("只给过程没给结论");
        }
        if (has(t, "必须", "马上", "立刻", "赶紧", "现在就", "不许", "快点", "搞快点", "抓紧")) {
            s.risks.add("命令语气");
        }
        if (s.intents.contains("抱怨")) s.risks.add("带指责");
        if (s.intents.contains("拒绝") && !has(t, "改成", "换个", "要不", "另外", "那可以", "回头补", "下次我")) {
            s.risks.add("拒绝没给替代方案");
        }
        if (s.intents.contains("道歉") && !has(t, "我改", "我补", "我重新", "我来处理", "补救", "怎么补", "我承担")) {
            s.risks.add("道歉没给补救");
        }
        if (s.intents.contains("敷衍")) s.risks.add("态度敷衍");
        // 只有一个字才算敷衍冷淡（「哦」「嗯」「行」）。
        // 2 字以上基本不成立：「在吗」「谢谢」被判成冷淡，会把一句问候预测成「嘲讽」。
        if (s.len == 1) s.risks.add("回复过短显冷淡");
        return s;
    }

    // ==================================================================
    // ② 摸清对方这个人
    // ==================================================================

    private static final class Persona {
        int n = 0;
        int avgLen = 12;
        int qRate = 0;
        int exRate = 0;
        int negRate = 0;
        final List<String> habits = new ArrayList<>();
        boolean shortStyle = false;   // 平均 ≤8 字：惜字如金
        boolean longStyle = false;    // 平均 ≥20 字：一次说一大段
        boolean likesAsk = false;     // 问句 ≥18%：爱追问
        boolean hotTemper = false;    // 负面词或感叹号偏多
        boolean coldStyle = false;    // 大量「嗯/哦/好」：惯常冷淡
    }

    private static final String[] NEG_WORDS = {
        "不行", "别", "烦", "生气", "算了", "无语", "不想", "没空", "失望", "又来",
        "凭什么", "搞什么", "受够", "滚", "闭嘴", "拉黑", "烦死", "讨厌"
    };

    private static Persona personaOf(List<ChatLibrary.Msg> all) {
        Persona p = new Persona();
        if (all == null || all.isEmpty()) return p;
        int chars = 0, questions = 0, exclaims = 0, negs = 0, lowValue = 0;
        HashMap<String, Integer> freq = new HashMap<>();
        for (ChatLibrary.Msg m : all) {
            if (m == null || !"other".equals(m.role)) continue;
            String t = m.text == null ? "" : m.text.trim();
            if (t.isEmpty()) continue;
            p.n++;
            chars += t.length();
            if (t.endsWith("？") || t.endsWith("?")) questions++;
            if (t.endsWith("！") || t.endsWith("!")) exclaims++;
            if (t.length() <= 6 && isFiller(t)) lowValue++;
            for (String w : NEG_WORDS) if (t.indexOf(w) >= 0) { negs++; break; }
            // 口头语：2~6 字且重复出现；问句不算（「你到了吗」是问句，不是口头语），
            // 纯填充词也不算（「嗯」「好的」没有语气信息）
            boolean ask = t.endsWith("？") || t.endsWith("?");
            if (!ask && t.length() >= 2 && t.length() <= 6 && !isFiller(t)) {
                Integer v = freq.get(t);
                freq.put(t, v == null ? 1 : v + 1);
            }
        }
        if (p.n == 0) return p;
        p.avgLen = chars / p.n;
        p.qRate = questions * 100 / p.n;
        p.exRate = exclaims * 100 / p.n;
        p.negRate = negs * 100 / p.n;
        p.shortStyle = p.avgLen <= 8;
        p.longStyle = p.avgLen >= 20;
        p.likesAsk = p.qRate >= 18;
        p.hotTemper = p.negRate >= 12 || p.exRate >= 15;
        p.coldStyle = lowValue * 100 / p.n >= 25;

        for (int i = 0; i < 3; i++) {
            String best = null;
            int bestN = 1;
            for (HashMap.Entry<String, Integer> e : freq.entrySet()) {
                if (e.getValue() <= bestN || p.habits.contains(e.getKey())) continue;
                if (isFiller(e.getKey())) continue;   // 「嗯」「好的」不算口头语
                bestN = e.getValue();
                best = e.getKey();
            }
            if (best == null) break;
            p.habits.add(best);
        }
        return p;
    }

    // ==================================================================
    // 关系判定：决定用哪套语气
    // ==================================================================

    /**
     * 关系词表。
     *
     * 只放「称呼」和「关系专属用语」，不放话题词。
     * 之前 boss 里写了「加班」「总」，结果女友库里有「今天加班到十点」，
     * 一句抱怨直接被判成老板，整套语气全跑偏——话题词是关系无关的。
     */
    private static final String[][] REL_KW = {
        {"boss", "老板,领导,上司,经理,主管,总监,老大,老总,张总,王总,李总,汇报,周报"},
        {"client", "客户,甲方,供应商,采购,乙方,合作方,验收,签约"},
        {"colleague", "同事,对接人,排期,联调,工位,需求文档,评审会"},
        {"partner", "老婆,老公,女朋友,男朋友,宝贝,宝宝,亲爱的,对象,想你,爱你,想我," +
                    "陪我,抱抱,亲亲,看电影,约会,纪念日,早点回来"},
        {"family", "妈妈,爸爸,父母,家里,家人,回家,奶奶,爷爷,外婆,外公,老姐,老弟"},
        {"friend", "朋友,哥们,兄弟,老铁,同学,室友,喝酒,开黑,聚一下"},
        {"service", "客服,售后,退款,工单,快递,投诉,维修,发票,退货,保修"}
    };

    private static String relationOf(String text, List<ChatLibrary.Msg> all) {
        String t = text == null ? "" : text;
        int n = REL_KW.length;
        int[] score = new int[n];

        // 我这句话里的线索最可信，给 2 倍权重
        for (int i = 0; i < n; i++) {
            for (String w : split(REL_KW[i][1])) {
                if (w.length() >= 2 && t.indexOf(w) >= 0) score[i] += 2;
            }
        }
        // 库里说的话作补充：不是「第一个命中就返回」，而是看谁更像。
        // 女友库里有「今天加班到十点」，若遇词即返回就会被判成老板。
        if (all != null && !all.isEmpty()) {
            int from = Math.max(0, all.size() - 300);
            for (int k = from; k < all.size(); k++) {
                ChatLibrary.Msg m = all.get(k);
                if (m == null || m.text == null) continue;
                for (int i = 0; i < n; i++) {
                    for (String w : split(REL_KW[i][1])) {
                        if (w.length() >= 2 && m.text.indexOf(w) >= 0) score[i]++;
                    }
                }
            }
        }
        int bestIdx = -1, bestScore = 0;
        for (int i = 0; i < n; i++) {
            if (score[i] > bestScore) { bestScore = score[i]; bestIdx = i; }
        }
        return bestIdx < 0 ? "general" : REL_KW[bestIdx][0];
    }

    // ==================================================================
    // ③ 配对检索：上次我说类似的话，对方怎么回
    // ==================================================================

    private static List<Item> fromPairs(List<ChatLibrary.Msg> all, String myText, Say say, int weight) {
        List<Item> out = new ArrayList<>();
        if (all == null || all.size() < 2) return out;
        // 权重过低时不值得用旧原话（用户明确表示以通用语料为准）
        if (weight < 25) return out;

        int from = Math.max(0, all.size() - PAIR_WINDOW);
        int best1 = -1, best2 = -1, s1 = 0, s2 = 0;
        for (int i = from; i < all.size() - 1; i++) {
            ChatLibrary.Msg m = all.get(i);
            if (m == null || !"me".equals(m.role)) continue;
            String t = m.text == null ? "" : m.text.trim();
            if (t.isEmpty()) continue;
            int s = bigram(myText, t) * 3;
            // 意图重叠不再受字面重合度限制：同一个对象、同一类事，
            // 对方的反应高度可复现，这才是本地最接近大模型的信号。
            Say o = analyze(t);
            for (String k : say.intents) {
                // 「通用」不能算重叠：两句话都是「通用」不代表任何语义相近，
                // 否则「我已经到楼下了」会去匹配库里任意一句凑数，给出完全无关的原话。
                if ("通用".equals(k)) continue;
                if (o.intents.contains(k)) s += 5;
            }
            if (s > s1) { s2 = s1; best2 = best1; s1 = s; best1 = i; }
            else if (s > s2) { s2 = s; best2 = i; }
        }
        if (s1 >= PAIR_MIN_SIM) addPairHit(out, all, best1, s1, weight, 0);
        if (s2 >= PAIR_MIN_SIM) addPairHit(out, all, best2, s2, weight, 1);
        return out;
    }

    private static void addPairHit(List<Item> out, List<ChatLibrary.Msg> all,
                                   int idx, int sim, int weight, int rank) {
        if (idx < 0) return;
        String reply = replyAfter(all, idx);
        if (reply.isEmpty()) return;
        String clean = reply;
        if (clean.length() > 40) clean = clean.substring(0, 40) + "…";
        String ty = typeOf(clean);
        boolean rk = isRiskType(ty);
        // 真实原话按它自己的语气定位：负面的进 1 档，其余进 2 档
        Item it = new Item(clean, ty, 60 + Math.min(sim, 20) * 2
                + (weight * 25) / 100 - rank * 6, rk, rk ? 1 : 2);
        it.fromHistory = true;
        out.add(it);
    }

    /** 我发完这句之后，对方的第一条回复 */
    private static String replyAfter(List<ChatLibrary.Msg> all, int idx) {
        // 只看紧邻的几条：我发完这句，对方下一条就是回复。
        // 原来放宽到 idx+5，等于允许中间隔三四条互不相干的消息，
        // 取回来的「回复」跟这句根本没关系。
        int end = Math.min(all.size(), idx + 3);
        for (int j = idx + 1; j < end; j++) {
            ChatLibrary.Msg m = all.get(j);
            if (m == null) continue;
            if ("me".equals(m.role)) continue;      // 我又补了一句，说明对方还没回
            String t = m.text == null ? "" : m.text.trim();
            if (!t.isEmpty()) return t;
        }
        return "";
    }

    // ==================================================================
    // ④ 模板合成
    // ==================================================================

    private static List<Item> fromTemplates(Say say, Persona per, String rel,
                                            String topic, String rawText) {
        List<Item> out = new ArrayList<>();
        boolean risky = !say.risks.isEmpty();
        for (int k = 0; k < say.intents.size(); k++) {
            String intent = say.intents.get(k);
            // 关系专属模板和通用模板都进候选池，关系模板加 12 分排前面。
            // 只取关系模板的话，一旦某档被规则筛掉（例如已给时间不谈「几点」），
            // 候选就可能不够 3 条，直接输出 2 条。
            String[] own = REL_TPL.get(rel + "|" + intent);
            String[] gen = INTENT_TPL.get(intent);
            if (gen == null) gen = INTENT_TPL.get("通用");
            String[] tpl;
            int bonus;
            if (own != null) {
                tpl = own;
                bonus = 12;
                // 关系模板不够用时，把通用模板接到后面补位
                addTemplateRows(out, gen, 0, say, topic, k, 0);
            } else {
                tpl = gen;
                bonus = 0;
            }
            if (tpl == null) continue;

            // 每档的基准分：有风险时负面前置，没风险时中性/缓和前置
            int[] base = risky
                    ? new int[]{96, 82, 70, 58}
                    : new int[]{58, 66, 92, 84};
            for (int d = 0; d < tpl.length && d < 4; d++) {
                String line = tpl[d];
                if (line == null || line.isEmpty()) continue;
                int colon = line.indexOf('：');
                if (colon <= 0) continue;
                String type = line.substring(0, colon);
                String body = line.substring(colon + 1).replace("{t}", topic);
                if (body.isEmpty() || body.indexOf('{') >= 0) continue;
                int score = base[d] - k * 4 + bonus;
                // 意图越明确，模板越可靠
                score += say.intents.size() == 1 ? 4 : 0;
                // 我已经说了「下午三点」，绝不能再预测对方问「几点」——
                // 这种自相矛盾比预测不准更让人不信任。
                if (say.hasExactTime && !say.vagueStall
                        && (body.indexOf("几点") >= 0 || body.indexOf("什么时候") >= 0)) {
                    continue;
                }
                Item it = new Item(body, type, score, isRiskType(type), d);
                it.styled = false;
                out.add(it);
            }
        }
        return out;
    }

    /** 把一组模板按档位塞进候选池（低于关系模板 12 分，用作补位） */
    private static void addTemplateRows(List<Item> out, String[] tpl, int bonus,
                                        Say say, String topic, int k, int pad) {
        if (tpl == null) return;
        int[] base = say.risks.isEmpty()
                ? new int[]{58, 66, 92, 84}
                : new int[]{96, 82, 70, 58};
        for (int d = 0; d < tpl.length && d < 4; d++) {
            String line = tpl[d];
            if (line == null || line.isEmpty()) continue;
            int colon = line.indexOf('：');
            if (colon <= 0) continue;
            String type = line.substring(0, colon);
            String body = line.substring(colon + 1).replace("{t}", topic);
            if (body.isEmpty() || body.indexOf('{') >= 0) continue;
            if (say.hasExactTime && !say.vagueStall
                    && (body.indexOf("几点") >= 0 || body.indexOf("什么时候") >= 0)) continue;
            out.add(new Item(body, type, base[d] - k * 4 - 8 + bonus,
                    isRiskType(type), d));
        }
    }

    // ==================================================================
    // 挑选与输出
    // ==================================================================

    private static final class Item {
        final String text;
        final String type;
        final int score;
        final boolean risk;
        /** 情绪档：0=强负面 1=轻负面 2=中性 3=缓和。三条要跨档，不能全砸在一边 */
        final int tier;
        boolean fromHistory = false;
        boolean styled = false;
        Item(String text, String type, int score, boolean risk, int tier) {
            this.text = text;
            this.type = type;
            this.score = score;
            this.risk = risk;
            this.tier = tier;
        }
    }

    private static String[] pick(List<Item> cands, Say say, Persona per, String rel) {
        if (cands.isEmpty()) return new String[0];
        Collections.sort(cands, new Comparator<Item>() {
            public int compare(Item a, Item b) {
                // 历史真实原话优先，其次比分
                if (a.fromHistory != b.fromHistory) return a.fromHistory ? -1 : 1;
                return b.score - a.score;
            }
        });

        List<Item> chosen = new ArrayList<>();
        boolean needRisk = !say.risks.isEmpty();

        // 首条：有风险就给最强负面（第一眼要看到后果），没风险就给最可能的中性反应。
        // 这里按优先级列表找，而不是死等某个 tier——某个档位可能被规则筛空了
        // （例如我已经说了「下午三点」，追问「几点」的模板会被跳过）。
        if (needRisk) {
            // 有风险时首条取「排序最靠前的负面」——候选已按「历史原话优先 + 分数」
            // 排好，直接取比死磕 tier 0 更贴近实际：库里真发生过的那句，比模板更可信。
            for (Item it : cands) {
                if (it.risk && !dup(chosen, it)) { chosen.add(it); break; }
            }
        }
        int[] headOrder = needRisk ? new int[]{0, 1, 2, 3} : new int[]{2, 3, 1, 0};
        for (int w : headOrder) {
            if (!chosen.isEmpty()) break;
            for (Item it : cands) {
                if (it.tier != w || dup(chosen, it)) continue;
                chosen.add(it);
                break;
            }
        }
        if (chosen.isEmpty()) chosen.add(cands.get(0));

        // 其余两条按「先补对侧档位」的顺序找，保证 3 条有梯度：
        // 全是负面会像恐吓，全是和善就没起到提醒作用。
        int[] want = needRisk ? new int[]{2, 3, 1} : new int[]{3, 1, 0};
        for (int w : want) {
            if (chosen.size() >= MAX_ITEMS) break;
            for (Item it : cands) {
                if (it.tier != w || dup(chosen, it)) continue;
                chosen.add(it);
                break;   // 每个档位只取一条，否则同档位会连着占满剩下的位置
            }
        }
        // 还不够就按分数补满
        for (Item it : cands) {
            if (chosen.size() >= MAX_ITEMS) break;
            if (!dup(chosen, it)) chosen.add(it);
        }

        List<String> out = new ArrayList<>();
        for (Item it : chosen) {
            String body = it.styled ? it.text : style(it.text, per, it.risk);
            out.add(it.type + "：" + body);
        }
        return out.toArray(new String[0]);
    }

    private static boolean dup(List<Item> chosen, Item it) {
        for (Item c : chosen) {
            if (c.text.equals(it.text)) return true;
            // 前 8 个字一样基本就是同一个模板，算重复
            int n = Math.min(8, Math.min(c.text.length(), it.text.length()));
            if (n >= 4 && c.text.substring(0, n).equals(it.text.substring(0, n))) return true;
        }
        return false;
    }

    private static boolean sameType(List<Item> chosen, Item it) {
        for (Item c : chosen) if (c.type.equals(it.type)) return true;
        return false;
    }

    private static boolean hasOtherType(List<Item> cands, List<Item> chosen) {
        for (Item it : cands) {
            if (dup(chosen, it)) continue;
            if (!sameType(chosen, it)) return true;
        }
        return false;
    }

    /**
     * 按对方的说话习惯微调模板。
     * 这是「本地也要随资料库变化」的关键：同样是提醒风险，
     * 惜字如金的老板给「嗯，行吧。」，爱说长句的人给完整一句。
     */
    private static String style(String body, Persona per, boolean risk) {
        if (body == null || body.isEmpty()) return "";
        String t = body;
        if (per.n > 0 && per.shortStyle && t.length() > 14) {
            // 短句派：砍到第一个逗号。
            // 但逗号前至少要有 7 个字才值得砍——「你这时候说，大家都被你带偏了」
            // 砍成「你这时候说」语义就断了，反而不像人话。
            int comma = t.indexOf('，');
            if (comma >= 7) {
                t = t.substring(0, comma) + "。";
            } else if (t.length() > 16) {
                t = t.substring(0, 15) + "…";
            }
        }
        // 惯常冷淡的人，轻档负面就用最省的写法
        if (per.coldStyle && risk && t.length() > 8 && !t.endsWith("。")) {
            int comma = t.indexOf('，');
            if (comma >= 3) t = t.substring(0, comma);
        }
        return t;
    }

    // ==================================================================
    // 工具
    // ==================================================================

    /**
     * 挖掉「能不能/可不可以」这类礼貌问句外壳。
     * 不挖的话，「能不能帮我改个表格」里的「不能」会命中拒绝意图，
     * 于是把一句求助预测成「翻脸：说好的事你临时变卦」，完全跑偏。
     */
    private static String stripPoliteness(String t) {
        if (t == null) return "";
        return t.replace("能不能", "")
                .replace("可不可以", "")
                .replace("行不行", "")
                .replace("方便吗", "")
                // 「别忘了」是提醒，不是承认失误。不挖掉会把一句会议通知
                // 判成道歉，然后给出「道歉有用的话还要规矩干嘛」。
                .replace("别忘了", "")
                .replace("不要忘了", "")
                .replace("别忘", "");
    }

    private static String[] split(String s) {
        return s == null ? new String[0] : s.split(",");
    }

    private static boolean has(String text, String... words) {
        if (text == null) return false;
        for (String w : words) if (text.indexOf(w) >= 0) return true;
        return false;
    }

    private static boolean isFiller(String t) {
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

    /** 中文双字滑窗命中数，与 ChatLibrary.bigramScore 同口径 */
    private static int bigram(String query, String text) {
        if (query == null || text == null) return 0;
        String q = query.trim();
        int score = 0;
        for (int i = 0; i + 1 < q.length(); i++) {
            char a = q.charAt(i), b = q.charAt(i + 1);
            if (a < 0x4E00 || a > 0x9FFF) continue;
            if (b < 0x4E00 || b > 0x9FFF) continue;
            if (text.indexOf(q.substring(i, i + 2)) >= 0) score++;
        }
        return score;
    }

    /** 常见话题名词：命中就用它，比机械切分准得多 */
    /** 切分兜底时要跳过的词：它们是语气/动作，不是话题 */
    private static final String[] STOP_TOPIC = {
        "不行", "可以", "有空", "没事", "什么", "怎么", "多少", "几点", "一下", "时候",
        "方便", "看看", "说说", "想想", "觉得", "知道", "明白", "回来", "过去", "出来",
        "考虑", "决定", "帮忙", "确定", "是不是", "有没有"
    };

    private static final String[] NOUNS = {
        "方案", "预算", "数据", "表格", "需求", "排期", "合同", "报价", "报告", "进度",
        "成本", "初稿", "会议", "周报", "指标", "版本", "节点", "报价单", "订单", "快递",
        "发票", "退款", "退货", "工期", "流程", "文档", "接口", "测试", "上线", "验收",
        "报销", "机票", "车票", "体检", "病历", "作业", "考试", "面试", "简历", "房租",
        "账单", "尾款", "定金", "货款", "合同书", "预算表", "需求单", "设计方案"
    };

    /** 从我的话里抽一个能填进模板的话题词 */
    private static String topicOf(String text) {
        if (text == null) return "这个";
        String t = text.trim();
        // 先找名词表里最先出现的那个，最准
        int hitAt = -1;
        String hit = null;
        for (String n : NOUNS) {
            int at = t.indexOf(n);
            if (at < 0) continue;
            if (hitAt < 0 || at < hitAt) { hitAt = at; hit = n; }
        }
        if (hit != null) return hit;
        // 去掉人称、语气词这些不承载话题的片段
        String[] drop = {"我们", "我", "你", "他", "她", "它", "这个", "那个", "这", "那",
                "的", "了", "吧", "呢", "啊", "呀", "吗", "哦", "嘛", "就", "也", "还",
                "是", "在", "要", "会", "把", "给", "和", "跟", "先", "再", "有点", "比较"};
        StringBuilder sb = new StringBuilder();
        HashMap<Character, Boolean> skip = new HashMap<>();
        for (String d : drop) for (int i = 0; i < d.length(); i++) skip.put(d.charAt(i), Boolean.TRUE);

        String best = "";
        int i = 0;
        while (i < t.length()) {
            char ch = t.charAt(i);
            boolean han = ch >= 0x4E00 && ch <= 0x9FFF;
            if (!han) { i++; continue; }
            int j = i;
            StringBuilder seg = new StringBuilder();
            while (j < t.length()) {
                char cj = t.charAt(j);
                if (cj < 0x4E00 || cj > 0x9FFF) break;
                if (skip.containsKey(cj) && seg.length() == 0) break;
                if (skip.containsKey(cj)) break;
                seg.append(cj);
                j++;
            }
            String s = seg.toString();
            if (s.length() > best.length() && s.length() <= 6) best = s;
            if (s.length() > 6) best = s.substring(0, 4);
            i = Math.max(j, i + 1);
        }
        // 「考虑一下」这种尾巴是口语衬词，不是话题本身
        for (String tail : new String[]{"一下", "一点", "一些", "了吧", "的话"}) {
            if (best.endsWith(tail) && best.length() > tail.length() + 1) {
                best = best.substring(0, best.length() - tail.length());
                break;
            }
        }
        if (best.length() < 2) return "这个";
        for (String stop : STOP_TOPIC) if (best.equals(stop)) return "这个";
        return best;
    }

    /** 从一句原话里猜反应类型 */
    static String typeOf(String t) {
        if (t == null) return "回应";
        if (has(t, "滚", "闭嘴", "受够", "拉黑", "别联系", "翻脸", "分手")) return "翻脸";
        if (has(t, "生气", "发火", "凭什么", "搞什么", "催什么", "烦死", "过分")) return "生气";
        if (has(t, "警告", "最后一次", "别怪", "后果", "考虑换")) return "警告";
        if (has(t, "失望", "白等", "又是这样", "每次都", "早就")) return "失望";
        if (has(t, "对不上", "不对", "有问题", "错了", "说不通")) return "质疑";
        // 「这个上周就布置了，你到底在忙什么？」这类质问最容易被漏判，
        // 漏了会退成「回应」，既不是风险档，也丢掉了它其实在施压这层意思
        if (has(t, "你到底", "你在忙什么", "什么意思", "当我", "第几次", "多久了", "你准备")) return "质疑";
        if (has(t, "必须", "今天就要", "赶紧改", "马上改", "重做")) return "催促";
        if (has(t, "不行", "不能", "拒绝", "没法", "不接受", "做不了")) return "拒绝";
        if (has(t, "算了", "随便", "不管", "爱咋")) return "疏远";
        if (t.endsWith("？") || t.endsWith("?") || has(t, "几点", "什么时候", "为什么", "怎么", "哪")) return "追问";
        if (has(t, "嗯", "哦", "行吧", "知道了") && t.length() <= 6) return "冷淡";
        if (has(t, "好", "可以", "没问题", "行", "收到")) return "认可";
        if (has(t, "哈哈", "笑死", "可以啊你", "哟")) return "调侃";
        if (has(t, "辛苦", "注意", "早点", "别累", "照顾好")) return "关心";
        return "回应";
    }

    static boolean isRiskType(String type) {
        return "翻脸".equals(type) || "生气".equals(type) || "发火".equals(type)
                || "警告".equals(type)
                || "失望".equals(type) || "拒绝".equals(type) || "疏远".equals(type)
                || "不满".equals(type) || "冷淡".equals(type) || "质疑".equals(type)
                || "嘲讽".equals(type) || "不耐烦".equals(type) || "反驳".equals(type)
                || "沉默".equals(type);
    }

    // ==================================================================
    // 模板库
    // 每档顺序：0=强负面 1=轻负面/冷淡 2=中性追问 3=缓和正面
    // ==================================================================

    private static final HashMap<String, String[]> INTENT_TPL = new HashMap<>();
    private static final HashMap<String, String[]> REL_TPL = new HashMap<>();

    private static void put(HashMap<String, String[]> m, String key, String... v) {
        m.put(key, v);
    }

    static {
        // ---- 拖延 ----
        put(INTENT_TPL, "拖延",
            "发火：又拖？这事我上周就问过你了。",
            "失望：我就知道会是这个结果。",
            "追问：那{t}具体什么时候能给我？",
            "关心：别熬太晚，明天上午给我也行。");
        // ---- 汇报 ----
        put(INTENT_TPL, "汇报",
            "不满：这不是我要的重点，回去重做。",
            "冷淡：先放着吧，我忙完再看。",
            "追问：{t}的结论是什么，一句话说清。",
            "认可：思路可以，按这个方向细化。");
        // ---- 请求 ----
        put(INTENT_TPL, "请求",
            "不耐烦：怎么又找我，我这边也一堆事。",
            "犹豫：我看看时间，不一定有空。",
            "追问：{t}急不急，什么时候要？",
            "认可：行，我帮你看看。");
        // ---- 拒绝 ----
        put(INTENT_TPL, "拒绝",
            "翻脸：说好的事你临时变卦，我这边怎么办？",
            "不满：每次都这样，早说啊。",
            "追问：那{t}什么时候方便？",
            "关心：没事，下次再说。");
        // ---- 道歉 ----
        put(INTENT_TPL, "道歉",
            "发火：道歉有用的话，还要规矩干嘛。",
            "失望：你每次都这么说，然后照旧。",
            "追问：那现在怎么补？",
            "关心：没事，别太自责。");
        // ---- 催促 ----
        put(INTENT_TPL, "催促",
            "发火：催什么催，我不是只给你一个人干活！",
            "冷淡：急也得排队。",
            "追问：你几点要？",
            "认可：马上处理，先弄你这个。");
        // ---- 邀约 ----
        put(INTENT_TPL, "邀约",
            "生气：每次都临时通知，我很忙的。",
            "犹豫：再看吧，不一定。",
            "追问：几点，在哪见？",
            "认可：行啊，我有空。");
        // ---- 关心 ----
        put(INTENT_TPL, "关心",
            "质疑：突然这么关心我，是不是有事求我？",
            "冷淡：哦，我没事。",
            "追问：你怎么突然问这个？",
            "关心：你也早点休息。");
        // ---- 感谢 ----
        put(INTENT_TPL, "感谢",
            "嘲讽：谢什么，反正也指望不上你。",
            "冷淡：不用谢。",
            "认可：不客气，应该的。",
            "调侃：跟我还客气啥。");
        // ---- 亲密 ----
        put(INTENT_TPL, "亲密",
            "质疑：你是不是又在外面，才想起我。",
            "调侃：今天怎么这么肉麻。",
            "追问：怎么突然这么说？",
            "关心：我也想你。");
        // ---- 抱怨 ----
        put(INTENT_TPL, "抱怨",
            "翻脸：那你自己弄吧，别冲我发火。",
            "反驳：这事跟我有关系吗？",
            "追问：{t}到底哪儿出问题了？",
            "关心：别气了，慢慢说。");
        // ---- 承诺 ----
        put(INTENT_TPL, "承诺",
            "质疑：上次你也这么说。",
            "犹豫：真的？那我等你消息。",
            "追问：那大概什么时候？",
            "认可：好，我信你一次。");
        // ---- 敷衍 ----
        put(INTENT_TPL, "敷衍",
            "生气：问你话呢，你就这态度？",
            "失望：算了，不用你管。",
            "追问：你就说行不行。",
            "关心：是不是累了，先歇会儿。");
        // ---- 问候 ----
        put(INTENT_TPL, "问候",
            "不耐烦：有事直说。",
            "犹豫：在，怎么了？",
            "认可：在，你说。",
            "关心：在呢，怎么了？");
        // ---- 谈判 ----
        put(INTENT_TPL, "谈判",
            "不满：每次都要谈，我们很难做。",
            "拒绝：这个价已经到底了。",
            "追问：你能接受什么价位？",
            "认可：可以再让一点，但不多。");
        // ---- 到达 ----
        put(INTENT_TPL, "到达",
            "不满：又让我等。",
            "冷淡：知道了。",
            "追问：你在哪个门？",
            "认可：好，我马上下来。");
        // ---- 通知 ----
        put(INTENT_TPL, "通知",
            "不满：这么晚才说，我排不开。",
            "冷淡：收到。",
            "追问：几点，在哪？",
            "认可：收到，我准时到。");
        // ---- 请教 ----
        put(INTENT_TPL, "请教",
            "不耐烦：这个我讲过很多次了。",
            "冷淡：自己先看看文档。",
            "追问：你卡在哪一步？",
            "认可：行，我教你。");
        // ---- 确认 ----
        put(INTENT_TPL, "确认",
            "不满：这都问第几遍了。",
            "冷淡：对。",
            "追问：你是指哪一块？",
            "认可：对，就是这样。");
        // ---- 授权 ----
        put(INTENT_TPL, "授权",
            "犹豫：那我还是问你吧。",
            "冷淡：嗯。",
            "追问：你确定？出了事算谁的？",
            "认可：行，那就这么定。");
        // ---- 收尾 ----
        put(INTENT_TPL, "收尾",
            "不满：每次说两句就走。",
            "冷淡：嗯，去吧。",
            "追问：那你什么时候有空？",
            "认可：好，回头聊。");
        // ---- 催款 ----
        put(INTENT_TPL, "催款",
            "不满：催什么，财务在走流程。",
            "冷淡：流程还没走完。",
            "追问：发票开了吗？",
            "认可：这周给你安排。");
        // ---- 通用 ----
        put(INTENT_TPL, "通用",
            "质疑：你这话什么意思？",
            "冷淡：嗯。",
            "追问：能再说具体点吗？",
            "认可：好，我知道了。");

        // ---- 关系专属：同一句话，不同的人反应完全不同 ----
        put(REL_TPL, "boss|拖延",
            "发火：这个上周就布置了，你到底在忙什么？",
            "不满：我不想听理由，给我一个时间点。",
            "追问：那{t}明天几点能给我？",
            "认可：行，明早给我就行。");
        put(REL_TPL, "boss|汇报",
            "发火：说了半天一句重点都没有，你准备没准备？",
            "冷淡：先放着吧，我忙完再说。",
            "追问：{t}的依据是什么？",
            "认可：可以，按这个推进。");
        put(REL_TPL, "boss|拒绝",
            "警告：这事没得商量，你自己想办法。",
            "不满：别人都能做，就你不行？",
            "追问：那你什么时候能做完？",
            "犹豫：那你说怎么办。");
        put(REL_TPL, "boss|道歉",
            "不满：这话我听得太多了。",
            "冷淡：下次注意就行。",
            "追问：你打算怎么保证不再犯？",
            "认可：行，改了就好。");
        put(REL_TPL, "partner|道歉",
            "失望：你每次都这样，说了也没用。",
            "冷淡：嗯。",
            "追问：那你打算怎么补偿我？",
            "关心：算了，下次注意吧。");
        put(REL_TPL, "boss|请求",
            "不耐烦：这种事也来问我？",
            "冷淡：找对应的人。",
            "追问：你要多久？",
            "认可：行，我协调一下。");
        put(REL_TPL, "partner|拖延",
            "翻脸：你是不是根本没把我当回事。",
            "失望：我就知道，你每次都这样。",
            "追问：那你什么时候有空？",
            "关心：忙完记得跟我说一声。");
        put(REL_TPL, "partner|敷衍",
            "生气：你这是什么态度，我问你话呢。",
            "失望：算了，我自己看着办。",
            "追问：你到底怎么想的，说清楚。",
            "关心：是不是太累了？");
        put(REL_TPL, "partner|亲密",
            "质疑：你是不是做了什么亏心事。",
            "调侃：哟，今天嘴这么甜。",
            "追问：怎么突然这么说呀？",
            "关心：我也想你，早点回来。");
        put(REL_TPL, "partner|通知",
            "不满：又开会，你哪来这么多会。",
            "冷淡：哦，知道了。",
            "追问：几点结束？要我去接你吗？",
            "认可：好，我记下了，别太晚。");
        put(REL_TPL, "partner|汇报",
            "失望：又是工作，你眼里只有工作。",
            "冷淡：哦，那你忙。",
            "追问：那你几点能忙完？",
            "关心：好，忙完早点休息。");
        put(REL_TPL, "partner|拒绝",
            "翻脸：那你跟你的工作过吧。",
            "失望：行，我知道了。",
            "追问：那什么时候才行？",
            "犹豫：那我自己去。");
        put(REL_TPL, "client|拒绝",
            "警告：这样我们得重新考虑合作了。",
            "不满：这跟当初谈的不一样。",
            "追问：那你们打算怎么解决？",
            "犹豫：我这边也要跟领导汇报。");
        put(REL_TPL, "client|拖延",
            "不满：这个已经影响到我们的进度了。",
            "冷淡：那我们只能按合同走了。",
            "追问：{t}最晚什么时候能交付？",
            "认可：好，那我们等你的时间点。");
        put(REL_TPL, "client|汇报",
            "质疑：数据能对得上吗？我们要复核。",
            "冷淡：先发我看看。",
            "追问：{t}这部分包含在报价里吗？",
            "认可：可以，就按这个来。");
        put(REL_TPL, "family|拖延",
            "失望：你答应过我的，又忘了。",
            "冷淡：忙你的吧。",
            "追问：那到底什么时候回来？",
            "关心：不着急，注意身体。");
        put(REL_TPL, "family|关心",
            "关心：你自己在外面要照顾好自己。",
            "追问：是不是没钱了？",
            "追问：最近是不是太累了？",
            "关心：好，听你的。");
        put(REL_TPL, "family|拒绝",
            "失望：一年到头也回不来一次。",
            "冷淡：行，你忙。",
            "追问：那过年回来吗？",
            "犹豫：那就算了。");
        put(REL_TPL, "friend|邀约",
            "嘲讽：你可真行，又放我鸽子。",
            "拒绝：今天有点事，改天吧。",
            "追问：几点，在哪？",
            "调侃：行啊你，这么讲究。");
        put(REL_TPL, "friend|拒绝",
            "嘲讽：哟，现在请不动你了。",
            "疏远：算了，不打扰你了。",
            "追问：那下次什么时候？",
            "认可：行，那改天。");
        put(REL_TPL, "colleague|请求",
            "不满：这种事你自己不能弄吗？",
            "犹豫：我这边排期也满了。",
            "追问：什么时候要？",
            "认可：行，我抽空看。");
        put(REL_TPL, "colleague|拖延",
            "不满：你这时候说，大家都被你带偏了。",
            "质疑：之前不是已经定过了吗？",
            "追问：{t}最晚什么时候能好？",
            "认可：行，那我先按这个排。");
        put(REL_TPL, "boss|通用",
            "不满：说重点，别绕。",
            "冷淡：嗯，知道了。",
            "追问：所以呢，结论是什么？",
            "认可：行，就这么办。");
        put(REL_TPL, "partner|通用",
            "冷淡：哦。",
            "失望：你是不是又在忙。",
            "追问：你怎么了，说话这么奇怪。",
            "关心：在忙吗，记得吃饭。");
        put(REL_TPL, "colleague|通用",
            "冷淡：嗯。",
            "犹豫：我看下排期。",
            "追问：这个什么时候要？",
            "认可：收到。");
        put(REL_TPL, "family|通用",
            "冷淡：嗯。",
            "失望：多久没打电话了。",
            "追问：最近怎么样，吃饭了吗？",
            "关心：早点休息，别熬夜。");
        put(REL_TPL, "friend|通用",
            "嘲讽：哟，想起我了。",
            "调侃：咋了这是。",
            "追问：啥事，说。",
            "认可：行啊，没问题。");
        put(REL_TPL, "client|通用",
            "冷淡：嗯，我看到了。",
            "犹豫：这个我要确认一下。",
            "追问：具体是哪部分？",
            "认可：收到，我们这边跟进。");
        put(REL_TPL, "service|通用",
            "冷淡：请描述一下问题。",
            "追问：麻烦提供订单号。",
            "认可：已记录，稍后回复您。",
            "关心：给您带来不便，非常抱歉。");
        put(REL_TPL, "service|催促",
            "不耐烦：我说过了，要排队处理。",
            "冷淡：请耐心等待。",
            "追问：请问订单号是多少？",
            "认可：已加急，稍后会有处理结果。");
    }
}
