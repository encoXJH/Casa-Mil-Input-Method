package com.casamila.ime;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** Parses non-streaming Chat Completions. Reasoning is metadata, never a substitute for an answer. */
public final class ProjectAnalysisResponse {
    private ProjectAnalysisResponse() {}

    public static final class Result {
        public final String text, diagnostic;
        private Result(String text, String diagnostic) { this.text = text; this.diagnostic = diagnostic; }
    }

    /** The diagnostic contains allowlisted metadata only; no model text, reasoning or response body. */
    public static final class ResponseException extends IllegalArgumentException {
        public final String diagnostic;
        private ResponseException(String message, String diagnostic) {
            super(message + "\n诊断：" + diagnostic);
            this.diagnostic = diagnostic;
        }
    }

    public static Result parse(String json) {
        JSONObject response;
        if (json == null || json.trim().isEmpty())
            throw fail("AI接口返回为空，未收到可解析的分析响应。", diagnostic(null, null, null));
        try { response = new JSONObject(json); }
        catch (JSONException | RuntimeException e) {
            // Parser exception messages may include the original response, so never forward them.
            throw fail("AI接口返回的不是有效JSON，无法读取分析结果。", diagnostic(null, null, null));
        }
        JSONArray choices = response.optJSONArray("choices");
        if (choices == null)
            throw fail("AI接口返回格式不正确：缺少有效的 choices 列表。", diagnostic(response, null, null));
        if (choices.length() == 0)
            throw fail("模型没有返回候选结果（choices为空），请稍后重新分析。", diagnostic(response, null, null));
        JSONObject choice;
        try { choice = choices.getJSONObject(0); }
        catch (JSONException | RuntimeException e) {
            throw fail("AI接口返回格式不正确：choices[0]必须是对象。", diagnostic(response, null, null));
        }
        JSONObject message = choice.optJSONObject("message");
        String meta = diagnostic(response, choice, message);
        Object rawFinish = choice.opt("finish_reason");
        if (!choice.has("finish_reason") || choice.isNull("finish_reason"))
            throw fail("AI接口缺少有效结束状态（finish_reason），无法确认分析是否完成。", meta);
        if (!(rawFinish instanceof String))
            throw fail("AI接口返回格式不正确：finish_reason必须是字符串。", meta);
        String finish = (String) rawFinish;
        // Finish reasons explain a blank answer. Inspect them before testing content emptiness.
        switch (finish) {
            case "content_filter":
                throw fail("AI服务因内容审核终止本次分析，未生成可用的分析结果。", meta);
            case "aborted":
                throw fail("AI服务中断了本次生成，请稍后重新分析。", meta);
            case "insufficient_system_resource":
                throw fail("AI服务推理资源不足，本次生成已中断，请稍后重新分析。", meta);
            case "tool_calls":
                throw fail("AI接口返回了工具调用，尚未返回最终分析正文；请检查模型和接口配置。", meta);
            case "stop": case "length": break;
            default:
                throw fail("AI接口返回了无法识别的结束状态，请检查模型和接口兼容性。", meta);
        }
        if (message == null)
            throw fail("AI接口返回格式不正确：缺少有效的 message 对象。", meta);
        if (!message.has("content"))
            throw fail("AI接口返回格式不正确：message中缺少 content 正文字段。", meta);
        Object rawContent = message.opt("content");
        if (!message.isNull("content") && !(rawContent instanceof String))
            throw fail("AI接口返回格式不正确：message.content必须是字符串或null。", meta);
        String text = rawContent instanceof String ? ((String) rawContent).trim() : "";
        Object reasoning = message.opt("reasoning_content");
        boolean hasReasoning = reasoning instanceof String && !((String) reasoning).trim().isEmpty();
        if ("length".equals(finish)) {
            if (text.isEmpty()) throw fail(hasReasoning
                    ? "模型输出额度已耗尽，仅收到推理内容，尚未生成最终分析正文；可在 AI 设置调整截图分析输出额度，或缩小本批聊天范围后重新分析。"
                    : "模型已达到本次输出额度上限，但没有返回分析正文；可在 AI 设置调整截图分析输出额度，或缩小本批聊天范围后重新分析。", meta);
            return new Result("【分析已截断】模型达到本次输出额度上限，以下为部分分析；可在 AI 设置调整截图分析输出额度，或缩小本批聊天范围后重新分析。\n\n" + text, meta);
        }
        if (text.isEmpty()) throw fail(hasReasoning
                ? "模型仅返回推理内容，未返回最终分析正文（结束状态为stop）；请稍后重试或检查模型配置。"
                : "模型已结束生成，但分析正文为空（content为空）；请稍后重试或检查模型配置。", meta);
        return new Result(text, meta);
    }

    private static ResponseException fail(String message, String diagnostic) {
        return new ResponseException(message, diagnostic);
    }

    private static String diagnostic(JSONObject response, JSONObject choice, JSONObject message) {
        JSONObject usage = response == null ? null : response.optJSONObject("usage");
        JSONObject details = usage == null ? null : usage.optJSONObject("completion_tokens_details");
        return "finish_reason=" + safeFinish(choice) + "; model=" + safeModel(response)
                + "; prompt_tokens=" + token(usage, "prompt_tokens")
                + "; completion_tokens=" + token(usage, "completion_tokens")
                + "; total_tokens=" + token(usage, "total_tokens")
                + "; reasoning_tokens=" + token(details, "reasoning_tokens")
                + "; content_chars=" + length(message, "content")
                + "; reasoning_chars=" + length(message, "reasoning_content");
    }
    private static String safeFinish(JSONObject choice) {
        if (choice == null || !choice.has("finish_reason") || choice.isNull("finish_reason")) return "missing";
        Object raw = choice.opt("finish_reason");
        if (!(raw instanceof String)) return "invalid";
        switch ((String) raw) {
            case "stop": case "length": case "content_filter": case "tool_calls":
            case "insufficient_system_resource": case "aborted": return (String) raw;
            default: return "other";
        }
    }
    private static String safeModel(JSONObject response) {
        if (response == null || !response.has("model") || response.isNull("model")) return "missing";
        Object raw = response.opt("model");
        if (!(raw instanceof String)) return "invalid";
        String model = (String) raw;
        // Return recognized model identifiers only. An arbitrary server string could echo source text or credentials.
        return model.length() <= 64 && model.matches("deepseek-(?:flash|chat|reasoner|(?:v[0-9]+(?:\\.[0-9]+)*|r[0-9]+)(?:-(?:pro|flash|lite|base))?(?:-[0-9]{4,8})?)")
                ? model : "other";
    }
    private static String token(JSONObject object, String key) {
        Object raw = object == null ? null : object.opt(key);
        if (!(raw instanceof Number)) return "unknown";
        Number number = (Number) raw;
        double value = number.doubleValue();
        return value >= 0 && value <= Integer.MAX_VALUE && value == number.longValue()
                ? Long.toString(number.longValue()) : "unknown";
    }
    private static String length(JSONObject object, String key) {
        if (object == null || !object.has(key)) return "missing";
        if (object.isNull(key)) return "0";
        Object raw = object.opt(key);
        return raw instanceof String ? Integer.toString(((String) raw).length()) : "invalid";
    }
}
