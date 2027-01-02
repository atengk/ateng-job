package io.github.atengk.job.admin.service;

import io.github.atengk.job.admin.dto.BatchToggleDefinitionsRequest;
import io.github.atengk.job.admin.dto.BatchToggleDefinitionsResponse;
import io.github.atengk.job.admin.dto.BootstrapResponse;
import io.github.atengk.job.admin.dto.CalendarExportResponse;
import io.github.atengk.job.admin.dto.CancelByBizKeyRequest;
import io.github.atengk.job.admin.dto.CancelByBizKeyResponse;
import io.github.atengk.job.admin.dto.CancelExecutionResponse;
import io.github.atengk.job.admin.dto.CleanupOfflineNodesResponse;
import io.github.atengk.job.admin.dto.CreateCalendarRequest;
import io.github.atengk.job.admin.dto.CreateDefinitionRequest;
import io.github.atengk.job.admin.dto.CronPreviewRequest;
import io.github.atengk.job.admin.dto.CronPreviewResponse;
import io.github.atengk.job.admin.dto.DefinitionRevisionDetailResponse;
import io.github.atengk.job.admin.dto.DefinitionRevisionSummaryResponse;
import io.github.atengk.job.admin.dto.DefinitionSchemaResponse;
import io.github.atengk.job.admin.dto.ExclusionCalendarResponse;
import io.github.atengk.job.admin.dto.ExecutionChildrenResponse;
import io.github.atengk.job.admin.dto.ExecutionLogItemResponse;
import io.github.atengk.job.admin.dto.ExecutionLogPageResponse;
import io.github.atengk.job.admin.dto.ExecutionShardsResponse;
import io.github.atengk.job.admin.dto.HandlerSummaryResponse;
import io.github.atengk.job.admin.dto.ImportCalendarsRequest;
import io.github.atengk.job.admin.dto.ImportCalendarsResponse;
import io.github.atengk.job.admin.dto.JobDefinitionResponse;
import io.github.atengk.job.admin.dto.JobExecutionResponse;
import io.github.atengk.job.admin.dto.LogSearchHitResponse;
import io.github.atengk.job.admin.dto.OverviewMetricsResponse;
import io.github.atengk.job.admin.dto.RerunExecutionRequest;
import io.github.atengk.job.admin.dto.RerunExecutionResponse;
import io.github.atengk.job.admin.dto.ResumeShardingExecutionRequest;
import io.github.atengk.job.admin.dto.ResumeShardingExecutionResponse;
import io.github.atengk.job.admin.dto.RollbackDefinitionRequest;
import io.github.atengk.job.admin.dto.RollbackDefinitionResponse;
import io.github.atengk.job.admin.dto.TriggerDefinitionRequest;
import io.github.atengk.job.admin.dto.UpdateCalendarRequest;
import io.github.atengk.job.admin.dto.UpdateDefinitionRequest;
import io.github.atengk.job.admin.dto.WorkerNodeDetailResponse;
import io.github.atengk.job.admin.dto.WorkerNodeResponse;
import io.github.atengk.job.admin.exception.AdminBadRequestException;
import io.github.atengk.job.admin.exception.AdminConflictException;
import io.github.atengk.job.admin.exception.AdminNotFoundException;
import io.github.atengk.job.admin.exception.AdminNotImplementedException;
import io.github.atengk.job.admin.exception.AdminPermissionDeniedException;
import io.github.atengk.job.admin.exception.AdminServiceUnavailableException;
import io.github.atengk.job.admin.security.AdminContextResolver;
import io.github.atengk.job.admin.security.AdminRequestContext;
import io.github.atengk.job.admin.security.JobPermission;
import io.github.atengk.job.admin.security.JobPrincipal;
import io.github.atengk.job.admin.web.AdminPathHelper;
import io.github.atengk.job.core.calendar.ExclusionCalendarEvaluator;
import io.github.atengk.job.core.client.JobClient;
import io.github.atengk.job.core.exception.AtengJobException;
import io.github.atengk.job.core.exception.JobConflictException;
import io.github.atengk.job.core.exception.JobResourceNotFoundException;
import io.github.atengk.job.core.exception.JobValidationException;
import io.github.atengk.job.core.handler.JobHandler;
import io.github.atengk.job.core.http.HttpJobHandler;
import io.github.atengk.job.core.model.BizKeyConflictPolicy;
import io.github.atengk.job.core.model.CancelResult;
import io.github.atengk.job.core.model.ConditionExpressionType;
import io.github.atengk.job.core.model.CreateExclusionCalendarRequest;
import io.github.atengk.job.core.model.CreateJobDefinitionRequest;
import io.github.atengk.job.core.model.CronPreviewResult;
import io.github.atengk.job.core.model.DefinitionQuery;
import io.github.atengk.job.core.model.DefinitionRevision;
import io.github.atengk.job.core.model.DefinitionRevisionAction;
import io.github.atengk.job.core.model.DefinitionRevisionQuery;
import io.github.atengk.job.core.model.DefinitionRevisionSnapshot;
import io.github.atengk.job.core.model.DefinitionSource;
import io.github.atengk.job.core.model.ExclusionCalendar;
import io.github.atengk.job.core.model.ExclusionCalendarQuery;
import io.github.atengk.job.core.model.ExclusionCalendarRules;
import io.github.atengk.job.core.model.ExecutionKind;
import io.github.atengk.job.core.model.ExecutionLogEntry;
import io.github.atengk.job.core.model.ExecutionMetricsSummary;
import io.github.atengk.job.core.model.ExecutionQuery;
import io.github.atengk.job.core.model.JobDefinition;
import io.github.atengk.job.core.model.JobExecution;
import io.github.atengk.job.core.model.JobExecutionStatus;
import io.github.atengk.job.core.model.JobInputValidator;
import io.github.atengk.job.core.model.LogLevel;
import io.github.atengk.job.core.model.LogSearchHit;
import io.github.atengk.job.core.model.LogSearchQuery;
import io.github.atengk.job.core.model.NodeRole;
import io.github.atengk.job.core.model.PageResult;
import io.github.atengk.job.core.model.RawJson;
import io.github.atengk.job.core.model.RerunJobRequest;
import io.github.atengk.job.core.model.ResumeShardingRequest;
import io.github.atengk.job.core.model.RollbackDefinitionResult;
import io.github.atengk.job.core.model.RollbackJobDefinitionRequest;
import io.github.atengk.job.core.model.ShardExecutionPage;
import io.github.atengk.job.core.model.ShardExecutionQuery;
import io.github.atengk.job.core.model.ShardSummaryStats;
import io.github.atengk.job.core.model.TenantScope;
import io.github.atengk.job.core.model.TriggerJobRequest;
import io.github.atengk.job.core.model.TriggerSource;
import io.github.atengk.job.core.model.TriggerType;
import io.github.atengk.job.core.model.UpdateExclusionCalendarRequest;
import io.github.atengk.job.core.model.UpdateJobDefinitionRequest;
import io.github.atengk.job.core.model.WorkerGroup;
import io.github.atengk.job.core.model.WorkerNodeInfo;
import io.github.atengk.job.core.model.WorkerNodeStatus;
import io.github.atengk.job.core.schedule.JobDefinitionLifecycleCoordinator;
import io.github.atengk.job.core.spi.JobJsonCodec;
import io.github.atengk.job.core.spi.JobLogStore;
import io.github.atengk.job.core.spi.SearchableJobLogStore;
import io.github.atengk.job.core.store.DefinitionRevisionStore;
import io.github.atengk.job.core.store.ExclusionCalendarStore;
import io.github.atengk.job.core.store.JobDefinitionStore;
import io.github.atengk.job.core.store.JobExecutionStore;
import io.github.atengk.job.core.store.WorkerNodeStore;
import io.github.atengk.job.engine.JobEngine;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;

/**
 * 控制面核心业务编排服务，统一收口权限、{@link TenantScope}、{@code allowedWorkerGroups} 数据域、
 * 触发配置校验、DB-Wins 审计归因与不可变重跑语义。
 *
 * @author Ateng
 * @since 2026-12-27
 */
public final class AdminControlPlaneService {

    private static final Logger log = LoggerFactory.getLogger(AdminControlPlaneService.class);
    private static final long DEFAULT_METRICS_WINDOW_MS = Duration.ofHours(24).toMillis();
    private static final long MAX_METRICS_WINDOW_MS = Duration.ofDays(31).toMillis();
    private static final int MAX_LOG_PAGE_LIMIT = 1000;
    private static final int MAX_BATCH_DEFINITION_KEYS = 100;
    private static final int MAX_IMPORT_CALENDARS = 500;

    private final JobEngine jobEngine;
    private final AdminContextResolver contextResolver;
    private final String configuredBasePath;
    private final String platformVersion;
    private final Clock clock;
    private final JobDefinitionStore definitionStore;
    private final JobExecutionStore executionStore;
    private final JobLogStore logStore;
    private final WorkerNodeStore workerNodeStore;
    private final ExclusionCalendarStore calendarStore;
    private final DefinitionRevisionStore definitionRevisionStore;
    private final JobJsonCodec jsonCodec;
    private final JobClient jobClient;

    public AdminControlPlaneService(JobEngine jobEngine,
                                    AdminContextResolver contextResolver,
                                    String configuredBasePath,
                                    String platformVersion) {
        this.jobEngine = Objects.requireNonNull(jobEngine, "jobEngine 不能为空");
        this.contextResolver = Objects.requireNonNull(contextResolver, "contextResolver 不能为空");
        this.configuredBasePath = AdminPathHelper.normalizeBasePath(configuredBasePath);
        this.platformVersion = (platformVersion == null || platformVersion.isBlank()) ? "1.2.0-SNAPSHOT" : platformVersion;
        this.clock = jobEngine.clock();
        this.definitionStore = jobEngine.definitionStore();
        this.executionStore = jobEngine.executionStore();
        this.logStore = jobEngine.logStore();
        this.workerNodeStore = jobEngine.workerNodeStore();
        this.calendarStore = jobEngine.calendarStore();
        this.definitionRevisionStore = jobEngine.definitionRevisionStore();
        this.jsonCodec = jobEngine.jsonCodec();
        this.jobClient = jobEngine.client();
    }

    // ===== 1. 引导、大盘指标、处理器与集群节点 =====

