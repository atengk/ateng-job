package io.github.atengk.job.core.exception;

/**
 * 标记不可重试的致命任务异常，执行引擎捕获后应直接短路进入终态 {@code FAILED}。
 *
 * @author Ateng
 * @since 2026-12-27
 */
public class NonRetryableJobException extends AtengJobException {

    private final String errorCode;

    public NonRetryableJobException(String message) {
        this("NON_RETRYABLE", message, null);
    }

    public NonRetryableJobException(String errorCode, String message) {
        this(errorCode, message, null);
    }

    public NonRetryableJobException(String errorCode, String message, Throwable cause) {
        super(message, cause);
        this.errorCode = errorCode == null || errorCode.isBlank() ? "NON_RETRYABLE" : errorCode;
    }

    public String getErrorCode() {
        return errorCode;
    }
}
