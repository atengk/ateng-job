package io.github.atengk.job.admin.security;

import jakarta.servlet.http.HttpServletRequest;

import java.security.Principal;
import java.util.Optional;
import java.util.Set;

/**
 * 零配置默认全放行鉴权实现（适用于单机内网或已由宿主外层路由拦截登录态的嵌入式场景）。
 *
 * <p>放行全部 6 项 {@link JobPermission} 且不限制 {@code allowedWorkerGroups}；
 * 若 Servlet 容器已附带 {@link Principal}，则沿用其名称作为操作审计归因。</p>
 *
 * @author Ateng
 * @since 2026-12-27
 */
public final class AllowAllAtengJobAuthProvider implements AtengJobAuthProvider {

    @Override
    public Optional<JobPrincipal> resolve(HttpServletRequest request) {
        Principal principal = request == null ? null : request.getUserPrincipal();
        String userId = (principal != null && principal.getName() != null && !principal.getName().isBlank())
                ? principal.getName().trim()
                : "anonymous";
        String displayName = "anonymous".equals(userId) ? "Anonymous" : userId;
        return Optional.of(new JobPrincipal(userId, displayName, JobPermission.all(), Set.of()));
    }

    @Override
    public String mode() {
        return "allow-all";
    }
}
