package io.github.atengk.job.spring.autoconfigure;

import io.github.atengk.job.admin.web.AdminPathHelper;

/**
 * 控制台角色启用标记 Bean，仅在 {@code ateng.job.console.enabled=true} 时注册。
 *
 * <p>后续控制面 REST / SSE / 静态 SPA 自动装配基于该标记与 {@code scheduler.enabled} /
 * {@code worker.enabled} 保持完全正交解耦。</p>
 *
 * @param basePath 控制台挂载基路径，默认 {@code /ateng-job}
 * @author Ateng
 * @since 2026-12-27
 */
public record AtengJobConsoleRoleMarker(String basePath) {

    public AtengJobConsoleRoleMarker {
        basePath = AdminPathHelper.normalizeBasePath(basePath);
    }
}
