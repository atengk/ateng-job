package io.github.atengk.job.server.worker;

import io.github.atengk.job.core.client.WorkflowClient;
import io.github.atengk.job.core.exception.JobConflictException;
import io.github.atengk.job.core.exception.JobResourceNotFoundException;
import io.github.atengk.job.core.exception.JobValidationException;
import io.github.atengk.job.core.model.CancelResult;
import io.github.atengk.job.core.model.CreateWorkflowDefinitionRequest;
import io.github.atengk.job.core.model.DefinitionRevisionDiffItem;
import io.github.atengk.job.core.model.JobDefinition;
import io.github.atengk.job.core.model.JobExecution;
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
import io.github.atengk.job.core.model.WorkflowDagDiff;
import io.github.atengk.job.core.model.WorkflowDefinition;
import io.github.atengk.job.core.model.WorkflowDefinitionQuery;
import io.github.atengk.job.core.model.WorkflowNodeRun;
import io.github.atengk.job.core.model.WorkflowNodeType;
import io.github.atengk.job.core.model.WorkflowRevision;
import io.github.atengk.job.core.model.WorkflowRevisionDiff;
import io.github.atengk.job.core.model.WorkflowRevisionQuery;
import io.github.atengk.job.core.model.WorkflowRevisionSnapshot;
import io.github.atengk.job.core.model.WorkflowRun;
import io.github.atengk.job.core.model.WorkflowRunDetail;
import io.github.atengk.job.core.model.WorkflowRunQuery;
import io.github.atengk.job.core.model.WorkflowRunStatus;
import io.github.atengk.job.core.spi.JobJsonCodec;
import io.github.atengk.job.core.store.JobDefinitionStore;
import io.github.atengk.job.core.store.JobExecutionStore;
import io.github.atengk.job.core.store.WorkflowDefinitionStore;
import io.github.atengk.job.core.store.WorkflowRevisionStore;
import io.github.atengk.job.core.store.WorkflowRunStore;
import io.github.atengk.job.transport.http.protocol.client.ClientWorkflowProtocol;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * {@code ateng-job-server} 面向跨库远程 {@code HttpWorkflowClient} 的受控工作流编程管控服务。
 *
 * <p>委托服务端内核 {@link WorkflowClient} 执行单一事实逻辑（统一使用服务端校准时钟）：</p>
 * <ul>
 *   <li>在 {@code STATIC_TOKEN} / {@code NONE} 模式下（{@code auth.boundWorkerGroup() == null}），
 *       支持远程编排微服务跨多个 {@code WorkerGroup} 创建条件 DAG、触发、查询与断点续跑；</li>
 *   <li>在 {@code HMAC_SHA256} 单组强绑定模式下（{@code auth.boundWorkerGroup() != null}），
 *       强制执行跨 {@code WorkerGroup} <strong>全包含数据域校验</strong>（要求工作流定义、历史修订快照、
 *       修订 Diff、运行固化快照及活跃 {@code bizKey} 运行均全包含于该绑定工作组），并在更新、幂等保存与回滚
 *       路径钉住已鉴权乐观锁版本号彻底消除 TOCTOU 竞态，任何越权访问立即返回 {@code 403 WORKER_GROUP_FORBIDDEN}。</li>
 * </ul>
 *
 * @author Ateng
 * @since 2026-12-30
 */
public final class WorkerWorkflowClientService {

    private static final Logger log = LoggerFactory.getLogger(WorkerWorkflowClientService.class);
    private static final int INTERNAL_SCAN_BATCH_SIZE = 200;
    private static final int MAX_INTERNAL_SCAN_PAGES = 500;
    private static final String REDACTED_CROSS_GROUP_DAG = "[REDACTED: cross-worker-group snapshot]";

    private final WorkflowClient workflowClient;
    private final WorkflowDefinitionStore workflowDefinitionStore;
    private final WorkflowRevisionStore workflowRevisionStore;
    private final WorkflowRunStore workflowRunStore;
    private final JobDefinitionStore definitionStore;
    private final JobExecutionStore executionStore;
    private final JobJsonCodec jsonCodec;

    public WorkerWorkflowClientService(WorkflowClient workflowClient,
                                       WorkflowDefinitionStore workflowDefinitionStore,
                                       WorkflowRevisionStore workflowRevisionStore,
                                       WorkflowRunStore workflowRunStore,
                                       JobDefinitionStore definitionStore,
                                       JobExecutionStore executionStore,
                                       JobJsonCodec jsonCodec) {
        this.workflowClient = Objects.requireNonNull(workflowClient, "workflowClient 不能为空");
        this.workflowDefinitionStore = Objects.requireNonNull(workflowDefinitionStore, "workflowDefinitionStore 不能为空");
        this.workflowRevisionStore = Objects.requireNonNull(workflowRevisionStore, "workflowRevisionStore 不能为空");
        this.workflowRunStore = Objects.requireNonNull(workflowRunStore, "workflowRunStore 不能为空");
        this.definitionStore = Objects.requireNonNull(definitionStore, "definitionStore 不能为空");
        this.executionStore = Objects.requireNonNull(executionStore, "executionStore 不能为空");
        this.jsonCodec = Objects.requireNonNull(jsonCodec, "jsonCodec 不能为空");
    }

    // ===== 1. WorkflowDefinition 动态管控与 DAG 预校验 =====

    public WorkflowDefinition createWorkflow(AuthenticatedWorker auth, CreateWorkflowDefinitionRequest request) {
        authorizeDraftDag(auth, request.tenantId(), request.dag(), request.dagJson());
        return workflowClient.createWorkflow(request);
    }

    public WorkflowDefinition updateWorkflow(AuthenticatedWorker auth, UpdateWorkflowDefinitionRequest request) {
        Optional<WorkflowDefinition> existingOpt = workflowDefinitionStore.findByKey(
                request.tenantId(), request.workflowKey());
        if (auth.boundWorkerGroup() != null) {
            WorkflowDefinition existing = existingOpt.orElseThrow(() -> new JobResourceNotFoundException(
                    "未找到目标 WorkflowDefinition: tenantId=" + request.tenantId()
                            + ", workflowKey=" + request.workflowKey()));
            requirePersistedDagAllowed(auth, existing.tenantId(), existing.dagJson(), null, null, null);
            // 严禁单组绑定客户端借猜测未来版本号绕过刚刚鉴权的乐观锁版本
            if (request.expectedVersion() != existing.version()) {
                throw new JobConflictException(
                        JobConflictException.CODE_VERSION_CONFLICT,
                        "WorkflowDefinition 乐观锁版本冲突: workflowKey=" + existing.workflowKey()
                                + ", expectedVersion=" + request.expectedVersion()
                                + ", currentVersion=" + existing.version()
                );
            }
        }
        if (request.dag() != null || request.dagJson() != null) {
            authorizeDraftDag(auth, request.tenantId(), request.dag(), request.dagJson());
        }
        return workflowClient.updateWorkflow(request);
    }

