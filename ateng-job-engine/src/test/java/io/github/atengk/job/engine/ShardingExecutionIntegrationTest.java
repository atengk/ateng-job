package io.github.atengk.job.engine;

import io.github.atengk.job.core.exception.ExecutionAlreadyRunningException;
import io.github.atengk.job.core.exception.JobConflictException;
import io.github.atengk.job.core.exception.JobValidationException;
import io.github.atengk.job.core.handler.JobContext;
import io.github.atengk.job.core.handler.ShardReduceContext;
import io.github.atengk.job.core.handler.ShardTaskContext;
import io.github.atengk.job.core.handler.ShardingJobHandler;
import io.github.atengk.job.core.handler.SimpleJobHandler;
import io.github.atengk.job.core.handler.SimpleShardingJobHandler;
import io.github.atengk.job.core.model.BizKeyConflictPolicy;
import io.github.atengk.job.core.model.CancelResult;
import io.github.atengk.job.core.model.ClaimedExecution;
import io.github.atengk.job.core.model.CompleteResult;
import io.github.atengk.job.core.model.CreateJobDefinitionRequest;
import io.github.atengk.job.core.model.EnqueueRequest;
import io.github.atengk.job.core.model.ExecutionCompletion;
import io.github.atengk.job.core.model.ExecutionEvent;
import io.github.atengk.job.core.model.ExecutionEventType;
import io.github.atengk.job.core.model.ExecutionKind;
import io.github.atengk.job.core.model.ExecutionLogEntry;
import io.github.atengk.job.core.model.ExecutionMode;
import io.github.atengk.job.core.model.ExecutionRetryRequest;
import io.github.atengk.job.core.model.HeartbeatRequest;
import io.github.atengk.job.core.model.HeartbeatResponse;
import io.github.atengk.job.core.model.JobDefinition;
import io.github.atengk.job.core.model.JobExecution;
import io.github.atengk.job.core.model.JobExecutionStatus;
import io.github.atengk.job.core.model.JobResult;
import io.github.atengk.job.core.model.OverlappingPolicy;
import io.github.atengk.job.core.model.RerunJobRequest;
import io.github.atengk.job.core.model.ResumeShardingRequest;
import io.github.atengk.job.core.model.ShardDispatchItem;
import io.github.atengk.job.core.model.ShardDispatchRequest;
import io.github.atengk.job.core.model.ShardDispatchResult;
import io.github.atengk.job.core.model.ShardExecutionPage;
import io.github.atengk.job.core.model.ShardExecutionQuery;
import io.github.atengk.job.core.model.ShardResultItem;
import io.github.atengk.job.core.model.ShardResultPage;
import io.github.atengk.job.core.model.ShardSummaryStats;
import io.github.atengk.job.core.model.ShardingDefaults;
import io.github.atengk.job.core.model.TriggerJobRequest;
import io.github.atengk.job.core.model.WorkerNodeHeartbeat;
import io.github.atengk.job.core.spi.DefaultJobJsonCodec;
import io.github.atengk.job.core.spi.ExecutionTransport;
import io.github.atengk.job.core.spi.InMemoryScheduleWakeupNotifier;
import io.github.atengk.job.core.spi.JobJsonCodec;
import io.github.atengk.job.core.spi.ThreadBoundConnectionProvider;
import io.github.atengk.job.storage.jdbc.dialect.H2Dialect;
import io.github.atengk.job.storage.jdbc.dialect.SqlDialect;
import io.github.atengk.job.storage.jdbc.migration.JdbcSchemaMigrator;
import io.github.atengk.job.storage.jdbc.migration.SchemaMigrationConfig;
import io.github.atengk.job.storage.jdbc.repository.JdbcJobDefinitionStore;
import io.github.atengk.job.storage.jdbc.repository.JdbcJobExecutionStore;
import io.github.atengk.job.storage.jdbc.repository.JdbcJobLogStore;
import io.github.atengk.job.storage.jdbc.repository.JdbcRetentionStore;
import io.github.atengk.job.storage.jdbc.repository.JdbcWorkerNodeStore;
import io.github.atengk.job.storage.jdbc.transport.DirectJdbcTransport;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@code DynamicSharding} 三阶段两级父子 Pull 引擎集成测试。
 *
 * <p>覆盖：多节点 {@code SHARD_MAP → N × SHARD_TASK → 流式 SHARD_REDUCE} 完整闭环、0 分片合法空作业、
 * 最大分片数与单分片字节上限前置护栏（0 半成品落库与不可重试）、{@code SHARD_MAP} 中途失败重试幂等去重、
 * {@code shardMaxConcurrency} 跨节点硬配额与同工作组 {@code CLUSTER} 任务零饥饿、
 * 默认容忍 / {@code shardFailFast} / {@code shardReduceOnPartialFailure} 失败策略、
 * 三阶段跨阶段级联取消以及重叠策略 / {@code FIXED_DELAY} / {@code bizKey} / 非分片处理器防呆校验。</p>
 *
 * @author Ateng
 * @since 2026-12-30
 */
class ShardingExecutionIntegrationTest {

    record RangeBatchParams(int shardCount, int multiplier) {
    }

    record RangeShard(int start, int end, int multiplier) {
    }

    record ShardPartialSum(int shardIndex, long partialSum, String workerNode) {
    }

    record ReducedGrandTotal(long grandTotal, int pageCount, int processedShards, List<Integer> failedIndices) {
    }

