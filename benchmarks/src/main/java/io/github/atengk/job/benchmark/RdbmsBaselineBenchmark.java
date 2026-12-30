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
import io.github.atengk.job.engine.JobEngine;
import io.github.atengk.job.engine.JobEngineConfig;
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
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 第 1 组压测：纯 RDBMS（PostgreSQL 16 / MySQL 8.0）同库嵌入式吞吐与稳态触发延迟基线。
 *
 * <p>零 Redis、零 MQ，通过 {@link DirectJdbcTransport} 与 {@link JobEngine} 分为两个独立测量阶段，
 * 避免突发积压排队等待扭曲触发延迟口径：</p>
 * <ol>
 *   <li><strong>持续吞吐阶段</strong>：预热后并发入队并全量完成认领与终态结算，计算端到端 {@code jobs/s} 并核验 0 重复执行；</li>
 *   <li><strong>稳态触发延迟阶段</strong>：待队列清空后执行多轮非饱和触发，实测单次 {@code enqueue -> execute} P50/P95/P99/Max。</li>
 * </ol>
 *
 * @author Ateng
 * @since 2026-12-30
 */
final class RdbmsBaselineBenchmark {

    // =========================================================================
    // 常量、阶段枚举与对外入口
    // =========================================================================

    private static final String HANDLER_NAME = "bench-rdbms-noop";
    private static final String WORKER_GROUP = "bench-rdbms";

    private enum Phase {
        WARMUP,
        THROUGHPUT,
        STEADY_LATENCY
    }

    private RdbmsBaselineBenchmark() {
    }

    static List<BenchmarkReport.RdbmsBaselineRow> run(BenchmarkCliOptions options) throws Exception {
        int warmupCount = options.quickMode() ? 40 : 120;
        int throughputJobs = options.quickMode() ? 300 : 1_000;
        int latencyRounds = options.quickMode() ? 20 : 60;
        int workerConcurrency = 16;

        List<BenchmarkReport.RdbmsBaselineRow> rows = new ArrayList<>(2);
        rows.add(runForDatabase(
                "PostgreSQL 16",
                options.pgUrl(),
                options.pgUser(),
                options.pgPassword(),
                warmupCount,
                throughputJobs,
                latencyRounds,
                workerConcurrency,
                options.virtualThreads()
        ));
        rows.add(runForDatabase(
                "MySQL 8.0",
                options.mysqlUrl(),
                options.mysqlUser(),
                options.mysqlPassword(),
                warmupCount,
                throughputJobs,
                latencyRounds,
                workerConcurrency,
                options.virtualThreads()
        ));
        com.mysql.cj.jdbc.AbandonedConnectionCleanupThread.checkedShutdown();
        return rows;
    }

    // =========================================================================
    // 单库两阶段核心压测执行（持续吞吐 + 稳态触发延迟）
    // =========================================================================

    private static BenchmarkReport.RdbmsBaselineRow runForDatabase(String dbLabel,
                                                                   String jdbcUrl,
                                                                   String user,
                                                                   String password,
                                                                   int warmupCount,
                                                                   int throughputJobs,
                                                                   int latencyRounds,
                                                                   int workerConcurrency,
                                                                   boolean virtualThreads) throws Exception {
        try (HikariDataSource ds = BenchmarkInfraSupport.createDataSource("bench-" + dbLabel, jdbcUrl, user, password, 32)) {
            SqlDialect dialect = BenchmarkInfraSupport.migrateAndResetTables(ds);
            ConnectionProvider cp = BenchmarkInfraSupport.connectionProvider(ds);
            DefaultJobJsonCodec jsonCodec = new DefaultJobJsonCodec();
            Clock clock = Clock.systemUTC();

            JdbcJobDefinitionStore defStore = new JdbcJobDefinitionStore(cp, dialect, jsonCodec);
            JdbcJobExecutionStore execStore = new JdbcJobExecutionStore(cp, dialect, jsonCodec);
            JdbcJobLogStore logStore = new JdbcJobLogStore(cp, dialect);
            JdbcWorkerNodeStore nodeStore = new JdbcWorkerNodeStore(cp, jsonCodec);
            DirectJdbcTransport transport = new DirectJdbcTransport(cp, dialect, logStore, jsonCodec, clock);
            InMemoryScheduleWakeupNotifier wakeup = new InMemoryScheduleWakeupNotifier();

            Set<String> seenThroughputExecIds = ConcurrentHashMap.newKeySet();
            AtomicLong duplicates = new AtomicLong(0L);
            AtomicReference<Phase> phase = new AtomicReference<>(Phase.WARMUP);
            CountDownLatch warmupLatch = new CountDownLatch(warmupCount);
            CountDownLatch throughputLatch = new CountDownLatch(throughputJobs);
            AtomicReference<CountDownLatch> latencyLatch = new AtomicReference<>();
            AtomicLong singleTriggerStartNanos = new AtomicLong(0L);
            AtomicLong singleTriggerLatencyNanos = new AtomicLong(0L);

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
                    Phase currentPhase = phase.get();
                    if (currentPhase == Phase.WARMUP) {
                        warmupLatch.countDown();
                        return JobResult.ok();
                    }
                    if (currentPhase == Phase.THROUGHPUT) {
                        if (!seenThroughputExecIds.add(context.executionId())) {
                            duplicates.incrementAndGet();
                            return JobResult.ok();
                        }
                        throughputLatch.countDown();
                        return JobResult.ok();
                    }
                    singleTriggerLatencyNanos.set(Math.max(0L, nowNanos - singleTriggerStartNanos.get()));
                    CountDownLatch latch = latencyLatch.get();
                    if (latch != null) {
                        latch.countDown();
                    }
                    return JobResult.ok();
                }
            };

