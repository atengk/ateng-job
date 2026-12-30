package io.github.atengk.job.server.worker;

import io.github.atengk.job.core.client.JobClient;
import io.github.atengk.job.core.handler.JobContext;
import io.github.atengk.job.core.handler.ShardReduceContext;
import io.github.atengk.job.core.handler.ShardTaskContext;
import io.github.atengk.job.core.handler.ShardingJobHandler;
import io.github.atengk.job.core.handler.SimpleShardingJobHandler;
import io.github.atengk.job.core.model.ExecutionKind;
import io.github.atengk.job.core.model.ExecutionMode;
import io.github.atengk.job.core.model.JobDefinition;
import io.github.atengk.job.core.model.JobExecution;
import io.github.atengk.job.core.model.JobExecutionStatus;
import io.github.atengk.job.core.model.JobResult;
import io.github.atengk.job.core.model.ResumeShardingRequest;
import io.github.atengk.job.core.model.ShardExecutionPage;
import io.github.atengk.job.core.model.ShardExecutionQuery;
import io.github.atengk.job.core.model.ShardResultItem;
import io.github.atengk.job.core.model.TenantScope;
import io.github.atengk.job.core.model.TriggerJobRequest;
import io.github.atengk.job.core.store.JobDefinitionStore;
import io.github.atengk.job.engine.JobEngine;
import io.github.atengk.job.server.AtengJobServerApplication;
import io.github.atengk.job.transport.http.HttpJobClient;
import io.github.atengk.job.transport.http.HttpPullTransportConfig;
import io.github.atengk.job.transport.http.HttpTransportException;
import io.github.atengk.job.transport.http.WorkerAuthConfig;
import io.github.atengk.job.worker.spring.autoconfigure.AtengJobWorkerAutoConfiguration;
import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.autoconfigure.jackson.JacksonAutoConfiguration;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;

import javax.sql.DataSource;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 接缝 2 跨库分布式远程 {@code DynamicSharding} 端到端集成测试：
 * 真实 {@link AtengJobServerApplication}（零业务 Handler 代码）+ 多个零 {@link DataSource} 远程
 * {@code ateng-job-worker-spring-boot-starter} 微服务进程。
 *
 * <p>完整验收工单 #121 验收标准：</p>
 * <ol>
 *   <li>1,050 分片大规模动态切片（跨越 3 个 {@code dispatchShards} gzip 批次与 6 页游标分页流式 Reduce）；</li>
 *   <li>运行中强制击杀 1 个在跑分片的远程 Worker 节点（触发租约过期 Failover），由存活 Worker 自动接管全部剩余及失权分片收敛 {@code SUCCEEDED}；</li>
 *   <li>跨库远程 {@link HttpJobClient} 验证 {@code findShardExecutions} 分页筛选统计、{@code resumeShardingExecution}
 *       不可变「续跑失败分片」（已成功分片零重算、失败片补跑后自动 Reduce、原父实例不可变）以及跨工作组 HMAC 403 越权拦截。</li>
 * </ol>
 *
 * @author Ateng
 * @since 2026-12-30
 */
class WorkerShardingEndToEndIntegrationTest {

    record BatchParams(int shardCount) {
    }

    record ShardSlice(int index, int weight) {
    }

    @Configuration
    @ImportAutoConfiguration({
            JacksonAutoConfiguration.class,
            AtengJobWorkerAutoConfiguration.class
    })
    static class RemoteShardingMicroserviceConfig {

        static final AtomicBoolean KILL_VICTIM_HOLD = new AtomicBoolean(false);
        static volatile String VICTIM_NODE_ID = "";
        static volatile CountDownLatch VICTIM_HOLDING_SHARD = new CountDownLatch(1);
        static final AtomicBoolean FAIL_RESUME_TARGET = new AtomicBoolean(false);
        static final AtomicInteger RESUME_MAP_CALLS = new AtomicInteger(0);
        static final ConcurrentHashMap<Integer, AtomicInteger> RESUME_SHARD_EXEC_COUNTS = new ConcurrentHashMap<>();
        static final Set<String> LARGE_JOB_WORKERS_SEEN = ConcurrentHashMap.newKeySet();
        static final AtomicInteger LARGE_REDUCE_PAGES = new AtomicInteger(0);

