package io.github.atengk.job.core.model;

/**
 * 工作节点经 {@code ExecutionTransport.claimBatch} 认领并持有租约的待执行上下文。
 *
 * @param id               执行实例 ID
 * @param tenantId         租户隔离域标识
 * @param definitionId     所属定义 ID
 * @param definitionKey    所属定义键
 * @param workerGroup      所属工作组
 * @param handlerName      目标处理器名称
 * @param attempt          1-based 当前尝试序号
 * @param leaseOwner       租约持有节点 ID
 * @param leaseUntil       租约到期 UTC 毫秒时间戳
 * @param paramsSnapshot   入参 JSON 快照，可为空
 * @param timeoutMs        硬超时阈值（毫秒），{@code 0} 表示不限
 * @param maxRetries       业务异常重试上限
 * @param retryBackoffMs   业务异常退避基准毫秒数
 * @param failoverAttempts 已发生的宕机自愈次数
 * @param traceParent      W3C 链路上下文，可为空
 * @param scheduledAt       计划触发 UTC 毫秒时间戳
 * @param startedAt         本次认领开始 UTC 毫秒时间戳
 * @param triggerSource     触发来源（如 {@code MANUAL}/{@code SCHEDULED}/{@code ONE_SHOT}/{@code RERUN}），可为空
 * @param executionKind     执行实例结构分类（默认 {@link ExecutionKind#STANDARD}）
 * @param parentExecutionId 父执行实例 ID（动态切片或广播子执行时非空）
 * @param rootExecutionId   根执行实例 ID（动态切片、广播或工作流节点时非空）
 * @param shardIndex        动态切片分片序号（0-based，仅 {@code SHARD_TASK} 非空）
 * @param shardTotal        动态切片总分片数（{@code SHARD_TASK} 非空）
 * @author Ateng
 * @since 2026-12-27
 */
public record ClaimedExecution(
        String id,
        String tenantId,
        String definitionId,
        String definitionKey,
        String workerGroup,
        String handlerName,
        int attempt,
        String leaseOwner,
        long leaseUntil,
        String paramsSnapshot,
        long timeoutMs,
        int maxRetries,
        long retryBackoffMs,
        int failoverAttempts,
        String traceParent,
        long scheduledAt,
        long startedAt,
        TriggerSource triggerSource,
        ExecutionKind executionKind,
        String parentExecutionId,
        String rootExecutionId,
        Integer shardIndex,
        Integer shardTotal
) {

    public ClaimedExecution {
        executionKind = executionKind != null ? executionKind : ExecutionKind.STANDARD;
    }

    /**
     * 兼容 18 参构造器（缺省 {@code executionKind = STANDARD} 及分片上下文为空）。
     */
    public ClaimedExecution(String id,
                            String tenantId,
                            String definitionId,
                            String definitionKey,
                            String workerGroup,
                            String handlerName,
                            int attempt,
                            String leaseOwner,
                            long leaseUntil,
                            String paramsSnapshot,
                            long timeoutMs,
                            int maxRetries,
                            long retryBackoffMs,
                            int failoverAttempts,
                            String traceParent,
                            long scheduledAt,
                            long startedAt,
                            TriggerSource triggerSource) {
        this(id, tenantId, definitionId, definitionKey, workerGroup, handlerName, attempt, leaseOwner,
                leaseUntil, paramsSnapshot, timeoutMs, maxRetries, retryBackoffMs, failoverAttempts, traceParent,
                scheduledAt, startedAt, triggerSource, ExecutionKind.STANDARD, null, null, null, null);
    }

    /**
     * 兼容 17 参构造器（缺省 {@code triggerSource = null}）。
     */
    public ClaimedExecution(String id,
                            String tenantId,
                            String definitionId,
                            String definitionKey,
                            String workerGroup,
                            String handlerName,
                            int attempt,
                            String leaseOwner,
                            long leaseUntil,
                            String paramsSnapshot,
                            long timeoutMs,
                            int maxRetries,
                            long retryBackoffMs,
                            int failoverAttempts,
                            String traceParent,
                            long scheduledAt,
                            long startedAt) {
        this(id, tenantId, definitionId, definitionKey, workerGroup, handlerName, attempt, leaseOwner,
                leaseUntil, paramsSnapshot, timeoutMs, maxRetries, retryBackoffMs, failoverAttempts, traceParent,
                scheduledAt, startedAt, null, ExecutionKind.STANDARD, null, null, null, null);
    }

    /**
     * 兼容历史 16 参构造器（缺省 {@code retryBackoffMs = 5_000L}，与 {@code JobHandler} 默认值对齐）。
     */
    public ClaimedExecution(String id,
                            String tenantId,
                            String definitionId,
                            String definitionKey,
                            String workerGroup,
                            String handlerName,
                            int attempt,
                            String leaseOwner,
                            long leaseUntil,
                            String paramsSnapshot,
                            long timeoutMs,
                            int maxRetries,
                            int failoverAttempts,
                            String traceParent,
                            long scheduledAt,
                            long startedAt) {
        this(id, tenantId, definitionId, definitionKey, workerGroup, handlerName, attempt, leaseOwner,
                leaseUntil, paramsSnapshot, timeoutMs, maxRetries, 5_000L, failoverAttempts, traceParent,
                scheduledAt, startedAt, null, ExecutionKind.STANDARD, null, null, null, null);
    }
}
