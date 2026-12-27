package io.github.atengk.job.admin.dto;

import java.util.List;

/**
 * 控制面 {@code GET /bootstrap} 运行时引导快照。
 *
 * @param apiPrefix   动态解析后的 REST API 完整前缀（含 {@code X-Forwarded-Prefix} 与 {@code context-path}）
 * @param basePath    控制台根路径
 * @param version     平台版本号
 * @param embedMode   是否处于 {@code iframe} 嵌入模式
 * @param roles       当前节点三正交运行角色开关
 * @param authMode    鉴权模式标识（{@code allow-all} / {@code custom-spi} / {@code spring-security}）
 * @param principal   当前操作主体权限与数据域快照
 * @param tenantScope 多租户上下文快照
 * @author Ateng
 * @since 2026-12-27
 */
public record BootstrapResponse(
        String apiPrefix,
        String basePath,
        String version,
        boolean embedMode,
        RolesView roles,
        String authMode,
        PrincipalView principal,
        TenantScopeView tenantScope
) {

    public record RolesView(boolean scheduler, boolean worker, boolean console) {
    }

    public record PrincipalView(
            String id,
            String displayName,
            List<String> permissions,
            List<String> allowedWorkerGroups
    ) {
    }

    public record TenantScopeView(
            boolean multiTenantEnabled,
            String current,
            boolean globalSupported,
            List<String> availableTenants
    ) {
    }
}
