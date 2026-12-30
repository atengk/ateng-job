package io.github.atengk.job.core.schedule;

import io.github.atengk.job.core.calendar.ExclusionCalendarEvaluator;
import io.github.atengk.job.core.exception.JobConflictException;
import io.github.atengk.job.core.exception.JobResourceNotFoundException;
import io.github.atengk.job.core.id.UuidV7Generator;
import io.github.atengk.job.core.model.CreateExclusionCalendarRequest;
import io.github.atengk.job.core.model.ExclusionCalendar;
import io.github.atengk.job.core.model.ExclusionCalendarRules;
import io.github.atengk.job.core.model.JobDefinition;
import io.github.atengk.job.core.model.JobInputValidator;
import io.github.atengk.job.core.model.TenantScope;
import io.github.atengk.job.core.model.TriggerType;
import io.github.atengk.job.core.model.UpdateExclusionCalendarRequest;
import io.github.atengk.job.core.model.WorkflowDefinition;
import io.github.atengk.job.core.spi.JobJsonCodec;
import io.github.atengk.job.core.store.ExclusionCalendarStore;
import io.github.atengk.job.core.store.JobDefinitionStore;
import io.github.atengk.job.core.store.WorkflowDefinitionStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Clock;
import java.time.ZoneId;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * {@link ExclusionCalendar} 内核级生命周期编排、规则校验、引用删除保护与受影响定义联动重算协调器。
 *
 * <p>供纯 Java {@code JobClient} 与控制面 REST 服务共用单一事实源逻辑：
 * 新增/更新日历规则后，自动同步重算所有受该日历影响的启用中周期 {@link JobDefinition} 与 {@link WorkflowDefinition}
 * 的 {@code next_fire_at}；删除日历前原子校验无任意作业或工作流定义（含跨租户引用 {@code global}）绑定。</p>
 *
 * @author Ateng
 * @since 2026-12-29
 */
public final class ExclusionCalendarLifecycleCoordinator {

    private static final Logger log = LoggerFactory.getLogger(ExclusionCalendarLifecycleCoordinator.class);
    private static final int MAX_UPSERT_ATTEMPTS = 3;
    private static final int MAX_RECOMPUTE_CAS_ATTEMPTS = 3;

    private final Clock clock;
    private final UuidV7Generator idGenerator;
    private final ExclusionCalendarStore calendarStore;
    private final JobDefinitionStore definitionStore;
    private final WorkflowDefinitionStore workflowStore;
    private final JobJsonCodec jsonCodec;
    private final TriggerScheduleCalculator scheduleCalculator;

    public ExclusionCalendarLifecycleCoordinator(Clock clock,
                                                 UuidV7Generator idGenerator,
                                                 ExclusionCalendarStore calendarStore,
                                                 JobDefinitionStore definitionStore,
                                                 JobJsonCodec jsonCodec,
                                                 TriggerScheduleCalculator scheduleCalculator) {
        this(clock, idGenerator, calendarStore, definitionStore,
                WorkflowDefinitionStore.noop(), jsonCodec, scheduleCalculator);
    }

    public ExclusionCalendarLifecycleCoordinator(Clock clock,
                                                 UuidV7Generator idGenerator,
                                                 ExclusionCalendarStore calendarStore,
                                                 JobDefinitionStore definitionStore,
                                                 WorkflowDefinitionStore workflowStore,
                                                 JobJsonCodec jsonCodec,
                                                 TriggerScheduleCalculator scheduleCalculator) {
        this.clock = Objects.requireNonNull(clock, "clock 不能为空");
        this.idGenerator = Objects.requireNonNull(idGenerator, "idGenerator 不能为空");
        this.calendarStore = Objects.requireNonNull(calendarStore, "calendarStore 不能为空");
        this.definitionStore = Objects.requireNonNull(definitionStore, "definitionStore 不能为空");
        this.workflowStore = workflowStore != null ? workflowStore : WorkflowDefinitionStore.noop();
        this.jsonCodec = Objects.requireNonNull(jsonCodec, "jsonCodec 不能为空");
        this.scheduleCalculator = Objects.requireNonNull(scheduleCalculator, "scheduleCalculator 不能为空");
    }

