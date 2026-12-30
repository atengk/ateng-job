package io.github.atengk.job.engine;

import io.github.atengk.job.core.client.WorkflowClient;
import io.github.atengk.job.core.exception.JobResourceNotFoundException;
import io.github.atengk.job.core.exception.JobValidationException;
import io.github.atengk.job.core.id.UuidV7Generator;
import io.github.atengk.job.core.model.CancelResult;
import io.github.atengk.job.core.model.CreateWorkflowDefinitionRequest;
import io.github.atengk.job.core.model.ExecutionEvent;
import io.github.atengk.job.core.model.JobInputValidator;
import io.github.atengk.job.core.model.PageResult;
import io.github.atengk.job.core.model.RawJson;
import io.github.atengk.job.core.model.ResumeWorkflowRequest;
import io.github.atengk.job.core.model.RollbackWorkflowDefinitionRequest;
import io.github.atengk.job.core.model.RollbackWorkflowResult;
import io.github.atengk.job.core.model.TenantScope;
import io.github.atengk.job.core.model.TriggerWorkflowRequest;
import io.github.atengk.job.core.model.UpdateWorkflowDefinitionRequest;
import io.github.atengk.job.core.model.WorkflowAdvanceResult;
import io.github.atengk.job.core.model.WorkflowCancelOutcome;
import io.github.atengk.job.core.model.WorkflowDag;
import io.github.atengk.job.core.model.WorkflowDagNode;
import io.github.atengk.job.core.model.WorkflowDefaults;
import io.github.atengk.job.core.model.WorkflowDefinition;
import io.github.atengk.job.core.model.WorkflowDefinitionQuery;
import io.github.atengk.job.core.model.WorkflowNodeRun;
import io.github.atengk.job.core.model.WorkflowNodeRunStatus;
import io.github.atengk.job.core.model.WorkflowRevision;
import io.github.atengk.job.core.model.WorkflowRevisionAction;
import io.github.atengk.job.core.model.WorkflowRun;
import io.github.atengk.job.core.model.WorkflowRunCreateOutcome;
import io.github.atengk.job.core.model.WorkflowRunDetail;
import io.github.atengk.job.core.model.WorkflowRunQuery;
import io.github.atengk.job.core.model.WorkflowRunStatus;
import io.github.atengk.job.core.schedule.TriggerScheduleCalculator;
import io.github.atengk.job.core.schedule.WorkflowDefinitionLifecycleCoordinator;
import io.github.atengk.job.core.spi.ExecutionEventSink;
import io.github.atengk.job.core.spi.InMemoryScheduleWakeupNotifier;
import io.github.atengk.job.core.spi.JobJsonCodec;
import io.github.atengk.job.core.spi.ScheduleWakeupNotifier;
import io.github.atengk.job.core.spi.TransactionHookRegistry;
import io.github.atengk.job.core.spi.WorkflowConditionEvaluator;
import io.github.atengk.job.core.store.ExclusionCalendarStore;
import io.github.atengk.job.core.store.JobDefinitionStore;
import io.github.atengk.job.core.store.WorkflowDefinitionStore;
import io.github.atengk.job.core.store.WorkflowRevisionStore;
import io.github.atengk.job.core.store.WorkflowRunStore;
import io.github.atengk.job.core.workflow.WorkflowDagExecutionPlanner;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Clock;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * {@link WorkflowClient} 内核嵌入式默认实现（接缝 1 主门面），
 * 统一封装 {@link WorkflowDefinition} 生命周期、{@link WorkflowRevision} 审计回滚与
 * {@link WorkflowRun} 触发、快照固化、活跃 {@code bizKey} 幂等及提交后零延迟推进能力。
 *
 * @author Ateng
 * @since 2026-12-30
 */
final class DefaultWorkflowClient implements WorkflowClient {

    private static final Logger log = LoggerFactory.getLogger(DefaultWorkflowClient.class);

