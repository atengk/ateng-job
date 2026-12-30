package io.github.atengk.job.core.workflow;

import io.github.atengk.job.core.exception.JobValidationException;
import io.github.atengk.job.core.model.ConditionExpressionType;
import io.github.atengk.job.core.model.ConditionMatchMode;
import io.github.atengk.job.core.model.WorkflowConditionBranch;
import io.github.atengk.job.core.model.WorkflowDag;
import io.github.atengk.job.core.model.WorkflowDagEdge;
import io.github.atengk.job.core.model.WorkflowDagNode;
import io.github.atengk.job.core.model.WorkflowEvaluationContext;
import io.github.atengk.job.core.model.WorkflowFailurePolicy;
import io.github.atengk.job.core.model.WorkflowJoinPolicy;
import io.github.atengk.job.core.model.WorkflowNodeRun;
import io.github.atengk.job.core.model.WorkflowNodeRunStatus;
import io.github.atengk.job.core.model.WorkflowNodeSnapshot;
import io.github.atengk.job.core.model.WorkflowNodeType;
import io.github.atengk.job.core.model.WorkflowRun;
import io.github.atengk.job.core.model.WorkflowRunStatus;
import io.github.atengk.job.core.spi.JobJsonCodec;
import io.github.atengk.job.core.spi.WorkflowConditionEvaluator;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * 纯内核、无状态、确定性的 {@link WorkflowRun} DAG 状态机步进规划器。
 *
 * <p>严格基于创建瞬间固化的 {@link WorkflowDag} 快照（{@code dag_snapshot_json}）与当前全量
 * {@link WorkflowNodeRun} 状态，在单次内存不动点循环内完成以下所有推进裁决，供多方言 JDBC 存储层同事务原子落盘：</p>
 * <ol>
 *   <li>唤醒已到期（{@code resume_at <= nowMs}）的 {@code WAITING_DELAY} 定时挂起节点为 {@code SUCCEEDED}；</li>
 *   <li>按上游有向边结果（含 {@code CONDITION} 的 {@code selectedTargets} 路由结果）与节点声明的
 *       {@link WorkflowJoinPolicy}（{@code ALL_SUCCESS} / {@code ALL_ACTIVE_SUCCESS} / {@code ALL_DONE}）
 *       执行不动点传播，自动将未命中分支的独占下游置为 {@code SKIPPED} 且根治菱形汇合死锁；</li>
 *   <li>即时求值就绪的 {@code CONDITION} 节点（内置 {@code RULE_TREE} 与可选插件 {@code CEL}），记录结构化路由输出；</li>
 *   <li>将就绪的 {@code DELAY} 节点置为 {@code WAITING_DELAY}（零线程/零槽位，仅写入 {@code resume_at}）；</li>
 *   <li>使用 {@link WorkflowParamTemplateEvaluator} 为就绪的 {@code TASK} 节点渲染声明式 {@code ${...}} 入参快照并输出派发指令；</li>
 *   <li>在全部节点进入终态后判定 {@link WorkflowRun} 的最终收敛状态（{@code SUCCEEDED} / {@code FAILED} / {@code CANCELLED}）。</li>
 * </ol>
 *
 * @author Ateng
 * @since 2026-12-30
 */
public final class WorkflowDagExecutionPlanner {

    private final JobJsonCodec jsonCodec;
    private final Map<ConditionExpressionType, WorkflowConditionEvaluator> evaluators;
    private final WorkflowParamTemplateEvaluator templateEvaluator;