    public BootstrapResponse bootstrap(HttpServletRequest request, boolean embedMode) {
        AdminRequestContext ctx = contextResolver.requireAuthenticatedForBootstrap(request);
        String publicBase = AdminPathHelper.resolvePublicBasePath(request, configuredBasePath);
        String apiPrefix = AdminPathHelper.resolvePublicApiPrefix(request, configuredBasePath);
        JobPrincipal p = ctx.principal();

        List<String> permCodes = p.permissions().stream()
                .map(JobPermission::code)
                .sorted()
                .toList();
        List<String> allowedGroups = p.allowedWorkerGroups().stream().sorted().toList();

        return new BootstrapResponse(
                apiPrefix,
                publicBase,
                platformVersion,
                embedMode,
                new BootstrapResponse.RolesView(
                        jobEngine.config().schedulerEnabled(),
                        jobEngine.config().workerEnabled(),
                        jobEngine.config().consoleEnabled()
                ),
                ctx.authMode(),
                new BootstrapResponse.PrincipalView(p.userId(), p.displayName(), permCodes, allowedGroups),
                new BootstrapResponse.TenantScopeView(
                        ctx.multiTenantEnabled(),
                        ctx.effectiveTenantId(),
                        ctx.multiTenantEnabled() && p.hasPermission(JobPermission.TENANT_ADMIN),
                        ctx.availableTenants()
                ),
                new BootstrapResponse.CapabilitiesView(
                        jobEngine.supportsConditionExpression(ConditionExpressionType.CEL),
                        jobEngine.supportsLogSearch(),
                        !embedMode && ctx.canManageAccessTokens()
                ),
                clock.millis()
        );
    }

    public OverviewMetricsResponse overviewMetrics(AdminRequestContext ctx,
                                                   Long fromMs,
                                                   Long toMs,
                                                   Integer buckets) {
        return overviewMetrics(ctx, fromMs, toMs, buckets, null);
    }

    public OverviewMetricsResponse overviewMetrics(AdminRequestContext ctx,
                                                   Long fromMs,
                                                   Long toMs,
                                                   Integer buckets,
                                                   String workerGroup) {
        long nowMs = clock.millis();
        long safeTo = toMs == null ? nowMs : toMs;
        long safeFrom = fromMs == null ? safeTo - DEFAULT_METRICS_WINDOW_MS : fromMs;
        if (safeFrom < 0L || safeTo < 0L || safeFrom > safeTo) {
            throw new AdminBadRequestException("INVALID_TIME_RANGE", "时间窗起止时间非法或起始时间晚于截止时间");
        }
        if (safeTo - safeFrom > MAX_METRICS_WINDOW_MS) {
            throw new AdminBadRequestException("INVALID_TIME_RANGE", "大盘指标查询时间窗不能超过 31 天");
        }
        int bucketCount = buckets == null ? 12 : Math.max(1, Math.min(buckets, 60));
        String groupFilter = trimToNull(workerGroup);
        if (groupFilter != null) {
            contextResolver.requireWorkerGroupAllowed(ctx.principal(), groupFilter);
        }
        Set<String> effectiveGroups = groupFilter != null ? Set.of(groupFilter) : ctx.principal().allowedWorkerGroups();

        List<WorkerNodeInfo> nodes = filterNodesByDataScope(workerNodeStore.findAll(), effectiveGroups);
        Map<String, List<String>> onlineHandlersByGroup = buildOnlineHandlersByGroup(nodes);
        Set<String> localHandlers = collectLocalHandlerNames();

        List<JobDefinition> definitions = definitionStore.findAllByTenant(ctx.effectiveTenantId()).stream()
                .filter(d -> ctx.principal().isWorkerGroupAllowed(d.workerGroup()))
                .filter(d -> groupFilter == null || groupFilter.equals(d.workerGroup()))
                .toList();

        long enabledCount = 0L;
        long disabledCount = 0L;
        long unregisteredCount = 0L;
        for (JobDefinition def : definitions) {
            if (def.enabled()) {
                enabledCount++;
            } else {
                disabledCount++;
            }
            if (!isHandlerRegistered(def, localHandlers, onlineHandlersByGroup)) {
                unregisteredCount++;
            }
        }

        ExecutionMetricsSummary summary = executionStore.aggregateMetrics(
                ctx.effectiveTenantId(), effectiveGroups, safeFrom, safeTo, bucketCount);
        // 遵循 ADR-0004 非故障终态语义：CANCELLED（业务主动撤单/人工中止/前序取消）与 DISCARDED（SKIP 防重叠）
        // 不属于执行故障，窗口成功率按有效执行样本 SUCCEEDED / (SUCCEEDED + FAILED) 计算；无样本时保持 1.0 向后兼容
        long effectiveTotal = summary.succeededInWindow() + summary.failedInWindow();
        double successRate = effectiveTotal == 0L ? 1.0 : (double) summary.succeededInWindow() / effectiveTotal;
        double avgDurationMs = summary.durationCount() == 0L
                ? 0.0
                : (double) summary.durationSumMs() / summary.durationCount();

        long onlineNodes = 0L;
        long offlineNodes = 0L;
        int capacity = 0;
        int activeSum = 0;
        for (WorkerNodeInfo node : nodes) {
            if (node.status() == WorkerNodeStatus.ONLINE) {
                onlineNodes++;
                if (NodeRole.hasRole(node.rolesMask(), NodeRole.WORKER)) {
                    capacity += node.maxConcurrency();
                    activeSum += node.activeCount();
                }
            } else {
                offlineNodes++;
            }
        }

        return new OverviewMetricsResponse(
                safeFrom, safeTo,
                definitions.size(), enabledCount, disabledCount, unregisteredCount,
                summary.pendingActive(), summary.runningActive(),
                summary.totalInWindow(), summary.succeededInWindow(), summary.failedInWindow(),
                summary.cancelledInWindow(), summary.discardedInWindow(),
                successRate, avgDurationMs,
                onlineNodes, offlineNodes, capacity, activeSum,
                summary.buckets()
        );
    }

    public List<HandlerSummaryResponse> listHandlers(AdminRequestContext ctx) {
        JobPrincipal principal = ctx.principal();
        List<WorkerNodeInfo> nodes = filterNodesByDataScope(workerNodeStore.findAll(), principal.allowedWorkerGroups());
        Map<String, HandlerBuilder> merged = new LinkedHashMap<>();

        for (JobHandler<?> handler : jobEngine.handlerRegistry().all()) {
            String effectiveGroup = jobEngine.resolveWorkerGroup(handler);
            if (!principal.isWorkerGroupAllowed(effectiveGroup)) {
                continue;
            }
            String schema = safeGenerateSchema(handler);
            String key = effectiveGroup + "::" + handler.name();
            merged.put(key, new HandlerBuilder(
                    handler.name(), effectiveGroup, handler.displayName(), handler.description(), schema, true));
        }

        for (WorkerNodeInfo node : nodes) {
            if (node.status() != WorkerNodeStatus.ONLINE) {
                continue;
            }
            for (String handlerName : node.registeredHandlers()) {
                String key = node.workerGroup() + "::" + handlerName;
                HandlerBuilder builder = merged.computeIfAbsent(key, ignored ->
                        new HandlerBuilder(handlerName, node.workerGroup(), handlerName, null, null, false));
                builder.onlineNodeIds.add(node.nodeId());
            }
        }

        List<HandlerSummaryResponse> result = new ArrayList<>(merged.size());
        for (HandlerBuilder builder : merged.values()) {
            result.add(builder.build());
        }
        return result;
    }

    public PageResult<WorkerNodeResponse> listNodes(AdminRequestContext ctx,
                                                    String workerGroup,
                                                    WorkerNodeStatus status,
                                                    int page,
                                                    int size) {
        JobPrincipal principal = ctx.principal();
        if (workerGroup != null && !workerGroup.isBlank()) {
            contextResolver.requireWorkerGroupAllowed(principal, workerGroup.trim());
        }
        int safePage = Math.max(1, page);
        int safeSize = size <= 0 ? 20 : Math.min(size, 200);

        List<WorkerNodeInfo> filtered = workerNodeStore.findAll().stream()
                .filter(n -> principal.isWorkerGroupAllowed(n.workerGroup()))
                .filter(n -> workerGroup == null || workerGroup.isBlank() || workerGroup.trim().equals(n.workerGroup()))
                .filter(n -> status == null || status == n.status())
                .toList();

        long total = filtered.size();
        int fromIdx = (safePage - 1) * safeSize;
        if (fromIdx >= filtered.size()) {
            return new PageResult<>(safePage, safeSize, total, List.of());
        }
        int toIdx = Math.min(filtered.size(), fromIdx + safeSize);
        long serverNowMs = clock.millis();
        List<WorkerNodeResponse> items = filtered.subList(fromIdx, toIdx).stream()
                .map(n -> WorkerNodeResponse.from(n, serverNowMs))
                .toList();
        return new PageResult<>(safePage, safeSize, total, items);
    }

    /**
     * 查询单个 {@code WorkerNode} 详情快照，含该节点当前在途执行与近期执行历史。
     */
    public WorkerNodeDetailResponse getNodeDetail(AdminRequestContext ctx, String nodeId) {
        String normalizedNodeId = trimToNull(nodeId);
        if (normalizedNodeId == null) {
            throw new AdminBadRequestException("INVALID_NODE_ID", "nodeId 不能为空");
        }
        WorkerNodeInfo info = workerNodeStore.findByNodeId(normalizedNodeId)
                .orElseThrow(() -> new AdminNotFoundException("未找到 WorkerNode: " + normalizedNodeId));
        contextResolver.requireWorkerGroupAllowed(ctx.principal(), info.workerGroup());

        long serverNowMs = clock.millis();
        List<JobExecution> activeRaw = executionStore.findActiveByLeaseOwner(
                ctx.effectiveTenantId(), ctx.principal().allowedWorkerGroups(), info.nodeId(), 50);
        List<JobExecutionResponse> activeExecutions = activeRaw.stream()
                .map(e -> JobExecutionResponse.from(e, true))
                .toList();

        PageResult<JobExecution> recentRaw = executionStore.query(new ExecutionQuery(
                ctx.effectiveTenantId(),
                ctx.principal().allowedWorkerGroups(),
                null, null, null, null, null, null, null, null,
                1, 10, null, false, info.nodeId()
        ));
        Set<String> activeIdSet = activeRaw.stream().map(JobExecution::id).collect(java.util.stream.Collectors.toSet());
        List<JobExecutionResponse> recentExecutions = recentRaw.items().stream()
                .map(e -> JobExecutionResponse.from(e, activeIdSet.contains(e.id()) || e.status().isActive()))
                .toList();

        return new WorkerNodeDetailResponse(
                WorkerNodeResponse.from(info, serverNowMs),
                serverNowMs,
                activeExecutions,
                recentExecutions
        );
    }

