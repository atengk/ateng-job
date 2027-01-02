package io.github.atengk.job.engine;

import io.github.atengk.job.core.calendar.ExclusionCalendarEvaluator;
import io.github.atengk.job.core.client.JobClient;
import io.github.atengk.job.core.client.WorkflowClient;
import io.github.atengk.job.core.exception.JobValidationException;
import io.github.atengk.job.core.exception.NonRetryableJobException;
import io.github.atengk.job.core.exception.TransportException;
import io.github.atengk.job.core.handler.JobContext;
import io.github.atengk.job.core.handler.JobHandler;
import io.github.atengk.job.core.handler.JobHandlerRegistry;
import io.github.atengk.job.core.handler.ShardReduceContext;
import io.github.atengk.job.core.handler.ShardTaskContext;
import io.github.atengk.job.core.handler.ShardingJobHandler;
import io.github.atengk.job.core.id.UuidV7Generator;
import io.github.atengk.job.core.model.AdvanceScheduleResult;
import io.github.atengk.job.core.model.BroadcastDispatchResult;
import io.github.atengk.job.core.model.ClaimedExecution;
import io.github.atengk.job.core.model.CompleteResult;
import io.github.atengk.job.core.model.ConditionExpressionType;
import io.github.atengk.job.core.model.DefinitionSource;
import io.github.atengk.job.core.model.DueWorkerGroupSummary;
import io.github.atengk.job.core.model.ExclusionCalendar;
import io.github.atengk.job.core.model.ExecutionCompletion;
import io.github.atengk.job.core.model.ExecutionEvent;
import io.github.atengk.job.core.model.ExecutionEventType;
import io.github.atengk.job.core.model.ExecutionKind;
import io.github.atengk.job.core.model.ExecutionLogEntry;
import io.github.atengk.job.core.model.ExecutionRetryRequest;
import io.github.atengk.job.core.model.HandlerRegistration;
import io.github.atengk.job.core.model.HeartbeatRequest;
import io.github.atengk.job.core.model.HeartbeatResponse;
import io.github.atengk.job.core.model.JobDefinition;
import io.github.atengk.job.core.model.JobExecution;
import io.github.atengk.job.core.model.JobExecutionStatus;
import io.github.atengk.job.core.model.JobInputValidator;
import io.github.atengk.job.core.model.JobResult;
import io.github.atengk.job.core.model.LeaseSweepResult;
import io.github.atengk.job.core.model.LogLevel;
import io.github.atengk.job.core.model.NodeRole;
import io.github.atengk.job.core.model.RetentionCleanupResult;
import io.github.atengk.job.core.model.ShardDispatchItem;
import io.github.atengk.job.core.model.ShardDispatchRequest;
import io.github.atengk.job.core.model.ShardDispatchResult;
import io.github.atengk.job.core.model.ShardMapMetadata;
import io.github.atengk.job.core.model.ShardSummaryStats;
import io.github.atengk.job.core.model.ShardingDefaults;
import io.github.atengk.job.core.model.ShardingDispatchResult;
import io.github.atengk.job.core.model.TriggerSource;
import io.github.atengk.job.core.model.WorkerNodeHeartbeat;
import io.github.atengk.job.core.model.WorkflowAdvanceResult;
import io.github.atengk.job.core.model.WorkflowDag;
import io.github.atengk.job.core.model.WorkflowDagNode;
import io.github.atengk.job.core.model.WorkflowDefinition;
import io.github.atengk.job.core.model.WorkflowNodeRun;
import io.github.atengk.job.core.model.WorkflowNodeRunStatus;
import io.github.atengk.job.core.model.WorkflowRun;
import io.github.atengk.job.core.model.WorkflowRunCleanupBatch;
import io.github.atengk.job.core.model.WorkflowRunStatus;
import io.github.atengk.job.core.model.WorkflowScheduleAdvanceResult;
import io.github.atengk.job.core.schedule.JobDefinitionLifecycleCoordinator;
import io.github.atengk.job.core.schedule.RetryBackoffCalculator;
import io.github.atengk.job.core.schedule.TriggerScheduleCalculator;
import io.github.atengk.job.core.spi.ExecutionEventSink;
import io.github.atengk.job.core.spi.ExecutionTransport;
import io.github.atengk.job.core.spi.InMemoryScheduleWakeupNotifier;
import io.github.atengk.job.core.spi.JobJsonCodec;
import io.github.atengk.job.core.spi.JobLogStore;
import io.github.atengk.job.core.spi.JobObservationListener;
import io.github.atengk.job.core.spi.JobSchemaGenerator;
import io.github.atengk.job.core.spi.ScheduleWakeupNotifier;
import io.github.atengk.job.core.spi.SearchableJobLogStore;
import io.github.atengk.job.core.spi.TraceContextProvider;
import io.github.atengk.job.core.spi.TransactionHookRegistry;
import io.github.atengk.job.core.spi.WorkflowConditionEvaluator;
import io.github.atengk.job.core.store.DefinitionRevisionStore;
import io.github.atengk.job.core.store.ExclusionCalendarStore;
import io.github.atengk.job.core.store.JobDefinitionStore;
import io.github.atengk.job.core.store.JobExecutionStore;
import io.github.atengk.job.core.store.RetentionStore;
import io.github.atengk.job.core.store.WorkerNodeStore;
import io.github.atengk.job.core.store.WorkflowDefinitionStore;
import io.github.atengk.job.core.store.WorkflowRevisionStore;
import io.github.atengk.job.core.store.WorkflowRunStore;
import io.github.atengk.job.core.workflow.WorkflowDagExecutionPlanner;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

/**
 * {@code ateng-job} 纯 Java 调度与 Pull 执行引擎核心入口（接缝 1 主界面）。
 *
 * <p>严格通过 {@link ExecutionTransport}、{@link ScheduleWakeupNotifier}、{@link JobLogStore}
 * 与 {@link ExecutionEventSink} 四大插件接缝协作，不依赖任何具体数据库方言或 Spring 框架。
 * 全程采用 {@link ReentrantLock} + {@link Condition} 驱动自适应退避拉取循环，并以
 * {@link Semaphore} 执行并发槽位背压控制，原生兼容 JDK 21/25 虚拟线程。</p>
 *
 * @author Ateng
 * @since 2026-12-27
 */
