package io.github.atengk.job.admin.security;

import io.github.atengk.job.admin.exception.AdminNotFoundException;
import io.github.atengk.job.admin.exception.AdminPermissionDeniedException;
import io.github.atengk.job.admin.exception.AdminUnauthorizedException;
import io.github.atengk.job.admin.exception.AdminWorkerGroupForbiddenException;
import io.github.atengk.job.core.model.TenantScope;
import io.github.atengk.job.core.store.JobDefinitionStore;
import jakarta.servlet.http.HttpServletRequest;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 统一的控制面鉴权、6 项 {@link JobPermission} 强校验、{@link TenantScope} 三域裁决与
 * {@code allowedWorkerGroups} 数据域护栏协调器。
 *
 * @author Ateng
 * @since 2026-12-27
 */
public final class AdminContextResolver {

    public static final String TENANT_HEADER = "X-Tenant-Id";
    private static final int MAX_HEADER_NAME_LENGTH = 64;
    private static final Pattern HTTP_TOKEN_PATTERN = Pattern.compile("^[!#$%&'*+\\-.^_`|~0-9A-Za-z]+$");
    private static final Set<String> FORBIDDEN_TENANT_HEADERS = Set.of(
            "host",
            "cookie",
            "origin",
            "referer",
            "content-type",
            "content-length",
            "accept",
            "last-event-id",
            "connection",
            "transfer-encoding",
            "authorization",
            "x-ateng-job-proxy-secret"
    );
    private static final List<String> FORBIDDEN_TENANT_HEADER_PREFIXES = List.of(
            "proxy-",
            "sec-",
            "x-forwarded-"
    );

    private final AtengJobAuthProvider authProvider;
    private final TenantScopeResolver tenantScopeResolver;
    private final JobDefinitionStore definitionStore;
    private final String tenantHeader;

    public AdminContextResolver(AtengJobAuthProvider authProvider,
                                TenantScopeResolver tenantScopeResolver,
                                JobDefinitionStore definitionStore) {
        this(authProvider, tenantScopeResolver, definitionStore, TENANT_HEADER);
    }

    public AdminContextResolver(AtengJobAuthProvider authProvider,
                                TenantScopeResolver tenantScopeResolver,
                                JobDefinitionStore definitionStore,
                                String tenantHeader) {
        this.authProvider = Objects.requireNonNull(authProvider, "authProvider 不能为空");
        this.tenantScopeResolver = tenantScopeResolver;
        this.definitionStore = Objects.requireNonNull(definitionStore, "definitionStore 不能为空");
        this.tenantHeader = validateTenantHeaderName(tenantHeader);
    }

    /**
     * 返回当前控制面生效的租户覆盖请求头名称（默认 {@code X-Tenant-Id}）。
     */
    public String tenantHeader() {
        return tenantHeader;
    }

    /**
     * 校验并归一化控制面租户覆盖请求头名（遵循 RFC 9110 Token 规范并拦截协议/代理高危保留头）。
     */
    public static String validateTenantHeaderName(String rawHeader) {
        if (rawHeader == null) {
            return TENANT_HEADER;
        }
        // 必须在 trim() 之前拦截任意控制字符（防止首尾 CR/LF/NUL 被静默剥离绕过校验）
        for (int i = 0; i < rawHeader.length(); i++) {
            char ch = rawHeader.charAt(i);
            if (ch < 0x20 || ch == 0x7F) {
                throw new IllegalArgumentException(
                        "ateng.job.console.tenant-header 不可包含控制字符");
            }
        }
        String trimmed = rawHeader.trim();
        if (trimmed.isEmpty()) {
            return TENANT_HEADER;
        }
        if (trimmed.length() > MAX_HEADER_NAME_LENGTH || !HTTP_TOKEN_PATTERN.matcher(trimmed).matches()) {
            throw new IllegalArgumentException(
                    "ateng.job.console.tenant-header 必须为合法 HTTP Token 且长度不超过 "
                            + MAX_HEADER_NAME_LENGTH + " 字符: " + rawHeader);
        }
        String lower = trimmed.toLowerCase(Locale.ROOT);
        if (FORBIDDEN_TENANT_HEADERS.contains(lower)) {
            throw new IllegalArgumentException(
                    "ateng.job.console.tenant-header 禁止使用高危协议或鉴权保留头: " + trimmed);
        }
        for (String prefix : FORBIDDEN_TENANT_HEADER_PREFIXES) {
            if (lower.startsWith(prefix)) {
                throw new IllegalArgumentException(
                        "ateng.job.console.tenant-header 禁止使用高危保留头前缀 [" + prefix + "]: " + trimmed);
            }
        }
        return trimmed;
    }

    /**
     * 解析并校验当前请求已通过身份认证（不强制要求特定业务权限，供 {@code /bootstrap} 使用）。
     */
    public AdminRequestContext requireAuthenticated(HttpServletRequest request) {
        return resolveContext(request, false);
    }

    /**
     * 解析当前请求上下文并额外汇总可用租户清单（仅 {@code GET /bootstrap} 调用，避免高频 API 触发冗余 {@code DISTINCT} 查库）。
     */
    public AdminRequestContext requireAuthenticatedForBootstrap(HttpServletRequest request) {
        return resolveContext(request, true);
    }

