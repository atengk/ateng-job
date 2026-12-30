package io.github.atengk.job.benchmark;

import com.zaxxer.hikari.HikariDataSource;
import io.github.atengk.job.core.handler.JobContext;
import io.github.atengk.job.core.handler.SimpleJobHandler;
import io.github.atengk.job.core.model.EnqueueRequest;
import io.github.atengk.job.core.model.JobResult;
import io.github.atengk.job.core.model.OverlappingPolicy;
import io.github.atengk.job.core.spi.ConnectionProvider;
import io.github.atengk.job.core.spi.DefaultJobJsonCodec;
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
import io.github.atengk.job.transport.http.HttpPullTransport;
import io.github.atengk.job.transport.http.HttpPullTransportConfig;
import io.github.atengk.job.transport.http.WorkerAuthConfig;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * 第 3 组压测：跨库 {@code HttpPullTransport} 长轮询多远程执行节点横向扩展吞吐与中心资源开销曲线。
 *
 * <p>启动真实独立进程 {@code ateng-job-server} Fat Jar（开启 {@code /internal/worker/*} + {@code HMAC_SHA256}
 * + Redis 无状态唤醒），依次按独立 {@code WorkerGroup} 挂载 1 / 2 / 4 个零 DB 远程执行节点（避免跨档位残留挂起长轮询干扰），
 * 采集吞吐扩展倍率、稳态触发延迟以及中心 {@code /actuator/metrics} 实时 JVM 堆占用与 CPU 开销。</p>
 *
 * @author Ateng
 * @since 2026-12-30
 */
final class HttpPullScalingBenchmark {

    // =========================================================================
    // 常量、阶段枚举与对外入口
    // =========================================================================

    private static final String HMAC_SECRET = "YOUR_BENCH_HTTP_PULL_HMAC_SECRET_32";
    private static final int SLOTS_PER_NODE = 4;
    private static final long SIMULATED_WORK_MS = 150L;
    private static final Pattern METRIC_VALUE_PATTERN = Pattern.compile("\"value\"\\s*:\\s*([0-9]+(?:\\.[0-9]+)?(?:[eE][+-]?[0-9]+)?)");

    private enum Phase {
        WARMUP,
        THROUGHPUT,
        STEADY_LATENCY
    }

    private static final HttpClient HTTP = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(3))
            .build();

    private HttpPullScalingBenchmark() {
    }

    static List<BenchmarkReport.HttpPullScaleRow> run(BenchmarkCliOptions options) throws Exception {
        Path jarPath = resolveServerJar(options.serverJarPath());
        int jobCount = options.quickMode() ? 120 : 320;
        int latencyRounds = options.quickMode() ? 15 : 30;
        int[] nodeTiers = {1, 2, 4};

        try (HikariDataSource ds = BenchmarkInfraSupport.createDataSource(
                "bench-pull-pg", options.pgUrl(), options.pgUser(), options.pgPassword(), 32)) {
            SqlDialect dialect = BenchmarkInfraSupport.migrateAndResetTables(ds);

            Process serverProcess = startServerProcess(jarPath, options);
            String serverBaseUrl = "http://127.0.0.1:" + options.serverPort();
            try {
                waitServerReady(serverBaseUrl, serverProcess);

                List<BenchmarkReport.HttpPullScaleRow> rows = new ArrayList<>(nodeTiers.length);
                double baselineThroughput = 0.0;
                for (int nodes : nodeTiers) {
                    BenchmarkInfraSupport.clearAllRuntimeTables(ds);
                    BenchmarkReport.HttpPullScaleRow row = runTier(
                            ds, dialect, options, serverBaseUrl, nodes, jobCount, latencyRounds, baselineThroughput);
                    if (nodes == 1) {
                        baselineThroughput = row.throughputJobsPerSec();
                        row = new BenchmarkReport.HttpPullScaleRow(
                                row.remoteWorkerNodes(), row.totalWorkerSlots(), row.jobCount(),
                                row.throughputJobsPerSec(), 1.0,
                                row.p50Ms(), row.p95Ms(), row.p99Ms(),
                                row.serverHeapUsedMb(), row.serverCpuPercent());
                    }
                    rows.add(row);
                    System.out.printf(
                            "[Suite 3][%d nodes / %d slots] throughput=%.1f jobs/s (%.2fx), steadyP50=%.1fms, steadyP95=%.1fms, steadyP99=%.1fms, serverHeap=%.1fMB, serverCpu=%.1f%%%n",
                            row.remoteWorkerNodes(), row.totalWorkerSlots(),
                            row.throughputJobsPerSec(), row.scalingFactor(),
                            row.p50Ms(), row.p95Ms(), row.p99Ms(),
                            row.serverHeapUsedMb(), row.serverCpuPercent());
                }
                return rows;
            } finally {
                stopServerProcess(serverProcess);
            }
        }
    }

    // =========================================================================
    // 单档位多远程节点吞吐扩展与中心资源采样
    // =========================================================================

    private static BenchmarkReport.HttpPullScaleRow runTier(HikariDataSource ds,
                                                            SqlDialect dialect,
                                                            BenchmarkCliOptions options,
                                                            String serverBaseUrl,
                                                            int nodeCount,
                                                            int jobCount,
                                                            int latencyRounds,
                                                            double singleNodeThroughput) throws Exception {
        // 每档位采用独立 WorkerGroup 与定义键，彻底隔离前一档位已关闭连接可能尚未排空的 Server 侧长轮询句柄
        String workerGroup = "bench-pull-n" + nodeCount;
        String handlerName = "bench-http-pull-n" + nodeCount;

        ConnectionProvider cp = BenchmarkInfraSupport.connectionProvider(ds);
        DefaultJobJsonCodec jsonCodec = new DefaultJobJsonCodec();
        Clock clock = Clock.systemUTC();

        JdbcJobDefinitionStore defStore = new JdbcJobDefinitionStore(cp, dialect, jsonCodec);
        JdbcJobExecutionStore execStore = new JdbcJobExecutionStore(cp, dialect, jsonCodec);
        JdbcJobLogStore logStore = new JdbcJobLogStore(cp, dialect);
        JdbcWorkerNodeStore nodeStore = new JdbcWorkerNodeStore(cp, jsonCodec);

        RedisScheduleWakeupNotifier producerWakeup = new RedisScheduleWakeupNotifier(
                RedisWakeupConfig.builder()
                        .uri(options.redisUri())
                        .channelPrefix("ateng:job:bench:pull:")
                        .shutdownQuietPeriod(Duration.ofMillis(20))
                        .shutdownTimeout(Duration.ofMillis(300))
                        .build());
        producerWakeup.start();

        JobEngine producerEngine = JobEngine.builder()
                .clock(clock)
                .config(JobEngineConfig.builder()
                        .nodeId("bench-pull-producer-n" + nodeCount)
                        .workerGroup(workerGroup)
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

        AtomicReference<Phase> phase = new AtomicReference<>(Phase.WARMUP);
        int warmupCount = nodeCount * SLOTS_PER_NODE;
        CountDownLatch warmupLatch = new CountDownLatch(warmupCount);
        CountDownLatch measureLatch = new CountDownLatch(jobCount);
        AtomicReference<CountDownLatch> latencyLatch = new AtomicReference<>();
        AtomicLong singleTriggerStartNanos = new AtomicLong(0L);
        AtomicLong singleTriggerLatencyNanos = new AtomicLong(0L);

        List<AutoCloseable> resources = new ArrayList<>();
        resources.add(producerWakeup);
        resources.add(producerEngine);

        ScheduledExecutorService metricSampler = Executors.newSingleThreadScheduledExecutor();
        List<Double> heapSamplesMb = Collections.synchronizedList(new ArrayList<>());
        List<Double> cpuSamplesPct = Collections.synchronizedList(new ArrayList<>());

        try {
            producerEngine.start();

            // 启动 N 个独立零 DB 远程执行节点（纯 HttpPullTransport + HMAC_SHA256）
            for (int n = 1; n <= nodeCount; n++) {
                String nodeId = "bench-remote-n" + nodeCount + "-w" + n;
                HttpPullTransportConfig transportConfig = HttpPullTransportConfig.builder(serverBaseUrl)
                        .defaultWorkerGroup(workerGroup)
                        .authConfig(WorkerAuthConfig.hmacSha256ForGroup(workerGroup, HMAC_SECRET))
                        .connectTimeout(Duration.ofSeconds(3))
                        .requestTimeout(Duration.ofSeconds(15))
                        .build();
                HttpPullTransport transport = new HttpPullTransport(transportConfig);
                resources.add(transport);

                SimpleJobHandler handler = new SimpleJobHandler() {
                    @Override
                    public String name() {
                        return handlerName;
                    }

                    @Override
                    public String workerGroup() {
                        return workerGroup;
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
                    public JobResult execute(JobContext context) throws Exception {
                        long startedNanos = System.nanoTime();
                        Phase currentPhase = phase.get();
                        if (currentPhase == Phase.STEADY_LATENCY) {
                            singleTriggerLatencyNanos.set(Math.max(0L, startedNanos - singleTriggerStartNanos.get()));
                            CountDownLatch latch = latencyLatch.get();
                            if (latch != null) {
                                latch.countDown();
                            }
                            return JobResult.ok("ok");
                        }
                        // 模拟 150ms 典型微服务远程业务 I/O，客观呈现跨库多节点水平扩展曲线与中心负载开销
                        Thread.sleep(SIMULATED_WORK_MS);
                        if (currentPhase == Phase.WARMUP) {
                            warmupLatch.countDown();
                        } else {
                            measureLatch.countDown();
                        }
                        return JobResult.ok("ok");
                    }
                };

                JobEngine worker = JobEngine.builder()
                        .clock(clock)
                        .config(JobEngineConfig.builder()
                                .nodeId(nodeId)
                                .workerGroup(workerGroup)
                                .schedulerEnabled(false)
                                .workerEnabled(true)
                                .consoleEnabled(false)
                                .retentionEnabled(false)
                                .maxConcurrency(SLOTS_PER_NODE)
                                .claimBatchSize(SLOTS_PER_NODE)
                                .claimLongPollWait(Duration.ofSeconds(5))
                                .pollMinBackoff(Duration.ofMillis(20))
                                .pollMaxBackoff(Duration.ofMillis(80))
                                .heartbeatInterval(Duration.ofSeconds(5))
                                .virtualThreads(options.virtualThreads())
                                .shutdownTimeout(Duration.ofSeconds(5))
                                .build())
                        .executionTransport(transport)
                        .jsonCodec(jsonCodec)
                        .registerHandler(handler)
                        .build();
                resources.add(worker);
                worker.start();
            }

            BenchmarkInfraSupport.waitUntil(
                    () -> defStore.findByKey("default", handlerName).isPresent(),
                    Duration.ofSeconds(15),
                    "远端 Worker 处理器自动建档");
            BenchmarkInfraSupport.waitUntil(
                    () -> producerWakeup.state() == RedisScheduleWakeupNotifier.WakeupState.CONNECTED
                            || producerWakeup.state() == RedisScheduleWakeupNotifier.WakeupState.LISTENING,
                    Duration.ofSeconds(10),
                    "入队端 Redis 唤醒连接就绪");

            // 1. 预热
            for (int i = 0; i < warmupCount; i++) {
                producerEngine.client().enqueue(EnqueueRequest.immediate(handlerName, null));
            }
            if (!warmupLatch.await(30, TimeUnit.SECONDS)) {
                throw new IllegalStateException("Suite 3 预热超时，节点数=" + nodeCount + ", 剩余=" + warmupLatch.getCount());
            }
            BenchmarkInfraSupport.waitUntil(() -> BenchmarkInfraSupport.countActiveExecutions(ds) == 0L,
                    Duration.ofSeconds(15), "预热热表归零");

            // 2. 持续吞吐与中心 JVM 资源采样阶段
            phase.set(Phase.THROUGHPUT);
            metricSampler.scheduleAtFixedRate(() -> {
                double heapBytes = fetchActuatorMetric(serverBaseUrl + "/actuator/metrics/jvm.memory.used?tag=area:heap");
                double cpuRatio = fetchActuatorMetric(serverBaseUrl + "/actuator/metrics/process.cpu.usage");
                if (heapBytes > 0.0) {
                    heapSamplesMb.add(heapBytes / (1024.0 * 1024.0));
                }
                if (cpuRatio >= 0.0) {
                    cpuSamplesPct.add(cpuRatio * 100.0);
                }
            }, 50L, 200L, TimeUnit.MILLISECONDS);

            ExecutorService producers = Executors.newFixedThreadPool(4);
            long startNanos = System.nanoTime();
            try {
                int perThread = jobCount / 4;
                int rem = jobCount % 4;
                for (int t = 0; t < 4; t++) {
                    int cnt = perThread + (t < rem ? 1 : 0);
                    producers.submit(() -> {
                        for (int i = 0; i < cnt; i++) {
                            producerEngine.client().enqueue(EnqueueRequest.immediate(handlerName, null));
                        }
                    });
                }
                producers.shutdown();
                if (!producers.awaitTermination(60, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("Suite 3 批量入队超时");
                }
                if (!measureLatch.await(120, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("Suite 3 执行收敛超时，剩余=" + measureLatch.getCount());
                }
            } finally {
                producers.shutdownNow();
            }

            BenchmarkInfraSupport.waitUntil(() -> BenchmarkInfraSupport.countActiveExecutions(ds) == 0L,
                    Duration.ofSeconds(30), "Suite 3 热表归零");
            long elapsedNanos = System.nanoTime() - startNanos;
            metricSampler.shutdownNow();

            // 3. 稳态跨库触发延迟阶段（Redis 打断长轮询 -> 远程 Worker 开始执行）
            phase.set(Phase.STEADY_LATENCY);
            Thread.sleep(200L);
            long[] steadyLatencies = new long[latencyRounds];
            for (int r = 0; r < latencyRounds; r++) {
                CountDownLatch latch = new CountDownLatch(1);
                latencyLatch.set(latch);
                singleTriggerStartNanos.set(System.nanoTime());
                producerEngine.client().enqueue(EnqueueRequest.immediate(handlerName, null));
                if (!latch.await(10, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("Suite 3 稳态触发第 " + (r + 1) + " 轮超时，节点数=" + nodeCount);
                }
                steadyLatencies[r] = singleTriggerLatencyNanos.get();
                Thread.sleep(60L);
            }

            BenchmarkMetrics.LatencyStats stats = BenchmarkMetrics.computeLatency(steadyLatencies, jobCount, elapsedNanos);
            double avgHeapMb = average(heapSamplesMb);
            double avgCpuPct = average(cpuSamplesPct);
            double scaling = singleNodeThroughput > 0.0
                    ? BenchmarkMetrics.scalingFactor(singleNodeThroughput, stats.throughputPerSec())
                    : 1.0;

            return new BenchmarkReport.HttpPullScaleRow(
                    nodeCount,
                    nodeCount * SLOTS_PER_NODE,
                    jobCount,
                    stats.throughputPerSec(),
                    scaling,
                    stats.p50Ms(),
                    stats.p95Ms(),
                    stats.p99Ms(),
                    avgHeapMb,
                    avgCpuPct
            );
        } finally {
            metricSampler.shutdownNow();
            for (int i = resources.size() - 1; i >= 0; i--) {
                try {
                    resources.get(i).close();
                } catch (Exception ignored) {
                    // 清理释放资源
                }
            }
        }
    }

    // =========================================================================
    // 独立服务端进程生命周期管理与 Actuator 指标采集
    // =========================================================================

    static Path resolveServerJar(Path configuredPath) throws IOException {
        if (configuredPath != null) {
            if (Files.isRegularFile(configuredPath)) {
                return configuredPath.toAbsolutePath().normalize();
            }
            throw new IllegalStateException("显式指定的 ateng-job-server Fat Jar 不存在: " + configuredPath);
        }
        for (Path candidateDir : List.of(Path.of("ateng-job-server/target"), Path.of("../ateng-job-server/target"))) {
            if (!Files.isDirectory(candidateDir)) {
                continue;
            }
            try (Stream<Path> files = Files.list(candidateDir)) {
                Path found = files
                        .filter(Files::isRegularFile)
                        .filter(p -> {
                            String name = p.getFileName().toString();
                            return name.startsWith("ateng-job-server-")
                                    && name.endsWith(".jar")
                                    && !name.endsWith("-sources.jar")
                                    && !name.endsWith("-javadoc.jar");
                        })
                        .findFirst()
                        .orElse(null);
                if (found != null) {
                    return found.toAbsolutePath().normalize();
                }
            }
        }
        throw new IllegalStateException(
                "未自动发现可执行 ateng-job-server-*.jar（请先执行 ./mvnw -B -pl ateng-job-server -am package -DskipTests 或传入 --server-jar）");
    }

    private static Process startServerProcess(Path jarPath, BenchmarkCliOptions options) throws IOException {
        String javaBin = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        List<String> cmd = List.of(
                javaBin,
                "-Xms256m",
                "-Xmx512m",
                "-jar", jarPath.toString(),
                "--server.port=" + options.serverPort(),
                "--spring.datasource.url=" + options.pgUrl(),
                "--spring.datasource.username=" + options.pgUser(),
                "--spring.datasource.password=" + options.pgPassword(),
                "--spring.datasource.hikari.maximum-pool-size=40",
                "--logging.level.io.github.atengk.job=WARN",
                "--ateng.job.node-id=bench-hub-1",
                "--ateng.job.scheduler.enabled=false",
                "--ateng.job.worker.enabled=false",
                "--ateng.job.retention.enabled=false",
                "--ateng.job.console.enabled=false",
                "--ateng.job.virtual-threads=" + options.virtualThreads(),
                "--ateng.job.server.worker-transport.enabled=true",
                "--ateng.job.server.worker-auth.mode=HMAC_SHA256",
                "--ateng.job.server.worker-auth.hmac.global-secret=" + HMAC_SECRET,
                "--ateng.job.wakeup.redis.enabled=true",
                "--ateng.job.wakeup.redis.uri=" + options.redisUri(),
                "--ateng.job.wakeup.redis.channel-prefix=ateng:job:bench:pull:",
                "--management.endpoints.web.exposure.include=health,metrics"
        );
        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.redirectErrorStream(true);
        Path logFile = Files.createTempFile("ateng-job-bench-server-", ".log");
        pb.redirectOutput(logFile.toFile());
        System.out.println("[Suite 3] 启动独立中心进程: " + jarPath.getFileName() + " (port=" + options.serverPort() + ", log=" + logFile + ")");
        return pb.start();
    }

    private static void waitServerReady(String baseUrl, Process process) throws Exception {
        long deadline = System.nanoTime() + Duration.ofSeconds(60).toNanos();
        while (System.nanoTime() < deadline) {
            if (!process.isAlive()) {
                throw new IllegalStateException("ateng-job-server 进程提前退出，exitCode=" + process.exitValue());
            }
            try {
                HttpResponse<String> resp = HTTP.send(
                        HttpRequest.newBuilder(URI.create(baseUrl + "/actuator/health/readiness"))
                                .timeout(Duration.ofSeconds(2))
                                .GET()
                                .build(),
                        HttpResponse.BodyHandlers.ofString());
                if (resp.statusCode() == 200 && resp.body().contains("\"UP\"")) {
                    return;
                }
            } catch (Exception ignored) {
                // 等待启动
            }
            Thread.sleep(300L);
        }
        throw new IllegalStateException("等待 ateng-job-server 就绪探针超时: " + baseUrl);
    }

    private static void stopServerProcess(Process process) {
        if (process == null) {
            return;
        }
        process.destroy();
        try {
            if (!process.waitFor(15, TimeUnit.SECONDS)) {
                process.destroyForcibly();
            }
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            process.destroyForcibly();
        }
    }

    private static double fetchActuatorMetric(String url) {
        try {
            HttpResponse<String> resp = HTTP.send(
                    HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(2)).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() != 200) {
                return -1.0;
            }
            Matcher matcher = METRIC_VALUE_PATTERN.matcher(resp.body());
            if (matcher.find()) {
                return Double.parseDouble(matcher.group(1));
            }
        } catch (Exception ignored) {
            // 采样期间忽略偶发超时
        }
        return -1.0;
    }

    private static double average(List<Double> values) {
        if (values.isEmpty()) {
            return 0.0;
        }
        double sum = 0.0;
        int count = 0;
        for (Double v : values) {
            if (v != null && Double.isFinite(v)) {
                sum += v;
                count++;
            }
        }
        return count == 0 ? 0.0 : sum / count;
    }
}
