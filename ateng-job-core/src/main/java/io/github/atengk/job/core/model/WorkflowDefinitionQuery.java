package io.github.atengk.job.core.model;

/**
 * {@link WorkflowDefinition} 分页筛选查询条件。
 *
 * @param tenantId    租户隔离域标识（为空时不限定租户）
 * @param keyword     模糊匹配 {@code workflowKey} / {@code displayName} 关键词，可为空
 * @param triggerType 可选触发类型过滤（{@code CRON} / {@code MANUAL}）
 * @param enabled     可选启停状态过滤
 * @param page        1-based 页码，缺省 1
 * @param size        每页条数，缺省 20，上限 200
 * @author Ateng
 * @since 2026-12-30
 */
public record WorkflowDefinitionQuery(
        String tenantId,
        String keyword,
        TriggerType triggerType,
        Boolean enabled,
        int page,
        int size
) {

    public static final int DEFAULT_SIZE = 20;
    public static final int MAX_SIZE = 200;

    public WorkflowDefinitionQuery {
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
     * 按租户构造默认分页查询条件。
     */
    public static WorkflowDefinitionQuery ofTenant(String tenantId, int page, int size) {
        return new WorkflowDefinitionQuery(tenantId, null, null, null, page, size);
    }
}
