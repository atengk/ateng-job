package io.github.atengk.job.admin.exception;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 控制面 REST API 异常基类，统一映射到 RFC 9457 Problem Details（{@code application/problem+json}）。
 *
 * @author Ateng
 * @since 2026-12-27
 */
public abstract class AdminApiException extends RuntimeException {

    private final int status;
    private final String title;
    private final String code;
    private final Map<String, Object> extensions;

    protected AdminApiException(int status, String title, String code, String message) {
        this(status, title, code, message, Map.of());
    }

    protected AdminApiException(int status, String title, String code, String message, Map<String, Object> extensions) {
        super(message);
        this.status = status;
        this.title = title;
        this.code = code;
        this.extensions = extensions == null || extensions.isEmpty()
                ? Map.of()
                : Collections.unmodifiableMap(new LinkedHashMap<>(extensions));
    }

    public int status() {
        return status;
    }

    public String title() {
        return title;
    }

    public String code() {
        return code;
    }

    public Map<String, Object> extensions() {
        return extensions;
    }
}