    public WorkflowDagExecutionPlanner(JobJsonCodec jsonCodec,
                                       Collection<WorkflowConditionEvaluator> evaluators) {
        this.jsonCodec = Objects.requireNonNull(jsonCodec, "jsonCodec 不能为空");
        Map<ConditionExpressionType, WorkflowConditionEvaluator> map = new EnumMap<>(ConditionExpressionType.class);
        map.put(ConditionExpressionType.RULE_TREE, new RuleTreeConditionEvaluator(this.jsonCodec));
        if (evaluators != null) {
            for (WorkflowConditionEvaluator evaluator : evaluators) {
                if (evaluator != null && evaluator.supportedType() != null) {
                    map.put(evaluator.supportedType(), evaluator);
                }
            }
        }
        this.evaluators = Collections.unmodifiableMap(map);
        this.templateEvaluator = new WorkflowParamTemplateEvaluator(this.jsonCodec);
    }

    /**
     * 解析 {@link WorkflowRun#dagSnapshotJson()} 为强类型 {@link WorkflowDag}（仅使用固化快照，绝不读取在线定义）。
     */
    public WorkflowDag parseFrozenDag(String dagSnapshotJson) {
        WorkflowDagValidator validator = new WorkflowDagValidator(
                jsonCodec, Integer.MAX_VALUE, evaluators.values());
        return validator.parseAndValidate(null, dagSnapshotJson, null).dag();
    }