    /**
     * 校验并编译规则后创建新 {@link ExclusionCalendar}；同租户已存在同名键时抛 {@link JobConflictException}。
     * 若新建租户日历覆盖了 {@code global} 公共日历或已有定义预先绑定该键，立即联动重算受影响的启用中定义。
     */
    public ExclusionCalendar createCalendar(CreateExclusionCalendarRequest request) {
        Objects.requireNonNull(request, "request 不能为空");
        CompiledCalendarSpec spec = validateAndCompileCreate(request);
        long nowMs = clock.millis();
        ExclusionCalendar calendar = buildNewCalendar(spec, nowMs);
        if (!calendarStore.insertIfAbsent(calendar)) {
            throw new JobConflictException(
                    JobConflictException.CODE_CALENDAR_ALREADY_EXISTS,
                    "同租户下已存在同名 ExclusionCalendar: " + spec.calendarKey()
            );
        }
        recomputeAffectedDefinitions(calendar.tenantId(), calendar.calendarKey(), spec.evaluator(), nowMs);
        return calendar;
    }

    /**
     * 按乐观锁版本更新既有 {@link ExclusionCalendar}，并立即同步重算所有受影响启用中定义的 {@code next_fire_at}。
     */
    public ExclusionCalendar updateCalendar(UpdateExclusionCalendarRequest request) {
        Objects.requireNonNull(request, "request 不能为空");
        ExclusionCalendar existing = calendarStore.findByKey(request.tenantId(), request.calendarKey())
                .orElseThrow(() -> new JobResourceNotFoundException(
                        "未找到 ExclusionCalendar: " + request.calendarKey()));

        String targetDisplayName = JobInputValidator.trimToNull(request.displayName()) == null
                ? existing.displayName()
                : request.displayName().trim();
        String targetDescription = request.description() == null
                ? existing.description()
                : JobInputValidator.trimToNull(request.description());
        String targetZoneStr = JobInputValidator.trimToNull(request.zoneId()) == null
                ? existing.zoneId()
                : request.zoneId().trim();
        ZoneId zoneId = ExclusionCalendarEvaluator.parseZoneId(targetZoneStr);

        ExclusionCalendarRules rawRules;
        if (request.rules() != null) {
            rawRules = request.rules();
        } else if (request.rulesJson() != null) {
            rawRules = ExclusionCalendarEvaluator.parseRulesJson(request.rulesJson(), jsonCodec);
        } else {
            rawRules = ExclusionCalendarEvaluator.parseRulesJson(existing.rulesJson(), jsonCodec);
        }
        ExclusionCalendarEvaluator evaluator = ExclusionCalendarEvaluator.compile(zoneId, rawRules);
        String normalizedRulesJson = jsonCodec.toJson(evaluator.normalizedRules());
        JobInputValidator.requireWithinLength(
                normalizedRulesJson, "rulesJson", JobInputValidator.MAX_JSON_PAYLOAD_LENGTH);

        long nowMs = clock.millis();
        long expectedVersion = request.expectedVersion();
        ExclusionCalendar updated = new ExclusionCalendar(
                existing.id(),
                existing.tenantId(),
                existing.calendarKey(),
                targetDisplayName,
                targetDescription,
                zoneId.getId(),
                normalizedRulesJson,
                request.updatedBy() == null ? existing.updatedBy() : request.updatedBy(),
                expectedVersion + 1L,
                existing.createdAt(),
                nowMs
        );
        if (!calendarStore.update(updated, expectedVersion)) {
            throw new JobConflictException(
                    JobConflictException.CODE_VERSION_CONFLICT,
                    "更新 ExclusionCalendar 发生乐观锁版本冲突，请刷新后重试: " + request.calendarKey()
            );
        }
        ExclusionCalendar persisted = calendarStore.findByKey(existing.tenantId(), existing.calendarKey())
                .orElse(updated);
        // 仅在时区或规则实质变化时重算受影响定义，避免纯改展示名称/备注误重置未到期 FIXED_RATE/FIXED_DELAY 周期
        if (hasScheduleRuleChanged(existing, persisted)) {
            recomputeAffectedDefinitions(persisted.tenantId(), persisted.calendarKey(), evaluator, nowMs);
        }
        return persisted;
    }

