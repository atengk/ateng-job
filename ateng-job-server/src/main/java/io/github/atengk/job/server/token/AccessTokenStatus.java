package io.github.atengk.job.server.token;

/**
 * 独立服务端托管 {@code AccessToken} 生命周期状态枚举。
 *
 * @author Ateng
 * @since 2027-01-01
 */
public enum AccessTokenStatus {

    /**
     * 有效可用：未吊销且未到过期时刻。
     */
    ACTIVE,

    /**
     * 已过期：未吊销但当前时刻已达到或超过 {@code expiresAt}。
     */
    EXPIRED,

    /**
     * 已永久吊销：{@code revokedAt} 非空，不可恢复或再次编辑。
     */
    REVOKED
}
