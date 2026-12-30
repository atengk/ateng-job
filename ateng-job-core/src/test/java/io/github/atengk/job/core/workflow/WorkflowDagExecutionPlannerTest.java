package io.github.atengk.job.core.workflow;

import io.github.atengk.job.core.exception.JobValidationException;
import io.github.atengk.job.core.model.ConditionExpressionType;
import io.github.atengk.job.core.model.ConditionMatchMode;
import io.github.atengk.job.core.model.TriggerSource;
import io.github.atengk.job.core.model.WorkflowConditionBranch;
import io.github.atengk.job.core.model.WorkflowDag;
import io.github.atengk.job.core.model.WorkflowDagEdge;
import io.github.atengk.job.core.model.WorkflowDagNode;
import io.github.atengk.job.core.model.WorkflowFailurePolicy;
import io.github.atengk.job.core.model.WorkflowJoinPolicy;
import io.github.atengk.job.core.model.WorkflowNodeRun;
import io.github.atengk.job.core.model.WorkflowNodeRunStatus;
import io.github.atengk.job.core.model.WorkflowNodeType;
import io.github.atengk.job.core.model.WorkflowRun;
import io.github.atengk.job.core.model.WorkflowRunStatus;
import io.github.atengk.job.core.spi.DefaultJobJsonCodec;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@link WorkflowDagExecutionPlanner} 纯内核状态机单元测试：
 * 覆盖并行扇出、条件 {@code FIRST_MATCH}/{@code ALL_MATCH}/默认/零命中分支、独占下游 {@code SKIPPED} 传播、
 * 菱形 {@code ALL_ACTIVE_SUCCESS} 防死锁汇聚、{@code ALL_SUCCESS}/{@code ALL_DONE} 语义、
 * {@code DELAY} 定时挂起与唤醒以及声明式 {@code ${...}} 入参模板注入。
 *
 * @author Ateng
 * @since 2026-12-30
 */
class WorkflowDagExecutionPlannerTest {

    private final DefaultJobJsonCodec jsonCodec = new DefaultJobJsonCodec();
    private final WorkflowDagExecutionPlanner planner = new WorkflowDagExecutionPlanner(jsonCodec, List.of());