    /**
     * 执行一轮完整的 DAG 不动点步进规划，返回本轮需持久化的节点状态更新、待派发 {@code TASK} 指令与工作流终态裁决。
     *
     * @param run      当前 {@link WorkflowRun} 快照（须处于 {@code RUNNING} 态）
     * @param dag      从 {@code run.dagSnapshotJson()} 解析的固化拓扑
     * @param nodeRuns 当前全部 {@link WorkflowNodeRun} 记录
     * @param nowMs    当前校准 UTC 毫秒时间戳
     * @return 本轮推进规划结果
     */
    public StepPlan planStep(WorkflowRun run,
                             WorkflowDag dag,
                             List<WorkflowNodeRun> nodeRuns,
                             long nowMs) {
        Objects.requireNonNull(run, "run 不能为空");
        Objects.requireNonNull(dag, "dag 不能为空");
        Objects.requireNonNull(nodeRuns, "nodeRuns 不能为空");

        // 1. 索引固化拓扑节点、入度邻接表与当前节点运行态
        Map<String, WorkflowDagNode> nodeDefs = new LinkedHashMap<>(dag.nodes().size() * 2);
        Map<String, List<String>> incomingMap = new LinkedHashMap<>(dag.nodes().size() * 2);
        for (WorkflowDagNode def : dag.nodes()) {
            nodeDefs.put(def.id(), def);
            incomingMap.put(def.id(), new ArrayList<>());
        }
        for (WorkflowDagEdge edge : dag.edges()) {
            List<String> incoming = incomingMap.get(edge.to());
            if (incoming != null) {
                incoming.add(edge.from());
            }
        }

        Map<String, MutableNodeState> states = new LinkedHashMap<>(nodeRuns.size() * 2);
        for (WorkflowNodeRun nr : nodeRuns) {
            states.put(nr.nodeId(), MutableNodeState.from(nr));
        }

        Map<String, Set<String>> selectedTargetsCache = new LinkedHashMap<>();
        Object parsedRunInput = parseJsonQuietly(run.inputJson());
        List<TaskDispatchCommand> tasksToDispatch = new ArrayList<>();

        // 2. 唤醒已到期（resume_at <= nowMs）的 WAITING_DELAY 定时节点
        for (MutableNodeState state : states.values()) {
            if (state.status == WorkflowNodeRunStatus.WAITING_DELAY
                    && state.resumeAt != null
                    && state.resumeAt <= nowMs) {
                state.status = WorkflowNodeRunStatus.SUCCEEDED;
                state.finishedAt = nowMs;
                state.dirty = true;
            }
        }

        // 3. 判定当前是否处于失败止损或取消中止态（FAIL_FAST 或 cancelRequested 禁止派发任何新节点）
        boolean hasHardFailure = detectHardFailure(nodeDefs, states);
        boolean stopNewDispatch = run.cancelRequested()
                || (hasHardFailure && run.failurePolicy() == WorkflowFailurePolicy.FAIL_FAST);

        // 4. 不动点循环推进：依次传播 SKIPPED、求值 CONDITION、激活 DELAY、规划 TASK 派发
        boolean changed = true;
        while (!stopNewDispatch && changed) {
            changed = false;
            for (WorkflowDagNode nodeDef : dag.nodes()) {
                MutableNodeState state = states.get(nodeDef.id());
                if (state == null || state.status != WorkflowNodeRunStatus.PENDING) {
                    continue;
                }
                Readiness readiness = evaluateReadiness(
                        nodeDef, incomingMap.get(nodeDef.id()), nodeDefs, states, selectedTargetsCache);
                if (readiness == Readiness.WAITING || readiness == Readiness.BLOCKED) {
                    continue;
                }
                if (readiness == Readiness.SKIP) {
                    state.status = WorkflowNodeRunStatus.SKIPPED;
                    state.finishedAt = nowMs;
                    state.dirty = true;
                    changed = true;
                    continue;
                }

                // readiness == READY
                switch (nodeDef.type()) {
                    case CONDITION -> {
                        WorkflowEvaluationContext ctx = buildEvaluationContext(run, parsedRunInput, states);
                        evaluateConditionNode(nodeDef, state, ctx, nowMs, selectedTargetsCache);
                        if (state.status == WorkflowNodeRunStatus.FAILED) {
                            hasHardFailure = true;
                            if (run.failurePolicy() == WorkflowFailurePolicy.FAIL_FAST) {
                                stopNewDispatch = true;
                            }
                        }
                        changed = true;
                    }
                    case DELAY -> {
                        long resumeAt = nowMs + nodeDef.delayMs();
                        state.status = WorkflowNodeRunStatus.WAITING_DELAY;
                        state.startedAt = nowMs;
                        state.resumeAt = resumeAt;
                        state.dirty = true;
                        changed = true;
                    }
                    case TASK -> {
                        WorkflowEvaluationContext ctx = buildEvaluationContext(run, parsedRunInput, states);
                        if (planTaskDispatch(nodeDef, state, ctx, nowMs, tasksToDispatch)) {
                            // 占位标记为 RUNNING，确保同轮循环内不重复派发且下游保持 WAITING
                            state.status = WorkflowNodeRunStatus.RUNNING;
                            state.startedAt = nowMs;
                            state.dirty = true;
                        } else {
                            // 参数模板求值失败，节点立即进入 FAILED
                            if (!nodeDef.continueOnFailure()) {
                                hasHardFailure = true;
                                if (run.failurePolicy() == WorkflowFailurePolicy.FAIL_FAST) {
                                    stopNewDispatch = true;
                                }
                            }
                        }
                        changed = true;
                    }
                }
                if (stopNewDispatch) {
                    break;
                }
            }
        }

        // 5. 收集变更节点快照（TASK 派发节点交由调用方落库 JobExecution 后同步更新 executionId，其余直接落盘）
        Set<String> dispatchedTaskNodeIds = new LinkedHashSet<>(tasksToDispatch.size() * 2);
        for (TaskDispatchCommand cmd : tasksToDispatch) {
            dispatchedTaskNodeIds.add(cmd.node().id());
        }
        List<WorkflowNodeRun> directNodeUpdates = new ArrayList<>();
        for (MutableNodeState state : states.values()) {
            if (state.dirty && !dispatchedTaskNodeIds.contains(state.original.nodeId())) {
                directNodeUpdates.add(state.toNodeRun(nowMs));
            }
        }

        // 6. 评估工作流运行实例终态收敛
        Convergence convergence = evaluateConvergence(run, nodeDefs, states);
        return new StepPlan(
                directNodeUpdates,
                tasksToDispatch,
                convergence.terminalStatus(),
                convergence.resultSummary(),
                convergence.errorCode(),
                convergence.errorMessage()
        );
    }

    // ===== 1. 入度汇聚与有向边结果判定 =====

