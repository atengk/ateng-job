package io.github.atengk.job.core.security;

import io.github.atengk.job.core.exception.NonRetryableJobException;

/**
 * 目标地址被防 SSRF 纵深护栏阻断时抛出的不可重试安全异常。
 *
 * <p>继承 {@link NonRetryableJobException}，调度引擎捕获后直接短路进入终态 {@code FAILED}，
 * 避免对恶意或违规内网/元数据目标反复触发业务重试。</p>
 *
 * @author Ateng
 * @since 2026-12-29
 */
public class SsrfBlockedException extends NonRetryableJobException {

    /**
     * 标准化 SSRF 拦截错误码。
     */
    public static final String ERROR_CODE = "SSRF_BLOCKED";

    private final String sanitizedTarget;
    private final String reason;

    public SsrfBlockedException(String sanitizedTarget, String reason) {
        this(sanitizedTarget, reason, null);
    }

    public SsrfBlockedException(String sanitizedTarget, String reason, Throwable cause) {
        super(ERROR_CODE, buildMessage(sanitizedTarget, reason), cause);
        this.sanitizedTarget = sanitizedTarget;
        this.reason = reason;
    }

    /**
     * 获取已脱敏（不含查询串与用户信息）的被拦截目标地址。
     *
     * @return 脱敏后的目标标识
     */
    public String getSanitizedTarget() {
        return sanitizedTarget;
    }

    /**
     * 获取拦截原因摘要。
     *
     * @return 拦截原因
     */
    public String getReason() {
        return reason;
    }

    private static String buildMessage(String sanitizedTarget, String reason) {
        String safeReason = (reason == null || reason.isBlank()) ? "目标地址不符合安全出网策略" : reason;
        if (sanitizedTarget == null || sanitizedTarget.isBlank()) {
            return "SSRF 防护阻断: " + safeReason;
        }
        return "SSRF 防护阻断 [" + sanitizedTarget + "]: " + safeReason;
    }
}
