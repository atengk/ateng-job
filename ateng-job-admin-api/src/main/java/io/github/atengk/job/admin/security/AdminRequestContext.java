package io.github.atengk.job.admin.security;

import io.github.atengk.job.core.model.TenantScope;

import java.util.List;

/**
 * 单个控制面 HTTP 请求经鉴权与租户解析后的不可变上下文快照。
 *
 * @param principal             已认证主体（含权限原子与可选工作组白名单）
 * @param tenantScope           当前请求生效的租户隔离域
 * @param multiTenantEnabled    是否已接入 {@link TenantScopeResolver} 启用多租户模式
 * @param availableTenants      供当前主体切换的租户清单
 * @param authMode              当前鉴权模式标识
 * @param canManageAccessTokens 当前请求主体是否具备独立服务端托管 {@code AccessToken} 管理权（嵌入式恒为 {@code false}）
 * @author Ateng
 * @since 2026-12-27
 */
public record AdminRequestContext(
        JobPrincipal principal,
        TenantScope tenantScope,
        boolean multiTenantEnabled,
        List<String> availableTenants,
        String authMode,
        boolean canManageAccessTokens
) {

    public AdminRequestContext {
        availableTenants = availableTenants == null ? List.of() : List.copyOf(availableTenants);
    }

    /**
     * 兼容历史 5 参构造签名，默认不具备独立服务端托管 {@code AccessToken} 管理权。
     */
    public AdminRequestContext(
            JobPrincipal principal,
            TenantScope tenantScope,
            boolean multiTenantEnabled,
            List<String> availableTenants,
            String authMode
    ) {
        this(principal, tenantScope, multiTenantEnabled, availableTenants, authMode, false);
    }

    public String effectiveTenantId() {
        return tenantScope.id();
    }
}
