package io.github.atengk.job.engine;

import io.github.atengk.job.core.client.JobClient;
import io.github.atengk.job.core.handler.JobContext;
import io.github.atengk.job.core.handler.JobHandler;
import io.github.atengk.job.core.handler.SimpleJobHandler;
import io.github.atengk.job.core.model.CancelResult;
import io.github.atengk.job.core.model.ClaimedExecution;
import io.github.atengk.job.core.model.CompleteResult;
import io.github.atengk.job.core.model.EnqueueRequest;
import io.github.atengk.job.core.model.ExecutionCompletion;
import io.github.atengk.job.core.model.ExecutionLogEntry;
import io.github.atengk.job.core.model.ExecutionRetryRequest;
import io.github.atengk.job.core.model.HandlerRegistration;
import io.github.atengk.job.core.model.HeartbeatRequest;
import io.github.atengk.job.core.model.HeartbeatResponse;
import io.github.atengk.job.core.model.JobDefinition;
import io.github.atengk.job.core.model.JobExecution;
import io.github.atengk.job.core.model.JobExecutionStatus;
import io.github.atengk.job.core.model.JobResult;
import io.github.atengk.job.core.model.TriggerType;
import io.github.atengk.job.core.model.WorkerNodeHeartbeat;
import io.github.atengk.job.core.spi.DefaultJobJsonCodec;
import io.github.atengk.job.core.spi.ExecutionTransport;
import io.github.atengk.job.core.spi.InMemoryScheduleWakeupNotifier;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 接缝 1 纯远程 Worker 模式测试：验证 {@link JobEngine} 在零数据库 Store（无
 * {@code JobDefinitionStore}/{@code JobExecutionStore}/{@code JobLogStore}/{@code WorkerNodeStore}/{@code RetentionStore}）
 * 条件下完整经由 {@link ExecutionTransport} 运转，并守护长轮询优雅停机、非纯 Worker 角色快速失败与向后兼容契约。
 *
 * @author Ateng
 * @since 2026-12-29
 */
class PureRemoteWorkerEngineTest {

    record OrderSyncPayload(String orderNo, int retryCount) {
    }

    /**
     * 测试共享空实现基类，减少各用例重复样板。
     */
    private abstract static class StubExecutionTransport implements ExecutionTransport {

        @Override
        public List<ClaimedExecution> claimBatch(String nodeId,
                                                 String workerGroup,
                                                 Collection<String> handlerNames,
                                                 long nowMs,
                                                 long leaseUntilMs,
                                                 int maxBatch) {
            return List.of();
        }

        @Override
        public HeartbeatResponse heartbeat(HeartbeatRequest request) {
            return HeartbeatResponse.empty();
        }

        @Override
        public void appendLogs(List<ExecutionLogEntry> entries) {
        }

        @Override
        public boolean complete(ExecutionCompletion completion) {
            return true;
        }

        @Override
        public boolean retry(ExecutionRetryRequest request) {
            return false;
        }

        @Override
        public void registerNodeHeartbeat(WorkerNodeHeartbeat heartbeat) {
        }
    }

