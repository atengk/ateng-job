package io.github.atengk.job.core.model;

/**
 * 经由 {@code ExecutionEventSink} 旁路接缝单向发布的执行与告警领域事件。
 *
 * @param type          事件类型
 * @param executionId   关联执行实例 ID，告警恢复等事件可对应触发实例
 * @param tenantId      租户隔离域标识
 * @param definitionKey 定义键
 * @param workerGroup   工作组
 * @param handlerName   处理器名称
 * @param attempt       1-based 尝试序号
 * @param occurredAt    事件发生 UTC 毫秒时间戳
 * @param summary       结果或告警摘要，可为空
 * @param errorCode            失败错误码，可为空
 * @param errorMessage         失败说明，可为空
 * @param consecutiveFailures  告警事件关联的连续失败计数（非告警事件为 {@code 0}）
 * @param suppressedAlertCount 冷却期内被抑制的告警次数（非告警事件为 {@code 0}）
 * @author Ateng
 * @since 2026-12-27
 */
public record ExecutionEvent(
        ExecutionEventType type,
        String executionId,
        String tenantId,
        String definitionKey,
        String workerGroup,
        String handlerName,
        int attempt,
        long occurredAt,
        String summary,
        String errorCode,
        String errorMessage,
        int consecutiveFailures,
        int suppressedAlertCount
) {

    /**
     * 兼容历史 11 参构造器（缺省 {@code consecutiveFailures = 0}、{@code suppressedAlertCount = 0}）。
     */
    public ExecutionEvent(ExecutionEventType type,
                          String executionId,
                          String tenantId,
                          String definitionKey,
                          String workerGroup,
                          String handlerName,
                          int attempt,
                          long occurredAt,
                          String summary,
                          String errorCode,
                          String errorMessage) {
        this(type, executionId, tenantId, definitionKey, workerGroup, handlerName, attempt,
                occurredAt, summary, errorCode, errorMessage, 0, 0);
    }
}