    private AdminRequestContext resolveContext(HttpServletRequest request, boolean includeAvailableTenants) {
        JobPrincipal principal = authProvider.resolve(request)
                .orElseThrow(() -> new AdminUnauthorizedException("当前请求未通过宿主身份认证"));
        boolean canManageAccessTokens = authProvider.canManageAccessTokens(request, principal);

        if (tenantScopeResolver == null) {
            return new AdminRequestContext(
                    principal,
                    TenantScope.DEFAULT,
                    false,
                    List.of(TenantScope.DEFAULT_ID),
                    authProvider.mode(),
                    canManageAccessTokens
            );
        }

        TenantScope hostScope = tenantScopeResolver.resolve(request, principal);
        if (hostScope == null) {
            hostScope = TenantScope.DEFAULT;
        }
        String requestedTenant = extractRequestedTenant(request);
        TenantScope effectiveScope = hostScope;
        if (requestedTenant != null && !requestedTenant.equals(hostScope.id())) {
            if (!principal.hasPermission(JobPermission.TENANT_ADMIN)) {
                throw new AdminPermissionDeniedException(JobPermission.TENANT_ADMIN);
            }
            effectiveScope = TenantScope.of(requestedTenant);
        }
        // 防御纵深：无论 global 域来自 X-Tenant-Id 还是宿主 resolver，均强制要求 TENANT_ADMIN
        if (TenantScope.GLOBAL_ID.equals(effectiveScope.id())
                && !principal.hasPermission(JobPermission.TENANT_ADMIN)) {
            throw new AdminPermissionDeniedException(JobPermission.TENANT_ADMIN);
        }

        List<String> available = includeAvailableTenants
                ? resolveAvailableTenants(request, principal, hostScope, effectiveScope)
                : List.of(effectiveScope.id());
        return new AdminRequestContext(
                principal,
                effectiveScope,
                true,
                available,
                authProvider.mode(),
                canManageAccessTokens
        );
    }

    /**
     * 校验当前请求已认证且具备指定 {@link JobPermission}。
     */
    public AdminRequestContext requirePermission(HttpServletRequest request, JobPermission required) {
        AdminRequestContext ctx = requireAuthenticated(request);
        requirePermission(ctx, required);
        return ctx;
    }

    public void requirePermission(AdminRequestContext context, JobPermission required) {
        if (!context.principal().hasPermission(required)) {
            throw new AdminPermissionDeniedException(required);
        }
    }

    /**
     * 若操作目标处于平台级 {@code global} 租户域，额外强制要求 {@link JobPermission#TENANT_ADMIN}。
     */
    public void requireGlobalAdminIfNeeded(AdminRequestContext context, String tenantId) {
        if (TenantScope.GLOBAL_ID.equals(tenantId) && !context.principal().hasPermission(JobPermission.TENANT_ADMIN)) {
            throw new AdminPermissionDeniedException(JobPermission.TENANT_ADMIN);
        }
    }

    /**
     * 校验目标工作组是否在当前主体 {@code allowedWorkerGroups} 数据域范围内。
     */
    public void requireWorkerGroupAllowed(JobPrincipal principal, String workerGroup) {
        if (!principal.isWorkerGroupAllowed(workerGroup)) {
            throw new AdminWorkerGroupForbiddenException(workerGroup);
        }
    }

    /**
     * 校验单资源所属租户与当前生效租户匹配（不匹配统一返回 404 防止跨租户探测）。
     */
    public void requireTenantMatch(AdminRequestContext context, String resourceTenantId, String resourceDesc) {
        if (!Objects.equals(context.effectiveTenantId(), resourceTenantId)) {
            throw new AdminNotFoundException("未找到目标资源: " + resourceDesc);
        }
    }

    private List<String> resolveAvailableTenants(HttpServletRequest request,
                                                 JobPrincipal principal,
                                                 TenantScope hostScope,
                                                 TenantScope effectiveScope) {
        if (!principal.hasPermission(JobPermission.TENANT_ADMIN)) {
            return List.of(hostScope.id());
        }
        Set<String> merged = new LinkedHashSet<>();
        merged.add(hostScope.id());
        merged.add(effectiveScope.id());
        Set<String> resolved = tenantScopeResolver.availableTenants(request, principal);
        if (resolved != null) {
            for (String item : resolved) {
                if (item != null && !item.isBlank()) {
                    merged.add(item.trim());
                }
            }
        }
        for (String existing : definitionStore.findDistinctTenants()) {
            merged.add(existing);
        }
        merged.add(TenantScope.GLOBAL_ID);
        return new ArrayList<>(merged);
    }

    private String extractRequestedTenant(HttpServletRequest request) {
        if (request == null) {
            return null;
        }
        String header = request.getHeader(tenantHeader);
        if (header != null && !header.isBlank()) {
            return header.trim();
        }
        String param = request.getParameter("tenantId");
        if (param != null && !param.isBlank()) {
            return param.trim();
        }
        return null;
    }
}
