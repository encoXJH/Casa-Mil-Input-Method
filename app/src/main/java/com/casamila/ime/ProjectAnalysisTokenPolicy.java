package com.casamila.ime;

import java.net.URI;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Locale;

/** Output-token overrides are optional and scoped to an exact endpoint/model pair. No network or preferences. */
public final class ProjectAnalysisTokenPolicy {
    private static final int DEEPSEEK_MAX_TOKENS = 393216;
    private ProjectAnalysisTokenPolicy() {}

    /** null means automatic: the request must omit max_tokens and use the provider/model default. */
    public static Integer parseOverride(String endpoint, String model, String raw) {
        String value = trim(raw);
        if (value.isEmpty()) return null;
        for (int i = 0; i < value.length(); i++) {
            if (value.charAt(i) < '0' || value.charAt(i) > '9')
                throw new IllegalArgumentException("最大输出tokens需填写正整数，留空则使用模型默认值。");
        }
        int parsed;
        try { parsed = Integer.parseInt(value); }
        catch (NumberFormatException e) {
            throw new IllegalArgumentException("最大输出tokens超出可填写范围，请填写1至2147483647，或留空使用模型默认值。");
        }
        if (parsed <= 0)
            throw new IllegalArgumentException("最大输出tokens必须大于0，留空则使用模型默认值。");
        int maximum = knownMaxTokens(endpoint, model);
        if (maximum > 0 && parsed > maximum)
            throw new IllegalArgumentException("当前DeepSeek官方模型的最大输出上限为393216 tokens，请填写不超过该上限的正整数，或留空使用模型默认值。");
        return parsed;
    }

    /** Recognize only documented HTTPS Chat Completions endpoints and explicitly supported model names. */
    public static boolean isKnownDeepSeek(String endpoint, String model) {
        String selected = trim(model);
        if (!"deepseek-flash".equals(selected) && !"deepseek-v4-pro".equals(selected)
                && !"deepseek-v4-flash".equals(selected) && !"deepseek-v4-flash-vision-exp".equals(selected)) return false;
        URI uri = uri(endpoint);
        if (uri == null || !"https".equalsIgnoreCase(uri.getScheme())
                || !"api.deepseek.com".equalsIgnoreCase(uri.getHost())
                || (uri.getPort() != -1 && uri.getPort() != 443)
                || uri.getRawUserInfo() != null || uri.getRawQuery() != null || uri.getRawFragment() != null) return false;
        String path = withoutTrailingSlashes(uri.getRawPath());
        return "/chat/completions".equals(path) || "/v1/chat/completions".equals(path);
    }

    /** 0 means unknown; never transfer a vendor limit to another endpoint or an unknown model. */
    public static int knownMaxTokens(String endpoint, String model) {
        return isKnownDeepSeek(endpoint, model) ? DEEPSEEK_MAX_TOKENS : 0;
    }

    /** A stable 64-character lowercase SHA-256, with path/query and model case kept distinct. */
    public static String settingKey(String endpoint, String model) {
        String identity = normalizedEndpoint(endpoint) + "\n" + trim(model);
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(identity.getBytes(StandardCharsets.UTF_8));
            char[] hex = "0123456789abcdef".toCharArray();
            StringBuilder result = new StringBuilder(digest.length * 2);
            for (byte value : digest) { int unsigned = value & 255; result.append(hex[unsigned >>> 4]).append(hex[unsigned & 15]); }
            return result.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("系统无法生成模型设置标识，请重试。");
        }
    }

    private static String normalizedEndpoint(String endpoint) {
        String raw = trim(endpoint);
        URI uri = uri(raw);
        if (uri == null || uri.getScheme() == null || uri.getHost() == null) return withoutTrailingSlashes(raw);
        String scheme = uri.getScheme().toLowerCase(Locale.ROOT), host = uri.getHost().toLowerCase(Locale.ROOT);
        int port = uri.getPort();
        if (("https".equals(scheme) && port == 443) || ("http".equals(scheme) && port == 80)) port = -1;
        StringBuilder normalized = new StringBuilder(scheme).append("://");
        if (uri.getRawUserInfo() != null) normalized.append(uri.getRawUserInfo()).append('@');
        normalized.append(host);
        if (port != -1) normalized.append(':').append(port);
        normalized.append(withoutTrailingSlashes(uri.getRawPath()));
        if (uri.getRawQuery() != null) normalized.append('?').append(uri.getRawQuery());
        if (uri.getRawFragment() != null) normalized.append('#').append(uri.getRawFragment());
        return normalized.toString();
    }
    private static URI uri(String endpoint) {
        try { return new URI(trim(endpoint)); }
        catch (URISyntaxException | IllegalArgumentException e) { return null; }
    }
    private static String withoutTrailingSlashes(String value) {
        if (value == null) return "";
        int end = value.length();
        while (end > 0 && value.charAt(end - 1) == '/') end--;
        return value.substring(0, end);
    }
    private static String trim(String value) {
        if (value == null) return "";
        int start = 0, end = value.length();
        while (start < end && whitespace(value.charAt(start))) start++;
        while (end > start && whitespace(value.charAt(end - 1))) end--;
        return value.substring(start, end);
    }
    private static boolean whitespace(char value) { return Character.isWhitespace(value) || Character.isSpaceChar(value); }
}