public final class JobEngine implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(JobEngine.class);
    private static final String EXECUTION_LOGGER_PREFIX = "io.github.atengk.job.engine.execution.";
    private static final long TIMEOUT_WATCHDOG_TICK_MS = 100L;
    private static final long AUXILIARY_LOOP_SHUTDOWN_GRACE_MS = 2_000L;
    private static final long LONG_POLL_PULL_JOIN_GRACE_MS = 200L;
    private static final long STALE_DUE_REWAKE_INTERVAL_MS = 10_000L;
    private static final long REMOTE_REGISTER_NON_RETRYABLE_MAX_BACKOFF_MS = 300_000L;
    private static final int MAX_TRACKED_DUE_GROUPS = 10_000;
    private static final int MIN_DUE_GROUP_SCAN_LIMIT = 256;

    private final Clock clock;
    private final JobEngineConfig config;
    private final UuidV7Generator idGenerator;
    private final JobHandlerRegistry handlerRegistry;
    private final JobDefinitionStore definitionStore;
    private final JobExecutionStore executionStore;
    private final JobLogStore logStore;
    private final WorkerNodeStore workerNodeStore;
    private final RetentionStore retentionStore;
    private final ExclusionCalendarStore calendarStore;
    private final DefinitionRevisionStore definitionRevisionStore;
    private final WorkflowDefinitionStore workflowDefinitionStore;
    private final WorkflowRevisionStore workflowRevisionStore;
    private final WorkflowRunStore workflowRunStore;
    private final List<WorkflowConditionEvaluator> workflowConditionEvaluators;
    private final ExecutionTransport executionTransport;
    private final ScheduleWakeupNotifier wakeupNotifier;
    private final ExecutionEventSink eventSink;
    private final JobJsonCodec jsonCodec;
    private final JobSchemaGenerator schemaGenerator;
    private final JobObservationListener observationListener;
    private final TraceContextProvider traceContextProvider;
    private final TriggerScheduleCalculator scheduleCalculator;
    private final JobDefinitionLifecycleCoordinator definitionCoordinator;
    private final boolean pureRemoteWorkerMode;
    private final JobClient jobClient;
    private final WorkflowClient workflowClient;
    private final String hostName;
    private final String ipAddress;

    private final Semaphore concurrencySlots;
    private final ConcurrentHashMap<String, InFlightExecution> inFlightExecutions = new ConcurrentHashMap<>();
    private final ReentrantLock loopLock = new ReentrantLock();
    private final Condition wakeupCondition = loopLock.newCondition();
    private final ReentrantLock schedulerLock = new ReentrantLock();
    private final Condition schedulerStopCondition = schedulerLock.newCondition();
    private final ReentrantLock heartbeatLock = new ReentrantLock();
    private final Condition heartbeatStopCondition = heartbeatLock.newCondition();
    private final ReentrantLock logFlushLock = new ReentrantLock();
    private final Condition logFlushStopCondition = logFlushLock.newCondition();
    private final ReentrantLock dueWakeupLock = new ReentrantLock();
    private final Map<String, DueGroupWakeupState> dueGroupWakeupStates = new LinkedHashMap<>();
    private final AtomicBoolean started = new AtomicBoolean(false);
    private final AtomicBoolean running = new AtomicBoolean(false);
    private final AtomicBoolean auxiliaryLoopsRunning = new AtomicBoolean(false);
    private final AtomicBoolean flushingPendingRemoteRegistrations = new AtomicBoolean(false);
    private final ConcurrentHashMap<String, PendingRemoteRegistration> pendingRemoteRegistrations = new ConcurrentHashMap<>();
    private final List<AutoCloseable> subscriptions = new ArrayList<>();

    private volatile boolean wakeupPending = false;
    private volatile long startedAtMs = 0L;
    private volatile VirtualThreadExecutors.WorkerExecutorHandle workerHandle;
    private volatile Thread pullLoopThread;
    private volatile Thread schedulerLoopThread;
    private volatile Thread heartbeatLoopThread;
    private volatile Thread logFlushLoopThread;

    private JobEngine(Builder builder) {
        this.clock = Objects.requireNonNull(builder.clock, "clock 不能为空");
        this.config = Objects.requireNonNull(builder.config, "config 不能为空");
        this.idGenerator = new UuidV7Generator(clock);
        this.handlerRegistry = builder.handlerRegistry;
        // 仅当严格处于纯 Worker 角色且未提供任何本地数据库 Store 时，进入零 DB 依赖纯远程 Worker 模式
        boolean workerOnlyRoles = config.workerEnabled() && !config.schedulerEnabled() && !config.consoleEnabled();
        boolean allLocalStoresAbsent = builder.definitionStore == null
                && builder.executionStore == null
                && builder.logStore == null;
        this.pureRemoteWorkerMode = workerOnlyRoles && allLocalStoresAbsent;
        if (this.pureRemoteWorkerMode) {
            this.definitionStore = null;
            this.executionStore = null;
            this.logStore = null;
        } else {
            this.definitionStore = Objects.requireNonNull(builder.definitionStore, "definitionStore 不能为空");
            this.executionStore = Objects.requireNonNull(builder.executionStore, "executionStore 不能为空");
            this.logStore = Objects.requireNonNull(builder.logStore, "logStore 不能为空");
        }
        this.workerNodeStore = builder.workerNodeStore != null ? builder.workerNodeStore : WorkerNodeStore.noop();
        this.retentionStore = builder.retentionStore != null ? builder.retentionStore : RetentionStore.noop();
        this.calendarStore = builder.calendarStore != null ? builder.calendarStore : ExclusionCalendarStore.noop();
        this.definitionRevisionStore = builder.definitionRevisionStore != null
                ? builder.definitionRevisionStore
                : DefinitionRevisionStore.noop();
        this.workflowDefinitionStore = builder.workflowDefinitionStore != null
                ? builder.workflowDefinitionStore
                : WorkflowDefinitionStore.noop();
        this.workflowRevisionStore = builder.workflowRevisionStore != null
                ? builder.workflowRevisionStore
                : WorkflowRevisionStore.noop();
        this.workflowRunStore = builder.workflowRunStore != null
                ? builder.workflowRunStore
                : WorkflowRunStore.noop();
        this.workflowConditionEvaluators = List.copyOf(builder.workflowConditionEvaluators);
        this.executionTransport = Objects.requireNonNull(builder.executionTransport, "executionTransport 不能为空");
        this.wakeupNotifier = Objects.requireNonNull(builder.wakeupNotifier, "wakeupNotifier 不能为空");
        this.eventSink = builder.eventSink != null ? builder.eventSink : ExecutionEventSink.noop();
        this.jsonCodec = Objects.requireNonNull(builder.jsonCodec, "jsonCodec 不能为空");
        this.schemaGenerator = builder.schemaGenerator != null
                ? builder.schemaGenerator
                : JobSchemaGenerator.reflectionFallback();
        this.observationListener = builder.observationListener != null
                ? builder.observationListener
                : JobObservationListener.noop();
        this.traceContextProvider = builder.traceContextProvider != null
                ? builder.traceContextProvider
                : TraceContextProvider.noop();
        this.scheduleCalculator = new TriggerScheduleCalculator(jsonCodec);
        this.definitionCoordinator = this.pureRemoteWorkerMode
                ? null
                : new JobDefinitionLifecycleCoordinator(
                        clock, idGenerator, definitionStore, calendarStore,
                        definitionRevisionStore, workflowDefinitionStore, jsonCodec, scheduleCalculator);
        this.concurrencySlots = new Semaphore(config.maxConcurrency());
        String[] localHost = resolveLocalHost();
        this.hostName = localHost[0];
        this.ipAddress = localHost[1];
        TransactionHookRegistry effectiveTxHooks = builder.transactionHookRegistry != null
                ? builder.transactionHookRegistry
                : TransactionHookRegistry.immediate();
        if (builder.jobClient != null) {
            this.jobClient = builder.jobClient;
        } else if (!this.pureRemoteWorkerMode) {
            this.jobClient = new DefaultJobClient(
                    clock,
                    idGenerator,
                    definitionStore,
                    executionStore,
                    logStore,
                    wakeupNotifier,
                    effectiveTxHooks,
                    workerNodeStore,
                    calendarStore,
                    definitionRevisionStore,
                    workflowDefinitionStore,
                    jsonCodec,
                    traceContextProvider,
                    observationListener,
                    eventSink);
        } else {
            this.jobClient = null;
        }
        if (builder.workflowClient != null) {
            this.workflowClient = builder.workflowClient;
        } else if (!this.pureRemoteWorkerMode) {
            this.workflowClient = new DefaultWorkflowClient(
                    clock,
                    idGenerator,
                    workflowDefinitionStore,
                    workflowRevisionStore,
                    workflowRunStore,
                    definitionStore,
                    calendarStore,
                    wakeupNotifier,
                    effectiveTxHooks,
                    eventSink,
                    jsonCodec,
                    config.workflowMaxNodes(),
                    this.workflowConditionEvaluators);
        } else {
            this.workflowClient = null;
        }
    }

    /**
     * 在引擎启动前注册一个 {@link JobHandler}（便于 Spring {@code SmartLifecycle} 等阶段避开循环依赖延迟扫描）。
     *
     * @param handler 待注册处理器
     */
    public void registerHandler(JobHandler<?> handler) {
        if (started.get()) {
            throw new IllegalStateException("JobEngine 已启动，不允许继续注册 JobHandler: " + handler.name());
        }
        handlerRegistry.register(handler);
    }

    public static Builder builder() {
        return new Builder();
    }

    /**
     * 启动引擎：自动发现并按 DB-Wins 建档 {@link JobHandler}，订阅唤醒信号并启动 Pull 循环。
     *
     * <p>任意初始化阶段抛出异常时自动清理已创建的订阅与执行器并复位 {@code started}/{@code running} 状态位，
     * 避免失败后引擎永久卡在不可重启的半启动态。</p>
     */
    public void start() {
        if (!started.compareAndSet(false, true)) {
            return;
        }
        try {
            this.startedAtMs = clock.millis();

            // 1. 首次发现本地 JobHandler 并以 DB-Wins 策略建档；保留但告警数据库中未注册本地处理器的孤儿定义
            registerDefinitionsIfAbsent();
            warnUnregisteredDefinitions();

            running.set(true);
            auxiliaryLoopsRunning.set(true);

            // 2. 按正交开关启动 Pull 执行器与唤醒订阅
            if (config.workerEnabled()) {
                this.workerHandle = VirtualThreadExecutors.createWorkerExecutor(
                        config.virtualThreads(), "ateng-job-worker-" + config.nodeId());
                for (String group : activeWorkerGroups()) {
                    subscriptions.add(wakeupNotifier.subscribe(group, this::signalWakeup));
                }
                this.pullLoopThread = new Thread(this::runPullLoop, "ateng-job-pull-" + config.nodeId());
                this.pullLoopThread.setDaemon(true);
                this.pullLoopThread.start();
                this.logFlushLoopThread = new Thread(this::runLogFlushLoop, "ateng-job-log-flush-" + config.nodeId());
                this.logFlushLoopThread.setDaemon(true);
                this.logFlushLoopThread.start();
            }

            // 3. 按正交开关启动 Active-Active 周期调度扫描与租约/节点离线巡检线程
            if (config.schedulerEnabled()) {
                this.schedulerLoopThread = new Thread(this::runSchedulerLoop, "ateng-job-sched-" + config.nodeId());
                this.schedulerLoopThread.setDaemon(true);
                this.schedulerLoopThread.start();
            }

            // 4. 节点具备任意角色时立即上报上线心跳（连通即顺带补偿尚未建档的远程工作组），并启动周期心跳与硬超时看门狗线程
            if (hasAnyNodeRole()) {
                if (sendNodeHeartbeatOnceQuietly() && !pendingRemoteRegistrations.isEmpty()) {
                    flushPendingRemoteRegistrationsOnce();
                }
                this.heartbeatLoopThread = new Thread(this::runHeartbeatLoop, "ateng-job-hb-" + config.nodeId());
                this.heartbeatLoopThread.setDaemon(true);
                this.heartbeatLoopThread.start();
            }
        } catch (Throwable ex) {
            rollbackFailedStart();
            throw ex;
        }
    }

    /**
     * 返回纯远程 Worker 模式下尚未成功上报中心建档的 {@code WorkerGroup} 名称集合（只读有序快照）。
     *
     * <p>用于启动诊断摘要展示、运行态健康观测与单测验证；当全部工作组已完成建档或处于嵌入式模式时返回空集合。</p>
     */
    public Set<String> pendingRemoteRegistrationGroups() {
        if (pendingRemoteRegistrations.isEmpty()) {
            return Set.of();
        }
        return Collections.unmodifiableSet(new TreeSet<>(pendingRemoteRegistrations.keySet()));
    }

    /**
     * 立即尝试向中心补偿上报尚未建档的纯远程 {@code JobHandler} 元数据（按 {@code WorkerGroup} 粒度独立结算）。
     *
     * <p>单组成功后立刻从待补报集合移除；对远端确定性拒绝（如 401/403）按指数退避节拍限频重试与告警，
     * 避免高频打爆中心或日志；停机排空阶段（{@code running=false}）自动短路跳过。</p>
     *
     * @return 本轮成功补偿建档的 {@code WorkerGroup} 数量
     */
    public int flushPendingRemoteRegistrationsOnce() {
        if (!pureRemoteWorkerMode || !running.get() || pendingRemoteRegistrations.isEmpty()) {
            return 0;
        }
        if (!flushingPendingRemoteRegistrations.compareAndSet(false, true)) {
            return 0;
        }
        int succeededGroups = 0;
        try {
            long baseBackoffMs = Math.max(1L, config.heartbeatInterval().toMillis());
            for (PendingRemoteRegistration pending : List.copyOf(pendingRemoteRegistrations.values())) {
                if (!running.get() || Thread.currentThread().isInterrupted()) {
                    break;
                }
                long nowMs = clock.millis();
                if (!pending.isDueForRetry(nowMs)) {
                    continue;
                }
                try {
                    executionTransport.registerHandlers(config.nodeId(), pending.workerGroup, pending.registrations);
                    pendingRemoteRegistrations.remove(pending.workerGroup, pending);
                    succeededGroups++;
                    log.info("ateng-job 纯远程 Worker 后台补偿上报 JobHandler 元数据成功: nodeId={}, workerGroup={}, handlerCount={}",
                            config.nodeId(), pending.workerGroup, pending.registrations.size());
                } catch (RuntimeException ex) {
                    if (Thread.currentThread().isInterrupted()) {
                        break;
                    }
                    recordRemoteRegistrationFailure(pending, nowMs, baseBackoffMs, ex, false);
                }
            }
            return succeededGroups;
        } finally {
            flushingPendingRemoteRegistrations.set(false);
        }
    }

    /**
     * 立即执行一轮本节点在途活跃租约批量续期心跳，同步处理协作式取消信号与失权租约。
     *
     * @return 取消集合与失权集合
     */
    public HeartbeatResponse sendExecutionHeartbeatOnce() {
        List<HeartbeatRequest.ExecutionLeaseRef> activeRefs = new ArrayList<>();
        for (InFlightExecution inFlight : inFlightExecutions.values()) {
            if (!inFlight.leaseRenewalStopped.get() && !inFlight.leaseLost.get()) {
                activeRefs.add(new HeartbeatRequest.ExecutionLeaseRef(
                        inFlight.execution.id(), inFlight.execution.attempt()));
            }
        }
        if (activeRefs.isEmpty()) {
            return HeartbeatResponse.empty();
        }
        long hbNowMs = clock.millis();
        long renewUntil = saturatedAdd(hbNowMs, config.leaseDuration().toMillis());
        HeartbeatResponse response = executionTransport.heartbeat(
                new HeartbeatRequest(config.nodeId(), activeRefs, renewUntil, hbNowMs));

        if (response.cancelledIds() != null) {
            for (String executionId : response.cancelledIds()) {
                InFlightExecution inFlight = inFlightExecutions.get(executionId);
                if (inFlight != null) {
                    inFlight.cancelRequestedBySignal.set(true);
                    inFlight.cancelled.set(true);
                }
            }
        }
        if (response.lostLeaseIds() != null) {
            for (String executionId : response.lostLeaseIds()) {
                InFlightExecution inFlight = inFlightExecutions.get(executionId);
                if (inFlight != null) {
                    // 保留在途登记直至线程退出或超时回收，保证 activeCount 准确并允许中断失权线程
                    inFlight.leaseLost.set(true);
                    inFlight.leaseRenewalStopped.set(true);
                    inFlight.cancelled.set(true);
                    inFlight.interruptWorkerThread();
                }
            }
        }
        return response;
    }

    /**
     * 立即扫描本节点在途任务的硬超时与宽限期收尾（超宽限期后停止续租、强制落盘 {@code TIMEOUT} 并释放槽位）。
     *
     * @return 本轮触发中断或强制收尾的动作次数
     */
    public int checkTimeoutsOnce() {
        long nowMs = clock.millis();
        int actions = 0;
        for (InFlightExecution inFlight : inFlightExecutions.values()) {
            if (inFlight.deadlineMs == Long.MAX_VALUE) {
                continue;
            }
            if (nowMs >= inFlight.deadlineMs && inFlight.timedOut.compareAndSet(false, true)) {
                inFlight.cancelled.set(true);
                // 宽限期自实际发出中断信号的时刻（nowMs）起算，避免看门狗调度抖动吞掉宽限期
                inFlight.graceDeadlineMs = saturatedAdd(nowMs, config.timeoutGracePeriod().toMillis());
                inFlight.interruptWorkerThread();
                actions++;
            }
            if (inFlight.timedOut.get()
                    && nowMs >= inFlight.graceDeadlineMs
                    && inFlight.finishedLatch.getCount() > 0
                    && inFlight.settled.compareAndSet(false, true)) {
                // 宽限期耗尽仍未响应中断：立即停续租、强写 TIMEOUT 终态并回收并发槽位，避免单任务拖死节点
                inFlight.leaseRenewalStopped.set(true);
                inFlightExecutions.remove(inFlight.execution.id(), inFlight);
                inFlight.logBuffer.flush();
                try {
                    if (!inFlight.leaseLost.get()) {
                        completeAsFailed(
                                inFlight.execution,
                                nowMs,
                                "TIMEOUT",
                                "任务执行超过硬超时及优雅宽限期，已强制终止续租并回收并发槽位",
                                null
                        );
                    }
                } finally {
                    releaseSlotOnce(inFlight);
                }
                actions++;
            }
        }
        return actions;
    }

    /**
     * 立即执行一轮过期 {@code ExecutionLease} 扫描与宕机自愈回收。
     *
     * @return 本轮回收、失败与取消的实例总数
     */
    public int sweepExpiredLeasesOnce() {
        requireLocalStorage("执行过期租约巡检");
        LeaseSweepResult result = executionStore.sweepExpiredLeases(clock.millis(), config.leaseSweepBatchSize());
        for (String group : result.wakeupWorkerGroups()) {
            wakeupNotifier.notifyDue(group);
        }
        for (ExecutionEvent event : result.terminalEvents()) {
            emitEvent(event);
        }
        for (String affectedRunId : result.affectedWorkflowRunIds()) {
            advanceWorkflowRunQuietly(affectedRunId);
        }
        try {
            workflowRunStore.reconcileRunningCounts();
        } catch (Exception e) {
            log.warn("ateng-job 自愈校准工作流 running_count 异常，下轮重试: nodeId={}", config.nodeId(), e);
        }
        notifyLeaseSweepQuietly(result.recoveredCount(), result.failedCount(), result.cancelledCount());
        return result.recoveredCount() + result.failedCount() + result.cancelledCount();
    }

    /**
     * 立即上报一次当前 {@code WorkerNode} 在线存活心跳、角色掩码、处理器列表与并发负载。
     */
    public void sendNodeHeartbeatOnce() {
        long nowMs = clock.millis();
        long startedAt = this.startedAtMs > 0L ? this.startedAtMs : nowMs;
        // 仅在启用 Worker 角色时上报可认领处理器与执行并发槽位，纯调度/控制台节点槽位归零以免虚增集群总容量
        List<String> handlers = config.workerEnabled()
                ? handlerRegistry.handlerNamesForGroup(config.workerGroup(), config.workerGroup())
                : new ArrayList<>();
        Collections.sort(handlers);
        int reportedMaxConcurrency = config.workerEnabled() ? config.maxConcurrency() : 0;
        int reportedActiveCount = config.workerEnabled() ? inFlightExecutions.size() : 0;
        WorkerNodeHeartbeat heartbeat = new WorkerNodeHeartbeat(
                config.nodeId(),
                config.workerGroup(),
                hostName,
                ipAddress,
                currentRolesMask(),
                List.copyOf(handlers),
                reportedMaxConcurrency,
                reportedActiveCount,
                startedAt,
                nowMs,
                io.github.atengk.job.core.model.WorkerTransportMode.DIRECT_JDBC,
                effectiveRuntimeMetadata()
        );
        executionTransport.registerNodeHeartbeat(heartbeat);
    }

    private String effectiveRuntimeMetadata() {
        String configured = config.runtimeMetadata();
        if (configured != null && !configured.isBlank()) {
            return configured;
        }
        return io.github.atengk.job.core.model.NodeIdentitySupport.buildRuntimeMetadataJson(
                null, null, null, null, isVirtualThreadsActive());
    }

    /**
     * 立即执行一轮低冲击小批量 Retention 清理（依次清理超期终态执行、非活跃旧日志与超期离线节点）。
     *
     * @return 本轮删除统计
     */
    public RetentionCleanupResult runRetentionCleanupOnce() {
        requireLocalStorage("执行 Retention 自动清理");
        long nowMs = clock.millis();
        int batchSize = config.retentionBatchSize();
        long pauseMs = config.retentionBatchPause().toMillis();

        int[] execStats = cleanupInBatches(
                () -> retentionStore.deleteExpiredTerminalExecutions(
                        nowMs - config.executionRetention().toMillis(), batchSize),
                batchSize,
                pauseMs);
        int[] logStats = cleanupInBatches(
                () -> retentionStore.deleteExpiredLogs(
                        nowMs - config.logRetention().toMillis(), batchSize),
                batchSize,
                pauseMs);
        int[] nodeStats = cleanupInBatches(
                () -> retentionStore.deleteExpiredOfflineWorkerNodes(
                        nowMs - config.offlineNodeRetention().toMillis(), batchSize),
                batchSize,
                pauseMs);
        int[] revisionStats = cleanupInBatches(
                () -> retentionStore.deleteExcessDefinitionRevisions(
                        config.definitionRevisionRetentionCount(), batchSize),
                batchSize,
                pauseMs);
        int[] wfRunStats = cleanupWorkflowRunsInBatches(
                nowMs - config.workflowRunRetention().toMillis(),
                batchSize,
                pauseMs);
        int[] wfRevisionStats = cleanupInBatches(
                () -> retentionStore.deleteExcessWorkflowRevisions(
                        config.workflowRevisionRetentionCount(), batchSize),
                batchSize,
                pauseMs);

        return new RetentionCleanupResult(
                execStats[0],
                logStats[0],
                nodeStats[0],
                revisionStats[0],
                wfRunStats[0],
                wfRunStats[1],
                wfRevisionStats[0],
                execStats[1] + logStats[1] + nodeStats[1] + revisionStats[1] + wfRunStats[2] + wfRevisionStats[1]
        );
    }

    private int[] cleanupWorkflowRunsInBatches(long finishedBeforeMs, int batchSize, long pauseMs) {
        int totalDeletedRuns = 0;
        int totalDeletedNodes = 0;
        int batches = 0;
        while (!started.get() || running.get()) {
            WorkflowRunCleanupBatch batch = retentionStore.deleteExpiredTerminalWorkflowRuns(
                    finishedBeforeMs, batchSize);
            if (batch == null || batch.deletedRuns() <= 0) {
                break;
            }
            totalDeletedRuns += batch.deletedRuns();
            totalDeletedNodes += batch.deletedNodeRuns();
            batches++;
            if (batch.deletedRuns() < batchSize) {
                break;
            }
            if (pauseMs > 0L && !awaitRetentionPause(pauseMs)) {
                break;
            }
        }
        return new int[]{totalDeletedRuns, totalDeletedNodes, batches};
    }

    private int[] cleanupInBatches(java.util.function.IntSupplier batchAction, int batchSize, long pauseMs) {
        int totalDeleted = 0;
        int batches = 0;
        while (!started.get() || running.get()) {
            int deleted = batchAction.getAsInt();
            if (deleted <= 0) {
                break;
            }
            totalDeleted += deleted;
            batches++;
            if (deleted < batchSize) {
                break;
            }
            if (pauseMs > 0L && !awaitRetentionPause(pauseMs)) {
                break;
            }
        }
        return new int[]{totalDeleted, batches};
    }

    private boolean awaitRetentionPause(long pauseMs) {
        schedulerLock.lock();
        try {
            if (started.get() && !running.get()) {
                return false;
            }
            schedulerStopCondition.await(pauseMs, TimeUnit.MILLISECONDS);
            return !started.get() || running.get();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        } finally {
            schedulerLock.unlock();
        }
    }

    /**
     * 立即按 {@code workerOfflineThreshold} 判定并标记离线 {@code WorkerNode}。
     *
     * @return 本次转为 {@code OFFLINE} 的节点数量
     */
    public int markOfflineNodesOnce() {
        requireLocalStorage("执行节点离线判定");
        long cutoff = clock.millis() - config.workerOfflineThreshold().toMillis();
        return workerNodeStore.markOfflineBefore(cutoff);
    }

    /**
     * 立即执行一轮到期 {@code JobDefinition} 扫描与原子 CAS 推进（供调度循环与确定性并发测试复用）。
     *
     * @return 本轮成功抢占并推进的定义数量
     */
    public int scanDueDefinitionsOnce() {
        requireLocalStorage("执行到期定义调度扫描");
        long nowMs = clock.millis();
        List<JobDefinition> dueDefinitions = definitionStore.findDueDefinitions(nowMs, config.schedulerBatchSize());
        int advancedCount = 0;
        for (JobDefinition definition : dueDefinitions) {
            if (definition.nextFireAt() == null) {
                continue;
            }
            try {
                ExclusionCalendarEvaluator calendarEvaluator = resolveCalendarEvaluator(definition);
                TriggerScheduleCalculator.ScheduleDecision decision = scheduleCalculator.evaluateDue(
                        definition.triggerType(),
                        definition.triggerConfig(),
                        definition.misfirePolicy(),
                        definition.misfireThresholdMs(),
                        definition.nextFireAt(),
                        nowMs,
                        calendarEvaluator
                );
                if (decision.calendarLimitExceeded()) {
                    log.warn("ateng-job 周期调度推进命中排除日历 366 天 / 1000 次探查上限，已暂停自动推进: "
                                    + "tenantId={}, definitionKey={}, calendarKey={}",
                            definition.tenantId(), definition.definitionKey(), definition.calendarKey());
                }
                JobExecution executionToDispatch = decision.dispatch()
                        ? buildScheduledExecution(definition, decision.scheduledAt(), nowMs)
                        : null;
                Long nextLastFireAt = decision.dispatch()
                        ? Long.valueOf(decision.scheduledAt())
                        : definition.lastFireAt();

                AdvanceScheduleResult result = definitionStore.advanceScheduleWithPolicy(
                        definition,
                        decision.nextFireAt(),
                        nextLastFireAt,
                        nowMs,
                        executionToDispatch
                );
                if (result.advanced()) {
                    advancedCount++;
                    for (ExecutionEvent event : result.events()) {
                        emitEvent(event);
                    }
                    if (result.dispatched()) {
                        wakeupNotifier.notifyDue(definition.workerGroup());
                    }
                }
            } catch (Exception e) {
                // 单条定义损坏或推进异常不得阻断同批其余到期定义
                log.error("ateng-job 推进到期定义失败，已跳过避免队头阻塞: definitionKey={}, tenantId={}",
                        definition.definitionKey(), definition.tenantId(), e);
            }
        }
        // 同步推进到期且待扇出的延迟/排队 BROADCAST_PARENT 实例（到期按最新在线节点快照扇出或 0 节点直败告警）
        try {
            BroadcastDispatchResult broadcastResult = executionStore.dispatchDueBroadcastParents(
                    nowMs, config.schedulerBatchSize());
            for (ExecutionEvent event : broadcastResult.events()) {
                emitEvent(event);
            }
            for (String group : broadcastResult.wakeupWorkerGroups()) {
                wakeupNotifier.notifyDue(group);
            }
        } catch (Exception e) {
            log.error("ateng-job 推进到期排队广播父实例失败，下轮重试: nodeId={}", config.nodeId(), e);
        }
        // 同步推进到期且待激活的延迟/排队 SHARD_PARENT 实例（获取定义槽位后派发 SHARD_MAP）
        try {
            ShardingDispatchResult shardingResult = executionStore.dispatchDueShardingParents(
                    nowMs, config.schedulerBatchSize());
            for (ExecutionEvent event : shardingResult.events()) {
                emitEvent(event);
            }
            for (String group : shardingResult.wakeupWorkerGroups()) {
                wakeupNotifier.notifyDue(group);
            }
        } catch (Exception e) {
            log.error("ateng-job 推进到期排队动态切片父实例失败，下轮重试: nodeId={}", config.nodeId(), e);
        }
        // 同步推进到期周期 WorkflowDefinition、到期 PENDING WorkflowRun、到期 WAITING_DELAY 节点与已终态任务节点
        try {
            advancedCount += advanceWorkflowsOnce();
        } catch (Exception e) {
            log.error("ateng-job 推进工作流周期计划与状态机失败，下轮重试: nodeId={}", config.nodeId(), e);
        }
        // 同步探测热表中已到期可认领的延迟/重试 PENDING 实例，按工作组防风暴唤醒挂起的长轮询与休眠拉取循环
        try {
            wakeDueClaimableExecutionsOnce(nowMs);
        } catch (Exception e) {
            log.error("ateng-job 扫描到期可认领热表实例并触发唤醒失败，下轮重试: nodeId={}", config.nodeId(), e);
        }
        notifyScheduleScanQuietly(advancedCount);
        return advancedCount;
    }

    /**
     * 扫描热表中已到期（{@code scheduled_at <= nowMs}）且可由 Worker 直接认领的 {@code PENDING} 执行摘要，
     * 按工作组防风暴触发 {@link ScheduleWakeupNotifier#notifyDue(String)}（覆盖延迟 {@code ONE_SHOT}、
     * 退避 {@code RETRY} 与延迟 {@code MANUAL}/{@code RERUN}）。
     *
     * <p>防风暴规则：某工作组首次出现到期实例、摘要指纹发生变化（新增到期/替换/改期/重试/回收）或持续滞留超过
     * {@link #STALE_DUE_REWAKE_INTERVAL_MS} 时立即唤醒；否则抑制重复唤醒。所有网络/DB 唤醒动作均在释放锁后执行。</p>
     */
    private void wakeDueClaimableExecutionsOnce(long nowMs) {
        int groupLimit = Math.max(config.schedulerBatchSize(), MIN_DUE_GROUP_SCAN_LIMIT);
        List<DueWorkerGroupSummary> summaries = executionStore.findDueClaimableWorkerGroups(nowMs, groupLimit);
        List<String> groupsToWake = new ArrayList<>();
        dueWakeupLock.lock();
        try {
            if (summaries.isEmpty()) {
                dueGroupWakeupStates.clear();
                return;
            }
            Set<String> activeDueGroups = new LinkedHashSet<>(summaries.size());
            for (DueWorkerGroupSummary summary : summaries) {
                activeDueGroups.add(summary.workerGroup());
            }
            // 移除本轮已无到期滞留实例的工作组，确保后续新任务到期立即按首次到期秒醒
            dueGroupWakeupStates.keySet().removeIf(group -> !activeDueGroups.contains(group));

            for (DueWorkerGroupSummary summary : summaries) {
                String group = summary.workerGroup();
                DueGroupWakeupState prev = dueGroupWakeupStates.get(group);
                boolean fingerprintChanged = prev == null || !prev.summary().equals(summary);
                boolean staleFallbackDue = prev != null
                        && (nowMs - prev.lastNotifiedAtMs() >= STALE_DUE_REWAKE_INTERVAL_MS
                        || nowMs < prev.lastNotifiedAtMs());
                if (fingerprintChanged || staleFallbackDue) {
                    if (prev == null && dueGroupWakeupStates.size() >= MAX_TRACKED_DUE_GROUPS) {
                        var oldest = dueGroupWakeupStates.entrySet().iterator();
                        if (oldest.hasNext()) {
                            oldest.next();
                            oldest.remove();
                        }
                    }
                    dueGroupWakeupStates.put(group, new DueGroupWakeupState(summary, nowMs));
                    groupsToWake.add(group);
                }
            }
        } finally {
            dueWakeupLock.unlock();
        }
        for (String group : groupsToWake) {
            wakeupNotifier.notifyDue(group);
        }
    }

    private record DueGroupWakeupState(DueWorkerGroupSummary summary, long lastNotifiedAtMs) {
    }

    /**
     * 立即执行一轮到期 {@link WorkflowDefinition} 周期调度扫描，并推进所有到期 {@code PENDING} 运行实例、
     * 到期 {@code WAITING_DELAY} 定时挂起节点及关联 {@code JobExecution} 已进入终态的在途 {@link WorkflowRun}。
     *
     * @return 本轮成功推进的周期工作流数量（另含状态机活跃推进）
     */
    public int advanceWorkflowsOnce() {
        requireLocalStorage("执行工作流调度与状态机推进");
        long nowMs = clock.millis();
        int advancedWorkflows = 0;

        List<WorkflowDefinition> dueWorkflows = workflowDefinitionStore.findDueWorkflows(
                nowMs, config.schedulerBatchSize());
        WorkflowDagExecutionPlanner dagParser = dueWorkflows.isEmpty()
                ? null
                : new WorkflowDagExecutionPlanner(jsonCodec, workflowConditionEvaluators);
        for (WorkflowDefinition workflow : dueWorkflows) {
            if (workflow.nextFireAt() == null) {
                continue;
            }
            try {
                ExclusionCalendarEvaluator calendarEvaluator = resolveWorkflowCalendarEvaluator(workflow);
                TriggerScheduleCalculator.ScheduleDecision decision = scheduleCalculator.evaluateDue(
                        workflow.triggerType(),
                        workflow.triggerConfig(),
                        workflow.misfirePolicy(),
                        workflow.misfireThresholdMs(),
                        workflow.nextFireAt(),
                        nowMs,
                        calendarEvaluator
                );
                if (decision.calendarLimitExceeded()) {
                    log.warn("ateng-job 周期工作流推进命中排除日历 366 天 / 1000 次探查上限，已暂停自动推进: "
                                    + "tenantId={}, workflowKey={}, calendarKey={}",
                            workflow.tenantId(), workflow.workflowKey(), workflow.calendarKey());
                }
                WorkflowRun runTemplate = null;
                List<WorkflowNodeRun> initialNodes = null;
                if (decision.dispatch()) {
                    String runId = idGenerator.generate();
                    runTemplate = new WorkflowRun(
                            runId,
                            workflow.tenantId(),
                            workflow.id(),
                            workflow.workflowKey(),
                            TriggerSource.SCHEDULED,
                            null,
                            WorkflowRunStatus.PENDING,
                            workflow.failurePolicy(),
                            decision.scheduledAt(),
                            null,
                            null,
                            false,
                            null,
                            workflow.defaultInput(),
                            workflow.dagJson(),
                            null,
                            null,
                            null,
                            null,
                            0L,
                            nowMs,
                            nowMs
                    );
                    WorkflowDag frozenDag = dagParser.parseFrozenDag(workflow.dagJson());
                    initialNodes = new ArrayList<>(frozenDag.nodes().size());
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
                }
                Long nextLastFireAt = decision.dispatch()
                        ? Long.valueOf(decision.scheduledAt())
                        : workflow.lastFireAt();
                WorkflowScheduleAdvanceResult schedRes = workflowDefinitionStore.advanceScheduleWithPolicy(
                        workflow, decision.nextFireAt(), nextLastFireAt, nowMs, runTemplate, initialNodes);
                if (schedRes.advanced()) {
                    advancedWorkflows++;
                    for (ExecutionEvent event : schedRes.events()) {
                        emitEvent(event);
                    }
                    if (schedRes.dispatched() && schedRes.runId() != null) {
                        advanceWorkflowRun(schedRes.runId());
                    }
                }
            } catch (Exception e) {
                log.error("ateng-job 推进到期周期工作流失败，已跳过避免队头阻塞: workflowKey={}, tenantId={}",
                        workflow.workflowKey(), workflow.tenantId(), e);
            }
        }

        WorkflowAdvanceResult actionableResult = workflowRunStore.advanceActionableRuns(
                nowMs, config.schedulerBatchSize(), workflowConditionEvaluators);
        applyWorkflowAdvanceSideEffects(actionableResult);
        return advancedWorkflows;
    }

    /**
     * 立即推进单个 {@link WorkflowRun} 状态机，并在提交后发布工作流领域事件与唤醒下游工作组。
     */
    public WorkflowAdvanceResult advanceWorkflowRun(String runId) {
        requireLocalStorage("推进单个 WorkflowRun");
        WorkflowAdvanceResult result = workflowRunStore.advanceRun(
                runId, clock.millis(), workflowConditionEvaluators);
        applyWorkflowAdvanceSideEffects(result);
        return result;
    }

    private void advanceWorkflowRunQuietly(String runId) {
        if (runId == null || runId.isBlank() || pureRemoteWorkerMode) {
            return;
        }
        try {
            advanceWorkflowRun(runId);
        } catch (Exception e) {
            log.warn("ateng-job 子执行终态后即时推进 WorkflowRun 异常（将由调度循环兜底推进）: runId={}", runId, e);
        }
    }

    private void applyWorkflowAdvanceSideEffects(WorkflowAdvanceResult result) {
        if (result == null) {
            return;
        }
        for (ExecutionEvent event : result.events()) {
            emitEvent(event);
        }
        for (String group : result.wakeupWorkerGroups()) {
            wakeupNotifier.notifyDue(group);
        }
    }

    private ExclusionCalendarEvaluator resolveWorkflowCalendarEvaluator(WorkflowDefinition workflow) {
        String calendarKey = workflow.calendarKey();
        if (calendarKey == null || calendarKey.isBlank() || calendarStore.isNoop()) {
            return null;
        }
        Optional<ExclusionCalendar> resolved = calendarStore.resolveForTenant(workflow.tenantId(), calendarKey);
        if (resolved.isEmpty()) {
            log.warn("ateng-job 工作流绑定的排除日历不存在，按未排除放行本次调度: tenantId={}, workflowKey={}, calendarKey={}",
                    workflow.tenantId(), workflow.workflowKey(), calendarKey);
            return null;
        }
        return ExclusionCalendarEvaluator.fromCalendar(resolved.get(), jsonCodec);
    }

    /**
     * 获取当前引擎只读配置对象。
     *
     * @return 引擎配置
     */
    public JobEngineConfig config() {
        return config;
    }

    /**
     * 获取当前引擎关联的 {@link JobHandlerRegistry}。
     *
     * @return 处理器注册表
     */
    public JobHandlerRegistry handlerRegistry() {
        return handlerRegistry;
    }

    /**
     * 解析指定 {@link JobHandler} 在当前引擎配置下的最终生效 {@code WorkerGroup}：
     * 处理器未显式覆写 {@link JobHandler#workerGroup()}（返回空串或 {@code null}）时继承 {@link JobEngineConfig#workerGroup()}。
     *
     * @param handler 任务处理器
     * @return 生效的工作组名称
     */
    public String resolveWorkerGroup(JobHandler<?> handler) {
        return JobHandlerRegistry.resolveWorkerGroup(handler, config.workerGroup());
    }

    /**
     * 返回当前节点正在执行的活跃任务数（供健康探针与 Micrometer Gauge 读取）。
     *
     * @return 在途执行数
     */
    public int activeExecutionCount() {
        return inFlightExecutions.size();
    }

    /**
     * 返回当前剩余可用并发槽位许可数。
     *
     * @return 可用许可数
     */
    public int availableConcurrencySlots() {
        return concurrencySlots.availablePermits();
    }

    /**
     * 返回当前节点配置的最大并发执行槽位上限。
     *
     * @return 最大并发数
     */
    public int maxConcurrency() {
        return config.maxConcurrency();
    }

    /**
     * 返回引擎是否处于运行态。
     *
     * @return 已启动且尚未关闭时返回 {@code true}
     */
    public boolean isRunning() {
        return running.get();
    }

    /**
     * 找出数据库中属于当前节点 {@code workerGroup} 但未注册本地 {@link JobHandler} 的定义（DB-Wins 孤儿定义保护）。
     *
     * @return 当前工作组下未注册处理器定义列表
     */
    public List<JobDefinition> findUnregisteredDefinitions() {
        return findUnregisteredDefinitions(config.workerGroup());
    }

    /**
     * 找出数据库中指定 {@code workerGroup} 下未在当前节点注册本地 {@link JobHandler} 的定义。
     *
     * @param workerGroup 目标工作组名称；为 {@code null} 或空白时核对全部工作组
     * @return 未注册处理器定义列表
     */
    public List<JobDefinition> findUnregisteredDefinitions(String workerGroup) {
        if (definitionStore == null) {
            return List.of();
        }
        List<JobDefinition> unregistered = new ArrayList<>();
        boolean filterByGroup = workerGroup != null && !workerGroup.isBlank();
        for (JobDefinition definition : definitionStore.findAll()) {
            if (filterByGroup && !workerGroup.equals(definition.workerGroup())) {
                continue;
            }
            Optional<JobHandler<?>> localHandler = handlerRegistry.find(definition.handlerName());
            if (localHandler.isEmpty() || !definition.workerGroup().equals(resolveWorkerGroup(localHandler.get()))) {
                unregistered.add(definition);
            }
        }
        return unregistered;
    }

    /**
     * 判断当前引擎是否运行在零本地数据库存储的纯远程 Worker 模式。
     *
     * @return 纯远程 Worker 模式返回 {@code true}
     */
    public boolean isPureRemoteWorkerMode() {
        return pureRemoteWorkerMode;
    }

    /**
     * 获取绑定至当前引擎存储或显式注入的 {@link JobClient} 门面。
     *
     * @return 客户端门面实例
     * @throws IllegalStateException 纯远程 Worker 模式且未注入自定义 {@link JobClient} 时抛出
     */
    public JobClient client() {
        if (jobClient == null) {
            throw new IllegalStateException(
                    "纯远程 Worker 模式未配置本地数据库存储或远程 JobClient，请通过 JobEngine.Builder#jobClient 注入远程客户端");
        }
        return jobClient;
    }

    /**
     * 获取绑定至当前引擎存储或显式注入的 {@link WorkflowClient} 工作流门面。
     *
     * @return 工作流客户端门面实例
     * @throws IllegalStateException 纯远程 Worker 模式且未注入自定义 {@link WorkflowClient} 时抛出
     */
    public WorkflowClient workflowClient() {
        if (workflowClient == null) {
            throw new IllegalStateException(
                    "纯远程 Worker 模式未配置本地数据库存储或远程 WorkflowClient，请通过 JobEngine.Builder#workflowClient 注入远程客户端");
        }
        return workflowClient;
    }

    /**
     * 获取引擎绑定的 {@link WorkflowDefinitionStore} 存储 SPI。
     */
    public WorkflowDefinitionStore workflowDefinitionStore() {
        return workflowDefinitionStore;
    }

    /**
     * 获取引擎绑定的 {@link WorkflowRevisionStore} 存储 SPI。
     */
    public WorkflowRevisionStore workflowRevisionStore() {
        return workflowRevisionStore;
    }

    /**
     * 获取引擎绑定的 {@link WorkflowRunStore} 运行态存储 SPI。
     */
    public WorkflowRunStore workflowRunStore() {
        return workflowRunStore;
    }

    /**
     * 获取当前引擎装配的不可变工作流条件求值器列表。
     *
     * @return 条件求值器扩展列表（不包含内核内置的 {@link ConditionExpressionType#RULE_TREE}）
     */
    public List<WorkflowConditionEvaluator> workflowConditionEvaluators() {
        return workflowConditionEvaluators;
    }

    /**
     * 判断当前运行时是否支持指定类型的工作流条件表达式引擎。
     *
     * @param expressionType 条件表达式类型
     * @return {@link ConditionExpressionType#RULE_TREE} 恒为 {@code true}；其余扩展引擎（如 {@code CEL}）按实际装配情况返回
     */
    public boolean supportsConditionExpression(ConditionExpressionType expressionType) {
        if (expressionType == null) {
            return false;
        }
        if (expressionType == ConditionExpressionType.RULE_TREE) {
            return true;
        }
        for (WorkflowConditionEvaluator evaluator : workflowConditionEvaluators) {
            if (evaluator != null && evaluator.supportedType() == expressionType) {
                return true;
            }
        }
        return false;
    }

    /**
     * 判断当前运行时装配的 {@link JobLogStore} 是否支持跨 {@code JobExecution} 全局全文检索
     * （如 {@code ateng-job-plugin-log-es} 或 {@code ateng-job-plugin-log-clickhouse}）。
     *
     * @return 实现 {@link SearchableJobLogStore} 时返回 {@code true}，否则返回 {@code false}
     */
    public boolean supportsLogSearch() {
        return logStore instanceof SearchableJobLogStore;
    }

    private void requireLocalStorage(String operation) {
        if (pureRemoteWorkerMode || definitionStore == null || executionStore == null) {
            throw new IllegalStateException("纯远程 Worker 模式未配置本地数据库存储，不支持" + operation);
        }
    }

    /**
     * 获取引擎当前使用的分布式时钟 SPI。
     */
    public Clock clock() {
        return clock;
    }

    /**
     * 获取引擎绑定的 {@link JobDefinitionStore} 存储 SPI。
     *
     * @return 定义存储实现；纯远程 Worker 模式下返回 {@code null}
     */
    public JobDefinitionStore definitionStore() {
        return definitionStore;
    }

    /**
     * 获取引擎绑定的 {@link JobExecutionStore} 存储 SPI。
     *
     * @return 执行存储实现；纯远程 Worker 模式下返回 {@code null}
     */
    public JobExecutionStore executionStore() {
        return executionStore;
    }

    /**
     * 获取引擎绑定的 {@link JobLogStore} 执行日志存储 SPI。
     *
     * @return 日志存储实现；纯远程 Worker 模式下返回 {@code null}
     */
    public JobLogStore logStore() {
        return logStore;
    }

    /**
     * 获取引擎绑定的 {@link ExclusionCalendarStore} 排除日历存储 SPI。
     *
     * @return 排除日历存储实现
     */
    public ExclusionCalendarStore calendarStore() {
        return calendarStore;
    }

    /**
     * 获取引擎绑定的 {@link DefinitionRevisionStore} 定义变更审计存储 SPI。
     *
     * @return 定义修订存储实现
     */
    public DefinitionRevisionStore definitionRevisionStore() {
        return definitionRevisionStore;
    }

    private ExclusionCalendarEvaluator resolveCalendarEvaluator(JobDefinition definition) {
        String calendarKey = definition.calendarKey();
        if (calendarKey == null || calendarKey.isBlank() || calendarStore.isNoop()) {
            return null;
        }
        Optional<ExclusionCalendar> resolved = calendarStore.resolveForTenant(definition.tenantId(), calendarKey);
        if (resolved.isEmpty()) {
            log.warn("ateng-job 定义绑定的排除日历不存在，按未排除放行本次调度: tenantId={}, definitionKey={}, calendarKey={}",
                    definition.tenantId(), definition.definitionKey(), calendarKey);
            return null;
        }
        return ExclusionCalendarEvaluator.fromCalendar(resolved.get(), jsonCodec);
    }

    /**
     * 获取引擎绑定的 {@link WorkerNodeStore} 存储 SPI。
     */
    public WorkerNodeStore workerNodeStore() {
        return workerNodeStore;
    }

    /**
     * 获取引擎绑定的 {@link JobJsonCodec} 编解码 SPI。
     */
    public JobJsonCodec jsonCodec() {
        return jsonCodec;
    }

    /**
     * 获取引擎绑定的 {@link JobSchemaGenerator} Schema 推导 SPI。
     */
    public JobSchemaGenerator schemaGenerator() {
        return schemaGenerator;
    }

    /**
     * 获取引擎绑定的 {@link ScheduleWakeupNotifier} 触发唤醒 SPI。
     */
    public ScheduleWakeupNotifier wakeupNotifier() {
        return wakeupNotifier;
    }

    /**
     * 判断当前工作执行器是否实际运行在 JDK 虚拟线程模式。
     *
     * @return 已激活虚拟线程返回 {@code true}
     */
    public boolean isVirtualThreadsActive() {
        VirtualThreadExecutors.WorkerExecutorHandle handle = this.workerHandle;
        return handle != null && handle.virtualThreadsActive();
    }

    @Override
    public void close() {
        if (!running.compareAndSet(true, false)) {
            return;
        }
        // 保存并暂时清除当前线程中断标记，避免停机收尾阶段误触发 join / JDBC 异常，退出前在 finally 恢复
        boolean callerInterrupted = Thread.interrupted();
        // 统一停机时间预算：阶段一停接新流量与阶段二排空在途任务共享同一个 shutdownTimeout 截止时间
        long drainDeadlineNanos = System.nanoTime() + config.shutdownTimeout().toNanos();
        try {
            // 1. 阶段一：立即停止承接新任务与新调度（isRunning() 已置 false，就绪探针立刻 OUT_OF_SERVICE）
            signalWakeup();
            signalSchedulerStop();

            for (AutoCloseable subscription : subscriptions) {
                try {
                    subscription.close();
                } catch (Exception ignored) {
                    // 停机清理阶段忽略取消订阅次要异常
                }
            }
            subscriptions.clear();

            // 启用跨库长轮询时，限制 pullLoopThread 自然退出等待并及时中断阻塞中的长轮询 HTTP 调用，
            // 防止长轮询吞掉阶段二在途任务排空的 shutdownTimeout 预算
            long pullJoinDeadlineNanos = config.claimLongPollWait().toMillis() > 0L
                    ? Math.min(drainDeadlineNanos,
                    System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(LONG_POLL_PULL_JOIN_GRACE_MS))
                    : drainDeadlineNanos;
            callerInterrupted |= joinUntilDeadline(this.pullLoopThread, pullJoinDeadlineNanos);
            callerInterrupted |= joinUntilDeadline(this.schedulerLoopThread, drainDeadlineNanos);

            // 2. 阶段二：排空期保持心跳续租、硬超时看门狗与日志刷盘线程存活，防止长排空期断租双跑或中途被误扫离线
            VirtualThreadExecutors.WorkerExecutorHandle handle = this.workerHandle;
            if (handle != null) {
                ExecutorService executor = handle.executor();
                executor.shutdown();
                boolean terminated = false;
                try {
                    long remainingMs = remainingMillis(drainDeadlineNanos);
                    terminated = remainingMs > 0L
                            ? executor.awaitTermination(remainingMs, TimeUnit.MILLISECONDS)
                            : executor.isTerminated();
                } catch (InterruptedException e) {
                    callerInterrupted = true;
                }
                if (!terminated) {
                    // 超时强停前先标记残余在途任务为停机驱逐中断：停续租、刷缓冲日志、跳过 FAILED(INTERRUPTED) 落库，
                    // 将恢复裁决统一交给存活节点租约巡检按 failoverMaxRetries 处理
                    markRemainingInFlightAsShutdownEvicted();
                    executor.shutdownNow();
                }
            }

            // 3. 阶段三：排空结束后以独立短上限停机并等待辅助线程退出，杜绝并发心跳把 OFFLINE 覆写回 ONLINE
            if (auxiliaryLoopsRunning.compareAndSet(true, false)) {
                signalHeartbeatStop();
                signalLogFlushStop();
            }
            long auxDeadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(AUXILIARY_LOOP_SHUTDOWN_GRACE_MS);
            callerInterrupted |= joinUntilDeadline(this.heartbeatLoopThread, auxDeadlineNanos);
            callerInterrupted |= joinUntilDeadline(this.logFlushLoopThread, auxDeadlineNanos);
            flushInFlightLogsQuietly();

            // 4. 阶段四：凡具备任意角色的节点均经接缝一 ExecutionTransport 主动注销下线（OFFLINE + active_count=0）
            if (hasAnyNodeRole()) {
                deregisterNodeQuietly();
            }
        } finally {
            pendingRemoteRegistrations.clear();
            if (callerInterrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private void rollbackFailedStart() {
        boolean callerInterrupted = Thread.interrupted();
        try {
            running.set(false);
            auxiliaryLoopsRunning.set(false);
            signalWakeup();
            signalSchedulerStop();
            signalHeartbeatStop();
            signalLogFlushStop();
            for (AutoCloseable subscription : subscriptions) {
                try {
                    subscription.close();
                } catch (Exception ignored) {
                    // 启动失败回滚阶段忽略取消订阅次要异常
                }
            }
            subscriptions.clear();
            long stopDeadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(AUXILIARY_LOOP_SHUTDOWN_GRACE_MS);
            for (Thread thread : new Thread[]{
                    this.pullLoopThread,
                    this.schedulerLoopThread,
                    this.heartbeatLoopThread,
                    this.logFlushLoopThread}) {
                if (thread != null && thread.isAlive()) {
                    thread.interrupt();
                }
            }
            callerInterrupted |= joinUntilDeadline(this.pullLoopThread, stopDeadlineNanos);
            callerInterrupted |= joinUntilDeadline(this.schedulerLoopThread, stopDeadlineNanos);
            callerInterrupted |= joinUntilDeadline(this.heartbeatLoopThread, stopDeadlineNanos);
            callerInterrupted |= joinUntilDeadline(this.logFlushLoopThread, stopDeadlineNanos);
            VirtualThreadExecutors.WorkerExecutorHandle handle = this.workerHandle;
            if (handle != null) {
                handle.executor().shutdownNow();
                this.workerHandle = null;
            }
            this.pullLoopThread = null;
            this.schedulerLoopThread = null;
            this.heartbeatLoopThread = null;
            this.logFlushLoopThread = null;
            pendingRemoteRegistrations.clear();
            started.set(false);
        } finally {
            if (callerInterrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private boolean hasAnyNodeRole() {
        return config.schedulerEnabled() || config.workerEnabled() || config.consoleEnabled();
    }

    private void markRemainingInFlightAsShutdownEvicted() {
        for (InFlightExecution inFlight : inFlightExecutions.values()) {
            inFlight.leaseRenewalStopped.set(true);
            if (inFlight.settled.compareAndSet(false, true)) {
                inFlight.shutdownEvicted.set(true);
                inFlight.logBuffer.flush();
                inFlightExecutions.remove(inFlight.execution.id(), inFlight);
                releaseSlotOnce(inFlight);
                log.warn("[AtengJob] 优雅停机超时，已停止在途任务续租并保留活跃租约交由他节点 Failover 回收: "
                                + "definitionKey={}, executionId={}, attempt={}, nodeId={}",
                        inFlight.execution.definitionKey(), inFlight.execution.id(),
                        inFlight.execution.attempt(), config.nodeId());
            }
        }
    }

    private void flushInFlightLogsQuietly() {
        try {
            flushInFlightLogsOnce();
        } catch (Exception e) {
            log.warn("ateng-job 停机收尾刷写残余日志失败，已忽略: nodeId={}", config.nodeId(), e);
        }
    }

    private void deregisterNodeQuietly() {
        try {
            executionTransport.deregisterNode(config.nodeId(), clock.millis(), config.removeNodeOnGracefulShutdown());
        } catch (Exception e) {
            log.warn("ateng-job 优雅停机主动注销 WorkerNode 离线状态失败，已忽略避免阻塞退出: nodeId={}",
                    config.nodeId(), e);
        }
    }

    private void registerDefinitionsIfAbsent() {
        long nowMs = clock.millis();
        if (definitionStore == null) {
            // 1. 先全量校验本地 JobHandler 元数据、Cron 表达式与触发器配置（本地校验缺陷始终 Fail-Fast，绝不吞掉）
            Map<String, List<HandlerRegistration>> byGroup = new LinkedHashMap<>();
            for (JobHandler<?> handler : handlerRegistry.all()) {
                if (!handler.autoRegisterDefinition()) {
                    continue;
                }
                HandlerRegistration registration = buildValidatedHandlerRegistration(handler);
                scheduleCalculator.computeInitialNextFireAt(
                        registration.triggerType(), registration.triggerConfig(), nowMs);
                byGroup.computeIfAbsent(registration.workerGroup(), ignored -> new ArrayList<>()).add(registration);
            }
            // 2. 按工作组逐组经 ExecutionTransport 上报中心 DB-Wins 建档；容错模式下仅留存失败组待后台补报
            long baseBackoffMs = Math.max(1L, config.heartbeatInterval().toMillis());
            for (Map.Entry<String, List<HandlerRegistration>> entry : byGroup.entrySet()) {
                String group = entry.getKey();
                List<HandlerRegistration> registrations = List.copyOf(entry.getValue());
                try {
                    executionTransport.registerHandlers(config.nodeId(), group, registrations);
                } catch (RuntimeException ex) {
                    if (config.failFastOnStartupRegister() || Thread.currentThread().isInterrupted()) {
                        throw ex;
                    }
                    PendingRemoteRegistration pending = new PendingRemoteRegistration(group, registrations);
                    pendingRemoteRegistrations.put(group, pending);
                    recordRemoteRegistrationFailure(pending, clock.millis(), baseBackoffMs, ex, true);
                }
            }
            return;
        }
        for (JobHandler<?> handler : handlerRegistry.all()) {
            if (!handler.autoRegisterDefinition()) {
                continue;
            }
            HandlerRegistration registration = buildValidatedHandlerRegistration(handler);
            Long initialNextFireAt = scheduleCalculator.computeInitialNextFireAt(
                    registration.triggerType(), registration.triggerConfig(), nowMs);
            JobDefinition definition = new JobDefinition(
                    idGenerator.generate(),
                    registration.tenantId(),
                    registration.handlerName(),
                    registration.workerGroup(),
                    registration.handlerName(),
                    registration.displayName(),
                    registration.description(),
                    registration.triggerType(),
                    registration.triggerConfig(),
                    registration.defaultParams(),
                    registration.paramsSchema(),
                    registration.overlappingPolicy(),
                    registration.misfirePolicy(),
                    registration.misfireThresholdMs(),
                    registration.maxConcurrency(),
                    registration.maxQueueSize(),
                    0,
                    registration.maxRetries(),
                    registration.retryBackoffMs(),
                    registration.failoverMaxRetries(),
                    registration.timeoutMs(),
                    registration.enabled(),
                    initialNextFireAt,
                    null,
                    0,
                    registration.alertFailureThreshold(),
                    registration.alertCooldownMs(),
                    null,
                    0,
                    null,
                    DefinitionSource.CODE,
                    null,
                    0L,
                    nowMs,
                    nowMs,
                    registration.executionMode(),
                    registration.shardMaxConcurrency(),
                    registration.shardFailFast(),
                    registration.shardReduceOnPartialFailure()
            );
            definitionCoordinator.registerCodeDefinitionIfAbsent(definition, "system:code");
        }
    }

    private HandlerRegistration buildValidatedHandlerRegistration(JobHandler<?> handler) {
        String tenantId = JobInputValidator.defaultOrWithinLength(
                handler.tenantId(), io.github.atengk.job.core.model.TenantScope.DEFAULT_ID,
                "handler.tenantId", JobInputValidator.MAX_TENANT_ID_LENGTH);
        String name = JobInputValidator.requireNonBlankWithinLength(
                handler.name(), "handler.name", JobInputValidator.MAX_DEFINITION_KEY_LENGTH);
        String workerGroup = JobInputValidator.defaultOrWithinLength(
                resolveWorkerGroup(handler), config.workerGroup(),
                "handler.workerGroup", JobInputValidator.MAX_WORKER_GROUP_LENGTH);
        String displayName = JobInputValidator.defaultOrWithinLength(
                handler.displayName(), name, "handler.displayName", JobInputValidator.MAX_DISPLAY_NAME_LENGTH);
        String description = JobInputValidator.validateOptionalWithinLength(
                handler.description(), "handler.description", JobInputValidator.MAX_DESCRIPTION_LENGTH);
        JobInputValidator.requireWithinLength(
                handler.triggerConfig(), "handler.triggerConfig", JobInputValidator.MAX_JSON_PAYLOAD_LENGTH);
        JobInputValidator.requireWithinLength(
                handler.defaultParams(), "handler.defaultParams", JobInputValidator.MAX_JSON_PAYLOAD_LENGTH);
        String paramsSchema = generateSchemaQuietly(handler);
        return new HandlerRegistration(
                tenantId,
                name,
                workerGroup,
                displayName,
                description,
                handler.triggerType(),
                handler.triggerConfig(),
                handler.defaultParams(),
                paramsSchema,
                handler.overlappingPolicy(),
                handler.misfirePolicy(),
                handler.misfireThresholdMs(),
                handler.maxConcurrency(),
                handler.maxQueueSize(),
                handler.maxRetries(),
                handler.retryBackoffMs(),
                handler.failoverMaxRetries(),
                handler.timeoutMs(),
                handler.enabled(),
                handler.alertFailureThreshold(),
                handler.alertCooldownMs(),
                handler.executionMode(),
                handler.shardMaxConcurrency(),
                handler.shardFailFast(),
                handler.shardReduceOnPartialFailure()
        );
    }

    private JobExecution buildScheduledExecution(JobDefinition definition, long scheduledAt, long nowMs) {
        return new JobExecution(
                idGenerator.generate(),
                definition.tenantId(),
                definition.id(),
                definition.definitionKey(),
                definition.workerGroup(),
                definition.handlerName(),
                TriggerSource.SCHEDULED,
                null,
                JobExecutionStatus.PENDING,
                scheduledAt,
                null,
                null,
                1,
                definition.maxRetries(),
                0,
                null,
                false,
                null,
                definition.defaultParams(),
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                nowMs,
                nowMs
        );
    }

    private void runSchedulerLoop() {
        long scanIntervalMs = config.schedulerScanInterval().toMillis();
        long sweepIntervalNanos = config.leaseSweepInterval().toNanos();
        long retentionIntervalNanos = config.retentionInterval().toNanos();
        // 后台周期节拍采用真实单调 nanoTime，避免测试期推进 Clock 时误触发租约过期扫描或 Retention；
        // 首次 Retention 延迟上限收口至 1 分钟，消除进程重启后等待整个 retentionInterval（默认 1h）的清扫盲区
        long nextSweepNano = System.nanoTime() + sweepIntervalNanos;
        long initialRetentionDelayNanos = Math.min(retentionIntervalNanos, TimeUnit.MINUTES.toNanos(1));
        long nextRetentionNano = System.nanoTime() + initialRetentionDelayNanos;
        while (running.get()) {
            try {
                scanDueDefinitionsOnce();
            } catch (Exception e) {
                log.error("ateng-job 调度扫描循环发生未预期异常，稍后重试: nodeId={}", config.nodeId(), e);
            }
            if (System.nanoTime() - nextSweepNano >= 0L) {
                nextSweepNano = System.nanoTime() + sweepIntervalNanos;
                try {
                    markOfflineNodesOnce();
                } catch (Exception e) {
                    log.error("ateng-job 节点离线判定异常: nodeId={}", config.nodeId(), e);
                }
                try {
                    sweepExpiredLeasesOnce();
                } catch (Exception e) {
                    log.error("ateng-job 过期租约巡检异常: nodeId={}", config.nodeId(), e);
                }
            }
            if (config.retentionEnabled() && System.nanoTime() - nextRetentionNano >= 0L) {
                nextRetentionNano = System.nanoTime() + retentionIntervalNanos;
                try {
                    runRetentionCleanupOnce();
                } catch (Exception e) {
                    log.error("ateng-job Retention 自动清理异常: nodeId={}", config.nodeId(), e);
                }
            }
            long remainingSweepMs = Math.max(1L, TimeUnit.NANOSECONDS.toMillis(nextSweepNano - System.nanoTime()));
            long sleepMs = Math.min(scanIntervalMs, remainingSweepMs);
            if (config.retentionEnabled()) {
                long remainingRetentionMs = Math.max(
                        1L, TimeUnit.NANOSECONDS.toMillis(nextRetentionNano - System.nanoTime()));
                sleepMs = Math.min(sleepMs, remainingRetentionMs);
            }
            awaitSchedulerInterval(sleepMs);
        }
    }

    private void runHeartbeatLoop() {
        long hbIntervalNanos = config.heartbeatInterval().toNanos();
        long nextHbNano = System.nanoTime() + hbIntervalNanos;
        long tickMs = Math.min(TIMEOUT_WATCHDOG_TICK_MS, Math.max(10L, config.heartbeatInterval().toMillis()));
        while (auxiliaryLoopsRunning.get()) {
            if (config.workerEnabled()) {
                try {
                    checkTimeoutsOnce();
                } catch (Exception e) {
                    log.error("ateng-job 硬超时看门狗检查异常: nodeId={}", config.nodeId(), e);
                }
            }
            if (System.nanoTime() - nextHbNano >= 0L) {
                nextHbNano = System.nanoTime() + hbIntervalNanos;
                if (config.workerEnabled()) {
                    try {
                        sendExecutionHeartbeatOnce();
                    } catch (Exception e) {
                        log.warn("ateng-job 批量租约心跳上报失败，下轮重试: nodeId={}", config.nodeId(), e);
                    }
                }
                if (sendNodeHeartbeatOnceQuietly() && running.get() && !pendingRemoteRegistrations.isEmpty()) {
                    flushPendingRemoteRegistrationsOnce();
                }
            }
            long remainingHbMs = Math.max(1L, TimeUnit.NANOSECONDS.toMillis(nextHbNano - System.nanoTime()));
            awaitHeartbeatInterval(Math.min(tickMs, remainingHbMs));
        }
    }

    private void runLogFlushLoop() {
        long logFlushIntervalNanos = config.logFlushInterval().toNanos();
        long nextLogFlushNano = System.nanoTime() + logFlushIntervalNanos;
        while (auxiliaryLoopsRunning.get()) {
            long waitMs = Math.max(1L, TimeUnit.NANOSECONDS.toMillis(nextLogFlushNano - System.nanoTime()));
            awaitLogFlushInterval(waitMs);
            if (!auxiliaryLoopsRunning.get()) {
                return;
            }
            if (System.nanoTime() - nextLogFlushNano >= 0L) {
                nextLogFlushNano = System.nanoTime() + logFlushIntervalNanos;
                try {
                    flushInFlightLogsOnce();
                } catch (Exception e) {
                    log.warn("ateng-job 在途执行日志定时刷盘异常，下轮重试: nodeId={}", config.nodeId(), e);
                }
            }
        }
    }

    /**
     * 立即将在途执行实例缓冲区中攒批的结构化日志刷写至 {@link ExecutionTransport#appendLogs}。
     */
    public void flushInFlightLogsOnce() {
        for (InFlightExecution inFlight : inFlightExecutions.values()) {
            inFlight.logBuffer.flush();
        }
    }

    private void signalLogFlushStop() {
        logFlushLock.lock();
        try {
            logFlushStopCondition.signalAll();
        } finally {
            logFlushLock.unlock();
        }
    }

    private void awaitLogFlushInterval(long intervalMs) {
        logFlushLock.lock();
        try {
            if (auxiliaryLoopsRunning.get()) {
                logFlushStopCondition.await(intervalMs, TimeUnit.MILLISECONDS);
            }
        } catch (InterruptedException e) {
            if (!auxiliaryLoopsRunning.get()) {
                Thread.currentThread().interrupt();
            }
        } finally {
            logFlushLock.unlock();
        }
    }

    private boolean sendNodeHeartbeatOnceQuietly() {
        try {
            sendNodeHeartbeatOnce();
            return true;
        } catch (Exception e) {
            log.warn("ateng-job WorkerNode 心跳上报失败，下轮重试: nodeId={}", config.nodeId(), e);
            return false;
        }
    }

    private void recordRemoteRegistrationFailure(PendingRemoteRegistration pending,
                                                 long nowMs,
                                                 long baseBackoffMs,
                                                 RuntimeException ex,
                                                 boolean duringStartup) {
        if (ex instanceof TransportException transportEx && !transportEx.isRetryable()) {
            long nextDelayMs = pending.recordNonRetryableFailure(nowMs, baseBackoffMs);
            if (duringStartup) {
                log.error("ateng-job 纯远程 Worker 启动期上报 JobHandler 元数据被中心确定性拒绝"
                                + "（已按默认容错模式放行宿主启动并将于后台限频重试；如需启动期强阻断请开启 "
                                + "ateng.job.remote.fail-fast-on-startup-register=true）: "
                                + "nodeId={}, workerGroup={}, handlerCount={}, statusCode={}, errorCode={}, "
                                + "nextRetryInMs={}, reason={}",
                        config.nodeId(), pending.workerGroup, pending.registrations.size(),
                        transportEx.statusCode(), transportEx.errorCode(), nextDelayMs, transportEx.getMessage());
            } else {
                log.error("ateng-job 纯远程 Worker 后台补偿上报 JobHandler 元数据仍被中心确定性拒绝"
                                + "（请检查机器鉴权令牌、HMAC 分组密钥或网络代理配置，已降频退避等待重试）: "
                                + "nodeId={}, workerGroup={}, handlerCount={}, statusCode={}, errorCode={}, "
                                + "consecutiveFailures={}, nextRetryInMs={}, reason={}",
                        config.nodeId(), pending.workerGroup, pending.registrations.size(),
                        transportEx.statusCode(), transportEx.errorCode(),
                        pending.consecutiveNonRetryableFailures(), nextDelayMs, transportEx.getMessage());
            }
            return;
        }
        pending.recordTransientFailure();
        if (duringStartup) {
            log.warn("ateng-job 纯远程 Worker 启动期上报 JobHandler 元数据暂不可达"
                            + "（已放行宿主启动，待心跳恢复连通后将自动补偿建档）: "
                            + "nodeId={}, workerGroup={}, handlerCount={}, reason={}",
                    config.nodeId(), pending.workerGroup, pending.registrations.size(), ex.getMessage());
        } else {
            log.warn("ateng-job 纯远程 Worker 后台补偿上报 JobHandler 元数据失败，待下轮心跳重试: "
                            + "nodeId={}, workerGroup={}, handlerCount={}, reason={}",
                    config.nodeId(), pending.workerGroup, pending.registrations.size(), ex.getMessage());
        }
    }

    private static long computeNonRetryableBackoffMs(long baseBackoffMs, int consecutiveFailures) {
        long safeBase = Math.max(1L, Math.min(baseBackoffMs, REMOTE_REGISTER_NON_RETRYABLE_MAX_BACKOFF_MS));
        int shift = Math.min(5, Math.max(0, consecutiveFailures - 1));
        long multiplied = safeBase;
        for (int i = 0; i < shift; i++) {
            if (multiplied >= REMOTE_REGISTER_NON_RETRYABLE_MAX_BACKOFF_MS / 2L) {
                return REMOTE_REGISTER_NON_RETRYABLE_MAX_BACKOFF_MS;
            }
            multiplied *= 2L;
        }
        return Math.min(REMOTE_REGISTER_NON_RETRYABLE_MAX_BACKOFF_MS, multiplied);
    }

    private static final class PendingRemoteRegistration {

        private final String workerGroup;
        private final List<HandlerRegistration> registrations;
        private final AtomicInteger consecutiveNonRetryableFailures = new AtomicInteger(0);
        private volatile long nextRetryAtMs = 0L;

        private PendingRemoteRegistration(String workerGroup, List<HandlerRegistration> registrations) {
            this.workerGroup = workerGroup;
            this.registrations = List.copyOf(registrations);
        }

        private boolean isDueForRetry(long nowMs) {
            long target = this.nextRetryAtMs;
            return target <= 0L || nowMs >= target;
        }

        private long recordNonRetryableFailure(long nowMs, long baseBackoffMs) {
            int failures = consecutiveNonRetryableFailures.incrementAndGet();
            long delayMs = computeNonRetryableBackoffMs(baseBackoffMs, failures);
            this.nextRetryAtMs = saturatedAdd(nowMs, delayMs);
            return delayMs;
        }

        private void recordTransientFailure() {
            consecutiveNonRetryableFailures.set(0);
            this.nextRetryAtMs = 0L;
        }

        private int consecutiveNonRetryableFailures() {
            return consecutiveNonRetryableFailures.get();
        }
    }

    private void signalHeartbeatStop() {
        heartbeatLock.lock();
        try {
            heartbeatStopCondition.signalAll();
        } finally {
            heartbeatLock.unlock();
        }
    }

    private void awaitHeartbeatInterval(long intervalMs) {
        heartbeatLock.lock();
        try {
            if (auxiliaryLoopsRunning.get()) {
                heartbeatStopCondition.await(intervalMs, TimeUnit.MILLISECONDS);
            }
        } catch (InterruptedException e) {
            if (!auxiliaryLoopsRunning.get()) {
                Thread.currentThread().interrupt();
            }
        } finally {
            heartbeatLock.unlock();
        }
    }

    private void signalSchedulerStop() {
        schedulerLock.lock();
        try {
            schedulerStopCondition.signalAll();
        } finally {
            schedulerLock.unlock();
        }
    }

    private void awaitSchedulerInterval(long intervalMs) {
        schedulerLock.lock();
        try {
            if (running.get()) {
                schedulerStopCondition.await(intervalMs, TimeUnit.MILLISECONDS);
            }
        } catch (InterruptedException e) {
            if (!running.get()) {
                Thread.currentThread().interrupt();
            }
        } finally {
            schedulerLock.unlock();
        }
    }

    /**
     * 在共享截止时间内等待后台循环线程自然退出；仅在截止时间耗尽仍存活时才发出兜底中断，
     * 避免粗暴中断正在执行正常 JDBC 收尾的线程。
     *
     * @return 若等待过程中当前线程收到中断信号则返回 {@code true}
     */
    private static boolean joinUntilDeadline(Thread thread, long deadlineNanos) {
        if (thread == null || !thread.isAlive()) {
            return false;
        }
        boolean interrupted = false;
        long remainingMs = remainingMillis(deadlineNanos);
        if (remainingMs > 0L) {
            try {
                thread.join(remainingMs);
            } catch (InterruptedException e) {
                interrupted = true;
            }
        }
        if (thread.isAlive()) {
            thread.interrupt();
            try {
                thread.join(200L);
            } catch (InterruptedException e) {
                interrupted = true;
            }
        }
        return interrupted;
    }

    private static long remainingMillis(long deadlineNanos) {
        long remainingNanos = deadlineNanos - System.nanoTime();
        if (remainingNanos <= 0L) {
            return 0L;
        }
        return Math.max(1L, TimeUnit.NANOSECONDS.toMillis(remainingNanos));
    }

    private Set<String> activeWorkerGroups() {
        Set<String> groups = new LinkedHashSet<>();
        groups.add(config.workerGroup());
        for (JobHandler<?> handler : handlerRegistry.all()) {
            groups.add(resolveWorkerGroup(handler));
        }
        return groups;
    }

    private void runPullLoop() {
        long minBackoffMs = config.pollMinBackoff().toMillis();
        long maxBackoffMs = config.pollMaxBackoff().toMillis();
        long backoffMs = minBackoffMs;

        while (running.get()) {
            // 在 pollOnce 前先原子清零待处理唤醒标记，确保 pollOnce 期间新到达的 notifyDue 绝不丢失
            consumeWakeupPending();
            try {
                int claimedCount = pollOnce();
                if (claimedCount > 0) {
                    backoffMs = minBackoffMs;
                    continue;
                }
                boolean wokenBySignal = awaitWakeup(backoffMs);
                backoffMs = wokenBySignal ? minBackoffMs : Math.min(maxBackoffMs, backoffMs * 2L);
            } catch (Exception e) {
                log.error("ateng-job 拉取循环发生未预期异常，稍后重试: nodeId={}", config.nodeId(), e);
                boolean wokenBySignal = awaitWakeup(backoffMs);
                backoffMs = wokenBySignal ? minBackoffMs : Math.min(maxBackoffMs, backoffMs * 2L);
            }
        }
    }

    private int pollOnce() {
        int totalClaimed = 0;
        Set<String> groups = activeWorkerGroups();
        long configuredLongPollWaitMs = config.claimLongPollWait().toMillis();
        // 单工作组原样透传长轮询上限；多工作组串行轮询时均分单次挂起时长避免单个工作组长期饿死其他工作组
        long effectiveLongPollWaitMs = configuredLongPollWaitMs > 0L && groups.size() > 1
                ? Math.max(100L, configuredLongPollWaitMs / groups.size())
                : configuredLongPollWaitMs;
        for (String group : groups) {
            if (!running.get()) {
                break;
            }
            List<String> handlerNames = handlerRegistry.handlerNamesForGroup(group, config.workerGroup());
            if (handlerNames.isEmpty()) {
                continue;
            }
            int permits = acquirePermits(config.claimBatchSize());
            if (permits == 0) {
                break;
            }
            int usedPermits = 0;
            try {
                long nowMs = clock.millis();
                long leaseUntilMs = nowMs + config.leaseDuration().toMillis();
                List<ClaimedExecution> claimed = executionTransport.claimBatch(
                        config.nodeId(), group, handlerNames, nowMs, leaseUntilMs, permits, effectiveLongPollWaitMs);
                if (!claimed.isEmpty()) {
                    notifyClaimedQuietly(group, claimed.size());
                }
                for (ClaimedExecution execution : claimed) {
                    usedPermits++;
                    totalClaimed++;
                    dispatchExecution(execution);
                }
            } finally {
                int unused = permits - usedPermits;
                if (unused > 0) {
                    concurrencySlots.release(unused);
                }
            }
        }
        return totalClaimed;
    }

    private int acquirePermits(int maxBatch) {
        int acquired = 0;
        while (acquired < maxBatch && concurrencySlots.tryAcquire()) {
            acquired++;
        }
        return acquired;
    }

    private void dispatchExecution(ClaimedExecution execution) {
        ExecutionLogBuffer logBuffer = new ExecutionLogBuffer(
                execution.id(),
                execution.attempt(),
                execution.tenantId(),
                clock,
                config.logBatchSize(),
                config.logMaxLinesPerExecution(),
                this::flushLogsQuietly
        );
        InFlightExecution inFlight = new InFlightExecution(execution, logBuffer);
        inFlightExecutions.put(execution.id(), inFlight);
        emitEvent(new ExecutionEvent(
                ExecutionEventType.EXECUTION_STARTED,
                execution.id(),
                execution.tenantId(),
                execution.definitionKey(),
                execution.workerGroup(),
                execution.handlerName(),
                execution.attempt(),
                execution.startedAt(),
                null,
                null,
                null
        ));
        try {
            workerHandle.executor().execute(() -> executeClaimed(inFlight));
        } catch (RuntimeException ex) {
            inFlightExecutions.remove(execution.id(), inFlight);
            releaseSlotOnce(inFlight);
            throw ex;
        }
    }

    private void executeClaimed(InFlightExecution inFlight) {
        ClaimedExecution execution = inFlight.execution;
        boolean mirrorEnabled = config.mirrorLogToSlf4j();
        Logger executionLogger = mirrorEnabled
                ? LoggerFactory.getLogger(EXECUTION_LOGGER_PREFIX + sanitizeLoggerSegment(execution.definitionKey()))
                : null;
        JobContext context = new JobContext(
                execution.id(),
                execution.tenantId(),
                execution.definitionKey(),
                execution.workerGroup(),
                execution.attempt(),
                execution.scheduledAt(),
                execution.traceParent(),
                inFlight.cancelled,
                (level, message) -> {
                    boolean accepted = inFlight.logBuffer.append(level, message);
                    if (accepted && executionLogger != null) {
                        mirrorExecutionLog(executionLogger, execution, level, message);
                    }
                },
                (level, message) -> inFlight.logBuffer.append(level, message)
        );

        // 若在执行器排队期间已被看门狗超时强杀、判定失权或停机驱逐，直接跳过 Handler 调用并释放槽位
        if (inFlight.settled.get() || inFlight.timedOut.get() || inFlight.leaseLost.get()
                || inFlight.shutdownEvicted.get()) {
            inFlight.finishedLatch.countDown();
            inFlightExecutions.remove(execution.id(), inFlight);
            releaseSlotOnce(inFlight);
            return;
        }

        inFlight.bindWorkerThread(Thread.currentThread());
        logExecutionStarted(execution);

        JobResult result;
        boolean retryable = false;
        JobObservationListener.ExecutionScope scope = openObservationScopeQuietly(context);
        try {
            JobHandler<?> handler = handlerRegistry.find(execution.handlerName())
                    .orElseThrow(() -> new IllegalStateException("本地未找到已注册的 JobHandler: " + execution.handlerName()));
            result = invokeHandlerForExecution(handler, execution, context, inFlight);
            if (result == null) {
                result = JobResult.ok();
            }
            if (!result.success()) {
                retryable = true;
            }
        } catch (NonRetryableJobException ex) {
            result = JobResult.failed(ex.getErrorCode(), safeMessage(ex), stackTraceOf(ex));
            retryable = false;
        } catch (InterruptedException ex) {
            result = JobResult.failed("INTERRUPTED", safeMessage(ex), stackTraceOf(ex));
            retryable = false;
        } catch (Error err) {
            result = JobResult.failed("FATAL_ERROR", safeMessage(err), stackTraceOf(err));
            retryable = false;
        } catch (Throwable ex) {
            result = JobResult.failed("HANDLER_EXCEPTION", safeMessage(ex), stackTraceOf(ex));
            retryable = !isFatalException(ex);
        } finally {
            closeObservationScopeQuietly(scope);
            inFlight.unbindWorkerThreadAndClearInterrupt();
            inFlight.finishedLatch.countDown();
            inFlight.logBuffer.flush();
        }

        // 若超时看门狗已抢先结算并释放槽位，本线程直接退出以杜绝双结算与重复归还许可
        if (!inFlight.settled.compareAndSet(false, true)) {
            return;
        }

        inFlightExecutions.remove(execution.id(), inFlight);
        try {
            if (inFlight.leaseLost.get()) {
                return;
            }

            long finishedAt = clock.millis();
            if (inFlight.timedOut.get()) {
                completeAsFailed(
                        execution,
                        finishedAt,
                        "TIMEOUT",
                        "任务执行超过硬超时阈值并在宽限期内收尾",
                        result.errorStack()
                );
                return;
            }
            if (inFlight.cancelRequestedBySignal.get()) {
                completeAsCancelled(execution, finishedAt, "CANCELLED", "收到协作式取消信号并已退出");
                return;
            }
            if (result.success()) {
                String normalizedOutput;
                try {
                    normalizedOutput = JobInputValidator.validateOutputJson(
                            jsonCodec, result.output(), config.maxOutputBytes());
                    completeAsSucceeded(execution, finishedAt, result.summary(), normalizedOutput);
                } catch (JobValidationException outputEx) {
                    // 无论 Worker 侧还是中心/存储侧判定输出超限或非法 JSON，均直接结算为不可重试终态失败，绝不写入残缺 JSON
                    completeAsFailed(execution, finishedAt, outputEx.errorCode(), outputEx.getMessage(), null);
                }
                return;
            }

            int retriesUsed = businessRetriesUsed(execution);
            if (retryable && retriesUsed < execution.maxRetries()) {
                long delayMs = RetryBackoffCalculator.computeDelayMs(execution.retryBackoffMs(), retriesUsed + 1);
                boolean rescheduled = executionTransport.retry(new ExecutionRetryRequest(
                        execution.id(),
                        execution.leaseOwner(),
                        execution.attempt(),
                        saturatedAdd(finishedAt, delayMs),
                        finishedAt,
                        result.errorCode(),
                        result.errorMessage(),
                        result.errorStack()
                ));
                if (rescheduled) {
                    log.warn("[AtengJob] 任务执行失败，准备退避重试: definitionKey={}, executionId={}, attempt={}, retryDelayMs={}, errorCode={}, error={}",
                            execution.definitionKey(), execution.id(), execution.attempt(), delayMs,
                            result.errorCode(), result.errorMessage());
                    notifyRetriedQuietly(execution);
                    // 仅零退避重试在当下立即唤醒；存在退避延迟的重试交由调度扫描在到期瞬间唤醒，避免提前空唤
                    if (delayMs <= 0L) {
                        wakeupNotifier.notifyDue(execution.workerGroup());
                    }
                } else if (!inFlight.leaseLost.get()) {
                    // 若仍持有租约但 retry 被 cancel_requested=0 拒绝，直接按协作取消收口（失权场景会被 complete Fencing 拦截）
                    completeAsCancelled(execution, finishedAt, "CANCELLED", "重试前检测到取消请求并已退出");
                }
                return;
            }

            completeAsFailed(execution, finishedAt, result.errorCode(), result.errorMessage(), result.errorStack());
        } finally {
            releaseSlotOnce(inFlight);
        }
    }

    private void completeAsSucceeded(ClaimedExecution execution,
                                     long finishedAt,
                                     String summary,
                                     String outputJson) {
        CompleteResult result = executionTransport.completeWithEvents(new ExecutionCompletion(
                execution.id(),
                execution.leaseOwner(),
                execution.attempt(),
                JobExecutionStatus.SUCCEEDED,
                finishedAt,
                summary,
                null,
                null,
                null,
                outputJson
        ));
        if (result.settled()) {
            logExecutionSucceeded(execution, finishedAt, summary);
            emitEvent(new ExecutionEvent(
                    ExecutionEventType.EXECUTION_SUCCEEDED,
                    execution.id(),
                    execution.tenantId(),
                    execution.definitionKey(),
                    execution.workerGroup(),
                    execution.handlerName(),
                    execution.attempt(),
                    finishedAt,
                    summary,
                    null,
                    null
            ));
            for (ExecutionEvent followUp : result.followUpEvents()) {
                emitEvent(followUp);
            }
            notifyCompletedQuietly(execution, JobExecutionStatus.SUCCEEDED, finishedAt);
            notifyWakeupGroups(execution.workerGroup(), result.wakeupWorkerGroups());
            if (result.affectedWorkflowRunId() != null) {
                advanceWorkflowRunQuietly(result.affectedWorkflowRunId());
            }
        }
    }

    private void completeAsFailed(ClaimedExecution execution,
                                  long finishedAt,
                                  String errorCode,
                                  String errorMessage,
                                  String errorStack) {
        CompleteResult result = executionTransport.completeWithEvents(new ExecutionCompletion(
                execution.id(),
                execution.leaseOwner(),
                execution.attempt(),
                JobExecutionStatus.FAILED,
                finishedAt,
                null,
                errorCode,
                errorMessage,
                errorStack
        ));
        if (result.settled()) {
            long durationMs = Math.max(0L, finishedAt - execution.startedAt());
            log.error("[AtengJob] 任务执行失败进入终态: definitionKey={}, executionId={}, attempt={}, durationMs={}, errorCode={}, error={}",
                    execution.definitionKey(), execution.id(), execution.attempt(), durationMs, errorCode, errorMessage);
            emitEvent(new ExecutionEvent(
                    ExecutionEventType.EXECUTION_FAILED,
                    execution.id(),
                    execution.tenantId(),
                    execution.definitionKey(),
                    execution.workerGroup(),
                    execution.handlerName(),
                    execution.attempt(),
                    finishedAt,
                    null,
                    errorCode,
                    errorMessage
            ));
            for (ExecutionEvent followUp : result.followUpEvents()) {
                emitEvent(followUp);
            }
            notifyCompletedQuietly(execution, JobExecutionStatus.FAILED, finishedAt);
            notifyWakeupGroups(execution.workerGroup(), result.wakeupWorkerGroups());
            if (result.affectedWorkflowRunId() != null) {
                advanceWorkflowRunQuietly(result.affectedWorkflowRunId());
            }
        }
    }

    private void completeAsCancelled(ClaimedExecution execution,
                                     long finishedAt,
                                     String errorCode,
                                     String errorMessage) {
        CompleteResult result = executionTransport.completeWithEvents(new ExecutionCompletion(
                execution.id(),
                execution.leaseOwner(),
                execution.attempt(),
                JobExecutionStatus.CANCELLED,
                finishedAt,
                null,
                errorCode,
                errorMessage,
                null
        ));
        if (result.settled()) {
            long durationMs = Math.max(0L, finishedAt - execution.startedAt());
            log.warn("[AtengJob] 任务执行已取消: definitionKey={}, executionId={}, attempt={}, durationMs={}, reason={}",
                    execution.definitionKey(), execution.id(), execution.attempt(), durationMs, errorMessage);
            emitEvent(new ExecutionEvent(
                    ExecutionEventType.EXECUTION_CANCELLED,
                    execution.id(),
                    execution.tenantId(),
                    execution.definitionKey(),
                    execution.workerGroup(),
                    execution.handlerName(),
                    execution.attempt(),
                    finishedAt,
                    null,
                    errorCode,
                    errorMessage
            ));
            for (ExecutionEvent followUp : result.followUpEvents()) {
                emitEvent(followUp);
            }
            notifyCompletedQuietly(execution, JobExecutionStatus.CANCELLED, finishedAt);
            notifyWakeupGroups(execution.workerGroup(), result.wakeupWorkerGroups());
            if (result.affectedWorkflowRunId() != null) {
                advanceWorkflowRunQuietly(result.affectedWorkflowRunId());
            }
        }
    }

    private void notifyWakeupGroups(String primaryGroup, Set<String> extraGroups) {
        if (extraGroups == null || extraGroups.isEmpty()) {
            wakeupNotifier.notifyDue(primaryGroup);
            return;
        }
        Set<String> merged = new LinkedHashSet<>();
        merged.add(primaryGroup);
        merged.addAll(extraGroups);
        for (String group : merged) {
            wakeupNotifier.notifyDue(group);
        }
    }

    private void releaseSlotOnce(InFlightExecution inFlight) {
        if (inFlight.slotReleased.compareAndSet(false, true)) {
            concurrencySlots.release();
            signalWakeup();
        }
    }

    private void logExecutionStarted(ClaimedExecution execution) {
        if (isExplicitTrigger(execution.triggerSource())) {
            log.info("[AtengJob] 开始执行任务: definitionKey={}, executionId={}, source={}, attempt={}, nodeId={}",
                    execution.definitionKey(), execution.id(), execution.triggerSource(),
                    execution.attempt(), config.nodeId());
        } else if (log.isDebugEnabled()) {
            log.debug("[AtengJob] 开始执行周期任务: definitionKey={}, executionId={}, source={}, attempt={}, nodeId={}",
                    execution.definitionKey(), execution.id(), execution.triggerSource(),
                    execution.attempt(), config.nodeId());
        }
    }

    private void logExecutionSucceeded(ClaimedExecution execution, long finishedAt, String summary) {
        long durationMs = Math.max(0L, finishedAt - execution.startedAt());
        if (isExplicitTrigger(execution.triggerSource())) {
            log.info("[AtengJob] 任务执行成功: definitionKey={}, executionId={}, source={}, attempt={}, durationMs={}, summary={}",
                    execution.definitionKey(), execution.id(), execution.triggerSource(),
                    execution.attempt(), durationMs, summary);
        } else if (log.isDebugEnabled()) {
            log.debug("[AtengJob] 周期任务执行成功: definitionKey={}, executionId={}, source={}, attempt={}, durationMs={}, summary={}",
                    execution.definitionKey(), execution.id(), execution.triggerSource(),
                    execution.attempt(), durationMs, summary);
        }
    }

    private static boolean isExplicitTrigger(TriggerSource source) {
        return source == TriggerSource.MANUAL || source == TriggerSource.RERUN || source == TriggerSource.ONE_SHOT;
    }

    private static void mirrorExecutionLog(Logger executionLogger,
                                           ClaimedExecution execution,
                                           LogLevel level,
                                           String message) {
        if (level == LogLevel.ERROR) {
            executionLogger.error("[AtengJob][{}][exec={}][attempt={}] {}",
                    execution.definitionKey(), execution.id(), execution.attempt(), message);
        } else if (level == LogLevel.WARN) {
            executionLogger.warn("[AtengJob][{}][exec={}][attempt={}] {}",
                    execution.definitionKey(), execution.id(), execution.attempt(), message);
        } else {
            executionLogger.info("[AtengJob][{}][exec={}][attempt={}] {}",
                    execution.definitionKey(), execution.id(), execution.attempt(), message);
        }
    }

    private static String sanitizeLoggerSegment(String definitionKey) {
        if (definitionKey == null || definitionKey.isBlank()) {
            return "unknown";
        }
        return definitionKey.trim().replaceAll("\\s+", "_");
    }

    private boolean isFatalException(Throwable error) {
        Set<Class<? extends Throwable>> fatalTypes = config.fatalExceptions();
        if (fatalTypes.isEmpty() || error == null) {
            return false;
        }
        Set<Throwable> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        Throwable current = error;
        while (current != null && visited.add(current)) {
            for (Class<? extends Throwable> fatalType : fatalTypes) {
                if (fatalType.isInstance(current)) {
                    return true;
                }
            }
            current = current.getCause();
        }
        return false;
    }

    private int currentRolesMask() {
        EnumSet<NodeRole> roles = EnumSet.noneOf(NodeRole.class);
        if (config.schedulerEnabled()) {
            roles.add(NodeRole.SCHEDULER);
        }
        if (config.workerEnabled()) {
            roles.add(NodeRole.WORKER);
        }
        if (config.consoleEnabled()) {
            roles.add(NodeRole.CONSOLE);
        }
        return NodeRole.toMask(roles);
    }

    private static int businessRetriesUsed(ClaimedExecution execution) {
        return Math.max(0, (execution.attempt() - 1) - execution.failoverAttempts());
    }

    private static long saturatedAdd(long base, long delta) {
        if (delta <= 0L) {
            return base;
        }
        return base > Long.MAX_VALUE - delta ? Long.MAX_VALUE : base + delta;
    }

    private static String[] resolveLocalHost() {
        try {
            InetAddress local = InetAddress.getLocalHost();
            return new String[]{local.getHostName(), local.getHostAddress()};
        } catch (Exception ignored) {
            return new String[]{null, null};
        }
    }

    private static final class InFlightExecution {
        private final ClaimedExecution execution;
        private final AtomicBoolean cancelled = new AtomicBoolean(false);
        private final AtomicBoolean cancelRequestedBySignal = new AtomicBoolean(false);
        private final AtomicBoolean timedOut = new AtomicBoolean(false);
        private final AtomicBoolean leaseLost = new AtomicBoolean(false);
        private final AtomicBoolean leaseRenewalStopped = new AtomicBoolean(false);
        private final AtomicBoolean shutdownEvicted = new AtomicBoolean(false);
        private final AtomicBoolean slotReleased = new AtomicBoolean(false);
        private final AtomicBoolean settled = new AtomicBoolean(false);
        private final CountDownLatch finishedLatch = new CountDownLatch(1);
        private final ExecutionLogBuffer logBuffer;
        private final ReentrantLock interruptLock = new ReentrantLock();
        private final long deadlineMs;
        private volatile long graceDeadlineMs = Long.MAX_VALUE;
        private Thread workerThread;

        private InFlightExecution(ClaimedExecution execution, ExecutionLogBuffer logBuffer) {
            this.execution = execution;
            this.logBuffer = logBuffer;
            this.deadlineMs = execution.timeoutMs() > 0L
                    ? saturatedAdd(execution.startedAt(), execution.timeoutMs())
                    : Long.MAX_VALUE;
        }

        private void bindWorkerThread(Thread thread) {
            interruptLock.lock();
            try {
                this.workerThread = thread;
                if (timedOut.get() || leaseLost.get()) {
                    thread.interrupt();
                }
            } finally {
                interruptLock.unlock();
            }
        }

        private void interruptWorkerThread() {
            interruptLock.lock();
            try {
                if (workerThread != null) {
                    workerThread.interrupt();
                }
            } finally {
                interruptLock.unlock();
            }
        }

        private void unbindWorkerThreadAndClearInterrupt() {
            interruptLock.lock();
            try {
                this.workerThread = null;
                // 与看门狗 interrupt 互斥清理中断标志位，防止平台线程池复用时泄露给后续任务
                Thread.interrupted();
            } finally {
                interruptLock.unlock();
            }
        }
    }

    private JobResult invokeHandlerForExecution(JobHandler<?> handler,
                                                ClaimedExecution execution,
                                                JobContext context,
                                                InFlightExecution inFlight) throws Exception {
        ExecutionKind kind = execution.executionKind();
        if (kind == ExecutionKind.SHARD_MAP) {
            return executeShardMap(requireShardingHandler(handler), execution, context, inFlight);
        }
        if (kind == ExecutionKind.SHARD_TASK) {
            return executeShardTask(requireShardingHandler(handler), execution, context);
        }
        if (kind == ExecutionKind.SHARD_REDUCE) {
            return executeShardReduce(requireShardingHandler(handler), execution, context);
        }
        return invokeHandler(handler, context, execution.paramsSnapshot());
    }

    private static ShardingJobHandler<?, ?> requireShardingHandler(JobHandler<?> handler) {
        if (handler instanceof ShardingJobHandler<?, ?> shardingHandler) {
            return shardingHandler;
        }
        throw new NonRetryableJobException(
                ShardingDefaults.ERROR_CODE_INVALID_SHARDING_HANDLER,
                "处理器 [" + handler.name() + "] 未实现 ShardingJobHandler，无法执行 SHARDING 动态切片阶段"
        );
    }

    /**
     * 执行阶段一 {@code SHARD_MAP}：调用 {@code map()}、落库前全量核验分片数与单片载荷字节护栏、
     * 幂等分批下发子分片并在全部落盘成功后回传 {@link ShardMapMetadata}。
     */
    private <P, S> JobResult executeShardMap(ShardingJobHandler<P, S> handler,
                                             ClaimedExecution execution,
                                             JobContext context,
                                             InFlightExecution inFlight) throws Exception {
        String parentExecutionId = execution.parentExecutionId();
        if (parentExecutionId == null || parentExecutionId.isBlank()) {
            throw new NonRetryableJobException(
                    "INVALID_SHARD_CONTEXT",
                    "SHARD_MAP 执行实例缺少 parentExecutionId: executionId=" + execution.id()
            );
        }
        P params = deserializePayload(execution.paramsSnapshot(), handler.parameterType(), handler.parameterGenericType());
        List<S> rawShards = handler.map(context, params);
        if (inFlight.leaseLost.get() || inFlight.timedOut.get() || inFlight.cancelRequestedBySignal.get()) {
            return JobResult.ok();
        }

        int totalShards = rawShards == null ? 0 : rawShards.size();
        int maxShards = config.shardingMaxShards();
        if (totalShards > maxShards) {
            throw new NonRetryableJobException(
                    ShardingDefaults.ERROR_CODE_SHARD_LIMIT_EXCEEDED,
                    "动态切片数量超出护栏上限（未落库任何半成品分片）: actualShards=" + totalShards
                            + ", maxShards=" + maxShards
            );
        }

        // 1. 落盘前先完成全部分片的序列化与单分片 UTF-8 字节上限核验，越界零写入直转 SHARD_LIMIT_EXCEEDED
        int maxShardBytes = config.shardingMaxShardPayloadBytes();
        List<ShardDispatchItem> dispatchItems = new ArrayList<>(totalShards);
        for (int idx = 0; idx < totalShards; idx++) {
            S shard = rawShards.get(idx);
            String shardJson = shard == null ? null : jsonCodec.toJson(shard);
            if (shardJson != null) {
                int byteLen = shardJson.getBytes(StandardCharsets.UTF_8).length;
                if (byteLen > maxShardBytes) {
                    throw new NonRetryableJobException(
                            ShardingDefaults.ERROR_CODE_SHARD_LIMIT_EXCEEDED,
                            "分片载荷大小超出护栏上限（未落库任何半成品分片）: shardIndex=" + idx
                                    + ", actualBytes=" + byteLen
                                    + ", maxShardPayloadBytes=" + maxShardBytes
                    );
                }
            }
            dispatchItems.add(new ShardDispatchItem(idx, shardJson));
        }

        // 2. 0 分片属于合法空作业：直接回传元数据交由状态机触发空输入 Reduce 或直接 SUCCEEDED
        ShardMapMetadata metadata = new ShardMapMetadata(totalShards, handler.reduceEnabled());
        String metadataJson = jsonCodec.toJson(metadata);
        if (totalShards == 0) {
            return JobResult.ok("mapped 0 shards", metadataJson);
        }

        // 3. 按批幂等下发全部分片（默认每批 500 片），全部批次落盘成功前绝不结算 SHARD_MAP = SUCCEEDED
        int batchSize = config.shardingDispatchBatchSize();
        for (int start = 0; start < totalShards; start += batchSize) {
            if (inFlight.leaseLost.get() || inFlight.timedOut.get() || inFlight.cancelRequestedBySignal.get()) {
                return JobResult.ok();
            }
            List<ShardDispatchItem> chunk = dispatchItems.subList(start, Math.min(totalShards, start + batchSize));
            ShardDispatchResult dispatchRes = executionTransport.dispatchShards(new ShardDispatchRequest(
                    parentExecutionId,
                    execution.id(),
                    execution.leaseOwner(),
                    execution.attempt(),
                    totalShards,
                    chunk,
                    clock.millis()
            ));
            if (!dispatchRes.accepted()) {
                // 下发被拒（租约失权或父作业已被取消）：立即探测心跳确认准确原因，避免取消态被误结为 FAILED
                resolveShardDispatchRejection(execution, inFlight);
                return JobResult.ok();
            }
        }

        return JobResult.ok("mapped " + totalShards + " shards", metadataJson);
    }

    private void resolveShardDispatchRejection(ClaimedExecution execution, InFlightExecution inFlight) {
        try {
            long hbNow = clock.millis();
            HeartbeatResponse hb = executionTransport.heartbeat(new HeartbeatRequest(
                    config.nodeId(),
                    List.of(new HeartbeatRequest.ExecutionLeaseRef(execution.id(), execution.attempt())),
                    saturatedAdd(hbNow, config.leaseDuration().toMillis()),
                    hbNow
            ));
            if (hb.lostLeaseIds() != null && hb.lostLeaseIds().contains(execution.id())) {
                inFlight.leaseLost.set(true);
                inFlight.leaseRenewalStopped.set(true);
                inFlight.cancelled.set(true);
                return;
            }
        } catch (Exception ignored) {
            // 心跳探测失败时按协作取消兜底，若实际已失权后续 complete Fencing 仍会安全拒写
        }
        inFlight.cancelRequestedBySignal.set(true);
        inFlight.cancelled.set(true);
    }

    /**
     * 执行阶段二 {@code SHARD_TASK}：反序列化当前分片强类型载荷并委派至 {@link ShardingJobHandler#process}。
     */
    private <P, S> JobResult executeShardTask(ShardingJobHandler<P, S> handler,
                                              ClaimedExecution execution,
                                              JobContext context) throws Exception {
        String parentExecutionId = execution.parentExecutionId();
        if (parentExecutionId == null || parentExecutionId.isBlank()) {
            throw new NonRetryableJobException(
                    "INVALID_SHARD_CONTEXT",
                    "SHARD_TASK 执行实例缺少 parentExecutionId: executionId=" + execution.id()
            );
        }
        int shardIndex = execution.shardIndex() != null ? execution.shardIndex() : 0;
        int shardTotal = execution.shardTotal() != null ? execution.shardTotal() : 0;
        S shardPayload = deserializePayload(execution.paramsSnapshot(), handler.shardType(), handler.shardGenericType());
        ShardTaskContext<S> shardContext = new ShardTaskContext<>(
                context,
                parentExecutionId,
                execution.rootExecutionId(),
                shardIndex,
                shardTotal,
                shardPayload,
                execution.paramsSnapshot()
        );
        return handler.process(shardContext);
    }

    /**
     * 执行阶段三 {@code SHARD_REDUCE}：基于游标分页构造恒定内存 {@link ShardReduceContext} 并委派至
     * {@link ShardingJobHandler#reduce}。
     */
    private <P, S> JobResult executeShardReduce(ShardingJobHandler<P, S> handler,
                                                ClaimedExecution execution,
                                                JobContext context) throws Exception {
        String parentExecutionId = execution.parentExecutionId();
        if (parentExecutionId == null || parentExecutionId.isBlank()) {
            throw new NonRetryableJobException(
                    "INVALID_SHARD_CONTEXT",
                    "SHARD_REDUCE 执行实例缺少 parentExecutionId: executionId=" + execution.id()
            );
        }
        ShardSummaryStats summary = executionTransport.getShardSummary(parentExecutionId);
        ShardReduceContext reduceContext = new ShardReduceContext(
                context,
                parentExecutionId,
                execution.rootExecutionId(),
                summary,
                config.shardingReducePageSize(),
                jsonCodec,
                (afterShardIndex, limit) -> executionTransport.queryShardResults(parentExecutionId, afterShardIndex, limit)
        );
        return handler.reduce(reduceContext);
    }

    private <P> JobResult invokeHandler(JobHandler<P> handler, JobContext context, String paramsSnapshot) throws Exception {
        P params = deserializePayload(paramsSnapshot, handler.parameterType(), handler.parameterGenericType());
        return handler.execute(context, params);
    }

    @SuppressWarnings("unchecked")
    private <T> T deserializePayload(String jsonSnapshot, Class<T> rawType, java.lang.reflect.Type genericType) {
        if (rawType == null || rawType == Void.class || rawType == void.class) {
            return null;
        }
        if (genericType != null && !genericType.equals(rawType)) {
            return (T) jsonCodec.fromJson(jsonSnapshot, genericType);
        }
        return jsonCodec.fromJson(jsonSnapshot, rawType);
    }

    private String generateSchemaQuietly(JobHandler<?> handler) {
        java.lang.reflect.Type genericType = handler.parameterGenericType();
        if (genericType == null || genericType == Void.class || genericType == void.class) {
            return null;
        }
        try {
            return schemaGenerator.generateSchema(genericType);
        } catch (Exception e) {
            log.warn("生成 JobHandler 入参 JSON Schema 失败，已降级为空: handler={}", handler.name(), e);
            return null;
        }
    }

    private void warnUnregisteredDefinitions() {
        // 仅在启用 Worker 角色且持有本地定义存储时按本节点工作组检查，纯远程 Worker 与纯调度/控制台节点跳过
        if (!config.workerEnabled() || definitionStore == null) {
            return;
        }
        try {
            List<JobDefinition> unregistered = findUnregisteredDefinitions(config.workerGroup());
            for (JobDefinition definition : unregistered) {
                log.warn("ateng-job 检测到当前工作组数据库中存在未注册本地处理器的 JobDefinition（已保留不删除）: workerGroup={}, tenantId={}, definitionKey={}, handlerName={}",
                        definition.workerGroup(), definition.tenantId(), definition.definitionKey(), definition.handlerName());
            }
        } catch (Exception e) {
            log.warn("检测未注册 JobDefinition 失败，已忽略", e);
        }
    }

    private JobObservationListener.ExecutionScope openObservationScopeQuietly(JobContext context) {
        try {
            JobObservationListener.ExecutionScope scope = observationListener.beforeExecute(context);
            return scope != null ? scope : JobObservationListener.ExecutionScope.NOOP;
        } catch (Exception e) {
            log.warn("观测监听器 beforeExecute 回调异常: executionId={}", context.executionId(), e);
            return JobObservationListener.ExecutionScope.NOOP;
        }
    }

    private static void closeObservationScopeQuietly(JobObservationListener.ExecutionScope scope) {
        try {
            scope.close();
        } catch (Exception e) {
            log.warn("关闭观测作用域异常", e);
        }
    }

    private void notifyClaimedQuietly(String workerGroup, int count) {
        try {
            observationListener.onClaimed(workerGroup, count);
        } catch (Exception e) {
            log.warn("观测监听器 onClaimed 回调异常: workerGroup={}", workerGroup, e);
        }
    }

    private void notifyCompletedQuietly(ClaimedExecution execution, JobExecutionStatus status, long finishedAt) {
        try {
            long durationMs = Math.max(0L, finishedAt - execution.startedAt());
            observationListener.onCompleted(
                    execution.tenantId(), execution.definitionKey(), execution.workerGroup(), status, durationMs);
        } catch (Exception e) {
            log.warn("观测监听器 onCompleted 回调异常: executionId={}", execution.id(), e);
        }
    }

    private void notifyRetriedQuietly(ClaimedExecution execution) {
        try {
            observationListener.onRetried(
                    execution.tenantId(), execution.definitionKey(), execution.workerGroup());
        } catch (Exception e) {
            log.warn("观测监听器 onRetried 回调异常: executionId={}", execution.id(), e);
        }
    }

    private void notifyScheduleScanQuietly(int advancedCount) {
        try {
            observationListener.onScheduleScan(advancedCount);
        } catch (Exception e) {
            log.warn("观测监听器 onScheduleScan 回调异常", e);
        }
    }

    private void notifyLeaseSweepQuietly(int recovered, int failed, int cancelled) {
        try {
            observationListener.onLeaseSweep(recovered, failed, cancelled);
        } catch (Exception e) {
            log.warn("观测监听器 onLeaseSweep 回调异常", e);
        }
    }

    private boolean flushLogsQuietly(List<ExecutionLogEntry> entries) {
        if (entries.isEmpty()) {
            return true;
        }
        try {
            executionTransport.appendLogs(entries);
            return true;
        } catch (Exception e) {
            log.warn("刷写执行日志失败，已保留批次待后续重试且不影响主状态机收口", e);
            return false;
        }
    }

    private void emitEvent(ExecutionEvent event) {
        try {
            eventSink.onEvent(event);
        } catch (Exception e) {
            log.warn("旁路 ExecutionEventSink 回调异常: type={}, executionId={}",
                    event.type(), event.executionId(), e);
        }
    }

    private void consumeWakeupPending() {
        loopLock.lock();
        try {
            wakeupPending = false;
        } finally {
            loopLock.unlock();
        }
    }

    private void signalWakeup() {
        loopLock.lock();
        try {
            wakeupPending = true;
            wakeupCondition.signalAll();
        } finally {
            loopLock.unlock();
        }
    }

    private boolean awaitWakeup(long timeoutMs) {
        loopLock.lock();
        try {
            if (wakeupPending) {
                wakeupPending = false;
                return true;
            }
            if (!running.get()) {
                return false;
            }
            wakeupCondition.await(timeoutMs, TimeUnit.MILLISECONDS);
            boolean woken = wakeupPending;
            wakeupPending = false;
            return woken;
        } catch (InterruptedException e) {
            if (!running.get()) {
                Thread.currentThread().interrupt();
            }
            return false;
        } finally {
            loopLock.unlock();
        }
    }

    private static String safeMessage(Throwable ex) {
        String msg = ex.getMessage();
        return msg == null || msg.isBlank() ? ex.getClass().getSimpleName() : msg;
    }

    private static String stackTraceOf(Throwable ex) {
        StringWriter sw = new StringWriter();
        ex.printStackTrace(new PrintWriter(sw));
        return sw.toString();
    }

    public static final class Builder {
        private Clock clock = Clock.systemUTC();
        private JobEngineConfig config = JobEngineConfig.builder().build();
        private final JobHandlerRegistry handlerRegistry = new JobHandlerRegistry();
        private JobDefinitionStore definitionStore;
        private JobExecutionStore executionStore;
        private WorkerNodeStore workerNodeStore = WorkerNodeStore.noop();
        private RetentionStore retentionStore = RetentionStore.noop();
        private ExclusionCalendarStore calendarStore = ExclusionCalendarStore.noop();
        private DefinitionRevisionStore definitionRevisionStore = DefinitionRevisionStore.noop();
        private WorkflowDefinitionStore workflowDefinitionStore = WorkflowDefinitionStore.noop();
        private WorkflowRevisionStore workflowRevisionStore = WorkflowRevisionStore.noop();
        private WorkflowRunStore workflowRunStore = WorkflowRunStore.noop();
        private final List<WorkflowConditionEvaluator> workflowConditionEvaluators = new ArrayList<>();
        private ExecutionTransport executionTransport;
        private ScheduleWakeupNotifier wakeupNotifier = new InMemoryScheduleWakeupNotifier();
        private TransactionHookRegistry transactionHookRegistry = TransactionHookRegistry.immediate();
        private JobLogStore logStore;
        private ExecutionEventSink eventSink;
        private JobJsonCodec jsonCodec;
        private JobSchemaGenerator schemaGenerator;
        private JobObservationListener observationListener;
        private TraceContextProvider traceContextProvider;
        private JobClient jobClient;
        private WorkflowClient workflowClient;

        public Builder clock(Clock clock) {
            this.clock = clock;
            return this;
        }

        public Builder config(JobEngineConfig config) {
            this.config = config;
            return this;
        }

        public Builder registerHandler(JobHandler<?> handler) {
            this.handlerRegistry.register(handler);
            return this;
        }

        public Builder definitionStore(JobDefinitionStore definitionStore) {
            this.definitionStore = definitionStore;
            return this;
        }

        public Builder executionStore(JobExecutionStore executionStore) {
            this.executionStore = executionStore;
            return this;
        }

        public Builder workerNodeStore(WorkerNodeStore workerNodeStore) {
            this.workerNodeStore = workerNodeStore;
            return this;
        }

        public Builder retentionStore(RetentionStore retentionStore) {
            this.retentionStore = retentionStore;
            return this;
        }

        public Builder calendarStore(ExclusionCalendarStore calendarStore) {
            this.calendarStore = calendarStore;
            return this;
        }

        public Builder definitionRevisionStore(DefinitionRevisionStore definitionRevisionStore) {
            this.definitionRevisionStore = definitionRevisionStore;
            return this;
        }

        public Builder workflowDefinitionStore(WorkflowDefinitionStore workflowDefinitionStore) {
            this.workflowDefinitionStore = workflowDefinitionStore;
            return this;
        }

        public Builder workflowRevisionStore(WorkflowRevisionStore workflowRevisionStore) {
            this.workflowRevisionStore = workflowRevisionStore;
            return this;
        }

        public Builder workflowRunStore(WorkflowRunStore workflowRunStore) {
            this.workflowRunStore = workflowRunStore;
            return this;
        }

        public Builder workflowConditionEvaluator(WorkflowConditionEvaluator evaluator) {
            if (evaluator != null) {
                this.workflowConditionEvaluators.add(evaluator);
            }
            return this;
        }

        public Builder workflowConditionEvaluators(java.util.Collection<WorkflowConditionEvaluator> evaluators) {
            if (evaluators != null) {
                for (WorkflowConditionEvaluator evaluator : evaluators) {
                    if (evaluator != null) {
                        this.workflowConditionEvaluators.add(evaluator);
                    }
                }
            }
            return this;
        }

        public Builder executionTransport(ExecutionTransport executionTransport) {
            this.executionTransport = executionTransport;
            return this;
        }

        public Builder wakeupNotifier(ScheduleWakeupNotifier wakeupNotifier) {
            this.wakeupNotifier = wakeupNotifier;
            return this;
        }

        /**
         * 配置事务提交后回调注册器（默认 {@link TransactionHookRegistry#immediate()}）。
         *
         * @param transactionHookRegistry 事务钩子注册器，如 {@code ThreadBoundConnectionProvider}
         * @return 当前构建器
         */
        public Builder transactionHookRegistry(TransactionHookRegistry transactionHookRegistry) {
            this.transactionHookRegistry = transactionHookRegistry;
            return this;
        }

        public Builder logStore(JobLogStore logStore) {
            this.logStore = logStore;
            return this;
        }

        public Builder eventSink(ExecutionEventSink eventSink) {
            this.eventSink = eventSink;
            return this;
        }

        public Builder jsonCodec(JobJsonCodec jsonCodec) {
            this.jsonCodec = jsonCodec;
            return this;
        }

        public Builder schemaGenerator(JobSchemaGenerator schemaGenerator) {
            this.schemaGenerator = schemaGenerator;
            return this;
        }

        public Builder observationListener(JobObservationListener observationListener) {
            this.observationListener = observationListener;
            return this;
        }

        public Builder traceContextProvider(TraceContextProvider traceContextProvider) {
            this.traceContextProvider = traceContextProvider;
            return this;
        }

        /**
         * 显式注入自定义 {@link JobClient}（例如 M2 纯远程 Worker 模式的 {@code HttpJobClient}）。
         *
         * @param jobClient 客户端门面实现
         * @return 当前构建器
         */
        public Builder jobClient(JobClient jobClient) {
            this.jobClient = jobClient;
            return this;
        }

        /**
         * 显式注入自定义 {@link WorkflowClient}（例如跨库远程 Worker 模式的 {@code HttpWorkflowClient}）。
         */
        public Builder workflowClient(WorkflowClient workflowClient) {
            this.workflowClient = workflowClient;
            return this;
        }

        public JobEngine build() {
            return new JobEngine(this);
        }
    }
}
