package io.github.atengk.job.server.worker;

import io.github.atengk.job.core.client.JobClient;
import io.github.atengk.job.core.exception.JobResourceNotFoundException;
import io.github.atengk.job.core.exception.JobValidationException;
import io.github.atengk.job.core.model.CancelResult;
import io.github.atengk.job.core.model.CreateJobDefinitionRequest;
import io.github.atengk.job.core.model.CronPreviewResult;
import io.github.atengk.job.core.model.DefinitionRevision;
import io.github.atengk.job.core.model.DefinitionRevisionSnapshot;
import io.github.atengk.job.core.model.EnqueueRequest;
import io.github.atengk.job.core.model.ExecutionLogEntry;
import io.github.atengk.job.core.model.ExecutionQuery;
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
import io.github.atengk.job.core.model.UpdateJobDefinitionRequest;
import io.github.atengk.job.core.model.WorkerNodeInfo;
import io.github.atengk.job.core.spi.JobJsonCodec;
import io.github.atengk.job.core.store.JobDefinitionStore;
import io.github.atengk.job.core.store.JobExecutionStore;
import io.github.atengk.job.core.store.WorkerNodeStore;
import io.github.atengk.job.transport.http.protocol.client.ClientDefinitionProtocol;
import io.github.atengk.job.transport.http.protocol.client.ClientExecutionProtocol;
import io.github.atengk.job.transport.http.protocol.client.ClientNodeProtocol;

import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * {@code ateng-job-server} 面向远程 {@code HttpJobClient} 的受控编程管控服务。
 *
 * <p>委托服务端内核 {@link JobClient} 执行单一事实逻辑（时钟基准强制采用服务端
 * {@code DatabaseSyncedClock}），并在 {@code HMAC_SHA256} 强绑定 {@code WorkerGroup} 模式下对
 * 全部读写端点实施纵深防越权校验，杜绝 A 组机器凭证越权查询、入队、取消、篡改或删除 B 组任务资源。</p>
 *
 * @author Ateng
 * @since 2026-12-29
 */
public final class WorkerClientService {

    private final JobClient jobClient;
    private final JobDefinitionStore definitionStore;
    private final JobExecutionStore executionStore;
    private final WorkerNodeStore workerNodeStore;
    private final JobJsonCodec jsonCodec;

    public WorkerClientService(JobClient jobClient,
                               JobDefinitionStore definitionStore,
                               JobExecutionStore executionStore,
                               WorkerNodeStore workerNodeStore,
                               JobJsonCodec jsonCodec) {
        this.jobClient = Objects.requireNonNull(jobClient, "jobClient 不能为空");
        this.definitionStore = Objects.requireNonNull(definitionStore, "definitionStore 不能为空");
        this.executionStore = Objects.requireNonNull(executionStore, "executionStore 不能为空");
        this.workerNodeStore = Objects.requireNonNull(workerNodeStore, "workerNodeStore 不能为空");
        this.jsonCodec = Objects.requireNonNull(jsonCodec, "jsonCodec 不能为空");
    }

    // ===== 1. 执行入队、取消、快照与日志查询 =====

    public ClientExecutionProtocol.EnqueueResponse enqueue(AuthenticatedWorker auth,
                                                           ClientExecutionProtocol.EnqueuePayload payload) {
        String tenantId = normalizeTenant(payload.tenantId());
        String definitionKey = requireDefinitionKey(payload.definitionKey());
        JobDefinition definition = definitionStore.findByKey(tenantId, definitionKey)
                .orElseThrow(() -> new JobResourceNotFoundException(
                        "未找到目标 JobDefinition: tenantId=" + tenantId + ", definitionKey=" + definitionKey));
        auth.requireAllowedWorkerGroup(definition.workerGroup());

        EnqueueRequest.Builder builder = EnqueueRequest.builder(definitionKey)
                .tenantId(tenantId)
                .triggerSource(payload.triggerSource())
                .triggeredBy(payload.triggeredBy())
                .conflictPolicy(payload.conflictPolicy())
                .traceParent(payload.traceParent());
        if (payload.paramsSpecified() || payload.paramsJson() != null) {
            builder.params(new RawJson(payload.paramsJson() == null ? "" : payload.paramsJson()));
        }
        applyScheduleTime(payload.scheduledAt(), payload.delayMs(), builder);
        if (payload.bizKey() != null) {
            builder.bizKey(payload.bizKey());
        }
        return new ClientExecutionProtocol.EnqueueResponse(jobClient.enqueue(builder.build()));
    }

