package io.github.atengk.job.core.store;

import io.github.atengk.job.core.model.BizKeyConflictPolicy;
import io.github.atengk.job.core.model.PageResult;
import io.github.atengk.job.core.model.WorkflowAdvanceResult;
import io.github.atengk.job.core.model.WorkflowCancelOutcome;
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
     * 原子取消指定 {@link WorkflowRun} 并级联取消在途挂起节点与关联活跃子 {@code JobExecution}。
     */
    default WorkflowCancelOutcome cancelRun(String runId, long nowMs) {
        return cancelRun(runId, nowMs, List.of());
    }

    /**
     * 原子取消指定 {@link WorkflowRun} 并级联取消在途挂起节点与关联活跃子 {@code JobExecution}，
     * 若取消立即释放槽位则使用 {@code evaluators} 接力推进排队后继。
     */
    default WorkflowCancelOutcome cancelRun(String runId,
                                            long nowMs,
                                            Collection<WorkflowConditionEvaluator> evaluators) {
        return WorkflowCancelOutcome.notFound();
    }

    /**
     * 按租户域、工作流键与活跃 {@code bizKey} 原子取消 {@link WorkflowRun}。
     */
    default WorkflowCancelOutcome cancelRunByBizKey(String tenantId, String workflowKey, String bizKey, long nowMs) {
        return cancelRunByBizKey(tenantId, workflowKey, bizKey, nowMs, List.of());
    }

    /**
     * 按租户域、工作流键与活跃 {@code bizKey} 原子取消 {@link WorkflowRun}，
     * 若取消立即释放槽位则使用 {@code evaluators} 接力推进排队后继。
     */
    default WorkflowCancelOutcome cancelRunByBizKey(String tenantId,
                                                    String workflowKey,
                                                    String bizKey,
                                                    long nowMs,
                                                    Collection<WorkflowConditionEvaluator> evaluators) {
        return WorkflowCancelOutcome.notFound();
    }

    /**
     * 原子创建不可变「断点续跑」派生 {@link WorkflowRun}：
     * 严格要求来源 Run 处于终态 {@code FAILED} 或 {@code CANCELLED}，若新 Run 指定了活跃冲突 {@code bizKey}
     * 直接抛出 {@code BIZ_KEY_CONFLICT}（绝不静默复用或覆盖），且绝不修改来源历史 Run 及其节点快照。
     *
     * @param sourceRunId    来源终态 {@link WorkflowRun} ID
     * @param newRunId       新派生 Run ID
     * @param fromNodeIds    可选显式起始重跑节点列表（为空则从原非成功节点续跑）
     * @param inputJson      本次续跑生效入参 JSON（{@code inputOverridden = false} 时忽略并沿用来源 Run 入参）
     * @param inputOverridden 是否显式覆写全局入参
     * @param scheduledAt    计划触发 UTC 毫秒时间戳
     * @param bizKey         可选新运行业务幂等键
     * @param triggeredBy    可选操作人标识
     * @param nowMs          当前校准 UTC 毫秒时间戳
     * @return 新建的不可变 {@link WorkflowRun} 快照
     */
    default WorkflowRun resumeRun(String sourceRunId,
                                  String newRunId,
                                  List<String> fromNodeIds,
                                  String inputJson,
                                  boolean inputOverridden,
                                  long scheduledAt,
                                  String bizKey,
                                  String triggeredBy,
                                  long nowMs) {
        throw new UnsupportedOperationException("当前 WorkflowRunStore 未实现 resumeRun");
    }

    /**
     * 按 {@code ateng_job_workflow_run} 实际 {@code RUNNING} 行数自愈校准漂移的
     * {@code ateng_job_workflow.running_count}。
     *
     * @return 实际校准修正的工作流定义数量
     */
    default int reconcileRunningCounts() {
        return 0;
    }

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
