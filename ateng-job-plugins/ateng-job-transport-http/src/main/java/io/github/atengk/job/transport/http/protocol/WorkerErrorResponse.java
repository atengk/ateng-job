package io.github.atengk.job.transport.http.protocol;

/**
 * {@code /internal/worker/*} 机器接口统一错误响应体。
 *
 * @param status  HTTP 状态码
 * @param code    机器可判定的稳定错误码（如 {@code UNAUTHORIZED} / {@code WORKER_GROUP_FORBIDDEN}）
 * @param message 面向运维诊断的错误描述
 * @param path    触发错误的请求路径
 * @author Ateng
 * @since 2026-12-29
 */
public record WorkerErrorResponse(
        int status,
        String code,
        String message,
        String path
) {
}
