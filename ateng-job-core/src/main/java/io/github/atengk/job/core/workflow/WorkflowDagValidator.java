package io.github.atengk.job.core.workflow;

import io.github.atengk.job.core.exception.JobValidationException;
import io.github.atengk.job.core.model.ConditionExpressionType;
import io.github.atengk.job.core.model.ConditionMatchMode;
import io.github.atengk.job.core.model.JobInputValidator;
import io.github.atengk.job.core.model.WorkflowConditionBranch;
import io.github.atengk.job.core.model.WorkflowDag;
import io.github.atengk.job.core.model.WorkflowDagEdge;
import io.github.atengk.job.core.model.WorkflowDagNode;
import io.github.atengk.job.core.model.WorkflowDefaults;
import io.github.atengk.job.core.model.WorkflowJoinPolicy;
import io.github.atengk.job.core.model.WorkflowNodePosition;
import io.github.atengk.job.core.model.WorkflowNodeType;
import io.github.atengk.job.core.spi.DefaultJobJsonCodec;
import io.github.atengk.job.core.spi.JobJsonCodec;
import io.github.atengk.job.core.spi.WorkflowConditionEvaluator;
import io.github.atengk.job.core.store.JobDefinitionStore;

import java.math.BigDecimal;
import java.util.ArrayDeque;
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
import java.util.regex.Pattern;

/**
 * 内核强 {@link WorkflowDag} 解析与结构/防环/引用校验器。
 *
 * <p>集中执行以下六层硬性校验，任何一项违规均立即抛出携精准结构化错误码的 {@link JobValidationException}：</p>
 * <ol>
 *   <li><strong>节点规模与类型护栏</strong>：非空图、单图节点数不超过上限（默认 200，超限抛
 *       {@code WORKFLOW_NODE_LIMIT_EXCEEDED}）、精准限定 {@code TASK} / {@code CONDITION} / {@code DELAY} 三类节点
 *       （未知类型抛 {@code UNKNOWN_WORKFLOW_NODE_TYPE}）；</li>
 *   <li><strong>节点属性与汇聚策略校验</strong>：校验节点 ID 格式与唯一性、合法 {@link WorkflowJoinPolicy}、
 *       {@code TASK} 必填 {@code definitionKey} 与合法 JSON 参数模板、{@code DELAY} 合法正延迟时长；</li>
 *   <li><strong>条件表达式引擎与语法预校验</strong>：校验 {@code CONDITION} 节点有序分支，调用注册的
 *       {@link WorkflowConditionEvaluator} 预检语法；若使用 {@code CEL} 但未注册对应插件立即返回
 *       {@code EXPRESSION_ENGINE_UNAVAILABLE}；</li>
 *   <li><strong>边与条件分支双向一致性校验</strong>：拒绝悬空起终点、重复边、自环，并强制校验
 *       {@code CONDITION} 节点的每个分支目标及默认分支目标均对应已声明出边，且不存在未绑定分支的悬空出边
 *       （违规抛 {@code WORKFLOW_INVALID_EDGE}）；</li>
 *   <li><strong>Kahn 拓扑排序防环</strong>：线性时间计算拓扑序，检测任意直接或间接环路并抛出
 *       {@code WORKFLOW_DAG_CYCLE}；</li>
 *   <li><strong>同租户 {@code JobDefinition} 存在性校验</strong>：强制校验全部 {@code TASK} 节点引用的
 *       {@code definitionKey} 在工作流所属租户域下存在，拒绝不存在或跨租户引用（抛
 *       {@code WORKFLOW_DEFINITION_REF_NOT_FOUND}）。</li>
 * </ol>
 *
 * @author Ateng
 * @since 2026-12-30
 */
public final class WorkflowDagValidator {

    private static final Pattern NODE_ID_PATTERN = Pattern.compile("^[A-Za-z0-9_-]{1,128}$");

    private final JobJsonCodec jsonCodec;
    private final int maxNodes;
    private final Map<ConditionExpressionType, WorkflowConditionEvaluator> evaluators;

    public WorkflowDagValidator(JobJsonCodec jsonCodec) {
        this(jsonCodec, WorkflowDefaults.DEFAULT_MAX_NODES, List.of(new RuleTreeConditionEvaluator(jsonCodec)));
    }

    public WorkflowDagValidator(JobJsonCodec jsonCodec,
                                int maxNodes,
                                Collection<WorkflowConditionEvaluator> evaluators) {
        this.jsonCodec = Objects.requireNonNull(jsonCodec, "jsonCodec 不能为空");
        if (maxNodes <= 0) {
            throw new IllegalArgumentException("maxNodes 必须大于 0");
        }
        this.maxNodes = maxNodes;
        Map<ConditionExpressionType, WorkflowConditionEvaluator> map = new EnumMap<>(ConditionExpressionType.class);
        // 内核始终内置零反射 RULE_TREE 求值器，允许外部显式覆写或增量注册 CEL 等插件求值器
        map.put(ConditionExpressionType.RULE_TREE, new RuleTreeConditionEvaluator(this.jsonCodec));
        if (evaluators != null) {
            for (WorkflowConditionEvaluator evaluator : evaluators) {
                if (evaluator != null && evaluator.supportedType() != null) {
                    map.put(evaluator.supportedType(), evaluator);
                }
            }
        }
        this.evaluators = Collections.unmodifiableMap(map);
    }

