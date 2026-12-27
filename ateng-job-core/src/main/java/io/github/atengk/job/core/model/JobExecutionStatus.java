package io.github.atengk.job.core.model;

/**
 * 不可变 {@code JobExecution} 的 6 态生命周期枚举。
 *
 * @author Ateng
 * @since 2026-12-27
 */
public enum JobExecutionStatus {

    PENDING(false),
    RUNNING(false),
    SUCCEEDED(true),
    FAILED(true),
    CANCELLED(true),
    DISCARDED(true);

    private final boolean terminal;

    JobExecutionStatus(boolean terminal) {
        this.terminal = terminal;
    }

    /**
     * 判断当前状态是否已进入不可变终态。
     *
     * @return 终态返回 {@code true}
     */
    public boolean isTerminal() {
        return terminal;
    }

    /**
     * 判断当前状态是否仍驻留活跃热表。
     *
     * @return {@code PENDING} 或 {@code RUNNING} 返回 {@code true}
     */
    public boolean isActive() {
        return !terminal;
    }
}
