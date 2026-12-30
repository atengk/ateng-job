package io.github.atengk.job.engine;

import io.github.atengk.job.core.client.JobClient;
import io.github.atengk.job.core.exception.JobConflictException;
import io.github.atengk.job.core.exception.JobResourceNotFoundException;
import io.github.atengk.job.core.exception.JobValidationException;
import io.github.atengk.job.core.id.UuidV7Generator;
import io.github.atengk.job.core.model.BizKeyConflictPolicy;
import io.github.atengk.job.core.model.CancelOutcome;
import io.github.atengk.job.core.model.CancelResult;
import io.github.atengk.job.core.model.CreateExclusionCalendarRequest;
import io.github.atengk.job.core.model.CreateJobDefinitionRequest;
import io.github.atengk.job.core.model.CronPreviewResult;
import io.github.atengk.job.core.model.DefinitionRevision;
import io.github.atengk.job.core.model.DefinitionRevisionAction;
import io.github.atengk.job.core.model.EnqueueOutcome;
import io.github.atengk.job.core.model.EnqueueRequest;
import io.github.atengk.job.core.model.ExclusionCalendar;
import io.github.atengk.job.core.model.ExecutionEvent;
import io.github.atengk.job.core.model.ExecutionKind;
import io.github.atengk.job.core.model.ExecutionLogEntry;
import io.github.atengk.job.core.model.ExecutionMode;
import io.github.atengk.job.core.model.ExecutionQuery;
import io.github.atengk.job.core.model.JobDefinition;
import io.github.atengk.job.core.model.JobExecution;
import io.github.atengk.job.core.model.JobExecutionStatus;
import io.github.atengk.job.core.model.JobInputValidator;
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
import io.github.atengk.job.core.model.UpdateExclusionCalendarRequest;
import io.github.atengk.job.core.model.UpdateJobDefinitionRequest;
import io.github.atengk.job.core.model.WorkerNodeInfo;
import io.github.atengk.job.core.model.WorkerNodeStatus;
import io.github.atengk.job.core.schedule.ExclusionCalendarLifecycleCoordinator;
import io.github.atengk.job.core.schedule.JobDefinitionLifecycleCoordinator;
import io.github.atengk.job.core.schedule.TriggerScheduleCalculator;
import io.github.atengk.job.core.spi.ExecutionEventSink;
import io.github.atengk.job.core.spi.JobJsonCodec;
import io.github.atengk.job.core.spi.JobLogStore;
import io.github.atengk.job.core.spi.JobObservationListener;
import io.github.atengk.job.core.spi.LogTailListener;
import io.github.atengk.job.core.spi.ScheduleWakeupNotifier;
import io.github.atengk.job.core.spi.TraceContextProvider;
import io.github.atengk.job.core.spi.TransactionHookRegistry;
import io.github.atengk.job.core.store.DefinitionRevisionStore;
import io.github.atengk.job.core.store.ExclusionCalendarStore;
import io.github.atengk.job.core.store.JobDefinitionStore;
import io.github.atengk.job.core.store.JobExecutionStore;
import io.github.atengk.job.core.store.WorkerNodeStore;
import io.github.atengk.job.core.store.WorkflowDefinitionStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Clock;
import java.time.ZoneId;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * {@link JobClient} 的默认实现，封装 UUIDv7 生成、参数快照序列化、热冷双表入队与唤醒通知。
 *
 * @author Ateng
 * @since 2026-12-27
 */
final class DefaultJobClient implements JobClient {

    private static final Logger log = LoggerFactory.getLogger(DefaultJobClient.class);

    private final Clock clock;
    private final UuidV7Generator idGenerator;
    private final JobDefinitionStore definitionStore;
    private final JobExecutionStore executionStore;
    private final JobLogStore logStore;
    private final ScheduleWakeupNotifier wakeupNotifier;
    private final JobJsonCodec jsonCodec;
    private final TransactionHookRegistry transactionHookRegistry;
    private final WorkerNodeStore workerNodeStore;
    private final ExclusionCalendarStore calendarStore;
    private final DefinitionRevisionStore revisionStore;
    private final TraceContextProvider traceContextProvider;
    private final JobObservationListener observationListener;
    private final ExecutionEventSink eventSink;
    private final JobDefinitionLifecycleCoordinator definitionCoordinator;
    private final ExclusionCalendarLifecycleCoordinator calendarCoordinator;

