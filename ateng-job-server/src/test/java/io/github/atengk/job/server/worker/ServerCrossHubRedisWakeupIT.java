package io.github.atengk.job.server.worker;

import io.github.atengk.job.core.client.JobClient;
import io.github.atengk.job.core.model.ClaimedExecution;
import io.github.atengk.job.core.model.EnqueueRequest;
import io.github.atengk.job.core.model.ExecutionCompletion;
import io.github.atengk.job.core.model.ExecutionMode;
import io.github.atengk.job.core.model.HandlerRegistration;
import io.github.atengk.job.core.model.JobExecutionStatus;
import io.github.atengk.job.core.model.MisfirePolicy;
import io.github.atengk.job.core.model.NodeRole;
import io.github.atengk.job.core.model.OverlappingPolicy;
import io.github.atengk.job.core.model.TenantScope;
import io.github.atengk.job.core.model.TriggerType;
import io.github.atengk.job.core.model.WorkerNodeHeartbeat;
import io.github.atengk.job.core.model.WorkerTransportMode;
import io.github.atengk.job.core.spi.ScheduleWakeupNotifier;
import io.github.atengk.job.plugin.wakeup.redis.RedisScheduleWakeupNotifier;
import io.github.atengk.job.server.AtengJobServerApplication;
import io.github.atengk.job.transport.http.HttpPullTransport;
import io.github.atengk.job.transport.http.HttpPullTransportConfig;
import io.github.atengk.job.transport.http.WorkerAuthConfig;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.SpringApplication;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.env.Environment;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.utility.DockerImageName;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 双 {@code ateng-job-server} 共享 PostgreSQL 16 + Redis 7 跨中心节点实时长轮询唤醒集成测试
 * （由 {@code -Ptestcontainers} 触发）。
 *
 * <p>完整验收工单 #91 核心跨中心实时唤醒场景：</p>
 * <ol>
 *   <li>启动 2 台独立 {@link AtengJobServerApplication}（{@code hub-1} 与 {@code hub-2}）共享同一 PostgreSQL 16
 *       数据库与 Redis 7，均通过标准环境变量激活内置 {@link RedisScheduleWakeupNotifier} 与 {@code HMAC_SHA256} 独立机器鉴权；</li>
 *   <li>远程零 DB Worker 仅直连 {@code hub-1} 发起 20s 非阻塞 HTTP 长轮询挂起（{@code POST /internal/worker/claim}）；</li>
 *   <li>向 {@code hub-2} 触发任务入队，{@code hub-2} 落库后经 Redis Pub/Sub 实时通知 {@code hub-1}，
 *       立即打断 {@code hub-1} 上挂起的长轮询完成认领并结算至 {@code SUCCEEDED}，验证跨中心低延迟实时唤醒能力。</li>
 * </ol>
 *
 * @author Ateng
 * @since 2026-12-29
 */
class ServerCrossHubRedisWakeupIT {

    private static final Logger log = LoggerFactory.getLogger(ServerCrossHubRedisWakeupIT.class);
    private static final DockerImageName POSTGRES_IMAGE = DockerImageName.parse("postgres:16-alpine");
    private static final DockerImageName REDIS_IMAGE = DockerImageName.parse("redis:7-alpine");

    private static GenericContainer<?> postgres;
    private static GenericContainer<?> redis;

    @BeforeAll
    static void startContainers() {
        postgres = new GenericContainer<>(POSTGRES_IMAGE)
                .withExposedPorts(5432)
                .withEnv("POSTGRES_DB", "ateng_job_it")
                .withEnv("POSTGRES_USER", "ateng_job")
                .withEnv("POSTGRES_PASSWORD", "YOUR_IT_PG_PASSWORD")
                .waitingFor(Wait.forListeningPort().withStartupTimeout(Duration.ofSeconds(60)));
        redis = new GenericContainer<>(REDIS_IMAGE)
                .withExposedPorts(6379)
                .waitingFor(Wait.forListeningPort().withStartupTimeout(Duration.ofSeconds(60)));
        postgres.start();
        redis.start();
        log.info("Testcontainers PostgreSQL 16 ({}:{}) 与 Redis 7 ({}:{}) 已就绪",
                postgres.getHost(), postgres.getMappedPort(5432),
                redis.getHost(), redis.getMappedPort(6379));
    }

