package io.github.atengk.job.core.model;

/**
 * {@link JobDefinition} 受管配置变更审计动作类型。
 *
 * <p>仅覆盖人工、API 或代码首次建档触发的配置写路径；调度循环高频刷新的运行态列
 * （如 {@code next_fire_at}、{@code running_count}）不产生修订记录。</p>
 *
 * @author Ateng
 * @since 2026-12-29
 */
public enum DefinitionRevisionAction {

    /**
     * 新建受管定义（含代码首次自动建档、编程式 API 与控制台新建）。
     */
    CREATE,

    /**
     * 更新受管配置字段。
     */
    UPDATE,

    /**
     * 启用任务定义。
     */
    ENABLE,

    /**
     * 停用任务定义。
     */
    DISABLE,

    /**
     * 从历史版本号追加式回滚受管配置。
     */
    ROLLBACK
}
