package io.github.atengk.job.core.model;

/**
 * {@code WorkflowDag} 中 {@code CONDITION} 条件节点的分支命中模式。
 *
 * @author Ateng
 * @since 2026-12-30
 */
public enum ConditionMatchMode {

    /**
     * 首命中短路（默认）：按 {@code branches} 声明顺序求值，命中首个为真的分支即停止，未命中任何分支时走默认分支。
     */
    FIRST_MATCH,

    /**
     * 多命中并行路由：依次求值 {@code branches} 全部条件并激活所有命中的目标分支；全部未命中时走默认分支。
     */
    ALL_MATCH
}
