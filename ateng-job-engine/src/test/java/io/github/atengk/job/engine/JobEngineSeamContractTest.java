package io.github.atengk.job.engine;

import io.github.atengk.job.core.handler.JobContext;
import io.github.atengk.job.core.handler.SimpleJobHandler;
import io.github.atengk.job.core.model.BizKeyConflictPolicy;
import io.github.atengk.job.core.model.CancelResult;
import io.github.atengk.job.core.model.ClaimedExecution;
import io.github.atengk.job.core.model.CompleteResult;
import io.github.atengk.job.core.model.EnqueueOutcome;
import io.github.atengk.job.core.model.EnqueueRequest;
import io.github.atengk.job.core.model.ExecutionCompletion;
import io.github.atengk.job.core.model.ExecutionEvent;
import io.github.atengk.job.core.model.ExecutionEventType;
import io.github.atengk.job.core.model.ExecutionLogEntry;
import io.github.atengk.job.core.model.ExecutionRetryRequest;
import io.github.atengk.job.core.model.HeartbeatRequest;
import io.github.atengk.job.core.model.HeartbeatResponse;
import io.github.atengk.job.core.model.JobDefinition;
import io.github.atengk.job.core.model.JobExecution;
import io.github.atengk.job.core.model.JobExecutionStatus;
import io.github.atengk.job.core.model.JobResult;
import io.github.atengk.job.core.model.LeaseSweepResult;
import io.github.atengk.job.core.model.WorkerNodeHeartbeat;
import io.github.atengk.job.core.model.WorkerNodeInfo;
import io.github.atengk.job.core.spi.DefaultJobJsonCodec;
import io.github.atengk.job.core.spi.ExecutionEventSink;
import io.github.atengk.job.core.spi.ExecutionTransport;
import io.github.atengk.job.core.spi.InMemoryScheduleWakeupNotifier;
import io.github.atengk.job.core.spi.JobLogStore;
import io.github.atengk.job.core.spi.LogTailListener;
import io.github.atengk.job.core.spi.ScheduleWakeupNotifier;
import io.github.atengk.job.core.store.JobDefinitionStore;
import io.github.atengk.job.core.store.JobExecutionStore;
import io.github.atengk.job.core.store.WorkerNodeStore;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 接缝隔离契约测试：不初始化任何 JDBC 数据库，验证 {@link JobEngine} 完全经由四大接缝协作。
 *
 * @author Ateng
 * @since 2026-12-27
 */
class JobEngineSeamContractTest {

