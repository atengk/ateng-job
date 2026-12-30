package io.github.atengk.job.core.model;

/**
 * {@code WorkflowRevision} Append-Only 变更审计动作枚举。
 *
 * @author Ateng
 * @since 2026-12-30
 */
public enum WorkflowRevisionAction {

    /** 首次创建工作流定义。 */
    CREATE,

    /** 修改工作流受管配置或 DAG 拓扑。 */
    UPDATE,

    /** 启用工作流定义。 */
    ENABLE,

    /** 停用工作流定义。 */
    DISABLE,

    /** 基于历史修订版本执行追加式回滚。 */
    ROLLBACK
}
