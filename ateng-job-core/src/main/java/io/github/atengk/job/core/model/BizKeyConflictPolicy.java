package io.github.atengk.job.core.model;

/**
 * 活跃态 {@code (tenant_id, definition_key, biz_key)} 冲突裁决策略。
 *
 * <p>仅在热表 {@code ateng_job_execution_active} 中仍存在相同活跃业务键哈希时生效；
 * 前一次执行进入终态并从热表删除后，同业务键可立即作为新实例入队。</p>
 *
 * @author Ateng
 * @since 2026-12-27
 */
public enum BizKeyConflictPolicy {

    /**
     * 幂等忽略新入队请求，直接返回已有活跃实例的 {@code executionId}，
     * 不写冷表孤儿行、不污染调用方外层事务，且不触发新的唤醒通知。
     */
    IGNORE_EXISTING,

    /**
     * 若已有活跃实例处于 {@code PENDING}，原子更新其计划触发时刻与入参快照并返回原 {@code executionId}；
     * 若已处于 {@code RUNNING}，抛出 {@code ExecutionAlreadyRunningException} 且不改动运行中入参。
     */
    RESCHEDULE_IF_PENDING
}
