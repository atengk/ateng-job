package io.github.atengk.job.core.store;

import io.github.atengk.job.core.model.JobDefinition;

import java.util.Optional;

/**
 * {@code JobDefinition} 持久化存储接口，严格守护首次建档后 DB-Wins 运行态真源契约。
 *
 * @author Ateng
 * @since 2026-12-27
 */
public interface JobDefinitionStore {

    /**
     * 仅在 {@code (tenantId, definitionKey)} 尚不存在时插入新定义；已存在时不得覆盖任何字段（DB-Wins）。
     *
     * @param definition 待首次建档的定义快照
     * @return 实际新插入返回 {@code true}；已存在跳过返回 {@code false}
     */
    boolean insertIfAbsent(JobDefinition definition);

    /**
     * 按租户域与定义键查询当前持久化定义。
     *
     * @param tenantId      租户隔离域标识
     * @param definitionKey 定义键
     * @return 命中时返回定义快照
     */
    Optional<JobDefinition> findByKey(String tenantId, String definitionKey);
}
