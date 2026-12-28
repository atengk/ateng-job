package io.github.atengk.job.server;

import io.github.atengk.job.admin.web.AdminPathHelper;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;

/**
 * 根路径 {@code /} 重定向控制器（不实现 {@code AdminApiControllerMarker}，避免污染 OpenAPI 契约）。
 *
 * <p>当控制台挂载在非根 {@code base-path}（默认 {@code /ateng-job}）时，将根路径访问
 * {@code 302 Found} 重定向至带尾斜杠的控制台入口。</p>
 *
 * @author Ateng
 * @since 2026-12-28
 */
@Controller
@ConditionalOnProperty(prefix = "ateng.job.console", name = "enabled", havingValue = "true", matchIfMissing = true)
public final class ServerRootRedirectController {

    private final String configuredBasePath;
    private final String normalizedBasePath;

    public ServerRootRedirectController(
            @Value("${ateng.job.console.base-path:/ateng-job}")
            String configuredBasePath) {
        this.configuredBasePath = configuredBasePath;
        this.normalizedBasePath = AdminPathHelper.normalizeBasePath(configuredBasePath);
    }

    @GetMapping("/")
    public ResponseEntity<Void> redirectRoot(HttpServletRequest request) {
        if ("/".equals(normalizedBasePath)) {
            return ResponseEntity.status(HttpStatus.FOUND)
                    .header(HttpHeaders.LOCATION, "/index.html")
                    .cacheControl(CacheControl.noStore())
                    .build();
        }
        String publicBase = AdminPathHelper.resolvePublicBasePath(request, configuredBasePath);
        return ResponseEntity.status(HttpStatus.FOUND)
                .header(HttpHeaders.LOCATION, publicBase + "/")
                .cacheControl(CacheControl.noStore())
                .build();
    }
}
