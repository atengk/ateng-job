package io.github.atengk.job.admin.web;

import jakarta.servlet.http.HttpServletRequest;

import java.util.regex.Pattern;

/**
 * 安全的控制台根路径与反向代理前缀（{@code X-Forwarded-Prefix}）解析辅助工具。
 *
 * <p>使用严格白名单正则清洗路径段，防御 {@code //evil.example} 协议相对 URL、查询串/锚点、
 * 路径穿越片段与控制字符注入，确保在非根 {@code context-path} 与反向代理网关下安全拼接。</p>
 *
 * @author Ateng
 * @since 2026-12-27
 */
public final class AdminPathHelper {

    public static final String FORWARDED_PREFIX_HEADER = "X-Forwarded-Prefix";
    public static final String API_V1_SUFFIX = "/api/v1";

    private static final Pattern SAFE_PREFIX_PATTERN = Pattern.compile("^(?:/[A-Za-z0-9._-]+)+$");

    private AdminPathHelper() {
    }

    public static String normalizeBasePath(String raw) {
        if (raw == null || raw.isBlank()) {
            return "/ateng-job";
        }
        String trimmed = raw.trim();
        if (!trimmed.startsWith("/")) {
            trimmed = "/" + trimmed;
        }
        while (trimmed.length() > 1 && trimmed.endsWith("/")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        return trimmed;
    }

    public static String resolvePublicBasePath(HttpServletRequest request, String configuredBasePath) {
        String forwarded = sanitizePrefix(request == null ? null : request.getHeader(FORWARDED_PREFIX_HEADER));
        String contextPath = sanitizePrefix(request == null ? null : request.getContextPath());
        String base = normalizeBasePath(configuredBasePath);
        if ("/".equals(base)) {
            String combined = forwarded + contextPath;
            return combined.isEmpty() ? "/" : combined;
        }
        return forwarded + contextPath + base;
    }

    public static String resolvePublicApiPrefix(HttpServletRequest request, String configuredBasePath) {
        String base = resolvePublicBasePath(request, configuredBasePath);
        return ("/".equals(base) ? "" : base) + API_V1_SUFFIX;
    }

    static String sanitizePrefix(String raw) {
        if (raw == null || raw.isBlank()) {
            return "";
        }
        // 多级代理可能以逗号分隔多个前缀，仅取最外层首个
        String candidate = raw.split(",", 2)[0].trim();
        if (candidate.isEmpty() || "/".equals(candidate)) {
            return "";
        }
        // 拒绝协议相对 URL（//evil.example）、任意控制/查询/锚点/矩阵参数/编码字符
        if (candidate.startsWith("//")) {
            return "";
        }
        if (!candidate.startsWith("/")) {
            candidate = "/" + candidate;
        }
        while (candidate.length() > 1 && candidate.endsWith("/")) {
            candidate = candidate.substring(0, candidate.length() - 1);
        }
        if (!SAFE_PREFIX_PATTERN.matcher(candidate).matches()) {
            return "";
        }
        for (String segment : candidate.substring(1).split("/")) {
            if (".".equals(segment) || "..".equals(segment)) {
                return "";
            }
        }
        return candidate;
    }
}
