package io.github.atengk.job.admin.service;

import io.github.atengk.job.admin.dto.BootstrapResponse;
import io.github.atengk.job.admin.dto.CancelExecutionResponse;
import io.github.atengk.job.admin.dto.CreateDefinitionRequest;
import io.github.atengk.job.admin.dto.CronPreviewRequest;
import io.github.atengk.job.admin.dto.CronPreviewResponse;
import io.github.atengk.job.admin.dto.DefinitionSchemaResponse;
import io.github.atengk.job.admin.dto.ExecutionLogItemResponse;
import io.github.atengk.job.admin.dto.ExecutionLogPageResponse;
import io.github.atengk.job.admin.dto.HandlerSummaryResponse;
import io.github.atengk.job.admin.dto.JobDefinitionResponse;
import io.github.atengk.job.admin.dto.JobExecutionResponse;
import io.github.atengk.job.admin.dto.OverviewMetricsResponse;
import io.github.atengk.job.admin.dto.RerunExecutionRequest;
import io.github.atengk.job.admin.dto.RerunExecutionResponse;
import io.github.atengk.job.admin.dto.TriggerDefinitionRequest;
import io.github.atengk.job.admin.dto.UpdateDefinitionRequest;
import io.github.atengk.job.admin.dto.WorkerNodeResponse;
import io.github.atengk.job.admin.exception.AdminBadRequestException;
import io.github.atengk.job.admin.exception.AdminConflictException;
import io.github.atengk.job.admin.exception.AdminNotFoundException;
import io.github.atengk.job.admin.security.AdminContextResolver;
import io.github.atengk.job.admin.security.AdminRequestContext;
import io.github.atengk.job.admin.security.JobPermission;
import io.github.atengk.job.admin.security.JobPrincipal;
import io.github.atengk.job.admin.web.AdminPathHelper;
import io.github.atengk.job.core.client.JobClient;
import io.github.atengk.job.core.cron.CronExpression;
import io.github.atengk.job.core.handler.JobHandler;
import io.github.atengk.job.core.id.UuidV7Generator;
import io.github.atengk.job.core.model.BizKeyConflictPolicy;
import io.github.atengk.job.core.model.CancelResult;
import io.github.atengk.job.core.model.DefinitionQuery;
import io.github.atengk.job.core.model.DefinitionSource;
import io.github.atengk.job.core.model.EnqueueRequest;
import io.github.atengk.job.core.model.ExecutionLogEntry;
import io.github.atengk.job.core.model.ExecutionMetricsSummary;
import io.github.atengk.job.core.model.ExecutionQuery;
import io.github.atengk.job.core.model.JobDefinition;
import io.github.atengk.job.core.model.JobExecution;
import io.github.atengk.job.core.model.JobExecutionStatus;
import io.github.atengk.job.core.model.MisfirePolicy;
import io.github.atengk.job.core.model.OverlappingPolicy;
import io.github.atengk.job.core.model.PageResult;
import io.github.atengk.job.core.model.RawJson;
import io.github.atengk.job.core.model.TenantScope;
import io.github.atengk.job.core.model.TriggerConfig;
import io.github.atengk.job.core.model.TriggerSource;
import io.github.atengk.job.core.model.TriggerType;
import io.github.atengk.job.core.model.WorkerGroup;
import io.github.atengk.job.core.model.WorkerNodeInfo;
import io.github.atengk.job.core.model.WorkerNodeStatus;
import io.github.atengk.job.core.schedule.TriggerScheduleCalculator;
import io.github.atengk.job.core.spi.JobJsonCodec;
import io.github.atengk.job.core.spi.JobLogStore;
import io.github.atengk.job.core.store.JobDefinitionStore;
import io.github.atengk.job.core.store.JobExecutionStore;
import io.github.atengk.job.core.store.WorkerNodeStore;
import io.github.atengk.job.engine.JobEngine;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Clock;
import java.time.DateTimeException;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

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
    private static final int DEFAULT_PREVIEW_COUNT = 5;
    private static final int MAX_PREVIEW_COUNT = 50;
    private static final int MAX_LOG_PAGE_LIMIT = 1000;
    private static final long DEFAULT_MISFIRE_THRESHOLD_MS = 60_000L;
    private static final long DEFAULT_RETRY_BACKOFF_MS = 10_000L;
    private static final long DEFAULT_ALERT_COOLDOWN_MS = 300_000L;

    private final JobEngine jobEngine;
    private final AdminContextResolver contextResolver;
    private final String configuredBasePath;
    private final String platformVersion;
    private final Clock clock;
    private final UuidV7Generator idGenerator;
    private final JobDefinitionStore definitionStore;
    private final JobExecutionStore executionStore;
    private final JobLogStore logStore;
    private final WorkerNodeStore workerNodeStore;
    private final JobClient jobClient;
    private final JobJsonCodec jsonCodec;
    private final TriggerScheduleCalculator scheduleCalculator;

    public AdminControlPlaneService(JobEngine jobEngine,
                                    AdminContextResolver contextResolver,
                                    String configuredBasePath,
                                    String platformVersion) {
        this.jobEngine = Objects.requireNonNull(jobEngine, "jobEngine 不能为空");
        this.contextResolver = Objects.requireNonNull(contextResolver, "contextResolver 不能为空");
        this.configuredBasePath = AdminPathHelper.normalizeBasePath(configuredBasePath);
        this.platformVersion = (platformVersion == null || platformVersion.isBlank()) ? "0.1.0-SNAPSHOT" : platformVersion;
        this.clock = jobEngine.clock();
        this.idGenerator = new UuidV7Generator(this.clock);
        this.definitionStore = jobEngine.definitionStore();
        this.executionStore = jobEngine.executionStore();
        this.logStore = jobEngine.logStore();
        this.workerNodeStore = jobEngine.workerNodeStore();
        this.jobClient = jobEngine.client();
        this.jsonCodec = jobEngine.jsonCodec();
        this.scheduleCalculator = new TriggerScheduleCalculator(this.jsonCodec);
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
                )
        );
    }

    public OverviewMetricsResponse overviewMetrics(AdminRequestContext ctx,
                                                   Long fromMs,
                                                   Long toMs,
                                                   Integer buckets) {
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
        Set<String> allowedGroups = ctx.principal().allowedWorkerGroups();

        List<WorkerNodeInfo> nodes = filterNodesByDataScope(workerNodeStore.findAll(), allowedGroups);
        Map<String, List<String>> onlineHandlersByGroup = buildOnlineHandlersByGroup(nodes);
        Set<String> localHandlers = collectLocalHandlerNames();

        List<JobDefinition> definitions = definitionStore.findAllByTenant(ctx.effectiveTenantId()).stream()
                .filter(d -> ctx.principal().isWorkerGroupAllowed(d.workerGroup()))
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
                ctx.effectiveTenantId(), allowedGroups, safeFrom, safeTo, bucketCount);
        long terminalTotal = summary.succeededInWindow() + summary.failedInWindow()
                + summary.cancelledInWindow() + summary.discardedInWindow();
        double successRate = terminalTotal == 0L ? 1.0 : (double) summary.succeededInWindow() / terminalTotal;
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
                capacity += node.maxConcurrency();
                activeSum += node.activeCount();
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
            if (!principal.isWorkerGroupAllowed(handler.workerGroup())) {
                continue;
            }
            String schema = safeGenerateSchema(handler);
            String key = handler.workerGroup() + "::" + handler.name();
            merged.put(key, new HandlerBuilder(
                    handler.name(), handler.workerGroup(), handler.displayName(), handler.description(), schema, true));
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
        List<WorkerNodeResponse> items = filtered.subList(fromIdx, toIdx).stream()
                .map(WorkerNodeResponse::from)
                .toList();
        return new PageResult<>(safePage, safeSize, total, items);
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
            throw new AdminBadRequestException("请求体不能为空");
        }
        String tenantId = ctx.effectiveTenantId();
        contextResolver.requireGlobalAdminIfNeeded(ctx, tenantId);

        String key = requireNonBlank(req.definitionKey(), "definitionKey");
        String handlerName = requireNonBlank(req.handlerName(), "handlerName");
        String workerGroup = trimToNull(req.workerGroup());
        if (workerGroup == null) {
            workerGroup = WorkerGroup.DEFAULT_NAME;
        }
        contextResolver.requireWorkerGroupAllowed(ctx.principal(), workerGroup);

        TriggerType triggerType = req.triggerType() == null ? TriggerType.MANUAL : req.triggerType();
        String triggerConfig = normalizeAndValidateTriggerConfig(triggerType, req.triggerConfig());
        boolean enabled = req.enabled() == null || req.enabled();
        long nowMs = clock.millis();
        Long nextFireAt = enabled ? scheduleCalculator.computeInitialNextFireAt(triggerType, triggerConfig, nowMs) : null;

        String defaultParams = validateOptionalJson(req.defaultParams(), "defaultParams");
        String paramsSchema = validateOptionalJson(req.paramsSchema(), "paramsSchema");
        if (paramsSchema == null) {
            paramsSchema = resolveSchemaFromLocalHandler(handlerName, workerGroup, ctx.principal());
        }

        JobDefinition def = new JobDefinition(
                idGenerator.generate(),
                tenantId,
                key,
                workerGroup,
                handlerName,
                trimToNull(req.displayName()) == null ? key : req.displayName().trim(),
                trimToNull(req.description()),
                triggerType,
                triggerConfig,
                defaultParams,
                paramsSchema,
                req.overlappingPolicy() == null ? OverlappingPolicy.SKIP : req.overlappingPolicy(),
                req.misfirePolicy() == null ? MisfirePolicy.IGNORE : req.misfirePolicy(),
                nonNegativeOrDefault(req.misfireThresholdMs(), DEFAULT_MISFIRE_THRESHOLD_MS, "misfireThresholdMs"),
                (int) nonNegativeOrDefault(req.maxConcurrency() == null ? null : req.maxConcurrency().longValue(), 0L, "maxConcurrency"),
                (int) nonNegativeOrDefault(req.maxQueueSize() == null ? null : req.maxQueueSize().longValue(), 0L, "maxQueueSize"),
                0,
                (int) nonNegativeOrDefault(req.maxRetries() == null ? null : req.maxRetries().longValue(), 0L, "maxRetries"),
                nonNegativeOrDefault(req.retryBackoffMs(), DEFAULT_RETRY_BACKOFF_MS, "retryBackoffMs"),
                (int) nonNegativeOrDefault(req.failoverMaxRetries() == null ? null : req.failoverMaxRetries().longValue(), 1L, "failoverMaxRetries"),
                nonNegativeOrDefault(req.timeoutMs(), 0L, "timeoutMs"),
                enabled,
                nextFireAt,
                null,
                0,
                Math.max(1, req.alertFailureThreshold() == null ? 1 : req.alertFailureThreshold()),
                nonNegativeOrDefault(req.alertCooldownMs(), DEFAULT_ALERT_COOLDOWN_MS, "alertCooldownMs"),
                null,
                0,
                trimToNull(req.calendarKey()),
                DefinitionSource.CONSOLE,
                ctx.principal().userId(),
                0L,
                nowMs,
                nowMs
        );
        if (!definitionStore.insertIfAbsent(def)) {
            throw new AdminConflictException("同租户下已存在同名 JobDefinition: " + key);
        }
        log.info("控制台新建 JobDefinition: tenantId={}, definitionKey={}, workerGroup={}, updatedBy={}",
                tenantId, key, workerGroup, ctx.principal().userId());
        List<WorkerNodeInfo> nodes = workerNodeStore.findAll();
        return toDefinitionResponse(def, collectLocalHandlerNames(), buildOnlineHandlersByGroup(nodes), nodes);
    }

    public JobDefinitionResponse updateDefinition(AdminRequestContext ctx,
                                                  String definitionKey,
                                                  UpdateDefinitionRequest req) {
        if (req == null) {
            throw new AdminBadRequestException("请求体不能为空");
        }
        JobDefinition existing = requireDefinitionAccessible(ctx, definitionKey);
        contextResolver.requireGlobalAdminIfNeeded(ctx, existing.tenantId());

        if (req.version() == null) {
            throw new AdminBadRequestException("VERSION_REQUIRED", "更新 JobDefinition 必须提供乐观锁 version");
        }
        long expectedVersion = req.version();

        String targetGroup = trimToNull(req.workerGroup()) == null ? existing.workerGroup() : req.workerGroup().trim();
        contextResolver.requireWorkerGroupAllowed(ctx.principal(), targetGroup);

        TriggerType triggerType = req.triggerType() == null ? existing.triggerType() : req.triggerType();
        String rawTriggerCfg;
        if (req.triggerConfig() != null) {
            rawTriggerCfg = req.triggerConfig();
        } else if (triggerType != existing.triggerType()
                && (triggerType == TriggerType.MANUAL || triggerType == TriggerType.ONE_SHOT)) {
            rawTriggerCfg = null;
        } else {
            rawTriggerCfg = existing.triggerConfig();
        }
        String triggerConfig = normalizeAndValidateTriggerConfig(triggerType, rawTriggerCfg);
        boolean enabled = req.enabled() == null ? existing.enabled() : req.enabled();
        long nowMs = clock.millis();
        // 仅当触发类型/配置变更或由停用切至启用时重算 nextFireAt，避免无关字段修改破坏运行期 FIXED_DELAY 的 null 语义
        boolean scheduleChanged = !existing.enabled()
                || triggerType != existing.triggerType()
                || !Objects.equals(triggerConfig, existing.triggerConfig());
        Long nextFireAt = !enabled
                ? null
                : (scheduleChanged
                        ? scheduleCalculator.computeInitialNextFireAt(triggerType, triggerConfig, nowMs)
                        : existing.nextFireAt());
        String defaultParams = req.defaultParams() == null
                ? existing.defaultParams()
                : validateOptionalJson(req.defaultParams(), "defaultParams");
        String paramsSchema = req.paramsSchema() == null
                ? existing.paramsSchema()
                : validateOptionalJson(req.paramsSchema(), "paramsSchema");

        JobDefinition updated = new JobDefinition(
                existing.id(),
                existing.tenantId(),
                existing.definitionKey(),
                targetGroup,
                trimToNull(req.handlerName()) == null ? existing.handlerName() : req.handlerName().trim(),
                trimToNull(req.displayName()) == null ? existing.displayName() : req.displayName().trim(),
                req.description() == null ? existing.description() : trimToNull(req.description()),
                triggerType,
                triggerConfig,
                defaultParams,
                paramsSchema,
                req.overlappingPolicy() == null ? existing.overlappingPolicy() : req.overlappingPolicy(),
                req.misfirePolicy() == null ? existing.misfirePolicy() : req.misfirePolicy(),
                nonNegativeOrDefault(req.misfireThresholdMs(), existing.misfireThresholdMs(), "misfireThresholdMs"),
                (int) nonNegativeOrDefault(req.maxConcurrency() == null ? null : req.maxConcurrency().longValue(), existing.maxConcurrency(), "maxConcurrency"),
                (int) nonNegativeOrDefault(req.maxQueueSize() == null ? null : req.maxQueueSize().longValue(), existing.maxQueueSize(), "maxQueueSize"),
                existing.runningCount(),
                (int) nonNegativeOrDefault(req.maxRetries() == null ? null : req.maxRetries().longValue(), existing.maxRetries(), "maxRetries"),
                nonNegativeOrDefault(req.retryBackoffMs(), existing.retryBackoffMs(), "retryBackoffMs"),
                (int) nonNegativeOrDefault(req.failoverMaxRetries() == null ? null : req.failoverMaxRetries().longValue(), existing.failoverMaxRetries(), "failoverMaxRetries"),
                nonNegativeOrDefault(req.timeoutMs(), existing.timeoutMs(), "timeoutMs"),
                enabled,
                nextFireAt,
                existing.lastFireAt(),
                existing.consecutiveFailures(),
                req.alertFailureThreshold() == null ? existing.alertFailureThreshold() : Math.max(1, req.alertFailureThreshold()),
                nonNegativeOrDefault(req.alertCooldownMs(), existing.alertCooldownMs(), "alertCooldownMs"),
                existing.lastAlertAt(),
                existing.suppressedAlertCount(),
                req.calendarKey() == null ? existing.calendarKey() : trimToNull(req.calendarKey()),
                existing.source(),
                ctx.principal().userId(),
                expectedVersion + 1L,
                existing.createdAt(),
                nowMs
        );
        if (!definitionStore.update(updated, expectedVersion)) {
            throw new AdminConflictException("更新 JobDefinition 发生乐观锁版本冲突，请刷新后重试: " + definitionKey);
        }
        log.info("控制台更新 JobDefinition: tenantId={}, definitionKey={}, updatedBy={}, version={}",
                existing.tenantId(), definitionKey, ctx.principal().userId(), expectedVersion + 1L);
        JobDefinition reloaded = definitionStore.findByKey(existing.tenantId(), definitionKey).orElse(updated);
        List<WorkerNodeInfo> nodes = workerNodeStore.findAll();
        return toDefinitionResponse(reloaded, collectLocalHandlerNames(), buildOnlineHandlersByGroup(nodes), nodes);
    }

    public void deleteDefinition(AdminRequestContext ctx, String definitionKey) {
        JobDefinition existing = requireDefinitionAccessible(ctx, definitionKey);
        contextResolver.requireGlobalAdminIfNeeded(ctx, existing.tenantId());
        if (!definitionStore.deleteByKeyIfNoActive(existing.tenantId(), definitionKey)) {
            if (definitionStore.findByKey(existing.tenantId(), definitionKey).isEmpty()) {
                throw new AdminNotFoundException("未找到 JobDefinition: " + definitionKey);
            }
            throw new AdminConflictException("ACTIVE_EXECUTIONS_EXIST",
                    "存在活跃执行实例，请先取消后再删除: " + definitionKey);
        }
        log.info("控制台删除 JobDefinition: tenantId={}, definitionKey={}, operator={}",
                existing.tenantId(), definitionKey, ctx.principal().userId());
    }

    public JobDefinitionResponse toggleDefinition(AdminRequestContext ctx, String definitionKey, boolean enabled) {
        JobDefinition existing = requireDefinitionAccessible(ctx, definitionKey);
        contextResolver.requireGlobalAdminIfNeeded(ctx, existing.tenantId());
        long nowMs = clock.millis();
        Long nextFireAt = enabled
                ? scheduleCalculator.computeInitialNextFireAt(existing.triggerType(), existing.triggerConfig(), nowMs)
                : null;
        if (!definitionStore.setEnabled(
                existing.tenantId(), definitionKey, enabled, nextFireAt, ctx.principal().userId(), nowMs)) {
            throw new AdminNotFoundException("未找到 JobDefinition: " + definitionKey);
        }
        log.info("控制台切换 JobDefinition 启停状态: tenantId={}, definitionKey={}, enabled={}, updatedBy={}",
                existing.tenantId(), definitionKey, enabled, ctx.principal().userId());
        JobDefinition reloaded = definitionStore.findByKey(existing.tenantId(), definitionKey)
                .orElseThrow(() -> new AdminNotFoundException("未找到 JobDefinition: " + definitionKey));
        List<WorkerNodeInfo> nodes = workerNodeStore.findAll();
        return toDefinitionResponse(reloaded, collectLocalHandlerNames(), buildOnlineHandlersByGroup(nodes), nodes);
    }

    public JobExecutionResponse triggerDefinition(AdminRequestContext ctx,
                                                  String definitionKey,
                                                  TriggerDefinitionRequest req) {
        JobDefinition existing = requireDefinitionAccessible(ctx, definitionKey);
        contextResolver.requireGlobalAdminIfNeeded(ctx, existing.tenantId());
        TriggerDefinitionRequest safeReq = req == null
                ? new TriggerDefinitionRequest(null, null, null, null, null)
                : req;
        if (safeReq.delayMs() != null && safeReq.scheduledAt() != null) {
            throw new AdminBadRequestException("delayMs 与 scheduledAt 不能同时指定");
        }
        if (safeReq.delayMs() != null && safeReq.delayMs() < 0L) {
            throw new AdminBadRequestException("delayMs 不能为负数");
        }

        EnqueueRequest.Builder builder = EnqueueRequest.builder(existing.definitionKey())
                .tenantId(existing.tenantId())
                .triggerSource(TriggerSource.MANUAL)
                .triggeredBy(ctx.principal().userId())
                .conflictPolicy(safeReq.conflictPolicy() == null
                        ? BizKeyConflictPolicy.IGNORE_EXISTING
                        : safeReq.conflictPolicy());
        if (safeReq.params() != null) {
            builder.params(toParamsPayload(safeReq.params()));
        }
        if (safeReq.delayMs() != null) {
            builder.delay(Duration.ofMillis(safeReq.delayMs()));
        } else if (safeReq.scheduledAt() != null) {
            builder.scheduledAt(safeReq.scheduledAt());
        }
        if (trimToNull(safeReq.bizKey()) != null) {
            builder.bizKey(safeReq.bizKey().trim());
        }

        String executionId = jobClient.enqueue(builder.build());
        JobExecution created = executionStore.findById(executionId)
                .orElseThrow(() -> new AdminNotFoundException("新触发的执行实例未落库: " + executionId));
        log.info("[AtengJob] 控制台手动触发任务: tenantId={}, definitionKey={}, executionId={}, operator={}, delayMs={}, bizKey={}",
                existing.tenantId(), existing.definitionKey(), executionId, ctx.principal().userId(),
                safeReq.delayMs(), trimToNull(safeReq.bizKey()));
        return JobExecutionResponse.from(created, executionStore.isActive(executionId));
    }

    public DefinitionSchemaResponse getDefinitionSchema(AdminRequestContext ctx, String definitionKey) {
        JobDefinition def = requireDefinitionAccessible(ctx, definitionKey);
        String schema = def.paramsSchema();
        if (schema == null || schema.isBlank()) {
            schema = resolveSchemaFromLocalHandler(def.handlerName(), def.workerGroup(), ctx.principal());
        }
        return new DefinitionSchemaResponse(def.definitionKey(), def.handlerName(), schema, def.defaultParams());
    }

    public CronPreviewResponse previewCron(CronPreviewRequest req) {
        if (req == null || req.expression() == null || req.expression().isBlank()) {
            throw new AdminBadRequestException("INVALID_CRON", "cron expression 不能为空");
        }
        CronExpression cron;
        try {
            cron = CronExpression.parse(req.expression());
        } catch (IllegalArgumentException ex) {
            throw new AdminBadRequestException("INVALID_CRON", ex.getMessage());
        }
        ZoneId zoneId;
        String zoneStr = trimToNull(req.zoneId());
        try {
            zoneId = zoneStr == null ? ZoneId.of("UTC") : ZoneId.of(zoneStr);
        } catch (DateTimeException ex) {
            throw new AdminBadRequestException("INVALID_TIMEZONE", "非法时区 ID: " + zoneStr);
        }
        int count = req.count() == null ? DEFAULT_PREVIEW_COUNT : req.count();
        if (count < 1 || count > MAX_PREVIEW_COUNT) {
            throw new AdminBadRequestException("count 必须在 1.." + MAX_PREVIEW_COUNT + " 之间");
        }
        long fromMs = req.fromMs() == null ? clock.millis() : req.fromMs();
        ZonedDateTime start = ZonedDateTime.ofInstant(Instant.ofEpochMilli(fromMs), zoneId);
        List<CronPreviewResponse.FireTimeItem> items = cron.preview(start, count).stream()
                .map(zdt -> new CronPreviewResponse.FireTimeItem(zdt.toOffsetDateTime().toString(), zdt.toInstant().toEpochMilli()))
                .toList();
        return new CronPreviewResponse(cron.expression(), zoneId.getId(), items);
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
                size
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

    public CancelExecutionResponse cancelExecution(AdminRequestContext ctx, String executionId) {
        JobExecution exec = requireExecutionAccessible(ctx, executionId);
        CancelResult result = jobClient.cancelById(exec.id());
        log.info("控制台取消执行实例: tenantId={}, executionId={}, result={}, operator={}",
                exec.tenantId(), exec.id(), result, ctx.principal().userId());
        return new CancelExecutionResponse(exec.id(), result, ctx.principal().userId());
    }

    public RerunExecutionResponse rerunExecution(AdminRequestContext ctx,
                                                 String executionId,
                                                 RerunExecutionRequest req) {
        JobExecution source = requireExecutionAccessible(ctx, executionId);
        contextResolver.requireGlobalAdminIfNeeded(ctx, source.tenantId());
        // 核验原定义仍存在且当前主体有该定义所属工作组访问权限（已删除返 404，越权返 403）
        requireDefinitionAccessible(ctx, source.definitionKey());

        RerunExecutionRequest safeReq = req == null ? new RerunExecutionRequest(null, null, null, null) : req;
        if (safeReq.delayMs() != null && safeReq.scheduledAt() != null) {
            throw new AdminBadRequestException("delayMs 与 scheduledAt 不能同时指定");
        }
        if (safeReq.delayMs() != null && safeReq.delayMs() < 0L) {
            throw new AdminBadRequestException("delayMs 不能为负数");
        }

        String requestedBizKey = trimToNull(safeReq.bizKey());
        if (requestedBizKey != null) {
            PageResult<JobExecution> existingByBizKey = executionStore.query(new ExecutionQuery(
                    source.tenantId(), Set.of(), source.definitionKey(), null, null, null,
                    requestedBizKey, null, null, null, 1, 20));
            List<String> candidateIds = existingByBizKey.items().stream().map(JobExecution::id).toList();
            if (!candidateIds.isEmpty() && !executionStore.findActiveIds(candidateIds).isEmpty()) {
                throw new AdminConflictException("BIZ_KEY_CONFLICT",
                        "同定义下已存在活跃 bizKey 执行实例，请更换 bizKey 或待原实例终态后重跑: " + requestedBizKey);
            }
        }

        // 人工重跑始终派生全新不可变 JobExecution（绝不修改原执行记录）
        EnqueueRequest.Builder builder = EnqueueRequest.builder(source.definitionKey())
                .tenantId(source.tenantId())
                .triggerSource(TriggerSource.RERUN)
                .triggeredBy(ctx.principal().userId())
                .conflictPolicy(BizKeyConflictPolicy.IGNORE_EXISTING);
        if (safeReq.params() != null) {
            builder.params(toParamsPayload(safeReq.params()));
        } else if (source.paramsSnapshot() != null) {
            builder.params(new RawJson(source.paramsSnapshot()));
        }
        if (safeReq.delayMs() != null) {
            builder.delay(Duration.ofMillis(safeReq.delayMs()));
        } else if (safeReq.scheduledAt() != null) {
            builder.scheduledAt(safeReq.scheduledAt());
        }
        if (requestedBizKey != null) {
            builder.bizKey(requestedBizKey);
        }

        long callStartMs = clock.millis();
        String newExecutionId = jobClient.enqueue(builder.build());
        JobExecution created = executionStore.findById(newExecutionId)
                .orElseThrow(() -> new AdminNotFoundException("新重跑的执行实例未落库: " + newExecutionId));
        if (created.id().equals(source.id())
                || created.triggerSource() != TriggerSource.RERUN
                || created.createdAt() < callStartMs) {
            throw new AdminConflictException("BIZ_KEY_CONFLICT",
                    "重跑指定的 bizKey 与并发活跃执行冲突，未派生新实例: " + requestedBizKey);
        }
        log.info("控制台人工重跑派生新实例: tenantId={}, sourceExecutionId={}, newExecutionId={}, triggeredBy={}",
                source.tenantId(), source.id(), newExecutionId, ctx.principal().userId());
        return new RerunExecutionResponse(
                source.id(),
                JobExecutionResponse.from(created, executionStore.isActive(newExecutionId))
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

    private String normalizeAndValidateTriggerConfig(TriggerType triggerType, String rawConfig) {
        String candidate = trimToNull(rawConfig);
        if (triggerType == TriggerType.MANUAL || triggerType == TriggerType.ONE_SHOT) {
            return candidate == null
                    ? jsonCodec.toJson(TriggerConfig.manual())
                    : validateOptionalJson(candidate, "triggerConfig");
        }
        if (candidate == null) {
            throw new AdminBadRequestException("INVALID_TRIGGER_CONFIG", triggerType + " 必须提供 triggerConfig");
        }
        TriggerConfig cfg;
        try {
            cfg = jsonCodec.fromJson(candidate, TriggerConfig.class);
        } catch (RuntimeException ex) {
            throw new AdminBadRequestException("INVALID_TRIGGER_CONFIG", "triggerConfig JSON 解析失败: " + ex.getMessage());
        }
        if (cfg == null) {
            throw new AdminBadRequestException("INVALID_TRIGGER_CONFIG", "triggerConfig 不能为空");
        }
        if (triggerType == TriggerType.CRON) {
            ZoneId zoneId;
            try {
                zoneId = cfg.effectiveZoneId();
            } catch (IllegalArgumentException ex) {
                throw new AdminBadRequestException("INVALID_TIMEZONE", ex.getMessage());
            }
            try {
                CronExpression.parse(cfg.cron());
            } catch (IllegalArgumentException ex) {
                throw new AdminBadRequestException("INVALID_CRON", ex.getMessage());
            }
            return jsonCodec.toJson(TriggerConfig.cron(cfg.cron().trim(), zoneId));
        }
        try {
            if (triggerType == TriggerType.FIXED_RATE) {
                return jsonCodec.toJson(TriggerConfig.fixedRate(cfg.effectiveIntervalMs()));
            }
            return jsonCodec.toJson(TriggerConfig.fixedDelay(cfg.effectiveDelayMs()));
        } catch (IllegalArgumentException ex) {
            throw new AdminBadRequestException("INVALID_TRIGGER_CONFIG", ex.getMessage());
        }
    }

    private Object toParamsPayload(Object rawParams) {
        if (rawParams instanceof String str) {
            String trimmed = trimToNull(str);
            if (trimmed == null) {
                throw new AdminBadRequestException("INVALID_PARAMS_JSON", "params JSON 字符串不能为空白");
            }
            try {
                jsonCodec.fromJson(trimmed, Object.class);
            } catch (RuntimeException ex) {
                throw new AdminBadRequestException("INVALID_PARAMS_JSON", "params 不是合法 JSON 字符串: " + ex.getMessage());
            }
            return new RawJson(trimmed);
        }
        return rawParams;
    }

    private String validateOptionalJson(String raw, String fieldName) {
        String trimmed = trimToNull(raw);
        if (trimmed == null) {
            return null;
        }
        try {
            jsonCodec.fromJson(trimmed, Object.class);
        } catch (RuntimeException ex) {
            throw new AdminBadRequestException("INVALID_JSON", fieldName + " 不是合法 JSON: " + ex.getMessage());
        }
        return trimmed;
    }

    private String resolveSchemaFromLocalHandler(String handlerName, String workerGroup, JobPrincipal principal) {
        Optional<JobHandler<?>> handlerOpt = jobEngine.handlerRegistry().find(handlerName);
        if (handlerOpt.isEmpty()) {
            return null;
        }
        JobHandler<?> handler = handlerOpt.get();
        if (!Objects.equals(handler.workerGroup(), workerGroup)
                || !principal.isWorkerGroupAllowed(handler.workerGroup())) {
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
            names.add(handler.workerGroup() + "::" + handler.name());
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
        for (WorkerNodeInfo node : allNodes) {
            if (node.status() == WorkerNodeStatus.ONLINE
                    && def.workerGroup().equals(node.workerGroup())
                    && node.registeredHandlers().contains(def.handlerName())) {
                onlineCount++;
            }
        }
        return JobDefinitionResponse.from(def, registered, onlineCount);
    }

    private static String requireNonBlank(String value, String fieldName) {
        String trimmed = trimToNull(value);
        if (trimmed == null) {
            throw new AdminBadRequestException(fieldName + " 不能为空");
        }
        return trimmed;
    }

    private static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private static long nonNegativeOrDefault(Long value, long defaultValue, String fieldName) {
        if (value == null) {
            return defaultValue;
        }
        if (value < 0L) {
            throw new AdminBadRequestException(fieldName + " 不能为负数");
        }
        return value;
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
