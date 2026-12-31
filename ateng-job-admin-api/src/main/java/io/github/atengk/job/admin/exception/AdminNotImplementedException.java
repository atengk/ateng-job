package io.github.atengk.job.admin.exception;

import java.util.Map;

/**
 * 控制面可选扩展能力未启用或未实现异常（映射为 HTTP {@code 501 Not Implemented} RFC 9457 Problem Details）。
 *
 * @author Ateng
 * @since 2026-12-31
 */
public final class AdminNotImplementedException extends AdminApiException {

    public AdminNotImplementedException(String code, String message) {
        super(501, "Not Implemented", code, message);
    }

    public AdminNotImplementedException(String code, String message, Map<String, Object> extensions) {
        super(501, "Not Implemented", code, message, extensions);
    }
}