    private Readiness evaluateReadiness(WorkflowDagNode targetDef,
                                        List<String> incomingNodeIds,
                                        Map<String, WorkflowDagNode> nodeDefs,
                                        Map<String, MutableNodeState> states,
                                        Map<String, Set<String>> selectedTargetsCache) {
        if (incomingNodeIds == null || incomingNodeIds.isEmpty()) {
            return Readiness.READY;
        }
        int succeededEdges = 0;
        int skippedEdges = 0;
        int hardFailedEdges = 0;

        for (String predId : incomingNodeIds) {
            MutableNodeState predState = states.get(predId);
            WorkflowDagNode predDef = nodeDefs.get(predId);
            if (predState == null || predDef == null || predState.status.isActive()) {
                return Readiness.WAITING;
            }
            EdgeOutcome edgeOutcome = resolveEdgeOutcome(predDef, predState, targetDef.id(), selectedTargetsCache);
            switch (edgeOutcome) {
                case SUCCEEDED -> succeededEdges++;
                case SKIPPED -> skippedEdges++;
                case HARD_FAILED -> hardFailedEdges++;
            }
        }

        WorkflowJoinPolicy joinPolicy = targetDef.joinPolicy();
        return switch (joinPolicy) {
            case ALL_SUCCESS -> {
                if (hardFailedEdges > 0) {
                    yield Readiness.BLOCKED;
                }
                if (skippedEdges > 0) {
                    yield Readiness.SKIP;
                }
                yield Readiness.READY;
            }
            case ALL_ACTIVE_SUCCESS -> {
                if (hardFailedEdges > 0) {
                    yield Readiness.BLOCKED;
                }
                yield succeededEdges > 0 ? Readiness.READY : Readiness.SKIP;
            }
            case ALL_DONE -> Readiness.READY;
        };
    }

    private EdgeOutcome resolveEdgeOutcome(WorkflowDagNode predDef,
                                           MutableNodeState predState,
                                           String targetNodeId,
                                           Map<String, Set<String>> selectedTargetsCache) {
        return switch (predState.status) {
            case SKIPPED -> EdgeOutcome.SKIPPED;
            case CANCELLED -> EdgeOutcome.HARD_FAILED;
            case FAILED -> predDef.continueOnFailure() ? EdgeOutcome.SUCCEEDED : EdgeOutcome.HARD_FAILED;
            case SUCCEEDED -> {
                if (predDef.type() == WorkflowNodeType.CONDITION) {
                    Set<String> selected = selectedTargetsCache.computeIfAbsent(
                            predDef.id(), id -> parseConditionSelectedTargets(predState.outputJson));
                    yield selected.contains(targetNodeId) ? EdgeOutcome.SUCCEEDED : EdgeOutcome.SKIPPED;
                }
                yield EdgeOutcome.SUCCEEDED;
            }
            default -> EdgeOutcome.HARD_FAILED;
        };
    }

    // ===== 2. CONDITION 节点求值与 TASK 模板渲染 =====

