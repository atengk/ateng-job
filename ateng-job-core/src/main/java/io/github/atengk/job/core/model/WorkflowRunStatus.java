package io.github.atengk.job.core.model;

/**
 * 不可变 {@link WorkflowRun} 的 6 态生命周期枚举，对应 {@code ateng_job_workflow_run.status}。
 *
 * @author Ateng
 * @since 2026-12-30
 */
public enum WorkflowRunStatus {

    /** 已创建排队等待槽位或延迟到达。 */
    PENDING(false),

    /** 已激活运行中，由数据库集中式状态机推进节点流转。 */
    RUNNING(false),

    /** 全部必达节点完成收敛的成功终态。 */
    SUCCEEDED(true),

    /** 节点异常或策略收敛导致的失败终态。 */
    FAILED(true),

    /** 被人工、重叠策略或上级协作取消的终态。 */
    CANCELLED(true),

    /** 因周期重叠策略（{@code SKIP}/{@code QUEUE}）丢弃未执行的终态。 */
    DISCARDED(true);

    private final boolean terminal;

    WorkflowRunStatus(boolean terminal) {
        this.terminal = terminal;
    }

    /**
     * 判断当前状态是否已进入不可变终态。
     */
    public boolean isTerminal() {
        return terminal;
    }

    /**
     * 判断当前状态是否仍处于活跃态（{@code PENDING} 或 {@code RUNNING}）。
     */
    public boolean isActive() {
        return !terminal;
    }
}
