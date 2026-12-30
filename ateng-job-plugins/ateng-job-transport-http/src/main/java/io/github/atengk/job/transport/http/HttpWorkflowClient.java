package io.github.atengk.job.transport.http;

import io.github.atengk.job.core.client.WorkflowClient;
import io.github.atengk.job.core.exception.JobConflictException;
import io.github.atengk.job.core.exception.JobResourceNotFoundException;
import io.github.atengk.job.core.exception.JobValidationException;
import io.github.atengk.job.core.model.CancelResult;
import io.github.atengk.job.core.model.CreateWorkflowDefinitionRequest;
import io.github.atengk.job.core.model.JobInputValidator;
import io.github.atengk.job.core.model.PageResult;
import io.github.atengk.job.core.model.RawJson;
import io.github.atengk.job.core.model.ResumeWorkflowRequest;
import io.github.atengk.job.core.model.RollbackWorkflowDefinitionRequest;
import io.github.atengk.job.core.model.RollbackWorkflowResult;
import io.github.atengk.job.core.model.TenantScope;
import io.github.atengk.job.core.model.TriggerWorkflowRequest;
import io.github.atengk.job.core.model.UpdateWorkflowDefinitionRequest;
import io.github.atengk.job.core.model.WorkflowDag;
import io.github.atengk.job.core.model.WorkflowDefinition;
import io.github.atengk.job.core.model.WorkflowDefinitionQuery;
import io.github.atengk.job.core.model.WorkflowNodeRun;
import io.github.atengk.job.core.model.WorkflowRevision;
import io.github.atengk.job.core.model.WorkflowRevisionAction;
import io.github.atengk.job.core.model.WorkflowRun;
import io.github.atengk.job.core.model.WorkflowRunDetail;
import io.github.atengk.job.core.model.WorkflowRunQuery;
import io.github.atengk.job.core.spi.JobJsonCodec;
import io.github.atengk.job.transport.http.protocol.WorkerProtocolPaths;
import io.github.atengk.job.transport.http.protocol.client.ClientWorkflowProtocol;