    DefaultJobClient(Clock clock,
                     UuidV7Generator idGenerator,
                     JobDefinitionStore definitionStore,
                     JobExecutionStore executionStore,
                     JobLogStore logStore,
                     ScheduleWakeupNotifier wakeupNotifier,
                     TransactionHookRegistry transactionHookRegistry,
                     WorkerNodeStore workerNodeStore,
                     JobJsonCodec jsonCodec) {
        this(clock, idGenerator, definitionStore, executionStore, logStore, wakeupNotifier,
                transactionHookRegistry, workerNodeStore, ExclusionCalendarStore.noop(),
                DefinitionRevisionStore.noop(), jsonCodec,
                TraceContextProvider.noop(), JobObservationListener.noop(), ExecutionEventSink.noop());
    }

    DefaultJobClient(Clock clock,
                     UuidV7Generator idGenerator,
                     JobDefinitionStore definitionStore,
                     JobExecutionStore executionStore,
                     JobLogStore logStore,
                     ScheduleWakeupNotifier wakeupNotifier,
                     TransactionHookRegistry transactionHookRegistry,
                     WorkerNodeStore workerNodeStore,
                     JobJsonCodec jsonCodec,
                     TraceContextProvider traceContextProvider,
                     JobObservationListener observationListener) {
        this(clock, idGenerator, definitionStore, executionStore, logStore, wakeupNotifier,
                transactionHookRegistry, workerNodeStore, ExclusionCalendarStore.noop(),
                DefinitionRevisionStore.noop(), jsonCodec,
                traceContextProvider, observationListener, ExecutionEventSink.noop());
    }

    DefaultJobClient(Clock clock,
                     UuidV7Generator idGenerator,
                     JobDefinitionStore definitionStore,
                     JobExecutionStore executionStore,
                     JobLogStore logStore,
                     ScheduleWakeupNotifier wakeupNotifier,
                     TransactionHookRegistry transactionHookRegistry,
                     WorkerNodeStore workerNodeStore,
                     ExclusionCalendarStore calendarStore,
                     JobJsonCodec jsonCodec,
                     TraceContextProvider traceContextProvider,
                     JobObservationListener observationListener,
                     ExecutionEventSink eventSink) {
        this(clock, idGenerator, definitionStore, executionStore, logStore, wakeupNotifier,
                transactionHookRegistry, workerNodeStore, calendarStore,
                DefinitionRevisionStore.noop(), jsonCodec,
                traceContextProvider, observationListener, eventSink);
    }

    DefaultJobClient(Clock clock,
                     UuidV7Generator idGenerator,
                     JobDefinitionStore definitionStore,
                     JobExecutionStore executionStore,
                     JobLogStore logStore,
                     ScheduleWakeupNotifier wakeupNotifier,
                     TransactionHookRegistry transactionHookRegistry,
                     WorkerNodeStore workerNodeStore,
                     ExclusionCalendarStore calendarStore,
                     DefinitionRevisionStore revisionStore,
                     JobJsonCodec jsonCodec,
                     TraceContextProvider traceContextProvider,
                     JobObservationListener observationListener,
                     ExecutionEventSink eventSink) {
        this(clock, idGenerator, definitionStore, executionStore, logStore, wakeupNotifier,
                transactionHookRegistry, workerNodeStore, calendarStore, revisionStore,
                WorkflowDefinitionStore.noop(), jsonCodec, traceContextProvider, observationListener, eventSink);
    }

