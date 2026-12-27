package io.github.atengk.job.core.model;

import java.util.Set;

/**
 * {@code JobDefinition} 多维分页检索条件。
 *
 * @param tenantId            目标租户隔离域标识（为空时不限，由上层控制面确保已鉴权）
 * @param allowedWorkerGroups 可选主体数据域白名单（空集合表示不限，非空时强制叠加 {@code worker_group IN (...)}）
 * @param workerGroup         可选工作组精确筛选条件
 * @param keyword             可选关键词（忽略大小写模糊匹配 {@code definition_key}/{@code display_name}/{@code handler_name}）
 * @param triggerType         可选触发类型筛选条件
 * @param enabled             可选启停状态筛选条件
 * @param page                1-based 页码，缺省 1
 * @param size                每页条数，缺省 20，上限 200
 * @author Ateng
 * @since 2026-12-27
 */
public record DefinitionQuery(
        String tenantId,
        Set<String> allowedWorkerGroups,
        String workerGroup,
        String keyword,
        TriggerType triggerType,
        Boolean enabled,
        int page,
        int size
) {

    public static final int DEFAULT_SIZE = 20;
    public static final int MAX_SIZE = 200;

    public DefinitionQuery {
        allowedWorkerGroups = allowedWorkerGroups == null ? Set.of() : Set.copyOf(allowedWorkerGroups);
        page = Math.max(1, page);
        size = size <= 0 ? DEFAULT_SIZE : Math.min(size, MAX_SIZE);
    }

    public long offset() {
        return (long) (page - 1) * size;
    }
}
