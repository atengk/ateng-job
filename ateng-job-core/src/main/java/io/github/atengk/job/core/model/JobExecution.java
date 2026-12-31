package io.github.atengk.job.core.model;

/**
 * 不可变执行实例 {@code JobExecution} 全景快照，对应冷表 {@code ateng_job_execution}。
 *
 * @param id                UUIDv7 主键（热冷两表共享同一 ID）
 * @param tenantId          租户隔离域标识
 * @param definitionId      所属 {@code JobDefinition} ID
 * @param definitionKey     所属 {@code JobDefinition} 键
 * @param workerGroup       执行工作组
 * @param handlerName       目标 {@code JobHandler} 名称
 * @param triggerSource     触发来源
 * @param triggeredBy       触发操作人，可为空
 * @param status            当前 6 态生命周期状态
 * @param scheduledAt       计划触发 UTC 毫秒时间戳
 * @param startedAt         开始执行 UTC 毫秒时间戳，未开始时为空
 * @param finishedAt        进入终态 UTC 毫秒时间戳，未结束时为空
 * @param attempt           1-based 执行尝试序号
 * @param maxRetries        业务异常重试上限快照
 * @param failoverAttempts  宕机租约自愈已发生次数
 * @param leaseOwner        当前或最后持有租约的节点标识，可为空
 * @param cancelRequested   协作式取消请求标志
 * @param bizKey            活跃态业务幂等键，可为空
 * @param paramsSnapshot    入参 JSON 快照，可为空
 * @param resultSummary     成功结果摘要，可为空
 * @param errorCode         失败错误码，可为空
 * @param errorMessage      失败简短原因，可为空
 * @param errorStack        失败异常堆栈，可为空
 * @param traceParent       W3C 链路追踪上下文，可为空
 * @param targetNodeId      广播定向认领目标节点 ID，可为空
 * @param parentExecutionId 父执行实例 ID（用于广播汇总及后续分片/编排），可为空
 * @param rootExecutionId   根执行实例 ID，可为空
 * @param createdAt         创建 UTC 毫秒时间戳
 * @param updatedAt         最后更新 UTC 毫秒时间戳
 * @param executionKind          执行实例结构分类（默认 {@link ExecutionKind#STANDARD}）
 * @param outputJson             受控结构化 JSON 输出（默认上限 64 KiB），可为空
 * @param shardIndex             动态切片分片序号（0-based，仅 {@code SHARD_TASK} 非空）
 * @param shardTotal             动态切片总分片数（{@code SHARD_PARENT} 与 {@code SHARD_TASK} 非空）
 * @param shardDedupKey          动态切片幂等去重键（受唯一索引保护），可为空
 * @param resumedFromExecutionId 不可变续跑来源父执行 ID，可为空
 * @param workflowNodeId         工作流 DAG 节点逻辑 ID（仅 {@code WORKFLOW_NODE} 非空）
 * @author Ateng
 * @since 2026-12-27
 */
