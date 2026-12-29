package io.github.atengk.job.core.model;

/**
 * {@link JobDefinition} 的执行分发模式，对应 {@code ateng_job_definition.execution_mode}。
 *
 * @author Ateng
 * @since 2026-12-29
 */
public enum ExecutionMode {

    /**
     * 集群竞争模式（默认）：单次触发产生一条标准 {@link JobExecution}，由目标工作组内单个节点抢占执行。
     */
    CLUSTER,

    /**
     * 全在线节点广播模式：触发时创建父汇总实例，并按目标工作组在线且持有该 {@code JobHandler} 的节点快照扇出子执行。
     */
    BROADCAST
}