    @Test
    void fullThreePhasePipelineAcrossMultipleWorkersWithStreamingReduceAndZeroLeak() throws Exception {
        TestCluster cluster = TestCluster.create();
        Set<String> workerNodesSeen = ConcurrentHashMap.newKeySet();
        AtomicInteger reducePagesSeen = new AtomicInteger();
        CountDownLatch firstTaskStarted = new CountDownLatch(1);
        CountDownLatch releaseTasks = new CountDownLatch(1);

        JobJsonCodec codec = cluster.jsonCodec;
        java.util.function.Function<String, ShardingJobHandler<RangeBatchParams, RangeShard>> handlerFactory =
                nodeId -> new ShardingJobHandler<>() {
                    @Override
                    public String name() {
                        return "etl-sharding";
                    }

                    @Override
                    public String workerGroup() {
                        return "etl";
                    }

                    @Override
                    public Class<RangeBatchParams> parameterType() {
                        return RangeBatchParams.class;
                    }

                    @Override
                    public Class<RangeShard> shardType() {
                        return RangeShard.class;
                    }

                    @Override
                    public boolean reduceEnabled() {
                        return true;
                    }

                    @Override
                    public List<RangeShard> map(JobContext context, RangeBatchParams params) {
                        List<RangeShard> shards = new ArrayList<>(params.shardCount());
                        for (int i = 0; i < params.shardCount(); i++) {
                            shards.add(new RangeShard(i * 10 + 1, (i + 1) * 10, params.multiplier()));
                        }
                        return shards;
                    }

                    @Override
                    public JobResult process(ShardTaskContext<RangeShard> context) throws Exception {
                        workerNodesSeen.add(nodeId);
                        if (context.shardIndex() == 0) {
                            firstTaskStarted.countDown();
                            releaseTasks.await(5, TimeUnit.SECONDS);
                        }
                        RangeShard s = context.shard();
                        long sum = 0L;
                        for (int v = s.start(); v <= s.end(); v++) {
                            sum += (long) v * s.multiplier();
                        }
                        return JobResult.ok(
                                "shard-" + context.shardIndex(),
                                codec.toJson(new ShardPartialSum(context.shardIndex(), sum, nodeId))
                        );
                    }

                    @Override
                    public JobResult reduce(ShardReduceContext context) {
                        assertThat(context.summary().total()).isEqualTo(17);
                        assertThat(context.summary().succeeded()).isEqualTo(17);
                        assertThat(context.summary().failed()).isZero();
                        assertThat(context.summary().cancelled()).isZero();

                        // 验证 collectAll 有界护栏拦截超限，并正常支持小作业全量收集
                        assertThatThrownBy(() -> context.collectAll(5))
                                .isInstanceOf(IllegalStateException.class)
                                .hasMessageContaining("forEachPage");
                        assertThat(context.collectAll()).hasSize(17);

                        // 验证游标分页按 shardIndex ASC 严格有序且每页 <= 4（17 片共 5 页）
                        long total = 0L;
                        int lastIndex = -1;
                        int pages = 0;
                        int count = 0;
                        int[] holder = new int[]{0, -1, 0};
                        long[] sumHolder = new long[]{0L};
                        context.forEachPage(items -> {
                            assertThat(items).hasSizeLessThanOrEqualTo(4);
                            holder[0]++;
                            for (ShardResultItem item : items) {
                                assertThat(item.shardIndex()).isGreaterThan(holder[1]);
                                holder[1] = item.shardIndex();
                                ShardPartialSum parsed = context.parseOutput(item, ShardPartialSum.class);
                                sumHolder[0] += parsed.partialSum();
                                holder[2]++;
                            }
                        });
                        pages = holder[0];
                        lastIndex = holder[1];
                        count = holder[2];
                        total = sumHolder[0];
                        reducePagesSeen.set(pages);
                        assertThat(lastIndex).isEqualTo(16);
                        assertThat(count).isEqualTo(17);

                        return JobResult.ok(
                                "grandTotal=" + total,
                                codec.toJson(new ReducedGrandTotal(total, pages, count, List.of()))
                        );
                    }
                };

        // 17 片按 5 片/批共 4 批幂等落盘，Reduce 按 4 条/页共 5 页游标流式消费
        JobEngine node1 = cluster.createWorkerEngine("node-1", "etl", 4, 500, 16_384, 5, 4,
                List.of(handlerFactory.apply("node-1")));
        JobEngine node2 = cluster.createWorkerEngine("node-2", "etl", 4, 500, 16_384, 5, 4,
                List.of(handlerFactory.apply("node-2")));
        JobEngine node3 = cluster.createWorkerEngine("node-3", "etl", 4, 500, 16_384, 5, 4,
                List.of(handlerFactory.apply("node-3")));
        try {
            node1.start();
            node2.start();
            node3.start();

            JobDefinition def = cluster.definitionStore.findByKey("default", "etl-sharding").orElseThrow();
            assertThat(def.executionMode()).isEqualTo(ExecutionMode.SHARDING);

            JobExecution parent = node1.client().triggerDefinition(
                    TriggerJobRequest.builder("etl-sharding")
                            .params(new RangeBatchParams(17, 2))
                            .build()
            );
            assertThat(parent.executionKind()).isEqualTo(ExecutionKind.SHARD_PARENT);
            assertThat(parent.status()).isEqualTo(JobExecutionStatus.RUNNING);
            assertThat(parent.leaseOwner()).isNull();

            assertThat(firstTaskStarted.await(5, TimeUnit.SECONDS)).isTrue();
            // 活跃期仅父汇总占 1 槽位，自愈校准零漂移，且活跃期禁止删除定义
            JobDefinition activeDef = cluster.definitionStore.findByKey("default", "etl-sharding").orElseThrow();
            assertThat(activeDef.runningCount()).isEqualTo(1);
            assertThat(cluster.definitionStore.reconcileRunningCounts()).isZero();
            assertThatThrownBy(() -> node1.client().deleteDefinition("etl-sharding"))
                    .isInstanceOf(JobConflictException.class)
                    .extracting(ex -> ((JobConflictException) ex).errorCode())
                    .isEqualTo(JobConflictException.CODE_ACTIVE_EXECUTIONS_EXIST);

            releaseTasks.countDown();
            awaitCondition(() -> !node1.client().isExecutionActive(parent.id()), 8_000L);

            JobExecution settled = node1.client().findExecution(parent.id()).orElseThrow();
            assertThat(settled.status()).isEqualTo(JobExecutionStatus.SUCCEEDED);
            assertThat(settled.shardTotal()).isEqualTo(17);
            assertThat(settled.resultSummary()).contains("total=17", "succeeded=17", "failed=0", "reduce: grandTotal=");
            assertThat(reducePagesSeen.get()).isEqualTo(5);

            // 1..170 等差数列和 = 170 * 171 / 2 = 14535，乘 2 = 29070
            ReducedGrandTotal reduced = codec.fromJson(settled.outputJson(), ReducedGrandTotal.class);
            assertThat(reduced.grandTotal()).isEqualTo(29_070L);
            assertThat(reduced.pageCount()).isEqualTo(5);
            assertThat(reduced.processedShards()).isEqualTo(17);

            // 子执行总数 = 1 SHARD_MAP + 17 SHARD_TASK + 1 SHARD_REDUCE = 19，全部终态离热表且无槽位泄漏
            List<JobExecution> children = node1.client().findChildExecutions(parent.id());
            assertThat(children).hasSize(19);
            assertThat(children.stream().filter(c -> c.executionKind() == ExecutionKind.SHARD_MAP).count()).isEqualTo(1);
            assertThat(children.stream().filter(c -> c.executionKind() == ExecutionKind.SHARD_TASK).count()).isEqualTo(17);
            assertThat(children.stream().filter(c -> c.executionKind() == ExecutionKind.SHARD_REDUCE).count()).isEqualTo(1);
            assertThat(children).allSatisfy(c -> {
                assertThat(c.status()).isEqualTo(JobExecutionStatus.SUCCEEDED);
                assertThat(node1.client().isExecutionActive(c.id())).isFalse();
                assertThat(c.parentExecutionId()).isEqualTo(parent.id());
                assertThat(c.rootExecutionId()).isEqualTo(parent.id());
            });
            assertThat(cluster.definitionStore.findByKey("default", "etl-sharding").orElseThrow().runningCount()).isZero();
            assertThat(cluster.definitionStore.reconcileRunningCounts()).isZero();
            assertThat(workerNodesSeen).isNotEmpty();

            node1.client().deleteDefinition("etl-sharding");
            assertThat(node1.client().findDefinition("etl-sharding")).isEmpty();
        } finally {
            releaseTasks.countDown();
            node1.close();
            node2.close();
            node3.close();
        }
    }

    @Test
    void resumeFailedShardsCreatesImmutableParentSkipsMapReusesSucceededOutputsAndAutoReduces() throws Exception {
        TestCluster cluster = TestCluster.create();
        JobJsonCodec codec = cluster.jsonCodec;
        AtomicInteger mapCalls = new AtomicInteger();
        AtomicInteger reduceCalls = new AtomicInteger();
        ConcurrentHashMap<Integer, AtomicInteger> shardExecCounts = new ConcurrentHashMap<>();
        java.util.concurrent.atomic.AtomicBoolean failOddShards = new java.util.concurrent.atomic.AtomicBoolean(true);

        SimpleShardingJobHandler<Integer> handler = new SimpleShardingJobHandler<>() {
            @Override
            public String name() {
                return "resumable-sharding-etl";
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
                mapCalls.incrementAndGet();
                return List.of(10, 20, 30, 40, 50, 60);
            }

            @Override
            public JobResult process(ShardTaskContext<Integer> context) {
                shardExecCounts.computeIfAbsent(context.shardIndex(), ignored -> new AtomicInteger()).incrementAndGet();
                if (failOddShards.get() && (context.shardIndex() == 1 || context.shardIndex() == 4)) {
                    return JobResult.failed("SHARD_BIZ_ERR", "模拟分片故障 idx=" + context.shardIndex());
                }
                return JobResult.ok(
                        "ok-" + context.shardIndex(),
                        codec.toJson(new ShardPartialSum(context.shardIndex(), context.shard(), "worker-1"))
                );
            }

            @Override
            public JobResult reduce(ShardReduceContext context) {
                reduceCalls.incrementAndGet();
                assertThat(context.summary().total()).isEqualTo(6);
                assertThat(context.summary().succeeded()).isEqualTo(6);
                assertThat(context.summary().failed()).isZero();
                long total = 0L;
                int count = 0;
                for (ShardResultItem item : context.collectAll()) {
                    ShardPartialSum parsed = context.parseOutput(item, ShardPartialSum.class);
                    total += parsed.partialSum();
                    count++;
                }
                return JobResult.ok("reduced=" + total, codec.toJson(new ReducedGrandTotal(total, 1, count, List.of())));
            }
        };

        JobEngine worker = cluster.createWorkerEngine("worker-1", "etl", 4, 100, 16_384, 3, 2, List.of(handler));
        try {
            worker.start();
            // 1. 首次触发：分片 1 与 4 失败，父作业以 FAILED 终态收口且未触发 Reduce
            JobExecution parent1 = worker.client().triggerDefinition("resumable-sharding-etl");
            awaitCondition(() -> !worker.client().isExecutionActive(parent1.id()), 8_000L);

            JobExecution failedParent = worker.client().findExecution(parent1.id()).orElseThrow();
            assertThat(failedParent.status()).isEqualTo(JobExecutionStatus.FAILED);
            assertThat(failedParent.errorCode()).isEqualTo(ShardingDefaults.ERROR_CODE_SHARD_TASK_FAILED);
            assertThat(mapCalls.get()).isEqualTo(1);
            assertThat(reduceCalls.get()).isZero();

            // 1a. 验证 findShardExecutions 分页、状态筛选与全量聚合统计
            ShardExecutionPage allPage = worker.client().findShardExecutions(parent1.id(), 1, 4);
            assertThat(allPage.summary().total()).isEqualTo(6);
            assertThat(allPage.summary().succeeded()).isEqualTo(4);
            assertThat(allPage.summary().failed()).isEqualTo(2);
            assertThat(allPage.progressPercent()).isEqualTo(100.0);
            assertThat(allPage.total()).isEqualTo(6);
            assertThat(allPage.items()).hasSize(4);

            ShardExecutionPage failedOnly = worker.client().findShardExecutions(
                    ShardExecutionQuery.of(parent1.id(), JobExecutionStatus.FAILED, 1, 10));
            assertThat(failedOnly.summary().total()).isEqualTo(6);
            assertThat(failedOnly.total()).isEqualTo(2);
            assertThat(failedOnly.items()).extracting(JobExecution::shardIndex).containsExactly(1, 4);

            // 2. 修复故障后执行不可变「续跑失败分片」
            failOddShards.set(false);
            JobExecution resumedParent = worker.client().resumeShardingExecution(
                    ResumeShardingRequest.builder(parent1.id()).triggeredBy("ops-resume").build());
            assertThat(resumedParent.id()).isNotEqualTo(parent1.id());
            assertThat(resumedParent.executionKind()).isEqualTo(ExecutionKind.SHARD_PARENT);
            assertThat(resumedParent.resumedFromExecutionId()).isEqualTo(parent1.id());
            assertThat(resumedParent.triggeredBy()).isEqualTo("ops-resume");

            awaitCondition(() -> !worker.client().isExecutionActive(resumedParent.id()), 8_000L);

            JobExecution settledResumed = worker.client().findExecution(resumedParent.id()).orElseThrow();
            assertThat(settledResumed.status()).isEqualTo(JobExecutionStatus.SUCCEEDED);
            assertThat(settledResumed.resumedFromExecutionId()).isEqualTo(parent1.id());
            ReducedGrandTotal reduced = codec.fromJson(settledResumed.outputJson(), ReducedGrandTotal.class);
            assertThat(reduced.grandTotal()).isEqualTo(210L); // 10+20+30+40+50+60
            assertThat(reduced.processedShards()).isEqualTo(6);

            // 3. 验证：SHARD_MAP 零重复调用、已成功分片（0,2,3,5）零重复执行、失败分片（1,4）各补跑 1 次、Reduce 执行 1 次
            assertThat(mapCalls.get()).isEqualTo(1);
            assertThat(reduceCalls.get()).isEqualTo(1);
            assertThat(shardExecCounts.get(0).get()).isEqualTo(1);
            assertThat(shardExecCounts.get(2).get()).isEqualTo(1);
            assertThat(shardExecCounts.get(3).get()).isEqualTo(1);
            assertThat(shardExecCounts.get(5).get()).isEqualTo(1);
            assertThat(shardExecCounts.get(1).get()).isEqualTo(2);
            assertThat(shardExecCounts.get(4).get()).isEqualTo(2);

            // 3a. 验证继承复用快照语义：复用分片 (0,2,3,5) reusedSnapshot=true & attempt=0；补跑分片 (1,4) reusedSnapshot=false & attempt=1
            ShardExecutionPage resumedShards = worker.client().findShardExecutions(resumedParent.id(), 1, 20);
            assertThat(resumedShards.items()).hasSize(6);
            for (JobExecution shard : resumedShards.items()) {
                boolean expectedReused = shard.shardIndex() != 1 && shard.shardIndex() != 4;
                assertThat(shard.isReusedSnapshot())
                        .as("分片 %s 复用快照标记应为 %s", shard.shardIndex(), expectedReused)
                        .isEqualTo(expectedReused);
                assertThat(shard.attempt()).isEqualTo(expectedReused ? 0 : 1);
            }

            // 3b. 验证 ExecutionQuery 支持 executionKind 与 topLevelOnly 精准过滤，避免子分片淹没主表
            var topLevelPage = worker.executionStore().query(new io.github.atengk.job.core.model.ExecutionQuery(
                    io.github.atengk.job.core.model.TenantScope.DEFAULT_ID, Set.of(), "resumable-sharding-etl", null,
                    null, null, null, null, null, null, 1, 50, null, true));
            assertThat(topLevelPage.items())
                    .extracting(JobExecution::id)
                    .containsExactlyInAnyOrder(parent1.id(), resumedParent.id());
            var onlyTasksPage = worker.executionStore().query(new io.github.atengk.job.core.model.ExecutionQuery(
                    io.github.atengk.job.core.model.TenantScope.DEFAULT_ID, Set.of(), "resumable-sharding-etl", null,
                    null, null, null, null, null, null, 1, 50, ExecutionKind.SHARD_TASK, false));
            assertThat(onlyTasksPage.total()).isEqualTo(12L);

            // 4. 验证原父实例与原失败分片 100% 不可变，且对已 SUCCEEDED 父实例调用续跑被 409 SHARDING_NOT_RESUMABLE 拦截
            JobExecution parent1After = worker.client().findExecution(parent1.id()).orElseThrow();
            assertThat(parent1After.status()).isEqualTo(JobExecutionStatus.FAILED);
            assertThat(parent1After.finishedAt()).isEqualTo(failedParent.finishedAt());
            assertThat(worker.client().findShardExecutions(
                    ShardExecutionQuery.of(parent1.id(), JobExecutionStatus.FAILED, 1, 10)).total()).isEqualTo(2);

            assertThatThrownBy(() -> worker.client().resumeShardingExecution(settledResumed.id()))
                    .isInstanceOf(JobConflictException.class)
                    .extracting(ex -> ((JobConflictException) ex).errorCode())
                    .isEqualTo(JobConflictException.CODE_SHARDING_NOT_RESUMABLE);
        } finally {
            worker.close();
        }
    }

