package io.github.atengk.job.benchmark;

import com.zaxxer.hikari.HikariDataSource;
import io.github.atengk.job.core.client.JobClient;
import io.github.atengk.job.core.handler.JobContext;
import io.github.atengk.job.core.handler.SimpleJobHandler;
import io.github.atengk.job.core.model.EnqueueRequest;
import io.github.atengk.job.core.model.JobResult;
import io.github.atengk.job.core.model.OverlappingPolicy;
import io.github.atengk.job.core.spi.ConnectionProvider;
import io.github.atengk.job.core.spi.DefaultJobJsonCodec;
import io.github.atengk.job.core.spi.InMemoryScheduleWakeupNotifier;
import io.github.atengk.job.core.spi.ScheduleWakeupNotifier;
import io.github.atengk.job.engine.JobEngine;
import io.github.atengk.job.engine.JobEngineConfig;
import io.github.atengk.job.plugin.wakeup.redis.RedisScheduleWakeupNotifier;
import io.github.atengk.job.plugin.wakeup.redis.RedisWakeupConfig;
import io.github.atengk.job.storage.jdbc.dialect.SqlDialect;
import io.github.atengk.job.storage.jdbc.repository.JdbcJobDefinitionStore;
import io.github.atengk.job.storage.jdbc.repository.JdbcJobExecutionStore;
import io.github.atengk.job.storage.jdbc.repository.JdbcJobLogStore;
import io.github.atengk.job.storage.jdbc.repository.JdbcWorkerNodeStore;
import io.github.atengk.job.storage.jdbc.transport.DirectJdbcTransport;

import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 第 2 组压测：开启 {@code ateng-job-plugin-wakeup-redis} 前后的跨节点触发延迟与数据库空轮询 QPS 对比。
 *
 * <p>在真实 PostgreSQL 16 + Redis 7 上构建「1 个独立入队节点 + 4 个跨进程 Worker 节点」拓扑，
 * 完整对比三档典型运维配置，同时量化「消除高频空轮询」与「压低跨节点 P99 延迟」两项收益：</p>
 * <ol>
 *   <li>纯 DB 低延迟轮询（{@code 100ms..250ms}，无 Redis 时为追低延迟付出的高空轮询代价）；</li>
 *   <li>纯 DB 默认自适应轮询（{@code 200ms..2000ms}，M1 默认出厂基线）；</li>
 *   <li>Redis Pub/Sub 无状态唤醒 + 15s DB 兜底（M2 推荐配置：亚秒唤醒 + 极低空闲库载）。</li>
 * </ol>
 *
 * @author Ateng
 * @since 2026-12-30
 */
final class RedisWakeupBenchmark {

    // =========================================================================
    // 常量与对外入口（三档对比编排）
    // =========================================================================

    private static final String HANDLER_NAME = "bench-redis-wakeup";
    private static final String WORKER_GROUP = "bench-wakeup";
    private static final int WORKER_NODES = 4;

    private RedisWakeupBenchmark() {
    }

    static BenchmarkReport.RedisWakeupComparison run(BenchmarkCliOptions options) throws Exception {
        int triggerRounds = options.quickMode() ? 15 : 40;
        long idleWindowMs = options.quickMode() ? 8_000L : 15_000L;

        try (HikariDataSource ds = BenchmarkInfraSupport.createDataSource(
                "bench-redis-pg", options.pgUrl(), options.pgUser(), options.pgPassword(), 32)) {
            SqlDialect dialect = BenchmarkInfraSupport.migrateAndResetTables(ds);

            // 1. 纯 DB 低延迟轮询（无 Redis 下为了追求百毫秒级延迟必须高频扫库）
            BenchmarkReport.RedisWakeupSample lowLatencyDb = runScenario(
                    ds, dialect, options, false,
                    Duration.ofMillis(100), Duration.ofMillis(250),
                    triggerRounds, idleWindowMs,
                    "纯 DB 低延迟轮询 (100ms..250ms)");

            BenchmarkInfraSupport.clearAllRuntimeTables(ds);

            // 2. 纯 DB 默认自适应轮询（M1 默认平衡配置）
            BenchmarkReport.RedisWakeupSample defaultDb = runScenario(
                    ds, dialect, options, false,
                    Duration.ofMillis(200), Duration.ofSeconds(2),
                    triggerRounds, idleWindowMs,
                    "纯 DB 默认自适应轮询 (200ms..2000ms)");

            BenchmarkInfraSupport.clearAllRuntimeTables(ds);

            // 3. 开启 Lettuce Redis 无状态 Pub/Sub 唤醒（DB 轮询退居 10s..15s 故障兜底安全网）
            BenchmarkReport.RedisWakeupSample redisEnabled = runScenario(
                    ds, dialect, options, true,
                    Duration.ofSeconds(10), Duration.ofSeconds(15),
                    triggerRounds, idleWindowMs,
                    "Redis Pub/Sub 唤醒 + 15s 兜底");

            double qpsReductionVsLow = BenchmarkMetrics.percentReduction(lowLatencyDb.idlePollQps(), redisEnabled.idlePollQps());
            double qpsReductionVsDef = BenchmarkMetrics.percentReduction(defaultDb.idlePollQps(), redisEnabled.idlePollQps());
            double p99ReductionVsDef = BenchmarkMetrics.percentReduction(defaultDb.p99Ms(), redisEnabled.p99Ms());

            System.out.printf(
                    "[Suite 2] 空轮询QPS: 低延迟DB=%.2f / 默认DB=%.2f -> Redis=%.2f (降幅 %.1f%% / %.1f%%); 跨节点P99: 默认DB=%.1fms -> Redis=%.1fms (降幅 %.1f%%)%n",
                    lowLatencyDb.idlePollQps(), defaultDb.idlePollQps(), redisEnabled.idlePollQps(),
                    qpsReductionVsLow, qpsReductionVsDef, defaultDb.p99Ms(), redisEnabled.p99Ms(), p99ReductionVsDef);

            return new BenchmarkReport.RedisWakeupComparison(
                    triggerRounds,
                    idleWindowMs / 1000.0,
                    WORKER_NODES,
                    lowLatencyDb,
                    defaultDb,
                    redisEnabled,
                    qpsReductionVsLow,
                    qpsReductionVsDef,
                    p99ReductionVsDef
            );
        }
    }

