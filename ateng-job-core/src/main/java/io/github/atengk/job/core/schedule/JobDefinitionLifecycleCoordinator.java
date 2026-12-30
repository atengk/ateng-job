package io.github.atengk.job.core.schedule;

import io.github.atengk.job.core.calendar.ExclusionCalendarEvaluator;
import io.github.atengk.job.core.cron.CronExpression;
import io.github.atengk.job.core.exception.JobConflictException;
import io.github.atengk.job.core.exception.JobResourceNotFoundException;
import io.github.atengk.job.core.exception.JobValidationException;
import io.github.atengk.job.core.id.UuidV7Generator;
import io.github.atengk.job.core.model.CreateJobDefinitionRequest;
import io.github.atengk.job.core.model.CronPreviewResult;
import io.github.atengk.job.core.model.DefinitionRevision;
import io.github.atengk.job.core.model.DefinitionRevisionAction;
import io.github.atengk.job.core.model.DefinitionRevisionDraft;
import io.github.atengk.job.core.model.DefinitionRevisionQuery;
import io.github.atengk.job.core.model.DefinitionRevisionSnapshot;
import io.github.atengk.job.core.model.ExclusionCalendar;
import io.github.atengk.job.core.model.ExecutionMode;
import io.github.atengk.job.core.model.JobDefinition;
import io.github.atengk.job.core.model.JobDefinitionDefaults;
import io.github.atengk.job.core.model.JobInputValidator;
import io.github.atengk.job.core.model.PageResult;
import io.github.atengk.job.core.model.RollbackDefinitionResult;
import io.github.atengk.job.core.model.RollbackJobDefinitionRequest;
import io.github.atengk.job.core.model.TenantScope;
import io.github.atengk.job.core.model.TriggerConfig;
import io.github.atengk.job.core.model.TriggerType;
import io.github.atengk.job.core.model.UpdateJobDefinitionRequest;
import io.github.atengk.job.core.spi.JobJsonCodec;
import io.github.atengk.job.core.store.DefinitionRevisionStore;
import io.github.atengk.job.core.store.ExclusionCalendarStore;
import io.github.atengk.job.core.store.JobDefinitionStore;
import io.github.atengk.job.core.store.WorkflowDefinitionStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Clock;
import java.time.DateTimeException;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * {@link JobDefinition} 内核级生命周期编排与校验协调器。
 *
 * <p>集中收口触发配置校验与归一化、{@code nextFireAt} 初始与变更重算、物理列宽与 JSON 合法性护栏、
 * 乐观锁更新、幂等保存（{@code saveOrUpdate}）、启停切换、无活跃执行保护删除以及 6 位 Cron 预演，
 * 供纯 Java {@code JobClient} 与 HTTP 控制面共用单一事实逻辑。</p>
 *
 * @author Ateng
 * @since 2026-12-28
 */
public final class JobDefinitionLifecycleCoordinator {

    private static final Logger log = LoggerFactory.getLogger(JobDefinitionLifecycleCoordinator.class);
    public static final int DEFAULT_CRON_PREVIEW_COUNT = 5;
    public static final int MAX_CRON_PREVIEW_COUNT = 50;
    private static final int MAX_UPSERT_ATTEMPTS = 3;

    private final Clock clock;
    private final UuidV7Generator idGenerator;
    private final JobDefinitionStore definitionStore;
    private final ExclusionCalendarStore calendarStore;
    private final DefinitionRevisionStore revisionStore;
    private final WorkflowDefinitionStore workflowStore;
    private final JobJsonCodec jsonCodec;
    private final TriggerScheduleCalculator scheduleCalculator;

    public JobDefinitionLifecycleCoordinator(Clock clock,
                                             UuidV7Generator idGenerator,
                                             JobDefinitionStore definitionStore,
                                             JobJsonCodec jsonCodec,
                                             TriggerScheduleCalculator scheduleCalculator) {
        this(clock, idGenerator, definitionStore, ExclusionCalendarStore.noop(),
                DefinitionRevisionStore.noop(), WorkflowDefinitionStore.noop(), jsonCodec, scheduleCalculator);
    }

    public JobDefinitionLifecycleCoordinator(Clock clock,
                                             UuidV7Generator idGenerator,
                                             JobDefinitionStore definitionStore,
                                             ExclusionCalendarStore calendarStore,
                                             JobJsonCodec jsonCodec,
                                             TriggerScheduleCalculator scheduleCalculator) {
        this(clock, idGenerator, definitionStore, calendarStore,
                DefinitionRevisionStore.noop(), WorkflowDefinitionStore.noop(), jsonCodec, scheduleCalculator);
    }

    public JobDefinitionLifecycleCoordinator(Clock clock,
                                             UuidV7Generator idGenerator,
                                             JobDefinitionStore definitionStore,
                                             ExclusionCalendarStore calendarStore,
                                             DefinitionRevisionStore revisionStore,
                                             JobJsonCodec jsonCodec,
                                             TriggerScheduleCalculator scheduleCalculator) {
        this(clock, idGenerator, definitionStore, calendarStore,
                revisionStore, WorkflowDefinitionStore.noop(), jsonCodec, scheduleCalculator);
    }

    public JobDefinitionLifecycleCoordinator(Clock clock,
                                             UuidV7Generator idGenerator,
                                             JobDefinitionStore definitionStore,
                                             ExclusionCalendarStore calendarStore,
                                             DefinitionRevisionStore revisionStore,
                                             WorkflowDefinitionStore workflowStore,
                                             JobJsonCodec jsonCodec,
                                             TriggerScheduleCalculator scheduleCalculator) {
        this.clock = Objects.requireNonNull(clock, "clock 不能为空");
        this.idGenerator = Objects.requireNonNull(idGenerator, "idGenerator 不能为空");
        this.definitionStore = Objects.requireNonNull(definitionStore, "definitionStore 不能为空");
        this.calendarStore = calendarStore != null ? calendarStore : ExclusionCalendarStore.noop();
        this.revisionStore = revisionStore != null ? revisionStore : DefinitionRevisionStore.noop();
        this.workflowStore = workflowStore != null ? workflowStore : WorkflowDefinitionStore.noop();
        this.jsonCodec = Objects.requireNonNull(jsonCodec, "jsonCodec 不能为空");
        this.scheduleCalculator = Objects.requireNonNull(scheduleCalculator, "scheduleCalculator 不能为空");
    }

    // ===== 1. 创建、乐观锁更新与幂等保存 =====

