package io.github.atengk.job.server.worker;

import io.github.atengk.job.core.exception.ExecutionAlreadyRunningException;
import io.github.atengk.job.core.exception.JobConflictException;
import io.github.atengk.job.core.exception.JobResourceNotFoundException;
import io.github.atengk.job.core.exception.JobValidationException;
import io.github.atengk.job.core.model.CreateWorkflowDefinitionRequest;
import io.github.atengk.job.core.model.RollbackWorkflowDefinitionRequest;
import io.github.atengk.job.core.model.RollbackWorkflowResult;
import io.github.atengk.job.core.model.UpdateWorkflowDefinitionRequest;
import io.github.atengk.job.core.model.WorkflowDag;
import io.github.atengk.job.core.model.WorkflowDefinition;
import io.github.atengk.job.core.model.WorkflowRun;
import io.github.atengk.job.core.spi.JobJsonCodec;
import io.github.atengk.job.transport.http.protocol.WorkerErrorResponse;
import io.github.atengk.job.transport.http.protocol.WorkerProtocolPaths;
import io.github.atengk.job.transport.http.protocol.client.ClientWorkflowProtocol;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Objects;

/**
 * {@code ateng-job-server} 面向跨库远程 {@code HttpWorkflowClient} 的受控工作流编程管控端点
 * （{@code /internal/worker/client/workflows/*} 与 {@code /internal/worker/client/workflow-runs/*}）。
 *
 * <p>复用与 {@link WorkerClientInternalController} 完全一致的独立机器鉴权与有界防炸弹请求解码器，
 * 不实现 {@code AdminApiControllerMarker}，与控制台人机接口及 OpenAPI 彻底物理隔离。</p>
 *
 * @author Ateng
 * @since 2026-12-30
 */
@RestController
@RequestMapping(WorkerProtocolPaths.CLIENT_BASE_PATH)
@ConditionalOnProperty(prefix = "ateng.job.server.worker-transport", name = "enabled", havingValue = "true")
public final class WorkerWorkflowClientInternalController implements WorkerInternalControllerMarker {

    private static final Logger log = LoggerFactory.getLogger(WorkerWorkflowClientInternalController.class);

    private final WorkerRequestDecoder decoder;
    private final WorkerWorkflowClientService workflowClientService;

    public WorkerWorkflowClientInternalController(WorkerMachineAuthenticator authenticator,
                                                  WorkerWorkflowClientService workflowClientService,
                                                  JobJsonCodec jsonCodec,
                                                  WorkerTransportProperties transportProperties) {
        Objects.requireNonNull(transportProperties, "transportProperties 不能为空");
        this.decoder = new WorkerRequestDecoder(
                authenticator, jsonCodec, transportProperties.getMaxDecompressedBodyBytes());
        this.workflowClientService = Objects.requireNonNull(workflowClientService, "workflowClientService 不能为空");
    }

    // ===== 1. WorkflowDefinition 与 DAG 预校验 =====

    @PostMapping(value = "/workflows/create", produces = MediaType.APPLICATION_JSON_VALUE)
    public WorkflowDefinition createWorkflow(HttpServletRequest request) {
        var parsed = decoder.authenticateAndDecode(
                request, WorkerProtocolPaths.CLIENT_WORKFLOW_CREATE, CreateWorkflowDefinitionRequest.class);
        return workflowClientService.createWorkflow(parsed.worker(), parsed.payload());
    }

    @PostMapping(value = "/workflows/update", produces = MediaType.APPLICATION_JSON_VALUE)
    public WorkflowDefinition updateWorkflow(HttpServletRequest request) {
        var parsed = decoder.authenticateAndDecode(
                request, WorkerProtocolPaths.CLIENT_WORKFLOW_UPDATE, UpdateWorkflowDefinitionRequest.class);
        return workflowClientService.updateWorkflow(parsed.worker(), parsed.payload());
    }

    @PostMapping(value = "/workflows/save-or-update", produces = MediaType.APPLICATION_JSON_VALUE)
    public WorkflowDefinition saveOrUpdateWorkflow(HttpServletRequest request) {
        var parsed = decoder.authenticateAndDecode(
                request, WorkerProtocolPaths.CLIENT_WORKFLOW_SAVE_OR_UPDATE, CreateWorkflowDefinitionRequest.class);
        return workflowClientService.saveOrUpdateWorkflow(parsed.worker(), parsed.payload());
    }