    @Test
    void runsPureRemoteWorkerWithoutAnyDatabaseStoreViaExecutionTransport() throws Exception {
        Clock clock = Clock.fixed(Instant.parse("2026-12-29T05:00:00Z"), ZoneOffset.UTC);
        Map<String, List<HandlerRegistration>> registeredByGroup = new ConcurrentHashMap<>();
        ConcurrentLinkedQueue<ClaimedExecution> pendingClaims = new ConcurrentLinkedQueue<>();
        CopyOnWriteArrayList<ExecutionLogEntry> uploadedLogs = new CopyOnWriteArrayList<>();
        CopyOnWriteArrayList<ExecutionCompletion> completions = new CopyOnWriteArrayList<>();
        CopyOnWriteArrayList<WorkerNodeHeartbeat> nodeHeartbeats = new CopyOnWriteArrayList<>();
        CopyOnWriteArrayList<String> deregisteredNodes = new CopyOnWriteArrayList<>();
        AtomicLong capturedLongPollWaitMs = new AtomicLong(-1L);
        AtomicInteger heartbeatCalls = new AtomicInteger(0);
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch completed = new CountDownLatch(1);

        ExecutionTransport remoteTransport = new StubExecutionTransport() {
            @Override
            public void registerHandlers(String nodeId, String workerGroup, List<HandlerRegistration> handlers) {
                registeredByGroup.put(workerGroup, List.copyOf(handlers));
            }

            @Override
            public List<ClaimedExecution> claimBatch(String nodeId,
                                                     String workerGroup,
                                                     Collection<String> handlerNames,
                                                     long nowMs,
                                                     long leaseUntilMs,
                                                     int maxBatch,
                                                     long longPollWaitMs) {
                capturedLongPollWaitMs.set(longPollWaitMs);
                ClaimedExecution next = pendingClaims.poll();
                if (next == null || !workerGroup.equals(next.workerGroup())
                        || !handlerNames.contains(next.handlerName())) {
                    return List.of();
                }
                return List.of(next);
            }

            @Override
            public HeartbeatResponse heartbeat(HeartbeatRequest request) {
                heartbeatCalls.incrementAndGet();
                return new HeartbeatResponse(Set.of(), Set.of());
            }

            @Override
            public void appendLogs(List<ExecutionLogEntry> entries) {
                uploadedLogs.addAll(entries);
            }

            @Override
            public CompleteResult completeWithEvents(ExecutionCompletion completion) {
                completions.add(completion);
                completed.countDown();
                return CompleteResult.accepted();
            }

            @Override
            public void registerNodeHeartbeat(WorkerNodeHeartbeat heartbeat) {
                nodeHeartbeats.add(heartbeat);
            }

            @Override
            public void deregisterNode(String nodeId, long offlineAtMs) {
                deregisteredNodes.add(nodeId);
            }
        };

        JobHandler<OrderSyncPayload> typedHandler = new JobHandler<>() {
            @Override
            public String name() {
                return "remote-order-sync";
            }

            @Override
            public String displayName() {
                return "远程订单同步";
            }

            @Override
            public Class<OrderSyncPayload> parameterType() {
                return OrderSyncPayload.class;
            }

            @Override
            public TriggerType triggerType() {
                return TriggerType.CRON;
            }

            @Override
            public String triggerConfig() {
                return "{\"cron\":\"0 */5 * * * *\",\"zoneId\":\"Asia/Shanghai\"}";
            }

            @Override
            public JobResult execute(JobContext context, OrderSyncPayload params) throws Exception {
                context.logInfo("syncing order=" + params.orderNo());
                entered.countDown();
                release.await(5, TimeUnit.SECONDS);
                return JobResult.ok("synced:" + params.orderNo());
            }
        };

        SimpleJobHandler secondaryGroupHandler = new SimpleJobHandler() {
            @Override
            public String name() {
                return "billing-reconcile";
            }

            @Override
            public String workerGroup() {
                return "billing";
            }

            @Override
            public JobResult execute(JobContext context) {
                return JobResult.ok("reconciled");
            }
        };

        JobEngineConfig config = JobEngineConfig.builder()
                .nodeId("remote-worker-1")
                .workerGroup("orders")
                .schedulerEnabled(false)
                .workerEnabled(true)
                .consoleEnabled(false)
                .claimLongPollWait(Duration.ofSeconds(20))
                .pollMinBackoff(Duration.ofMillis(20))
                .pollMaxBackoff(Duration.ofMillis(60))
                .logBatchSize(1)
                .build();

        try (JobEngine engine = JobEngine.builder()
                .clock(clock)
                .config(config)
                .executionTransport(remoteTransport)
                .wakeupNotifier(new InMemoryScheduleWakeupNotifier())
                .jsonCodec(new DefaultJobJsonCodec())
                .registerHandler(typedHandler)
                .registerHandler(secondaryGroupHandler)
                .build()) {
            assertThat(engine.isPureRemoteWorkerMode()).isTrue();
            assertThat(engine.definitionStore()).isNull();
            assertThat(engine.executionStore()).isNull();
            assertThat(engine.logStore()).isNull();

            // 纯远程 Worker 无本地存储时调用本地控制/调度方法须显式报错而非 NPE
            assertThatThrownBy(engine::client).isInstanceOf(IllegalStateException.class);
            assertThatThrownBy(engine::scanDueDefinitionsOnce).isInstanceOf(IllegalStateException.class);
            assertThatThrownBy(engine::sweepExpiredLeasesOnce).isInstanceOf(IllegalStateException.class);
            assertThatThrownBy(engine::markOfflineNodesOnce).isInstanceOf(IllegalStateException.class);
            assertThatThrownBy(engine::runRetentionCleanupOnce).isInstanceOf(IllegalStateException.class);

            pendingClaims.add(new ClaimedExecution(
                    "exec-remote-1",
                    "default",
                    "def-remote-1",
                    "remote-order-sync",
                    "orders",
                    "remote-order-sync",
                    1,
                    "remote-worker-1",
                    clock.millis() + 60_000L,
                    "{\"orderNo\":\"ORD-1001\",\"retryCount\":2}",
                    0L,
                    0,
                    5_000L,
                    0,
                    null,
                    clock.millis(),
                    clock.millis()
            ));

            engine.start();

            assertThat(engine.findUnregisteredDefinitions()).isEmpty();
            assertThat(registeredByGroup).containsOnlyKeys("orders", "billing");
            HandlerRegistration orderMeta = registeredByGroup.get("orders").get(0);
            assertThat(orderMeta.handlerName()).isEqualTo("remote-order-sync");
            assertThat(orderMeta.workerGroup()).isEqualTo("orders");
            assertThat(orderMeta.displayName()).isEqualTo("远程订单同步");
            assertThat(orderMeta.triggerType()).isEqualTo(TriggerType.CRON);
            assertThat(orderMeta.paramsSchema()).contains("orderNo");

            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            // 双工作组串行轮询时自动均分单次挂起时长（20s / 2 = 10s），防止单一工作组饥饿
            assertThat(capturedLongPollWaitMs.get()).isEqualTo(10_000L);

            engine.sendExecutionHeartbeatOnce();
            assertThat(heartbeatCalls.get()).isEqualTo(1);

            release.countDown();
            assertThat(completed.await(5, TimeUnit.SECONDS)).isTrue();
        }

        assertThat(nodeHeartbeats).isNotEmpty();
        assertThat(nodeHeartbeats.get(0).nodeId()).isEqualTo("remote-worker-1");
        assertThat(uploadedLogs).extracting(ExecutionLogEntry::message)
                .anyMatch(msg -> msg.contains("syncing order=ORD-1001"));
        assertThat(completions).hasSize(1);
        assertThat(completions.get(0).terminalStatus()).isEqualTo(JobExecutionStatus.SUCCEEDED);
        assertThat(completions.get(0).resultSummary()).isEqualTo("synced:ORD-1001");
        assertThat(deregisteredNodes).containsExactly("remote-worker-1");
    }