    /**
     * 手动删除单个处于 {@code OFFLINE} 状态的 {@code WorkerNode} 记录（严禁删除 {@code ONLINE} 节点）。
     */
    public void deleteOfflineNode(AdminRequestContext ctx, String nodeId) {
        String normalizedNodeId = trimToNull(nodeId);
        if (normalizedNodeId == null) {
            throw new AdminBadRequestException("INVALID_NODE_ID", "nodeId 不能为空");
        }
        WorkerNodeInfo info = workerNodeStore.findByNodeId(normalizedNodeId)
                .orElseThrow(() -> new AdminNotFoundException("未找到 WorkerNode: " + normalizedNodeId));
        contextResolver.requireWorkerGroupAllowed(ctx.principal(), info.workerGroup());
        if (info.status() == WorkerNodeStatus.ONLINE) {
            throw new AdminConflictException("NODE_ONLINE", "禁止删除在线中的 WorkerNode: " + info.nodeId());
        }
        boolean deleted = workerNodeStore.deleteOfflineByNodeId(info.nodeId());
        if (!deleted) {
            Optional<WorkerNodeInfo> current = workerNodeStore.findByNodeId(info.nodeId());
            if (current.isPresent() && current.get().status() == WorkerNodeStatus.ONLINE) {
                throw new AdminConflictException("NODE_ONLINE", "目标 WorkerNode 已重新上线，禁止删除: " + info.nodeId());
            }
            throw new AdminNotFoundException("未找到 WorkerNode: " + normalizedNodeId);
        }
    }

    /**
     * 按可选工作组与主体数据域边界批量清理处于 {@code OFFLINE} 状态的历史节点记录。
     */
    public CleanupOfflineNodesResponse cleanupOfflineNodes(AdminRequestContext ctx, String workerGroup) {
        String groupFilter = trimToNull(workerGroup);
        if (groupFilter != null) {
            contextResolver.requireWorkerGroupAllowed(ctx.principal(), groupFilter);
        }
        int deleted = workerNodeStore.deleteOfflineNodes(groupFilter, ctx.principal().allowedWorkerGroups());
        return new CleanupOfflineNodesResponse(deleted, groupFilter, clock.millis());
    }

    // ===== 2. JobDefinition 管理与 Cron 预演 =====

    public PageResult<JobDefinitionResponse> listDefinitions(AdminRequestContext ctx,
                                                             String workerGroup,
                                                             String keyword,
                                                             TriggerType triggerType,
                                                             Boolean enabled,
                                                             int page,
                                                             int size) {
        JobPrincipal principal = ctx.principal();
        String groupFilter = trimToNull(workerGroup);
        if (groupFilter != null) {
            contextResolver.requireWorkerGroupAllowed(principal, groupFilter);
        }
        PageResult<JobDefinition> raw = definitionStore.query(new DefinitionQuery(
                ctx.effectiveTenantId(), principal.allowedWorkerGroups(), groupFilter,
                trimToNull(keyword), triggerType, enabled, page, size
        ));
        List<WorkerNodeInfo> nodes = workerNodeStore.findAll();
        Map<String, List<String>> onlineHandlersByGroup = buildOnlineHandlersByGroup(nodes);
        Set<String> localHandlers = collectLocalHandlerNames();

        List<JobDefinitionResponse> items = raw.items().stream()
                .map(d -> toDefinitionResponse(d, localHandlers, onlineHandlersByGroup, nodes))
                .toList();
        return new PageResult<>(raw.page(), raw.size(), raw.total(), items);
    }

    public JobDefinitionResponse getDefinition(AdminRequestContext ctx, String definitionKey) {
        JobDefinition def = requireDefinitionAccessible(ctx, definitionKey);
        List<WorkerNodeInfo> nodes = workerNodeStore.findAll();
        return toDefinitionResponse(def, collectLocalHandlerNames(), buildOnlineHandlersByGroup(nodes), nodes);
    }

    public JobDefinitionResponse createDefinition(AdminRequestContext ctx, CreateDefinitionRequest req) {
        if (req == null) {
            throw new AdminBadRequestException("INVALID_ARGUMENT", "请求体不能为空");
        }
        String tenantId = ctx.effectiveTenantId();
        contextResolver.requireGlobalAdminIfNeeded(ctx, tenantId);

        String workerGroup = JobInputValidator.defaultOrWithinLength(
                req.workerGroup(), WorkerGroup.DEFAULT_NAME, "workerGroup", JobInputValidator.MAX_WORKER_GROUP_LENGTH);
        contextResolver.requireWorkerGroupAllowed(ctx.principal(), workerGroup);

        String paramsSchema = req.paramsSchema();
        String trimmedHandler = trimToNull(req.handlerName());
        if (trimToNull(paramsSchema) == null && trimmedHandler != null) {
            paramsSchema = resolveSchemaFromLocalHandler(trimmedHandler, workerGroup, ctx.principal());
        }

        CreateJobDefinitionRequest cmd = CreateJobDefinitionRequest.builder(req.definitionKey(), req.handlerName())
                .tenantId(tenantId)
                .workerGroup(workerGroup)
                .displayName(req.displayName())
                .description(req.description())
                .triggerType(req.triggerType())
                .triggerConfig(req.triggerConfig())
                .defaultParams(req.defaultParams())
                .paramsSchema(paramsSchema)
                .overlappingPolicy(req.overlappingPolicy())
                .misfirePolicy(req.misfirePolicy())
                .misfireThresholdMs(req.misfireThresholdMs())
                .maxConcurrency(req.maxConcurrency())
                .maxQueueSize(req.maxQueueSize())
                .maxRetries(req.maxRetries())
                .retryBackoffMs(req.retryBackoffMs())
                .failoverMaxRetries(req.failoverMaxRetries())
                .timeoutMs(req.timeoutMs())
                .enabled(req.enabled())
                .alertFailureThreshold(req.alertFailureThreshold())
                .alertCooldownMs(req.alertCooldownMs())
                .calendarKey(req.calendarKey())
                .executionMode(req.executionMode())
                .shardMaxConcurrency(req.shardMaxConcurrency())
                .shardFailFast(req.shardFailFast())
                .shardReduceOnPartialFailure(req.shardReduceOnPartialFailure())
                .reason(req.reason())
                .source(DefinitionSource.CONSOLE)
                .updatedBy(ctx.principal().userId())
                .build();
        JobDefinition created = jobClient.createDefinition(cmd);
        log.info("控制台新建 JobDefinition: tenantId={}, definitionKey={}, workerGroup={}, updatedBy={}",
                tenantId, created.definitionKey(), workerGroup, ctx.principal().userId());
        List<WorkerNodeInfo> nodes = workerNodeStore.findAll();
        return toDefinitionResponse(created, collectLocalHandlerNames(), buildOnlineHandlersByGroup(nodes), nodes);
    }

    public JobDefinitionResponse updateDefinition(AdminRequestContext ctx,
                                                  String definitionKey,
                                                  UpdateDefinitionRequest req) {
        if (req == null) {
            throw new AdminBadRequestException("INVALID_ARGUMENT", "请求体不能为空");
        }
        JobDefinition existing = requireDefinitionAccessible(ctx, definitionKey);
        contextResolver.requireGlobalAdminIfNeeded(ctx, existing.tenantId());

        if (req.version() == null) {
            throw new AdminBadRequestException("VERSION_REQUIRED", "更新 JobDefinition 必须提供乐观锁 version");
        }

        String targetGroup = trimToNull(req.workerGroup()) == null ? existing.workerGroup() : req.workerGroup().trim();
        JobInputValidator.requireWithinLength(targetGroup, "workerGroup", JobInputValidator.MAX_WORKER_GROUP_LENGTH);
        contextResolver.requireWorkerGroupAllowed(ctx.principal(), targetGroup);

        UpdateJobDefinitionRequest cmd = UpdateJobDefinitionRequest.builder(existing.definitionKey(), req.version())
                .tenantId(existing.tenantId())
                .workerGroup(targetGroup)
                .handlerName(req.handlerName())
                .displayName(req.displayName())
                .description(req.description())
                .triggerType(req.triggerType())
                .triggerConfig(req.triggerConfig())
                .defaultParams(req.defaultParams())
                .paramsSchema(req.paramsSchema())
                .overlappingPolicy(req.overlappingPolicy())
                .misfirePolicy(req.misfirePolicy())
                .misfireThresholdMs(req.misfireThresholdMs())
                .maxConcurrency(req.maxConcurrency())
                .maxQueueSize(req.maxQueueSize())
                .maxRetries(req.maxRetries())
                .retryBackoffMs(req.retryBackoffMs())
                .failoverMaxRetries(req.failoverMaxRetries())
                .timeoutMs(req.timeoutMs())
                .enabled(req.enabled())
                .alertFailureThreshold(req.alertFailureThreshold())
                .alertCooldownMs(req.alertCooldownMs())
                .calendarKey(req.calendarKey())
                .executionMode(req.executionMode())
                .shardMaxConcurrency(req.shardMaxConcurrency())
                .shardFailFast(req.shardFailFast())
                .shardReduceOnPartialFailure(req.shardReduceOnPartialFailure())
                .reason(req.reason())
                .updatedBy(ctx.principal().userId())
                .build();
        JobDefinition updated = jobClient.updateDefinition(cmd);
        log.info("控制台更新 JobDefinition: tenantId={}, definitionKey={}, updatedBy={}, version={}",
                existing.tenantId(), definitionKey, ctx.principal().userId(), updated.version());
        List<WorkerNodeInfo> nodes = workerNodeStore.findAll();
        return toDefinitionResponse(updated, collectLocalHandlerNames(), buildOnlineHandlersByGroup(nodes), nodes);
    }

    public void deleteDefinition(AdminRequestContext ctx, String definitionKey) {
        JobDefinition existing = requireDefinitionAccessible(ctx, definitionKey);
        contextResolver.requireGlobalAdminIfNeeded(ctx, existing.tenantId());
        jobClient.deleteDefinition(existing.tenantId(), existing.definitionKey());
        log.info("控制台删除 JobDefinition: tenantId={}, definitionKey={}, operator={}",
                existing.tenantId(), definitionKey, ctx.principal().userId());
    }