    @Test
    void advancesDiamondConditionWithSkippedPropagationDelayAndTemplateInjection() {
        // 拓扑：start -> (fanA, fanB) -> route(CONDITION) -> [high -> highSub, low -> lowSub]
        //       -> merge(ALL_ACTIVE_SUCCESS) -> pause(DELAY 5000ms) -> finish(TASK)
        WorkflowDag dag = new WorkflowDag(
                List.of(
                        WorkflowDagNode.task("start", "def-start"),
                        WorkflowDagNode.task("fanA", "def-a"),
                        WorkflowDagNode.task("fanB", "def-b"),
                        WorkflowDagNode.conditionBuilder("route")
                                .name("路由")
                                .joinPolicy(WorkflowJoinPolicy.ALL_SUCCESS)
                                .matchMode(ConditionMatchMode.FIRST_MATCH)
                                .addBranch(WorkflowConditionBranch.ruleTree(
                                        "high-branch",
                                        "{\"all\":[{\"path\":\"$.nodes.fanA.output.score\",\"op\":\">=\",\"value\":80},{\"path\":\"$.workflow.input.env\",\"op\":\"==\",\"value\":\"prod\"}]}",
                                        "high"
                                ))
                                .addBranch(WorkflowConditionBranch.ruleTree(
                                        "low-branch",
                                        "{\"path\":\"$.nodes.fanA.output.score\",\"op\":\"<\",\"value\":80}",
                                        "low"
                                ))
                                .defaultTargetNodeId("low")
                                .build(),
                        WorkflowDagNode.task("high", "def-high"),
                        WorkflowDagNode.task("highSub", "def-high-sub"),
                        WorkflowDagNode.task("low", "def-low"),
                        WorkflowDagNode.task("lowSub", "def-low-sub"),
                        WorkflowDagNode.taskBuilder("merge", "def-merge")
                                .name("菱形汇合")
                                .joinPolicy(WorkflowJoinPolicy.ALL_ACTIVE_SUCCESS)
                                .paramsTemplate("{\"items\":\"${$.nodes.highSub.output.items}\",\"label\":\"${workflow.input.env}-${nodes.fanB.output.tag}\"}")
                                .build(),
                        WorkflowDagNode.delay("pause", 5_000L),
                        WorkflowDagNode.task("finish", "def-finish")
                ),
                List.of(
                        new WorkflowDagEdge("start", "fanA"),
                        new WorkflowDagEdge("start", "fanB"),
                        new WorkflowDagEdge("fanA", "route"),
                        new WorkflowDagEdge("fanB", "route"),
                        new WorkflowDagEdge("route", "high"),
                        new WorkflowDagEdge("route", "low"),
                        new WorkflowDagEdge("high", "highSub"),
                        new WorkflowDagEdge("low", "lowSub"),
                        new WorkflowDagEdge("highSub", "merge"),
                        new WorkflowDagEdge("lowSub", "merge"),
                        new WorkflowDagEdge("merge", "pause"),
                        new WorkflowDagEdge("pause", "finish")
                )
        );
        WorkflowRun run = runningRun("run-diamond", "{\"env\":\"prod\"}", dag);
        Map<String, WorkflowNodeRun> nodes = initNodes(run, dag);

        // 1. 首步仅派发根节点 start
        WorkflowDagExecutionPlanner.StepPlan p1 = planner.planStep(run, dag, new ArrayList<>(nodes.values()), 1_000L);
        assertThat(p1.tasksToDispatch()).extracting(c -> c.node().id()).containsExactly("start");
        assertThat(p1.runTerminalStatus()).isNull();
        applyPlanAndCompleteTasks(nodes, p1, Map.of("start", "{\"ok\":true}"), 1_100L);

        // 2. start 成功后并行扇出 fanA 与 fanB
        WorkflowDagExecutionPlanner.StepPlan p2 = planner.planStep(run, dag, new ArrayList<>(nodes.values()), 1_100L);
        assertThat(p2.tasksToDispatch()).extracting(c -> c.node().id()).containsExactlyInAnyOrder("fanA", "fanB");
        // 仅完成 fanA，fanB 仍在 RUNNING -> route 必须保持 WAITING
        markDispatched(nodes, p2, 1_100L);
        completeNode(nodes, "fanA", "{\"score\":95}", 1_200L);
        WorkflowDagExecutionPlanner.StepPlan p2b = planner.planStep(run, dag, new ArrayList<>(nodes.values()), 1_200L);
        assertThat(p2b.hasChanges()).isFalse();

        // 3. fanB 完成后：route 命中 high，同步将 low -> lowSub 多跳独占下游置为 SKIPPED 并派发 high
        completeNode(nodes, "fanB", "{\"tag\":\"canary\"}", 1_300L);
        WorkflowDagExecutionPlanner.StepPlan p3 = planner.planStep(run, dag, new ArrayList<>(nodes.values()), 1_300L);
        applyDirectUpdates(nodes, p3);
        assertThat(nodes.get("route").status()).isEqualTo(WorkflowNodeRunStatus.SUCCEEDED);
        assertThat(nodes.get("low").status()).isEqualTo(WorkflowNodeRunStatus.SKIPPED);
        assertThat(nodes.get("lowSub").status()).isEqualTo(WorkflowNodeRunStatus.SKIPPED);
        assertThat(p3.tasksToDispatch()).extracting(c -> c.node().id()).containsExactly("high");

        // 4. high -> highSub -> 菱形 merge（ALL_ACTIVE_SUCCESS）绝不卡死，且参数模板准确保留数组类型与内嵌文本
        applyPlanAndCompleteTasks(nodes, p3, Map.of("high", "{}"), 1_400L);
        WorkflowDagExecutionPlanner.StepPlan p4 = planner.planStep(run, dag, new ArrayList<>(nodes.values()), 1_400L);
        assertThat(p4.tasksToDispatch()).extracting(c -> c.node().id()).containsExactly("highSub");
        applyPlanAndCompleteTasks(nodes, p4, Map.of("highSub", "{\"items\":[7,8,9]}"), 1_500L);

        WorkflowDagExecutionPlanner.StepPlan p5 = planner.planStep(run, dag, new ArrayList<>(nodes.values()), 1_500L);
        assertThat(p5.tasksToDispatch()).hasSize(1);
        assertThat(p5.tasksToDispatch().get(0).node().id()).isEqualTo("merge");
        @SuppressWarnings("unchecked")
        Map<String, Object> mergeParams = (Map<String, Object>) jsonCodec.fromJson(
                p5.tasksToDispatch().get(0).renderedParamsJson(), Object.class);
        assertThat(mergeParams.get("items")).isInstanceOf(List.class);
        assertThat((List<?>) mergeParams.get("items")).hasSize(3);
        assertThat(mergeParams.get("label")).isEqualTo("prod-canary");

        // 5. merge 成功后 pause 进入 WAITING_DELAY（resumeAt = 1600 + 5000 = 6600），未到期不推进
        applyPlanAndCompleteTasks(nodes, p5, Map.of("merge", "{}"), 1_600L);
        WorkflowDagExecutionPlanner.StepPlan p6 = planner.planStep(run, dag, new ArrayList<>(nodes.values()), 1_600L);
        applyDirectUpdates(nodes, p6);
        assertThat(nodes.get("pause").status()).isEqualTo(WorkflowNodeRunStatus.WAITING_DELAY);
        assertThat(nodes.get("pause").resumeAt()).isEqualTo(6_600L);
        assertThat(p6.tasksToDispatch()).isEmpty();

        WorkflowDagExecutionPlanner.StepPlan pBeforeDue = planner.planStep(run, dag, new ArrayList<>(nodes.values()), 6_599L);
        assertThat(pBeforeDue.hasChanges()).isFalse();

        // 6. 时钟推进至 6600ms -> pause 唤醒为 SUCCEEDED 并立即派发 finish，finish 成功后 Run 收敛 SUCCEEDED
        WorkflowDagExecutionPlanner.StepPlan pAtDue = planner.planStep(run, dag, new ArrayList<>(nodes.values()), 6_600L);
        applyDirectUpdates(nodes, pAtDue);
        assertThat(nodes.get("pause").status()).isEqualTo(WorkflowNodeRunStatus.SUCCEEDED);
        assertThat(pAtDue.tasksToDispatch()).extracting(c -> c.node().id()).containsExactly("finish");

        applyPlanAndCompleteTasks(nodes, pAtDue, Map.of("finish", "{\"done\":true}"), 6_700L);
        WorkflowDagExecutionPlanner.StepPlan pFinal = planner.planStep(run, dag, new ArrayList<>(nodes.values()), 6_700L);
        assertThat(pFinal.runTerminalStatus()).isEqualTo(WorkflowRunStatus.SUCCEEDED);
        assertThat(pFinal.resultSummary()).contains("succeeded=9").contains("skipped=2");
    }

