package io.github.atengk.job.core.client;

import io.github.atengk.job.core.model.CancelResult;
import io.github.atengk.job.core.model.CreateWorkflowDefinitionRequest;
import io.github.atengk.job.core.model.PageResult;
import io.github.atengk.job.core.model.ResumeWorkflowRequest;
import io.github.atengk.job.core.model.RollbackWorkflowDefinitionRequest;
import io.github.atengk.job.core.model.RollbackWorkflowResult;
import io.github.atengk.job.core.model.TenantScope;
import io.github.atengk.job.core.model.TriggerWorkflowRequest;
import io.github.atengk.job.core.model.UpdateWorkflowDefinitionRequest;
import io.github.atengk.job.core.model.WorkflowDag;
import io.github.atengk.job.core.model.WorkflowDefinition;
import io.github.atengk.job.core.model.WorkflowDefinitionQuery;
import io.github.atengk.job.core.model.WorkflowNodeRun;
import io.github.atengk.job.core.model.WorkflowRevision;
import io.github.atengk.job.core.model.WorkflowRevisionAction;
import io.github.atengk.job.core.model.WorkflowRun;
import io.github.atengk.job.core.model.WorkflowRunDetail;
import io.github.atengk.job.core.model.WorkflowRunQuery;

import java.util.List;
import java.util.Optional;

/**
 * 与 {@link JobClient} 平级的一等工作流编程式客户端门面。
 *
 * <p>集中暴露 {@link WorkflowDefinition} 的动态创建、乐观锁更新、幂等保存、启停切换、无活跃运行删除、
 * DAG 静态防环预校验以及 {@link WorkflowRevision} Append-Only 审计查询与追加式回滚能力；
 * 嵌入式同库模式由内核 {@code DefaultWorkflowClient} 提供，跨库远程模式由 {@code HttpWorkflowClient} 对称实现。</p>
 *
 * @author Ateng
 * @since 2026-12-30
 */
public interface WorkflowClient {

    // ===== 1. WorkflowDefinition 动态管控与 DAG 预校验 =====

    /**
     * 校验拓扑与同租户 {@code JobDefinition} 引用后新建受管 {@link WorkflowDefinition}，
     * 同事务写入 {@code CREATE} 修订；重复键抛出 {@code WORKFLOW_ALREADY_EXISTS}。
     */
    WorkflowDefinition createWorkflow(CreateWorkflowDefinitionRequest request);

    /**
     * 基于乐观锁版本更新既有 {@link WorkflowDefinition}，同事务追加含字段与拓扑 Diff 的 {@code UPDATE} 修订。
     */
    WorkflowDefinition updateWorkflow(UpdateWorkflowDefinitionRequest request);

    /**
     * 幂等创建或覆盖更新受管 {@link WorkflowDefinition}。
     */
    WorkflowDefinition saveOrUpdateWorkflow(CreateWorkflowDefinitionRequest request);

    /**
     * 启用默认租户下指定工作流，重算 {@code next_fire_at} 并追加 {@code ENABLE} 修订。
     */
    default WorkflowDefinition enableWorkflow(String workflowKey) {
        return enableWorkflow(TenantScope.DEFAULT_ID, workflowKey, null, null);
    }

    /**
     * 启用指定租户下的工作流，重算 {@code next_fire_at} 并追加 {@code ENABLE} 修订。
     */
    default WorkflowDefinition enableWorkflow(String tenantId, String workflowKey) {
        return enableWorkflow(tenantId, workflowKey, null, null);
    }

    /**
     * 启用指定租户下的工作流并记录操作人归因。
     */
    default WorkflowDefinition enableWorkflow(String tenantId, String workflowKey, String updatedBy) {
        return enableWorkflow(tenantId, workflowKey, updatedBy, null);
    }

    /**
     * 启用指定租户下的工作流、按绑定 {@code ExclusionCalendar} 重算 {@code next_fire_at}，
     * 并同事务追加 {@code ENABLE} 修订（已启用时幂等短路返回）。
     */
    WorkflowDefinition enableWorkflow(String tenantId, String workflowKey, String updatedBy, String reason);

    /**
     * 停用默认租户下指定工作流并清空 {@code next_fire_at}。
     */
    default WorkflowDefinition disableWorkflow(String workflowKey) {
        return disableWorkflow(TenantScope.DEFAULT_ID, workflowKey, null, null);
    }

    /**
     * 停用指定租户下的工作流并清空 {@code next_fire_at}。
     */
    default WorkflowDefinition disableWorkflow(String tenantId, String workflowKey) {
        return disableWorkflow(tenantId, workflowKey, null, null);
    }

    /**
     * 停用指定租户下的工作流并记录操作人归因。
     */
    default WorkflowDefinition disableWorkflow(String tenantId, String workflowKey, String updatedBy) {
        return disableWorkflow(tenantId, workflowKey, updatedBy, null);
    }

