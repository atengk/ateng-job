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
 * @param principal    当前操作主体权限与数据域快照
 * @param tenantScope  多租户上下文快照
 * @param capabilities 当前运行时动态激活的可选扩展能力标志（控制台据此按需启用高级交互）
 * @param serverTimeMs 服务端权威时钟 UTC 毫秒时间戳（源自 {@code DatabaseSyncedClock}，供前端校准相对时间显示）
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
        TenantScopeView tenantScope,
        CapabilitiesView capabilities,
        long serverTimeMs
) {

    public BootstrapResponse {
        capabilities = capabilities == null ? CapabilitiesView.disabled() : capabilities;
    }

    /**
     * 兼容历史 9 参构造签名（缺省 {@code serverTimeMs = 0L}）。
     */
    public BootstrapResponse(
            String apiPrefix,
            String basePath,
            String version,
            boolean embedMode,
            RolesView roles,
            String authMode,
            PrincipalView principal,
            TenantScopeView tenantScope,
            CapabilitiesView capabilities
    ) {
        this(apiPrefix, basePath, version, embedMode, roles, authMode, principal, tenantScope, capabilities, 0L);
    }

    /**
     * 兼容历史 8 参构造签名，默认所有可选扩展能力为关闭状态。
     */
    public BootstrapResponse(
            String apiPrefix,
            String basePath,
            String version,
            boolean embedMode,
            RolesView roles,
            String authMode,
            PrincipalView principal,
            TenantScopeView tenantScope
    ) {
        this(apiPrefix, basePath, version, embedMode, roles, authMode, principal, tenantScope,
                CapabilitiesView.disabled(), 0L);
    }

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

    /**
     * 运行时可选扩展能力标志快照。
     *
     * @param celExpression 当前运行时是否已装配并激活 {@code CEL} 条件表达式沙箱引擎插件
     * @param logSearch     当前运行时是否已装配支持跨执行全文检索的 {@code SearchableJobLogStore} 插件（ES / ClickHouse）
     * @param accessTokens  当前会话是否可在独立控制台访问「访问令牌」管理能力（仅独立 {@code ateng-job-server}
     *                      开启 {@code ACCESS_TOKEN}、非 {@code ?embed=1} 嵌入态且主体拥有令牌管理权时为 {@code true}）
     */
    public record CapabilitiesView(boolean celExpression, boolean logSearch, boolean accessTokens) {

        /**
         * 兼容历史单参构造签名，默认关闭跨执行全文日志检索与访问令牌管理能力。
         */
        public CapabilitiesView(boolean celExpression) {
            this(celExpression, false, false);
        }

        /**
         * 兼容历史双参构造签名，默认关闭访问令牌管理能力。
         */
        public CapabilitiesView(boolean celExpression, boolean logSearch) {
            this(celExpression, logSearch, false);
        }

        public static CapabilitiesView disabled() {
            return new CapabilitiesView(false, false, false);
        }
    }
}
