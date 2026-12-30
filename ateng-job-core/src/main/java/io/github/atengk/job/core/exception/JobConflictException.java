package io.github.atengk.job.core.exception;

/**
 * 调度实体状态冲突异常（如同名定义已存在、乐观锁版本冲突、存在活跃执行禁止删除或重跑 {@code bizKey} 冲突）。
 *
 * @author Ateng
 * @since 2026-12-28
 */
public class JobConflictException extends AtengJobException {

    public static final String CODE_CONFLICT = "CONFLICT";
    public static final String CODE_DEFINITION_ALREADY_EXISTS = "DEFINITION_ALREADY_EXISTS";
    public static final String CODE_VERSION_CONFLICT = "VERSION_CONFLICT";
    public static final String CODE_ACTIVE_EXECUTIONS_EXIST = "ACTIVE_EXECUTIONS_EXIST";
    public static final String CODE_BIZ_KEY_CONFLICT = "BIZ_KEY_CONFLICT";
    public static final String CODE_TARGET_NODE_OFFLINE = "TARGET_NODE_OFFLINE";
    public static final String CODE_CALENDAR_ALREADY_EXISTS = "CALENDAR_ALREADY_EXISTS";
    public static final String CODE_CALENDAR_IN_USE = "CALENDAR_IN_USE";
    public static final String CODE_SHARDING_NOT_RESUMABLE = "SHARDING_NOT_RESUMABLE";
    public static final String CODE_WORKFLOW_NOT_RESUMABLE = "WORKFLOW_NOT_RESUMABLE";
    public static final String CODE_WORKFLOW_ALREADY_EXISTS = "WORKFLOW_ALREADY_EXISTS";
    public static final String CODE_ACTIVE_WORKFLOW_RUNS_EXIST = "ACTIVE_WORKFLOW_RUNS_EXIST";
    public static final String CODE_DEFINITION_IN_USE_BY_WORKFLOW = "DEFINITION_IN_USE_BY_WORKFLOW";

    private final String errorCode;

    public JobConflictException(String message) {
        this(CODE_CONFLICT, message, null);
    }

    public JobConflictException(String errorCode, String message) {
        this(errorCode, message, null);
    }

    public JobConflictException(String errorCode, String message, Throwable cause) {
        super(message, cause);
        this.errorCode = (errorCode == null || errorCode.isBlank()) ? CODE_CONFLICT : errorCode;
    }

    /**
     * 获取结构化冲突错误码。
     *
     * @return 非空错误码
     */
    public String errorCode() {
        return errorCode;
    }
}