    @Test
    void handlesAllMatchConditionAndNoMatchSkipPropagationWithoutDeadlock() {
        WorkflowDag dag = new WorkflowDag(
                List.of(
                        WorkflowDagNode.conditionBuilder("cond")
                                .name("多命中条件")
                                .matchMode(ConditionMatchMode.ALL_MATCH)
                                .addBranch(WorkflowConditionBranch.ruleTree("b1", "{\"path\":\"$.workflow.input.a\",\"op\":\"==\",\"value\":true}", "t1"))
                                .addBranch(WorkflowConditionBranch.ruleTree("b2", "{\"path\":\"$.workflow.input.b\",\"op\":\"==\",\"value\":true}", "t2"))
                                .build(),
                        WorkflowDagNode.task("t1", "def-1"),
                        WorkflowDagNode.task("t2", "def-2"),
                        WorkflowDagNode.taskBuilder("joinActive", "def-join").joinPolicy(WorkflowJoinPolicy.ALL_ACTIVE_SUCCESS).build(),
                        WorkflowDagNode.taskBuilder("joinAllDone", "def-cleanup").joinPolicy(WorkflowJoinPolicy.ALL_DONE).build()
                ),
                List.of(
                        new WorkflowDagEdge("cond", "t1"),
                        new WorkflowDagEdge("cond", "t2"),
                        new WorkflowDagEdge("t1", "joinActive"),
                        new WorkflowDagEdge("t2", "joinActive"),
                        new WorkflowDagEdge("t1", "joinAllDone"),
                        new WorkflowDagEdge("t2", "joinAllDone")
                )
        );

        // 1. ALL_MATCH 双命中：t1 与 t2 并行派发
        WorkflowRun runBoth = runningRun("run-both", "{\"a\":true,\"b\":true}", dag);
        Map<String, WorkflowNodeRun> nodesBoth = initNodes(runBoth, dag);
        WorkflowDagExecutionPlanner.StepPlan pBoth = planner.planStep(runBoth, dag, new ArrayList<>(nodesBoth.values()), 1_000L);
        assertThat(pBoth.tasksToDispatch()).extracting(c -> c.node().id()).containsExactlyInAnyOrder("t1", "t2");

        // 2. 零命中且无 defaultTarget：t1、t2、joinActive(ALL_ACTIVE_SUCCESS) 全跳过，joinAllDone(ALL_DONE) 仍触发执行
        WorkflowRun runNone = runningRun("run-none", "{\"a\":false,\"b\":false}", dag);
        Map<String, WorkflowNodeRun> nodesNone = initNodes(runNone, dag);
        WorkflowDagExecutionPlanner.StepPlan pNone = planner.planStep(runNone, dag, new ArrayList<>(nodesNone.values()), 1_000L);
        applyDirectUpdates(nodesNone, pNone);
        assertThat(nodesNone.get("t1").status()).isEqualTo(WorkflowNodeRunStatus.SKIPPED);
        assertThat(nodesNone.get("t2").status()).isEqualTo(WorkflowNodeRunStatus.SKIPPED);
        assertThat(nodesNone.get("joinActive").status()).isEqualTo(WorkflowNodeRunStatus.SKIPPED);
        assertThat(pNone.tasksToDispatch()).extracting(c -> c.node().id()).containsExactly("joinAllDone");
    }

    @Test
    void propagatesSkipThroughAllSuccessDownstream() {
        WorkflowDag dag = new WorkflowDag(
                List.of(
                        WorkflowDagNode.conditionBuilder("cond")
                                .name("条件")
                                .matchMode(ConditionMatchMode.FIRST_MATCH)
                                .addBranch(WorkflowConditionBranch.ruleTree("onlyA", "{\"path\":\"$.workflow.input.flag\",\"op\":\"==\",\"value\":1}", "a"))
                                .defaultTargetNodeId("b")
                                .build(),
                        WorkflowDagNode.task("a", "def-a"),
                        WorkflowDagNode.task("b", "def-b"),
                        WorkflowDagNode.taskBuilder("strictJoin", "def-strict").joinPolicy(WorkflowJoinPolicy.ALL_SUCCESS).build()
                ),
                List.of(
                        new WorkflowDagEdge("cond", "a"),
                        new WorkflowDagEdge("cond", "b"),
                        new WorkflowDagEdge("a", "strictJoin"),
                        new WorkflowDagEdge("b", "strictJoin")
                )
        );
        WorkflowRun run = runningRun("run-strict", "{\"flag\":1}", dag);
        Map<String, WorkflowNodeRun> nodes = initNodes(run, dag);
        WorkflowDagExecutionPlanner.StepPlan p1 = planner.planStep(run, dag, new ArrayList<>(nodes.values()), 1_000L);
        applyPlanAndCompleteTasks(nodes, p1, Map.of("a", "{}"), 1_100L);

        // a=SUCCEEDED 且 b=SKIPPED -> strictJoin(ALL_SUCCESS) 按契约被传播为 SKIPPED 并正常收口
        WorkflowDagExecutionPlanner.StepPlan p2 = planner.planStep(run, dag, new ArrayList<>(nodes.values()), 1_100L);
        applyDirectUpdates(nodes, p2);
        assertThat(nodes.get("strictJoin").status()).isEqualTo(WorkflowNodeRunStatus.SKIPPED);
        assertThat(p2.runTerminalStatus()).isEqualTo(WorkflowRunStatus.SUCCEEDED);
    }

