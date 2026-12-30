package io.github.atengk.job.core.exception;

/**
 * 输入参数或调度配置校验失败异常。
 *
 * <p>继承自 {@link IllegalArgumentException}，便于纯 Java 调用方按标准参数异常处理，
 * 同时携带结构化错误码供 HTTP 控制面准确映射为 RFC 9457 {@code 400 Bad Request}。</p>
 *
 * @author Ateng
 * @since 2026-12-28
 */
public class JobValidationException extends IllegalArgumentException {

    public static final String CODE_INVALID_ARGUMENT = "INVALID_ARGUMENT";
    public static final String CODE_INVALID_CRON = "INVALID_CRON";
    public static final String CODE_INVALID_TIMEZONE = "INVALID_TIMEZONE";
    public static final String CODE_INVALID_TRIGGER_CONFIG = "INVALID_TRIGGER_CONFIG";
    public static final String CODE_INVALID_JSON = "INVALID_JSON";
    public static final String CODE_INVALID_PARAMS_JSON = "INVALID_PARAMS_JSON";
    public static final String CODE_INVALID_CALENDAR_RULES = "INVALID_CALENDAR_RULES";
    public static final String CODE_OUTPUT_LIMIT_EXCEEDED = "OUTPUT_LIMIT_EXCEEDED";
    public static final String CODE_INVALID_OUTPUT_JSON = "INVALID_OUTPUT_JSON";
    public static final String CODE_INVALID_WORKFLOW_DAG = "INVALID_WORKFLOW_DAG";
    public static final String CODE_WORKFLOW_DAG_CYCLE = "WORKFLOW_DAG_CYCLE";
    public static final String CODE_WORKFLOW_NODE_LIMIT_EXCEEDED = "WORKFLOW_NODE_LIMIT_EXCEEDED";
    public static final String CODE_UNKNOWN_WORKFLOW_NODE_TYPE = "UNKNOWN_WORKFLOW_NODE_TYPE";
    public static final String CODE_WORKFLOW_DEFINITION_REF_NOT_FOUND = "WORKFLOW_DEFINITION_REF_NOT_FOUND";
    public static final String CODE_WORKFLOW_INVALID_EDGE = "WORKFLOW_INVALID_EDGE";
    public static final String CODE_WORKFLOW_INVALID_CONDITION = "WORKFLOW_INVALID_CONDITION";
    public static final String CODE_EXPRESSION_ENGINE_UNAVAILABLE = "EXPRESSION_ENGINE_UNAVAILABLE";
    public static final String CODE_WORKFLOW_PARAM_TEMPLATE_ERROR = "WORKFLOW_PARAM_TEMPLATE_ERROR";
    public static final String CODE_WORKFLOW_NODE_NOT_FOUND = "WORKFLOW_NODE_NOT_FOUND";

    private final String errorCode;

    public JobValidationException(String message) {
        this(CODE_INVALID_ARGUMENT, message, null);
    }

    public JobValidationException(String errorCode, String message) {
        this(errorCode, message, null);
    }

    public JobValidationException(String errorCode, String message, Throwable cause) {
        super(message, cause);
        this.errorCode = (errorCode == null || errorCode.isBlank()) ? CODE_INVALID_ARGUMENT : errorCode;
    }

    /**
     * 获取结构化校验错误码（如 {@code INVALID_ARGUMENT}、{@code INVALID_CRON}）。
     *
     * @return 非空错误码
     */
    public String errorCode() {
        return errorCode;
    }
}
