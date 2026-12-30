package io.github.atengk.job.admin.web;

import io.github.atengk.job.admin.dto.CancelWorkflowRunByBizKeyRequest;
import io.github.atengk.job.admin.dto.CancelWorkflowRunByBizKeyResponse;
import io.github.atengk.job.admin.dto.CancelWorkflowRunResponse;
import io.github.atengk.job.admin.dto.CreateWorkflowRequest;
import io.github.atengk.job.admin.dto.ResumeWorkflowRunRequest;
import io.github.atengk.job.admin.dto.ResumeWorkflowRunResponse;
import io.github.atengk.job.admin.dto.RollbackWorkflowRequest;
import io.github.atengk.job.admin.dto.RollbackWorkflowResponse;
import io.github.atengk.job.admin.dto.ToggleWorkflowRequest;
import io.github.atengk.job.admin.dto.TriggerWorkflowApiRequest;
import io.github.atengk.job.admin.dto.UpdateWorkflowRequest;
import io.github.atengk.job.admin.dto.ValidateWorkflowDagRequest;
import io.github.atengk.job.admin.dto.ValidateWorkflowDagResponse;
import io.github.atengk.job.admin.dto.WorkflowDefinitionResponse;
import io.github.atengk.job.admin.dto.WorkflowRevisionDetailResponse;
import io.github.atengk.job.admin.dto.WorkflowRevisionSummaryResponse;
import io.github.atengk.job.admin.dto.WorkflowRunDetailResponse;
import io.github.atengk.job.admin.dto.WorkflowRunResponse;
import io.github.atengk.job.admin.security.AdminContextResolver;
import io.github.atengk.job.admin.security.AdminRequestContext;
import io.github.atengk.job.admin.security.JobPermission;
import io.github.atengk.job.admin.service.AdminWorkflowService;
import io.github.atengk.job.core.model.PageResult;
import io.github.atengk.job.core.model.TriggerType;
import io.github.atengk.job.core.model.WorkflowRevisionAction;
import io.github.atengk.job.core.model.WorkflowRunStatus;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.Objects;

/**
 * 控制面工作流（{@code WorkflowDefinition} / {@code WorkflowRevision} / {@code WorkflowRun}）全量 REST API 控制器。
 *
 * <p>严格复用既有 6 项固定 {@link JobPermission} 权限原子（零扩容）：</p>
 * <ul>
 *   <li>读取与预校验 → {@code ateng-job:read}；</li>
 *   <li>定义创建、更新、启停、删除与修订回滚 → {@code ateng-job:definition:write}；</li>
 *   <li>手动触发与不可变断点续跑 → {@code ateng-job:execution:trigger}；</li>
 *   <li>运行实例中止与按 {@code bizKey} 取消 → {@code ateng-job:execution:cancel}。</li>
 * </ul>
 *
 * @author Ateng
 * @since 2026-12-30
 */
@RestController
@RequestMapping("${ateng.job.console.base-path:/ateng-job}/api/v1")
public final class AdminWorkflowController implements AdminApiControllerMarker {

    private final AdminWorkflowService workflowService;
    private final AdminContextResolver contextResolver;

    public AdminWorkflowController(AdminWorkflowService workflowService, AdminContextResolver contextResolver) {
        this.workflowService = Objects.requireNonNull(workflowService, "workflowService 不能为空");
        this.contextResolver = Objects.requireNonNull(contextResolver, "contextResolver 不能为空");
    }

    // ===== 1. WorkflowDefinition 管理与 DAG 预校验 =====

    @GetMapping("/workflows")
    public PageResult<WorkflowDefinitionResponse> listWorkflows(
            HttpServletRequest request,
            @RequestParam(name = "keyword", required = false) String keyword,
            @RequestParam(name = "triggerType", required = false) TriggerType triggerType,
            @RequestParam(name = "enabled", required = false) Boolean enabled,
            @RequestParam(name = "page", defaultValue = "1") int page,
            @RequestParam(name = "size", defaultValue = "20") int size) {
        AdminRequestContext ctx = contextResolver.requirePermission(request, JobPermission.READ);
        return workflowService.listWorkflows(ctx, keyword, triggerType, enabled, page, size);
    }