    public WorkflowDefinition saveOrUpdateWorkflow(AuthenticatedWorker auth, CreateWorkflowDefinitionRequest request) {
        authorizeDraftDag(auth, request.tenantId(), request.dag(), request.dagJson());
        if (auth.boundWorkerGroup() == null) {
            return workflowClient.saveOrUpdateWorkflow(request);
        }
        // 单组强绑定模式下拆分为无重试新建或带已鉴权乐观锁版本更新，杜绝内核自动重试覆盖并发新建的跨组工作流
        Optional<WorkflowDefinition> existingOpt = workflowDefinitionStore.findByKey(
                request.tenantId(), request.workflowKey());
        if (existingOpt.isEmpty()) {
            return workflowClient.createWorkflow(request);
        }
        WorkflowDefinition existing = existingOpt.get();
        requirePersistedDagAllowed(auth, existing.tenantId(), existing.dagJson(), null, null, null);
        UpdateWorkflowDefinitionRequest updateCmd = new UpdateWorkflowDefinitionRequest(
                request.tenantId(),
                request.workflowKey(),
                existing.version(),
                request.displayName(),
                request.description(),
                request.dag(),
                request.dagJson(),
                request.triggerType(),
                request.triggerConfig(),
                request.defaultInput(),
                request.overlappingPolicy(),
                request.misfirePolicy(),
                request.misfireThresholdMs(),
                request.failurePolicy(),
                request.maxConcurrency(),
                request.maxQueueSize(),
                request.enabled(),
                request.alertFailureThreshold(),
                request.alertCooldownMs(),
                request.calendarKey(),
                request.updatedBy(),
                request.reason()
        );
        return workflowClient.updateWorkflow(updateCmd);
    }

    public WorkflowDefinition setWorkflowEnabled(AuthenticatedWorker auth,
                                                 ClientWorkflowProtocol.SetWorkflowEnabledPayload payload) {
        String tenantId = normalizeTenant(payload.tenantId());
        String workflowKey = requireWorkflowKey(payload.workflowKey());
        if (auth.boundWorkerGroup() != null) {
            WorkflowDefinition existing = workflowDefinitionStore.findByKey(tenantId, workflowKey)
                    .orElseThrow(() -> new JobResourceNotFoundException(
                            "未找到目标 WorkflowDefinition: tenantId=" + tenantId + ", workflowKey=" + workflowKey));
            requirePersistedDagAllowed(auth, tenantId, existing.dagJson(), null, null, null);
        }
        return payload.enabled()
                ? workflowClient.enableWorkflow(tenantId, workflowKey, payload.updatedBy(), payload.reason())
                : workflowClient.disableWorkflow(tenantId, workflowKey, payload.updatedBy(), payload.reason());
    }

    public void deleteWorkflow(AuthenticatedWorker auth, ClientWorkflowProtocol.WorkflowKeyPayload payload) {
        String tenantId = normalizeTenant(payload.tenantId());
        String workflowKey = requireWorkflowKey(payload.workflowKey());
        if (auth.boundWorkerGroup() != null) {
            WorkflowDefinition existing = workflowDefinitionStore.findByKey(tenantId, workflowKey)
                    .orElseThrow(() -> new JobResourceNotFoundException(
                            "未找到目标 WorkflowDefinition: tenantId=" + tenantId + ", workflowKey=" + workflowKey));
            requirePersistedDagAllowed(auth, tenantId, existing.dagJson(), null, null, null);
        }
        workflowClient.deleteWorkflow(tenantId, workflowKey);
    }

    public ClientWorkflowProtocol.WorkflowLookupResponse findWorkflow(
            AuthenticatedWorker auth, ClientWorkflowProtocol.WorkflowKeyPayload payload) {
        String tenantId = normalizeTenant(payload.tenantId());
        String workflowKey = trimToNull(payload.workflowKey());
        if (workflowKey == null) {
            return new ClientWorkflowProtocol.WorkflowLookupResponse(false, null);
        }
        Optional<WorkflowDefinition> found = workflowClient.findWorkflow(tenantId, workflowKey);
        if (found.isEmpty()) {
            return new ClientWorkflowProtocol.WorkflowLookupResponse(false, null);
        }
        requirePersistedDagAllowed(auth, found.get().tenantId(), found.get().dagJson(), null, null, null);
        return new ClientWorkflowProtocol.WorkflowLookupResponse(true, found.get());
    }

    public ClientWorkflowProtocol.WorkflowLookupResponse findWorkflowById(
            AuthenticatedWorker auth, ClientWorkflowProtocol.WorkflowIdPayload payload) {
        String workflowId = trimToNull(payload.workflowId());
        if (workflowId == null) {
            return new ClientWorkflowProtocol.WorkflowLookupResponse(false, null);
        }
        Optional<WorkflowDefinition> found = workflowClient.findWorkflowById(workflowId);
        if (found.isEmpty()) {
            return new ClientWorkflowProtocol.WorkflowLookupResponse(false, null);
        }
        requirePersistedDagAllowed(auth, found.get().tenantId(), found.get().dagJson(), null, null, null);
        return new ClientWorkflowProtocol.WorkflowLookupResponse(true, found.get());
    }

    public ClientWorkflowProtocol.WorkflowListResponse listWorkflows(
            AuthenticatedWorker auth, ClientWorkflowProtocol.ListWorkflowsPayload payload) {
        List<WorkflowDefinition> all = payload.allTenants()
                ? workflowClient.listAllWorkflows()
                : workflowClient.listWorkflows(normalizeTenant(payload.tenantId()));
        if (auth.boundWorkerGroup() != null) {
            Map<String, Map<String, String>> tenantDefCaches = new LinkedHashMap<>();
            List<WorkflowDefinition> filtered = new ArrayList<>();
            for (WorkflowDefinition wf : all) {
                Map<String, String> cache = tenantDefCaches.computeIfAbsent(
                        wf.tenantId(), this::loadTenantDefinitionGroupMap);
                if (isPersistedDagAllowed(auth, wf.tenantId(), wf.dagJson(), cache, null, null)) {
                    filtered.add(wf);
                }
            }
            all = filtered;
        }
        return new ClientWorkflowProtocol.WorkflowListResponse(all);
    }