    @Test
    void runsPurelyAgainstInMemorySeamAdaptersWithoutJdbc() throws Exception {
        Clock clock = Clock.fixed(Instant.parse("2026-12-27T04:00:00Z"), ZoneOffset.UTC);
        ConcurrentHashMap<String, JobDefinition> definitions = new ConcurrentHashMap<>();
        ConcurrentHashMap<String, JobExecution> executions = new ConcurrentHashMap<>();
        ConcurrentHashMap<String, JobExecution> active = new ConcurrentHashMap<>();
        CopyOnWriteArrayList<ExecutionLogEntry> logs = new CopyOnWriteArrayList<>();
        CopyOnWriteArrayList<ExecutionEvent> events = new CopyOnWriteArrayList<>();
        CountDownLatch completed = new CountDownLatch(1);
        CountDownLatch succeededEvent = new CountDownLatch(1);

        JobDefinitionStore defStore = new JobDefinitionStore() {
            @Override
            public boolean insertIfAbsent(JobDefinition definition) {
                return definitions.putIfAbsent(definition.tenantId() + ":" + definition.definitionKey(), definition) == null;
            }

            @Override
            public Optional<JobDefinition> findByKey(String tenantId, String definitionKey) {
                return Optional.ofNullable(definitions.get(tenantId + ":" + definitionKey));
            }

            @Override
            public List<JobDefinition> findDueDefinitions(long nowMs, int limit) {
                return definitions.values().stream()
                        .filter(d -> d.enabled() && d.nextFireAt() != null && d.nextFireAt() <= nowMs)
                        .limit(limit)
                        .toList();
            }

            @Override
            public boolean advanceSchedule(String definitionId, long expectedVersion,
                                           Long nextFireAt, Long lastFireAt, long updatedAt,
                                           JobExecution executionToDispatch) {
                return false;
            }
        };

        JobExecutionStore execStore = new JobExecutionStore() {
            @Override
            public EnqueueOutcome enqueue(JobExecution execution, BizKeyConflictPolicy conflictPolicy) {
                active.put(execution.id(), execution);
                executions.put(execution.id(), execution);
                return new EnqueueOutcome(execution.id(), true);
            }

            @Override
            public CancelResult cancelByBizKey(String tenantId, String definitionKey, String bizKey, long nowMs) {
                return CancelResult.NOT_FOUND;
            }

            @Override
            public Optional<JobExecution> findById(String executionId) {
                return Optional.ofNullable(executions.get(executionId));
            }

            @Override
            public boolean isActive(String executionId) {
                return active.containsKey(executionId);
            }

            @Override
            public List<JobExecution> findByDefinition(String tenantId, String definitionKey, int limit) {
                return executions.values().stream()
                        .filter(e -> e.tenantId().equals(tenantId) && e.definitionKey().equals(definitionKey))
                        .limit(limit)
                        .toList();
            }
        };

        JobLogStore logStore = new JobLogStore() {
            @Override
            public void appendBatch(List<ExecutionLogEntry> entries) {
                logs.addAll(entries);
            }

            @Override
            public List<ExecutionLogEntry> query(String executionId, int attempt, long afterSeq, int limit) {
                return logs.stream()
                        .filter(e -> e.executionId().equals(executionId) && e.attempt() == attempt && e.seq() > afterSeq)
                        .limit(limit)
                        .toList();
            }
        };

        ExecutionTransport transport = new ExecutionTransport() {
            @Override
            public List<ClaimedExecution> claimBatch(String nodeId, String workerGroup,
                                                     Collection<String> handlerNames,
                                                     long nowMs, long leaseUntilMs, int maxBatch) {
                List<ClaimedExecution> claimed = new ArrayList<>();
                for (JobExecution exec : new ArrayList<>(active.values())) {
                    if (claimed.size() >= maxBatch) {
                        break;
                    }
                    if (exec.status() == JobExecutionStatus.PENDING && handlerNames.contains(exec.handlerName())) {
                        JobExecution running = new JobExecution(
                                exec.id(), exec.tenantId(), exec.definitionId(), exec.definitionKey(),
                                exec.workerGroup(), exec.handlerName(), exec.triggerSource(), exec.triggeredBy(),
                                JobExecutionStatus.RUNNING, exec.scheduledAt(), nowMs, null,
                                exec.attempt(), exec.maxRetries(), exec.failoverAttempts(), nodeId,
                                false, exec.bizKey(), exec.paramsSnapshot(), null, null, null, null,
                                exec.traceParent(), exec.targetNodeId(), exec.parentExecutionId(),
                                exec.rootExecutionId(), exec.createdAt(), nowMs
                        );
                        if (active.replace(exec.id(), exec, running)) {
                            executions.put(exec.id(), running);
                            claimed.add(new ClaimedExecution(
                                    exec.id(), exec.tenantId(), exec.definitionId(), exec.definitionKey(),
                                    exec.workerGroup(), exec.handlerName(), exec.attempt(), nodeId, leaseUntilMs,
                                    exec.paramsSnapshot(), 0L, exec.maxRetries(), exec.failoverAttempts(),
                                    exec.traceParent(), exec.scheduledAt(), nowMs
                            ));
                        }
                    }
                }
                return claimed;
            }

            @Override
            public HeartbeatResponse heartbeat(HeartbeatRequest request) {
                return HeartbeatResponse.empty();
            }

            @Override
            public void appendLogs(List<ExecutionLogEntry> entries) {
                logStore.appendBatch(entries);
            }

            @Override
            public boolean complete(ExecutionCompletion completion) {
                JobExecution removed = active.remove(completion.executionId());
                if (removed == null) {
                    return false;
                }
                executions.put(removed.id(), new JobExecution(
                        removed.id(), removed.tenantId(), removed.definitionId(), removed.definitionKey(),
                        removed.workerGroup(), removed.handlerName(), removed.triggerSource(), removed.triggeredBy(),
                        completion.terminalStatus(), removed.scheduledAt(), removed.startedAt(), completion.finishedAt(),
                        removed.attempt(), removed.maxRetries(), removed.failoverAttempts(), completion.leaseOwner(),
                        removed.cancelRequested(), removed.bizKey(), removed.paramsSnapshot(),
                        completion.resultSummary(), completion.errorCode(), completion.errorMessage(),
                        completion.errorStack(), removed.traceParent(), removed.targetNodeId(),
                        removed.parentExecutionId(), removed.rootExecutionId(), removed.createdAt(),
                        completion.finishedAt()
                ));
                completed.countDown();
                return true;
            }

            @Override
            public boolean retry(ExecutionRetryRequest request) {
                return false;
            }

            @Override
            public void registerNodeHeartbeat(WorkerNodeHeartbeat heartbeat) {
                // 内存测试适配器忽略心跳持久化
            }
        };

        SimpleJobHandler handler = new SimpleJobHandler() {
            @Override
            public String name() {
                return "seam-job";
            }

            @Override
            public JobResult execute(JobContext context) {
                context.logInfo("seam-ok");
                return JobResult.ok("pure-seam");
            }
        };

        JobEngineConfig config = JobEngineConfig.builder()
                .nodeId("mem-node")
                .pollMinBackoff(Duration.ofMillis(20))
                .pollMaxBackoff(Duration.ofMillis(100))
                .build();

        try (JobEngine engine = JobEngine.builder()
                .clock(clock)
                .config(config)
                .definitionStore(defStore)
                .executionStore(execStore)
                .executionTransport(transport)
                .wakeupNotifier(new InMemoryScheduleWakeupNotifier())
                .logStore(logStore)
                .eventSink(event -> {
                    events.add(event);
                    if (event.type() == ExecutionEventType.EXECUTION_SUCCEEDED) {
                        succeededEvent.countDown();
                    }
                })
                .jsonCodec(new DefaultJobJsonCodec())
                .registerHandler(handler)
                .build()) {
            engine.start();
            String id = engine.client().enqueue(EnqueueRequest.immediate("seam-job", null));

            assertThat(completed.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(succeededEvent.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(engine.client().findExecution(id).orElseThrow().status())
                    .isEqualTo(JobExecutionStatus.SUCCEEDED);
            assertThat(engine.client().isExecutionActive(id)).isFalse();
            assertThat(engine.client().queryLogs(id, 1, 0, 10)).hasSize(1);
            assertThat(events).extracting(ExecutionEvent::type)
                    .contains(ExecutionEventType.EXECUTION_SUCCEEDED);
        }
    }

    @Test
    void enforcesAllFourPluginSeamsAndPreventsWorkerDirectStoreBypass() throws Exception {
        Clock clock = Clock.fixed(Instant.parse("2026-12-27T10:30:00Z"), ZoneOffset.UTC);
        ConcurrentHashMap<String, JobDefinition> definitions = new ConcurrentHashMap<>();
        ConcurrentHashMap<String, JobExecution> executions = new ConcurrentHashMap<>();
        ConcurrentHashMap<String, JobExecution> active = new ConcurrentHashMap<>();
        CopyOnWriteArrayList<ExecutionLogEntry> persistedLogs = new CopyOnWriteArrayList<>();

        AtomicInteger claimCalls = new AtomicInteger(0);
        AtomicInteger heartbeatCalls = new AtomicInteger(0);
        AtomicInteger appendLogCalls = new AtomicInteger(0);
        AtomicInteger retryCalls = new AtomicInteger(0);
        AtomicInteger completeCalls = new AtomicInteger(0);
        AtomicInteger nodeHeartbeatCalls = new AtomicInteger(0);
        AtomicInteger nodeDeregisterCalls = new AtomicInteger(0);
        AtomicInteger directLogStoreBypassCount = new AtomicInteger(0);
        AtomicInteger tailDelegationCalls = new AtomicInteger(0);
        AtomicInteger workerLoopStoreWriteBypassCount = new AtomicInteger(0);
        AtomicInteger workerExecutionStoreWriteBypassCount = new AtomicInteger(0);
        AtomicInteger workerNodeStoreWriteBypassCount = new AtomicInteger(0);
        AtomicInteger subscribeCalls = new AtomicInteger(0);
        AtomicInteger unsubscribeCalls = new AtomicInteger(0);
        AtomicInteger notifyDueCalls = new AtomicInteger(0);
        AtomicBoolean workerRunningPhase = new AtomicBoolean(false);
        ThreadLocal<Boolean> insideTransportAppendLogs = ThreadLocal.withInitial(() -> false);
        ThreadLocal<Boolean> insideExplicitClientCall = ThreadLocal.withInitial(() -> false);

        JobDefinitionStore defStore = new JobDefinitionStore() {
            @Override
            public boolean insertIfAbsent(JobDefinition definition) {
                if (workerRunningPhase.get()) {
                    workerLoopStoreWriteBypassCount.incrementAndGet();
                }
                return definitions.putIfAbsent(definition.tenantId() + ":" + definition.definitionKey(), definition) == null;
            }

            @Override
            public Optional<JobDefinition> findByKey(String tenantId, String definitionKey) {
                return Optional.ofNullable(definitions.get(tenantId + ":" + definitionKey));
            }

            @Override
            public List<JobDefinition> findDueDefinitions(long nowMs, int limit) {
                return List.of();
            }

            @Override
            public boolean advanceSchedule(String definitionId, long expectedVersion, Long nextFireAt,
                                           Long lastFireAt, long updatedAt, JobExecution executionToDispatch) {
                workerLoopStoreWriteBypassCount.incrementAndGet();
                return false;
            }
        };

        JobExecutionStore execStore = new JobExecutionStore() {
            @Override
            public EnqueueOutcome enqueue(JobExecution execution, BizKeyConflictPolicy conflictPolicy) {
                if (workerRunningPhase.get() && !Boolean.TRUE.equals(insideExplicitClientCall.get())) {
                    workerExecutionStoreWriteBypassCount.incrementAndGet();
                }
                active.put(execution.id(), execution);
                executions.put(execution.id(), execution);
                return new EnqueueOutcome(execution.id(), true);
            }

            @Override
            public CancelResult cancelByBizKey(String tenantId, String definitionKey, String bizKey, long nowMs) {
                if (workerRunningPhase.get() && !Boolean.TRUE.equals(insideExplicitClientCall.get())) {
                    workerExecutionStoreWriteBypassCount.incrementAndGet();
                }
                return CancelResult.NOT_FOUND;
            }

            @Override
            public LeaseSweepResult sweepExpiredLeases(long nowMs, int batchSize) {
                workerExecutionStoreWriteBypassCount.incrementAndGet();
                return LeaseSweepResult.empty();
            }

            @Override
            public Optional<JobExecution> findById(String executionId) {
                return Optional.ofNullable(executions.get(executionId));
            }

            @Override
            public boolean isActive(String executionId) {
                return active.containsKey(executionId);
            }

            @Override
            public List<JobExecution> findByDefinition(String tenantId, String definitionKey, int limit) {
                return List.of();
            }
        };

        WorkerNodeStore nodeStore = new WorkerNodeStore() {
            @Override
            public int markOfflineBefore(long cutoffTimestampMs) {
                workerNodeStoreWriteBypassCount.incrementAndGet();
                return 0;
            }

            @Override
            public Optional<WorkerNodeInfo> findByNodeId(String nodeId) {
                return Optional.empty();
            }

            @Override
            public List<WorkerNodeInfo> findAll() {
                return List.of();
            }
        };

        // 接缝三：严格断言引擎绝不绕过 ExecutionTransport.appendLogs 直接写入 JobLogStore
        JobLogStore seamLogStore = new JobLogStore() {
            @Override
            public void appendBatch(List<ExecutionLogEntry> entries) {
                if (!Boolean.TRUE.equals(insideTransportAppendLogs.get())) {
                    directLogStoreBypassCount.incrementAndGet();
                }
                persistedLogs.addAll(entries);
            }

            @Override
            public List<ExecutionLogEntry> query(String executionId, int attempt, long afterSeq, int limit) {
                return persistedLogs.stream()
                        .filter(e -> e.executionId().equals(executionId) && e.attempt() == attempt && e.seq() > afterSeq)
                        .limit(limit)
                        .toList();
            }

            @Override
            public AutoCloseable tail(String executionId, int lastAttempt, long lastSeq, LogTailListener listener) {
                tailDelegationCalls.incrementAndGet();
                List<ExecutionLogEntry> matched = persistedLogs.stream()
                        .filter(e -> e.executionId().equals(executionId)
                                && (e.attempt() > lastAttempt || (e.attempt() == lastAttempt && e.seq() > lastSeq)))
                        .toList();
                if (!matched.isEmpty()) {
                    listener.onLogs(matched);
                }
                listener.onComplete();
                return () -> {
                };
            }
        };

        // 接缝二：记录订阅、唤醒与关闭取消订阅契约
        InMemoryScheduleWakeupNotifier delegateWakeup = new InMemoryScheduleWakeupNotifier();
        ScheduleWakeupNotifier seamWakeup = new ScheduleWakeupNotifier() {
            @Override
            public void notifyDue(String workerGroup) {
                notifyDueCalls.incrementAndGet();
                delegateWakeup.notifyDue(workerGroup);
            }

            @Override
            public AutoCloseable subscribe(String workerGroup, Runnable listener) {
                subscribeCalls.incrementAndGet();
                AutoCloseable handle = delegateWakeup.subscribe(workerGroup, listener);
                return () -> {
                    unsubscribeCalls.incrementAndGet();
                    handle.close();
                };
            }
        };

        // 接缝四：记录事件并注入异常验证旁路故障绝不阻塞主状态机
        CopyOnWriteArrayList<ExecutionEvent> sinkEvents = new CopyOnWriteArrayList<>();
        ExecutionEventSink faultyButIsolatedSink = event -> {
            sinkEvents.add(event);
            if (event.type() == ExecutionEventType.EXECUTION_STARTED) {
                throw new RuntimeException("simulated downstream webhook timeout");
            }
        };

        CountDownLatch attempt1Entered = new CountDownLatch(1);
        CountDownLatch attempt1Release = new CountDownLatch(1);
        CountDownLatch completed = new CountDownLatch(1);
        AtomicInteger runCounter = new AtomicInteger(0);

        // 接缝一：完整驱动认领、心跳续期、日志追加、退避重试、终态结算与节点心跳
        ExecutionTransport seamTransport = new ExecutionTransport() {
            @Override
            public List<ClaimedExecution> claimBatch(String nodeId, String workerGroup, Collection<String> handlerNames,
                                                     long nowMs, long leaseUntilMs, int maxBatch) {
                claimCalls.incrementAndGet();
                List<ClaimedExecution> claimed = new ArrayList<>();
                for (JobExecution exec : new ArrayList<>(active.values())) {
                    if (claimed.size() >= maxBatch) {
                        break;
                    }
                    if (exec.status() == JobExecutionStatus.PENDING
                            && exec.scheduledAt() <= nowMs
                            && handlerNames.contains(exec.handlerName())) {
                        JobExecution running = new JobExecution(
                                exec.id(), exec.tenantId(), exec.definitionId(), exec.definitionKey(),
                                exec.workerGroup(), exec.handlerName(), exec.triggerSource(), exec.triggeredBy(),
                                JobExecutionStatus.RUNNING, exec.scheduledAt(), nowMs, null,
                                exec.attempt(), exec.maxRetries(), exec.failoverAttempts(), nodeId,
                                false, exec.bizKey(), exec.paramsSnapshot(), null, null, null, null,
                                exec.traceParent(), exec.targetNodeId(), exec.parentExecutionId(),
                                exec.rootExecutionId(), exec.createdAt(), nowMs
                        );
                        if (active.replace(exec.id(), exec, running)) {
                            executions.put(exec.id(), running);
                            claimed.add(new ClaimedExecution(
                                    exec.id(), exec.tenantId(), exec.definitionId(), exec.definitionKey(),
                                    exec.workerGroup(), exec.handlerName(), exec.attempt(), nodeId, leaseUntilMs,
                                    exec.paramsSnapshot(), 0L, exec.maxRetries(), 0L, exec.failoverAttempts(),
                                    exec.traceParent(), exec.scheduledAt(), nowMs
                            ));
                        }
                    }
                }
                return claimed;
            }

            @Override
            public HeartbeatResponse heartbeat(HeartbeatRequest request) {
                heartbeatCalls.incrementAndGet();
                return new HeartbeatResponse(Set.of(), Set.of());
            }

            @Override
            public void appendLogs(List<ExecutionLogEntry> entries) {
                appendLogCalls.incrementAndGet();
                insideTransportAppendLogs.set(true);
                try {
                    seamLogStore.appendBatch(entries);
                } finally {
                    insideTransportAppendLogs.remove();
                }
            }

            @Override
            public boolean complete(ExecutionCompletion completion) {
                return completeWithEvents(completion).settled();
            }

            @Override
            public CompleteResult completeWithEvents(ExecutionCompletion completion) {
                completeCalls.incrementAndGet();
                JobExecution removed = active.remove(completion.executionId());
                if (removed == null) {
                    return CompleteResult.notSettled();
                }
                executions.put(removed.id(), new JobExecution(
                        removed.id(), removed.tenantId(), removed.definitionId(), removed.definitionKey(),
                        removed.workerGroup(), removed.handlerName(), removed.triggerSource(), removed.triggeredBy(),
                        completion.terminalStatus(), removed.scheduledAt(), removed.startedAt(), completion.finishedAt(),
                        removed.attempt(), removed.maxRetries(), removed.failoverAttempts(), completion.leaseOwner(),
                        removed.cancelRequested(), removed.bizKey(), removed.paramsSnapshot(),
                        completion.resultSummary(), completion.errorCode(), completion.errorMessage(),
                        completion.errorStack(), removed.traceParent(), removed.targetNodeId(),
                        removed.parentExecutionId(), removed.rootExecutionId(), removed.createdAt(),
                        completion.finishedAt()
                ));
                completed.countDown();
                ExecutionEvent followUp = new ExecutionEvent(
                        ExecutionEventType.ALERT_RECOVERED, removed.id(), removed.tenantId(),
                        removed.definitionKey(), removed.workerGroup(), removed.handlerName(),
                        removed.attempt(), completion.finishedAt(), "recovered", null, null
                );
                return CompleteResult.accepted(List.of(followUp));
            }

            @Override
            public boolean retry(ExecutionRetryRequest request) {
                retryCalls.incrementAndGet();
                JobExecution current = active.get(request.executionId());
                if (current == null) {
                    return false;
                }
                JobExecution next = new JobExecution(
                        current.id(), current.tenantId(), current.definitionId(), current.definitionKey(),
                        current.workerGroup(), current.handlerName(), current.triggerSource(), current.triggeredBy(),
                        JobExecutionStatus.PENDING, clock.millis(), current.startedAt(), null,
                        current.attempt() + 1, current.maxRetries(), current.failoverAttempts(), null,
                        false, current.bizKey(), current.paramsSnapshot(), null,
                        request.errorCode(), request.errorMessage(), request.errorStack(),
                        current.traceParent(), current.targetNodeId(), current.parentExecutionId(),
                        current.rootExecutionId(), current.createdAt(), request.failedAt()
                );
                active.put(current.id(), next);
                executions.put(current.id(), next);
                return true;
            }

            @Override
            public void registerNodeHeartbeat(WorkerNodeHeartbeat heartbeat) {
                nodeHeartbeatCalls.incrementAndGet();
            }

            @Override
            public void deregisterNode(String nodeId, long offlineAtMs) {
                nodeDeregisterCalls.incrementAndGet();
            }
        };

        SimpleJobHandler handler = new SimpleJobHandler() {
            @Override
            public String name() {
                return "four-seam-job";
            }

            @Override
            public int maxRetries() {
                return 1;
            }

            @Override
            public long retryBackoffMs() {
                return 0L;
            }

            @Override
            public JobResult execute(JobContext ctx) throws Exception {
                int run = runCounter.incrementAndGet();
                ctx.log().info("seam attempt={} run={}", ctx.attempt(), run);
                if (run == 1) {
                    attempt1Entered.countDown();
                    attempt1Release.await(5, TimeUnit.SECONDS);
                    return JobResult.failed("TRANSIENT", "retry once");
                }
                return JobResult.ok("seam-complete");
            }
        };

        JobEngineConfig config = JobEngineConfig.builder()
                .nodeId("seam-worker")
                .schedulerEnabled(false)
                .workerEnabled(true)
                .pollMinBackoff(Duration.ofMillis(20))
                .pollMaxBackoff(Duration.ofMillis(60))
                .logBatchSize(1)
                .build();

        String executionId;
        try (JobEngine engine = JobEngine.builder()
                .clock(clock)
                .config(config)
                .definitionStore(defStore)
                .executionStore(execStore)
                .workerNodeStore(nodeStore)
                .executionTransport(seamTransport)
                .wakeupNotifier(seamWakeup)
                .logStore(seamLogStore)
                .eventSink(faultyButIsolatedSink)
                .jsonCodec(new DefaultJobJsonCodec())
                .registerHandler(handler)
                .build()) {
            engine.start();
            workerRunningPhase.set(true);

            insideExplicitClientCall.set(true);
            try {
                executionId = engine.client().enqueue(EnqueueRequest.immediate("four-seam-job", null));
            } finally {
                insideExplicitClientCall.remove();
            }
            assertThat(attempt1Entered.await(5, TimeUnit.SECONDS)).isTrue();

            // 触发一轮租约心跳，确保经 ExecutionTransport.heartbeat 协作
            engine.sendExecutionHeartbeatOnce();
            attempt1Release.countDown();

            assertThat(completed.await(5, TimeUnit.SECONDS)).isTrue();
            // 等待 executeClaimed 释放并发槽位并完成全部收尾事件发布
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
            while (System.nanoTime() < deadline
                    && sinkEvents.stream().noneMatch(e -> e.type() == ExecutionEventType.ALERT_RECOVERED)) {
                Thread.sleep(15);
            }

            // 验证接缝三尾随订阅与分页查询严格委托至 JobLogStore
            List<ExecutionLogEntry> tailed = new ArrayList<>();
            try (AutoCloseable ignored = engine.client().tailLogs(executionId, 1, 0L, tailed::addAll)) {
                assertThat(tailed).hasSize(2);
                assertThat(tailed).extracting(ExecutionLogEntry::attempt).containsExactly(1, 2);
            }
        }

        // 四大接缝全链路调用契约与零绕行断言
        assertThat(claimCalls.get()).isGreaterThan(0);
        assertThat(heartbeatCalls.get()).isGreaterThan(0);
        assertThat(appendLogCalls.get()).isGreaterThanOrEqualTo(2);
        assertThat(retryCalls.get()).isEqualTo(1);
        assertThat(completeCalls.get()).isEqualTo(1);
        assertThat(nodeHeartbeatCalls.get()).isGreaterThan(0);
        assertThat(nodeDeregisterCalls.get())
                .as("引擎优雅停机必须经 ExecutionTransport.deregisterNode 主动注销下线")
                .isEqualTo(1);
        assertThat(directLogStoreBypassCount.get())
                .as("引擎写日志必须 100% 经过 ExecutionTransport.appendLogs，禁止直接调用 JobLogStore.appendBatch")
                .isZero();
        assertThat(workerLoopStoreWriteBypassCount.get())
                .as("Worker 运行循环禁止直接写 JobDefinitionStore/底层存储")
                .isZero();
        assertThat(workerExecutionStoreWriteBypassCount.get())
                .as("Worker 运行循环禁止绕过 ExecutionTransport 直接写 JobExecutionStore")
                .isZero();
        assertThat(workerNodeStoreWriteBypassCount.get())
                .as("Worker 运行循环禁止绕过 ExecutionTransport 直接写 WorkerNodeStore")
                .isZero();
        assertThat(tailDelegationCalls.get()).isEqualTo(1);
        assertThat(subscribeCalls.get()).isGreaterThan(0);
        assertThat(unsubscribeCalls.get()).isEqualTo(subscribeCalls.get());
        assertThat(notifyDueCalls.get()).isGreaterThanOrEqualTo(3);
        assertThat(sinkEvents).extracting(ExecutionEvent::type)
                .contains(
                        ExecutionEventType.EXECUTION_STARTED,
                        ExecutionEventType.EXECUTION_SUCCEEDED,
                        ExecutionEventType.ALERT_RECOVERED
                );
    }

    @Test
    void engineProductionSourcesMustNotImportJdbcOrStoragePackages() throws IOException {
        Path engineSrcRoot = Path.of("src/main/java").toAbsolutePath();
        assertThat(engineSrcRoot).isDirectory();

        List<String> violations = new ArrayList<>();
        int scanned = 0;
        try (Stream<Path> files = Files.walk(engineSrcRoot)) {
            for (Path file : files.filter(p -> p.toString().endsWith(".java")).toList()) {
                scanned++;
                List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
                for (String line : lines) {
                    String trimmed = line.trim();
                    if (trimmed.startsWith("import java.sql.")
                            || trimmed.startsWith("import javax.sql.")
                            || trimmed.startsWith("import io.github.atengk.job.storage.")) {
                        violations.add(engineSrcRoot.relativize(file) + " -> " + trimmed);
                    }
                }
            }
        }

        assertThat(scanned).isGreaterThan(0);
        assertThat(violations)
                .as("ateng-job-engine 生产源码严禁直接依赖 JDBC 或 storage-jdbc 包，必须经四大插件接缝协作")
                .isEmpty();
    }
}