    private void evaluateConditionNode(WorkflowDagNode nodeDef,
                                       MutableNodeState state,
                                       WorkflowEvaluationContext context,
                                       long nowMs,
                                       Map<String, Set<String>> selectedTargetsCache) {
        ConditionMatchMode mode = nodeDef.matchMode() != null
                ? nodeDef.matchMode()
                : ConditionMatchMode.FIRST_MATCH;
        Set<String> selectedTargets = new LinkedHashSet<>();
        List<String> matchedBranches = new ArrayList<>();
        boolean usedDefault = false;

        try {
            for (int i = 0; i < nodeDef.branches().size(); i++) {
                WorkflowConditionBranch branch = nodeDef.branches().get(i);
                ConditionExpressionType exprType = branch.expressionType() != null
                        ? branch.expressionType()
                        : ConditionExpressionType.RULE_TREE;
                WorkflowConditionEvaluator evaluator = evaluators.get(exprType);
                if (evaluator == null) {
                    throw new JobValidationException(
                            JobValidationException.CODE_EXPRESSION_ENGINE_UNAVAILABLE,
                            "CONDITION 节点 [" + nodeDef.id() + "] 所需表达式引擎不可用: " + exprType
                    );
                }
                if (evaluator.evaluate(branch.expression(), context)) {
                    selectedTargets.add(branch.targetNodeId());
                    matchedBranches.add(branch.name() != null ? branch.name() : ("branch-" + i));
                    if (mode == ConditionMatchMode.FIRST_MATCH) {
                        break;
                    }
                }
            }
            if (selectedTargets.isEmpty() && nodeDef.defaultTargetNodeId() != null) {
                selectedTargets.add(nodeDef.defaultTargetNodeId());
                usedDefault = true;
            }
            Map<String, Object> routingOutput = new LinkedHashMap<>(4);
            routingOutput.put("selectedTargets", List.copyOf(selectedTargets));
            routingOutput.put("matchedBranches", List.copyOf(matchedBranches));
            routingOutput.put("usedDefault", usedDefault);
            state.status = WorkflowNodeRunStatus.SUCCEEDED;
            state.startedAt = nowMs;
            state.finishedAt = nowMs;
            state.outputJson = jsonCodec.toJson(routingOutput);
            state.errorCode = null;
            state.errorMessage = null;
            state.dirty = true;
            selectedTargetsCache.put(nodeDef.id(), Collections.unmodifiableSet(selectedTargets));
        } catch (JobValidationException ex) {
            state.status = WorkflowNodeRunStatus.FAILED;
            state.startedAt = nowMs;
            state.finishedAt = nowMs;
            state.errorCode = ex.errorCode();
            state.errorMessage = truncate(ex.getMessage(), 2048);
            state.dirty = true;
        } catch (RuntimeException ex) {
            state.status = WorkflowNodeRunStatus.FAILED;
            state.startedAt = nowMs;
            state.finishedAt = nowMs;
            state.errorCode = JobValidationException.CODE_WORKFLOW_INVALID_CONDITION;
            state.errorMessage = truncate("CONDITION 节点求值异常: " + ex.getMessage(), 2048);
            state.dirty = true;
        }
    }

    private boolean planTaskDispatch(WorkflowDagNode nodeDef,
                                     MutableNodeState state,
                                     WorkflowEvaluationContext context,
                                     long nowMs,
                                     List<TaskDispatchCommand> tasksToDispatch) {
        try {
            String renderedParams = nodeDef.paramsTemplate() != null
                    ? templateEvaluator.render(nodeDef.paramsTemplate(), context)
                    : null;
            tasksToDispatch.add(new TaskDispatchCommand(nodeDef, renderedParams));
            return true;
        } catch (JobValidationException ex) {
            state.status = WorkflowNodeRunStatus.FAILED;
            state.startedAt = nowMs;
            state.finishedAt = nowMs;
            state.errorCode = ex.errorCode();
            state.errorMessage = truncate(ex.getMessage(), 2048);
            state.dirty = true;
            return false;
        } catch (RuntimeException ex) {
            state.status = WorkflowNodeRunStatus.FAILED;
            state.startedAt = nowMs;
            state.finishedAt = nowMs;
            state.errorCode = JobValidationException.CODE_WORKFLOW_PARAM_TEMPLATE_ERROR;
            state.errorMessage = truncate("TASK 参数模板求值异常: " + ex.getMessage(), 2048);
            state.dirty = true;
            return false;
        }
    }

    // ===== 3. 上下文构建与终态收敛判定 =====

