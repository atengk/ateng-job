package io.github.atengk.job.core.model;

/**
 * 按活跃态 {@code bizKey} 执行取消操作的结果分类。
 *
 * @author Ateng
 * @since 2026-12-27
 */
public enum CancelResult {

    /**
     * 热表中不存在匹配的活跃执行实例（从未存在、{@code bizKey} 为空或已进入终态）。
     */
    NOT_FOUND,

    /**
     * 目标实例原处于 {@code PENDING}，已原子从热表删除并将冷表置为 {@code CANCELLED}。
     */
    CANCELLED_IMMEDIATELY,

    /**
     * 目标实例原处于 {@code RUNNING}，已原子在热表与冷表标记协作式取消标志 {@code cancel_requested = 1}。
     */
    CANCEL_REQUESTED
}