            JobEngineConfig engineConfig = JobEngineConfig.builder()
                    .nodeId("bench-rdbms-node")
                    .workerGroup(WORKER_GROUP)
                    .schedulerEnabled(false)
                    .workerEnabled(true)
                    .consoleEnabled(false)
                    .retentionEnabled(false)
                    .maxConcurrency(workerConcurrency)
                    .claimBatchSize(workerConcurrency)
                    .pollMinBackoff(Duration.ofMillis(20))
                    .pollMaxBackoff(Duration.ofMillis(200))
                    .virtualThreads(virtualThreads)
                    .shutdownTimeout(Duration.ofSeconds(10))
                    .build();

            try (JobEngine engine = JobEngine.builder()
                    .clock(clock)
                    .config(engineConfig)
                    .definitionStore(defStore)
                    .executionStore(execStore)
                    .logStore(logStore)
                    .workerNodeStore(nodeStore)
                    .executionTransport(transport)
                    .wakeupNotifier(wakeup)
                    .jsonCodec(jsonCodec)
                    .registerHandler(handler)
                    .build()) {
                engine.start();
                JobClient client = engine.client();

                // 1. 预热 JIT、连接池与数据库页缓存
                for (int i = 0; i < warmupCount; i++) {
                    client.enqueue(EnqueueRequest.immediate(HANDLER_NAME, null));
                }
                if (!warmupLatch.await(60, TimeUnit.SECONDS)) {
                    throw new IllegalStateException(dbLabel + " 预热超时，剩余=" + warmupLatch.getCount());
                }
                BenchmarkInfraSupport.waitUntil(
                        () -> BenchmarkInfraSupport.countActiveExecutions(ds) == 0L,
                        Duration.ofSeconds(15),
                        dbLabel + " 预热热表归零");

                // 2. 持续吞吐阶段（4 线程并发入队 + 16 槽位全量消费并回写冷表）
                phase.set(Phase.THROUGHPUT);
                ExecutorService producers = Executors.newFixedThreadPool(4);
                long burstStartNanos = System.nanoTime();
                try {
                    int perThread = throughputJobs / 4;
                    int remainder = throughputJobs % 4;
                    for (int t = 0; t < 4; t++) {
                        int count = perThread + (t < remainder ? 1 : 0);
                        producers.submit(() -> {
                            for (int i = 0; i < count; i++) {
                                client.enqueue(EnqueueRequest.immediate(HANDLER_NAME, null));
                            }
                        });
                    }
                    producers.shutdown();
                    if (!producers.awaitTermination(120, TimeUnit.SECONDS)) {
                        throw new IllegalStateException(dbLabel + " 入队线程超时");
                    }
                    if (!throughputLatch.await(180, TimeUnit.SECONDS)) {
                        throw new IllegalStateException(dbLabel + " 执行收敛超时，剩余=" + throughputLatch.getCount());
                    }
                } finally {
                    producers.shutdownNow();
                }

                BenchmarkInfraSupport.waitUntil(
                        () -> BenchmarkInfraSupport.countActiveExecutions(ds) == 0L,
                        Duration.ofSeconds(30),
                        dbLabel + " 热表归零");
                long burstElapsedNanos = System.nanoTime() - burstStartNanos;

                // 3. 稳态触发延迟阶段（非饱和单次触发，精确测量 enqueue -> execute start 延迟分布）
                phase.set(Phase.STEADY_LATENCY);
                long[] steadyLatencies = new long[latencyRounds];
                for (int i = 0; i < latencyRounds; i++) {
                    CountDownLatch latch = new CountDownLatch(1);
                    latencyLatch.set(latch);
                    singleTriggerStartNanos.set(System.nanoTime());
                    client.enqueue(EnqueueRequest.immediate(HANDLER_NAME, null));
                    if (!latch.await(10, TimeUnit.SECONDS)) {
                        throw new IllegalStateException(dbLabel + " 稳态触发第 " + (i + 1) + " 轮超时");
                    }
                    steadyLatencies[i] = singleTriggerLatencyNanos.get();
                    Thread.sleep(15L);
                }

                BenchmarkMetrics.LatencyStats stats = BenchmarkMetrics.computeLatency(
                        steadyLatencies, throughputJobs, burstElapsedNanos);

                System.out.printf(
                        "[Suite 1][%s] strategy=%s, jobs=%d, elapsed=%.2fs, throughput=%.1f jobs/s, steadyP50=%.1fms, steadyP95=%.1fms, steadyP99=%.1fms, max=%.1fms, dup=%d%n",
                        dbLabel, dialect.claimStrategy(), throughputJobs, burstElapsedNanos / 1e9,
                        stats.throughputPerSec(), stats.p50Ms(), stats.p95Ms(), stats.p99Ms(), stats.maxMs(),
                        duplicates.get());

                return new BenchmarkReport.RdbmsBaselineRow(
                        dbLabel,
                        dialect.claimStrategy().name(),
                        throughputJobs,
                        workerConcurrency,
                        burstElapsedNanos / 1_000_000_000.0,
                        stats.throughputPerSec(),
                        stats.p50Ms(),
                        stats.p95Ms(),
                        stats.p99Ms(),
                        stats.maxMs(),
                        duplicates.get()
                );
            }
        }
    }
}
