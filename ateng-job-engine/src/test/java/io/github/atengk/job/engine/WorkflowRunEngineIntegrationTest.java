package io.github.atengk.job.engine;

import io.github.atengk.job.core.client.JobClient;
import io.github.atengk.job.core.client.WorkflowClient;
import io.github.atengk.job.core.exception.ExecutionAlreadyRunningException;
import io.github.atengk.job.core.handler.JobContext;
import io.github.atengk.job.core.handler.JobHandler;
import io.github.atengk.job.core.handler.ShardReduceContext;
import io.github.atengk.job.core.handler.ShardTaskContext;
import io.github.atengk.job.core.handler.SimpleShardingJobHandler;
import io.github.atengk.job.core.model.BizKeyConflictPolicy;
import io.github.atengk.job.core.model.ConditionMatchMode;
import io.github.atengk.job.core.model.CreateExclusionCalendarRequest;
import io.github.atengk.job.core.model.CreateJobDefinitionRequest;
import io.github.atengk.job.core.model.CreateWorkflowDefinitionRequest;
import io.github.atengk.job.core.model.ExclusionCalendarRules;
import io.github.atengk.job.core.model.ExecutionKind;
import io.github.atengk.job.core.model.ExecutionMode;
import io.github.atengk.job.core.model.JobExecution;
import io.github.atengk.job.core.model.JobExecutionStatus;
import io.github.atengk.job.core.model.JobResult;
import io.github.atengk.job.core.model.MisfirePolicy;
import io.github.atengk.job.core.model.OverlappingPolicy;
import io.github.atengk.job.core.model.ShardResultItem;
import io.github.atengk.job.core.model.TriggerWorkflowRequest;
import io.github.atengk.job.core.model.UpdateWorkflowDefinitionRequest;
import io.github.atengk.job.core.model.WorkflowConditionBranch;
import io.github.atengk.job.core.model.WorkflowDag;
import io.github.atengk.job.core.model.WorkflowDagNode;
import io.github.atengk.job.core.model.WorkflowDefinition;
import io.github.atengk.job.core.model.WorkflowJoinPolicy;
import io.github.atengk.job.core.model.WorkflowNodeRun;
import io.github.atengk.job.core.model.WorkflowNodeRunStatus;
import io.github.atengk.job.core.model.WorkflowRun;
import io.github.atengk.job.core.model.WorkflowRunDetail;
import io.github.atengk.job.core.model.WorkflowRunQuery;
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

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 接缝 1 可控 {@link Clock} 下的 {@link WorkflowRun} 数据库集中式状态机端到端集成测试：
 * 覆盖跨多 {@code WorkerGroup} 并行扇出、{@code CONDITION} 条件分支与独占下游 {@code SKIPPED} 传播、
 * 菱形 {@code ALL_ACTIVE_SUCCESS} 防死锁汇聚、声明式 {@code ${...}} 双模式入参模板、
 * {@code DELAY} 零槽位挂起与可控时钟唤醒、在途 {@code dag_snapshot_json} 冻结隔离、
 * 节点级重试/超时覆写、周期 Cron + 排除日历 + 重叠/漏跑策略、活跃 {@code bizKey} 幂等，
 * 以及工作流编排 {@code DynamicSharding} 与 {@code BROADCAST} 任务。
 *
 * @author Ateng
 * @since 2026-12-30
 */
class WorkflowRunEngineIntegrationTest {

    private final JobJsonCodec jsonCodec = new DefaultJobJsonCodec();