    private WorkflowEvaluationContext buildEvaluationContext(WorkflowRun run,
                                                             Object parsedRunInput,
                                                             Map<String, MutableNodeState> states) {
        Map<String, WorkflowNodeSnapshot> snapshots = new LinkedHashMap<>(states.size() * 2);
        for (Map.Entry<String, MutableNodeState> entry : states.entrySet()) {
            MutableNodeState st = entry.getValue();
            snapshots.put(entry.getKey(), new WorkflowNodeSnapshot(
                    entry.getKey(),
                    st.status.name(),
                    parseJsonQuietly(st.outputJson),
                    st.errorCode
            ));
        }
        return new WorkflowEvaluationContext(
                run.id(),
                run.workflowKey(),
                run.tenantId(),
                parsedRunInput,
                snapshots
        );
    }

    private Convergence evaluateConvergence(WorkflowRun run,
                                            Map<String, WorkflowDagNode> nodeDefs,
                                            Map<String, MutableNodeState> states) {
        int total = states.size();
        int running = 0;
        int waitingDelay = 0;
        int pending = 0;
        int succeeded = 0;
        int skipped = 0;
        int failed = 0;
        int cancelled = 0;
        int hardFailed = 0;
        String firstFailCode = null;
        String firstFailMessage = null;

        for (Map.Entry<String, MutableNodeState> entry : states.entrySet()) {
            MutableNodeState st = entry.getValue();
            WorkflowDagNode def = nodeDefs.get(entry.getKey());
            switch (st.status) {
                case PENDING -> pending++;
                case RUNNING -> running++;
                case WAITING_DELAY -> waitingDelay++;
                case SUCCEEDED -> succeeded++;
                case SKIPPED -> skipped++;
                case CANCELLED -> {
                    cancelled++;
                    if (firstFailCode == null) {
                        firstFailCode = st.errorCode != null ? st.errorCode : "CANCELLED";
                        firstFailMessage = st.errorMessage != null ? st.errorMessage : "工作流节点已取消: " + entry.getKey();
                    }
                }
                case FAILED -> {
                    failed++;
                    boolean tolerated = def != null && def.continueOnFailure();
                    if (!tolerated) {
                        hardFailed++;
                        if (firstFailCode == null) {
                            firstFailCode = st.errorCode != null ? st.errorCode : "WORKFLOW_NODE_FAILED";
                            firstFailMessage = st.errorMessage != null
                                    ? st.errorMessage
                                    : "工作流节点执行失败: " + entry.getKey();
                        }
                    }
                }
            }
        }

        if (running > 0 || waitingDelay > 0) {
            return Convergence.active();
        }

        String summary = "total=" + total
                + ", succeeded=" + succeeded
                + ", skipped=" + skipped
                + ", failed=" + failed
                + ", cancelled=" + cancelled;

        if (run.cancelRequested() || (cancelled > 0 && hardFailed == 0)) {
            return new Convergence(
                    WorkflowRunStatus.CANCELLED,
                    summary,
                    firstFailCode != null ? firstFailCode : "CANCELLED",
                    firstFailMessage != null ? firstFailMessage : "工作流运行实例已取消"
            );
        }
        if (hardFailed > 0 || pending > 0) {
            return new Convergence(
                    WorkflowRunStatus.FAILED,
                    summary,
                    firstFailCode != null ? firstFailCode : "WORKFLOW_NODE_FAILED",
                    firstFailMessage != null ? firstFailMessage : "存在未收敛节点，工作流以失败终止"
            );
        }
        return new Convergence(WorkflowRunStatus.SUCCEEDED, summary, null, null);
    }

    private static boolean detectHardFailure(Map<String, WorkflowDagNode> nodeDefs,
                                             Map<String, MutableNodeState> states) {
        for (Map.Entry<String, MutableNodeState> entry : states.entrySet()) {
            MutableNodeState st = entry.getValue();
            if (st.status == WorkflowNodeRunStatus.CANCELLED) {
                return true;
            }
            if (st.status == WorkflowNodeRunStatus.FAILED) {
                WorkflowDagNode def = nodeDefs.get(entry.getKey());
                if (def == null || !def.continueOnFailure()) {
                    return true;
                }
            }
        }
        return false;
    }