    public ClientWorkflowProtocol.QueryWorkflowsResponse queryWorkflows(
            AuthenticatedWorker auth, ClientWorkflowProtocol.QueryWorkflowsPayload payload) {
        WorkflowDefinitionQuery query = new WorkflowDefinitionQuery(
                trimToNull(payload.tenantId()),
                trimToNull(payload.keyword()),
                payload.triggerType(),
                payload.enabled(),
                payload.page(),
                payload.size()
        );
        if (auth.boundWorkerGroup() == null) {
            PageResult<WorkflowDefinition> page = workflowClient.queryWorkflows(query);
            return new ClientWorkflowProtocol.QueryWorkflowsResponse(
                    page.items(), page.total(), page.page(), page.size());
        }

        List<WorkflowDefinition> candidates = query.tenantId() == null
                ? workflowDefinitionStore.findAll()
                : workflowDefinitionStore.findAllByTenant(query.tenantId());
        Map<String, Map<String, String>> tenantDefCaches = new LinkedHashMap<>();
        String lowerKw = query.keyword() == null ? null : query.keyword().toLowerCase(Locale.ROOT);
        List<WorkflowDefinition> accessible = new ArrayList<>();
        for (WorkflowDefinition wf : candidates) {
            if (query.triggerType() != null && wf.triggerType() != query.triggerType()) {
                continue;
            }
            if (query.enabled() != null && wf.enabled() != query.enabled()) {
                continue;
            }
            if (lowerKw != null
                    && !wf.workflowKey().toLowerCase(Locale.ROOT).contains(lowerKw)
                    && (wf.displayName() == null || !wf.displayName().toLowerCase(Locale.ROOT).contains(lowerKw))) {
                continue;
            }
            Map<String, String> cache = tenantDefCaches.computeIfAbsent(
                    wf.tenantId(), this::loadTenantDefinitionGroupMap);
            if (isPersistedDagAllowed(auth, wf.tenantId(), wf.dagJson(), cache, null, null)) {
                accessible.add(wf);
            }
        }
        PageResult<WorkflowDefinition> sliced = slicePage(accessible, query.page(), query.size());
        return new ClientWorkflowProtocol.QueryWorkflowsResponse(
                sliced.items(), sliced.total(), sliced.page(), sliced.size());
    }

    public WorkflowDag validateDag(AuthenticatedWorker auth, ClientWorkflowProtocol.ValidateDagPayload payload) {
        String tenantId = normalizeTenant(payload.tenantId());
        authorizeDraftDag(auth, tenantId, null, payload.dagJson());
        return workflowClient.validateDag(tenantId, payload.dagJson());
    }

    // ===== 2. WorkflowRevision 审计查询与回滚 =====

    public ClientWorkflowProtocol.QueryWorkflowRevisionsResponse queryWorkflowRevisions(
            AuthenticatedWorker auth, ClientWorkflowProtocol.QueryWorkflowRevisionsPayload payload) {
        String tenantId = normalizeTenant(payload.tenantId());
        String workflowKey = requireWorkflowKey(payload.workflowKey());
        int safePage = Math.max(1, payload.page());
        int safeSize = payload.size() <= 0
                ? WorkflowRevisionQuery.DEFAULT_SIZE
                : Math.min(payload.size(), WorkflowRevisionQuery.MAX_SIZE);
        if (auth.boundWorkerGroup() == null) {
            PageResult<WorkflowRevision> page = workflowClient.queryWorkflowRevisions(
                    tenantId, workflowKey, payload.action(), safePage, safeSize);
            return new ClientWorkflowProtocol.QueryWorkflowRevisionsResponse(
                    page.items(), page.total(), page.page(), page.size());
        }

        Optional<WorkflowDefinition> existingOpt = workflowDefinitionStore.findByKey(tenantId, workflowKey);
        if (existingOpt.isEmpty()) {
            return new ClientWorkflowProtocol.QueryWorkflowRevisionsResponse(List.of(), 0L, safePage, safeSize);
        }
        WorkflowDefinition existing = existingOpt.get();
        Map<String, String> defGroupCache = loadTenantDefinitionGroupMap(tenantId);
        requirePersistedDagAllowed(auth, tenantId, existing.dagJson(), defGroupCache, null, null);

        // 单组强绑定模式下按历史快照全包含过滤并遮蔽跨组前序 Diff，严防经修订列表泄露跨组拓扑
        List<WorkflowRevision> ascAll = workflowRevisionStore.findAllByWorkflowId(existing.id());
        List<WorkflowRevision> accessible = new ArrayList<>();
        for (int i = ascAll.size() - 1; i >= 0; i--) {
            WorkflowRevision rev = ascAll.get(i);
            if (payload.action() != null && rev.action() != payload.action()) {
                continue;
            }
            WorkflowRevisionSnapshot snapshot = parseRevisionSnapshotQuietly(rev);
            if (snapshot == null || !isPersistedDagAllowed(auth, tenantId, snapshot.dagJson(), defGroupCache, null, null)) {
                continue;
            }
            accessible.add(sanitizeRevisionDiffForBoundGroup(auth, tenantId, rev, defGroupCache));
        }
        PageResult<WorkflowRevision> sliced = slicePage(accessible, safePage, safeSize);
        return new ClientWorkflowProtocol.QueryWorkflowRevisionsResponse(
                sliced.items(), sliced.total(), sliced.page(), sliced.size());
    }