    /**
     * 停用指定租户下的工作流、清空 {@code next_fire_at}，并同事务追加 {@code DISABLE} 修订（已停用时幂等短路返回）。
     */
    WorkflowDefinition disableWorkflow(String tenantId, String workflowKey, String updatedBy, String reason);

    /**
     * 原子删除默认租户下无活跃运行实例的 {@link WorkflowDefinition}。
     */
    default void deleteWorkflow(String workflowKey) {
        deleteWorkflow(TenantScope.DEFAULT_ID, workflowKey);
    }

    /**
     * 原子删除指定租户下无活跃（{@code PENDING}/{@code RUNNING}）运行实例的 {@link WorkflowDefinition}；
     * 不存在抛 404，存在活跃运行实例抛 {@code ACTIVE_WORKFLOW_RUNS_EXIST}。
     */
    void deleteWorkflow(String tenantId, String workflowKey);

    /**
     * 查询默认租户下指定工作流定义。
     */
    default Optional<WorkflowDefinition> findWorkflow(String workflowKey) {
        return findWorkflow(TenantScope.DEFAULT_ID, workflowKey);
    }

    /**
     * 按租户域与工作流键查询单条持久化 {@link WorkflowDefinition}。
     */
    Optional<WorkflowDefinition> findWorkflow(String tenantId, String workflowKey);

    /**
     * 按主键 ID 查询单条持久化 {@link WorkflowDefinition}。
     */
    Optional<WorkflowDefinition> findWorkflowById(String workflowId);

    /**
     * 查询默认租户下全部 {@link WorkflowDefinition}。
     */
    default List<WorkflowDefinition> listWorkflows() {
        return listWorkflows(TenantScope.DEFAULT_ID);
    }

    /**
     * 按租户域查询全部 {@link WorkflowDefinition}（按 {@code workflow_key ASC} 排序）。
     */
    List<WorkflowDefinition> listWorkflows(String tenantId);

    /**
     * 查询全库全部 {@link WorkflowDefinition}。
     */
    List<WorkflowDefinition> listAllWorkflows();

    /**
     * 多条件分页查询 {@link WorkflowDefinition}。
     */
    PageResult<WorkflowDefinition> queryWorkflows(WorkflowDefinitionQuery query);

    /**
     * 对默认租户下的 {@code dagJson} 执行完整静态结构、Kahn 防环、条件引擎与同租户 {@code JobDefinition} 引用预校验。
     */
    default WorkflowDag validateDag(String dagJson) {
        return validateDag(TenantScope.DEFAULT_ID, dagJson);
    }

    /**
     * 对指定租户下的 {@code dagJson} 执行完整静态结构、Kahn 防环、条件引擎与同租户 {@code JobDefinition} 引用预校验，
     * 通过后返回规范化强类型 {@link WorkflowDag}。
     */
    WorkflowDag validateDag(String tenantId, String dagJson);

    // ===== 2. WorkflowRevision Append-Only 审计查询与追加式回滚 =====

    /**
     * 分页倒序查询默认租户下工作流变更修订历史。
     */
    default PageResult<WorkflowRevision> queryWorkflowRevisions(String workflowKey, int page, int size) {
        return queryWorkflowRevisions(TenantScope.DEFAULT_ID, workflowKey, null, page, size);
    }

    /**
     * 分页倒序查询指定工作流的变更修订历史（可选按动作筛选）。
     */
    PageResult<WorkflowRevision> queryWorkflowRevisions(String tenantId,
                                                        String workflowKey,
                                                        WorkflowRevisionAction action,
                                                        int page,
                                                        int size);

    /**
     * 精确查询默认租户下指定版本号的单条修订记录。
     */
    default Optional<WorkflowRevision> findWorkflowRevision(String workflowKey, long revisionNo) {
        return findWorkflowRevision(TenantScope.DEFAULT_ID, workflowKey, revisionNo);
    }

    /**
     * 精确查询指定工作流与 1-based 版本号的单条修订记录。
     */
    Optional<WorkflowRevision> findWorkflowRevision(String tenantId, String workflowKey, long revisionNo);

    /**
     * 按 {@code revisionNo ASC} 升序查询默认租户下工作流全部历史修订。
     */
    default List<WorkflowRevision> listWorkflowRevisions(String workflowKey) {
        return listWorkflowRevisions(TenantScope.DEFAULT_ID, workflowKey);
    }

    /**
     * 按 {@code revisionNo ASC} 升序查询指定工作流全部历史修订。
     */
    List<WorkflowRevision> listWorkflowRevisions(String tenantId, String workflowKey);