    public int maxNodes() {
        return maxNodes;
    }

    /**
     * 解析原始 {@code dagJson} 并完成全量结构、Kahn 防环、条件引擎与同租户 {@code JobDefinition} 引用校验。
     *
     * @param tenantId        所属工作流租户域标识
     * @param rawDagJson      原始 DAG JSON 文本
     * @param definitionStore 同租户 {@code JobDefinition} 存储（非空时强校验所有 {@code TASK} 引用存在性）
     * @return 校验与归一化结果
     */
    public ValidatedWorkflowDag parseAndValidate(String tenantId,
                                                 String rawDagJson,
                                                 JobDefinitionStore definitionStore) {
        return parseAndValidateInternal(tenantId, rawDagJson, definitionStore, true);
    }

    /**
     * 仅解析已持久化或固化的 {@code dagSnapshotJson} 拓扑结构（节点、边与无环校验），
     * 不强要求当前节点已装配 {@code CEL} 等可选表达式引擎插件；供取消、断点续跑、运行态节点初始化与
     * 推进引擎加载快照使用（真正求值 {@code CONDITION} 节点时由规划器按需校验表达式引擎可用性）。
     *
     * @param dagSnapshotJson 已固化的规范化 DAG JSON 文本
     * @return 强类型 {@link WorkflowDag}
     */
    public WorkflowDag parseFrozenStructure(String dagSnapshotJson) {
        return parseAndValidateInternal(null, dagSnapshotJson, null, false).dag();
    }

    private ValidatedWorkflowDag parseAndValidateInternal(String tenantId,
                                                          String rawDagJson,
                                                          JobDefinitionStore definitionStore,
                                                          boolean validateConditionEngines) {
        String trimmed = JobInputValidator.trimToNull(rawDagJson);
        if (trimmed == null) {
            throw new JobValidationException(JobValidationException.CODE_INVALID_WORKFLOW_DAG, "dagJson 不能为空");
        }
        JobInputValidator.requireWithinLength(trimmed, "dagJson", JobInputValidator.MAX_JSON_PAYLOAD_LENGTH);
        Object parsed;
        try {
            parsed = jsonCodec.fromJson(trimmed, Object.class);
        } catch (RuntimeException ex) {
            throw new JobValidationException(
                    JobValidationException.CODE_INVALID_WORKFLOW_DAG,
                    "dagJson 不是合法 JSON: " + ex.getMessage(),
                    ex
            );
        }
        if (!(parsed instanceof Map<?, ?> root)) {
            throw new JobValidationException(JobValidationException.CODE_INVALID_WORKFLOW_DAG, "dagJson 根节点必须为 JSON 对象");
        }

        Object rawNodesObj = root.get("nodes");
        if (!(rawNodesObj instanceof List<?> rawNodes)) {
            throw new JobValidationException(JobValidationException.CODE_INVALID_WORKFLOW_DAG, "WorkflowDag 缺少 nodes 数组");
        }
        if (rawNodes.isEmpty()) {
            throw new JobValidationException(JobValidationException.CODE_INVALID_WORKFLOW_DAG, "WorkflowDag 至少包含 1 个节点");
        }
        if (rawNodes.size() > maxNodes) {
            throw new JobValidationException(
                    JobValidationException.CODE_WORKFLOW_NODE_LIMIT_EXCEEDED,
                    "WorkflowDag 节点数超出上限: actual=" + rawNodes.size() + ", maxNodes=" + maxNodes
            );
        }

        List<WorkflowDagNode> nodes = new ArrayList<>(rawNodes.size());
        for (int i = 0; i < rawNodes.size(); i++) {
            nodes.add(parseNode(tenantId, rawNodes.get(i), i));
        }

        List<WorkflowDagEdge> edges = new ArrayList<>();
        Object rawEdgesObj = root.get("edges");
        if (rawEdgesObj != null) {
            if (!(rawEdgesObj instanceof List<?> rawEdges)) {
                throw new JobValidationException(JobValidationException.CODE_WORKFLOW_INVALID_EDGE, "WorkflowDag edges 必须为数组");
            }
            for (int i = 0; i < rawEdges.size(); i++) {
                edges.add(parseEdge(rawEdges.get(i), i));
            }
        }

        return validateInternal(tenantId, new WorkflowDag(nodes, edges), definitionStore, validateConditionEngines);
    }

    /**
     * 对强类型 {@link WorkflowDag} 执行全量结构、Kahn 防环、条件引擎与同租户 {@code JobDefinition} 引用校验。
     */
    public ValidatedWorkflowDag validate(String tenantId,
                                         WorkflowDag dag,
                                         JobDefinitionStore definitionStore) {
        return validateInternal(tenantId, dag, definitionStore, true);
    }

