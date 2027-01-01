package io.github.atengk.job.server.worker;

import io.github.atengk.job.core.exception.ExecutionAlreadyRunningException;
import io.github.atengk.job.core.exception.JobConflictException;
import io.github.atengk.job.core.exception.JobResourceNotFoundException;
import io.github.atengk.job.core.exception.JobValidationException;
import io.github.atengk.job.core.model.CreateJobDefinitionRequest;
import io.github.atengk.job.core.model.CronPreviewResult;
import io.github.atengk.job.core.model.JobDefinition;
import io.github.atengk.job.core.model.JobExecution;
import io.github.atengk.job.core.model.RollbackDefinitionResult;
import io.github.atengk.job.core.model.RollbackJobDefinitionRequest;
import io.github.atengk.job.core.model.UpdateJobDefinitionRequest;
import io.github.atengk.job.core.spi.JobJsonCodec;
import io.github.atengk.job.transport.http.protocol.WorkerErrorResponse;
import io.github.atengk.job.transport.http.protocol.WorkerProtocolPaths;
import io.github.atengk.job.transport.http.protocol.client.ClientDefinitionProtocol;
import io.github.atengk.job.transport.http.protocol.client.ClientExecutionProtocol;
import io.github.atengk.job.transport.http.protocol.client.ClientNodeProtocol;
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
 * {@code ateng-job-server} 面向跨库远程 {@code HttpJobClient} 的受控编程管控端点
 * （{@code /internal/worker/client/*}）。
 *
 * <p>复用与 {@code /internal/worker/*} 完全一致的独立机器鉴权（{@link WorkerMachineAuthenticator}）
 * 与有界防炸弹请求解码器，不实现 {@code AdminApiControllerMarker}，与控制台人机接口及 OpenAPI 彻底隔离。</p>
 *
 * @author Ateng
 * @since 2026-12-29
 */
@RestController
@RequestMapping(WorkerProtocolPaths.CLIENT_BASE_PATH)
@ConditionalOnProperty(prefix = "ateng.job.server.worker-transport", name = "enabled", havingValue = "true")
public final class WorkerClientInternalController implements WorkerInternalControllerMarker {

    private static final Logger log = LoggerFactory.getLogger(WorkerClientInternalController.class);

    private final WorkerRequestDecoder decoder;
    private final WorkerClientService clientService;

    public WorkerClientInternalController(WorkerMachineAuthenticator authenticator,
                                          WorkerClientService clientService,
                                          JobJsonCodec jsonCodec,
                                          WorkerTransportProperties transportProperties) {
        Objects.requireNonNull(transportProperties, "transportProperties 不能为空");
        this.decoder = new WorkerRequestDecoder(
                authenticator, jsonCodec, transportProperties.getMaxDecompressedBodyBytes());
        this.clientService = Objects.requireNonNull(clientService, "clientService 不能为空");
    }

    @PostMapping(value = "/enqueue", produces = MediaType.APPLICATION_JSON_VALUE)
    public ClientExecutionProtocol.EnqueueResponse enqueue(HttpServletRequest request) {
        var parsed = decoder.authenticateAndDecode(
                request, WorkerProtocolPaths.CLIENT_ENQUEUE, ClientExecutionProtocol.EnqueuePayload.class);
        return clientService.enqueue(parsed.worker(), parsed.payload());
    }

    @PostMapping(value = "/cancel-by-biz-key", produces = MediaType.APPLICATION_JSON_VALUE)
    public ClientExecutionProtocol.CancelResponse cancelByBizKey(HttpServletRequest request) {
        var parsed = decoder.authenticateAndDecode(
                request, WorkerProtocolPaths.CLIENT_CANCEL_BY_BIZ_KEY,
                ClientExecutionProtocol.CancelByBizKeyPayload.class);
        return clientService.cancelByBizKey(parsed.worker(), parsed.payload());
    }

    @PostMapping(value = "/cancel-by-id", produces = MediaType.APPLICATION_JSON_VALUE)
    public ClientExecutionProtocol.CancelResponse cancelById(HttpServletRequest request) {
        var parsed = decoder.authenticateAndDecode(
                request, WorkerProtocolPaths.CLIENT_CANCEL_BY_ID, ClientExecutionProtocol.CancelByIdPayload.class);
        return clientService.cancelById(parsed.worker(), parsed.payload());
    }

    @PostMapping(value = "/executions/get", produces = MediaType.APPLICATION_JSON_VALUE)
    public ClientExecutionProtocol.ExecutionLookupResponse findExecution(HttpServletRequest request) {
        var parsed = decoder.authenticateAndDecode(
                request, WorkerProtocolPaths.CLIENT_EXECUTION_GET, ClientExecutionProtocol.ExecutionIdPayload.class);
        return clientService.findExecution(parsed.worker(), parsed.payload());
    }

    @PostMapping(value = "/executions/active", produces = MediaType.APPLICATION_JSON_VALUE)
    public ClientExecutionProtocol.ExecutionActiveResponse isExecutionActive(HttpServletRequest request) {
        var parsed = decoder.authenticateAndDecode(
                request, WorkerProtocolPaths.CLIENT_EXECUTION_ACTIVE, ClientExecutionProtocol.ExecutionIdPayload.class);
        return clientService.isExecutionActive(parsed.worker(), parsed.payload());
    }

    @PostMapping(value = "/executions/logs", produces = MediaType.APPLICATION_JSON_VALUE)
    public ClientExecutionProtocol.QueryLogsResponse queryLogs(HttpServletRequest request) {
        var parsed = decoder.authenticateAndDecode(
                request, WorkerProtocolPaths.CLIENT_EXECUTION_LOGS, ClientExecutionProtocol.QueryLogsPayload.class);
        return clientService.queryLogs(parsed.worker(), parsed.payload());
    }

    @PostMapping(value = "/executions/by-definition", produces = MediaType.APPLICATION_JSON_VALUE)
    public ClientExecutionProtocol.ExecutionListResponse findExecutionsByDefinition(HttpServletRequest request) {
        var parsed = decoder.authenticateAndDecode(
                request, WorkerProtocolPaths.CLIENT_EXECUTION_BY_DEFINITION,
                ClientExecutionProtocol.FindExecutionsByDefinitionPayload.class);
        return clientService.findExecutionsByDefinition(parsed.worker(), parsed.payload());
    }

    @PostMapping(value = "/executions/children", produces = MediaType.APPLICATION_JSON_VALUE)
    public ClientExecutionProtocol.ExecutionListResponse findChildExecutions(HttpServletRequest request) {
        var parsed = decoder.authenticateAndDecode(
                request, WorkerProtocolPaths.CLIENT_EXECUTION_CHILDREN,
                ClientExecutionProtocol.ExecutionIdPayload.class);
        return clientService.findChildExecutions(parsed.worker(), parsed.payload());
    }

    @PostMapping(value = "/executions/rerun", produces = MediaType.APPLICATION_JSON_VALUE)
    public JobExecution rerunExecution(HttpServletRequest request) {
        var parsed = decoder.authenticateAndDecode(
                request, WorkerProtocolPaths.CLIENT_EXECUTION_RERUN,
                ClientExecutionProtocol.RerunExecutionPayload.class);
        return clientService.rerunExecution(parsed.worker(), parsed.payload());
    }

    @PostMapping(value = "/executions/shards/query", produces = MediaType.APPLICATION_JSON_VALUE)
    public ClientExecutionProtocol.QueryShardsResponse findShardExecutions(HttpServletRequest request) {
        var parsed = decoder.authenticateAndDecode(
                request, WorkerProtocolPaths.CLIENT_EXECUTION_SHARDS_QUERY,
                ClientExecutionProtocol.QueryShardsPayload.class);
        return clientService.findShardExecutions(parsed.worker(), parsed.payload());
    }

    @PostMapping(value = "/executions/shards/resume", produces = MediaType.APPLICATION_JSON_VALUE)
    public JobExecution resumeShardingExecution(HttpServletRequest request) {
        var parsed = decoder.authenticateAndDecode(
                request, WorkerProtocolPaths.CLIENT_EXECUTION_SHARDS_RESUME,
                ClientExecutionProtocol.ResumeShardingPayload.class);
        return clientService.resumeShardingExecution(parsed.worker(), parsed.payload());
    }

    @PostMapping(value = "/definitions/get", produces = MediaType.APPLICATION_JSON_VALUE)
    public ClientDefinitionProtocol.DefinitionLookupResponse findDefinition(HttpServletRequest request) {
        var parsed = decoder.authenticateAndDecode(
                request, WorkerProtocolPaths.CLIENT_DEFINITION_GET,
                ClientDefinitionProtocol.DefinitionKeyPayload.class);
        return clientService.findDefinition(parsed.worker(), parsed.payload());
    }

    @PostMapping(value = "/definitions/list", produces = MediaType.APPLICATION_JSON_VALUE)
    public ClientDefinitionProtocol.DefinitionListResponse listDefinitions(HttpServletRequest request) {
        var parsed = decoder.authenticateAndDecode(
                request, WorkerProtocolPaths.CLIENT_DEFINITION_LIST,
                ClientDefinitionProtocol.ListDefinitionsPayload.class);
        return clientService.listDefinitions(parsed.worker(), parsed.payload());
    }

    @PostMapping(value = "/definitions/create", produces = MediaType.APPLICATION_JSON_VALUE)
    public JobDefinition createDefinition(HttpServletRequest request) {
        var parsed = decoder.authenticateAndDecode(
                request, WorkerProtocolPaths.CLIENT_DEFINITION_CREATE, CreateJobDefinitionRequest.class);
        return clientService.createDefinition(parsed.worker(), parsed.payload());
    }

    @PostMapping(value = "/definitions/update", produces = MediaType.APPLICATION_JSON_VALUE)
    public JobDefinition updateDefinition(HttpServletRequest request) {
        var parsed = decoder.authenticateAndDecode(
                request, WorkerProtocolPaths.CLIENT_DEFINITION_UPDATE, UpdateJobDefinitionRequest.class);
        return clientService.updateDefinition(parsed.worker(), parsed.payload());
    }

    @PostMapping(value = "/definitions/save-or-update", produces = MediaType.APPLICATION_JSON_VALUE)
    public JobDefinition saveOrUpdateDefinition(HttpServletRequest request) {
        var parsed = decoder.authenticateAndDecode(
                request, WorkerProtocolPaths.CLIENT_DEFINITION_SAVE_OR_UPDATE, CreateJobDefinitionRequest.class);
        return clientService.saveOrUpdateDefinition(parsed.worker(), parsed.payload());
    }

    @PostMapping(value = "/definitions/set-enabled", produces = MediaType.APPLICATION_JSON_VALUE)
    public JobDefinition setDefinitionEnabled(HttpServletRequest request) {
        var parsed = decoder.authenticateAndDecode(
                request, WorkerProtocolPaths.CLIENT_DEFINITION_SET_ENABLED,
                ClientDefinitionProtocol.SetDefinitionEnabledPayload.class);
        return clientService.setDefinitionEnabled(parsed.worker(), parsed.payload());
    }

    @PostMapping(value = "/definitions/delete", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Void> deleteDefinition(HttpServletRequest request) {
        var parsed = decoder.authenticateAndDecode(
                request, WorkerProtocolPaths.CLIENT_DEFINITION_DELETE,
                ClientDefinitionProtocol.DefinitionKeyPayload.class);
        clientService.deleteDefinition(parsed.worker(), parsed.payload());
        return ResponseEntity.noContent().build();
    }

    @PostMapping(value = "/definitions/trigger", produces = MediaType.APPLICATION_JSON_VALUE)
    public JobExecution triggerDefinition(HttpServletRequest request) {
        var parsed = decoder.authenticateAndDecode(
                request, WorkerProtocolPaths.CLIENT_DEFINITION_TRIGGER,
                ClientDefinitionProtocol.TriggerDefinitionPayload.class);
        return clientService.triggerDefinition(parsed.worker(), parsed.payload());
    }

    @PostMapping(value = "/definitions/revisions/query", produces = MediaType.APPLICATION_JSON_VALUE)
    public ClientDefinitionProtocol.QueryRevisionsResponse queryDefinitionRevisions(HttpServletRequest request) {
        var parsed = decoder.authenticateAndDecode(
                request, WorkerProtocolPaths.CLIENT_DEFINITION_REVISIONS_QUERY,
                ClientDefinitionProtocol.QueryRevisionsPayload.class);
        return clientService.queryDefinitionRevisions(parsed.worker(), parsed.payload());
    }

    @PostMapping(value = "/definitions/revisions/get", produces = MediaType.APPLICATION_JSON_VALUE)
    public ClientDefinitionProtocol.RevisionLookupResponse findDefinitionRevision(HttpServletRequest request) {
        var parsed = decoder.authenticateAndDecode(
                request, WorkerProtocolPaths.CLIENT_DEFINITION_REVISIONS_GET,
                ClientDefinitionProtocol.GetRevisionPayload.class);
        return clientService.findDefinitionRevision(parsed.worker(), parsed.payload());
    }

    @PostMapping(value = "/definitions/revisions/list", produces = MediaType.APPLICATION_JSON_VALUE)
    public ClientDefinitionProtocol.RevisionListResponse listDefinitionRevisions(HttpServletRequest request) {
        var parsed = decoder.authenticateAndDecode(
                request, WorkerProtocolPaths.CLIENT_DEFINITION_REVISIONS_LIST,
                ClientDefinitionProtocol.DefinitionKeyPayload.class);
        return clientService.listDefinitionRevisions(parsed.worker(), parsed.payload());
    }

    @PostMapping(value = "/definitions/rollback", produces = MediaType.APPLICATION_JSON_VALUE)
    public RollbackDefinitionResult rollbackDefinition(HttpServletRequest request) {
        var parsed = decoder.authenticateAndDecode(
                request, WorkerProtocolPaths.CLIENT_DEFINITION_ROLLBACK, RollbackJobDefinitionRequest.class);
        return clientService.rollbackDefinition(parsed.worker(), parsed.payload());
    }

    @PostMapping(value = "/cron/preview", produces = MediaType.APPLICATION_JSON_VALUE)
    public CronPreviewResult previewCron(HttpServletRequest request) {
        var parsed = decoder.authenticateAndDecode(
                request, WorkerProtocolPaths.CLIENT_CRON_PREVIEW,
                ClientDefinitionProtocol.PreviewCronPayload.class);
        return clientService.previewCron(parsed.payload());
    }

    @PostMapping(value = "/worker-nodes/get", produces = MediaType.APPLICATION_JSON_VALUE)
    public ClientNodeProtocol.WorkerNodeLookupResponse findWorkerNode(HttpServletRequest request) {
        var parsed = decoder.authenticateAndDecode(
                request, WorkerProtocolPaths.CLIENT_WORKER_NODE_GET, ClientNodeProtocol.WorkerNodeIdPayload.class);
        return clientService.findWorkerNode(parsed.worker(), parsed.payload());
    }

    @PostMapping(value = "/worker-nodes/list", produces = MediaType.APPLICATION_JSON_VALUE)
    public ClientNodeProtocol.WorkerNodeListResponse listWorkerNodes(HttpServletRequest request) {
        var parsed = decoder.authenticateAndDecode(
                request, WorkerProtocolPaths.CLIENT_WORKER_NODE_LIST,
                ClientNodeProtocol.ListWorkerNodesPayload.class);
        return clientService.listWorkerNodes(parsed.worker(), parsed.payload());
    }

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
        log.error("处理 /internal/worker/client/* 请求发生未预期异常: uri={}", path, ex);
        return ResponseEntity.internalServerError()
                .contentType(MediaType.APPLICATION_JSON)
                .body(new WorkerErrorResponse(500, "INTERNAL_ERROR", "调度中心内部错误，请查看服务端日志", path));
    }
}