    DefaultJobClient(Clock clock,
                     UuidV7Generator idGenerator,
                     JobDefinitionStore definitionStore,
                     JobExecutionStore executionStore,
                     JobLogStore logStore,
                     ScheduleWakeupNotifier wakeupNotifier,
                     TransactionHookRegistry transactionHookRegistry,
                     WorkerNodeStore workerNodeStore,
                     ExclusionCalendarStore calendarStore,
                     DefinitionRevisionStore revisionStore,
                     WorkflowDefinitionStore workflowStore,
                     JobJsonCodec jsonCodec,
                     TraceContextProvider traceContextProvider,
                     JobObservationListener observationListener,
                     ExecutionEventSink eventSink) {
        this.clock = Objects.requireNonNull(clock, "clock 不能为空");
        this.idGenerator = Objects.requireNonNull(idGenerator, "idGenerator 不能为空");
        this.definitionStore = Objects.requireNonNull(definitionStore, "definitionStore 不能为空");
        this.executionStore = Objects.requireNonNull(executionStore, "executionStore 不能为空");
        this.logStore = Objects.requireNonNull(logStore, "logStore 不能为空");
        this.wakeupNotifier = Objects.requireNonNull(wakeupNotifier, "wakeupNotifier 不能为空");
        this.transactionHookRegistry = Objects.requireNonNull(
                transactionHookRegistry, "transactionHookRegistry 不能为空");
        this.workerNodeStore = Objects.requireNonNull(workerNodeStore, "workerNodeStore 不能为空");
        this.calendarStore = calendarStore != null ? calendarStore : ExclusionCalendarStore.noop();
        this.revisionStore = revisionStore != null ? revisionStore : DefinitionRevisionStore.noop();
        WorkflowDefinitionStore effectiveWorkflowStore = workflowStore != null
                ? workflowStore
                : WorkflowDefinitionStore.noop();
        this.jsonCodec = Objects.requireNonNull(jsonCodec, "jsonCodec 不能为空");
        this.traceContextProvider = traceContextProvider != null ? traceContextProvider : TraceContextProvider.noop();
        this.observationListener = observationListener != null ? observationListener : JobObservationListener.noop();
        this.eventSink = eventSink != null ? eventSink : ExecutionEventSink.noop();
        TriggerScheduleCalculator scheduleCalculator = new TriggerScheduleCalculator(this.jsonCodec);
        this.definitionCoordinator = new JobDefinitionLifecycleCoordinator(
                this.clock,
                this.idGenerator,
                this.definitionStore,
                this.calendarStore,
                this.revisionStore,
                effectiveWorkflowStore,
                this.jsonCodec,
                scheduleCalculator
        );
        this.calendarCoordinator = new ExclusionCalendarLifecycleCoordinator(
                this.clock,
                this.idGenerator,
                this.calendarStore,
                this.definitionStore,
                effectiveWorkflowStore,
                this.jsonCodec,
                scheduleCalculator
        );
    }

    @Override
    public String enqueue(EnqueueRequest request) {
        return enqueueInternal(request, true, null, null).outcome().executionId();
    }

    private PlannedEnqueue enqueueInternal(EnqueueRequest request,
                                           boolean inheritDefaultParamsWhenNull,
                                           String explicitTargetNodeId,
                                           String explicitRootExecutionId) {
        Objects.requireNonNull(request, "request 不能为空");
        JobDefinition definition = definitionStore.findByKey(request.tenantId(), request.definitionKey())
                .orElseThrow(() -> new JobResourceNotFoundException(
                        "未找到目标 JobDefinition: tenantId=" + request.tenantId()
                                + ", definitionKey=" + request.definitionKey()));

        long nowMs = clock.millis();
        long scheduledAt = resolveScheduledAt(request, nowMs);
        String paramsSnapshot;
        if (request.params() instanceof RawJson rawJson) {
            paramsSnapshot = JobInputValidator.validateJsonPayload(
                    jsonCodec, rawJson.json(), "params", JobValidationException.CODE_INVALID_PARAMS_JSON, false);
        } else if (request.params() != null) {
            paramsSnapshot = jsonCodec.toJson(request.params());
            JobInputValidator.requireWithinLength(
                    paramsSnapshot, "params", JobInputValidator.MAX_JSON_PAYLOAD_LENGTH);
        } else if (inheritDefaultParamsWhenNull) {
            paramsSnapshot = definition.defaultParams();
        } else {
            paramsSnapshot = null;
        }
        String traceParent = (request.traceParent() != null && !request.traceParent().isBlank())
                ? request.traceParent()
                : resolveTraceParentQuietly();
        JobInputValidator.requireWithinLength(
                traceParent, "traceParent", JobInputValidator.MAX_TRACE_PARENT_LENGTH);

        String plannedExecutionId = idGenerator.generate();
        boolean broadcastFanOut = explicitTargetNodeId == null
                && definition.executionMode() == ExecutionMode.BROADCAST;
        boolean shardingDispatch = explicitTargetNodeId == null
                && definition.executionMode() == ExecutionMode.SHARDING;
        ExecutionKind initialKind = broadcastFanOut
                ? ExecutionKind.BROADCAST_PARENT
                : (shardingDispatch ? ExecutionKind.SHARD_PARENT : ExecutionKind.STANDARD);
        JobExecution execution = new JobExecution(
                plannedExecutionId,
                definition.tenantId(),
                definition.id(),
                definition.definitionKey(),
                definition.workerGroup(),
                definition.handlerName(),
                request.triggerSource(),
                request.triggeredBy(),
                JobExecutionStatus.PENDING,
                scheduledAt,
                null,
                null,
                1,
                definition.maxRetries(),
                0,
                null,
                false,
                request.bizKey(),
                paramsSnapshot,
                null,
                null,
                null,
                null,
                traceParent,
                explicitTargetNodeId,
                null,
                explicitRootExecutionId,
                nowMs,
                nowMs,
                initialKind
        );

        EnqueueOutcome outcome;
        if (broadcastFanOut) {
            outcome = executionStore.enqueueBroadcast(execution, request.conflictPolicy(), nowMs);
        } else if (shardingDispatch) {
            outcome = executionStore.enqueueSharding(execution, request.conflictPolicy(), nowMs);
        } else {
            outcome = executionStore.enqueue(execution, request.conflictPolicy());
        }
        String workerGroup = definition.workerGroup();
        String tenantId = definition.tenantId();
        String definitionKey = definition.definitionKey();
        boolean wakeupNeeded = outcome.wakeupNeeded();
        List<ExecutionEvent> events = outcome.events();
        // 若处于外部事务内，入队指标、衍生告警事件与唤醒信号严格推迟到事务成功提交后触发，避免回滚导致虚增或误告警
        transactionHookRegistry.afterCommit(() -> {
            try {
                observationListener.onEnqueue(tenantId, definitionKey, workerGroup, wakeupNeeded);
            } catch (Exception e) {
                log.warn("观测监听器 onEnqueue 回调异常: definitionKey={}", definitionKey, e);
            }
            for (ExecutionEvent event : events) {
                try {
                    eventSink.onEvent(event);
                } catch (Exception e) {
                    log.warn("旁路 ExecutionEventSink 发布入队衍生事件异常: type={}, executionId={}",
                            event.type(), event.executionId(), e);
                }
            }
            if (wakeupNeeded) {
                wakeupNotifier.notifyDue(workerGroup);
            }
        });
        return new PlannedEnqueue(plannedExecutionId, outcome);
    }