    @Test
    void failFastCancelsWaitingDelayMarksCascadeAndPreservesFailureErrorCode() {
        // 并行三分支：slow(RUNNING) / wait(WAITING_DELAY) / fail(刚 FAILED)，后继 afterWait 依赖 wait
        WorkflowDag dag = new WorkflowDag(
                List.of(
                        WorkflowDagNode.task("slow", "def-slow"),
                        WorkflowDagNode.delay("wait", 5_000L),
                        WorkflowDagNode.task("afterWait", "def-after-wait"),
                        WorkflowDagNode.task("fail", "def-fail")
                ),
                List.of(new WorkflowDagEdge("wait", "afterWait"))
        );
        WorkflowRun run = runningRun("run-ff", "{}", dag, WorkflowFailurePolicy.FAIL_FAST, false);
        Map<String, WorkflowNodeRun> nodes = initNodes(run, dag);

        // 1. 首步派发 slow、fail，wait 进入 WAITING_DELAY(resumeAt = 6000)
        WorkflowDagExecutionPlanner.StepPlan p1 = planner.planStep(run, dag, new ArrayList<>(nodes.values()), 1_000L);
        markDispatched(nodes, p1, 1_000L);
        assertThat(nodes.get("wait").status()).isEqualTo(WorkflowNodeRunStatus.WAITING_DELAY);

        // 2. fail 硬失败且时钟已过 6000ms：FAIL_FAST 必须立即取消 wait（绝不能唤醒为 SUCCEEDED），且不派发 afterWait
        failNode(nodes, "fail", "BIZ_FAIL", "核心计算失败", 7_000L);
        WorkflowDagExecutionPlanner.StepPlan p2 = planner.planStep(run, dag, new ArrayList<>(nodes.values()), 7_000L);
        applyDirectUpdates(nodes, p2);
        assertThat(nodes.get("wait").status()).isEqualTo(WorkflowNodeRunStatus.CANCELLED);
        assertThat(p2.tasksToDispatch()).isEmpty();
        assertThat(p2.cascadeCancelActiveTasks()).isTrue();
        assertThat(p2.runTerminalStatus()).isNull();

        // 3. slow 经级联取消变为 CANCELLED（注意节点顺序里 slow 排在 fail 之前）：收敛终态仍为 FAILED 且错误码保留 BIZ_FAIL
        cancelNode(nodes, "slow", 7_100L);
        WorkflowDagExecutionPlanner.StepPlan p3 = planner.planStep(run, dag, new ArrayList<>(nodes.values()), 7_100L);
        assertThat(p3.runTerminalStatus()).isEqualTo(WorkflowRunStatus.FAILED);
        assertThat(p3.errorCode()).isEqualTo("BIZ_FAIL");
        assertThat(p3.errorMessage()).isEqualTo("核心计算失败");
    }

    @Test
    void waitActiveAllowsIndependentParallelBranchAndDelayToFinishBeforeFailing() {
        WorkflowDag dag = new WorkflowDag(
                List.of(
                        WorkflowDagNode.task("fail", "def-fail"),
                        WorkflowDagNode.task("blocked", "def-blocked"),
                        WorkflowDagNode.delay("wait", 3_000L),
                        WorkflowDagNode.task("indep", "def-indep")
                ),
                List.of(
                        new WorkflowDagEdge("fail", "blocked"),
                        new WorkflowDagEdge("wait", "indep")
                )
        );
        WorkflowRun run = runningRun("run-wait-active", "{}", dag, WorkflowFailurePolicy.WAIT_ACTIVE, false);
        Map<String, WorkflowNodeRun> nodes = initNodes(run, dag);

        WorkflowDagExecutionPlanner.StepPlan p1 = planner.planStep(run, dag, new ArrayList<>(nodes.values()), 1_000L);
        markDispatched(nodes, p1, 1_000L);
        assertThat(nodes.get("wait").status()).isEqualTo(WorkflowNodeRunStatus.WAITING_DELAY);

        // fail 失败，但 WAIT_ACTIVE 不取消无依赖的 wait 节点，也不立即结束 Run
        failNode(nodes, "fail", "UPSTREAM_ERR", "上游失败", 2_000L);
        WorkflowDagExecutionPlanner.StepPlan p2 = planner.planStep(run, dag, new ArrayList<>(nodes.values()), 2_000L);
        applyDirectUpdates(nodes, p2);
        assertThat(nodes.get("wait").status()).isEqualTo(WorkflowNodeRunStatus.WAITING_DELAY);
        assertThat(p2.cascadeCancelActiveTasks()).isFalse();
        assertThat(p2.runTerminalStatus()).isNull();

        // wait 到期后唤醒并继续派发无依赖的 indep，blocked 保持 PENDING
        WorkflowDagExecutionPlanner.StepPlan p3 = planner.planStep(run, dag, new ArrayList<>(nodes.values()), 4_000L);
        applyDirectUpdates(nodes, p3);
        assertThat(nodes.get("wait").status()).isEqualTo(WorkflowNodeRunStatus.SUCCEEDED);
        assertThat(p3.tasksToDispatch()).extracting(c -> c.node().id()).containsExactly("indep");

        applyPlanAndCompleteTasks(nodes, p3, Map.of("indep", "{\"ok\":true}"), 4_500L);
        WorkflowDagExecutionPlanner.StepPlan p4 = planner.planStep(run, dag, new ArrayList<>(nodes.values()), 4_500L);
        assertThat(p4.runTerminalStatus()).isEqualTo(WorkflowRunStatus.FAILED);
        assertThat(p4.errorCode()).isEqualTo("UPSTREAM_ERR");
        assertThat(nodes.get("blocked").status()).isEqualTo(WorkflowNodeRunStatus.PENDING);
    }

