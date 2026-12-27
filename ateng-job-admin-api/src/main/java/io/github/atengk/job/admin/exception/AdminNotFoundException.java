package io.github.atengk.job.admin.exception;

/**
 * 404 Not Found：目标资源不存在或不在当前租户隔离域内。
 *
 * @author Ateng
 * @since 2026-12-27
 */
public final class AdminNotFoundException extends AdminApiException {

    public AdminNotFoundException(String message) {
        super(404, "Not Found", "NOT_FOUND", message);
    }
}
