package io.github.atengk.job.admin.service;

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
import io.github.atengk.job.admin.dto.WorkflowNodeRunResponse;
import io.github.atengk.job.admin.dto.WorkflowRevisionDetailResponse;
import io.github.atengk.job.admin.dto.WorkflowRevisionSummaryResponse;
import io.github.atengk.job.admin.dto.WorkflowRunDetailResponse;
import io.github.atengk.job.admin.dto.WorkflowRunResponse;
import io.github.atengk.job.admin.exception.AdminBadRequestException;
import io.github.atengk.job.admin.exception.AdminNotFoundException;
import io.github.atengk.job.admin.exception.AdminWorkerGroupForbiddenException;
import io.github.atengk.job.admin.security.AdminContextResolver;
import io.github.atengk.job.admin.security.AdminRequestContext;
import io.github.atengk.job.admin.security.JobPrincipal;
import io.github.atengk.job.core.client.WorkflowClient;
import io.github.atengk.job.core.exception.JobConflictException;
import io.github.atengk.job.core.exception.JobValidationException;
import io.github.atengk.job.core.model.BizKeyConflictPolicy;
import io.github.atengk.job.core.model.CancelResult;
import io.github.atengk.job.core.model.CreateWorkflowDefinitionRequest;
import io.github.atengk.job.core.model.DefinitionRevisionDiffItem;
import io.github.atengk.job.core.model.DefinitionSource;
import io.github.atengk.job.core.model.JobDefinition;
import io.github.atengk.job.core.model.JobExecution;
import io.github.atengk.job.core.model.JobInputValidator;
import io.github.atengk.job.core.model.PageResult;
import io.github.atengk.job.core.model.RawJson;
import io.github.atengk.job.core.model.ResumeWorkflowRequest;
import io.github.atengk.job.core.model.RollbackWorkflowDefinitionRequest;
import io.github.atengk.job.core.model.RollbackWorkflowResult;
import io.github.atengk.job.core.model.TriggerSource;
import io.github.atengk.job.core.model.TriggerType;
import io.github.atengk.job.core.model.TriggerWorkflowRequest;
import io.github.atengk.job.core.model.UpdateWorkflowDefinitionRequest;
import io.github.atengk.job.core.model.WorkflowDag;
import io.github.atengk.job.core.model.WorkflowDagDiff;
import io.github.atengk.job.core.model.WorkflowDagEdge;
import io.github.atengk.job.core.model.WorkflowDagNode;
import io.github.atengk.job.core.model.WorkflowDefinition;
import io.github.atengk.job.core.model.WorkflowDefinitionQuery;
import io.github.atengk.job.core.model.WorkflowNodeRun;
import io.github.atengk.job.core.model.WorkflowNodeType;
import io.github.atengk.job.core.model.WorkflowRevision;
import io.github.atengk.job.core.model.WorkflowRevisionAction;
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
import io.github.atengk.job.engine.JobEngine;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.ArrayDeque;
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
 * 工作流控制面核心编排服务：承载 {@code WorkflowDefinition} 全生命周期管理、DAG 静态预校验、
 * {@code WorkflowRevision} Append-Only 审计查询与追加式回滚、{@code WorkflowRun} 触发/取消/详情追踪与
 * 不可变断点续跑，并严格落实 6 项固定权限之外的跨 {@code WorkerGroup} 全包含数据域安全护栏。
 *
 * <p>核心安全契约（全包含数据域校验）：</p>
 * <ol>
 *   <li>当 {@link JobPrincipal#allowedWorkerGroups()} 为空集合时，主体不受工作组数据域限制；</li>
 *   <li>当 {@code allowedWorkerGroups} 非空时，工作流（含草稿、在线定义、历史修订快照与历史/在途运行快照）
 *       必须至少包含 1 个可证实归属的 {@code TASK} 节点，且全部 {@code TASK} 节点归属的 {@code WorkerGroup}
 *       <strong>全部落入白名单</strong>，任一跨组节点、损坏节点或无工作组归属工作流均按 fail-closed
 *       拦截返回 {@code 403 WORKER_GROUP_FORBIDDEN}；</li>
 *   <li>历史修订列表、修订 Diff 与运行列表均按全包含规则过滤/遮蔽后再返回，杜绝借 Diff 或列表
 *       {@code total} 旁路泄露跨组拓扑；</li>
 *   <li>受限主体更新/回滚时强制钉住刚鉴权的乐观锁版本号，触发/按 {@code bizKey} 取消时同步校验在途活跃 Run
 *       固化快照，彻底封堵跨组 TOCTOU 竞态。</li>
 * </ol>
 *
 * @author Ateng
 * @since 2026-12-30
 */
public final class AdminWorkflowService {

    private static final Logger log = LoggerFactory.getLogger(AdminWorkflowService.class);
    private static final int INTERNAL_RUN_SCAN_BATCH_SIZE = 200;
    private static final int MAX_INTERNAL_RUN_SCAN_PAGES = 500;
    private static final String REDACTED_CROSS_GROUP_DAG = "[REDACTED: cross-worker-group snapshot]";

    private final WorkflowClient workflowClient;
    private final WorkflowDefinitionStore workflowDefinitionStore;
    private final WorkflowRevisionStore workflowRevisionStore;
    private final WorkflowRunStore workflowRunStore;
    private final JobDefinitionStore definitionStore;
    private final JobExecutionStore executionStore;
    private final JobJsonCodec jsonCodec;
    private final AdminContextResolver contextResolver;

    public AdminWorkflowService(JobEngine jobEngine, AdminContextResolver contextResolver) {
        Objects.requireNonNull(jobEngine, "jobEngine 不能为空");
        this.workflowClient = jobEngine.workflowClient();
        this.workflowDefinitionStore = jobEngine.workflowDefinitionStore();
        this.workflowRevisionStore = jobEngine.workflowRevisionStore();
        this.workflowRunStore = jobEngine.workflowRunStore();
        this.definitionStore = jobEngine.definitionStore();
        this.executionStore = jobEngine.executionStore();
        this.jsonCodec = jobEngine.jsonCodec();
        this.contextResolver = Objects.requireNonNull(contextResolver, "contextResolver 不能为空");
    }

    // ===== 1. WorkflowDefinition 分页检索、详情、预校验、CRUD 与启停 =====

    /**
     * 分页检索当前租户下的 {@code WorkflowDefinition}，对配置了 {@code allowedWorkerGroups} 的主体执行严格全包含过滤。
     */
    public PageResult<WorkflowDefinitionResponse> listWorkflows(AdminRequestContext ctx,
                                                                String keyword,
                                                                TriggerType triggerType,
                                                                Boolean enabled,
                                                                int page,
                                                                int size) {
        int safePage = Math.max(1, page);
        int safeSize = size <= 0 ? WorkflowDefinitionQuery.DEFAULT_SIZE : Math.min(size, WorkflowDefinitionQuery.MAX_SIZE);
        String tenantId = ctx.effectiveTenantId();
        String kw = trimToNull(keyword);
        Map<String, String> defGroupCache = loadTenantDefinitionGroupMap(tenantId);

        if (ctx.principal().allowedWorkerGroups().isEmpty()) {
            PageResult<WorkflowDefinition> raw = workflowDefinitionStore.query(
                    new WorkflowDefinitionQuery(tenantId, kw, triggerType, enabled, safePage, safeSize));
            List<WorkflowDefinitionResponse> items = raw.items().stream()
                    .map(wf -> toDefinitionResponse(wf, defGroupCache))
                    .toList();
            return new PageResult<>(raw.page(), raw.size(), raw.total(), items);
        }

        // 受限工作组主体按全包含规则过滤后再切片分页，确保 total 与页内数据零跨组泄露
        List<WorkflowDefinition> allTenantWorkflows = workflowDefinitionStore.findAllByTenant(tenantId);
        List<WorkflowDefinitionResponse> accessible = new ArrayList<>();
        String lowerKw = kw == null ? null : kw.toLowerCase(Locale.ROOT);
        for (WorkflowDefinition wf : allTenantWorkflows) {
            if (triggerType != null && wf.triggerType() != triggerType) {
                continue;
            }
            if (enabled != null && wf.enabled() != enabled) {
                continue;
            }
            if (lowerKw != null && !matchesKeyword(wf, lowerKw)) {
                continue;
            }
            ScopeCheckResult scope = checkPersistedDagScope(
                    ctx.principal(), tenantId, wf.dagJson(), defGroupCache, null, null);
            if (scope.allowed()) {
                accessible.add(WorkflowDefinitionResponse.from(
                        wf, parseDagQuietly(wf.dagJson()), scope.referencedWorkerGroups()));
            }
        }
        return slicePage(accessible, safePage, safeSize);
    }

    /**
     * 查询单个 {@code WorkflowDefinition} 详情，强校验租户隔离与跨 {@code WorkerGroup} 全包含权限。
     */
    public WorkflowDefinitionResponse getWorkflow(AdminRequestContext ctx, String workflowKey) {
        String normalizedKey = requireWorkflowKey(workflowKey);
        Map<String, String> defGroupCache = loadTenantDefinitionGroupMap(ctx.effectiveTenantId());
        WorkflowDefinition existing = requireWorkflowAccessible(ctx, normalizedKey, defGroupCache);
        return toDefinitionResponse(existing, defGroupCache);
    }

    /**
     * 静态预校验工作流 DAG（结构、Kahn 防环、条件引擎与同租户引用）并返回拓扑序与涉及工作组清单。
     */
    public ValidateWorkflowDagResponse validateWorkflowDag(AdminRequestContext ctx, ValidateWorkflowDagRequest req) {
        if (req == null) {
            throw new AdminBadRequestException("INVALID_ARGUMENT", "请求体不能为空");
        }
        String tenantId = ctx.effectiveTenantId();
        String rawDagJson = resolveDraftDagJson(req.dag(), req.dagJson());
        // 先行校验草稿涉及的同租户任务定义是否均在白名单工作组内，防止受限主体探测跨组定义
        authorizeDraftDagWorkerGroups(ctx.principal(), tenantId, req.dag(), rawDagJson);

        WorkflowDag validated = workflowClient.validateDag(tenantId, rawDagJson);
        String canonicalDagJson = jsonCodec.toJson(validated);
        List<String> topoOrder = computeTopologicalOrder(validated);
        List<String> referencedDefKeys = List.copyOf(validated.referencedDefinitionKeys());
        Map<String, String> defGroupCache = loadTenantDefinitionGroupMap(tenantId);
        List<String> referencedGroups = collectWorkerGroups(referencedDefKeys, defGroupCache);
        return new ValidateWorkflowDagResponse(
                true, validated, canonicalDagJson, topoOrder, referencedDefKeys, referencedGroups);
    }

    /**
     * 新建受管 {@code WorkflowDefinition}，强制校验 {@code global} 租户超管权与目标 DAG 全包含数据域。
     */
    public WorkflowDefinitionResponse createWorkflow(AdminRequestContext ctx, CreateWorkflowRequest req) {
        if (req == null) {
            throw new AdminBadRequestException("INVALID_ARGUMENT", "请求体不能为空");
        }
        String tenantId = ctx.effectiveTenantId();
        contextResolver.requireGlobalAdminIfNeeded(ctx, tenantId);
        String rawDagJson = resolveDraftDagJson(req.dag(), req.dagJson());
        authorizeDraftDagWorkerGroups(ctx.principal(), tenantId, req.dag(), rawDagJson);

        CreateWorkflowDefinitionRequest cmd = CreateWorkflowDefinitionRequest.builder(req.workflowKey())
                .tenantId(tenantId)
                .displayName(req.displayName())
                .description(req.description())
                .dag(req.dag())
                .dagJson(req.dag() == null ? rawDagJson : null)
                .triggerType(req.triggerType())
                .triggerConfig(req.triggerConfig())
                .defaultInput(req.defaultInput())
                .overlappingPolicy(req.overlappingPolicy())
                .misfirePolicy(req.misfirePolicy())
                .misfireThresholdMs(req.misfireThresholdMs())
                .failurePolicy(req.failurePolicy())
                .maxConcurrency(req.maxConcurrency())
                .maxQueueSize(req.maxQueueSize())
                .enabled(req.enabled())
                .alertFailureThreshold(req.alertFailureThreshold())
                .alertCooldownMs(req.alertCooldownMs())
                .calendarKey(req.calendarKey())
                .source(DefinitionSource.CONSOLE)
                .updatedBy(ctx.principal().userId())
                .reason(req.reason())
                .build();
        WorkflowDefinition created = workflowClient.createWorkflow(cmd);
        log.info("[AtengJob][Audit] 控制台新建 WorkflowDefinition: tenantId={}, workflowKey={}, actor={}",
                created.tenantId(), created.workflowKey(), ctx.principal().userId());
        return toDefinitionResponse(created, loadTenantDefinitionGroupMap(tenantId));
    }

    /**
     * 基于乐观锁版本更新 {@code WorkflowDefinition}，对既有拓扑与新拓扑双重执行全包含工作组校验，
     * 并对受限主体强制校验传入版本与已鉴权版本一致以封堵 TOCTOU 竞态。
     */
    public WorkflowDefinitionResponse updateWorkflow(AdminRequestContext ctx,
                                                     String workflowKey,
                                                     UpdateWorkflowRequest req) {
        if (req == null) {
            throw new AdminBadRequestException("INVALID_ARGUMENT", "请求体不能为空");
        }
        if (req.version() == null) {
            throw new AdminBadRequestException("VERSION_REQUIRED", "version 不能为空");
        }
        String normalizedKey = requireWorkflowKey(workflowKey);
        String tenantId = ctx.effectiveTenantId();
        Map<String, String> defGroupCache = loadTenantDefinitionGroupMap(tenantId);
        WorkflowDefinition existing = requireWorkflowAccessible(ctx, normalizedKey, defGroupCache);
        contextResolver.requireGlobalAdminIfNeeded(ctx, existing.tenantId());

        // 受限主体严禁以未来版本号绕过刚刚鉴权过的乐观锁版本
        if (!ctx.principal().allowedWorkerGroups().isEmpty() && !req.version().equals(existing.version())) {
            throw new JobConflictException(
                    JobConflictException.CODE_VERSION_CONFLICT,
                    "WorkflowDefinition 乐观锁版本冲突: workflowKey=" + existing.workflowKey()
                            + ", expectedVersion=" + req.version() + ", currentVersion=" + existing.version()
            );
        }

        // 若本次提交了新 DAG，同步对新拓扑执行全包含工作组鉴权，阻止借助更新将工作流扩展至无权工作组
        if (req.dag() != null || req.dagJson() != null) {
            String candidateDagJson = resolveDraftDagJson(req.dag(), req.dagJson());
            authorizeDraftDagWorkerGroups(ctx.principal(), tenantId, req.dag(), candidateDagJson);
        }

        UpdateWorkflowDefinitionRequest cmd = UpdateWorkflowDefinitionRequest.builder(existing.workflowKey(), req.version())
                .tenantId(existing.tenantId())
                .displayName(req.displayName())
                .description(req.description())
                .dag(req.dag())
                .dagJson(req.dag() == null ? req.dagJson() : null)
                .triggerType(req.triggerType())
                .triggerConfig(req.triggerConfig())
                .defaultInput(req.defaultInput())
                .overlappingPolicy(req.overlappingPolicy())
                .misfirePolicy(req.misfirePolicy())
                .misfireThresholdMs(req.misfireThresholdMs())
                .failurePolicy(req.failurePolicy())
                .maxConcurrency(req.maxConcurrency())
                .maxQueueSize(req.maxQueueSize())
                .enabled(req.enabled())
                .alertFailureThreshold(req.alertFailureThreshold())
                .alertCooldownMs(req.alertCooldownMs())
                .calendarKey(req.calendarKey())
                .updatedBy(ctx.principal().userId())
                .reason(req.reason())
                .build();
        WorkflowDefinition updated = workflowClient.updateWorkflow(cmd);
        log.info("[AtengJob][Audit] 控制台更新 WorkflowDefinition: tenantId={}, workflowKey={}, version={}, actor={}",
                updated.tenantId(), updated.workflowKey(), updated.version(), ctx.principal().userId());
        return toDefinitionResponse(updated, defGroupCache);
    }

    /**
     * 启用或停用指定 {@code WorkflowDefinition} 并追加 {@code ENABLE}/{@code DISABLE} 修订审计。
     */
    public WorkflowDefinitionResponse toggleWorkflow(AdminRequestContext ctx,
                                                     String workflowKey,
                                                     boolean enabled,
                                                     ToggleWorkflowRequest req) {
        String normalizedKey = requireWorkflowKey(workflowKey);
        Map<String, String> defGroupCache = loadTenantDefinitionGroupMap(ctx.effectiveTenantId());
        WorkflowDefinition existing = requireWorkflowAccessible(ctx, normalizedKey, defGroupCache);
        contextResolver.requireGlobalAdminIfNeeded(ctx, existing.tenantId());
        String reason = req == null ? null : req.reason();
        WorkflowDefinition reloaded = enabled
                ? workflowClient.enableWorkflow(existing.tenantId(), existing.workflowKey(), ctx.principal().userId(), reason)
                : workflowClient.disableWorkflow(existing.tenantId(), existing.workflowKey(), ctx.principal().userId(), reason);
        log.info("[AtengJob][Audit] 控制台切换 WorkflowDefinition 启停状态: tenantId={}, workflowKey={}, enabled={}, actor={}",
                existing.tenantId(), existing.workflowKey(), enabled, ctx.principal().userId());
        return toDefinitionResponse(reloaded, defGroupCache);
    }

    /**
     * 原子删除无活跃运行实例的 {@code WorkflowDefinition}。
     */
    public void deleteWorkflow(AdminRequestContext ctx, String workflowKey) {
        String normalizedKey = requireWorkflowKey(workflowKey);
        Map<String, String> defGroupCache = loadTenantDefinitionGroupMap(ctx.effectiveTenantId());
        WorkflowDefinition existing = requireWorkflowAccessible(ctx, normalizedKey, defGroupCache);
        contextResolver.requireGlobalAdminIfNeeded(ctx, existing.tenantId());
        workflowClient.deleteWorkflow(existing.tenantId(), existing.workflowKey());
        log.info("[AtengJob][Audit] 控制台删除 WorkflowDefinition: tenantId={}, workflowKey={}, actor={}",
                existing.tenantId(), existing.workflowKey(), ctx.principal().userId());
    }

    // ===== 2. WorkflowRevision 审计历史与一键追加式回滚 =====

    /**
     * 分页倒序查询指定工作流的变更修订历史与字段/拓扑联合 Diff；
     * 对配置了 {@code allowedWorkerGroups} 的主体逐条按全包含过滤历史版本并遮蔽跨组 {@code beforeValue} Diff。
     */
    public PageResult<WorkflowRevisionSummaryResponse> listWorkflowRevisions(AdminRequestContext ctx,
                                                                             String workflowKey,
                                                                             WorkflowRevisionAction action,
                                                                             int page,
                                                                             int size) {
        int safePage = Math.max(1, page);
        int safeSize = size <= 0 ? WorkflowRevisionQuery.DEFAULT_SIZE : Math.min(size, WorkflowRevisionQuery.MAX_SIZE);
        String normalizedKey = requireWorkflowKey(workflowKey);
        String tenantId = ctx.effectiveTenantId();
        Map<String, String> defGroupCache = loadTenantDefinitionGroupMap(tenantId);
        WorkflowDefinition existing = requireWorkflowAccessible(ctx, normalizedKey, defGroupCache);

        if (ctx.principal().allowedWorkerGroups().isEmpty()) {
            PageResult<WorkflowRevision> raw = workflowClient.queryWorkflowRevisions(
                    existing.tenantId(), existing.workflowKey(), action, safePage, safeSize);
            List<WorkflowRevisionSummaryResponse> items = raw.items().stream()
                    .map(rev -> WorkflowRevisionSummaryResponse.from(rev, jsonCodec))
                    .toList();
            return new PageResult<>(raw.page(), raw.size(), raw.total(), items);
        }

        // 受限主体：倒序全量校验历史快照并过滤掉任何越权历史版本，防止经列表或 Diff 旁路读取跨组拓扑
        List<WorkflowRevision> ascAll = workflowRevisionStore.findAllByWorkflowId(existing.id());
        List<WorkflowRevisionSummaryResponse> accessible = new ArrayList<>();
        for (int i = ascAll.size() - 1; i >= 0; i--) {
            WorkflowRevision rev = ascAll.get(i);
            if (action != null && rev.action() != action) {
                continue;
            }
            WorkflowRevisionSnapshot snapshot = parseRevisionSnapshotQuietly(rev);
            if (snapshot == null) {
                continue;
            }
            ScopeCheckResult scope = checkPersistedDagScope(
                    ctx.principal(), tenantId, snapshot.dagJson(), defGroupCache, null, null);
            if (!scope.allowed()) {
                continue;
            }
            WorkflowRevisionDiff safeDiff = sanitizeDiffForScope(
                    ctx.principal(), tenantId, rev.parseDiff(jsonCodec), defGroupCache);
            accessible.add(new WorkflowRevisionSummaryResponse(
                    rev.id(), rev.tenantId(), rev.workflowId(), rev.workflowKey(),
                    rev.revisionNo(), rev.action(), rev.rollbackFromRevision(),
                    rev.reason(), rev.operator(), safeDiff, rev.createdAt()));
        }
        return slicePage(accessible, safePage, safeSize);
    }

    /**
     * 查询指定工作流的单条历史修订完整配置与拓扑快照，额外校验目标历史快照所属工作组边界并遮蔽跨组前序 Diff。
     */
    public WorkflowRevisionDetailResponse getWorkflowRevision(AdminRequestContext ctx,
                                                              String workflowKey,
                                                              long revisionNo) {
        if (revisionNo < 1L) {
            throw new AdminBadRequestException("INVALID_ARGUMENT", "revisionNo 必须大于等于 1");
        }
        String normalizedKey = requireWorkflowKey(workflowKey);
        String tenantId = ctx.effectiveTenantId();
        Map<String, String> defGroupCache = loadTenantDefinitionGroupMap(tenantId);
        WorkflowDefinition existing = requireWorkflowAccessible(ctx, normalizedKey, defGroupCache);
        WorkflowRevision revision = workflowRevisionStore.findByRevisionNo(existing.id(), revisionNo)
                .orElseThrow(() -> new AdminNotFoundException(
                        "未找到 WorkflowRevision: workflowKey=" + existing.workflowKey() + ", revisionNo=" + revisionNo));
        // 若历史版本曾包含受限主体无权访问的跨组任务，拒绝披露快照详情
        WorkflowRevisionSnapshot snapshot = parseRevisionSnapshotStrict(revision, revisionNo);
        requirePersistedDagAllowed(ctx.principal(), existing.tenantId(), snapshot.dagJson(), defGroupCache, null, null);
        WorkflowRevisionDiff safeDiff = ctx.principal().allowedWorkerGroups().isEmpty()
                ? revision.parseDiff(jsonCodec)
                : sanitizeDiffForScope(ctx.principal(), tenantId, revision.parseDiff(jsonCodec), defGroupCache);
        return new WorkflowRevisionDetailResponse(
                revision.id(), revision.tenantId(), revision.workflowId(), revision.workflowKey(),
                revision.revisionNo(), revision.action(), revision.rollbackFromRevision(),
                revision.reason(), revision.operator(), snapshot, safeDiff, revision.createdAt());
    }

    /**
     * 基于乐观锁一键追加式回滚 {@code WorkflowDefinition} 至历史版本 {@code revisionNo}，
     * 双重校验当前版本与目标历史版本 DAG 的全包含工作组数据域并钉住预期版本号防 TOCTOU 竞态。
     */
    public RollbackWorkflowResponse rollbackWorkflow(AdminRequestContext ctx,
                                                     String workflowKey,
                                                     long revisionNo,
                                                     RollbackWorkflowRequest req) {
        if (revisionNo < 1L) {
            throw new AdminBadRequestException("INVALID_ARGUMENT", "revisionNo 必须大于等于 1");
        }
        String normalizedKey = requireWorkflowKey(workflowKey);
        Map<String, String> defGroupCache = loadTenantDefinitionGroupMap(ctx.effectiveTenantId());
        WorkflowDefinition existing = requireWorkflowAccessible(ctx, normalizedKey, defGroupCache);
        contextResolver.requireGlobalAdminIfNeeded(ctx, existing.tenantId());

        // 1. 受限主体显式传版本时须与刚刚鉴权的 existing.version 一致，防止借未来版本号绕过鉴权
        if (!ctx.principal().allowedWorkerGroups().isEmpty()
                && req != null && req.version() != null && !req.version().equals(existing.version())) {
            throw new JobConflictException(
                    JobConflictException.CODE_VERSION_CONFLICT,
                    "WorkflowDefinition 乐观锁版本冲突: workflowKey=" + existing.workflowKey()
                            + ", expectedVersion=" + req.version() + ", currentVersion=" + existing.version()
            );
        }

        // 2. 预查历史修订并对目标快照拓扑执行全包含工作组鉴权，阻止借助回滚引入无权工作组任务
        WorkflowRevision targetRevision = workflowRevisionStore.findByRevisionNo(existing.id(), revisionNo)
                .orElseThrow(() -> new AdminNotFoundException(
                        "未找到 WorkflowRevision: workflowKey=" + existing.workflowKey() + ", revisionNo=" + revisionNo));
        WorkflowRevisionSnapshot targetSnapshot = parseRevisionSnapshotStrict(targetRevision, revisionNo);
        requirePersistedDagAllowed(
                ctx.principal(), existing.tenantId(), targetSnapshot.dagJson(), defGroupCache, null, null);

        // 3. 钉住已鉴权版本的乐观锁（显式版本优先，缺省绑定预查版本），封堵跨组回滚 TOCTOU 竞态
        long effectiveExpectedVersion = (req != null && req.version() != null) ? req.version() : existing.version();
        RollbackWorkflowDefinitionRequest.Builder builder = RollbackWorkflowDefinitionRequest
                .builder(existing.workflowKey(), revisionNo)
                .tenantId(existing.tenantId())
                .expectedVersion(effectiveExpectedVersion)
                .updatedBy(ctx.principal().userId());
        if (req != null && req.reason() != null) {
            builder.reason(req.reason());
        }

        RollbackWorkflowResult result = workflowClient.rollbackWorkflow(builder.build());
        log.info("[AtengJob][Audit] 控制台回滚 WorkflowDefinition: tenantId={}, workflowKey={}, fromRevision={}, newRevision={}, version={}, actor={}",
                existing.tenantId(), existing.workflowKey(), revisionNo,
                result.revision().revisionNo(), result.workflow().version(), ctx.principal().userId());
        return new RollbackWorkflowResponse(
                revisionNo,
                toDefinitionResponse(result.workflow(), defGroupCache),
                WorkflowRevisionDetailResponse.from(result.revision(), jsonCodec)
        );
    }

    // ===== 3. WorkflowRun 触发、分页查询、全景详情、取消与不可变断点续跑 =====

    /**
     * 手动触发一次 {@code WorkflowRun}，强校验全包含工作组数据域、同 {@code bizKey} 在途跨组 Run 冲突防护与 {@code global} 租户超管权。
     */
    public WorkflowRunResponse triggerWorkflow(AdminRequestContext ctx,
                                               String workflowKey,
                                               TriggerWorkflowApiRequest req) {
        String normalizedKey = requireWorkflowKey(workflowKey);
        String tenantId = ctx.effectiveTenantId();
        Map<String, String> defGroupCache = loadTenantDefinitionGroupMap(tenantId);
        WorkflowDefinition existing = requireWorkflowAccessible(ctx, normalizedKey, defGroupCache);
        contextResolver.requireGlobalAdminIfNeeded(ctx, existing.tenantId());

        TriggerWorkflowApiRequest safeReq = req == null
                ? new TriggerWorkflowApiRequest(null, null, null, null, null)
                : req;
        String effectiveBizKey = trimToNull(safeReq.bizKey());

        // 若携带 bizKey 且主体受工作组约束，先核验同 bizKey 在途活跃 Run 的固化快照，防止越权改期或回读旧跨组 Run
        if (effectiveBizKey != null && !ctx.principal().allowedWorkerGroups().isEmpty()) {
            requireActiveBizKeyRunsAllowed(ctx.principal(), existing.tenantId(), existing.workflowKey(),
                    effectiveBizKey, defGroupCache);
        }

        TriggerWorkflowRequest.Builder builder = TriggerWorkflowRequest.builder(existing.workflowKey())
                .tenantId(existing.tenantId())
                .triggerSource(TriggerSource.MANUAL)
                .triggeredBy(ctx.principal().userId())
                .conflictPolicy(safeReq.conflictPolicy() == null
                        ? BizKeyConflictPolicy.IGNORE_EXISTING
                        : safeReq.conflictPolicy());
        if (safeReq.input() != null) {
            builder.input(toInputPayload(safeReq.input()));
        }
        if (safeReq.delayMs() != null) {
            builder.delay(Duration.ofMillis(safeReq.delayMs()));
        }
        if (safeReq.scheduledAt() != null) {
            builder.scheduledAt(safeReq.scheduledAt());
        }
        if (effectiveBizKey != null) {
            builder.bizKey(effectiveBizKey);
        }

        String runId = workflowClient.triggerWorkflow(builder.build());
        WorkflowRunDetail createdDetail = workflowRunStore.findDetailById(runId)
                .orElseThrow(() -> new AdminNotFoundException("未找到刚触发的 WorkflowRun: " + runId));
        WorkflowRun created = createdDetail.run();
        // 兜底复核实际返回 Run 的固化快照（防御并发窗口下 IGNORE_EXISTING 命中跨组活跃 Run 导致信息泄露）
        if (!ctx.principal().allowedWorkerGroups().isEmpty()) {
            requirePersistedDagAllowed(
                    ctx.principal(), created.tenantId(), created.dagSnapshotJson(), defGroupCache,
                    createdDetail.nodes(), null);
        }
        log.info("[AtengJob][Audit] 控制台手动触发 WorkflowRun: tenantId={}, workflowKey={}, runId={}, operator={}, delayMs={}, bizKey={}",
                existing.tenantId(), existing.workflowKey(), created.id(), ctx.principal().userId(),
                safeReq.delayMs(), effectiveBizKey);
        return toRunResponse(created, defGroupCache, createdDetail.nodes());
    }

    /**
     * 分页倒序查询当前租户下的 {@code WorkflowRun} 历史；对受限工作组主体严格按固化快照与节点执行全包含过滤，
     * 并通过纯内存快照快判与跨 Run 执行归属缓存规避逐行 N+1 数据库查询放大。
     */
    public PageResult<WorkflowRunResponse> listWorkflowRuns(AdminRequestContext ctx,
                                                            String workflowKey,
                                                            WorkflowRunStatus status,
                                                            String bizKey,
                                                            int page,
                                                            int size) {
        int safePage = Math.max(1, page);
        int safeSize = size <= 0 ? WorkflowRunQuery.DEFAULT_SIZE : Math.min(size, WorkflowRunQuery.MAX_SIZE);
        String tenantId = ctx.effectiveTenantId();
        String keyFilter = trimToNull(workflowKey);
        String bizFilter = trimToNull(bizKey);
        Map<String, String> defGroupCache = loadTenantDefinitionGroupMap(tenantId);

        if (ctx.principal().allowedWorkerGroups().isEmpty()) {
            PageResult<WorkflowRun> raw = workflowRunStore.query(
                    new WorkflowRunQuery(tenantId, keyFilter, status, bizFilter, safePage, safeSize));
            List<WorkflowRunResponse> items = raw.items().stream()
                    .map(run -> toRunResponse(run, defGroupCache, null))
                    .toList();
            return new PageResult<>(raw.page(), raw.size(), raw.total(), items);
        }

        // 受限工作组主体：先基于 dagSnapshotJson + defGroupCache 纯内存快判淘汰跨组 Run，仅对候选 Run 复核节点执行归属
        List<WorkflowRunResponse> accessible = new ArrayList<>();
        Map<String, String> sharedExecGroupCache = new LinkedHashMap<>();
        int scanPage = 1;
        boolean truncatedByScanCap = false;
        while (scanPage <= MAX_INTERNAL_RUN_SCAN_PAGES) {
            PageResult<WorkflowRun> batch = workflowRunStore.query(new WorkflowRunQuery(
                    tenantId, keyFilter, status, bizFilter, scanPage, INTERNAL_RUN_SCAN_BATCH_SIZE));
            if (batch.items().isEmpty()) {
                break;
            }
            for (WorkflowRun run : batch.items()) {
                if (canQuickRejectBySnapshot(ctx.principal(), run.dagSnapshotJson(), defGroupCache)) {
                    continue;
                }
                List<WorkflowNodeRun> nodes = workflowRunStore.findNodesByRunId(run.id());
                ScopeCheckResult scope = checkPersistedDagScope(
                        ctx.principal(), tenantId, run.dagSnapshotJson(), defGroupCache, nodes, sharedExecGroupCache);
                if (scope.allowed()) {
                    accessible.add(WorkflowRunResponse.from(run, scope.referencedWorkerGroups()));
                }
            }
            if ((long) scanPage * INTERNAL_RUN_SCAN_BATCH_SIZE >= batch.total()) {
                break;
            }
            if (scanPage == MAX_INTERNAL_RUN_SCAN_PAGES) {
                truncatedByScanCap = true;
                break;
            }
            scanPage++;
        }
        if (truncatedByScanCap) {
            log.warn("受限工作组主体分页查询 WorkflowRun 触及扫描上限 ({} 条)，建议按 workflowKey / status / bizKey 缩小筛选范围: tenantId={}",
                    (long) MAX_INTERNAL_RUN_SCAN_PAGES * INTERNAL_RUN_SCAN_BATCH_SIZE, tenantId);
        }
        return slicePage(accessible, safePage, safeSize);
    }

    /**
     * 查询单次 {@code WorkflowRun} 及其全量 {@code WorkflowNodeRun} 节点运行详情，
     * 强校验租户匹配（跨租户返 404 防探测）与固化拓扑/关联子执行的全包含工作组数据域。
     */
    public WorkflowRunDetailResponse getWorkflowRunDetail(AdminRequestContext ctx, String runId) {
        String normalizedRunId = requireRunId(runId);
        Map<String, String> defGroupCache = loadTenantDefinitionGroupMap(ctx.effectiveTenantId());
        WorkflowRunDetail detail = requireRunDetailAccessible(ctx, normalizedRunId, defGroupCache);
        WorkflowRun run = detail.run();
        Map<String, String> execGroupCache = resolveExecutionGroupCache(detail.nodes(), null);
        List<String> referencedGroups = collectRunReferencedWorkerGroups(
                run.dagSnapshotJson(), defGroupCache, detail.nodes(), execGroupCache);
        List<WorkflowNodeRunResponse> nodeResponses = detail.nodes().stream()
                .map(node -> WorkflowNodeRunResponse.from(node, resolveNodeWorkerGroup(node, defGroupCache, execGroupCache)))
                .toList();
        return new WorkflowRunDetailResponse(
                WorkflowRunResponse.from(run, referencedGroups),
                parseDagQuietly(run.dagSnapshotJson()),
                nodeResponses
        );
    }

    /**
     * 人工中止指定 {@code WorkflowRun}（级联取消挂起 DELAY 与在途子 {@code JobExecution}）。
     */
    public CancelWorkflowRunResponse cancelWorkflowRun(AdminRequestContext ctx, String runId) {
        String normalizedRunId = requireRunId(runId);
        Map<String, String> defGroupCache = loadTenantDefinitionGroupMap(ctx.effectiveTenantId());
        WorkflowRunDetail detail = requireRunDetailAccessible(ctx, normalizedRunId, defGroupCache);
        WorkflowRun run = detail.run();
        contextResolver.requireGlobalAdminIfNeeded(ctx, run.tenantId());

        CancelResult result = workflowClient.cancelWorkflowRun(run.id());
        log.info("[AtengJob][Audit] 控制台取消 WorkflowRun: tenantId={}, workflowKey={}, runId={}, result={}, operator={}",
                run.tenantId(), run.workflowKey(), run.id(), result, ctx.principal().userId());
        return new CancelWorkflowRunResponse(run.id(), result, ctx.principal().userId());
    }

    /**
     * 按活跃业务幂等键 {@code (workflowKey, bizKey)} 原子取消 {@code WorkflowRun}，
     * 对目标在线定义与 {@code PENDING}/{@code RUNNING} 精确活跃 Run 的固化拓扑执行双重全包含工作组校验。
     */
    public CancelWorkflowRunByBizKeyResponse cancelWorkflowRunByBizKey(AdminRequestContext ctx,
                                                                       CancelWorkflowRunByBizKeyRequest req) {
        if (req == null) {
            throw new AdminBadRequestException("INVALID_ARGUMENT", "请求体不能为空");
        }
        String workflowKey = requireWorkflowKey(req.workflowKey());
        String bizKey = JobInputValidator.requireNonBlankWithinLength(
                req.bizKey(), "bizKey", JobInputValidator.MAX_BIZ_KEY_LENGTH);

        String tenantId = ctx.effectiveTenantId();
        contextResolver.requireGlobalAdminIfNeeded(ctx, tenantId);
        Map<String, String> defGroupCache = loadTenantDefinitionGroupMap(tenantId);
        WorkflowDefinition existing = requireWorkflowAccessible(ctx, workflowKey, defGroupCache);

        // 精确按 PENDING / RUNNING 核验匹配活跃 Run 固化快照，彻底规避历史终态堆积截断绕过
        if (!ctx.principal().allowedWorkerGroups().isEmpty()) {
            requireActiveBizKeyRunsAllowed(ctx.principal(), tenantId, existing.workflowKey(), bizKey, defGroupCache);
        }

        CancelResult result = workflowClient.cancelWorkflowRunByBizKey(tenantId, existing.workflowKey(), bizKey);
        log.info("[AtengJob][Audit] 控制台按 bizKey 取消 WorkflowRun: tenantId={}, workflowKey={}, bizKey={}, result={}, operator={}",
                tenantId, existing.workflowKey(), bizKey, result, ctx.principal().userId());
        return new CancelWorkflowRunByBizKeyResponse(
                tenantId, existing.workflowKey(), bizKey, result, ctx.principal().userId());
    }

    /**
     * 对已终态（{@code FAILED}/{@code CANCELLED}）{@code WorkflowRun} 执行不可变派生式断点续跑，
     * 强校验来源 Run 租户匹配、{@code global} 超管权与固化拓扑/节点执行全包含数据域。
     */
    public ResumeWorkflowRunResponse resumeWorkflowRun(AdminRequestContext ctx,
                                                       String runId,
                                                       ResumeWorkflowRunRequest req) {
        String normalizedRunId = requireRunId(runId);
        Map<String, String> defGroupCache = loadTenantDefinitionGroupMap(ctx.effectiveTenantId());
        WorkflowRunDetail detail = requireRunDetailAccessible(ctx, normalizedRunId, defGroupCache);
        WorkflowRun source = detail.run();
        contextResolver.requireGlobalAdminIfNeeded(ctx, source.tenantId());

        ResumeWorkflowRunRequest safeReq = req == null
                ? new ResumeWorkflowRunRequest(null, null, null, null, null, null)
                : req;
        ResumeWorkflowRequest.Builder builder = ResumeWorkflowRequest.builder(source.id())
                .triggeredBy(ctx.principal().userId());
        if (safeReq.fromNodeIds() != null && !safeReq.fromNodeIds().isEmpty()) {
            builder.fromNodeIds(safeReq.fromNodeIds());
        }
        boolean shouldOverrideInput = Boolean.TRUE.equals(safeReq.overrideInput())
                || (safeReq.overrideInput() == null && safeReq.input() != null);
        if (shouldOverrideInput) {
            builder.input(safeReq.input() == null ? null : toInputPayload(safeReq.input()));
        }
        if (safeReq.delayMs() != null) {
            builder.delay(Duration.ofMillis(safeReq.delayMs()));
        }
        if (safeReq.scheduledAt() != null) {
            builder.scheduledAt(safeReq.scheduledAt());
        }
        if (trimToNull(safeReq.bizKey()) != null) {
            builder.bizKey(safeReq.bizKey().trim());
        }

        WorkflowRun created = workflowClient.resumeWorkflowRun(builder.build());
        log.info("[AtengJob][Audit] 控制台发起 WorkflowRun 不可变断点续跑: tenantId={}, workflowKey={}, sourceRunId={}, newRunId={}, operator={}",
                source.tenantId(), source.workflowKey(), source.id(), created.id(), ctx.principal().userId());
        return new ResumeWorkflowRunResponse(source.id(), toRunResponse(created, defGroupCache, null));
    }

    // ===== 4. 跨 WorkerGroup 全包含数据域核心校验逻辑 =====

    private WorkflowDefinition requireWorkflowAccessible(AdminRequestContext ctx,
                                                         String workflowKey,
                                                         Map<String, String> defGroupCache) {
        WorkflowDefinition existing = workflowDefinitionStore.findByKey(ctx.effectiveTenantId(), workflowKey)
                .orElseThrow(() -> new AdminNotFoundException("未找到 WorkflowDefinition: " + workflowKey));
        requirePersistedDagAllowed(ctx.principal(), existing.tenantId(), existing.dagJson(), defGroupCache, null, null);
        return existing;
    }

    private WorkflowRunDetail requireRunDetailAccessible(AdminRequestContext ctx,
                                                         String runId,
                                                         Map<String, String> defGroupCache) {
        WorkflowRunDetail detail = workflowRunStore.findDetailById(runId)
                .orElseThrow(() -> new AdminNotFoundException("未找到 WorkflowRun: " + runId));
        WorkflowRun run = detail.run();
        contextResolver.requireTenantMatch(ctx, run.tenantId(), runId);
        requirePersistedDagAllowed(
                ctx.principal(), run.tenantId(), run.dagSnapshotJson(), defGroupCache, detail.nodes(), null);
        return detail;
    }

    /**
     * 精确核验指定 {@code (tenantId, workflowKey, bizKey)} 下全部 {@code PENDING}/{@code RUNNING} 活跃 Run
     * 的固化快照是否全包含于当前主体 {@code allowedWorkerGroups}（按活跃态精确查库，永无历史终态截断漏洞）。
     */
    private void requireActiveBizKeyRunsAllowed(JobPrincipal principal,
                                                String tenantId,
                                                String workflowKey,
                                                String bizKey,
                                                Map<String, String> defGroupCache) {
        for (WorkflowRunStatus activeStatus : List.of(WorkflowRunStatus.PENDING, WorkflowRunStatus.RUNNING)) {
            PageResult<WorkflowRun> activePage = workflowRunStore.query(
                    new WorkflowRunQuery(tenantId, workflowKey, activeStatus, bizKey, 1, 20));
            for (WorkflowRun run : activePage.items()) {
                List<WorkflowNodeRun> nodes = workflowRunStore.findNodesByRunId(run.id());
                requirePersistedDagAllowed(principal, tenantId, run.dagSnapshotJson(), defGroupCache, nodes, null);
            }
        }
    }

    /**
     * 对草稿 DAG（新建/更新/预校验）执行全包含工作组校验：
     * <ul>
     *   <li>若草稿引用的任意已存在同租户 {@code JobDefinition} 归属白名单外 {@code WorkerGroup}，立即返 403；</li>
     *   <li>若草稿包含合法非空节点集合但零 {@code TASK} 节点（例如纯 {@code DELAY} 无工作组归属工作流），
     *       对受限主体按 fail-closed 拦截返回 403，防止跨组共享或互改无组工作流。</li>
     * </ul>
     */
    private void authorizeDraftDagWorkerGroups(JobPrincipal principal,
                                               String tenantId,
                                               WorkflowDag typedDag,
                                               String rawDagJson) {
        if (principal.allowedWorkerGroups().isEmpty()) {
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
                // 非法 JSON 或损坏节点留给下游 WorkflowDagValidator 返回精准 400 INVALID_WORKFLOW_DAG
                return;
            }
            hasAnyNode = extracted.get().nodeCount() > 0;
            refKeys = extracted.get().definitionKeys();
        }
        if (hasAnyNode && refKeys.isEmpty()) {
            throw new AdminWorkerGroupForbiddenException("<unassigned>");
        }
        for (String defKey : refKeys) {
            Optional<JobDefinition> defOpt = definitionStore.findByKey(tenantId, defKey);
            if (defOpt.isPresent()) {
                contextResolver.requireWorkerGroupAllowed(principal, defOpt.get().workerGroup());
            }
        }
    }

    private List<String> requirePersistedDagAllowed(JobPrincipal principal,
                                                    String tenantId,
                                                    String dagJson,
                                                    Map<String, String> defGroupCache,
                                                    List<WorkflowNodeRun> nodeRuns,
                                                    Map<String, String> sharedExecGroupCache) {
        ScopeCheckResult result = checkPersistedDagScope(
                principal, tenantId, dagJson, defGroupCache, nodeRuns, sharedExecGroupCache);
        if (!result.allowed()) {
            throw new AdminWorkerGroupForbiddenException(result.forbiddenWorkerGroup());
        }
        return result.referencedWorkerGroups();
    }

    /**
     * 纯内存前置快判：若固化快照本身非法、零 {@code TASK} 节点，或其中任意引用的当前定义已明确落入
     * 白名单外 {@code WorkerGroup}，则立刻短路淘汰，免去后续数据库节点与执行归属查询。
     */
    private boolean canQuickRejectBySnapshot(JobPrincipal principal,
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
            if (currentGroup != null && !principal.isWorkerGroupAllowed(currentGroup)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 面向已持久化 DAG（在线定义、历史修订快照与运行固化快照）的全包含 {@code allowedWorkerGroups} 校验：
     * <ul>
     *   <li>若主体无工作组限制，直接解析并返回去重工作组列表；</li>
     *   <li>若主体存在工作组白名单，要求至少包含 1 个可证实工作组归属的 {@code TASK} 节点，且所有引用定义与
     *       关联 {@code WorkflowNodeRun} 已派发/复用 {@code JobExecution.workerGroup} 均落入白名单，
     *       任意跨组、损坏快照或无法证实归属均 fail-closed 拒绝。</li>
     * </ul>
     */
    private ScopeCheckResult checkPersistedDagScope(JobPrincipal principal,
                                                    String tenantId,
                                                    String dagJson,
                                                    Map<String, String> defGroupCache,
                                                    List<WorkflowNodeRun> nodeRuns,
                                                    Map<String, String> sharedExecGroupCache) {
        boolean restricted = !principal.allowedWorkerGroups().isEmpty();
        Optional<ExtractedDagRefs> extractedOpt = extractReferencedDefinitionKeysStrict(dagJson);
        if (extractedOpt.isEmpty()) {
            if (restricted) {
                return ScopeCheckResult.forbidden("<invalid-dag>");
            }
            return ScopeCheckResult.allowed(List.of());
        }

        Set<String> refKeys = extractedOpt.get().definitionKeys();
        Map<String, String> execGroupCache = (nodeRuns == null || nodeRuns.isEmpty())
                ? Map.of()
                : resolveExecutionGroupCache(nodeRuns, sharedExecGroupCache);
        Map<String, Set<String>> nodeExecGroupsByDefKey = indexNodeExecutionGroupsByDefKey(nodeRuns, execGroupCache);

        Set<String> groups = new LinkedHashSet<>();
        for (String defKey : refKeys) {
            boolean resolvedAnyGroup = false;
            String currentGroup = lookupDefinitionWorkerGroup(tenantId, defKey, defGroupCache);
            if (currentGroup != null) {
                resolvedAnyGroup = true;
                groups.add(currentGroup);
                if (restricted && !principal.isWorkerGroupAllowed(currentGroup)) {
                    return ScopeCheckResult.forbidden(currentGroup);
                }
            }
            Set<String> historicalGroups = nodeExecGroupsByDefKey.getOrDefault(defKey, Set.of());
            for (String histGroup : historicalGroups) {
                resolvedAnyGroup = true;
                groups.add(histGroup);
                if (restricted && !principal.isWorkerGroupAllowed(histGroup)) {
                    return ScopeCheckResult.forbidden(histGroup);
                }
            }
            if (restricted && !resolvedAnyGroup) {
                // 定义已删除且无历史执行归属可证时，按 fail-closed 拦截，杜绝越权盲放
                return ScopeCheckResult.forbidden("unknown:" + defKey);
            }
        }

        // 兜底复核所有 TASK 节点上的执行记录，防止异常快照漏列定义键
        if (nodeRuns != null) {
            for (WorkflowNodeRun node : nodeRuns) {
                if (node.nodeType() != WorkflowNodeType.TASK) {
                    continue;
                }
                for (String execId : List.of(
                        node.executionId() == null ? "" : node.executionId(),
                        node.reusedFromExecutionId() == null ? "" : node.reusedFromExecutionId())) {
                    if (execId.isEmpty()) {
                        continue;
                    }
                    String execGroup = execGroupCache.get(execId);
                    if (execGroup != null) {
                        groups.add(execGroup);
                        if (restricted && !principal.isWorkerGroupAllowed(execGroup)) {
                            return ScopeCheckResult.forbidden(execGroup);
                        }
                    }
                }
            }
        }

        // 受限主体访问无任何 TASK 工作组归属的工作流（如纯 DELAY）按 fail-closed 拒绝，防止多工作组互改
        if (restricted && groups.isEmpty()) {
            return ScopeCheckResult.forbidden("<unassigned>");
        }
        return ScopeCheckResult.allowed(List.copyOf(groups));
    }

    /**
     * 对修订 Diff 执行跨工作组脱敏：若 {@code dagJson} 变更项的 {@code beforeValue}（上一历史版本拓扑）
     * 包含当前主体无权访问的跨组任务，则遮蔽 {@code beforeValue} 并清空 {@code dagDiff}，杜绝借 Diff 泄露跨组拓扑。
     */
    private WorkflowRevisionDiff sanitizeDiffForScope(JobPrincipal principal,
                                                      String tenantId,
                                                      WorkflowRevisionDiff diff,
                                                      Map<String, String> defGroupCache) {
        if (diff == null || diff.isEmpty() || principal.allowedWorkerGroups().isEmpty()) {
            return diff == null ? WorkflowRevisionDiff.empty() : diff;
        }
        boolean redactedAny = false;
        List<DefinitionRevisionDiffItem> safeChanges = new ArrayList<>(diff.changes().size());
        for (DefinitionRevisionDiffItem item : diff.changes()) {
            if ("dagJson".equals(item.field()) && item.before() != null && !item.before().isBlank()) {
                ScopeCheckResult beforeScope = checkPersistedDagScope(
                        principal, tenantId, item.before(), defGroupCache, null, null);
                if (!beforeScope.allowed()) {
                    redactedAny = true;
                    safeChanges.add(new DefinitionRevisionDiffItem(
                            item.field(), REDACTED_CROSS_GROUP_DAG, item.after()));
                    continue;
                }
            }
            safeChanges.add(item);
        }
        return new WorkflowRevisionDiff(safeChanges, redactedAny ? WorkflowDagDiff.empty() : diff.dagDiff());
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
                    // 损坏的 TASK 节点（缺失或空白 definitionKey）按 fail-closed 拒判
                    return Optional.empty();
                }
                keys.add(s.trim());
            }
        }
        return Optional.of(new ExtractedDagRefs(rawNodes.size(), Collections.unmodifiableSet(keys)));
    }

    // ===== 5. 视图拼装与通用辅助方法 =====

    private Map<String, String> loadTenantDefinitionGroupMap(String tenantId) {
        List<JobDefinition> defs = definitionStore.findAllByTenant(tenantId);
        Map<String, String> map = new LinkedHashMap<>(defs.size() * 2);
        for (JobDefinition def : defs) {
            map.put(def.definitionKey(), def.workerGroup());
        }
        return map;
    }

    private String lookupDefinitionWorkerGroup(String tenantId,
                                               String definitionKey,
                                               Map<String, String> defGroupCache) {
        if (defGroupCache != null && defGroupCache.containsKey(definitionKey)) {
            return defGroupCache.get(definitionKey);
        }
        Optional<JobDefinition> found = definitionStore.findByKey(tenantId, definitionKey);
        if (found.isPresent()) {
            String group = found.get().workerGroup();
            if (defGroupCache != null) {
                defGroupCache.put(definitionKey, group);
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

    private static Map<String, Set<String>> indexNodeExecutionGroupsByDefKey(List<WorkflowNodeRun> nodeRuns,
                                                                             Map<String, String> execGroupCache) {
        if (nodeRuns == null || nodeRuns.isEmpty() || execGroupCache.isEmpty()) {
            return Map.of();
        }
        Map<String, Set<String>> byDefKey = new LinkedHashMap<>();
        for (WorkflowNodeRun node : nodeRuns) {
            if (node.nodeType() != WorkflowNodeType.TASK || node.definitionKey() == null) {
                continue;
            }
            addExecGroup(byDefKey, node.definitionKey(), execGroupCache.get(node.executionId()));
            addExecGroup(byDefKey, node.definitionKey(), execGroupCache.get(node.reusedFromExecutionId()));
        }
        return byDefKey;
    }

    private static void addExecGroup(Map<String, Set<String>> map, String defKey, String group) {
        if (group != null && !group.isBlank()) {
            map.computeIfAbsent(defKey, k -> new LinkedHashSet<>()).add(group);
        }
    }

    private WorkflowDefinitionResponse toDefinitionResponse(WorkflowDefinition def,
                                                            Map<String, String> defGroupCache) {
        WorkflowDag parsedDag = parseDagQuietly(def.dagJson());
        List<String> groups = parsedDag == null
                ? List.of()
                : collectWorkerGroups(parsedDag.referencedDefinitionKeys(), defGroupCache);
        return WorkflowDefinitionResponse.from(def, parsedDag, groups);
    }

    private WorkflowRunResponse toRunResponse(WorkflowRun run,
                                              Map<String, String> defGroupCache,
                                              List<WorkflowNodeRun> nodes) {
        Map<String, String> execGroupCache = resolveExecutionGroupCache(nodes, null);
        List<String> groups = collectRunReferencedWorkerGroups(
                run.dagSnapshotJson(), defGroupCache, nodes, execGroupCache);
        return WorkflowRunResponse.from(run, groups);
    }

    private List<String> collectRunReferencedWorkerGroups(String dagSnapshotJson,
                                                          Map<String, String> defGroupCache,
                                                          List<WorkflowNodeRun> nodes,
                                                          Map<String, String> execGroupCache) {
        Set<String> groups = new LinkedHashSet<>();
        Optional<ExtractedDagRefs> extracted = extractReferencedDefinitionKeysStrict(dagSnapshotJson);
        if (extracted.isPresent()) {
            for (String defKey : extracted.get().definitionKeys()) {
                String g = defGroupCache.get(defKey);
                if (g != null && !g.isBlank()) {
                    groups.add(g);
                }
            }
        }
        if (nodes != null) {
            for (WorkflowNodeRun node : nodes) {
                String g = resolveNodeWorkerGroup(node, defGroupCache, execGroupCache);
                if (g != null && !g.isBlank()) {
                    groups.add(g);
                }
            }
        }
        return List.copyOf(groups);
    }

    private static String resolveNodeWorkerGroup(WorkflowNodeRun node,
                                                 Map<String, String> defGroupCache,
                                                 Map<String, String> execGroupCache) {
        if (node.nodeType() != WorkflowNodeType.TASK) {
            return null;
        }
        if (node.executionId() != null && execGroupCache.containsKey(node.executionId())) {
            return execGroupCache.get(node.executionId());
        }
        if (node.reusedFromExecutionId() != null && execGroupCache.containsKey(node.reusedFromExecutionId())) {
            return execGroupCache.get(node.reusedFromExecutionId());
        }
        return node.definitionKey() == null ? null : defGroupCache.get(node.definitionKey());
    }

    private static List<String> collectWorkerGroups(Iterable<String> defKeys, Map<String, String> defGroupCache) {
        Set<String> groups = new LinkedHashSet<>();
        for (String defKey : defKeys) {
            String group = defGroupCache.get(defKey);
            if (group != null && !group.isBlank()) {
                groups.add(group);
            }
        }
        return List.copyOf(groups);
    }

    private String resolveDraftDagJson(WorkflowDag dag, String dagJson) {
        if (dag != null) {
            return jsonCodec.toJson(dag);
        }
        String trimmed = trimToNull(dagJson);
        if (trimmed == null) {
            throw new JobValidationException(
                    JobValidationException.CODE_INVALID_WORKFLOW_DAG,
                    "dag 与 dagJson 至少必须提供其一"
            );
        }
        return trimmed;
    }

    private WorkflowRevisionSnapshot parseRevisionSnapshotStrict(WorkflowRevision revision, long revisionNo) {
        try {
            WorkflowRevisionSnapshot snapshot = revision.parseSnapshot(jsonCodec);
            if (snapshot == null) {
                throw new AdminBadRequestException("INVALID_JSON", "历史修订快照为空，无法解析: revisionNo=" + revisionNo);
            }
            return snapshot;
        } catch (AdminBadRequestException ex) {
            throw ex;
        } catch (RuntimeException ex) {
            throw new AdminBadRequestException("INVALID_JSON", "历史修订快照 JSON 非法: revisionNo=" + revisionNo);
        }
    }

    private WorkflowRevisionSnapshot parseRevisionSnapshotQuietly(WorkflowRevision revision) {
        try {
            return revision.parseSnapshot(jsonCodec);
        } catch (RuntimeException ex) {
            log.debug("解析历史 WorkflowRevisionSnapshot 失败，按 fail-closed 过滤: revisionId={}", revision.id(), ex);
            return null;
        }
    }

    private WorkflowDag parseDagQuietly(String dagJson) {
        if (dagJson == null || dagJson.isBlank()) {
            return null;
        }
        try {
            return jsonCodec.fromJson(dagJson, WorkflowDag.class);
        } catch (RuntimeException ex) {
            log.debug("解析 WorkflowDag 视图失败，将仅返回原始 dagJson", ex);
            return null;
        }
    }

    private static List<String> computeTopologicalOrder(WorkflowDag dag) {
        Map<String, Set<String>> outgoing = new LinkedHashMap<>(dag.nodes().size() * 2);
        Map<String, Integer> inDegree = new LinkedHashMap<>(dag.nodes().size() * 2);
        for (WorkflowDagNode node : dag.nodes()) {
            outgoing.put(node.id(), new LinkedHashSet<>());
            inDegree.put(node.id(), 0);
        }
        for (WorkflowDagEdge edge : dag.edges()) {
            if (outgoing.get(edge.from()).add(edge.to())) {
                inDegree.put(edge.to(), inDegree.get(edge.to()) + 1);
            }
        }
        ArrayDeque<String> queue = new ArrayDeque<>();
        for (Map.Entry<String, Integer> entry : inDegree.entrySet()) {
            if (entry.getValue() == 0) {
                queue.addLast(entry.getKey());
            }
        }
        List<String> order = new ArrayList<>(dag.nodes().size());
        while (!queue.isEmpty()) {
            String cur = queue.removeFirst();
            order.add(cur);
            for (String next : outgoing.getOrDefault(cur, Set.of())) {
                int updated = inDegree.get(next) - 1;
                inDegree.put(next, updated);
                if (updated == 0) {
                    queue.addLast(next);
                }
            }
        }
        return List.copyOf(order);
    }

    private static boolean matchesKeyword(WorkflowDefinition wf, String lowerKeyword) {
        return wf.workflowKey().toLowerCase(Locale.ROOT).contains(lowerKeyword)
                || (wf.displayName() != null && wf.displayName().toLowerCase(Locale.ROOT).contains(lowerKeyword));
    }

    private static <T> PageResult<T> slicePage(List<T> items, int page, int size) {
        long total = items.size();
        int fromIndex = (int) Math.min(total, (long) (page - 1) * size);
        int toIndex = (int) Math.min(total, (long) fromIndex + size);
        return new PageResult<>(page, size, total, items.subList(fromIndex, toIndex));
    }

    private static Object toInputPayload(Object rawInput) {
        if (rawInput instanceof String str) {
            return new RawJson(str);
        }
        return rawInput;
    }

    private static String requireWorkflowKey(String workflowKey) {
        return JobInputValidator.requireNonBlankWithinLength(
                workflowKey, "workflowKey", JobInputValidator.MAX_WORKFLOW_KEY_LENGTH);
    }

    private static String requireRunId(String runId) {
        return JobInputValidator.requireNonBlankWithinLength(
                runId, "runId", JobInputValidator.MAX_ID_LENGTH);
    }

    private static String trimToNull(String value) {
        return JobInputValidator.trimToNull(value);
    }

    private record ExtractedDagRefs(int nodeCount, Set<String> definitionKeys) {
    }

    private record ScopeCheckResult(
            boolean allowed,
            String forbiddenWorkerGroup,
            List<String> referencedWorkerGroups
    ) {
        static ScopeCheckResult allowed(List<String> groups) {
            return new ScopeCheckResult(true, null, groups);
        }

        static ScopeCheckResult forbidden(String workerGroup) {
            return new ScopeCheckResult(false, workerGroup, List.of());
        }
    }
}
