package io.github.atengk.job.core.workflow;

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

    private WorkflowRun runningRun(String id, String inputJson, WorkflowDag dag) {
        return new WorkflowRun(
                id, "default", "wf-1", "demo-wf", TriggerSource.MANUAL, "tester",
                WorkflowRunStatus.RUNNING, WorkflowFailurePolicy.FAIL_FAST,
                1_000L, 1_000L, null, false, null, inputJson, jsonCodec.toJson(dag),
                null, null, null, null, 1L, 1_000L, 1_000L
        );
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