    @PostMapping("/workflows")
    public ResponseEntity<WorkflowDefinitionResponse> createWorkflow(HttpServletRequest request,
                                                                     @RequestBody CreateWorkflowRequest body) {
        AdminRequestContext ctx = contextResolver.requirePermission(request, JobPermission.DEFINITION_WRITE);
        return ResponseEntity.status(HttpStatus.CREATED).body(workflowService.createWorkflow(ctx, body));
    }

    @PostMapping("/workflows/validate")
    public ValidateWorkflowDagResponse validateWorkflowDag(HttpServletRequest request,
                                                           @RequestBody ValidateWorkflowDagRequest body) {
        AdminRequestContext ctx = contextResolver.requirePermission(request, JobPermission.READ);
        return workflowService.validateWorkflowDag(ctx, body);
    }

    @GetMapping("/workflows/{key}")
    public WorkflowDefinitionResponse getWorkflow(HttpServletRequest request, @PathVariable("key") String key) {
        AdminRequestContext ctx = contextResolver.requirePermission(request, JobPermission.READ);
        return workflowService.getWorkflow(ctx, key);
    }

    @PutMapping("/workflows/{key}")
    public WorkflowDefinitionResponse updateWorkflow(HttpServletRequest request,
                                                     @PathVariable("key") String key,
                                                     @RequestBody UpdateWorkflowRequest body) {
        AdminRequestContext ctx = contextResolver.requirePermission(request, JobPermission.DEFINITION_WRITE);
        return workflowService.updateWorkflow(ctx, key, body);
    }