    private final Clock clock;
    private final UuidV7Generator idGenerator;
    private final WorkflowDefinitionStore workflowStore;
    private final WorkflowRevisionStore revisionStore;
    private final WorkflowRunStore runStore;
    private final ScheduleWakeupNotifier wakeupNotifier;
    private final TransactionHookRegistry transactionHookRegistry;
    private final ExecutionEventSink eventSink;
    private final JobJsonCodec jsonCodec;
    private final List<WorkflowConditionEvaluator> conditionEvaluators;
    private final WorkflowDefinitionLifecycleCoordinator coordinator;

    DefaultWorkflowClient(Clock clock,
                          UuidV7Generator idGenerator,
                          WorkflowDefinitionStore workflowStore,
                          WorkflowRevisionStore revisionStore,
                          JobDefinitionStore definitionStore,
                          ExclusionCalendarStore calendarStore,
                          JobJsonCodec jsonCodec,
                          int maxNodes,
                          Collection<WorkflowConditionEvaluator> evaluators) {
        this(clock, idGenerator, workflowStore, revisionStore, WorkflowRunStore.noop(),
                definitionStore, calendarStore, new InMemoryScheduleWakeupNotifier(),
                TransactionHookRegistry.immediate(), ExecutionEventSink.noop(), jsonCodec, maxNodes, evaluators);
    }

    DefaultWorkflowClient(Clock clock,
                          UuidV7Generator idGenerator,
                          WorkflowDefinitionStore workflowStore,
                          WorkflowRevisionStore revisionStore,
                          WorkflowRunStore runStore,
                          JobDefinitionStore definitionStore,
                          ExclusionCalendarStore calendarStore,
                          ScheduleWakeupNotifier wakeupNotifier,
                          TransactionHookRegistry transactionHookRegistry,
                          ExecutionEventSink eventSink,
                          JobJsonCodec jsonCodec,
                          int maxNodes,
                          Collection<WorkflowConditionEvaluator> evaluators) {
        this.clock = Objects.requireNonNull(clock, "clock 不能为空");
        this.idGenerator = Objects.requireNonNull(idGenerator, "idGenerator 不能为空");
        this.workflowStore = Objects.requireNonNull(workflowStore, "workflowStore 不能为空");
        this.revisionStore = revisionStore != null ? revisionStore : WorkflowRevisionStore.noop();
        this.runStore = runStore != null ? runStore : WorkflowRunStore.noop();
        this.wakeupNotifier = wakeupNotifier != null ? wakeupNotifier : new InMemoryScheduleWakeupNotifier();
        this.transactionHookRegistry = transactionHookRegistry != null
                ? transactionHookRegistry
                : TransactionHookRegistry.immediate();
        this.eventSink = eventSink != null ? eventSink : ExecutionEventSink.noop();
        this.jsonCodec = Objects.requireNonNull(jsonCodec, "jsonCodec 不能为空");
        this.conditionEvaluators = evaluators == null ? List.of() : List.copyOf(evaluators);
        TriggerScheduleCalculator scheduleCalculator = new TriggerScheduleCalculator(this.jsonCodec);
        this.coordinator = new WorkflowDefinitionLifecycleCoordinator(
                this.clock,
                this.idGenerator,
                this.workflowStore,
                this.revisionStore,
                definitionStore,
                calendarStore,
                this.jsonCodec,
                scheduleCalculator,
                maxNodes > 0 ? maxNodes : WorkflowDefaults.DEFAULT_MAX_NODES,
                this.conditionEvaluators
        );
    }

    // ===== 1. WorkflowDefinition 与 WorkflowRevision =====

    @Override
    public WorkflowDefinition createWorkflow(CreateWorkflowDefinitionRequest request) {
        return coordinator.createWorkflow(request);
    }

    @Override
    public WorkflowDefinition updateWorkflow(UpdateWorkflowDefinitionRequest request) {
        return coordinator.updateWorkflow(request);
    }