    @Test
    void executesMultiWorkerGroupDiamondConditionDelayAndTemplateInjectionEndToEnd() throws Exception {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-30T08:00:00Z"));
        TestCluster cluster = createCluster(clock);

        List<String> executedOrder = new CopyOnWriteArrayList<>();
        AtomicReference<Map<String, Object>> mergeReceivedParams = new AtomicReference<>();
        AtomicReference<Map<String, Object>> finishReceivedParams = new AtomicReference<>();
        AtomicInteger skippedBranchCalls = new AtomicInteger(0);

        JobEngine alphaEngine = buildNode(cluster, "node-alpha", "group-alpha", true, true, 4, List.of(
                handler("wf-start", "group-alpha", (ctx, p) -> {
                    executedOrder.add("start");
                    return JobResult.ok("started", "{\"seed\":10}");
                }),
                handler("wf-fan-a", "group-alpha", (ctx, p) -> {
                    executedOrder.add("fanA");
                    return JobResult.ok("fanA ok", "{\"score\":92,\"ids\":[101,102,103]}");
                }),
                handler("wf-high-sub", "group-alpha", (ctx, p) -> {
                    executedOrder.add("highSub");
                    return JobResult.ok("highSub ok", "{\"meta\":{\"tier\":\"gold\",\"level\":3}}");
                }),
                handler("wf-low-sub", "group-alpha", (ctx, p) -> {
                    skippedBranchCalls.incrementAndGet();
                    return JobResult.ok();
                }),
                handler("wf-merge", "group-alpha", (ctx, p) -> {
                    executedOrder.add("merge");
                    mergeReceivedParams.set(p);
                    return JobResult.ok("merged", "{\"mergedCount\":3}");
                })
        ));
        JobEngine betaEngine = buildNode(cluster, "node-beta", "group-beta", false, true, 4, List.of(
                handler("wf-fan-b", "group-beta", (ctx, p) -> {
                    executedOrder.add("fanB");
                    return JobResult.ok("fanB ok", "{\"tag\":\"canary\",\"approved\":true}");
                }),
                handler("wf-high", "group-beta", (ctx, p) -> {
                    executedOrder.add("high");
                    return JobResult.ok("high ok", "{\"route\":\"high\"}");
                }),
                handler("wf-low", "group-beta", (ctx, p) -> {
                    skippedBranchCalls.incrementAndGet();
                    return JobResult.ok();
                }),
                handler("wf-finish", "group-beta", (ctx, p) -> {
                    executedOrder.add("finish");
                    finishReceivedParams.set(p);
                    return JobResult.ok("finished", "{\"done\":true}");
                })
        ));

        try (alphaEngine; betaEngine) {
            alphaEngine.start();
            betaEngine.start();

            WorkflowClient wfClient = alphaEngine.workflowClient();
            JobClient jobClient = alphaEngine.client();

            WorkflowDag dag = WorkflowDag.builder()
                    .addNode(WorkflowDagNode.task("start", "wf-start"))
                    .addNode(WorkflowDagNode.task("fanA", "wf-fan-a"))
                    .addNode(WorkflowDagNode.task("fanB", "wf-fan-b"))
                    .addNode(WorkflowDagNode.conditionBuilder("route")
                            .matchMode(ConditionMatchMode.FIRST_MATCH)
                            .addBranch(WorkflowConditionBranch.ruleTree(
                                    "high-score",
                                    "{\"all\":[{\"path\":\"$.nodes.fanA.output.score\",\"op\":\">=\",\"value\":80},{\"path\":\"$.nodes.fanB.output.approved\",\"op\":\"==\",\"value\":true}]}",
                                    "high"))
                            .addBranch(WorkflowConditionBranch.ruleTree(
                                    "low-score",
                                    "{\"path\":\"$.nodes.fanA.output.score\",\"op\":\"<\",\"value\":80}",
                                    "low"))
                            .defaultTargetNodeId("low")
                            .build())
                    .addNode(WorkflowDagNode.task("high", "wf-high"))
                    .addNode(WorkflowDagNode.task("highSub", "wf-high-sub"))
                    .addNode(WorkflowDagNode.task("low", "wf-low"))
                    .addNode(WorkflowDagNode.task("lowSub", "wf-low-sub"))
                    .addNode(WorkflowDagNode.taskBuilder("merge", "wf-merge")
                            .joinPolicy(WorkflowJoinPolicy.ALL_ACTIVE_SUCCESS)
                            .paramsTemplate("""
                                    {
                                      "ids": "${$.nodes.fanA.output.ids}",
                                      "meta": "${$.nodes.highSub.output.meta}",
                                      "approved": "${nodes.fanB.output.approved}",
                                      "score": "${nodes.fanA.output.score}",
                                      "label": "order-${$.workflow.input.orderId}-${nodes.fanB.output.tag}"
                                    }
                                    """)
                            .build())
                    .addNode(WorkflowDagNode.delay("pause", 10_000L))
                    .addNode(WorkflowDagNode.taskBuilder("finish", "wf-finish")
                            .paramsTemplate("{\"count\":\"${nodes.merge.output.mergedCount}\",\"runRef\":\"run=${workflow.runId}\"}")
                            .build())
                    .addEdge("start", "fanA")
                    .addEdge("start", "fanB")
                    .addEdge("fanA", "route")
                    .addEdge("fanB", "route")
                    .addEdge("route", "high")
                    .addEdge("route", "low")
                    .addEdge("high", "highSub")
                    .addEdge("low", "lowSub")
                    .addEdge("highSub", "merge")
                    .addEdge("lowSub", "merge")
                    .addEdge("merge", "pause")
                    .addEdge("pause", "finish")
                    .build();

            wfClient.createWorkflow(CreateWorkflowDefinitionRequest.builder("diamond-hybrid")
                    .displayName("跨组菱形混合工作流")
                    .dag(dag)
                    .build());

            String runId = wfClient.triggerWorkflow(TriggerWorkflowRequest.builder("diamond-hybrid")
                    .input(Map.of("orderId", "ORD-8899"))
                    .triggeredBy("qa-alice")
                    .build());

            // 1. 等待执行自动推进到 DELAY 节点进入 WAITING_DELAY 挂起态
            assertEventually(() -> wfClient.findWorkflowRunDetail(runId)
                    .flatMap(d -> d.findNode("pause"))
                    .map(n -> n.status() == WorkflowNodeRunStatus.WAITING_DELAY)
                    .orElse(false), 10_000L);

            WorkflowRunDetail duringDelay = wfClient.findWorkflowRunDetail(runId).orElseThrow();
            assertThat(duringDelay.run().status()).isEqualTo(WorkflowRunStatus.RUNNING);
            assertThat(duringDelay.findNode("low").orElseThrow().status()).isEqualTo(WorkflowNodeRunStatus.SKIPPED);
            assertThat(duringDelay.findNode("lowSub").orElseThrow().status()).isEqualTo(WorkflowNodeRunStatus.SKIPPED);
            assertThat(duringDelay.findNode("low").orElseThrow().executionId()).isNull();
            assertThat(skippedBranchCalls.get()).isZero();

            // 2. 验证 DELAY 挂起期间两个 Worker 节点均零并发槽位占用与零在途任务
            assertEventually(() -> alphaEngine.activeExecutionCount() == 0
                    && alphaEngine.availableConcurrencySlots() == alphaEngine.maxConcurrency()
                    && betaEngine.activeExecutionCount() == 0
                    && betaEngine.availableConcurrencySlots() == betaEngine.maxConcurrency(), 3_000L);

            // 3. 验证声明式 ${...} 模板在单值复杂类型与内嵌字符串插值两种模式下准确写入 params_snapshot 并传递至处理器
            String mergeExecId = duringDelay.findNode("merge").orElseThrow().executionId();
            JobExecution mergeExec = jobClient.findExecution(mergeExecId).orElseThrow();
            assertThat(mergeExec.executionKind()).isEqualTo(ExecutionKind.WORKFLOW_NODE);
            assertThat(mergeExec.rootExecutionId()).isEqualTo(runId);
            assertThat(mergeExec.workflowNodeId()).isEqualTo("merge");
            assertThat(mergeExec.paramsSnapshot()).contains("[101,102,103]");

            Map<String, Object> received = mergeReceivedParams.get();
            assertThat(received).isNotNull();
            assertThat(received.get("ids")).isInstanceOf(List.class);
            assertThat((List<?>) received.get("ids")).hasSize(3);
            assertThat(received.get("meta")).isInstanceOf(Map.class);
            assertThat(((Map<?, ?>) received.get("meta")).get("tier")).isEqualTo("gold");
            assertThat(received.get("approved")).isEqualTo(true);
            assertThat(((Number) received.get("score")).intValue()).isEqualTo(92);
            assertThat(received.get("label")).isEqualTo("order-ORD-8899-canary");

            // 4. 可控 Clock 推进至 resumeAt - 1ms 时绝不误唤醒；越过 resumeAt 后立即唤醒并收口 SUCCEEDED
            long resumeAt = duringDelay.findNode("pause").orElseThrow().resumeAt();
            clock.setInstant(Instant.ofEpochMilli(resumeAt - 1L));
            alphaEngine.advanceWorkflowsOnce();
            assertThat(wfClient.findWorkflowRunDetail(runId).orElseThrow().findNode("pause").orElseThrow().status())
                    .isEqualTo(WorkflowNodeRunStatus.WAITING_DELAY);

            clock.setInstant(Instant.ofEpochMilli(resumeAt));
            alphaEngine.advanceWorkflowsOnce();
            assertEventually(() -> wfClient.findWorkflowRun(runId)
                    .map(r -> r.status() == WorkflowRunStatus.SUCCEEDED)
                    .orElse(false), 10_000L);

            WorkflowRunDetail done = wfClient.findWorkflowRunDetail(runId).orElseThrow();
            assertThat(done.findNode("pause").orElseThrow().status()).isEqualTo(WorkflowNodeRunStatus.SUCCEEDED);
            assertThat(done.findNode("finish").orElseThrow().status()).isEqualTo(WorkflowNodeRunStatus.SUCCEEDED);
            assertThat(((Number) finishReceivedParams.get().get("count")).intValue()).isEqualTo(3);
            assertThat(finishReceivedParams.get().get("runRef")).isEqualTo("run=" + runId);
            assertThat(executedOrder).contains("start", "fanA", "fanB", "high", "highSub", "merge", "finish");
        }
    }

