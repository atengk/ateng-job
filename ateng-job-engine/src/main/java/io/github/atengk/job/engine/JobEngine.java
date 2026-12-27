package io.github.atengk.job.engine;

import io.github.atengk.job.core.client.JobClient;
import io.github.atengk.job.core.exception.NonRetryableJobException;
import io.github.atengk.job.core.handler.JobContext;
import io.github.atengk.job.core.handler.JobHandler;
import io.github.atengk.job.core.handler.JobHandlerRegistry;
import io.github.atengk.job.core.id.UuidV7Generator;
import io.github.atengk.job.core.model.ClaimedExecution;
import io.github.atengk.job.core.model.DefinitionSource;
import io.github.atengk.job.core.model.ExecutionCompletion;
import io.github.atengk.job.core.model.ExecutionEvent;
import io.github.atengk.job.core.model.ExecutionEventType;
import io.github.atengk.job.core.model.ExecutionLogEntry;
import io.github.atengk.job.core.model.JobDefinition;
import io.github.atengk.job.core.model.JobExecution;
import io.github.atengk.job.core.model.JobExecutionStatus;
import io.github.atengk.job.core.model.JobResult;
import io.github.atengk.job.core.model.TriggerSource;
import io.github.atengk.job.core.schedule.TriggerScheduleCalculator;
import io.github.atengk.job.core.spi.ExecutionEventSink;
import io.github.atengk.job.core.spi.ExecutionTransport;
import io.github.atengk.job.core.spi.JobJsonCodec;
import io.github.atengk.job.core.spi.JobLogStore;
import io.github.atengk.job.core.spi.ScheduleWakeupNotifier;
import io.github.atengk.job.core.spi.TransactionHookRegistry;
import io.github.atengk.job.core.store.JobDefinitionStore;
import io.github.atengk.job.core.store.JobExecutionStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.time.Clock;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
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
    private static final long DEFAULT_ALERT_COOLDOWN_MS = 300_000L;

    private final Clock clock;
    private final JobEngineConfig config;
    private final UuidV7Generator idGenerator;
    private final JobHandlerRegistry handlerRegistry;
    private final JobDefinitionStore definitionStore;
    private final JobExecutionStore executionStore;
    private final ExecutionTransport executionTransport;
    private final ScheduleWakeupNotifier wakeupNotifier;
    private final ExecutionEventSink eventSink;
    private final JobJsonCodec jsonCodec;
    private final TriggerScheduleCalculator scheduleCalculator;
    private final JobClient jobClient;

    private final Semaphore concurrencySlots;
    private final ReentrantLock loopLock = new ReentrantLock();
    private final Condition wakeupCondition = loopLock.newCondition();
    private final ReentrantLock schedulerLock = new ReentrantLock();
    private final Condition schedulerStopCondition = schedulerLock.newCondition();
    private final AtomicBoolean started = new AtomicBoolean(false);
    private final AtomicBoolean running = new AtomicBoolean(false);
    private final List<AutoCloseable> subscriptions = new ArrayList<>();

    private volatile boolean wakeupPending = false;
    private volatile VirtualThreadExecutors.WorkerExecutorHandle workerHandle;
    private volatile Thread pullLoopThread;
    private volatile Thread schedulerLoopThread;

    private JobEngine(Builder builder) {
        this.clock = Objects.requireNonNull(builder.clock, "clock 不能为空");
        this.config = Objects.requireNonNull(builder.config, "config 不能为空");
        this.idGenerator = new UuidV7Generator(clock);
        this.handlerRegistry = builder.handlerRegistry;
        this.definitionStore = Objects.requireNonNull(builder.definitionStore, "definitionStore 不能为空");
        this.executionStore = Objects.requireNonNull(builder.executionStore, "executionStore 不能为空");
        this.executionTransport = Objects.requireNonNull(builder.executionTransport, "executionTransport 不能为空");
        this.wakeupNotifier = Objects.requireNonNull(builder.wakeupNotifier, "wakeupNotifier 不能为空");
        JobLogStore logStore = Objects.requireNonNull(builder.logStore, "logStore 不能为空");
        this.eventSink = builder.eventSink != null ? builder.eventSink : ExecutionEventSink.noop();
        this.jsonCodec = Objects.requireNonNull(builder.jsonCodec, "jsonCodec 不能为空");
        this.scheduleCalculator = new TriggerScheduleCalculator(jsonCodec);
        this.concurrencySlots = new Semaphore(config.maxConcurrency());
        TransactionHookRegistry transactionHookRegistry = builder.transactionHookRegistry != null
                ? builder.transactionHookRegistry
                : TransactionHookRegistry.immediate();
        this.jobClient = new DefaultJobClient(
                clock,
                idGenerator,
                definitionStore,
                executionStore,
                logStore,
                wakeupNotifier,
                transactionHookRegistry,
                jsonCodec);
    }

    public static Builder builder() {
        return new Builder();
    }

    /**
     * 启动引擎：自动发现并按 DB-Wins 建档 {@link JobHandler}，订阅唤醒信号并启动 Pull 循环。
     */
    public void start() {
        if (!started.compareAndSet(false, true)) {
            return;
        }
        // 1. 首次发现本地 JobHandler 并以 DB-Wins 策略建档
        registerDefinitionsIfAbsent();

        running.set(true);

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
        }

        // 3. 按正交开关启动 Active-Active 周期调度扫描线程
        if (config.schedulerEnabled()) {
            this.schedulerLoopThread = new Thread(this::runSchedulerLoop, "ateng-job-sched-" + config.nodeId());
            this.schedulerLoopThread.setDaemon(true);
            this.schedulerLoopThread.start();
        }
    }

    /**
     * 立即执行一轮到期 {@code JobDefinition} 扫描与原子 CAS 推进（供调度循环与确定性并发测试复用）。
     *
     * @return 本轮成功抢占并推进的定义数量
     */
    public int scanDueDefinitionsOnce() {
        long nowMs = clock.millis();
        List<JobDefinition> dueDefinitions = definitionStore.findDueDefinitions(nowMs, config.schedulerBatchSize());
        int advancedCount = 0;
        for (JobDefinition definition : dueDefinitions) {
            if (definition.nextFireAt() == null) {
                continue;
            }
            try {
                TriggerScheduleCalculator.ScheduleDecision decision = scheduleCalculator.evaluateDue(
                        definition.triggerType(),
                        definition.triggerConfig(),
                        definition.misfirePolicy(),
                        definition.misfireThresholdMs(),
                        definition.nextFireAt(),
                        nowMs
                );
                JobExecution executionToDispatch = decision.dispatch()
                        ? buildScheduledExecution(definition, decision.scheduledAt(), nowMs)
                        : null;
                Long nextLastFireAt = decision.dispatch() ? decision.scheduledAt() : definition.lastFireAt();

                boolean advanced = definitionStore.advanceSchedule(
                        definition.id(),
                        definition.version(),
                        decision.nextFireAt(),
                        nextLastFireAt,
                        nowMs,
                        executionToDispatch
                );
                if (advanced) {
                    advancedCount++;
                    if (executionToDispatch != null) {
                        wakeupNotifier.notifyDue(definition.workerGroup());
                    }
                }
            } catch (Exception e) {
                // 单条定义损坏或推进异常不得阻断同批其余到期定义
                log.error("ateng-job 推进到期定义失败，已跳过避免队头阻塞: definitionKey={}, tenantId={}",
                        definition.definitionKey(), definition.tenantId(), e);
            }
        }
        return advancedCount;
    }

    /**
     * 获取绑定至当前引擎存储与唤醒接缝的 {@link JobClient} 门面。
     *
     * @return 客户端门面实例
     */
    public JobClient client() {
        return jobClient;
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

        joinQuietly(this.schedulerLoopThread);
        joinQuietly(this.pullLoopThread);

        VirtualThreadExecutors.WorkerExecutorHandle handle = this.workerHandle;
        if (handle != null) {
            ExecutorService executor = handle.executor();
            executor.shutdown();
            try {
                if (!executor.awaitTermination(config.shutdownTimeout().toMillis(), TimeUnit.MILLISECONDS)) {
                    executor.shutdownNow();
                }
            } catch (InterruptedException e) {
                executor.shutdownNow();
                Thread.currentThread().interrupt();
            }
        }
    }

    private void registerDefinitionsIfAbsent() {
        long nowMs = clock.millis();
        for (JobHandler<?> handler : handlerRegistry.all()) {
            Long initialNextFireAt = scheduleCalculator.computeInitialNextFireAt(
                    handler.triggerType(), handler.triggerConfig(), nowMs);
            JobDefinition definition = new JobDefinition(
                    idGenerator.generate(),
                    handler.tenantId(),
                    handler.name(),
                    handler.workerGroup(),
                    handler.name(),
                    handler.displayName(),
                    handler.description(),
                    handler.triggerType(),
                    handler.triggerConfig(),
                    null,
                    null,
                    handler.overlappingPolicy(),
                    handler.misfirePolicy(),
                    handler.misfireThresholdMs(),
                    handler.maxConcurrency(),
                    0,
                    0,
                    handler.maxRetries(),
                    0L,
                    handler.failoverMaxRetries(),
                    handler.timeoutMs(),
                    true,
                    initialNextFireAt,
                    null,
                    0,
                    1,
                    DEFAULT_ALERT_COOLDOWN_MS,
                    null,
                    0,
                    null,
                    DefinitionSource.CODE,
                    null,
                    0L,
                    nowMs,
                    nowMs
            );
            definitionStore.insertIfAbsent(definition);
        }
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
        while (running.get()) {
            try {
                scanDueDefinitionsOnce();
            } catch (Exception e) {
                log.error("ateng-job 调度扫描循环发生未预期异常，稍后重试: nodeId={}", config.nodeId(), e);
            }
            awaitSchedulerInterval(scanIntervalMs);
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
            Thread.currentThread().interrupt();
        } finally {
            schedulerLock.unlock();
        }
    }

    private void joinQuietly(Thread thread) {
        if (thread == null) {
            return;
        }
        thread.interrupt();
        try {
            thread.join(config.shutdownTimeout().toMillis());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private Set<String> activeWorkerGroups() {
        Set<String> groups = new LinkedHashSet<>();
        groups.add(config.workerGroup());
        for (JobHandler<?> handler : handlerRegistry.all()) {
            groups.add(handler.workerGroup());
        }
        return groups;
    }

    private void runPullLoop() {
        long backoffMs = config.pollMinBackoff().toMillis();
        long minBackoffMs = config.pollMinBackoff().toMillis();
        long maxBackoffMs = config.pollMaxBackoff().toMillis();

        while (running.get()) {
            try {
                int claimedCount = pollOnce();
                if (claimedCount > 0) {
                    backoffMs = minBackoffMs;
                    continue;
                }
                awaitWakeup(backoffMs);
                backoffMs = Math.min(maxBackoffMs, backoffMs * 2L);
            } catch (Exception e) {
                log.error("ateng-job 拉取循环发生未预期异常，稍后重试: nodeId={}", config.nodeId(), e);
                awaitWakeup(backoffMs);
                backoffMs = Math.min(maxBackoffMs, backoffMs * 2L);
            }
        }
    }

    private int pollOnce() {
        int totalClaimed = 0;
        for (String group : activeWorkerGroups()) {
            List<String> handlerNames = handlerRegistry.handlerNamesForGroup(group);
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
                        config.nodeId(), group, handlerNames, nowMs, leaseUntilMs, permits);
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
            workerHandle.executor().execute(() -> executeClaimed(execution));
        } catch (RuntimeException ex) {
            concurrencySlots.release();
            signalWakeup();
            throw ex;
        }
    }

    private void executeClaimed(ClaimedExecution execution) {
        ConcurrentLinkedQueue<ExecutionLogEntry> bufferedLogs = new ConcurrentLinkedQueue<>();
        AtomicLong seqGenerator = new AtomicLong(0L);
        AtomicBoolean cancelled = new AtomicBoolean(false);
        JobContext context = new JobContext(
                execution.id(),
                execution.tenantId(),
                execution.definitionKey(),
                execution.workerGroup(),
                execution.attempt(),
                execution.scheduledAt(),
                execution.traceParent(),
                cancelled,
                (level, message) -> bufferedLogs.add(new ExecutionLogEntry(
                        execution.id(),
                        execution.attempt(),
                        seqGenerator.incrementAndGet(),
                        execution.tenantId(),
                        level,
                        clock.millis(),
                        message
                ))
        );

        JobResult result;
        try {
            JobHandler<?> handler = handlerRegistry.find(execution.handlerName())
                    .orElseThrow(() -> new IllegalStateException("本地未找到已注册的 JobHandler: " + execution.handlerName()));
            result = invokeHandler(handler, context, execution.paramsSnapshot());
            if (result == null) {
                result = JobResult.ok();
            }
        } catch (NonRetryableJobException ex) {
            result = JobResult.failed(ex.getErrorCode(), safeMessage(ex), stackTraceOf(ex));
        } catch (Throwable ex) {
            result = JobResult.failed("HANDLER_EXCEPTION", safeMessage(ex), stackTraceOf(ex));
        } finally {
            // 始终在释放槽位和发送终态事件前尝试刷出本次执行的结构化日志
            flushLogsQuietly(List.copyOf(bufferedLogs));
        }

        long finishedAt = clock.millis();
        JobExecutionStatus terminalStatus = result.success()
                ? JobExecutionStatus.SUCCEEDED
                : JobExecutionStatus.FAILED;
        ExecutionCompletion completion = new ExecutionCompletion(
                execution.id(),
                execution.leaseOwner(),
                execution.attempt(),
                terminalStatus,
                finishedAt,
                result.summary(),
                result.errorCode(),
                result.errorMessage(),
                result.errorStack()
        );

        try {
            boolean settled = executionTransport.complete(completion);
            if (settled) {
                emitEvent(new ExecutionEvent(
                        result.success() ? ExecutionEventType.EXECUTION_SUCCEEDED : ExecutionEventType.EXECUTION_FAILED,
                        execution.id(),
                        execution.tenantId(),
                        execution.definitionKey(),
                        execution.workerGroup(),
                        execution.handlerName(),
                        execution.attempt(),
                        finishedAt,
                        result.summary(),
                        result.errorCode(),
                        result.errorMessage()
                ));
            }
        } finally {
            concurrencySlots.release();
            signalWakeup();
        }
    }

    @SuppressWarnings("unchecked")
    private <P> JobResult invokeHandler(JobHandler<P> handler, JobContext context, String paramsSnapshot) throws Exception {
        Class<P> paramType = handler.parameterType();
        P params = (paramType == null || paramType == Void.class)
                ? null
                : jsonCodec.fromJson(paramsSnapshot, paramType);
        return handler.execute(context, params);
    }

    private void flushLogsQuietly(List<ExecutionLogEntry> entries) {
        if (entries.isEmpty()) {
            return;
        }
        try {
            executionTransport.appendLogs(entries);
        } catch (Exception e) {
            log.warn("刷写执行日志失败，不影响主状态机收口", e);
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

    private void signalWakeup() {
        loopLock.lock();
        try {
            wakeupPending = true;
            wakeupCondition.signalAll();
        } finally {
            loopLock.unlock();
        }
    }

    private void awaitWakeup(long timeoutMs) {
        loopLock.lock();
        try {
            if (!wakeupPending && running.get()) {
                wakeupCondition.await(timeoutMs, TimeUnit.MILLISECONDS);
            }
            wakeupPending = false;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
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
        private ExecutionTransport executionTransport;
        private ScheduleWakeupNotifier wakeupNotifier;
        private TransactionHookRegistry transactionHookRegistry = TransactionHookRegistry.immediate();
        private JobLogStore logStore;
        private ExecutionEventSink eventSink;
        private JobJsonCodec jsonCodec;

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

        public JobEngine build() {
            return new JobEngine(this);
        }
    }
}
