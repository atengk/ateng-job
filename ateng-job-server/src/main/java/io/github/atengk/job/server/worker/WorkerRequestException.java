package io.github.atengk.job.server.worker;

/**
 * {@code /internal/worker/*} 机器接口结构化异常，携带精确 HTTP 状态码与稳定机器错误码。
 *
 * @author Ateng
 * @since 2026-12-29
 */
public final class WorkerRequestException extends RuntimeException {

    private final int status;
    private final String code;

    public WorkerRequestException(int status, String code, String message) {
        super(message);
        this.status = status;
        this.code = code;
    }

    public WorkerRequestException(int status, String code, String message, Throwable cause) {
        super(message, cause);
        this.status = status;
        this.code = code;
    }

    public int status() {
        return status;
    }

    public String code() {
        return code;
    }

    public static WorkerRequestException badRequest(String code, String message) {
        return new WorkerRequestException(400, code, message);
    }

    public static WorkerRequestException unauthorized(String code, String message) {
        return new WorkerRequestException(401, code, message);
    }

    public static WorkerRequestException forbidden(String code, String message) {
        return new WorkerRequestException(403, code, message);
    }

    public static WorkerRequestException payloadTooLarge(String message) {
        return new WorkerRequestException(413, "PAYLOAD_TOO_LARGE", message);
    }
}
