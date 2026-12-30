package io.github.atengk.job.admin.dto;

import io.github.atengk.job.core.model.WorkflowDag;

import java.util.List;

/**
 * 单次 {@code WorkflowRun} 全景详情响应体（{@code GET /workflow-runs/{runId}}），
 * 聚合运行主快照、固化 DAG 拓扑与全量节点状态明细。
 *
 * @param run   工作流运行实例主快照
 * @param dag   创建瞬间固化的强类型 {@link WorkflowDag} 快照
 * @param nodes 全量节点运行态明细列表
 * @author Ateng
 * @since 2026-12-30
 */
public record WorkflowRunDetailResponse(
        WorkflowRunResponse run,
        WorkflowDag dag,
        List<WorkflowNodeRunResponse> nodes
) {

    public WorkflowRunDetailResponse {
        nodes = nodes == null ? List.of() : List.copyOf(nodes);
    }
}