    /**
     * 按 DB-Wins 策略为代码自动发现的 {@link JobDefinition} 建档，仅当首次新插入时同事务写入 {@code CREATE} 修订。
     *
     * @param definition 待建档定义
     * @param operator   审计操作人归因（如 {@code system:code} 或 {@code worker:<nodeId>}）
     * @return 首次新插入返回 {@code true}；已存在跳过返回 {@code false}
     */
    public boolean registerCodeDefinitionIfAbsent(JobDefinition definition, String operator) {
        Objects.requireNonNull(definition, "definition 不能为空");
        DefinitionRevisionDraft draft = DefinitionRevisionDraft.of(
                idGenerator.generate(),
                DefinitionRevisionAction.CREATE,
                null,
                null,
                operator,
                null,
                definition,
                definition.createdAt(),
                jsonCodec
        );
        if (!definitionStore.insertIfAbsentWithRevision(definition, draft)) {
            return false;
        }
        appendRevisionFallbackIfNeeded(definition, draft);
        return true;
    }

    /**
     * 校验并新建受管 {@link JobDefinition}；同租户已存在同名键时抛出 {@link JobConflictException}。
     */
    public JobDefinition createDefinition(CreateJobDefinitionRequest request) {
        Objects.requireNonNull(request, "request 不能为空");
        ValidatedCreateSpec spec = validateCreateRequest(request);
        long nowMs = clock.millis();
        JobDefinition definition = buildNewDefinition(spec, nowMs);
        DefinitionRevisionDraft draft = DefinitionRevisionDraft.of(
                idGenerator.generate(),
                DefinitionRevisionAction.CREATE,
                null,
                spec.reason(),
                definition.updatedBy(),
                null,
                definition,
                nowMs,
                jsonCodec
        );
        if (!definitionStore.insertIfAbsentWithRevision(definition, draft)) {
            throw new JobConflictException(
                    JobConflictException.CODE_DEFINITION_ALREADY_EXISTS,
                    "同租户下已存在同名 JobDefinition: " + spec.definitionKey()
            );
        }
        appendRevisionFallbackIfNeeded(definition, draft);
        return definition;
    }

    /**
     * 按乐观锁版本更新既有 {@link JobDefinition}；不存在抛 {@link JobResourceNotFoundException}，
     * 版本冲突抛 {@link JobConflictException}。
     */
    public JobDefinition updateDefinition(UpdateJobDefinitionRequest request) {
        Objects.requireNonNull(request, "request 不能为空");
        JobDefinition existing = definitionStore.findByKey(request.tenantId(), request.definitionKey())
                .orElseThrow(() -> new JobResourceNotFoundException(
                        "未找到 JobDefinition: " + request.definitionKey()));

        String targetGroup = JobInputValidator.trimToNull(request.workerGroup()) == null
                ? existing.workerGroup()
                : request.workerGroup().trim();
        String targetHandler = JobInputValidator.trimToNull(request.handlerName()) == null
                ? existing.handlerName()
                : request.handlerName().trim();
        String targetDisplayName = JobInputValidator.trimToNull(request.displayName()) == null
                ? existing.displayName()
                : request.displayName().trim();
        String targetDescription = request.description() == null
                ? existing.description()
                : JobInputValidator.trimToNull(request.description());
        String targetCalendarKey = request.calendarKey() == null
                ? existing.calendarKey()
                : JobInputValidator.trimToNull(request.calendarKey());

        TriggerType triggerType = request.triggerType() == null ? existing.triggerType() : request.triggerType();
        String rawTriggerCfg;
        if (request.triggerConfig() != null) {
            rawTriggerCfg = request.triggerConfig();
        } else if (triggerType != existing.triggerType()
                && (triggerType == TriggerType.MANUAL || triggerType == TriggerType.ONE_SHOT)) {
            rawTriggerCfg = null;
        } else {
            rawTriggerCfg = existing.triggerConfig();
        }
        String triggerConfig = normalizeAndValidateTriggerConfig(triggerType, rawTriggerCfg);

        boolean enabled = request.enabled() == null ? existing.enabled() : request.enabled();
        long nowMs = clock.millis();
        Long nextFireAt = resolveUpdatedNextFireAt(
                existing, triggerType, triggerConfig, targetCalendarKey, enabled, nowMs);

        String defaultParams = request.defaultParams() == null
                ? existing.defaultParams()
                : validateOptionalJson(request.defaultParams(), "defaultParams");
        String paramsSchema = request.paramsSchema() == null
                ? existing.paramsSchema()
                : validateOptionalJson(request.paramsSchema(), "paramsSchema");

        long expectedVersion = request.expectedVersion();
        JobDefinition updated = new JobDefinition(
                existing.id(),
                existing.tenantId(),
                existing.definitionKey(),
                targetGroup,
                targetHandler,
                targetDisplayName,
                targetDescription,
                triggerType,
                triggerConfig,
                defaultParams,
                paramsSchema,
                request.overlappingPolicy() == null ? existing.overlappingPolicy() : request.overlappingPolicy(),
                request.misfirePolicy() == null ? existing.misfirePolicy() : request.misfirePolicy(),
                JobInputValidator.nonNegativeOrDefault(
                        request.misfireThresholdMs(), existing.misfireThresholdMs(), "misfireThresholdMs"),
                JobInputValidator.nonNegativeIntOrDefault(
                        request.maxConcurrency(), existing.maxConcurrency(), "maxConcurrency"),
                JobInputValidator.nonNegativeIntOrDefault(
                        request.maxQueueSize(), existing.maxQueueSize(), "maxQueueSize"),
                existing.runningCount(),
                JobInputValidator.nonNegativeIntOrDefault(
                        request.maxRetries(), existing.maxRetries(), "maxRetries"),
                JobInputValidator.nonNegativeOrDefault(
                        request.retryBackoffMs(), existing.retryBackoffMs(), "retryBackoffMs"),
                JobInputValidator.nonNegativeIntOrDefault(
                        request.failoverMaxRetries(), existing.failoverMaxRetries(), "failoverMaxRetries"),
                JobInputValidator.nonNegativeOrDefault(
                        request.timeoutMs(), existing.timeoutMs(), "timeoutMs"),
                enabled,
                nextFireAt,
                existing.lastFireAt(),
                existing.consecutiveFailures(),
                request.alertFailureThreshold() == null
                        ? existing.alertFailureThreshold()
                        : Math.max(1, request.alertFailureThreshold()),
                JobInputValidator.nonNegativeOrDefault(
                        request.alertCooldownMs(), existing.alertCooldownMs(), "alertCooldownMs"),
                existing.lastAlertAt(),
                existing.suppressedAlertCount(),
                targetCalendarKey,
                existing.source(),
                request.updatedBy() == null ? existing.updatedBy() : request.updatedBy(),
                expectedVersion + 1L,
                existing.createdAt(),
                nowMs,
                request.executionMode() == null ? existing.executionMode() : request.executionMode(),
                JobInputValidator.nonNegativeIntOrDefault(
                        request.shardMaxConcurrency(), existing.shardMaxConcurrency(), "shardMaxConcurrency"),
                request.shardFailFast() == null ? existing.shardFailFast() : request.shardFailFast(),
                request.shardReduceOnPartialFailure() == null
                        ? existing.shardReduceOnPartialFailure()
                        : request.shardReduceOnPartialFailure()
        );
        DefinitionRevisionDraft draft = DefinitionRevisionDraft.of(
                idGenerator.generate(),
                DefinitionRevisionAction.UPDATE,
                null,
                request.reason(),
                request.updatedBy(),
                existing,
                updated,
                nowMs,
                jsonCodec
        );
        if (!definitionStore.updateWithRevision(updated, expectedVersion, draft)) {
            throw new JobConflictException(
                    JobConflictException.CODE_VERSION_CONFLICT,
                    "更新 JobDefinition 发生乐观锁版本冲突，请刷新后重试: " + request.definitionKey()
            );
        }
        appendRevisionFallbackIfNeeded(updated, draft);
        return definitionStore.findByKey(existing.tenantId(), existing.definitionKey()).orElse(updated);
    }