    public ClientExecutionProtocol.CancelResponse cancelByBizKey(AuthenticatedWorker auth,
                                                                 ClientExecutionProtocol.CancelByBizKeyPayload payload) {
        String tenantId = normalizeTenant(payload.tenantId());
        String definitionKey = requireDefinitionKey(payload.definitionKey());
        Optional<JobDefinition> definitionOpt = definitionStore.findByKey(tenantId, definitionKey);
        if (definitionOpt.isPresent()) {
            auth.requireAllowedWorkerGroup(definitionOpt.get().workerGroup());
        } else if (auth.boundWorkerGroup() != null) {
            return new ClientExecutionProtocol.CancelResponse(CancelResult.NOT_FOUND);
        }
        // 定义改组后历史在途执行可能仍归属旧工作组，强绑定模式下追加核验活跃实例归属组
        if (auth.boundWorkerGroup() != null && payload.bizKey() != null && !payload.bizKey().isBlank()) {
            PageResult<JobExecution> matched = executionStore.query(new ExecutionQuery(
                    tenantId, Set.of(), definitionKey, null, null, null,
                    payload.bizKey().trim(), null, null, null, 1, 20));
            List<String> candidateIds = matched.items().stream().map(JobExecution::id).toList();
            if (!candidateIds.isEmpty()) {
                Set<String> activeIds = executionStore.findActiveIds(candidateIds);
                for (JobExecution exec : matched.items()) {
                    if (activeIds.contains(exec.id())) {
                        auth.requireAllowedWorkerGroup(exec.workerGroup());
                    }
                }
            }
        }
        CancelResult result = jobClient.cancelByBizKey(tenantId, definitionKey, payload.bizKey());
        return new ClientExecutionProtocol.CancelResponse(result);
    }

    public ClientExecutionProtocol.CancelResponse cancelById(AuthenticatedWorker auth,
                                                             ClientExecutionProtocol.CancelByIdPayload payload) {
        String executionId = trimToNull(payload.executionId());
        if (executionId == null) {
            return new ClientExecutionProtocol.CancelResponse(CancelResult.NOT_FOUND);
        }
        if (auth.boundWorkerGroup() != null) {
            Optional<JobExecution> existing = executionStore.findById(executionId);
            if (existing.isEmpty()) {
                return new ClientExecutionProtocol.CancelResponse(CancelResult.NOT_FOUND);
            }
            auth.requireAllowedWorkerGroup(existing.get().workerGroup());
        }
        return new ClientExecutionProtocol.CancelResponse(jobClient.cancelById(executionId));
    }

    public ClientExecutionProtocol.ExecutionLookupResponse findExecution(
            AuthenticatedWorker auth, ClientExecutionProtocol.ExecutionIdPayload payload) {
        String executionId = trimToNull(payload.executionId());
        if (executionId == null) {
            return new ClientExecutionProtocol.ExecutionLookupResponse(false, null);
        }
        Optional<JobExecution> found = jobClient.findExecution(executionId);
        if (found.isEmpty()) {
            return new ClientExecutionProtocol.ExecutionLookupResponse(false, null);
        }
        auth.requireAllowedWorkerGroup(found.get().workerGroup());
        return new ClientExecutionProtocol.ExecutionLookupResponse(true, found.get());
    }

    public ClientExecutionProtocol.ExecutionActiveResponse isExecutionActive(
            AuthenticatedWorker auth, ClientExecutionProtocol.ExecutionIdPayload payload) {
        String executionId = trimToNull(payload.executionId());
        if (executionId == null) {
            return new ClientExecutionProtocol.ExecutionActiveResponse(false);
        }
        if (auth.boundWorkerGroup() != null) {
            Optional<JobExecution> existing = executionStore.findById(executionId);
            if (existing.isEmpty()) {
                return new ClientExecutionProtocol.ExecutionActiveResponse(false);
            }
            auth.requireAllowedWorkerGroup(existing.get().workerGroup());
        }
        return new ClientExecutionProtocol.ExecutionActiveResponse(jobClient.isExecutionActive(executionId));
    }