public record JobExecution(
        String id,
        String tenantId,
        String definitionId,
        String definitionKey,
        String workerGroup,
        String handlerName,
        TriggerSource triggerSource,
        String triggeredBy,
        JobExecutionStatus status,
        long scheduledAt,
        Long startedAt,
        Long finishedAt,
        int attempt,
        int maxRetries,
        int failoverAttempts,
        String leaseOwner,
        boolean cancelRequested,
        String bizKey,
        String paramsSnapshot,
        String resultSummary,
        String errorCode,
        String errorMessage,
        String errorStack,
        String traceParent,
        String targetNodeId,
        String parentExecutionId,
        String rootExecutionId,
        long createdAt,
        long updatedAt,
        ExecutionKind executionKind,
        String outputJson,
        Integer shardIndex,
        Integer shardTotal,
        String shardDedupKey,
        String resumedFromExecutionId,
        String workflowNodeId
) {

    public JobExecution {
        executionKind = executionKind != null ? executionKind : ExecutionKind.STANDARD;
    }

    /**
     * 判定当前执行实例是否为断点续跑中「零重算直接继承复用」的历史快照（如 {@code SHARD_MAP} 合成跳过记录，
     * 或续跑派生 {@code SHARD_PARENT} 下直接继承原成功终态的 {@code SHARD_TASK}）。
     *
     * <p>新落库的复用分片显式记录 {@code attempt = 0}；同时通过 {@code startedAt < createdAt}
     * 兼容已持久化的历史复用分片，确保旧数据无需迁移即可与真正补跑的分片精准区分。</p>
     *
     * @return {@code true} 表示零重算复用快照，{@code false} 表示真实调度/补跑执行实例
     */
    public boolean isReusedSnapshot() {
        if (resumedFromExecutionId == null || resumedFromExecutionId.isBlank()) {
            return false;
        }
        if (executionKind == ExecutionKind.SHARD_MAP && "system:resume".equals(leaseOwner)) {
            return true;
        }
        if (executionKind == ExecutionKind.SHARD_TASK && status == JobExecutionStatus.SUCCEEDED) {
            return attempt == 0 || (startedAt != null && startedAt < createdAt);
        }
        return false;
    }

    /**
     * 向后兼容 31 参构造器（缺省 V003 动态切片与工作流扩展列均为 {@code null}）。
     */
    public JobExecution(
            String id,
            String tenantId,
            String definitionId,
            String definitionKey,
            String workerGroup,
            String handlerName,
            TriggerSource triggerSource,
            String triggeredBy,
            JobExecutionStatus status,
            long scheduledAt,
            Long startedAt,
            Long finishedAt,
            int attempt,
            int maxRetries,
            int failoverAttempts,
            String leaseOwner,
            boolean cancelRequested,
            String bizKey,
            String paramsSnapshot,
            String resultSummary,
            String errorCode,
            String errorMessage,
            String errorStack,
            String traceParent,
            String targetNodeId,
            String parentExecutionId,
            String rootExecutionId,
            long createdAt,
            long updatedAt,
            ExecutionKind executionKind,
            String outputJson
    ) {
        this(
                id, tenantId, definitionId, definitionKey, workerGroup, handlerName,
                triggerSource, triggeredBy, status, scheduledAt, startedAt, finishedAt,
                attempt, maxRetries, failoverAttempts, leaseOwner, cancelRequested,
                bizKey, paramsSnapshot, resultSummary, errorCode, errorMessage, errorStack,
                traceParent, targetNodeId, parentExecutionId, rootExecutionId,
                createdAt, updatedAt, executionKind, outputJson,
                null, null, null, null, null
        );
    }

    /**
     * 向后兼容 30 参构造器（缺省 {@code outputJson = null} 及 V003 扩展列）。
     */
    public JobExecution(
            String id,
            String tenantId,
            String definitionId,
            String definitionKey,
            String workerGroup,
            String handlerName,
            TriggerSource triggerSource,
            String triggeredBy,
            JobExecutionStatus status,
            long scheduledAt,
            Long startedAt,
            Long finishedAt,
            int attempt,
            int maxRetries,
            int failoverAttempts,
            String leaseOwner,
            boolean cancelRequested,
            String bizKey,
            String paramsSnapshot,
            String resultSummary,
            String errorCode,
            String errorMessage,
            String errorStack,
            String traceParent,
            String targetNodeId,
            String parentExecutionId,
            String rootExecutionId,
            long createdAt,
            long updatedAt,
            ExecutionKind executionKind
    ) {
        this(
                id, tenantId, definitionId, definitionKey, workerGroup, handlerName,
                triggerSource, triggeredBy, status, scheduledAt, startedAt, finishedAt,
                attempt, maxRetries, failoverAttempts, leaseOwner, cancelRequested,
                bizKey, paramsSnapshot, resultSummary, errorCode, errorMessage, errorStack,
                traceParent, targetNodeId, parentExecutionId, rootExecutionId,
                createdAt, updatedAt, executionKind, null,
                null, null, null, null, null
        );
    }

    /**
     * 向后兼容 29 参构造器（默认 {@link ExecutionKind#STANDARD} 与 {@code outputJson = null}）。
     */
    public JobExecution(
            String id,
            String tenantId,
            String definitionId,
            String definitionKey,
            String workerGroup,
            String handlerName,
            TriggerSource triggerSource,
            String triggeredBy,
            JobExecutionStatus status,
            long scheduledAt,
            Long startedAt,
            Long finishedAt,
            int attempt,
            int maxRetries,
            int failoverAttempts,
            String leaseOwner,
            boolean cancelRequested,
            String bizKey,
            String paramsSnapshot,
            String resultSummary,
            String errorCode,
            String errorMessage,
            String errorStack,
            String traceParent,
            String targetNodeId,
            String parentExecutionId,
            String rootExecutionId,
            long createdAt,
            long updatedAt
    ) {
        this(
                id, tenantId, definitionId, definitionKey, workerGroup, handlerName,
                triggerSource, triggeredBy, status, scheduledAt, startedAt, finishedAt,
                attempt, maxRetries, failoverAttempts, leaseOwner, cancelRequested,
                bizKey, paramsSnapshot, resultSummary, errorCode, errorMessage, errorStack,
                traceParent, targetNodeId, parentExecutionId, rootExecutionId,
                createdAt, updatedAt,
                ExecutionKind.STANDARD,
                null,
                null, null, null, null, null
        );
    }
}
