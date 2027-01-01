package io.github.atengk.job.server.token;

import io.github.atengk.job.admin.security.AdminContextResolver;
import io.github.atengk.job.admin.web.AdminApiControllerMarker;
import io.github.atengk.job.server.ServerAuthProvider;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Conditional;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.Objects;

/**
 * 独立 {@code ateng-job-server} 托管 {@code AccessToken} REST 控制器（ADR-0014）。
 *
 * <p>物理隔离在 {@code ateng-job-server} 模块中，且仅在 {@code ateng.job.server.auth.mode=ACCESS_TOKEN}
 * 与控制台开启时注册；实现 {@link AdminApiControllerMarker} 自动复用控制面 RFC 9457 异常归一化切面。</p>
 *
 * @author Ateng
 * @since 2027-01-01
 */
@RestController
@Conditional(AccessTokenModeCondition.class)
@ConditionalOnProperty(prefix = "ateng.job.console", name = "enabled", havingValue = "true", matchIfMissing = true)
@RequestMapping("${ateng.job.console.base-path:/ateng-job}/api/v1/access-tokens")
public final class ServerAccessTokenController implements AdminApiControllerMarker {

    private final ServerAccessTokenService service;
    private final AdminContextResolver contextResolver;

    public ServerAccessTokenController(ServerAccessTokenService service,
                                       AdminContextResolver contextResolver) {
        this.service = Objects.requireNonNull(service, "service 不能为空");
        this.contextResolver = Objects.requireNonNull(contextResolver, "contextResolver 不能为空");
    }

    @GetMapping
    public AccessTokenListResponse list(HttpServletRequest request,
                                        @RequestParam(name = "status", required = false) AccessTokenStatus status,
                                        @RequestParam(name = "keyword", required = false) String keyword,
                                        @RequestParam(name = "page", defaultValue = "1") int page,
                                        @RequestParam(name = "size", defaultValue = "20") int size) {
        return service.list(resolveAuthContext(request), status, keyword, page, size);
    }

    @GetMapping("/{id}")
    public AccessTokenItemResponse get(HttpServletRequest request,
                                       @PathVariable("id") String id) {
        return service.get(resolveAuthContext(request), id);
    }

    @PostMapping
    public ResponseEntity<CreateAccessTokenResponse> create(HttpServletRequest request,
                                                            @RequestBody CreateAccessTokenRequest body) {
        CreateAccessTokenResponse created = service.create(resolveAuthContext(request), body);
        return ResponseEntity.status(HttpStatus.CREATED).body(created);
    }

    @PutMapping("/{id}")
    public AccessTokenItemResponse update(HttpServletRequest request,
                                          @PathVariable("id") String id,
                                          @RequestBody UpdateAccessTokenRequest body) {
        return service.update(resolveAuthContext(request), id, body);
    }

    @PostMapping("/{id}/revoke")
    public AccessTokenItemResponse revoke(HttpServletRequest request,
                                          @PathVariable("id") String id) {
        return service.revoke(resolveAuthContext(request), id);
    }

    private AccessTokenAuthContext resolveAuthContext(HttpServletRequest request) {
        contextResolver.requireAuthenticated(request);
        Object raw = request.getAttribute(ServerAuthProvider.REQUEST_AUTH_CONTEXT_ATTR);
        if (raw instanceof AccessTokenAuthContext ctx) {
            return ctx;
        }
        return null;
    }
}
