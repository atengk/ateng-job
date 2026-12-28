package io.github.atengk.job.admin.exception;

import java.util.Map;

/**
 * 控制面服务容量受限或暂不可用异常（映射为 HTTP {@code 503 Service Unavailable} RFC 9457 Problem Details）。
 *
 * @author Ateng
 * @since 2026-12-28
 */
public final class AdminServiceUnavailableException extends AdminApiException {

    public AdminServiceUnavailableException(String code, String message) {
        super(503, "Service Unavailable", code, message);
    }

    public AdminServiceUnavailableException(String code, String message, Map<String, Object> extensions) {
        super(503, "Service Unavailable", code, message, extensions);
    }
}
