package io.github.atengk.job.core.model;

/**
 * {@code WorkflowDag} 中 {@code CONDITION} 节点的单条有序条件路由分支声明。
 *
 * @param name           可选分支展示名称
 * @param expressionType 条件表达式引擎类型（缺省 {@link ConditionExpressionType#RULE_TREE}）
 * @param expression     条件表达式原始文本（{@code RULE_TREE} 为 JSON 文本，{@code CEL} 为表达式源码）
 * @param targetNodeId   命中本分支后激活的目标下游节点 ID（必须与 {@code edges} 中同起点有向边一致）
 * @author Ateng
 * @since 2026-12-30
 */
public record WorkflowConditionBranch(
        String name,
        ConditionExpressionType expressionType,
        String expression,
        String targetNodeId
) {

    public WorkflowConditionBranch {
        expressionType = expressionType != null ? expressionType : ConditionExpressionType.RULE_TREE;
    }

    /**
     * 构造默认 {@link ConditionExpressionType#RULE_TREE} 类型的条件分支。
     */
    public static WorkflowConditionBranch ruleTree(String name, String expressionJson, String targetNodeId) {
        return new WorkflowConditionBranch(name, ConditionExpressionType.RULE_TREE, expressionJson, targetNodeId);
    }

    /**
     * 构造 {@link ConditionExpressionType#CEL} 类型的条件分支。
     */
    public static WorkflowConditionBranch cel(String name, String celExpression, String targetNodeId) {
        return new WorkflowConditionBranch(name, ConditionExpressionType.CEL, celExpression, targetNodeId);
    }
}
