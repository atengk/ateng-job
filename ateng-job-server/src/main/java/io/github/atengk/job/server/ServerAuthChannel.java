package io.github.atengk.job.server;

/**
 * 独立 {@code ateng-job-server} 单次 HTTP 请求实际命中的认证通道标识（ADR-0014 / #167 / #168）。
 *
 * <p>由 {@link ServerAuthProvider#resolve(jakarta.servlet.http.HttpServletRequest)} 在鉴权通过后写入请求属性，
 * 供 {@link HeaderTenantScopeResolver} 等下游组件按单请求维度裁决是否信任前置代理租户头。</p>
 *
 * @author Ateng
 * @since 2027-01-01
 */
public enum ServerAuthChannel {

    /**
     * 免鉴权模式（仅限本地评估开发）。
     */
    NONE,

    /**
     * 环境变量静态单令牌通道。
     */
    STATIC_TOKEN,

    /**
     * 引导根令牌或数据库托管 {@code AccessToken} 直连通道。
     */
    ACCESS_TOKEN,

    /**
     * 前置可信网关/BFF 代理请求头通道。
     */
    TRUSTED_HEADER
}
