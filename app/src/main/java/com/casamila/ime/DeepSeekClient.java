package com.casamila.ime;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;

/**
 * DeepSeek 客户端：只保留两类「主动触发、一次性往返」的能力。
 *   ① 文段改写 rewriteText()  —— 用户点 ⚡ 里的按钮才发，愿意等这 1~2 秒；
 *   ② 文档提词 extractWords() —— 词库管理里手动点按钮才发。
 * 打字过程中的「AI 自动推荐下一个词」已整体删除：请求往返慢、命中低，
 * 还会打断输入节奏。现在打字全程不联网。
 *
 * 配置存于 SharedPreferences("casamila_ai")；API Key 在设置页以隐藏方式输入。
 * 改写按钮（标题+提示词）另存于 SharedPreferences("casamila_rewrite")。
 */
public final class DeepSeekClient {
    private static final String TAG = "MeiyanAI";

    /** 模型列表拉取结果（对齐接口说明：自动获取模型列表并点选）。 */
    public static class ModelList {
        public boolean ok;
        public String error;
        public final ArrayList<String> models = new ArrayList<>();
    }

    public static final String PREFS   = "casamila_ai";
    public static final String K_KEY   = "api_key";
    public static final String K_URL   = "base_url";
    public static final String K_MODEL = "model";
    public static final String K_ON    = "enabled";

    public static final String DEF_URL   = "https://api.deepseek.com/chat/completions";
    // deepseek-chat / deepseek-reasoner 官方已停用，当前默认用 deepseek-flash
    public static final String DEF_MODEL = "deepseek-flash";

    /** 最近一次请求的状态描述，供设置页展示 */
    private static volatile String lastStatus = "";
    public static String lastStatus() { return lastStatus; }

    // ---------------- AI 文段改写：按钮（两字标题 + 提示词）可自定义 ----------------
    // 2.7 槽位布局：0=改写、1=问答、2=分点（已并入问答，隐藏但保留）、3=AI检测。
    //   面板只画 0/1 两颗；设置页画 0/1/3 三行；AI检测的提示词供工具条「测」面板参考。
    //   故意跳过 2 而不是重排成 0/1/2 —— 这样老 prefs 里已有的自定义不会串到分点槽上。
    public static final String RW_PREFS = "casamila_rewrite";
    public static final String[] RW_DEF_TITLES  = { "改写", "问答", "分点", "AI检测" };
    // 2.5：三条默认提示词改为「以资料为准」——用户上传资料就是想让 AI 据资料纠正文字，
    // 2.4 那版"不增删观点、专名数字保持原样"把资料锁死了，等于资料白传。
    public static final String[] RW_DEF_PROMPTS = {
        // 0 改写：以资料为准纠正称谓/术语/数字/事实，再润色语气（默认不带资料时只调语气）
        "你是中文文字编辑。用户会提供一份「参考资料」（可能为空）和一段「待改写文字」。"
        + "按顺序处理："
        + "①以参考资料为准纠正：待改写文字里的称谓、术语、产品名、人名机构名、数字、日期、事实表述"
        + "若与参考资料不一致，按参考资料改正或补全，资料里的说法优先；资料里没有的不要臆造。"
        + "②在事实准确的前提下，把措辞调整得更正式、委婉、得体，去掉口语、网络用语、生硬命令式和情绪化表达。"
        + "③不新增参考资料里也没有的观点或承诺。若没有提供参考资料，只做第②步语气润色并保持事实不变。"
        + "只输出处理后的整段正文，不要解释、不要标题、不要前后缀、不要使用 Markdown。",
        // 1 问答（2.9 起改为「资料问答」）：用户提问 → 只根据资料回答，不再是改写文字
        "你是资料问答助手。用户会提供一份「资料」和一个「问题」。"
        + "严格只根据资料回答问题：先用资料里的事实、术语、数字、日期和口径作答；"
        + "资料里有明确答案的就照资料说，资料里没有的信息就明确说「资料里没有提到」，绝不臆造、不补充资料外的承诺。"
        + "回答简明、条理清楚，必要时用 1/2/3 分点，每条一句。"
        + "只输出答案正文，不要复述整份资料、不要解释你是怎么找的、不要写「根据资料」这类前缀、不要使用 Markdown 表格。",
        // 2 分点：面板与设置页都不显示，仅保留旧默认供 prefs 兼容
        "把下面文字的观点整理成 1/2/3 分点，条理清晰，只输出整理后的结果，不要解释。",
        // 3 AI检测：只读提示、不重写正文；参考资料一并用于判断说法是否与资料冲突
        "你是沟通内容检测员。用户会提供一段文字和可选的「参考资料」。"
        + "检查这段文字发出去后可能引起误解、冒犯、承诺过度或合规问题；"
        + "若提供了参考资料，还要检查文字中的称谓、术语、数字、事实、承诺是否与资料相符，"
        + "凡与资料冲突、资料未授权或资料里明确禁止的说法，都列为检测点。"
        + "逐条输出：原句片段 → 问题类型 → 依据（涉及资料时注明资料怎么说的）→ 更稳妥的替代表述。"
        + "只输出检查清单，不重写全文，不解释方法，不使用 Markdown 表格。"
    };