        @Bean
        ShardingJobHandler<BatchParams, ShardSlice> largeScaleShardingHandler(Environment env) {
            String nodeId = env.getRequiredProperty("ateng.job.node-id");
            return new ShardingJobHandler<>() {
                @Override
                public String name() {
                    return "remote-large-sharding";
                }

                @Override
                public String workerGroup() {
                    return "etl";
                }

                @Override
                public Class<BatchParams> parameterType() {
                    return BatchParams.class;
                }

                @Override
                public Class<ShardSlice> shardType() {
                    return ShardSlice.class;
                }

                @Override
                public int failoverMaxRetries() {
                    return 3;
                }

                @Override
                public boolean reduceEnabled() {
                    return true;
                }

                @Override
                public List<ShardSlice> map(JobContext context, BatchParams params) {
                    int count = params != null ? params.shardCount() : 1050;
                    List<ShardSlice> slices = new ArrayList<>(count);
                    for (int i = 0; i < count; i++) {
                        slices.add(new ShardSlice(i, i + 1));
                    }
                    return slices;
                }

                @Override
                public JobResult process(ShardTaskContext<ShardSlice> context) throws Exception {
                    LARGE_JOB_WORKERS_SEEN.add(nodeId);
                    // 模拟 1 号节点持有某个分片时发生进程假死/崩溃，触发超时停机释放租约由存活节点 Failover 接管
                    if (KILL_VICTIM_HOLD.get()
                            && VICTIM_NODE_ID.equals(nodeId)
                            && VICTIM_HOLDING_SHARD.getCount() > 0) {
                        VICTIM_HOLDING_SHARD.countDown();
                        try {
                            Thread.sleep(60_000L);
                        } catch (InterruptedException ex) {
                            Thread.currentThread().interrupt();
                            throw ex;
                        }
                    }
                    ShardSlice slice = context.shard();
                    return JobResult.ok("s=" + slice.index(), "{\"w\":" + slice.weight() + "}");
                }

                @Override
                public JobResult reduce(ShardReduceContext context) {
                    long[] sumHolder = new long[]{0L};
                    int[] countHolder = new int[]{0};
                    int[] pageHolder = new int[]{0};
                    context.forEachPage(items -> {
                        pageHolder[0]++;
                        for (ShardResultItem item : items) {
                            Map<?, ?> map = context.parseOutput(item, Map.class);
                            sumHolder[0] += ((Number) map.get("w")).longValue();
                            countHolder[0]++;
                        }
                    });
                    LARGE_REDUCE_PAGES.set(pageHolder[0]);
                    return JobResult.ok(
                            "sum=" + sumHolder[0] + ",count=" + countHolder[0],
                            "{\"grandSum\":" + sumHolder[0] + ",\"shardCount\":" + countHolder[0]
                                    + ",\"pages\":" + pageHolder[0] + "}"
                    );
                }
            };
        }

        @Bean
        SimpleShardingJobHandler<Integer> remoteResumableShardingHandler() {
            return new SimpleShardingJobHandler<>() {
                @Override
                public String name() {
                    return "remote-resumable-sharding";
                }

                @Override
                public String workerGroup() {
                    return "etl";
                }

                @Override
                public Class<Integer> shardType() {
                    return Integer.class;
                }

                @Override
                public boolean reduceEnabled() {
                    return true;
                }

                @Override
                public List<Integer> map(JobContext context) {
                    RESUME_MAP_CALLS.incrementAndGet();
                    return List.of(10, 20, 30, 40, 50);
                }

                @Override
                public JobResult process(ShardTaskContext<Integer> context) {
                    RESUME_SHARD_EXEC_COUNTS
                            .computeIfAbsent(context.shardIndex(), ignored -> new AtomicInteger())
                            .incrementAndGet();
                    if (FAIL_RESUME_TARGET.get() && (context.shardIndex() == 1 || context.shardIndex() == 3)) {
                        return JobResult.failed("REMOTE_SHARD_ERR", "远程分片模拟故障 idx=" + context.shardIndex());
                    }
                    return JobResult.ok("v=" + context.shard(), "{\"v\":" + context.shard() + "}");
                }

                @Override
                public JobResult reduce(ShardReduceContext context) {
                    int total = 0;
                    for (ShardResultItem item : context.collectAll()) {
                        total += ((Number) context.parseOutput(item, Map.class).get("v")).intValue();
                    }
                    return JobResult.ok("total=" + total, "{\"total\":" + total + "}");
                }
            };
        }
    }