    @Override
    public WorkflowDefinition saveOrUpdateWorkflow(CreateWorkflowDefinitionRequest request) {
        return coordinator.saveOrUpdateWorkflow(request);
    }

    @Override
    public WorkflowDefinition enableWorkflow(String tenantId, String workflowKey, String updatedBy, String reason) {
        return coordinator.setWorkflowEnabled(tenantId, workflowKey, true, updatedBy, reason);
    }

    @Override
    public WorkflowDefinition disableWorkflow(String tenantId, String workflowKey, String updatedBy, String reason) {
        return coordinator.setWorkflowEnabled(tenantId, workflowKey, false, updatedBy, reason);
    }

    @Override
    public void deleteWorkflow(String tenantId, String workflowKey) {
        coordinator.deleteWorkflow(tenantId, workflowKey);
    }

    @Override
    public Optional<WorkflowDefinition> findWorkflow(String tenantId, String workflowKey) {
        String effectiveTenant = JobInputValidator.defaultOrWithinLength(
                tenantId, TenantScope.DEFAULT_ID, "tenantId", JobInputValidator.MAX_TENANT_ID_LENGTH);
        if (workflowKey == null || workflowKey.isBlank()) {
            return Optional.empty();
        }
        return workflowStore.findByKey(effectiveTenant, workflowKey.trim());
    }

    @Override
    public Optional<WorkflowDefinition> findWorkflowById(String workflowId) {
        if (workflowId == null || workflowId.isBlank()) {
            return Optional.empty();
        }
        return workflowStore.findById(workflowId.trim());
    }

    @Override
    public List<WorkflowDefinition> listWorkflows(String tenantId) {
        String effectiveTenant = JobInputValidator.defaultOrWithinLength(
                tenantId, TenantScope.DEFAULT_ID, "tenantId", JobInputValidator.MAX_TENANT_ID_LENGTH);
        return workflowStore.findAllByTenant(effectiveTenant);
    }

    @Override
    public List<WorkflowDefinition> listAllWorkflows() {
        return workflowStore.findAll();
    }

    @Override
    public PageResult<WorkflowDefinition> queryWorkflows(WorkflowDefinitionQuery query) {
        Objects.requireNonNull(query, "query 不能为空");
        return workflowStore.query(query);
    }

    @Override
    public WorkflowDag validateDag(String tenantId, String dagJson) {
        return coordinator.validateDag(tenantId, dagJson);
    }

    @Override
    public PageResult<WorkflowRevision> queryWorkflowRevisions(String tenantId,
                                                               String workflowKey,
                                                               WorkflowRevisionAction action,
                                                               int page,
                                                               int size) {
        return coordinator.queryRevisions(tenantId, workflowKey, action, page, size);
    }

    @Override
    public Optional<WorkflowRevision> findWorkflowRevision(String tenantId, String workflowKey, long revisionNo) {
        if (revisionNo < 1L) {
            return Optional.empty();
        }
        Optional<WorkflowDefinition> workflowOpt = findWorkflow(tenantId, workflowKey);
        if (workflowOpt.isEmpty()) {
            return Optional.empty();
        }
        return revisionStore.findByRevisionNo(workflowOpt.get().id(), revisionNo);
    }

    @Override
    public List<WorkflowRevision> listWorkflowRevisions(String tenantId, String workflowKey) {
        return coordinator.listRevisions(tenantId, workflowKey);
    }

    @Override
    public RollbackWorkflowResult rollbackWorkflow(RollbackWorkflowDefinitionRequest request) {
        return coordinator.rollbackWorkflow(request);
    }

    // ===== 2. WorkflowRun 触发与运行态查询 =====