    @Test
    void passesFullLongPollWaitForSingleGroupAndInterruptsPromptlyOnClose() throws Exception {
        Clock clock = Clock.fixed(Instant.parse("2026-12-29T05:05:00Z"), ZoneOffset.UTC);
        AtomicLong capturedWaitMs = new AtomicLong(-1L);
        CountDownLatch inLongPoll = new CountDownLatch(1);
        AtomicBoolean interruptedDuringLongPoll = new AtomicBoolean(false);

        ExecutionTransport blockingLongPollTransport = new StubExecutionTransport() {
            @Override
            public List<ClaimedExecution> claimBatch(String nodeId,
                                                     String workerGroup,
                                                     Collection<String> handlerNames,
                                                     long nowMs,
                                                     long leaseUntilMs,
                                                     int maxBatch,
                                                     long longPollWaitMs) {
                capturedWaitMs.set(longPollWaitMs);
                inLongPoll.countDown();
                try {
                    Thread.sleep(longPollWaitMs);
                } catch (InterruptedException ex) {
                    interruptedDuringLongPoll.set(true);
                    Thread.currentThread().interrupt();
                }
                return List.of();
            }
        };

        JobEngineConfig config = JobEngineConfig.builder()
                .nodeId("long-poll-worker")
                .workerGroup("orders")
                .schedulerEnabled(false)
                .workerEnabled(true)
                .consoleEnabled(false)
                .claimLongPollWait(Duration.ofSeconds(20))
                .shutdownTimeout(Duration.ofSeconds(10))
                .build();

        long closeElapsedMs;
        try (JobEngine engine = JobEngine.builder()
                .clock(clock)
                .config(config)
                .executionTransport(blockingLongPollTransport)
                .jsonCodec(new DefaultJobJsonCodec())
                .registerHandler(new SimpleJobHandler() {
                    @Override
                    public String name() {
                        return "single-group-job";
                    }

                    @Override
                    public JobResult execute(JobContext context) {
                        return JobResult.ok();
                    }
                })
                .build()) {
            engine.start();
            assertThat(inLongPoll.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(capturedWaitMs.get()).isEqualTo(20_000L);

            long closeStart = System.nanoTime();
            engine.close();
            closeElapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - closeStart);
        }

        // 关闭时必须及时中断阻塞中的长轮询，而不是空等 10s shutdownTimeout 挤占在途排空预算
        assertThat(interruptedDuringLongPoll.get()).isTrue();
        assertThat(closeElapsedMs).isLessThan(3_000L);
    }

