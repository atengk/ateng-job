package io.github.atengk.job.core.exception;

/**
 * 轻量幂等 JDBC 模式迁移或校验和比对失败时抛出的异常。
 *
 * @author Ateng
 * @since 2026-12-27
 */
public class SchemaMigrationException extends AtengJobException {

    public SchemaMigrationException(String message) {
        super(message);
    }

    public SchemaMigrationException(String message, Throwable cause) {
        super(message, cause);
    }
}
