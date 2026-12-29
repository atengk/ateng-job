package io.github.atengk.job.engine;

import io.github.atengk.job.core.exception.ExecutionAlreadyRunningException;
import io.github.atengk.job.core.exception.JobConflictException;
import io.github.atengk.job.core.handler.JobContext;
import io.github.atengk.job.core.handler.SimpleJobHandler;
import io.github.atengk.job.core.model.BizKeyConflictPolicy;
import io.github.atengk.job.core.model.CancelResult;
import io.github.atengk.job.core.model.CreateJobDefinitionRequest;
import io.github.atengk.job.core.model.EnqueueRequest;
import io.github.atengk.job.core.model.ExecutionCompletion;
import io.github.atengk.job.core.model.ExecutionEvent;
import io.github.atengk.job.core.model.ExecutionEventType;
import io.github.atengk.job.core.model.ExecutionKind;
import io.github.atengk.job.core.model.ExecutionMode;
import io.github.atengk.job.core.model.ExecutionRetryRequest;
import io.github.atengk.job.core.model.JobDefinition;
import io.github.atengk.job.core.model.JobExecution;
import io.github.atengk.job.core.model.JobExecutionStatus;
import io.github.atengk.job.core.model.JobResult;
import io.github.atengk.job.core.model.NodeRole;
import io.github.atengk.job.core.model.OverlappingPolicy;
import io.github.atengk.job.core.model.TriggerSource;
import io.github.atengk.job.core.model.WorkerNodeHeartbeat;
import io.github.atengk.job.core.spi.DefaultJobJsonCodec;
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

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 接缝 1 {@code BROADCAST} 父子轻聚合广播状态机真实数据库集成测试。
 *
 * <p>覆盖：3 在线节点 1 父 3 子定向认领与父级 {@code running_count} 槽位记账、
 * 0 在线节点直转 {@code FAILED (NO_ONLINE_WORKERS)} 及 {@code FIXED_DELAY} 回填、
 * 目标节点离线不跨节点漂移与巡检自动收口 {@code TARGET_NODE_OFFLINE}（父级单次告警防风暴）、
 * 级联取消（全 {@code PENDING} 与混合 {@code RUNNING}）、父重扇出与单子定向重跑（离线 {@code TARGET_NODE_OFFLINE}）
 * 以及 {@code OverlappingPolicy} / {@code bizKey} 幂等与防删定义保护。</p>
 *
 * @author Ateng
 * @since 2026-12-29
 */
class BroadcastExecutionIntegrationTest {

