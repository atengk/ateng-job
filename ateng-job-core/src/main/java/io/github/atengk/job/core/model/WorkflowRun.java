package io.github.atengk.job.core.model;

import java.util.Objects;

/**
 * {@link WorkflowDefinition} 单次触发或断点续跑产生的不可变运行实例，对应物理表 {@code ateng_job_workflow_run}。
 *
 * <p>创建瞬间即固化 {@code dagSnapshotJson}，保障后续修改 {@link WorkflowDefinition} 拓扑或删除分支时，
 * 在途 {@code WorkflowRun} 严格按启动时快照完成剩余流程。</p>
 *
 * @param id               UUIDv7 主键
 * @param tenantId         租户隔离域标识
 * @param workflowId       所属 {@link WorkflowDefinition} 主键 ID
 * @param workflowKey      所属 {@link WorkflowDefinition} 业务键
 * @param triggerSource    触发来源（{@code SCHEDULED}/{@code MANUAL}/{@code ONE_SHOT}/{@code RERUN}）
 * @param triggeredBy      触发操作人，可为空
 * @param status           当前 6 态生命周期状态
 * @param failurePolicy    节点失败收敛策略快照（{@code FAIL_FAST} / {@code WAIT_ACTIVE}）
 * @param scheduledAt      计划触发 UTC 毫秒时间戳
 * @param startedAt        实际启动 UTC 毫秒时间戳，排队态为空
 * @param finishedAt       进入终态 UTC 毫秒时间戳，未结束为空
 * @param cancelRequested  协作式取消请求标志
 * @param bizKey           可选活跃态业务幂等键
 * @param inputJson        本次运行全局入参 JSON，可为空
 * @param dagSnapshotJson  创建瞬间固化的规范化 {@link WorkflowDag} JSON 快照
 * @param resumedFromRunId 若由「断点续跑」派生，记录来源历史 Run ID；否则为空
 * @param resultSummary    汇总摘要，可为空
 * @param errorCode        失败错误码，可为空
 * @param errorMessage     失败简短原因，可为空
 * @param version          乐观锁版本号
 * @param createdAt        创建 UTC 毫秒时间戳
 * @param updatedAt        最后更新 UTC 毫秒时间戳
 * @author Ateng
 * @since 2026-12-30
 */
public record WorkflowRun(
        String id,
        String tenantId,
        String workflowId,
        String workflowKey,
        TriggerSource triggerSource,
        String triggeredBy,
        WorkflowRunStatus status,
        WorkflowFailurePolicy failurePolicy,
        long scheduledAt,
        Long startedAt,
        Long finishedAt,
        boolean cancelRequested,
        String bizKey,
        String inputJson,
        String dagSnapshotJson,
        String resumedFromRunId,
        String resultSummary,
        String errorCode,
        String errorMessage,
        long version,
        long createdAt,
        long updatedAt
) {

    public WorkflowRun {
        Objects.requireNonNull(id, "id 不能为空");
        Objects.requireNonNull(tenantId, "tenantId 不能为空");
        Objects.requireNonNull(workflowId, "workflowId 不能为空");
        Objects.requireNonNull(workflowKey, "workflowKey 不能为空");
        triggerSource = triggerSource != null ? triggerSource : TriggerSource.MANUAL;
        status = status != null ? status : WorkflowRunStatus.PENDING;
        failurePolicy = failurePolicy != null ? failurePolicy : WorkflowDefaults.DEFAULT_FAILURE_POLICY;
        Objects.requireNonNull(dagSnapshotJson, "dagSnapshotJson 不能为空");
    }
}
