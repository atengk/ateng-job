package io.github.atengk.job.transport.http;

import io.github.atengk.job.core.exception.TransportException;

/**
 * 跨库 HTTP 传输异常，封装 HTTP 状态码（网络层故障为 {@code 0}）与服务端机器错误码。
 *
 * @author Ateng
 * @since 2026-12-29
 */
public final class HttpTransportException extends TransportException {

    public HttpTransportException(int httpStatus, String errorCode, String message) {
        super(httpStatus, errorCode, message);
    }

    public HttpTransportException(int httpStatus, String errorCode, String message, Throwable cause) {
        super(httpStatus, errorCode, message, cause);
    }

    /**
     * 返回 HTTP 响应状态码；网络连接/超时等传输层异常返回 {@code 0}。
     */
    public int httpStatus() {
        return statusCode();
    }
}
