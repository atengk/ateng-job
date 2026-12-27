package io.github.atengk.job.admin.security;

import io.github.atengk.job.core.model.TenantScope;
import jakarta.servlet.http.HttpServletRequest;

import java.util.Set;

/**
 * 宿主多租户上下文解析 SPI。
 *
 * <p>未注册此 Bean 时控制面处于单租户模式（固定 {@link TenantScope#DEFAULT_ID} 且前端隐藏租户切换 UI）；
 * 注册后普通租户严格按 {@code tenant_id} 行隔离，持有 {@link JobPermission#TENANT_ADMIN}
 * 的主体可通过请求头 {@code X-Tenant-Id} 跨租户切换与管理平台级 {@link TenantScope#GLOBAL_ID} 定义。</p>
 *
 * @author Ateng
 * @since 2026-12-27
 */
@FunctionalInterface
public interface TenantScopeResolver {

    /**
     * 解析当前请求对应的宿主缺省租户域。
     *
     * @param request   当前 Servlet 请求
     * @param principal 已认证操作主体
     * @return 租户域对象（返回 {@code null} 时回落至 {@link TenantScope#DEFAULT}）
     */
    TenantScope resolve(HttpServletRequest request, JobPrincipal principal);

    /**
     * 返回供 {@code ateng-job:tenant:admin} 主体下拉切换的可用租户列表。
     *
     * @param request   当前 Servlet 请求
     * @param principal 已认证操作主体
     * @return 候选租户集合；返回空集合时由控制面从定义表去重清单补充
     */
    default Set<String> availableTenants(HttpServletRequest request, JobPrincipal principal) {
        return Set.of();
    }
}