    @Test
    void resumeShardingHandlesReduceOnlyFailureWithoutReexecutingAnyShard() throws Exception {
        TestCluster cluster = TestCluster.create();
        JobJsonCodec codec = cluster.jsonCodec;
        AtomicInteger mapCalls = new AtomicInteger();
        AtomicInteger shardProcessCalls = new AtomicInteger();
        AtomicInteger reduceCalls = new AtomicInteger();
        java.util.concurrent.atomic.AtomicBoolean failReduceOnce = new java.util.concurrent.atomic.AtomicBoolean(true);

        SimpleShardingJobHandler<Integer> handler = new SimpleShardingJobHandler<>() {
            @Override
            public String name() {
                return "reduce-only-resume-job";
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
                mapCalls.incrementAndGet();
                return List.of(5, 10, 15);
            }

            @Override
            public JobResult process(ShardTaskContext<Integer> context) {
                shardProcessCalls.incrementAndGet();
                return JobResult.ok("v=" + context.shard(), codec.toJson(new ShardPartialSum(context.shardIndex(), context.shard(), "w1")));
            }

            @Override
            public JobResult reduce(ShardReduceContext context) {
                reduceCalls.incrementAndGet();
                if (failReduceOnce.compareAndSet(true, false)) {
                    return JobResult.failed("REDUCE_TEMP_ERR", "首次汇总失败");
                }
                long sum = 0L;
                for (ShardResultItem item : context.collectAll()) {
                    sum += context.parseOutput(item, ShardPartialSum.class).partialSum();
                }
                return JobResult.ok("sum=" + sum, codec.toJson(new ReducedGrandTotal(sum, 1, 3, List.of())));
            }
        };

        JobEngine worker = cluster.createWorkerEngine("worker-1", "default", 4, 100, 16_384, 5, 5, List.of(handler));
        try {
            worker.start();
            JobExecution parent1 = worker.client().triggerDefinition("reduce-only-resume-job");
            awaitCondition(() -> !worker.client().isExecutionActive(parent1.id()), 8_000L);
            assertThat(worker.client().findExecution(parent1.id()).orElseThrow().status())
                    .isEqualTo(JobExecutionStatus.FAILED);
            assertThat(shardProcessCalls.get()).isEqualTo(3);

            // 续跑：全部分片已继承，零分片重算、直接补跑 SHARD_REDUCE 并收敛 SUCCEEDED
            JobExecution resumed = worker.client().resumeShardingExecution(parent1.id());
            awaitCondition(() -> !worker.client().isExecutionActive(resumed.id()), 8_000L);
            JobExecution settled = worker.client().findExecution(resumed.id()).orElseThrow();
            assertThat(settled.status()).isEqualTo(JobExecutionStatus.SUCCEEDED);
            assertThat(codec.fromJson(settled.outputJson(), ReducedGrandTotal.class).grandTotal()).isEqualTo(30L);
            assertThat(mapCalls.get()).isEqualTo(1);
            assertThat(shardProcessCalls.get()).isEqualTo(3);
            assertThat(reduceCalls.get()).isEqualTo(2);
        } finally {
            worker.close();
        }
    }

    @Test
    void zeroShardEmptyJobSupportsBothImmediateSuccessAndEmptyStreamReduce() throws Exception {
        TestCluster cluster = TestCluster.create();
        AtomicInteger reduceCalls = new AtomicInteger();

        SimpleShardingJobHandler<String> emptyNoReduce = new SimpleShardingJobHandler<>() {
            @Override
            public String name() {
                return "empty-no-reduce";
            }

            @Override
            public Class<String> shardType() {
                return String.class;
            }

            @Override
            public List<String> map(JobContext context) {
                return List.of();
            }

            @Override
            public JobResult process(ShardTaskContext<String> context) {
                throw new AssertionError("0 分片不应触发 process");
            }
        };

        SimpleShardingJobHandler<String> emptyWithReduce = new SimpleShardingJobHandler<>() {
            @Override
            public String name() {
                return "empty-with-reduce";
            }

            @Override
            public Class<String> shardType() {
                return String.class;
            }

            @Override
            public boolean reduceEnabled() {
                return true;
            }

            @Override
            public List<String> map(JobContext context) {
                return null;
            }

            @Override
            public JobResult process(ShardTaskContext<String> context) {
                throw new AssertionError("0 分片不应触发 process");
            }

            @Override
            public JobResult reduce(ShardReduceContext context) {
                reduceCalls.incrementAndGet();
                assertThat(context.summary().total()).isZero();
                assertThat(context.collectAll()).isEmpty();
                return JobResult.ok("empty-reduced", "{\"empty\":true}");
            }
        };

        JobEngine engine = cluster.createWorkerEngine("node-empty", "default", 2, 100, 16_384, 50, 20,
                List.of(emptyNoReduce, emptyWithReduce));
        try {
            engine.start();

            JobExecution p1 = engine.client().triggerDefinition("empty-no-reduce");
            awaitCondition(() -> !engine.client().isExecutionActive(p1.id()), 5_000L);
            JobExecution s1 = engine.client().findExecution(p1.id()).orElseThrow();
            assertThat(s1.status()).isEqualTo(JobExecutionStatus.SUCCEEDED);
            assertThat(s1.shardTotal()).isEqualTo(0);
            assertThat(engine.client().findChildExecutions(p1.id())).hasSize(1); // 仅 SHARD_MAP
            assertThat(cluster.definitionStore.findByKey("default", "empty-no-reduce").orElseThrow().runningCount())
                    .isZero();

            JobExecution p2 = engine.client().triggerDefinition("empty-with-reduce");
            awaitCondition(() -> !engine.client().isExecutionActive(p2.id()), 5_000L);
            JobExecution s2 = engine.client().findExecution(p2.id()).orElseThrow();
            assertThat(s2.status()).isEqualTo(JobExecutionStatus.SUCCEEDED);
            assertThat(s2.shardTotal()).isEqualTo(0);
            assertThat(s2.outputJson()).isEqualTo("{\"empty\":true}");
            assertThat(reduceCalls.get()).isEqualTo(1);
            assertThat(engine.client().findChildExecutions(p2.id())).hasSize(2); // SHARD_MAP + SHARD_REDUCE
            assertThat(cluster.definitionStore.findByKey("default", "empty-with-reduce").orElseThrow().runningCount())
                    .isZero();
        } finally {
            engine.close();
        }
    }