    private ValidatedWorkflowDag validateInternal(String tenantId,
                                                  WorkflowDag dag,
                                                  JobDefinitionStore definitionStore,
                                                  boolean validateConditionEngines) {
        if (dag == null) {
            throw new JobValidationException(JobValidationException.CODE_INVALID_WORKFLOW_DAG, "WorkflowDag 不能为空");
        }
        List<WorkflowDagNode> rawNodes = dag.nodes();
        if (rawNodes.isEmpty()) {
            throw new JobValidationException(JobValidationException.CODE_INVALID_WORKFLOW_DAG, "WorkflowDag 至少包含 1 个节点");
        }
        if (rawNodes.size() > maxNodes) {
            throw new JobValidationException(
                    JobValidationException.CODE_WORKFLOW_NODE_LIMIT_EXCEEDED,
                    "WorkflowDag 节点数超出上限: actual=" + rawNodes.size() + ", maxNodes=" + maxNodes
            );
        }

        // 1. 归一化并校验全部节点
        Map<String, WorkflowDagNode> nodeMap = new LinkedHashMap<>(rawNodes.size() * 2);
        List<WorkflowDagNode> normalizedNodes = new ArrayList<>(rawNodes.size());
        for (WorkflowDagNode rawNode : rawNodes) {
            WorkflowDagNode normalized = validateAndNormalizeNode(rawNode, validateConditionEngines);
            if (nodeMap.putIfAbsent(normalized.id(), normalized) != null) {
                throw new JobValidationException(
                        JobValidationException.CODE_INVALID_WORKFLOW_DAG,
                        "WorkflowDag 存在重复节点 ID: " + normalized.id()
                );
            }
            normalizedNodes.add(normalized);
        }

        // 2. 校验全部有向边（存在性、无自环、无重复边）并构建邻接表与入度表
        Map<String, Set<String>> outgoingMap = new LinkedHashMap<>(nodeMap.size() * 2);
        Map<String, Integer> inDegree = new LinkedHashMap<>(nodeMap.size() * 2);
        for (String nodeId : nodeMap.keySet()) {
            outgoingMap.put(nodeId, new LinkedHashSet<>());
            inDegree.put(nodeId, 0);
        }

        List<WorkflowDagEdge> normalizedEdges = new ArrayList<>(dag.edges().size());
        for (WorkflowDagEdge rawEdge : dag.edges()) {
            if (rawEdge == null) {
                throw new JobValidationException(JobValidationException.CODE_WORKFLOW_INVALID_EDGE, "有向边元素不能为空");
            }
            String from = JobInputValidator.trimToNull(rawEdge.from());
            String to = JobInputValidator.trimToNull(rawEdge.to());
            if (from == null || to == null) {
                throw new JobValidationException(JobValidationException.CODE_WORKFLOW_INVALID_EDGE, "有向边 from 与 to 不能为空");
            }
            if (!nodeMap.containsKey(from)) {
                throw new JobValidationException(
                        JobValidationException.CODE_WORKFLOW_INVALID_EDGE,
                        "有向边起点节点不存在: from=" + from + ", to=" + to
                );
            }
            if (!nodeMap.containsKey(to)) {
                throw new JobValidationException(
                        JobValidationException.CODE_WORKFLOW_INVALID_EDGE,
                        "有向边终点节点不存在: from=" + from + ", to=" + to
                );
            }
            if (from.equals(to)) {
                throw new JobValidationException(
                        JobValidationException.CODE_WORKFLOW_DAG_CYCLE,
                        "WorkflowDag 禁止节点自环边: " + from + "->" + to
                );
            }
            if (!outgoingMap.get(from).add(to)) {
                throw new JobValidationException(
                        JobValidationException.CODE_WORKFLOW_INVALID_EDGE,
                        "WorkflowDag 存在重复有向边: " + from + "->" + to
                );
            }
            inDegree.put(to, inDegree.get(to) + 1);
            normalizedEdges.add(new WorkflowDagEdge(from, to));
        }

        // 3. 强校验 CONDITION 节点分支目标与声明出边的双向一致性，禁止悬空条件边或未绑定出边
        for (WorkflowDagNode node : normalizedNodes) {
            if (node.type() == WorkflowNodeType.CONDITION) {
                validateConditionEdges(node, nodeMap, outgoingMap.get(node.id()));
            }
        }

        // 4. Kahn 拓扑排序防环校验
        List<String> topoOrder = kahnTopologicalSort(nodeMap.keySet(), outgoingMap, inDegree);

        // 5. 同租户 JobDefinition 存在性校验
        WorkflowDag normalizedDag = new WorkflowDag(normalizedNodes, normalizedEdges);
        Set<String> referencedDefKeys = normalizedDag.referencedDefinitionKeys();
        if (definitionStore != null) {
            for (WorkflowDagNode node : normalizedNodes) {
                if (node.type() == WorkflowNodeType.TASK) {
                    if (definitionStore.findByKey(tenantId, node.definitionKey()).isEmpty()) {
                        throw new JobValidationException(
                                JobValidationException.CODE_WORKFLOW_DEFINITION_REF_NOT_FOUND,
                                "TASK 节点引用了同租户下不存在的 JobDefinition: nodeId=" + node.id()
                                        + ", tenantId=" + tenantId + ", definitionKey=" + node.definitionKey()
                        );
                    }
                }
            }
        }

        String canonicalDagJson = jsonCodec.toJson(normalizedDag);
        JobInputValidator.requireWithinLength(canonicalDagJson, "dagJson", JobInputValidator.MAX_JSON_PAYLOAD_LENGTH);
        return new ValidatedWorkflowDag(normalizedDag, canonicalDagJson, topoOrder, referencedDefKeys);
    }

