package io.github.atengk.job.server.token;

/**
 * 签发托管 {@code AccessToken} 成功响应体（{@code plainTextToken} 仅本次返回，关闭后不可再次查看）。
 *
 * @param token          已落库的令牌脱敏摘要
 * @param plainTextToken {@code ajk_} 前缀高熵明文令牌（一次性展示）
 * @author Ateng
 * @since 2027-01-01
 */
public record CreateAccessTokenResponse(
        AccessTokenItemResponse token,
        String plainTextToken
) {
}
