package io.github.atengk.job.server.token;

import java.util.List;

/**
 * 签发新托管 {@code AccessToken} 请求体。
 *
 * @param principalId         操作主体唯一标识（必填，创建后不可修改；允许同主体拥有多条令牌以支持无停机轮换）
 * @param displayName         可选展示名称（缺省回落 {@code principalId}）
 * @param permissions         授权 {@code JobPermission} 码列表（必填至少 1 项，支持 {@code "*"} 展开为全部 6 项）
 * @param allowedWorkerGroups 可选工作组白名单（空集合表示不限制；元素不可空白）
 * @param canManageTokens     是否授予访问令牌管理权（仅当拥有全部 6 项权限且不限工作组时允许为 {@code true}）
 * @param description         可选用途备注
 * @param expiresAt           可选过期 UTC 毫秒时间戳（必须晚于当前时间；为空表示永不过期）
 * @author Ateng
 * @since 2027-01-01
 */
public record CreateAccessTokenRequest(
        String principalId,
        String displayName,
        List<String> permissions,
        List<String> allowedWorkerGroups,
        Boolean canManageTokens,
        String description,
        Long expiresAt
) {
}
