package io.github.atengk.job.core.model;

import java.util.Set;

/**
 * {@code JobExecution} 多维分页检索条件（支持精确到秒/毫秒时间窗与部门级工作组数据域过滤）。
 *
 * @param tenantId            目标租户隔离域标识
 * @param allowedWorkerGroups 可选主体数据域白名单（空集合表示不限）
 * @param definitionKey       可选定义键精确筛选
 * @param workerGroup         可选工作组精确筛选
 * @param status              可选执行状态筛选
 * @param triggerSource       可选触发来源筛选
 * @param bizKey              可选业务幂等键精确筛选
 * @param traceParent         可选 W3C {@code traceparent} 精确筛选
 * @param fromCreatedAtMs     可选创建起始 UTC 毫秒时间戳（闭区间）
 * @param toCreatedAtMs       可选创建截止 UTC 毫秒时间戳（闭区间）
 * @param page                1-based 页码，缺省 1
 * @param size                每页条数，缺省 20，上限 200
 * @param executionKind       可选实例结构分类筛选（如 {@code SHARD_PARENT} / {@code SHARD_TASK}）
 * @param topLevelOnly        是否仅查询顶层/父级执行实例（过滤 {@code parent_execution_id IS NULL}，屏蔽子分片与广播子任务）
 * @param leaseOwner          可选执行节点标识精确筛选（对应 {@code lease_owner}）
 * @author Ateng
 * @since 2026-12-27
 */
public record ExecutionQuery(
        String tenantId,
        Set<String> allowedWorkerGroups,
        String definitionKey,
        String workerGroup,
        JobExecutionStatus status,
        TriggerSource triggerSource,
        String bizKey,
        String traceParent,
        Long fromCreatedAtMs,
        Long toCreatedAtMs,
        int page,
        int size,
        ExecutionKind executionKind,
        boolean topLevelOnly,
        String leaseOwner
) {

    public static final int DEFAULT_SIZE = 20;
    public static final int MAX_SIZE = 200;

    public ExecutionQuery {
        allowedWorkerGroups = allowedWorkerGroups == null ? Set.of() : Set.copyOf(allowedWorkerGroups);
        page = Math.max(1, page);
        size = size <= 0 ? DEFAULT_SIZE : Math.min(size, MAX_SIZE);
    }

    /**
     * 向后兼容 14 参构造器（不限定 {@code leaseOwner}）。
     */
    public ExecutionQuery(
            String tenantId,
            Set<String> allowedWorkerGroups,
            String definitionKey,
            String workerGroup,
            JobExecutionStatus status,
            TriggerSource triggerSource,
            String bizKey,
            String traceParent,
            Long fromCreatedAtMs,
            Long toCreatedAtMs,
            int page,
            int size,
            ExecutionKind executionKind,
            boolean topLevelOnly
    ) {
        this(
                tenantId, allowedWorkerGroups, definitionKey, workerGroup,
                status, triggerSource, bizKey, traceParent,
                fromCreatedAtMs, toCreatedAtMs, page, size,
                executionKind, topLevelOnly, null
        );
    }

    /**
     * 向后兼容 12 参构造器（不限定 {@code executionKind}、包含全部层级实例且不限定 {@code leaseOwner}）。
     */
    public ExecutionQuery(
            String tenantId,
            Set<String> allowedWorkerGroups,
            String definitionKey,
            String workerGroup,
            JobExecutionStatus status,
            TriggerSource triggerSource,
            String bizKey,
            String traceParent,
            Long fromCreatedAtMs,
            Long toCreatedAtMs,
            int page,
            int size
    ) {
        this(
                tenantId, allowedWorkerGroups, definitionKey, workerGroup,
                status, triggerSource, bizKey, traceParent,
                fromCreatedAtMs, toCreatedAtMs, page, size,
                null, false, null
        );
    }

    public long offset() {
        return (long) (page - 1) * size;
    }
}