    public ClientWorkflowProtocol.WorkflowRevisionLookupResponse findWorkflowRevision(
            AuthenticatedWorker auth, ClientWorkflowProtocol.GetWorkflowRevisionPayload payload) {
        String tenantId = normalizeTenant(payload.tenantId());
        String workflowKey = requireWorkflowKey(payload.workflowKey());
        if (auth.boundWorkerGroup() == null) {
            Optional<WorkflowRevision> rev = workflowClient.findWorkflowRevision(tenantId, workflowKey, payload.revisionNo());
            return rev.map(r -> new ClientWorkflowProtocol.WorkflowRevisionLookupResponse(true, r))
                    .orElseGet(() -> new ClientWorkflowProtocol.WorkflowRevisionLookupResponse(false, null));
        }

        Optional<WorkflowDefinition> existingOpt = workflowDefinitionStore.findByKey(tenantId, workflowKey);
        if (existingOpt.isEmpty()) {
            return new ClientWorkflowProtocol.WorkflowRevisionLookupResponse(false, null);
        }
        Map<String, String> defGroupCache = loadTenantDefinitionGroupMap(tenantId);
        requirePersistedDagAllowed(auth, tenantId, existingOpt.get().dagJson(), defGroupCache, null, null);
        Optional<WorkflowRevision> revOpt = workflowRevisionStore.findByRevisionNo(
                existingOpt.get().id(), payload.revisionNo());
        if (revOpt.isEmpty()) {
            return new ClientWorkflowProtocol.WorkflowRevisionLookupResponse(false, null);
        }
        WorkflowRevision rev = revOpt.get();
        WorkflowRevisionSnapshot snapshot = parseRevisionSnapshotStrict(rev, payload.revisionNo());
        requirePersistedDagAllowed(auth, tenantId, snapshot.dagJson(), defGroupCache, null, null);
        WorkflowRevision safeRev = sanitizeRevisionDiffForBoundGroup(auth, tenantId, rev, defGroupCache);
        return new ClientWorkflowProtocol.WorkflowRevisionLookupResponse(true, safeRev);
    }

    public ClientWorkflowProtocol.WorkflowRevisionListResponse listWorkflowRevisions(
            AuthenticatedWorker auth, ClientWorkflowProtocol.WorkflowKeyPayload payload) {
        String tenantId = normalizeTenant(payload.tenantId());
        String workflowKey = requireWorkflowKey(payload.workflowKey());
        if (auth.boundWorkerGroup() == null) {
            return new ClientWorkflowProtocol.WorkflowRevisionListResponse(
                    workflowClient.listWorkflowRevisions(tenantId, workflowKey));
        }
        Optional<WorkflowDefinition> existingOpt = workflowDefinitionStore.findByKey(tenantId, workflowKey);
        if (existingOpt.isEmpty()) {
            return new ClientWorkflowProtocol.WorkflowRevisionListResponse(List.of());
        }
        Map<String, String> defGroupCache = loadTenantDefinitionGroupMap(tenantId);
        requirePersistedDagAllowed(auth, tenantId, existingOpt.get().dagJson(), defGroupCache, null, null);

        List<WorkflowRevision> ascAll = workflowRevisionStore.findAllByWorkflowId(existingOpt.get().id());
        List<WorkflowRevision> accessible = new ArrayList<>();
        for (WorkflowRevision rev : ascAll) {
            WorkflowRevisionSnapshot snapshot = parseRevisionSnapshotQuietly(rev);
            if (snapshot == null || !isPersistedDagAllowed(auth, tenantId, snapshot.dagJson(), defGroupCache, null, null)) {
                continue;
            }
            accessible.add(sanitizeRevisionDiffForBoundGroup(auth, tenantId, rev, defGroupCache));
        }
        return new ClientWorkflowProtocol.WorkflowRevisionListResponse(accessible);
    }

    public RollbackWorkflowResult rollbackWorkflow(AuthenticatedWorker auth,
                                                   RollbackWorkflowDefinitionRequest request) {
        if (auth.boundWorkerGroup() == null) {
            return workflowClient.rollbackWorkflow(request);
        }
        WorkflowDefinition existing = workflowDefinitionStore.findByKey(request.tenantId(), request.workflowKey())
                .orElseThrow(() -> new JobResourceNotFoundException(
                        "未找到目标 WorkflowDefinition: tenantId=" + request.tenantId()
                                + ", workflowKey=" + request.workflowKey()));
        Map<String, String> defGroupCache = loadTenantDefinitionGroupMap(existing.tenantId());
        requirePersistedDagAllowed(auth, existing.tenantId(), existing.dagJson(), defGroupCache, null, null);

        if (request.expectedVersion() != null && !request.expectedVersion().equals(existing.version())) {
            throw new JobConflictException(
                    JobConflictException.CODE_VERSION_CONFLICT,
                    "WorkflowDefinition 乐观锁版本冲突: workflowKey=" + existing.workflowKey()
                            + ", expectedVersion=" + request.expectedVersion()
                            + ", currentVersion=" + existing.version()
            );
        }
        Optional<WorkflowRevision> targetRev = workflowRevisionStore.findByRevisionNo(
                existing.id(), request.targetRevisionNo());
        if (targetRev.isPresent()) {
            WorkflowRevisionSnapshot snapshot = parseRevisionSnapshotStrict(targetRev.get(), request.targetRevisionNo());
            requirePersistedDagAllowed(auth, existing.tenantId(), snapshot.dagJson(), defGroupCache, null, null);
        }
        // 强制钉住已鉴权版本的乐观锁，封堵跨组回滚 TOCTOU 竞态
        RollbackWorkflowDefinitionRequest pinned = new RollbackWorkflowDefinitionRequest(
                request.tenantId(),
                request.workflowKey(),
                request.targetRevisionNo(),
                existing.version(),
                request.reason(),
                request.updatedBy()
        );
        return workflowClient.rollbackWorkflow(pinned);
    }

    // ===== 3. WorkflowRun 触发、追踪、取消与不可变断点续跑 =====

    public ClientWorkflowProtocol.TriggerWorkflowResponse triggerWorkflow(
            AuthenticatedWorker auth, ClientWorkflowProtocol.TriggerWorkflowPayload payload) {
        String tenantId = normalizeTenant(payload.tenantId());
        String workflowKey = requireWorkflowKey(payload.workflowKey());
        String effectiveBizKey = trimToNull(payload.bizKey());

        if (auth.boundWorkerGroup() != null) {
            WorkflowDefinition existing = workflowDefinitionStore.findByKey(tenantId, workflowKey)
                    .orElseThrow(() -> new JobResourceNotFoundException(
                            "未找到目标 WorkflowDefinition: tenantId=" + tenantId + ", workflowKey=" + workflowKey));
            Map<String, String> defGroupCache = loadTenantDefinitionGroupMap(tenantId);
            requirePersistedDagAllowed(auth, tenantId, existing.dagJson(), defGroupCache, null, null);
            if (effectiveBizKey != null) {
                requireActiveBizKeyRunsAllowed(auth, tenantId, workflowKey, effectiveBizKey, defGroupCache);
            }
        }

        if (payload.scheduledAt() != null && payload.delayMs() != null) {
            throw new JobValidationException(JobValidationException.CODE_INVALID_ARGUMENT,
                    "scheduledAt 与 delayMs 不能同时指定");
        }
        TriggerWorkflowRequest.Builder builder = TriggerWorkflowRequest.builder(workflowKey)
                .tenantId(tenantId)
                .conflictPolicy(payload.conflictPolicy())
                .triggerSource(payload.triggerSource())
                .triggeredBy(payload.triggeredBy());
        if (payload.inputSpecified() || payload.inputJson() != null) {
            builder.input(new RawJson(payload.inputJson() == null ? "" : payload.inputJson()));
        }
        if (payload.delayMs() != null) {
            builder.delay(Duration.ofMillis(payload.delayMs()));
        } else if (payload.scheduledAt() != null) {
            builder.scheduledAt(payload.scheduledAt());
        }
        if (effectiveBizKey != null) {
            builder.bizKey(effectiveBizKey);
        }
        return new ClientWorkflowProtocol.TriggerWorkflowResponse(workflowClient.triggerWorkflow(builder.build()));
    }

