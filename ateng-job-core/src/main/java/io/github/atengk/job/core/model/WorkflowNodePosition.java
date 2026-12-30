package io.github.atengk.job.core.model;

/**
 * {@code WorkflowDag} 节点在前端可视化编排画布中的可选坐标布局（仅用于 UI 渲染，不影响调度执行语义）。
 *
 * @param x 节点横坐标
 * @param y 节点纵坐标
 * @author Ateng
 * @since 2026-12-30
 */
public record WorkflowNodePosition(double x, double y) {
}
