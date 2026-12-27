package io.github.atengk.job.admin.exception;

/**
 * 409 Conflict：乐观锁版本冲突、唯一键重复或存在活跃执行实例阻断删除。
 *
 * @author Ateng
 * @since 2026-12-27
 */
public final class AdminConflictException extends AdminApiException {

    public AdminConflictException(String code, String message) {
        super(409, "Conflict", code == null || code.isBlank() ? "CONFLICT" : code, message);
    }

    public AdminConflictException(String message) {
        this("CONFLICT", message);
    }
}
