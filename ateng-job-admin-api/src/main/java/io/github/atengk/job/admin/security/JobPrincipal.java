package io.github.atengk.job.admin.security;

import java.util.Collections;
import java.util.EnumSet;
import java.util.LinkedHashSet;
import java.util.Set;

/**
 * 当前请求对应的控制台操作主体上下文（零表委派模式）。
 *
 * @param userId              操作人唯一标识（写入 {@code updated_by} / {@code triggered_by} 审计归因）
 * @param displayName         操作人展示名称
 * @param permissions         拥有的 {@link JobPermission} 原子集合
 * @param allowedWorkerGroups 可选部门/业务线级数据域白名单；空集合表示不限制工作组
 * @author Ateng
 * @since 2026-12-27
 */
public record JobPrincipal(
        String userId,
        String displayName,
        Set<JobPermission> permissions,
        Set<String> allowedWorkerGroups
) {

    public JobPrincipal {
        if (userId == null || userId.isBlank()) {
            throw new IllegalArgumentException("JobPrincipal.userId 不能为空");
        }
        userId = userId.trim();
        displayName = (displayName == null || displayName.isBlank()) ? userId : displayName.trim();
        if (permissions == null || permissions.isEmpty()) {
            permissions = Set.of();
        } else {
            permissions = Collections.unmodifiableSet(EnumSet.copyOf(permissions));
        }
        if (allowedWorkerGroups == null || allowedWorkerGroups.isEmpty()) {
            allowedWorkerGroups = Set.of();
        } else {
            Set<String> cleaned = new LinkedHashSet<>();
            for (String group : allowedWorkerGroups) {
                if (group != null && !group.isBlank()) {
                    cleaned.add(group.trim());
                }
            }
            allowedWorkerGroups = Collections.unmodifiableSet(cleaned);
        }
    }

    public boolean hasPermission(JobPermission permission) {
        return permission != null && permissions.contains(permission);
    }

    public boolean isWorkerGroupAllowed(String workerGroup) {
        return allowedWorkerGroups.isEmpty() || (workerGroup != null && allowedWorkerGroups.contains(workerGroup));
    }
}
