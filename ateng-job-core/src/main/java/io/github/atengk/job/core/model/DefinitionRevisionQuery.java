package io.github.atengk.job.core.model;

/**
 * {@link DefinitionRevision} 分页查询条件（按 {@code revision_no DESC} 倒序返回）。
 *
 * @param tenantId      租户隔离域标识（必填）
 * @param definitionId  所属定义 ID（精确限定当前定义实例，避免同名删后重建混入历史记录）
 * @param definitionKey 定义键（与 {@code tenantId} 联合辅助校验）
 * @param action        可选变更动作过滤
 * @param page          1-based 页码（{@code <= 0} 时归为 1）
 * @param size          每页条数（{@code <= 0} 时默认 20，上限 200）
 * @author Ateng
 * @since 2026-12-29
 */
public record DefinitionRevisionQuery(
        String tenantId,
        String definitionId,
        String definitionKey,
        DefinitionRevisionAction action,
        int page,
        int size
) {

    public static final int DEFAULT_PAGE_SIZE = 20;
    public static final int MAX_PAGE_SIZE = 200;

    public DefinitionRevisionQuery {
        tenantId = JobInputValidator.defaultOrWithinLength(
                tenantId, TenantScope.DEFAULT_ID, "tenantId", JobInputValidator.MAX_TENANT_ID_LENGTH);
        definitionId = JobInputValidator.requireNonBlankWithinLength(
                definitionId, "definitionId", JobInputValidator.MAX_ID_LENGTH);
        definitionKey = JobInputValidator.requireNonBlankWithinLength(
                definitionKey, "definitionKey", JobInputValidator.MAX_DEFINITION_KEY_LENGTH);
        if (page <= 0) {
            page = 1;
        }
        if (size <= 0) {
            size = DEFAULT_PAGE_SIZE;
        } else if (size > MAX_PAGE_SIZE) {
            size = MAX_PAGE_SIZE;
        }
    }

    /**
     * 计算 SQL 分页偏移量。
     *
     * @return 0-based 行偏移量
     */
    public long offset() {
        return (long) (page - 1) * size;
    }
}
