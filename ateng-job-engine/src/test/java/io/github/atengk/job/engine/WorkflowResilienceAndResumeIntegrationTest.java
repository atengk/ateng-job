package io.github.atengk.job.engine;

import io.github.atengk.job.core.client.JobClient;
import io.github.atengk.job.core.client.WorkflowClient;
import io.github.atengk.job.core.exception.JobConflictException;
import io.github.atengk.job.core.exception.JobValidationException;
import io.github.atengk.job.core.handler.JobContext;
import io.github.atengk.job.core.handler.JobHandler;
import io.github.atengk.job.core.handler.ShardReduceContext;
import io.github.atengk.job.core.handler.ShardTaskContext;
import io.github.atengk.job.core.handler.SimpleShardingJobHandler;
import io.github.atengk.job.core.model.CancelResult;
import io.github.atengk.job.core.model.CreateWorkflowDefinitionRequest;
import io.github.atengk.job.core.model.ExecutionEvent;
import io.github.atengk.job.core.model.ExecutionEventType;
import io.github.atengk.job.core.model.ExecutionMode;
import io.github.atengk.job.core.model.JobDefinition;
import io.github.atengk.job.core.model.JobResult;
import io.github.atengk.job.core.model.OverlappingPolicy;
import io.github.atengk.job.core.model.ResumeWorkflowRequest;
import io.github.atengk.job.core.model.RetentionCleanupResult;
import io.github.atengk.job.core.model.TriggerSource;
import io.github.atengk.job.core.model.TriggerWorkflowRequest;
import io.github.atengk.job.core.model.UpdateWorkflowDefinitionRequest;
import io.github.atengk.job.core.model.WorkflowDag;
import io.github.atengk.job.core.model.WorkflowDagNode;
import io.github.atengk.job.core.model.WorkflowDefinition;
import io.github.atengk.job.core.model.WorkflowFailurePolicy;
import io.github.atengk.job.core.model.WorkflowNodeRun;
import io.github.atengk.job.core.model.WorkflowNodeRunStatus;
import io.github.atengk.job.core.model.WorkflowRun;
import io.github.atengk.job.core.model.WorkflowRunDetail;
import io.github.atengk.job.core.model.WorkflowRunStatus;
import io.github.atengk.job.core.spi.DefaultJobJsonCodec;
import io.github.atengk.job.core.spi.InMemoryScheduleWakeupNotifier;
import io.github.atengk.job.core.spi.JobJsonCodec;
import io.github.atengk.job.core.spi.ThreadBoundConnectionProvider;
import io.github.atengk.job.storage.jdbc.dialect.DialectDetector;
import io.github.atengk.job.storage.jdbc.dialect.SqlDialect;
import io.github.atengk.job.storage.jdbc.migration.JdbcSchemaMigrator;
import io.github.atengk.job.storage.jdbc.migration.SchemaMigrationConfig;
import io.github.atengk.job.storage.jdbc.repository.JdbcDefinitionRevisionStore;
import io.github.atengk.job.storage.jdbc.repository.JdbcExclusionCalendarStore;
import io.github.atengk.job.storage.jdbc.repository.JdbcJobDefinitionStore;
import io.github.atengk.job.storage.jdbc.repository.JdbcJobExecutionStore;
import io.github.atengk.job.storage.jdbc.repository.JdbcJobLogStore;
import io.github.atengk.job.storage.jdbc.repository.JdbcRetentionStore;
import io.github.atengk.job.storage.jdbc.repository.JdbcWorkerNodeStore;
import io.github.atengk.job.storage.jdbc.repository.JdbcWorkflowDefinitionStore;
import io.github.atengk.job.storage.jdbc.repository.JdbcWorkflowRevisionStore;
import io.github.atengk.job.storage.jdbc.repository.JdbcWorkflowRunStore;
import io.github.atengk.job.storage.jdbc.transport.DirectJdbcTransport;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 接缝 1 可控 {@link Clock} 下的 {@link WorkflowRun} 生产韧性端到端集成测试：
 * 覆盖 {@code FAIL_FAST} 级联取消、{@code WAIT_ACTIVE} 并行分支自然收口、{@code continueOnFailure} 容错推进、
 * 人工中止排队/运行中工作流（含 {@code DynamicSharding} 子执行级联）、不可变派生「断点续跑」（失败点续跑、
 * 上游子图重跑、全局入参覆写与多级连续续跑）。
 *
 * @author Ateng
 * @since 2026-12-30
 */
class WorkflowResilienceAndResumeIntegrationTest {

    private final JobJsonCodec jsonCodec = new DefaultJobJsonCodec();

    @Test
    void failFastCascadesCancelToInFlightTaskAndWaitingDelayWithoutLeakingQuota() throws Exception {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-30T10:00:00Z"));
        TestCluster cluster = createCluster(clock);
        List<ExecutionEvent> events = new CopyOnWriteArrayList<>();

        CountDownLatch slowStarted = new CountDownLatch(1);
        CountDownLatch releaseFailNode = new CountDownLatch(1);
        AtomicBoolean slowSawCancel = new AtomicBoolean(false);
        AtomicInteger afterDelayCalls = new AtomicInteger(0);

        JobEngine engine = buildNode(cluster, "wf-ff-node", "default", true, true, 6, events, List.of(
                handler("ff-slow", "default", (ctx, p) -> {
                    slowStarted.countDown();
                    long deadline = System.currentTimeMillis() + 8_000L;
                    while (System.currentTimeMillis() < deadline) {
                        if (ctx.isCancelled()) {
                            slowSawCancel.set(true);
                            return JobResult.failed("CANCELLED_BY_WF", "收到工作流 FAIL_FAST 级联取消信号");
                        }
                        Thread.sleep(20);
                    }
                    return JobResult.ok("too late");
                }),
                handler("ff-fail", "default", (ctx, p) -> {
                    assertThat(releaseFailNode.await(5, TimeUnit.SECONDS)).isTrue();
                    return JobResult.failed("CORE_BIZ_ERR", "核心对账失败");
                }),
                handler("ff-after-delay", "default", (ctx, p) -> {
                    afterDelayCalls.incrementAndGet();
                    return JobResult.ok();
                })
        ));

        try (engine) {
            engine.start();
            WorkflowClient wfClient = engine.workflowClient();

            WorkflowDag dag = WorkflowDag.builder()
                    .addNode(WorkflowDagNode.task("slow", "ff-slow"))
                    .addNode(WorkflowDagNode.task("boom", "ff-fail"))
                    .addNode(WorkflowDagNode.delay("pause", 30_000L))
                    .addNode(WorkflowDagNode.task("afterDelay", "ff-after-delay"))
                    .addEdge("pause", "afterDelay")
                    .build();

            wfClient.createWorkflow(CreateWorkflowDefinitionRequest.builder("wf-fail-fast")
                    .displayName("FAIL_FAST 级联取消测试")
                    .dag(dag)
                    .manual()
                    .failurePolicy(WorkflowFailurePolicy.FAIL_FAST)
                    .build());

            String runId = wfClient.triggerWorkflow("wf-fail-fast");
            assertThat(slowStarted.await(5, TimeUnit.SECONDS)).isTrue();
            // 确认 pause 已进入 WAITING_DELAY 后再释放 boom 触发硬失败
            assertEventually(() -> nodeMap(wfClient, runId).get("pause").status() == WorkflowNodeRunStatus.WAITING_DELAY, 5_000);
            releaseFailNode.countDown();

            // 持续心跳投递协作取消信号，等待工作流收口为 FAILED
            assertEventually(() -> {
                engine.sendExecutionHeartbeatOnce();
                return wfClient.findWorkflowRun(runId)
                        .map(r -> r.status().isTerminal())
                        .orElse(false);
            }, 8_000);

            WorkflowRunDetail detail = wfClient.findWorkflowRunDetail(runId).orElseThrow();
            Map<String, WorkflowNodeRun> nodes = toMap(detail.nodes());
            assertThat(detail.run().status()).isEqualTo(WorkflowRunStatus.FAILED);
            assertThat(detail.run().errorCode()).isEqualTo("CORE_BIZ_ERR");
            assertThat(slowSawCancel.get()).isTrue();
            assertThat(nodes.get("boom").status()).isEqualTo(WorkflowNodeRunStatus.FAILED);
            assertThat(nodes.get("slow").status()).isEqualTo(WorkflowNodeRunStatus.CANCELLED);
            assertThat(nodes.get("pause").status()).isEqualTo(WorkflowNodeRunStatus.CANCELLED);
            assertThat(nodes.get("afterDelay").status()).isEqualTo(WorkflowNodeRunStatus.PENDING);
            assertThat(afterDelayCalls.get()).isZero();

            // 严控热表残留与 running_count 归零
            assertThat(countActiveExecutions(cluster)).isZero();
            assertThat(wfClient.findWorkflow("wf-fail-fast").orElseThrow().runningCount()).isZero();
            assertThat(engine.definitionStore().reconcileRunningCounts()).isZero();
            assertThat(engine.workflowRunStore().reconcileRunningCounts()).isZero();
            assertThat(events).extracting(ExecutionEvent::type)
                    .contains(ExecutionEventType.WORKFLOW_STARTED, ExecutionEventType.WORKFLOW_FAILED);
        }
    }