    @Test
    void supportsInjectingCustomRemoteJobClientAndLegacySixArgTransport() throws Exception {
        Clock clock = Clock.fixed(Instant.parse("2026-12-29T05:10:00Z"), ZoneOffset.UTC);
        AtomicInteger legacySixArgClaimCalls = new AtomicInteger(0);
        CountDownLatch claimedOnce = new CountDownLatch(1);

        // 仅实现 M1 6 参 claimBatch 的遗留传输适配器（不覆写 7 参重载与 registerHandlers）
        ExecutionTransport legacyTransport = new StubExecutionTransport() {
            @Override
            public List<ClaimedExecution> claimBatch(String nodeId,
                                                     String workerGroup,
                                                     Collection<String> handlerNames,
                                                     long nowMs,
                                                     long leaseUntilMs,
                                                     int maxBatch) {
                legacySixArgClaimCalls.incrementAndGet();
                claimedOnce.countDown();
                return List.of();
            }
        };

        JobClient stubRemoteClient = new JobClient() {
            @Override
            public String enqueue(EnqueueRequest request) {
                return "remote-exec-id";
            }

            @Override
            public CancelResult cancelByBizKey(String tenantId, String definitionKey, String bizKey) {
                return CancelResult.NOT_FOUND;
            }

            @Override
            public Optional<JobExecution> findExecution(String executionId) {
                return Optional.empty();
            }

            @Override
            public boolean isExecutionActive(String executionId) {
                return false;
            }

            @Override
            public List<ExecutionLogEntry> queryLogs(String executionId, int attempt, long afterSeq, int limit) {
                return List.of();
            }

            @Override
            public Optional<JobDefinition> findDefinition(String tenantId, String definitionKey) {
                return Optional.empty();
            }

            @Override
            public List<JobExecution> findExecutionsByDefinition(String tenantId, String definitionKey, int limit) {
                return List.of();
            }
        };

        JobEngineConfig workerOnly = JobEngineConfig.builder()
                .nodeId("legacy-worker")
                .schedulerEnabled(false)
                .workerEnabled(true)
                .consoleEnabled(false)
                .claimLongPollWait(Duration.ofSeconds(15))
                .pollMinBackoff(Duration.ofMillis(20))
                .pollMaxBackoff(Duration.ofMillis(60))
                .build();

        try (JobEngine engine = JobEngine.builder()
                .clock(clock)
                .config(workerOnly)
                .executionTransport(legacyTransport)
                .jobClient(stubRemoteClient)
                .jsonCodec(new DefaultJobJsonCodec())
                .registerHandler(new SimpleJobHandler() {
                    @Override
                    public String name() {
                        return "legacy-job";
                    }

                    @Override
                    public JobResult execute(JobContext context) {
                        return JobResult.ok();
                    }
                })
                .build()) {
            assertThat(engine.client()).isSameAs(stubRemoteClient);
            assertThat(engine.client().enqueue(EnqueueRequest.immediate("legacy-job", null)))
                    .isEqualTo("remote-exec-id");
            engine.start();
            assertThat(claimedOnce.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(legacySixArgClaimCalls.get()).isGreaterThan(0);
        }
    }

    @Test
    void stillRequiresDatabaseStoresWhenSchedulerOrConsoleRoleEnabled() {
        ExecutionTransport noopTransport = new StubExecutionTransport() {
        };

        JobEngineConfig schedulerConfig = JobEngineConfig.builder()
                .schedulerEnabled(true)
                .workerEnabled(true)
                .consoleEnabled(false)
                .build();

        assertThatThrownBy(() -> JobEngine.builder()
                .config(schedulerConfig)
                .executionTransport(noopTransport)
                .jsonCodec(new DefaultJobJsonCodec())
                .build())
                .isInstanceOf(NullPointerException.class)
                .hasMessageContaining("definitionStore");

        JobEngineConfig consoleConfig = JobEngineConfig.builder()
                .schedulerEnabled(false)
                .workerEnabled(false)
                .consoleEnabled(true)
                .build();

        assertThatThrownBy(() -> JobEngine.builder()
                .config(consoleConfig)
                .executionTransport(noopTransport)
                .jsonCodec(new DefaultJobJsonCodec())
                .build())
                .isInstanceOf(NullPointerException.class)
                .hasMessageContaining("definitionStore");

        // 负值长轮询等待时间必须快速失败
        assertThatThrownBy(() -> JobEngineConfig.builder()
                .claimLongPollWait(Duration.ofSeconds(-1))
                .build())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("claimLongPollWait");
    }

    @Test
    void supportsPureRemoteWorkerRetryAndZeroHandlerStartup() throws Exception {
        Clock clock = Clock.fixed(Instant.parse("2026-12-29T05:20:00Z"), ZoneOffset.UTC);
        AtomicInteger registerHandlerCalls = new AtomicInteger(0);
        AtomicInteger retryCalls = new AtomicInteger(0);
        CountDownLatch retried = new CountDownLatch(1);
        ConcurrentLinkedQueue<ClaimedExecution> queue = new ConcurrentLinkedQueue<>();

        ExecutionTransport transport = new StubExecutionTransport() {
            @Override
            public void registerHandlers(String nodeId, String workerGroup, List<HandlerRegistration> handlers) {
                registerHandlerCalls.incrementAndGet();
            }

            @Override
            public List<ClaimedExecution> claimBatch(String nodeId, String workerGroup, Collection<String> handlerNames,
                                                     long nowMs, long leaseUntilMs, int maxBatch) {
                ClaimedExecution next = queue.poll();
                return next != null ? List.of(next) : List.of();
            }

            @Override
            public boolean retry(ExecutionRetryRequest request) {
                retryCalls.incrementAndGet();
                retried.countDown();
                return true;
            }
        };

        JobEngineConfig workerOnly = JobEngineConfig.builder()
                .nodeId("retry-remote-worker")
                .schedulerEnabled(false)
                .workerEnabled(true)
                .consoleEnabled(false)
                .pollMinBackoff(Duration.ofMillis(20))
                .pollMaxBackoff(Duration.ofMillis(60))
                .build();

        // 零处理器纯远程 Worker 启动不报错且不发送空注册批次
        try (JobEngine emptyWorker = JobEngine.builder()
                .clock(clock)
                .config(workerOnly)
                .executionTransport(transport)
                .jsonCodec(new DefaultJobJsonCodec())
                .build()) {
            emptyWorker.start();
            assertThat(registerHandlerCalls.get()).isZero();
        }

        // 纯远程 Worker 执行失败且有重试额度时经 ExecutionTransport.retry 回拨，零本地存储依赖
        queue.add(new ClaimedExecution(
                "exec-retry-1",
                "default",
                "def-retry-1",
                "flaky-remote-job",
                "default",
                "flaky-remote-job",
                1,
                "retry-remote-worker",
                clock.millis() + 60_000L,
                null,
                0L,
                1,
                1_000L,
                0,
                null,
                clock.millis(),
                clock.millis()
        ));

        try (JobEngine retryWorker = JobEngine.builder()
                .clock(clock)
                .config(workerOnly)
                .executionTransport(transport)
                .jsonCodec(new DefaultJobJsonCodec())
                .registerHandler(new SimpleJobHandler() {
                    @Override
                    public String name() {
                        return "flaky-remote-job";
                    }

                    @Override
                    public int maxRetries() {
                        return 1;
                    }

                    @Override
                    public JobResult execute(JobContext context) {
                        return JobResult.failed("REMOTE_TEMP", "temporary upstream error");
                    }
                })
                .build()) {
            retryWorker.start();
            assertThat(retried.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(retryCalls.get()).isEqualTo(1);
            assertThat(registerHandlerCalls.get()).isEqualTo(1);
        }
    }
}
