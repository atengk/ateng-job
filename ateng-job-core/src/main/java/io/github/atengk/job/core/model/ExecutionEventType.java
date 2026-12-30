package io.github.atengk.job.core.model;

/**
 * 旁路 {@code ExecutionEventSink} 发布的领域事件类型。
 *
 * @author Ateng
 * @since 2026-12-27
 */
public enum ExecutionEventType {
    EXECUTION_STARTED,
    EXECUTION_SUCCEEDED,
    EXECUTION_FAILED,
    EXECUTION_CANCELLED,
    EXECUTION_DISCARDED,
    ALERT_TRIGGERED,
    ALERT_RECOVERED,
    WORKFLOW_STARTED,
    WORKFLOW_SUCCEEDED,
    WORKFLOW_FAILED,
    WORKFLOW_CANCELLED,
    WORKFLOW_ALERT_TRIGGERED,
    WORKFLOW_ALERT_RECOVERED
}
