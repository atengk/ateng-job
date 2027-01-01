package io.github.atengk.job.server.token;

import java.util.List;

/**
 * 在线编辑托管 {@code AccessToken} 非密钥元数据请求体（严禁修改 {@code principalId} 与密钥本身）。
 *
 * @param principalId         可选回传校验字段；若显式传入且与原值不同将被拒绝（{@code PRINCIPAL_ID_IMMUTABLE}）
 * @param displayName         新展示名称（缺省回落原 {@code principalId}）
 * @param permissions         新权限码列表（必填至少 1 项，支持 {@code "*"}）
 * @param allowedWorkerGroups 新工作组白名单（空集合表示不限制；元素不可空白）
 * @param canManageTokens     新令牌管理权标志（须满足全权且不限工作组约束，且非根管理员不可取消自身管理权）
 * @param description         新备注
 * @param expiresAt           新过期 UTC 毫秒时间戳（可空表示永不过期）
 * @author Ateng
 * @since 2027-01-01
 */
public record UpdateAccessTokenRequest(
        String principalId,
        String displayName,
        List<String> permissions,
        List<String> allowedWorkerGroups,
        Boolean canManageTokens,
        String description,
        Long expiresAt
) {
}