    /**
     * 幂等保存（新建或覆盖更新）{@link ExclusionCalendar}，并同步重算受影响的启用中定义。
     */
    public UpsertOutcome saveOrUpdateCalendar(CreateExclusionCalendarRequest request) {
        Objects.requireNonNull(request, "request 不能为空");
        CompiledCalendarSpec spec = validateAndCompileCreate(request);

        for (int attempt = 0; attempt < MAX_UPSERT_ATTEMPTS; attempt++) {
            long nowMs = clock.millis();
            Optional<ExclusionCalendar> existingOpt = calendarStore.findByKey(spec.tenantId(), spec.calendarKey());
            if (existingOpt.isEmpty()) {
                ExclusionCalendar candidate = buildNewCalendar(spec, nowMs);
                if (calendarStore.insertIfAbsent(candidate)) {
                    recomputeAffectedDefinitions(candidate.tenantId(), candidate.calendarKey(), spec.evaluator(), nowMs);
                    return new UpsertOutcome(candidate, true);
                }
                continue;
            }
            ExclusionCalendar existing = existingOpt.get();
            long expectedVersion = existing.version();
            ExclusionCalendar updated = new ExclusionCalendar(
                    existing.id(),
                    existing.tenantId(),
                    existing.calendarKey(),
                    spec.displayName(),
                    spec.description(),
                    spec.zoneId().getId(),
                    spec.normalizedRulesJson(),
                    spec.updatedBy() != null ? spec.updatedBy() : existing.updatedBy(),
                    expectedVersion + 1L,
                    existing.createdAt(),
                    nowMs
            );
            if (calendarStore.update(updated, expectedVersion)) {
                ExclusionCalendar persisted = calendarStore.findByKey(existing.tenantId(), existing.calendarKey())
                        .orElse(updated);
                if (hasScheduleRuleChanged(existing, persisted)) {
                    recomputeAffectedDefinitions(persisted.tenantId(), persisted.calendarKey(), spec.evaluator(), nowMs);
                }
                return new UpsertOutcome(persisted, false);
            }
        }
        throw new JobConflictException(
                JobConflictException.CODE_VERSION_CONFLICT,
                "saveOrUpdateCalendar 连续发生并发版本冲突，请重试: " + spec.calendarKey()
        );
    }

    /**
     * 原子删除未被任意 {@link JobDefinition} 或 {@link WorkflowDefinition} 引用的排除日历；
     * 不存在抛 {@link JobResourceNotFoundException}，在用抛 {@link JobConflictException}（{@code CALENDAR_IN_USE}）。
     */
    public void deleteCalendar(String tenantId, String calendarKey) {
        String effectiveTenant = JobInputValidator.defaultOrWithinLength(
                tenantId, TenantScope.DEFAULT_ID, "tenantId", JobInputValidator.MAX_TENANT_ID_LENGTH);
        String effectiveKey = JobInputValidator.requireNonBlankWithinLength(
                calendarKey, "calendarKey", JobInputValidator.MAX_CALENDAR_KEY_LENGTH);

        if (!calendarStore.deleteByKeyIfUnused(effectiveTenant, effectiveKey)) {
            if (calendarStore.findByKey(effectiveTenant, effectiveKey).isEmpty()) {
                throw new JobResourceNotFoundException("未找到 ExclusionCalendar: " + effectiveKey);
            }
            long refCount = calendarStore.countReferencingDefinitions(effectiveTenant, effectiveKey);
            throw new JobConflictException(
                    JobConflictException.CODE_CALENDAR_IN_USE,
                    "排除日历仍被 " + Math.max(1L, refCount) + " 个 JobDefinition / WorkflowDefinition 引用，请先解绑后再删除: " + effectiveKey
            );
        }
    }