    @Test
    void threeOnlineNodesFanOutClaimOwnTargetAndSettleParentSucceeded() throws Exception {
        TestCluster cluster = TestCluster.create();
        Set<String> executedNodes = ConcurrentHashMap.newKeySet();
        CountDownLatch allRunning = new CountDownLatch(3);
        CountDownLatch releaseWorkers = new CountDownLatch(1);

        JobEngine node1 = cluster.createWorkerEngine("node-1", "cache", "cache-refresh", ctx -> {
            executedNodes.add("node-1");
            allRunning.countDown();
            releaseWorkers.await(5, TimeUnit.SECONDS);
            return JobResult.ok("refreshed-on-node-1");
        });
        JobEngine node2 = cluster.createWorkerEngine("node-2", "cache", "cache-refresh", ctx -> {
            executedNodes.add("node-2");
            allRunning.countDown();
            releaseWorkers.await(5, TimeUnit.SECONDS);
            return JobResult.ok("refreshed-on-node-2");
        });
        JobEngine node3 = cluster.createWorkerEngine("node-3", "cache", "cache-refresh", ctx -> {
            executedNodes.add("node-3");
            allRunning.countDown();
            releaseWorkers.await(5, TimeUnit.SECONDS);
            return JobResult.ok("refreshed-on-node-3");
        });
        // 干扰节点：不同工作组与仅调度角色节点，均不应收到广播子执行
        cluster.registerNode("other-group-node", "orders", EnumSet.of(NodeRole.WORKER), List.of("cache-refresh"));
        cluster.registerNode("scheduler-only-node", "cache", EnumSet.of(NodeRole.SCHEDULER), List.of("cache-refresh"));

        try {
            node1.start();
            node2.start();
            node3.start();
            node1.sendNodeHeartbeatOnce();
            node2.sendNodeHeartbeatOnce();
            node3.sendNodeHeartbeatOnce();

            JobDefinition def = node1.client().createDefinition(
                    CreateJobDefinitionRequest.builder("cache-broadcast", "cache-refresh")
                            .workerGroup("cache")
                            .executionMode(ExecutionMode.BROADCAST)
                            .overlappingPolicy(OverlappingPolicy.SKIP)
                            .build()
            );
            assertThat(def.executionMode()).isEqualTo(ExecutionMode.BROADCAST);

            JobExecution parent = node1.client().triggerDefinition("cache-broadcast");
            assertThat(parent.executionKind()).isEqualTo(ExecutionKind.BROADCAST_PARENT);
            assertThat(parent.status()).isEqualTo(JobExecutionStatus.RUNNING);
            assertThat(parent.leaseOwner()).isNull();
            assertThat(node1.client().isExecutionActive(parent.id())).isTrue();

            // 全部 3 节点均应跳过定义级配额检查并发认领各自的子执行
            assertThat(allRunning.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(executedNodes).containsExactlyInAnyOrder("node-1", "node-2", "node-3");

            // 并发执行期间：父槽位精准占 1（而非 1+3），且巡检与自愈校准绝不误收父实例或错误改写 running_count
            JobDefinition activeDef = cluster.definitionStore.findByKey("default", "cache-broadcast").orElseThrow();
            assertThat(activeDef.runningCount()).isEqualTo(1);
            assertThat(cluster.definitionStore.reconcileRunningCounts()).isZero();
            assertThat(cluster.definitionStore.findByKey("default", "cache-broadcast").orElseThrow().runningCount())
                    .isEqualTo(1);

            // 活跃期禁止删除定义
            assertThatThrownBy(() -> node1.client().deleteDefinition("cache-broadcast"))
                    .isInstanceOf(JobConflictException.class)
                    .extracting(ex -> ((JobConflictException) ex).errorCode())
                    .isEqualTo(JobConflictException.CODE_ACTIVE_EXECUTIONS_EXIST);

            List<JobExecution> runningChildren = node1.client().findChildExecutions(parent.id());
            assertThat(runningChildren).hasSize(3);
            assertThat(runningChildren).allSatisfy(child -> {
                assertThat(child.executionKind()).isEqualTo(ExecutionKind.BROADCAST_CHILD);
                assertThat(child.parentExecutionId()).isEqualTo(parent.id());
                assertThat(child.rootExecutionId()).isEqualTo(parent.id());
                assertThat(child.targetNodeId()).isIn("node-1", "node-2", "node-3");
                assertThat(child.leaseOwner()).isEqualTo(child.targetNodeId());
            });

            // 放行全部子执行，等待父汇总实例原子收口为 SUCCEEDED 并释放 running_count
            releaseWorkers.countDown();
            awaitCondition(() -> !node1.client().isExecutionActive(parent.id()), 5_000L);

            JobExecution settledParent = node1.client().findExecution(parent.id()).orElseThrow();
            assertThat(settledParent.status()).isEqualTo(JobExecutionStatus.SUCCEEDED);
            assertThat(settledParent.finishedAt()).isNotNull();
            assertThat(settledParent.resultSummary()).contains("total=3", "succeeded=3", "failed=0", "cancelled=0");

            JobDefinition finishedDef = cluster.definitionStore.findByKey("default", "cache-broadcast").orElseThrow();
            assertThat(finishedDef.runningCount()).isZero();

            List<JobExecution> settledChildren = node1.client().findChildExecutions(parent.id());
            assertThat(settledChildren).hasSize(3)
                    .allMatch(c -> c.status() == JobExecutionStatus.SUCCEEDED && !node1.client().isExecutionActive(c.id()));

            // 收口后允许删除定义
            node1.client().deleteDefinition("cache-broadcast");
            assertThat(node1.client().findDefinition("cache-broadcast")).isEmpty();
        } finally {
            releaseWorkers.countDown();
            node1.close();
            node2.close();
            node3.close();
        }
    }

    @Test
    void zeroOnlineWorkersFailsImmediatelyAndTriggersAlertAndRearmsFixedDelay() {
        TestCluster cluster = TestCluster.create();
        JobEngine scheduler = cluster.createSchedulerOnlyEngine("sched-1");
        try {
            // 1. 手动触发：工作组无在线节点 → 直转 FAILED(NO_ONLINE_WORKERS) 并触发 1 次防风暴告警
            scheduler.client().createDefinition(
                    CreateJobDefinitionRequest.builder("manual-empty-broadcast", "cache-refresh")
                            .workerGroup("cache")
                            .executionMode(ExecutionMode.BROADCAST)
                            .alertFailureThreshold(1)
                            .alertCooldownMs(300_000L)
                            .build()
            );

            JobExecution manualParent = scheduler.client().triggerDefinition("manual-empty-broadcast");
            assertThat(manualParent.executionKind()).isEqualTo(ExecutionKind.BROADCAST_PARENT);
            assertThat(manualParent.status()).isEqualTo(JobExecutionStatus.FAILED);
            assertThat(manualParent.errorCode()).isEqualTo("NO_ONLINE_WORKERS");
            assertThat(scheduler.client().isExecutionActive(manualParent.id())).isFalse();
            assertThat(scheduler.client().findChildExecutions(manualParent.id())).isEmpty();
            assertThat(cluster.definitionStore.findByKey("default", "manual-empty-broadcast").orElseThrow().runningCount())
                    .isZero();

            List<ExecutionEvent> alerts = cluster.events.stream()
                    .filter(e -> e.type() == ExecutionEventType.ALERT_TRIGGERED
                            && manualParent.id().equals(e.executionId()))
                    .toList();
            assertThat(alerts).hasSize(1);
            assertThat(alerts.get(0).errorCode()).isEqualTo("NO_ONLINE_WORKERS");

            // 2. 周期 FIXED_DELAY 触发：0 在线节点直败且同事务回填 next_fire_at，确保后续调度不停摆
            long t0 = cluster.clock.millis();
            scheduler.client().createDefinition(
                    CreateJobDefinitionRequest.builder("fixed-delay-empty-broadcast", "cache-refresh")
                            .workerGroup("cache")
                            .executionMode(ExecutionMode.BROADCAST)
                            .fixedDelay(Duration.ofSeconds(10))
                            .alertFailureThreshold(1)
                            .build()
            );
            cluster.clock.advanceMillis(10_000L);
            assertThat(scheduler.scanDueDefinitionsOnce()).isEqualTo(1);

            List<JobExecution> scheduledExecs = scheduler.client()
                    .findExecutionsByDefinition("default", "fixed-delay-empty-broadcast", 10);
            assertThat(scheduledExecs).hasSize(1);
            assertThat(scheduledExecs.get(0).status()).isEqualTo(JobExecutionStatus.FAILED);
            assertThat(scheduledExecs.get(0).errorCode()).isEqualTo("NO_ONLINE_WORKERS");

            JobDefinition reloaded = cluster.definitionStore.findByKey("default", "fixed-delay-empty-broadcast").orElseThrow();
            assertThat(reloaded.nextFireAt()).isEqualTo(t0 + 20_000L);
            assertThat(reloaded.runningCount()).isZero();
        } finally {
            scheduler.close();
        }
    }

    @Test
    void offlineTargetNodeNeverDriftsAndSettlesParentWithSingleAlert() throws Exception {
        TestCluster cluster = TestCluster.create();
        JobEngine scheduler = cluster.createSchedulerOnlyEngine("sched-main");
        Set<String> claimedBy = ConcurrentHashMap.newKeySet();

        // node-1 执行成功，node-2 执行失败，node-3 扇出后在认领前标记离线
        JobEngine node1 = cluster.createWorkerEngine("node-1", "cache", "cache-refresh", ctx -> {
            claimedBy.add("node-1:" + ctx.executionId());
            return JobResult.ok("node-1-ok");
        });
        JobEngine node2 = cluster.createWorkerEngine("node-2", "cache", "cache-refresh", ctx -> {
            claimedBy.add("node-2:" + ctx.executionId());
            return JobResult.failed("BIZ_ERR", "node-2 business failure");
        });

        try {
            // 先全部 3 节点登记为 ONLINE（node-3 未启动 pull loop，模拟扇出瞬间在线但随后宕机离线）
            cluster.registerNode("node-1", "cache", EnumSet.of(NodeRole.WORKER), List.of("cache-refresh"));
            cluster.registerNode("node-2", "cache", EnumSet.of(NodeRole.WORKER), List.of("cache-refresh"));
            cluster.registerNode("node-3", "cache", EnumSet.of(NodeRole.WORKER), List.of("cache-refresh"));

            scheduler.client().createDefinition(
                    CreateJobDefinitionRequest.builder("drift-guard-broadcast", "cache-refresh")
                            .workerGroup("cache")
                            .executionMode(ExecutionMode.BROADCAST)
                            .alertFailureThreshold(1)
                            .alertCooldownMs(300_000L)
                            .build()
            );

            JobExecution parent = scheduler.client().triggerDefinition("drift-guard-broadcast");
            List<JobExecution> childrenBefore = scheduler.client().findChildExecutions(parent.id());
            assertThat(childrenBefore).hasSize(3);
            JobExecution node3Child = childrenBefore.stream()
                    .filter(c -> "node-3".equals(c.targetNodeId()))
                    .findFirst()
                    .orElseThrow();

            // 标记 node-3 离线，同时启动 node-1 / node-2 拉取执行
            cluster.transport.deregisterNode("node-3", cluster.clock.millis() + 1L);
            node1.start();
            node2.start();
            node1.sendNodeHeartbeatOnce();
            node2.sendNodeHeartbeatOnce();

            // 等待 node-1 成功、node-2 失败，确认 node-3 的子执行绝不被 node-1/node-2 漂移认领
            awaitCondition(() -> {
                List<JobExecution> curr = scheduler.client().findChildExecutions(parent.id());
                long terminal = curr.stream().filter(c -> c.status().isTerminal()).count();
                return terminal == 2;
            }, 5_000L);

            JobExecution stillPendingNode3 = scheduler.client().findExecution(node3Child.id()).orElseThrow();
            assertThat(stillPendingNode3.status()).isEqualTo(JobExecutionStatus.PENDING);
            assertThat(stillPendingNode3.leaseOwner()).isNull();
            assertThat(claimedBy).noneMatch(entry -> entry.endsWith(":" + node3Child.id()));
            // 仅 node-2 失败时父仍活跃，且绝不能由子实例提前触发告警
            assertThat(scheduler.client().isExecutionActive(parent.id())).isTrue();
            assertThat(cluster.events.stream().filter(e -> e.type() == ExecutionEventType.ALERT_TRIGGERED)).isEmpty();

            // 执行巡检：node-3 子执行自动收口 FAILED(TARGET_NODE_OFFLINE)，父实例原子收口 FAILED，告警严格仅触发 1 次
            int swept = scheduler.sweepExpiredLeasesOnce();
            assertThat(swept).isEqualTo(1);

            JobExecution failedNode3Child = scheduler.client().findExecution(node3Child.id()).orElseThrow();
            assertThat(failedNode3Child.status()).isEqualTo(JobExecutionStatus.FAILED);
            assertThat(failedNode3Child.errorCode()).isEqualTo("TARGET_NODE_OFFLINE");
            assertThat(scheduler.client().isExecutionActive(node3Child.id())).isFalse();

            JobExecution settledParent = scheduler.client().findExecution(parent.id()).orElseThrow();
            assertThat(settledParent.status()).isEqualTo(JobExecutionStatus.FAILED);
            assertThat(settledParent.resultSummary()).contains("total=3", "succeeded=1", "failed=2", "cancelled=0");
            assertThat(scheduler.client().isExecutionActive(parent.id())).isFalse();
            assertThat(cluster.definitionStore.findByKey("default", "drift-guard-broadcast").orElseThrow().runningCount())
                    .isZero();

            List<ExecutionEvent> alerts = cluster.events.stream()
                    .filter(e -> e.type() == ExecutionEventType.ALERT_TRIGGERED)
                    .toList();
            assertThat(alerts).hasSize(1);
            assertThat(alerts.get(0).executionId()).isEqualTo(parent.id());
        } finally {
            node1.close();
            node2.close();
            scheduler.close();
        }
    }

    @Test
    void runningBroadcastChildWithExpiredLeaseOnOfflineNodeFailsWithoutDrifting() {
        TestCluster cluster = TestCluster.create();
        JobEngine scheduler = cluster.createSchedulerOnlyEngine("sched-lease");
        try {
            cluster.registerNode("node-a", "cache", EnumSet.of(NodeRole.WORKER), List.of("cache-refresh"));
            cluster.registerNode("node-b", "cache", EnumSet.of(NodeRole.WORKER), List.of("cache-refresh"));

            scheduler.client().createDefinition(
                    CreateJobDefinitionRequest.builder("lease-offline-broadcast", "cache-refresh")
                            .workerGroup("cache")
                            .executionMode(ExecutionMode.BROADCAST)
                            .failoverMaxRetries(3)
                            .build()
            );

            JobExecution parent = scheduler.client().triggerDefinition("lease-offline-broadcast");
            long now = cluster.clock.millis();
            // node-a 认领并成功；node-b 认领后突发宕机（不再续租且被标记 OFFLINE）
            var claimedA = cluster.transport.claimBatch("node-a", "cache", List.of("cache-refresh"), now, now + 5_000L, 4);
            var claimedB = cluster.transport.claimBatch("node-b", "cache", List.of("cache-refresh"), now, now + 5_000L, 4);
            assertThat(claimedA).hasSize(1);
            assertThat(claimedB).hasSize(1);

            assertThat(cluster.transport.completeWithEvents(new io.github.atengk.job.core.model.ExecutionCompletion(
                    claimedA.get(0).id(), "node-a", 1, JobExecutionStatus.SUCCEEDED, now + 100L, "ok", null, null, null
            )).settled()).isTrue();

            // 推进时钟越过租约过期且 node-b 掉线
            cluster.clock.advanceMillis(10_000L);
            cluster.transport.deregisterNode("node-b", cluster.clock.millis());

            // 尽管 failoverMaxRetries = 3，因为 node-b 已离线，绝不回拨 PENDING 漂移至 node-a，直接收口 TARGET_NODE_OFFLINE
            scheduler.sweepExpiredLeasesOnce();

            JobExecution childB = scheduler.client().findExecution(claimedB.get(0).id()).orElseThrow();
            assertThat(childB.status()).isEqualTo(JobExecutionStatus.FAILED);
            assertThat(childB.errorCode()).isEqualTo("TARGET_NODE_OFFLINE");
            assertThat(scheduler.client().isExecutionActive(childB.id())).isFalse();

            JobExecution settledParent = scheduler.client().findExecution(parent.id()).orElseThrow();
            assertThat(settledParent.status()).isEqualTo(JobExecutionStatus.FAILED);
            assertThat(settledParent.resultSummary()).contains("total=2", "succeeded=1", "failed=1", "cancelled=0");
            assertThat(cluster.definitionStore.findByKey("default", "lease-offline-broadcast").orElseThrow().runningCount())
                    .isZero();
        } finally {
            scheduler.close();
        }
    }

    @Test
    void cancellingActiveParentCascadesToAllPendingAndRunningChildren() throws Exception {
        TestCluster cluster = TestCluster.create();
        JobEngine scheduler = cluster.createSchedulerOnlyEngine("sched-cancel");
        CountDownLatch child1Started = new CountDownLatch(1);
        AtomicBoolean child1ObservedCancel = new AtomicBoolean(false);

        JobEngine node1 = cluster.createWorkerEngine("node-1", "cache", "cache-refresh", ctx -> {
            child1Started.countDown();
            long deadline = System.currentTimeMillis() + 5_000L;
            while (!ctx.isCancelled() && System.currentTimeMillis() < deadline) {
                Thread.sleep(20L);
            }
            child1ObservedCancel.set(ctx.isCancelled());
            return JobResult.ok("exited");
        });

        try {
            cluster.registerNode("node-1", "cache", EnumSet.of(NodeRole.WORKER), List.of("cache-refresh"));
            cluster.registerNode("node-2", "cache", EnumSet.of(NodeRole.WORKER), List.of("cache-refresh"));

            scheduler.client().createDefinition(
                    CreateJobDefinitionRequest.builder("cancel-broadcast", "cache-refresh")
                            .workerGroup("cache")
                            .executionMode(ExecutionMode.BROADCAST)
                            .build()
            );

            // 场景 1：全部子执行均处于 PENDING 时取消父实例 → 立即同步收口父子并释放槽位
            JobExecution parent1 = scheduler.client().triggerDefinition("cancel-broadcast");
            CancelResult res1 = scheduler.client().cancelById(parent1.id());
            assertThat(res1).isEqualTo(CancelResult.CANCELLED_IMMEDIATELY);
            assertThat(scheduler.client().isExecutionActive(parent1.id())).isFalse();
            assertThat(scheduler.client().findExecution(parent1.id()).orElseThrow().status())
                    .isEqualTo(JobExecutionStatus.CANCELLED);
            assertThat(scheduler.client().findChildExecutions(parent1.id()))
                    .hasSize(2)
                    .allMatch(c -> c.status() == JobExecutionStatus.CANCELLED
                            && !scheduler.client().isExecutionActive(c.id()));
            assertThat(cluster.definitionStore.findByKey("default", "cancel-broadcast").orElseThrow().runningCount())
                    .isZero();

            // 场景 2：node-1 已认领 RUNNING，node-2 仍 PENDING → 按 bizKey 级联取消
            node1.start();
            String parent2Id = scheduler.client().enqueue(
                    EnqueueRequest.builder("cancel-broadcast").bizKey("batch-cancel-001").build());
            assertThat(child1Started.await(5, TimeUnit.SECONDS)).isTrue();

            CancelResult res2 = scheduler.client().cancelByBizKey("default", "cancel-broadcast", "batch-cancel-001");
            assertThat(res2).isEqualTo(CancelResult.CANCEL_REQUESTED);

            // node-2 的 PENDING 子实例立刻变为 CANCELLED；node-1 经心跳感知取消后退出，父实例随即原子收口为 CANCELLED
            List<JobExecution> midChildren = scheduler.client().findChildExecutions(parent2Id);
            JobExecution child2 = midChildren.stream().filter(c -> "node-2".equals(c.targetNodeId())).findFirst().orElseThrow();
            assertThat(child2.status()).isEqualTo(JobExecutionStatus.CANCELLED);

            node1.sendExecutionHeartbeatOnce();
            awaitCondition(() -> !scheduler.client().isExecutionActive(parent2Id), 5_000L);

            assertThat(child1ObservedCancel.get()).isTrue();
            JobExecution settledParent2 = scheduler.client().findExecution(parent2Id).orElseThrow();
            assertThat(settledParent2.status()).isEqualTo(JobExecutionStatus.CANCELLED);
            assertThat(settledParent2.resultSummary()).contains("total=2", "succeeded=0", "failed=0", "cancelled=2");
            assertThat(cluster.definitionStore.findByKey("default", "cancel-broadcast").orElseThrow().runningCount())
                    .isZero();
        } finally {
            node1.close();
            scheduler.close();
        }
    }

    @Test
    void rerunParentFansOutLatestSnapshotAndRerunChildTargetsOriginalNodeOrFailsWhenOffline() {
        TestCluster cluster = TestCluster.create();
        JobEngine scheduler = cluster.createSchedulerOnlyEngine("sched-rerun");
        try {
            cluster.registerNode("node-1", "cache", EnumSet.of(NodeRole.WORKER), List.of("cache-refresh"));
            cluster.registerNode("node-2", "cache", EnumSet.of(NodeRole.WORKER), List.of("cache-refresh"));

            scheduler.client().createDefinition(
                    CreateJobDefinitionRequest.builder("rerun-broadcast", "cache-refresh")
                            .workerGroup("cache")
                            .executionMode(ExecutionMode.BROADCAST)
                            .build()
            );

            // 首轮 2 节点扇出并模拟完成（node-1 成功、node-2 失败）
            JobExecution parent1 = scheduler.client().triggerDefinition("rerun-broadcast");
            long now = cluster.clock.millis();
            var c1 = cluster.transport.claimBatch("node-1", "cache", List.of("cache-refresh"), now, now + 5_000L, 4);
            var c2 = cluster.transport.claimBatch("node-2", "cache", List.of("cache-refresh"), now, now + 5_000L, 4);
            cluster.transport.completeWithEvents(new io.github.atengk.job.core.model.ExecutionCompletion(
                    c1.get(0).id(), "node-1", 1, JobExecutionStatus.SUCCEEDED, now + 100L, "ok", null, null, null));
            cluster.transport.completeWithEvents(new io.github.atengk.job.core.model.ExecutionCompletion(
                    c2.get(0).id(), "node-2", 1, JobExecutionStatus.FAILED, now + 200L, null, "ERR", "boom", null));

            assertThat(scheduler.client().findExecution(parent1.id()).orElseThrow().status())
                    .isEqualTo(JobExecutionStatus.FAILED);

            // 新上线 node-3，对父实例重跑 → 按最新 3 节点快照重新扇出
            cluster.registerNode("node-3", "cache", EnumSet.of(NodeRole.WORKER), List.of("cache-refresh"));
            JobExecution rerunParent = scheduler.client().rerunExecution(parent1.id());
            assertThat(rerunParent.id()).isNotEqualTo(parent1.id());
            assertThat(rerunParent.executionKind()).isEqualTo(ExecutionKind.BROADCAST_PARENT);
            assertThat(rerunParent.triggerSource()).isEqualTo(TriggerSource.RERUN);
            List<JobExecution> rerunChildren = scheduler.client().findChildExecutions(rerunParent.id());
            assertThat(rerunChildren).hasSize(3)
                    .extracting(JobExecution::targetNodeId)
                    .containsExactlyInAnyOrder("node-1", "node-2", "node-3");
            // 取消第二轮广播以释放槽位供后续单子定向重跑认领
            scheduler.client().cancelById(rerunParent.id());

            // 原父实例下的子列表保持不可变（仍为 2 条）
            assertThat(scheduler.client().findChildExecutions(parent1.id())).hasSize(2);

            // 对 node-2 的失败子实例单子重跑（此时 node-2 在线）→ 沿用 targetNodeId = node-2，绝不被 node-1 认领
            String failedChild2Id = c2.get(0).id();
            JobExecution targetedRerun = scheduler.client().rerunExecution(failedChild2Id);
            assertThat(targetedRerun.id()).isNotEqualTo(failedChild2Id);
            assertThat(targetedRerun.targetNodeId()).isEqualTo("node-2");
            assertThat(targetedRerun.parentExecutionId()).isNull();
            assertThat(targetedRerun.rootExecutionId()).isEqualTo(parent1.id());
            assertThat(targetedRerun.triggerSource()).isEqualTo(TriggerSource.RERUN);

            long t2 = cluster.clock.millis() + 500L;
            assertThat(cluster.transport.claimBatch("node-1", "cache", List.of("cache-refresh"), t2, t2 + 5_000L, 4))
                    .isEmpty();
            var targetedClaim = cluster.transport.claimBatch("node-2", "cache", List.of("cache-refresh"), t2, t2 + 5_000L, 4);
            assertThat(targetedClaim).hasSize(1);
            assertThat(targetedClaim.get(0).id()).isEqualTo(targetedRerun.id());
            cluster.transport.completeWithEvents(new io.github.atengk.job.core.model.ExecutionCompletion(
                    targetedRerun.id(), "node-2", 1, JobExecutionStatus.SUCCEEDED, t2 + 50L, "recovered", null, null, null));

            // 将 node-2 标记离线后，再次单子重跑 → 明确抛出 TARGET_NODE_OFFLINE 冲突异常
            cluster.transport.deregisterNode("node-2", t2 + 100L);
            assertThatThrownBy(() -> scheduler.client().rerunExecution(failedChild2Id))
                    .isInstanceOf(JobConflictException.class)
                    .extracting(ex -> ((JobConflictException) ex).errorCode())
                    .isEqualTo(JobConflictException.CODE_TARGET_NODE_OFFLINE);
        } finally {
            scheduler.close();
        }
    }

    @Test
    void periodicBroadcastRespectsOverlappingPolicyAndBizKeyIdempotency() {
        TestCluster cluster = TestCluster.create();
        JobEngine scheduler = cluster.createSchedulerOnlyEngine("sched-policy");
        try {
            cluster.registerNode("node-1", "cache", EnumSet.of(NodeRole.WORKER), List.of("cache-refresh"));
            cluster.registerNode("node-2", "cache", EnumSet.of(NodeRole.WORKER), List.of("cache-refresh"));

            scheduler.client().createDefinition(
                    CreateJobDefinitionRequest.builder("periodic-skip-broadcast", "cache-refresh")
                            .workerGroup("cache")
                            .executionMode(ExecutionMode.BROADCAST)
                            .fixedRate(Duration.ofSeconds(5))
                            .overlappingPolicy(OverlappingPolicy.SKIP)
                            .build()
            );

            // 第 1 次到期触发：扇出 1 父 2 子
            cluster.clock.advanceMillis(5_000L);
            assertThat(scheduler.scanDueDefinitionsOnce()).isEqualTo(1);
            List<JobExecution> afterFirst = scheduler.client()
                    .findExecutionsByDefinition("default", "periodic-skip-broadcast", 20);
            assertThat(afterFirst).hasSize(3);
            JobExecution parent1 = afterFirst.stream()
                    .filter(e -> e.executionKind() == ExecutionKind.BROADCAST_PARENT)
                    .findFirst()
                    .orElseThrow();

            // 第 2 次到期触发（前序仍活跃）：按 SKIP 策略丢弃且不扇出多余子实例
            cluster.clock.advanceMillis(5_000L);
            assertThat(scheduler.scanDueDefinitionsOnce()).isEqualTo(1);
            List<JobExecution> afterSecond = scheduler.client()
                    .findExecutionsByDefinition("default", "periodic-skip-broadcast", 20);
            assertThat(afterSecond).hasSize(4);
            JobExecution discarded = afterSecond.stream()
                    .filter(e -> e.status() == JobExecutionStatus.DISCARDED)
                    .findFirst()
                    .orElseThrow();
            assertThat(discarded.executionKind()).isEqualTo(ExecutionKind.BROADCAST_PARENT);
            assertThat(discarded.errorCode()).isEqualTo("OVERLAP_SKIPPED");
            assertThat(cluster.definitionStore.findByKey("default", "periodic-skip-broadcast").orElseThrow().runningCount())
                    .isEqualTo(1);

            // 清理前序后测试 bizKey 活跃幂等：同一 bizKey 第二次 enqueue 命中原活跃父实例，绝不重复扇出或重复增槽位
            scheduler.client().cancelById(parent1.id());
            String firstId = scheduler.client().enqueue(EnqueueRequest.builder("periodic-skip-broadcast")
                    .bizKey("idem-broadcast-01")
                    .conflictPolicy(BizKeyConflictPolicy.IGNORE_EXISTING)
                    .build());
            String secondId = scheduler.client().enqueue(EnqueueRequest.builder("periodic-skip-broadcast")
                    .bizKey("idem-broadcast-01")
                    .conflictPolicy(BizKeyConflictPolicy.IGNORE_EXISTING)
                    .build());
            assertThat(secondId).isEqualTo(firstId);
            assertThat(scheduler.client().findChildExecutions(firstId)).hasSize(2);
            assertThat(cluster.definitionStore.findByKey("default", "periodic-skip-broadcast").orElseThrow().runningCount())
                    .isEqualTo(1);
        } finally {
            scheduler.close();
        }
    }

    @Test
    void mixedStateCancellationAndSingleChildCancelEmitParentAlertExactlyOnce() {
        TestCluster cluster = TestCluster.create();
        JobEngine scheduler = cluster.createSchedulerOnlyEngine("sched-mixed-cancel");
        try {
            cluster.registerNode("node-1", "cache", EnumSet.of(NodeRole.WORKER), List.of("cache-refresh"));
            cluster.registerNode("node-2", "cache", EnumSet.of(NodeRole.WORKER), List.of("cache-refresh"));

            // 1. 混合态取消父实例：child-1 已 FAILED，child-2 仍 PENDING -> 取消父实例应立即收口为 FAILED 且精准发出 1 次父级告警
            scheduler.client().createDefinition(
                    CreateJobDefinitionRequest.builder("mixed-cancel-parent", "cache-refresh")
                            .workerGroup("cache")
                            .executionMode(ExecutionMode.BROADCAST)
                            .alertFailureThreshold(1)
                            .alertCooldownMs(300_000L)
                            .build()
            );
            JobExecution parent1 = scheduler.client().triggerDefinition("mixed-cancel-parent");
            long now = cluster.clock.millis();
            var claimed1 = cluster.transport.claimBatch("node-1", "cache", List.of("cache-refresh"), now, now + 5_000L, 4);
            assertThat(claimed1).hasSize(1);
            assertThat(cluster.transport.completeWithEvents(new ExecutionCompletion(
                    claimed1.get(0).id(), "node-1", 1, JobExecutionStatus.FAILED, now + 100L,
                    null, "BIZ_ERR", "node-1 failed", null)).settled()).isTrue();

            assertThat(scheduler.client().isExecutionActive(parent1.id())).isTrue();
            assertThat(cluster.events.stream().filter(e -> e.type() == ExecutionEventType.ALERT_TRIGGERED)).isEmpty();

            CancelResult cancelParentRes = scheduler.client().cancelById(parent1.id());
            assertThat(cancelParentRes).isEqualTo(CancelResult.CANCELLED_IMMEDIATELY);
            assertThat(scheduler.client().isExecutionActive(parent1.id())).isFalse();
            JobExecution settled1 = scheduler.client().findExecution(parent1.id()).orElseThrow();
            assertThat(settled1.status()).isEqualTo(JobExecutionStatus.FAILED);
            assertThat(settled1.resultSummary()).contains("total=2", "succeeded=0", "failed=1", "cancelled=1");
            assertThat(cluster.definitionStore.findByKey("default", "mixed-cancel-parent").orElseThrow().runningCount())
                    .isZero();

            List<ExecutionEvent> parent1Alerts = cluster.events.stream()
                    .filter(e -> e.type() == ExecutionEventType.ALERT_TRIGGERED && parent1.id().equals(e.executionId()))
                    .toList();
            assertThat(parent1Alerts).hasSize(1);
            assertThat(cluster.events.stream()
                    .filter(e -> e.type() == ExecutionEventType.EXECUTION_FAILED && parent1.id().equals(e.executionId())))
                    .hasSize(1);

            // 2. 单独取消剩余 PENDING 子实例：同胞已 FAILED -> 父汇总自动原子收口为 FAILED 且完整投递父终态与告警事件
            scheduler.client().createDefinition(
                    CreateJobDefinitionRequest.builder("mixed-cancel-child", "cache-refresh")
                            .workerGroup("cache")
                            .executionMode(ExecutionMode.BROADCAST)
                            .alertFailureThreshold(1)
                            .alertCooldownMs(300_000L)
                            .build()
            );
            JobExecution parent2 = scheduler.client().triggerDefinition("mixed-cancel-child");
            List<JobExecution> children2 = scheduler.client().findChildExecutions(parent2.id());
            JobExecution child2Node2 = children2.stream()
                    .filter(c -> "node-2".equals(c.targetNodeId())).findFirst().orElseThrow();
            var claimed2 = cluster.transport.claimBatch("node-1", "cache", List.of("cache-refresh"), now + 200L, now + 5_200L, 4);
            assertThat(claimed2).hasSize(1);
            assertThat(cluster.transport.completeWithEvents(new ExecutionCompletion(
                    claimed2.get(0).id(), "node-1", 1, JobExecutionStatus.FAILED, now + 300L,
                    null, "BIZ_ERR", "node-1 failed", null)).settled()).isTrue();

            CancelResult cancelChildRes = scheduler.client().cancelById(child2Node2.id());
            assertThat(cancelChildRes).isEqualTo(CancelResult.CANCELLED_IMMEDIATELY);
            assertThat(scheduler.client().findExecution(child2Node2.id()).orElseThrow().status())
                    .isEqualTo(JobExecutionStatus.CANCELLED);

            JobExecution settled2 = scheduler.client().findExecution(parent2.id()).orElseThrow();
            assertThat(settled2.status()).isEqualTo(JobExecutionStatus.FAILED);
            assertThat(settled2.resultSummary()).contains("total=2", "succeeded=0", "failed=1", "cancelled=1");
            assertThat(scheduler.client().isExecutionActive(parent2.id())).isFalse();
            assertThat(cluster.definitionStore.findByKey("default", "mixed-cancel-child").orElseThrow().runningCount())
                    .isZero();

            List<ExecutionEvent> parent2Alerts = cluster.events.stream()
                    .filter(e -> e.type() == ExecutionEventType.ALERT_TRIGGERED && parent2.id().equals(e.executionId()))
                    .toList();
            assertThat(parent2Alerts).hasSize(1);
            assertThat(cluster.events.stream()
                    .filter(e -> e.type() == ExecutionEventType.EXECUTION_FAILED && parent2.id().equals(e.executionId())))
                    .hasSize(1);
        } finally {
            scheduler.close();
        }
    }

    @Test
    void overlappingQueueCancelPreviousConcurrentAndFixedDelayRecovery() {
        TestCluster cluster = TestCluster.create();
        JobEngine scheduler = cluster.createSchedulerOnlyEngine("sched-overlap");
        try {
            cluster.registerNode("node-1", "cache", EnumSet.of(NodeRole.WORKER), List.of("cache-refresh"));
            cluster.registerNode("node-2", "cache", EnumSet.of(NodeRole.WORKER), List.of("cache-refresh"));

            // 1. OverlappingPolicy.QUEUE：前序仍在运行，新一轮以 PENDING 排队零重叠，前序收口同事务无缝接力扇出
            scheduler.client().createDefinition(
                    CreateJobDefinitionRequest.builder("bc-queue", "cache-refresh")
                            .workerGroup("cache")
                            .executionMode(ExecutionMode.BROADCAST)
                            .fixedRate(Duration.ofSeconds(5))
                            .overlappingPolicy(OverlappingPolicy.QUEUE)
                            .maxQueueSize(1)
                            .build()
            );
            cluster.clock.advanceMillis(5_000L);
            assertThat(scheduler.scanDueDefinitionsOnce()).isEqualTo(1);
            List<JobExecution> queueParents1 = scheduler.client().findExecutionsByDefinition("default", "bc-queue", 20)
                    .stream().filter(e -> e.executionKind() == ExecutionKind.BROADCAST_PARENT).toList();
            assertThat(queueParents1).hasSize(1);
            assertThat(queueParents1.get(0).status()).isEqualTo(JobExecutionStatus.RUNNING);
            assertThat(scheduler.client().findChildExecutions(queueParents1.get(0).id())).hasSize(2);
            assertThat(cluster.definitionStore.findByKey("default", "bc-queue").orElseThrow().runningCount()).isEqualTo(1);

            // 第二次到期：槽位已满 -> 仅写入 PENDING BROADCAST_PARENT，绝不提前扇出重叠子执行
            cluster.clock.advanceMillis(5_000L);
            assertThat(scheduler.scanDueDefinitionsOnce()).isEqualTo(1);
            List<JobExecution> queueParents2 = scheduler.client().findExecutionsByDefinition("default", "bc-queue", 20)
                    .stream().filter(e -> e.executionKind() == ExecutionKind.BROADCAST_PARENT).toList();
            assertThat(queueParents2).hasSize(2);
            JobExecution queuedParent = queueParents2.get(1);
            assertThat(queuedParent.status()).isEqualTo(JobExecutionStatus.PENDING);
            assertThat(scheduler.client().findChildExecutions(queuedParent.id())).isEmpty();
            assertThat(cluster.definitionStore.findByKey("default", "bc-queue").orElseThrow().runningCount()).isEqualTo(1);

            // 第三次到期：队列已达 maxQueueSize=1 -> DISCARDED(QUEUE_FULL)
            cluster.clock.advanceMillis(5_000L);
            assertThat(scheduler.scanDueDefinitionsOnce()).isEqualTo(1);
            assertThat(scheduler.client().findExecutionsByDefinition("default", "bc-queue", 20))
                    .anyMatch(e -> e.status() == JobExecutionStatus.DISCARDED && "QUEUE_FULL".equals(e.errorCode()));

            // 完成第一轮 2 个子执行 -> 第一轮父收口 SUCCEEDED，第二轮自动无缝晋升 RUNNING 并扇出 2 子
            long now = cluster.clock.millis();
            var q1n1 = cluster.transport.claimBatch("node-1", "cache", List.of("cache-refresh"), now, now + 5_000L, 4);
            var q1n2 = cluster.transport.claimBatch("node-2", "cache", List.of("cache-refresh"), now, now + 5_000L, 4);
            assertThat(q1n1).hasSize(1);
            assertThat(q1n2).hasSize(1);
            cluster.transport.completeWithEvents(new ExecutionCompletion(
                    q1n1.get(0).id(), "node-1", 1, JobExecutionStatus.SUCCEEDED, now + 10L, "ok", null, null, null));
            cluster.transport.completeWithEvents(new ExecutionCompletion(
                    q1n2.get(0).id(), "node-2", 1, JobExecutionStatus.SUCCEEDED, now + 20L, "ok", null, null, null));

            assertThat(scheduler.client().findExecution(queueParents1.get(0).id()).orElseThrow().status())
                    .isEqualTo(JobExecutionStatus.SUCCEEDED);
            assertThat(scheduler.client().findExecution(queuedParent.id()).orElseThrow().status())
                    .isEqualTo(JobExecutionStatus.RUNNING);
            assertThat(scheduler.client().findChildExecutions(queuedParent.id())).hasSize(2);
            assertThat(cluster.definitionStore.findByKey("default", "bc-queue").orElseThrow().runningCount()).isEqualTo(1);
            scheduler.client().cancelById(queuedParent.id());
            assertThat(cluster.definitionStore.findByKey("default", "bc-queue").orElseThrow().runningCount()).isZero();
            scheduler.client().disableDefinition("bc-queue");

            // 2. OverlappingPolicy.CANCEL_PREVIOUS（含 RUNNING 子执行）：新轮先 PENDING 等候，前序退出立刻自动激活
            scheduler.client().createDefinition(
                    CreateJobDefinitionRequest.builder("bc-cancel-prev", "cache-refresh")
                            .workerGroup("cache")
                            .executionMode(ExecutionMode.BROADCAST)
                            .fixedRate(Duration.ofSeconds(5))
                            .overlappingPolicy(OverlappingPolicy.CANCEL_PREVIOUS)
                            .build()
            );
            cluster.clock.advanceMillis(5_000L);
            assertThat(scheduler.scanDueDefinitionsOnce()).isEqualTo(1);
            JobExecution cpParent1 = scheduler.client().findExecutionsByDefinition("default", "bc-cancel-prev", 20)
                    .stream().filter(e -> e.executionKind() == ExecutionKind.BROADCAST_PARENT).findFirst().orElseThrow();
            long tCp = cluster.clock.millis();
            var cpRunning = cluster.transport.claimBatch("node-1", "cache", List.of("cache-refresh"), tCp, tCp + 5_000L, 4);
            assertThat(cpRunning).hasSize(1);

            cluster.clock.advanceMillis(5_000L);
            assertThat(scheduler.scanDueDefinitionsOnce()).isEqualTo(1);
            List<JobExecution> cpParents = scheduler.client().findExecutionsByDefinition("default", "bc-cancel-prev", 20)
                    .stream().filter(e -> e.executionKind() == ExecutionKind.BROADCAST_PARENT).toList();
            assertThat(cpParents).hasSize(2);
            JobExecution cpParent2 = cpParents.get(1);
            assertThat(cpParent2.status()).isEqualTo(JobExecutionStatus.PENDING);
            assertThat(scheduler.client().findChildExecutions(cpParent2.id())).isEmpty();
            assertThat(cluster.definitionStore.findByKey("default", "bc-cancel-prev").orElseThrow().runningCount())
                    .isEqualTo(1);
            assertThat(scheduler.client().findExecution(cpRunning.get(0).id()).orElseThrow().cancelRequested()).isTrue();

            // 前序 RUNNING 子实例响应取消退出 -> 前序父收口，新轮自动晋升 RUNNING 并扇出 2 子
            cluster.transport.completeWithEvents(new ExecutionCompletion(
                    cpRunning.get(0).id(), "node-1", 1, JobExecutionStatus.CANCELLED, cluster.clock.millis(),
                    null, "CANCELLED", "cancelled", null));
            assertThat(scheduler.client().findExecution(cpParent1.id()).orElseThrow().status())
                    .isEqualTo(JobExecutionStatus.CANCELLED);
            assertThat(scheduler.client().findExecution(cpParent2.id()).orElseThrow().status())
                    .isEqualTo(JobExecutionStatus.RUNNING);
            assertThat(scheduler.client().findChildExecutions(cpParent2.id())).hasSize(2);
            scheduler.client().cancelById(cpParent2.id());
            scheduler.client().disableDefinition("bc-cancel-prev");

            // 3. OverlappingPolicy.CONCURRENT(maxConcurrency=2)：前两轮并跑，第三轮排队，释放一槽立即接力
            scheduler.client().createDefinition(
                    CreateJobDefinitionRequest.builder("bc-concurrent", "cache-refresh")
                            .workerGroup("cache")
                            .executionMode(ExecutionMode.BROADCAST)
                            .overlappingPolicy(OverlappingPolicy.CONCURRENT)
                            .maxConcurrency(2)
                            .build()
            );
            JobExecution c1 = scheduler.client().triggerDefinition("bc-concurrent");
            JobExecution c2 = scheduler.client().triggerDefinition("bc-concurrent");
            JobExecution c3 = scheduler.client().triggerDefinition("bc-concurrent");
            assertThat(c1.status()).isEqualTo(JobExecutionStatus.RUNNING);
            assertThat(c2.status()).isEqualTo(JobExecutionStatus.RUNNING);
            assertThat(c3.status()).isEqualTo(JobExecutionStatus.PENDING);
            assertThat(scheduler.client().findChildExecutions(c3.id())).isEmpty();
            assertThat(cluster.definitionStore.findByKey("default", "bc-concurrent").orElseThrow().runningCount())
                    .isEqualTo(2);

            scheduler.client().cancelById(c1.id());
            assertThat(scheduler.client().findExecution(c3.id()).orElseThrow().status())
                    .isEqualTo(JobExecutionStatus.RUNNING);
            assertThat(scheduler.client().findChildExecutions(c3.id())).hasSize(2);
            assertThat(cluster.definitionStore.findByKey("default", "bc-concurrent").orElseThrow().runningCount())
                    .isEqualTo(2);
            scheduler.client().cancelById(c2.id());
            scheduler.client().cancelById(c3.id());
            assertThat(cluster.definitionStore.findByKey("default", "bc-concurrent").orElseThrow().runningCount())
                    .isZero();

            // 4. FIXED_DELAY 正常收口回填 next_fire_at + 失败告警后恢复触发 ALERT_RECOVERED
            scheduler.client().createDefinition(
                    CreateJobDefinitionRequest.builder("bc-fixed-delay-recover", "cache-refresh")
                            .workerGroup("cache")
                            .executionMode(ExecutionMode.BROADCAST)
                            .fixedDelay(Duration.ofSeconds(10))
                            .alertFailureThreshold(1)
                            .build()
            );
            cluster.clock.advanceMillis(10_000L);
            assertThat(scheduler.scanDueDefinitionsOnce()).isEqualTo(1);
            assertThat(cluster.definitionStore.findByKey("default", "bc-fixed-delay-recover").orElseThrow().nextFireAt())
                    .isNull();

            long tFd1 = cluster.clock.millis();
            var fd1n1 = cluster.transport.claimBatch("node-1", "cache", List.of("cache-refresh"), tFd1, tFd1 + 5_000L, 4);
            var fd1n2 = cluster.transport.claimBatch("node-2", "cache", List.of("cache-refresh"), tFd1, tFd1 + 5_000L, 4);
            cluster.transport.completeWithEvents(new ExecutionCompletion(
                    fd1n1.get(0).id(), "node-1", 1, JobExecutionStatus.SUCCEEDED, tFd1 + 50L, "ok", null, null, null));
            var failComp = cluster.transport.completeWithEvents(new ExecutionCompletion(
                    fd1n2.get(0).id(), "node-2", 1, JobExecutionStatus.FAILED, tFd1 + 100L, null, "ERR", "boom", null));
            failComp.followUpEvents().forEach(cluster.events::add);

            // FIXED_DELAY 在父汇总终态自动回填 next_fire_at = finishedAt + 10_000
            JobDefinition afterFailDef = cluster.definitionStore.findByKey("default", "bc-fixed-delay-recover").orElseThrow();
            assertThat(afterFailDef.nextFireAt()).isEqualTo(tFd1 + 100L + 10_000L);
            assertThat(failComp.followUpEvents()).anyMatch(e -> e.type() == ExecutionEventType.ALERT_TRIGGERED);

            // 第二轮全部成功 -> 回填 next_fire_at 并发出 ALERT_RECOVERED
            cluster.clock.advanceMillis(10_200L);
            assertThat(scheduler.scanDueDefinitionsOnce()).isEqualTo(1);
            long tFd2 = cluster.clock.millis();
            var fd2n1 = cluster.transport.claimBatch("node-1", "cache", List.of("cache-refresh"), tFd2, tFd2 + 5_000L, 4);
            var fd2n2 = cluster.transport.claimBatch("node-2", "cache", List.of("cache-refresh"), tFd2, tFd2 + 5_000L, 4);
            cluster.transport.completeWithEvents(new ExecutionCompletion(
                    fd2n1.get(0).id(), "node-1", 1, JobExecutionStatus.SUCCEEDED, tFd2 + 50L, "ok", null, null, null));
            var recoverComp = cluster.transport.completeWithEvents(new ExecutionCompletion(
                    fd2n2.get(0).id(), "node-2", 1, JobExecutionStatus.SUCCEEDED, tFd2 + 100L, "ok", null, null, null));
            assertThat(recoverComp.followUpEvents()).anyMatch(e -> e.type() == ExecutionEventType.ALERT_RECOVERED);
            assertThat(cluster.definitionStore.findByKey("default", "bc-fixed-delay-recover").orElseThrow().nextFireAt())
                    .isEqualTo(tFd2 + 100L + 10_000L);
        } finally {
            scheduler.close();
        }
    }

    @Test
    void delayedBroadcastSupportsRescheduleCancelWhilePendingAndDueScanDispatch() {
        TestCluster cluster = TestCluster.create();
        JobEngine scheduler = cluster.createSchedulerOnlyEngine("sched-delay");
        try {
            cluster.registerNode("node-1", "cache", EnumSet.of(NodeRole.WORKER), List.of("cache-refresh"));
            cluster.registerNode("node-2", "cache", EnumSet.of(NodeRole.WORKER), List.of("cache-refresh"));

            scheduler.client().createDefinition(
                    CreateJobDefinitionRequest.builder("delay-broadcast", "cache-refresh")
                            .workerGroup("cache")
                            .executionMode(ExecutionMode.BROADCAST)
                            .build()
            );

            // 1. 延迟 30s 广播入队：先以 PENDING BROADCAST_PARENT 驻留热表，不占槽、不提前扇出、不被 Worker 认领
            long t0 = cluster.clock.millis();
            String delayedId = scheduler.client().enqueue(EnqueueRequest.builder("delay-broadcast")
                    .delay(Duration.ofSeconds(30))
                    .bizKey("delay-bc-01")
                    .params(java.util.Map.of("v", 1))
                    .build());

            JobExecution pending = scheduler.client().findExecution(delayedId).orElseThrow();
            assertThat(pending.executionKind()).isEqualTo(ExecutionKind.BROADCAST_PARENT);
            assertThat(pending.status()).isEqualTo(JobExecutionStatus.PENDING);
            assertThat(pending.scheduledAt()).isEqualTo(t0 + 30_000L);
            assertThat(scheduler.client().findChildExecutions(delayedId)).isEmpty();
            assertThat(cluster.definitionStore.findByKey("default", "delay-broadcast").orElseThrow().runningCount())
                    .isZero();
            assertThat(cluster.transport.claimBatch("node-1", "cache", List.of("cache-refresh"), t0 + 60_000L, t0 + 65_000L, 4))
                    .isEmpty();

            // 2. RESCHEDULE_IF_PENDING 改期至 10s 后并替换参数快照
            String rescheduledId = scheduler.client().enqueue(EnqueueRequest.builder("delay-broadcast")
                    .delay(Duration.ofSeconds(10))
                    .bizKey("delay-bc-01")
                    .conflictPolicy(BizKeyConflictPolicy.RESCHEDULE_IF_PENDING)
                    .params(java.util.Map.of("v", 2))
                    .build());
            assertThat(rescheduledId).isEqualTo(delayedId);
            JobExecution rescheduled = scheduler.client().findExecution(delayedId).orElseThrow();
            assertThat(rescheduled.scheduledAt()).isEqualTo(t0 + 10_000L);
            assertThat(rescheduled.paramsSnapshot()).contains("\"v\":2");

            // 未到期前 scanDueDefinitionsOnce 不激活；到期后自动激活并携带新参数快照扇出 2 子
            cluster.clock.advanceMillis(5_000L);
            scheduler.scanDueDefinitionsOnce();
            assertThat(scheduler.client().findExecution(delayedId).orElseThrow().status())
                    .isEqualTo(JobExecutionStatus.PENDING);
            assertThat(scheduler.client().findChildExecutions(delayedId)).isEmpty();

            cluster.clock.advanceMillis(6_000L);
            scheduler.scanDueDefinitionsOnce();
            JobExecution running = scheduler.client().findExecution(delayedId).orElseThrow();
            assertThat(running.status()).isEqualTo(JobExecutionStatus.RUNNING);
            assertThat(cluster.definitionStore.findByKey("default", "delay-broadcast").orElseThrow().runningCount())
                    .isEqualTo(1);
            List<JobExecution> children = scheduler.client().findChildExecutions(delayedId);
            assertThat(children).hasSize(2).allSatisfy(c -> assertThat(c.paramsSnapshot()).contains("\"v\":2"));

            // 激活转为 RUNNING 后再以 RESCHEDULE_IF_PENDING 并发改期 -> 抛出 ExecutionAlreadyRunningException 且不泄漏槽位
            assertThatThrownBy(() -> scheduler.client().enqueue(EnqueueRequest.builder("delay-broadcast")
                    .bizKey("delay-bc-01")
                    .conflictPolicy(BizKeyConflictPolicy.RESCHEDULE_IF_PENDING)
                    .build()))
                    .isInstanceOf(ExecutionAlreadyRunningException.class);
            assertThat(cluster.definitionStore.findByKey("default", "delay-broadcast").orElseThrow().runningCount())
                    .isEqualTo(1);
            scheduler.client().cancelById(delayedId);

            // 3. 延迟态取消：直接同步取消，到期后不再扇出
            String cancelDelayId = scheduler.client().enqueue(EnqueueRequest.builder("delay-broadcast")
                    .delay(Duration.ofSeconds(10))
                    .bizKey("delay-bc-cancel")
                    .build());
            assertThat(scheduler.client().cancelById(cancelDelayId)).isEqualTo(CancelResult.CANCELLED_IMMEDIATELY);
            assertThat(scheduler.client().findExecution(cancelDelayId).orElseThrow().status())
                    .isEqualTo(JobExecutionStatus.CANCELLED);
            cluster.clock.advanceMillis(15_000L);
            assertThat(scheduler.scanDueDefinitionsOnce()).isZero();
            assertThat(scheduler.client().findChildExecutions(cancelDelayId)).isEmpty();
        } finally {
            scheduler.close();
        }
    }

    @Test
    void broadcastChildRetryAndOnlineLeaseFailoverKeepTargetNodeAndSlotAccounting() {
        TestCluster cluster = TestCluster.create();
        JobEngine scheduler = cluster.createSchedulerOnlyEngine("sched-retry-failover");
        try {
            cluster.registerNode("node-1", "cache", EnumSet.of(NodeRole.WORKER), List.of("cache-refresh"));
            cluster.registerNode("node-2", "cache", EnumSet.of(NodeRole.WORKER), List.of("cache-refresh"));

            scheduler.client().createDefinition(
                    CreateJobDefinitionRequest.builder("retry-failover-bc", "cache-refresh")
                            .workerGroup("cache")
                            .executionMode(ExecutionMode.BROADCAST)
                            .maxRetries(2)
                            .retryBackoffMs(1_000L)
                            .failoverMaxRetries(1)
                            .alertFailureThreshold(1)
                            .build()
            );

            JobExecution parent = scheduler.client().triggerDefinition("retry-failover-bc");
            long t0 = cluster.clock.millis();
            var claimed1 = cluster.transport.claimBatch("node-1", "cache", List.of("cache-refresh"), t0, t0 + 5_000L, 4);
            var claimed2 = cluster.transport.claimBatch("node-2", "cache", List.of("cache-refresh"), t0, t0 + 5_000L, 4);
            assertThat(claimed1).hasSize(1);
            assertThat(claimed2).hasSize(1);

            // 1. node-1 子执行触发业务重试：保留原 targetNodeId、不减父槽位、不提前收口父实例、不误发告警
            assertThat(cluster.transport.retry(new ExecutionRetryRequest(
                    claimed1.get(0).id(), "node-1", 1, t0 + 1_000L, t0 + 50L, "TEMP_ERR", "retry later", null)))
                    .isTrue();
            JobExecution retryingChild1 = scheduler.client().findExecution(claimed1.get(0).id()).orElseThrow();
            assertThat(retryingChild1.status()).isEqualTo(JobExecutionStatus.PENDING);
            assertThat(retryingChild1.attempt()).isEqualTo(2);
            assertThat(retryingChild1.targetNodeId()).isEqualTo("node-1");
            assertThat(cluster.definitionStore.findByKey("default", "retry-failover-bc").orElseThrow().runningCount())
                    .isEqualTo(1);
            assertThat(scheduler.client().isExecutionActive(parent.id())).isTrue();
            assertThat(cluster.events.stream().filter(e -> e.type() == ExecutionEventType.ALERT_TRIGGERED)).isEmpty();

            // 重试到期后，node-2 绝不能认领 node-1 的重试子执行；node-1 认领 attempt=2 并成功
            cluster.clock.advanceMillis(1_500L);
            long t1 = cluster.clock.millis();
            assertThat(cluster.transport.claimBatch("node-2", "cache", List.of("cache-refresh"), t1, t1 + 5_000L, 4))
                    .isEmpty();
            var reclaimed1 = cluster.transport.claimBatch("node-1", "cache", List.of("cache-refresh"), t1, t1 + 5_000L, 4);
            assertThat(reclaimed1).hasSize(1);
            assertThat(reclaimed1.get(0).attempt()).isEqualTo(2);
            cluster.transport.completeWithEvents(new ExecutionCompletion(
                    reclaimed1.get(0).id(), "node-1", 2, JobExecutionStatus.SUCCEEDED, t1 + 50L, "ok", null, null, null));

            // 2. node-2 在线但租约过期（第 1 次 <= failoverMaxRetries=1）：回拨 PENDING 且锁定原 node-2，绝不漂移至 node-1
            cluster.clock.advanceMillis(6_000L);
            cluster.registerNode("node-2", "cache", EnumSet.of(NodeRole.WORKER), List.of("cache-refresh"));
            assertThat(scheduler.sweepExpiredLeasesOnce()).isEqualTo(1);

            JobExecution recoveredChild2 = scheduler.client().findExecution(claimed2.get(0).id()).orElseThrow();
            assertThat(recoveredChild2.status()).isEqualTo(JobExecutionStatus.PENDING);
            assertThat(recoveredChild2.attempt()).isEqualTo(2);
            assertThat(recoveredChild2.failoverAttempts()).isEqualTo(1);
            assertThat(recoveredChild2.targetNodeId()).isEqualTo("node-2");
            assertThat(cluster.definitionStore.findByKey("default", "retry-failover-bc").orElseThrow().runningCount())
                    .isEqualTo(1);

            long t2 = cluster.clock.millis();
            assertThat(cluster.transport.claimBatch("node-1", "cache", List.of("cache-refresh"), t2, t2 + 5_000L, 4))
                    .isEmpty();
            var reclaimed2 = cluster.transport.claimBatch("node-2", "cache", List.of("cache-refresh"), t2, t2 + 5_000L, 4);
            assertThat(reclaimed2).hasSize(1);

            // 3. node-2 再次租约过期（耗尽 failoverMaxRetries=1）-> 子终态 FAILED(LEASE_EXPIRED)，父原子收口 FAILED 并触发 1 次父告警
            cluster.clock.advanceMillis(6_000L);
            cluster.registerNode("node-2", "cache", EnumSet.of(NodeRole.WORKER), List.of("cache-refresh"));
            assertThat(scheduler.sweepExpiredLeasesOnce()).isEqualTo(1);

            JobExecution failedChild2 = scheduler.client().findExecution(claimed2.get(0).id()).orElseThrow();
            assertThat(failedChild2.status()).isEqualTo(JobExecutionStatus.FAILED);
            assertThat(failedChild2.errorCode()).isEqualTo("LEASE_EXPIRED");
            JobExecution settledParent = scheduler.client().findExecution(parent.id()).orElseThrow();
            assertThat(settledParent.status()).isEqualTo(JobExecutionStatus.FAILED);
            assertThat(settledParent.resultSummary()).contains("total=2", "succeeded=1", "failed=1", "cancelled=0");
            assertThat(cluster.definitionStore.findByKey("default", "retry-failover-bc").orElseThrow().runningCount())
                    .isZero();
            assertThat(cluster.events.stream()
                    .filter(e -> e.type() == ExecutionEventType.ALERT_TRIGGERED && parent.id().equals(e.executionId())))
                    .hasSize(1);
        } finally {
            scheduler.close();
        }
    }

    @Test
    void transactionalBroadcastEnqueueRollbacksCleanlyAndPreservesOuterTxOnBizKeyConflict() throws Exception {
        TestCluster cluster = TestCluster.create();
        JobEngine scheduler = cluster.createSchedulerOnlyEngine("sched-tx");
        try {
            try (Connection conn = cluster.provider.getConnection(); Statement stmt = conn.createStatement()) {
                stmt.execute("CREATE TABLE demo_bc_orders (id BIGINT PRIMARY KEY, tag VARCHAR(32) NOT NULL)");
            }
            cluster.registerNode("node-1", "cache", EnumSet.of(NodeRole.WORKER), List.of("cache-refresh"));
            cluster.registerNode("node-2", "cache", EnumSet.of(NodeRole.WORKER), List.of("cache-refresh"));

            scheduler.client().createDefinition(
                    CreateJobDefinitionRequest.builder("tx-broadcast", "cache-refresh")
                            .workerGroup("cache")
                            .executionMode(ExecutionMode.BROADCAST)
                            .alertFailureThreshold(1)
                            .build()
            );

            // 1. 外层事务回滚：业务表、广播父子实例、running_count 与 afterCommit 旁路事件全部原子回滚不泄漏
            assertThatThrownBy(() -> cluster.provider.runInTransaction(() -> {
                Connection conn = cluster.provider.getConnection();
                try (PreparedStatement ps = conn.prepareStatement("INSERT INTO demo_bc_orders (id, tag) VALUES (?, ?)")) {
                    ps.setLong(1, 100L);
                    ps.setString(2, "rollback-me");
                    ps.executeUpdate();
                }
                scheduler.client().enqueue(EnqueueRequest.builder("tx-broadcast").bizKey("tx-rb-1").build());
                throw new IllegalStateException("simulate outer business failure");
            })).isInstanceOf(IllegalStateException.class);

            assertThat(countDemoOrders(cluster)).isZero();
            assertThat(scheduler.client().findExecutionsByDefinition("default", "tx-broadcast", 20)).isEmpty();
            assertThat(cluster.definitionStore.findByKey("default", "tx-broadcast").orElseThrow().runningCount())
                    .isZero();
            assertThat(cluster.events).isEmpty();

            // 2. 外层事务内命中活跃 bizKey 冲突（IGNORE_EXISTING）：绝不中断外层业务事务，业务数据正常提交
            String existingParentId = scheduler.client().enqueue(EnqueueRequest.builder("tx-broadcast")
                    .bizKey("tx-dup-1")
                    .conflictPolicy(BizKeyConflictPolicy.IGNORE_EXISTING)
                    .build());

            String returnedInTx = cluster.provider.executeInTransaction(() -> {
                Connection conn = cluster.provider.getConnection();
                try (PreparedStatement ps = conn.prepareStatement("INSERT INTO demo_bc_orders (id, tag) VALUES (?, ?)")) {
                    ps.setLong(1, 200L);
                    ps.setString(2, "commit-ok");
                    ps.executeUpdate();
                }
                return scheduler.client().enqueue(EnqueueRequest.builder("tx-broadcast")
                        .bizKey("tx-dup-1")
                        .conflictPolicy(BizKeyConflictPolicy.IGNORE_EXISTING)
                        .build());
            });

            assertThat(returnedInTx).isEqualTo(existingParentId);
            assertThat(countDemoOrders(cluster)).isEqualTo(1);
            assertThat(scheduler.client().findChildExecutions(existingParentId)).hasSize(2);
            assertThat(cluster.definitionStore.findByKey("default", "tx-broadcast").orElseThrow().runningCount())
                    .isEqualTo(1);
        } finally {
            scheduler.close();
        }
    }

    @Test
    void retentionProtectsTerminalBroadcastChildWhileParentIsStillActive() {
        TestCluster cluster = TestCluster.create();
        JobEngine scheduler = cluster.createSchedulerOnlyEngine("sched-retention");
        try {
            cluster.registerNode("node-1", "cache", EnumSet.of(NodeRole.WORKER), List.of("cache-refresh"));
            cluster.registerNode("node-2", "cache", EnumSet.of(NodeRole.WORKER), List.of("cache-refresh"));

            scheduler.client().createDefinition(
                    CreateJobDefinitionRequest.builder("retention-bc", "cache-refresh")
                            .workerGroup("cache")
                            .executionMode(ExecutionMode.BROADCAST)
                            .build()
            );

            JobExecution parent = scheduler.client().triggerDefinition("retention-bc");
            long t0 = cluster.clock.millis();
            var claimed1 = cluster.transport.claimBatch("node-1", "cache", List.of("cache-refresh"), t0, t0 + 5_000L, 4);
            assertThat(claimed1).hasSize(1);
            cluster.transport.completeWithEvents(new ExecutionCompletion(
                    claimed1.get(0).id(), "node-1", 1, JobExecutionStatus.SUCCEEDED, t0 + 100L, "ok", null, null, null));

            // 父实例仍在活跃热表期间，即使已完成子实例远超保留阈值，Retention 清理也绝不可误删该子实例
            int deletedWhileParentActive = cluster.retentionStore.deleteExpiredTerminalExecutions(t0 + 100_000_000L, 100);
            assertThat(deletedWhileParentActive).isZero();
            assertThat(scheduler.client().findExecution(claimed1.get(0).id())).isPresent();

            // 待 node-2 子实例完成、父汇总原子收口离开热表后，父子终态记录方可被正常清理
            var claimed2 = cluster.transport.claimBatch("node-2", "cache", List.of("cache-refresh"), t0 + 200L, t0 + 5_200L, 4);
            assertThat(claimed2).hasSize(1);
            cluster.transport.completeWithEvents(new ExecutionCompletion(
                    claimed2.get(0).id(), "node-2", 1, JobExecutionStatus.SUCCEEDED, t0 + 300L, "ok", null, null, null));
            assertThat(scheduler.client().isExecutionActive(parent.id())).isFalse();

            int deletedAfterSettlement = cluster.retentionStore.deleteExpiredTerminalExecutions(t0 + 100_000_000L, 100);
            assertThat(deletedAfterSettlement).isEqualTo(3);
            assertThat(scheduler.client().findExecution(parent.id())).isEmpty();
            assertThat(scheduler.client().findChildExecutions(parent.id())).isEmpty();
        } finally {
            scheduler.close();
        }
    }

    private static int countDemoOrders(TestCluster cluster) throws Exception {
        Connection conn = cluster.provider.getConnection();
        try (PreparedStatement ps = conn.prepareStatement("SELECT COUNT(*) FROM demo_bc_orders");
             ResultSet rs = ps.executeQuery()) {
            return rs.next() ? rs.getInt(1) : 0;
        } finally {
            cluster.provider.releaseConnection(conn);
        }
    }

    private static void awaitCondition(BooleanSupplier condition, long timeoutMs) throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            Thread.sleep(20L);
        }
        assertThat(condition.getAsBoolean()).as("等待异步广播状态收敛超时").isTrue();
    }

    private static final class TestCluster {
        final MutableClock clock;
        final ThreadBoundConnectionProvider provider;
        final SqlDialect dialect = new H2Dialect();
        final JobJsonCodec jsonCodec = new DefaultJobJsonCodec();
        final InMemoryScheduleWakeupNotifier wakeupNotifier = new InMemoryScheduleWakeupNotifier();
        final JdbcJobDefinitionStore definitionStore;
        final JdbcJobExecutionStore executionStore;
        final JdbcJobLogStore logStore;
        final JdbcWorkerNodeStore workerNodeStore;
        final JdbcRetentionStore retentionStore;
        final DirectJdbcTransport transport;
        final CopyOnWriteArrayList<ExecutionEvent> events = new CopyOnWriteArrayList<>();

        private TestCluster(MutableClock clock, ThreadBoundConnectionProvider provider) {
            this.clock = clock;
            this.provider = provider;
            this.definitionStore = new JdbcJobDefinitionStore(provider, dialect, jsonCodec, clock);
            this.executionStore = new JdbcJobExecutionStore(provider, dialect, jsonCodec, clock);
            this.logStore = new JdbcJobLogStore(provider, dialect);
            this.workerNodeStore = new JdbcWorkerNodeStore(provider, jsonCodec);
            this.retentionStore = new JdbcRetentionStore(provider, dialect);
            this.transport = new DirectJdbcTransport(provider, dialect, logStore, jsonCodec, clock);
        }

        static TestCluster create() {
            JdbcDataSource ds = new JdbcDataSource();
            ds.setURL("jdbc:h2:mem:broadcast_it_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
            ds.setUser("sa");
            ds.setPassword("");
            MutableClock clock = new MutableClock(1_767_000_000_000L);
            ThreadBoundConnectionProvider provider = new ThreadBoundConnectionProvider(ds);
            new JdbcSchemaMigrator(provider, new H2Dialect(), clock, new SchemaMigrationConfig(true)).migrate();
            return new TestCluster(clock, provider);
        }

        void registerNode(String nodeId, String group, Set<NodeRole> roles, List<String> handlers) {
            long now = clock.millis();
            transport.registerNodeHeartbeat(new WorkerNodeHeartbeat(
                    nodeId, group, "host-" + nodeId, "127.0.0.1",
                    NodeRole.toMask(roles), handlers, 4, 0, now, now
            ));
        }

        JobEngine createSchedulerOnlyEngine(String nodeId) {
            JobEngineConfig cfg = JobEngineConfig.builder()
                    .nodeId(nodeId)
                    .schedulerEnabled(true)
                    .workerEnabled(false)
                    .consoleEnabled(false)
                    .retentionEnabled(false)
                    .build();
            return JobEngine.builder()
                    .clock(clock)
                    .config(cfg)
                    .definitionStore(definitionStore)
                    .executionStore(executionStore)
                    .workerNodeStore(workerNodeStore)
                    .executionTransport(transport)
                    .wakeupNotifier(wakeupNotifier)
                    .transactionHookRegistry(provider)
                    .logStore(logStore)
                    .eventSink(events::add)
                    .jsonCodec(jsonCodec)
                    .build();
        }

        JobEngine createWorkerEngine(String nodeId, String workerGroup, String handlerName, ThrowingHandlerBody body) {
            JobEngineConfig cfg = JobEngineConfig.builder()
                    .nodeId(nodeId)
                    .workerGroup(workerGroup)
                    .schedulerEnabled(false)
                    .workerEnabled(true)
                    .consoleEnabled(false)
                    .retentionEnabled(false)
                    .pollMinBackoff(Duration.ofMillis(15))
                    .pollMaxBackoff(Duration.ofMillis(40))
                    .heartbeatInterval(Duration.ofSeconds(60))
                    .build();
            return JobEngine.builder()
                    .clock(clock)
                    .config(cfg)
                    .registerHandler(new SimpleJobHandler() {
                        @Override
                        public String name() {
                            return handlerName;
                        }

                        @Override
                        public boolean autoRegisterDefinition() {
                            return false;
                        }

                        @Override
                        public JobResult execute(JobContext context) throws Exception {
                            return body.run(context);
                        }
                    })
                    .definitionStore(definitionStore)
                    .executionStore(executionStore)
                    .workerNodeStore(workerNodeStore)
                    .executionTransport(transport)
                    .wakeupNotifier(wakeupNotifier)
                    .transactionHookRegistry(provider)
                    .logStore(logStore)
                    .eventSink(events::add)
                    .jsonCodec(jsonCodec)
                    .build();
        }
    }

    @FunctionalInterface
    private interface ThrowingHandlerBody {
        JobResult run(JobContext context) throws Exception;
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