    public JobDefinitionResponse toggleDefinition(AdminRequestContext ctx, String definitionKey, boolean enabled) {
        JobDefinition existing = requireDefinitionAccessible(ctx, definitionKey);
        contextResolver.requireGlobalAdminIfNeeded(ctx, existing.tenantId());
        JobDefinition reloaded = enabled
                ? jobClient.enableDefinition(existing.tenantId(), existing.definitionKey(), ctx.principal().userId())
                : jobClient.disableDefinition(existing.tenantId(), existing.definitionKey(), ctx.principal().userId());
        log.info("控制台切换 JobDefinition 启停状态: tenantId={}, definitionKey={}, enabled={}, updatedBy={}",
                existing.tenantId(), definitionKey, enabled, ctx.principal().userId());
        List<WorkerNodeInfo> nodes = workerNodeStore.findAll();
        return toDefinitionResponse(reloaded, collectLocalHandlerNames(), buildOnlineHandlersByGroup(nodes), nodes);
    }

    /**
     * 批量启用或停用多条 {@code JobDefinition}，逐项强校验存在性与 {@code allowedWorkerGroups} 数据域，返回结构化明细。
     */
    public BatchToggleDefinitionsResponse batchToggleDefinitions(AdminRequestContext ctx,
                                                                 BatchToggleDefinitionsRequest req,
                                                                 boolean enabled) {
        if (req == null || req.definitionKeys() == null || req.definitionKeys().isEmpty()) {
            throw new AdminBadRequestException("INVALID_ARGUMENT", "definitionKeys 不能为空");
        }
        if (req.definitionKeys().size() > MAX_BATCH_DEFINITION_KEYS) {
            throw new AdminBadRequestException(
                    "INVALID_ARGUMENT",
                    "单次批量操作最多支持 " + MAX_BATCH_DEFINITION_KEYS + " 条 JobDefinition");
        }
        String tenantId = ctx.effectiveTenantId();
        contextResolver.requireGlobalAdminIfNeeded(ctx, tenantId);

        Set<String> normalizedKeys = new LinkedHashSet<>();
        for (String rawKey : req.definitionKeys()) {
            String key = JobInputValidator.requireNonBlankWithinLength(
                    rawKey, "definitionKey", JobInputValidator.MAX_DEFINITION_KEY_LENGTH);
            normalizedKeys.add(key);
        }

        List<String> succeededKeys = new ArrayList<>();
        List<BatchToggleDefinitionsResponse.BatchFailureItem> failed = new ArrayList<>();
        for (String key : normalizedKeys) {
            Optional<JobDefinition> defOpt = definitionStore.findByKey(tenantId, key);
            if (defOpt.isEmpty()) {
                failed.add(new BatchToggleDefinitionsResponse.BatchFailureItem(
                        key, "NOT_FOUND", "未找到 JobDefinition: " + key));
                continue;
            }
            JobDefinition def = defOpt.get();
            if (!ctx.principal().isWorkerGroupAllowed(def.workerGroup())) {
                failed.add(new BatchToggleDefinitionsResponse.BatchFailureItem(
                        key, "WORKER_GROUP_FORBIDDEN", "当前主体无权操作工作组: " + def.workerGroup()));
                continue;
            }
            try {
                if (enabled) {
                    jobClient.enableDefinition(tenantId, key, ctx.principal().userId());
                } else {
                    jobClient.disableDefinition(tenantId, key, ctx.principal().userId());
                }
                succeededKeys.add(key);
            } catch (JobResourceNotFoundException ex) {
                failed.add(new BatchToggleDefinitionsResponse.BatchFailureItem(key, "NOT_FOUND", ex.getMessage()));
            } catch (JobConflictException ex) {
                failed.add(new BatchToggleDefinitionsResponse.BatchFailureItem(key, ex.errorCode(), ex.getMessage()));
            } catch (JobValidationException ex) {
                failed.add(new BatchToggleDefinitionsResponse.BatchFailureItem(key, ex.errorCode(), ex.getMessage()));
            } catch (AtengJobException | IllegalArgumentException ex) {
                failed.add(new BatchToggleDefinitionsResponse.BatchFailureItem(key, "OPERATION_FAILED", ex.getMessage()));
            }
        }
        log.info("控制台批量切换 JobDefinition 启停状态: tenantId={}, enabled={}, total={}, succeeded={}, failed={}, updatedBy={}",
                tenantId, enabled, normalizedKeys.size(), succeededKeys.size(), failed.size(), ctx.principal().userId());
        return new BatchToggleDefinitionsResponse(
                enabled, normalizedKeys.size(), succeededKeys.size(), failed.size(), succeededKeys, failed);
    }