    @Test
    void continueOnFailureToleratesNodeFailureAndSucceedsWorkflow() {
        WorkflowDag dag = new WorkflowDag(
                List.of(
                        WorkflowDagNode.taskBuilder("optionalStep", "def-opt").continueOnFailure(true).build(),
                        WorkflowDagNode.task("finalStep", "def-final")
                ),
                List.of(new WorkflowDagEdge("optionalStep", "finalStep"))
        );
        WorkflowRun run = runningRun("run-cof", "{}", dag, WorkflowFailurePolicy.FAIL_FAST, false);
        Map<String, WorkflowNodeRun> nodes = initNodes(run, dag);

        WorkflowDagExecutionPlanner.StepPlan p1 = planner.planStep(run, dag, new ArrayList<>(nodes.values()), 1_000L);
        markDispatched(nodes, p1, 1_000L);
        failNode(nodes, "optionalStep", "SOFT_FAIL", "可容忍异常", 1_200L);

        WorkflowDagExecutionPlanner.StepPlan p2 = planner.planStep(run, dag, new ArrayList<>(nodes.values()), 1_200L);
        assertThat(p2.cascadeCancelActiveTasks()).isFalse();
        assertThat(p2.tasksToDispatch()).extracting(c -> c.node().id()).containsExactly("finalStep");

        applyPlanAndCompleteTasks(nodes, p2, Map.of("finalStep", "{\"ok\":true}"), 1_500L);
        WorkflowDagExecutionPlanner.StepPlan p3 = planner.planStep(run, dag, new ArrayList<>(nodes.values()), 1_500L);
        assertThat(p3.runTerminalStatus()).isEqualTo(WorkflowRunStatus.SUCCEEDED);
    }