    @AfterAll
    static void stopContainers() {
        if (redis != null) {
            redis.stop();
        }
        if (postgres != null) {
            postgres.stop();
        }
    }

    @Test
    void enqueueOnServer2InterruptsLongPollOnServer1ViaRedisPubSubWithinMilliseconds() throws Exception {
        String jdbcUrl = "jdbc:postgresql://" + postgres.getHost() + ":" + postgres.getMappedPort(5432) + "/ateng_job_it";
        String redisUri = "redis://" + redis.getHost() + ":" + redis.getMappedPort(6379) + "/0";
        String ordersSecret = "YOUR_CROSS_HUB_ORDERS_HMAC_SECRET_32";

        try (ConfigurableApplicationContext server1 = startServer(
                     "hub-1", jdbcUrl, redisUri, ordersSecret, true);
             ConfigurableApplicationContext server2 = startServer(
                     "hub-2", jdbcUrl, redisUri, ordersSecret, false)) {

            // 1. 确认两台中心节点均已激活 Redis 无状态 Pub/Sub 唤醒插件
            assertThat(server1.getBean(ScheduleWakeupNotifier.class)).isInstanceOf(RedisScheduleWakeupNotifier.class);
            assertThat(server2.getBean(ScheduleWakeupNotifier.class)).isInstanceOf(RedisScheduleWakeupNotifier.class);

            String server1Url = "http://127.0.0.1:" + localPort(server1);
            WorkerLongPollClaimService server1LongPoll = server1.getBean(WorkerLongPollClaimService.class);
            JobClient server2Client = server2.getBean(JobClient.class);

            // 2. 远程 Worker 仅连接 server-1（长轮询挂起 20 秒）
            HttpPullTransportConfig workerConfig = HttpPullTransportConfig.builder(server1Url)
                    .defaultWorkerGroup("orders")
                    .requestTimeout(Duration.ofSeconds(10))
                    .authConfig(WorkerAuthConfig.hmacSha256ForGroup("orders", ordersSecret))
                    .build();

            ExecutorService workerPool = Executors.newSingleThreadExecutor();
            try (HttpPullTransport transport = new HttpPullTransport(workerConfig)) {
                transport.registerHandlers("orders-remote-1", "orders", List.of(
                        new HandlerRegistration(
                                TenantScope.DEFAULT_ID,
                                "cross-hub-wakeup-job",
                                "orders",
                                "跨中心 Redis 实时唤醒任务",
                                "验证 server-2 入队经 Redis Pub/Sub 打断 server-1 长轮询",
                                TriggerType.MANUAL,
                                "{}",
                                null,
                                null,
                                OverlappingPolicy.CONCURRENT,
                                MisfirePolicy.IGNORE,
                                60_000L,
                                0,
                                0,
                                0,
                                5_000L,
                                2,
                                30_000L,
                                true,
                                3,
                                300_000L,
                                ExecutionMode.CLUSTER
                        )
                ));
                long startedAt = System.currentTimeMillis();
                transport.registerNodeHeartbeat(new WorkerNodeHeartbeat(
                        "orders-remote-1",
                        "orders",
                        "remote-worker-host",
                        "127.0.0.1",
                        NodeRole.WORKER.bit(),
                        List.of("cross-hub-wakeup-job"),
                        4,
                        0,
                        startedAt,
                        startedAt,
                        WorkerTransportMode.HTTP_PULL
                ));

                // 3. 挂接 server-1 唤醒信号探针以独立度量纯 Redis Pub/Sub 跨中心信号打断延迟
                ScheduleWakeupNotifier server1Notifier = server1.getBean(ScheduleWakeupNotifier.class);
                AtomicReference<CountDownLatch> signalLatchRef = new AtomicReference<>();
                AtomicLong signalReceivedNanos = new AtomicLong();
                try (AutoCloseable signalSub = server1Notifier.subscribe("orders", () -> {
                    signalReceivedNanos.compareAndSet(0L, System.nanoTime());
                    CountDownLatch latch = signalLatchRef.get();
                    if (latch != null) {
                        latch.countDown();
                    }
                })) {
                    // 预热 1 轮（建立 Redis 订阅频道、Tomcat 异步管线与 PG 连接池热态）
                    measureCrossHubRound(workerPool, transport, server1LongPoll, server2Client,
                            signalLatchRef, signalReceivedNanos, "warmup");

                    // 4. 连续执行 5 轮跨中心长轮询打断并分别记录纯 Pub/Sub 信号延迟与完整认领往返延迟
                    List<Double> signalLatenciesMs = new ArrayList<>();
                    List<Double> claimLatenciesMs = new ArrayList<>();
                    for (int round = 1; round <= 5; round++) {
                        RoundLatency latency = measureCrossHubRound(
                                workerPool, transport, server1LongPoll, server2Client,
                                signalLatchRef, signalReceivedNanos, "round-" + round);
                        signalLatenciesMs.add(latency.signalMs());
                        claimLatenciesMs.add(latency.claimMs());
                    }
                    double signalMedianMs = median(signalLatenciesMs);
                    double claimMedianMs = median(claimLatenciesMs);
                    double claimMaxMs = Collections.max(claimLatenciesMs);
                    log.info("跨中心 Redis Pub/Sub 长轮询唤醒实测延迟: signalRoundsMs={}, signalMedianMs={}, claimRoundsMs={}, claimMedianMs={}, claimMaxMs={}",
                            signalLatenciesMs, String.format("%.2f", signalMedianMs),
                            claimLatenciesMs, String.format("%.2f", claimMedianMs), String.format("%.2f", claimMaxMs));

                    // 20s 长轮询窗口下，经 Redis Pub/Sub 跨中心即时打断，信号到达与认领往返均保持低毫秒级
                    assertThat(signalMedianMs).as("预热后跨中心 Redis Pub/Sub 信号到达中位延迟应保持亚 50ms 级").isLessThan(50.0);
                    assertThat(claimMaxMs).as("单次跨中心唤醒认领耗时应远低于长轮询超时（20,000ms）").isLessThan(1_000.0);
                    assertThat(claimMedianMs).as("预热后稳态跨中心唤醒认领中位延迟应保持低毫秒级").isLessThan(200.0);
                }
            } finally {
                workerPool.shutdownNow();
            }
        }
    }