    public ClientWorkflowProtocol.WorkflowRunLookupResponse findWorkflowRun(
            AuthenticatedWorker auth, ClientWorkflowProtocol.WorkflowRunIdPayload payload) {
        String runId = trimToNull(payload.runId());
        if (runId == null) {
            return new ClientWorkflowProtocol.WorkflowRunLookupResponse(false, null);
        }
        Optional<WorkflowRun> found = workflowClient.findWorkflowRun(runId);
        if (found.isEmpty()) {
            return new ClientWorkflowProtocol.WorkflowRunLookupResponse(false, null);
        }
        if (auth.boundWorkerGroup() != null) {
            List<WorkflowNodeRun> nodes = workflowRunStore.findNodesByRunId(runId);
            requirePersistedDagAllowed(auth, found.get().tenantId(), found.get().dagSnapshotJson(), null, nodes, null);
        }
        return new ClientWorkflowProtocol.WorkflowRunLookupResponse(true, found.get());
    }

    public ClientWorkflowProtocol.WorkflowRunDetailLookupResponse findWorkflowRunDetail(
            AuthenticatedWorker auth, ClientWorkflowProtocol.WorkflowRunIdPayload payload) {
        String runId = trimToNull(payload.runId());
        if (runId == null) {
            return new ClientWorkflowProtocol.WorkflowRunDetailLookupResponse(false, null);
        }
        Optional<WorkflowRunDetail> found = workflowClient.findWorkflowRunDetail(runId);
        if (found.isEmpty()) {
            return new ClientWorkflowProtocol.WorkflowRunDetailLookupResponse(false, null);
        }
        if (auth.boundWorkerGroup() != null) {
            WorkflowRunDetail detail = found.get();
            requirePersistedDagAllowed(
                    auth, detail.run().tenantId(), detail.run().dagSnapshotJson(), null, detail.nodes(), null);
        }
        return new ClientWorkflowProtocol.WorkflowRunDetailLookupResponse(true, found.get());
    }

    public ClientWorkflowProtocol.WorkflowNodeRunListResponse listWorkflowNodeRuns(
            AuthenticatedWorker auth, ClientWorkflowProtocol.WorkflowRunIdPayload payload) {
        String runId = trimToNull(payload.runId());
        if (runId == null) {
            return new ClientWorkflowProtocol.WorkflowNodeRunListResponse(List.of());
        }
        if (auth.boundWorkerGroup() != null) {
            Optional<WorkflowRunDetail> detail = workflowRunStore.findDetailById(runId);
            if (detail.isEmpty()) {
                return new ClientWorkflowProtocol.WorkflowNodeRunListResponse(List.of());
            }
            requirePersistedDagAllowed(auth, detail.get().run().tenantId(),
                    detail.get().run().dagSnapshotJson(), null, detail.get().nodes(), null);
            return new ClientWorkflowProtocol.WorkflowNodeRunListResponse(detail.get().nodes());
        }
        return new ClientWorkflowProtocol.WorkflowNodeRunListResponse(workflowClient.listWorkflowNodeRuns(runId));
    }

    public ClientWorkflowProtocol.QueryWorkflowRunsResponse queryWorkflowRuns(
            AuthenticatedWorker auth, ClientWorkflowProtocol.QueryWorkflowRunsPayload payload) {
        WorkflowRunQuery query = new WorkflowRunQuery(
                payload.tenantId(), payload.workflowKey(), payload.status(),
                payload.bizKey(), payload.page(), payload.size());
        if (auth.boundWorkerGroup() == null) {
            PageResult<WorkflowRun> page = workflowClient.queryWorkflowRuns(query);
            return new ClientWorkflowProtocol.QueryWorkflowRunsResponse(
                    page.items(), page.total(), page.page(), page.size());
        }

        Map<String, Map<String, String>> tenantDefCaches = new LinkedHashMap<>();
        Map<String, String> sharedExecGroupCache = new LinkedHashMap<>();
        List<WorkflowRun> accessible = new ArrayList<>();
        int scanPage = 1;
        boolean truncatedByScanCap = false;
        while (scanPage <= MAX_INTERNAL_SCAN_PAGES) {
            PageResult<WorkflowRun> batch = workflowRunStore.query(new WorkflowRunQuery(
                    query.tenantId(), query.workflowKey(), query.status(), query.bizKey(),
                    scanPage, INTERNAL_SCAN_BATCH_SIZE));
            if (batch.items().isEmpty()) {
                break;
            }
            for (WorkflowRun run : batch.items()) {
                Map<String, String> cache = tenantDefCaches.computeIfAbsent(
                        run.tenantId(), this::loadTenantDefinitionGroupMap);
                if (canQuickRejectBySnapshot(auth.boundWorkerGroup(), run.dagSnapshotJson(), cache)) {
                    continue;
                }
                List<WorkflowNodeRun> nodes = workflowRunStore.findNodesByRunId(run.id());
                if (isPersistedDagAllowed(auth, run.tenantId(), run.dagSnapshotJson(), cache, nodes, sharedExecGroupCache)) {
                    accessible.add(run);
                }
            }
            if ((long) scanPage * INTERNAL_SCAN_BATCH_SIZE >= batch.total()) {
                break;
            }
            if (scanPage == MAX_INTERNAL_SCAN_PAGES) {
                truncatedByScanCap = true;
                break;
            }
            scanPage++;
        }
        if (truncatedByScanCap) {
            log.warn("单组绑定远程客户端查询 WorkflowRun 触及扫描上限 ({} 条)，建议按 workflowKey / status / bizKey 缩小筛选范围: boundWorkerGroup={}",
                    (long) MAX_INTERNAL_SCAN_PAGES * INTERNAL_SCAN_BATCH_SIZE, auth.boundWorkerGroup());
        }
        PageResult<WorkflowRun> sliced = slicePage(accessible, query.page(), query.size());
        return new ClientWorkflowProtocol.QueryWorkflowRunsResponse(
                sliced.items(), sliced.total(), sliced.page(), sliced.size());
    }