    @Test
    void computesResumeNodePlanForDefaultFailurePointAndExplicitSubgraphAndChainedReuse() {
        // 拓扑：a -> b -> c -> d，另有一条旁路 a -> e
        WorkflowDag dag = new WorkflowDag(
                List.of(
                        WorkflowDagNode.task("a", "def-a"),
                        WorkflowDagNode.task("b", "def-b"),
                        WorkflowDagNode.task("c", "def-c"),
                        WorkflowDagNode.task("d", "def-d"),
                        WorkflowDagNode.task("e", "def-e")
                ),
                List.of(
                        new WorkflowDagEdge("a", "b"),
                        new WorkflowDagEdge("b", "c"),
                        new WorkflowDagEdge("c", "d"),
                        new WorkflowDagEdge("a", "e")
                )
        );
        // R1：a(已二级复用 orig-exec-a)、b(exec-b)、e(exec-e) SUCCEEDED；c FAILED；d PENDING
        List<WorkflowNodeRun> sourceNodes = List.of(
                new WorkflowNodeRun("nr-a", "r1", "default", "a", WorkflowNodeType.TASK,
                        WorkflowNodeRunStatus.SUCCEEDED, "def-a", null, "orig-exec-a", null,
                        "{\"a\":1}", null, null, 1_000L, 1_100L, 1L, 1_000L, 1_100L),
                new WorkflowNodeRun("nr-b", "r1", "default", "b", WorkflowNodeType.TASK,
                        WorkflowNodeRunStatus.SUCCEEDED, "def-b", "exec-b", null, null,
                        "{\"b\":2}", null, null, 1_100L, 1_200L, 1L, 1_000L, 1_200L),
                new WorkflowNodeRun("nr-c", "r1", "default", "c", WorkflowNodeType.TASK,
                        WorkflowNodeRunStatus.FAILED, "def-c", "exec-c", null, null,
                        null, "BOOM", "c 失败", 1_200L, 1_300L, 1L, 1_000L, 1_300L),
                new WorkflowNodeRun("nr-d", "r1", "default", "d", WorkflowNodeType.TASK,
                        WorkflowNodeRunStatus.PENDING, "def-d", null, null, null,
                        null, null, null, null, null, 0L, 1_000L, 1_000L),
                new WorkflowNodeRun("nr-e", "r1", "default", "e", WorkflowNodeType.TASK,
                        WorkflowNodeRunStatus.SUCCEEDED, "def-e", "exec-e", null, null,
                        "{\"e\":5}", null, null, 1_100L, 1_250L, 1L, 1_000L, 1_250L)
        );

        // 1. 默认失败点续跑（fromNodeIds 为空）：a/b/e 全部复用，c/d 重置 PENDING
        List<WorkflowNodeRun> defaultPlan = WorkflowDagExecutionPlanner.buildResumedNodeRuns(
                "r2", "default", dag, sourceNodes, List.of(), () -> "id-" + java.util.UUID.randomUUID(), 2_000L);
        Map<String, WorkflowNodeRun> defaultById = new LinkedHashMap<>();
        defaultPlan.forEach(n -> defaultById.put(n.nodeId(), n));
        assertThat(defaultById.get("a").status()).isEqualTo(WorkflowNodeRunStatus.SUCCEEDED);
        assertThat(defaultById.get("a").executionId()).isNull();
        assertThat(defaultById.get("a").reusedFromExecutionId()).isEqualTo("orig-exec-a");
        assertThat(defaultById.get("a").outputJson()).isEqualTo("{\"a\":1}");
        assertThat(defaultById.get("b").status()).isEqualTo(WorkflowNodeRunStatus.SUCCEEDED);
        assertThat(defaultById.get("b").reusedFromExecutionId()).isEqualTo("exec-b");
        assertThat(defaultById.get("e").status()).isEqualTo(WorkflowNodeRunStatus.SUCCEEDED);
        assertThat(defaultById.get("e").reusedFromExecutionId()).isEqualTo("exec-e");
        assertThat(defaultById.get("c").status()).isEqualTo(WorkflowNodeRunStatus.PENDING);
        assertThat(defaultById.get("c").executionId()).isNull();
        assertThat(defaultById.get("c").errorCode()).isNull();
        assertThat(defaultById.get("d").status()).isEqualTo(WorkflowNodeRunStatus.PENDING);

        // 2. 显式指定从上游成功节点 b 重跑：a/e 仍复用，b 及其全部下游 c/d 均重置 PENDING
        List<WorkflowNodeRun> subPlan = WorkflowDagExecutionPlanner.buildResumedNodeRuns(
                "r3", "default", dag, sourceNodes, List.of("b"), () -> "id-" + java.util.UUID.randomUUID(), 2_000L);
        Map<String, WorkflowNodeRun> subById = new LinkedHashMap<>();
        subPlan.forEach(n -> subById.put(n.nodeId(), n));
        assertThat(subById.get("a").status()).isEqualTo(WorkflowNodeRunStatus.SUCCEEDED);
        assertThat(subById.get("e").status()).isEqualTo(WorkflowNodeRunStatus.SUCCEEDED);
        assertThat(subById.get("b").status()).isEqualTo(WorkflowNodeRunStatus.PENDING);
        assertThat(subById.get("b").reusedFromExecutionId()).isNull();
        assertThat(subById.get("b").outputJson()).isNull();
        assertThat(subById.get("c").status()).isEqualTo(WorkflowNodeRunStatus.PENDING);
        assertThat(subById.get("d").status()).isEqualTo(WorkflowNodeRunStatus.PENDING);

        // 3. 显式指定不存在的节点 ID：立即抛出 WORKFLOW_NODE_NOT_FOUND
        assertThatThrownBy(() -> WorkflowDagExecutionPlanner.buildResumedNodeRuns(
                "r4", "default", dag, sourceNodes, List.of("ghost"), () -> "id-x", 2_000L))
                .isInstanceOf(JobValidationException.class)
                .satisfies(ex -> assertThat(((JobValidationException) ex).errorCode())
                        .isEqualTo(JobValidationException.CODE_WORKFLOW_NODE_NOT_FOUND));
    }