    /**
     * 幂等新建或覆盖更新受管 {@link JobDefinition}，对并发插入/版本竞争执行有限次自动重试以达成幂等收敛。
     */
    public JobDefinition saveOrUpdateDefinition(CreateJobDefinitionRequest request) {
        Objects.requireNonNull(request, "request 不能为空");
        ValidatedCreateSpec spec = validateCreateRequest(request);

        for (int attempt = 0; attempt < MAX_UPSERT_ATTEMPTS; attempt++) {
            long nowMs = clock.millis();
            Optional<JobDefinition> existingOpt = definitionStore.findByKey(spec.tenantId(), spec.definitionKey());
            if (existingOpt.isEmpty()) {
                JobDefinition candidate = buildNewDefinition(spec, nowMs);
                DefinitionRevisionDraft createDraft = DefinitionRevisionDraft.of(
                        idGenerator.generate(),
                        DefinitionRevisionAction.CREATE,
                        null,
                        spec.reason(),
                        candidate.updatedBy(),
                        null,
                        candidate,
                        nowMs,
                        jsonCodec
                );
                if (definitionStore.insertIfAbsentWithRevision(candidate, createDraft)) {
                    appendRevisionFallbackIfNeeded(candidate, createDraft);
                    return candidate;
                }
                continue;
            }
            JobDefinition existing = existingOpt.get();
            Long nextFireAt = resolveUpdatedNextFireAt(
                    existing, spec.triggerType(), spec.triggerConfig(), spec.calendarKey(), spec.enabled(), nowMs);
            String effectiveSchema = spec.paramsSchema() != null ? spec.paramsSchema() : existing.paramsSchema();
            long expectedVersion = existing.version();
            JobDefinition updated = new JobDefinition(
                    existing.id(),
                    existing.tenantId(),
                    existing.definitionKey(),
                    spec.workerGroup(),
                    spec.handlerName(),
                    spec.displayName(),
                    spec.description(),
                    spec.triggerType(),
                    spec.triggerConfig(),
                    spec.defaultParams(),
                    effectiveSchema,
                    spec.overlappingPolicy(),
                    spec.misfirePolicy(),
                    spec.misfireThresholdMs(),
                    spec.maxConcurrency(),
                    spec.maxQueueSize(),
                    existing.runningCount(),
                    spec.maxRetries(),
                    spec.retryBackoffMs(),
                    spec.failoverMaxRetries(),
                    spec.timeoutMs(),
                    spec.enabled(),
                    nextFireAt,
                    existing.lastFireAt(),
                    existing.consecutiveFailures(),
                    spec.alertFailureThreshold(),
                    spec.alertCooldownMs(),
                    existing.lastAlertAt(),
                    existing.suppressedAlertCount(),
                    spec.calendarKey(),
                    existing.source(),
                    spec.updatedBy() != null ? spec.updatedBy() : existing.updatedBy(),
                    expectedVersion + 1L,
                    existing.createdAt(),
                    nowMs,
                    spec.executionMode(),
                    spec.shardMaxConcurrency(),
                    spec.shardFailFast(),
                    spec.shardReduceOnPartialFailure()
            );
            DefinitionRevisionDraft updateDraft = DefinitionRevisionDraft.of(
                    idGenerator.generate(),
                    DefinitionRevisionAction.UPDATE,
                    null,
                    spec.reason(),
                    spec.updatedBy(),
                    existing,
                    updated,
                    nowMs,
                    jsonCodec
            );
            if (definitionStore.updateWithRevision(updated, expectedVersion, updateDraft)) {
                appendRevisionFallbackIfNeeded(updated, updateDraft);
                return definitionStore.findByKey(existing.tenantId(), existing.definitionKey()).orElse(updated);
            }
        }
        throw new JobConflictException(
                JobConflictException.CODE_VERSION_CONFLICT,
                "saveOrUpdateDefinition 连续发生并发版本冲突，请重试: " + spec.definitionKey()
        );
    }

    // ===== 2. 启停切换、变更历史与追加式回滚、无活跃删除与 Cron 预演 =====

    /**
     * 切换定义启停状态并按需重算 {@code nextFireAt}。
     */
    public JobDefinition setDefinitionEnabled(String tenantId,
                                              String definitionKey,
                                              boolean enabled,
                                              String updatedBy) {
        return setDefinitionEnabled(tenantId, definitionKey, enabled, updatedBy, null);
    }