    @Test
    void waitActiveAllowsIndependentBranchToFinishAndContinueOnFailureSucceeds() throws Exception {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-30T11:00:00Z"));
        TestCluster cluster = createCluster(clock);
        List<ExecutionEvent> events = new CopyOnWriteArrayList<>();

        CountDownLatch slowStarted = new CountDownLatch(1);
        CountDownLatch releaseSlow = new CountDownLatch(1);
        AtomicBoolean slowSawCancel = new AtomicBoolean(false);
        AtomicInteger followUpCalls = new AtomicInteger(0);
        AtomicInteger blockedCalls = new AtomicInteger(0);
        AtomicInteger afterSoftFailCalls = new AtomicInteger(0);

        JobEngine engine = buildNode(cluster, "wf-wa-node", "default", true, true, 6, events, List.of(
                handler("wa-fail", "default", (ctx, p) -> JobResult.failed("LEFT_ERR", "左支失败")),
                handler("wa-blocked", "default", (ctx, p) -> {
                    blockedCalls.incrementAndGet();
                    return JobResult.ok();
                }),
                handler("wa-slow", "default", (ctx, p) -> {
                    slowStarted.countDown();
                    assertThat(releaseSlow.await(5, TimeUnit.SECONDS)).isTrue();
                    if (ctx.isCancelled()) {
                        slowSawCancel.set(true);
                    }
                    return JobResult.ok("slow done", "{\"v\":1}");
                }),
                handler("wa-followup", "default", (ctx, p) -> {
                    followUpCalls.incrementAndGet();
                    return JobResult.ok("followup done");
                }),
                handler("cof-soft", "default", (ctx, p) -> JobResult.failed("SOFT_ERR", "可忽略失败")),
                handler("cof-next", "default", (ctx, p) -> {
                    afterSoftFailCalls.incrementAndGet();
                    return JobResult.ok("after soft ok");
                })
        ));

        try (engine) {
            engine.start();
            WorkflowClient wfClient = engine.workflowClient();

            // 场景 1：WAIT_ACTIVE 允许无依赖并行分支 slow -> followup 完整跑完再收口 FAILED
            WorkflowDag waitActiveDag = WorkflowDag.builder()
                    .addNode(WorkflowDagNode.task("leftFail", "wa-fail"))
                    .addNode(WorkflowDagNode.task("leftBlocked", "wa-blocked"))
                    .addNode(WorkflowDagNode.task("rightSlow", "wa-slow"))
                    .addNode(WorkflowDagNode.task("rightFollowup", "wa-followup"))
                    .addEdge("leftFail", "leftBlocked")
                    .addEdge("rightSlow", "rightFollowup")
                    .build();
            wfClient.createWorkflow(CreateWorkflowDefinitionRequest.builder("wf-wait-active")
                    .dag(waitActiveDag)
                    .manual()
                    .failurePolicy(WorkflowFailurePolicy.WAIT_ACTIVE)
                    .build());

            String waRunId = wfClient.triggerWorkflow("wf-wait-active");
            assertThat(slowStarted.await(5, TimeUnit.SECONDS)).isTrue();
            assertEventually(() -> nodeMap(wfClient, waRunId).get("leftFail").status() == WorkflowNodeRunStatus.FAILED, 5_000);
            // 左支失败后主动心跳，验证 WAIT_ACTIVE 绝不向 rightSlow 下发取消信号且工作流仍保持 RUNNING
            engine.sendExecutionHeartbeatOnce();
            assertThat(wfClient.findWorkflowRun(waRunId).orElseThrow().status()).isEqualTo(WorkflowRunStatus.RUNNING);

            releaseSlow.countDown();
            assertEventually(() -> wfClient.findWorkflowRun(waRunId)
                    .map(r -> r.status().isTerminal()).orElse(false), 8_000);

            WorkflowRunDetail waDetail = wfClient.findWorkflowRunDetail(waRunId).orElseThrow();
            Map<String, WorkflowNodeRun> waNodes = toMap(waDetail.nodes());
            assertThat(waDetail.run().status()).isEqualTo(WorkflowRunStatus.FAILED);
            assertThat(waDetail.run().errorCode()).isEqualTo("LEFT_ERR");
            assertThat(slowSawCancel.get()).isFalse();
            assertThat(followUpCalls.get()).isEqualTo(1);
            assertThat(blockedCalls.get()).isZero();
            assertThat(waNodes.get("rightSlow").status()).isEqualTo(WorkflowNodeRunStatus.SUCCEEDED);
            assertThat(waNodes.get("rightFollowup").status()).isEqualTo(WorkflowNodeRunStatus.SUCCEEDED);
            assertThat(waNodes.get("leftBlocked").status()).isEqualTo(WorkflowNodeRunStatus.PENDING);

            // 场景 2：节点级 continueOnFailure = true 容错推进下游，工作流最终 SUCCEEDED
            WorkflowDag cofDag = WorkflowDag.builder()
                    .addNode(WorkflowDagNode.taskBuilder("soft", "cof-soft").continueOnFailure(true).build())
                    .addNode(WorkflowDagNode.task("next", "cof-next"))
                    .addEdge("soft", "next")
                    .build();
            wfClient.createWorkflow(CreateWorkflowDefinitionRequest.builder("wf-cof")
                    .dag(cofDag)
                    .manual()
                    .failurePolicy(WorkflowFailurePolicy.FAIL_FAST)
                    .build());

            String cofRunId = wfClient.triggerWorkflow("wf-cof");
            assertEventually(() -> wfClient.findWorkflowRun(cofRunId)
                    .map(r -> r.status().isTerminal()).orElse(false), 5_000);
            WorkflowRunDetail cofDetail = wfClient.findWorkflowRunDetail(cofRunId).orElseThrow();
            assertThat(cofDetail.run().status()).isEqualTo(WorkflowRunStatus.SUCCEEDED);
            assertThat(toMap(cofDetail.nodes()).get("soft").status()).isEqualTo(WorkflowNodeRunStatus.FAILED);
            assertThat(toMap(cofDetail.nodes()).get("next").status()).isEqualTo(WorkflowNodeRunStatus.SUCCEEDED);
            assertThat(afterSoftFailCalls.get()).isEqualTo(1);

            assertThat(countActiveExecutions(cluster)).isZero();
            assertThat(wfClient.findWorkflow("wf-wait-active").orElseThrow().runningCount()).isZero();
            assertThat(wfClient.findWorkflow("wf-cof").orElseThrow().runningCount()).isZero();
        }
    }

