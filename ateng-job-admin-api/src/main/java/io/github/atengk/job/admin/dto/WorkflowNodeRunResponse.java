package io.github.atengk.job.admin.dto;

import io.github.atengk.job.core.model.WorkflowNodeRun;
import io.github.atengk.job.core.model.WorkflowNodeRunStatus;
import io.github.atengk.job.core.model.WorkflowNodeType;

/**
 * {@code WorkflowNodeRun} 单节点运行态输出视图（嵌套于 {@link WorkflowRunDetailResponse}），
 * 附带解析出的实际归属 {@code workerGroup} 方便控制台跨组拓扑展示与下钻。
 *
 * @author Ateng
 * @since 2026-12-30
 */
public record WorkflowNodeRunResponse(
        String id,
        String runId,
        String tenantId,
        String nodeId,
        WorkflowNodeType nodeType,
        WorkflowNodeRunStatus status,
        String definitionKey,
        String workerGroup,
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

    public static WorkflowNodeRunResponse from(WorkflowNodeRun node, String workerGroup) {
        return new WorkflowNodeRunResponse(
                node.id(),
                node.runId(),
                node.tenantId(),
                node.nodeId(),
                node.nodeType(),
                node.status(),
                node.definitionKey(),
                workerGroup,
                node.executionId(),
                node.reusedFromExecutionId(),
                node.resumeAt(),
                node.outputJson(),
                node.errorCode(),
                node.errorMessage(),
                node.startedAt(),
                node.finishedAt(),
                node.version(),
                node.createdAt(),
                node.updatedAt()
        );
    }
}