    /**
     * 切换定义启停状态、按需重算 {@code nextFireAt} 并同事务追加 {@code ENABLE}/{@code DISABLE} 修订。
     */
    public JobDefinition setDefinitionEnabled(String tenantId,
                                              String definitionKey,
                                              boolean enabled,
                                              String updatedBy,
                                              String reason) {
        String effectiveTenant = JobInputValidator.defaultOrWithinLength(
                tenantId, TenantScope.DEFAULT_ID, "tenantId", JobInputValidator.MAX_TENANT_ID_LENGTH);
        String effectiveKey = JobInputValidator.requireNonBlankWithinLength(
                definitionKey, "definitionKey", JobInputValidator.MAX_DEFINITION_KEY_LENGTH);
        String effectiveActor = JobInputValidator.validateOptionalWithinLength(
                updatedBy, "updatedBy", JobInputValidator.MAX_ACTOR_LENGTH);
        String effectiveReason = JobInputValidator.validateOptionalWithinLength(
                reason, "reason", JobInputValidator.MAX_REVISION_REASON_LENGTH);

        for (int attempt = 0; attempt < MAX_UPSERT_ATTEMPTS; attempt++) {
            JobDefinition existing = definitionStore.findByKey(effectiveTenant, effectiveKey)
                    .orElseThrow(() -> new JobResourceNotFoundException("未找到 JobDefinition: " + effectiveKey));
            // 已处于目标启停状态时幂等短路返回：不递增 version、不追加空 Diff 修订，亦不破坏运行中 FIXED_DELAY 的 next_fire_at=null 语义
            if (existing.enabled() == enabled) {
                return existing;
            }
            long nowMs = clock.millis();
            Long nextFireAt = enabled
                    ? computeNextFireAtWithCalendar(
                            existing.tenantId(), existing.definitionKey(),
                            existing.triggerType(), existing.triggerConfig(), existing.calendarKey(), nowMs)
                    : null;
            JobDefinition after = withEnabledState(existing, enabled, nextFireAt, effectiveActor, nowMs);
            DefinitionRevisionDraft draft = DefinitionRevisionDraft.of(
                    idGenerator.generate(),
                    enabled ? DefinitionRevisionAction.ENABLE : DefinitionRevisionAction.DISABLE,
                    null,
                    effectiveReason,
                    effectiveActor,
                    existing,
                    after,
                    nowMs,
                    jsonCodec
            );
            if (definitionStore.setEnabledWithRevision(
                    effectiveTenant, effectiveKey, existing.version(), enabled, nextFireAt, effectiveActor, nowMs, draft)) {
                appendRevisionFallbackIfNeeded(after, draft);
                return definitionStore.findByKey(effectiveTenant, effectiveKey)
                        .orElseThrow(() -> new JobResourceNotFoundException("未找到 JobDefinition: " + effectiveKey));
            }
            if (definitionStore.findByKey(effectiveTenant, effectiveKey).isEmpty()) {
                throw new JobResourceNotFoundException("未找到 JobDefinition: " + effectiveKey);
            }
        }
        throw new JobConflictException(
                JobConflictException.CODE_VERSION_CONFLICT,
                "切换 JobDefinition 启停状态连续发生并发版本冲突，请重试: " + effectiveKey
        );
    }

    /**
     * 分页查询指定 {@link JobDefinition} 的变更修订历史（按 {@code revision_no DESC} 倒序）。
     */
    public PageResult<DefinitionRevision> queryRevisions(String tenantId,
                                                         String definitionKey,
                                                         DefinitionRevisionAction action,
                                                         int page,
                                                         int size) {
        JobDefinition definition = requireExistingDefinition(tenantId, definitionKey);
        return revisionStore.query(new DefinitionRevisionQuery(
                definition.tenantId(), definition.id(), definition.definitionKey(), action, page, size));
    }

    /**
     * 按版本号精确查询指定 {@link JobDefinition} 的单条修订记录。
     */
    public DefinitionRevision getRevision(String tenantId, String definitionKey, long revisionNo) {
        if (revisionNo < 1L) {
            throw new JobValidationException(
                    JobValidationException.CODE_INVALID_ARGUMENT,
                    "revisionNo 必须大于等于 1");
        }
        JobDefinition definition = requireExistingDefinition(tenantId, definitionKey);
        return revisionStore.findByRevisionNo(definition.id(), revisionNo)
                .orElseThrow(() -> new JobResourceNotFoundException(
                        "未找到 DefinitionRevision: definitionKey=" + definition.definitionKey()
                                + ", revisionNo=" + revisionNo));
    }

    /**
     * 列出指定 {@link JobDefinition} 的全部修订历史（按 {@code revision_no ASC} 升序）。
     */
    public List<DefinitionRevision> listRevisions(String tenantId, String definitionKey) {
        JobDefinition definition = requireExistingDefinition(tenantId, definitionKey);
        return revisionStore.findAllByDefinitionId(definition.id());
    }