    @Test
    void runs1050ShardsOverRemoteZeroDbWorkersWithMidRunWorkerKillFailoverAndRemoteResume() throws Exception {
        String dbUrl = "jdbc:h2:mem:remote_sharding_e2e_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1";
        String etlSecret = "YOUR_REMOTE_ETL_HMAC_SECRET_123456";
        String billingSecret = "YOUR_REMOTE_BILLING_SECRET_654321";

        RemoteShardingMicroserviceConfig.KILL_VICTIM_HOLD.set(true);
        RemoteShardingMicroserviceConfig.VICTIM_NODE_ID = "etl-worker-victim";
        RemoteShardingMicroserviceConfig.VICTIM_HOLDING_SHARD = new CountDownLatch(1);
        RemoteShardingMicroserviceConfig.FAIL_RESUME_TARGET.set(true);
        RemoteShardingMicroserviceConfig.RESUME_MAP_CALLS.set(0);
        RemoteShardingMicroserviceConfig.RESUME_SHARD_EXEC_COUNTS.clear();
        RemoteShardingMicroserviceConfig.LARGE_JOB_WORKERS_SEEN.clear();
        RemoteShardingMicroserviceConfig.LARGE_REDUCE_PAGES.set(0);

        try (ConfigurableApplicationContext serverCtx = new SpringApplication(AtengJobServerApplication.class).run(
                "--server.port=0",
                "--spring.datasource.url=" + dbUrl,
                "--ateng.job.scheduler.enabled=true",
                "--ateng.job.worker.enabled=false",
                "--ateng.job.retention.enabled=false",
                "--ateng.job.scheduler.scan-interval=100ms",
                "--ateng.job.scheduler.lease-sweep-interval=250ms",
                "--ateng.job.worker.lease-duration=1500ms",
                "--ateng.job.server.auth.mode=NONE",
                "--ateng.job.server.worker-transport.enabled=true",
                "--ateng.job.server.worker-transport.min-lease-duration=1s",
                "--ateng.job.server.worker-auth.mode=HMAC_SHA256",
                "--ateng.job.server.worker-auth.hmac.group-secrets.etl=" + etlSecret,
                "--ateng.job.server.worker-auth.hmac.group-secrets.billing=" + billingSecret
        )) {
            int port = localPort(serverCtx);
            String serverUrl = "http://127.0.0.1:" + port;
            JobDefinitionStore definitionStore = serverCtx.getBean(JobDefinitionStore.class);
            JobEngine serverEngine = serverCtx.getBean(JobEngine.class);
            // 验证 ateng-job-server 零业务 Handler 代码
            assertThat(serverEngine.handlerRegistry().find("remote-large-sharding")).isEmpty();

            SpringApplication workerApp = new SpringApplication(RemoteShardingMicroserviceConfig.class);
            workerApp.setWebApplicationType(WebApplicationType.NONE);

            ConfigurableApplicationContext victimWorker = startRemoteWorker(
                    workerApp, "etl-worker-victim", serverUrl, etlSecret, 16, "200ms");
            ConfigurableApplicationContext survivorWorker = startRemoteWorker(
                    workerApp, "etl-worker-survivor", serverUrl, etlSecret, 32, "5s");
            try {
                assertThat(victimWorker.getBeansOfType(DataSource.class)).isEmpty();
                assertThat(survivorWorker.getBeansOfType(DataSource.class)).isEmpty();
                JobClient remoteClient = survivorWorker.getBean(JobClient.class);
                assertThat(remoteClient).isInstanceOf(HttpJobClient.class);

                JobDefinition largeDef = definitionStore.findByKey(TenantScope.DEFAULT_ID, "remote-large-sharding")
                        .orElseThrow();
                assertThat(largeDef.executionMode()).isEqualTo(ExecutionMode.SHARDING);

                // ===== 场景一：1,050 分片跨库动态切片 + 运行中强杀 victim Worker 触发租约 Failover + 游标流式 Reduce =====
                int totalShards = 1_050;
                JobExecution largeParent = remoteClient.triggerDefinition(
                        TriggerJobRequest.builder("remote-large-sharding")
                                .params(new BatchParams(totalShards))
                                .build());
                assertThat(largeParent.executionKind()).isEqualTo(ExecutionKind.SHARD_PARENT);

                // 等 victim Worker 认领并卡在分片处理中，随后立刻关闭 victim（shutdown-timeout=200ms 强制驱逐、停续租）
                assertThat(RemoteShardingMicroserviceConfig.VICTIM_HOLDING_SHARD.await(15, TimeUnit.SECONDS)).isTrue();
                RemoteShardingMicroserviceConfig.KILL_VICTIM_HOLD.set(false);
                victimWorker.close();
                victimWorker = null;

                // 等待租约超时自愈回拨后由 survivorWorker 全部跑完并自动完成游标流式 Reduce
                assertEventually(() -> remoteClient.findExecution(largeParent.id())
                        .map(e -> e.status() == JobExecutionStatus.SUCCEEDED && !remoteClient.isExecutionActive(largeParent.id()))
                        .orElse(false), 45_000L);

                JobExecution settledLarge = remoteClient.findExecution(largeParent.id()).orElseThrow();
                long expectedSum = (long) totalShards * (totalShards + 1) / 2L; // 551,775
                assertThat(settledLarge.shardTotal()).isEqualTo(totalShards);
                assertThat(settledLarge.outputJson()).contains("\"grandSum\":" + expectedSum);
                assertThat(settledLarge.outputJson()).contains("\"shardCount\":" + totalShards);
                // 1050 / 200 = 6 页（默认 200 条/页）
                assertThat(RemoteShardingMicroserviceConfig.LARGE_REDUCE_PAGES.get()).isEqualTo(6);
                assertThat(RemoteShardingMicroserviceConfig.LARGE_JOB_WORKERS_SEEN)
                        .contains("etl-worker-victim", "etl-worker-survivor");

                ShardExecutionPage largePage = remoteClient.findShardExecutions(largeParent.id(), 1, 20);
                assertThat(largePage.summary().total()).isEqualTo(totalShards);
                assertThat(largePage.summary().succeeded()).isEqualTo(totalShards);
                assertThat(largePage.summary().failed()).isZero();
                assertThat(largePage.progressPercent()).isEqualTo(100.0);
                assertThat(largePage.items()).hasSize(20);
                assertThat(largePage.items().get(0).shardIndex()).isEqualTo(0);
                assertThat(largePage.items().get(19).shardIndex()).isEqualTo(19);

                // ===== 场景二：跨库远程 HttpJobClient 不可变「续跑失败分片」与跨组 HMAC 403 隔离 =====
                JobExecution resumableParent1 = remoteClient.triggerDefinition("remote-resumable-sharding");
                assertEventually(() -> remoteClient.findExecution(resumableParent1.id())
                        .map(e -> e.status() == JobExecutionStatus.FAILED && !remoteClient.isExecutionActive(resumableParent1.id()))
                        .orElse(false), 15_000L);

                ShardExecutionPage failedShards = remoteClient.findShardExecutions(
                        ShardExecutionQuery.of(resumableParent1.id(), JobExecutionStatus.FAILED, 1, 10));
                assertThat(failedShards.summary().total()).isEqualTo(5);
                assertThat(failedShards.summary().succeeded()).isEqualTo(3);
                assertThat(failedShards.summary().failed()).isEqualTo(2);
                assertThat(failedShards.total()).isEqualTo(2L);
                assertThat(failedShards.items()).extracting(JobExecution::shardIndex).containsExactly(1, 3);

                // 跨工作组越权校验：billing 密钥不得查询或续跑 etl 组分片作业
                HttpJobClient billingClient = new HttpJobClient(HttpPullTransportConfig.builder(serverUrl)
                        .defaultWorkerGroup("billing")
                        .authConfig(WorkerAuthConfig.hmacSha256ForGroup("billing", billingSecret))
                        .build());
                assertThatThrownBy(() -> billingClient.findShardExecutions(resumableParent1.id(), 1, 10))
                        .isInstanceOf(HttpTransportException.class)
                        .satisfies(ex -> assertThat(((HttpTransportException) ex).httpStatus()).isEqualTo(403));
                assertThatThrownBy(() -> billingClient.resumeShardingExecution(resumableParent1.id()))
                        .isInstanceOf(HttpTransportException.class)
                        .satisfies(ex -> assertThat(((HttpTransportException) ex).httpStatus()).isEqualTo(403));

                // 修复后通过远程 HttpJobClient 续跑失败分片
                RemoteShardingMicroserviceConfig.FAIL_RESUME_TARGET.set(false);
                JobExecution resumedParent = remoteClient.resumeShardingExecution(
                        ResumeShardingRequest.builder(resumableParent1.id()).triggeredBy("remote-ops").build());
                assertThat(resumedParent.id()).isNotEqualTo(resumableParent1.id());
                assertThat(resumedParent.resumedFromExecutionId()).isEqualTo(resumableParent1.id());

                assertEventually(() -> remoteClient.findExecution(resumedParent.id())
                        .map(e -> e.status() == JobExecutionStatus.SUCCEEDED && !remoteClient.isExecutionActive(resumedParent.id()))
                        .orElse(false), 15_000L);

                JobExecution settledResumed = remoteClient.findExecution(resumedParent.id()).orElseThrow();
                assertThat(settledResumed.outputJson()).isEqualTo("{\"total\":150}");
                assertThat(RemoteShardingMicroserviceConfig.RESUME_MAP_CALLS.get()).isEqualTo(1);
                assertThat(RemoteShardingMicroserviceConfig.RESUME_SHARD_EXEC_COUNTS.get(0).get()).isEqualTo(1);
                assertThat(RemoteShardingMicroserviceConfig.RESUME_SHARD_EXEC_COUNTS.get(2).get()).isEqualTo(1);
                assertThat(RemoteShardingMicroserviceConfig.RESUME_SHARD_EXEC_COUNTS.get(4).get()).isEqualTo(1);
                assertThat(RemoteShardingMicroserviceConfig.RESUME_SHARD_EXEC_COUNTS.get(1).get()).isEqualTo(2);
                assertThat(RemoteShardingMicroserviceConfig.RESUME_SHARD_EXEC_COUNTS.get(3).get()).isEqualTo(2);

                // 原父实例终态保持 FAILED 不可变
                assertThat(remoteClient.findExecution(resumableParent1.id()).orElseThrow().status())
                        .isEqualTo(JobExecutionStatus.FAILED);
            } finally {
                if (victimWorker != null) {
                    victimWorker.close();
                }
                survivorWorker.close();
            }
        }
    }

