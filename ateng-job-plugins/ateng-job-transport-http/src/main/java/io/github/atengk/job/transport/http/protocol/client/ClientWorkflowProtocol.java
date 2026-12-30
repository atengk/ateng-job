package io.github.atengk.job.transport.http.protocol.client;

import io.github.atengk.job.core.model.BizKeyConflictPolicy;
import io.github.atengk.job.core.model.CancelResult;
import io.github.atengk.job.core.model.TriggerSource;
import io.github.atengk.job.core.model.TriggerType;
import io.github.atengk.job.core.model.WorkflowDefinition;
import io.github.atengk.job.core.model.WorkflowNodeRun;
import io.github.atengk.job.core.model.WorkflowRevision;
import io.github.atengk.job.core.model.WorkflowRevisionAction;
import io.github.atengk.job.core.model.WorkflowRun;
import io.github.atengk.job.core.model.WorkflowRunDetail;
import io.github.atengk.job.core.model.WorkflowRunStatus;

import java.util.List;

/**
 * {@code /internal/worker/client/workflows/*} 与 {@code /internal/worker/client/workflow-runs/*}
 * 远程 {@code HttpWorkflowClient} Wire DTO 协议集合。
 *
 * <p>全部采用非泛型具体 Java {@code record}，确保纯 JDK {@code DefaultJobJsonCodec} 与宿主 Jackson
 * 均可无损往返编解码。</p>
 *
 * @author Ateng
 * @since 2026-12-30
 */
public final class ClientWorkflowProtocol {

    private ClientWorkflowProtocol() {
    }

    // ===== 1. WorkflowDefinition 与 DAG 预校验 =====

    public record WorkflowKeyPayload(String tenantId, String workflowKey) {
    }

    public record WorkflowIdPayload(String workflowId) {
    }

    public record WorkflowLookupResponse(boolean found, WorkflowDefinition workflow) {
    }

    public record ListWorkflowsPayload(String tenantId, boolean allTenants) {
    }

    public record WorkflowListResponse(List<WorkflowDefinition> workflows) {
        public WorkflowListResponse {
            workflows = workflows == null ? List.of() : List.copyOf(workflows);
        }
    }

    public record QueryWorkflowsPayload(
            String tenantId,
            String keyword,
            TriggerType triggerType,
            Boolean enabled,
            int page,
            int size
    ) {
    }

    public record QueryWorkflowsResponse(
            List<WorkflowDefinition> items,
            long total,
            int page,
            int size
    ) {
        public QueryWorkflowsResponse {
            items = items == null ? List.of() : List.copyOf(items);
        }
    }

    public record SetWorkflowEnabledPayload(
            String tenantId,
            String workflowKey,
            boolean enabled,
            String updatedBy,
            String reason
    ) {
    }

    public record ValidateDagPayload(String tenantId, String dagJson) {
    }

    // ===== 2. WorkflowRevision 审计查询 =====

    public record QueryWorkflowRevisionsPayload(
            String tenantId,
            String workflowKey,
            WorkflowRevisionAction action,
            int page,
            int size
    ) {
    }

    public record QueryWorkflowRevisionsResponse(
            List<WorkflowRevision> items,
            long total,
            int page,
            int size
    ) {
        public QueryWorkflowRevisionsResponse {
            items = items == null ? List.of() : List.copyOf(items);
        }
    }

    public record GetWorkflowRevisionPayload(String tenantId, String workflowKey, long revisionNo) {
    }

    public record WorkflowRevisionLookupResponse(boolean found, WorkflowRevision revision) {
    }

    public record WorkflowRevisionListResponse(List<WorkflowRevision> revisions) {
        public WorkflowRevisionListResponse {
            revisions = revisions == null ? List.of() : List.copyOf(revisions);
        }
    }

    // ===== 3. WorkflowRun 触发、查询、取消与断点续跑 =====

    public record TriggerWorkflowPayload(
            String tenantId,
            String workflowKey,
            String inputJson,
            boolean inputSpecified,
            Long scheduledAt,
            Long delayMs,
            String bizKey,
            BizKeyConflictPolicy conflictPolicy,
            TriggerSource triggerSource,
            String triggeredBy
    ) {
    }

    public record TriggerWorkflowResponse(String runId) {
    }

    public record WorkflowRunIdPayload(String runId) {
    }

    public record WorkflowRunLookupResponse(boolean found, WorkflowRun run) {
    }

    public record WorkflowRunDetailLookupResponse(boolean found, WorkflowRunDetail detail) {
    }

    public record WorkflowNodeRunListResponse(List<WorkflowNodeRun> nodes) {
        public WorkflowNodeRunListResponse {
            nodes = nodes == null ? List.of() : List.copyOf(nodes);
        }
    }

    public record QueryWorkflowRunsPayload(
            String tenantId,
            String workflowKey,
            WorkflowRunStatus status,
            String bizKey,
            int page,
            int size
    ) {
    }

    public record QueryWorkflowRunsResponse(
            List<WorkflowRun> items,
            long total,
            int page,
            int size
    ) {
        public QueryWorkflowRunsResponse {
            items = items == null ? List.of() : List.copyOf(items);
        }
    }

    public record CancelWorkflowRunByBizKeyPayload(String tenantId, String workflowKey, String bizKey) {
    }

    public record CancelWorkflowRunResponse(CancelResult result) {
    }

    public record ResumeWorkflowPayload(
            String runId,
            List<String> fromNodeIds,
            String inputJson,
            boolean inputOverridden,
            Long scheduledAt,
            Long delayMs,
            String bizKey,
            String triggeredBy
    ) {
        public ResumeWorkflowPayload {
            fromNodeIds = fromNodeIds == null ? List.of() : List.copyOf(fromNodeIds);
        }
    }
}