    private String resolveTraceParentQuietly() {
        try {
            String value = traceContextProvider.currentTraceParent();
            return (value == null || value.isBlank()) ? null : value;
        } catch (Exception e) {
            log.warn("提取当前线程 W3C traceparent 失败，已忽略", e);
            return null;
        }
    }

    @Override
    public CancelResult cancelByBizKey(String tenantId, String definitionKey, String bizKey) {
        String effectiveKey = JobInputValidator.requireNonBlankWithinLength(
                definitionKey, "definitionKey", JobInputValidator.MAX_DEFINITION_KEY_LENGTH);
        String effectiveTenantId = JobInputValidator.defaultOrWithinLength(
                tenantId, TenantScope.DEFAULT_ID, "tenantId", JobInputValidator.MAX_TENANT_ID_LENGTH);
        JobInputValidator.requireWithinLength(bizKey, "bizKey", JobInputValidator.MAX_BIZ_KEY_LENGTH);
        CancelOutcome outcome = executionStore.cancelByBizKeyWithEvents(
                effectiveTenantId, effectiveKey, bizKey, clock.millis());
        publishCancelSideEffects(outcome);
        return outcome.result();
    }

    @Override
    public CancelResult cancelById(String executionId) {
        if (executionId == null || executionId.isBlank()) {
            return CancelResult.NOT_FOUND;
        }
        CancelOutcome outcome = executionStore.cancelByIdWithEvents(executionId, clock.millis());
        publishCancelSideEffects(outcome);
        return outcome.result();
    }

    private void publishCancelSideEffects(CancelOutcome outcome) {
        if (outcome.events().isEmpty() && outcome.wakeupWorkerGroups().isEmpty()) {
            return;
        }
        List<ExecutionEvent> events = outcome.events();
        Set<String> wakeupGroups = outcome.wakeupWorkerGroups();
        // 外部事务内严格推迟到事务成功提交后投递父汇总终态/防风暴告警事件与接力唤醒信号，避免回滚导致误告警
        transactionHookRegistry.afterCommit(() -> {
            for (ExecutionEvent event : events) {
                try {
                    eventSink.onEvent(event);
                } catch (Exception e) {
                    log.warn("旁路 ExecutionEventSink 发布取消衍生事件异常: type={}, executionId={}",
                            event.type(), event.executionId(), e);
                }
            }
            for (String group : wakeupGroups) {
                wakeupNotifier.notifyDue(group);
            }
        });
    }

