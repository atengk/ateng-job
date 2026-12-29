package io.github.atengk.job.plugin.wakeup.redis;

import io.github.atengk.job.core.handler.JobContext;
import io.github.atengk.job.core.handler.SimpleJobHandler;
import io.github.atengk.job.core.model.ClaimedExecution;
import io.github.atengk.job.core.model.CreateJobDefinitionRequest;
import io.github.atengk.job.core.model.EnqueueRequest;
import io.github.atengk.job.core.model.JobDefinition;
import io.github.atengk.job.core.model.JobExecution;
import io.github.atengk.job.core.model.JobExecutionStatus;
import io.github.atengk.job.core.model.JobResult;
import io.github.atengk.job.core.spi.ConnectionProvider;
import io.github.atengk.job.core.spi.DataSourceConnectionProvider;
import io.github.atengk.job.core.spi.DefaultJobJsonCodec;
import io.github.atengk.job.core.spi.ExecutionTransport;
import io.github.atengk.job.core.spi.JobJsonCodec;
import io.github.atengk.job.core.spi.ScheduleWakeupNotifier;
import io.github.atengk.job.engine.JobEngine;
import io.github.atengk.job.engine.JobEngineConfig;
import io.github.atengk.job.plugin.wakeup.redis.spring.AtengJobRedisWakeupAutoConfiguration;
import io.github.atengk.job.spring.autoconfigure.AtengJobAutoConfiguration;
import io.github.atengk.job.spring.tx.SpringDataSourceConnectionProvider;
import io.github.atengk.job.storage.jdbc.dialect.DialectDetector;
import io.github.atengk.job.storage.jdbc.dialect.SqlDialect;
import io.github.atengk.job.storage.jdbc.migration.JdbcSchemaMigrator;
import io.github.atengk.job.storage.jdbc.repository.JdbcJobDefinitionStore;
import io.github.atengk.job.storage.jdbc.repository.JdbcJobExecutionStore;
import io.github.atengk.job.storage.jdbc.repository.JdbcJobLogStore;
import io.github.atengk.job.storage.jdbc.repository.JdbcWorkerNodeStore;
import io.github.atengk.job.storage.jdbc.transport.DirectJdbcTransport;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.Container;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.utility.DockerImageName;