    @Test
    void guardrailsRejectExcessShardsAndOversizedPayloadWithZeroPartialShardsAndNoRetry() throws Exception {
        TestCluster cluster = TestCluster.create();
        AtomicInteger tooManyMapCalls = new AtomicInteger();
        AtomicInteger oversizedMapCalls = new AtomicInteger();

        SimpleShardingJobHandler<String> tooManyHandler = new SimpleShardingJobHandler<>() {
            @Override
            public String name() {
                return "too-many-shards";
            }

            @Override
            public Class<String> shardType() {
                return String.class;
            }

            @Override
            public int maxRetries() {
                return 3;
            }

            @Override
            public List<String> map(JobContext context) {
                tooManyMapCalls.incrementAndGet();
                return List.of("s0", "s1", "s2", "s3", "s4", "s5");
            }

            @Override
            public JobResult process(ShardTaskContext<String> context) {
                return JobResult.ok();
            }
        };

        SimpleShardingJobHandler<String> oversizedPayloadHandler = new SimpleShardingJobHandler<>() {
            @Override
            public String name() {
                return "oversized-shard-payload";
            }

            @Override
            public Class<String> shardType() {
                return String.class;
            }

            @Override
            public int maxRetries() {
                return 3;
            }

            @Override
            public List<String> map(JobContext context) {
                oversizedMapCalls.incrementAndGet();
                // 前 2 片很小，第 3 片含中文多字节 UTF-8 超过 64 字节上限，验证 0 半成品分片落库
                return List.of("ok-0", "ok-1", "中文多字节超长载荷测试数据一二三四五六七八九十甲乙丙丁");
            }

            @Override
            public JobResult process(ShardTaskContext<String> context) {
                return JobResult.ok();
            }
        };

        JobEngine engine = cluster.createWorkerEngine("node-guard", "default", 2, 5, 64, 2, 20,
                List.of(tooManyHandler, oversizedPayloadHandler));
        try {
            engine.start();

            JobExecution p1 = engine.client().triggerDefinition("too-many-shards");
            awaitCondition(() -> !engine.client().isExecutionActive(p1.id()), 5_000L);
            JobExecution s1 = engine.client().findExecution(p1.id()).orElseThrow();
            assertThat(s1.status()).isEqualTo(JobExecutionStatus.FAILED);
            assertThat(s1.errorCode()).isEqualTo(ShardingDefaults.ERROR_CODE_SHARD_LIMIT_EXCEEDED);
            assertThat(tooManyMapCalls.get()).isEqualTo(1);
            assertThat(engine.client().findChildExecutions(p1.id())
                    .stream().filter(c -> c.executionKind() == ExecutionKind.SHARD_TASK).toList()).isEmpty();
            assertThat(cluster.events.stream()
                    .filter(e -> e.type() == ExecutionEventType.ALERT_TRIGGERED && p1.id().equals(e.executionId()))
                    .count()).isEqualTo(1);

            JobExecution p2 = engine.client().triggerDefinition("oversized-shard-payload");
            awaitCondition(() -> !engine.client().isExecutionActive(p2.id()), 5_000L);
            JobExecution s2 = engine.client().findExecution(p2.id()).orElseThrow();
            assertThat(s2.status()).isEqualTo(JobExecutionStatus.FAILED);
            assertThat(s2.errorCode()).isEqualTo(ShardingDefaults.ERROR_CODE_SHARD_LIMIT_EXCEEDED);
            assertThat(oversizedMapCalls.get()).isEqualTo(1);
            assertThat(engine.client().findChildExecutions(p2.id())
                    .stream().filter(c -> c.executionKind() == ExecutionKind.SHARD_TASK).toList()).isEmpty();
            assertThat(cluster.definitionStore.findByKey("default", "oversized-shard-payload").orElseThrow().runningCount())
                    .isZero();
        } finally {
            engine.close();
        }
    }

    @Test
    void mapPartialDispatchFailureAndRetryDeduplicatesShardsByParentAndIndex() throws Exception {
        TestCluster cluster = TestCluster.create();
        AtomicInteger dispatchCalls = new AtomicInteger();
        AtomicInteger skippedTotal = new AtomicInteger();

        ExecutionTransport flakyTransport = new DelegatingExecutionTransport(cluster.transport) {
            @Override
            public ShardDispatchResult dispatchShards(ShardDispatchRequest request) {
                int call = dispatchCalls.incrementAndGet();
                if (call == 2) {
                    throw new IllegalStateException("模拟 SHARD_MAP 第 2 批落盘网络抖动");
                }
                ShardDispatchResult res = super.dispatchShards(request);
                skippedTotal.addAndGet(res.duplicateCount());
                return res;
            }
        };

        SimpleShardingJobHandler<Integer> handler = new SimpleShardingJobHandler<>() {
            @Override
            public String name() {
                return "idempotent-map-retry";
            }

            @Override
            public Class<Integer> shardType() {
                return Integer.class;
            }

            @Override
            public int maxRetries() {
                return 2;
            }

            @Override
            public long retryBackoffMs() {
                return 0L;
            }

            @Override
            public boolean reduceEnabled() {
                return true;
            }

            @Override
            public List<Integer> map(JobContext context) {
                return List.of(10, 20, 30, 40, 50, 60, 70, 80);
            }

            @Override
            public JobResult process(ShardTaskContext<Integer> context) {
                return JobResult.ok("v=" + context.shard(), "{\"v\":" + context.shard() + "}");
            }

            @Override
            public JobResult reduce(ShardReduceContext context) {
                long sum = 0L;
                for (ShardResultItem item : context.collectAll()) {
                    sum += ((Number) cluster.jsonCodec.fromJson(item.outputJson(), java.util.Map.class).get("v")).longValue();
                }
                return JobResult.ok("sum=" + sum, "{\"sum\":" + sum + "}");
            }
        };

        JobEngine engine = cluster.createWorkerEngineWithTransport(
                "node-retry", "default", 3, 100, 16_384, 3, 10, List.of(handler), flakyTransport);
        try {
            engine.start();

            JobExecution parent = engine.client().triggerDefinition("idempotent-map-retry");
            awaitCondition(() -> !engine.client().isExecutionActive(parent.id()), 8_000L);

            JobExecution settled = engine.client().findExecution(parent.id()).orElseThrow();
            assertThat(settled.status()).isEqualTo(JobExecutionStatus.SUCCEEDED);
            assertThat(settled.outputJson()).isEqualTo("{\"sum\":360}");
            // 第 1 次尝试落盘前 3 片后第 2 批抛错；第 2 次尝试重传前 3 片被唯一索引幂等跳过 3 条，最终精确 8 片零重复
            assertThat(skippedTotal.get()).isEqualTo(3);

            List<JobExecution> tasks = engine.client().findChildExecutions(parent.id()).stream()
                    .filter(c -> c.executionKind() == ExecutionKind.SHARD_TASK)
                    .toList();
            assertThat(tasks).hasSize(8);
            assertThat(tasks).extracting(JobExecution::shardIndex).containsExactlyInAnyOrder(0, 1, 2, 3, 4, 5, 6, 7);
        } finally {
            engine.close();
        }
    }