    @Override
    public String triggerWorkflow(TriggerWorkflowRequest request) {
        Objects.requireNonNull(request, "request 不能为空");
        WorkflowDefinition workflow = workflowStore.findByKey(request.tenantId(), request.workflowKey())
                .orElseThrow(() -> new JobResourceNotFoundException(
                        "未找到目标 WorkflowDefinition: tenantId=" + request.tenantId()
                                + ", workflowKey=" + request.workflowKey()));

        long nowMs = clock.millis();
        long scheduledAt = resolveScheduledAt(request, nowMs);
        String inputJson = resolveInputJson(request.input(), workflow.defaultInput());
        // 创建瞬间固化 dag_snapshot_json 并初始化全量 PENDING 节点快照
        String frozenDagJson = workflow.dagJson();
        WorkflowDag frozenDag = new WorkflowDagExecutionPlanner(jsonCodec, conditionEvaluators)
                .parseFrozenDag(frozenDagJson);

        String runId = idGenerator.generate();
        WorkflowRun run = new WorkflowRun(
                runId,
                workflow.tenantId(),
                workflow.id(),
                workflow.workflowKey(),
                request.triggerSource(),
                request.triggeredBy(),
                WorkflowRunStatus.PENDING,
                workflow.failurePolicy(),
                scheduledAt,
                null,
                null,
                false,
                request.bizKey(),
                inputJson,
                frozenDagJson,
                null,
                null,
                null,
                null,
                0L,
                nowMs,
                nowMs
        );
        List<WorkflowNodeRun> initialNodes = new ArrayList<>(frozenDag.nodes().size());
        for (WorkflowDagNode node : frozenDag.nodes()) {
            initialNodes.add(new WorkflowNodeRun(
                    idGenerator.generate(),
                    runId,
                    workflow.tenantId(),
                    node.id(),
                    node.type(),
                    WorkflowNodeRunStatus.PENDING,
                    node.definitionKey(),
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    0L,
                    nowMs,
                    nowMs
            ));
        }

        WorkflowRunCreateOutcome outcome = runStore.createRun(run, initialNodes, request.conflictPolicy(), nowMs);
        if (outcome.dueNow()) {
            String targetRunId = outcome.runId();
            transactionHookRegistry.afterCommit(() -> {
                try {
                    WorkflowAdvanceResult adv = runStore.advanceRun(targetRunId, clock.millis(), conditionEvaluators);
                    emitEventsAndWakeup(adv);
                } catch (Exception ex) {
                    log.warn("触发 WorkflowRun 提交后即时推进异常（将由调度循环自动兜底继续推进）: runId={}", targetRunId, ex);
                }
            });
        }
        return outcome.runId();
    }

    @Override
    public Optional<WorkflowRun> findWorkflowRun(String runId) {
        if (runId == null || runId.isBlank()) {
            return Optional.empty();
        }
        return runStore.findById(runId.trim());
    }

    @Override
    public Optional<WorkflowRunDetail> findWorkflowRunDetail(String runId) {
        if (runId == null || runId.isBlank()) {
            return Optional.empty();
        }
        return runStore.findDetailById(runId.trim());
    }

    @Override
    public List<WorkflowNodeRun> listWorkflowNodeRuns(String runId) {
        if (runId == null || runId.isBlank()) {
            return List.of();
        }
        return runStore.findNodesByRunId(runId.trim());
    }

    @Override
    public PageResult<WorkflowRun> queryWorkflowRuns(WorkflowRunQuery query) {
        Objects.requireNonNull(query, "query 不能为空");
        return runStore.query(query);
    }

    @Override
    public CancelResult cancelWorkflowRun(String runId) {
        if (runId == null || runId.isBlank()) {
            return CancelResult.NOT_FOUND;
        }
        WorkflowCancelOutcome outcome = runStore.cancelRun(runId.trim(), clock.millis(), conditionEvaluators);
        emitCancelSideEffects(outcome);
        return outcome.result();
    }