    public ClientWorkflowProtocol.CancelWorkflowRunResponse cancelWorkflowRun(
            AuthenticatedWorker auth, ClientWorkflowProtocol.WorkflowRunIdPayload payload) {
        String runId = trimToNull(payload.runId());
        if (runId == null) {
            return new ClientWorkflowProtocol.CancelWorkflowRunResponse(CancelResult.NOT_FOUND);
        }
        if (auth.boundWorkerGroup() != null) {
            Optional<WorkflowRunDetail> detail = workflowRunStore.findDetailById(runId);
            if (detail.isEmpty()) {
                return new ClientWorkflowProtocol.CancelWorkflowRunResponse(CancelResult.NOT_FOUND);
            }
            requirePersistedDagAllowed(auth, detail.get().run().tenantId(),
                    detail.get().run().dagSnapshotJson(), null, detail.get().nodes(), null);
        }
        return new ClientWorkflowProtocol.CancelWorkflowRunResponse(workflowClient.cancelWorkflowRun(runId));
    }

    public ClientWorkflowProtocol.CancelWorkflowRunResponse cancelWorkflowRunByBizKey(
            AuthenticatedWorker auth, ClientWorkflowProtocol.CancelWorkflowRunByBizKeyPayload payload) {
        String tenantId = normalizeTenant(payload.tenantId());
        String workflowKey = trimToNull(payload.workflowKey());
        String bizKey = trimToNull(payload.bizKey());
        if (workflowKey == null || bizKey == null) {
            return new ClientWorkflowProtocol.CancelWorkflowRunResponse(CancelResult.NOT_FOUND);
        }
        if (auth.boundWorkerGroup() != null) {
            Map<String, String> defGroupCache = loadTenantDefinitionGroupMap(tenantId);
            Optional<WorkflowDefinition> existing = workflowDefinitionStore.findByKey(tenantId, workflowKey);
            if (existing.isPresent()) {
                requirePersistedDagAllowed(auth, tenantId, existing.get().dagJson(), defGroupCache, null, null);
            }
            requireActiveBizKeyRunsAllowed(auth, tenantId, workflowKey, bizKey, defGroupCache);
            if (existing.isEmpty()) {
                return new ClientWorkflowProtocol.CancelWorkflowRunResponse(CancelResult.NOT_FOUND);
            }
        }
        return new ClientWorkflowProtocol.CancelWorkflowRunResponse(
                workflowClient.cancelWorkflowRunByBizKey(tenantId, workflowKey, bizKey));
    }

    public WorkflowRun resumeWorkflowRun(AuthenticatedWorker auth,
                                         ClientWorkflowProtocol.ResumeWorkflowPayload payload) {
        String runId = JobInputValidator.requireNonBlankWithinLength(
                payload.runId(), "runId", JobInputValidator.MAX_ID_LENGTH);
        if (auth.boundWorkerGroup() != null) {
            WorkflowRunDetail detail = workflowRunStore.findDetailById(runId)
                    .orElseThrow(() -> new JobResourceNotFoundException("未找到目标 WorkflowRun: " + runId));
            requirePersistedDagAllowed(auth, detail.run().tenantId(),
                    detail.run().dagSnapshotJson(), null, detail.nodes(), null);
        }
        if (payload.scheduledAt() != null && payload.delayMs() != null) {
            throw new JobValidationException(JobValidationException.CODE_INVALID_ARGUMENT,
                    "delayMs 与 scheduledAt 不能同时指定");
        }
        ResumeWorkflowRequest.Builder builder = ResumeWorkflowRequest.builder(runId)
                .triggeredBy(payload.triggeredBy());
        if (payload.fromNodeIds() != null && !payload.fromNodeIds().isEmpty()) {
            builder.fromNodeIds(payload.fromNodeIds());
        }
        if (payload.inputOverridden()) {
            builder.input(payload.inputJson() == null ? null : new RawJson(payload.inputJson()));
        }
        if (payload.delayMs() != null) {
            builder.delay(Duration.ofMillis(payload.delayMs()));
        } else if (payload.scheduledAt() != null) {
            builder.scheduledAt(payload.scheduledAt());
        }
        if (payload.bizKey() != null) {
            builder.bizKey(payload.bizKey());
        }
        return workflowClient.resumeWorkflowRun(builder.build());
    }

    // ===== 4. HMAC 单组强绑定全包含工作组校验 =====

    private void requireActiveBizKeyRunsAllowed(AuthenticatedWorker auth,
                                                String tenantId,
                                                String workflowKey,
                                                String bizKey,
                                                Map<String, String> defGroupCache) {
        for (WorkflowRunStatus activeStatus : List.of(WorkflowRunStatus.PENDING, WorkflowRunStatus.RUNNING)) {
            PageResult<WorkflowRun> activePage = workflowRunStore.query(
                    new WorkflowRunQuery(tenantId, workflowKey, activeStatus, bizKey, 1, 20));
            for (WorkflowRun run : activePage.items()) {
                List<WorkflowNodeRun> nodes = workflowRunStore.findNodesByRunId(run.id());
                requirePersistedDagAllowed(auth, tenantId, run.dagSnapshotJson(), defGroupCache, nodes, null);
            }
        }
    }