    private static long resolveScheduledAt(EnqueueRequest request, long nowMs) {
        if (request.scheduledAt() != null) {
            return request.scheduledAt();
        }
        if (request.delay() != null) {
            try {
                return Math.addExact(nowMs, request.delay().toMillis());
            } catch (ArithmeticException ex) {
                throw new IllegalArgumentException("EnqueueRequest.delay 超出时间戳可表示范围: " + request.delay(), ex);
            }
        }
        return nowMs;
    }

    @Override
    public Optional<JobExecution> findExecution(String executionId) {
        return executionStore.findById(executionId);
    }

    @Override
    public boolean isExecutionActive(String executionId) {
        return executionStore.isActive(executionId);
    }

    @Override
    public List<ExecutionLogEntry> queryLogs(String executionId, int attempt, long afterSeq, int limit) {
        return logStore.query(executionId, attempt, afterSeq, limit);
    }

    @Override
    public AutoCloseable tailLogs(String executionId, int lastAttempt, long lastSeq, LogTailListener listener) {
        return logStore.tail(executionId, lastAttempt, lastSeq, listener);
    }

    @Override
    public Optional<JobDefinition> findDefinition(String tenantId, String definitionKey) {
        return definitionStore.findByKey(tenantId, definitionKey);
    }

    @Override
    public JobDefinition createDefinition(CreateJobDefinitionRequest request) {
        return definitionCoordinator.createDefinition(request);
    }

    @Override
    public JobDefinition updateDefinition(UpdateJobDefinitionRequest request) {
        return definitionCoordinator.updateDefinition(request);
    }

    @Override
    public JobDefinition saveOrUpdateDefinition(CreateJobDefinitionRequest request) {
        return definitionCoordinator.saveOrUpdateDefinition(request);
    }

    @Override
    public JobDefinition enableDefinition(String tenantId, String definitionKey, String updatedBy) {
        return definitionCoordinator.setDefinitionEnabled(tenantId, definitionKey, true, updatedBy);
    }

    @Override
    public JobDefinition enableDefinition(String tenantId, String definitionKey, String updatedBy, String reason) {
        return definitionCoordinator.setDefinitionEnabled(tenantId, definitionKey, true, updatedBy, reason);
    }

    @Override
    public JobDefinition disableDefinition(String tenantId, String definitionKey, String updatedBy) {
        return definitionCoordinator.setDefinitionEnabled(tenantId, definitionKey, false, updatedBy);
    }

    @Override
    public JobDefinition disableDefinition(String tenantId, String definitionKey, String updatedBy, String reason) {
        return definitionCoordinator.setDefinitionEnabled(tenantId, definitionKey, false, updatedBy, reason);
    }

    @Override
    public PageResult<DefinitionRevision> queryDefinitionRevisions(String tenantId,
                                                                   String definitionKey,
                                                                   DefinitionRevisionAction action,
                                                                   int page,
                                                                   int size) {
        return definitionCoordinator.queryRevisions(tenantId, definitionKey, action, page, size);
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
        return definitionStore.findByKey(effectiveTenant, effectiveKey)
                .flatMap(def -> revisionStore.findByRevisionNo(def.id(), revisionNo));
    }

    @Override
    public List<DefinitionRevision> listDefinitionRevisions(String tenantId, String definitionKey) {
        return definitionCoordinator.listRevisions(tenantId, definitionKey);
    }

    @Override
    public RollbackDefinitionResult rollbackDefinition(RollbackJobDefinitionRequest request) {
        return definitionCoordinator.rollbackDefinition(request);
    }

    @Override
    public void deleteDefinition(String tenantId, String definitionKey) {
        definitionCoordinator.deleteDefinition(tenantId, definitionKey);
    }

    @Override
    public JobExecution triggerDefinition(TriggerJobRequest request) {
        Objects.requireNonNull(request, "request 不能为空");
        EnqueueRequest.Builder builder = EnqueueRequest.builder(request.definitionKey())
                .tenantId(request.tenantId())
                .triggerSource(TriggerSource.MANUAL)
                .triggeredBy(request.triggeredBy())
                .conflictPolicy(request.conflictPolicy())
                .traceParent(request.traceParent());
        if (request.params() != null) {
            builder.params(request.params());
        }
        if (request.delay() != null) {
            builder.delay(request.delay());
        } else if (request.scheduledAt() != null) {
            builder.scheduledAt(request.scheduledAt());
        }
        if (request.bizKey() != null) {
            builder.bizKey(request.bizKey());
        }
        String executionId = enqueue(builder.build());
        return executionStore.findById(executionId)
                .orElseThrow(() -> new JobResourceNotFoundException("新触发的执行实例未落库: " + executionId));
    }