    /**
     * 快速从已持久化的 {@code dag_json} 中提取全部 {@code TASK} 节点引用的 {@code definitionKey} 集合，
     * 供删除 {@code JobDefinition} 时执行精确跨聚合引用保护（避免 SQL LIKE 误判前缀）。
     */
    public static Set<String> extractReferencedDefinitionKeys(String dagJson, JobJsonCodec jsonCodec) {
        if (dagJson == null || dagJson.isBlank()) {
            return Set.of();
        }
        JobJsonCodec codec = jsonCodec != null ? jsonCodec : new DefaultJobJsonCodec();
        Object parsed;
        try {
            parsed = codec.fromJson(dagJson, Object.class);
        } catch (RuntimeException ignored) {
            return Set.of();
        }
        if (!(parsed instanceof Map<?, ?> root)) {
            return Set.of();
        }
        Object rawNodesObj = root.get("nodes");
        if (!(rawNodesObj instanceof List<?> rawNodes)) {
            return Set.of();
        }
        Set<String> keys = new LinkedHashSet<>();
        for (Object item : rawNodes) {
            if (!(item instanceof Map<?, ?> nodeMap)) {
                continue;
            }
            Object typeObj = nodeMap.get("type");
            if (typeObj != null && WorkflowNodeType.TASK.name().equals(String.valueOf(typeObj).trim())) {
                Object defKeyObj = nodeMap.get("definitionKey");
                if (defKeyObj instanceof String s && !s.isBlank()) {
                    keys.add(s.trim());
                }
            }
        }
        return Collections.unmodifiableSet(keys);
    }

    // ===== 内部解析与校验逻辑 =====

    private WorkflowDagNode parseNode(String workflowTenantId, Object rawObj, int index) {
        if (!(rawObj instanceof Map<?, ?> map)) {
            throw new JobValidationException(
                    JobValidationException.CODE_INVALID_WORKFLOW_DAG,
                    "nodes[" + index + "] 必须为 JSON 对象"
            );
        }
        String id = asString(map.get("id"), "nodes[" + index + "].id");
        String name = asOptionalString(map.get("name"), "nodes[" + index + "].name");

        Object rawTypeObj = map.get("type");
        if (!(rawTypeObj instanceof String rawTypeStr) || rawTypeStr.isBlank()) {
            throw new JobValidationException(
                    JobValidationException.CODE_UNKNOWN_WORKFLOW_NODE_TYPE,
                    "节点 [" + (id != null ? id : "#" + index) + "] 缺少节点类型 type（仅允许 TASK / CONDITION / DELAY）"
            );
        }
        WorkflowNodeType nodeType;
        try {
            nodeType = WorkflowNodeType.valueOf(rawTypeStr.trim());
        } catch (IllegalArgumentException ex) {
            throw new JobValidationException(
                    JobValidationException.CODE_UNKNOWN_WORKFLOW_NODE_TYPE,
                    "节点 [" + (id != null ? id : "#" + index) + "] 使用了不受支持的节点类型 [" + rawTypeStr
                            + "]，仅允许 TASK / CONDITION / DELAY",
                    ex
            );
        }

        // 若节点载荷违规声明了跨租户 tenantId，立即以跨租户引用错误拦截
        String nodeTenantId = asOptionalString(map.get("tenantId"), "nodes[" + index + "].tenantId");
        if (nodeTenantId != null && workflowTenantId != null && !workflowTenantId.equals(nodeTenantId)) {
            throw new JobValidationException(
                    JobValidationException.CODE_WORKFLOW_DEFINITION_REF_NOT_FOUND,
                    "节点 [" + id + "] 禁止跨租户引用其他租户的 JobDefinition: workflowTenant="
                            + workflowTenantId + ", nodeTenant=" + nodeTenantId
            );
        }

        WorkflowJoinPolicy joinPolicy = parseJoinPolicy(map.get("joinPolicy"), id);
        String definitionKey = asOptionalString(map.get("definitionKey"), "nodes[" + index + "].definitionKey");
        String paramsTemplate = parseJsonOrString(map.get("paramsTemplate"), "nodes[" + index + "].paramsTemplate");
        Long timeoutMs = asOptionalLong(map.get("timeoutMs"), "nodes[" + index + "].timeoutMs");
        Integer maxRetries = asOptionalInt(map.get("maxRetries"), "nodes[" + index + "].maxRetries");
        boolean continueOnFailure = asBooleanOrDefault(map.get("continueOnFailure"), false, "nodes[" + index + "].continueOnFailure");
        ConditionMatchMode matchMode = parseMatchMode(map.get("matchMode"), id);
        List<WorkflowConditionBranch> branches = parseBranches(map.get("branches"), id);
        String defaultTargetNodeId = asOptionalString(map.get("defaultTargetNodeId"), "nodes[" + index + "].defaultTargetNodeId");
        Long delayMs = asOptionalLong(map.get("delayMs"), "nodes[" + index + "].delayMs");
        WorkflowNodePosition position = parsePosition(map.get("position"), id);

        return new WorkflowDagNode(
                id, name, nodeType, joinPolicy,
                definitionKey, paramsTemplate, timeoutMs, maxRetries, continueOnFailure,
                matchMode, branches, defaultTargetNodeId, delayMs, position
        );
    }