    /**
     * 将 {@link JobDefinition} 追加式回滚至历史版本号 {@code targetRevisionNo}：
     * 基于乐观锁写回目标版本全部受管配置、叠加生效 {@code ExclusionCalendar} 重算 {@code next_fire_at}，
     * 并在同事务末尾追加一条新的 {@code ROLLBACK} 修订记录，绝不删改历史修订。
     */
    public RollbackDefinitionResult rollbackDefinition(RollbackJobDefinitionRequest request) {
        Objects.requireNonNull(request, "request 不能为空");
        JobDefinition existing = definitionStore.findByKey(request.tenantId(), request.definitionKey())
                .orElseThrow(() -> new JobResourceNotFoundException(
                        "未找到 JobDefinition: " + request.definitionKey()));
        DefinitionRevision targetRevision = revisionStore.findByRevisionNo(existing.id(), request.targetRevisionNo())
                .orElseThrow(() -> new JobResourceNotFoundException(
                        "未找到 DefinitionRevision: definitionKey=" + existing.definitionKey()
                                + ", revisionNo=" + request.targetRevisionNo()));

        DefinitionRevisionSnapshot snapshot;
        try {
            snapshot = targetRevision.parseSnapshot(jsonCodec);
        } catch (RuntimeException ex) {
            throw new JobValidationException(
                    JobValidationException.CODE_INVALID_JSON,
                    "历史修订快照 JSON 解析失败，无法回滚: revisionNo=" + request.targetRevisionNo(),
                    ex
            );
        }
        if (snapshot == null || snapshot.triggerType() == null) {
            throw new JobValidationException(
                    JobValidationException.CODE_INVALID_ARGUMENT,
                    "历史修订快照不完整，无法回滚: revisionNo=" + request.targetRevisionNo()
            );
        }

        // 1. 对历史快照执行与更新路径等价的列宽、触发配置与 JSON 归一化校验
        String workerGroup = JobInputValidator.requireNonBlankWithinLength(
                snapshot.workerGroup(), "workerGroup", JobInputValidator.MAX_WORKER_GROUP_LENGTH);
        String handlerName = JobInputValidator.requireNonBlankWithinLength(
                snapshot.handlerName(), "handlerName", JobInputValidator.MAX_HANDLER_NAME_LENGTH);
        String displayName = JobInputValidator.defaultOrWithinLength(
                snapshot.displayName(), existing.definitionKey(), "displayName", JobInputValidator.MAX_DISPLAY_NAME_LENGTH);
        String description = JobInputValidator.validateOptionalWithinLength(
                snapshot.description(), "description", JobInputValidator.MAX_DESCRIPTION_LENGTH);
        String calendarKey = JobInputValidator.validateOptionalWithinLength(
                snapshot.calendarKey(), "calendarKey", JobInputValidator.MAX_CALENDAR_KEY_LENGTH);
        String triggerConfig = normalizeAndValidateTriggerConfig(snapshot.triggerType(), snapshot.triggerConfig());
        String defaultParams = validateOptionalJson(snapshot.defaultParams(), "defaultParams");
        String paramsSchema = validateOptionalJson(snapshot.paramsSchema(), "paramsSchema");

        // 2. 基于目标版本配置与当前生效排除日历联动重算 next_fire_at
        long nowMs = clock.millis();
        Long nextFireAt = resolveRollbackNextFireAt(
                existing, snapshot.triggerType(), triggerConfig, calendarKey, snapshot.enabled(), nowMs);

        long expectedVersion = request.expectedVersion() != null ? request.expectedVersion() : existing.version();
        String effectiveUpdatedBy = request.updatedBy() != null ? request.updatedBy() : existing.updatedBy();
        JobDefinition rolledBack = new JobDefinition(
                existing.id(),
                existing.tenantId(),
                existing.definitionKey(),
                workerGroup,
                handlerName,
                displayName,
                description,
                snapshot.triggerType(),
                triggerConfig,
                defaultParams,
                paramsSchema,
                snapshot.overlappingPolicy() != null
                        ? snapshot.overlappingPolicy()
                        : JobDefinitionDefaults.DEFAULT_OVERLAPPING_POLICY,
                snapshot.misfirePolicy() != null
                        ? snapshot.misfirePolicy()
                        : JobDefinitionDefaults.DEFAULT_MISFIRE_POLICY,
                Math.max(0L, snapshot.misfireThresholdMs()),
                Math.max(0, snapshot.maxConcurrency()),
                Math.max(0, snapshot.maxQueueSize()),
                existing.runningCount(),
                Math.max(0, snapshot.maxRetries()),
                Math.max(0L, snapshot.retryBackoffMs()),
                Math.max(0, snapshot.failoverMaxRetries()),
                Math.max(0L, snapshot.timeoutMs()),
                snapshot.enabled(),
                nextFireAt,
                existing.lastFireAt(),
                existing.consecutiveFailures(),
                Math.max(1, snapshot.alertFailureThreshold()),
                Math.max(0L, snapshot.alertCooldownMs()),
                existing.lastAlertAt(),
                existing.suppressedAlertCount(),
                calendarKey,
                existing.source(),
                effectiveUpdatedBy,
                expectedVersion + 1L,
                existing.createdAt(),
                nowMs,
                snapshot.executionMode(),
                Math.max(0, snapshot.shardMaxConcurrency()),
                snapshot.shardFailFast(),
                snapshot.shardReduceOnPartialFailure()
        );

        DefinitionRevisionDraft rollbackDraft = DefinitionRevisionDraft.of(
                idGenerator.generate(),
                DefinitionRevisionAction.ROLLBACK,
                targetRevision.revisionNo(),
                request.reason(),
                request.updatedBy(),
                existing,
                rolledBack,
                nowMs,
                jsonCodec
        );

        // 3. 乐观锁原子写回配置并同事务追加 ROLLBACK 修订；版本冲突明确失败拒绝覆盖
        DefinitionRevision appendedRevision;
        if (definitionStore.supportsAtomicRevision()) {
            appendedRevision = definitionStore.updateAndAppendRevision(rolledBack, expectedVersion, rollbackDraft)
                    .orElseThrow(() -> new JobConflictException(
                            JobConflictException.CODE_VERSION_CONFLICT,
                            "回滚 JobDefinition 发生乐观锁版本冲突，请刷新后重试: " + existing.definitionKey()
                    ));
        } else {
            if (!definitionStore.updateWithRevision(rolledBack, expectedVersion, rollbackDraft)) {
                throw new JobConflictException(
                        JobConflictException.CODE_VERSION_CONFLICT,
                        "回滚 JobDefinition 发生乐观锁版本冲突，请刷新后重试: " + existing.definitionKey()
                );
            }
            appendedRevision = !revisionStore.isNoop()
                    ? revisionStore.appendNext(rolledBack, rollbackDraft)
                    : rollbackDraft.materialize(
                            rolledBack.tenantId(), rolledBack.id(), rolledBack.definitionKey(),
                            targetRevision.revisionNo() + 1L);
        }
        JobDefinition persisted = definitionStore.findByKey(existing.tenantId(), existing.definitionKey())
                .orElse(rolledBack);
        return new RollbackDefinitionResult(persisted, appendedRevision);
    }

    /**
     * 原子删除未被任意 {@code WorkflowDefinition} 引用且无活跃执行实例的 {@link JobDefinition}；
     * 不存在抛 {@link JobResourceNotFoundException}，被工作流引用抛 {@code DEFINITION_IN_USE_BY_WORKFLOW}，
     * 存在活跃执行抛 {@code ACTIVE_EXECUTIONS_EXIST}。
     */
    public void deleteDefinition(String tenantId, String definitionKey) {
        String effectiveTenant = JobInputValidator.defaultOrWithinLength(
                tenantId, TenantScope.DEFAULT_ID, "tenantId", JobInputValidator.MAX_TENANT_ID_LENGTH);
        String effectiveKey = JobInputValidator.requireNonBlankWithinLength(
                definitionKey, "definitionKey", JobInputValidator.MAX_DEFINITION_KEY_LENGTH);

        // 非 JDBC 自定义内存 Store 的补充防线：先检查 workflowStore 是否有引用
        if (!workflowStore.findByReferencedDefinitionKey(effectiveTenant, effectiveKey).isEmpty()) {
            throw new JobConflictException(
                    JobConflictException.CODE_DEFINITION_IN_USE_BY_WORKFLOW,
                    "目标 JobDefinition 仍被同租户下的 WorkflowDefinition 引用，请先解除工作流节点绑定后再删除: " + effectiveKey
            );
        }
        JobDefinitionStore.DeleteResult outcome = definitionStore.deleteByKeyGuarded(effectiveTenant, effectiveKey);
        switch (outcome) {
            case DELETED -> {
                // 已原子删除
            }
            case NOT_FOUND -> throw new JobResourceNotFoundException("未找到 JobDefinition: " + effectiveKey);
            case REFERENCED_BY_WORKFLOW -> throw new JobConflictException(
                    JobConflictException.CODE_DEFINITION_IN_USE_BY_WORKFLOW,
                    "目标 JobDefinition 仍被同租户下的 WorkflowDefinition 引用，请先解除工作流节点绑定后再删除: " + effectiveKey
            );
            case ACTIVE_EXECUTIONS_EXIST -> throw new JobConflictException(
                    JobConflictException.CODE_ACTIVE_EXECUTIONS_EXIST,
                    "存在活跃执行实例，请先取消后再删除: " + effectiveKey
            );
        }
    }