    public ClientExecutionProtocol.QueryLogsResponse queryLogs(AuthenticatedWorker auth,
                                                               ClientExecutionProtocol.QueryLogsPayload payload) {
        String executionId = trimToNull(payload.executionId());
        if (executionId == null || payload.limit() <= 0) {
            return new ClientExecutionProtocol.QueryLogsResponse(List.of());
        }
        if (auth.boundWorkerGroup() != null) {
            Optional<JobExecution> existing = executionStore.findById(executionId);
            if (existing.isEmpty()) {
                return new ClientExecutionProtocol.QueryLogsResponse(List.of());
            }
            auth.requireAllowedWorkerGroup(existing.get().workerGroup());
        }
        List<ExecutionLogEntry> entries = jobClient.queryLogs(
                executionId, payload.attempt(), payload.afterSeq(), payload.limit());
        return new ClientExecutionProtocol.QueryLogsResponse(entries);
    }

    public ClientExecutionProtocol.ExecutionListResponse findExecutionsByDefinition(
            AuthenticatedWorker auth, ClientExecutionProtocol.FindExecutionsByDefinitionPayload payload) {
        String tenantId = normalizeTenant(payload.tenantId());
        String definitionKey = requireDefinitionKey(payload.definitionKey());
        if (payload.limit() <= 0) {
            return new ClientExecutionProtocol.ExecutionListResponse(List.of());
        }
        Optional<JobDefinition> definitionOpt = definitionStore.findByKey(tenantId, definitionKey);
        if (definitionOpt.isPresent()) {
            auth.requireAllowedWorkerGroup(definitionOpt.get().workerGroup());
        } else if (auth.boundWorkerGroup() != null) {
            return new ClientExecutionProtocol.ExecutionListResponse(List.of());
        }
        List<JobExecution> executions = jobClient.findExecutionsByDefinition(tenantId, definitionKey, payload.limit());
        if (auth.boundWorkerGroup() != null) {
            String boundGroup = auth.boundWorkerGroup();
            executions = executions.stream().filter(e -> boundGroup.equals(e.workerGroup())).toList();
        }
        return new ClientExecutionProtocol.ExecutionListResponse(executions);
    }

    public ClientExecutionProtocol.ExecutionListResponse findChildExecutions(
            AuthenticatedWorker auth, ClientExecutionProtocol.ExecutionIdPayload payload) {
        String parentId = trimToNull(payload.executionId());
        if (parentId == null) {
            return new ClientExecutionProtocol.ExecutionListResponse(List.of());
        }
        if (auth.boundWorkerGroup() != null) {
            Optional<JobExecution> parent = executionStore.findById(parentId);
            if (parent.isEmpty()) {
                return new ClientExecutionProtocol.ExecutionListResponse(List.of());
            }
            auth.requireAllowedWorkerGroup(parent.get().workerGroup());
        }
        List<JobExecution> children = jobClient.findChildExecutions(parentId);
        if (auth.boundWorkerGroup() != null) {
            String boundGroup = auth.boundWorkerGroup();
            children = children.stream().filter(e -> boundGroup.equals(e.workerGroup())).toList();
        }
        return new ClientExecutionProtocol.ExecutionListResponse(children);
    }