    private WorkflowDagNode validateAndNormalizeNode(WorkflowDagNode node, boolean validateConditionEngines) {
        if (node == null) {
            throw new JobValidationException(JobValidationException.CODE_INVALID_WORKFLOW_DAG, "节点对象不能为空");
        }
        String id = JobInputValidator.trimToNull(node.id());
        if (id == null || !NODE_ID_PATTERN.matcher(id).matches()) {
            throw new JobValidationException(
                    JobValidationException.CODE_INVALID_WORKFLOW_DAG,
                    "节点 ID 非法（仅允许 1..128 位字母、数字、下划线或连字符）: " + node.id()
            );
        }
        String name = JobInputValidator.defaultOrWithinLength(
                node.name(), id, "node[" + id + "].name", JobInputValidator.MAX_DISPLAY_NAME_LENGTH);
        if (node.type() == null) {
            throw new JobValidationException(
                    JobValidationException.CODE_UNKNOWN_WORKFLOW_NODE_TYPE,
                    "节点 [" + id + "] 缺少节点类型（仅允许 TASK / CONDITION / DELAY）"
            );
        }
        WorkflowJoinPolicy joinPolicy = node.joinPolicy() != null
                ? node.joinPolicy()
                : WorkflowDefaults.DEFAULT_JOIN_POLICY;

        return switch (node.type()) {
            case TASK -> validateTaskNode(id, name, joinPolicy, node);
            case CONDITION -> validateConditionNode(id, name, joinPolicy, node, validateConditionEngines);
            case DELAY -> validateDelayNode(id, name, joinPolicy, node);
        };
    }

    private WorkflowDagNode validateTaskNode(String id,
                                             String name,
                                             WorkflowJoinPolicy joinPolicy,
                                             WorkflowDagNode node) {
        String defKey = JobInputValidator.trimToNull(node.definitionKey());
        if (defKey == null) {
            throw new JobValidationException(
                    JobValidationException.CODE_WORKFLOW_DEFINITION_REF_NOT_FOUND,
                    "TASK 节点 [" + id + "] 必须指定同租户 JobDefinition 的 definitionKey"
            );
        }
        JobInputValidator.requireWithinLength(defKey, "node[" + id + "].definitionKey", JobInputValidator.MAX_DEFINITION_KEY_LENGTH);
        if (!node.branches().isEmpty() || JobInputValidator.trimToNull(node.defaultTargetNodeId()) != null
                || node.delayMs() != null) {
            throw new JobValidationException(
                    JobValidationException.CODE_INVALID_WORKFLOW_DAG,
                    "TASK 节点 [" + id + "] 不允许声明 CONDITION 分支或 DELAY 延迟字段"
            );
        }
        String paramsTemplate = JobInputValidator.validateJsonPayload(
                jsonCodec, node.paramsTemplate(), "node[" + id + "].paramsTemplate",
                JobValidationException.CODE_INVALID_PARAMS_JSON, true);
        if (node.timeoutMs() != null && node.timeoutMs() < 0L) {
            throw new JobValidationException(
                    JobValidationException.CODE_INVALID_ARGUMENT,
                    "TASK 节点 [" + id + "] 的 timeoutMs 不能为负数"
            );
        }
        if (node.maxRetries() != null && node.maxRetries() < 0) {
            throw new JobValidationException(
                    JobValidationException.CODE_INVALID_ARGUMENT,
                    "TASK 节点 [" + id + "] 的 maxRetries 不能为负数"
            );
        }
        return new WorkflowDagNode(
                id, name, WorkflowNodeType.TASK, joinPolicy,
                defKey, paramsTemplate, node.timeoutMs(), node.maxRetries(), node.continueOnFailure(),
                null, List.of(), null, null, node.position()
        );
    }

    private WorkflowDagNode validateConditionNode(String id,
                                                  String name,
                                                  WorkflowJoinPolicy joinPolicy,
                                                  WorkflowDagNode node,
                                                  boolean validateConditionEngines) {
        if (JobInputValidator.trimToNull(node.definitionKey()) != null || node.delayMs() != null) {
            throw new JobValidationException(
                    JobValidationException.CODE_INVALID_WORKFLOW_DAG,
                    "CONDITION 节点 [" + id + "] 不允许声明 TASK definitionKey 或 DELAY delayMs 字段"
            );
        }
        if (node.branches().isEmpty()) {
            throw new JobValidationException(
                    JobValidationException.CODE_WORKFLOW_INVALID_CONDITION,
                    "CONDITION 节点 [" + id + "] 至少必须声明 1 条条件分支"
            );
        }
        ConditionMatchMode matchMode = node.matchMode() != null
                ? node.matchMode()
                : WorkflowDefaults.DEFAULT_CONDITION_MATCH_MODE;
        List<WorkflowConditionBranch> normalizedBranches = new ArrayList<>(node.branches().size());
        for (int i = 0; i < node.branches().size(); i++) {
            WorkflowConditionBranch branch = node.branches().get(i);
            if (branch == null) {
                throw new JobValidationException(
                        JobValidationException.CODE_WORKFLOW_INVALID_CONDITION,
                        "CONDITION 节点 [" + id + "] 第 " + i + " 条分支不能为空"
                );
            }
            ConditionExpressionType exprType = branch.expressionType() != null
                    ? branch.expressionType()
                    : ConditionExpressionType.RULE_TREE;
            String expr = JobInputValidator.trimToNull(branch.expression());
            if (expr == null) {
                throw new JobValidationException(
                        JobValidationException.CODE_WORKFLOW_INVALID_CONDITION,
                        "CONDITION 节点 [" + id + "] 第 " + i + " 条分支 expression 不能为空"
                );
            }
            if (validateConditionEngines) {
                WorkflowConditionEvaluator evaluator = evaluators.get(exprType);
                if (evaluator == null) {
                    throw new JobValidationException(
                            JobValidationException.CODE_EXPRESSION_ENGINE_UNAVAILABLE,
                            "CONDITION 节点 [" + id + "] 使用了表达式引擎 [" + exprType
                                    + "]，但当前运行时未装配对应插件（如 ateng-job-plugin-expr-cel）"
                    );
                }
                evaluator.validate(expr);
            }
            String target = JobInputValidator.trimToNull(branch.targetNodeId());
            if (target == null) {
                throw new JobValidationException(
                        JobValidationException.CODE_WORKFLOW_INVALID_EDGE,
                        "CONDITION 节点 [" + id + "] 第 " + i + " 条分支缺少 targetNodeId"
                );
            }
            String branchName = JobInputValidator.validateOptionalWithinLength(
                    branch.name(), "branch.name", JobInputValidator.MAX_DISPLAY_NAME_LENGTH);
            normalizedBranches.add(new WorkflowConditionBranch(branchName, exprType, expr, target));
        }
        String defaultTarget = JobInputValidator.trimToNull(node.defaultTargetNodeId());
        return new WorkflowDagNode(
                id, name, WorkflowNodeType.CONDITION, joinPolicy,
                null, null, null, null, false,
                matchMode, normalizedBranches, defaultTarget, null, node.position()
        );
    }

