package io.github.atengk.job.core.schedule;

import io.github.atengk.job.core.calendar.ExclusionCalendarEvaluator;
import io.github.atengk.job.core.cron.CronExpression;
import io.github.atengk.job.core.exception.JobConflictException;
import io.github.atengk.job.core.exception.JobResourceNotFoundException;
import io.github.atengk.job.core.exception.JobValidationException;
import io.github.atengk.job.core.id.UuidV7Generator;
import io.github.atengk.job.core.model.CreateWorkflowDefinitionRequest;
import io.github.atengk.job.core.model.ExclusionCalendar;
import io.github.atengk.job.core.model.JobInputValidator;
import io.github.atengk.job.core.model.MisfirePolicy;
import io.github.atengk.job.core.model.OverlappingPolicy;
import io.github.atengk.job.core.model.PageResult;
import io.github.atengk.job.core.model.RollbackWorkflowDefinitionRequest;
import io.github.atengk.job.core.model.RollbackWorkflowResult;
import io.github.atengk.job.core.model.TenantScope;
import io.github.atengk.job.core.model.TriggerConfig;
import io.github.atengk.job.core.model.TriggerType;
import io.github.atengk.job.core.model.UpdateWorkflowDefinitionRequest;
import io.github.atengk.job.core.model.WorkflowDag;
import io.github.atengk.job.core.model.WorkflowDefaults;
import io.github.atengk.job.core.model.WorkflowDefinition;
import io.github.atengk.job.core.model.WorkflowFailurePolicy;
import io.github.atengk.job.core.model.WorkflowRevision;
import io.github.atengk.job.core.model.WorkflowRevisionAction;
import io.github.atengk.job.core.model.WorkflowRevisionDraft;
import io.github.atengk.job.core.model.WorkflowRevisionQuery;
import io.github.atengk.job.core.model.WorkflowRevisionSnapshot;
import io.github.atengk.job.core.spi.JobJsonCodec;
import io.github.atengk.job.core.spi.WorkflowConditionEvaluator;
import io.github.atengk.job.core.store.ExclusionCalendarStore;
import io.github.atengk.job.core.store.JobDefinitionStore;
import io.github.atengk.job.core.store.WorkflowDefinitionStore;
import io.github.atengk.job.core.store.WorkflowRevisionStore;
import io.github.atengk.job.core.workflow.WorkflowDagValidator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Clock;
import java.time.ZoneId;
import java.util.Collection;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * {@link WorkflowDefinition} 内核级生命周期、强 DAG 校验、排除日历联动与 Append-Only
 * {@link WorkflowRevision} 审计回滚协调器。
 *
 * <p>供纯 Java {@code WorkflowClient}、远程服务端与后续 HTTP 控制面共用单一事实逻辑：</p>
 * <ul>
 *   <li>创建/更新/回滚前统一调用 {@link WorkflowDagValidator} 执行三类节点护栏、200 节点上限、
 *       Kahn 防环、条件引擎预检、条件分支边一致性与同租户 {@code JobDefinition} 存在性校验；</li>
 *   <li>仅允许 {@link TriggerType#CRON} 与 {@link TriggerType#MANUAL} 触发模式，绑定 {@code ExclusionCalendar}
 *       时按租户优先于 {@code global} 联动计算 {@code next_fire_at}；</li>
 *   <li>所有受管变更（{@code CREATE}/{@code UPDATE}/{@code ENABLE}/{@code DISABLE}/{@code ROLLBACK}）
 *       同事务原子追加 1-based 单调递增 {@link WorkflowRevision} 快照及字段/拓扑联合 Diff。</li>
 * </ul>
 *
 * @author Ateng
 * @since 2026-12-30
 */
public final class WorkflowDefinitionLifecycleCoordinator {

    private static final Logger log = LoggerFactory.getLogger(WorkflowDefinitionLifecycleCoordinator.class);
    private static final int MAX_UPSERT_ATTEMPTS = 3;

    private final Clock clock;
    private final UuidV7Generator idGenerator;
    private final WorkflowDefinitionStore workflowStore;
    private final WorkflowRevisionStore revisionStore;
    private final JobDefinitionStore definitionStore;
    private final ExclusionCalendarStore calendarStore;
    private final JobJsonCodec jsonCodec;
    private final TriggerScheduleCalculator scheduleCalculator;
    private final WorkflowDagValidator dagValidator;

    public WorkflowDefinitionLifecycleCoordinator(Clock clock,
                                                  UuidV7Generator idGenerator,
                                                  WorkflowDefinitionStore workflowStore,
                                                  WorkflowRevisionStore revisionStore,
                                                  JobDefinitionStore definitionStore,
                                                  ExclusionCalendarStore calendarStore,
                                                  JobJsonCodec jsonCodec,
                                                  TriggerScheduleCalculator scheduleCalculator) {
        this(clock, idGenerator, workflowStore, revisionStore, definitionStore, calendarStore,
                jsonCodec, scheduleCalculator, WorkflowDefaults.DEFAULT_MAX_NODES, List.of());
    }

    public WorkflowDefinitionLifecycleCoordinator(Clock clock,
                                                  UuidV7Generator idGenerator,
                                                  WorkflowDefinitionStore workflowStore,
                                                  WorkflowRevisionStore revisionStore,
                                                  JobDefinitionStore definitionStore,
                                                  ExclusionCalendarStore calendarStore,
                                                  JobJsonCodec jsonCodec,
                                                  TriggerScheduleCalculator scheduleCalculator,
                                                  int maxNodes,
                                                  Collection<WorkflowConditionEvaluator> evaluators) {
        this.clock = Objects.requireNonNull(clock, "clock 不能为空");
        this.idGenerator = Objects.requireNonNull(idGenerator, "idGenerator 不能为空");
        this.workflowStore = Objects.requireNonNull(workflowStore, "workflowStore 不能为空");
        this.revisionStore = revisionStore != null ? revisionStore : WorkflowRevisionStore.noop();
        this.definitionStore = Objects.requireNonNull(definitionStore, "definitionStore 不能为空");
        this.calendarStore = calendarStore != null ? calendarStore : ExclusionCalendarStore.noop();
        this.jsonCodec = Objects.requireNonNull(jsonCodec, "jsonCodec 不能为空");
        this.scheduleCalculator = Objects.requireNonNull(scheduleCalculator, "scheduleCalculator 不能为空");
        this.dagValidator = new WorkflowDagValidator(this.jsonCodec, maxNodes, evaluators);
    }

    public WorkflowDagValidator dagValidator() {
        return dagValidator;
    }

    // ===== 1. 创建、乐观锁更新与幂等保存 =====

    /**
     * 校验 DAG 拓扑与同租户 {@code JobDefinition} 引用后新建受管 {@link WorkflowDefinition}，
     * 并同事务原子追加 {@code CREATE} 修订。
     */
    public WorkflowDefinition createWorkflow(CreateWorkflowDefinitionRequest request) {
        Objects.requireNonNull(request, "request 不能为空");
        ValidatedCreateSpec spec = validateCreateRequest(request);
        long nowMs = clock.millis();
        WorkflowDefinition workflow = buildNewWorkflow(spec, nowMs);
        WorkflowRevisionDraft draft = WorkflowRevisionDraft.of(
                idGenerator.generate(),
                WorkflowRevisionAction.CREATE,
                null,
                spec.reason(),
                workflow.updatedBy(),
                null,
                workflow,
                nowMs,
                jsonCodec
        );
        if (!workflowStore.insertIfAbsentWithRevision(workflow, draft)) {
            throw new JobConflictException(
                    JobConflictException.CODE_WORKFLOW_ALREADY_EXISTS,
                    "同租户下已存在同名 WorkflowDefinition: " + spec.workflowKey()
            );
        }
        appendRevisionFallbackIfNeeded(workflow, draft);
        return workflowStore.findByKey(workflow.tenantId(), workflow.workflowKey()).orElse(workflow);
    }

    /**
     * 按乐观锁版本更新既有 {@link WorkflowDefinition}，并同事务追加含字段与拓扑 Diff 的 {@code UPDATE} 修订。
     */
    public WorkflowDefinition updateWorkflow(UpdateWorkflowDefinitionRequest request) {
        Objects.requireNonNull(request, "request 不能为空");
        WorkflowDefinition existing = workflowStore.findByKey(request.tenantId(), request.workflowKey())
                .orElseThrow(() -> new JobResourceNotFoundException(
                        "未找到 WorkflowDefinition: " + request.workflowKey()));

        String targetDisplayName = JobInputValidator.trimToNull(request.displayName()) == null
                ? existing.displayName()
                : request.displayName().trim();
        String targetDescription = request.description() == null
                ? existing.description()
                : JobInputValidator.trimToNull(request.description());
        String targetCalendarKey = request.calendarKey() == null
                ? existing.calendarKey()
                : JobInputValidator.trimToNull(request.calendarKey());

        String canonicalDagJson;
        if (request.dag() != null) {
            canonicalDagJson = dagValidator.validate(existing.tenantId(), request.dag(), definitionStore)
                    .canonicalDagJson();
        } else if (request.dagJson() != null) {
            canonicalDagJson = dagValidator.parseAndValidate(existing.tenantId(), request.dagJson(), definitionStore)
                    .canonicalDagJson();
        } else {
            // 即使本次未显式更换拓扑，亦确保既有 DAG 引用与规范保持一致
            canonicalDagJson = dagValidator.parseAndValidate(existing.tenantId(), existing.dagJson(), definitionStore)
                    .canonicalDagJson();
        }

        TriggerType triggerType = request.triggerType() == null ? existing.triggerType() : request.triggerType();
        String rawTriggerCfg;
        if (request.triggerConfig() != null) {
            rawTriggerCfg = request.triggerConfig();
        } else if (triggerType != existing.triggerType() && triggerType == TriggerType.MANUAL) {
            rawTriggerCfg = null;
        } else {
            rawTriggerCfg = existing.triggerConfig();
        }
        String triggerConfig = normalizeAndValidateTriggerConfig(triggerType, rawTriggerCfg);

        boolean enabled = request.enabled() == null ? existing.enabled() : request.enabled();
        long nowMs = clock.millis();
        Long nextFireAt = resolveUpdatedNextFireAt(
                existing, triggerType, triggerConfig, targetCalendarKey, enabled, nowMs);

        String defaultInput = request.defaultInput() == null
                ? existing.defaultInput()
                : validateOptionalJson(request.defaultInput(), "defaultInput");

        long expectedVersion = request.expectedVersion();
        WorkflowDefinition updated = new WorkflowDefinition(
                existing.id(),
                existing.tenantId(),
                existing.workflowKey(),
                targetDisplayName,
                targetDescription,
                canonicalDagJson,
                triggerType,
                triggerConfig,
                defaultInput,
                request.overlappingPolicy() == null ? existing.overlappingPolicy() : request.overlappingPolicy(),
                request.misfirePolicy() == null ? existing.misfirePolicy() : request.misfirePolicy(),
                JobInputValidator.nonNegativeOrDefault(
                        request.misfireThresholdMs(), existing.misfireThresholdMs(), "misfireThresholdMs"),
                request.failurePolicy() == null ? existing.failurePolicy() : request.failurePolicy(),
                JobInputValidator.nonNegativeIntOrDefault(
                        request.maxConcurrency(), existing.maxConcurrency(), "maxConcurrency"),
                JobInputValidator.nonNegativeIntOrDefault(
                        request.maxQueueSize(), existing.maxQueueSize(), "maxQueueSize"),
                existing.runningCount(),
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
                nowMs
        );
        WorkflowRevisionDraft draft = WorkflowRevisionDraft.of(
                idGenerator.generate(),
                WorkflowRevisionAction.UPDATE,
                null,
                request.reason(),
                request.updatedBy(),
                existing,
                updated,
                nowMs,
                jsonCodec
        );
        if (!workflowStore.updateWithRevision(updated, expectedVersion, draft)) {
            throw new JobConflictException(
                    JobConflictException.CODE_VERSION_CONFLICT,
                    "更新 WorkflowDefinition 发生乐观锁版本冲突，请刷新后重试: " + request.workflowKey()
            );
        }
        appendRevisionFallbackIfNeeded(updated, draft);
        return workflowStore.findByKey(existing.tenantId(), existing.workflowKey()).orElse(updated);
    }

    /**
     * 幂等新建或覆盖更新受管 {@link WorkflowDefinition}，对并发插入/版本竞争执行有限次自动重试收敛。
     */
    public WorkflowDefinition saveOrUpdateWorkflow(CreateWorkflowDefinitionRequest request) {
        Objects.requireNonNull(request, "request 不能为空");
        ValidatedCreateSpec spec = validateCreateRequest(request);

        for (int attempt = 0; attempt < MAX_UPSERT_ATTEMPTS; attempt++) {
            long nowMs = clock.millis();
            Optional<WorkflowDefinition> existingOpt = workflowStore.findByKey(spec.tenantId(), spec.workflowKey());
            if (existingOpt.isEmpty()) {
                WorkflowDefinition candidate = buildNewWorkflow(spec, nowMs);
                WorkflowRevisionDraft createDraft = WorkflowRevisionDraft.of(
                        idGenerator.generate(),
                        WorkflowRevisionAction.CREATE,
                        null,
                        spec.reason(),
                        candidate.updatedBy(),
                        null,
                        candidate,
                        nowMs,
                        jsonCodec
                );
                if (workflowStore.insertIfAbsentWithRevision(candidate, createDraft)) {
                    appendRevisionFallbackIfNeeded(candidate, createDraft);
                    return workflowStore.findByKey(candidate.tenantId(), candidate.workflowKey()).orElse(candidate);
                }
                continue;
            }
            WorkflowDefinition existing = existingOpt.get();
            long expectedVersion = existing.version();
            Long nextFireAt = resolveUpdatedNextFireAt(
                    existing, spec.triggerType(), spec.triggerConfig(), spec.calendarKey(), spec.enabled(), nowMs);
            WorkflowDefinition updated = new WorkflowDefinition(
                    existing.id(),
                    existing.tenantId(),
                    existing.workflowKey(),
                    spec.displayName(),
                    spec.description(),
                    spec.canonicalDagJson(),
                    spec.triggerType(),
                    spec.triggerConfig(),
                    spec.defaultInput(),
                    spec.overlappingPolicy(),
                    spec.misfirePolicy(),
                    spec.misfireThresholdMs(),
                    spec.failurePolicy(),
                    spec.maxConcurrency(),
                    spec.maxQueueSize(),
                    existing.runningCount(),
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
                    nowMs
            );
            WorkflowRevisionDraft updateDraft = WorkflowRevisionDraft.of(
                    idGenerator.generate(),
                    WorkflowRevisionAction.UPDATE,
                    null,
                    spec.reason(),
                    spec.updatedBy(),
                    existing,
                    updated,
                    nowMs,
                    jsonCodec
            );
            if (workflowStore.updateWithRevision(updated, expectedVersion, updateDraft)) {
                appendRevisionFallbackIfNeeded(updated, updateDraft);
                return workflowStore.findByKey(existing.tenantId(), existing.workflowKey()).orElse(updated);
            }
        }
        throw new JobConflictException(
                JobConflictException.CODE_VERSION_CONFLICT,
                "saveOrUpdateWorkflow 连续发生并发版本冲突，请重试: " + spec.workflowKey()
        );
    }

    // ===== 2. 启停切换、审计历史、追加式一键回滚与无活跃删除 =====

    /**
     * 切换工作流启停状态、联动重算 {@code next_fire_at} 并同事务追加 {@code ENABLE}/{@code DISABLE} 修订。
     */
    public WorkflowDefinition setWorkflowEnabled(String tenantId,
                                                 String workflowKey,
                                                 boolean enabled,
                                                 String updatedBy,
                                                 String reason) {
        String effectiveTenant = JobInputValidator.defaultOrWithinLength(
                tenantId, TenantScope.DEFAULT_ID, "tenantId", JobInputValidator.MAX_TENANT_ID_LENGTH);
        String effectiveKey = JobInputValidator.requireNonBlankWithinLength(
                workflowKey, "workflowKey", JobInputValidator.MAX_WORKFLOW_KEY_LENGTH);
        String effectiveActor = JobInputValidator.validateOptionalWithinLength(
                updatedBy, "updatedBy", JobInputValidator.MAX_ACTOR_LENGTH);
        String effectiveReason = JobInputValidator.validateOptionalWithinLength(
                reason, "reason", JobInputValidator.MAX_REVISION_REASON_LENGTH);

        for (int attempt = 0; attempt < MAX_UPSERT_ATTEMPTS; attempt++) {
            WorkflowDefinition existing = workflowStore.findByKey(effectiveTenant, effectiveKey)
                    .orElseThrow(() -> new JobResourceNotFoundException("未找到 WorkflowDefinition: " + effectiveKey));
            // 已处于目标启停状态时幂等短路返回：不递增 version、不追加空 Diff 修订
            if (existing.enabled() == enabled) {
                return existing;
            }
            long nowMs = clock.millis();
            Long nextFireAt = enabled
                    ? computeNextFireAtWithCalendar(
                            existing.tenantId(), existing.workflowKey(),
                            existing.triggerType(), existing.triggerConfig(), existing.calendarKey(), nowMs)
                    : null;
            WorkflowDefinition after = withEnabledState(existing, enabled, nextFireAt, effectiveActor, nowMs);
            WorkflowRevisionDraft draft = WorkflowRevisionDraft.of(
                    idGenerator.generate(),
                    enabled ? WorkflowRevisionAction.ENABLE : WorkflowRevisionAction.DISABLE,
                    null,
                    effectiveReason,
                    effectiveActor,
                    existing,
                    after,
                    nowMs,
                    jsonCodec
            );
            if (workflowStore.setEnabledWithRevision(
                    effectiveTenant, effectiveKey, existing.version(), enabled, nextFireAt,
                    after.updatedBy(), nowMs, draft)) {
                appendRevisionFallbackIfNeeded(after, draft);
                return workflowStore.findByKey(effectiveTenant, effectiveKey)
                        .orElseThrow(() -> new JobResourceNotFoundException("未找到 WorkflowDefinition: " + effectiveKey));
            }
            if (workflowStore.findByKey(effectiveTenant, effectiveKey).isEmpty()) {
                throw new JobResourceNotFoundException("未找到 WorkflowDefinition: " + effectiveKey);
            }
        }
        throw new JobConflictException(
                JobConflictException.CODE_VERSION_CONFLICT,
                "切换 WorkflowDefinition 启停状态连续发生并发版本冲突，请重试: " + effectiveKey
        );
    }

    /**
     * 分页倒序查询工作流变更历史（可选按动作过滤）。
     */
    public PageResult<WorkflowRevision> queryRevisions(String tenantId,
                                                       String workflowKey,
                                                       WorkflowRevisionAction action,
                                                       int page,
                                                       int size) {
        WorkflowDefinition workflow = requireExistingWorkflow(tenantId, workflowKey);
        return revisionStore.query(new WorkflowRevisionQuery(
                workflow.tenantId(), workflow.id(), workflow.workflowKey(), action, page, size));
    }

    /**
     * 按 1-based 版本号精确查询工作流单条修订记录。
     */
    public WorkflowRevision getRevision(String tenantId, String workflowKey, long revisionNo) {
        if (revisionNo < 1L) {
            throw new JobValidationException(
                    JobValidationException.CODE_INVALID_ARGUMENT,
                    "revisionNo 必须大于等于 1");
        }
        WorkflowDefinition workflow = requireExistingWorkflow(tenantId, workflowKey);
        return revisionStore.findByRevisionNo(workflow.id(), revisionNo)
                .orElseThrow(() -> new JobResourceNotFoundException(
                        "未找到 WorkflowRevision: workflowKey=" + workflow.workflowKey()
                                + ", revisionNo=" + revisionNo));
    }

    /**
     * 按 {@code revisionNo ASC} 升序查询工作流全量修订链。
     */
    public List<WorkflowRevision> listRevisions(String tenantId, String workflowKey) {
        WorkflowDefinition workflow = requireExistingWorkflow(tenantId, workflowKey);
        return revisionStore.findAllByWorkflowId(workflow.id());
    }

    /**
     * 将 {@link WorkflowDefinition} 追加式回滚至历史版本 {@code targetRevisionNo}：
     * 重新校验历史拓扑与同租户 {@code JobDefinition} 引用合法性、基于最新乐观锁写回并联动当前生效
     * {@code ExclusionCalendar} 重算 {@code next_fire_at}，同事务追加 1 条标注 {@code rollbackFromRevision}
     * 的 {@code ROLLBACK} 修订记录，绝不删改历史修订。
     */
    public RollbackWorkflowResult rollbackWorkflow(RollbackWorkflowDefinitionRequest request) {
        Objects.requireNonNull(request, "request 不能为空");
        WorkflowDefinition existing = workflowStore.findByKey(request.tenantId(), request.workflowKey())
                .orElseThrow(() -> new JobResourceNotFoundException(
                        "未找到 WorkflowDefinition: " + request.workflowKey()));
        WorkflowRevision targetRevision = revisionStore.findByRevisionNo(existing.id(), request.targetRevisionNo())
                .orElseThrow(() -> new JobResourceNotFoundException(
                        "未找到 WorkflowRevision: workflowKey=" + existing.workflowKey()
                                + ", revisionNo=" + request.targetRevisionNo()));

        WorkflowRevisionSnapshot snapshot;
        try {
            snapshot = targetRevision.parseSnapshot(jsonCodec);
        } catch (RuntimeException ex) {
            throw new JobValidationException(
                    JobValidationException.CODE_INVALID_JSON,
                    "历史修订快照 JSON 解析失败，无法回滚: revisionNo=" + request.targetRevisionNo(),
                    ex
            );
        }
        if (snapshot == null || snapshot.triggerType() == null || snapshot.dagJson() == null) {
            throw new JobValidationException(
                    JobValidationException.CODE_INVALID_ARGUMENT,
                    "历史修订快照不完整，无法回滚: revisionNo=" + request.targetRevisionNo()
            );
        }

        // 1. 回滚前重检全部列宽、触发配置、DAG 拓扑防环与当前同租户 JobDefinition 引用存在性
        String displayName = JobInputValidator.defaultOrWithinLength(
                snapshot.displayName(), existing.workflowKey(), "displayName", JobInputValidator.MAX_DISPLAY_NAME_LENGTH);
        String description = JobInputValidator.validateOptionalWithinLength(
                snapshot.description(), "description", JobInputValidator.MAX_DESCRIPTION_LENGTH);
        String calendarKey = JobInputValidator.validateOptionalWithinLength(
                snapshot.calendarKey(), "calendarKey", JobInputValidator.MAX_CALENDAR_KEY_LENGTH);
        String canonicalDagJson = dagValidator.parseAndValidate(existing.tenantId(), snapshot.dagJson(), definitionStore)
                .canonicalDagJson();
        String triggerConfig = normalizeAndValidateTriggerConfig(snapshot.triggerType(), snapshot.triggerConfig());
        String defaultInput = validateOptionalJson(snapshot.defaultInput(), "defaultInput");

        // 2. 基于目标配置与当前生效排除日历联动重算 next_fire_at
        long nowMs = clock.millis();
        Long nextFireAt = resolveRollbackNextFireAt(
                existing, snapshot.triggerType(), triggerConfig, calendarKey, snapshot.enabled(), nowMs);

        long expectedVersion = request.expectedVersion() != null ? request.expectedVersion() : existing.version();
        String effectiveUpdatedBy = request.updatedBy() != null ? request.updatedBy() : existing.updatedBy();
        WorkflowDefinition rolledBack = new WorkflowDefinition(
                existing.id(),
                existing.tenantId(),
                existing.workflowKey(),
                displayName,
                description,
                canonicalDagJson,
                snapshot.triggerType(),
                triggerConfig,
                defaultInput,
                snapshot.overlappingPolicy(),
                snapshot.misfirePolicy(),
                Math.max(0L, snapshot.misfireThresholdMs()),
                snapshot.failurePolicy(),
                Math.max(0, snapshot.maxConcurrency()),
                Math.max(0, snapshot.maxQueueSize()),
                existing.runningCount(),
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
                nowMs
        );

        WorkflowRevisionDraft rollbackDraft = WorkflowRevisionDraft.of(
                idGenerator.generate(),
                WorkflowRevisionAction.ROLLBACK,
                targetRevision.revisionNo(),
                request.reason(),
                request.updatedBy(),
                existing,
                rolledBack,
                nowMs,
                jsonCodec
        );

        // 3. 乐观锁原子写回配置与拓扑并同事务追加 ROLLBACK 修订
        WorkflowRevision appendedRevision;
        if (workflowStore.supportsAtomicRevision()) {
            appendedRevision = workflowStore.updateAndAppendRevision(rolledBack, expectedVersion, rollbackDraft)
                    .orElseThrow(() -> new JobConflictException(
                            JobConflictException.CODE_VERSION_CONFLICT,
                            "回滚 WorkflowDefinition 发生乐观锁版本冲突，请刷新后重试: " + existing.workflowKey()
                    ));
        } else {
            if (!workflowStore.updateWithRevision(rolledBack, expectedVersion, rollbackDraft)) {
                throw new JobConflictException(
                        JobConflictException.CODE_VERSION_CONFLICT,
                        "回滚 WorkflowDefinition 发生乐观锁版本冲突，请刷新后重试: " + existing.workflowKey()
                );
            }
            appendedRevision = !revisionStore.isNoop()
                    ? revisionStore.appendNext(rolledBack, rollbackDraft)
                    : rollbackDraft.materialize(
                            rolledBack.tenantId(), rolledBack.id(), rolledBack.workflowKey(),
                            targetRevision.revisionNo() + 1L);
        }
        WorkflowDefinition persisted = workflowStore.findByKey(existing.tenantId(), existing.workflowKey())
                .orElse(rolledBack);
        return new RollbackWorkflowResult(persisted, appendedRevision);
    }

    /**
     * 原子删除无活跃运行实例（{@code PENDING}/{@code RUNNING}）的 {@link WorkflowDefinition}；
     * 不存在抛 {@link JobResourceNotFoundException}，存在活跃运行实例抛 {@code ACTIVE_WORKFLOW_RUNS_EXIST}。
     */
    public void deleteWorkflow(String tenantId, String workflowKey) {
        String effectiveTenant = JobInputValidator.defaultOrWithinLength(
                tenantId, TenantScope.DEFAULT_ID, "tenantId", JobInputValidator.MAX_TENANT_ID_LENGTH);
        String effectiveKey = JobInputValidator.requireNonBlankWithinLength(
                workflowKey, "workflowKey", JobInputValidator.MAX_WORKFLOW_KEY_LENGTH);

        if (!workflowStore.deleteByKeyIfNoActiveRuns(effectiveTenant, effectiveKey)) {
            if (workflowStore.findByKey(effectiveTenant, effectiveKey).isEmpty()) {
                throw new JobResourceNotFoundException("未找到 WorkflowDefinition: " + effectiveKey);
            }
            throw new JobConflictException(
                    JobConflictException.CODE_ACTIVE_WORKFLOW_RUNS_EXIST,
                    "存在活跃 WorkflowRun 运行实例，请先取消后再删除: " + effectiveKey
            );
        }
    }

    /**
     * 校验并返回规范化后的强类型 {@link WorkflowDag}（不落库，供编程式预检与画布草稿校验使用）。
     */
    public WorkflowDag validateDag(String tenantId, String dagJson) {
        String effectiveTenant = JobInputValidator.defaultOrWithinLength(
                tenantId, TenantScope.DEFAULT_ID, "tenantId", JobInputValidator.MAX_TENANT_ID_LENGTH);
        return dagValidator.parseAndValidate(effectiveTenant, dagJson, definitionStore).dag();
    }

    // ===== 3. 触发配置校验与日历联动计算 =====

    /**
     * 校验并归一化工作流触发配置（精准支持 {@link TriggerType#CRON} 与 {@link TriggerType#MANUAL}）。
     */
    public String normalizeAndValidateTriggerConfig(TriggerType triggerType, String rawConfig) {
        Objects.requireNonNull(triggerType, "triggerType 不能为空");
        if (triggerType != TriggerType.CRON && triggerType != TriggerType.MANUAL) {
            throw new JobValidationException(
                    JobValidationException.CODE_INVALID_TRIGGER_CONFIG,
                    "WorkflowDefinition 仅支持 CRON 或 MANUAL 触发类型，当前不支持: " + triggerType
            );
        }
        String candidate = JobInputValidator.trimToNull(rawConfig);
        if (candidate != null) {
            JobInputValidator.requireWithinLength(
                    candidate, "triggerConfig", JobInputValidator.MAX_JSON_PAYLOAD_LENGTH);
        }
        if (triggerType == TriggerType.MANUAL) {
            return candidate == null
                    ? jsonCodec.toJson(TriggerConfig.manual())
                    : validateOptionalJson(candidate, "triggerConfig");
        }
        if (candidate == null) {
            throw new JobValidationException(
                    JobValidationException.CODE_INVALID_TRIGGER_CONFIG,
                    "CRON 触发类型必须提供 triggerConfig"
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
        ZoneId zoneId;
        try {
            zoneId = cfg.effectiveZoneId();
        } catch (IllegalArgumentException ex) {
            throw new JobValidationException(JobValidationException.CODE_INVALID_TIMEZONE, ex.getMessage(), ex);
        }
        try {
            CronExpression.parse(cfg.cron());
        } catch (IllegalArgumentException ex) {
            throw new JobValidationException(JobValidationException.CODE_INVALID_CRON, ex.getMessage(), ex);
        }
        return jsonCodec.toJson(TriggerConfig.cron(cfg.cron().trim(), zoneId));
    }

    private ValidatedCreateSpec validateCreateRequest(CreateWorkflowDefinitionRequest req) {
        String canonicalDagJson;
        if (req.dag() != null) {
            canonicalDagJson = dagValidator.validate(req.tenantId(), req.dag(), definitionStore).canonicalDagJson();
        } else {
            canonicalDagJson = dagValidator.parseAndValidate(req.tenantId(), req.dagJson(), definitionStore)
                    .canonicalDagJson();
        }
        String triggerConfig = normalizeAndValidateTriggerConfig(req.triggerType(), req.triggerConfig());
        String defaultInput = validateOptionalJson(req.defaultInput(), "defaultInput");
        OverlappingPolicy overlappingPolicy = req.overlappingPolicy() != null
                ? req.overlappingPolicy()
                : WorkflowDefaults.DEFAULT_OVERLAPPING_POLICY;
        MisfirePolicy misfirePolicy = req.misfirePolicy() != null
                ? req.misfirePolicy()
                : WorkflowDefaults.DEFAULT_MISFIRE_POLICY;
        long misfireThresholdMs = JobInputValidator.nonNegativeOrDefault(
                req.misfireThresholdMs(), WorkflowDefaults.DEFAULT_MISFIRE_THRESHOLD_MS, "misfireThresholdMs");
        WorkflowFailurePolicy failurePolicy = req.failurePolicy() != null
                ? req.failurePolicy()
                : WorkflowDefaults.DEFAULT_FAILURE_POLICY;
        int maxConcurrency = JobInputValidator.nonNegativeIntOrDefault(req.maxConcurrency(), 0, "maxConcurrency");
        int maxQueueSize = JobInputValidator.nonNegativeIntOrDefault(req.maxQueueSize(), 0, "maxQueueSize");
        boolean enabled = req.enabled() == null || req.enabled();
        int alertFailureThreshold = req.alertFailureThreshold() == null
                ? WorkflowDefaults.DEFAULT_ALERT_FAILURE_THRESHOLD
                : Math.max(1, req.alertFailureThreshold());
        long alertCooldownMs = JobInputValidator.nonNegativeOrDefault(
                req.alertCooldownMs(), WorkflowDefaults.DEFAULT_ALERT_COOLDOWN_MS, "alertCooldownMs");

        return new ValidatedCreateSpec(
                req.tenantId(),
                req.workflowKey(),
                req.displayName(),
                req.description(),
                canonicalDagJson,
                req.triggerType(),
                triggerConfig,
                defaultInput,
                overlappingPolicy,
                misfirePolicy,
                misfireThresholdMs,
                failurePolicy,
                maxConcurrency,
                maxQueueSize,
                enabled,
                alertFailureThreshold,
                alertCooldownMs,
                req.calendarKey(),
                req.source(),
                req.updatedBy(),
                req.reason()
        );
    }

    private WorkflowDefinition buildNewWorkflow(ValidatedCreateSpec spec, long nowMs) {
        Long nextFireAt = spec.enabled()
                ? computeNextFireAtWithCalendar(
                        spec.tenantId(), spec.workflowKey(),
                        spec.triggerType(), spec.triggerConfig(), spec.calendarKey(), nowMs)
                : null;
        return new WorkflowDefinition(
                idGenerator.generate(),
                spec.tenantId(),
                spec.workflowKey(),
                spec.displayName(),
                spec.description(),
                spec.canonicalDagJson(),
                spec.triggerType(),
                spec.triggerConfig(),
                spec.defaultInput(),
                spec.overlappingPolicy(),
                spec.misfirePolicy(),
                spec.misfireThresholdMs(),
                spec.failurePolicy(),
                spec.maxConcurrency(),
                spec.maxQueueSize(),
                0,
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
                1L,
                nowMs,
                nowMs
        );
    }

    private Long resolveUpdatedNextFireAt(WorkflowDefinition existing,
                                          TriggerType triggerType,
                                          String triggerConfig,
                                          String calendarKey,
                                          boolean enabled,
                                          long nowMs) {
        if (!enabled || triggerType == TriggerType.MANUAL) {
            return null;
        }
        boolean scheduleChanged = triggerType != existing.triggerType()
                || !Objects.equals(triggerConfig, existing.triggerConfig())
                || !Objects.equals(calendarKey, existing.calendarKey());
        boolean reEnabled = !existing.enabled();
        if (scheduleChanged || reEnabled || existing.nextFireAt() == null) {
            return computeNextFireAtWithCalendar(
                    existing.tenantId(), existing.workflowKey(), triggerType, triggerConfig, calendarKey, nowMs);
        }
        return existing.nextFireAt();
    }

    private Long resolveRollbackNextFireAt(WorkflowDefinition existing,
                                           TriggerType triggerType,
                                           String triggerConfig,
                                           String calendarKey,
                                           boolean enabled,
                                           long nowMs) {
        if (!enabled || triggerType == TriggerType.MANUAL) {
            return null;
        }
        return computeNextFireAtWithCalendar(
                existing.tenantId(), existing.workflowKey(), triggerType, triggerConfig, calendarKey, nowMs);
    }

    private Long computeNextFireAtWithCalendar(String tenantId,
                                               String workflowKey,
                                               TriggerType triggerType,
                                               String triggerConfig,
                                               String calendarKey,
                                               long nowMs) {
        if (triggerType == TriggerType.MANUAL) {
            return null;
        }
        ExclusionCalendarEvaluator evaluator = resolveCalendarEvaluator(tenantId, calendarKey);
        TriggerScheduleCalculator.ProbeResult probe = scheduleCalculator.probeInitialNextFireAt(
                triggerType, triggerConfig, nowMs, evaluator);
        if (probe.limitExceeded()) {
            log.warn("ateng-job WorkflowDefinition 绑定排除日历触发计算命中 366 天 / 1000 次上限，已暂停自动推进: "
                    + "tenantId={}, workflowKey={}, calendarKey={}", tenantId, workflowKey, calendarKey);
        }
        return probe.nextFireAt();
    }

    private ExclusionCalendarEvaluator resolveCalendarEvaluator(String tenantId, String calendarKey) {
        if (calendarKey == null || calendarKey.isBlank()) {
            return null;
        }
        Optional<ExclusionCalendar> calendar = calendarStore.resolveForTenant(tenantId, calendarKey);
        return calendar.map(cal -> ExclusionCalendarEvaluator.fromCalendar(cal, jsonCodec)).orElse(null);
    }

    private WorkflowDefinition requireExistingWorkflow(String tenantId, String workflowKey) {
        String effectiveTenant = JobInputValidator.defaultOrWithinLength(
                tenantId, TenantScope.DEFAULT_ID, "tenantId", JobInputValidator.MAX_TENANT_ID_LENGTH);
        String effectiveKey = JobInputValidator.requireNonBlankWithinLength(
                workflowKey, "workflowKey", JobInputValidator.MAX_WORKFLOW_KEY_LENGTH);
        return workflowStore.findByKey(effectiveTenant, effectiveKey)
                .orElseThrow(() -> new JobResourceNotFoundException("未找到 WorkflowDefinition: " + effectiveKey));
    }

    private void appendRevisionFallbackIfNeeded(WorkflowDefinition workflow, WorkflowRevisionDraft draft) {
        if (!workflowStore.supportsAtomicRevision() && !revisionStore.isNoop()) {
            revisionStore.appendNext(workflow, draft);
        }
    }

    private static WorkflowDefinition withEnabledState(WorkflowDefinition existing,
                                                       boolean enabled,
                                                       Long nextFireAt,
                                                       String updatedBy,
                                                       long nowMs) {
        return new WorkflowDefinition(
                existing.id(),
                existing.tenantId(),
                existing.workflowKey(),
                existing.displayName(),
                existing.description(),
                existing.dagJson(),
                existing.triggerType(),
                existing.triggerConfig(),
                existing.defaultInput(),
                existing.overlappingPolicy(),
                existing.misfirePolicy(),
                existing.misfireThresholdMs(),
                existing.failurePolicy(),
                existing.maxConcurrency(),
                existing.maxQueueSize(),
                existing.runningCount(),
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
                updatedBy != null ? updatedBy : existing.updatedBy(),
                existing.version() + 1L,
                existing.createdAt(),
                nowMs
        );
    }

    private String validateOptionalJson(String raw, String fieldName) {
        return JobInputValidator.validateJsonPayload(
                jsonCodec, raw, fieldName, JobValidationException.CODE_INVALID_JSON, true);
    }

    private record ValidatedCreateSpec(
            String tenantId,
            String workflowKey,
            String displayName,
            String description,
            String canonicalDagJson,
            TriggerType triggerType,
            String triggerConfig,
            String defaultInput,
            OverlappingPolicy overlappingPolicy,
            MisfirePolicy misfirePolicy,
            long misfireThresholdMs,
            WorkflowFailurePolicy failurePolicy,
            int maxConcurrency,
            int maxQueueSize,
            boolean enabled,
            int alertFailureThreshold,
            long alertCooldownMs,
            String calendarKey,
            io.github.atengk.job.core.model.DefinitionSource source,
            String updatedBy,
            String reason
    ) {
    }
}