    public JobExecutionResponse triggerDefinition(AdminRequestContext ctx,
                                                  String definitionKey,
                                                  TriggerDefinitionRequest req) {
        JobDefinition existing = requireDefinitionAccessible(ctx, definitionKey);
        contextResolver.requireGlobalAdminIfNeeded(ctx, existing.tenantId());
        TriggerDefinitionRequest safeReq = req == null
                ? new TriggerDefinitionRequest(null, null, null, null, null)
                : req;

        TriggerJobRequest.Builder builder = TriggerJobRequest.builder(existing.definitionKey())
                .tenantId(existing.tenantId())
                .triggeredBy(ctx.principal().userId())
                .conflictPolicy(safeReq.conflictPolicy() == null
                        ? BizKeyConflictPolicy.IGNORE_EXISTING
                        : safeReq.conflictPolicy());
        boolean forwardTriggerParams = shouldForwardUserParams(
                ctx, HttpJobHandler.HANDLER_NAME.equals(existing.handlerName()),
                safeReq.params(), existing.defaultParams());
        if (safeReq.params() != null && forwardTriggerParams) {
            builder.params(toParamsPayload(safeReq.params()));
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

        JobExecution created = jobClient.triggerDefinition(builder.build());
        log.info("[AtengJob] 控制台手动触发任务: tenantId={}, definitionKey={}, executionId={}, operator={}, delayMs={}, bizKey={}",
                existing.tenantId(), existing.definitionKey(), created.id(), ctx.principal().userId(),
                safeReq.delayMs(), trimToNull(safeReq.bizKey()));
        return JobExecutionResponse.from(created, executionStore.isActive(created.id()));
    }

    public DefinitionSchemaResponse getDefinitionSchema(AdminRequestContext ctx, String definitionKey) {
        JobDefinition def = requireDefinitionAccessible(ctx, definitionKey);
        String schema = def.paramsSchema();
        if (schema == null || schema.isBlank()) {
            schema = resolveSchemaFromLocalHandler(def.handlerName(), def.workerGroup(), ctx.principal());
        }
        return new DefinitionSchemaResponse(def.definitionKey(), def.handlerName(), schema, def.defaultParams());
    }

    /**
     * 分页查询指定 {@code JobDefinition} 的 {@code DefinitionRevision} 变更历史（按 {@code revisionNo DESC} 倒序）。
     */
    public PageResult<DefinitionRevisionSummaryResponse> listDefinitionRevisions(AdminRequestContext ctx,
                                                                                 String definitionKey,
                                                                                 DefinitionRevisionAction action,
                                                                                 int page,
                                                                                 int size) {
        JobDefinition existing = requireDefinitionAccessible(ctx, definitionKey);
        PageResult<DefinitionRevision> raw = definitionRevisionStore.query(new DefinitionRevisionQuery(
                existing.tenantId(), existing.id(), existing.definitionKey(), action, page, size));
        List<DefinitionRevisionSummaryResponse> items = raw.items().stream()
                .map(rev -> DefinitionRevisionSummaryResponse.from(rev, jsonCodec))
                .toList();
        return new PageResult<>(raw.page(), raw.size(), raw.total(), items);
    }

    /**
     * 查询指定 {@code JobDefinition} 的单条 {@code DefinitionRevision} 完整详情（含受管配置快照与字段 Diff）。
     */
    public DefinitionRevisionDetailResponse getDefinitionRevision(AdminRequestContext ctx,
                                                                  String definitionKey,
                                                                  long revisionNo) {
        if (revisionNo < 1L) {
            throw new AdminBadRequestException("INVALID_ARGUMENT", "revisionNo 必须大于等于 1");
        }
        JobDefinition existing = requireDefinitionAccessible(ctx, definitionKey);
        DefinitionRevision revision = definitionRevisionStore.findByRevisionNo(existing.id(), revisionNo)
                .orElseThrow(() -> new AdminNotFoundException(
                        "未找到 DefinitionRevision: definitionKey=" + existing.definitionKey()
                                + ", revisionNo=" + revisionNo));
        return DefinitionRevisionDetailResponse.from(revision, jsonCodec);
    }

    /**
     * 将指定 {@code JobDefinition} 追加式回滚至历史版本 {@code revisionNo}，强制校验租户域、
     * {@code global} 管理员权以及目标历史快照 {@code workerGroup} 数据域权限。
     */
    public RollbackDefinitionResponse rollbackDefinition(AdminRequestContext ctx,
                                                         String definitionKey,
                                                         long revisionNo,
                                                         RollbackDefinitionRequest req) {
        if (revisionNo < 1L) {
            throw new AdminBadRequestException("INVALID_ARGUMENT", "revisionNo 必须大于等于 1");
        }
        JobDefinition existing = requireDefinitionAccessible(ctx, definitionKey);
        contextResolver.requireGlobalAdminIfNeeded(ctx, existing.tenantId());

        // 预查历史修订并核验目标快照 workerGroup 权限，防止通过回滚实现跨工作组数据域越权
        DefinitionRevision targetRevision = definitionRevisionStore.findByRevisionNo(existing.id(), revisionNo)
                .orElseThrow(() -> new AdminNotFoundException(
                        "未找到 DefinitionRevision: definitionKey=" + existing.definitionKey()
                                + ", revisionNo=" + revisionNo));
        DefinitionRevisionSnapshot targetSnapshot;
        try {
            targetSnapshot = targetRevision.parseSnapshot(jsonCodec);
        } catch (RuntimeException ex) {
            throw new AdminBadRequestException("INVALID_JSON", "历史修订快照 JSON 非法，无法回滚: revisionNo=" + revisionNo);
        }
        if (targetSnapshot != null && trimToNull(targetSnapshot.workerGroup()) != null) {
            contextResolver.requireWorkerGroupAllowed(ctx.principal(), targetSnapshot.workerGroup().trim());
        }

        // 始终绑定已校验过 workerGroup 的乐观锁 version（显式版本优先，缺省钉住预查版本），封堵跨组回滚 TOCTOU 竞态
        long effectiveExpectedVersion = (req != null && req.version() != null) ? req.version() : existing.version();
        RollbackJobDefinitionRequest.Builder builder = RollbackJobDefinitionRequest
                .builder(existing.definitionKey(), revisionNo)
                .tenantId(existing.tenantId())
                .expectedVersion(effectiveExpectedVersion)
                .updatedBy(ctx.principal().userId());
        if (req != null && req.reason() != null) {
            builder.reason(req.reason());
        }

        RollbackDefinitionResult result = jobClient.rollbackDefinition(builder.build());
        log.info("[AtengJob][Audit] 控制台回滚 JobDefinition: tenantId={}, definitionKey={}, fromRevision={}, newRevision={}, version={}, actor={}",
                existing.tenantId(), existing.definitionKey(), revisionNo,
                result.revision().revisionNo(), result.definition().version(), ctx.principal().userId());

        List<WorkerNodeInfo> nodes = workerNodeStore.findAll();
        JobDefinitionResponse defResponse = toDefinitionResponse(
                result.definition(), collectLocalHandlerNames(), buildOnlineHandlersByGroup(nodes), nodes);
        DefinitionRevisionDetailResponse revResponse = DefinitionRevisionDetailResponse.from(
                result.revision(), jsonCodec);
        return new RollbackDefinitionResponse(revisionNo, defResponse, revResponse);
    }

    public CronPreviewResponse previewCron(CronPreviewRequest req) {
        return previewCron(TenantScope.DEFAULT_ID, req);
    }

    public CronPreviewResponse previewCron(AdminRequestContext ctx, CronPreviewRequest req) {
        String tenantId = ctx == null ? TenantScope.DEFAULT_ID : ctx.effectiveTenantId();
        return previewCron(tenantId, req);
    }

    private CronPreviewResponse previewCron(String tenantId, CronPreviewRequest req) {
        if (req == null) {
            throw new AdminBadRequestException("INVALID_CRON", "cron expression 不能为空");
        }
        int count = req.count() == null ? JobDefinitionLifecycleCoordinator.DEFAULT_CRON_PREVIEW_COUNT : req.count();
        CronPreviewResult result = jobClient.previewCron(
                tenantId, req.expression(), req.zoneId(), count, req.fromMs(), trimToNull(req.calendarKey()));
        List<CronPreviewResponse.FireTimeItem> items = result.nextTimes().stream()
                .map(ft -> new CronPreviewResponse.FireTimeItem(ft.isoTime(), ft.epochMs()))
                .toList();
        return new CronPreviewResponse(
                result.expression(), result.zoneId(), items, result.calendarKey(), result.truncated());
    }

    // ===== 2b. ExclusionCalendar 管理与年度节假日批量导入导出 =====

    public PageResult<ExclusionCalendarResponse> listCalendars(AdminRequestContext ctx,
                                                               boolean includeGlobal,
                                                               String keyword,
                                                               int page,
                                                               int size) {
        PageResult<ExclusionCalendar> raw = calendarStore.query(new ExclusionCalendarQuery(
                ctx.effectiveTenantId(), includeGlobal, trimToNull(keyword), page, size));
        Map<String, Long> refCounts = calendarStore.countReferencingDefinitionsBatch(raw.items());
        List<ExclusionCalendarResponse> items = raw.items().stream()
                .map(cal -> toCalendarResponse(ctx, cal, refCounts.getOrDefault(cal.id(), 0L)))
                .toList();
        return new PageResult<>(raw.page(), raw.size(), raw.total(), items);
    }

    public ExclusionCalendarResponse getCalendar(AdminRequestContext ctx, String calendarKey, String scope) {
        String normalizedKey = JobInputValidator.requireNonBlankWithinLength(
                calendarKey, "calendarKey", JobInputValidator.MAX_CALENDAR_KEY_LENGTH);
        CalendarReadScope readScope = parseCalendarReadScope(scope);
        Optional<ExclusionCalendar> found = switch (readScope) {
            case TENANT -> calendarStore.findByKey(ctx.effectiveTenantId(), normalizedKey);
            case GLOBAL -> calendarStore.findByKey(TenantScope.GLOBAL_ID, normalizedKey);
            case RESOLVED -> calendarStore.resolveForTenant(ctx.effectiveTenantId(), normalizedKey);
        };
        ExclusionCalendar calendar = found.orElseThrow(
                () -> new AdminNotFoundException("未找到 ExclusionCalendar: " + normalizedKey));
        return toCalendarResponse(ctx, calendar);
    }

    public ExclusionCalendarResponse createCalendar(AdminRequestContext ctx, CreateCalendarRequest req) {
        if (req == null) {
            throw new AdminBadRequestException("INVALID_ARGUMENT", "请求体不能为空");
        }
        String targetTenant = resolveCalendarWriteTenant(ctx, req.global());
        CreateExclusionCalendarRequest coreReq = CreateExclusionCalendarRequest.builder(req.calendarKey())
                .tenantId(targetTenant)
                .displayName(req.displayName())
                .description(req.description())
                .zoneId(req.zoneId())
                .rules(req.rules())
                .rulesJson(req.rulesJson())
                .updatedBy(ctx.principal().userId())
                .build();
        ExclusionCalendar created = jobClient.createCalendar(coreReq);
        log.info("[AtengJob][Audit] 控制面新建 ExclusionCalendar: tenantId={}, calendarKey={}, actor={}",
                created.tenantId(), created.calendarKey(), ctx.principal().userId());
        return toCalendarResponse(ctx, created);
    }

    public ExclusionCalendarResponse updateCalendar(AdminRequestContext ctx,
                                                    String calendarKey,
                                                    UpdateCalendarRequest req) {
        if (req == null) {
            throw new AdminBadRequestException("INVALID_ARGUMENT", "请求体不能为空");
        }
        if (req.version() == null) {
            throw new AdminBadRequestException("VERSION_REQUIRED", "version 不能为空");
        }
        String normalizedKey = JobInputValidator.requireNonBlankWithinLength(
                calendarKey, "calendarKey", JobInputValidator.MAX_CALENDAR_KEY_LENGTH);
        String targetTenant = resolveCalendarWriteTenant(ctx, req.global());
        rejectNonAdminMutatingGlobalFallback(ctx, targetTenant, normalizedKey);

        UpdateExclusionCalendarRequest coreReq = UpdateExclusionCalendarRequest.builder(normalizedKey, req.version())
                .tenantId(targetTenant)
                .displayName(req.displayName())
                .description(req.description())
                .zoneId(req.zoneId())
                .rules(req.rules())
                .rulesJson(req.rulesJson())
                .updatedBy(ctx.principal().userId())
                .build();
        ExclusionCalendar updated = jobClient.updateCalendar(coreReq);
        log.info("[AtengJob][Audit] 控制面更新 ExclusionCalendar: tenantId={}, calendarKey={}, version={}, actor={}",
                updated.tenantId(), updated.calendarKey(), updated.version(), ctx.principal().userId());
        return toCalendarResponse(ctx, updated);
    }

    public void deleteCalendar(AdminRequestContext ctx, String calendarKey, String scope) {
        String normalizedKey = JobInputValidator.requireNonBlankWithinLength(
                calendarKey, "calendarKey", JobInputValidator.MAX_CALENDAR_KEY_LENGTH);
        CalendarWriteScope writeScope = parseCalendarWriteScope(scope);
        String targetTenant = resolveCalendarWriteTenant(ctx, writeScope == CalendarWriteScope.GLOBAL);
        rejectNonAdminMutatingGlobalFallback(ctx, targetTenant, normalizedKey);
        jobClient.deleteCalendar(targetTenant, normalizedKey);
        log.info("[AtengJob][Audit] 控制面删除 ExclusionCalendar: tenantId={}, calendarKey={}, actor={}",
                targetTenant, normalizedKey, ctx.principal().userId());
    }

    public CalendarExportResponse exportCalendars(AdminRequestContext ctx,
                                                  boolean includeGlobal,
                                                  String keysCsv) {
        Set<String> keyFilter = parseKeysFilter(keysCsv);
        List<ExclusionCalendar> found = calendarStore.findAllByTenant(ctx.effectiveTenantId(), includeGlobal);
        // 遵循 TenantScope 租户优先于 global 契约：同名 calendarKey 存在租户覆盖时仅导出生效租户版本，确保导出包可直接回传导入
        Map<String, ExclusionCalendar> effectiveByKey = new TreeMap<>();
        for (ExclusionCalendar cal : found) {
            if (!keyFilter.isEmpty() && !keyFilter.contains(cal.calendarKey())) {
                continue;
            }
            ExclusionCalendar prev = effectiveByKey.get(cal.calendarKey());
            if (prev == null || (prev.isGlobal() && !cal.isGlobal())) {
                effectiveByKey.put(cal.calendarKey(), cal);
            }
        }
        List<CalendarExportResponse.CalendarBundleItem> bundles = new ArrayList<>(effectiveByKey.size());
        for (ExclusionCalendar cal : effectiveByKey.values()) {
            ExclusionCalendarRules rules = ExclusionCalendarEvaluator.parseRulesJson(cal.rulesJson(), jsonCodec);
            bundles.add(new CalendarExportResponse.CalendarBundleItem(
                    cal.calendarKey(), cal.displayName(), cal.description(), cal.zoneId(), rules));
        }
        return new CalendarExportResponse(
                CalendarExportResponse.FORMAT_VERSION,
                clock.millis(),
                ctx.effectiveTenantId(),
                bundles
        );
    }

    public ImportCalendarsResponse importCalendars(AdminRequestContext ctx, ImportCalendarsRequest req) {
        if (req == null || req.calendars() == null || req.calendars().isEmpty()) {
            throw new AdminBadRequestException("INVALID_ARGUMENT", "calendars 不能为空");
        }
        if (req.calendars().size() > MAX_IMPORT_CALENDARS) {
            throw new AdminBadRequestException("INVALID_ARGUMENT", "单次批量导入日历不能超过 " + MAX_IMPORT_CALENDARS + " 条");
        }
        String targetTenant = resolveCalendarWriteTenant(ctx, req.global());
        boolean overwrite = req.overwrite() == null || req.overwrite();

        // 1. 前置全量去重、规则编译与规范化 JSON 长度校验，防止部分非法条目导致半截落库
        Set<String> seenKeys = new LinkedHashSet<>();
        List<CreateExclusionCalendarRequest> validatedRequests = new ArrayList<>(req.calendars().size());
        for (CalendarExportResponse.CalendarBundleItem item : req.calendars()) {
            if (item == null) {
                throw new AdminBadRequestException("INVALID_ARGUMENT", "calendars 包含空条目");
            }
            CreateExclusionCalendarRequest coreReq = CreateExclusionCalendarRequest.builder(item.calendarKey())
                    .tenantId(targetTenant)
                    .displayName(item.displayName())
                    .description(item.description())
                    .zoneId(item.zoneId())
                    .rules(item.rules())
                    .updatedBy(ctx.principal().userId())
                    .build();
            if (!seenKeys.add(coreReq.calendarKey())) {
                throw new AdminBadRequestException("INVALID_ARGUMENT",
                        "批量导入存在重复 calendarKey: " + coreReq.calendarKey());
            }
            ExclusionCalendarEvaluator compiled = ExclusionCalendarEvaluator.compile(
                    ExclusionCalendarEvaluator.parseZoneId(coreReq.zoneId()),
                    coreReq.rules() == null ? ExclusionCalendarRules.empty() : coreReq.rules()
            );
            String normalizedRulesJson = jsonCodec.toJson(compiled.normalizedRules());
            JobInputValidator.requireWithinLength(
                    normalizedRulesJson, "rulesJson", JobInputValidator.MAX_JSON_PAYLOAD_LENGTH);
            validatedRequests.add(coreReq);
        }

        // 2. 逐项按 overwrite 策略原子落库并联动重算受影响定义（消除预查 TOCTOU 竞态与 overwrite=false 误覆盖）
        int createdCount = 0;
        int updatedCount = 0;
        int skippedCount = 0;
        List<ExclusionCalendar> persistedItems = new ArrayList<>(validatedRequests.size());
        for (CreateExclusionCalendarRequest coreReq : validatedRequests) {
            if (!overwrite) {
                try {
                    ExclusionCalendar created = jobClient.createCalendar(coreReq);
                    createdCount++;
                    persistedItems.add(created);
                } catch (JobConflictException ex) {
                    if (!JobConflictException.CODE_CALENDAR_ALREADY_EXISTS.equals(ex.errorCode())) {
                        throw ex;
                    }
                    skippedCount++;
                    calendarStore.findByKey(targetTenant, coreReq.calendarKey()).ifPresent(persistedItems::add);
                }
            } else {
                ExclusionCalendar saved = jobClient.saveOrUpdateCalendar(coreReq);
                // 新建记录初始版本恒为 0，覆盖更新后版本严格 >= 1，无需额外前置查询即可精准计数
                if (saved.version() == 0L) {
                    createdCount++;
                } else {
                    updatedCount++;
                }
                persistedItems.add(saved);
            }
        }
        Map<String, Long> refCounts = calendarStore.countReferencingDefinitionsBatch(persistedItems);
        List<ExclusionCalendarResponse> resultItems = persistedItems.stream()
                .map(cal -> toCalendarResponse(ctx, cal, refCounts.getOrDefault(cal.id(), 0L)))
                .toList();
        log.info("[AtengJob][Audit] 控制面批量导入 ExclusionCalendar: tenantId={}, total={}, created={}, updated={}, skipped={}, actor={}",
                targetTenant, validatedRequests.size(), createdCount, updatedCount, skippedCount, ctx.principal().userId());
        return new ImportCalendarsResponse(
                targetTenant, validatedRequests.size(), createdCount, updatedCount, skippedCount, resultItems);
    }

    private String resolveCalendarWriteTenant(AdminRequestContext ctx, Boolean requestGlobal) {
        String targetTenant = Boolean.TRUE.equals(requestGlobal)
                ? TenantScope.GLOBAL_ID
                : ctx.effectiveTenantId();
        contextResolver.requireGlobalAdminIfNeeded(ctx, targetTenant);
        return targetTenant;
    }

    /**
     * 无 {@code TENANT_ADMIN} 权限的普通租户若尝试修改或删除仅存在于 {@code global} 公共域的日历，
     * 显式拒绝为 403；已持 {@code TENANT_ADMIN} 的超管按正常 404 语义交由内核处理。
     */
    private void rejectNonAdminMutatingGlobalFallback(AdminRequestContext ctx,
                                                      String targetTenant,
                                                      String calendarKey) {
        if (!TenantScope.GLOBAL_ID.equals(targetTenant)
                && !ctx.principal().hasPermission(JobPermission.TENANT_ADMIN)
                && calendarStore.findByKey(targetTenant, calendarKey).isEmpty()
                && calendarStore.findByKey(TenantScope.GLOBAL_ID, calendarKey).isPresent()) {
            throw new AdminPermissionDeniedException(JobPermission.TENANT_ADMIN);
        }
    }

    private ExclusionCalendarResponse toCalendarResponse(AdminRequestContext ctx, ExclusionCalendar cal) {
        long refs = calendarStore.countReferencingDefinitions(cal.tenantId(), cal.calendarKey());
        return toCalendarResponse(ctx, cal, refs);
    }

    private ExclusionCalendarResponse toCalendarResponse(AdminRequestContext ctx, ExclusionCalendar cal, long refs) {
        boolean readOnly = cal.isGlobal() && !ctx.principal().hasPermission(JobPermission.TENANT_ADMIN);
        return ExclusionCalendarResponse.from(cal, jsonCodec, readOnly, refs);
    }

    private static CalendarReadScope parseCalendarReadScope(String scope) {
        String trimmed = trimToNull(scope);
        if (trimmed == null) {
            return CalendarReadScope.RESOLVED;
        }
        return switch (trimmed.toLowerCase(java.util.Locale.ROOT)) {
            case "resolved" -> CalendarReadScope.RESOLVED;
            case "tenant" -> CalendarReadScope.TENANT;
            case "global" -> CalendarReadScope.GLOBAL;
            default -> throw new AdminBadRequestException("INVALID_ARGUMENT",
                    "非法 scope 参数（查询支持 resolved / tenant / global）: " + trimmed);
        };
    }

    private static CalendarWriteScope parseCalendarWriteScope(String scope) {
        String trimmed = trimToNull(scope);
        if (trimmed == null) {
            return CalendarWriteScope.TENANT;
        }
        return switch (trimmed.toLowerCase(java.util.Locale.ROOT)) {
            case "tenant" -> CalendarWriteScope.TENANT;
            case "global" -> CalendarWriteScope.GLOBAL;
            default -> throw new AdminBadRequestException("INVALID_ARGUMENT",
                    "非法 scope 参数（删除仅支持 tenant / global）: " + trimmed);
        };
    }

    private enum CalendarReadScope {
        RESOLVED, TENANT, GLOBAL
    }

    private enum CalendarWriteScope {
        TENANT, GLOBAL
    }

    private static Set<String> parseKeysFilter(String keysCsv) {
        String trimmed = trimToNull(keysCsv);
        if (trimmed == null) {
            return Set.of();
        }
        Set<String> keys = new LinkedHashSet<>();
        for (String part : trimmed.split(",")) {
            String k = trimToNull(part);
            if (k != null) {
                keys.add(k);
            }
        }
        return keys;
    }

    // ===== 3. JobExecution 查询、取消与人工重跑 =====

    public PageResult<JobExecutionResponse> listExecutions(AdminRequestContext ctx,
                                                           String definitionKey,
                                                           String workerGroup,
                                                           JobExecutionStatus status,
                                                           TriggerSource triggerSource,
                                                           String bizKey,
                                                           String traceParent,
                                                           Long fromMs,
                                                           Long toMs,
                                                           int page,
                                                           int size) {
        return listExecutions(
                ctx, definitionKey, workerGroup, status, triggerSource, bizKey, traceParent,
                fromMs, toMs, null, false, page, size);
    }

    public PageResult<JobExecutionResponse> listExecutions(AdminRequestContext ctx,
                                                           String definitionKey,
                                                           String workerGroup,
                                                           JobExecutionStatus status,
                                                           TriggerSource triggerSource,
                                                           String bizKey,
                                                           String traceParent,
                                                           Long fromMs,
                                                           Long toMs,
                                                           ExecutionKind executionKind,
                                                           boolean topLevelOnly,
                                                           int page,
                                                           int size) {
        return listExecutions(
                ctx, definitionKey, workerGroup, status, triggerSource, bizKey, traceParent,
                fromMs, toMs, executionKind, topLevelOnly, null, page, size);
    }

    public PageResult<JobExecutionResponse> listExecutions(AdminRequestContext ctx,
                                                           String definitionKey,
                                                           String workerGroup,
                                                           JobExecutionStatus status,
                                                           TriggerSource triggerSource,
                                                           String bizKey,
                                                           String traceParent,
                                                           Long fromMs,
                                                           Long toMs,
                                                           ExecutionKind executionKind,
                                                           boolean topLevelOnly,
                                                           String leaseOwner,
                                                           int page,
                                                           int size) {
        if (fromMs != null && toMs != null && fromMs > toMs) {
            throw new AdminBadRequestException("INVALID_TIME_RANGE", "时间窗起始时间不能晚于截止时间");
        }
        String groupFilter = trimToNull(workerGroup);
        if (groupFilter != null) {
            contextResolver.requireWorkerGroupAllowed(ctx.principal(), groupFilter);
        }
        PageResult<JobExecution> raw = executionStore.query(new ExecutionQuery(
                ctx.effectiveTenantId(),
                ctx.principal().allowedWorkerGroups(),
                trimToNull(definitionKey),
                groupFilter,
                status,
                triggerSource,
                trimToNull(bizKey),
                trimToNull(traceParent),
                fromMs,
                toMs,
                page,
                size,
                executionKind,
                topLevelOnly,
                trimToNull(leaseOwner)
        ));
        List<String> activeCandidates = new ArrayList<>();
        for (JobExecution exec : raw.items()) {
            if (exec.status().isActive()) {
                activeCandidates.add(exec.id());
            }
        }
        Set<String> activeIds = activeCandidates.isEmpty()
                ? Set.of()
                : executionStore.findActiveIds(activeCandidates);
        List<JobExecutionResponse> items = raw.items().stream()
                .map(e -> JobExecutionResponse.from(e, activeIds.contains(e.id())))
                .toList();
        return new PageResult<>(raw.page(), raw.size(), raw.total(), items);
    }

    public JobExecutionResponse getExecution(AdminRequestContext ctx, String executionId) {
        JobExecution exec = requireExecutionAccessible(ctx, executionId);
        return JobExecutionResponse.from(exec, executionStore.isActive(exec.id()));
    }

    /**
     * 查询广播父执行实例下的全部子执行明细与聚合进度统计，强校验租户域与 {@code allowedWorkerGroups} 权限隔离。
     */
    public ExecutionChildrenResponse listExecutionChildren(AdminRequestContext ctx, String executionId) {
        JobExecution parent = requireExecutionAccessible(ctx, executionId);
        List<JobExecution> children = executionStore.findChildrenByParentId(parent.id()).stream()
                .filter(child -> Objects.equals(child.tenantId(), parent.tenantId()))
                .filter(child -> ctx.principal().isWorkerGroupAllowed(child.workerGroup()))
                .toList();

        List<String> activeCandidates = new ArrayList<>();
        int pending = 0;
        int running = 0;
        int succeeded = 0;
        int failed = 0;
        int cancelled = 0;
        int discarded = 0;
        for (JobExecution child : children) {
            if (child.status().isActive()) {
                activeCandidates.add(child.id());
            }
            switch (child.status()) {
                case PENDING -> pending++;
                case RUNNING -> running++;
                case SUCCEEDED -> succeeded++;
                case FAILED -> failed++;
                case CANCELLED -> cancelled++;
                case DISCARDED -> discarded++;
            }
        }
        Set<String> activeIds = activeCandidates.isEmpty()
                ? Set.of()
                : executionStore.findActiveIds(activeCandidates);
        List<JobExecutionResponse> items = children.stream()
                .map(c -> JobExecutionResponse.from(c, activeIds.contains(c.id())))
                .toList();
        return new ExecutionChildrenResponse(
                parent.id(),
                parent.status(),
                parent.executionKind(),
                children.size(),
                pending,
                running,
                succeeded,
                failed,
                cancelled,
                discarded,
                items
        );
    }

    /**
     * 按 {@code (attempt, seq)} 游标分页查询执行结构化日志。
     */
    public ExecutionLogPageResponse listExecutionLogs(AdminRequestContext ctx,
                                                      String executionId,
                                                      Integer attempt,
                                                      long afterSeq,
                                                      int limit) {
        JobExecution exec = requireExecutionAccessible(ctx, executionId);
        if (attempt != null && attempt <= 0) {
            throw new AdminBadRequestException("INVALID_ARGUMENT", "attempt 必须大于 0");
        }
        if (afterSeq < 0L) {
            throw new AdminBadRequestException("INVALID_ARGUMENT", "afterSeq 不能为负数");
        }
        if (limit <= 0) {
            throw new AdminBadRequestException("INVALID_ARGUMENT", "limit 必须大于 0");
        }
        int latestAttempt = Math.max(1, exec.attempt());
        int resolvedAttempt = attempt == null ? latestAttempt : attempt;
        int effectiveLimit = Math.min(limit, MAX_LOG_PAGE_LIMIT);

        // 多取 1 条精准判断 hasMore，避免额外 COUNT 全表扫描
        List<ExecutionLogEntry> fetched = logStore.query(exec.id(), resolvedAttempt, afterSeq, effectiveLimit + 1);
        boolean hasMore = fetched.size() > effectiveLimit;
        List<ExecutionLogEntry> pageEntries = hasMore ? fetched.subList(0, effectiveLimit) : fetched;
        boolean truncated = pageEntries.stream().anyMatch(JobLogStore::isTruncationNotice);
        List<ExecutionLogItemResponse> items = pageEntries.stream()
                .map(ExecutionLogItemResponse::from)
                .toList();
        long nextAfterSeq = items.isEmpty() ? afterSeq : items.get(items.size() - 1).seq();
        return new ExecutionLogPageResponse(
                exec.id(), resolvedAttempt, latestAttempt, exec.status(),
                afterSeq, effectiveLimit, nextAfterSeq, hasMore, truncated, items
        );
    }

    /**
     * 跨 {@code JobExecution} 全局全文日志检索，强校验 {@link TenantScope} 与 {@code allowedWorkerGroups} 隔离边界；
     * 若当前运行时未装配 {@link SearchableJobLogStore}（如默认 JDBC / Loki / S3），立即返回 HTTP 501 ({@code LOG_SEARCH_UNAVAILABLE})。
     */
    public PageResult<LogSearchHitResponse> searchLogs(AdminRequestContext ctx,
                                                       String keyword,
                                                       String definitionKey,
                                                       String workerGroup,
                                                       LogLevel level,
                                                       Long fromMs,
                                                       Long toMs,
                                                       int page,
                                                       int size) {
        JobPrincipal principal = ctx.principal();
        String groupFilter = trimToNull(workerGroup);
        // 1. 优先校验工作组数据域权限，避免未授权主体探测底层是否启用全文检索插件
        if (groupFilter != null) {
            contextResolver.requireWorkerGroupAllowed(principal, groupFilter);
        }
        if (!(logStore instanceof SearchableJobLogStore searchable)) {
            throw new AdminNotImplementedException(
                    "LOG_SEARCH_UNAVAILABLE",
                    "当前运行时未启用支持跨执行全文检索的日志存储插件（Elasticsearch/OpenSearch 或 ClickHouse）");
        }
        // 2. 校验时间窗与分页边界
        if ((fromMs != null && fromMs < 0L) || (toMs != null && toMs < 0L)
                || (fromMs != null && toMs != null && fromMs > toMs)) {
            throw new AdminBadRequestException("INVALID_TIME_RANGE", "时间窗起止时间非法或起始时间晚于截止时间");
        }
        if (page < 1) {
            throw new AdminBadRequestException("INVALID_ARGUMENT", "page 必须大于等于 1");
        }
        if (size < 1 || size > LogSearchQuery.MAX_SIZE) {
            throw new AdminBadRequestException(
                    "INVALID_ARGUMENT", "size 必须在 1.." + LogSearchQuery.MAX_SIZE + " 之间");
        }

        // 3. 语义对齐：JobPrincipal.allowedWorkerGroups 空集合表示不限制数据域，
        //    而 LogSearchQuery.allowedWorkerGroups 使用 null 表示不限制、空集合表示无任何授权组
        Set<String> principalGroups = principal.allowedWorkerGroups();
        Set<String> queryAllowedGroups = principalGroups.isEmpty() ? null : principalGroups;
        String normalizedDefinitionKey = trimToNull(definitionKey);
        LogSearchQuery query = new LogSearchQuery(
                ctx.effectiveTenantId(),
                trimToNull(keyword),
                normalizedDefinitionKey,
                groupFilter,
                queryAllowedGroups,
                level,
                fromMs,
                toMs,
                page,
                size
        );
        PageResult<LogSearchHit> raw;
        try {
            raw = searchable.search(query);
        } catch (AtengJobException ex) {
            log.warn("跨执行全局日志检索后端调用失败 [tenantId={}, definitionKey={}, workerGroup={}]: {}",
                    ctx.effectiveTenantId(), normalizedDefinitionKey, groupFilter, ex.getMessage());
            throw new AdminServiceUnavailableException(
                    "LOG_SEARCH_BACKEND_ERROR", "跨执行日志检索后端暂不可用，请稍后重试或查看服务端日志");
        }
        List<LogSearchHitResponse> items = raw.items().stream()
                .map(LogSearchHitResponse::from)
                .toList();
        return new PageResult<>(raw.page(), raw.size(), raw.total(), items);
    }

    public CancelExecutionResponse cancelExecution(AdminRequestContext ctx, String executionId) {
        JobExecution exec = requireExecutionAccessible(ctx, executionId);
        contextResolver.requireGlobalAdminIfNeeded(ctx, exec.tenantId());
        CancelResult result = jobClient.cancelById(exec.id());
        log.info("控制台取消执行实例: tenantId={}, executionId={}, result={}, operator={}",
                exec.tenantId(), exec.id(), result, ctx.principal().userId());
        return new CancelExecutionResponse(exec.id(), result, ctx.principal().userId());
    }

    /**
     * 按业务幂等键（{@code definitionKey + bizKey}）原子取消当前租户下活跃执行实例。
     * 强校验 {@code TenantScope}（含 {@code global} 域保护）及目标定义所属 {@code workerGroup} 数据域权限。
     */
    public CancelByBizKeyResponse cancelByBizKey(AdminRequestContext ctx, CancelByBizKeyRequest req) {
        if (req == null) {
            throw new AdminBadRequestException("INVALID_ARGUMENT", "请求体不能为空");
        }
        String definitionKey = JobInputValidator.requireNonBlankWithinLength(
                req.definitionKey(), "definitionKey", JobInputValidator.MAX_DEFINITION_KEY_LENGTH);
        String bizKey = JobInputValidator.requireNonBlankWithinLength(
                req.bizKey(), "bizKey", JobInputValidator.MAX_BIZ_KEY_LENGTH);

        String tenantId = ctx.effectiveTenantId();
        contextResolver.requireGlobalAdminIfNeeded(ctx, tenantId);
        JobDefinition definition = requireDefinitionAccessible(ctx, definitionKey);

        CancelResult result = jobClient.cancelByBizKey(definition.tenantId(), definition.definitionKey(), bizKey);
        log.info("控制台按 bizKey 取消执行实例: tenantId={}, definitionKey={}, bizKey={}, result={}, operator={}",
                definition.tenantId(), definition.definitionKey(), bizKey, result, ctx.principal().userId());
        return new CancelByBizKeyResponse(
                definition.tenantId(), definition.definitionKey(), bizKey, result, ctx.principal().userId());
    }

    public RerunExecutionResponse rerunExecution(AdminRequestContext ctx,
                                                 String executionId,
                                                 RerunExecutionRequest req) {
        JobExecution source = requireExecutionAccessible(ctx, executionId);
        contextResolver.requireGlobalAdminIfNeeded(ctx, source.tenantId());
        // 核验原定义仍存在且当前主体有该定义所属工作组访问权限（已删除返 404，越权返 403）
        JobDefinition definition = requireDefinitionAccessible(ctx, source.definitionKey());

        RerunExecutionRequest safeReq = req == null ? new RerunExecutionRequest(null, null, null, null) : req;
        boolean isHttpJob = HttpJobHandler.HANDLER_NAME.equals(source.handlerName())
                || HttpJobHandler.HANDLER_NAME.equals(definition.handlerName());
        boolean forwardRerunParams = shouldForwardUserParams(
                ctx, isHttpJob, safeReq.params(), source.paramsSnapshot());
        RerunJobRequest.Builder builder = RerunJobRequest.builder(source.id())
                .triggeredBy(ctx.principal().userId());
        if (safeReq.params() != null && forwardRerunParams) {
            builder.params(toParamsPayload(safeReq.params()));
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

        JobExecution created = jobClient.rerunExecution(builder.build());
        log.info("控制台人工重跑派生新实例: tenantId={}, sourceExecutionId={}, newExecutionId={}, triggeredBy={}",
                source.tenantId(), source.id(), created.id(), ctx.principal().userId());
        return new RerunExecutionResponse(
                source.id(),
                JobExecutionResponse.from(created, executionStore.isActive(created.id()))
        );
    }

    /**
     * 分页并可选按状态筛选查询动态切片父汇总实例（{@code SHARD_PARENT}）的实时进度、聚合统计与分片明细，
     * 强校验租户域与 {@code allowedWorkerGroups} 数据域边界。
     */
    public ExecutionShardsResponse listExecutionShards(AdminRequestContext ctx,
                                                       String executionId,
                                                       JobExecutionStatus status,
                                                       int page,
                                                       int size) {
        JobExecution parent = requireExecutionAccessible(ctx, executionId);
        ShardExecutionPage shardPage = jobClient.findShardExecutions(
                new ShardExecutionQuery(parent.id(), status, page, size));
        List<String> activeCandidates = new ArrayList<>();
        for (JobExecution shard : shardPage.items()) {
            if (shard.status().isActive()) {
                activeCandidates.add(shard.id());
            }
        }
        Set<String> activeIds = activeCandidates.isEmpty()
                ? Set.of()
                : executionStore.findActiveIds(activeCandidates);
        List<JobExecutionResponse> items = shardPage.items().stream()
                .map(s -> JobExecutionResponse.from(s, activeIds.contains(s.id())))
                .toList();
        ShardSummaryStats summary = shardPage.summary();
        return new ExecutionShardsResponse(
                parent.id(),
                parent.status(),
                parent.executionKind(),
                parent.resumedFromExecutionId(),
                summary.total(),
                summary.pending(),
                summary.running(),
                summary.succeeded(),
                summary.failed(),
                summary.cancelled(),
                summary.discarded(),
                summary.completed(),
                shardPage.progressPercent(),
                shardPage.page(),
                shardPage.size(),
                shardPage.total(),
                items
        );
    }

    /**
     * 对已终态（{@code FAILED}/{@code CANCELLED}）动态切片父汇总实例执行不可变「续跑失败分片」，
     * 强校验 {@code TenantScope}（含 {@code global} 域）与目标定义/执行实例所属 {@code allowedWorkerGroups}。
     */
    public ResumeShardingExecutionResponse resumeFailedShards(AdminRequestContext ctx,
                                                              String executionId,
                                                              ResumeShardingExecutionRequest req) {
        JobExecution source = requireExecutionAccessible(ctx, executionId);
        contextResolver.requireGlobalAdminIfNeeded(ctx, source.tenantId());
        // 核验原定义仍存在且当前主体有该定义所属工作组访问权限（已删除返 404，越权返 403）
        requireDefinitionAccessible(ctx, source.definitionKey());

        ResumeShardingExecutionRequest safeReq = req == null
                ? new ResumeShardingExecutionRequest(null, null, null)
                : req;
        ResumeShardingRequest.Builder builder = ResumeShardingRequest.builder(source.id())
                .triggeredBy(ctx.principal().userId());
        if (safeReq.delayMs() != null) {
            builder.delay(Duration.ofMillis(safeReq.delayMs()));
        }
        if (safeReq.scheduledAt() != null) {
            builder.scheduledAt(safeReq.scheduledAt());
        }
        if (trimToNull(safeReq.bizKey()) != null) {
            builder.bizKey(safeReq.bizKey().trim());
        }

        JobExecution created = jobClient.resumeShardingExecution(builder.build());
        log.info("控制台续跑动态切片失败分片并派生新父实例: tenantId={}, sourceExecutionId={}, newExecutionId={}, triggeredBy={}",
                source.tenantId(), source.id(), created.id(), ctx.principal().userId());
        return new ResumeShardingExecutionResponse(
                source.id(),
                JobExecutionResponse.from(created, executionStore.isActive(created.id()))
        );
    }

    // ===== 4. 内部校验与辅助方法 =====

    private JobDefinition requireDefinitionAccessible(AdminRequestContext ctx, String definitionKey) {
        JobDefinition def = definitionStore.findByKey(ctx.effectiveTenantId(), definitionKey)
                .orElseThrow(() -> new AdminNotFoundException("未找到 JobDefinition: " + definitionKey));
        contextResolver.requireWorkerGroupAllowed(ctx.principal(), def.workerGroup());
        return def;
    }

    /**
     * 校验目标执行实例存在且符合当前主体的 {@link TenantScope} 与 {@code allowedWorkerGroups} 隔离边界。
     */
    public JobExecution requireExecutionAccessible(AdminRequestContext ctx, String executionId) {
        JobExecution exec = executionStore.findById(executionId)
                .orElseThrow(() -> new AdminNotFoundException("未找到 JobExecution: " + executionId));
        contextResolver.requireTenantMatch(ctx, exec.tenantId(), executionId);
        contextResolver.requireWorkerGroupAllowed(ctx.principal(), exec.workerGroup());
        return exec;
    }

    private Object toParamsPayload(Object rawParams) {
        if (rawParams instanceof String str) {
            // 统一交由内核 JobClient.enqueue 执行一次 JSON 合法性与长度校验，避免控制面与内核双重解析
            return new RawJson(str);
        }
        return rawParams;
    }

    /**
     * 判断触发/重跑请求中的用户入参是否应当透传给引擎，并对内置 {@code HttpJob}（{@code ateng.http}）
     * 实施低权限覆写拦截（ADR-0011 安全基线）。
     *
     * <p>无 {@code ateng-job:definition:write} 权限主体仅允许原样触发/重跑（省略 {@code params} 或回传与基准快照
     * 语义等价的 JSON）；核验通过后返回 {@code false} 丢弃用户输入并让引擎直接继承服务端权威基准快照，
     * 彻底杜绝重复键等解析器差分攻击；存在任意参数改动时抛出 403。</p>
     *
     * @return 应透传用户输入 {@code params} 返回 {@code true}；应直接继承基准快照返回 {@code false}
     */
    private boolean shouldForwardUserParams(AdminRequestContext ctx,
                                            boolean isHttpJob,
                                            Object requestedParams,
                                            String baselineJson) {
        if (!isHttpJob || ctx.principal().hasPermission(JobPermission.DEFINITION_WRITE)) {
            return true;
        }
        if (requestedParams == null) {
            return false;
        }
        if (!JsonSemanticComparator.isEquivalent(jsonCodec, requestedParams, baselineJson)) {
            throw new AdminPermissionDeniedException(
                    JobPermission.DEFINITION_WRITE,
                    "覆写 HttpJob（ateng.http）请求参数需要 " + JobPermission.DEFINITION_WRITE.code()
                            + " 权限；仅具备触发权限时请保持参数与原定义/原快照一致或留空"
            );
        }
        return false;
    }

    private String resolveSchemaFromLocalHandler(String handlerName, String workerGroup, JobPrincipal principal) {
        Optional<JobHandler<?>> handlerOpt = jobEngine.handlerRegistry().find(handlerName);
        if (handlerOpt.isEmpty()) {
            return null;
        }
        JobHandler<?> handler = handlerOpt.get();
        String effectiveGroup = jobEngine.resolveWorkerGroup(handler);
        if (!Objects.equals(effectiveGroup, workerGroup)
                || !principal.isWorkerGroupAllowed(effectiveGroup)) {
            return null;
        }
        return safeGenerateSchema(handler);
    }

    private String safeGenerateSchema(JobHandler<?> handler) {
        try {
            return jobEngine.schemaGenerator().generateSchema(handler.parameterGenericType());
        } catch (Exception e) {
            log.debug("生成处理器参数 Schema 失败: handler={}", handler.name(), e);
            return null;
        }
    }

    private static List<WorkerNodeInfo> filterNodesByDataScope(List<WorkerNodeInfo> nodes, Set<String> allowedGroups) {
        if (allowedGroups.isEmpty()) {
            return nodes;
        }
        return nodes.stream().filter(n -> allowedGroups.contains(n.workerGroup())).toList();
    }

    private Set<String> collectLocalHandlerNames() {
        Set<String> names = new LinkedHashSet<>();
        for (JobHandler<?> handler : jobEngine.handlerRegistry().all()) {
            names.add(jobEngine.resolveWorkerGroup(handler) + "::" + handler.name());
        }
        return names;
    }

    private static Map<String, List<String>> buildOnlineHandlersByGroup(List<WorkerNodeInfo> nodes) {
        Map<String, List<String>> map = new LinkedHashMap<>();
        for (WorkerNodeInfo node : nodes) {
            if (node.status() != WorkerNodeStatus.ONLINE) {
                continue;
            }
            map.computeIfAbsent(node.workerGroup(), k -> new ArrayList<>()).addAll(node.registeredHandlers());
        }
        return map;
    }

    private static boolean isHandlerRegistered(JobDefinition def,
                                                 Set<String> localHandlers,
                                                 Map<String, List<String>> onlineHandlersByGroup) {
        if (localHandlers.contains(def.workerGroup() + "::" + def.handlerName())) {
            return true;
        }
        List<String> groupHandlers = onlineHandlersByGroup.get(def.workerGroup());
        return groupHandlers != null && groupHandlers.contains(def.handlerName());
    }

    private static JobDefinitionResponse toDefinitionResponse(JobDefinition def,
                                                              Set<String> localHandlers,
                                                              Map<String, List<String>> onlineHandlersByGroup,
                                                              List<WorkerNodeInfo> allNodes) {
        boolean registered = isHandlerRegistered(def, localHandlers, onlineHandlersByGroup);
        int onlineCount = 0;
        int groupOnlineCount = 0;
        for (WorkerNodeInfo node : allNodes) {
            if (node.status() == WorkerNodeStatus.ONLINE
                    && NodeRole.hasRole(node.rolesMask(), NodeRole.WORKER)
                    && def.workerGroup().equals(node.workerGroup())) {
                groupOnlineCount++;
                if (node.registeredHandlers().contains(def.handlerName())) {
                    onlineCount++;
                }
            }
        }
        return JobDefinitionResponse.from(def, registered, onlineCount, groupOnlineCount);
    }

    private static String trimToNull(String value) {
        return JobInputValidator.trimToNull(value);
    }

    private static final class HandlerBuilder {
        final String handlerName;
        final String workerGroup;
        final String displayName;
        final String description;
        final String paramsSchema;
        final boolean registeredLocally;
        final Set<String> onlineNodeIds = new LinkedHashSet<>();

        HandlerBuilder(String handlerName, String workerGroup, String displayName,
                       String description, String paramsSchema, boolean registeredLocally) {
            this.handlerName = handlerName;
            this.workerGroup = workerGroup;
            this.displayName = displayName;
            this.description = description;
            this.paramsSchema = paramsSchema;
            this.registeredLocally = registeredLocally;
        }

        HandlerSummaryResponse build() {
            return new HandlerSummaryResponse(
                    handlerName, workerGroup, displayName, description, paramsSchema,
                    registeredLocally, List.copyOf(onlineNodeIds)
            );
        }
    }
}
