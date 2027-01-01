package io.github.atengk.job.core.exception;

/**
 * 跨进程/跨网络执行传输异常基类（纯 JDK 内核契约，供 {@code JobEngine} 区分瞬态网络故障与确定性拒绝）。
 *
 * <p>具体传输插件（如 {@code HttpPullTransport}）通过继承本异常暴露状态码、错误码与可重试语义，
 * 使调度内核在不反向依赖任何传输插件模块的前提下实现启动容错与后台补偿决策（ADR-0010）。</p>
 *
 * @author Ateng
 * @since 2027-01-01
 */
public class TransportException extends AtengJobException {

    private final int statusCode;
    private final String errorCode;

    public TransportException(int statusCode, String errorCode, String message) {
        super(message);
        this.statusCode = statusCode;
        this.errorCode = errorCode;
    }

    public TransportException(int statusCode, String errorCode, String message, Throwable cause) {
        super(message, cause);
        this.statusCode = statusCode;
        this.errorCode = errorCode;
    }

    /**
     * 返回传输协议状态码（如 HTTP 状态码）；连接失败或超时等网络层故障返回 {@code 0}。
     */
    public int statusCode() {
        return statusCode;
    }

    /**
     * 返回机器可读错误码（如 {@code NETWORK_ERROR}、{@code UNAUTHORIZED} 或 {@code WORKER_GROUP_FORBIDDEN}）。
     */
    public String errorCode() {
        return errorCode;
    }

    /**
     * 判断当前故障是否属于瞬态网络或服务端过载错误（适合切流、退避重试或后台自动恢复）。
     */
    public boolean isRetryable() {
        return statusCode == 0 || statusCode == 408 || statusCode == 429 || statusCode >= 500;
    }
}