    @Override
    public JobExecution rerunExecution(RerunJobRequest request) {
        Objects.requireNonNull(request, "request 不能为空");
        JobExecution source = executionStore.findById(request.executionId())
                .orElseThrow(() -> new JobResourceNotFoundException("未找到 JobExecution: " + request.executionId()));
        if (source.executionKind() != null && source.executionKind().isShardingSubExecution()) {
            throw new JobValidationException(
                    JobValidationException.CODE_INVALID_ARGUMENT,
                    "不支持直接对动态切片子执行（" + source.executionKind()
                            + "）调用 rerunExecution；请对所属父汇总执行（SHARD_PARENT）发起重跑: executionId=" + source.id()
            );
        }
        JobDefinition definition = definitionStore.findByKey(source.tenantId(), source.definitionKey())
                .orElseThrow(() -> new JobResourceNotFoundException("未找到 JobDefinition: " + source.definitionKey()));

        // 单子实例定向重跑：沿用原 target_node_id，若目标节点已离线/不存在或未注册目标处理器则明确返回冲突错误 TARGET_NODE_OFFLINE
        String targetedNodeId = source.targetNodeId();
        String targetedRootId = null;
        if (targetedNodeId != null && !targetedNodeId.isBlank()) {
            WorkerNodeInfo targetNode = workerNodeStore.findByNodeId(targetedNodeId)
                    .orElseThrow(() -> new JobConflictException(
                            JobConflictException.CODE_TARGET_NODE_OFFLINE,
                            "目标执行节点已离线或不存在，无法定向重跑: targetNodeId=" + targetedNodeId
                    ));
            boolean eligible = targetNode.status() == WorkerNodeStatus.ONLINE
                    && NodeRole.hasRole(targetNode.rolesMask(), NodeRole.WORKER)
                    && Objects.equals(targetNode.workerGroup(), definition.workerGroup())
                    && targetNode.registeredHandlers().contains(definition.handlerName());
            if (!eligible) {
                throw new JobConflictException(
                        JobConflictException.CODE_TARGET_NODE_OFFLINE,
                        "目标执行节点当前不可执行该任务（节点离线或未注册目标处理器）: targetNodeId=" + targetedNodeId
                );
            }
            targetedRootId = source.rootExecutionId() != null ? source.rootExecutionId() : source.parentExecutionId();
        }

        String requestedBizKey = request.bizKey();
        if (requestedBizKey != null) {
            PageResult<JobExecution> existingByBizKey = executionStore.query(new ExecutionQuery(
                    source.tenantId(), Set.of(), source.definitionKey(), null, null, null,
                    requestedBizKey, null, null, null, 1, 20));
            List<String> candidateIds = existingByBizKey.items().stream().map(JobExecution::id).toList();
            if (!candidateIds.isEmpty() && !executionStore.findActiveIds(candidateIds).isEmpty()) {
                throw new JobConflictException(
                        JobConflictException.CODE_BIZ_KEY_CONFLICT,
                        "同定义下已存在活跃 bizKey 执行实例，请更换 bizKey 或待原实例终态后重跑: " + requestedBizKey
                );
            }
        }

        // 人工重跑始终派生全新不可变 JobExecution（绝不修改原执行记录；留空参数严格沿用原快照，哪怕原快照为 null 也不误填 defaultParams）
        EnqueueRequest.Builder builder = EnqueueRequest.builder(source.definitionKey())
                .tenantId(source.tenantId())
                .triggerSource(TriggerSource.RERUN)
                .triggeredBy(request.triggeredBy())
                .conflictPolicy(BizKeyConflictPolicy.IGNORE_EXISTING)
                .traceParent(request.traceParent());
        if (request.params() != null) {
            builder.params(request.params());
        } else if (source.paramsSnapshot() != null) {
            builder.params(new RawJson(source.paramsSnapshot()));
        }
        if (request.delay() != null) {
            builder.delay(request.delay());
        } else if (request.scheduledAt() != null) {
            builder.scheduledAt(request.scheduledAt());
        }
        if (requestedBizKey != null) {
            builder.bizKey(requestedBizKey);
        }

        PlannedEnqueue planned = enqueueInternal(builder.build(), false, targetedNodeId, targetedRootId);
        String newExecutionId = planned.outcome().executionId();
        // 以本次生成的 plannedExecutionId 精确判重，杜绝同毫秒并发同 bizKey 静默复用既有实例
        if (!newExecutionId.equals(planned.plannedExecutionId()) || newExecutionId.equals(source.id())) {
            throw new JobConflictException(
                    JobConflictException.CODE_BIZ_KEY_CONFLICT,
                    "重跑指定的 bizKey 与并发活跃执行冲突，未派生新实例: " + requestedBizKey
            );
        }
        return executionStore.findById(newExecutionId)
                .orElseThrow(() -> new JobResourceNotFoundException("新重跑的执行实例未落库: " + newExecutionId));
    }

