package io.github.atengk.job.core.model;

import java.util.Objects;

/**
 * {@link WorkflowRevision} 变更历史分页查询条件。
 *
 * @param tenantId    租户隔离域标识
 * @param workflowId  目标工作流主键 ID
 * @param workflowKey 目标工作流键
 * @param action      可选动作类型过滤（为空表示不过滤）
 * @param page        1-based 页码，缺省 1
 * @param size        每页条数，缺省 20，上限 100
 * @author Ateng
 * @since 2026-12-30
 */
public record WorkflowRevisionQuery(
        String tenantId,
        String workflowId,
        String workflowKey,
        WorkflowRevisionAction action,
        int page,
        int size
) {

    public static final int DEFAULT_SIZE = 20;
    public static final int MAX_SIZE = 100;

    public WorkflowRevisionQuery {
        Objects.requireNonNull(tenantId, "tenantId 不能为空");
        Objects.requireNonNull(workflowId, "workflowId 不能为空");
        Objects.requireNonNull(workflowKey, "workflowKey 不能为空");
        page = Math.max(1, page);
        size = size <= 0 ? DEFAULT_SIZE : Math.min(size, MAX_SIZE);
    }

    /**
     * 计算 SQL 分页偏移量。
     */
    public long offset() {
        return (long) (page - 1) * size;
    }
}
