package io.github.atengk.job.core.store;

import io.github.atengk.job.core.model.PageResult;
import io.github.atengk.job.core.model.WorkflowDefinition;
import io.github.atengk.job.core.model.WorkflowRevision;
import io.github.atengk.job.core.model.WorkflowRevisionDraft;
import io.github.atengk.job.core.model.WorkflowRevisionQuery;

import java.util.List;
import java.util.Optional;

/**
 * {@link WorkflowRevision} Append-Only 变更历史存储接口，对应物理表 {@code ateng_job_workflow_revision}。
 *
 * @author Ateng
 * @since 2026-12-30
 */
public interface WorkflowRevisionStore {

    /**
     * 标识当前实现是否为空占位（{@link #noop()}）。
     */
    default boolean isNoop() {
        return false;
    }

    /**
     * 为指定 {@link WorkflowDefinition} 追加下一条 1-based 单调递增不可变修订记录。
     */
    WorkflowRevision appendNext(WorkflowDefinition workflow, WorkflowRevisionDraft draft);

    /**
     * 分页倒序（{@code revision_no DESC}）查询指定工作流的变更历史，支持按动作筛选。
     */
    PageResult<WorkflowRevision> query(WorkflowRevisionQuery query);

    /**
     * 按修订主键 ID 查询单条记录。
     */
    Optional<WorkflowRevision> findById(String id);

    /**
     * 按工作流 ID 与 1-based 版本号精确查询单条修订记录。
     */
    Optional<WorkflowRevision> findByRevisionNo(String workflowId, long revisionNo);

    /**
     * 查询指定工作流的最新修订记录。
     */
    Optional<WorkflowRevision> findLatest(String workflowId);

    /**
     * 按 {@code revision_no ASC} 升序查询指定工作流的全部历史修订。
     */
    List<WorkflowRevision> findAllByWorkflowId(String workflowId);

    /**
     * 返回空操作占位实现。
     */
    static WorkflowRevisionStore noop() {
        return NoopWorkflowRevisionStore.INSTANCE;
    }

    final class NoopWorkflowRevisionStore implements WorkflowRevisionStore {
        static final NoopWorkflowRevisionStore INSTANCE = new NoopWorkflowRevisionStore();

        private NoopWorkflowRevisionStore() {
        }

        @Override
        public boolean isNoop() {
            return true;
        }

        @Override
        public WorkflowRevision appendNext(WorkflowDefinition workflow, WorkflowRevisionDraft draft) {
            return draft.materialize(workflow.tenantId(), workflow.id(), workflow.workflowKey(), 1L);
        }

        @Override
        public PageResult<WorkflowRevision> query(WorkflowRevisionQuery query) {
            return PageResult.empty(query.page(), query.size());
        }

        @Override
        public Optional<WorkflowRevision> findById(String id) {
            return Optional.empty();
        }

        @Override
        public Optional<WorkflowRevision> findByRevisionNo(String workflowId, long revisionNo) {
            return Optional.empty();
        }

        @Override
        public Optional<WorkflowRevision> findLatest(String workflowId) {
            return Optional.empty();
        }

        @Override
        public List<WorkflowRevision> findAllByWorkflowId(String workflowId) {
            return List.of();
        }
    }
}