    private WorkflowDagNode validateDelayNode(String id,
                                              String name,
                                              WorkflowJoinPolicy joinPolicy,
                                              WorkflowDagNode node) {
        if (JobInputValidator.trimToNull(node.definitionKey()) != null
                || !node.branches().isEmpty()
                || JobInputValidator.trimToNull(node.defaultTargetNodeId()) != null) {
            throw new JobValidationException(
                    JobValidationException.CODE_INVALID_WORKFLOW_DAG,
                    "DELAY 节点 [" + id + "] 不允许声明 TASK definitionKey 或 CONDITION 分支字段"
            );
        }
        if (node.delayMs() == null || node.delayMs() <= 0L) {
            throw new JobValidationException(
                    JobValidationException.CODE_INVALID_WORKFLOW_DAG,
                    "DELAY 节点 [" + id + "] 的 delayMs 必须大于 0"
            );
        }
        if (node.delayMs() > WorkflowDefaults.MAX_DELAY_MS) {
            throw new JobValidationException(
                    JobValidationException.CODE_INVALID_WORKFLOW_DAG,
                    "DELAY 节点 [" + id + "] 的 delayMs 超出最大允许上限（366 天）: " + node.delayMs()
            );
        }
        return new WorkflowDagNode(
                id, name, WorkflowNodeType.DELAY, joinPolicy,
                null, null, null, null, false,
                null, List.of(), null, node.delayMs(), node.position()
        );
    }

    private static void validateConditionEdges(WorkflowDagNode conditionNode,
                                               Map<String, WorkflowDagNode> nodeMap,
                                               Set<String> declaredOutgoingTargets) {
        Set<String> boundTargets = new LinkedHashSet<>();
        for (WorkflowConditionBranch branch : conditionNode.branches()) {
            String target = branch.targetNodeId();
            if (conditionNode.id().equals(target)) {
                throw new JobValidationException(
                        JobValidationException.CODE_WORKFLOW_DAG_CYCLE,
                        "CONDITION 节点 [" + conditionNode.id() + "] 的分支目标禁止指向自身"
                );
            }
            if (!nodeMap.containsKey(target)) {
                throw new JobValidationException(
                        JobValidationException.CODE_WORKFLOW_INVALID_EDGE,
                        "CONDITION 节点 [" + conditionNode.id() + "] 的条件分支指向不存在的悬空目标节点: " + target
                );
            }
            if (!declaredOutgoingTargets.contains(target)) {
                throw new JobValidationException(
                        JobValidationException.CODE_WORKFLOW_INVALID_EDGE,
                        "CONDITION 节点 [" + conditionNode.id() + "] 的条件分支目标 [" + target
                                + "] 未在 edges 中声明对应有向边: " + conditionNode.id() + "->" + target
                );
            }
            boundTargets.add(target);
        }
        String defaultTarget = conditionNode.defaultTargetNodeId();
        if (defaultTarget != null) {
            if (conditionNode.id().equals(defaultTarget)) {
                throw new JobValidationException(
                        JobValidationException.CODE_WORKFLOW_DAG_CYCLE,
                        "CONDITION 节点 [" + conditionNode.id() + "] 的默认分支目标禁止指向自身"
                );
            }
            if (!nodeMap.containsKey(defaultTarget)) {
                throw new JobValidationException(
                        JobValidationException.CODE_WORKFLOW_INVALID_EDGE,
                        "CONDITION 节点 [" + conditionNode.id() + "] 的默认分支指向不存在的悬空目标节点: " + defaultTarget
                );
            }
            if (!declaredOutgoingTargets.contains(defaultTarget)) {
                throw new JobValidationException(
                        JobValidationException.CODE_WORKFLOW_INVALID_EDGE,
                        "CONDITION 节点 [" + conditionNode.id() + "] 的默认分支目标 [" + defaultTarget
                                + "] 未在 edges 中声明对应有向边: " + conditionNode.id() + "->" + defaultTarget
                );
            }
            boundTargets.add(defaultTarget);
        }
        for (String outTarget : declaredOutgoingTargets) {
            if (!boundTargets.contains(outTarget)) {
                throw new JobValidationException(
                        JobValidationException.CODE_WORKFLOW_INVALID_EDGE,
                        "CONDITION 节点 [" + conditionNode.id() + "] 存在未绑定至任何条件分支或默认分支的悬空出边: "
                                + conditionNode.id() + "->" + outTarget
                );
            }
        }
    }