    @Test
    void shardMaxConcurrencyEnforcesClusterCapAndNeverStarvesCoLocatedClusterJobs() throws Exception {
        TestCluster cluster = TestCluster.create();
        AtomicInteger activeShards = new AtomicInteger();
        AtomicInteger peakShards = new AtomicInteger();
        CountDownLatch twoShardsRunning = new CountDownLatch(2);
        CountDownLatch clusterJobsDone = new CountDownLatch(5);
        AtomicInteger clusterCompletedWhileShardsPending = new AtomicInteger();
        CountDownLatch releaseSlowShards = new CountDownLatch(1);

        SimpleShardingJobHandler<Integer> heavySharding = new SimpleShardingJobHandler<>() {
            @Override
            public String name() {
                return "capped-sharding";
            }

            @Override
            public String workerGroup() {
                return "mixed";
            }

            @Override
            public int shardMaxConcurrency() {
                return 2;
            }

            @Override
            public Class<Integer> shardType() {
                return Integer.class;
            }

            @Override
            public List<Integer> map(JobContext context) {
                List<Integer> list = new ArrayList<>();
                for (int i = 0; i < 10; i++) {
                    list.add(i);
                }
                return list;
            }

            @Override
            public JobResult process(ShardTaskContext<Integer> context) throws Exception {
                int current = activeShards.incrementAndGet();
                peakShards.accumulateAndGet(current, Math::max);
                try {
                    twoShardsRunning.countDown();
                    // 首批分片停留等待同组 CLUSTER 任务插队验证，其余分片短暂模拟并发重叠
                    if (!releaseSlowShards.await(40, TimeUnit.MILLISECONDS)) {
                        releaseSlowShards.await(5, TimeUnit.SECONDS);
                    }
                    Thread.sleep(25L);
                    return JobResult.ok("done-" + context.shardIndex());
                } finally {
                    activeShards.decrementAndGet();
                }
            }
        };

        SimpleJobHandler fastCluster = new SimpleJobHandler() {
            @Override
            public String name() {
                return "fast-cluster";
            }

            @Override
            public String workerGroup() {
                return "mixed";
            }

            @Override
            public OverlappingPolicy overlappingPolicy() {
                return OverlappingPolicy.CONCURRENT;
            }

            @Override
            public JobResult execute(JobContext context) {
                if (activeShards.get() > 0) {
                    clusterCompletedWhileShardsPending.incrementAndGet();
                }
                clusterJobsDone.countDown();
                return JobResult.ok("fast-ok");
            }
        };

        JobEngine n1 = cluster.createWorkerEngine("w1", "mixed", 4, 100, 16_384, 50, 20, List.of(heavySharding, fastCluster));
        JobEngine n2 = cluster.createWorkerEngine("w2", "mixed", 4, 100, 16_384, 50, 20, List.of(heavySharding, fastCluster));
        JobEngine n3 = cluster.createWorkerEngine("w3", "mixed", 4, 100, 16_384, 50, 20, List.of(heavySharding, fastCluster));
        try {
            n1.start();
            n2.start();
            n3.start();

            JobExecution shardParent = n1.client().triggerDefinition("capped-sharding");
            assertThat(twoShardsRunning.await(5, TimeUnit.SECONDS)).isTrue();

            // 在分片父作业还有 8 片排队 PENDING 且已占满 shardMaxConcurrency=2 时，提交 5 个同工作组 CLUSTER 任务
            List<String> clusterIds = new ArrayList<>();
            for (int i = 0; i < 5; i++) {
                clusterIds.add(n1.client().enqueue(EnqueueRequest.builder("fast-cluster").build()));
            }
            assertThat(clusterJobsDone.await(5, TimeUnit.SECONDS)).isTrue();
            for (String cid : clusterIds) {
                awaitCondition(() -> !n1.client().isExecutionActive(cid), 3_000L);
                assertThat(n1.client().findExecution(cid).orElseThrow().status()).isEqualTo(JobExecutionStatus.SUCCEEDED);
            }
            assertThat(clusterCompletedWhileShardsPending.get()).isGreaterThan(0);

            // 放行慢分片，待 10 片全部收口
            releaseSlowShards.countDown();
            awaitCondition(() -> !n1.client().isExecutionActive(shardParent.id()), 10_000L);

            assertThat(n1.client().findExecution(shardParent.id()).orElseThrow().status())
                    .isEqualTo(JobExecutionStatus.SUCCEEDED);
            assertThat(peakShards.get()).isBetween(1, 2);
            assertThat(cluster.definitionStore.findByKey("default", "capped-sharding").orElseThrow().runningCount())
                    .isZero();
        } finally {
            releaseSlowShards.countDown();
            n1.close();
            n2.close();
            n3.close();
        }
    }