    @Test
    void resumePreservesCausalOrderForContinueOnFailureAndReusesSkippedDiamondBranch() {
        // 1. continueOnFailure 链：a(FAILED, continueOnFailure=true) -> b(SUCCEEDED) -> c(FAILED)
        //    默认续跑时 a 需重算，必须级联重置 b 与 c，杜绝 c 在 a 完成前抢跑
        WorkflowDag cofDag = new WorkflowDag(
                List.of(
                        WorkflowDagNode.taskBuilder("a", "def-a").continueOnFailure(true).build(),
                        WorkflowDagNode.task("b", "def-b"),
                        WorkflowDagNode.task("c", "def-c")
                ),
                List.of(new WorkflowDagEdge("a", "b"), new WorkflowDagEdge("b", "c"))
        );
        List<WorkflowNodeRun> cofSrc = List.of(
                new WorkflowNodeRun("nr-a", "r1", "default", "a", WorkflowNodeType.TASK,
                        WorkflowNodeRunStatus.FAILED, "def-a", "ea", null, null,
                        null, "SOFT", "soft fail", 100L, 200L, 1L, 100L, 200L),
                new WorkflowNodeRun("nr-b", "r1", "default", "b", WorkflowNodeType.TASK,
                        WorkflowNodeRunStatus.SUCCEEDED, "def-b", "eb", null, null,
                        "{\"v\":1}", null, null, 200L, 300L, 1L, 100L, 300L),
                new WorkflowNodeRun("nr-c", "r1", "default", "c", WorkflowNodeType.TASK,
                        WorkflowNodeRunStatus.FAILED, "def-c", "ec", null, null,
                        null, "HARD", "hard fail", 300L, 400L, 1L, 100L, 400L)
        );
        List<WorkflowNodeRun> cofResumed = WorkflowDagExecutionPlanner.buildResumedNodeRuns(
                "r2", "default", cofDag, cofSrc, List.of(), () -> "id-" + java.util.UUID.randomUUID(), 500L);
        assertThat(cofResumed).extracting(WorkflowNodeRun::status)
                .containsOnly(WorkflowNodeRunStatus.PENDING);

        // 2. 菱形条件分支：route(S) -> high(S) -> merge(S) -> final(F)，且 route -> low(SKIPPED) -> merge
        WorkflowDag diamondDag = new WorkflowDag(
                List.of(
                        WorkflowDagNode.conditionBuilder("route")
                                .addBranch(WorkflowConditionBranch.cel("cel-high", "workflow.input.flag == true", "high"))
                                .defaultTargetNodeId("low")
                                .build(),
                        WorkflowDagNode.task("high", "def-high"),
                        WorkflowDagNode.task("low", "def-low"),
                        WorkflowDagNode.taskBuilder("merge", "def-merge")
                                .joinPolicy(WorkflowJoinPolicy.ALL_ACTIVE_SUCCESS).build(),
                        WorkflowDagNode.task("finalStep", "def-final")
                ),
                List.of(
                        new WorkflowDagEdge("route", "high"),
                        new WorkflowDagEdge("route", "low"),
                        new WorkflowDagEdge("high", "merge"),
                        new WorkflowDagEdge("low", "merge"),
                        new WorkflowDagEdge("merge", "finalStep")
                )
        );
        // 即使未装配 CEL 插件，parseFrozenDag 仍可安全解析固化快照结构供取消/断点续跑使用
        WorkflowDag parsedCelDag = planner.parseFrozenDag(jsonCodec.toJson(diamondDag));
        assertThat(parsedCelDag.nodes()).hasSize(5);

        List<WorkflowNodeRun> diamondSrc = List.of(
                new WorkflowNodeRun("nr-r", "r1", "default", "route", WorkflowNodeType.CONDITION,
                        WorkflowNodeRunStatus.SUCCEEDED, null, null, null, null,
                        "{\"selectedTargets\":[\"high\"]}", null, null, 100L, 100L, 1L, 100L, 100L),
                new WorkflowNodeRun("nr-h", "r1", "default", "high", WorkflowNodeType.TASK,
                        WorkflowNodeRunStatus.SUCCEEDED, "def-high", "eh", null, null,
                        "{\"h\":1}", null, null, 100L, 200L, 1L, 100L, 200L),
                new WorkflowNodeRun("nr-l", "r1", "default", "low", WorkflowNodeType.TASK,
                        WorkflowNodeRunStatus.SKIPPED, "def-low", null, null, null,
                        null, null, null, null, 100L, 1L, 100L, 100L),
                new WorkflowNodeRun("nr-m", "r1", "default", "merge", WorkflowNodeType.TASK,
                        WorkflowNodeRunStatus.SUCCEEDED, "def-merge", "em", null, null,
                        "{\"m\":2}", null, null, 200L, 300L, 1L, 100L, 300L),
                new WorkflowNodeRun("nr-f", "r1", "default", "finalStep", WorkflowNodeType.TASK,
                        WorkflowNodeRunStatus.FAILED, "def-final", "ef", null, null,
                        null, "ERR", "final fail", 300L, 400L, 1L, 100L, 400L)
        );
        // 默认续跑：route/high/merge 复用 SUCCEEDED，low 保持 SKIPPED 复用，仅 finalStep 重置 PENDING
        List<WorkflowNodeRun> diamondDefault = WorkflowDagExecutionPlanner.buildResumedNodeRuns(
                "r2", "default", parsedCelDag, diamondSrc, List.of(), () -> "id-" + java.util.UUID.randomUUID(), 500L);
        Map<String, WorkflowNodeRun> byIdDefault = new LinkedHashMap<>();
        diamondDefault.forEach(n -> byIdDefault.put(n.nodeId(), n));
        assertThat(byIdDefault.get("route").status()).isEqualTo(WorkflowNodeRunStatus.SUCCEEDED);
        assertThat(byIdDefault.get("high").status()).isEqualTo(WorkflowNodeRunStatus.SUCCEEDED);
        assertThat(byIdDefault.get("low").status()).isEqualTo(WorkflowNodeRunStatus.SKIPPED);
        assertThat(byIdDefault.get("merge").status()).isEqualTo(WorkflowNodeRunStatus.SUCCEEDED);
        assertThat(byIdDefault.get("finalStep").status()).isEqualTo(WorkflowNodeRunStatus.PENDING);

        // 显式从 route 重跑：下游含原 SKIPPED 的 low 与 merge 均须级联重置为 PENDING
        List<WorkflowNodeRun> diamondFromRoute = WorkflowDagExecutionPlanner.buildResumedNodeRuns(
                "r3", "default", parsedCelDag, diamondSrc, List.of("route"), () -> "id-" + java.util.UUID.randomUUID(), 500L);
        assertThat(diamondFromRoute).extracting(WorkflowNodeRun::status)
                .containsOnly(WorkflowNodeRunStatus.PENDING);
    }

