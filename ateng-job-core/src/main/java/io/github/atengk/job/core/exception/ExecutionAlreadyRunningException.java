package io.github.atengk.job.core.exception;

/**
 * 当 {@code RESCHEDULE_IF_PENDING} 命中已处于 {@code RUNNING} 态的活跃 {@code bizKey} 实例时抛出的冲突异常。
 *
 * @author Ateng
 * @since 2026-12-27
 */
public class ExecutionAlreadyRunningException extends AtengJobException {

    private final String executionId;
    private final String definitionKey;
    private final String bizKey;

    public ExecutionAlreadyRunningException(String executionId, String definitionKey, String bizKey) {
        super("目标业务键对应的任务正在执行中，无法重排: definitionKey=" + definitionKey
                + ", bizKey=" + bizKey + ", executionId=" + executionId);
        this.executionId = executionId;
        this.definitionKey = definitionKey;
        this.bizKey = bizKey;
    }

    public String getExecutionId() {
        return executionId;
    }

    public String getDefinitionKey() {
        return definitionKey;
    }

    public String getBizKey() {
        return bizKey;
    }
}
