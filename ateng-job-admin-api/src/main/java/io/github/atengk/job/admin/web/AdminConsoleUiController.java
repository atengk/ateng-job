package io.github.atengk.job.admin.web;

import io.github.atengk.job.admin.security.AdminContextResolver;
import io.github.atengk.job.admin.security.AtengJobConsoleSecurityFilter;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.Resource;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 单 Jar 内置 React 控制台 SPA 入口控制器（不实现 {@link AdminApiControllerMarker}，
 * 避免污染 OpenAPI 契约与 REST 异常切面）。
 *
 * <p>为保障 Vite {@code base: './'} 构建产物在任意非根 {@code context-path}、
 * 自定义 {@code base-path} 与反向代理 {@code X-Forwarded-Prefix} 下正确解析相对资源路径，
 * 访问无尾斜杠的控制台根路径时会返回 {@code 302 Found} 重定向至带尾斜杠地址；
 * 同时将服务端权威 {@code frame-ancestors} 白名单注入 {@code index.html} 的
 * {@code <meta name="ateng-job-allowed-origins">} 标签供前端桥接 SDK 与控制台严格校验。</p>
 *
 * @author Ateng
 * @since 2026-12-28
 */
@Controller
public final class AdminConsoleUiController {

    private static final String INDEX_CLASSPATH = "META-INF/resources/ateng-job/index.html";
    private static final MediaType TEXT_HTML_UTF8 = new MediaType("text", "html", StandardCharsets.UTF_8);
    private static final MediaType TEXT_PLAIN_UTF8 = new MediaType("text", "plain", StandardCharsets.UTF_8);
    private static final String MISSING_UI_MESSAGE =
            "ateng-job 控制台静态资源尚未打包。请使用 Maven -Pbuild-ui 构建单 Jar 产物，或运行 scripts/dev-stack.sh 启动前后端热更新联调。";
    private static final Pattern ALLOWED_ORIGINS_META_PATTERN = Pattern.compile(
            "<meta\\s+name=\"ateng-job-allowed-origins\"\\s+content=\"[^\"]*\"\\s*/?>");
    private static final Pattern AUTH_MODE_META_PATTERN = Pattern.compile(
            "<meta\\s+name=\"ateng-job-auth-mode\"\\s+content=\"[^\"]*\"\\s*/?>");
    private static final Pattern TENANT_HEADER_META_PATTERN = Pattern.compile(
            "<meta\\s+name=\"ateng-job-tenant-header\"\\s+content=\"[^\"]*\"\\s*/?>");

    private final String configuredBasePath;
    private final String normalizedBasePath;
    private final String allowedOriginsMetaValue;
    private final String authModeMetaValue;
    private final String tenantHeaderMetaValue;

    public AdminConsoleUiController(String configuredBasePath) {
        this(configuredBasePath, List.of("'self'"), "", AdminContextResolver.TENANT_HEADER);
    }

    public AdminConsoleUiController(String configuredBasePath, List<String> frameAncestors) {
        this(configuredBasePath, frameAncestors, "", AdminContextResolver.TENANT_HEADER);
    }

    public AdminConsoleUiController(String configuredBasePath, List<String> frameAncestors, String authMode) {
        this(configuredBasePath, frameAncestors, authMode, AdminContextResolver.TENANT_HEADER);
    }

    public AdminConsoleUiController(String configuredBasePath,
                                    List<String> frameAncestors,
                                    String authMode,
                                    String tenantHeader) {
        this.configuredBasePath = configuredBasePath;
        this.normalizedBasePath = AdminPathHelper.normalizeBasePath(configuredBasePath);
        List<String> validated = AtengJobConsoleSecurityFilter.validateFrameAncestors(frameAncestors);
        Set<String> deduplicated = new LinkedHashSet<>();
        for (String token : validated) {
            if (!"'none'".equals(token)) {
                deduplicated.add(token);
            }
        }
        this.allowedOriginsMetaValue = String.join(" ", deduplicated);
        this.authModeMetaValue = authMode == null ? "" : authMode.trim();
        this.tenantHeaderMetaValue = AdminContextResolver.validateTenantHeaderName(tenantHeader);
    }

    String allowedOriginsMetaValue() {
        return allowedOriginsMetaValue;
    }

    String authModeMetaValue() {
        return authModeMetaValue;
    }

    String tenantHeaderMetaValue() {
        return tenantHeaderMetaValue;
    }

    static String injectAllowedOriginsMeta(String html, String allowedOriginsValue) {
        return injectOrAppendMeta(html, ALLOWED_ORIGINS_META_PATTERN, "ateng-job-allowed-origins", allowedOriginsValue, false);
    }

    static String injectAuthModeMeta(String html, String authModeValue) {
        return injectOrAppendMeta(html, AUTH_MODE_META_PATTERN, "ateng-job-auth-mode", authModeValue, true);
    }