    /**
     * 按字符串 IANA 时区 ID 预演 6 位 Cron 表达式未来触发时刻。
     */
    public CronPreviewResult previewCron(String expression, String zoneIdStr, int count, Long fromMs) {
        return previewCron(TenantScope.DEFAULT_ID, expression, zoneIdStr, count, fromMs, null);
    }

    /**
     * 按字符串 IANA 时区 ID 与可选排除日历预演 6 位 Cron 表达式未来触发时刻（租户日历优先于 {@code global}）。
     */
    public CronPreviewResult previewCron(String tenantId,
                                         String expression,
                                         String zoneIdStr,
                                         int count,
                                         Long fromMs,
                                         String calendarKey) {
        ZoneId zoneId;
        String trimmedZone = JobInputValidator.trimToNull(zoneIdStr);
        try {
            zoneId = trimmedZone == null ? ZoneId.of("UTC") : ZoneId.of(trimmedZone);
        } catch (DateTimeException ex) {
            throw new JobValidationException(
                    JobValidationException.CODE_INVALID_TIMEZONE,
                    "非法时区 ID: " + trimmedZone,
                    ex
            );
        }
        return previewCron(tenantId, expression, zoneId, count, fromMs, calendarKey);
    }

    /**
     * 按 {@link ZoneId} 预演 6 位 Cron 表达式未来触发时刻。
     */
    public CronPreviewResult previewCron(String expression, ZoneId zoneId, int count, Long fromMs) {
        return previewCron(TenantScope.DEFAULT_ID, expression, zoneId, count, fromMs, null);
    }

    /**
     * 按 {@link ZoneId} 与可选排除日历预演 6 位 Cron 表达式未来触发时刻。
     */
    public CronPreviewResult previewCron(String tenantId,
                                         String expression,
                                         ZoneId zoneId,
                                         int count,
                                         Long fromMs,
                                         String calendarKey) {
        String trimmedExpr = JobInputValidator.trimToNull(expression);
        if (trimmedExpr == null) {
            throw new JobValidationException(JobValidationException.CODE_INVALID_CRON, "cron expression 不能为空");
        }
        CronExpression cron;
        try {
            cron = CronExpression.parse(trimmedExpr);
        } catch (IllegalArgumentException ex) {
            throw new JobValidationException(JobValidationException.CODE_INVALID_CRON, ex.getMessage(), ex);
        }
        if (count < 1 || count > MAX_CRON_PREVIEW_COUNT) {
            throw new JobValidationException(
                    JobValidationException.CODE_INVALID_ARGUMENT,
                    "count 必须在 1.." + MAX_CRON_PREVIEW_COUNT + " 之间"
            );
        }
        String normalizedCalendarKey = JobInputValidator.validateOptionalWithinLength(
                calendarKey, "calendarKey", JobInputValidator.MAX_CALENDAR_KEY_LENGTH);
        ExclusionCalendarEvaluator evaluator = null;
        if (normalizedCalendarKey != null) {
            String effectiveTenant = JobInputValidator.defaultOrWithinLength(
                    tenantId, TenantScope.DEFAULT_ID, "tenantId", JobInputValidator.MAX_TENANT_ID_LENGTH);
            ExclusionCalendar calendar = calendarStore.resolveForTenant(effectiveTenant, normalizedCalendarKey)
                    .orElseThrow(() -> new JobResourceNotFoundException(
                            "未找到 ExclusionCalendar: " + normalizedCalendarKey));
            evaluator = ExclusionCalendarEvaluator.fromCalendar(calendar, jsonCodec);
        }
        ZoneId effectiveZone = zoneId == null ? ZoneId.of("UTC") : zoneId;
        long effectiveFromMs = fromMs == null ? clock.millis() : fromMs;
        TriggerScheduleCalculator.CronPreviewBatch batch = scheduleCalculator.previewCron(
                cron, effectiveZone, effectiveFromMs, count, evaluator);
        List<CronPreviewResult.FireTime> items = batch.times().stream()
                .map(zdt -> new CronPreviewResult.FireTime(
                        zdt.toOffsetDateTime().toString(),
                        zdt.toInstant().toEpochMilli()))
                .toList();
        return new CronPreviewResult(cron.expression(), effectiveZone.getId(), items, normalizedCalendarKey, batch.truncated());
    }

    // ===== 3. 触发配置与 JSON 校验归一化 =====

    /**
     * 校验并归一化 {@code triggerConfig} JSON 载荷（覆盖 {@code CRON}/{@code FIXED_RATE}/{@code FIXED_DELAY}/{@code MANUAL}/{@code ONE_SHOT}）。
     */
    public String normalizeAndValidateTriggerConfig(TriggerType triggerType, String rawConfig) {
        Objects.requireNonNull(triggerType, "triggerType 不能为空");
        String candidate = JobInputValidator.trimToNull(rawConfig);
        if (candidate != null) {
            JobInputValidator.requireWithinLength(
                    candidate, "triggerConfig", JobInputValidator.MAX_JSON_PAYLOAD_LENGTH);
        }
        if (triggerType == TriggerType.MANUAL || triggerType == TriggerType.ONE_SHOT) {
            return candidate == null
                    ? jsonCodec.toJson(TriggerConfig.manual())
                    : validateOptionalJson(candidate, "triggerConfig");
        }
        if (candidate == null) {
            throw new JobValidationException(
                    JobValidationException.CODE_INVALID_TRIGGER_CONFIG,
                    triggerType + " 必须提供 triggerConfig"
            );
        }
        TriggerConfig cfg;
        try {
            cfg = jsonCodec.fromJson(candidate, TriggerConfig.class);
        } catch (RuntimeException ex) {
            throw new JobValidationException(
                    JobValidationException.CODE_INVALID_TRIGGER_CONFIG,
                    "triggerConfig JSON 解析失败: " + ex.getMessage(),
                    ex
            );
        }
        if (cfg == null) {
            throw new JobValidationException(
                    JobValidationException.CODE_INVALID_TRIGGER_CONFIG,
                    "triggerConfig 不能为空"
            );
        }
        if (triggerType == TriggerType.CRON) {
            ZoneId zoneId;
            try {
                zoneId = cfg.effectiveZoneId();
            } catch (IllegalArgumentException ex) {
                throw new JobValidationException(
                        JobValidationException.CODE_INVALID_TIMEZONE, ex.getMessage(), ex);
            }
            try {
                CronExpression.parse(cfg.cron());
            } catch (IllegalArgumentException ex) {
                throw new JobValidationException(
                        JobValidationException.CODE_INVALID_CRON, ex.getMessage(), ex);
            }
            return jsonCodec.toJson(TriggerConfig.cron(cfg.cron().trim(), zoneId));
        }
        try {
            if (triggerType == TriggerType.FIXED_RATE) {
                return jsonCodec.toJson(TriggerConfig.fixedRate(cfg.effectiveIntervalMs()));
            }
            return jsonCodec.toJson(TriggerConfig.fixedDelay(cfg.effectiveDelayMs()));
        } catch (IllegalArgumentException ex) {
            throw new JobValidationException(
                    JobValidationException.CODE_INVALID_TRIGGER_CONFIG, ex.getMessage(), ex);
        }
    }