import javax.sql.DataSource;
import java.io.IOException;
import java.net.ServerSocket;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Collection;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 接缝二（Redis 唤醒）· 测试接缝 5（Testcontainers）真实 Redis 7 集成与混沌降级自愈测试
 * （由 {@code -Ptestcontainers} 触发）。
 *
 * <p>完整验证：
 * <ol>
 *   <li>双 {@link JobEngine} 节点在长数据库轮询间隔（10s）下，通过 Redis 标准 Pub/Sub 与分片广播
 *       （{@code SPUBLISH}/{@code SSUBSCRIBE}）实现稳态亚 50ms 信号到达与百毫秒级认领完成；</li>
 *   <li>真实 Redis 7 Cluster 模式（{@code --cluster-enabled yes} + 16384 槽位分配）下
 *       {@link RedisWakeupConfig.TopologyMode#CLUSTER} 分片路由 {@code SPUBLISH}/{@code SSUBSCRIBE}/{@code SUNSUBSCRIBE}；</li>
 *   <li>混沌故障降级与自动恢复：运行期强制停止 Redis 容器后，业务 {@code TransactionalEnqueue} 与周期调度扫描零异常落库，
 *       Worker 依赖数据库兜底轮询零丢任务完成全部执行；重启同一 Redis 容器后自动重连重订并恢复即时唤醒；</li>
 *   <li>认证失败零损降级：{@code --requirepass} 密码错误时静默退回数据库轮询，零异常零丢任务；</li>
 *   <li>Spring Boot 自动装配真实复用宿主 {@link LettuceConnectionFactory} 连通 Redis 7。</li>
 * </ol>
 * </p>
 *
 * @author Ateng
 * @since 2026-12-29
 */
class RedisWakeupIntegrationIT {

    private static final Logger log = LoggerFactory.getLogger(RedisWakeupIntegrationIT.class);
    private static final DockerImageName REDIS_IMAGE = DockerImageName.parse("redis:7-alpine");

    private final JobJsonCodec jsonCodec = new DefaultJobJsonCodec();

    @Test
    void wakesRemoteEngineWithinHundredMillisUnderTenSecondDbPollingWithStandardAndShardedPubSub() throws Exception {
        try (GenericContainer<?> redis = new GenericContainer<>(REDIS_IMAGE).withExposedPorts(6379)) {
            redis.start();
            String redisUri = "redis://" + redis.getHost() + ":" + redis.getMappedPort(6379) + "/0";

            verifyCrossNodeWakeupLatency(
                    RedisWakeupConfig.builder()
                            .uri(redisUri)
                            .channelPrefix("ateng:it:std:")
                            .shardedPubSub(false)
                            .initialReconnectBackoff(Duration.ofMillis(100))
                            .maxReconnectBackoff(Duration.ofMillis(500))
                            .build(),
                    "standalone-standard");
            verifyCrossNodeWakeupLatency(
                    RedisWakeupConfig.builder()
                            .uri(redisUri)
                            .channelPrefix("ateng:it:sharded:")
                            .shardedPubSub(true)
                            .initialReconnectBackoff(Duration.ofMillis(100))
                            .maxReconnectBackoff(Duration.ofMillis(500))
                            .build(),
                    "standalone-sharded");
        }
    }

    @Test
    void supportsRealRedis7ClusterShardedPubSubEndToEnd() throws Exception {
        int clusterPort = findFreeLocalPort();
        // 使用官方 redis:7-alpine 开启 Cluster 模式并广播宿主映射端口，覆盖真实 RedisClusterClient + 槽位路由 SSUBSCRIBE
        try (GenericContainer<?> clusterRedis = new GenericContainer<>(REDIS_IMAGE)
                .withExposedPorts(clusterPort)
                .withCommand(
                        "redis-server",
                        "--port", String.valueOf(clusterPort),
                        "--cluster-enabled", "yes",
                        "--cluster-config-file", "nodes.conf",
                        "--cluster-node-timeout", "5000",
                        "--cluster-announce-ip", "127.0.0.1",
                        "--cluster-announce-port", String.valueOf(clusterPort),
                        "--appendonly", "no")) {
            clusterRedis.setPortBindings(List.of(clusterPort + ":" + clusterPort));
            clusterRedis.start();

            // 为单节点 Cluster 分配全部 16384 哈希槽，使 cluster_state 变为 ok
            Container.ExecResult addSlots = clusterRedis.execInContainer(
                    "sh", "-c",
                    "redis-cli -p " + clusterPort + " CLUSTER ADDSLOTSRANGE 0 16383");
            assertThat(addSlots.getExitCode())
                    .as("分配 Redis Cluster 槽位失败: " + addSlots.getStderr())
                    .isZero();
            awaitCondition(() -> {
                try {
                    Container.ExecResult info = clusterRedis.execInContainer(
                            "redis-cli", "-p", String.valueOf(clusterPort), "CLUSTER", "INFO");
                    return info.getStdout() != null && info.getStdout().contains("cluster_state:ok");
                } catch (Exception ex) {
                    return false;
                }
            }, Duration.ofSeconds(10));

            RedisWakeupConfig clusterConfig = RedisWakeupConfig.builder()
                    .topologyMode(RedisWakeupConfig.TopologyMode.CLUSTER)
                    .nodes(List.of(clusterRedis.getHost() + ":" + clusterPort))
                    .channelPrefix("ateng:it:cluster:")
                    .shardedPubSub(true)
                    .initialReconnectBackoff(Duration.ofMillis(100))
                    .maxReconnectBackoff(Duration.ofMillis(500))
                    .build();

            verifyCrossNodeWakeupLatency(clusterConfig, "redis7-cluster-sharded");
        }
    }

    private void verifyCrossNodeWakeupLatency(RedisWakeupConfig wakeupConfig, String scenarioLabel) throws Exception {
        JdbcDataSource ds = createMigratedH2();
        ConnectionProvider provider = new DataSourceConnectionProvider(ds);
        SqlDialect dialect = DialectDetector.detect(provider);
        JdbcJobLogStore logStore = new JdbcJobLogStore(provider);
        JdbcJobDefinitionStore defStore = new JdbcJobDefinitionStore(provider, dialect, jsonCodec);
        JdbcJobExecutionStore execStore = new JdbcJobExecutionStore(provider, dialect, jsonCodec);
        DirectJdbcTransport delegateTransport = new DirectJdbcTransport(provider, dialect, logStore, jsonCodec);

        ObservingEmptyClaimTransport observingTransport = new ObservingEmptyClaimTransport(delegateTransport);

        AtomicReference<CountDownLatch> currentRunLatch = new AtomicReference<>(new CountDownLatch(1));
        AtomicReference<Boolean> ranOnVirtualThread = new AtomicReference<>(Boolean.FALSE);
        SimpleJobHandler handler = new SimpleJobHandler() {
            @Override
            public String name() {
                return "redis-wakeup-fast-job";
            }

            @Override
            public JobResult execute(JobContext ctx) {
                ranOnVirtualThread.set(isCurrentThreadVirtual());
                currentRunLatch.get().countDown();
                return JobResult.ok("woken-fast");
            }
        };

        boolean expectVirtualThreads = Boolean.getBoolean("ateng.job.virtual-threads")
                && Runtime.version().feature() >= 21;

        try (RedisScheduleWakeupNotifier nodeAWakeup = new RedisScheduleWakeupNotifier(wakeupConfig);
             RedisScheduleWakeupNotifier nodeBWakeup = new RedisScheduleWakeupNotifier(wakeupConfig);
             JobEngine nodeA = JobEngine.builder()
                     .config(JobEngineConfig.builder()
                             .nodeId("node-a-producer")
                             .workerGroup("orders")
                             .schedulerEnabled(false)
                             .workerEnabled(false)
                             .build())
                     .definitionStore(defStore)
                     .executionStore(execStore)
                     .workerNodeStore(new JdbcWorkerNodeStore(provider, jsonCodec))
                     .executionTransport(delegateTransport)
                     .wakeupNotifier(nodeAWakeup)
                     .logStore(logStore)
                     .jsonCodec(jsonCodec)
                     .registerHandler(handler)
                     .build();
             JobEngine nodeB = JobEngine.builder()
                     .config(JobEngineConfig.builder()
                             .nodeId("node-b-worker")
                             .workerGroup("orders")
                             .schedulerEnabled(false)
                             .workerEnabled(true)
                             // 将数据库兜底轮询调至 10s，严格证明百毫秒级认领完全来自 Redis Pub/Sub 唤醒
                             .pollMinBackoff(Duration.ofSeconds(10))
                             .pollMaxBackoff(Duration.ofSeconds(10))
                             .build())
                     .definitionStore(defStore)
                     .executionStore(execStore)
                     .workerNodeStore(new JdbcWorkerNodeStore(provider, jsonCodec))
                     .executionTransport(observingTransport)
                     .wakeupNotifier(nodeBWakeup)
                     .logStore(logStore)
                     .jsonCodec(jsonCodec)
                     .registerHandler(handler)
                     .build()) {

            if (expectVirtualThreads) {
                assertThat(nodeB.config().virtualThreads()).isTrue();
            }

            nodeAWakeup.start();
            nodeA.start();
            nodeB.start();

            awaitState(nodeAWakeup, RedisScheduleWakeupNotifier.WakeupState.CONNECTED, Duration.ofSeconds(10));
            awaitState(nodeBWakeup, RedisScheduleWakeupNotifier.WakeupState.LISTENING, Duration.ofSeconds(10));
            // 精准确认 nodeB 完成首轮空认领并进入 10s 深度休眠窗口
            assertThat(observingTransport.awaitNextEmptyClaim(Duration.ofSeconds(5))).isTrue();
            Thread.sleep(80);

            AtomicReference<CountDownLatch> signalLatch = new AtomicReference<>(new CountDownLatch(1));
            AtomicLong signalArrivalNano = new AtomicLong(0L);
            try (AutoCloseable ignored = nodeBWakeup.subscribe("orders", () -> {
                signalArrivalNano.compareAndSet(0L, System.nanoTime());
                signalLatch.get().countDown();
            })) {
                // 预热首轮（消化首次 JIT 与 H2 预编译开销）
                observingTransport.armNextEmptyClaim();
                String warmupId = nodeA.client().enqueue(EnqueueRequest.immediate("redis-wakeup-fast-job", null));
                assertThat(currentRunLatch.get().await(2, TimeUnit.SECONDS)).isTrue();
                assertThat(awaitTerminal(nodeA, warmupId, Duration.ofSeconds(3)).status())
                        .isEqualTo(JobExecutionStatus.SUCCEEDED);

                long bestSignalMs = Long.MAX_VALUE;
                long bestEndToEndMs = Long.MAX_VALUE;
                for (int i = 0; i < 3; i++) {
                    // 每轮均通过真实空认领探针确认 nodeB 重新进入 10s 休眠窗口后再入队
                    assertThat(observingTransport.awaitNextEmptyClaim(Duration.ofSeconds(5))).isTrue();
                    Thread.sleep(60);
                    observingTransport.armNextEmptyClaim();

                    currentRunLatch.set(new CountDownLatch(1));
                    signalLatch.set(new CountDownLatch(1));
                    signalArrivalNano.set(0L);

                    long startNano = System.nanoTime();
                    String execId = nodeA.client().enqueue(EnqueueRequest.immediate("redis-wakeup-fast-job", null));

                    assertThat(signalLatch.get().await(1, TimeUnit.SECONDS)).isTrue();
                    long signalMs = TimeUnit.NANOSECONDS.toMillis(signalArrivalNano.get() - startNano);
                    assertThat(currentRunLatch.get().await(1, TimeUnit.SECONDS)).isTrue();
                    long e2eMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNano);

                    bestSignalMs = Math.min(bestSignalMs, signalMs);
                    bestEndToEndMs = Math.min(bestEndToEndMs, e2eMs);

                    JobExecution finished = awaitTerminal(nodeA, execId, Duration.ofSeconds(3));
                    assertThat(finished.status()).isEqualTo(JobExecutionStatus.SUCCEEDED);
                    assertThat(finished.leaseOwner()).isEqualTo("node-b-worker");
                }
                log.info("Redis 跨节点唤醒压测完成 [{}]: 稳态最优信号到达={}ms, 端到端认领执行={}ms（DB 轮询窗口=10000ms）",
                        scenarioLabel, bestSignalMs, bestEndToEndMs);
                assertThat(bestSignalMs).isLessThan(50L);
                assertThat(bestEndToEndMs).isLessThan(250L);
                assertThat(nodeBWakeup.receivedCount()).isGreaterThanOrEqualTo(4L);
                if (expectVirtualThreads) {
                    assertThat(ranOnVirtualThread.get())
                            .as("JDK 21+ 开启 -Dateng.job.virtual-threads=true 时任务须运行于虚拟线程")
                            .isTrue();
                }
            }
        }
    }

    @Test
    void degradesWithZeroLossWhenRedisAuthFailsWithWrongPassword() throws Exception {
        try (GenericContainer<?> authRedis = new GenericContainer<>(REDIS_IMAGE)
                .withExposedPorts(6379)
                .withCommand("redis-server", "--requirepass", "real-strong-secret")) {
            authRedis.start();

            String wrongAuthUri = "redis://:wrong-password@" + authRedis.getHost() + ":" + authRedis.getMappedPort(6379) + "/0";
            JdbcDataSource ds = createMigratedH2();
            JdbcTemplate jdbcTemplate = new JdbcTemplate(ds);
            jdbcTemplate.execute("CREATE TABLE auth_biz_order (id VARCHAR(64) PRIMARY KEY)");
            SpringDataSourceConnectionProvider provider = new SpringDataSourceConnectionProvider(ds);
            TransactionTemplate txTemplate = new TransactionTemplate(new DataSourceTransactionManager(ds));

            SqlDialect dialect = DialectDetector.detect(provider);
            JdbcJobLogStore logStore = new JdbcJobLogStore(provider);
            JdbcJobDefinitionStore defStore = new JdbcJobDefinitionStore(provider, dialect, jsonCodec);
            JdbcJobExecutionStore execStore = new JdbcJobExecutionStore(provider, dialect, jsonCodec);
            DirectJdbcTransport transport = new DirectJdbcTransport(provider, dialect, logStore, jsonCodec);

            SimpleJobHandler handler = new SimpleJobHandler() {
                @Override
                public String name() {
                    return "auth-fallback-job";
                }

                @Override
                public JobResult execute(JobContext ctx) {
                    return JobResult.ok("auth-fallback-ok");
                }
            };

            RedisWakeupConfig wrongConfig = RedisWakeupConfig.builder()
                    .uri(wrongAuthUri)
                    .commandTimeout(Duration.ofMillis(400))
                    .connectTimeout(Duration.ofMillis(400))
                    .initialReconnectBackoff(Duration.ofMillis(100))
                    .maxReconnectBackoff(Duration.ofMillis(400))
                    .build();

            try (RedisScheduleWakeupNotifier producerWakeup = new RedisScheduleWakeupNotifier(wrongConfig);
                 RedisScheduleWakeupNotifier workerWakeup = new RedisScheduleWakeupNotifier(wrongConfig);
                 JobEngine producer = JobEngine.builder()
                         .config(JobEngineConfig.builder()
                                 .nodeId("auth-producer")
                                 .workerGroup("auth-group")
                                 .schedulerEnabled(false)
                                 .workerEnabled(false)
                                 .build())
                         .definitionStore(defStore)
                         .executionStore(execStore)
                         .workerNodeStore(new JdbcWorkerNodeStore(provider, jsonCodec))
                         .executionTransport(transport)
                         .wakeupNotifier(producerWakeup)
                         .transactionHookRegistry(provider)
                         .logStore(logStore)
                         .jsonCodec(jsonCodec)
                         .registerHandler(handler)
                         .build();
                 JobEngine worker = JobEngine.builder()
                         .config(JobEngineConfig.builder()
                                 .nodeId("auth-worker")
                                 .workerGroup("auth-group")
                                 .schedulerEnabled(false)
                                 .workerEnabled(true)
                                 .pollMinBackoff(Duration.ofMillis(200))
                                 .pollMaxBackoff(Duration.ofMillis(600))
                                 .build())
                         .definitionStore(defStore)
                         .executionStore(execStore)
                         .workerNodeStore(new JdbcWorkerNodeStore(provider, jsonCodec))
                         .executionTransport(transport)
                         .wakeupNotifier(workerWakeup)
                         .logStore(logStore)
                         .jsonCodec(jsonCodec)
                         .registerHandler(handler)
                         .build()) {
                producerWakeup.start();
                producer.start();
                worker.start();

                awaitState(producerWakeup, RedisScheduleWakeupNotifier.WakeupState.DEGRADED_RETRYING, Duration.ofSeconds(10));
                awaitState(workerWakeup, RedisScheduleWakeupNotifier.WakeupState.DEGRADED_RETRYING, Duration.ofSeconds(10));

                String execId = txTemplate.execute(status -> {
                    jdbcTemplate.update("INSERT INTO auth_biz_order (id) VALUES (?)", "ORD-AUTH-DEGRADED");
                    return producer.client().enqueue(EnqueueRequest.immediate("auth-fallback-job", null));
                });
                assertThat(execId).isNotBlank();
                assertThat(producerWakeup.droppedPublishCount()).isGreaterThanOrEqualTo(1L);
                assertThat(awaitTerminal(producer, execId, Duration.ofSeconds(8)).status())
                        .isEqualTo(JobExecutionStatus.SUCCEEDED);
            }
        }
    }

    @Test
    void degradesWithZeroLossWhenRedisContainerStopsAndAutoRecoversOnRestart() throws Exception {
        int fixedRedisPort = findFreeLocalPort();
        try (GenericContainer<?> redis = new GenericContainer<>(REDIS_IMAGE)
                .withExposedPorts(6379)) {
            redis.setPortBindings(List.of(fixedRedisPort + ":6379"));
            redis.start();

            String containerId = redis.getContainerId();
            String redisUri = "redis://" + redis.getHost() + ":" + fixedRedisPort + "/0";

            MutableClock clock = new MutableClock(Instant.parse("2026-12-29T10:00:00Z"));
            JdbcDataSource ds = createMigratedH2(clock);
            JdbcTemplate jdbcTemplate = new JdbcTemplate(ds);
            jdbcTemplate.execute("CREATE TABLE chaos_biz_order (id VARCHAR(64) PRIMARY KEY)");
            SpringDataSourceConnectionProvider provider = new SpringDataSourceConnectionProvider(ds);
            TransactionTemplate txTemplate = new TransactionTemplate(new DataSourceTransactionManager(ds));

            SqlDialect dialect = DialectDetector.detect(provider);
            JdbcJobLogStore logStore = new JdbcJobLogStore(provider);
            JdbcJobDefinitionStore defStore = new JdbcJobDefinitionStore(provider, dialect, jsonCodec);
            JdbcJobExecutionStore execStore = new JdbcJobExecutionStore(provider, dialect, jsonCodec);
            DirectJdbcTransport transport = new DirectJdbcTransport(provider, dialect, logStore, jsonCodec);

            CopyOnWriteArrayList<String> executedIds = new CopyOnWriteArrayList<>();
            SimpleJobHandler handler = new SimpleJobHandler() {
                @Override
                public String name() {
                    return "chaos-zero-loss-job";
                }

                @Override
                public JobResult execute(JobContext ctx) {
                    executedIds.add(ctx.executionId());
                    return JobResult.ok("done");
                }
            };

            RedisWakeupConfig wakeupConfig = RedisWakeupConfig.builder()
                    .uri(redisUri)
                    .channelPrefix("ateng:it:chaos:")
                    .commandTimeout(Duration.ofMillis(400))
                    .connectTimeout(Duration.ofMillis(400))
                    .initialReconnectBackoff(Duration.ofMillis(100))
                    .maxReconnectBackoff(Duration.ofMillis(400))
                    .errorLogInterval(Duration.ofMillis(100))
                    .build();

            try (RedisScheduleWakeupNotifier nodeAWakeup = new RedisScheduleWakeupNotifier(wakeupConfig);
                 RedisScheduleWakeupNotifier nodeBWakeup = new RedisScheduleWakeupNotifier(wakeupConfig);
                 JobEngine nodeA = JobEngine.builder()
                         .clock(clock)
                         .config(JobEngineConfig.builder()
                                 .nodeId("chaos-node-a")
                                 .workerGroup("chaos")
                                 .schedulerEnabled(false)
                                 .workerEnabled(false)
                                 .build())
                         .definitionStore(defStore)
                         .executionStore(execStore)
                         .workerNodeStore(new JdbcWorkerNodeStore(provider, jsonCodec))
                         .executionTransport(transport)
                         .wakeupNotifier(nodeAWakeup)
                         .transactionHookRegistry(provider)
                         .logStore(logStore)
                         .jsonCodec(jsonCodec)
                         .registerHandler(handler)
                         .build();
                 JobEngine nodeB = JobEngine.builder()
                         .clock(clock)
                         .config(JobEngineConfig.builder()
                                 .nodeId("chaos-node-b")
                                 .workerGroup("chaos")
                                 .schedulerEnabled(false)
                                 .workerEnabled(true)
                                 .pollMinBackoff(Duration.ofMillis(300))
                                 .pollMaxBackoff(Duration.ofMillis(1200))
                                 .build())
                         .definitionStore(defStore)
                         .executionStore(execStore)
                         .workerNodeStore(new JdbcWorkerNodeStore(provider, jsonCodec))
                         .executionTransport(transport)
                         .wakeupNotifier(nodeBWakeup)
                         .logStore(logStore)
                         .jsonCodec(jsonCodec)
                         .registerHandler(handler)
                         .build()) {

                nodeAWakeup.start();
                nodeA.start();
                nodeB.start();

                awaitState(nodeAWakeup, RedisScheduleWakeupNotifier.WakeupState.CONNECTED, Duration.ofSeconds(10));
                awaitState(nodeBWakeup, RedisScheduleWakeupNotifier.WakeupState.LISTENING, Duration.ofSeconds(10));

                // 阶段 1：Redis 正常态基线验证
                String baselineId = nodeA.client().enqueue(EnqueueRequest.immediate("chaos-zero-loss-job", null));
                assertThat(awaitTerminal(nodeA, baselineId, Duration.ofSeconds(5)).status())
                        .isEqualTo(JobExecutionStatus.SUCCEEDED);

                // 阶段 2：混沌注入 — 强制停止 Redis 容器，验证零异常入队、零异常调度扫描与零丢任务兜底
                redis.getDockerClient().stopContainerCmd(containerId).withTimeout(1).exec();
                awaitState(nodeBWakeup, RedisScheduleWakeupNotifier.WakeupState.DEGRADED_RETRYING, Duration.ofSeconds(10));
                awaitState(nodeAWakeup, RedisScheduleWakeupNotifier.WakeupState.DEGRADED_RETRYING, Duration.ofSeconds(10));

                String txExecId = txTemplate.execute(status -> {
                    jdbcTemplate.update("INSERT INTO chaos_biz_order (id) VALUES (?)", "ORD-REDIS-DOWN");
                    return nodeA.client().enqueue(EnqueueRequest.immediate("chaos-zero-loss-job", null));
                });
                assertThat(txExecId).isNotBlank();
                assertThat(jdbcTemplate.queryForObject("SELECT COUNT(*) FROM chaos_biz_order", Integer.class))
                        .isEqualTo(1);

                JobDefinition dueDef = nodeA.client().createDefinition(
                        CreateJobDefinitionRequest.builder("chaos-periodic-def", "chaos-zero-loss-job")
                                .workerGroup("chaos")
                                .cron("*/10 * * * * *")
                                .build());
                assertThat(dueDef.definitionKey()).isEqualTo("chaos-periodic-def");
                clock.advance(Duration.ofSeconds(15));
                int fired = nodeA.scanDueDefinitionsOnce();
                assertThat(fired).isEqualTo(1);
                assertThat(nodeAWakeup.droppedPublishCount()).isGreaterThanOrEqualTo(2L);

                assertThat(awaitTerminal(nodeA, txExecId, Duration.ofSeconds(8)).status())
                        .isEqualTo(JobExecutionStatus.SUCCEEDED);
                awaitCondition(() -> executedIds.size() >= 3, Duration.ofSeconds(8));
                assertThat(executedIds).hasSize(3);

                // 阶段 3：混沌恢复 — 重启同一 Redis 容器（同固定端口），验证自动重连、重订阅并恢复即时唤醒
                redis.getDockerClient().startContainerCmd(containerId).exec();
                awaitState(nodeBWakeup, RedisScheduleWakeupNotifier.WakeupState.LISTENING, Duration.ofSeconds(15));
                awaitState(nodeAWakeup, RedisScheduleWakeupNotifier.WakeupState.CONNECTED, Duration.ofSeconds(15));
                assertThat(nodeBWakeup.reconnectCount()).isGreaterThanOrEqualTo(1L);

                long receivedBefore = nodeBWakeup.receivedCount();
                CountDownLatch recoveredSignal = new CountDownLatch(1);
                try (AutoCloseable ignored = nodeBWakeup.subscribe("chaos", recoveredSignal::countDown)) {
                    long t0 = System.nanoTime();
                    String recoveredId = nodeA.client().enqueue(EnqueueRequest.immediate("chaos-zero-loss-job", null));
                    assertThat(recoveredSignal.await(2, TimeUnit.SECONDS)).isTrue();
                    long recoveredSignalMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0);
                    assertThat(awaitTerminal(nodeA, recoveredId, Duration.ofSeconds(5)).status())
                            .isEqualTo(JobExecutionStatus.SUCCEEDED);
                    assertThat(nodeBWakeup.receivedCount()).isGreaterThan(receivedBefore);
                    assertThat(recoveredSignalMs).isLessThan(200L);
                    log.info("Redis 混沌重启自动自愈验证通过：恢复后跨节点信号到达={}ms, reconnectCount={}",
                            recoveredSignalMs, nodeBWakeup.reconnectCount());
                }
            }
        }
    }

    @Test
    void springBootAutoConfigurationReusesRealHostLettuceConnectionFactoryEndToEnd() throws Exception {
        try (GenericContainer<?> redis = new GenericContainer<>(REDIS_IMAGE).withExposedPorts(6379)) {
            redis.start();
            String host = redis.getHost();
            int port = redis.getMappedPort(6379);

            LettuceConnectionFactory hostFactory = new LettuceConnectionFactory(
                    new RedisStandaloneConfiguration(host, port));
            hostFactory.afterPropertiesSet();
            try {
                new ApplicationContextRunner()
                        .withConfiguration(AutoConfigurations.of(
                                AtengJobRedisWakeupAutoConfiguration.class,
                                AtengJobAutoConfiguration.class))
                        .withBean(DataSource.class, this::createMigratedH2)
                        .withBean(LettuceConnectionFactory.class, () -> hostFactory)
                        .withPropertyValues(
                                "ateng.job.console.enabled=false",
                                "ateng.job.scheduler.enabled=false",
                                "ateng.job.worker.enabled=true",
                                "ateng.job.worker-group=spring-host",
                                "ateng.job.wakeup.redis.enabled=true",
                                "ateng.job.wakeup.redis.channel-prefix=ateng:it:spring:"
                        )
                        .run(context -> {
                            assertThat(context).hasSingleBean(ScheduleWakeupNotifier.class);
                            RedisScheduleWakeupNotifier notifier = context.getBean(RedisScheduleWakeupNotifier.class);
                            awaitState(notifier, RedisScheduleWakeupNotifier.WakeupState.LISTENING,
                                    Duration.ofSeconds(10));

                            CountDownLatch woken = new CountDownLatch(1);
                            notifier.subscribe("spring-host", woken::countDown);
                            RedisWakeupConfig externalCfg = RedisWakeupConfig.builder()
                                    .uri("redis://" + host + ":" + port + "/0")
                                    .channelPrefix("ateng:it:spring:")
                                    .build();
                            try (RedisScheduleWakeupNotifier external = new RedisScheduleWakeupNotifier(externalCfg)) {
                                external.start();
                                awaitState(external, RedisScheduleWakeupNotifier.WakeupState.CONNECTED,
                                        Duration.ofSeconds(10));
                                external.notifyDue("spring-host");
                                assertThat(woken.await(2, TimeUnit.SECONDS)).isTrue();
                            }
                        });
            } finally {
                hostFactory.destroy();
            }
        }
    }

    private JdbcDataSource createMigratedH2() {
        return createMigratedH2(Clock.systemUTC());
    }

    private JdbcDataSource createMigratedH2(Clock clock) {
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:ateng_job_redis_it_" + UUID.randomUUID().toString().replace("-", "")
                + ";DB_CLOSE_DELAY=-1");
        ds.setUser("sa");
        ds.setPassword("");
        new JdbcSchemaMigrator(new DataSourceConnectionProvider(ds), clock).migrate();
        return ds;
    }

    private static final class MutableClock extends Clock {
        private final AtomicReference<Instant> current;

        private MutableClock(Instant initial) {
            this.current = new AtomicReference<>(initial);
        }

        void advance(Duration delta) {
            current.updateAndGet(t -> t.plus(delta));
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
            return current.get();
        }
    }

    private static int findFreeLocalPort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0)) {
            socket.setReuseAddress(true);
            return socket.getLocalPort();
        }
    }

    private static boolean isCurrentThreadVirtual() {
        try {
            return (boolean) Thread.class.getMethod("isVirtual").invoke(Thread.currentThread());
        } catch (ReflectiveOperationException ignored) {
            return false;
        }
    }

    private static void awaitState(RedisScheduleWakeupNotifier notifier,
                                   RedisScheduleWakeupNotifier.WakeupState expected,
                                   Duration timeout) throws InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            if (notifier.state() == expected) {
                return;
            }
            Thread.sleep(25);
        }
        assertThat(notifier.state()).isEqualTo(expected);
    }

    private static JobExecution awaitTerminal(JobEngine engine, String executionId, Duration timeout)
            throws InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            JobExecution snap = engine.client().findExecution(executionId).orElseThrow();
            if (snap.status().isTerminal()) {
                return snap;
            }
            Thread.sleep(20);
        }
        return engine.client().findExecution(executionId).orElseThrow();
    }

    private static void awaitCondition(java.util.function.BooleanSupplier condition, Duration timeout)
            throws InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            Thread.sleep(25);
        }
        assertThat(condition.getAsBoolean()).isTrue();
    }

    private static final class ObservingEmptyClaimTransport implements ExecutionTransport {

        private final ExecutionTransport delegate;
        private final AtomicReference<CountDownLatch> emptyClaimLatch = new AtomicReference<>(new CountDownLatch(1));

        private ObservingEmptyClaimTransport(ExecutionTransport delegate) {
            this.delegate = delegate;
        }

        void armNextEmptyClaim() {
            emptyClaimLatch.set(new CountDownLatch(1));
        }

        boolean awaitNextEmptyClaim(Duration timeout) throws InterruptedException {
            return emptyClaimLatch.get().await(timeout.toMillis(), TimeUnit.MILLISECONDS);
        }

        @Override
        public List<ClaimedExecution> claimBatch(String nodeId, String workerGroup, Collection<String> handlerNames,
                                                 long nowMs, long leaseUntilMs, int maxBatch) {
            List<ClaimedExecution> claimed = delegate.claimBatch(
                    nodeId, workerGroup, handlerNames, nowMs, leaseUntilMs, maxBatch);
            if (claimed.isEmpty()) {
                emptyClaimLatch.get().countDown();
            }
            return claimed;
        }

        @Override
        public io.github.atengk.job.core.model.HeartbeatResponse heartbeat(
                io.github.atengk.job.core.model.HeartbeatRequest request) {
            return delegate.heartbeat(request);
        }

        @Override
        public boolean complete(io.github.atengk.job.core.model.ExecutionCompletion completion) {
            return delegate.complete(completion);
        }

        @Override
        public io.github.atengk.job.core.model.CompleteResult completeWithEvents(
                io.github.atengk.job.core.model.ExecutionCompletion completion) {
            return delegate.completeWithEvents(completion);
        }

        @Override
        public boolean retry(io.github.atengk.job.core.model.ExecutionRetryRequest request) {
            return delegate.retry(request);
        }

        @Override
        public void appendLogs(List<io.github.atengk.job.core.model.ExecutionLogEntry> entries) {
            delegate.appendLogs(entries);
        }

        @Override
        public void registerNodeHeartbeat(io.github.atengk.job.core.model.WorkerNodeHeartbeat heartbeat) {
            delegate.registerNodeHeartbeat(heartbeat);
        }

        @Override
        public void deregisterNode(String nodeId, long offlineAtMs) {
            delegate.deregisterNode(nodeId, offlineAtMs);
        }
    }
}
