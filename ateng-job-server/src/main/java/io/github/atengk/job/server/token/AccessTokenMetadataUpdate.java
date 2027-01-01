package io.github.atengk.job.server.token;

import io.github.atengk.job.admin.security.JobPermission;

import java.util.Set;

/**
 * 托管 {@code AccessToken} 非密钥元数据在线更新载荷（聚合更新字段与审计归因，避免长参数列表）。
 *
 * @param id                  主键
 * @param displayName         新展示名称
 * @param permissions         新授权 {@link JobPermission} 集合
 * @param allowedWorkerGroups 新工作组白名单（空集合表示不限制）
 * @param canManageTokens     新令牌管理权标志
 * @param description         新用途备注（可空）
 * @param expiresAt           新过期 UTC 毫秒时间戳（可空表示永不过期）
 * @param updatedBy           操作人标识
 * @param updatedAt           更新 UTC 毫秒时间戳
 * @author Ateng
 * @since 2027-01-01
 */
public record AccessTokenMetadataUpdate(
        String id,
        String displayName,
        Set<JobPermission> permissions,
        Set<String> allowedWorkerGroups,
        boolean canManageTokens,
        String description,
        Long expiresAt,
        String updatedBy,
        long updatedAt
) {
}
