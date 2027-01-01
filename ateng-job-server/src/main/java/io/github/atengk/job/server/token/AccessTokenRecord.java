package io.github.atengk.job.server.token;

import io.github.atengk.job.admin.security.JobPermission;

import java.util.Collections;
import java.util.EnumSet;
import java.util.LinkedHashSet;
import java.util.Set;

/**
 * 独立服务端单表 {@code ateng_job_access_token} 持久化记录模型（ADR-0014）。
 *
 * @param id                  UUIDv7 唯一主键
 * @param principalId         操作主体标识（写入 {@code updated_by}/{@code triggered_by}，创建后不可修改）
 * @param displayName         操作主体展示名称
 * @param tokenPrefix         公开短前缀（如 {@code ajk_xxxxxxxx}）
 * @param tokenHash           64 位小写 SHA-256 哈希
 * @param permissions         授权 {@link JobPermission} 集合
 * @param allowedWorkerGroups 可选 {@code WorkerGroup} 数据域白名单；空集合表示不限制
 * @param canManageTokens     是否拥有访问令牌管理权（仅全权且不限工作组的全局运维令牌可为 {@code true}）
 * @param description         可选用途备注
 * @param expiresAt           可选过期 UTC 毫秒时间戳；为空表示永不过期
 * @param revokedAt           永久吊销 UTC 毫秒时间戳；为空表示未吊销
 * @param revokedBy           吊销操作人标识
 * @param lastUsedAt          低频节流记录的最近活跃 UTC 毫秒时间戳
 * @param createdBy           签发操作人标识
 * @param createdAt           签发 UTC 毫秒时间戳
 * @param updatedBy           最近编辑/吊销操作人标识
 * @param updatedAt           最近更新 UTC 毫秒时间戳
 * @author Ateng
 * @since 2027-01-01
 */
public record AccessTokenRecord(
        String id,
        String principalId,
        String displayName,
        String tokenPrefix,
        String tokenHash,
        Set<JobPermission> permissions,
        Set<String> allowedWorkerGroups,
        boolean canManageTokens,
        String description,
        Long expiresAt,
        Long revokedAt,
        String revokedBy,
        Long lastUsedAt,
        String createdBy,
        long createdAt,
        String updatedBy,
        long updatedAt
) {

    public AccessTokenRecord {
        permissions = (permissions == null || permissions.isEmpty())
                ? Set.of()
                : Collections.unmodifiableSet(EnumSet.copyOf(permissions));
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

    /**
     * 计算指定时刻该令牌所处的生命周期状态。
     *
     * @param nowMs 当前 UTC 毫秒时间戳
     * @return {@link AccessTokenStatus}
     */
    public AccessTokenStatus statusAt(long nowMs) {
        if (revokedAt != null) {
            return AccessTokenStatus.REVOKED;
        }
        if (expiresAt != null && expiresAt <= nowMs) {
            return AccessTokenStatus.EXPIRED;
        }
        return AccessTokenStatus.ACTIVE;
    }

    /**
     * 判断指定时刻该令牌是否处于有效可认证状态。
     *
     * @param nowMs 当前 UTC 毫秒时间戳
     * @return 有效返回 {@code true}
     */
    public boolean isActiveAt(long nowMs) {
        return statusAt(nowMs) == AccessTokenStatus.ACTIVE;
    }

    /**
     * 校验权限集合与工作组数据域是否满足 ADR-0014 全局运维管理员约束（全部 6 项权限且不限工作组）。
     *
     * @param permissions         授权权限原子集合
     * @param allowedWorkerGroups 受限工作组白名单（空集合表示不限）
     * @return 满足全局运维管理员范围返回 {@code true}
     */
    public static boolean isGlobalAdminScope(Set<JobPermission> permissions, Set<String> allowedWorkerGroups) {
        return permissions != null
                && permissions.equals(JobPermission.all())
                && (allowedWorkerGroups == null || allowedWorkerGroups.isEmpty());
    }

    /**
     * 纵深防御判定该令牌是否真正具备访问令牌管理权：需同时开启 {@code canManageTokens}
     * 且满足全部 6 项权限、不限工作组（防止数据库记录被手工篡改产生越权）。
     *
     * @return 具备有效访问令牌管理权返回 {@code true}
     */
    public boolean hasEffectiveTokenManagement() {
        return canManageTokens && isGlobalAdminScope(permissions, allowedWorkerGroups);
    }
}
