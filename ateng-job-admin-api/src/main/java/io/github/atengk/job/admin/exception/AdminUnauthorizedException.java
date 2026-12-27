package io.github.atengk.job.admin.exception;

/**
 * 401 Unauthorized：当前请求未通过宿主鉴权。
 *
 * @author Ateng
 * @since 2026-12-27
 */
public final class AdminUnauthorizedException extends AdminApiException {

    public AdminUnauthorizedException(String message) {
        super(401, "Unauthorized", "UNAUTHORIZED", message);
    }
}
