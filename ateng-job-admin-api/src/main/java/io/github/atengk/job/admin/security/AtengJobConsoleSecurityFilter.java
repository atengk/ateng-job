package io.github.atengk.job.admin.security;

import io.github.atengk.job.admin.web.AdminPathHelper;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 控制台安全响应头过滤器：严格输出 {@code Content-Security-Policy: frame-ancestors} 白名单。
 *
 * <p>遵照 ADR-0005 安全硬规范：构造期拒绝通配符 {@code *} 与不透明 {@code null} / {@code 'null'} 起源，
 * 仅允许 {@code 'self'}、{@code 'none'} 或精确 {@code (scheme, host[, port])} 起源。</p>
 *
 * @author Ateng
 * @since 2026-12-27
 */
public final class AtengJobConsoleSecurityFilter extends OncePerRequestFilter {

    public static final String SSE_CACHE_CONTROL_VALUE = "no-cache, no-store, no-transform";

    private final String normalizedBasePath;
    private final String apiPrefix;
    private final String cspHeaderValue;

    public AtengJobConsoleSecurityFilter(String basePath, List<String> frameAncestors) {
        this.normalizedBasePath = AdminPathHelper.normalizeBasePath(basePath);
        this.apiPrefix = ("/".equals(this.normalizedBasePath) ? "" : this.normalizedBasePath)
                + AdminPathHelper.API_V1_SUFFIX;
        List<String> validated = validateFrameAncestors(frameAncestors);
        this.cspHeaderValue = "frame-ancestors " + String.join(" ", validated);
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String path = normalizeRequestPath(request);
        if ("/".equals(normalizedBasePath)) {
            return false;
        }
        return !(path.equals(normalizedBasePath) || path.startsWith(normalizedBasePath + "/"));
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request,
                                    HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {
        response.setHeader("Content-Security-Policy", cspHeaderValue);
        String path = normalizeRequestPath(request);
        if (path.equals(apiPrefix) || path.startsWith(apiPrefix + "/")) {
            response.setHeader("X-Content-Type-Options", "nosniff");
            // SSE 实时流路径保留 no-cache 与 no-transform，防止 Filter 先写 no-store 遮蔽控制器响应头
            if (isExecutionLogStreamPath(path)) {
                response.setHeader("Cache-Control", SSE_CACHE_CONTROL_VALUE);
            } else {
                response.setHeader("Cache-Control", "no-store");
            }
        }
        filterChain.doFilter(request, response);
    }

    private boolean isExecutionLogStreamPath(String path) {
        String prefix = apiPrefix + "/executions/";
        String suffix = "/logs/stream";
        if (!path.startsWith(prefix) || !path.endsWith(suffix)) {
            return false;
        }
        String idSegment = path.substring(prefix.length(), path.length() - suffix.length());
        return !idSegment.isEmpty() && idSegment.indexOf('/') < 0;
    }

    private String normalizeRequestPath(HttpServletRequest request) {
        String uri = request.getRequestURI();
        String contextPath = request.getContextPath();
        String path = (contextPath != null && !contextPath.isEmpty() && uri.startsWith(contextPath))
                ? uri.substring(contextPath.length())
                : uri;
        // 剥离 ;jsessionid=... 等 Servlet 矩阵参数，避免绕过安全响应头匹配
        String[] segments = path.split("/");
        StringBuilder cleaned = new StringBuilder(path.length());
        for (int i = 0; i < segments.length; i++) {
            String seg = segments[i];
            int semi = seg.indexOf(';');
            if (semi >= 0) {
                seg = seg.substring(0, semi);
            }
            if (i > 0) {
                cleaned.append('/');
            }
            cleaned.append(seg);
        }
        return cleaned.length() == 0 ? "/" : cleaned.toString();
    }

    /**
     * 校验并归一化 {@code ateng.job.console.frame-ancestors} 起源白名单。
     *
     * <p>严禁配置通配符 {@code *} 与不透明 {@code null} / {@code 'null'} 起源；
     * 仅允许 {@code 'self'}、{@code 'none'} 或精确 {@code http(s)://host[:port]} 起源。</p>
     */
    public static List<String> validateFrameAncestors(List<String> raw) {
        if (raw == null || raw.isEmpty()) {
            return List.of("'self'");
        }
        List<String> result = new ArrayList<>(raw.size());
        for (String item : raw) {
            if (item == null || item.isBlank()) {
                continue;
            }
            String token = item.trim();
            String lower = token.toLowerCase(Locale.ROOT);
            if ("*".equals(token) || "null".equals(lower) || "'null'".equals(lower)) {
                throw new IllegalArgumentException(
                        "ateng.job.console.frame-ancestors 严禁配置通配符 * 或 null 起源: " + token);
            }
            if ("'self'".equals(lower) || "'none'".equals(lower)) {
                result.add(lower);
                continue;
            }
            URI uri;
            try {
                uri = URI.create(token);
            } catch (IllegalArgumentException ex) {
                throw new IllegalArgumentException("非法的 frame-ancestors 起源: " + token, ex);
            }
            String scheme = uri.getScheme();
            String host = uri.getHost();
            if (scheme == null || (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme))
                    || host == null || host.isBlank()
                    || uri.getRawUserInfo() != null
                    || uri.getRawQuery() != null
                    || uri.getRawFragment() != null) {
                throw new IllegalArgumentException(
                        "frame-ancestors 仅允许 'self'/'none' 或精确 http(s)://host[:port] 起源: " + token);
            }
            String path = uri.getRawPath();
            if (path != null && !path.isEmpty() && !"/".equals(path)) {
                throw new IllegalArgumentException("frame-ancestors 起源不允许携带路径: " + token);
            }
            String normalized = token.endsWith("/") ? token.substring(0, token.length() - 1) : token;
            result.add(normalized);
        }
        return result.isEmpty() ? List.of("'self'") : List.copyOf(result);
    }
}
