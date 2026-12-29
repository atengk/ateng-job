package io.github.atengk.job.transport.http.protocol;

/**
 * {@code /internal/worker/*} 独立机器通信鉴权模式（与控制台人机鉴权完全解耦）。
 *
 * @author Ateng
 * @since 2026-12-29
 */
public enum WorkerAuthMode {

    /**
     * 免鉴权模式（仅限本地开发体验，服务端启动时强制输出高优先级安全告警）。
     */
    NONE("worker-none"),

    /**
     * 独立静态机器令牌模式（通过 {@code Authorization: Bearer <token>} 校验）。
     */
    STATIC_TOKEN("worker-static-token"),

    /**
     * 生产推荐的 HMAC-SHA256 签名模式（含防重放时间窗、Nonce 去重与 {@code WorkerGroup} 强绑定校验）。
     */
    HMAC_SHA256("worker-hmac-sha256");

    private final String code;

    WorkerAuthMode(String code) {
        this.code = code;
    }

    /**
     * 返回用于日志与观测诊断的模式编码。
     *
     * @return 模式编码
     */
    public String code() {
        return code;
    }
}