    @Test
    void manualCancelCancelsQueuedAndRunningWorkflowRunsIncludingShardingChildren() throws Exception {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-30T12:00:00Z"));
        TestCluster cluster = createCluster(clock);
        List<ExecutionEvent> events = new CopyOnWriteArrayList<>();

        CountDownLatch taskStarted = new CountDownLatch(1);
        CountDownLatch shardStarted = new CountDownLatch(1);
        AtomicBoolean taskSawCancel = new AtomicBoolean(false);
        AtomicBoolean shardSawCancel = new AtomicBoolean(false);

        SimpleShardingJobHandler<Integer> cancellableSharding = new SimpleShardingJobHandler<>() {
            @Override
            public String name() {
                return "cancel-shard-job";
            }

            @Override
            public Class<Integer> shardType() {
                return Integer.class;
            }

            @Override
            public boolean reduceEnabled() {
                return false;
            }

            @Override
            public List<Integer> map(JobContext context) {
                return List.of(1, 2);
            }

            @Override
            public JobResult process(ShardTaskContext<Integer> context) throws Exception {
                shardStarted.countDown();
                long deadline = System.currentTimeMillis() + 8_000L;
                while (System.currentTimeMillis() < deadline) {
                    if (context.isCancelled()) {
                        shardSawCancel.set(true);
                        return JobResult.failed("SHARD_CANCELLED", "分片响应工作流取消");
                    }
                    Thread.sleep(20);
                }
                return JobResult.ok();
            }

            @Override
            public JobResult reduce(ShardReduceContext context) {
                return JobResult.ok();
            }
        };

        JobEngine engine = buildNode(cluster, "wf-cancel-node", "default", true, true, 8, events, List.of(
                handler("cancel-slow-task", "default", (ctx, p) -> {
                    taskStarted.countDown();
                    long deadline = System.currentTimeMillis() + 8_000L;
                    while (System.currentTimeMillis() < deadline) {
                        if (ctx.isCancelled()) {
                            taskSawCancel.set(true);
                            return JobResult.failed("TASK_CANCELLED", "任务响应取消");
                        }
                        Thread.sleep(20);
                    }
                    return JobResult.ok();
                }),
                cancellableSharding
        ));

        try (engine) {
            engine.start();
            WorkflowClient wfClient = engine.workflowClient();

            WorkflowDag dag = WorkflowDag.builder()
                    .addNode(WorkflowDagNode.task("slowTask", "cancel-slow-task"))
                    .addNode(WorkflowDagNode.task("shardStep", "cancel-shard-job"))
                    .addNode(WorkflowDagNode.delay("waitStep", 60_000L))
                    .build();
            wfClient.createWorkflow(CreateWorkflowDefinitionRequest.builder("wf-cancellable")
                    .dag(dag)
                    .manual()
                    .build());

            // 1. 延迟排队态 PENDING Run 通过 bizKey 立即取消，释放活跃 bizKey 且不误扣 running_count
            String pendingRunId = wfClient.triggerWorkflow(TriggerWorkflowRequest.builder("wf-cancellable")
                    .delay(Duration.ofMinutes(10))
                    .bizKey("cancel-biz-1")
                    .build());
            assertThat(wfClient.cancelWorkflowRunByBizKey("wf-cancellable", "cancel-biz-1"))
                    .isEqualTo(CancelResult.CANCELLED_IMMEDIATELY);
            assertThat(wfClient.findWorkflowRun(pendingRunId).orElseThrow().status())
                    .isEqualTo(WorkflowRunStatus.CANCELLED);
            assertThat(wfClient.cancelWorkflowRun(pendingRunId)).isEqualTo(CancelResult.NOT_FOUND);
            assertThat(wfClient.findWorkflow("wf-cancellable").orElseThrow().runningCount()).isZero();

            // 2. 运行态 RUNNING Run（同 bizKey 复用验证）人工取消，级联取消普通任务、DELAY 与动态切片父子
            String runningRunId = wfClient.triggerWorkflow(TriggerWorkflowRequest.builder("wf-cancellable")
                    .bizKey("cancel-biz-1")
                    .build());
            assertThat(taskStarted.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(shardStarted.await(5, TimeUnit.SECONDS)).isTrue();
            assertEventually(() -> nodeMap(wfClient, runningRunId).get("waitStep").status()
                    == WorkflowNodeRunStatus.WAITING_DELAY, 5_000);

            CancelResult cancelResult = wfClient.cancelWorkflowRun(runningRunId);
            assertThat(cancelResult).isEqualTo(CancelResult.CANCEL_REQUESTED);

            assertEventually(() -> {
                engine.sendExecutionHeartbeatOnce();
                return wfClient.findWorkflowRun(runningRunId)
                        .map(r -> r.status().isTerminal()).orElse(false);
            }, 8_000);

            WorkflowRunDetail detail = wfClient.findWorkflowRunDetail(runningRunId).orElseThrow();
            Map<String, WorkflowNodeRun> nodes = toMap(detail.nodes());
            assertThat(detail.run().status()).isEqualTo(WorkflowRunStatus.CANCELLED);
            assertThat(taskSawCancel.get()).isTrue();
            assertThat(shardSawCancel.get()).isTrue();
            assertThat(nodes.get("slowTask").status()).isEqualTo(WorkflowNodeRunStatus.CANCELLED);
            assertThat(nodes.get("shardStep").status()).isEqualTo(WorkflowNodeRunStatus.CANCELLED);
            assertThat(nodes.get("waitStep").status()).isEqualTo(WorkflowNodeRunStatus.CANCELLED);

            assertThat(countActiveExecutions(cluster)).isZero();
            assertThat(wfClient.findWorkflow("wf-cancellable").orElseThrow().runningCount()).isZero();
            assertThat(engine.definitionStore().reconcileRunningCounts()).isZero();
            assertThat(events).filteredOn(e -> e.type() == ExecutionEventType.WORKFLOW_CANCELLED).hasSize(2);
        }
    }

    @Test
    void resumeWorkflowRunCoversDefaultFailurePointSubgraphRerunAndInputOverrideImmutably() throws Exception {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-30T13:00:00Z"));
        TestCluster cluster = createCluster(clock);
        List<ExecutionEvent> events = new CopyOnWriteArrayList<>();

        AtomicInteger aCalls = new AtomicInteger(0);
        AtomicInteger bCalls = new AtomicInteger(0);
        AtomicInteger cCalls = new AtomicInteger(0);
        AtomicInteger dCalls = new AtomicInteger(0);
        AtomicInteger sideCalls = new AtomicInteger(0);
        AtomicBoolean failC = new AtomicBoolean(true);
        AtomicBoolean failD = new AtomicBoolean(false);
        AtomicReference<Map<String, Object>> lastBParams = new AtomicReference<>();
        AtomicReference<Map<String, Object>> lastCParams = new AtomicReference<>();
        AtomicReference<Map<String, Object>> lastDParams = new AtomicReference<>();

        JobEngine engine = buildNode(cluster, "wf-resume-node", "default", true, true, 6, events, List.of(
                handler("res-a", "default", (ctx, p) -> {
                    aCalls.incrementAndGet();
                    return JobResult.ok("a ok", "{\"seed\":10}");
                }),
                handler("res-b", "default", (ctx, p) -> {
                    int n = bCalls.incrementAndGet();
                    lastBParams.set(p);
                    String env = p != null && p.get("env") != null ? String.valueOf(p.get("env")) : "none";
                    return JobResult.ok("b ok", "{\"bRun\":" + n + ",\"env\":\"" + env + "\"}");
                }),
                handler("res-side", "default", (ctx, p) -> {
                    sideCalls.incrementAndGet();
                    return JobResult.ok("side ok", "{\"tag\":\"gold\"}");
                }),
                handler("res-c", "default", (ctx, p) -> {
                    cCalls.incrementAndGet();
                    lastCParams.set(p);
                    if (failC.get()) {
                        return JobResult.failed("C_TRANSIENT", "下游接口暂不可用");
                    }
                    return JobResult.ok("c ok", "{\"cVal\":30}");
                }),
                handler("res-d", "default", (ctx, p) -> {
                    dCalls.incrementAndGet();
                    lastDParams.set(p);
                    if (failD.get()) {
                        return JobResult.failed("D_ERR", "最终归档失败");
                    }
                    return JobResult.ok("d ok", "{\"done\":true}");
                })
        ));

        try (engine) {
            engine.start();
            WorkflowClient wfClient = engine.workflowClient();
            JobClient jobClient = engine.client();

            // 拓扑：a -> b -> c -> d，且并行 a -> side -> d
            WorkflowDag dag = WorkflowDag.builder()
                    .addNode(WorkflowDagNode.task("a", "res-a"))
                    .addNode(WorkflowDagNode.taskBuilder("b", "res-b")
                            .paramsTemplate("{\"seed\":\"${$.nodes.a.output.seed}\",\"env\":\"${$.workflow.input.env}\"}")
                            .build())
                    .addNode(WorkflowDagNode.task("side", "res-side"))
                    .addNode(WorkflowDagNode.taskBuilder("c", "res-c")
                            .paramsTemplate("{\"seed\":\"${$.nodes.a.output.seed}\",\"bRun\":\"${$.nodes.b.output.bRun}\",\"env\":\"${$.workflow.input.env}\"}")
                            .build())
                    .addNode(WorkflowDagNode.taskBuilder("d", "res-d")
                            .paramsTemplate("{\"cVal\":\"${$.nodes.c.output.cVal}\",\"tag\":\"${$.nodes.side.output.tag}\",\"env\":\"${$.workflow.input.env}\"}")
                            .build())
                    .addEdge("a", "b")
                    .addEdge("a", "side")
                    .addEdge("b", "c")
                    .addEdge("c", "d")
                    .addEdge("side", "d")
                    .build();

            wfClient.createWorkflow(CreateWorkflowDefinitionRequest.builder("wf-resumable")
                    .dag(dag)
                    .manual()
                    .failurePolicy(WorkflowFailurePolicy.WAIT_ACTIVE)
                    .build());

            // 1. 首次运行 R1（WAIT_ACTIVE 确保 a/b/side 全成功，c 失败，d 未执行）
            String r1Id = wfClient.triggerWorkflow("wf-resumable", Map.of("env", "prod"));
            assertEventually(() -> wfClient.findWorkflowRun(r1Id)
                    .map(r -> r.status().isTerminal()).orElse(false), 6_000);
            WorkflowRunDetail r1Before = wfClient.findWorkflowRunDetail(r1Id).orElseThrow();
            Map<String, WorkflowNodeRun> r1NodesBefore = toMap(r1Before.nodes());
            assertThat(r1Before.run().status()).isEqualTo(WorkflowRunStatus.FAILED);
            assertThat(aCalls.get()).isEqualTo(1);
            assertThat(bCalls.get()).isEqualTo(1);
            assertThat(sideCalls.get()).isEqualTo(1);
            assertThat(cCalls.get()).isEqualTo(1);
            assertThat(dCalls.get()).isZero();
            String origExecA = r1NodesBefore.get("a").executionId();
            String origExecB = r1NodesBefore.get("b").executionId();
            String origExecSide = r1NodesBefore.get("side").executionId();

            // 2. 场景 A：默认失败点断点续跑 R2（不覆写 input，不指定 fromNodeIds）
            failC.set(false);
            WorkflowRun r2Created = wfClient.resumeWorkflowRun(r1Id);
            assertThat(r2Created.id()).isNotEqualTo(r1Id);
            assertThat(r2Created.resumedFromRunId()).isEqualTo(r1Id);
            assertThat(r2Created.triggerSource()).isEqualTo(TriggerSource.RERUN);

            assertEventually(() -> wfClient.findWorkflowRun(r2Created.id())
                    .map(r -> r.status().isTerminal()).orElse(false), 6_000);
            WorkflowRunDetail r2Detail = wfClient.findWorkflowRunDetail(r2Created.id()).orElseThrow();
            Map<String, WorkflowNodeRun> r2Nodes = toMap(r2Detail.nodes());
            assertThat(r2Detail.run().status()).isEqualTo(WorkflowRunStatus.SUCCEEDED);
            // a/b/side 零重复执行且记录 reusedFromExecutionId，c/d 获得完整上下文
            assertThat(aCalls.get()).isEqualTo(1);
            assertThat(bCalls.get()).isEqualTo(1);
            assertThat(sideCalls.get()).isEqualTo(1);
            assertThat(cCalls.get()).isEqualTo(2);
            assertThat(dCalls.get()).isEqualTo(1);
            assertThat(r2Nodes.get("a").executionId()).isNull();
            assertThat(r2Nodes.get("a").reusedFromExecutionId()).isEqualTo(origExecA);
            assertThat(r2Nodes.get("b").reusedFromExecutionId()).isEqualTo(origExecB);
            assertThat(r2Nodes.get("side").reusedFromExecutionId()).isEqualTo(origExecSide);
            assertThat(((Number) lastCParams.get().get("seed")).intValue()).isEqualTo(10);
            assertThat(((Number) lastCParams.get().get("bRun")).intValue()).isEqualTo(1);
            assertThat(lastCParams.get().get("env")).isEqualTo("prod");
            assertThat(((Number) lastDParams.get().get("cVal")).intValue()).isEqualTo(30);
            assertThat(lastDParams.get().get("tag")).isEqualTo("gold");
            assertThat(lastDParams.get().get("env")).isEqualTo("prod");

            // 已 SUCCEEDED 的 R2 禁止续跑（409 WORKFLOW_NOT_RESUMABLE）
            assertThatThrownBy(() -> wfClient.resumeWorkflowRun(r2Created.id()))
                    .isInstanceOf(JobConflictException.class)
                    .satisfies(ex -> assertThat(((JobConflictException) ex).errorCode())
                            .isEqualTo(JobConflictException.CODE_WORKFLOW_NOT_RESUMABLE));

            // 3. 场景 B：指定上游成功节点 b 子图重跑 + 覆写全局 input 派生 R3
            WorkflowRun r3Created = wfClient.resumeWorkflowRun(ResumeWorkflowRequest.builder(r1Id)
                    .fromNodeId("b")
                    .input(Map.of("env", "staging"))
                    .triggeredBy("ops-alice")
                    .build());
            assertThat(r3Created.resumedFromRunId()).isEqualTo(r1Id);
            assertThat(r3Created.triggeredBy()).isEqualTo("ops-alice");
            assertEventually(() -> wfClient.findWorkflowRun(r3Created.id())
                    .map(r -> r.status().isTerminal()).orElse(false), 6_000);
            WorkflowRunDetail r3Detail = wfClient.findWorkflowRunDetail(r3Created.id()).orElseThrow();
            Map<String, WorkflowNodeRun> r3Nodes = toMap(r3Detail.nodes());
            assertThat(r3Detail.run().status()).isEqualTo(WorkflowRunStatus.SUCCEEDED);
            // a 与 side 仍零重复执行；b/c/d 重跑且收到覆写的 env=staging 与复用节点 a/side 输出
            assertThat(aCalls.get()).isEqualTo(1);
            assertThat(sideCalls.get()).isEqualTo(1);
            assertThat(bCalls.get()).isEqualTo(2);
            assertThat(cCalls.get()).isEqualTo(3);
            assertThat(dCalls.get()).isEqualTo(2);
            assertThat(r3Nodes.get("a").reusedFromExecutionId()).isEqualTo(origExecA);
            assertThat(r3Nodes.get("side").reusedFromExecutionId()).isEqualTo(origExecSide);
            assertThat(r3Nodes.get("b").reusedFromExecutionId()).isNull();
            assertThat(r3Nodes.get("b").executionId()).isNotNull().isNotEqualTo(origExecB);
            assertThat(lastBParams.get().get("env")).isEqualTo("staging");
            assertThat(((Number) lastCParams.get().get("bRun")).intValue()).isEqualTo(2);
            assertThat(lastCParams.get().get("env")).isEqualTo("staging");
            assertThat(lastDParams.get().get("env")).isEqualTo("staging");
            assertThat(lastDParams.get().get("tag")).isEqualTo("gold");

            // 4. 场景 C：多级连续续跑 R1 -> R4(在 d 失败) -> R5，验证一级复用引用的穿透与 bizKey 冲突拒绝
            failD.set(true);
            WorkflowRun r4 = wfClient.resumeWorkflowRun(ResumeWorkflowRequest.builder(r1Id).build());
            assertEventually(() -> wfClient.findWorkflowRun(r4.id())
                    .map(r -> r.status().isTerminal()).orElse(false), 6_000);
            assertThat(wfClient.findWorkflowRun(r4.id()).orElseThrow().status()).isEqualTo(WorkflowRunStatus.FAILED);

            failD.set(false);
            WorkflowRun r5 = wfClient.resumeWorkflowRun(ResumeWorkflowRequest.builder(r4.id())
                    .delay(Duration.ofMinutes(5))
                    .bizKey("resume-chain-biz")
                    .build());
            // 显式 bizKey 与活跃 r5 冲突时直接抛 BIZ_KEY_CONFLICT，绝不静默复用
            assertThatThrownBy(() -> wfClient.resumeWorkflowRun(ResumeWorkflowRequest.builder(r4.id())
                    .bizKey("resume-chain-biz")
                    .build()))
                    .isInstanceOf(JobConflictException.class)
                    .satisfies(ex -> assertThat(((JobConflictException) ex).errorCode())
                            .isEqualTo(JobConflictException.CODE_BIZ_KEY_CONFLICT));
            // 未知节点 ID 抛 WORKFLOW_NODE_NOT_FOUND
            assertThatThrownBy(() -> wfClient.resumeWorkflowRun(ResumeWorkflowRequest.builder(r4.id())
                    .fromNodeId("non-existent-node")
                    .build()))
                    .isInstanceOf(JobValidationException.class)
                    .satisfies(ex -> assertThat(((JobValidationException) ex).errorCode())
                            .isEqualTo(JobValidationException.CODE_WORKFLOW_NODE_NOT_FOUND));

            clock.advance(Duration.ofMinutes(5));
            engine.advanceWorkflowRun(r5.id());
            assertEventually(() -> wfClient.findWorkflowRun(r5.id())
                    .map(r -> r.status().isTerminal()).orElse(false), 6_000);
            WorkflowRunDetail r5Detail = wfClient.findWorkflowRunDetail(r5.id()).orElseThrow();
            Map<String, WorkflowNodeRun> r5Nodes = toMap(r5Detail.nodes());
            assertThat(r5Detail.run().status()).isEqualTo(WorkflowRunStatus.SUCCEEDED);
            assertThat(r5Detail.run().resumedFromRunId()).isEqualTo(r4.id());
            assertThat(r5Nodes.get("a").reusedFromExecutionId()).isEqualTo(origExecA);
            assertThat(r5Nodes.get("b").reusedFromExecutionId()).isEqualTo(origExecB);
            assertThat(r5Nodes.get("side").reusedFromExecutionId()).isEqualTo(origExecSide);
            assertThat(r5Nodes.get("c").reusedFromExecutionId())
                    .isEqualTo(toMap(wfClient.findWorkflowRunDetail(r4.id()).orElseThrow().nodes()).get("c").executionId());

            // 5. 严苛核验原历史 R1 终态与全部节点快照 100% 不可变
            WorkflowRunDetail r1After = wfClient.findWorkflowRunDetail(r1Id).orElseThrow();
            assertThat(r1After.run()).isEqualTo(r1Before.run());
            assertThat(r1After.nodes()).isEqualTo(r1Before.nodes());
            assertThat(jobClient.findExecution(origExecA)).isPresent();
            assertThat(countActiveExecutions(cluster)).isZero();
            assertThat(wfClient.findWorkflow("wf-resumable").orElseThrow().runningCount()).isZero();
        }
    }

    @Test
    void workflowAggregatedAlertSuppressesUnderlyingDefinitionAlertsAndEmitsAllSixWorkflowEvents() throws Exception {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-30T14:00:00Z"));
        TestCluster cluster = createCluster(clock);
        List<ExecutionEvent> events = new CopyOnWriteArrayList<>();

        AtomicBoolean shouldFailCluster = new AtomicBoolean(true);
        AtomicBoolean shouldFailBroadcast = new AtomicBoolean(true);
        AtomicBoolean shouldFailSharding = new AtomicBoolean(true);

        JobHandler<Map<String, Object>> clusterStep = new JobHandler<>() {
            @Override
            public String name() {
                return "alert-cluster-step";
            }

            @Override
            public int alertFailureThreshold() {
                return 1;
            }

            @Override
            public Class<Map<String, Object>> parameterType() {
                @SuppressWarnings("unchecked")
                Class<Map<String, Object>> type = (Class<Map<String, Object>>) (Class<?>) Map.class;
                return type;
            }

            @Override
            public JobResult execute(JobContext context, Map<String, Object> params) {
                return shouldFailCluster.get()
                        ? JobResult.failed("CLUSTER_FAIL", "子任务集群节点失败")
                        : JobResult.ok("cluster ok");
            }
        };
        JobHandler<Map<String, Object>> broadcastStep = new JobHandler<>() {
            @Override
            public String name() {
                return "alert-broadcast-step";
            }

            @Override
            public ExecutionMode executionMode() {
                return ExecutionMode.BROADCAST;
            }

            @Override
            public int alertFailureThreshold() {
                return 1;
            }

            @Override
            public Class<Map<String, Object>> parameterType() {
                @SuppressWarnings("unchecked")
                Class<Map<String, Object>> type = (Class<Map<String, Object>>) (Class<?>) Map.class;
                return type;
            }

            @Override
            public JobResult execute(JobContext context, Map<String, Object> params) {
                return shouldFailBroadcast.get()
                        ? JobResult.failed("BC_FAIL", "广播子节点失败")
                        : JobResult.ok("bc ok");
            }
        };
        SimpleShardingJobHandler<Integer> shardingStep = new SimpleShardingJobHandler<>() {
            @Override
            public String name() {
                return "alert-sharding-step";
            }

            @Override
            public int alertFailureThreshold() {
                return 1;
            }

            @Override
            public Class<Integer> shardType() {
                return Integer.class;
            }

            @Override
            public boolean reduceEnabled() {
                return false;
            }

            @Override
            public List<Integer> map(JobContext context) {
                return List.of(1);
            }

            @Override
            public JobResult process(ShardTaskContext<Integer> context) {
                return shouldFailSharding.get()
                        ? JobResult.failed("SHARD_FAIL", "分片节点失败")
                        : JobResult.ok("shard ok");
            }

            @Override
            public JobResult reduce(ShardReduceContext context) {
                return JobResult.ok();
            }
        };

        JobEngine engine = buildNode(cluster, "wf-alert-node", "default", true, true, 6, events, List.of(
                clusterStep, broadcastStep, shardingStep
        ));

        try (engine) {
            engine.start();
            engine.sendNodeHeartbeatOnce();
            WorkflowClient wfClient = engine.workflowClient();
            JobClient jobClient = engine.client();

            WorkflowDag dag = WorkflowDag.builder()
                    .addNode(WorkflowDagNode.task("nCluster", "alert-cluster-step"))
                    .addNode(WorkflowDagNode.task("nBroadcast", "alert-broadcast-step"))
                    .addNode(WorkflowDagNode.task("nSharding", "alert-sharding-step"))
                    .addEdge("nCluster", "nBroadcast")
                    .addEdge("nBroadcast", "nSharding")
                    .build();

            wfClient.createWorkflow(CreateWorkflowDefinitionRequest.builder("wf-alert-storm")
                    .dag(dag)
                    .manual()
                    .alertFailureThreshold(2)
                    .alertCooldownMs(60_000L)
                    .build());

            // 第 1 次失败（cluster 失败）：低于阈值 2，不发 WORKFLOW_ALERT_TRIGGERED
            String r1 = wfClient.triggerWorkflow("wf-alert-storm");
            awaitWorkflowTerminal(wfClient, r1);
            assertThat(wfClient.findWorkflow("wf-alert-storm").orElseThrow().consecutiveFailures()).isEqualTo(1);
            assertThat(events).noneMatch(e -> e.type() == ExecutionEventType.WORKFLOW_ALERT_TRIGGERED);

            // 第 2 次失败（broadcast 失败）：达阈值 2，首次触发 WORKFLOW_ALERT_TRIGGERED(consecutiveFailures=2, suppressed=0)
            shouldFailCluster.set(false);
            clock.advance(Duration.ofSeconds(10));
            String r2 = wfClient.triggerWorkflow("wf-alert-storm");
            awaitWorkflowTerminal(wfClient, r2);
            WorkflowDefinition afterR2 = wfClient.findWorkflow("wf-alert-storm").orElseThrow();
            assertThat(afterR2.consecutiveFailures()).isEqualTo(2);
            assertThat(afterR2.lastAlertAt()).isNotNull();
            assertThat(afterR2.suppressedAlertCount()).isZero();
            List<ExecutionEvent> alerts1 = events.stream()
                    .filter(e -> e.type() == ExecutionEventType.WORKFLOW_ALERT_TRIGGERED).toList();
            assertThat(alerts1).hasSize(1);
            assertThat(alerts1.get(0).consecutiveFailures()).isEqualTo(2);
            assertThat(alerts1.get(0).suppressedAlertCount()).isZero();

            // 第 3 次与第 4 次失败（sharding 失败，位于 60s 冷却窗内）：严格抑制，累计 suppressedAlertCount = 2
            shouldFailBroadcast.set(false);
            clock.advance(Duration.ofSeconds(10));
            awaitWorkflowTerminal(wfClient, wfClient.triggerWorkflow("wf-alert-storm"));
            clock.advance(Duration.ofSeconds(10));
            awaitWorkflowTerminal(wfClient, wfClient.triggerWorkflow("wf-alert-storm"));
            WorkflowDefinition afterR4 = wfClient.findWorkflow("wf-alert-storm").orElseThrow();
            assertThat(afterR4.consecutiveFailures()).isEqualTo(4);
            assertThat(afterR4.suppressedAlertCount()).isEqualTo(2);
            assertThat(events).filteredOn(e -> e.type() == ExecutionEventType.WORKFLOW_ALERT_TRIGGERED).hasSize(1);

            // 跨越 60s 冷却窗后第 5 次失败：再次触发 WORKFLOW_ALERT_TRIGGERED(consecutiveFailures=5, suppressed=2) 并清零库表抑制计数
            clock.advance(Duration.ofSeconds(50));
            awaitWorkflowTerminal(wfClient, wfClient.triggerWorkflow("wf-alert-storm"));
            WorkflowDefinition afterR5 = wfClient.findWorkflow("wf-alert-storm").orElseThrow();
            assertThat(afterR5.consecutiveFailures()).isEqualTo(5);
            assertThat(afterR5.suppressedAlertCount()).isZero();
            List<ExecutionEvent> alerts2 = events.stream()
                    .filter(e -> e.type() == ExecutionEventType.WORKFLOW_ALERT_TRIGGERED).toList();
            assertThat(alerts2).hasSize(2);
            assertThat(alerts2.get(1).consecutiveFailures()).isEqualTo(5);
            assertThat(alerts2.get(1).suppressedAlertCount()).isEqualTo(2);

            // 取消 1 次排队 Run：发 WORKFLOW_CANCELLED，但不破坏既有连续失败计数
            String cancelledRunId = wfClient.triggerWorkflow(TriggerWorkflowRequest.builder("wf-alert-storm")
                    .delay(Duration.ofMinutes(5))
                    .build());
            assertThat(wfClient.cancelWorkflowRun(cancelledRunId)).isEqualTo(CancelResult.CANCELLED_IMMEDIATELY);
            assertThat(wfClient.findWorkflow("wf-alert-storm").orElseThrow().consecutiveFailures()).isEqualTo(5);

            // 第 6 次运行成功：清零告警状态并触发 WORKFLOW_ALERT_RECOVERED
            shouldFailSharding.set(false);
            clock.advance(Duration.ofSeconds(5));
            String r6 = wfClient.triggerWorkflow("wf-alert-storm");
            awaitWorkflowTerminal(wfClient, r6);
            WorkflowDefinition afterR6 = wfClient.findWorkflow("wf-alert-storm").orElseThrow();
            assertThat(afterR6.consecutiveFailures()).isZero();
            assertThat(afterR6.lastAlertAt()).isNull();
            assertThat(afterR6.suppressedAlertCount()).isZero();

            // 断言全部 3 个底层 JobDefinition 的连续失败计数均为 0，且全过程零定义级 ALERT_TRIGGERED / ALERT_RECOVERED
            for (String defKey : List.of("alert-cluster-step", "alert-broadcast-step", "alert-sharding-step")) {
                JobDefinition def = jobClient.findDefinition(defKey).orElseThrow();
                assertThat(def.consecutiveFailures()).as("def=%s", defKey).isZero();
                assertThat(def.lastAlertAt()).as("def=%s", defKey).isNull();
            }
            assertThat(events).noneMatch(e -> e.type() == ExecutionEventType.ALERT_TRIGGERED
                    || e.type() == ExecutionEventType.ALERT_RECOVERED);

            // 断言旁路事件通道完整收齐 6 项工作流生命周期与告警事件
            assertThat(events).extracting(ExecutionEvent::type).contains(
                    ExecutionEventType.WORKFLOW_STARTED,
                    ExecutionEventType.WORKFLOW_SUCCEEDED,
                    ExecutionEventType.WORKFLOW_FAILED,
                    ExecutionEventType.WORKFLOW_CANCELLED,
                    ExecutionEventType.WORKFLOW_ALERT_TRIGGERED,
                    ExecutionEventType.WORKFLOW_ALERT_RECOVERED
            );
        }
    }

    @Test
    void retentionCleanerReclaimsExpiredWorkflowRunsNodesAndExcessRevisionsWithoutTouchingRunning() throws Exception {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-01T00:00:00Z"));
        TestCluster cluster = createCluster(clock);
        List<ExecutionEvent> events = new CopyOnWriteArrayList<>();

        JobEngineConfig cfg = JobEngineConfig.builder()
                .nodeId("wf-ret-node")
                .workerGroup("default")
                .schedulerEnabled(true)
                .workerEnabled(true)
                .consoleEnabled(false)
                .retentionEnabled(false)
                .workflowRunRetention(Duration.ofDays(7))
                .workflowRevisionRetentionCount(3)
                .retentionBatchSize(2)
                .retentionBatchPause(Duration.ZERO)
                .maxConcurrency(4)
                .schedulerScanInterval(Duration.ofMillis(40))
                .pollMinBackoff(Duration.ofMillis(15))
                .pollMaxBackoff(Duration.ofMillis(60))
                .build();
        JdbcJobLogStore logStore = new JdbcJobLogStore(cluster.provider(), cluster.dialect());
        JobEngine engine = JobEngine.builder()
                .clock(cluster.clock())
                .config(cfg)
                .definitionStore(new JdbcJobDefinitionStore(cluster.provider(), cluster.dialect(), jsonCodec, cluster.clock()))
                .executionStore(new JdbcJobExecutionStore(cluster.provider(), cluster.dialect(), jsonCodec, cluster.clock()))
                .workerNodeStore(new JdbcWorkerNodeStore(cluster.provider(), jsonCodec))
                .retentionStore(new JdbcRetentionStore(cluster.provider(), cluster.dialect()))
                .calendarStore(new JdbcExclusionCalendarStore(cluster.provider(), cluster.dialect()))
                .definitionRevisionStore(new JdbcDefinitionRevisionStore(cluster.provider(), cluster.dialect()))
                .workflowDefinitionStore(new JdbcWorkflowDefinitionStore(cluster.provider(), cluster.dialect(), jsonCodec))
                .workflowRevisionStore(new JdbcWorkflowRevisionStore(cluster.provider(), cluster.dialect()))
                .workflowRunStore(new JdbcWorkflowRunStore(cluster.provider(), cluster.dialect(), jsonCodec, cluster.clock()))
                .executionTransport(new DirectJdbcTransport(cluster.provider(), cluster.dialect(), logStore, jsonCodec, cluster.clock()))
                .wakeupNotifier(cluster.wakeup())
                .eventSink(events::add)
                .logStore(logStore)
                .jsonCodec(jsonCodec)
                .registerHandler(handler("ret-step", "default", (ctx, p) -> JobResult.ok("done", "{\"ok\":true}")))
                .build();

        try (engine) {
            engine.start();
            WorkflowClient wfClient = engine.workflowClient();

            WorkflowDag fastDag = WorkflowDag.builder()
                    .addNode(WorkflowDagNode.task("s1", "ret-step"))
                    .addNode(WorkflowDagNode.task("s2", "ret-step"))
                    .addEdge("s1", "s2")
                    .build();
            WorkflowDefinition wf = wfClient.createWorkflow(CreateWorkflowDefinitionRequest.builder("wf-retention")
                    .displayName("保留策略工作流 v1")
                    .dag(fastDag)
                    .manual()
                    .overlappingPolicy(OverlappingPolicy.CONCURRENT)
                    .build());

            // 制造 6 条修订版本（v1 CREATE + 5 次 UPDATE => rev 1..6）
            WorkflowDefinition current = wf;
            for (int v = 2; v <= 6; v++) {
                current = wfClient.updateWorkflow(UpdateWorkflowDefinitionRequest.builder("wf-retention", current.version())
                        .displayName("保留策略工作流 v" + v)
                        .reason("升级至 v" + v)
                        .build());
            }
            assertThat(wfClient.listWorkflowRevisions("wf-retention")).hasSize(6);

            // 在 T0 运行 3 条历史终态 Run（各含 2 个节点）
            String old1 = wfClient.triggerWorkflow("wf-retention");
            awaitWorkflowTerminal(wfClient, old1);
            clock.advance(Duration.ofMinutes(1));
            String old2 = wfClient.triggerWorkflow("wf-retention");
            awaitWorkflowTerminal(wfClient, old2);
            clock.advance(Duration.ofMinutes(1));
            String old3 = wfClient.triggerWorkflow("wf-retention");
            awaitWorkflowTerminal(wfClient, old3);

            // 同时在 T0 启动 1 条长挂起 RUNNING Run（DELAY 30 天），确保其跨越 7 天清理窗口时绝对不被清理
            WorkflowDag longDelayDag = WorkflowDag.builder()
                    .addNode(WorkflowDagNode.delay("longWait", Duration.ofDays(30).toMillis()))
                    .addNode(WorkflowDagNode.task("afterLong", "ret-step"))
                    .addEdge("longWait", "afterLong")
                    .build();
            wfClient.createWorkflow(CreateWorkflowDefinitionRequest.builder("wf-long-active")
                    .dag(longDelayDag)
                    .manual()
                    .build());
            String activeRunId = wfClient.triggerWorkflow("wf-long-active");
            assertEventually(() -> wfClient.findWorkflowRun(activeRunId)
                    .map(r -> r.status() == WorkflowRunStatus.RUNNING).orElse(false), 5_000);

            // 推进 6 天写入 1 条未过期的近期终态 Run
            clock.advance(Duration.ofDays(6));
            String freshRunId = wfClient.triggerWorkflow("wf-retention");
            awaitWorkflowTerminal(wfClient, freshRunId);

            // 再推进 2 天（总计 T0 + 8d）：old1/old2/old3 已超 7d 过期，freshRun 仅 2d 未过期，activeRun 仍在 RUNNING
            clock.advance(Duration.ofDays(2));
            RetentionCleanupResult cleanup = engine.runRetentionCleanupOnce();
            assertThat(cleanup.deletedWorkflowRuns()).isEqualTo(3);
            assertThat(cleanup.deletedWorkflowNodeRuns()).isEqualTo(6);
            assertThat(cleanup.deletedWorkflowRevisions()).isEqualTo(3);

            // 核验清理后的精准留存
            assertThat(wfClient.findWorkflowRun(old1)).isEmpty();
            assertThat(wfClient.findWorkflowRun(old2)).isEmpty();
            assertThat(wfClient.findWorkflowRun(old3)).isEmpty();
            assertThat(wfClient.listWorkflowNodeRuns(old1)).isEmpty();
            assertThat(wfClient.findWorkflowRun(freshRunId)).isPresent();
            assertThat(wfClient.listWorkflowNodeRuns(freshRunId)).hasSize(2);
            assertThat(wfClient.findWorkflowRun(activeRunId))
                    .isPresent()
                    .get()
                    .extracting(WorkflowRun::status)
                    .isEqualTo(WorkflowRunStatus.RUNNING);
            assertThat(wfClient.listWorkflowNodeRuns(activeRunId)).hasSize(2);

            assertThat(wfClient.listWorkflowRevisions("wf-retention"))
                    .extracting(r -> r.revisionNo())
                    .containsExactly(4L, 5L, 6L);
        }
    }

    private void awaitWorkflowTerminal(WorkflowClient wfClient, String runId) throws InterruptedException {
        assertEventually(() -> wfClient.findWorkflowRun(runId)
                .map(r -> r.status().isTerminal()).orElse(false), 6_000);
    }

    private TestCluster createCluster(Clock clock) {
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:wf_resilience_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
        ds.setUser("sa");
        ds.setPassword("");
        ThreadBoundConnectionProvider provider = new ThreadBoundConnectionProvider(ds);
        SqlDialect dialect = DialectDetector.detect(provider);
        new JdbcSchemaMigrator(provider, dialect, clock, new SchemaMigrationConfig(true)).migrate();
        return new TestCluster(provider, dialect, new InMemoryScheduleWakeupNotifier(), clock);
    }

    private JobEngine buildNode(TestCluster cluster,
                                String nodeId,
                                String workerGroup,
                                boolean schedulerEnabled,
                                boolean workerEnabled,
                                int maxConcurrency,
                                List<ExecutionEvent> eventCollector,
                                List<JobHandler<?>> handlers) {
        JobEngineConfig cfg = JobEngineConfig.builder()
                .nodeId(nodeId)
                .workerGroup(workerGroup)
                .schedulerEnabled(schedulerEnabled)
                .workerEnabled(workerEnabled)
                .consoleEnabled(false)
                .retentionEnabled(false)
                .maxConcurrency(maxConcurrency)
                .schedulerScanInterval(Duration.ofMillis(40))
                .pollMinBackoff(Duration.ofMillis(15))
                .pollMaxBackoff(Duration.ofMillis(60))
                .heartbeatInterval(Duration.ofMillis(60))
                .timeoutGracePeriod(Duration.ofMillis(50))
                .build();
        JdbcJobLogStore logStore = new JdbcJobLogStore(cluster.provider(), cluster.dialect());
        JobEngine.Builder builder = JobEngine.builder()
                .clock(cluster.clock())
                .config(cfg)
                .definitionStore(new JdbcJobDefinitionStore(cluster.provider(), cluster.dialect(), jsonCodec, cluster.clock()))
                .executionStore(new JdbcJobExecutionStore(cluster.provider(), cluster.dialect(), jsonCodec, cluster.clock()))
                .workerNodeStore(new JdbcWorkerNodeStore(cluster.provider(), jsonCodec))
                .retentionStore(new JdbcRetentionStore(cluster.provider(), cluster.dialect()))
                .calendarStore(new JdbcExclusionCalendarStore(cluster.provider(), cluster.dialect()))
                .definitionRevisionStore(new JdbcDefinitionRevisionStore(cluster.provider(), cluster.dialect()))
                .workflowDefinitionStore(new JdbcWorkflowDefinitionStore(cluster.provider(), cluster.dialect(), jsonCodec))
                .workflowRevisionStore(new JdbcWorkflowRevisionStore(cluster.provider(), cluster.dialect()))
                .workflowRunStore(new JdbcWorkflowRunStore(cluster.provider(), cluster.dialect(), jsonCodec, cluster.clock()))
                .executionTransport(new DirectJdbcTransport(cluster.provider(), cluster.dialect(), logStore, jsonCodec, cluster.clock()))
                .wakeupNotifier(cluster.wakeup())
                .eventSink(eventCollector::add)
                .logStore(logStore)
                .jsonCodec(jsonCodec);
        for (JobHandler<?> handler : handlers) {
            builder.registerHandler(handler);
        }
        return builder.build();
    }

    private static int countActiveExecutions(TestCluster cluster) throws Exception {
        Connection conn = cluster.provider().getConnection();
        try (PreparedStatement ps = conn.prepareStatement("SELECT COUNT(*) FROM ateng_job_execution_active");
             ResultSet rs = ps.executeQuery()) {
            return rs.next() ? rs.getInt(1) : 0;
        } finally {
            cluster.provider().releaseConnection(conn);
        }
    }

    private static Map<String, WorkflowNodeRun> nodeMap(WorkflowClient client, String runId) {
        return toMap(client.listWorkflowNodeRuns(runId));
    }

    private static Map<String, WorkflowNodeRun> toMap(List<WorkflowNodeRun> nodes) {
        Map<String, WorkflowNodeRun> map = new LinkedHashMap<>();
        for (WorkflowNodeRun n : nodes) {
            map.put(n.nodeId(), n);
        }
        return map;
    }

    @FunctionalInterface
    private interface MapHandlerAction {
        JobResult apply(JobContext ctx, Map<String, Object> params) throws Exception;
    }

    private static JobHandler<Map<String, Object>> handler(String name, String workerGroup, MapHandlerAction action) {
        return new JobHandler<>() {
            @Override
            public String name() {
                return name;
            }

            @Override
            public String workerGroup() {
                return workerGroup;
            }

            @Override
            public Class<Map<String, Object>> parameterType() {
                @SuppressWarnings("unchecked")
                Class<Map<String, Object>> type = (Class<Map<String, Object>>) (Class<?>) Map.class;
                return type;
            }

            @Override
            public JobResult execute(JobContext context, Map<String, Object> params) throws Exception {
                return action.apply(context, params);
            }
        };
    }

    private static void assertEventually(BooleanSupplier condition, long timeoutMs) throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            Thread.sleep(25);
        }
        assertThat(condition.getAsBoolean()).isTrue();
    }

    private record TestCluster(
            ThreadBoundConnectionProvider provider,
            SqlDialect dialect,
            InMemoryScheduleWakeupNotifier wakeup,
            Clock clock
    ) {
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
}