    private static List<String> kahnTopologicalSort(Set<String> allNodes,
                                                    Map<String, Set<String>> outgoingMap,
                                                    Map<String, Integer> inDegree) {
        Map<String, Integer> remainingInDegree = new LinkedHashMap<>(inDegree);
        ArrayDeque<String> queue = new ArrayDeque<>();
        for (String nodeId : allNodes) {
            if (remainingInDegree.get(nodeId) == 0) {
                queue.addLast(nodeId);
            }
        }

        List<String> order = new ArrayList<>(allNodes.size());
        while (!queue.isEmpty()) {
            String current = queue.removeFirst();
            order.add(current);
            for (String next : outgoingMap.getOrDefault(current, Set.of())) {
                int updated = remainingInDegree.get(next) - 1;
                remainingInDegree.put(next, updated);
                if (updated == 0) {
                    queue.addLast(next);
                }
            }
        }

        if (order.size() != allNodes.size()) {
            List<String> cyclicNodes = new ArrayList<>();
            for (Map.Entry<String, Integer> entry : remainingInDegree.entrySet()) {
                if (entry.getValue() > 0) {
                    cyclicNodes.add(entry.getKey());
                }
            }
            throw new JobValidationException(
                    JobValidationException.CODE_WORKFLOW_DAG_CYCLE,
                    "WorkflowDag 存在环路，无法完成 Kahn 拓扑排序，涉环节点: " + cyclicNodes
            );
        }
        return Collections.unmodifiableList(order);
    }

    // ===== 原始 JSON 字段解析辅助方法 =====

    private WorkflowDagEdge parseEdge(Object rawObj, int index) {
        if (!(rawObj instanceof Map<?, ?> map)) {
            throw new JobValidationException(
                    JobValidationException.CODE_WORKFLOW_INVALID_EDGE,
                    "edges[" + index + "] 必须为 JSON 对象"
            );
        }
        String from = asString(map.get("from"), "edges[" + index + "].from");
        String to = asString(map.get("to"), "edges[" + index + "].to");
        return new WorkflowDagEdge(from, to);
    }

    private WorkflowJoinPolicy parseJoinPolicy(Object raw, String nodeId) {
        if (raw == null) {
            return WorkflowDefaults.DEFAULT_JOIN_POLICY;
        }
        String str = String.valueOf(raw).trim();
        if (str.isEmpty()) {
            return WorkflowDefaults.DEFAULT_JOIN_POLICY;
        }
        try {
            return WorkflowJoinPolicy.valueOf(str);
        } catch (IllegalArgumentException ex) {
            throw new JobValidationException(
                    JobValidationException.CODE_INVALID_WORKFLOW_DAG,
                    "节点 [" + nodeId + "] 的 joinPolicy 非法: " + str
                            + "（仅允许 ALL_SUCCESS / ALL_ACTIVE_SUCCESS / ALL_DONE）",
                    ex
            );
        }
    }

    private ConditionMatchMode parseMatchMode(Object raw, String nodeId) {
        if (raw == null) {
            return null;
        }
        String str = String.valueOf(raw).trim();
        if (str.isEmpty()) {
            return null;
        }
        try {
            return ConditionMatchMode.valueOf(str);
        } catch (IllegalArgumentException ex) {
            throw new JobValidationException(
                    JobValidationException.CODE_WORKFLOW_INVALID_CONDITION,
                    "CONDITION 节点 [" + nodeId + "] 的 matchMode 非法: " + str
                            + "（仅允许 FIRST_MATCH / ALL_MATCH）",
                    ex
            );
        }
    }

    private List<WorkflowConditionBranch> parseBranches(Object raw, String nodeId) {
        if (raw == null) {
            return List.of();
        }
        if (!(raw instanceof List<?> list)) {
            throw new JobValidationException(
                    JobValidationException.CODE_WORKFLOW_INVALID_CONDITION,
                    "节点 [" + nodeId + "] 的 branches 必须为数组"
            );
        }
        List<WorkflowConditionBranch> branches = new ArrayList<>(list.size());
        for (int i = 0; i < list.size(); i++) {
            Object item = list.get(i);
            if (!(item instanceof Map<?, ?> branchMap)) {
                throw new JobValidationException(
                        JobValidationException.CODE_WORKFLOW_INVALID_CONDITION,
                        "节点 [" + nodeId + "].branches[" + i + "] 必须为 JSON 对象"
                );
            }
            String bName = asOptionalString(branchMap.get("name"), "branches[" + i + "].name");
            ConditionExpressionType exprType = parseExpressionType(branchMap.get("expressionType"), nodeId, i);
            Object rawExpr = branchMap.get("expression");
            String expr;
            if (rawExpr == null) {
                expr = null;
            } else if (rawExpr instanceof String s) {
                expr = s;
            } else if (exprType == ConditionExpressionType.RULE_TREE && rawExpr instanceof Map<?, ?>) {
                expr = jsonCodec.toJson(rawExpr);
            } else {
                throw new JobValidationException(
                        JobValidationException.CODE_WORKFLOW_INVALID_CONDITION,
                        "节点 [" + nodeId + "].branches[" + i + "].expression 格式非法"
                );
            }
            String target = asOptionalString(branchMap.get("targetNodeId"), "branches[" + i + "].targetNodeId");
            branches.add(new WorkflowConditionBranch(bName, exprType, expr, target));
        }
        return branches;
    }

