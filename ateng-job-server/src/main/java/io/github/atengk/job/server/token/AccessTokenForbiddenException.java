package io.github.atengk.job.server.token;

import io.github.atengk.job.admin.exception.AdminApiException;

/**
 * 403 Forbidden：缺少访问令牌管理权、尝试操作受保护引导根令牌或尝试自吊销/取消自身管理权。
 *
 * @author Ateng
 * @since 2027-01-01
 */
public final class AccessTokenForbiddenException extends AdminApiException {

    public AccessTokenForbiddenException(String code, String message) {
        super(403, "Forbidden", code == null || code.isBlank() ? "ACCESS_TOKEN_FORBIDDEN" : code, message);
    }
}