    // =========================================================================
    // 单档跨节点空轮询 QPS 与触发延迟采样
    // =========================================================================

    private static BenchmarkReport.RedisWakeupSample runScenario(HikariDataSource ds,
                                                                 SqlDialect dialect,
                                                                 BenchmarkCliOptions options,
                                                                 boolean enableRedis,
                                                                 Duration minBackoff,
                                                                 Duration maxBackoff,
                                                                 int triggerRounds,
                                                                 long idleWindowMs,
                                                                 String label) throws Exception {
        ConnectionProvider cp = BenchmarkInfraSupport.connectionProvider(ds);
        DefaultJobJsonCodec jsonCodec = new DefaultJobJsonCodec();
        Clock clock = Clock.systemUTC();

        JdbcJobDefinitionStore defStore = new JdbcJobDefinitionStore(cp, dialect, jsonCodec);
        JdbcJobExecutionStore execStore = new JdbcJobExecutionStore(cp, dialect, jsonCodec);
        JdbcJobLogStore logStore = new JdbcJobLogStore(cp, dialect);
        JdbcWorkerNodeStore nodeStore = new JdbcWorkerNodeStore(cp, jsonCodec);
        BenchmarkInfraSupport.CountingExecutionTransport countingTransport =
                new BenchmarkInfraSupport.CountingExecutionTransport(
                        new DirectJdbcTransport(cp, dialect, logStore, jsonCodec, clock));

        List<AutoCloseable> closeables = new ArrayList<>();
        AtomicReference<CountDownLatch> currentRoundLatch = new AtomicReference<>();
        AtomicReference<Long> currentTriggerNanos = new AtomicReference<>(0L);
        AtomicReference<Long> currentObservedLatency = new AtomicReference<>(0L);

        SimpleJobHandler handler = new SimpleJobHandler() {
            @Override
            public String name() {
                return HANDLER_NAME;
            }

            @Override
            public String workerGroup() {
                return WORKER_GROUP;
            }

            @Override
            public OverlappingPolicy overlappingPolicy() {
                return OverlappingPolicy.CONCURRENT;
            }

            @Override
            public int maxConcurrency() {
                return 0;
            }

            @Override
            public JobResult execute(JobContext context) {
                long nowNanos = System.nanoTime();
                CountDownLatch latch = currentRoundLatch.get();
                if (latch != null) {
                    currentObservedLatency.set(Math.max(0L, nowNanos - currentTriggerNanos.get()));
                    latch.countDown();
                }
                return JobResult.ok();
            }
        };

        try {
            ScheduleWakeupNotifier producerWakeup = createWakeup(options, enableRedis, closeables);
            JobEngine producerEngine = JobEngine.builder()
                    .clock(clock)
                    .config(JobEngineConfig.builder()
                            .nodeId("bench-wakeup-producer")
                            .workerGroup(WORKER_GROUP)
                            .schedulerEnabled(false)
                            .workerEnabled(false)
                            .consoleEnabled(false)
                            .retentionEnabled(false)
                            .build())
                    .definitionStore(defStore)
                    .executionStore(execStore)
                    .logStore(logStore)
                    .workerNodeStore(nodeStore)
                    .executionTransport(new DirectJdbcTransport(cp, dialect, logStore, jsonCodec, clock))
                    .wakeupNotifier(producerWakeup)
                    .jsonCodec(jsonCodec)
                    .build();
            closeables.add(producerEngine);
            producerEngine.start();

            for (int i = 1; i <= WORKER_NODES; i++) {
                ScheduleWakeupNotifier workerWakeup = createWakeup(options, enableRedis, closeables);
                JobEngine worker = JobEngine.builder()
                        .clock(clock)
                        .config(JobEngineConfig.builder()
                                .nodeId("bench-wakeup-worker-" + i)
                                .workerGroup(WORKER_GROUP)
                                .schedulerEnabled(false)
                                .workerEnabled(true)
                                .consoleEnabled(false)
                                .retentionEnabled(false)
                                .maxConcurrency(4)
                                .pollMinBackoff(minBackoff)
                                .pollMaxBackoff(maxBackoff)
                                .virtualThreads(options.virtualThreads())
                                .shutdownTimeout(Duration.ofSeconds(5))
                                .build())
                        .definitionStore(defStore)
                        .executionStore(execStore)
                        .logStore(logStore)
                        .workerNodeStore(nodeStore)
                        .executionTransport(countingTransport)
                        .wakeupNotifier(workerWakeup)
                        .jsonCodec(jsonCodec)
                        .registerHandler(handler)
                        .build();
                closeables.add(worker);
                worker.start();
            }

            if (enableRedis) {
                BenchmarkInfraSupport.waitUntil(() -> {
                    for (AutoCloseable c : closeables) {
                        if (c instanceof RedisScheduleWakeupNotifier r && r != producerWakeup) {
                            if (r.state() != RedisScheduleWakeupNotifier.WakeupState.LISTENING) {
                                return false;
                            }
                        }
                    }
                    return true;
                }, Duration.ofSeconds(15), "Redis 唤醒节点全部进入 LISTENING");
                Thread.sleep(300L);
            } else {
                // 等待纯 DB Worker 自适应退避稳定进入空闲态
                Thread.sleep(2_200L);
            }

            // 阶段 A：测量空闲窗口内 4 个 Worker 对数据库的空轮询 QPS
            countingTransport.resetCounters();
            long idleStartNanos = System.nanoTime();
            Thread.sleep(idleWindowMs);
            long idleElapsedNanos = System.nanoTime() - idleStartNanos;
            double idlePollQps = countingTransport.emptyClaimCalls() / (idleElapsedNanos / 1_000_000_000.0);

            // 阶段 B：跨节点稀疏触发延迟分布（固定随机种子保可复现性）
            JobClient producerClient = producerEngine.client();
            Random rng = new Random(20261230L);
            long[] latencies = new long[triggerRounds];

            for (int w = 0; w < 3; w++) {
                CountDownLatch warmupLatch = new CountDownLatch(1);
                currentRoundLatch.set(warmupLatch);
                currentTriggerNanos.set(System.nanoTime());
                producerClient.enqueue(EnqueueRequest.immediate(HANDLER_NAME, null));
                if (!warmupLatch.await(15, TimeUnit.SECONDS)) {
                    throw new IllegalStateException(label + " 预热触发超时");
                }
                Thread.sleep(250L);
            }

            for (int round = 0; round < triggerRounds; round++) {
                Thread.sleep(250L + rng.nextInt(350));
                CountDownLatch roundLatch = new CountDownLatch(1);
                currentRoundLatch.set(roundLatch);
                currentTriggerNanos.set(System.nanoTime());
                producerClient.enqueue(EnqueueRequest.immediate(HANDLER_NAME, null));
                if (!roundLatch.await(15, TimeUnit.SECONDS)) {
                    throw new IllegalStateException(label + " 第 " + (round + 1) + " 轮触发超时");
                }
                latencies[round] = currentObservedLatency.get();
            }

            BenchmarkMetrics.LatencyStats stats = BenchmarkMetrics.computeLatency(latencies, triggerRounds, 1_000_000_000L);
            return new BenchmarkReport.RedisWakeupSample(
                    label,
                    idlePollQps,
                    stats.p50Ms(),
                    stats.p95Ms(),
                    stats.p99Ms(),
                    stats.maxMs()
            );
        } finally {
            for (int i = closeables.size() - 1; i >= 0; i--) {
                try {
                    closeables.get(i).close();
                } catch (Exception ignored) {
                    // 清理资源忽略关闭异常
                }
            }
        }
    }

    // =========================================================================
    // 唤醒实现工厂辅助
    // =========================================================================

    private static ScheduleWakeupNotifier createWakeup(BenchmarkCliOptions options,
                                                       boolean enableRedis,
                                                       List<AutoCloseable> closeables) {
        if (!enableRedis) {
            return new InMemoryScheduleWakeupNotifier();
        }
        RedisWakeupConfig config = RedisWakeupConfig.builder()
                .uri(options.redisUri())
                .channelPrefix("ateng:job:bench:wakeup:")
                .connectTimeout(Duration.ofSeconds(3))
                .shutdownQuietPeriod(Duration.ofMillis(20))
                .shutdownTimeout(Duration.ofMillis(300))
                .build();
        RedisScheduleWakeupNotifier notifier = new RedisScheduleWakeupNotifier(config);
        notifier.start();
        closeables.add(notifier);
        return notifier;
    }
}
