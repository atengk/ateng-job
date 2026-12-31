package io.github.atengk.job.admin.dto;

import io.github.atengk.job.core.model.ExecutionKind;
import io.github.atengk.job.core.model.JobExecution;
import io.github.atengk.job.core.model.JobExecutionStatus;
import io.github.atengk.job.core.model.TriggerSource;

/**
 * {@code JobExecution} 控制面输出视图，附加 {@code active} 热表驻留标记。
 *
 * @author Ateng
 * @since 2026-12-27
 */
public record JobExecutionResponse(
        String id,
        String tenantId,
        String definitionId,
        String definitionKey,
        String workerGroup,
        String handlerName,
        TriggerSource triggerSource,
        String triggeredBy,
        JobExecutionStatus status,
        boolean active,
        long scheduledAt,
        Long startedAt,
        Long finishedAt,
        int attempt,
        int maxRetries,
        int failoverAttempts,
        String leaseOwner,
        boolean cancelRequested,
        String bizKey,
        String paramsSnapshot,
        String resultSummary,
        String outputJson,
        String errorCode,
        String errorMessage,
        String errorStack,
        String traceParent,
        String targetNodeId,
        String parentExecutionId,
        String rootExecutionId,
        ExecutionKind executionKind,
        Integer shardIndex,
        Integer shardTotal,
        String resumedFromExecutionId,
        boolean reusedSnapshot,
        String workflowNodeId,
        long createdAt,
        long updatedAt
) {

    public static JobExecutionResponse from(JobExecution exec, boolean active) {
        return new JobExecutionResponse(
                exec.id(), exec.tenantId(), exec.definitionId(), exec.definitionKey(),
                exec.workerGroup(), exec.handlerName(), exec.triggerSource(), exec.triggeredBy(),
                exec.status(), active, exec.scheduledAt(), exec.startedAt(), exec.finishedAt(),
                exec.attempt(), exec.maxRetries(), exec.failoverAttempts(), exec.leaseOwner(),
                exec.cancelRequested(), exec.bizKey(), exec.paramsSnapshot(), exec.resultSummary(),
                exec.outputJson(),
                exec.errorCode(), exec.errorMessage(), exec.errorStack(), exec.traceParent(),
                exec.targetNodeId(), exec.parentExecutionId(), exec.rootExecutionId(),
                exec.executionKind(), exec.shardIndex(), exec.shardTotal(),
                exec.resumedFromExecutionId(), exec.isReusedSnapshot(), exec.workflowNodeId(),
                exec.createdAt(), exec.updatedAt()
        );
    }
}