    public JobExecution rerunExecution(AuthenticatedWorker auth,
                                       ClientExecutionProtocol.RerunExecutionPayload payload) {
        String executionId = JobInputValidator.requireNonBlankWithinLength(
                payload.executionId(), "executionId", JobInputValidator.MAX_ID_LENGTH);
        JobExecution source = executionStore.findById(executionId)
                .orElseThrow(() -> new JobResourceNotFoundException("未找到 JobExecution: " + executionId));
        auth.requireAllowedWorkerGroup(source.workerGroup());
        definitionStore.findByKey(source.tenantId(), source.definitionKey())
                .ifPresent(def -> auth.requireAllowedWorkerGroup(def.workerGroup()));

        RerunJobRequest.Builder builder = RerunJobRequest.builder(executionId)
                .triggeredBy(payload.triggeredBy())
                .traceParent(payload.traceParent());
        if (payload.paramsSpecified() || payload.paramsJson() != null) {
            builder.params(new RawJson(payload.paramsJson() == null ? "" : payload.paramsJson()));
        }
        if (payload.scheduledAt() != null && payload.delayMs() != null) {
            throw new JobValidationException(JobValidationException.CODE_INVALID_ARGUMENT,
                    "delayMs 与 scheduledAt 不能同时指定");
        }
        if (payload.delayMs() != null) {
            builder.delayMs(payload.delayMs());
        } else if (payload.scheduledAt() != null) {
            builder.scheduledAt(payload.scheduledAt());
        }
        if (payload.bizKey() != null) {
            builder.bizKey(payload.bizKey());
        }
        return jobClient.rerunExecution(builder.build());
    }

    public ClientExecutionProtocol.QueryShardsResponse findShardExecutions(
            AuthenticatedWorker auth, ClientExecutionProtocol.QueryShardsPayload payload) {
        String parentId = JobInputValidator.requireNonBlankWithinLength(
                payload.parentExecutionId(), "parentExecutionId", JobInputValidator.MAX_ID_LENGTH);
        JobExecution parent = executionStore.findById(parentId)
                .orElseThrow(() -> new JobResourceNotFoundException("未找到 JobExecution: " + parentId));
        auth.requireAllowedWorkerGroup(parent.workerGroup());

        ShardExecutionPage page = jobClient.findShardExecutions(
                new ShardExecutionQuery(parentId, payload.status(), payload.page(), payload.size()));
        return new ClientExecutionProtocol.QueryShardsResponse(
                page.parentExecutionId(),
                page.parentStatus(),
                page.resumedFromExecutionId(),
                page.summary(),
                page.progressPercent(),
                page.page(),
                page.size(),
                page.total(),
                page.items()
        );
    }

    public JobExecution resumeShardingExecution(AuthenticatedWorker auth,
                                                ClientExecutionProtocol.ResumeShardingPayload payload) {
        String parentId = JobInputValidator.requireNonBlankWithinLength(
                payload.parentExecutionId(), "parentExecutionId", JobInputValidator.MAX_ID_LENGTH);
        JobExecution source = executionStore.findById(parentId)
                .orElseThrow(() -> new JobResourceNotFoundException("未找到 JobExecution: " + parentId));
        auth.requireAllowedWorkerGroup(source.workerGroup());
        definitionStore.findByKey(source.tenantId(), source.definitionKey())
                .ifPresent(def -> auth.requireAllowedWorkerGroup(def.workerGroup()));

        ResumeShardingRequest.Builder builder = ResumeShardingRequest.builder(parentId)
                .triggeredBy(payload.triggeredBy())
                .traceParent(payload.traceParent());
        if (payload.scheduledAt() != null && payload.delayMs() != null) {
            throw new JobValidationException(JobValidationException.CODE_INVALID_ARGUMENT,
                    "delayMs 与 scheduledAt 不能同时指定");
        }
        if (payload.delayMs() != null) {
            builder.delayMs(payload.delayMs());
        } else if (payload.scheduledAt() != null) {
            builder.scheduledAt(payload.scheduledAt());
        }
        if (payload.bizKey() != null) {
            builder.bizKey(payload.bizKey());
        }
        return jobClient.resumeShardingExecution(builder.build());
    }

    // ===== 2. 动态定义 CRUD、启停、删除、触发、审计回滚与 Cron 预演 =====

    public ClientDefinitionProtocol.DefinitionLookupResponse findDefinition(
            AuthenticatedWorker auth, ClientDefinitionProtocol.DefinitionKeyPayload payload) {
        String tenantId = normalizeTenant(payload.tenantId());
        String definitionKey = requireDefinitionKey(payload.definitionKey());
        Optional<JobDefinition> found = jobClient.findDefinition(tenantId, definitionKey);
        if (found.isEmpty()) {
            return new ClientDefinitionProtocol.DefinitionLookupResponse(false, null);
        }
        auth.requireAllowedWorkerGroup(found.get().workerGroup());
        return new ClientDefinitionProtocol.DefinitionLookupResponse(true, found.get());
    }

