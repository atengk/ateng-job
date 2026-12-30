package io.github.atengk.job.core.model;

/**
 * {@code WorkflowDag} 有向依赖边（从上游节点 {@code from} 指向下游节点 {@code to}）。
 *
 * @param from 上游源节点 ID
 * @param to   下游目标节点 ID
 * @author Ateng
 * @since 2026-12-30
 */
public record WorkflowDagEdge(
        String from,
        String to
) {

    /**
     * 格式化为人类与 Diff 可读的边标签 {@code from->to}。
     */
    public String edgeKey() {
        return from + "->" + to;
    }
}