    @DeleteMapping("/workflows/{key}")
    public ResponseEntity<Void> deleteWorkflow(HttpServletRequest request, @PathVariable("key") String key) {
        AdminRequestContext ctx = contextResolver.requirePermission(request, JobPermission.DEFINITION_WRITE);
        workflowService.deleteWorkflow(ctx, key);
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/workflows/{key}/enable")
    public WorkflowDefinitionResponse enableWorkflow(HttpServletRequest request,
                                                     @PathVariable("key") String key,
                                                     @RequestBody(required = false) ToggleWorkflowRequest body) {
        AdminRequestContext ctx = contextResolver.requirePermission(request, JobPermission.DEFINITION_WRITE);
        return workflowService.toggleWorkflow(ctx, key, true, body);
    }

    @PostMapping("/workflows/{key}/disable")
    public WorkflowDefinitionResponse disableWorkflow(HttpServletRequest request,
                                                      @PathVariable("key") String key,
                                                      @RequestBody(required = false) ToggleWorkflowRequest body) {
        AdminRequestContext ctx = contextResolver.requirePermission(request, JobPermission.DEFINITION_WRITE);
        return workflowService.toggleWorkflow(ctx, key, false, body);
    }

    // ===== 2. WorkflowRevision 审计与回滚 =====

    @GetMapping("/workflows/{key}/revisions")
    public PageResult<WorkflowRevisionSummaryResponse> listWorkflowRevisions(
            HttpServletRequest request,
            @PathVariable("key") String key,
            @RequestParam(name = "action", required = false) WorkflowRevisionAction action,
            @RequestParam(name = "page", defaultValue = "1") int page,
            @RequestParam(name = "size", defaultValue = "20") int size) {
        AdminRequestContext ctx = contextResolver.requirePermission(request, JobPermission.READ);
        return workflowService.listWorkflowRevisions(ctx, key, action, page, size);
    }

    @GetMapping("/workflows/{key}/revisions/{revisionNo}")
    public WorkflowRevisionDetailResponse getWorkflowRevision(HttpServletRequest request,
                                                              @PathVariable("key") String key,
                                                              @PathVariable("revisionNo") long revisionNo) {
        AdminRequestContext ctx = contextResolver.requirePermission(request, JobPermission.READ);
        return workflowService.getWorkflowRevision(ctx, key, revisionNo);
    }

    @PostMapping("/workflows/{key}/revisions/{revisionNo}/rollback")
    public RollbackWorkflowResponse rollbackWorkflow(HttpServletRequest request,
                                                     @PathVariable("key") String key,
                                                     @PathVariable("revisionNo") long revisionNo,
                                                     @RequestBody(required = false) RollbackWorkflowRequest body) {
        AdminRequestContext ctx = contextResolver.requirePermission(request, JobPermission.DEFINITION_WRITE);
        return workflowService.rollbackWorkflow(ctx, key, revisionNo, body);
    }

    // ===== 3. WorkflowRun 触发、追踪、取消与不可变断点续跑 =====

    @PostMapping("/workflows/{key}/trigger")
    public ResponseEntity<WorkflowRunResponse> triggerWorkflow(
            HttpServletRequest request,
            @PathVariable("key") String key,
            @RequestBody(required = false) TriggerWorkflowApiRequest body) {
        AdminRequestContext ctx = contextResolver.requirePermission(request, JobPermission.EXECUTION_TRIGGER);
        return ResponseEntity.status(HttpStatus.CREATED).body(workflowService.triggerWorkflow(ctx, key, body));
    }

    @GetMapping("/workflow-runs")
    public PageResult<WorkflowRunResponse> listWorkflowRuns(
            HttpServletRequest request,
            @RequestParam(name = "workflowKey", required = false) String workflowKey,
            @RequestParam(name = "status", required = false) WorkflowRunStatus status,
            @RequestParam(name = "bizKey", required = false) String bizKey,
            @RequestParam(name = "page", defaultValue = "1") int page,
            @RequestParam(name = "size", defaultValue = "20") int size) {
        AdminRequestContext ctx = contextResolver.requirePermission(request, JobPermission.READ);
        return workflowService.listWorkflowRuns(ctx, workflowKey, status, bizKey, page, size);
    }

    @PostMapping("/workflow-runs/cancel-by-biz-key")
    public CancelWorkflowRunByBizKeyResponse cancelWorkflowRunByBizKey(
            HttpServletRequest request,
            @RequestBody CancelWorkflowRunByBizKeyRequest body) {
        AdminRequestContext ctx = contextResolver.requirePermission(request, JobPermission.EXECUTION_CANCEL);
        return workflowService.cancelWorkflowRunByBizKey(ctx, body);
    }

    @GetMapping("/workflow-runs/{runId}")
    public WorkflowRunDetailResponse getWorkflowRunDetail(HttpServletRequest request,
                                                          @PathVariable("runId") String runId) {
        AdminRequestContext ctx = contextResolver.requirePermission(request, JobPermission.READ);
        return workflowService.getWorkflowRunDetail(ctx, runId);
    }

    @PostMapping("/workflow-runs/{runId}/cancel")
    public CancelWorkflowRunResponse cancelWorkflowRun(HttpServletRequest request,
                                                       @PathVariable("runId") String runId) {
        AdminRequestContext ctx = contextResolver.requirePermission(request, JobPermission.EXECUTION_CANCEL);
        return workflowService.cancelWorkflowRun(ctx, runId);
    }

    @PostMapping("/workflow-runs/{runId}/resume")
    public ResponseEntity<ResumeWorkflowRunResponse> resumeWorkflowRun(
            HttpServletRequest request,
            @PathVariable("runId") String runId,
            @RequestBody(required = false) ResumeWorkflowRunRequest body) {
        AdminRequestContext ctx = contextResolver.requirePermission(request, JobPermission.EXECUTION_TRIGGER);
        return ResponseEntity.status(HttpStatus.CREATED).body(workflowService.resumeWorkflowRun(ctx, runId, body));
    }
}