    public ClientDefinitionProtocol.DefinitionListResponse listDefinitions(
            AuthenticatedWorker auth, ClientDefinitionProtocol.ListDefinitionsPayload payload) {
        List<JobDefinition> all = payload.allTenants()
                ? jobClient.listAllDefinitions()
                : jobClient.listDefinitions(normalizeTenant(payload.tenantId()));
        if (auth.boundWorkerGroup() != null) {
            String boundGroup = auth.boundWorkerGroup();
            all = all.stream().filter(def -> boundGroup.equals(def.workerGroup())).toList();
        }
        return new ClientDefinitionProtocol.DefinitionListResponse(all);
    }

    public JobDefinition createDefinition(AuthenticatedWorker auth, CreateJobDefinitionRequest request) {
        auth.requireAllowedWorkerGroup(request.workerGroup());
        return jobClient.createDefinition(request);
    }

    public JobDefinition updateDefinition(AuthenticatedWorker auth, UpdateJobDefinitionRequest request) {
        Optional<JobDefinition> existing = definitionStore.findByKey(request.tenantId(), request.definitionKey());
        if (existing.isPresent()) {
            auth.requireAllowedWorkerGroup(existing.get().workerGroup());
        }
        if (request.workerGroup() != null && !request.workerGroup().isBlank()) {
            auth.requireAllowedWorkerGroup(request.workerGroup());
        }
        return jobClient.updateDefinition(request);
    }

    public JobDefinition saveOrUpdateDefinition(AuthenticatedWorker auth, CreateJobDefinitionRequest request) {
        auth.requireAllowedWorkerGroup(request.workerGroup());
        Optional<JobDefinition> existing = definitionStore.findByKey(request.tenantId(), request.definitionKey());
        if (existing.isPresent()) {
            auth.requireAllowedWorkerGroup(existing.get().workerGroup());
        }
        return jobClient.saveOrUpdateDefinition(request);
    }

    public JobDefinition setDefinitionEnabled(AuthenticatedWorker auth,
                                              ClientDefinitionProtocol.SetDefinitionEnabledPayload payload) {
        String tenantId = normalizeTenant(payload.tenantId());
        String definitionKey = requireDefinitionKey(payload.definitionKey());
        Optional<JobDefinition> existing = definitionStore.findByKey(tenantId, definitionKey);
        if (existing.isPresent()) {
            auth.requireAllowedWorkerGroup(existing.get().workerGroup());
        }
        return payload.enabled()
                ? jobClient.enableDefinition(tenantId, definitionKey, payload.updatedBy(), payload.reason())
                : jobClient.disableDefinition(tenantId, definitionKey, payload.updatedBy(), payload.reason());
    }

    public void deleteDefinition(AuthenticatedWorker auth, ClientDefinitionProtocol.DefinitionKeyPayload payload) {
        String tenantId = normalizeTenant(payload.tenantId());
        String definitionKey = requireDefinitionKey(payload.definitionKey());
        Optional<JobDefinition> existing = definitionStore.findByKey(tenantId, definitionKey);
        if (existing.isPresent()) {
            auth.requireAllowedWorkerGroup(existing.get().workerGroup());
        }
        jobClient.deleteDefinition(tenantId, definitionKey);
    }

    public JobExecution triggerDefinition(AuthenticatedWorker auth,
                                          ClientDefinitionProtocol.TriggerDefinitionPayload payload) {
        String tenantId = normalizeTenant(payload.tenantId());
        String definitionKey = requireDefinitionKey(payload.definitionKey());
        Optional<JobDefinition> existing = definitionStore.findByKey(tenantId, definitionKey);
        if (existing.isPresent()) {
            auth.requireAllowedWorkerGroup(existing.get().workerGroup());
        }
        TriggerJobRequest.Builder builder = TriggerJobRequest.builder(definitionKey)
                .tenantId(tenantId)
                .triggeredBy(payload.triggeredBy())
                .conflictPolicy(payload.conflictPolicy())
                .traceParent(payload.traceParent());
        if (payload.paramsSpecified() || payload.paramsJson() != null) {
            builder.params(new RawJson(payload.paramsJson() == null ? "" : payload.paramsJson()));
        }
        if (payload.scheduledAt() != null && payload.delayMs() != null) {
            throw new JobValidationException(JobValidationException.CODE_INVALID_ARGUMENT,
                    "delayMs 与 scheduledAt 不能同时指定");
        }
        if (payload.delayMs() != null) {
            builder.delayMs(payload.delayMs());
        } else if (payload.scheduledAt() != null) {
            builder.scheduledAt(payload.scheduledAt());
        }
        if (payload.bizKey() != null) {
            builder.bizKey(payload.bizKey());
        }
        return jobClient.triggerDefinition(builder.build());
    }

