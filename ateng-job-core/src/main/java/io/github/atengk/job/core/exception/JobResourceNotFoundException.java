package io.github.atengk.job.core.exception;

/**
 * 目标 {@code JobDefinition} 或 {@code JobExecution} 不存在异常。
 *
 * @author Ateng
 * @since 2026-12-28
 */
public class JobResourceNotFoundException extends AtengJobException {

    public JobResourceNotFoundException(String message) {
        super(message);
    }

    public JobResourceNotFoundException(String message, Throwable cause) {
        super(message, cause);
    }
}