    /**
     * 联动重算受指定日历影响的全部启用中周期 {@link JobDefinition} 与 {@link WorkflowDefinition} 的 {@code next_fire_at}。
     *
     * @return 成功重算更新的定义与工作流总数量
     */
    public int recomputeAffectedDefinitions(String calendarTenantId,
                                            String calendarKey,
                                            ExclusionCalendarEvaluator evaluator,
                                            long nowMs) {
        List<JobDefinition> affected = definitionStore.findEnabledByCalendarKey(calendarTenantId, calendarKey);
        int recomputedCount = 0;
        for (JobDefinition snapshot : affected) {
            if (recomputeSingleDefinition(snapshot, calendarKey, evaluator, nowMs)) {
                recomputedCount++;
            }
        }
        List<WorkflowDefinition> affectedWorkflows = workflowStore.findEnabledByCalendarKey(calendarTenantId, calendarKey);
        for (WorkflowDefinition wfSnapshot : affectedWorkflows) {
            if (recomputeSingleWorkflow(wfSnapshot, calendarKey, evaluator, nowMs)) {
                recomputedCount++;
            }
        }
        return recomputedCount;
    }

    private boolean recomputeSingleWorkflow(WorkflowDefinition initialSnapshot,
                                            String calendarKey,
                                            ExclusionCalendarEvaluator evaluator,
                                            long nowMs) {
        WorkflowDefinition current = initialSnapshot;
        for (int attempt = 0; attempt < MAX_RECOMPUTE_CAS_ATTEMPTS; attempt++) {
            if (!current.enabled() || !Objects.equals(calendarKey, current.calendarKey())) {
                return false;
            }
            if (current.triggerType() != TriggerType.CRON) {
                return false;
            }
            TriggerScheduleCalculator.ProbeResult probe = scheduleCalculator.probeInitialNextFireAt(
                    current.triggerType(), current.triggerConfig(), nowMs, evaluator);
            if (probe.limitExceeded()) {
                log.warn("ateng-job 排除日历联动重算 WorkflowDefinition 命中 366 天 / 1000 次探查上限，已暂停自动推进: "
                                + "tenantId={}, workflowKey={}, calendarKey={}",
                        current.tenantId(), current.workflowKey(), calendarKey);
            }
            if (Objects.equals(current.nextFireAt(), probe.nextFireAt())) {
                return false;
            }
            if (workflowStore.updateNextFireAt(current.id(), current.version(), probe.nextFireAt(), nowMs)) {
                return true;
            }
            Optional<WorkflowDefinition> reloaded = workflowStore.findByKey(current.tenantId(), current.workflowKey());
            if (reloaded.isEmpty()) {
                return false;
            }
            current = reloaded.get();
        }
        return false;
    }