    private static ConditionExpressionType parseExpressionType(Object raw, String nodeId, int branchIndex) {
        if (raw == null) {
            return ConditionExpressionType.RULE_TREE;
        }
        String str = String.valueOf(raw).trim();
        if (str.isEmpty()) {
            return ConditionExpressionType.RULE_TREE;
        }
        try {
            return ConditionExpressionType.valueOf(str);
        } catch (IllegalArgumentException ex) {
            throw new JobValidationException(
                    JobValidationException.CODE_WORKFLOW_INVALID_CONDITION,
                    "节点 [" + nodeId + "].branches[" + branchIndex + "] 的 expressionType 非法: " + str
                            + "（仅允许 RULE_TREE / CEL）",
                    ex
            );
        }
    }

    private static WorkflowNodePosition parsePosition(Object raw, String nodeId) {
        if (raw == null) {
            return null;
        }
        if (!(raw instanceof Map<?, ?> map)) {
            throw new JobValidationException(
                    JobValidationException.CODE_INVALID_WORKFLOW_DAG,
                    "节点 [" + nodeId + "].position 必须为 JSON 对象"
            );
        }
        Object xObj = map.get("x");
        Object yObj = map.get("y");
        if (!(xObj instanceof Number xNum) || !(yObj instanceof Number yNum)) {
            throw new JobValidationException(
                    JobValidationException.CODE_INVALID_WORKFLOW_DAG,
                    "节点 [" + nodeId + "].position 必须包含数值型 x 与 y"
            );
        }
        double x = xNum.doubleValue();
        double y = yNum.doubleValue();
        if (!Double.isFinite(x) || !Double.isFinite(y)) {
            throw new JobValidationException(
                    JobValidationException.CODE_INVALID_WORKFLOW_DAG,
                    "节点 [" + nodeId + "].position 坐标必须为有限数值"
            );
        }
        return new WorkflowNodePosition(x, y);
    }

    private String parseJsonOrString(Object raw, String field) {
        if (raw == null) {
            return null;
        }
        if (raw instanceof String s) {
            return s;
        }
        if (raw instanceof Map<?, ?> || raw instanceof List<?>) {
            return jsonCodec.toJson(raw);
        }
        throw new JobValidationException(JobValidationException.CODE_INVALID_PARAMS_JSON, field + " 必须为 JSON 字符串或对象/数组");
    }

    private static String asString(Object raw, String field) {
        if (raw == null) {
            return null;
        }
        if (raw instanceof String s) {
            return s;
        }
        throw new JobValidationException(JobValidationException.CODE_INVALID_WORKFLOW_DAG, field + " 必须为字符串");
    }

    private static String asOptionalString(Object raw, String field) {
        if (raw == null) {
            return null;
        }
        if (raw instanceof String s) {
            return s;
        }
        throw new JobValidationException(JobValidationException.CODE_INVALID_WORKFLOW_DAG, field + " 必须为字符串");
    }

    private static Long asOptionalLong(Object raw, String field) {
        if (raw == null) {
            return null;
        }
        if (raw instanceof Long l) {
            return l;
        }
        if (raw instanceof Integer i) {
            return i.longValue();
        }
        if (raw instanceof Number n) {
            try {
                return new BigDecimal(n.toString()).longValueExact();
            } catch (ArithmeticException | NumberFormatException ex) {
                throw new JobValidationException(
                        JobValidationException.CODE_INVALID_WORKFLOW_DAG, field + " 必须为精确整数", ex);
            }
        }
        throw new JobValidationException(JobValidationException.CODE_INVALID_WORKFLOW_DAG, field + " 必须为整数");
    }

    private static Integer asOptionalInt(Object raw, String field) {
        Long value = asOptionalLong(raw, field);
        if (value == null) {
            return null;
        }
        try {
            return Math.toIntExact(value);
        } catch (ArithmeticException ex) {
            throw new JobValidationException(
                    JobValidationException.CODE_INVALID_WORKFLOW_DAG, field + " 超出整数表示范围", ex);
        }
    }

    private static boolean asBooleanOrDefault(Object raw, boolean defaultValue, String field) {
        if (raw == null) {
            return defaultValue;
        }
        if (raw instanceof Boolean b) {
            return b;
        }
        throw new JobValidationException(JobValidationException.CODE_INVALID_WORKFLOW_DAG, field + " 必须为布尔值");
    }

    /**
     * 校验通过后的规范化 {@link WorkflowDag} 结果快照。
     *
     * @param dag                      规范化后的强类型 DAG
     * @param canonicalDagJson         规范化后的 DAG JSON 文本
     * @param topologicalOrder         Kahn 拓扑排序节点 ID 序列
     * @param referencedDefinitionKeys 所有 {@code TASK} 节点引用的同租户 {@code JobDefinition} 键集合
     */
    public record ValidatedWorkflowDag(
            WorkflowDag dag,
            String canonicalDagJson,
            List<String> topologicalOrder,
            Set<String> referencedDefinitionKeys
    ) {
    }
}