    private Set<String> parseConditionSelectedTargets(String outputJson) {
        Object parsed = parseJsonQuietly(outputJson);
        if (!(parsed instanceof Map<?, ?> map)) {
            return Set.of();
        }
        Object rawTargets = map.get("selectedTargets");
        if (!(rawTargets instanceof List<?> list)) {
            return Set.of();
        }
        Set<String> targets = new LinkedHashSet<>(list.size() * 2);
        for (Object elem : list) {
            if (elem instanceof String s && !s.isBlank()) {
                targets.add(s.trim());
            }
        }
        return Collections.unmodifiableSet(targets);
    }

    private Object parseJsonQuietly(String json) {
        if (json == null || json.isBlank()) {
            return null;
        }
        try {
            return jsonCodec.fromJson(json, Object.class);
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    private static String truncate(String text, int maxLen) {
        if (text == null || text.length() <= maxLen) {
            return text;
        }
        return text.substring(0, maxLen);
    }

    // ===== 4. 规划输出模型 =====

    /**
     * 本轮需由存储层同事务落盘派发的 {@code TASK} 节点指令。
     *
     * @param node                 节点拓扑定义
     * @param renderedParamsJson   已渲染的入参快照 JSON（若节点未声明 {@code paramsTemplate} 则为空，由存储层继承定义默认入参）
     */
    public record TaskDispatchCommand(
            WorkflowDagNode node,
            String renderedParamsJson
    ) {
    }

    /**
     * 单轮步进规划完整输出。
     */
    public record StepPlan(
            List<WorkflowNodeRun> directNodeUpdates,
            List<TaskDispatchCommand> tasksToDispatch,
            WorkflowRunStatus runTerminalStatus,
            String resultSummary,
            String errorCode,
            String errorMessage
    ) {
        public StepPlan {
            directNodeUpdates = directNodeUpdates == null ? List.of() : List.copyOf(directNodeUpdates);
            tasksToDispatch = tasksToDispatch == null ? List.of() : List.copyOf(tasksToDispatch);
        }

        public boolean hasChanges() {
            return !directNodeUpdates.isEmpty() || !tasksToDispatch.isEmpty() || runTerminalStatus != null;
        }
    }

    private enum Readiness {
        WAITING,
        READY,
        SKIP,
        BLOCKED
    }

    private enum EdgeOutcome {
        SUCCEEDED,
        SKIPPED,
        HARD_FAILED
    }

    private record Convergence(
            WorkflowRunStatus terminalStatus,
            String resultSummary,
            String errorCode,
            String errorMessage
    ) {
        static Convergence active() {
            return new Convergence(null, null, null, null);
        }
    }

    private static final class MutableNodeState {
        final WorkflowNodeRun original;
        WorkflowNodeRunStatus status;
        Long resumeAt;
        String outputJson;
        String errorCode;
        String errorMessage;
        Long startedAt;
        Long finishedAt;
        boolean dirty;

        private MutableNodeState(WorkflowNodeRun original) {
            this.original = original;
            this.status = original.status();
            this.resumeAt = original.resumeAt();
            this.outputJson = original.outputJson();
            this.errorCode = original.errorCode();
            this.errorMessage = original.errorMessage();
            this.startedAt = original.startedAt();
            this.finishedAt = original.finishedAt();
            this.dirty = false;
        }

        static MutableNodeState from(WorkflowNodeRun nr) {
            return new MutableNodeState(nr);
        }

        WorkflowNodeRun toNodeRun(long nowMs) {
            return new WorkflowNodeRun(
                    original.id(),
                    original.runId(),
                    original.tenantId(),
                    original.nodeId(),
                    original.nodeType(),
                    status,
                    original.definitionKey(),
                    original.executionId(),
                    original.reusedFromExecutionId(),
                    resumeAt,
                    outputJson,
                    errorCode,
                    errorMessage,
                    startedAt,
                    finishedAt,
                    original.version() + 1L,
                    original.createdAt(),
                    nowMs
            );
        }
    }
}
