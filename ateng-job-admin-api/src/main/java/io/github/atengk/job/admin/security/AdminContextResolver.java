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
import java.util.Objects;
import java.util.Set;

/**
 * 统一的控制面鉴权、6 项 {@link JobPermission} 强校验、{@link TenantScope} 三域裁决与
 * {@code allowedWorkerGroups} 数据域护栏协调器。
 *
 * @author Ateng
 * @since 2026-12-27
 */
public final class AdminContextResolver {

    public static final String TENANT_HEADER = "X-Tenant-Id";

    private final AtengJobAuthProvider authProvider;
    private final TenantScopeResolver tenantScopeResolver;
    private final JobDefinitionStore definitionStore;

    public AdminContextResolver(AtengJobAuthProvider authProvider,
                                TenantScopeResolver tenantScopeResolver,
                                JobDefinitionStore definitionStore) {
        this.authProvider = Objects.requireNonNull(authProvider, "authProvider 不能为空");
        this.tenantScopeResolver = tenantScopeResolver;
        this.definitionStore = Objects.requireNonNull(definitionStore, "definitionStore 不能为空");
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

    private static String extractRequestedTenant(HttpServletRequest request) {
        if (request == null) {
            return null;
        }
        String header = request.getHeader(TENANT_HEADER);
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
