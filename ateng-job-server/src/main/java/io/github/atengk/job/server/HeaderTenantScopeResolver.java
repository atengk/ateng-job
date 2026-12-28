package io.github.atengk.job.server;

import io.github.atengk.job.admin.security.JobPermission;
import io.github.atengk.job.admin.security.JobPrincipal;
import io.github.atengk.job.admin.security.TenantScopeResolver;
import io.github.atengk.job.core.model.TenantScope;
import jakarta.servlet.http.HttpServletRequest;

import java.util.LinkedHashSet;
import java.util.Set;

/**
 * 基于可信前置网关请求头的独立服务端 {@link TenantScopeResolver}。
 *
 * <p>仅当 {@code ateng.job.server.multi-tenant.enabled=true} 时启用；缺省回落至
 * {@link TenantScope#DEFAULT}，且仅对持有 {@link JobPermission#TENANT_ADMIN} 权限的主体暴露候选租户清单。</p>
 *
 * @author Ateng
 * @since 2026-12-28
 */
public final class HeaderTenantScopeResolver implements TenantScopeResolver {

    private final String tenantHeader;
    private final Set<String> configuredTenants;

    public HeaderTenantScopeResolver(String tenantHeader, Iterable<String> availableTenants) {
        this.tenantHeader = (tenantHeader == null || tenantHeader.isBlank())
                ? "X-Forwarded-Tenant"
                : tenantHeader.trim();
        Set<String> cleaned = new LinkedHashSet<>();
        if (availableTenants != null) {
            for (String item : availableTenants) {
                if (item != null && !item.isBlank()) {
                    cleaned.add(item.trim());
                }
            }
        }
        this.configuredTenants = Set.copyOf(cleaned);
    }

    @Override
    public TenantScope resolve(HttpServletRequest request, JobPrincipal principal) {
        if (request == null) {
            return TenantScope.DEFAULT;
        }
        String rawTenant = request.getHeader(tenantHeader);
        if (rawTenant == null || rawTenant.isBlank()) {
            return TenantScope.DEFAULT;
        }
        return TenantScope.of(rawTenant.trim());
    }

    @Override
    public Set<String> availableTenants(HttpServletRequest request, JobPrincipal principal) {
        if (!principal.hasPermission(JobPermission.TENANT_ADMIN)) {
            return Set.of();
        }
        return configuredTenants;
    }
}
