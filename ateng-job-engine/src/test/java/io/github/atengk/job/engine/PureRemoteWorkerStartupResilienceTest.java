package io.github.atengk.job.engine;

import io.github.atengk.job.core.exception.JobValidationException;
import io.github.atengk.job.core.exception.TransportException;
import io.github.atengk.job.core.handler.JobContext;
import io.github.atengk.job.core.handler.SimpleJobHandler;
import io.github.atengk.job.core.model.ClaimedExecution;
import io.github.atengk.job.core.model.ExecutionCompletion;
import io.github.atengk.job.core.model.ExecutionLogEntry;
import io.github.atengk.job.core.model.ExecutionRetryRequest;
import io.github.atengk.job.core.model.HandlerRegistration;
import io.github.atengk.job.core.model.HeartbeatRequest;
import io.github.atengk.job.core.model.HeartbeatResponse;
import io.github.atengk.job.core.model.JobResult;
import io.github.atengk.job.core.model.TriggerType;
import io.github.atengk.job.core.model.WorkerNodeHeartbeat;
import io.github.atengk.job.core.spi.DefaultJobJsonCodec;
import io.github.atengk.job.core.spi.ExecutionTransport;
import io.github.atengk.job.core.spi.InMemoryScheduleWakeupNotifier;
import io.github.atengk.job.core.spi.JobLogStore;
import io.github.atengk.job.core.store.JobDefinitionStore;
import io.github.atengk.job.core.store.JobExecutionStore;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 纯远程 Worker 启动期注册容错、按 {@code WorkerGroup} 后台补偿建档、4xx 退避降频与
 * {@link JobEngine#start()} 状态位原子回滚单元测试（#171 / ADR-0010）。
 *
 * @author Ateng
 * @since 2027-01-01
 */
class PureRemoteWorkerStartupResilienceTest {

    private static final class MutableClock extends Clock {
        private final AtomicLong millis;

        private MutableClock(long initialMillis) {
            this.millis = new AtomicLong(initialMillis);
        }

        void advanceMillis(long delta) {
            millis.addAndGet(delta);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return Instant.ofEpochMilli(millis.get());
        }
    }

    private abstract static class BaseRemoteTransport implements ExecutionTransport {
        @Override
        public List<ClaimedExecution> claimBatch(String nodeId, String workerGroup,
                                                 Collection<String> handlerNames,
                                                 long nowMs, long leaseUntilMs, int maxBatch) {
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
    void toleratesCenterOutageAtStartupAndAutoCompensatesAfterHeartbeatRecovers() throws Exception {
        AtomicBoolean centerOnline = new AtomicBoolean(false);
        AtomicInteger registerAttempts = new AtomicInteger(0);
        Map<String, List<HandlerRegistration>> registered = new ConcurrentHashMap<>();
        CountDownLatch recoveredLatch = new CountDownLatch(1);

        ExecutionTransport transport = new BaseRemoteTransport() {
            @Override
            public void registerHandlers(String nodeId, String workerGroup, List<HandlerRegistration> handlers) {
                registerAttempts.incrementAndGet();
                if (!centerOnline.get()) {
                    throw new TransportException(0, "NETWORK_ERROR", "ConnectException: Connection refused");
                }
                registered.put(workerGroup, List.copyOf(handlers));
                recoveredLatch.countDown();
            }

            @Override
            public void registerNodeHeartbeat(WorkerNodeHeartbeat heartbeat) {
                if (!centerOnline.get()) {
                    throw new TransportException(0, "NETWORK_ERROR", "ConnectException: Connection refused");
                }
            }
        };

        JobEngineConfig config = JobEngineConfig.builder()
                .nodeId("remote-resilient-1")
                .workerGroup("orders")
                .schedulerEnabled(false)
                .workerEnabled(true)
                .consoleEnabled(false)
                .heartbeatInterval(Duration.ofMillis(60))
                .pollMinBackoff(Duration.ofMillis(40))
                .pollMaxBackoff(Duration.ofMillis(80))
                .shutdownTimeout(Duration.ofSeconds(2))
                .build();

        try (JobEngine engine = JobEngine.builder()
                .clock(Clock.systemUTC())
                .config(config)
                .executionTransport(transport)
                .wakeupNotifier(new InMemoryScheduleWakeupNotifier())
                .jsonCodec(new DefaultJobJsonCodec())
                .registerHandler(new SimpleJobHandler() {
                    @Override
                    public String name() {
                        return "orders-sync";
                    }

                    @Override
                    public JobResult execute(JobContext context) {
                        return JobResult.ok("done");
                    }
                })
                .build()) {
            // 1. 中心离线时启动不抛异常，保留待补报分组
            engine.start();
            assertThat(engine.isRunning()).isTrue();
            assertThat(engine.pendingRemoteRegistrationGroups()).containsExactly("orders");
            int attemptsWhileOffline = registerAttempts.get();
            assertThat(attemptsWhileOffline).isEqualTo(1);

            // 2. 中心仍离线期间心跳失败，不反复轰炸 registerHandlers
            Thread.sleep(160L);
            assertThat(registerAttempts.get()).isEqualTo(attemptsWhileOffline);

            // 3. 中心上线后，下一次心跳连通即自动联动补报并清空待补报分组
            centerOnline.set(true);
            assertThat(recoveredLatch.await(3, TimeUnit.SECONDS)).isTrue();
            assertThat(registered).containsKey("orders");
            assertThat(registered.get("orders")).hasSize(1);
            assertThat(registered.get("orders").get(0).handlerName()).isEqualTo("orders-sync");
            // 等待 flushPendingRemoteRegistrationsOnce 完成 remove
            long deadline = System.currentTimeMillis() + 2000L;
            while (!engine.pendingRemoteRegistrationGroups().isEmpty() && System.currentTimeMillis() < deadline) {
                Thread.sleep(20L);
            }
            assertThat(engine.pendingRemoteRegistrationGroups()).isEmpty();
        }
    }

    @Test
    void onlyRetriesFailedWorkerGroupsWhenMultiGroupStartupPartiallySucceeds() {
        MutableClock clock = new MutableClock(1_700_000_000_000L);
        AtomicBoolean billingOnline = new AtomicBoolean(false);
        Map<String, AtomicInteger> attemptsByGroup = new ConcurrentHashMap<>();

        ExecutionTransport transport = new BaseRemoteTransport() {
            @Override
            public void registerHandlers(String nodeId, String workerGroup, List<HandlerRegistration> handlers) {
                attemptsByGroup.computeIfAbsent(workerGroup, k -> new AtomicInteger(0)).incrementAndGet();
                if ("billing".equals(workerGroup) && !billingOnline.get()) {
                    throw new TransportException(503, "HTTP_503", "Service Unavailable");
                }
            }

            @Override
            public void registerNodeHeartbeat(WorkerNodeHeartbeat heartbeat) {
                // 保持离线探测防止 start() 尾部立即抢先 flush
                if (!billingOnline.get()) {
                    throw new TransportException(503, "HTTP_503", "Service Unavailable");
                }
            }
        };

        JobEngineConfig config = JobEngineConfig.builder()
                .nodeId("remote-partial-1")
                .workerGroup("orders")
                .schedulerEnabled(false)
                .workerEnabled(true)
                .consoleEnabled(false)
                .heartbeatInterval(Duration.ofSeconds(30))
                .pollMinBackoff(Duration.ofMillis(100))
                .pollMaxBackoff(Duration.ofMillis(200))
                .build();

        try (JobEngine engine = JobEngine.builder()
                .clock(clock)
                .config(config)
                .executionTransport(transport)
                .wakeupNotifier(new InMemoryScheduleWakeupNotifier())
                .jsonCodec(new DefaultJobJsonCodec())
                .registerHandler(new SimpleJobHandler() {
                    @Override
                    public String name() {
                        return "orders-job";
                    }

                    @Override
                    public String workerGroup() {
                        return "orders";
                    }

                    @Override
                    public JobResult execute(JobContext context) {
                        return JobResult.ok();
                    }
                })
                .registerHandler(new SimpleJobHandler() {
                    @Override
                    public String name() {
                        return "billing-job";
                    }

                    @Override
                    public String workerGroup() {
                        return "billing";
                    }

                    @Override
                    public JobResult execute(JobContext context) {
                        return JobResult.ok();
                    }
                })
                .build()) {
            engine.start();
            assertThat(engine.pendingRemoteRegistrationGroups()).containsExactly("billing");
            assertThat(attemptsByGroup.get("orders").get()).isEqualTo(1);
            assertThat(attemptsByGroup.get("billing").get()).isEqualTo(1);

            billingOnline.set(true);
            int flushed = engine.flushPendingRemoteRegistrationsOnce();
            assertThat(flushed).isEqualTo(1);
            assertThat(engine.pendingRemoteRegistrationGroups()).isEmpty();
            // orders 已在启动期成功，补偿阶段绝不重复上报
            assertThat(attemptsByGroup.get("orders").get()).isEqualTo(1);
            assertThat(attemptsByGroup.get("billing").get()).isEqualTo(2);
        }
    }

    @Test
    void rateLimitsDeterministic4xxRejectionAndRecoversOnceAuthFixed() {
        MutableClock clock = new MutableClock(1_700_000_000_000L);
        AtomicBoolean authFixed = new AtomicBoolean(false);
        AtomicInteger attempts = new AtomicInteger(0);

        ExecutionTransport transport = new BaseRemoteTransport() {
            @Override
            public void registerHandlers(String nodeId, String workerGroup, List<HandlerRegistration> handlers) {
                attempts.incrementAndGet();
                if (!authFixed.get()) {
                    throw new TransportException(403, "WORKER_GROUP_FORBIDDEN", "工作组 HMAC 密钥不匹配");
                }
            }
        };

        JobEngineConfig config = JobEngineConfig.builder()
                .nodeId("remote-403-1")
                .workerGroup("orders")
                .schedulerEnabled(false)
                .workerEnabled(true)
                .consoleEnabled(false)
                .heartbeatInterval(Duration.ofSeconds(15))
                .pollMinBackoff(Duration.ofMillis(100))
                .pollMaxBackoff(Duration.ofMillis(200))
                .build();

        try (JobEngine engine = JobEngine.builder()
                .clock(clock)
                .config(config)
                .executionTransport(transport)
                .wakeupNotifier(new InMemoryScheduleWakeupNotifier())
                .jsonCodec(new DefaultJobJsonCodec())
                .registerHandler(new SimpleJobHandler() {
                    @Override
                    public String name() {
                        return "auth-protected-job";
                    }

                    @Override
                    public JobResult execute(JobContext context) {
                        return JobResult.ok();
                    }
                })
                .build()) {
            // 1. 默认容错模式下 403 不阻断启动，但立即设置首轮 15s 退避窗口
            engine.start();
            assertThat(engine.isRunning()).isTrue();
            assertThat(engine.pendingRemoteRegistrationGroups()).containsExactly("orders");
            assertThat(attempts.get()).isEqualTo(1);

            // 2. 退避窗口未到前，flush 被限频跳过（避免每轮心跳轰炸中心或刷屏 ERROR）
            clock.advanceMillis(10_000L);
            assertThat(engine.flushPendingRemoteRegistrationsOnce()).isZero();
            assertThat(attempts.get()).isEqualTo(1);

            // 3. 越过首轮 15s 窗口后重试仍 403，退避翻倍至 30s
            clock.advanceMillis(5_000L);
            assertThat(engine.flushPendingRemoteRegistrationsOnce()).isZero();
            assertThat(attempts.get()).isEqualTo(2);

            clock.advanceMillis(20_000L);
            assertThat(engine.flushPendingRemoteRegistrationsOnce()).isZero();
            assertThat(attempts.get()).isEqualTo(2);

            // 4. 中心修正密钥且 30s 窗口到期后，补偿自动成功并清空待补报集合
            authFixed.set(true);
            clock.advanceMillis(10_000L);
            assertThat(engine.flushPendingRemoteRegistrationsOnce()).isEqualTo(1);
            assertThat(attempts.get()).isEqualTo(3);
            assertThat(engine.pendingRemoteRegistrationGroups()).isEmpty();
        }
    }

    @Test
    void failFastOnStartupRegisterThrowsAndRollsBackStartedStateAllowingCleanRetry() {
        AtomicBoolean centerOnline = new AtomicBoolean(false);
        AtomicInteger registerCount = new AtomicInteger(0);

        ExecutionTransport transport = new BaseRemoteTransport() {
            @Override
            public void registerHandlers(String nodeId, String workerGroup, List<HandlerRegistration> handlers) {
                registerCount.incrementAndGet();
                if (!centerOnline.get()) {
                    throw new TransportException(0, "NETWORK_ERROR", "ConnectException: Connection refused");
                }
            }
        };

        JobEngineConfig config = JobEngineConfig.builder()
                .nodeId("remote-failfast-1")
                .workerGroup("orders")
                .schedulerEnabled(false)
                .workerEnabled(true)
                .consoleEnabled(false)
                .failFastOnStartupRegister(true)
                .heartbeatInterval(Duration.ofSeconds(15))
                .pollMinBackoff(Duration.ofMillis(100))
                .pollMaxBackoff(Duration.ofMillis(200))
                .build();

        try (JobEngine engine = JobEngine.builder()
                .clock(Clock.systemUTC())
                .config(config)
                .executionTransport(transport)
                .wakeupNotifier(new InMemoryScheduleWakeupNotifier())
                .jsonCodec(new DefaultJobJsonCodec())
                .registerHandler(new SimpleJobHandler() {
                    @Override
                    public String name() {
                        return "strict-job";
                    }

                    @Override
                    public JobResult execute(JobContext context) {
                        return JobResult.ok();
                    }
                })
                .build()) {
            assertThatThrownBy(engine::start)
                    .isInstanceOf(TransportException.class)
                    .hasMessageContaining("Connection refused");
            assertThat(engine.isRunning()).isFalse();
            assertThat(engine.pendingRemoteRegistrationGroups()).isEmpty();
            assertThat(registerCount.get()).isEqualTo(1);

            // started 状态位已原子回滚：中心恢复后可再次调用 start() 成功启动
            centerOnline.set(true);
            engine.start();
            assertThat(engine.isRunning()).isTrue();
            assertThat(registerCount.get()).isEqualTo(2);
            assertThat(engine.pendingRemoteRegistrationGroups()).isEmpty();
        }
    }

    @Test
    void localValidationFailureAlwaysFailsFastEvenInTolerantMode() {
        AtomicInteger transportCalls = new AtomicInteger(0);
        ExecutionTransport transport = new BaseRemoteTransport() {
            @Override
            public void registerHandlers(String nodeId, String workerGroup, List<HandlerRegistration> handlers) {
                transportCalls.incrementAndGet();
            }
        };

        JobEngineConfig config = JobEngineConfig.builder()
                .nodeId("remote-local-invalid-1")
                .workerGroup("orders")
                .schedulerEnabled(false)
                .workerEnabled(true)
                .consoleEnabled(false)
                .failFastOnStartupRegister(false)
                .build();

        try (JobEngine engine = JobEngine.builder()
                .clock(Clock.systemUTC())
                .config(config)
                .executionTransport(transport)
                .wakeupNotifier(new InMemoryScheduleWakeupNotifier())
                .jsonCodec(new DefaultJobJsonCodec())
                .registerHandler(new SimpleJobHandler() {
                    @Override
                    public String name() {
                        return "valid-name";
                    }

                    @Override
                    public String description() {
                        // 超出 JobInputValidator.MAX_DESCRIPTION_LENGTH 触发本地校验异常
                        return "x".repeat(2000);
                    }

                    @Override
                    public JobResult execute(JobContext context) {
                        return JobResult.ok();
                    }
                })
                .build()) {
            assertThatThrownBy(engine::start)
                    .isInstanceOfAny(JobValidationException.class, IllegalArgumentException.class);
            assertThat(engine.isRunning()).isFalse();
            assertThat(transportCalls.get()).isZero();
            assertThat(engine.pendingRemoteRegistrationGroups()).isEmpty();
        }
    }

    @Test
    void invalidCronTriggerConfigAlwaysFailsFastLocallyInPureRemoteMode() {
        AtomicInteger transportCalls = new AtomicInteger(0);
        ExecutionTransport transport = new BaseRemoteTransport() {
            @Override
            public void registerHandlers(String nodeId, String workerGroup, List<HandlerRegistration> handlers) {
                transportCalls.incrementAndGet();
            }
        };

        JobEngineConfig config = JobEngineConfig.builder()
                .nodeId("remote-invalid-cron-1")
                .workerGroup("orders")
                .schedulerEnabled(false)
                .workerEnabled(true)
                .consoleEnabled(false)
                .failFastOnStartupRegister(false)
                .build();

        try (JobEngine engine = JobEngine.builder()
                .clock(Clock.systemUTC())
                .config(config)
                .executionTransport(transport)
                .wakeupNotifier(new InMemoryScheduleWakeupNotifier())
                .jsonCodec(new DefaultJobJsonCodec())
                .registerHandler(new SimpleJobHandler() {
                    @Override
                    public String name() {
                        return "broken-cron-job";
                    }

                    @Override
                    public TriggerType triggerType() {
                        return TriggerType.CRON;
                    }

                    @Override
                    public String triggerConfig() {
                        return "{\"cron\":\"not-a-valid-cron\",\"zoneId\":\"Asia/Shanghai\"}";
                    }

                    @Override
                    public JobResult execute(JobContext context) {
                        return JobResult.ok();
                    }
                })
                .build()) {
            assertThatThrownBy(engine::start)
                    .isInstanceOfAny(JobValidationException.class, IllegalArgumentException.class)
                    .hasMessageContaining("Cron");
            assertThat(engine.isRunning()).isFalse();
            assertThat(transportCalls.get()).isZero();
            assertThat(engine.pendingRemoteRegistrationGroups()).isEmpty();
        }
    }

    @Test
    void interruptedStartupThreadDoesNotSwallowFailureAndRollsBackStartedState() {
        ExecutionTransport transport = new BaseRemoteTransport() {
            @Override
            public void registerHandlers(String nodeId, String workerGroup, List<HandlerRegistration> handlers) {
                Thread.currentThread().interrupt();
                throw new TransportException(0, "INTERRUPTED", "上报远程 JobHandler 元数据被中断");
            }
        };

        JobEngineConfig config = JobEngineConfig.builder()
                .nodeId("remote-interrupted-1")
                .workerGroup("orders")
                .schedulerEnabled(false)
                .workerEnabled(true)
                .consoleEnabled(false)
                .failFastOnStartupRegister(false)
                .build();

        try (JobEngine engine = JobEngine.builder()
                .clock(Clock.systemUTC())
                .config(config)
                .executionTransport(transport)
                .wakeupNotifier(new InMemoryScheduleWakeupNotifier())
                .jsonCodec(new DefaultJobJsonCodec())
                .registerHandler(new SimpleJobHandler() {
                    @Override
                    public String name() {
                        return "interrupted-job";
                    }

                    @Override
                    public JobResult execute(JobContext context) {
                        return JobResult.ok();
                    }
                })
                .build()) {
            try {
                assertThatThrownBy(engine::start)
                        .isInstanceOf(TransportException.class)
                        .hasMessageContaining("被中断");
                assertThat(Thread.currentThread().isInterrupted()).isTrue();
                assertThat(engine.isRunning()).isFalse();
                assertThat(engine.pendingRemoteRegistrationGroups()).isEmpty();
            } finally {
                // 清理测试线程中断位避免污染后续用例
                Thread.interrupted();
            }
        }
    }

    @Test
    void skipsPendingCompensationOnceEngineIsStopped() {
        AtomicInteger attempts = new AtomicInteger(0);
        ExecutionTransport transport = new BaseRemoteTransport() {
            @Override
            public void registerHandlers(String nodeId, String workerGroup, List<HandlerRegistration> handlers) {
                attempts.incrementAndGet();
                throw new TransportException(0, "NETWORK_ERROR", "ConnectException: Connection refused");
            }

            @Override
            public void registerNodeHeartbeat(WorkerNodeHeartbeat heartbeat) {
                throw new TransportException(0, "NETWORK_ERROR", "ConnectException: Connection refused");
            }
        };

        JobEngineConfig config = JobEngineConfig.builder()
                .nodeId("remote-stop-skip-1")
                .workerGroup("orders")
                .schedulerEnabled(false)
                .workerEnabled(true)
                .consoleEnabled(false)
                .heartbeatInterval(Duration.ofSeconds(30))
                .pollMinBackoff(Duration.ofMillis(100))
                .pollMaxBackoff(Duration.ofMillis(200))
                .build();

        JobEngine engine = JobEngine.builder()
                .clock(Clock.systemUTC())
                .config(config)
                .executionTransport(transport)
                .wakeupNotifier(new InMemoryScheduleWakeupNotifier())
                .jsonCodec(new DefaultJobJsonCodec())
                .registerHandler(new SimpleJobHandler() {
                    @Override
                    public String name() {
                        return "stop-skip-job";
                    }

                    @Override
                    public JobResult execute(JobContext context) {
                        return JobResult.ok();
                    }
                })
                .build();
        engine.start();
        assertThat(engine.pendingRemoteRegistrationGroups()).containsExactly("orders");
        assertThat(attempts.get()).isEqualTo(1);

        engine.close();
        assertThat(engine.isRunning()).isFalse();
        assertThat(engine.flushPendingRemoteRegistrationsOnce()).isZero();
        assertThat(engine.pendingRemoteRegistrationGroups()).isEmpty();
        assertThat(attempts.get()).isEqualTo(1);
    }

    @Test
    void embeddedModeStillFailsFastOnDatabaseRegistrationErrorAndRollsBackStartedState() {
        AtomicBoolean dbDown = new AtomicBoolean(true);
        JobDefinitionStore failingDefStore = (JobDefinitionStore) Proxy.newProxyInstance(
                JobDefinitionStore.class.getClassLoader(),
                new Class<?>[]{JobDefinitionStore.class},
                (proxy, method, args) -> {
                    if ("toString".equals(method.getName())) {
                        return "FailingJobDefinitionStore";
                    }
                    if ("findAll".equals(method.getName())) {
                        return List.of();
                    }
                    if (dbDown.get()) {
                        throw new IllegalStateException("模拟嵌入式数据库暂时不可用");
                    }
                    return false;
                });
        JobExecutionStore stubExecStore = (JobExecutionStore) Proxy.newProxyInstance(
                JobExecutionStore.class.getClassLoader(),
                new Class<?>[]{JobExecutionStore.class},
                (proxy, method, args) -> "toString".equals(method.getName()) ? "StubExecutionStore" : null);
        JobLogStore stubLogStore = (JobLogStore) Proxy.newProxyInstance(
                JobLogStore.class.getClassLoader(),
                new Class<?>[]{JobLogStore.class},
                (proxy, method, args) -> "toString".equals(method.getName()) ? "StubLogStore" : null);

        JobEngineConfig config = JobEngineConfig.builder()
                .nodeId("embedded-failfast-1")
                .workerGroup("orders")
                .schedulerEnabled(false)
                .workerEnabled(true)
                .consoleEnabled(false)
                .failFastOnStartupRegister(false)
                .build();

        try (JobEngine engine = JobEngine.builder()
                .clock(Clock.systemUTC())
                .config(config)
                .definitionStore(failingDefStore)
                .executionStore(stubExecStore)
                .logStore(stubLogStore)
                .executionTransport(new BaseRemoteTransport() { })
                .wakeupNotifier(new InMemoryScheduleWakeupNotifier())
                .jsonCodec(new DefaultJobJsonCodec())
                .registerHandler(new SimpleJobHandler() {
                    @Override
                    public String name() {
                        return "embedded-job";
                    }

                    @Override
                    public JobResult execute(JobContext context) {
                        return JobResult.ok();
                    }
                })
                .build()) {
            assertThat(engine.isPureRemoteWorkerMode()).isFalse();
            assertThatThrownBy(engine::start)
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("嵌入式数据库暂时不可用");
            assertThat(engine.isRunning()).isFalse();

            // 回滚后数据库恢复，再次 start() 可正常启动
            dbDown.set(false);
            engine.start();
            assertThat(engine.isRunning()).isTrue();
        }
    }
}