import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * 面向跨库业务微服务的远程 {@link WorkflowClient} 实现（零数据库连接依赖、零 Spring 强绑、零 Netty）。
 *
 * <p>与 {@link HttpJobClient} 对称共享底层纯 JDK 17 {@link WorkerHttpClient} 连接池、多中心短熔断路由器
 * （{@link HubEndpointRouter}）及独立机器鉴权（{@code NONE} / {@code STATIC_TOKEN} / {@code HMAC_SHA256}），
 * 对接 {@code ateng-job-server} 的 {@code /internal/worker/client/workflows/*} 与
 * {@code /internal/worker/client/workflow-runs/*} 端点，透明支撑跨库微服务对工作流定义、修订审计回滚、
 * 触发、运行详情查询、取消及不可变断点续跑的完整编程式管控。</p>
 *
 * <p><strong>非同事务语义声明</strong>：跨库 HTTP 模式通过单向网络调用提交至远端 {@code ateng-job-server}
 * 独立数据库，不具备本地数据库同事务原子触发语义；若网络抖动产生不确定结果，请依托稳定 {@code bizKey}
 * 幂等重试或通过 {@link #findWorkflowRun(String)} / {@link #queryWorkflowRuns(WorkflowRunQuery)} 核对状态。</p>
 *
 * @author Ateng
 * @since 2026-12-30
 */
public final class HttpWorkflowClient implements WorkflowClient {

    private final HttpPullTransportConfig config;
    private final WorkerHttpClient httpClient;
    private final JobJsonCodec jsonCodec;

    public HttpWorkflowClient(HttpPullTransportConfig config) {
        this(config, new WorkerHttpClient(Objects.requireNonNull(config, "config 不能为空")));
    }

    public HttpWorkflowClient(HttpPullTransportConfig config, WorkerHttpClient httpClient) {
        this.config = Objects.requireNonNull(config, "config 不能为空");
        this.httpClient = Objects.requireNonNull(httpClient, "httpClient 不能为空");
        this.jsonCodec = config.jsonCodec();
    }

    /**
     * 构造与同节点 {@link HttpPullTransport} 共享底层连接池与多中心熔断器的 {@link HttpWorkflowClient}。
     */
    public static HttpWorkflowClient sharingTransport(HttpPullTransport transport) {
        Objects.requireNonNull(transport, "transport 不能为空");
        return new HttpWorkflowClient(transport.config(), transport.httpClient());
    }

    public HttpPullTransportConfig config() {
        return config;
    }

    public WorkerHttpClient httpClient() {
        return httpClient;
    }

    public HubEndpointRouter router() {
        return httpClient.router();
    }

    // ===== 1. WorkflowDefinition 动态管控与 DAG 预校验 =====

    @Override
    public WorkflowDefinition createWorkflow(CreateWorkflowDefinitionRequest request) {
        Objects.requireNonNull(request, "request 不能为空");
        return requireNonNullResponse(invoke(
                WorkerProtocolPaths.CLIENT_WORKFLOW_CREATE,
                request,
                WorkflowDefinition.class,
                false), "createWorkflow");
    }

    @Override
    public WorkflowDefinition updateWorkflow(UpdateWorkflowDefinitionRequest request) {
        Objects.requireNonNull(request, "request 不能为空");
        return requireNonNullResponse(invoke(
                WorkerProtocolPaths.CLIENT_WORKFLOW_UPDATE,
                request,
                WorkflowDefinition.class,
                false), "updateWorkflow");
    }

    @Override
    public WorkflowDefinition saveOrUpdateWorkflow(CreateWorkflowDefinitionRequest request) {
        Objects.requireNonNull(request, "request 不能为空");
        return requireNonNullResponse(invoke(
                WorkerProtocolPaths.CLIENT_WORKFLOW_SAVE_OR_UPDATE,
                request,
                WorkflowDefinition.class,
                false), "saveOrUpdateWorkflow");
    }

    @Override
    public WorkflowDefinition enableWorkflow(String tenantId, String workflowKey, String updatedBy, String reason) {
        return setWorkflowEnabled(tenantId, workflowKey, true, updatedBy, reason);
    }

    @Override
    public WorkflowDefinition disableWorkflow(String tenantId, String workflowKey, String updatedBy, String reason) {
        return setWorkflowEnabled(tenantId, workflowKey, false, updatedBy, reason);
    }

    private WorkflowDefinition setWorkflowEnabled(String tenantId,
                                                  String workflowKey,
                                                  boolean enabled,
                                                  String updatedBy,
                                                  String reason) {
        String effectiveTenant = normalizeTenant(tenantId);
        String effectiveKey = requireWorkflowKey(workflowKey);
        String effectiveUpdatedBy = JobInputValidator.validateOptionalWithinLength(
                updatedBy, "updatedBy", JobInputValidator.MAX_ACTOR_LENGTH);
        String effectiveReason = JobInputValidator.validateOptionalWithinLength(
                reason, "reason", JobInputValidator.MAX_REVISION_REASON_LENGTH);
        return requireNonNullResponse(invoke(
                WorkerProtocolPaths.CLIENT_WORKFLOW_SET_ENABLED,
                new ClientWorkflowProtocol.SetWorkflowEnabledPayload(
                        effectiveTenant, effectiveKey, enabled, effectiveUpdatedBy, effectiveReason),
                WorkflowDefinition.class,
                false), enabled ? "enableWorkflow" : "disableWorkflow");
    }

    @Override
    public void deleteWorkflow(String tenantId, String workflowKey) {
        String effectiveTenant = normalizeTenant(tenantId);
        String effectiveKey = requireWorkflowKey(workflowKey);
        invoke(
                WorkerProtocolPaths.CLIENT_WORKFLOW_DELETE,
                new ClientWorkflowProtocol.WorkflowKeyPayload(effectiveTenant, effectiveKey),
                Void.class,
                false);
    }

    @Override
    public Optional<WorkflowDefinition> findWorkflow(String tenantId, String workflowKey) {
        String effectiveTenant = normalizeTenant(tenantId);
        if (workflowKey == null || workflowKey.isBlank()) {
            return Optional.empty();
        }
        String effectiveKey = requireWorkflowKey(workflowKey);
        ClientWorkflowProtocol.WorkflowLookupResponse response = invoke(
                WorkerProtocolPaths.CLIENT_WORKFLOW_GET,
                new ClientWorkflowProtocol.WorkflowKeyPayload(effectiveTenant, effectiveKey),
                ClientWorkflowProtocol.WorkflowLookupResponse.class,
                true);
        if (response == null || !response.found() || response.workflow() == null) {
            return Optional.empty();
        }
        return Optional.of(response.workflow());
    }

    @Override
    public Optional<WorkflowDefinition> findWorkflowById(String workflowId) {
        if (workflowId == null || workflowId.isBlank()) {
            return Optional.empty();
        }
        ClientWorkflowProtocol.WorkflowLookupResponse response = invoke(
                WorkerProtocolPaths.CLIENT_WORKFLOW_GET_BY_ID,
                new ClientWorkflowProtocol.WorkflowIdPayload(workflowId.trim()),
                ClientWorkflowProtocol.WorkflowLookupResponse.class,
                true);
        if (response == null || !response.found() || response.workflow() == null) {
            return Optional.empty();
        }
        return Optional.of(response.workflow());
    }

    @Override
    public List<WorkflowDefinition> listWorkflows(String tenantId) {
        String effectiveTenant = normalizeTenant(tenantId);
        ClientWorkflowProtocol.WorkflowListResponse response = invoke(
                WorkerProtocolPaths.CLIENT_WORKFLOW_LIST,
                new ClientWorkflowProtocol.ListWorkflowsPayload(effectiveTenant, false),
                ClientWorkflowProtocol.WorkflowListResponse.class,
                true);
        return response == null ? List.of() : response.workflows();
    }

    @Override
    public List<WorkflowDefinition> listAllWorkflows() {
        ClientWorkflowProtocol.WorkflowListResponse response = invoke(
                WorkerProtocolPaths.CLIENT_WORKFLOW_LIST,
                new ClientWorkflowProtocol.ListWorkflowsPayload(null, true),
                ClientWorkflowProtocol.WorkflowListResponse.class,
                true);
        return response == null ? List.of() : response.workflows();
    }

    @Override
    public PageResult<WorkflowDefinition> queryWorkflows(WorkflowDefinitionQuery query) {
        Objects.requireNonNull(query, "query 不能为空");
        ClientWorkflowProtocol.QueryWorkflowsResponse response = invoke(
                WorkerProtocolPaths.CLIENT_WORKFLOW_QUERY,
                new ClientWorkflowProtocol.QueryWorkflowsPayload(
                        query.tenantId(), query.keyword(), query.triggerType(),
                        query.enabled(), query.page(), query.size()),
                ClientWorkflowProtocol.QueryWorkflowsResponse.class,
                true);
        if (response == null) {
            return PageResult.empty(query.page(), query.size());
        }
        return new PageResult<>(response.page(), response.size(), response.total(), response.items());
    }

    @Override
    public WorkflowDag validateDag(String tenantId, String dagJson) {
        String effectiveTenant = normalizeTenant(tenantId);
        return requireNonNullResponse(invoke(
                WorkerProtocolPaths.CLIENT_WORKFLOW_VALIDATE_DAG,
                new ClientWorkflowProtocol.ValidateDagPayload(effectiveTenant, dagJson),
                WorkflowDag.class,
                true), "validateDag");
    }

    // ===== 2. WorkflowRevision Append-Only 审计查询与追加式回滚 =====

    @Override
    public PageResult<WorkflowRevision> queryWorkflowRevisions(String tenantId,
                                                               String workflowKey,
                                                               WorkflowRevisionAction action,
                                                               int page,
                                                               int size) {
        String effectiveTenant = normalizeTenant(tenantId);
        String effectiveKey = requireWorkflowKey(workflowKey);
        ClientWorkflowProtocol.QueryWorkflowRevisionsResponse response = invoke(
                WorkerProtocolPaths.CLIENT_WORKFLOW_REVISIONS_QUERY,
                new ClientWorkflowProtocol.QueryWorkflowRevisionsPayload(
                        effectiveTenant, effectiveKey, action, page, size),
                ClientWorkflowProtocol.QueryWorkflowRevisionsResponse.class,
                true);
        if (response == null) {
            return PageResult.empty(page <= 0 ? 1 : page, size <= 0 ? 20 : size);
        }
        return new PageResult<>(response.page(), response.size(), response.total(), response.items());
    }

    @Override
    public Optional<WorkflowRevision> findWorkflowRevision(String tenantId, String workflowKey, long revisionNo) {
        if (revisionNo < 1L) {
            return Optional.empty();
        }
        String effectiveTenant = normalizeTenant(tenantId);
        String effectiveKey = requireWorkflowKey(workflowKey);
        ClientWorkflowProtocol.WorkflowRevisionLookupResponse response = invoke(
                WorkerProtocolPaths.CLIENT_WORKFLOW_REVISIONS_GET,
                new ClientWorkflowProtocol.GetWorkflowRevisionPayload(effectiveTenant, effectiveKey, revisionNo),
                ClientWorkflowProtocol.WorkflowRevisionLookupResponse.class,
                true);
        if (response == null || !response.found() || response.revision() == null) {
            return Optional.empty();
        }
        return Optional.of(response.revision());
    }

    @Override
    public List<WorkflowRevision> listWorkflowRevisions(String tenantId, String workflowKey) {
        String effectiveTenant = normalizeTenant(tenantId);
        String effectiveKey = requireWorkflowKey(workflowKey);
        ClientWorkflowProtocol.WorkflowRevisionListResponse response = invoke(
                WorkerProtocolPaths.CLIENT_WORKFLOW_REVISIONS_LIST,
                new ClientWorkflowProtocol.WorkflowKeyPayload(effectiveTenant, effectiveKey),
                ClientWorkflowProtocol.WorkflowRevisionListResponse.class,
                true);
        return response == null ? List.of() : response.revisions();
    }

    @Override
    public RollbackWorkflowResult rollbackWorkflow(RollbackWorkflowDefinitionRequest request) {
        Objects.requireNonNull(request, "request 不能为空");
        return requireNonNullResponse(invoke(
                WorkerProtocolPaths.CLIENT_WORKFLOW_ROLLBACK,
                request,
                RollbackWorkflowResult.class,
                false), "rollbackWorkflow");
    }

    // ===== 3. WorkflowRun 触发、追踪、取消与不可变断点续跑 =====

    @Override
    public String triggerWorkflow(TriggerWorkflowRequest request) {
        Objects.requireNonNull(request, "request 不能为空");
        boolean inputSpecified = request.input() != null;
        String inputJson = serializeInput(request.input());
        Long delayMs = toDelayMillis(request.delay());
        ClientWorkflowProtocol.TriggerWorkflowPayload payload = new ClientWorkflowProtocol.TriggerWorkflowPayload(
                request.tenantId(),
                request.workflowKey(),
                inputJson,
                inputSpecified,
                request.scheduledAt(),
                delayMs,
                request.bizKey(),
                request.conflictPolicy(),
                request.triggerSource(),
                request.triggeredBy()
        );
        try {
            ClientWorkflowProtocol.TriggerWorkflowResponse response = invoke(
                    WorkerProtocolPaths.CLIENT_WORKFLOW_TRIGGER,
                    payload,
                    ClientWorkflowProtocol.TriggerWorkflowResponse.class,
                    false);
            if (response == null || response.runId() == null || response.runId().isBlank()) {
                throw new HttpTransportException(500, "INVALID_RESPONSE", "中心未返回有效的 runId");
            }
            return response.runId();
        } catch (HttpTransportException ex) {
            throw wrapNonTransactionalGuidanceIfNeeded(ex, "triggerWorkflow");
        }
    }

    @Override
    public Optional<WorkflowRun> findWorkflowRun(String runId) {
        if (runId == null || runId.isBlank()) {
            return Optional.empty();
        }
        ClientWorkflowProtocol.WorkflowRunLookupResponse response = invoke(
                WorkerProtocolPaths.CLIENT_WORKFLOW_RUN_GET,
                new ClientWorkflowProtocol.WorkflowRunIdPayload(runId.trim()),
                ClientWorkflowProtocol.WorkflowRunLookupResponse.class,
                true);
        if (response == null || !response.found() || response.run() == null) {
            return Optional.empty();
        }
        return Optional.of(response.run());
    }

    @Override
    public Optional<WorkflowRunDetail> findWorkflowRunDetail(String runId) {
        if (runId == null || runId.isBlank()) {
            return Optional.empty();
        }
        ClientWorkflowProtocol.WorkflowRunDetailLookupResponse response = invoke(
                WorkerProtocolPaths.CLIENT_WORKFLOW_RUN_DETAIL,
                new ClientWorkflowProtocol.WorkflowRunIdPayload(runId.trim()),
                ClientWorkflowProtocol.WorkflowRunDetailLookupResponse.class,
                true);
        if (response == null || !response.found() || response.detail() == null) {
            return Optional.empty();
        }
        return Optional.of(response.detail());
    }

    @Override
    public List<WorkflowNodeRun> listWorkflowNodeRuns(String runId) {
        if (runId == null || runId.isBlank()) {
            return List.of();
        }
        ClientWorkflowProtocol.WorkflowNodeRunListResponse response = invoke(
                WorkerProtocolPaths.CLIENT_WORKFLOW_RUN_NODES,
                new ClientWorkflowProtocol.WorkflowRunIdPayload(runId.trim()),
                ClientWorkflowProtocol.WorkflowNodeRunListResponse.class,
                true);
        return response == null ? List.of() : response.nodes();
    }

    @Override
    public PageResult<WorkflowRun> queryWorkflowRuns(WorkflowRunQuery query) {
        Objects.requireNonNull(query, "query 不能为空");
        ClientWorkflowProtocol.QueryWorkflowRunsResponse response = invoke(
                WorkerProtocolPaths.CLIENT_WORKFLOW_RUN_QUERY,
                new ClientWorkflowProtocol.QueryWorkflowRunsPayload(
                        query.tenantId(), query.workflowKey(), query.status(),
                        query.bizKey(), query.page(), query.size()),
                ClientWorkflowProtocol.QueryWorkflowRunsResponse.class,
                true);
        if (response == null) {
            return PageResult.empty(query.page(), query.size());
        }
        return new PageResult<>(response.page(), response.size(), response.total(), response.items());
    }

    @Override
    public CancelResult cancelWorkflowRun(String runId) {
        if (runId == null || runId.isBlank()) {
            return CancelResult.NOT_FOUND;
        }
        ClientWorkflowProtocol.CancelWorkflowRunResponse response = invoke(
                WorkerProtocolPaths.CLIENT_WORKFLOW_RUN_CANCEL,
                new ClientWorkflowProtocol.WorkflowRunIdPayload(runId.trim()),
                ClientWorkflowProtocol.CancelWorkflowRunResponse.class,
                false);
        return response == null || response.result() == null ? CancelResult.NOT_FOUND : response.result();
    }

    @Override
    public CancelResult cancelWorkflowRunByBizKey(String tenantId, String workflowKey, String bizKey) {
        String effectiveTenant = normalizeTenant(tenantId);
        if (workflowKey == null || workflowKey.isBlank() || bizKey == null || bizKey.isBlank()) {
            return CancelResult.NOT_FOUND;
        }
        String effectiveKey = requireWorkflowKey(workflowKey);
        JobInputValidator.requireWithinLength(bizKey, "bizKey", JobInputValidator.MAX_BIZ_KEY_LENGTH);
        ClientWorkflowProtocol.CancelWorkflowRunResponse response = invoke(
                WorkerProtocolPaths.CLIENT_WORKFLOW_RUN_CANCEL_BY_BIZ_KEY,
                new ClientWorkflowProtocol.CancelWorkflowRunByBizKeyPayload(
                        effectiveTenant, effectiveKey, bizKey.trim()),
                ClientWorkflowProtocol.CancelWorkflowRunResponse.class,
                false);
        return response == null || response.result() == null ? CancelResult.NOT_FOUND : response.result();
    }

    @Override
    public WorkflowRun resumeWorkflowRun(ResumeWorkflowRequest request) {
        Objects.requireNonNull(request, "request 不能为空");
        String inputJson = request.inputOverridden() ? serializeInput(request.input()) : null;
        Long delayMs = toDelayMillis(request.delay());
        ClientWorkflowProtocol.ResumeWorkflowPayload payload = new ClientWorkflowProtocol.ResumeWorkflowPayload(
                request.runId(),
                request.fromNodeIds(),
                inputJson,
                request.inputOverridden(),
                request.scheduledAt(),
                delayMs,
                request.bizKey(),
                request.triggeredBy()
        );
        try {
            return requireNonNullResponse(invoke(
                    WorkerProtocolPaths.CLIENT_WORKFLOW_RUN_RESUME,
                    payload,
                    WorkflowRun.class,
                    false), "resumeWorkflowRun");
        } catch (HttpTransportException ex) {
            throw wrapNonTransactionalGuidanceIfNeeded(ex, "resumeWorkflowRun");
        }
    }

    // ===== 4. 统一远程调用与领域异常还原 =====

    private <R> R invoke(String canonicalPath,
                         Object payload,
                         Class<R> responseType,
                         boolean retryable) {
        try {
            return httpClient.postJson(
                    canonicalPath,
                    config.defaultWorkerGroup(),
                    payload,
                    responseType,
                    config.requestTimeout(),
                    retryable,
                    false,
                    null,
                    retryable);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new HttpTransportException(0, "INTERRUPTED", "远程 WorkflowClient 请求被中断: " + canonicalPath, ex);
        } catch (HttpTransportException ex) {
            throw translateDomainException(ex);
        }
    }

    private static RuntimeException translateDomainException(HttpTransportException ex) {
        int status = ex.httpStatus();
        if (status == 400) {
            return new JobValidationException(ex.errorCode(), ex.getMessage(), ex);
        }
        if (status == 404) {
            return new JobResourceNotFoundException(ex.getMessage(), ex);
        }
        if (status == 409) {
            return new JobConflictException(ex.errorCode(), ex.getMessage(), ex);
        }
        return ex;
    }

    private static HttpTransportException wrapNonTransactionalGuidanceIfNeeded(
            HttpTransportException ex, String operation) {
        if (ex.isRetryable()) {
            return new HttpTransportException(
                    ex.httpStatus(),
                    ex.errorCode(),
                    ex.getMessage() + "（跨库远程 " + operation + " 属于显式非同事务调用，不具备本地数据库事务回滚语义；"
                            + "若调度中心可能已落盘，请使用稳定 bizKey 幂等重试或通过 queryWorkflowRuns 核对状态）",
                    ex);
        }
        return ex;
    }

    private String serializeInput(Object input) {
        if (input == null) {
            return null;
        }
        if (input instanceof RawJson rawJson) {
            return JobInputValidator.validateJsonPayload(
                    jsonCodec, rawJson.json(), "input", JobValidationException.CODE_INVALID_JSON, false);
        }
        String json = jsonCodec.toJson(input);
        JobInputValidator.requireWithinLength(json, "input", JobInputValidator.MAX_JSON_PAYLOAD_LENGTH);
        return json;
    }

    private static Long toDelayMillis(Duration delay) {
        if (delay == null) {
            return null;
        }
        try {
            return delay.toMillis();
        } catch (ArithmeticException ex) {
            throw new JobValidationException(
                    JobValidationException.CODE_INVALID_ARGUMENT, "delay 超出毫秒表示范围: " + delay, ex);
        }
    }

    private static String normalizeTenant(String tenantId) {
        return JobInputValidator.defaultOrWithinLength(
                tenantId, TenantScope.DEFAULT_ID, "tenantId", JobInputValidator.MAX_TENANT_ID_LENGTH);
    }

    private static String requireWorkflowKey(String workflowKey) {
        return JobInputValidator.requireNonBlankWithinLength(
                workflowKey, "workflowKey", JobInputValidator.MAX_WORKFLOW_KEY_LENGTH);
    }

    private static <R> R requireNonNullResponse(R response, String operation) {
        if (response == null) {
            throw new HttpTransportException(500, "INVALID_RESPONSE", "中心响应体为空: " + operation);
        }
        return response;
    }
}