    private static SharedPreferences rwPrefs(Context c) {
        return c.getApplicationContext().getSharedPreferences(RW_PREFS, Context.MODE_PRIVATE);
    }

    /**
     * 2.5 一次性迁移：把手机里已保存的 2.4「锁死资料」旧提示词换成 2.5 新版。
     * 只动确实命中 2.4 特征串的槽位；用户自己改过的提示词原样保留；资料 d0~d3 一概不碰。
     * 迁移标志单独存，resetRwButtons 清空后也不影响（清了就没有旧文案可迁移）。
     */
    private static final String K_MIGRATED_25 = "prompts_migrated_25";
    private static void migratePrompts25(Context c) {
        try {
            SharedPreferences p = rwPrefs(c);
            if (p.getBoolean(K_MIGRATED_25, false)) return;
            SharedPreferences.Editor e = p.edit();
            String p0 = p.getString("p0", "");
            if (p0 != null && (p0.contains("不增删观点") || p0.contains("专有名词、数字、引用保持原样"))) {
                e.putString("p0", RW_DEF_PROMPTS[0]);
            }
            String p1 = p.getString("p1", "");
            if (p1 != null && p1.contains("不改变原意、不新增观点")) {
                e.putString("p1", RW_DEF_PROMPTS[1]);
            }
            String p3 = p.getString("p3", "");
            if (p3 != null && p3.contains("不重写全文，不解释方法")) {
                e.putString("p3", RW_DEF_PROMPTS[3]);
            }
            e.putBoolean(K_MIGRATED_25, true).apply();
        } catch (Throwable ignored) {}
    }

    /**
     * 2.9 一次性迁移：把老版「校对+分点」的问答提示词换成「资料问答」版。
     * 只动确实命中旧默认特征串的槽位 1；用户自己改过的提示词原样保留。
     */
    private static final String K_MIGRATED_29 = "prompts_migrated_29";
    private static void migratePrompts29(Context c) {
        try {
            SharedPreferences p = rwPrefs(c);
            if (p.getBoolean(K_MIGRATED_29, false)) return;
            String p1 = p.getString("p1", "");
            if (p1 != null && p1.contains("你是中文文字校对与整理编辑")) {
                p.edit().putString("p1", RW_DEF_PROMPTS[1]).apply();
            }
            p.edit().putBoolean(K_MIGRATED_29, true).apply();
        } catch (Throwable ignored) {}
    }