    @PostMapping(value = "/workflows/set-enabled", produces = MediaType.APPLICATION_JSON_VALUE)
    public WorkflowDefinition setWorkflowEnabled(HttpServletRequest request) {
        var parsed = decoder.authenticateAndDecode(
                request, WorkerProtocolPaths.CLIENT_WORKFLOW_SET_ENABLED,
                ClientWorkflowProtocol.SetWorkflowEnabledPayload.class);
        return workflowClientService.setWorkflowEnabled(parsed.worker(), parsed.payload());
    }

    @PostMapping(value = "/workflows/delete", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Void> deleteWorkflow(HttpServletRequest request) {
        var parsed = decoder.authenticateAndDecode(
                request, WorkerProtocolPaths.CLIENT_WORKFLOW_DELETE,
                ClientWorkflowProtocol.WorkflowKeyPayload.class);
        workflowClientService.deleteWorkflow(parsed.worker(), parsed.payload());
        return ResponseEntity.noContent().build();
    }

    @PostMapping(value = "/workflows/get", produces = MediaType.APPLICATION_JSON_VALUE)
    public ClientWorkflowProtocol.WorkflowLookupResponse findWorkflow(HttpServletRequest request) {
        var parsed = decoder.authenticateAndDecode(
                request, WorkerProtocolPaths.CLIENT_WORKFLOW_GET,
                ClientWorkflowProtocol.WorkflowKeyPayload.class);
        return workflowClientService.findWorkflow(parsed.worker(), parsed.payload());
    }

    @PostMapping(value = "/workflows/get-by-id", produces = MediaType.APPLICATION_JSON_VALUE)
    public ClientWorkflowProtocol.WorkflowLookupResponse findWorkflowById(HttpServletRequest request) {
        var parsed = decoder.authenticateAndDecode(
                request, WorkerProtocolPaths.CLIENT_WORKFLOW_GET_BY_ID,
                ClientWorkflowProtocol.WorkflowIdPayload.class);
        return workflowClientService.findWorkflowById(parsed.worker(), parsed.payload());
    }

    @PostMapping(value = "/workflows/list", produces = MediaType.APPLICATION_JSON_VALUE)
    public ClientWorkflowProtocol.WorkflowListResponse listWorkflows(HttpServletRequest request) {
        var parsed = decoder.authenticateAndDecode(
                request, WorkerProtocolPaths.CLIENT_WORKFLOW_LIST,
                ClientWorkflowProtocol.ListWorkflowsPayload.class);
        return workflowClientService.listWorkflows(parsed.worker(), parsed.payload());
    }

    @PostMapping(value = "/workflows/query", produces = MediaType.APPLICATION_JSON_VALUE)
    public ClientWorkflowProtocol.QueryWorkflowsResponse queryWorkflows(HttpServletRequest request) {
        var parsed = decoder.authenticateAndDecode(
                request, WorkerProtocolPaths.CLIENT_WORKFLOW_QUERY,
                ClientWorkflowProtocol.QueryWorkflowsPayload.class);
        return workflowClientService.queryWorkflows(parsed.worker(), parsed.payload());
    }

    @PostMapping(value = "/workflows/validate-dag", produces = MediaType.APPLICATION_JSON_VALUE)
    public WorkflowDag validateDag(HttpServletRequest request) {
        var parsed = decoder.authenticateAndDecode(
                request, WorkerProtocolPaths.CLIENT_WORKFLOW_VALIDATE_DAG,
                ClientWorkflowProtocol.ValidateDagPayload.class);
        return workflowClientService.validateDag(parsed.worker(), parsed.payload());
    }

    // ===== 2. WorkflowRevision 审计与回滚 =====

    @PostMapping(value = "/workflows/revisions/query", produces = MediaType.APPLICATION_JSON_VALUE)
    public ClientWorkflowProtocol.QueryWorkflowRevisionsResponse queryWorkflowRevisions(HttpServletRequest request) {
        var parsed = decoder.authenticateAndDecode(
                request, WorkerProtocolPaths.CLIENT_WORKFLOW_REVISIONS_QUERY,
                ClientWorkflowProtocol.QueryWorkflowRevisionsPayload.class);
        return workflowClientService.queryWorkflowRevisions(parsed.worker(), parsed.payload());
    }

    @PostMapping(value = "/workflows/revisions/get", produces = MediaType.APPLICATION_JSON_VALUE)
    public ClientWorkflowProtocol.WorkflowRevisionLookupResponse findWorkflowRevision(HttpServletRequest request) {
        var parsed = decoder.authenticateAndDecode(
                request, WorkerProtocolPaths.CLIENT_WORKFLOW_REVISIONS_GET,
                ClientWorkflowProtocol.GetWorkflowRevisionPayload.class);
        return workflowClientService.findWorkflowRevision(parsed.worker(), parsed.payload());
    }

    @PostMapping(value = "/workflows/revisions/list", produces = MediaType.APPLICATION_JSON_VALUE)
    public ClientWorkflowProtocol.WorkflowRevisionListResponse listWorkflowRevisions(HttpServletRequest request) {
        var parsed = decoder.authenticateAndDecode(
                request, WorkerProtocolPaths.CLIENT_WORKFLOW_REVISIONS_LIST,
                ClientWorkflowProtocol.WorkflowKeyPayload.class);
        return workflowClientService.listWorkflowRevisions(parsed.worker(), parsed.payload());
    }

    @PostMapping(value = "/workflows/rollback", produces = MediaType.APPLICATION_JSON_VALUE)
    public RollbackWorkflowResult rollbackWorkflow(HttpServletRequest request) {
        var parsed = decoder.authenticateAndDecode(
                request, WorkerProtocolPaths.CLIENT_WORKFLOW_ROLLBACK,
                RollbackWorkflowDefinitionRequest.class);
        return workflowClientService.rollbackWorkflow(parsed.worker(), parsed.payload());
    }

    // ===== 3. WorkflowRun 触发、追踪、取消与不可变断点续跑 =====

    @PostMapping(value = "/workflows/trigger", produces = MediaType.APPLICATION_JSON_VALUE)
    public ClientWorkflowProtocol.TriggerWorkflowResponse triggerWorkflow(HttpServletRequest request) {
        var parsed = decoder.authenticateAndDecode(
                request, WorkerProtocolPaths.CLIENT_WORKFLOW_TRIGGER,
                ClientWorkflowProtocol.TriggerWorkflowPayload.class);
        return workflowClientService.triggerWorkflow(parsed.worker(), parsed.payload());
    }

    @PostMapping(value = "/workflow-runs/get", produces = MediaType.APPLICATION_JSON_VALUE)
    public ClientWorkflowProtocol.WorkflowRunLookupResponse findWorkflowRun(HttpServletRequest request) {
        var parsed = decoder.authenticateAndDecode(
                request, WorkerProtocolPaths.CLIENT_WORKFLOW_RUN_GET,
                ClientWorkflowProtocol.WorkflowRunIdPayload.class);
        return workflowClientService.findWorkflowRun(parsed.worker(), parsed.payload());
    }

    @PostMapping(value = "/workflow-runs/detail", produces = MediaType.APPLICATION_JSON_VALUE)
    public ClientWorkflowProtocol.WorkflowRunDetailLookupResponse findWorkflowRunDetail(HttpServletRequest request) {
        var parsed = decoder.authenticateAndDecode(
                request, WorkerProtocolPaths.CLIENT_WORKFLOW_RUN_DETAIL,
                ClientWorkflowProtocol.WorkflowRunIdPayload.class);
        return workflowClientService.findWorkflowRunDetail(parsed.worker(), parsed.payload());
    }

    @PostMapping(value = "/workflow-runs/nodes", produces = MediaType.APPLICATION_JSON_VALUE)
    public ClientWorkflowProtocol.WorkflowNodeRunListResponse listWorkflowNodeRuns(HttpServletRequest request) {
        var parsed = decoder.authenticateAndDecode(
                request, WorkerProtocolPaths.CLIENT_WORKFLOW_RUN_NODES,
                ClientWorkflowProtocol.WorkflowRunIdPayload.class);
        return workflowClientService.listWorkflowNodeRuns(parsed.worker(), parsed.payload());
    }

    @PostMapping(value = "/workflow-runs/query", produces = MediaType.APPLICATION_JSON_VALUE)
    public ClientWorkflowProtocol.QueryWorkflowRunsResponse queryWorkflowRuns(HttpServletRequest request) {
        var parsed = decoder.authenticateAndDecode(
                request, WorkerProtocolPaths.CLIENT_WORKFLOW_RUN_QUERY,
                ClientWorkflowProtocol.QueryWorkflowRunsPayload.class);
        return workflowClientService.queryWorkflowRuns(parsed.worker(), parsed.payload());
    }

    @PostMapping(value = "/workflow-runs/cancel", produces = MediaType.APPLICATION_JSON_VALUE)
    public ClientWorkflowProtocol.CancelWorkflowRunResponse cancelWorkflowRun(HttpServletRequest request) {
        var parsed = decoder.authenticateAndDecode(
                request, WorkerProtocolPaths.CLIENT_WORKFLOW_RUN_CANCEL,
                ClientWorkflowProtocol.WorkflowRunIdPayload.class);
        return workflowClientService.cancelWorkflowRun(parsed.worker(), parsed.payload());
    }

    @PostMapping(value = "/workflow-runs/cancel-by-biz-key", produces = MediaType.APPLICATION_JSON_VALUE)
    public ClientWorkflowProtocol.CancelWorkflowRunResponse cancelWorkflowRunByBizKey(HttpServletRequest request) {
        var parsed = decoder.authenticateAndDecode(
                request, WorkerProtocolPaths.CLIENT_WORKFLOW_RUN_CANCEL_BY_BIZ_KEY,
                ClientWorkflowProtocol.CancelWorkflowRunByBizKeyPayload.class);
        return workflowClientService.cancelWorkflowRunByBizKey(parsed.worker(), parsed.payload());
    }

    @PostMapping(value = "/workflow-runs/resume", produces = MediaType.APPLICATION_JSON_VALUE)
    public WorkflowRun resumeWorkflowRun(HttpServletRequest request) {
        var parsed = decoder.authenticateAndDecode(
                request, WorkerProtocolPaths.CLIENT_WORKFLOW_RUN_RESUME,
                ClientWorkflowProtocol.ResumeWorkflowPayload.class);
        return workflowClientService.resumeWorkflowRun(parsed.worker(), parsed.payload());
    }

    // ===== 4. 统一机器接口异常映射 =====

    @ExceptionHandler(WorkerRequestException.class)
    public ResponseEntity<WorkerErrorResponse> handleWorkerRequestException(WorkerRequestException ex,
                                                                            HttpServletRequest request) {
        String path = request == null ? "" : request.getRequestURI();
        return ResponseEntity.status(ex.status())
                .contentType(MediaType.APPLICATION_JSON)
                .body(new WorkerErrorResponse(ex.status(), ex.code(), ex.getMessage(), path));
    }

    @ExceptionHandler({JobValidationException.class, IllegalArgumentException.class})
    public ResponseEntity<WorkerErrorResponse> handleValidation(RuntimeException ex, HttpServletRequest request) {
        String path = request == null ? "" : request.getRequestURI();
        String code = ex instanceof JobValidationException jve ? jve.errorCode() : "INVALID_ARGUMENT";
        return ResponseEntity.badRequest()
                .contentType(MediaType.APPLICATION_JSON)
                .body(new WorkerErrorResponse(400, code, ex.getMessage(), path));
    }

    @ExceptionHandler(JobResourceNotFoundException.class)
    public ResponseEntity<WorkerErrorResponse> handleNotFound(JobResourceNotFoundException ex,
                                                              HttpServletRequest request) {
        String path = request == null ? "" : request.getRequestURI();
        return ResponseEntity.status(404)
                .contentType(MediaType.APPLICATION_JSON)
                .body(new WorkerErrorResponse(404, "NOT_FOUND", ex.getMessage(), path));
    }

    @ExceptionHandler(ExecutionAlreadyRunningException.class)
    public ResponseEntity<WorkerErrorResponse> handleAlreadyRunning(ExecutionAlreadyRunningException ex,
                                                                    HttpServletRequest request) {
        String path = request == null ? "" : request.getRequestURI();
        return ResponseEntity.status(409)
                .contentType(MediaType.APPLICATION_JSON)
                .body(new WorkerErrorResponse(409, "EXECUTION_ALREADY_RUNNING", ex.getMessage(), path));
    }

    @ExceptionHandler(JobConflictException.class)
    public ResponseEntity<WorkerErrorResponse> handleConflict(JobConflictException ex, HttpServletRequest request) {
        String path = request == null ? "" : request.getRequestURI();
        return ResponseEntity.status(409)
                .contentType(MediaType.APPLICATION_JSON)
                .body(new WorkerErrorResponse(409, ex.errorCode(), ex.getMessage(), path));
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<WorkerErrorResponse> handleUnexpected(Exception ex, HttpServletRequest request) {
        String path = request == null ? "" : request.getRequestURI();
        log.error("处理 /internal/worker/client/workflows* 请求发生未预期异常: uri={}", path, ex);
        return ResponseEntity.internalServerError()
                .contentType(MediaType.APPLICATION_JSON)
                .body(new WorkerErrorResponse(500, "INTERNAL_ERROR", "调度中心内部错误，请查看服务端日志", path));
    }
}