    @Test
    void freezesDagSnapshotWhileInFlightAndHonorsNodeRetryAndTimeoutOverrides() throws Exception {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-30T09:00:00Z"));
        TestCluster cluster = createCluster(clock);

        AtomicInteger flakyAttempts = new AtomicInteger(0);
        AtomicInteger v1FinishCalls = new AtomicInteger(0);
        AtomicInteger v2OnlyCalls = new AtomicInteger(0);
        CountDownLatch slowStepStarted = new CountDownLatch(1);

        JobEngine engine = buildNode(cluster, "node-snapshot", "default", true, true, 4, List.of(
                handler("flaky-step", "default", (ctx, p) -> {
                    int attempt = flakyAttempts.incrementAndGet();
                    if (attempt < 3) {
                        throw new IllegalStateException("模拟第 " + attempt + " 次瞬时失败");
                    }
                    return JobResult.ok("recovered", "{\"attempt\":" + attempt + "}");
                }),
                handler("v1-finish", "default", (ctx, p) -> {
                    v1FinishCalls.incrementAndGet();
                    return JobResult.ok("v1 done");
                }),
                handler("v2-only", "default", (ctx, p) -> {
                    v2OnlyCalls.incrementAndGet();
                    return JobResult.ok("v2 done");
                }),
                handler("slow-step", "default", (ctx, p) -> {
                    slowStepStarted.countDown();
                    Thread.sleep(5_000L);
                    return JobResult.ok();
                })
        ));

        try (engine) {
            engine.start();
            // 把 flaky-step 定义级 retryBackoffMs 调短至 10ms，maxRetries 保持 0，以验证节点级 maxRetries=2 覆写生效
            JobClient jobClient = engine.client();
            WorkflowClient wfClient = engine.workflowClient();
            var flakyDef = jobClient.findDefinition("flaky-step").orElseThrow();
            jobClient.updateDefinition(io.github.atengk.job.core.model.UpdateJobDefinitionRequest
                    .builder("flaky-step", flakyDef.version())
                    .maxRetries(0)
                    .retryBackoffMs(10L)
                    .build());

            WorkflowDag v1Dag = WorkflowDag.builder()
                    .addNode(WorkflowDagNode.taskBuilder("step1", "flaky-step").maxRetries(2).build())
                    .addNode(WorkflowDagNode.delay("hold", 5_000L))
                    .addNode(WorkflowDagNode.task("v1End", "v1-finish"))
                    .addEdge("step1", "hold")
                    .addEdge("hold", "v1End")
                    .build();

            WorkflowDefinition created = wfClient.createWorkflow(CreateWorkflowDefinitionRequest.builder("freeze-wf")
                    .dag(v1Dag)
                    .build());

            String run1Id = wfClient.triggerWorkflow("freeze-wf");

            // 1. 推动可控时钟让 step1 历经 2 次重试（attempt=1,2,3）成功并推进至 hold(WAITING_DELAY)
            long deadline = System.currentTimeMillis() + 10_000L;
            while (System.currentTimeMillis() < deadline) {
                var holdNode = wfClient.findWorkflowRunDetail(run1Id).flatMap(d -> d.findNode("hold"));
                if (holdNode.isPresent() && holdNode.get().status() == WorkflowNodeRunStatus.WAITING_DELAY) {
                    break;
                }
                clock.advance(Duration.ofMillis(200));
                engine.advanceWorkflowsOnce();
                Thread.sleep(30);
            }
            WorkflowRunDetail holdDetail = wfClient.findWorkflowRunDetail(run1Id).orElseThrow();
            assertThat(holdDetail.findNode("hold").orElseThrow().status()).isEqualTo(WorkflowNodeRunStatus.WAITING_DELAY);
            assertThat(flakyAttempts.get()).isEqualTo(3);

            // 2. 在途期间修改 WorkflowDefinition：删掉 v1End 与 hold，改为全新拓扑 v2Only
            WorkflowDag v2Dag = WorkflowDag.builder()
                    .addNode(WorkflowDagNode.task("v2Step", "v2-only"))
                    .build();
            wfClient.updateWorkflow(UpdateWorkflowDefinitionRequest.builder("freeze-wf", created.version())
                    .dag(v2Dag)
                    .build());

            // 3. 推进时钟唤醒 run1 -> 严格按固化 dag_snapshot_json 完成 v1End，绝不跑 v2Only
            long holdResumeAt = holdDetail.findNode("hold").orElseThrow().resumeAt();
            clock.setInstant(Instant.ofEpochMilli(holdResumeAt));
            engine.advanceWorkflowsOnce();
            assertEventually(() -> wfClient.findWorkflowRun(run1Id)
                    .map(r -> r.status() == WorkflowRunStatus.SUCCEEDED)
                    .orElse(false), 10_000L);
            assertThat(v1FinishCalls.get()).isEqualTo(1);
            assertThat(v2OnlyCalls.get()).isZero();

            // 4. 新触发 run2 才按新版 v2Dag 执行 v2Only
            String run2Id = wfClient.triggerWorkflow("freeze-wf");
            assertEventually(() -> wfClient.findWorkflowRun(run2Id)
                    .map(r -> r.status() == WorkflowRunStatus.SUCCEEDED)
                    .orElse(false), 10_000L);
            assertThat(v2OnlyCalls.get()).isEqualTo(1);

            // 5. 验证节点级 timeoutMs 覆写（定义 timeoutMs=0，节点覆写 timeoutMs=100ms -> 精准以 TIMEOUT 失败收敛）
            WorkflowDag timeoutDag = WorkflowDag.builder()
                    .addNode(WorkflowDagNode.taskBuilder("slow", "slow-step").timeoutMs(100L).build())
                    .build();
            wfClient.createWorkflow(CreateWorkflowDefinitionRequest.builder("timeout-wf").dag(timeoutDag).build());
            String timeoutRunId = wfClient.triggerWorkflow("timeout-wf");
            // 等待工作线程真正进入 slow-step 且绑定 workerThread，消除虚拟线程派发与中断之间的竞态窗口
            assertThat(slowStepStarted.await(5, TimeUnit.SECONDS)).isTrue();
            clock.advance(Duration.ofMillis(200));
            long timeoutDeadline = System.currentTimeMillis() + 10_000L;
            while (System.currentTimeMillis() < timeoutDeadline) {
                engine.checkTimeoutsOnce();
                engine.advanceWorkflowsOnce();
                boolean failed = wfClient.findWorkflowRun(timeoutRunId)
                        .map(r -> r.status() == WorkflowRunStatus.FAILED)
                        .orElse(false);
                if (failed) {
                    break;
                }
                clock.advance(Duration.ofMillis(60));
                Thread.sleep(25);
            }
            assertThat(wfClient.findWorkflowRun(timeoutRunId).orElseThrow().status())
                    .isEqualTo(WorkflowRunStatus.FAILED);
            WorkflowRunDetail timeoutDetail = wfClient.findWorkflowRunDetail(timeoutRunId).orElseThrow();
            assertThat(timeoutDetail.findNode("slow").orElseThrow().errorCode()).isEqualTo("TIMEOUT");
        }
    }

