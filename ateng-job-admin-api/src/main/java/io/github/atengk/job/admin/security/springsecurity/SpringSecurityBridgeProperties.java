package io.github.atengk.job.admin.security.springsecurity;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Spring Security {@code GrantedAuthority} 软桥接映射配置。
 *
 * @param authorityPrefix            直配 6 项 {@code JobPermission} 码前需剥离的权限前缀（如 {@code "PERM_"}）
 * @param workerGroupAuthorityPrefix 提取 {@code allowedWorkerGroups} 的权限前缀（如 {@code "ateng-job:group:"}）
 * @param allowAnonymous             是否允许匿名 {@code Authentication}（默认 {@code false}，返回 401）
 * @param authorityMappings          自定义角色/权限码到 {@code JobPermission} 码列表（或 {@code "*"}）的映射表
 * @author Ateng
 * @since 2026-12-27
 */
public record SpringSecurityBridgeProperties(
        String authorityPrefix,
        String workerGroupAuthorityPrefix,
        boolean allowAnonymous,
        Map<String, List<String>> authorityMappings
) {

    public SpringSecurityBridgeProperties {
        authorityPrefix = authorityPrefix == null ? "" : authorityPrefix;
        workerGroupAuthorityPrefix = workerGroupAuthorityPrefix == null ? "ateng-job:group:" : workerGroupAuthorityPrefix;
        if (authorityMappings == null || authorityMappings.isEmpty()) {
            authorityMappings = Map.of();
        } else {
            Map<String, List<String>> copy = new LinkedHashMap<>();
            authorityMappings.forEach((k, v) -> {
                if (k != null && !k.isBlank() && v != null) {
                    copy.put(k.trim(), List.copyOf(v));
                }
            });
            authorityMappings = Map.copyOf(copy);
        }
    }

    public static SpringSecurityBridgeProperties defaults() {
        return new SpringSecurityBridgeProperties("", "ateng-job:group:", false, Map.of());
    }
}