    private static ConfigurableApplicationContext startRemoteWorker(SpringApplication workerApp,
                                                                    String nodeId,
                                                                    String serverUrl,
                                                                    String secret,
                                                                    int maxConcurrency,
                                                                    String shutdownTimeout) {
        return workerApp.run(
                "--spring.config.name=worker-sharding-e2e-isolated",
                "--ateng.job.node-id=" + nodeId,
                "--ateng.job.worker-group=etl",
                "--ateng.job.remote.server-urls=" + serverUrl,
                "--ateng.job.remote.long-poll-wait=2s",
                "--ateng.job.remote.auth.mode=HMAC_SHA256",
                "--ateng.job.remote.auth.hmac.secret=" + secret,
                "--ateng.job.remote.auth.hmac.fixed-worker-group=etl",
                "--ateng.job.worker.max-concurrency=" + maxConcurrency,
                "--ateng.job.worker.lease-duration=1500ms",
                "--ateng.job.worker.heartbeat-interval=400ms",
                "--ateng.job.worker.poll-min-backoff=20ms",
                "--ateng.job.worker.poll-max-backoff=80ms",
                "--ateng.job.worker.shutdown-timeout=" + shutdownTimeout,
                "--ateng.job.sharding.dispatch-batch-size=400",
                "--ateng.job.sharding.reduce-page-size=200"
        );
    }

    private static int localPort(ConfigurableApplicationContext ctx) {
        return Integer.parseInt(ctx.getEnvironment().getRequiredProperty("local.server.port"));
    }

    private static void assertEventually(BooleanSupplier condition, long timeoutMs) throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            Thread.sleep(40);
        }
        assertThat(condition.getAsBoolean()).isTrue();
    }
}
