package io.github.atengk.job.core.model;

/**
 * {@link JobExecution} 的实例结构分类，对应 {@code ateng_job_execution.execution_kind}。
 *
 * <p>除标准单实例与 M2 广播父子聚合分类外，同步为 M3 动态切片与工作流节点分类预留统一演进位。</p>
 *
 * @author Ateng
 * @since 2026-12-29
 */
public enum ExecutionKind {

    /**
     * 标准单次执行实例（默认）。
     */
    STANDARD,

    /**
     * {@link ExecutionMode#BROADCAST} 触发产生的父汇总执行实例。
     */
    BROADCAST_PARENT,

    /**
     * {@link ExecutionMode#BROADCAST} 按在线节点快照扇出并绑定 {@code target_node_id} 的子执行实例。
     */
    BROADCAST_CHILD
}
