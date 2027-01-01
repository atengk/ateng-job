package io.github.atengk.job.server;

/**
 * 独立 {@code ateng-job-server} 五态轻鉴权模式（ADR-0008 / ADR-0014）。
 *
 * @author Ateng
 * @since 2026-12-28
 */
public enum ServerAuthMode {

    /**
     * 免鉴权模式：仅限本地尝鲜体验，启动期输出醒目安全警告横幅。
     */
    NONE("server-none"),

    /**
     * 静态令牌模式：纯无表通过环境变量注入静态管理令牌并执行常量时间校验。
     */
    STATIC_TOKEN("server-static-token"),

    /**
     * 托管访问令牌模式（ADR-0014）：保留必填环境变量引导根令牌防锁死，同时通过独立服务端专属单表
     * {@code ateng_job_access_token} 与控制台「访问令牌」菜单实现免重启签发、在线调整、过期控制与即时吊销。
     */
    ACCESS_TOKEN("server-access-token"),

    /**
     * 可信网关头模式：信任前置反向代理/OAuth2-Proxy 注入的身份、权限与工作组请求头。
     */
    TRUSTED_HEADER("server-trusted-header"),

    /**
     * 复合鉴权模式（ADR-0014 / #168）：同一实例同时承接前置可信代理嵌入流量（需强制配置共享密钥）与
     * 直连托管访问令牌流量；携带代理共享密钥头即不可逆锁定在 {@link #TRUSTED_HEADER} 分支，未携带则走
     * {@link #ACCESS_TOKEN} 分支并强制忽略入站代理租户头。
     */
    TRUSTED_HEADER_OR_ACCESS_TOKEN("server-trusted-header-or-access-token");

    private final String code;

    ServerAuthMode(String code) {
        this.code = code;
    }

    /**
     * 返回用于控制面 {@code GET /bootstrap} 展示的模式标识。
     */
    public String code() {
        return code;
    }

    /**
     * 当前模式是否启用独立服务端托管 {@code AccessToken} 单表能力。
     */
    public boolean supportsAccessTokens() {
        return this == ACCESS_TOKEN || this == TRUSTED_HEADER_OR_ACCESS_TOKEN;
    }
}
