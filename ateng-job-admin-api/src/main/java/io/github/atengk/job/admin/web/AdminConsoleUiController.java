package io.github.atengk.job.admin.web;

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

import java.nio.charset.StandardCharsets;

/**
 * 单 Jar 内置 React 控制台 SPA 入口控制器（不实现 {@link AdminApiControllerMarker}，
 * 避免污染 OpenAPI 契约与 REST 异常切面）。
 *
 * <p>为保障 Vite {@code base: './'} 构建产物在任意非根 {@code context-path}、
 * 自定义 {@code base-path} 与反向代理 {@code X-Forwarded-Prefix} 下正确解析相对资源路径，
 * 访问无尾斜杠的控制台根路径时会返回 {@code 302 Found} 重定向至带尾斜杠地址。</p>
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

    private final String configuredBasePath;
    private final String normalizedBasePath;

    public AdminConsoleUiController(String configuredBasePath) {
        this.configuredBasePath = configuredBasePath;
        this.normalizedBasePath = AdminPathHelper.normalizeBasePath(configuredBasePath);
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
        return ResponseEntity.ok()
                .contentType(TEXT_HTML_UTF8)
                .header(HttpHeaders.CACHE_CONTROL, "no-cache, no-store, must-revalidate")
                .body(indexResource);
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