    private WorkflowRun runningRun(String id, String inputJson, WorkflowDag dag) {
        return runningRun(id, inputJson, dag, WorkflowFailurePolicy.FAIL_FAST, false);
    }

    private WorkflowRun runningRun(String id,
                                   String inputJson,
                                   WorkflowDag dag,
                                   WorkflowFailurePolicy failurePolicy,
                                   boolean cancelRequested) {
        return new WorkflowRun(
                id, "default", "wf-1", "demo-wf", TriggerSource.MANUAL, "tester",
                WorkflowRunStatus.RUNNING, failurePolicy,
                1_000L, 1_000L, null, cancelRequested, null, inputJson, jsonCodec.toJson(dag),
                null, null, null, null, 1L, 1_000L, 1_000L
        );
    }

    private static void failNode(Map<String, WorkflowNodeRun> nodes,
                                 String nodeId,
                                 String errorCode,
                                 String errorMessage,
                                 long nowMs) {
        WorkflowNodeRun prev = nodes.get(nodeId);
        nodes.put(nodeId, new WorkflowNodeRun(
                prev.id(), prev.runId(), prev.tenantId(), prev.nodeId(), prev.nodeType(),
                WorkflowNodeRunStatus.FAILED, prev.definitionKey(), prev.executionId(), null, null,
                null, errorCode, errorMessage, prev.startedAt(), nowMs, prev.version() + 1L, prev.createdAt(), nowMs
        ));
    }

    private static void cancelNode(Map<String, WorkflowNodeRun> nodes, String nodeId, long nowMs) {
        WorkflowNodeRun prev = nodes.get(nodeId);
        nodes.put(nodeId, new WorkflowNodeRun(
                prev.id(), prev.runId(), prev.tenantId(), prev.nodeId(), prev.nodeType(),
                WorkflowNodeRunStatus.CANCELLED, prev.definitionKey(), prev.executionId(), null, null,
                null, "CANCELLED", "级联取消", prev.startedAt(), nowMs, prev.version() + 1L, prev.createdAt(), nowMs
        ));
    }

    private static Map<String, WorkflowNodeRun> initNodes(WorkflowRun run, WorkflowDag dag) {
        Map<String, WorkflowNodeRun> map = new LinkedHashMap<>();
        for (WorkflowDagNode n : dag.nodes()) {
            map.put(n.id(), new WorkflowNodeRun(
                    "nr-" + n.id(), run.id(), run.tenantId(), n.id(), n.type(),
                    WorkflowNodeRunStatus.PENDING, n.definitionKey(), null, null, null,
                    null, null, null, null, null, 0L, 1_000L, 1_000L
            ));
        }
        return map;
    }

    private static void applyDirectUpdates(Map<String, WorkflowNodeRun> nodes, WorkflowDagExecutionPlanner.StepPlan plan) {
        for (WorkflowNodeRun updated : plan.directNodeUpdates()) {
            nodes.put(updated.nodeId(), updated);
        }
    }

    private static void markDispatched(Map<String, WorkflowNodeRun> nodes,
                                       WorkflowDagExecutionPlanner.StepPlan plan,
                                       long nowMs) {
        applyDirectUpdates(nodes, plan);
        for (WorkflowDagExecutionPlanner.TaskDispatchCommand cmd : plan.tasksToDispatch()) {
            WorkflowNodeRun prev = nodes.get(cmd.node().id());
            nodes.put(cmd.node().id(), new WorkflowNodeRun(
                    prev.id(), prev.runId(), prev.tenantId(), prev.nodeId(), prev.nodeType(),
                    WorkflowNodeRunStatus.RUNNING, prev.definitionKey(), "exec-" + prev.nodeId(), null, null,
                    null, null, null, nowMs, null, prev.version() + 1L, prev.createdAt(), nowMs
            ));
        }
    }

    private static void completeNode(Map<String, WorkflowNodeRun> nodes, String nodeId, String outputJson, long nowMs) {
        WorkflowNodeRun prev = nodes.get(nodeId);
        nodes.put(nodeId, new WorkflowNodeRun(
                prev.id(), prev.runId(), prev.tenantId(), prev.nodeId(), prev.nodeType(),
                WorkflowNodeRunStatus.SUCCEEDED, prev.definitionKey(), prev.executionId(), null, null,
                outputJson, null, null, prev.startedAt(), nowMs, prev.version() + 1L, prev.createdAt(), nowMs
        ));
    }

    private static void applyPlanAndCompleteTasks(Map<String, WorkflowNodeRun> nodes,
                                                  WorkflowDagExecutionPlanner.StepPlan plan,
                                                  Map<String, String> outputs,
                                                  long finishMs) {
        markDispatched(nodes, plan, finishMs - 50L);
        for (Map.Entry<String, String> e : outputs.entrySet()) {
            completeNode(nodes, e.getKey(), e.getValue(), finishMs);
        }
    }
}
