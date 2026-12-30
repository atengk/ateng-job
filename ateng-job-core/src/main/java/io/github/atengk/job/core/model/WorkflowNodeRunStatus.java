package io.github.atengk.job.core.model;

/**
 * {@link WorkflowNodeRun} 节点运行态枚举，对应 {@code ateng_job_workflow_node_run.status}。
 *
 * @author Ateng
 * @since 2026-12-30
 */
public enum WorkflowNodeRunStatus {

    /** 初始待命态，等待所有入度上游依赖完成汇聚裁决。 */
    PENDING(false, false),

    /** {@code TASK} 节点已派发关联 {@code JobExecution} 且正在等待终态。 */
    RUNNING(false, true),

    /** {@code DELAY} 节点基于数据库 {@code resume_at} 零线程占用挂起等待到期。 */
    WAITING_DELAY(false, true),

    /** 节点成功终态（{@code TASK} 执行成功、{@code CONDITION} 路由完成或 {@code DELAY} 到期）。 */
    SUCCEEDED(true, false),

    /** 节点失败终态（任务执行失败、模板解析或条件求值异常）。 */
    FAILED(true, false),

    /** 节点已取消终态。 */
    CANCELLED(true, false),

    /** 节点被条件未命中分支或上游跳过传播置为跳过终态。 */
    SKIPPED(true, false);

    private final boolean terminal;
    private final boolean inFlight;

    WorkflowNodeRunStatus(boolean terminal, boolean inFlight) {
        this.terminal = terminal;
        this.inFlight = inFlight;
    }

    /**
     * 是否已进入不可变终态（{@code SUCCEEDED}/{@code FAILED}/{@code CANCELLED}/{@code SKIPPED}）。
     */
    public boolean isTerminal() {
        return terminal;
    }

    /**
     * 是否仍未进入终态（{@code PENDING}/{@code RUNNING}/{@code WAITING_DELAY}）。
     */
    public boolean isActive() {
        return !terminal;
    }

    /**
     * 是否已激活并处于等待外部完成或定时唤醒的在途态（{@code RUNNING} 或 {@code WAITING_DELAY}）。
     */
    public boolean isInFlight() {
        return inFlight;
    }
}
