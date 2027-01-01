package io.github.atengk.job.server.token;

import java.util.List;

/**
 * 托管 {@code AccessToken} 列表项与详情响应 DTO（仅含脱敏短前缀，绝不返回哈希或明文）。
 *
 * @author Ateng
 * @since 2027-01-01
 */
public record AccessTokenItemResponse(
        String id,
        String principalId,
        String displayName,
        String tokenPrefix,
        AccessTokenStatus status,
        List<String> permissions,
        List<String> allowedWorkerGroups,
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
}