    @Override
    public CancelResult cancelWorkflowRunByBizKey(String tenantId, String workflowKey, String bizKey) {
        String effectiveTenant = JobInputValidator.defaultOrWithinLength(
                tenantId, TenantScope.DEFAULT_ID, "tenantId", JobInputValidator.MAX_TENANT_ID_LENGTH);
        if (workflowKey == null || workflowKey.isBlank() || bizKey == null || bizKey.isBlank()) {
            return CancelResult.NOT_FOUND;
        }
        WorkflowCancelOutcome outcome = runStore.cancelRunByBizKey(
                effectiveTenant, workflowKey.trim(), bizKey.trim(), clock.millis(), conditionEvaluators);
        emitCancelSideEffects(outcome);
        return outcome.result();
    }

    @Override
    public WorkflowRun resumeWorkflowRun(ResumeWorkflowRequest request) {
        Objects.requireNonNull(request, "request 不能为空");
        long nowMs = clock.millis();
        long scheduledAt = resolveResumeScheduledAt(request, nowMs);
        String overrideInputJson = request.inputOverridden()
                ? resolveInputJson(request.input(), null)
                : null;
        String newRunId = idGenerator.generate();
        WorkflowRun created = runStore.resumeRun(
                request.runId(),
                newRunId,
                request.fromNodeIds(),
                overrideInputJson,
                request.inputOverridden(),
                scheduledAt,
                request.bizKey(),
                request.triggeredBy(),
                nowMs
        );
        if (scheduledAt <= nowMs) {
            transactionHookRegistry.afterCommit(() -> {
                try {
                    WorkflowAdvanceResult adv = runStore.advanceRun(newRunId, clock.millis(), conditionEvaluators);
                    emitEventsAndWakeup(adv);
                } catch (Exception ex) {
                    log.warn("断点续跑提交后即时推进异常（将由调度循环自动兜底继续推进）: runId={}", newRunId, ex);
                }
            });
        }
        return created;
    }

    private long resolveResumeScheduledAt(ResumeWorkflowRequest request, long nowMs) {
        if (request.scheduledAt() != null) {
            return request.scheduledAt();
        }
        if (request.delay() != null) {
            return nowMs + request.delay().toMillis();
        }
        return nowMs;
    }

    private void emitCancelSideEffects(WorkflowCancelOutcome outcome) {
        if (outcome == null) {
            return;
        }
        for (ExecutionEvent event : outcome.events()) {
            try {
                eventSink.onEvent(event);
            } catch (Exception ex) {
                log.warn("旁路发布工作流取消事件异常: type={}, runId={}", event.type(), event.executionId(), ex);
            }
        }
        for (String group : outcome.wakeupWorkerGroups()) {
            wakeupNotifier.notifyDue(group);
        }
    }

    private long resolveScheduledAt(TriggerWorkflowRequest request, long nowMs) {
        if (request.scheduledAt() != null) {
            return request.scheduledAt();
        }
        if (request.delay() != null) {
            return nowMs + request.delay().toMillis();
        }
        return nowMs;
    }

    private String resolveInputJson(Object rawInput, String defaultInput) {
        if (rawInput == null) {
            return defaultInput;
        }
        if (rawInput instanceof RawJson raw) {
            return JobInputValidator.validateJsonPayload(
                    jsonCodec, raw.json(), "input", JobValidationException.CODE_INVALID_JSON, false);
        }
        String serialized = jsonCodec.toJson(rawInput);
        JobInputValidator.requireWithinLength(serialized, "input", JobInputValidator.MAX_JSON_PAYLOAD_LENGTH);
        return serialized;
    }

    private void emitEventsAndWakeup(WorkflowAdvanceResult result) {
        if (result == null) {
            return;
        }
        for (ExecutionEvent event : result.events()) {
            try {
                eventSink.onEvent(event);
            } catch (Exception ex) {
                log.warn("旁路发布工作流事件异常: type={}, runId={}", event.type(), event.executionId(), ex);
            }
        }
        for (String group : result.wakeupWorkerGroups()) {
            wakeupNotifier.notifyDue(group);
        }
    }
}