    @Test
    void supportsCronCalendarOverlapBizKeyIdempotencyAndShardingBroadcastTasks() throws Exception {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-30T10:00:00Z"));
        TestCluster cluster = createCluster(clock);

        AtomicInteger broadcastHits = new AtomicInteger(0);
        AtomicReference<Map<String, Object>> afterShardParams = new AtomicReference<>();

        SimpleShardingJobHandler<Integer> shardingHandler = new SimpleShardingJobHandler<>() {
            @Override
            public String name() {
                return "wf-sharding-job";
            }

            @Override
            public Class<Integer> shardType() {
                return Integer.class;
            }

            @Override
            public List<Integer> map(JobContext context) {
                return List.of(10, 20, 30);
            }

            @Override
            public JobResult process(ShardTaskContext<Integer> context) {
                int val = context.shard() * 2;
                return JobResult.ok("shard=" + val, "{\"v\":" + val + "}");
            }

            @Override
            public boolean reduceEnabled() {
                return true;
            }

            @Override
            public JobResult reduce(ShardReduceContext context) {
                int sum = 0;
                for (ShardResultItem item : context.collectAll()) {
                    @SuppressWarnings("unchecked")
                    Map<String, Object> out = (Map<String, Object>) jsonCodec.fromJson(item.outputJson(), Object.class);
                    sum += ((Number) out.get("v")).intValue();
                }
                return JobResult.ok("sum=" + sum, "{\"totalSum\":" + sum + "}");
            }
        };

        JobHandler<Map<String, Object>> broadcastHandler = new JobHandler<>() {
            @Override
            public String name() {
                return "wf-broadcast-job";
            }

            @Override
            public ExecutionMode executionMode() {
                return ExecutionMode.BROADCAST;
            }

            @Override
            public Class<Map<String, Object>> parameterType() {
                @SuppressWarnings("unchecked")
                Class<Map<String, Object>> type = (Class<Map<String, Object>>) (Class<?>) Map.class;
                return type;
            }

            @Override
            public JobResult execute(JobContext context, Map<String, Object> params) {
                broadcastHits.incrementAndGet();
                afterShardParams.set(params);
                return JobResult.ok("broadcast ok");
            }
        };

        JobEngine engine = buildNode(cluster, "node-combo", "default", true, true, 4, List.of(
                shardingHandler,
                broadcastHandler,
                handler("wf-cron-step", "default", (ctx, p) -> JobResult.ok("cron ok"))
        ));

        try (engine) {
            engine.start();
            engine.sendNodeHeartbeatOnce();

            WorkflowClient wfClient = engine.workflowClient();
            JobClient jobClient = engine.client();

            // 1. 验证工作流无缝编排 DynamicSharding + BROADCAST，且 SHARD_REDUCE output_json 经 ${...} 注入下游 BROADCAST
            WorkflowDag comboDag = WorkflowDag.builder()
                    .addNode(WorkflowDagNode.task("shardStep", "wf-sharding-job"))
                    .addNode(WorkflowDagNode.taskBuilder("broadcastStep", "wf-broadcast-job")
                            .paramsTemplate("{\"sum\":\"${$.nodes.shardStep.output.totalSum}\"}")
                            .build())
                    .addEdge("shardStep", "broadcastStep")
                    .build();
            wfClient.createWorkflow(CreateWorkflowDefinitionRequest.builder("combo-wf").dag(comboDag).build());

            String comboRunId = wfClient.triggerWorkflow(TriggerWorkflowRequest.builder("combo-wf")
                    .bizKey("combo-biz-1")
                    .build());
            // 活跃 bizKey 幂等去重：IGNORE_EXISTING 返回同一 runId
            String dupRunId = wfClient.triggerWorkflow(TriggerWorkflowRequest.builder("combo-wf")
                    .bizKey("combo-biz-1")
                    .conflictPolicy(BizKeyConflictPolicy.IGNORE_EXISTING)
                    .build());
            assertThat(dupRunId).isEqualTo(comboRunId);
            // 对 RUNNING 活跃 bizKey 发起 RESCHEDULE_IF_PENDING 抛 ExecutionAlreadyRunningException
            assertThatThrownBy(() -> wfClient.triggerWorkflow(TriggerWorkflowRequest.builder("combo-wf")
                    .bizKey("combo-biz-1")
                    .conflictPolicy(BizKeyConflictPolicy.RESCHEDULE_IF_PENDING)
                    .build()))
                    .isInstanceOf(ExecutionAlreadyRunningException.class);

            assertEventually(() -> wfClient.findWorkflowRun(comboRunId)
                    .map(r -> r.status() == WorkflowRunStatus.SUCCEEDED)
                    .orElse(false), 12_000L);
            assertThat(broadcastHits.get()).isEqualTo(1);
            assertThat(((Number) afterShardParams.get().get("sum")).intValue()).isEqualTo(120);

            // 终态后 active_biz_key_hash 已清空，同 bizKey 可立即重新触发新 Run
            String delayedRunId = wfClient.triggerWorkflow(TriggerWorkflowRequest.builder("combo-wf")
                    .bizKey("combo-biz-1")
                    .delay(Duration.ofSeconds(30))
                    .build());
            assertThat(delayedRunId).isNotEqualTo(comboRunId);
            assertThat(wfClient.findWorkflowRun(delayedRunId).orElseThrow().status())
                    .isEqualTo(WorkflowRunStatus.PENDING);

            // 对 PENDING 延迟 Run 发起 RESCHEDULE_IF_PENDING 改期成功并返回原 runId
            String rescheduledId = wfClient.triggerWorkflow(TriggerWorkflowRequest.builder("combo-wf")
                    .bizKey("combo-biz-1")
                    .delay(Duration.ofSeconds(60))
                    .conflictPolicy(BizKeyConflictPolicy.RESCHEDULE_IF_PENDING)
                    .build());
            assertThat(rescheduledId).isEqualTo(delayedRunId);

            // 2. 验证周期 Cron + ExclusionCalendar + OverlappingPolicy.SKIP + MisfirePolicy.FIRE_ONCE
            jobClient.createCalendar(CreateExclusionCalendarRequest.builder("skip-10-01")
                    .zoneId("UTC")
                    .rules(new ExclusionCalendarRules(
                            List.of(),
                            List.of(new ExclusionCalendarRules.DateTimeRange(
                                    "2026-12-30T10:01:00", "2026-12-30T10:02:00")),
                            List.of(),
                            List.of()
                    ))
                    .build());
            WorkflowDag cronDag = WorkflowDag.builder()
                    .addNode(WorkflowDagNode.delay("cronWait", 120_000L))
                    .addNode(WorkflowDagNode.task("cronTask", "wf-cron-step"))
                    .addEdge("cronWait", "cronTask")
                    .build();
            WorkflowDefinition cronWf = wfClient.createWorkflow(CreateWorkflowDefinitionRequest.builder("cron-wf")
                    .dag(cronDag)
                    .cron("0 * * * * *", ZoneId.of("UTC"))
                    .calendarKey("skip-10-01")
                    .overlappingPolicy(OverlappingPolicy.SKIP)
                    .misfirePolicy(MisfirePolicy.FIRE_ONCE)
                    .build());
            // 10:01:00 被排除日历跳过，首个触发时刻应直接落到 10:02:00Z
            assertThat(cronWf.nextFireAt()).isEqualTo(Instant.parse("2026-12-30T10:02:00Z").toEpochMilli());

            clock.setInstant(Instant.parse("2026-12-30T10:02:00Z"));
            engine.advanceWorkflowsOnce();
            assertEventually(() -> wfClient.queryWorkflowRuns(
                            WorkflowRunQuery.ofWorkflow("default", "cron-wf", 1, 10)).items().size() == 1,
                    5_000L);
            // 此时第 1 个 Run 正在 cronWait 挂起；推进至 10:03:00Z 触发新一轮 -> 按 SKIP 产生 DISCARDED 记录
            clock.setInstant(Instant.parse("2026-12-30T10:03:00Z"));
            engine.advanceWorkflowsOnce();
            assertEventually(() -> wfClient.queryWorkflowRuns(
                            WorkflowRunQuery.ofWorkflow("default", "cron-wf", 1, 10)).items().size() == 2,
                    5_000L);

            List<WorkflowRun> cronRuns = wfClient.queryWorkflowRuns(
                    WorkflowRunQuery.ofWorkflow("default", "cron-wf", 1, 10)).items();
            assertThat(cronRuns).hasSize(2);
            assertThat(cronRuns).extracting(WorkflowRun::status)
                    .containsExactlyInAnyOrder(WorkflowRunStatus.RUNNING, WorkflowRunStatus.DISCARDED);
        }
    }

    private TestCluster createCluster(Clock clock) {
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:wf_run_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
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
                .heartbeatInterval(Duration.ofMillis(100))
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
                .logStore(logStore)
                .jsonCodec(jsonCodec);
        for (JobHandler<?> handler : handlers) {
            builder.registerHandler(handler);
        }
        return builder.build();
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

        void setInstant(Instant instant) {
            current.set(instant);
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