    @Override
    public JobExecution resumeShardingExecution(ResumeShardingRequest request) {
        Objects.requireNonNull(request, "request 不能为空");
        JobExecution source = executionStore.findById(request.parentExecutionId())
                .orElseThrow(() -> new JobResourceNotFoundException(
                        "未找到 JobExecution: " + request.parentExecutionId()));
        if (source.executionKind() != ExecutionKind.SHARD_PARENT) {
            throw new JobValidationException(
                    JobValidationException.CODE_INVALID_ARGUMENT,
                    "仅支持对动态切片父汇总实例（SHARD_PARENT）执行续跑失败分片，当前类型: " + source.executionKind()
            );
        }
        JobDefinition definition = definitionStore.findByKey(source.tenantId(), source.definitionKey())
                .orElseThrow(() -> new JobResourceNotFoundException(
                        "未找到 JobDefinition: " + source.definitionKey()));
        if (definition.executionMode() != ExecutionMode.SHARDING) {
            throw new JobConflictException(
                    JobConflictException.CODE_SHARDING_NOT_RESUMABLE,
                    "目标 JobDefinition 当前执行模式为 " + definition.executionMode()
                            + "，不再属于 SHARDING 模式，无法续跑失败分片: " + definition.definitionKey()
            );
        }

        long nowMs = clock.millis();
        long scheduledAt = resolveResumeScheduledAt(request, nowMs);
        String traceParent = (request.traceParent() != null && !request.traceParent().isBlank())
                ? request.traceParent()
                : resolveTraceParentQuietly();
        JobInputValidator.requireWithinLength(
                traceParent, "traceParent", JobInputValidator.MAX_TRACE_PARENT_LENGTH);

        String newParentId = idGenerator.generate();
        JobExecution newParentTemplate = new JobExecution(
                newParentId,
                definition.tenantId(),
                definition.id(),
                definition.definitionKey(),
                definition.workerGroup(),
                definition.handlerName(),
                TriggerSource.RERUN,
                request.triggeredBy(),
                JobExecutionStatus.PENDING,
                scheduledAt,
                null,
                null,
                1,
                definition.maxRetries(),
                0,
                null,
                false,
                request.bizKey(),
                source.paramsSnapshot(),
                null,
                null,
                null,
                null,
                traceParent,
                null,
                null,
                null,
                nowMs,
                nowMs,
                ExecutionKind.SHARD_PARENT,
                null,
                null,
                source.shardTotal(),
                null,
                source.id(),
                null
        );

        EnqueueOutcome outcome = executionStore.resumeShardingExecution(source.id(), newParentTemplate, nowMs);
        String workerGroup = definition.workerGroup();
        String tenantId = definition.tenantId();
        String definitionKey = definition.definitionKey();
        boolean wakeupNeeded = outcome.wakeupNeeded();
        List<ExecutionEvent> events = outcome.events();
        transactionHookRegistry.afterCommit(() -> {
            try {
                observationListener.onEnqueue(tenantId, definitionKey, workerGroup, wakeupNeeded);
            } catch (Exception e) {
                log.warn("观测监听器 onEnqueue 回调异常: definitionKey={}", definitionKey, e);
            }
            for (ExecutionEvent event : events) {
                try {
                    eventSink.onEvent(event);
                } catch (Exception e) {
                    log.warn("旁路 ExecutionEventSink 发布续跑衍生事件异常: type={}, executionId={}",
                            event.type(), event.executionId(), e);
                }
            }
            if (wakeupNeeded) {
                wakeupNotifier.notifyDue(workerGroup);
            }
        });
        return executionStore.findById(outcome.executionId())
                .orElseThrow(() -> new JobResourceNotFoundException("新续跑的父汇总执行实例未落库: " + outcome.executionId()));
    }

