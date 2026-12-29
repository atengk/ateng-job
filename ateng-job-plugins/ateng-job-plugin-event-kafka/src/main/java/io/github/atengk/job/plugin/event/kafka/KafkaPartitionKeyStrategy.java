package io.github.atengk.job.plugin.event.kafka;

import io.github.atengk.job.core.model.ExecutionEvent;

/**
 * Kafka 旁路事件分区键提取策略。
 *
 * <p>默认采用 {@link #DEFINITION_KEY}，保证同一任务定义的终态与三阶防风暴告警事件落入相同分区，
 * 便于下游告警中台或审计系统按定义维度顺序消费；高并发吞吐场景可切换为 {@link #EXECUTION_ID}。</p>
 *
 * @author Ateng
 * @since 2026-12-29
 */
public enum KafkaPartitionKeyStrategy {

    /**
     * 按任务定义键（{@code definitionKey}）分区（默认），同定义事件保序消费。
     */
    DEFINITION_KEY,

    /**
     * 按执行实例 ID（{@code executionId}）分区，最大化跨分区并行散列度。
     */
    EXECUTION_ID,

    /**
     * 按租户标识（{@code tenantId}）分区，适合按租户维度聚合消费。
     */
    TENANT_ID,

    /**
     * 按工作组（{@code workerGroup}）分区。
     */
    WORKER_GROUP,

    /**
     * 不设置消息键（返回 {@code null}），交由 Kafka 默认黏性分区器轮询分配。
     */
    NONE;

    /**
     * 根据当前策略从领域事件提取 Kafka 消息分区键。
     *
     * @param event 领域事件
     * @return 消息键，缺失或选择 {@link #NONE} 时返回 {@code null}
     */
    public String resolveKey(ExecutionEvent event) {
        if (event == null) {
            return null;
        }
        String candidate = switch (this) {
            case DEFINITION_KEY -> event.definitionKey();
            case EXECUTION_ID -> event.executionId();
            case TENANT_ID -> event.tenantId();
            case WORKER_GROUP -> event.workerGroup();
            case NONE -> null;
        };
        return (candidate == null || candidate.isBlank()) ? null : candidate;
    }
}