    private boolean recomputeSingleDefinition(JobDefinition initialSnapshot,
                                              String calendarKey,
                                              ExclusionCalendarEvaluator evaluator,
                                              long nowMs) {
        JobDefinition current = initialSnapshot;
        for (int attempt = 0; attempt < MAX_RECOMPUTE_CAS_ATTEMPTS; attempt++) {
            if (!current.enabled() || !Objects.equals(calendarKey, current.calendarKey())) {
                return false;
            }
            TriggerType triggerType = current.triggerType();
            if (triggerType == TriggerType.MANUAL || triggerType == TriggerType.ONE_SHOT) {
                return false;
            }
            // 存在活跃 SCHEDULED 执行的 FIXED_DELAY 保持 next_fire_at=null 待终态回填；
            // 若仅存在 MANUAL/ONE_SHOT 执行（其终态不回填 FIXED_DELAY）或无活跃周期执行（如此前超限暂停），须立即重算唤醒
            if (triggerType == TriggerType.FIXED_DELAY
                    && current.nextFireAt() == null
                    && definitionStore.countActiveScheduledExecutions(current.id()) > 0L) {
                return false;
            }
            TriggerScheduleCalculator.ProbeResult probe = scheduleCalculator.probeInitialNextFireAt(
                    triggerType, current.triggerConfig(), nowMs, evaluator);
            if (probe.limitExceeded()) {
                log.warn("ateng-job 排除日历联动重算命中 366 天 / 1000 次探查上限，已暂停自动推进: "
                                + "tenantId={}, definitionKey={}, calendarKey={}",
                        current.tenantId(), current.definitionKey(), calendarKey);
            }
            if (Objects.equals(current.nextFireAt(), probe.nextFireAt())) {
                return false;
            }
            if (definitionStore.updateNextFireAt(current.id(), current.version(), probe.nextFireAt(), nowMs)) {
                return true;
            }
            Optional<JobDefinition> reloaded = definitionStore.findByKey(current.tenantId(), current.definitionKey());
            if (reloaded.isEmpty()) {
                return false;
            }
            current = reloaded.get();
        }
        return false;
    }

    private CompiledCalendarSpec validateAndCompileCreate(CreateExclusionCalendarRequest req) {
        ZoneId zoneId = ExclusionCalendarEvaluator.parseZoneId(req.zoneId());
        ExclusionCalendarRules rawRules;
        if (req.rules() != null) {
            rawRules = req.rules();
        } else if (req.rulesJson() != null) {
            rawRules = ExclusionCalendarEvaluator.parseRulesJson(req.rulesJson(), jsonCodec);
        } else {
            rawRules = ExclusionCalendarRules.empty();
        }
        ExclusionCalendarEvaluator evaluator = ExclusionCalendarEvaluator.compile(zoneId, rawRules);
        String normalizedRulesJson = jsonCodec.toJson(evaluator.normalizedRules());
        JobInputValidator.requireWithinLength(
                normalizedRulesJson, "rulesJson", JobInputValidator.MAX_JSON_PAYLOAD_LENGTH);
        String displayName = req.displayName() == null ? req.calendarKey() : req.displayName();
        return new CompiledCalendarSpec(
                req.tenantId(),
                req.calendarKey(),
                displayName,
                req.description(),
                zoneId,
                normalizedRulesJson,
                evaluator,
                req.updatedBy()
        );
    }

    private static boolean hasScheduleRuleChanged(ExclusionCalendar before, ExclusionCalendar after) {
        return !Objects.equals(before.zoneId(), after.zoneId())
                || !Objects.equals(before.rulesJson(), after.rulesJson());
    }

    private ExclusionCalendar buildNewCalendar(CompiledCalendarSpec spec, long nowMs) {
        return new ExclusionCalendar(
                idGenerator.generate(),
                spec.tenantId(),
                spec.calendarKey(),
                spec.displayName(),
                spec.description(),
                spec.zoneId().getId(),
                spec.normalizedRulesJson(),
                spec.updatedBy(),
                0L,
                nowMs,
                nowMs
        );
    }

    /**
     * 幂等保存结果。
     *
     * @param calendar 生效后的日历快照
     * @param created  是否为本次新建（{@code false} 表示覆盖更新）
     */
    public record UpsertOutcome(ExclusionCalendar calendar, boolean created) {
    }

    private record CompiledCalendarSpec(
            String tenantId,
            String calendarKey,
            String displayName,
            String description,
            ZoneId zoneId,
            String normalizedRulesJson,
            ExclusionCalendarEvaluator evaluator,
            String updatedBy
    ) {
    }
}
