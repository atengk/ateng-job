package io.github.atengk.job.core.model;

/**
 * {@code WorkflowDag} 允许的精准三类一等节点类型（明确拒绝人工审批、循环、动态脚本与嵌套子流节点）。
 *
 * @author Ateng
 * @since 2026-12-30
 */
public enum WorkflowNodeType {

    /**
     * 任务执行节点：强制引用同租户已存在的 {@link JobDefinition}（通过 {@code definitionKey}），
     * 调度时生成标准 {@code WORKFLOW_NODE} 类型 {@link JobExecution}。
     */
    TASK,

    /**
     * 条件分支路由节点：基于上游节点快照与工作流全局入参求值有序条件分支（支持 {@code RULE_TREE} / {@code CEL}），
     * 对未命中分支独占下游自动传播 {@code SKIPPED}。
     */
    CONDITION,

    /**
     * 延迟挂起节点：基于数据库 {@code resume_at} 时间戳零线程占用挂起，到期后自动推进下游节点。
     */
    DELAY
}
