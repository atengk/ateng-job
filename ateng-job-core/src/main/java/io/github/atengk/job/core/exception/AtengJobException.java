package io.github.atengk.job.core.exception;

/**
 * {@code ateng-job} 内核统一非受检异常基类。
 *
 * @author Ateng
 * @since 2026-12-27
 */
public class AtengJobException extends RuntimeException {

    public AtengJobException(String message) {
        super(message);
    }

    public AtengJobException(String message, Throwable cause) {
        super(message, cause);
    }
}
