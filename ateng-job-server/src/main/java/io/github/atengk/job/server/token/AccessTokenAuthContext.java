package io.github.atengk.job.server.token;

import io.github.atengk.job.admin.security.JobPrincipal;

/**
 * 独立服务端 {@code ACCESS_TOKEN} 认证成功后的服务端内部会话上下文（通过请求属性传递，绝不信任客户端输入）。
 *
 * @param bootstrapRoot   当前请求是否由环境变量引导根令牌认证通过
 * @param tokenId         托管令牌主键；引导根令牌为 {@code null}
 * @param canManageTokens 是否允许管理访问令牌（引导根令牌恒为 {@code true}）
 * @param principal       已认证操作主体快照
 * @author Ateng
 * @since 2027-01-01
 */
public record AccessTokenAuthContext(
        boolean bootstrapRoot,
        String tokenId,
        boolean canManageTokens,
        JobPrincipal principal
) {
}
