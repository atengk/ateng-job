package io.github.atengk.job.core.model;

import java.util.List;

/**
 * {@code WorkflowDag} 中的单个节点声明（精准限定为 {@code TASK} / {@code CONDITION} / {@code DELAY} 三类）。
 *
 * @param id                  节点唯一标识（同一 DAG 内唯一，匹配 {@code ^[A-Za-z0-9_-]{1,128}$}）
 * @param name                可选节点展示名称（缺省回退为 {@code id}）
 * @param type                节点类型（{@code TASK} / {@code CONDITION} / {@code DELAY}）
 * @param joinPolicy          上游入度汇聚策略（缺省 {@link WorkflowJoinPolicy#ALL_SUCCESS}）
 * @param definitionKey       {@code TASK} 节点绑定的同租户 {@link JobDefinition#definitionKey()}
 * @param paramsTemplate      {@code TASK} 节点可选声明式 {@code ${...}} 入参模板 JSON
 * @param timeoutMs           {@code TASK} 节点可选硬超时覆写（毫秒，{@code null} 继承定义配置）
 * @param maxRetries          {@code TASK} 节点可选重试次数覆写（{@code null} 继承定义配置）
 * @param continueOnFailure   {@code TASK} 节点容错标志，为 {@code true} 时节点失败不中断工作流整体推进
 * @param matchMode           {@code CONDITION} 节点分支命中模式（缺省 {@link ConditionMatchMode#FIRST_MATCH}）
 * @param branches            {@code CONDITION} 节点有序条件分支列表
 * @param defaultTargetNodeId {@code CONDITION} 节点可选默认兜底分支目标节点 ID
 * @param delayMs             {@code DELAY} 节点数据库挂起延迟毫秒数（必须 {@code > 0}）
 * @param position            可选前端画布坐标元数据
 * @author Ateng
 * @since 2026-12-30
 */
public record WorkflowDagNode(
        String id,
        String name,
        WorkflowNodeType type,
        WorkflowJoinPolicy joinPolicy,
        String definitionKey,
        String paramsTemplate,
        Long timeoutMs,
        Integer maxRetries,
        boolean continueOnFailure,
        ConditionMatchMode matchMode,
        List<WorkflowConditionBranch> branches,
        String defaultTargetNodeId,
        Long delayMs,
        WorkflowNodePosition position
) {

    public WorkflowDagNode {
        joinPolicy = joinPolicy != null ? joinPolicy : WorkflowDefaults.DEFAULT_JOIN_POLICY;
        branches = branches == null ? List.of() : List.copyOf(branches);
    }

    /**
     * 快速构造默认配置的 {@code TASK} 节点。
     */
    public static WorkflowDagNode task(String id, String definitionKey) {
        return taskBuilder(id, definitionKey).build();
    }

    /**
     * 创建 {@code TASK} 节点流式构建器。
     */
    public static TaskNodeBuilder taskBuilder(String id, String definitionKey) {
        return new TaskNodeBuilder(id, definitionKey);
    }

    /**
     * 创建 {@code CONDITION} 节点流式构建器。
     */
    public static ConditionNodeBuilder conditionBuilder(String id) {
        return new ConditionNodeBuilder(id);
    }

    /**
     * 快速构造 {@code DELAY} 节点。
     */
    public static WorkflowDagNode delay(String id, long delayMs) {
        return new WorkflowDagNode(
                id, id, WorkflowNodeType.DELAY, WorkflowDefaults.DEFAULT_JOIN_POLICY,
                null, null, null, null, false, null, List.of(), null, delayMs, null);
    }

    /**
     * 构造带自定义名称与汇聚策略的 {@code DELAY} 节点。
     */
    public static WorkflowDagNode delay(String id, String name, long delayMs, WorkflowJoinPolicy joinPolicy) {
        return new WorkflowDagNode(
                id, name != null ? name : id, WorkflowNodeType.DELAY, joinPolicy,
                null, null, null, null, false, null, List.of(), null, delayMs, null);
    }

    public static final class TaskNodeBuilder {
        private final String id;
        private final String definitionKey;
        private String name;
        private WorkflowJoinPolicy joinPolicy = WorkflowDefaults.DEFAULT_JOIN_POLICY;
        private String paramsTemplate;
        private Long timeoutMs;
        private Integer maxRetries;
        private boolean continueOnFailure;
        private WorkflowNodePosition position;

        private TaskNodeBuilder(String id, String definitionKey) {
            this.id = id;
            this.definitionKey = definitionKey;
            this.name = id;
        }

        public TaskNodeBuilder name(String name) {
            this.name = name;
            return this;
        }

        public TaskNodeBuilder joinPolicy(WorkflowJoinPolicy joinPolicy) {
            this.joinPolicy = joinPolicy;
            return this;
        }

        public TaskNodeBuilder paramsTemplate(String paramsTemplate) {
            this.paramsTemplate = paramsTemplate;
            return this;
        }

        public TaskNodeBuilder timeoutMs(Long timeoutMs) {
            this.timeoutMs = timeoutMs;
            return this;
        }

        public TaskNodeBuilder maxRetries(Integer maxRetries) {
            this.maxRetries = maxRetries;
            return this;
        }

        public TaskNodeBuilder continueOnFailure(boolean continueOnFailure) {
            this.continueOnFailure = continueOnFailure;
            return this;
        }

        public TaskNodeBuilder position(double x, double y) {
            this.position = new WorkflowNodePosition(x, y);
            return this;
        }

        public WorkflowDagNode build() {
            return new WorkflowDagNode(
                    id, name, WorkflowNodeType.TASK, joinPolicy,
                    definitionKey, paramsTemplate, timeoutMs, maxRetries, continueOnFailure,
                    null, List.of(), null, null, position);
        }
    }

    public static final class ConditionNodeBuilder {
        private final String id;
        private String name;
        private WorkflowJoinPolicy joinPolicy = WorkflowDefaults.DEFAULT_JOIN_POLICY;
        private ConditionMatchMode matchMode = WorkflowDefaults.DEFAULT_CONDITION_MATCH_MODE;
        private final java.util.List<WorkflowConditionBranch> branches = new java.util.ArrayList<>();
        private String defaultTargetNodeId;
        private WorkflowNodePosition position;

        private ConditionNodeBuilder(String id) {
            this.id = id;
            this.name = id;
        }

        public ConditionNodeBuilder name(String name) {
            this.name = name;
            return this;
        }

        public ConditionNodeBuilder joinPolicy(WorkflowJoinPolicy joinPolicy) {
            this.joinPolicy = joinPolicy;
            return this;
        }

        public ConditionNodeBuilder matchMode(ConditionMatchMode matchMode) {
            this.matchMode = matchMode;
            return this;
        }

        public ConditionNodeBuilder addBranch(WorkflowConditionBranch branch) {
            this.branches.add(branch);
            return this;
        }

        public ConditionNodeBuilder defaultTargetNodeId(String defaultTargetNodeId) {
            this.defaultTargetNodeId = defaultTargetNodeId;
            return this;
        }

        public ConditionNodeBuilder position(double x, double y) {
            this.position = new WorkflowNodePosition(x, y);
            return this;
        }

        public WorkflowDagNode build() {
            return new WorkflowDagNode(
                    id, name, WorkflowNodeType.CONDITION, joinPolicy,
                    null, null, null, null, false,
                    matchMode, branches, defaultTargetNodeId, null, position);
        }
    }
}
