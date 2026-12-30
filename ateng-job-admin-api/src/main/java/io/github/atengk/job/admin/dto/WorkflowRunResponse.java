package io.github.atengk.job.admin.dto;

import io.github.atengk.job.core.model.TriggerSource;
import io.github.atengk.job.core.model.WorkflowFailurePolicy;
import io.github.atengk.job.core.model.WorkflowRun;
import io.github.atengk.job.core.model.WorkflowRunStatus;

import java.util.List;

/**
 * {@code WorkflowRun} 控制面输出视图，附带实时活跃标志与固化快照涉及的 {@code WorkerGroup} 清单。
 *
 * @author Ateng
 * @since 2026-12-30
 */
public record WorkflowRunResponse(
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
        long updatedAt,
        boolean active,
        List<String> referencedWorkerGroups
) {

    public WorkflowRunResponse {
        referencedWorkerGroups = referencedWorkerGroups == null ? List.of() : List.copyOf(referencedWorkerGroups);
    }

    public static WorkflowRunResponse from(WorkflowRun run, List<String> referencedWorkerGroups) {
        return new WorkflowRunResponse(
                run.id(),
                run.tenantId(),
                run.workflowId(),
                run.workflowKey(),
                run.triggerSource(),
                run.triggeredBy(),
                run.status(),
                run.failurePolicy(),
                run.scheduledAt(),
                run.startedAt(),
                run.finishedAt(),
                run.cancelRequested(),
                run.bizKey(),
                run.inputJson(),
                run.dagSnapshotJson(),
                run.resumedFromRunId(),
                run.resultSummary(),
                run.errorCode(),
                run.errorMessage(),
                run.version(),
                run.createdAt(),
                run.updatedAt(),
                run.status().isActive(),
                referencedWorkerGroups
        );
    }
}