    @Override
    public ShardExecutionPage findShardExecutions(ShardExecutionQuery query) {
        Objects.requireNonNull(query, "query 不能为空");
        JobExecution parent = executionStore.findById(query.parentExecutionId())
                .orElseThrow(() -> new JobResourceNotFoundException(
                        "未找到 JobExecution: " + query.parentExecutionId()));
        if (parent.executionKind() != ExecutionKind.SHARD_PARENT) {
            throw new JobValidationException(
                    JobValidationException.CODE_INVALID_ARGUMENT,
                    "目标执行实例不是动态切片父汇总实例（SHARD_PARENT）: executionId=" + parent.id()
                            + ", executionKind=" + parent.executionKind()
            );
        }
        ShardSummaryStats summary = executionStore.getShardSummary(parent.id());
        PageResult<JobExecution> page = executionStore.queryShardExecutions(query);
        return ShardExecutionPage.of(parent, summary, page);
    }

    private static long resolveResumeScheduledAt(ResumeShardingRequest request, long nowMs) {
        if (request.scheduledAt() != null) {
            return request.scheduledAt();
        }
        if (request.delay() != null) {
            try {
                return Math.addExact(nowMs, request.delay().toMillis());
            } catch (ArithmeticException ex) {
                throw new JobValidationException(
                        JobValidationException.CODE_INVALID_ARGUMENT,
                        "ResumeShardingRequest.delay 超出时间戳可表示范围: " + request.delay(), ex);
            }
        }
        return nowMs;
    }

    @Override
    public CronPreviewResult previewCron(String expression, ZoneId zoneId, int count, Long fromMs) {
        return definitionCoordinator.previewCron(expression, zoneId, count, fromMs);
    }

    @Override
    public CronPreviewResult previewCron(String expression, String zoneId, int count, Long fromMs) {
        return definitionCoordinator.previewCron(expression, zoneId, count, fromMs);
    }

    @Override
    public CronPreviewResult previewCron(String tenantId,
                                         String expression,
                                         String zoneId,
                                         int count,
                                         Long fromMs,
                                         String calendarKey) {
        return definitionCoordinator.previewCron(tenantId, expression, zoneId, count, fromMs, calendarKey);
    }

    @Override
    public ExclusionCalendar createCalendar(CreateExclusionCalendarRequest request) {
        return calendarCoordinator.createCalendar(request);
    }

    @Override
    public ExclusionCalendar updateCalendar(UpdateExclusionCalendarRequest request) {
        return calendarCoordinator.updateCalendar(request);
    }

    @Override
    public ExclusionCalendar saveOrUpdateCalendar(CreateExclusionCalendarRequest request) {
        return calendarCoordinator.saveOrUpdateCalendar(request).calendar();
    }

    @Override
    public void deleteCalendar(String tenantId, String calendarKey) {
        calendarCoordinator.deleteCalendar(tenantId, calendarKey);
    }

    @Override
    public Optional<ExclusionCalendar> findCalendar(String tenantId, String calendarKey) {
        return calendarStore.findByKey(tenantId, calendarKey);
    }

    @Override
    public Optional<ExclusionCalendar> resolveCalendar(String tenantId, String calendarKey) {
        return calendarStore.resolveForTenant(tenantId, calendarKey);
    }

    @Override
    public List<ExclusionCalendar> listCalendars(String tenantId, boolean includeGlobal) {
        return calendarStore.findAllByTenant(tenantId, includeGlobal);
    }

    private record PlannedEnqueue(String plannedExecutionId, EnqueueOutcome outcome) {
    }

    @Override
    public List<JobExecution> findExecutionsByDefinition(String tenantId, String definitionKey, int limit) {
        return executionStore.findByDefinition(tenantId, definitionKey, limit);
    }

    @Override
    public List<JobExecution> findChildExecutions(String parentExecutionId) {
        return executionStore.findChildrenByParentId(parentExecutionId);
    }

    @Override
    public Optional<WorkerNodeInfo> findWorkerNode(String nodeId) {
        return workerNodeStore.findByNodeId(nodeId);
    }

    @Override
    public List<WorkerNodeInfo> listWorkerNodes() {
        return workerNodeStore.findAll();
    }

    @Override
    public List<JobDefinition> listDefinitions(String tenantId) {
        return definitionStore.findAllByTenant(tenantId);
    }

    @Override
    public List<JobDefinition> listAllDefinitions() {
        return definitionStore.findAll();
    }
}
