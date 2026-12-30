package io.github.atengk.job.core.model;

/**
 * {@code WorkflowDag} 中 {@code CONDITION} 条件分支节点支持的表达式求值引擎类型。
 *
 * @author Ateng
 * @since 2026-12-30
 */
public enum ConditionExpressionType {

    /**
     * 内核自带零反射结构化 JSON 条件树（默认开箱可用）。
     */
    RULE_TREE,

    /**
     * 由独立插件 {@code ateng-job-plugin-expr-cel} 提供的沙箱化 CEL（Common Expression Language）表达式模式。
     */
    CEL
}