    private void authorizeDraftDag(AuthenticatedWorker auth,
                                   String tenantId,
                                   WorkflowDag typedDag,
                                   String rawDagJson) {
        if (auth.boundWorkerGroup() == null) {
            return;
        }
        Set<String> refKeys;
        boolean hasAnyNode;
        if (typedDag != null) {
            hasAnyNode = !typedDag.nodes().isEmpty();
            refKeys = typedDag.referencedDefinitionKeys();
        } else {
            Optional<ExtractedDagRefs> extracted = extractReferencedDefinitionKeysStrict(rawDagJson);
            if (extracted.isEmpty()) {
                return;
            }
            hasAnyNode = extracted.get().nodeCount() > 0;
            refKeys = extracted.get().definitionKeys();
        }
        if (hasAnyNode && refKeys.isEmpty()) {
            auth.requireAllowedWorkerGroup("<unassigned>");
        }
        for (String defKey : refKeys) {
            definitionStore.findByKey(tenantId, defKey)
                    .ifPresent(def -> auth.requireAllowedWorkerGroup(def.workerGroup()));
        }
    }

    private void requirePersistedDagAllowed(AuthenticatedWorker auth,
                                            String tenantId,
                                            String dagJson,
                                            Map<String, String> defGroupCache,
                                            List<WorkflowNodeRun> nodeRuns,
                                            Map<String, String> sharedExecGroupCache) {
        if (auth.boundWorkerGroup() == null) {
            return;
        }
        String forbidden = findForbiddenGroup(
                auth.boundWorkerGroup(), tenantId, dagJson, defGroupCache, nodeRuns, sharedExecGroupCache);
        if (forbidden != null) {
            auth.requireAllowedWorkerGroup(forbidden);
        }
    }

    private boolean isPersistedDagAllowed(AuthenticatedWorker auth,
                                          String tenantId,
                                          String dagJson,
                                          Map<String, String> defGroupCache,
                                          List<WorkflowNodeRun> nodeRuns,
                                          Map<String, String> sharedExecGroupCache) {
        if (auth.boundWorkerGroup() == null) {
            return true;
        }
        return findForbiddenGroup(
                auth.boundWorkerGroup(), tenantId, dagJson, defGroupCache, nodeRuns, sharedExecGroupCache) == null;
    }

    private boolean canQuickRejectBySnapshot(String boundGroup,
                                             String dagSnapshotJson,
                                             Map<String, String> defGroupCache) {
        Optional<ExtractedDagRefs> extractedOpt = extractReferencedDefinitionKeysStrict(dagSnapshotJson);
        if (extractedOpt.isEmpty()) {
            return true;
        }
        Set<String> refKeys = extractedOpt.get().definitionKeys();
        if (refKeys.isEmpty()) {
            return true;
        }
        for (String defKey : refKeys) {
            String currentGroup = defGroupCache.get(defKey);
            if (currentGroup != null && !boundGroup.equals(currentGroup)) {
                return true;
            }
        }
        return false;
    }

    private String findForbiddenGroup(String boundGroup,
                                      String tenantId,
                                      String dagJson,
                                      Map<String, String> defGroupCache,
                                      List<WorkflowNodeRun> nodeRuns,
                                      Map<String, String> sharedExecGroupCache) {
        Optional<ExtractedDagRefs> extractedOpt = extractReferencedDefinitionKeysStrict(dagJson);
        if (extractedOpt.isEmpty()) {
            return "<invalid-dag>";
        }
        Map<String, String> execGroupCache = resolveExecutionGroupCache(nodeRuns, sharedExecGroupCache);
        Map<String, Set<String>> nodeExecGroupsByDefKey = indexNodeExecGroups(nodeRuns, execGroupCache);
        boolean resolvedAnyGroupAtAll = false;

        for (String defKey : extractedOpt.get().definitionKeys()) {
            boolean resolvedAny = false;
            String currentGroup = lookupDefinitionWorkerGroup(tenantId, defKey, defGroupCache);
            if (currentGroup != null) {
                resolvedAny = true;
                resolvedAnyGroupAtAll = true;
                if (!boundGroup.equals(currentGroup)) {
                    return currentGroup;
                }
            }
            for (String histGroup : nodeExecGroupsByDefKey.getOrDefault(defKey, Set.of())) {
                resolvedAny = true;
                resolvedAnyGroupAtAll = true;
                if (!boundGroup.equals(histGroup)) {
                    return histGroup;
                }
            }
            if (!resolvedAny) {
                return "unknown:" + defKey;
            }
        }
        if (nodeRuns != null) {
            for (WorkflowNodeRun node : nodeRuns) {
                if (node.nodeType() != WorkflowNodeType.TASK) {
                    continue;
                }
                String execGroup = node.executionId() == null ? null : execGroupCache.get(node.executionId());
                if (execGroup != null) {
                    resolvedAnyGroupAtAll = true;
                    if (!boundGroup.equals(execGroup)) {
                        return execGroup;
                    }
                }
                String reusedGroup = node.reusedFromExecutionId() == null
                        ? null : execGroupCache.get(node.reusedFromExecutionId());
                if (reusedGroup != null) {
                    resolvedAnyGroupAtAll = true;
                    if (!boundGroup.equals(reusedGroup)) {
                        return reusedGroup;
                    }
                }
            }
        }
        if (!resolvedAnyGroupAtAll) {
            return "<unassigned>";
        }
        return null;
    }

    private WorkflowRevision sanitizeRevisionDiffForBoundGroup(AuthenticatedWorker auth,
                                                               String tenantId,
                                                               WorkflowRevision rev,
                                                               Map<String, String> defGroupCache) {
        if (auth.boundWorkerGroup() == null || rev.diffSummary() == null || rev.diffSummary().isBlank()) {
            return rev;
        }
        WorkflowRevisionDiff diff;
        try {
            diff = rev.parseDiff(jsonCodec);
        } catch (RuntimeException ex) {
            return rev;
        }
        if (diff == null || diff.isEmpty()) {
            return rev;
        }
        boolean redactedAny = false;
        List<DefinitionRevisionDiffItem> safeChanges = new ArrayList<>(diff.changes().size());
        for (DefinitionRevisionDiffItem item : diff.changes()) {
            if ("dagJson".equals(item.field()) && item.before() != null && !item.before().isBlank()) {
                if (!isPersistedDagAllowed(auth, tenantId, item.before(), defGroupCache, null, null)) {
                    redactedAny = true;
                    safeChanges.add(new DefinitionRevisionDiffItem(
                            item.field(), REDACTED_CROSS_GROUP_DAG, item.after()));
                    continue;
                }
            }
            safeChanges.add(item);
        }
        if (!redactedAny) {
            return rev;
        }
        String safeDiffJson = jsonCodec.toJson(new WorkflowRevisionDiff(safeChanges, WorkflowDagDiff.empty()));
        return new WorkflowRevision(
                rev.id(), rev.tenantId(), rev.workflowId(), rev.workflowKey(),
                rev.revisionNo(), rev.action(), rev.rollbackFromRevision(),
                rev.reason(), rev.operator(), rev.snapshotJson(), safeDiffJson, rev.createdAt());
    }

