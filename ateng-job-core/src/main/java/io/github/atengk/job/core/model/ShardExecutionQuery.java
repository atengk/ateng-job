package io.github.atengk.job.core.model;

/**
 * 动态切片父汇总执行（{@code SHARD_PARENT}）的子分片分页筛选查询条件。
 *
 * @param parentExecutionId 父汇总执行实例 ID（非空）
 * @param status            可选分片执行状态筛选（为空表示不过滤状态）
 * @param page              1-based 页码，缺省 1
 * @param size              每页条数，缺省 20，上限 200
 * @author Ateng
 * @since 2026-12-30
 */
public record ShardExecutionQuery(
        String parentExecutionId,
        JobExecutionStatus status,
        int page,
        int size
) {

    public static final int DEFAULT_SIZE = 20;
    public static final int MAX_SIZE = 200;

    public ShardExecutionQuery {
        parentExecutionId = JobInputValidator.requireNonBlankWithinLength(
                parentExecutionId, "parentExecutionId", JobInputValidator.MAX_ID_LENGTH);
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
     * 构造仅按父汇总 ID 分页的默认查询条件。
     */
    public static ShardExecutionQuery of(String parentExecutionId, int page, int size) {
        return new ShardExecutionQuery(parentExecutionId, null, page, size);
    }

    /**
     * 构造按父汇总 ID 与可选状态分页的查询条件。
     */
    public static ShardExecutionQuery of(String parentExecutionId,
                                         JobExecutionStatus status,
                                         int page,
                                         int size) {
        return new ShardExecutionQuery(parentExecutionId, status, page, size);
    }
}