    public static String[] rwTitles(Context c) {
        String[] out = new String[4];
        SharedPreferences p = rwPrefs(c);
        for (int i = 0; i < 4; i++) {
            String s = p.getString("t" + i, "");
            if (s == null || s.trim().isEmpty()) s = RW_DEF_TITLES[i];
            s = s.trim();
            // 2.7：「风险」整体改名为「AI检测」，老 prefs 里保存的旧名就地兼容
            if (i == 3 && ("风险".equals(s) || "险".equals(s) || s.startsWith("风险"))) s = "AI检测";
            // 改名版：「润色」→「改写」、「专业」→「问答」，老 prefs 保存的旧按钮名就地兼容。
            //   只精确匹配这两个旧名；用户自己改过的其他标题一律不动。
            if (i == 0 && "润色".equals(s)) s = "改写";
            if (i == 1 && "专业".equals(s)) s = "问答";
            // 改写按钮仍是两字标题；AI检测档允许 4~6 字，不再被截成「AI」
            int max = (i == 3) ? 6 : 2;
            out[i] = s.length() > max ? s.substring(0, max) : s;
        }
        return out;
    }
    public static String[] rwPrompts(Context c) {
        migratePrompts25(c);   // 2.5：旧版"锁死资料"提示词一次性升级
        migratePrompts29(c);   // 2.9：旧版"校对分点"问答提示词一次性升级为"资料问答"
        String[] out = new String[4];
        SharedPreferences p = rwPrefs(c);
        for (int i = 0; i < 4; i++) {
            String s = p.getString("p" + i, "");
            if (s == null || s.trim().isEmpty()) s = RW_DEF_PROMPTS[i];
            out[i] = s;
        }
        return out;
    }
    public static void saveRwButtons(Context c, String[] titles, String[] prompts) {
        SharedPreferences.Editor e = rwPrefs(c).edit();
        for (int i = 0; i < 4; i++) {
            String t = (titles != null && titles.length > i && titles[i] != null) ? titles[i].trim() : "";
            String p = (prompts != null && prompts.length > i && prompts[i] != null) ? prompts[i] : "";
            e.putString("t" + i, t.isEmpty() ? RW_DEF_TITLES[i] : t);
            e.putString("p" + i, p.trim().isEmpty() ? RW_DEF_PROMPTS[i] : p);
        }
        e.apply();
    }
    /** M6.1：每个按钮可附一段自定义资料（如产品详细说明），改写时一起发给 AI。 */
    public static String[] rwDocs(Context c) {
        String[] out = new String[4];
        SharedPreferences p = rwPrefs(c);
        for (int i = 0; i < 4; i++) {
            String s = p.getString("d" + i, "");
            out[i] = s == null ? "" : s;
        }
        return out;
    }
    public static String rwDoc(Context c, int idx) {
        if (idx < 0 || idx > 3) return "";
        String s = rwPrefs(c).getString("d" + idx, "");
        return s == null ? "" : s;
    }
    /** 单独保存某个按钮的资料，不改变标题/提示词。 */
    public static void saveRwDoc(Context c, int idx, String doc) {
        if (idx < 0 || idx > 3) return;
        SharedPreferences.Editor e = rwPrefs(c).edit();
        e.putString("d" + idx, doc == null ? "" : doc);
        e.apply();
    }
    /** 保存标题/提示词时一并保存资料。 */
    public static void saveRwButtons(Context c, String[] titles, String[] prompts, String[] docs) {
        saveRwButtons(c, titles, prompts);
        SharedPreferences.Editor e = rwPrefs(c).edit();
        for (int i = 0; i < 4; i++) {
            String d = (docs != null && docs.length > i && docs[i] != null) ? docs[i] : "";
            e.putString("d" + i, d);
        }
        e.apply();
    }
    public static void resetRwButtons(Context c) {
        rwPrefs(c).edit().clear().apply();
    }

    /** 从长文本提取词库条目的提示词 */
    private static final String EXTRACT_PROMPT =
            "你是中文输入法的词库整理助手。从用户给的文本中提取值得加入输入法词库的词条，"
          + "优先专业术语、专有名词、固定搭配、常用多字短语。"
          + "不要提取单字、虚词、整句、标点、数字、纯英文。"
          + "按重要程度从高到低，最多 40 个，每个 2 到 6 个字，必须不重复。"
          + "只输出一行 JSON 数组，不要代码块、不要解释、不要换行："
          + "[{\"w\":\"词语\",\"p\":\"拼音连写小写无空格\"}]"
          + "p 是 w 的标准普通话拼音（字母，不加声调、不加空格）。";

    private DeepSeekClient() {}