    private Optional<ExtractedDagRefs> extractReferencedDefinitionKeysStrict(String dagJson) {
        if (dagJson == null || dagJson.isBlank()) {
            return Optional.empty();
        }
        Object parsed;
        try {
            parsed = jsonCodec.fromJson(dagJson, Object.class);
        } catch (RuntimeException ex) {
            return Optional.empty();
        }
        if (!(parsed instanceof Map<?, ?> root)) {
            return Optional.empty();
        }
        Object rawNodesObj = root.get("nodes");
        if (!(rawNodesObj instanceof List<?> rawNodes)) {
            return Optional.empty();
        }
        Set<String> keys = new LinkedHashSet<>();
        for (Object item : rawNodes) {
            if (!(item instanceof Map<?, ?> nodeMap)) {
                return Optional.empty();
            }
            Object typeObj = nodeMap.get("type");
            if (typeObj != null && WorkflowNodeType.TASK.name().equals(String.valueOf(typeObj).trim())) {
                Object defKeyObj = nodeMap.get("definitionKey");
                if (!(defKeyObj instanceof String s) || s.isBlank()) {
                    return Optional.empty();
                }
                keys.add(s.trim());
            }
        }
        return Optional.of(new ExtractedDagRefs(rawNodes.size(), Collections.unmodifiableSet(keys)));
    }

    private Map<String, String> loadTenantDefinitionGroupMap(String tenantId) {
        List<JobDefinition> defs = definitionStore.findAllByTenant(tenantId);
        Map<String, String> map = new LinkedHashMap<>(defs.size() * 2);
        for (JobDefinition def : defs) {
            map.put(def.definitionKey(), def.workerGroup());
        }
        return map;
    }

    private String lookupDefinitionWorkerGroup(String tenantId,
                                               String defKey,
                                               Map<String, String> defGroupCache) {
        if (defGroupCache != null && defGroupCache.containsKey(defKey)) {
            return defGroupCache.get(defKey);
        }
        Optional<JobDefinition> defOpt = definitionStore.findByKey(tenantId, defKey);
        if (defOpt.isPresent()) {
            String group = defOpt.get().workerGroup();
            if (defGroupCache != null) {
                defGroupCache.put(defKey, group);
            }
            return group;
        }
        return null;
    }

    private Map<String, String> resolveExecutionGroupCache(List<WorkflowNodeRun> nodes,
                                                           Map<String, String> sharedCache) {
        if (nodes == null || nodes.isEmpty()) {
            return Map.of();
        }
        Map<String, String> cache = sharedCache != null ? sharedCache : new LinkedHashMap<>();
        for (WorkflowNodeRun node : nodes) {
            if (node.nodeType() != WorkflowNodeType.TASK) {
                continue;
            }
            cacheExecutionGroup(cache, node.executionId());
            cacheExecutionGroup(cache, node.reusedFromExecutionId());
        }
        return cache;
    }

    private void cacheExecutionGroup(Map<String, String> cache, String executionId) {
        if (executionId == null || executionId.isBlank() || cache.containsKey(executionId)) {
            return;
        }
        Optional<JobExecution> execOpt = executionStore.findById(executionId);
        execOpt.ifPresent(exec -> cache.put(executionId, exec.workerGroup()));
    }

    private static Map<String, Set<String>> indexNodeExecGroups(List<WorkflowNodeRun> nodeRuns,
                                                                Map<String, String> execGroupCache) {
        if (nodeRuns == null || nodeRuns.isEmpty() || execGroupCache.isEmpty()) {
            return Map.of();
        }
        Map<String, Set<String>> map = new LinkedHashMap<>();
        for (WorkflowNodeRun node : nodeRuns) {
            if (node.nodeType() != WorkflowNodeType.TASK || node.definitionKey() == null) {
                continue;
            }
            addGroup(map, node.definitionKey(), execGroupCache.get(node.executionId()));
            addGroup(map, node.definitionKey(), execGroupCache.get(node.reusedFromExecutionId()));
        }
        return map;
    }

    private static void addGroup(Map<String, Set<String>> map, String key, String group) {
        if (group != null && !group.isBlank()) {
            map.computeIfAbsent(key, k -> new LinkedHashSet<>()).add(group);
        }
    }

    private WorkflowRevisionSnapshot parseRevisionSnapshotStrict(WorkflowRevision revision, long revisionNo) {
        try {
            WorkflowRevisionSnapshot snapshot = revision.parseSnapshot(jsonCodec);
            if (snapshot == null) {
                throw new JobValidationException(JobValidationException.CODE_INVALID_JSON,
                        "目标历史工作流修订快照为空: revisionNo=" + revisionNo);
            }
            return snapshot;
        } catch (JobValidationException ex) {
            throw ex;
        } catch (RuntimeException ex) {
            throw new JobValidationException(JobValidationException.CODE_INVALID_JSON,
                    "目标历史工作流修订快照 JSON 无法解析: revisionNo=" + revisionNo, ex);
        }
    }

    private WorkflowRevisionSnapshot parseRevisionSnapshotQuietly(WorkflowRevision revision) {
        try {
            return revision.parseSnapshot(jsonCodec);
        } catch (RuntimeException ex) {
            return null;
        }
    }

    private static <T> PageResult<T> slicePage(List<T> items, int page, int size) {
        long total = items.size();
        int fromIndex = (int) Math.min(total, (long) (page - 1) * size);
        int toIndex = (int) Math.min(total, (long) fromIndex + size);
        return new PageResult<>(page, size, total, items.subList(fromIndex, toIndex));
    }

    private static String normalizeTenant(String tenantId) {
        return JobInputValidator.defaultOrWithinLength(
                tenantId, TenantScope.DEFAULT_ID, "tenantId", JobInputValidator.MAX_TENANT_ID_LENGTH);
    }

    private static String requireWorkflowKey(String workflowKey) {
        return JobInputValidator.requireNonBlankWithinLength(
                workflowKey, "workflowKey", JobInputValidator.MAX_WORKFLOW_KEY_LENGTH);
    }

    private static String trimToNull(String value) {
        return JobInputValidator.trimToNull(value);
    }

    private record ExtractedDagRefs(int nodeCount, Set<String> definitionKeys) {
    }
}
