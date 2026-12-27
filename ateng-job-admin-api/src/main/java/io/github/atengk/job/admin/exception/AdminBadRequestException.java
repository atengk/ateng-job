package io.github.atengk.job.admin.exception;

/**
 * 400 Bad Request：请求参数、Cron 表达式、时区或时间窗不合法。
 *
 * @author Ateng
 * @since 2026-12-27
 */
public final class AdminBadRequestException extends AdminApiException {

    public AdminBadRequestException(String code, String message) {
        super(400, "Bad Request", code == null || code.isBlank() ? "INVALID_ARGUMENT" : code, message);
    }

    public AdminBadRequestException(String message) {
        this("INVALID_ARGUMENT", message);
    }
}
