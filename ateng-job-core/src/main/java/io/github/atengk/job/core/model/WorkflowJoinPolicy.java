package io.github.atengk.job.core.model;

/**
 * {@code WorkflowDag} 多入度节点的上游汇聚触发策略。
 *
 * @author Ateng
 * @since 2026-12-30
 */
public enum WorkflowJoinPolicy {

    /**
     * 全部成功（默认）：全部上游节点均 {@code SUCCEEDED} 时触发；任一上游为 {@code SKIPPED} 则传播 {@code SKIPPED}。
     */
    ALL_SUCCESS,

    /**
     * 活跃分支全部成功（条件菱形汇合专用，防死锁）：全部上游均已进入终态或 {@code SKIPPED}，
     * 至少 1 个上游为 {@code SUCCEEDED} 且无失败/取消上游时触发；全部上游均被跳过则传播 {@code SKIPPED}。
     */
    ALL_ACTIVE_SUCCESS,

    /**
     * 全部结束即触发：全部上游节点均进入终态或 {@code SKIPPED}（包含允许容错失败的上游）即触发。
     */
    ALL_DONE
}
