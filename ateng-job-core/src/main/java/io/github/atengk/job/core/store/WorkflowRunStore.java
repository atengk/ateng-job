package io.github.atengk.job.core.store;

import io.github.atengk.job.core.model.BizKeyConflictPolicy;
import io.github.atengk.job.core.model.PageResult;
import io.github.atengk.job.core.model.WorkflowAdvanceResult;
import io.github.atengk.job.core.model.WorkflowNodeRun;
import io.github.atengk.job.core.model.WorkflowRun;
import io.github.atengk.job.core.model.WorkflowRunCreateOutcome;
import io.github.atengk.job.core.model.WorkflowRunDetail;
import io.github.atengk.job.core.model.WorkflowRunQuery;
import io.github.atengk.job.core.spi.WorkflowConditionEvaluator;

import java.util.Collection;
import java.util.List;
import java.util.Optional;

/**
 * {@link WorkflowRun} 与 {@link WorkflowNodeRun} 数据库集中式状态机存储接口，
 * 对应物理表 {@code ateng_job_workflow_run} 与 {@code ateng_job_workflow_node_run}。
 *
 * @author Ateng
 * @since 2026-12-30
 */
public interface WorkflowRunStore {

    /**
     * 同事务创建 {@link WorkflowRun} 及其初始 {@link WorkflowNodeRun} 集合，并按 {@code conflictPolicy}
     * 处理活跃 {@code bizKey} 唯一键冲突（参与外层业务事务时须通过 Savepoint 保护外层事务不被中止）。
     */
    WorkflowRunCreateOutcome createRun(WorkflowRun run,
                                       List<WorkflowNodeRun> initialNodes,
                                       BizKeyConflictPolicy conflictPolicy,
                                       long nowMs);

    /**
     * 原子推进单个 {@link WorkflowRun} 状态机：
     * <ul>
     *   <li>若运行实例仍处于 {@code PENDING} 且已到期（{@code scheduled_at <= nowMs}），尝试原子获取所属
     *       {@code WorkflowDefinition} 并发槽位并升格为 {@code RUNNING}；</li>
     *   <li>同步已进入终态的关联 {@code JobExecution} 状态与 {@code output_json}、唤醒已到期 {@code WAITING_DELAY} 节点、
     *       循环求值就绪的 {@code CONDITION} 节点与 {@code SKIPPED} 传播、激活新的 {@code DELAY} 挂起节点并派发就绪
     *       {@code TASK} 节点的标准 {@code JobExecution}（含 {@code CLUSTER}/{@code HttpJob}/{@code BROADCAST}/{@code SHARDING}）；</li>
     *   <li>全部节点收敛后原子结算 {@link WorkflowRun} 终态、清空 {@code active_biz_key_hash}、归还定义槽位并尝试激活排队后继。</li>
     * </ul>
     */
    WorkflowAdvanceResult advanceRun(String runId,
                                     long nowMs,
                                     Collection<WorkflowConditionEvaluator> evaluators);

    /**
     * 扫描并推进全库所有可前进的活跃工作流运行实例（到期 {@code PENDING} 排队实例、到期 {@code WAITING_DELAY} 节点、
     * 以及关联 {@code JobExecution} 已终态的 {@code RUNNING} 节点）。
     */
    WorkflowAdvanceResult advanceActionableRuns(long nowMs,
                                                int batchSize,
                                                Collection<WorkflowConditionEvaluator> evaluators);

    /**
     * 按主键 ID 查询单条 {@link WorkflowRun}。
     */
    Optional<WorkflowRun> findById(String runId);

    /**
     * 查询单条 {@link WorkflowRun} 及其全部 {@link WorkflowNodeRun} 详情快照。
     */
    default Optional<WorkflowRunDetail> findDetailById(String runId) {
        return findById(runId).map(run -> new WorkflowRunDetail(run, findNodesByRunId(run.id())));
    }

    /**
     * 查询指定 {@link WorkflowRun} 的全部节点运行快照（按 {@code created_at ASC, node_id ASC} 排序）。
     */
    List<WorkflowNodeRun> findNodesByRunId(String runId);

    /**
     * 多条件倒序分页查询 {@link WorkflowRun}。
     */
    PageResult<WorkflowRun> query(WorkflowRunQuery query);

    /**
     * 返回空操作占位实现（供纯远程 Worker 或精简模式使用）。
     */
    static WorkflowRunStore noop() {
        return NoopWorkflowRunStore.INSTANCE;
    }

    final class NoopWorkflowRunStore implements WorkflowRunStore {
        static final NoopWorkflowRunStore INSTANCE = new NoopWorkflowRunStore();

        private NoopWorkflowRunStore() {
        }

        @Override
        public WorkflowRunCreateOutcome createRun(WorkflowRun run,
                                                  List<WorkflowNodeRun> initialNodes,
                                                  BizKeyConflictPolicy conflictPolicy,
                                                  long nowMs) {
            return new WorkflowRunCreateOutcome(run.id(), false, false, false);
        }

        @Override
        public WorkflowAdvanceResult advanceRun(String runId,
                                                long nowMs,
                                                Collection<WorkflowConditionEvaluator> evaluators) {
            return WorkflowAdvanceResult.idle();
        }

        @Override
        public WorkflowAdvanceResult advanceActionableRuns(long nowMs,
                                                           int batchSize,
                                                           Collection<WorkflowConditionEvaluator> evaluators) {
            return WorkflowAdvanceResult.idle();
        }

        @Override
        public Optional<WorkflowRun> findById(String runId) {
            return Optional.empty();
        }

        @Override
        public List<WorkflowNodeRun> findNodesByRunId(String runId) {
            return List.of();
        }

        @Override
        public PageResult<WorkflowRun> query(WorkflowRunQuery query) {
            return PageResult.empty(query.page(), query.size());
        }
    }
}
