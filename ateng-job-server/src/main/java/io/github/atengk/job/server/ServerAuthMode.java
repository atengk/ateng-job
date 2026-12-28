package io.github.atengk.job.server;

/**
 * 独立 {@code ateng-job-server} 无表配置级三态轻鉴权模式。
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
     * 静态令牌模式：通过环境变量注入静态管理令牌并执行常量时间校验。
     */
    STATIC_TOKEN("server-static-token"),

    /**
     * 可信网关头模式：信任前置反向代理/OAuth2-Proxy 注入的身份、权限与工作组请求头。
     */
    TRUSTED_HEADER("server-trusted-header");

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
}
