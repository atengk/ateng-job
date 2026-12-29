package io.github.atengk.job.core.store;

import io.github.atengk.job.core.model.DefinitionRevision;
import io.github.atengk.job.core.model.DefinitionRevisionDraft;
import io.github.atengk.job.core.model.DefinitionRevisionQuery;
import io.github.atengk.job.core.model.JobDefinition;
import io.github.atengk.job.core.model.PageResult;

import java.util.List;
import java.util.Optional;

/**
 * {@link DefinitionRevision}（{@code JobDefinition} Append-Only 变更审计历史）持久化存储接口。
 *
 * <p>生产 JDBC 路径下，写路径由 {@link JobDefinitionStore} 的 {@code *WithRevision} 方法在更新定义表的同一事务内
 * 原子追加修订；本接口承担分页查询、单版本检索、最新修订查询以及纯内存接缝测试的回落追加。</p>
 *
 * @author Ateng
 * @since 2026-12-29
 */
public interface DefinitionRevisionStore {

    /**
     * 按 {@code definitionId} 顺序分配下一个 1-based {@code revision_no} 并追加不可变修订记录
     * （供非原子 JDBC 内存测试替身使用；JDBC 写路径由 {@link JobDefinitionStore} 同事务直写）。
     *
     * @param definition 变更后的定义快照
     * @param draft      修订草稿
     * @return 已落库的完整修订记录
     */
    DefinitionRevision appendNext(JobDefinition definition, DefinitionRevisionDraft draft);

    /**
     * 按条件分页查询指定定义的修订历史（按 {@code revision_no DESC} 倒序排列）。
     *
     * @param query 查询与分页参数
     * @return 分页修订列表
     */
    PageResult<DefinitionRevision> query(DefinitionRevisionQuery query);

    /**
     * 按主键 ID 精确查询单条修订记录。
     *
     * @param id 修订 UUIDv7 主键
     * @return 命中时返回修订记录
     */
    default Optional<DefinitionRevision> findById(String id) {
        return Optional.empty();
    }

    /**
     * 按定义 ID 与精确版本号查询单条修订记录。
     *
     * @param definitionId 定义 ID
     * @param revisionNo   1-based 版本号
     * @return 命中时返回修订记录
     */
    Optional<DefinitionRevision> findByRevisionNo(String definitionId, long revisionNo);

    /**
     * 查询指定定义的最新一条修订记录（最大 {@code revision_no}）。
     *
     * @param definitionId 定义 ID
     * @return 命中时返回最新修订记录
     */
    Optional<DefinitionRevision> findLatest(String definitionId);

    /**
     * 查询指定定义的全部修订记录（按 {@code revision_no ASC} 升序排列）。
     *
     * @param definitionId 定义 ID
     * @return 修订记录列表
     */
    List<DefinitionRevision> findAllByDefinitionId(String definitionId);

    /**
     * 判断当前实现是否为无操作空存储。
     *
     * @return 为 {@link #noop()} 时返回 {@code true}
     */
    default boolean isNoop() {
        return false;
    }

    /**
     * 返回无副作用的空存储实现（供纯远程 Worker 模式或未启用审计的精简测试替身使用）。
     *
     * @return 空实现单例
     */
    static DefinitionRevisionStore noop() {
        return NoopDefinitionRevisionStore.INSTANCE;
    }

    enum NoopDefinitionRevisionStore implements DefinitionRevisionStore {
        INSTANCE;

        @Override
        public DefinitionRevision appendNext(JobDefinition definition, DefinitionRevisionDraft draft) {
            return draft.materialize(definition.tenantId(), definition.id(), definition.definitionKey(), 1L);
        }

        @Override
        public PageResult<DefinitionRevision> query(DefinitionRevisionQuery query) {
            return PageResult.empty(query.page(), query.size());
        }

        @Override
        public Optional<DefinitionRevision> findByRevisionNo(String definitionId, long revisionNo) {
            return Optional.empty();
        }

        @Override
        public Optional<DefinitionRevision> findLatest(String definitionId) {
            return Optional.empty();
        }

        @Override
        public List<DefinitionRevision> findAllByDefinitionId(String definitionId) {
            return List.of();
        }

        @Override
        public boolean isNoop() {
            return true;
        }
    }
}