    /**
     * 基于最新乐观锁将工作流配置与 DAG 拓扑追加式回滚至历史版本 {@code targetRevisionNo}，
     * 联动重算下次触发时刻并追加 1 条标注 {@code rollbackFromRevision} 的 {@code ROLLBACK} 修订记录，历史修订零删改。
     */
    RollbackWorkflowResult rollbackWorkflow(RollbackWorkflowDefinitionRequest request);

    // ===== 3. WorkflowRun 触发与运行态追踪 =====

    /**
     * 立即触发默认租户下指定 {@link WorkflowDefinition}，固化 {@code dag_snapshot_json} 并返回 {@link WorkflowRun#id()}。
     */
    default String triggerWorkflow(String workflowKey) {
        return triggerWorkflow(TriggerWorkflowRequest.builder(workflowKey).build());
    }

    /**
     * 携带自定义全局入参立即触发默认租户下指定 {@link WorkflowDefinition}，返回 {@link WorkflowRun#id()}。
     */
    default String triggerWorkflow(String workflowKey, Object input) {
        return triggerWorkflow(TriggerWorkflowRequest.builder(workflowKey).input(input).build());
    }

    /**
     * 触发创建 {@link WorkflowRun}（支持延迟计划、全局入参覆写与活跃 {@code bizKey} 幂等去重），
     * 创建瞬间固化 {@code dag_snapshot_json} 并在事务提交后立即推进到期根节点。
     *
     * @param request 触发请求
     * @return 新建或幂等命中的 {@link WorkflowRun} ID
     */
    String triggerWorkflow(TriggerWorkflowRequest request);

    /**
     * 按主键 ID 查询单条 {@link WorkflowRun} 快照。
     */
    Optional<WorkflowRun> findWorkflowRun(String runId);

    /**
     * 按主键 ID 查询单条 {@link WorkflowRun} 及其全量 {@link WorkflowNodeRun} 节点运行详情。
     */
    Optional<WorkflowRunDetail> findWorkflowRunDetail(String runId);

    /**
     * 按 {@link WorkflowRun#id()} 查询该次运行的全部 {@link WorkflowNodeRun} 节点快照。
     */
    List<WorkflowNodeRun> listWorkflowNodeRuns(String runId);

    /**
     * 多条件倒序分页查询 {@link WorkflowRun} 历史列表。
     */
    PageResult<WorkflowRun> queryWorkflowRuns(WorkflowRunQuery query);

    /**
     * 人工中止指定 {@link WorkflowRun}：排队态立即取消并置 {@code CANCELLED}；运行态置位协作取消标记、
     * 立即取消挂起 {@code DELAY} 与未认领子执行并级联通知全部在途子 {@code JobExecution}（含广播/动态切片父实例），
     * 全部收敛后自动收口为 {@code CANCELLED} 并归还并发槽位。
     *
     * @param runId 目标运行实例 ID
     * @return 取消结果分类（不存在或已终态返回 {@link CancelResult#NOT_FOUND}）
     */
    default CancelResult cancelWorkflowRun(String runId) {
        throw new UnsupportedOperationException("当前 WorkflowClient 未实现 cancelWorkflowRun");
    }

    /**
     * 在默认租户域下按活跃态 {@code bizKey} 原子取消 {@link WorkflowRun}。
     */
    default CancelResult cancelWorkflowRunByBizKey(String workflowKey, String bizKey) {
        return cancelWorkflowRunByBizKey(TenantScope.DEFAULT_ID, workflowKey, bizKey);
    }

    /**
     * 在指定租户域下按工作流键与活跃态 {@code bizKey} 原子取消 {@link WorkflowRun}。
     */
    default CancelResult cancelWorkflowRunByBizKey(String tenantId, String workflowKey, String bizKey) {
        throw new UnsupportedOperationException("当前 WorkflowClient 未实现 cancelWorkflowRunByBizKey");
    }

    /**
     * 对终态为 {@code FAILED} 或 {@code CANCELLED} 的历史 {@link WorkflowRun} 执行不可变派生式「断点续跑（Resume）」：
     * 派生全新 {@link WorkflowRun}（记录 {@code resumedFromRunId}），自动复用已 {@code SUCCEEDED} 节点快照
     * 跳过重算，仅推进原失败/取消/未达节点（或显式指定起始节点及其全部下游子图），并支持本次续跑覆写全局入参。
     *
     * @param request 断点续跑请求
     * @return 新派生的不可变 {@link WorkflowRun} 快照
     */
    default WorkflowRun resumeWorkflowRun(ResumeWorkflowRequest request) {
        throw new UnsupportedOperationException("当前 WorkflowClient 未实现 resumeWorkflowRun");
    }

    /**
     * 对指定终态（{@code FAILED}/{@code CANCELLED}）{@link WorkflowRun} 执行默认失败点立即断点续跑。
     */
    default WorkflowRun resumeWorkflowRun(String runId) {
        return resumeWorkflowRun(ResumeWorkflowRequest.builder(runId).build());
    }
}