    public ClientDefinitionProtocol.QueryRevisionsResponse queryDefinitionRevisions(
            AuthenticatedWorker auth, ClientDefinitionProtocol.QueryRevisionsPayload payload) {
        String tenantId = normalizeTenant(payload.tenantId());
        String definitionKey = requireDefinitionKey(payload.definitionKey());
        Optional<JobDefinition> existing = definitionStore.findByKey(tenantId, definitionKey);
        if (existing.isPresent()) {
            auth.requireAllowedWorkerGroup(existing.get().workerGroup());
        } else if (auth.boundWorkerGroup() != null) {
            int p = payload.page() <= 0 ? 1 : payload.page();
            int s = payload.size() <= 0 ? 20 : payload.size();
            return new ClientDefinitionProtocol.QueryRevisionsResponse(List.of(), 0L, p, s);
        }
        PageResult<DefinitionRevision> page = jobClient.queryDefinitionRevisions(
                tenantId, definitionKey, payload.action(), payload.page(), payload.size());
        return new ClientDefinitionProtocol.QueryRevisionsResponse(
                page.items(), page.total(), page.page(), page.size());
    }

    public ClientDefinitionProtocol.RevisionLookupResponse findDefinitionRevision(
            AuthenticatedWorker auth, ClientDefinitionProtocol.GetRevisionPayload payload) {
        String tenantId = normalizeTenant(payload.tenantId());
        String definitionKey = requireDefinitionKey(payload.definitionKey());
        Optional<JobDefinition> existing = definitionStore.findByKey(tenantId, definitionKey);
        if (existing.isPresent()) {
            auth.requireAllowedWorkerGroup(existing.get().workerGroup());
        } else if (auth.boundWorkerGroup() != null) {
            return new ClientDefinitionProtocol.RevisionLookupResponse(false, null);
        }
        Optional<DefinitionRevision> rev = jobClient.findDefinitionRevision(tenantId, definitionKey, payload.revisionNo());
        return rev.map(r -> new ClientDefinitionProtocol.RevisionLookupResponse(true, r))
                .orElseGet(() -> new ClientDefinitionProtocol.RevisionLookupResponse(false, null));
    }

    public ClientDefinitionProtocol.RevisionListResponse listDefinitionRevisions(
            AuthenticatedWorker auth, ClientDefinitionProtocol.DefinitionKeyPayload payload) {
        String tenantId = normalizeTenant(payload.tenantId());
        String definitionKey = requireDefinitionKey(payload.definitionKey());
        Optional<JobDefinition> existing = definitionStore.findByKey(tenantId, definitionKey);
        if (existing.isPresent()) {
            auth.requireAllowedWorkerGroup(existing.get().workerGroup());
        } else if (auth.boundWorkerGroup() != null) {
            return new ClientDefinitionProtocol.RevisionListResponse(List.of());
        }
        return new ClientDefinitionProtocol.RevisionListResponse(
                jobClient.listDefinitionRevisions(tenantId, definitionKey));
    }

