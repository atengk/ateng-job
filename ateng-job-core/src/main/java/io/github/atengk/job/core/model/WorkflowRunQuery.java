package io.github.atengk.job.core.model;

/**
 * {@link WorkflowRun} 多条件分页查询参数。
 *
 * @param tenantId    可选租户隔离域过滤
 * @param workflowKey 可选工作流定义键精确过滤
 * @param status      可选运行态状态过滤
 * @param bizKey      可选业务幂等键精确过滤
 * @param page        1-based 页码，缺省 1
 * @param size        每页条数，缺省 20，上限 200
 * @author Ateng
 * @since 2026-12-30
 */
public record WorkflowRunQuery(
        String tenantId,
        String workflowKey,
        WorkflowRunStatus status,
        String bizKey,
        int page,
        int size
) {

    public static final int DEFAULT_SIZE = 20;
    public static final int MAX_SIZE = 200;

    public WorkflowRunQuery {
        tenantId = JobInputValidator.trimToNull(tenantId);
        workflowKey = JobInputValidator.trimToNull(workflowKey);
        bizKey = JobInputValidator.trimToNull(bizKey);
        page = Math.max(1, page);
        size = size <= 0 ? DEFAULT_SIZE : Math.min(size, MAX_SIZE);
    }

    /**
     * 计算 SQL 分页偏移量。
     */
    public long offset() {
        return (long) (page - 1) * size;
    }

    /**
     * 构造按租户分页查询的缺省条件。
     */
    public static WorkflowRunQuery ofTenant(String tenantId, int page, int size) {
        return new WorkflowRunQuery(tenantId, null, null, null, page, size);
    }

    /**
     * 构造按租户与工作流键分页查询条件。
     */
    public static WorkflowRunQuery ofWorkflow(String tenantId, String workflowKey, int page, int size) {
        return new WorkflowRunQuery(tenantId, workflowKey, null, null, page, size);
    }
}
