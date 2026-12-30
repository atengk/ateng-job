package io.github.atengk.job.transport.http;

import io.github.atengk.job.core.client.JobClient;
import io.github.atengk.job.core.exception.JobConflictException;
import io.github.atengk.job.core.exception.JobResourceNotFoundException;
import io.github.atengk.job.core.exception.JobValidationException;
import io.github.atengk.job.core.model.CancelResult;
import io.github.atengk.job.core.model.CreateExclusionCalendarRequest;
import io.github.atengk.job.core.model.CreateJobDefinitionRequest;
import io.github.atengk.job.core.model.CronPreviewResult;
import io.github.atengk.job.core.model.DefinitionRevision;
import io.github.atengk.job.core.model.DefinitionRevisionAction;
import io.github.atengk.job.core.model.EnqueueRequest;
import io.github.atengk.job.core.model.ExclusionCalendar;
import io.github.atengk.job.core.model.ExecutionLogEntry;
import io.github.atengk.job.core.model.JobDefinition;
import io.github.atengk.job.core.model.JobExecution;
import io.github.atengk.job.core.model.JobInputValidator;
import io.github.atengk.job.core.model.PageResult;
import io.github.atengk.job.core.model.RawJson;
import io.github.atengk.job.core.model.RerunJobRequest;
import io.github.atengk.job.core.model.ResumeShardingRequest;
import io.github.atengk.job.core.model.RollbackDefinitionResult;
import io.github.atengk.job.core.model.RollbackJobDefinitionRequest;
import io.github.atengk.job.core.model.ShardExecutionPage;
import io.github.atengk.job.core.model.ShardExecutionQuery;
import io.github.atengk.job.core.model.TenantScope;
import io.github.atengk.job.core.model.TriggerJobRequest;
import io.github.atengk.job.core.model.UpdateExclusionCalendarRequest;
import io.github.atengk.job.core.model.UpdateJobDefinitionRequest;
import io.github.atengk.job.core.model.WorkerNodeInfo;
import io.github.atengk.job.core.spi.JobJsonCodec;
import io.github.atengk.job.core.spi.LogTailListener;
import io.github.atengk.job.core.spi.TraceContextProvider;
import io.github.atengk.job.transport.http.protocol.WorkerProtocolPaths;
import io.github.atengk.job.transport.http.protocol.client.ClientDefinitionProtocol;
import io.github.atengk.job.transport.http.protocol.client.ClientExecutionProtocol;
import io.github.atengk.job.transport.http.protocol.client.ClientNodeProtocol;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.time.ZoneId;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * 面向跨库业务微服务的远程 {@link JobClient} 实现（零数据库连接依赖、零 Spring 强绑、零 Netty）。
 *
 * <p>通过与 {@link HttpPullTransport} 共享的纯 JDK 17 {@link WorkerHttpClient} 连接池、多中心短熔断路由器
 * （{@link HubEndpointRouter}）及独立机器鉴权（{@code NONE} / {@code STATIC_TOKEN} / {@code HMAC_SHA256}），
 * 对接 {@code ateng-job-server} 的 {@code /internal/worker/client/*} 端点，使业务代码以完全一致的
 * {@link JobClient} 接口完成远程任务入队、取消、快照/日志查询、动态定义 CRUD/启停/删除、手动触发、
 * 不可变人工重跑、变更修订回滚与 6 位 Cron 预演。</p>
 *
 * <p><strong>非同事务语义声明</strong>：跨库 HTTP 模式通过单向网络调用提交至远端 {@code ateng-job-server}
 * 独立数据库，<strong>不具备本地数据库同事务原子入队（{@code TransactionalEnqueue}）语义</strong>。
 * 若业务需要避免双写不一致，请在同库模式下使用嵌入式 {@code ateng-job-spring-boot-starter}，或在业务本地事务
 * 提交后回调中搭配稳定 {@code bizKey} 执行幂等入队与补偿核对。</p>
 *
 * @author Ateng
 * @since 2026-12-29
 */
public final class HttpJobClient implements JobClient {

    private static final Logger log = LoggerFactory.getLogger(HttpJobClient.class);

    private final HttpPullTransportConfig config;
    private final WorkerHttpClient httpClient;
    private final JobJsonCodec jsonCodec;
    private final TraceContextProvider traceContextProvider;

    public HttpJobClient(HttpPullTransportConfig config) {
        this(config, new WorkerHttpClient(Objects.requireNonNull(config, "config 不能为空")),
                TraceContextProvider.noop());
    }

    public HttpJobClient(HttpPullTransportConfig config, WorkerHttpClient httpClient) {
        this(config, httpClient, TraceContextProvider.noop());
    }

    public HttpJobClient(HttpPullTransportConfig config,
                         WorkerHttpClient httpClient,
                         TraceContextProvider traceContextProvider) {
        this.config = Objects.requireNonNull(config, "config 不能为空");
        this.httpClient = Objects.requireNonNull(httpClient, "httpClient 不能为空");
        this.jsonCodec = config.jsonCodec();
        this.traceContextProvider = traceContextProvider != null
                ? traceContextProvider
                : TraceContextProvider.noop();
    }

    /**
     * 构造与同节点 {@link HttpPullTransport} 共享底层连接池与多中心熔断器的 {@link HttpJobClient}。
     */
    public static HttpJobClient sharingTransport(HttpPullTransport transport) {
        return sharingTransport(transport, TraceContextProvider.noop());
    }

    /**
     * 构造与同节点 {@link HttpPullTransport} 共享底层连接池与多中心熔断器、并支持 W3C 链路透传的 {@link HttpJobClient}。
     */
    public static HttpJobClient sharingTransport(HttpPullTransport transport,
                                                 TraceContextProvider traceContextProvider) {
        Objects.requireNonNull(transport, "transport 不能为空");
        return new HttpJobClient(transport.config(), transport.httpClient(), traceContextProvider);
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

    // ===== 1. 任务入队、取消与执行态查询 =====

    /**
     * 通过跨库 HTTP 向远端 {@code ateng-job-server} 提交一次<strong>非同事务</strong>任务执行。
     *
     * <p>注意：跨库模式不参与调用方本地数据库事务（无 {@code TransactionalEnqueue} 语义）；
     * 若发生网络超时或连接中断，请依托稳定 {@code bizKey} 执行幂等重试或查询补偿。</p>
     */
    @Override
    public String enqueue(EnqueueRequest request) {
        Objects.requireNonNull(request, "request 不能为空");
        boolean paramsSpecified = request.params() != null;
        String paramsJson = serializeParams(request.params());
        Long delayMs = toDelayMillis(request.delay());
        String traceParent = resolveTraceParent(request.traceParent());
        ClientExecutionProtocol.EnqueuePayload payload = new ClientExecutionProtocol.EnqueuePayload(
                request.tenantId(),
                request.definitionKey(),
                paramsJson,
                paramsSpecified,
                request.scheduledAt(),
                delayMs,
                request.bizKey(),
                request.triggeredBy(),
                request.triggerSource(),
                request.conflictPolicy(),
                traceParent
        );
        try {
            ClientExecutionProtocol.EnqueueResponse response = invoke(
                    WorkerProtocolPaths.CLIENT_ENQUEUE,
                    config.defaultWorkerGroup(),
                    payload,
                    ClientExecutionProtocol.EnqueueResponse.class,
                    false);
            if (response == null || response.executionId() == null || response.executionId().isBlank()) {
                throw new HttpTransportException(500, "INVALID_RESPONSE", "中心未返回有效的 executionId");
            }
            return response.executionId();
        } catch (HttpTransportException ex) {
            throw wrapNonTransactionalGuidanceIfNeeded(ex, "enqueue");
        }
    }

    @Override
    public CancelResult cancelByBizKey(String tenantId, String definitionKey, String bizKey) {
        String effectiveKey = JobInputValidator.requireNonBlankWithinLength(
                definitionKey, "definitionKey", JobInputValidator.MAX_DEFINITION_KEY_LENGTH);
        String effectiveTenant = JobInputValidator.defaultOrWithinLength(
                tenantId, TenantScope.DEFAULT_ID, "tenantId", JobInputValidator.MAX_TENANT_ID_LENGTH);
        JobInputValidator.requireWithinLength(bizKey, "bizKey", JobInputValidator.MAX_BIZ_KEY_LENGTH);
        ClientExecutionProtocol.CancelResponse response = invoke(
                WorkerProtocolPaths.CLIENT_CANCEL_BY_BIZ_KEY,
                config.defaultWorkerGroup(),
                new ClientExecutionProtocol.CancelByBizKeyPayload(effectiveTenant, effectiveKey, bizKey),
                ClientExecutionProtocol.CancelResponse.class,
                false);
        return response == null || response.result() == null ? CancelResult.NOT_FOUND : response.result();
    }

    @Override
    public CancelResult cancelById(String executionId) {
        if (executionId == null || executionId.isBlank()) {
            return CancelResult.NOT_FOUND;
        }
        ClientExecutionProtocol.CancelResponse response = invoke(
                WorkerProtocolPaths.CLIENT_CANCEL_BY_ID,
                config.defaultWorkerGroup(),
                new ClientExecutionProtocol.CancelByIdPayload(executionId.trim()),
                ClientExecutionProtocol.CancelResponse.class,
                false);
        return response == null || response.result() == null ? CancelResult.NOT_FOUND : response.result();
    }

    @Override
    public Optional<JobExecution> findExecution(String executionId) {
        if (executionId == null || executionId.isBlank()) {
            return Optional.empty();
        }
        ClientExecutionProtocol.ExecutionLookupResponse response = invoke(
                WorkerProtocolPaths.CLIENT_EXECUTION_GET,
                config.defaultWorkerGroup(),
                new ClientExecutionProtocol.ExecutionIdPayload(executionId.trim()),
                ClientExecutionProtocol.ExecutionLookupResponse.class,
                true);
        if (response == null || !response.found() || response.execution() == null) {
            return Optional.empty();
        }
        return Optional.of(response.execution());
    }

    @Override
    public boolean isExecutionActive(String executionId) {
        if (executionId == null || executionId.isBlank()) {
            return false;
        }
        ClientExecutionProtocol.ExecutionActiveResponse response = invoke(
                WorkerProtocolPaths.CLIENT_EXECUTION_ACTIVE,
                config.defaultWorkerGroup(),
                new ClientExecutionProtocol.ExecutionIdPayload(executionId.trim()),
                ClientExecutionProtocol.ExecutionActiveResponse.class,
                true);
        return response != null && response.active();
    }

    @Override
    public List<ExecutionLogEntry> queryLogs(String executionId, int attempt, long afterSeq, int limit) {
        if (executionId == null || executionId.isBlank() || limit <= 0) {
            return List.of();
        }
        ClientExecutionProtocol.QueryLogsResponse response = invoke(
                WorkerProtocolPaths.CLIENT_EXECUTION_LOGS,
                config.defaultWorkerGroup(),
                new ClientExecutionProtocol.QueryLogsPayload(executionId.trim(), attempt, afterSeq, limit),
                ClientExecutionProtocol.QueryLogsResponse.class,
                true);
        return response == null ? List.of() : response.entries();
    }

    @Override
    public AutoCloseable tailLogs(String executionId, int lastAttempt, long lastSeq, LogTailListener listener) {
        throw new UnsupportedOperationException(
                "跨库 HttpJobClient 不支持直连底层 JobLogStore 的实时 tailLogs；"
                        + "请通过控制台 SSE 接口（/ateng-job/api/v1/executions/{id}/logs/stream）或 queryLogs 游标轮询查看日志");
    }

    @Override
    public List<JobExecution> findExecutionsByDefinition(String tenantId, String definitionKey, int limit) {
        String effectiveTenant = JobInputValidator.defaultOrWithinLength(
                tenantId, TenantScope.DEFAULT_ID, "tenantId", JobInputValidator.MAX_TENANT_ID_LENGTH);
        String effectiveKey = JobInputValidator.requireNonBlankWithinLength(
                definitionKey, "definitionKey", JobInputValidator.MAX_DEFINITION_KEY_LENGTH);
        if (limit <= 0) {
            return List.of();
        }
        ClientExecutionProtocol.ExecutionListResponse response = invoke(
                WorkerProtocolPaths.CLIENT_EXECUTION_BY_DEFINITION,
                config.defaultWorkerGroup(),
                new ClientExecutionProtocol.FindExecutionsByDefinitionPayload(effectiveTenant, effectiveKey, limit),
                ClientExecutionProtocol.ExecutionListResponse.class,
                true);
        return response == null ? List.of() : response.executions();
    }

    @Override
    public List<JobExecution> findChildExecutions(String parentExecutionId) {
        if (parentExecutionId == null || parentExecutionId.isBlank()) {
            return List.of();
        }
        ClientExecutionProtocol.ExecutionListResponse response = invoke(
                WorkerProtocolPaths.CLIENT_EXECUTION_CHILDREN,
                config.defaultWorkerGroup(),
                new ClientExecutionProtocol.ExecutionIdPayload(parentExecutionId.trim()),
                ClientExecutionProtocol.ExecutionListResponse.class,
                true);
        return response == null ? List.of() : response.executions();
    }

    // ===== 2. 动态 JobDefinition 管控、审计回滚、手动触发、重跑与 Cron 预演 =====

    @Override
    public Optional<JobDefinition> findDefinition(String tenantId, String definitionKey) {
        String effectiveTenant = JobInputValidator.defaultOrWithinLength(
                tenantId, TenantScope.DEFAULT_ID, "tenantId", JobInputValidator.MAX_TENANT_ID_LENGTH);
        String effectiveKey = JobInputValidator.requireNonBlankWithinLength(
                definitionKey, "definitionKey", JobInputValidator.MAX_DEFINITION_KEY_LENGTH);
        ClientDefinitionProtocol.DefinitionLookupResponse response = invoke(
                WorkerProtocolPaths.CLIENT_DEFINITION_GET,
                config.defaultWorkerGroup(),
                new ClientDefinitionProtocol.DefinitionKeyPayload(effectiveTenant, effectiveKey),
                ClientDefinitionProtocol.DefinitionLookupResponse.class,
                true);
        if (response == null || !response.found() || response.definition() == null) {
            return Optional.empty();
        }
        return Optional.of(response.definition());
    }

    @Override
    public List<JobDefinition> listDefinitions(String tenantId) {
        String effectiveTenant = JobInputValidator.defaultOrWithinLength(
                tenantId, TenantScope.DEFAULT_ID, "tenantId", JobInputValidator.MAX_TENANT_ID_LENGTH);
        ClientDefinitionProtocol.DefinitionListResponse response = invoke(
                WorkerProtocolPaths.CLIENT_DEFINITION_LIST,
                config.defaultWorkerGroup(),
                new ClientDefinitionProtocol.ListDefinitionsPayload(effectiveTenant, false),
                ClientDefinitionProtocol.DefinitionListResponse.class,
                true);
        return response == null ? List.of() : response.definitions();
    }

    @Override
    public List<JobDefinition> listAllDefinitions() {
        ClientDefinitionProtocol.DefinitionListResponse response = invoke(
                WorkerProtocolPaths.CLIENT_DEFINITION_LIST,
                config.defaultWorkerGroup(),
                new ClientDefinitionProtocol.ListDefinitionsPayload(null, true),
                ClientDefinitionProtocol.DefinitionListResponse.class,
                true);
        return response == null ? List.of() : response.definitions();
    }

    @Override
    public JobDefinition createDefinition(CreateJobDefinitionRequest request) {
        Objects.requireNonNull(request, "request 不能为空");
        return requireNonNullResponse(invoke(
                WorkerProtocolPaths.CLIENT_DEFINITION_CREATE,
                resolveRequestWorkerGroup(request.workerGroup()),
                request,
                JobDefinition.class,
                false), "createDefinition");
    }

    @Override
    public JobDefinition updateDefinition(UpdateJobDefinitionRequest request) {
        Objects.requireNonNull(request, "request 不能为空");
        return requireNonNullResponse(invoke(
                WorkerProtocolPaths.CLIENT_DEFINITION_UPDATE,
                resolveRequestWorkerGroup(request.workerGroup()),
                request,
                JobDefinition.class,
                false), "updateDefinition");
    }

    @Override
    public JobDefinition saveOrUpdateDefinition(CreateJobDefinitionRequest request) {
        Objects.requireNonNull(request, "request 不能为空");
        return requireNonNullResponse(invoke(
                WorkerProtocolPaths.CLIENT_DEFINITION_SAVE_OR_UPDATE,
                resolveRequestWorkerGroup(request.workerGroup()),
                request,
                JobDefinition.class,
                false), "saveOrUpdateDefinition");
    }

    @Override
    public JobDefinition enableDefinition(String tenantId, String definitionKey, String updatedBy) {
        return setDefinitionEnabled(tenantId, definitionKey, true, updatedBy, null);
    }

    @Override
    public JobDefinition enableDefinition(String tenantId, String definitionKey, String updatedBy, String reason) {
        return setDefinitionEnabled(tenantId, definitionKey, true, updatedBy, reason);
    }

    @Override
    public JobDefinition disableDefinition(String tenantId, String definitionKey, String updatedBy) {
        return setDefinitionEnabled(tenantId, definitionKey, false, updatedBy, null);
    }

    @Override
    public JobDefinition disableDefinition(String tenantId, String definitionKey, String updatedBy, String reason) {
        return setDefinitionEnabled(tenantId, definitionKey, false, updatedBy, reason);
    }

    private JobDefinition setDefinitionEnabled(String tenantId,
                                               String definitionKey,
                                               boolean enabled,
                                               String updatedBy,
                                               String reason) {
        String effectiveTenant = JobInputValidator.defaultOrWithinLength(
                tenantId, TenantScope.DEFAULT_ID, "tenantId", JobInputValidator.MAX_TENANT_ID_LENGTH);
        String effectiveKey = JobInputValidator.requireNonBlankWithinLength(
                definitionKey, "definitionKey", JobInputValidator.MAX_DEFINITION_KEY_LENGTH);
        String effectiveUpdatedBy = JobInputValidator.validateOptionalWithinLength(
                updatedBy, "updatedBy", JobInputValidator.MAX_ACTOR_LENGTH);
        String effectiveReason = JobInputValidator.validateOptionalWithinLength(
                reason, "reason", JobInputValidator.MAX_REVISION_REASON_LENGTH);
        return requireNonNullResponse(invoke(
                WorkerProtocolPaths.CLIENT_DEFINITION_SET_ENABLED,
                config.defaultWorkerGroup(),
                new ClientDefinitionProtocol.SetDefinitionEnabledPayload(
                        effectiveTenant, effectiveKey, enabled, effectiveUpdatedBy, effectiveReason),
                JobDefinition.class,
                false), enabled ? "enableDefinition" : "disableDefinition");
    }

    @Override
    public void deleteDefinition(String tenantId, String definitionKey) {
        String effectiveTenant = JobInputValidator.defaultOrWithinLength(
                tenantId, TenantScope.DEFAULT_ID, "tenantId", JobInputValidator.MAX_TENANT_ID_LENGTH);
        String effectiveKey = JobInputValidator.requireNonBlankWithinLength(
                definitionKey, "definitionKey", JobInputValidator.MAX_DEFINITION_KEY_LENGTH);
        invoke(
                WorkerProtocolPaths.CLIENT_DEFINITION_DELETE,
                config.defaultWorkerGroup(),
                new ClientDefinitionProtocol.DefinitionKeyPayload(effectiveTenant, effectiveKey),
                Void.class,
                false);
    }

    @Override
    public JobExecution triggerDefinition(TriggerJobRequest request) {
        Objects.requireNonNull(request, "request 不能为空");
        boolean paramsSpecified = request.params() != null;
        String paramsJson = serializeParams(request.params());
        Long delayMs = toDelayMillis(request.delay());
        String traceParent = resolveTraceParent(request.traceParent());
        ClientDefinitionProtocol.TriggerDefinitionPayload payload =
                new ClientDefinitionProtocol.TriggerDefinitionPayload(
                        request.tenantId(),
                        request.definitionKey(),
                        paramsJson,
                        paramsSpecified,
                        request.scheduledAt(),
                        delayMs,
                        request.bizKey(),
                        request.triggeredBy(),
                        request.conflictPolicy(),
                        traceParent
                );
        try {
            return requireNonNullResponse(invoke(
                    WorkerProtocolPaths.CLIENT_DEFINITION_TRIGGER,
                    config.defaultWorkerGroup(),
                    payload,
                    JobExecution.class,
                    false), "triggerDefinition");
        } catch (HttpTransportException ex) {
            throw wrapNonTransactionalGuidanceIfNeeded(ex, "triggerDefinition");
        }
    }

    @Override
    public JobExecution rerunExecution(RerunJobRequest request) {
        Objects.requireNonNull(request, "request 不能为空");
        boolean paramsSpecified = request.params() != null;
        String paramsJson = serializeParams(request.params());
        Long delayMs = toDelayMillis(request.delay());
        String traceParent = resolveTraceParent(request.traceParent());
        ClientExecutionProtocol.RerunExecutionPayload payload =
                new ClientExecutionProtocol.RerunExecutionPayload(
                        request.executionId(),
                        paramsJson,
                        paramsSpecified,
                        request.scheduledAt(),
                        delayMs,
                        request.bizKey(),
                        request.triggeredBy(),
                        traceParent
                );
        try {
            return requireNonNullResponse(invoke(
                    WorkerProtocolPaths.CLIENT_EXECUTION_RERUN,
                    config.defaultWorkerGroup(),
                    payload,
                    JobExecution.class,
                    false), "rerunExecution");
        } catch (HttpTransportException ex) {
            throw wrapNonTransactionalGuidanceIfNeeded(ex, "rerunExecution");
        }
    }

    @Override
    public JobExecution resumeShardingExecution(ResumeShardingRequest request) {
        Objects.requireNonNull(request, "request 不能为空");
        Long delayMs = toDelayMillis(request.delay());
        String traceParent = resolveTraceParent(request.traceParent());
        ClientExecutionProtocol.ResumeShardingPayload payload =
                new ClientExecutionProtocol.ResumeShardingPayload(
                        request.parentExecutionId(),
                        request.scheduledAt(),
                        delayMs,
                        request.bizKey(),
                        request.triggeredBy(),
                        traceParent
                );
        try {
            return requireNonNullResponse(invoke(
                    WorkerProtocolPaths.CLIENT_EXECUTION_SHARDS_RESUME,
                    config.defaultWorkerGroup(),
                    payload,
                    JobExecution.class,
                    false), "resumeShardingExecution");
        } catch (HttpTransportException ex) {
            throw wrapNonTransactionalGuidanceIfNeeded(ex, "resumeShardingExecution");
        }
    }

    @Override
    public ShardExecutionPage findShardExecutions(ShardExecutionQuery query) {
        Objects.requireNonNull(query, "query 不能为空");
        ClientExecutionProtocol.QueryShardsResponse response = requireNonNullResponse(invoke(
                WorkerProtocolPaths.CLIENT_EXECUTION_SHARDS_QUERY,
                config.defaultWorkerGroup(),
                new ClientExecutionProtocol.QueryShardsPayload(
                        query.parentExecutionId(),
                        query.status(),
                        query.page(),
                        query.size()
                ),
                ClientExecutionProtocol.QueryShardsResponse.class,
                true), "findShardExecutions");
        return new ShardExecutionPage(
                response.parentExecutionId(),
                response.parentStatus(),
                response.resumedFromExecutionId(),
                response.summary(),
                response.progressPercent(),
                response.page(),
                response.size(),
                response.total(),
                response.items()
        );
    }

    @Override
    public PageResult<DefinitionRevision> queryDefinitionRevisions(String tenantId,
                                                                   String definitionKey,
                                                                   DefinitionRevisionAction action,
                                                                   int page,
                                                                   int size) {
        String effectiveTenant = JobInputValidator.defaultOrWithinLength(
                tenantId, TenantScope.DEFAULT_ID, "tenantId", JobInputValidator.MAX_TENANT_ID_LENGTH);
        String effectiveKey = JobInputValidator.requireNonBlankWithinLength(
                definitionKey, "definitionKey", JobInputValidator.MAX_DEFINITION_KEY_LENGTH);
        ClientDefinitionProtocol.QueryRevisionsResponse response = invoke(
                WorkerProtocolPaths.CLIENT_DEFINITION_REVISIONS_QUERY,
                config.defaultWorkerGroup(),
                new ClientDefinitionProtocol.QueryRevisionsPayload(effectiveTenant, effectiveKey, action, page, size),
                ClientDefinitionProtocol.QueryRevisionsResponse.class,
                true);
        if (response == null) {
            return PageResult.empty(page <= 0 ? 1 : page, size <= 0 ? 20 : size);
        }
        return new PageResult<>(response.page(), response.size(), response.total(), response.items());
    }

    @Override
    public Optional<DefinitionRevision> findDefinitionRevision(String tenantId,
                                                               String definitionKey,
                                                               long revisionNo) {
        if (revisionNo < 1L) {
            return Optional.empty();
        }
        String effectiveTenant = JobInputValidator.defaultOrWithinLength(
                tenantId, TenantScope.DEFAULT_ID, "tenantId", JobInputValidator.MAX_TENANT_ID_LENGTH);
        String effectiveKey = JobInputValidator.requireNonBlankWithinLength(
                definitionKey, "definitionKey", JobInputValidator.MAX_DEFINITION_KEY_LENGTH);
        ClientDefinitionProtocol.RevisionLookupResponse response = invoke(
                WorkerProtocolPaths.CLIENT_DEFINITION_REVISIONS_GET,
                config.defaultWorkerGroup(),
                new ClientDefinitionProtocol.GetRevisionPayload(effectiveTenant, effectiveKey, revisionNo),
                ClientDefinitionProtocol.RevisionLookupResponse.class,
                true);
        if (response == null || !response.found() || response.revision() == null) {
            return Optional.empty();
        }
        return Optional.of(response.revision());
    }

    @Override
    public List<DefinitionRevision> listDefinitionRevisions(String tenantId, String definitionKey) {
        String effectiveTenant = JobInputValidator.defaultOrWithinLength(
                tenantId, TenantScope.DEFAULT_ID, "tenantId", JobInputValidator.MAX_TENANT_ID_LENGTH);
        String effectiveKey = JobInputValidator.requireNonBlankWithinLength(
                definitionKey, "definitionKey", JobInputValidator.MAX_DEFINITION_KEY_LENGTH);
        ClientDefinitionProtocol.RevisionListResponse response = invoke(
                WorkerProtocolPaths.CLIENT_DEFINITION_REVISIONS_LIST,
                config.defaultWorkerGroup(),
                new ClientDefinitionProtocol.DefinitionKeyPayload(effectiveTenant, effectiveKey),
                ClientDefinitionProtocol.RevisionListResponse.class,
                true);
        return response == null ? List.of() : response.revisions();
    }

    @Override
    public RollbackDefinitionResult rollbackDefinition(RollbackJobDefinitionRequest request) {
        Objects.requireNonNull(request, "request 不能为空");
        return requireNonNullResponse(invoke(
                WorkerProtocolPaths.CLIENT_DEFINITION_ROLLBACK,
                config.defaultWorkerGroup(),
                request,
                RollbackDefinitionResult.class,
                false), "rollbackDefinition");
    }

    @Override
    public CronPreviewResult previewCron(String expression, ZoneId zoneId, int count, Long fromMs) {
        return previewCron(TenantScope.DEFAULT_ID, expression, zoneId == null ? "UTC" : zoneId.getId(), count, fromMs, null);
    }

    @Override
    public CronPreviewResult previewCron(String expression, String zoneId, int count, Long fromMs) {
        return previewCron(TenantScope.DEFAULT_ID, expression, zoneId, count, fromMs, null);
    }

    @Override
    public CronPreviewResult previewCron(String tenantId,
                                         String expression,
                                         String zoneId,
                                         int count,
                                         Long fromMs,
                                         String calendarKey) {
        String effectiveTenant = JobInputValidator.defaultOrWithinLength(
                tenantId, TenantScope.DEFAULT_ID, "tenantId", JobInputValidator.MAX_TENANT_ID_LENGTH);
        return requireNonNullResponse(invoke(
                WorkerProtocolPaths.CLIENT_CRON_PREVIEW,
                config.defaultWorkerGroup(),
                new ClientDefinitionProtocol.PreviewCronPayload(
                        effectiveTenant, expression, zoneId, count, fromMs, calendarKey),
                CronPreviewResult.class,
                true), "previewCron");
    }

    // ===== 3. 平台/租户级 ExclusionCalendar 边界声明（拒绝静默返空） =====

    @Override
    public ExclusionCalendar createCalendar(CreateExclusionCalendarRequest request) {
        throw unsupportedCalendarOperation("createCalendar");
    }

    @Override
    public ExclusionCalendar updateCalendar(UpdateExclusionCalendarRequest request) {
        throw unsupportedCalendarOperation("updateCalendar");
    }

    @Override
    public ExclusionCalendar saveOrUpdateCalendar(CreateExclusionCalendarRequest request) {
        throw unsupportedCalendarOperation("saveOrUpdateCalendar");
    }

    @Override
    public void deleteCalendar(String tenantId, String calendarKey) {
        throw unsupportedCalendarOperation("deleteCalendar");
    }

    @Override
    public Optional<ExclusionCalendar> findCalendar(String tenantId, String calendarKey) {
        throw unsupportedCalendarOperation("findCalendar");
    }

    @Override
    public Optional<ExclusionCalendar> resolveCalendar(String tenantId, String calendarKey) {
        throw unsupportedCalendarOperation("resolveCalendar");
    }

    @Override
    public List<ExclusionCalendar> listCalendars(String tenantId, boolean includeGlobal) {
        throw unsupportedCalendarOperation("listCalendars");
    }

    private static UnsupportedOperationException unsupportedCalendarOperation(String operation) {
        return new UnsupportedOperationException(
                "跨库 HttpJobClient 不在工作组机器接口暴露平台/租户级 ExclusionCalendar 管控（" + operation
                        + "），防止单 WorkerGroup 凭证越权读写共享/全局排除日历；请通过 ateng-job-server 控制面"
                        + "（/ateng-job/api/v1/calendars）管理排除日历，并在定义配置或 previewCron(..., calendarKey) 中按日历键引用");
    }

    // ===== 4. WorkerNode 集群快照查询 =====

    @Override
    public Optional<WorkerNodeInfo> findWorkerNode(String nodeId) {
        if (nodeId == null || nodeId.isBlank()) {
            return Optional.empty();
        }
        ClientNodeProtocol.WorkerNodeLookupResponse response = invoke(
                WorkerProtocolPaths.CLIENT_WORKER_NODE_GET,
                config.defaultWorkerGroup(),
                new ClientNodeProtocol.WorkerNodeIdPayload(nodeId.trim()),
                ClientNodeProtocol.WorkerNodeLookupResponse.class,
                true);
        if (response == null || !response.found() || response.node() == null) {
            return Optional.empty();
        }
        return Optional.of(response.node());
    }

    @Override
    public List<WorkerNodeInfo> listWorkerNodes() {
        ClientNodeProtocol.WorkerNodeListResponse response = invoke(
                WorkerProtocolPaths.CLIENT_WORKER_NODE_LIST,
                config.defaultWorkerGroup(),
                new ClientNodeProtocol.ListWorkerNodesPayload(null),
                ClientNodeProtocol.WorkerNodeListResponse.class,
                true);
        return response == null ? List.of() : response.nodes();
    }

    // ===== 5. 统一远程调用与领域异常还原 =====

    private String resolveRequestWorkerGroup(String candidateGroup) {
        if (candidateGroup != null && !candidateGroup.isBlank()) {
            return candidateGroup.trim();
        }
        return config.defaultWorkerGroup();
    }

    private static HttpTransportException wrapNonTransactionalGuidanceIfNeeded(
            HttpTransportException ex, String operation) {
        if (ex.isRetryable()) {
            return new HttpTransportException(
                    ex.httpStatus(),
                    ex.errorCode(),
                    ex.getMessage() + "（跨库远程 " + operation + " 属于显式非同事务调用，不具备本地数据库事务回滚语义；"
                            + "若调度中心可能已落盘，请使用稳定 bizKey 幂等重试或通过 findExecution 核对状态）",
                    ex);
        }
        return ex;
    }

    private <R> R invoke(String canonicalPath,
                         String workerGroup,
                         Object payload,
                         Class<R> responseType,
                         boolean retryable) {
        return invoke(canonicalPath, workerGroup, payload, responseType, retryable, retryable);
    }

    private <R> R invoke(String canonicalPath,
                         String workerGroup,
                         Object payload,
                         Class<R> responseType,
                         boolean retryable,
                         boolean failoverOnAmbiguousError) {
        try {
            return httpClient.postJson(
                    canonicalPath,
                    workerGroup,
                    payload,
                    responseType,
                    config.requestTimeout(),
                    retryable,
                    false,
                    null,
                    failoverOnAmbiguousError);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new HttpTransportException(0, "INTERRUPTED", "远程 JobClient 请求被中断: " + canonicalPath, ex);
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

    private String serializeParams(Object params) {
        if (params == null) {
            return null;
        }
        if (params instanceof RawJson rawJson) {
            return JobInputValidator.validateJsonPayload(
                    jsonCodec, rawJson.json(), "params", JobValidationException.CODE_INVALID_PARAMS_JSON, false);
        }
        String json = jsonCodec.toJson(params);
        JobInputValidator.requireWithinLength(json, "params", JobInputValidator.MAX_JSON_PAYLOAD_LENGTH);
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

    private String resolveTraceParent(String explicitTraceParent) {
        if (explicitTraceParent != null && !explicitTraceParent.isBlank()) {
            return explicitTraceParent;
        }
        try {
            String value = traceContextProvider.currentTraceParent();
            if (value == null || value.isBlank()) {
                return null;
            }
            JobInputValidator.requireWithinLength(value, "traceParent", JobInputValidator.MAX_TRACE_PARENT_LENGTH);
            return value;
        } catch (RuntimeException ex) {
            log.warn("提取当前线程 W3C traceparent 失败，已忽略", ex);
            return null;
        }
    }

    private static <T> T requireNonNullResponse(T value, String operation) {
        if (value == null) {
            throw new HttpTransportException(500, "INVALID_RESPONSE", "中心未返回有效的 " + operation + " 响应体");
        }
        return value;
    }
}
