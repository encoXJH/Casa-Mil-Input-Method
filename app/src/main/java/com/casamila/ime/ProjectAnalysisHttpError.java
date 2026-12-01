package com.casamila.ime;

import org.json.JSONException;
import org.json.JSONObject;

import java.util.Arrays;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Safe explanations of failed AI HTTP requests. Provider text is classified, never displayed. */
public final class ProjectAnalysisHttpError {
    private static final int MAX_ERROR_CHARS = 65536;
    private static final int MAX_MESSAGE_CHARS = 8192;
    private static final Set<String> SAFE_LABELS = new HashSet<>(Arrays.asList(
            "invalid_request_error", "invalid_request", "invalid_parameter_error", "invalid_parameter",
            "invalid_params", "invalid_argument", "bad_request", "validation_error", "parameter_validation_error",
            "invalid_value", "unsupported_value", "unsupported_parameter", "out_of_range",
            "max_tokens_exceeded", "max_completion_tokens_exceeded", "max_output_tokens_exceeded",
            "context_length_exceeded", "context_window_exceeded", "prompt_too_long", "input_too_long",
            "authentication_error", "invalid_api_key", "unauthorized", "permission_error", "permission_denied",
            "insufficient_quota", "insufficient_balance", "quota_exceeded", "rate_limit_exceeded", "rate_limit_error",
            "model_not_found", "not_found", "server_error", "internal_server_error", "service_unavailable",
            "overloaded_error", "insufficient_system_resource", "request_too_large"));
    private static final Pattern OUTPUT_PARAMETER = Pattern.compile(
            "(?<![a-z0-9_])(?:max_tokens|max_completion_tokens|max_output_tokens)(?![a-z0-9_])");
    private static final Pattern CONTEXT_LIMIT = Pattern.compile(
            "(?:context[_ -](?:length|window)).{0,140}(?:exceed|too (?:long|large)|limit|上限|超出|超过)"
            + "|(?:maximum|max|limit).{0,28}context[_ -](?:length|window)"
            + "|(?:input|prompt)[ _-]*(?:token(?:s| count)?|length).{0,90}(?:exceed|too (?:long|large)|maximum|limit)"
            + "|(?:上下文|输入长度|输入内容).{0,70}(?:超出|超过|过长|上限)", Pattern.DOTALL);
    private static final Pattern OUTPUT_BOUND = Pattern.compile(
            "too (?:large|high)|exceed(?:s|ed)?"
            + "|(?:must|should|cannot|can not|may not|needs? to).{0,32}(?:<=|≤|less than|between|in (?:the )?(?:range|interval)|not exceed|at most|no more than)"
            + "|(?:valid|supported|allowed) (?:value )?range.{0,45}[0-9]"
            + "|(?:maximum|max|supports?|limit(?:ed)? to|up to|at most).{0,45}[0-9]{1,9}.{0,24}(?:output[ _-]*|completion[ _-]*|response[ _-]*)?tokens"
            + "|(?:超出|超过|大于|不能超过|不得超过|上限)"
            + "|(?:取值范围|有效范围|支持范围).{0,35}[0-9]", Pattern.DOTALL);

    private ProjectAnalysisHttpError() {}

    /**
     * All returned words and diagnostic labels are allowlisted. The key is intentionally never
     * interpolated, and provider message/code/type are never forwarded as arbitrary strings.
     */
    public static String describe(int status, String jsonError, String secretKey) {
        Details details = parse(jsonError);
        String explanation;
        switch (status) {
            case 401: case 403:
                explanation = "API Key 无效、已失效或缺少当前模型访问权限，请检查 AI 设置。";
                break;
            case 402:
                explanation = "AI 接口余额不足，请充值或更换可用接口。";
                break;
            case 404:
                explanation = "接口地址或模型不存在，请检查 AI 设置中的接口地址和模型名称。";
                break;
            case 413:
                explanation = "本批分析内容超过接口请求大小限制，请精简工程资料或拆分聊天后重新分析。";
                break;
            case 429:
                explanation = "请求过于频繁或接口额度已用完，请稍后重试或检查服务商额度。";
                break;
            case 400: case 422:
                if (contextLimit(details)) {
                    explanation = "本批分析内容超过当前模型的上下文容量，请精简工程资料或拆分聊天后重新分析。";
                } else if (outputLimit(details)) {
                    explanation = "截图分析输出额度不被当前模型支持，请在 AI 设置清空该额度恢复自动，或按服务商上限降低。";
                } else {
                    explanation = "请求参数被接口拒绝，请检查模型名称、接口地址和参数配置。";
                }
                break;
            default:
                explanation = status >= 500 && status <= 599
                        ? "AI 服务暂时不可用，请稍后重新分析。"
                        : "接口未接受请求，请检查接口地址、模型名称和服务商配置。";
                break;
        }
        String http = status >= 100 && status <= 599 ? Integer.toString(status) : "unknown";
        return "截图分析失败：" + explanation + "聊天文字已保存在工程中。\n诊断：HTTP=" + http
                + "; code=" + details.code + "; type=" + details.type;
    }

    private static boolean contextLimit(Details details) {
        return isContextCode(details.code) || isContextCode(details.type)
                || CONTEXT_LIMIT.matcher(details.message).find();
    }

    private static boolean isContextCode(String value) {
        return "context_length_exceeded".equals(value) || "context_window_exceeded".equals(value)
                || "input_too_long".equals(value) || "prompt_too_long".equals(value);
    }

    private static boolean outputLimit(Details details) {
        if (isOutputCode(details.code) || isOutputCode(details.type)) return true;
        Matcher parameter = OUTPUT_PARAMETER.matcher(details.message);
        while (parameter.find()) {
            // Require an output-limit phrase near the actual named setting. Mentioning a token
            // parameter alone (wrong type, unsupported field, unrelated rejection) is insufficient.
            String nearby = details.message.substring(Math.max(0, parameter.start() - 170),
                    Math.min(details.message.length(), parameter.end() + 240));
            if (OUTPUT_BOUND.matcher(nearby).find()) return true;
        }
        return false;
    }

    private static boolean isOutputCode(String value) {
        return "max_tokens_exceeded".equals(value) || "max_completion_tokens_exceeded".equals(value)
                || "max_output_tokens_exceeded".equals(value);
    }

    private static Details parse(String body) {
        if (body == null || body.trim().isEmpty() || body.length() > MAX_ERROR_CHARS)
            return new Details("missing", "missing", "");
        try {
            JSONObject error = new JSONObject(body).optJSONObject("error");
            if (error == null) return new Details("missing", "missing", "");
            Object rawMessage = error.opt("message");
            String message = rawMessage instanceof String ? (String) rawMessage : "";
            if (message.length() > MAX_MESSAGE_CHARS) message = message.substring(0, MAX_MESSAGE_CHARS);
            return new Details(label(error.isNull("code") ? null : error.opt("code")),
                    label(error.isNull("type") ? null : error.opt("type")), message.toLowerCase(Locale.ROOT));
        } catch (JSONException | RuntimeException ignored) {
            // JSON/parser exception text may contain original messages or credentials.
            return new Details("missing", "missing", "");
        }
    }

    private static String label(Object raw) {
        if (raw == null) return "missing";
        if (!(raw instanceof String)) return "invalid";
        String value = ((String) raw).trim().toLowerCase(Locale.ROOT);
        return SAFE_LABELS.contains(value) ? value : "other";
    }

    private static final class Details {
        final String code, type, message;
        Details(String code, String type, String message) { this.code = code; this.type = type; this.message = message; }
    }
}