    private record RoundLatency(double signalMs, double claimMs) {
    }

    private static double median(List<Double> values) {
        List<Double> sorted = new ArrayList<>(values);
        Collections.sort(sorted);
        return sorted.get(sorted.size() / 2);
    }

    private static RoundLatency measureCrossHubRound(ExecutorService workerPool,
                                                     HttpPullTransport transport,
                                                     WorkerLongPollClaimService server1LongPoll,
                                                     JobClient server2Client,
                                                     AtomicReference<CountDownLatch> signalLatchRef,
                                                     AtomicLong signalReceivedNanos,
                                                     String tag) throws Exception {
        long nowMs = System.currentTimeMillis();
        Future<List<ClaimedExecution>> claimFuture = workerPool.submit(() ->
                transport.claimBatch(
                        "orders-remote-1",
                        "orders",
                        List.of("cross-hub-wakeup-job"),
                        nowMs,
                        nowMs + 30_000L,
                        1,
                        20_000L));

        // 等待远程 Worker 的 POST /internal/worker/claim 确实在 server-1 上进入异步挂起态
        assertEventually(() -> server1LongPoll.activeLongPollCount() >= 1, 5_000L);
        // 额外等待极短时间确保 Redis SUBSCRIBE 回调通道完成挂载
        Thread.sleep(40);

        CountDownLatch signalLatch = new CountDownLatch(1);
        signalReceivedNanos.set(0L);
        signalLatchRef.set(signalLatch);

        long startNanos = System.nanoTime();
        String execId = server2Client.enqueue(EnqueueRequest.builder("cross-hub-wakeup-job")
                .tenantId(TenantScope.DEFAULT_ID)
                .params("{\"tag\":\"" + tag + "\"}")
                .build());
        long afterEnqueueNanos = System.nanoTime();

        List<ClaimedExecution> claimed = claimFuture.get(10, TimeUnit.SECONDS);
        double claimElapsedMs = (System.nanoTime() - startNanos) / 1_000_000.0;
        assertThat(signalLatch.await(5, TimeUnit.SECONDS)).isTrue();
        long sigNanos = signalReceivedNanos.get();
        // Redis Pub/Sub 在 enqueue 事务提交后发布，以较保守的 startNanos/afterEnqueueNanos 夹逼衡量纯信号延迟
        double signalMs = Math.max(0.0, (sigNanos - afterEnqueueNanos) / 1_000_000.0);

        assertThat(claimed).hasSize(1);
        ClaimedExecution item = claimed.get(0);
        assertThat(item.id()).isEqualTo(execId);

        // 模拟远程 Worker 完成执行并回报 server-1，随后从 server-2 侧核对共享 PG 终态一致
        boolean settled = transport.complete(new ExecutionCompletion(
                item.id(),
                "orders-remote-1",
                item.attempt(),
                JobExecutionStatus.SUCCEEDED,
                System.currentTimeMillis(),
                "done:" + tag,
                null,
                null,
                null
        ));
        assertThat(settled).isTrue();
        assertThat(server2Client.findExecution(execId))
                .isPresent()
                .get()
                .satisfies(exec -> {
                    assertThat(exec.status()).isEqualTo(JobExecutionStatus.SUCCEEDED);
                    assertThat(exec.resultSummary()).isEqualTo("done:" + tag);
                });
        return new RoundLatency(signalMs, claimElapsedMs);
    }