    @Test
    void partialShardFailurePoliciesCoverDefaultFailFastAndReduceOnPartialFailure() throws Exception {
        TestCluster cluster = TestCluster.create();
        AtomicInteger defaultExecuted = new AtomicInteger();
        AtomicInteger defaultReduceCalled = new AtomicInteger();
        AtomicInteger failFastRunningCancelled = new AtomicInteger();
        AtomicInteger partialReduceCalls = new AtomicInteger();
        CountDownLatch failFastRunningStarted = new CountDownLatch(1);

        // 策略 A：默认容忍（其余分片全部跑完，跳过 Reduce，父 FAILED 且仅发 1 次父级告警）
        SimpleShardingJobHandler<Integer> defaultPolicy = new SimpleShardingJobHandler<>() {
            @Override
            public String name() {
                return "partial-default";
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
                return List.of(0, 1, 2, 3, 4, 5);
            }

            @Override
            public JobResult process(ShardTaskContext<Integer> context) {
                defaultExecuted.incrementAndGet();
                if (context.shardIndex() == 1) {
                    return JobResult.failed("SHARD_BIZ_ERR", "shard-1 failed");
                }
                return JobResult.ok("ok-" + context.shardIndex());
            }

            @Override
            public JobResult reduce(ShardReduceContext context) {
                defaultReduceCalled.incrementAndGet();
                return JobResult.ok();
            }
        };

        // 策略 B：shardFailFast=true（任一分片失败立即批量取消其余 PENDING 分片并通知 RUNNING 分片取消）
        SimpleShardingJobHandler<Integer> failFastPolicy = new SimpleShardingJobHandler<>() {
            @Override
            public String name() {
                return "partial-fail-fast";
            }

            @Override
            public Class<Integer> shardType() {
                return Integer.class;
            }

            @Override
            public int shardMaxConcurrency() {
                return 2;
            }

            @Override
            public boolean shardFailFast() {
                return true;
            }

            @Override
            public List<Integer> map(JobContext context) {
                return List.of(0, 1, 2, 3, 4, 5, 6, 7);
            }

            @Override
            public JobResult process(ShardTaskContext<Integer> context) throws Exception {
                if (context.shardIndex() == 0) {
                    failFastRunningStarted.await(5, TimeUnit.SECONDS);
                    return JobResult.failed("BOOM", "trigger fail fast");
                }
                if (context.shardIndex() == 1) {
                    failFastRunningStarted.countDown();
                    long deadline = System.currentTimeMillis() + 5_000L;
                    while (System.currentTimeMillis() < deadline) {
                        if (context.isCancelled()) {
                            failFastRunningCancelled.incrementAndGet();
                            return JobResult.ok("exited-on-cancel");
                        }
                        Thread.sleep(20L);
                    }
                }
                return JobResult.ok();
            }
        };

        // 策略 C：shardReduceOnPartialFailure=true（部分分片失败后仍执行 Reduce 并保留其 outputJson）
        SimpleShardingJobHandler<Integer> partialReducePolicy = new SimpleShardingJobHandler<>() {
            @Override
            public String name() {
                return "partial-reduce-enabled";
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
            public boolean shardReduceOnPartialFailure() {
                return true;
            }

            @Override
            public List<Integer> map(JobContext context) {
                return List.of(10, 20, 30, 40, 50);
            }

            @Override
            public JobResult process(ShardTaskContext<Integer> context) {
                if (context.shardIndex() == 2) {
                    return JobResult.failed("ERR_2", "shard-2 failed");
                }
                return JobResult.ok("ok", "{\"v\":" + context.shard() + "}");
            }

            @Override
            public JobResult reduce(ShardReduceContext context) {
                partialReduceCalls.incrementAndGet();
                assertThat(context.summary().succeeded()).isEqualTo(4);
                assertThat(context.summary().failed()).isEqualTo(1);
                long sum = 0L;
                List<Integer> failedIndices = new ArrayList<>();
                for (ShardResultItem item : context.collectAll()) {
                    if (item.succeeded()) {
                        sum += ((Number) cluster.jsonCodec.fromJson(item.outputJson(), java.util.Map.class).get("v")).longValue();
                    } else {
                        failedIndices.add(item.shardIndex());
                    }
                }
                return JobResult.ok(
                        "partial=" + sum,
                        cluster.jsonCodec.toJson(new ReducedGrandTotal(sum, 1, 4, failedIndices))
                );
            }
        };

        JobEngine engine = cluster.createWorkerEngine("node-fail", "default", 4, 100, 16_384, 50, 20,
                List.of(defaultPolicy, failFastPolicy, partialReducePolicy));
        try {
            engine.start();

            // 验证策略 A
            JobExecution pA = engine.client().triggerDefinition("partial-default");
            awaitCondition(() -> !engine.client().isExecutionActive(pA.id()), 5_000L);
            JobExecution sA = engine.client().findExecution(pA.id()).orElseThrow();
            assertThat(sA.status()).isEqualTo(JobExecutionStatus.FAILED);
            assertThat(sA.errorCode()).isEqualTo(ShardingDefaults.ERROR_CODE_SHARD_TASK_FAILED);
            assertThat(defaultExecuted.get()).isEqualTo(6);
            assertThat(defaultReduceCalled.get()).isZero();
            assertThat(cluster.events.stream()
                    .filter(e -> e.type() == ExecutionEventType.ALERT_TRIGGERED && "partial-default".equals(e.definitionKey()))
                    .toList())
                    .hasSize(1)
                    .allMatch(e -> pA.id().equals(e.executionId()));

            // 验证策略 B
            JobExecution pB = engine.client().triggerDefinition("partial-fail-fast");
            awaitCondition(() -> !engine.client().isExecutionActive(pB.id()), 6_000L);
            JobExecution sB = engine.client().findExecution(pB.id()).orElseThrow();
            assertThat(sB.status()).isEqualTo(JobExecutionStatus.FAILED);
            assertThat(sB.errorCode()).isEqualTo(ShardingDefaults.ERROR_CODE_SHARD_TASK_FAILED);
            assertThat(failFastRunningCancelled.get()).isEqualTo(1);
            List<JobExecution> bTasks = engine.client().findChildExecutions(pB.id()).stream()
                    .filter(c -> c.executionKind() == ExecutionKind.SHARD_TASK)
                    .toList();
            assertThat(bTasks.stream()
                    .filter(c -> c.status() == JobExecutionStatus.CANCELLED
                            && ShardingDefaults.ERROR_CODE_SHARD_FAIL_FAST.equals(c.errorCode()))
                    .count()).isEqualTo(6);

            // 验证策略 C
            JobExecution pC = engine.client().triggerDefinition("partial-reduce-enabled");
            awaitCondition(() -> !engine.client().isExecutionActive(pC.id()), 5_000L);
            JobExecution sC = engine.client().findExecution(pC.id()).orElseThrow();
            assertThat(sC.status()).isEqualTo(JobExecutionStatus.FAILED);
            assertThat(sC.errorCode()).isEqualTo(ShardingDefaults.ERROR_CODE_SHARD_TASK_FAILED);
            assertThat(partialReduceCalls.get()).isEqualTo(1);
            ReducedGrandTotal partialOut = cluster.jsonCodec.fromJson(sC.outputJson(), ReducedGrandTotal.class);
            assertThat(partialOut.grandTotal()).isEqualTo(120L);
            assertThat(partialOut.failedIndices()).containsExactly(2);
        } finally {
            engine.close();
        }
    }

    @Test
    void parentCancellationCascadesAcrossMapTaskAndReducePhases() throws Exception {
        TestCluster cluster = TestCluster.create();
        CountDownLatch mapStarted = new CountDownLatch(1);
        CountDownLatch tasksRunning = new CountDownLatch(2);
        CountDownLatch reduceStarted = new CountDownLatch(1);
        AtomicInteger reduceCalledAfterTaskCancel = new AtomicInteger();

        SimpleShardingJobHandler<Integer> cancelInMap = new SimpleShardingJobHandler<>() {
            @Override
            public String name() {
                return "cancel-in-map";
            }

            @Override
            public Class<Integer> shardType() {
                return Integer.class;
            }

            @Override
            public List<Integer> map(JobContext context) throws Exception {
                mapStarted.countDown();
                long deadline = System.currentTimeMillis() + 5_000L;
                while (System.currentTimeMillis() < deadline && !context.isCancelled()) {
                    Thread.sleep(20L);
                }
                return List.of(1, 2, 3);
            }

            @Override
            public JobResult process(ShardTaskContext<Integer> context) {
                return JobResult.ok();
            }
        };

        SimpleShardingJobHandler<Integer> cancelInTasks = new SimpleShardingJobHandler<>() {
            @Override
            public String name() {
                return "cancel-in-tasks";
            }

            @Override
            public Class<Integer> shardType() {
                return Integer.class;
            }

            @Override
            public int shardMaxConcurrency() {
                return 2;
            }

            @Override
            public boolean reduceEnabled() {
                return true;
            }

            @Override
            public List<Integer> map(JobContext context) {
                return List.of(0, 1, 2, 3, 4, 5, 6, 7);
            }

            @Override
            public JobResult process(ShardTaskContext<Integer> context) throws Exception {
                tasksRunning.countDown();
                long deadline = System.currentTimeMillis() + 5_000L;
                while (System.currentTimeMillis() < deadline && !context.isCancelled()) {
                    Thread.sleep(20L);
                }
                return JobResult.ok();
            }

            @Override
            public JobResult reduce(ShardReduceContext context) {
                reduceCalledAfterTaskCancel.incrementAndGet();
                return JobResult.ok();
            }
        };

        SimpleShardingJobHandler<Integer> cancelInReduce = new SimpleShardingJobHandler<>() {
            @Override
            public String name() {
                return "cancel-in-reduce";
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
                return List.of(1, 2);
            }

            @Override
            public JobResult process(ShardTaskContext<Integer> context) {
                return JobResult.ok();
            }

            @Override
            public JobResult reduce(ShardReduceContext context) throws Exception {
                reduceStarted.countDown();
                long deadline = System.currentTimeMillis() + 5_000L;
                while (System.currentTimeMillis() < deadline && !context.isCancelled()) {
                    Thread.sleep(20L);
                }
                return JobResult.ok();
            }
        };

        JobEngine engine = cluster.createWorkerEngine("node-cancel", "default", 4, 100, 16_384, 50, 20,
                List.of(cancelInMap, cancelInTasks, cancelInReduce));
        try {
            engine.start();

            // 1. 阶段一取消（SHARD_MAP RUNNING）
            JobExecution pMap = engine.client().triggerDefinition("cancel-in-map");
            assertThat(mapStarted.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(engine.client().cancelById(pMap.id())).isEqualTo(CancelResult.CANCEL_REQUESTED);
            awaitCondition(() -> !engine.client().isExecutionActive(pMap.id()), 5_000L);
            assertThat(engine.client().findExecution(pMap.id()).orElseThrow().status())
                    .isEqualTo(JobExecutionStatus.CANCELLED);
            assertThat(engine.client().findChildExecutions(pMap.id()).stream()
                    .filter(c -> c.executionKind() == ExecutionKind.SHARD_TASK).toList()).isEmpty();

            // 2. 阶段二取消（混合 RUNNING + PENDING，按 bizKey 取消）
            String taskParentId = engine.client().enqueue(
                    EnqueueRequest.builder("cancel-in-tasks").bizKey("cancel-biz-1").build());
            assertThat(tasksRunning.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(engine.client().cancelByBizKey("default", "cancel-in-tasks", "cancel-biz-1"))
                    .isEqualTo(CancelResult.CANCEL_REQUESTED);
            awaitCondition(() -> !engine.client().isExecutionActive(taskParentId), 5_000L);
            assertThat(engine.client().findExecution(taskParentId).orElseThrow().status())
                    .isEqualTo(JobExecutionStatus.CANCELLED);
            assertThat(reduceCalledAfterTaskCancel.get()).isZero();
            assertThat(cluster.definitionStore.findByKey("default", "cancel-in-tasks").orElseThrow().runningCount())
                    .isZero();

            // 3. 阶段三取消（SHARD_REDUCE RUNNING）
            JobExecution pRed = engine.client().triggerDefinition("cancel-in-reduce");
            assertThat(reduceStarted.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(engine.client().cancelById(pRed.id())).isEqualTo(CancelResult.CANCEL_REQUESTED);
            awaitCondition(() -> !engine.client().isExecutionActive(pRed.id()), 5_000L);
            assertThat(engine.client().findExecution(pRed.id()).orElseThrow().status())
                    .isEqualTo(JobExecutionStatus.CANCELLED);
            assertThat(cluster.definitionStore.findByKey("default", "cancel-in-reduce").orElseThrow().runningCount())
                    .isZero();
        } finally {
            engine.close();
        }
    }

    @Test
    void overlappingPoliciesFixedDelayBizKeyAndInvalidHandlerGuardWorkEndToEnd() throws Exception {
        TestCluster cluster = TestCluster.create();
        CountDownLatch firstRunBlocking = new CountDownLatch(1);
        CountDownLatch releaseFirstRun = new CountDownLatch(1);
        AtomicInteger runsCompleted = new AtomicInteger();

        SimpleShardingJobHandler<Integer> queueHandler = new SimpleShardingJobHandler<>() {
            @Override
            public String name() {
                return "queue-sharding";
            }

            @Override
            public Class<Integer> shardType() {
                return Integer.class;
            }

            @Override
            public List<Integer> map(JobContext context) {
                return List.of(1);
            }

            @Override
            public JobResult process(ShardTaskContext<Integer> context) throws Exception {
                if (runsCompleted.get() == 0) {
                    firstRunBlocking.countDown();
                    releaseFirstRun.await(5, TimeUnit.SECONDS);
                }
                runsCompleted.incrementAndGet();
                return JobResult.ok();
            }
        };

        SimpleJobHandler nonShardingHandler = new SimpleJobHandler() {
            @Override
            public String name() {
                return "plain-handler";
            }

            @Override
            public JobResult execute(JobContext context) {
                return JobResult.ok();
            }
        };

        CountDownLatch overlapStarted = new CountDownLatch(1);
        CountDownLatch overlapRelease = new CountDownLatch(1);
        SimpleShardingJobHandler<Integer> blockingOverlapHandler = new SimpleShardingJobHandler<>() {
            @Override
            public String name() {
                return "blocking-overlap-sharding";
            }

            @Override
            public Class<Integer> shardType() {
                return Integer.class;
            }

            @Override
            public List<Integer> map(JobContext context) {
                return List.of(1);
            }

            @Override
            public JobResult process(ShardTaskContext<Integer> context) throws Exception {
                overlapStarted.countDown();
                long deadline = System.currentTimeMillis() + 5_000L;
                while (System.currentTimeMillis() < deadline && !context.isCancelled()) {
                    if (overlapRelease.await(20, TimeUnit.MILLISECONDS)) {
                        break;
                    }
                }
                return context.isCancelled() ? JobResult.failed("CANCELLED", "cancelled") : JobResult.ok();
            }
        };

        CountDownLatch cancelPrevStarted = new CountDownLatch(1);
        AtomicInteger cancelPrevSeq = new AtomicInteger();
        SimpleShardingJobHandler<Integer> cancelPrevHandler = new SimpleShardingJobHandler<>() {
            @Override
            public String name() {
                return "cancel-prev-sharding";
            }

            @Override
            public Class<Integer> shardType() {
                return Integer.class;
            }

            @Override
            public List<Integer> map(JobContext context) {
                return List.of(cancelPrevSeq.incrementAndGet());
            }

            @Override
            public JobResult process(ShardTaskContext<Integer> context) throws Exception {
                if (context.shard() == 1) {
                    cancelPrevStarted.countDown();
                    long deadline = System.currentTimeMillis() + 5_000L;
                    while (System.currentTimeMillis() < deadline && !context.isCancelled()) {
                        Thread.sleep(20L);
                    }
                    return JobResult.failed("CANCELLED", "cancelled");
                }
                return JobResult.ok("run2");
            }
        };

        JobEngine engine = cluster.createWorkerEngine("node-policy", "default", 3, 100, 16_384, 50, 20,
                List.of(queueHandler, nonShardingHandler, blockingOverlapHandler, cancelPrevHandler));
        try {
            engine.start();

            // 1. QUEUE 排队 + 活跃 bizKey 冲突（手动触发模式避免影响后续周期扫描断言）
            long t0 = cluster.clock.millis();
            engine.client().createDefinition(
                    CreateJobDefinitionRequest.builder("queued-sharding-def", "queue-sharding")
                            .executionMode(ExecutionMode.SHARDING)
                            .overlappingPolicy(OverlappingPolicy.QUEUE)
                            .manual()
                            .build()
            );

            // 触发第 1 轮（进入 RUNNING），在阻塞期间再手动排队第 2 轮（PENDING SHARD_PARENT）并验证活跃 bizKey 冲突
            String p1Id = engine.client().enqueue(EnqueueRequest.builder("queued-sharding-def")
                    .bizKey("active-shard-biz")
                    .build());
            assertThat(firstRunBlocking.await(5, TimeUnit.SECONDS)).isTrue();

            assertThat(engine.client().enqueue(EnqueueRequest.builder("queued-sharding-def")
                    .bizKey("active-shard-biz")
                    .conflictPolicy(BizKeyConflictPolicy.IGNORE_EXISTING)
                    .build())).isEqualTo(p1Id);
            assertThatThrownBy(() -> engine.client().enqueue(EnqueueRequest.builder("queued-sharding-def")
                    .bizKey("active-shard-biz")
                    .conflictPolicy(BizKeyConflictPolicy.RESCHEDULE_IF_PENDING)
                    .build()))
                    .isInstanceOf(ExecutionAlreadyRunningException.class);

            String p2Id = engine.client().enqueue(EnqueueRequest.builder("queued-sharding-def")
                    .bizKey("queued-shard-biz")
                    .build());
            assertThat(engine.client().findExecution(p2Id).orElseThrow().status()).isEqualTo(JobExecutionStatus.PENDING);

            // 放行第 1 轮，第 2 轮自动同事务接力激活并完成
            releaseFirstRun.countDown();
            awaitCondition(() -> !engine.client().isExecutionActive(p1Id) && !engine.client().isExecutionActive(p2Id), 6_000L);
            assertThat(engine.client().findExecution(p1Id).orElseThrow().status()).isEqualTo(JobExecutionStatus.SUCCEEDED);
            assertThat(engine.client().findExecution(p2Id).orElseThrow().status()).isEqualTo(JobExecutionStatus.SUCCEEDED);
            assertThat(runsCompleted.get()).isEqualTo(2);

            // 2. 周期 FIXED_DELAY 调度推进与收口回填 next_fire_at
            engine.client().createDefinition(
                    CreateJobDefinitionRequest.builder("skip-sharding-def", "queue-sharding")
                            .executionMode(ExecutionMode.SHARDING)
                            .overlappingPolicy(OverlappingPolicy.SKIP)
                            .fixedDelay(Duration.ofSeconds(10))
                            .build()
            );
            cluster.clock.advanceMillis(10_000L);
            assertThat(engine.scanDueDefinitionsOnce()).isEqualTo(1);
            awaitCondition(() -> engine.client().findExecutionsByDefinition("default", "skip-sharding-def", 10)
                    .stream().anyMatch(e -> e.executionKind() == ExecutionKind.SHARD_PARENT
                            && e.status() == JobExecutionStatus.SUCCEEDED), 5_000L);
            JobDefinition reloadedSkip = cluster.definitionStore.findByKey("default", "skip-sharding-def").orElseThrow();
            assertThat(reloadedSkip.nextFireAt()).isNotNull().isGreaterThanOrEqualTo(t0 + 20_000L);
            engine.client().disableDefinition("skip-sharding-def");

            // 3. 周期 SKIP 在前驱仍运行中时丢弃新触发（DISCARDED / OVERLAP_SKIPPED）
            engine.client().createDefinition(
                    CreateJobDefinitionRequest.builder("skip-overlap-def", "blocking-overlap-sharding")
                            .executionMode(ExecutionMode.SHARDING)
                            .overlappingPolicy(OverlappingPolicy.SKIP)
                            .fixedRate(Duration.ofSeconds(10))
                            .build()
            );
            cluster.clock.advanceMillis(10_000L);
            assertThat(engine.scanDueDefinitionsOnce()).isEqualTo(1);
            assertThat(overlapStarted.await(5, TimeUnit.SECONDS)).isTrue();
            cluster.clock.advanceMillis(10_000L);
            assertThat(engine.scanDueDefinitionsOnce()).isEqualTo(1);
            List<JobExecution> skipExecs = engine.client().findExecutionsByDefinition("default", "skip-overlap-def", 10);
            assertThat(skipExecs).anySatisfy(e -> {
                assertThat(e.executionKind()).isEqualTo(ExecutionKind.SHARD_PARENT);
                assertThat(e.status()).isEqualTo(JobExecutionStatus.DISCARDED);
                assertThat(e.errorCode()).isEqualTo("OVERLAP_SKIPPED");
            });
            overlapRelease.countDown();
            awaitCondition(() -> engine.client().findExecutionsByDefinition("default", "skip-overlap-def", 10)
                    .stream().anyMatch(e -> e.executionKind() == ExecutionKind.SHARD_PARENT
                            && e.status() == JobExecutionStatus.SUCCEEDED), 5_000L);
            engine.client().disableDefinition("skip-overlap-def");

            // 4. 周期 CANCEL_PREVIOUS 级联取消前驱分片并激活新轮次
            engine.client().createDefinition(
                    CreateJobDefinitionRequest.builder("cancel-prev-def", "cancel-prev-sharding")
                            .executionMode(ExecutionMode.SHARDING)
                            .overlappingPolicy(OverlappingPolicy.CANCEL_PREVIOUS)
                            .fixedRate(Duration.ofSeconds(10))
                            .build()
            );
            cluster.clock.advanceMillis(10_000L);
            assertThat(engine.scanDueDefinitionsOnce()).isEqualTo(1);
            assertThat(cancelPrevStarted.await(5, TimeUnit.SECONDS)).isTrue();
            cluster.clock.advanceMillis(10_000L);
            assertThat(engine.scanDueDefinitionsOnce()).isEqualTo(1);
            awaitCondition(() -> {
                List<JobExecution> parents = engine.client()
                        .findExecutionsByDefinition("default", "cancel-prev-def", 10).stream()
                        .filter(e -> e.executionKind() == ExecutionKind.SHARD_PARENT)
                        .toList();
                return parents.size() == 2
                        && parents.stream().anyMatch(e -> e.status() == JobExecutionStatus.CANCELLED)
                        && parents.stream().anyMatch(e -> e.status() == JobExecutionStatus.SUCCEEDED);
            }, 6_000L);
            engine.client().disableDefinition("cancel-prev-def");

            // 5. rerunExecution 禁止对 SHARD_TASK 子执行误重跑，允许对 SHARD_PARENT 重跑派生新父执行
            JobExecution shardTaskChild = engine.client().findChildExecutions(p1Id).stream()
                    .filter(c -> c.executionKind() == ExecutionKind.SHARD_TASK)
                    .findFirst()
                    .orElseThrow();
            assertThatThrownBy(() -> engine.client().rerunExecution(RerunJobRequest.builder(shardTaskChild.id()).build()))
                    .isInstanceOf(JobValidationException.class)
                    .extracting(ex -> ((JobValidationException) ex).errorCode())
                    .isEqualTo(JobValidationException.CODE_INVALID_ARGUMENT);

            // 6. 两级深度与 Fencing 硬校验：伪造非 SHARD_MAP 或跨父 ID 调 dispatchShards 必须直接拒写
            ShardDispatchResult forgedRes = cluster.transport.dispatchShards(new ShardDispatchRequest(
                    p1Id,
                    shardTaskChild.id(),
                    "node-policy",
                    1,
                    1,
                    List.of(new ShardDispatchItem(99, "{\"bad\":true}")),
                    cluster.clock.millis()
            ));
            assertThat(forgedRes.accepted()).isFalse();

            // 7. 普通非 ShardingJobHandler 错误绑定至 SHARDING 模式时不可重试失败 INVALID_SHARDING_HANDLER
            engine.client().createDefinition(
                    CreateJobDefinitionRequest.builder("misconfigured-sharding", "plain-handler")
                            .executionMode(ExecutionMode.SHARDING)
                            .maxRetries(2)
                            .build()
            );
            JobExecution badParent = engine.client().triggerDefinition("misconfigured-sharding");
            awaitCondition(() -> !engine.client().isExecutionActive(badParent.id()), 5_000L);
            JobExecution badSettled = engine.client().findExecution(badParent.id()).orElseThrow();
            assertThat(badSettled.status()).isEqualTo(JobExecutionStatus.FAILED);
            assertThat(badSettled.errorCode()).isEqualTo(ShardingDefaults.ERROR_CODE_INVALID_SHARDING_HANDLER);
        } finally {
            releaseFirstRun.countDown();
            overlapRelease.countDown();
            engine.close();
        }
    }

    // ===== 测试集群夹具 =====

    private static void awaitCondition(BooleanSupplier condition, long timeoutMs) throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            Thread.sleep(20L);
        }
        assertThat(condition.getAsBoolean()).as("等待条件在 %dms 内成立", timeoutMs).isTrue();
    }

    private static final class TestCluster {
        final MutableClock clock;
        final JobJsonCodec jsonCodec;
        final JdbcJobDefinitionStore definitionStore;
        final JdbcJobExecutionStore executionStore;
        final JdbcJobLogStore logStore;
        final JdbcWorkerNodeStore workerNodeStore;
        final JdbcRetentionStore retentionStore;
        final DirectJdbcTransport transport;
        final InMemoryScheduleWakeupNotifier wakeupNotifier;
        final ThreadBoundConnectionProvider connectionProvider;
        final CopyOnWriteArrayList<ExecutionEvent> events = new CopyOnWriteArrayList<>();

        private TestCluster(MutableClock clock,
                            JobJsonCodec jsonCodec,
                            JdbcJobDefinitionStore definitionStore,
                            JdbcJobExecutionStore executionStore,
                            JdbcJobLogStore logStore,
                            JdbcWorkerNodeStore workerNodeStore,
                            JdbcRetentionStore retentionStore,
                            DirectJdbcTransport transport,
                            InMemoryScheduleWakeupNotifier wakeupNotifier,
                            ThreadBoundConnectionProvider connectionProvider) {
            this.clock = clock;
            this.jsonCodec = jsonCodec;
            this.definitionStore = definitionStore;
            this.executionStore = executionStore;
            this.logStore = logStore;
            this.workerNodeStore = workerNodeStore;
            this.retentionStore = retentionStore;
            this.transport = transport;
            this.wakeupNotifier = wakeupNotifier;
            this.connectionProvider = connectionProvider;
        }

        static TestCluster create() {
            JdbcDataSource ds = new JdbcDataSource();
            ds.setURL("jdbc:h2:mem:sharding_" + UUID.randomUUID() + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1");
            ds.setUser("sa");
            ds.setPassword("");

            ThreadBoundConnectionProvider provider = new ThreadBoundConnectionProvider(ds);
            SqlDialect dialect = new H2Dialect();
            MutableClock clock = new MutableClock(1_760_000_000_000L);
            JobJsonCodec jsonCodec = new DefaultJobJsonCodec();

            new JdbcSchemaMigrator(provider, dialect, clock, new SchemaMigrationConfig(true)).migrate();

            JdbcJobDefinitionStore defStore = new JdbcJobDefinitionStore(provider, dialect, jsonCodec, clock);
            JdbcJobExecutionStore execStore = new JdbcJobExecutionStore(provider, dialect, jsonCodec, clock);
            JdbcJobLogStore logStore = new JdbcJobLogStore(provider, dialect);
            JdbcWorkerNodeStore nodeStore = new JdbcWorkerNodeStore(provider, jsonCodec);
            JdbcRetentionStore retentionStore = new JdbcRetentionStore(provider, dialect);
            DirectJdbcTransport transport = new DirectJdbcTransport(provider, dialect, logStore, jsonCodec, clock);
            InMemoryScheduleWakeupNotifier wakeup = new InMemoryScheduleWakeupNotifier();

            return new TestCluster(clock, jsonCodec, defStore, execStore, logStore, nodeStore,
                    retentionStore, transport, wakeup, provider);
        }

        JobEngine createWorkerEngine(String nodeId,
                                     String workerGroup,
                                     int maxConcurrency,
                                     int maxShards,
                                     int maxShardPayloadBytes,
                                     int dispatchBatchSize,
                                     int reducePageSize,
                                     List<io.github.atengk.job.core.handler.JobHandler<?>> handlers) {
            return createWorkerEngineWithTransport(
                    nodeId, workerGroup, maxConcurrency, maxShards, maxShardPayloadBytes,
                    dispatchBatchSize, reducePageSize, handlers, transport);
        }

        JobEngine createWorkerEngineWithTransport(String nodeId,
                                                  String workerGroup,
                                                  int maxConcurrency,
                                                  int maxShards,
                                                  int maxShardPayloadBytes,
                                                  int dispatchBatchSize,
                                                  int reducePageSize,
                                                  List<io.github.atengk.job.core.handler.JobHandler<?>> handlers,
                                                  ExecutionTransport customTransport) {
            JobEngineConfig config = JobEngineConfig.builder()
                    .nodeId(nodeId)
                    .workerGroup(workerGroup)
                    .schedulerEnabled(false)
                    .workerEnabled(true)
                    .maxConcurrency(maxConcurrency)
                    .claimBatchSize(maxConcurrency)
                    .heartbeatInterval(Duration.ofMillis(40))
                    .pollMinBackoff(Duration.ofMillis(15))
                    .pollMaxBackoff(Duration.ofMillis(60))
                    .retentionEnabled(false)
                    .shardingMaxShards(maxShards)
                    .shardingMaxShardPayloadBytes(maxShardPayloadBytes)
                    .shardingDispatchBatchSize(dispatchBatchSize)
                    .shardingReducePageSize(reducePageSize)
                    .build();
            JobEngine.Builder builder = JobEngine.builder()
                    .clock(clock)
                    .config(config)
                    .definitionStore(definitionStore)
                    .executionStore(executionStore)
                    .workerNodeStore(workerNodeStore)
                    .retentionStore(retentionStore)
                    .logStore(logStore)
                    .executionTransport(customTransport)
                    .wakeupNotifier(wakeupNotifier)
                    .transactionHookRegistry(connectionProvider)
                    .jsonCodec(jsonCodec)
                    .eventSink(events::add);
            for (io.github.atengk.job.core.handler.JobHandler<?> handler : handlers) {
                builder.registerHandler(handler);
            }
            return builder.build();
        }
    }

    private static class DelegatingExecutionTransport implements ExecutionTransport {
        private final ExecutionTransport delegate;

        DelegatingExecutionTransport(ExecutionTransport delegate) {
            this.delegate = delegate;
        }

        @Override
        public List<ClaimedExecution> claimBatch(String nodeId, String workerGroup, Collection<String> handlerNames,
                                                 long nowMs, long leaseUntilMs, int maxBatch) {
            return delegate.claimBatch(nodeId, workerGroup, handlerNames, nowMs, leaseUntilMs, maxBatch);
        }

        @Override
        public HeartbeatResponse heartbeat(HeartbeatRequest request) {
            return delegate.heartbeat(request);
        }

        @Override
        public void appendLogs(List<ExecutionLogEntry> entries) {
            delegate.appendLogs(entries);
        }

        @Override
        public boolean complete(ExecutionCompletion completion) {
            return delegate.complete(completion);
        }

        @Override
        public CompleteResult completeWithEvents(ExecutionCompletion completion) {
            return delegate.completeWithEvents(completion);
        }

        @Override
        public boolean retry(ExecutionRetryRequest request) {
            return delegate.retry(request);
        }

        @Override
        public void registerNodeHeartbeat(WorkerNodeHeartbeat heartbeat) {
            delegate.registerNodeHeartbeat(heartbeat);
        }

        @Override
        public void deregisterNode(String nodeId, long offlineAtMs) {
            delegate.deregisterNode(nodeId, offlineAtMs);
        }

        @Override
        public ShardDispatchResult dispatchShards(ShardDispatchRequest request) {
            return delegate.dispatchShards(request);
        }

        @Override
        public ShardResultPage queryShardResults(String parentExecutionId, int afterShardIndex, int limit) {
            return delegate.queryShardResults(parentExecutionId, afterShardIndex, limit);
        }

        @Override
        public ShardSummaryStats getShardSummary(String parentExecutionId) {
            return delegate.getShardSummary(parentExecutionId);
        }
    }

    private static final class MutableClock extends Clock {
        private final AtomicLong millis;

        MutableClock(long initialMillis) {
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

        @Override
        public long millis() {
            return millis.get();
        }
    }
}
