package io.github.atengk.job.transport.http;

import io.github.atengk.job.core.exception.AtengJobException;

/**
 * 跨库 HTTP 传输异常，封装 HTTP 状态码（网络层故障为 {@code 0}）与服务端机器错误码。
 *
 * @author Ateng
 * @since 2026-12-29
 */
public final class HttpTransportException extends AtengJobException {

    private final int httpStatus;
    private final String errorCode;

    public HttpTransportException(int httpStatus, String errorCode, String message) {
        super(message);
        this.httpStatus = httpStatus;
        this.errorCode = errorCode;
    }

    public HttpTransportException(int httpStatus, String errorCode, String message, Throwable cause) {
        super(message, cause);
        this.httpStatus = httpStatus;
        this.errorCode = errorCode;
    }

    /**
     * 返回 HTTP 响应状态码；网络连接/超时等传输层异常返回 {@code 0}。
     */
    public int httpStatus() {
        return httpStatus;
    }

    /**
     * 返回机器错误码（如 {@code UNAUTHORIZED}、{@code WORKER_GROUP_FORBIDDEN} 或 {@code NETWORK_ERROR}）。
     */
    public String errorCode() {
        return errorCode;
    }

    /**
     * 判断当前故障是否属于瞬时网络或服务端过载错误（适合切流或指数退避重试）。
     */
    public boolean isRetryable() {
        return httpStatus == 0 || httpStatus == 408 || httpStatus == 429 || httpStatus >= 500;
    }
}