    private static ConfigurableApplicationContext startServer(String nodeId,
                                                              String jdbcUrl,
                                                              String redisUri,
                                                              String ordersSecret,
                                                              boolean autoMigrate) {
        return new SpringApplication(AtengJobServerApplication.class).run(
                "--server.port=0",
                "--spring.datasource.url=" + jdbcUrl,
                "--spring.datasource.username=ateng_job",
                "--spring.datasource.password=YOUR_IT_PG_PASSWORD",
                "--ATENG_JOB_NODE_ID=" + nodeId,
                "--ATENG_JOB_SCHEMA_AUTO_MIGRATE=" + autoMigrate,
                "--ATENG_JOB_SCHEDULER_ENABLED=false",
                "--ATENG_JOB_WORKER_ENABLED=false",
                "--ateng.job.retention.enabled=false",
                "--ATENG_JOB_SERVER_AUTH_MODE=NONE",
                "--ATENG_JOB_SERVER_WORKER_TRANSPORT_ENABLED=true",
                "--ATENG_JOB_SERVER_WORKER_AUTH_MODE=HMAC_SHA256",
                "--ateng.job.server.worker-auth.hmac.group-secrets.orders=" + ordersSecret,
                "--ATENG_JOB_WAKEUP_REDIS_ENABLED=true",
                "--ATENG_JOB_WAKEUP_REDIS_URI=" + redisUri,
                "--ATENG_JOB_WAKEUP_REDIS_CHANNEL_PREFIX=ateng:crosshub:it:",
                "--ATENG_JOB_WAKEUP_REDIS_SHUTDOWN_QUIET_PERIOD=0ms",
                "--ATENG_JOB_WAKEUP_REDIS_SHUTDOWN_TIMEOUT=1s"
        );
    }

    private static int localPort(ConfigurableApplicationContext ctx) {
        return Integer.parseInt(ctx.getBean(Environment.class).getRequiredProperty("local.server.port"));
    }

    private static void assertEventually(BooleanSupplier condition, long timeoutMs) throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            Thread.sleep(20);
        }
        assertThat(condition.getAsBoolean()).isTrue();
    }
}