    static String injectTenantHeaderMeta(String html, String tenantHeaderValue) {
        return injectOrAppendMeta(html, TENANT_HEADER_META_PATTERN, "ateng-job-tenant-header", tenantHeaderValue, true);
    }

    private static String injectOrAppendMeta(String html,
                                             Pattern pattern,
                                             String metaName,
                                             String value,
                                             boolean appendIfMissing) {
        String safeAttr = escapeHtmlAttribute(value == null ? "" : value);
        String replacement = "<meta name=\"" + metaName + "\" content=\"" + safeAttr + "\" />";
        Matcher matcher = pattern.matcher(html);
        if (matcher.find()) {
            return matcher.replaceFirst(Matcher.quoteReplacement(replacement));
        }
        if (!appendIfMissing) {
            return html;
        }
        // 兼容未包含占位 meta 的旧版 index.html：在 </head> 前无侵入追加
        int headEnd = html.indexOf("</head>");
        if (headEnd >= 0) {
            return html.substring(0, headEnd) + "    " + replacement + "\n  " + html.substring(headEnd);
        }
        return html;
    }

    private static String escapeHtmlAttribute(String value) {
        StringBuilder out = new StringBuilder(value.length());
        for (int i = 0; i < value.length(); i++) {
            char ch = value.charAt(i);
            switch (ch) {
                case '&' -> out.append("&amp;");
                case '"' -> out.append("&quot;");
                case '<' -> out.append("&lt;");
                case '>' -> out.append("&gt;");
                case '\'' -> out.append("&#39;");
                default -> out.append(ch);
            }
        }
        return out.toString();
    }

    @GetMapping({
            "#{'${ateng.job.console.base-path:/ateng-job}'.trim().replaceAll('^/*$', '').replaceAll('/+$', '').replaceAll('^([^/])', '/$1')}",
            "#{'${ateng.job.console.base-path:/ateng-job}'.trim().replaceAll('^/*$', '').replaceAll('/+$', '').replaceAll('^([^/])', '/$1')}/",
            "#{'${ateng.job.console.base-path:/ateng-job}'.trim().replaceAll('^/*$', '').replaceAll('/+$', '').replaceAll('^([^/])', '/$1')}/index.html"
    })
    public ResponseEntity<?> serveIndex(HttpServletRequest request) {
        String appPath = extractAppRelativePath(request);
        if (!"/".equals(normalizedBasePath) && appPath.equals(normalizedBasePath)) {
            String publicBase = AdminPathHelper.resolvePublicBasePath(request, configuredBasePath);
            String location = publicBase + "/";
            String queryString = sanitizeQueryString(request.getQueryString());
            if (!queryString.isEmpty()) {
                location = location + "?" + queryString;
            }
            return ResponseEntity.status(HttpStatus.FOUND)
                    .header(HttpHeaders.LOCATION, location)
                    .cacheControl(CacheControl.noStore())
                    .build();
        }

        Resource indexResource = new ClassPathResource(INDEX_CLASSPATH);
        if (!indexResource.exists()) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND)
                    .contentType(TEXT_PLAIN_UTF8)
                    .cacheControl(CacheControl.noStore())
                    .body(MISSING_UI_MESSAGE);
        }
        String html;
        try {
            html = indexResource.getContentAsString(StandardCharsets.UTF_8);
        } catch (IOException ex) {
            throw new UncheckedIOException("读取控制台 index.html 静态资源失败", ex);
        }
        String injected = injectTenantHeaderMeta(
                injectAuthModeMeta(
                        injectAllowedOriginsMeta(html, allowedOriginsMetaValue),
                        authModeMetaValue),
                tenantHeaderMetaValue);
        return ResponseEntity.ok()
                .contentType(TEXT_HTML_UTF8)
                .header(HttpHeaders.CACHE_CONTROL, "no-cache, no-store, must-revalidate")
                .body(injected.getBytes(StandardCharsets.UTF_8));
    }

    private static String extractAppRelativePath(HttpServletRequest request) {
        String uri = request.getRequestURI();
        String contextPath = request.getContextPath();
        String rawPath = (contextPath != null && !contextPath.isEmpty() && uri.startsWith(contextPath))
                ? uri.substring(contextPath.length())
                : uri;
        String[] segments = rawPath.split("/", -1);
        StringBuilder cleaned = new StringBuilder(rawPath.length());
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

    private static String sanitizeQueryString(String rawQuery) {
        if (rawQuery == null || rawQuery.isEmpty()) {
            return "";
        }
        if (rawQuery.indexOf('\r') >= 0 || rawQuery.indexOf('\n') >= 0) {
            return "";
        }
        return rawQuery;
    }
}