    /**
     * 校验可选 JSON 文本合法性与长度上限（空白返回 {@code null}）。
     */
    public String validateOptionalJson(String raw, String fieldName) {
        return JobInputValidator.validateJsonPayload(
                jsonCodec, raw, fieldName, JobValidationException.CODE_INVALID_JSON, true);
    }

    // ===== 4. 内部辅助逻辑 =====

    private ValidatedCreateSpec validateCreateRequest(CreateJobDefinitionRequest req) {
        TriggerType triggerType = req.triggerType() == null ? TriggerType.MANUAL : req.triggerType();
        String triggerConfig = normalizeAndValidateTriggerConfig(triggerType, req.triggerConfig());
        String defaultParams = validateOptionalJson(req.defaultParams(), "defaultParams");
        String paramsSchema = validateOptionalJson(req.paramsSchema(), "paramsSchema");
        String displayName = req.displayName() == null ? req.definitionKey() : req.displayName();
        boolean enabled = req.enabled() == null || req.enabled();

        return new ValidatedCreateSpec(
                req.tenantId(),
                req.definitionKey(),
                req.workerGroup(),
                req.handlerName(),
                displayName,
                req.description(),
                triggerType,
                triggerConfig,
                defaultParams,
                paramsSchema,
                req.overlappingPolicy() == null
                        ? JobDefinitionDefaults.DEFAULT_OVERLAPPING_POLICY
                        : req.overlappingPolicy(),
                req.misfirePolicy() == null
                        ? JobDefinitionDefaults.DEFAULT_MISFIRE_POLICY
                        : req.misfirePolicy(),
                JobInputValidator.nonNegativeOrDefault(
                        req.misfireThresholdMs(),
                        JobDefinitionDefaults.DEFAULT_MISFIRE_THRESHOLD_MS,
                        "misfireThresholdMs"),
                JobInputValidator.nonNegativeIntOrDefault(
                        req.maxConcurrency(),
                        JobDefinitionDefaults.DEFAULT_MAX_CONCURRENCY,
                        "maxConcurrency"),
                JobInputValidator.nonNegativeIntOrDefault(
                        req.maxQueueSize(),
                        JobDefinitionDefaults.DEFAULT_MAX_QUEUE_SIZE,
                        "maxQueueSize"),
                JobInputValidator.nonNegativeIntOrDefault(
                        req.maxRetries(),
                        JobDefinitionDefaults.DEFAULT_MAX_RETRIES,
                        "maxRetries"),
                JobInputValidator.nonNegativeOrDefault(
                        req.retryBackoffMs(),
                        JobDefinitionDefaults.DEFAULT_RETRY_BACKOFF_MS,
                        "retryBackoffMs"),
                JobInputValidator.nonNegativeIntOrDefault(
                        req.failoverMaxRetries(),
                        JobDefinitionDefaults.DEFAULT_FAILOVER_MAX_RETRIES,
                        "failoverMaxRetries"),
                JobInputValidator.nonNegativeOrDefault(
                        req.timeoutMs(),
                        JobDefinitionDefaults.DEFAULT_TIMEOUT_MS,
                        "timeoutMs"),
                enabled,
                Math.max(1, req.alertFailureThreshold() == null
                        ? JobDefinitionDefaults.DEFAULT_ALERT_FAILURE_THRESHOLD
                        : req.alertFailureThreshold()),
                JobInputValidator.nonNegativeOrDefault(
                        req.alertCooldownMs(),
                        JobDefinitionDefaults.DEFAULT_ALERT_COOLDOWN_MS,
                        "alertCooldownMs"),
                req.calendarKey(),
                req.source(),
                req.updatedBy(),
                req.executionMode() == null ? ExecutionMode.CLUSTER : req.executionMode(),
                req.reason(),
                JobInputValidator.nonNegativeIntOrDefault(
                        req.shardMaxConcurrency(),
                        JobDefinitionDefaults.DEFAULT_SHARD_MAX_CONCURRENCY,
                        "shardMaxConcurrency"),
                req.shardFailFast() == null
                        ? JobDefinitionDefaults.DEFAULT_SHARD_FAIL_FAST
                        : req.shardFailFast(),
                req.shardReduceOnPartialFailure() == null
                        ? JobDefinitionDefaults.DEFAULT_SHARD_REDUCE_ON_PARTIAL_FAILURE
                        : req.shardReduceOnPartialFailure()
        );
    }

    private JobDefinition buildNewDefinition(ValidatedCreateSpec spec, long nowMs) {
        Long nextFireAt = spec.enabled()
                ? computeNextFireAtWithCalendar(
                        spec.tenantId(), spec.definitionKey(),
                        spec.triggerType(), spec.triggerConfig(), spec.calendarKey(), nowMs)
                : null;
        return new JobDefinition(
                idGenerator.generate(),
                spec.tenantId(),
                spec.definitionKey(),
                spec.workerGroup(),
                spec.handlerName(),
                spec.displayName(),
                spec.description(),
                spec.triggerType(),
                spec.triggerConfig(),
                spec.defaultParams(),
                spec.paramsSchema(),
                spec.overlappingPolicy(),
                spec.misfirePolicy(),
                spec.misfireThresholdMs(),
                spec.maxConcurrency(),
                spec.maxQueueSize(),
                0,
                spec.maxRetries(),
                spec.retryBackoffMs(),
                spec.failoverMaxRetries(),
                spec.timeoutMs(),
                spec.enabled(),
                nextFireAt,
                null,
                0,
                spec.alertFailureThreshold(),
                spec.alertCooldownMs(),
                null,
                0,
                spec.calendarKey(),
                spec.source(),
                spec.updatedBy(),
                0L,
                nowMs,
                nowMs,
                spec.executionMode(),
                spec.shardMaxConcurrency(),
                spec.shardFailFast(),
                spec.shardReduceOnPartialFailure()
        );
    }