    public static SharedPreferences prefs(Context c) {
        return c.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    public static String getKey(Context c)   { return prefs(c).getString(K_KEY, "").trim(); }
    public static String getUrl(Context c)   { return normalizeUrl(prefs(c).getString(K_URL, DEF_URL)); }
    public static String getModel(Context c) { return normalizeModel(prefs(c).getString(K_MODEL, DEF_MODEL)); }

    /**
     * 把用户填的地址归一化为可直接 POST 的完整 chat/completions 地址。
     * 兼容三种填法：基础域名、带 /v1 的兼容域名、已是完整地址。
     */
    public static String normalizeUrl(String raw) {
        String u = raw == null ? "" : raw.trim();
        if (u.isEmpty()) u = DEF_URL;
        while (u.endsWith("/")) u = u.substring(0, u.length() - 1);
        if (u.endsWith("/chat/completions")) return u;
        return u + "/chat/completions";
    }

    /**
     * 接口说明：把用户填的地址剥掉尾部 /chat/completions 与多余斜杠，得到基础域名，
     * 供 GET {base}/models 拉模型列表。兼容基础域名 / 带 /v1 / 完整地址三种填法。
     */
    public static String modelsBaseUrl(String raw) {
        String u = raw == null ? "" : raw.trim();
        if (u.isEmpty()) u = DEF_URL;
        while (u.endsWith("/")) u = u.substring(0, u.length() - 1);
        if (u.endsWith("/chat/completions")) {
            u = u.substring(0, u.length() - "/chat/completions".length());
        }
        while (u.endsWith("/")) u = u.substring(0, u.length() - 1);
        return u;
    }

    /**
     * 拉取该 Key 可用的模型列表（对齐接口说明的 fetchModels）。
     * GET {base}/models，扫描响应里所有 "id" 字段、去重、按出现顺序返回。
     * 服务商不支持 /models 时返回 ok=false 并给友好提示，不影响手填模型名。
     * 必须在后台线程调用。
     */
    public static ModelList fetchModels(Context c) {
        ModelList r = new ModelList();
        String key = getKey(c);
        if (key.isEmpty()) { r.error = "未填写 API Key，请先填写"; return r; }
        String url = modelsBaseUrl(prefs(c).getString(K_URL, DEF_URL)) + "/models";
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(url).openConnection();
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(20000);   // 对齐接口说明：连接 20s
            conn.setReadTimeout(30000);      // 对齐接口说明：读取 30s
            conn.setRequestProperty("Authorization", "Bearer " + key);
            int code = conn.getResponseCode();
            String resp = readAll(code >= 200 && code < 300 ? conn.getInputStream() : conn.getErrorStream());
            if (code < 200 || code >= 300) {
                r.error = "HTTP " + code + friendlyHttp(resp);
                return r;
            }
            LinkedHashSet<String> ids = new LinkedHashSet<>();
            int i = resp.indexOf("\"id\"");
            while (i >= 0) {
                int colon = resp.indexOf(':', i + 4);
                int q1 = colon < 0 ? -1 : resp.indexOf('"', colon + 1);
                if (q1 < 0) break;
                int q2 = resp.indexOf('"', q1 + 1);
                if (q2 < 0) break;
                String id = resp.substring(q1 + 1, q2).trim();
                if (!id.isEmpty()) ids.add(id);
                i = resp.indexOf("\"id\"", q2 + 1);
            }
            r.models.addAll(ids);
            if (r.models.isEmpty()) {
                r.error = "接口未返回模型列表，可手动填写模型名";
                return r;
            }
            r.ok = true;
            return r;
        } catch (Throwable t) {
            r.error = "网络异常：" + t.getClass().getSimpleName();
            return r;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    /** HTTP 错误响应里截取一小段提示，避免整段 JSON 刷屏。 */
    private static String friendlyHttp(String resp) {
        if (resp == null) return "";
        String s = resp.trim();
        if (s.length() > 120) s = s.substring(0, 120) + "…";
        return s.isEmpty() ? "" : "：" + s;
    }

    /** 把已停用的旧模型名映射到当前可用模型，避免 404 "Model Not Exist"。 */
    public static String normalizeModel(String raw) {
        String m = raw == null ? "" : raw.trim();
        if (m.isEmpty()) return DEF_MODEL;
        if (m.equals("deepseek-chat") || m.equals("deepseek-reasoner")
                || m.equals("deepseek-v3") || m.equals("deepseek-r1")) {
            return DEF_MODEL;
        }
        return m;
    }
    public static boolean isEnabled(Context c) {
        return prefs(c).getBoolean(K_ON, true) && !getKey(c).isEmpty();
    }

    public static void save(Context c, String key, String url, String model, boolean enabled) {
        prefs(c).edit()
                .putString(K_KEY, key == null ? "" : key.trim())
                .putString(K_URL, url == null ? "" : url.trim())
                .putString(K_MODEL, model == null ? "" : model.trim())
                .putBoolean(K_ON, enabled)
                .apply();
    }

    /**
     * M6.0 文段改写：把一整段文字按某种处理方式改写，返回改写后的纯文本。
     * 主动触发、一次往返；必须在后台线程调用。
     *
     * @param prompt 该按钮的提示词（system），为空时用默认「改写」那套
     * @param source 待改写的原文（锁定的会话原文，不是上一次的改写稿）
     * @return 改写后的文字；失败或未配置返回 null
     */
    public static String rewriteText(Context c, String prompt, String source) {
        return rewriteText(c, prompt, source, "");
    }

    /**
     * M6.1：带自定义资料的文段改写。doc 是该按钮在设置页附加的资料（如产品详细说明），
     * 作为背景知识一起发给 AI，让「问答」等按钮能针对这份资料改写。doc 为空时行为与旧版一致。
     */
    public static String rewriteText(Context c, String prompt, String source, String doc) {
        String key = getKey(c);
        if (key.isEmpty()) { lastStatus = "未填写 Key"; return null; }
        if (source == null) source = "";
        if (source.length() > 2000) source = source.substring(0, 2000);
        String sys = (prompt == null || prompt.trim().isEmpty()) ? RW_DEF_PROMPTS[0] : prompt.trim();
        if (doc != null) doc = doc.trim();
        if (doc == null) doc = "";
        if (doc.length() > 20000) doc = doc.substring(0, 20000); // M6.19：资料库上限，避免超长请求

        HttpURLConnection conn = null;
        try {
            URL url = new URL(normalizeUrl(getUrl(c)));
            conn = (HttpURLConnection) url.openConnection();
            conn.setConnectTimeout(20000);   // 对齐接口说明：连接 20s
            conn.setReadTimeout(60000);      // 对齐接口说明：读取 60s（长文本改写给足时间）
            conn.setRequestMethod("POST");
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
            conn.setRequestProperty("Authorization", "Bearer " + key);

            JSONArray messages = new JSONArray();
            messages.put(new JSONObject().put("role", "system").put("content", sys));
            String userText;
            if (!doc.isEmpty()) {
                // 2.5：资料是「权威口径」——明确要求据此纠正文字里的称谓/术语/数字/事实，
                // 不再只是含糊的"参考"。仍然遵守「只输出改写结果、不复述资料」的约定。
                userText = "以下是权威参考资料。请严格以它为准，纠正待改写文字中与资料不符的称谓、术语、"
                        + "产品名、数字、日期和事实表述，资料里没有的一律不要臆造；"
                        + "在事实准确的前提下按系统要求处理文字。只输出改写结果，不要复述资料、不要解释：\n"
                        + doc + "\n\n待改写文字：\n" + source;
            } else {
                userText = "待改写文字：\n" + source;
            }
            messages.put(new JSONObject().put("role", "user").put("content", userText));

            JSONObject body = new JSONObject();
            body.put("model", getModel(c));
            body.put("messages", messages);
            body.put("temperature", 0.4);      // 对齐接口说明的 0.4：稳中有变
            body.put("max_tokens", 1200);      // 整段改写，给足空间，别被截断
            body.put("stream", false);

            byte[] payload = body.toString().getBytes(StandardCharsets.UTF_8);
            try (OutputStream os = conn.getOutputStream()) {
                os.write(payload);
            }

            int code = conn.getResponseCode();
            InputStream is = code >= 200 && code < 300 ? conn.getInputStream() : conn.getErrorStream();
            String resp = readAll(is);
            if (code < 200 || code >= 300) {
                lastStatus = "改写失败：HTTP " + code;
                Log.w(TAG, "rewrite HTTP " + code + " " + resp);
                return null;
            }
            JSONObject json = new JSONObject(resp);
            JSONArray choices = json.optJSONArray("choices");
            if (choices == null || choices.length() == 0) {
                lastStatus = "模型未返回内容";
                return null;
            }
            JSONObject msg = choices.getJSONObject(0).optJSONObject("message");
            String content = msg != null ? msg.optString("content", "") : "";
            String out = cleanRewriteOutput(content);
            if (out.isEmpty()) {
                lastStatus = "改写结果为空";
                return null;
            }
            lastStatus = "改写成功";
            return out;
        } catch (Throwable t) {
            lastStatus = "改写失败：" + t.getClass().getSimpleName();
            Log.w(TAG, "rewrite failed", t);
            return null;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    /**
     * 2.9：资料问答——用户提一个问题，AI 只根据该按钮的资料回答（不做改写）。
     * 与 rewriteText 的区别：system 用问答提示词，user 消息是「资料 + 用户的问题」，
     * 并明确要求「资料没有就说没有、不臆造」。没有资料时直接提示用户去后台上传。
     * 必须在后台线程调用。
     *
     * @param prompt 该按钮的提示词（system），为空时用默认「资料问答」那套
     * @param question 用户提的问题
     * @param doc 该按钮自己资料库的资料（含附加资料），可为空
     * @return 回答正文；失败或未配置返回 null
     */
    public static String answerFromDoc(Context c, String prompt, String question, String doc) {
        String key = getKey(c);
        if (key.isEmpty()) { lastStatus = "未填写 Key"; return null; }
        if (question == null) question = "";
        if (question.length() > 2000) question = question.substring(0, 2000);
        String sys = (prompt == null || prompt.trim().isEmpty()) ? RW_DEF_PROMPTS[1] : prompt.trim();
        if (doc == null) doc = "";
        doc = doc.trim();
        if (doc.length() > 20000) doc = doc.substring(0, 20000);

        HttpURLConnection conn = null;
        try {
            URL url = new URL(normalizeUrl(getUrl(c)));
            conn = (HttpURLConnection) url.openConnection();
            conn.setConnectTimeout(20000);
            conn.setReadTimeout(60000);
            conn.setRequestMethod("POST");
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
            conn.setRequestProperty("Authorization", "Bearer " + key);

            JSONArray messages = new JSONArray();
            messages.put(new JSONObject().put("role", "system").put("content", sys));
            String userText;
            if (!doc.isEmpty()) {
                userText = "下面是可供回答问题的资料。请严格只依据资料回答末尾的问题；"
                        + "资料里没有的信息就说「资料里没有提到」，不要臆造、不要补充资料之外的承诺。"
                        + "只输出答案正文，不要复述资料、不要解释：\n\n"
                        + "【资料】\n" + doc + "\n\n【用户的问题】\n" + question;
            } else {
                userText = "【用户的问题】\n" + question
                        + "\n\n（注意：当前没有附带任何资料。请明确告诉用户：还没有给这个按钮上传资料，"
                        + "请先在「米拉之家」App 设置里给这个按钮添加资料；不要凭空编造答案。）";
            }
            messages.put(new JSONObject().put("role", "user").put("content", userText));

            JSONObject body = new JSONObject();
            body.put("model", getModel(c));
            body.put("messages", messages);
            body.put("temperature", 0.4);
            body.put("max_tokens", 1200);
            body.put("stream", false);

            byte[] payload = body.toString().getBytes(StandardCharsets.UTF_8);
            try (OutputStream os = conn.getOutputStream()) { os.write(payload); }

            int code = conn.getResponseCode();
            InputStream is = code >= 200 && code < 300 ? conn.getInputStream() : conn.getErrorStream();
            String resp = readAll(is);
            if (code < 200 || code >= 300) {
                lastStatus = "问答失败：HTTP " + code;
                Log.w(TAG, "ask HTTP " + code + " " + resp);
                return null;
            }
            JSONObject json = new JSONObject(resp);
            JSONArray choices = json.optJSONArray("choices");
            if (choices == null || choices.length() == 0) {
                lastStatus = "模型未返回内容";
                return null;
            }
            JSONObject msg = choices.getJSONObject(0).optJSONObject("message");
            String content = msg != null ? msg.optString("content", "") : "";
            String out = cleanRewriteOutput(content);
            if (out.isEmpty()) {
                lastStatus = "回答内容为空";
                return null;
            }
            lastStatus = "问答成功";
            return out;
        } catch (Throwable t) {
            lastStatus = "问答失败：" + t.getClass().getSimpleName();
            Log.w(TAG, "ask failed", t);
            return null;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    /**
     * 清洗改写结果：剥掉 ``` 围栏、去掉首尾包裹性引号与空白，保留段内换行和标点。
     * 手写逐字扫描，不用正则（吸取 M3.9 静态正则在 Android ICU 上崩溃的教训）。
     */
    private static String cleanRewriteOutput(String s) {
        if (s == null) return "";
        String t = s.trim();
        // 去 ``` 或 ```text 围栏
        int last = t.lastIndexOf("```");
        if (last >= 0) {
            int first = t.indexOf("```");
            if (first < last) {
                String inner = t.substring(first + 3, last);
                int nl = inner.indexOf('\n');
                if (nl >= 0 && inner.substring(0, nl).trim().length() <= 8) {
                    inner = inner.substring(nl + 1);   // 丢掉 ```json 这类语言标记行
                }
                t = inner.trim();
            } else {
                t = t.replace("```", "").trim();
            }
        }
        // 去掉首尾成对引号（模型偶尔给整段加引号）
        while (t.length() >= 2) {
            char a = t.charAt(0), b = t.charAt(t.length() - 1);
            boolean lead = (a == '"' || a == '\'' || a == '“' || a == '”' || a == '「');
            boolean tail = (b == '"' || b == '\'' || b == '“' || b == '”' || b == '」');
            if (lead && tail) { t = t.substring(1, t.length() - 1).trim(); }
            else break;
        }
        return t;
    }

    /**
     * 从长文本（专业文献、资料）里提取适合入词库的新词，带 AI 注音。
     * 必须放在后台线程调用。
     */
    public static List<String[]> extractWords(Context c, String text) {
        List<String[]> out = new ArrayList<>();
        String key = getKey(c);
        if (key.isEmpty() || text == null || text.trim().isEmpty()) return out;
        String body0 = text.trim();
        if (body0.length() > 6000) body0 = body0.substring(0, 6000);

        HttpURLConnection conn = null;
        try {
            URL url = new URL(normalizeUrl(getUrl(c)));
            conn = (HttpURLConnection) url.openConnection();
            conn.setConnectTimeout(8000);
            conn.setReadTimeout(45000);
            conn.setRequestMethod("POST");
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
            conn.setRequestProperty("Authorization", "Bearer " + key);

            JSONArray messages = new JSONArray();
            messages.put(new JSONObject().put("role", "system").put("content", EXTRACT_PROMPT));
            messages.put(new JSONObject().put("role", "user").put("content", body0));

            JSONObject body = new JSONObject();
            body.put("model", getModel(c));
            body.put("messages", messages);
            body.put("temperature", 0.1);
            body.put("max_tokens", 1200);
            body.put("stream", false);

            byte[] payload = body.toString().getBytes(StandardCharsets.UTF_8);
            try (OutputStream os = conn.getOutputStream()) {
                os.write(payload);
            }

            int code = conn.getResponseCode();
            String resp = readAll(code >= 200 && code < 300 ? conn.getInputStream() : conn.getErrorStream());
            if (code < 200 || code >= 300) {
                lastStatus = "提取失败：HTTP " + code;
                Log.w(TAG, "extract HTTP " + code + " " + resp);
                return out;
            }
            JSONObject json = new JSONObject(resp);
            JSONArray choices = json.optJSONArray("choices");
            if (choices == null || choices.length() == 0) return out;
            JSONObject msg = choices.getJSONObject(0).optJSONObject("message");
            String content = msg != null ? msg.optString("content", "") : "";
            out = parseWordArray(content);
            lastStatus = "提取到 " + out.size() + " 个新词";
            return out;
        } catch (Throwable t) {
            lastStatus = "提取失败：" + t.getClass().getSimpleName();
            Log.w(TAG, "提取新词失败", t);
            return out;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    /** 解析提取结果：兼容 [{"w","p"}] 与 {"words":[...]} */
    private static List<String[]> parseWordArray(String content) {
        List<String[]> out = new ArrayList<>();
        if (content == null) return out;
        try {
            int b = content.indexOf('['), e = content.lastIndexOf(']');
            JSONArray arr = null;
            if (b >= 0 && e > b) {
                arr = new JSONArray(content.substring(b, e + 1));
            } else {
                JSONObject o = new JSONObject(content);
                arr = o.optJSONArray("words");
            }
            if (arr == null) return out;
            for (int i = 0; i < arr.length() && out.size() < 40; i++) {
                JSONObject it = arr.optJSONObject(i);
                String w = it != null ? it.optString("w", "") : arr.optString(i, "");
                String p = it != null ? it.optString("p", "") : "";
                String word = clean(w);
                if (word.length() < 2 || word.length() > 8) continue;
                if (!isChineseWord(word)) continue;
                boolean dup = false;
                for (String[] x : out) if (x[0].equals(word)) { dup = true; break; }
                if (dup) continue;
                out.add(new String[]{word, cleanPinyin(p)});
            }
        } catch (Throwable ignored) {}
        return out;
    }

    private static boolean isChineseWord(String s) {
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < 0x4E00 || c > 0x9FFF) return false;
        }
        return true;
    }

    /**
     * 用输入框里当前的参数做一次真实请求，用来确认 API 到底通不通。
     * 不依赖是否已保存。必须在后台线程调用。
     */
    public static String[] testConnection(Context c, String key, String url, String model) {
        String k = key == null ? "" : key.trim();
        if (k.isEmpty()) return new String[]{"0", "Key 为空，请先填写"};
        String u = normalizeUrl(url);
        String m = normalizeModel(model);

        HttpURLConnection conn = null;
        try {
            URL uu = new URL(u);
            conn = (HttpURLConnection) uu.openConnection();
            conn.setConnectTimeout(8000);
            conn.setReadTimeout(15000);
            conn.setRequestMethod("POST");
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
            conn.setRequestProperty("Authorization", "Bearer " + k);

            JSONArray msgs = new JSONArray();
            msgs.put(new JSONObject().put("role", "user").put("content", "只回复两个字：可用"));
            JSONObject body = new JSONObject();
            body.put("model", m);
            body.put("messages", msgs);
            body.put("temperature", 0);
            body.put("max_tokens", 8);
            body.put("stream", false);

            byte[] payload = body.toString().getBytes(StandardCharsets.UTF_8);
            try (OutputStream os = conn.getOutputStream()) {
                os.write(payload);
            }

            int code = conn.getResponseCode();
            String resp = readAll(code >= 200 && code < 300 ? conn.getInputStream() : conn.getErrorStream());
            if (code == 200) {
                String reply = "";
                try {
                    JSONObject j = new JSONObject(resp);
                    JSONArray ch = j.optJSONArray("choices");
                    if (ch != null && ch.length() > 0) {
                        JSONObject msg = ch.getJSONObject(0).optJSONObject("message");
                        if (msg != null) reply = msg.optString("content", "").trim();
                    }
                } catch (Throwable ignored) {}
                lastStatus = "测试成功";
                return new String[]{"1", "连接成功（模型 " + m + "）"
                        + (reply.isEmpty() ? "" : "，回复：" + reply)};
            }

            String friendly;
            if (code == 401) friendly = "Key 无效或未授权（401）";
            else if (code == 402) friendly = "账户余额不足（402）";
            else if (code == 404) friendly = "地址或模型名不对（404，常见是模型名已停用，可填 deepseek-flash）";
            else if (code == 429) friendly = "请求太频繁（429）";
            else friendly = "服务器返回 HTTP " + code;
            String detail = resp == null ? "" : resp.trim();
            if (detail.length() > 160) detail = detail.substring(0, 160);
            lastStatus = friendly;
            return new String[]{"0", friendly + (detail.isEmpty() ? "" : "：" + detail)};
        } catch (Throwable t) {
            String msg = t.getClass().getSimpleName() + ": " + t.getMessage();
            lastStatus = "网络异常：" + msg;
            return new String[]{"0", "网络异常：" + msg};
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    /** 拼音清洗：去声调、去空格，只留小写字母和数字 */
    private static String cleanPinyin(String s) {
        if (s == null) return "";
        String base;
        try {
            base = Normalizer.normalize(s, Normalizer.Form.NFD).replaceAll("\\p{M}+", "");
        } catch (Throwable t) {
            base = s;
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < base.length() && sb.length() < 32; i++) {
            char c = Character.toLowerCase(base.charAt(i));
            if ((c >= 'a' && c <= 'z') || (c >= '0' && c <= '9')) sb.append(c);
        }
        return sb.toString();
    }

    /** 清洗词条：只保留第一行，去掉引号/标点/空白，限制 1~10 字（词库提词专用） */
    private static String clean(String s) {
        if (s == null) return "";
        s = s.trim();
        if (s.isEmpty()) return "";
        int nl = s.indexOf('\n');
        if (nl >= 0) s = s.substring(0, nl).trim();
        s = s.replaceAll("^[\"'“”‘’《》「」\\s]+", "")
             .replaceAll("[\"'“”‘’《》「」。，、！？；：,.!?;:\\s]+$", "")
             .trim();
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (Character.isLetterOrDigit(c)) sb.append(c);
        }
        s = sb.toString();
        if (s.length() > 10) s = s.substring(0, 10);
        return s;
    }

    private static String readAll(InputStream is) throws Exception {
        if (is == null) return "";
        try (InputStream in = is; ByteArrayOutputStream bos = new ByteArrayOutputStream()) {
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) != -1) bos.write(buf, 0, n);
            return bos.toString("UTF-8");
        }
    }
}
