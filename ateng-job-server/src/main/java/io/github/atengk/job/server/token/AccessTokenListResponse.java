package io.github.atengk.job.server.token;

import java.util.List;

/**
 * 托管 {@code AccessToken} 分页查询响应 DTO（附带引导根令牌只读摘要与当前会话令牌标识）。
 *
 * @param bootstrapRoot          环境变量引导根令牌只读摘要
 * @param currentTokenId         当前会话使用的托管令牌 ID；引导根令牌会话为 {@code null}
 * @param currentIsBootstrapRoot 当前会话是否由引导根令牌登录
 * @param page                   当前页码（1-based）
 * @param size                   每页条数
 * @param total                  符合筛选条件的总条数
 * @param items                  当前页明细
 * @author Ateng
 * @since 2027-01-01
 */
public record AccessTokenListResponse(
        BootstrapRootTokenView bootstrapRoot,
        String currentTokenId,
        boolean currentIsBootstrapRoot,
        int page,
        int size,
        long total,
        List<AccessTokenItemResponse> items
) {

    /**
     * 环境变量引导根令牌只读状态视图（永不可通过 UI/API 编辑或吊销）。
     */
    public record BootstrapRootTokenView(
            String principalId,
            String displayName,
            String envVarName,
            boolean active
    ) {
    }
}