    private Long resolveUpdatedNextFireAt(JobDefinition existing,
                                          TriggerType triggerType,
                                          String triggerConfig,
                                          String calendarKey,
                                          boolean enabled,
                                          long nowMs) {
        if (!enabled) {
            return null;
        }
        // 仅当触发类型/配置/绑定排除日历变更或由停用切至启用时重算 nextFireAt，避免无关字段修改破坏运行期 FIXED_DELAY 的 null 语义
        boolean scheduleChanged = !existing.enabled()
                || triggerType != existing.triggerType()
                || !Objects.equals(triggerConfig, existing.triggerConfig())
                || !Objects.equals(calendarKey, existing.calendarKey());
        return scheduleChanged
                ? computeNextFireAtWithCalendar(
                        existing.tenantId(), existing.definitionKey(), triggerType, triggerConfig, calendarKey, nowMs)
                : existing.nextFireAt();
    }

    private Long resolveRollbackNextFireAt(JobDefinition existing,
                                           TriggerType triggerType,
                                           String triggerConfig,
                                           String calendarKey,
                                           boolean enabled,
                                           long nowMs) {
        if (!enabled) {
            return null;
        }
        // 存在活跃 SCHEDULED 执行的 FIXED_DELAY 且触发计划未变时保持 next_fire_at=null，交由终态回调统一回填防双跑
        if (triggerType == TriggerType.FIXED_DELAY
                && existing.enabled()
                && existing.triggerType() == TriggerType.FIXED_DELAY
                && existing.nextFireAt() == null
                && Objects.equals(triggerConfig, existing.triggerConfig())
                && Objects.equals(calendarKey, existing.calendarKey())
                && definitionStore.countActiveScheduledExecutions(existing.id()) > 0L) {
            return null;
        }
        return computeNextFireAtWithCalendar(
                existing.tenantId(), existing.definitionKey(), triggerType, triggerConfig, calendarKey, nowMs);
    }

    private JobDefinition requireExistingDefinition(String tenantId, String definitionKey) {
        String effectiveTenant = JobInputValidator.defaultOrWithinLength(
                tenantId, TenantScope.DEFAULT_ID, "tenantId", JobInputValidator.MAX_TENANT_ID_LENGTH);
        String effectiveKey = JobInputValidator.requireNonBlankWithinLength(
                definitionKey, "definitionKey", JobInputValidator.MAX_DEFINITION_KEY_LENGTH);
        return definitionStore.findByKey(effectiveTenant, effectiveKey)
                .orElseThrow(() -> new JobResourceNotFoundException("未找到 JobDefinition: " + effectiveKey));
    }

    private void appendRevisionFallbackIfNeeded(JobDefinition definition, DefinitionRevisionDraft draft) {
        if (!definitionStore.supportsAtomicRevision() && !revisionStore.isNoop()) {
            revisionStore.appendNext(definition, draft);
        }
    }

    private static JobDefinition withEnabledState(JobDefinition existing,
                                                  boolean enabled,
                                                  Long nextFireAt,
                                                  String updatedBy,
                                                  long nowMs) {
        return new JobDefinition(
                existing.id(),
                existing.tenantId(),
                existing.definitionKey(),
                existing.workerGroup(),
                existing.handlerName(),
                existing.displayName(),
                existing.description(),
                existing.triggerType(),
                existing.triggerConfig(),
                existing.defaultParams(),
                existing.paramsSchema(),
                existing.overlappingPolicy(),
                existing.misfirePolicy(),
                existing.misfireThresholdMs(),
                existing.maxConcurrency(),
                existing.maxQueueSize(),
                existing.runningCount(),
                existing.maxRetries(),
                existing.retryBackoffMs(),
                existing.failoverMaxRetries(),
                existing.timeoutMs(),
                enabled,
                nextFireAt,
                existing.lastFireAt(),
                existing.consecutiveFailures(),
                existing.alertFailureThreshold(),
                existing.alertCooldownMs(),
                existing.lastAlertAt(),
                existing.suppressedAlertCount(),
                existing.calendarKey(),
                existing.source(),
                updatedBy,
                existing.version() + 1L,
                existing.createdAt(),
                nowMs,
                existing.executionMode(),
                existing.shardMaxConcurrency(),
                existing.shardFailFast(),
                existing.shardReduceOnPartialFailure()
        );
    }

    private Long computeNextFireAtWithCalendar(String tenantId,
                                               String definitionKey,
                                               TriggerType triggerType,
                                               String triggerConfig,
                                               String calendarKey,
                                               long nowMs) {
        ExclusionCalendarEvaluator evaluator = resolveOptionalEvaluator(tenantId, definitionKey, calendarKey);
        TriggerScheduleCalculator.ProbeResult probe = scheduleCalculator.probeInitialNextFireAt(
                triggerType, triggerConfig, nowMs, evaluator);
        if (probe.limitExceeded()) {
            log.warn("ateng-job 计算下次触发时刻命中排除日历 366 天 / 1000 次探查上限，已暂停自动推进: "
                    + "tenantId={}, definitionKey={}, calendarKey={}", tenantId, definitionKey, calendarKey);
        }
        return probe.nextFireAt();
    }

    private ExclusionCalendarEvaluator resolveOptionalEvaluator(String tenantId,
                                                                String definitionKey,
                                                                String calendarKey) {
        if (calendarKey == null || calendarKey.isBlank() || calendarStore.isNoop()) {
            return null;
        }
        Optional<ExclusionCalendar> resolved = calendarStore.resolveForTenant(tenantId, calendarKey);
        if (resolved.isEmpty()) {
            log.warn("ateng-job 定义绑定的排除日历尚不存在，将按未排除继续计算并在日历创建后自动重算: "
                    + "tenantId={}, definitionKey={}, calendarKey={}", tenantId, definitionKey, calendarKey);
            return null;
        }
        return ExclusionCalendarEvaluator.fromCalendar(resolved.get(), jsonCodec);
    }

    private record ValidatedCreateSpec(
            String tenantId,
            String definitionKey,
            String workerGroup,
            String handlerName,
            String displayName,
            String description,
            TriggerType triggerType,
            String triggerConfig,
            String defaultParams,
            String paramsSchema,
            io.github.atengk.job.core.model.OverlappingPolicy overlappingPolicy,
            io.github.atengk.job.core.model.MisfirePolicy misfirePolicy,
            long misfireThresholdMs,
            int maxConcurrency,
            int maxQueueSize,
            int maxRetries,
            long retryBackoffMs,
            int failoverMaxRetries,
            long timeoutMs,
            boolean enabled,
            int alertFailureThreshold,
            long alertCooldownMs,
            String calendarKey,
            io.github.atengk.job.core.model.DefinitionSource source,
            String updatedBy,
            ExecutionMode executionMode,
            String reason,
            int shardMaxConcurrency,
            boolean shardFailFast,
            boolean shardReduceOnPartialFailure
    ) {
    }
}
