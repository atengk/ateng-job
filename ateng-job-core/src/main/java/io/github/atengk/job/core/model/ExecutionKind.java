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
    BROADCAST_CHILD,

    /**
     * {@link ExecutionMode#SHARDING} 触发产生的动态切片父汇总执行实例。
     */
    SHARD_PARENT,

    /**
     * {@link ExecutionMode#SHARDING} 拆片阶段由工作节点拉取执行的 {@code map} 子执行实例。
     */
    SHARD_MAP,

    /**
     * {@link ExecutionMode#SHARDING} 拆分后由集群工作节点竞争认领执行的业务分片子执行实例。
     */
    SHARD_TASK,

    /**
     * {@link ExecutionMode#SHARDING} 全部分片收口后由工作节点拉取执行的 {@code reduce} 汇总子执行实例。
     */
    SHARD_REDUCE,

    /**
     * {@code WorkflowRun} 为 {@code TASK} 节点派发的标准执行实例，经 {@code root_execution_id} 关联所属工作流运行实例。
     */
    WORKFLOW_NODE;

    /**
     * 是否为聚合父汇总实例（不直接由工作节点认领，由子执行状态机或协调器驱动流转）。
     */
    public boolean isAggregateParent() {
        return this == BROADCAST_PARENT || this == SHARD_PARENT;
    }

    /**
     * 是否为动态切片三阶段子执行（{@code SHARD_MAP} / {@code SHARD_TASK} / {@code SHARD_REDUCE}）。
     */
    public boolean isShardingSubExecution() {
        return this == SHARD_MAP || this == SHARD_TASK || this == SHARD_REDUCE;
    }

    /**
     * 是否豁免定义级 {@code running_count} 槽位扣减与归还（槽位已由父汇总实例统一持有）。
     */
    public boolean isQuotaExemptChild() {
        return this == BROADCAST_CHILD || isShardingSubExecution();
    }
}