    public RollbackDefinitionResult rollbackDefinition(AuthenticatedWorker auth,
                                                       RollbackJobDefinitionRequest request) {
        Optional<JobDefinition> existing = definitionStore.findByKey(request.tenantId(), request.definitionKey());
        if (existing.isPresent()) {
            auth.requireAllowedWorkerGroup(existing.get().workerGroup());
        }
        // 回滚目标快照若曾归属其他工作组，同样禁止跨组漂移；损坏快照按 400 INVALID_JSON 显式反馈
        if (auth.boundWorkerGroup() != null) {
            Optional<DefinitionRevision> targetRev = jobClient.findDefinitionRevision(
                    request.tenantId(), request.definitionKey(), request.targetRevisionNo());
            if (targetRev.isPresent()) {
                DefinitionRevisionSnapshot snapshot;
                try {
                    snapshot = targetRev.get().parseSnapshot(jsonCodec);
                } catch (IllegalArgumentException ex) {
                    throw new JobValidationException(
                            JobValidationException.CODE_INVALID_JSON,
                            "目标历史修订快照 JSON 无法解析: revisionNo=" + request.targetRevisionNo(), ex);
                }
                if (snapshot != null && snapshot.workerGroup() != null) {
                    auth.requireAllowedWorkerGroup(snapshot.workerGroup());
                }
            }
        }
        return jobClient.rollbackDefinition(request);
    }

    public CronPreviewResult previewCron(ClientDefinitionProtocol.PreviewCronPayload payload) {
        String tenantId = normalizeTenant(payload.tenantId());
        return jobClient.previewCron(
                tenantId,
                payload.expression(),
                payload.zoneId(),
                payload.count(),
                payload.fromMs(),
                payload.calendarKey()
        );
    }

    // ===== 3. WorkerNode 快照查询 =====

    public ClientNodeProtocol.WorkerNodeLookupResponse findWorkerNode(
            AuthenticatedWorker auth, ClientNodeProtocol.WorkerNodeIdPayload payload) {
        String nodeId = trimToNull(payload.nodeId());
        if (nodeId == null) {
            return new ClientNodeProtocol.WorkerNodeLookupResponse(false, null);
        }
        Optional<WorkerNodeInfo> found = workerNodeStore.findByNodeId(nodeId);
        if (found.isEmpty()) {
            return new ClientNodeProtocol.WorkerNodeLookupResponse(false, null);
        }
        auth.requireAllowedWorkerGroup(found.get().workerGroup());
        return new ClientNodeProtocol.WorkerNodeLookupResponse(true, found.get());
    }

    public ClientNodeProtocol.WorkerNodeListResponse listWorkerNodes(
            AuthenticatedWorker auth, ClientNodeProtocol.ListWorkerNodesPayload payload) {
        String requestedGroup = payload == null ? null : trimToNull(payload.workerGroupFilter());
        if (requestedGroup != null) {
            auth.requireAllowedWorkerGroup(requestedGroup);
        }
        List<WorkerNodeInfo> nodes = jobClient.listWorkerNodes();
        String effectiveFilter = requestedGroup != null ? requestedGroup : auth.boundWorkerGroup();
        if (effectiveFilter != null) {
            nodes = nodes.stream().filter(node -> effectiveFilter.equals(node.workerGroup())).toList();
        }
        return new ClientNodeProtocol.WorkerNodeListResponse(nodes);
    }

    // ===== 4. 辅助归一化方法 =====

    private static void applyScheduleTime(Long scheduledAt, Long delayMs, EnqueueRequest.Builder builder) {
        if (scheduledAt != null && delayMs != null) {
            throw new JobValidationException(JobValidationException.CODE_INVALID_ARGUMENT,
                    "EnqueueRequest 的 scheduledAt 与 delayMs 不能同时指定");
        }
        if (delayMs != null) {
            if (delayMs < 0L) {
                throw new JobValidationException(JobValidationException.CODE_INVALID_ARGUMENT,
                        "EnqueueRequest.delay 不能为负数");
            }
            builder.delay(Duration.ofMillis(delayMs));
        } else if (scheduledAt != null) {
            builder.scheduledAt(scheduledAt);
        }
    }

    private static String normalizeTenant(String tenantId) {
        return JobInputValidator.defaultOrWithinLength(
                tenantId, TenantScope.DEFAULT_ID, "tenantId", JobInputValidator.MAX_TENANT_ID_LENGTH);
    }

    private static String requireDefinitionKey(String definitionKey) {
        return JobInputValidator.requireNonBlankWithinLength(
                definitionKey, "definitionKey", JobInputValidator.MAX_DEFINITION_KEY_LENGTH);
    }

    private static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }
}
