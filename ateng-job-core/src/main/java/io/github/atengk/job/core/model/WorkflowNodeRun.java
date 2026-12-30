package io.github.atengk.job.core.model;

import java.util.Objects;

/**
 * {@link WorkflowRun} 内单个 DAG 节点的运行态快照，对应物理表 {@code ateng_job_workflow_node_run}。
 *
 * @param id                    UUIDv7 主键
 * @param runId                 所属 {@link WorkflowRun} ID
 * @param tenantId              租户隔离域标识
 * @param nodeId                DAG 节点逻辑 ID
 * @param nodeType              节点类型（{@code TASK} / {@code CONDITION} / {@code DELAY}）
 * @param status                节点当前状态
 * @param definitionKey         {@code TASK} 节点引用的同租户 {@code JobDefinition} 键，其余节点为空
 * @param executionId           {@code TASK} 节点当前派发的 {@code JobExecution} ID，未派发或非任务节点为空
 * @param reusedFromExecutionId 断点续跑复用历史成功节点时记录的原 {@code JobExecution} ID，可为空
 * @param resumeAt              {@code DELAY} 节点数据库唤醒目标 UTC 毫秒时间戳，非定时节点为空
 * @param outputJson            节点结构化 JSON 输出（{@code TASK} 继承自 {@code JobExecution.output_json}，{@code CONDITION} 记录路由结果）
 * @param errorCode             节点失败错误码，可为空
 * @param errorMessage          节点失败简短原因，可为空
 * @param startedAt             开始执行/挂起 UTC 毫秒时间戳，可为空
 * @param finishedAt            进入终态 UTC 毫秒时间戳，可为空
 * @param version               乐观锁版本号
 * @param createdAt             创建 UTC 毫秒时间戳
 * @param updatedAt             最后更新 UTC 毫秒时间戳
 * @author Ateng
 * @since 2026-12-30
 */
public record WorkflowNodeRun(
        String id,
        String runId,
        String tenantId,
        String nodeId,
        WorkflowNodeType nodeType,
        WorkflowNodeRunStatus status,
        String definitionKey,
        String executionId,
        String reusedFromExecutionId,
        Long resumeAt,
        String outputJson,
        String errorCode,
        String errorMessage,
        Long startedAt,
        Long finishedAt,
        long version,
        long createdAt,
        long updatedAt
) {

    public WorkflowNodeRun {
        Objects.requireNonNull(id, "id 不能为空");
        Objects.requireNonNull(runId, "runId 不能为空");
        Objects.requireNonNull(tenantId, "tenantId 不能为空");
        Objects.requireNonNull(nodeId, "nodeId 不能为空");
        Objects.requireNonNull(nodeType, "nodeType 不能为空");
        status = status != null ? status : WorkflowNodeRunStatus.PENDING;
    }
}
