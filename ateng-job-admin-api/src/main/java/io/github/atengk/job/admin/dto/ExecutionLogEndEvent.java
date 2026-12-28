package io.github.atengk.job.admin.dto;

import io.github.atengk.job.core.model.JobExecutionStatus;

/**
 * SSE {@code event: end} 终态收口帧负载（任务进入终态且剩余日志排空后发送并关闭流，不含 {@code id:} 字段）。
 *
 * @param executionId 执行实例 ID
 * @param status      执行实例终态（若冷表记录意外缺失则为 {@code null}）
 * @param lastAttempt 流结束前已推送的最后尝试序号
 * @param lastSeq     流结束前已推送的最后行序号
 * @author Ateng
 * @since 2026-12-28
 */
public record ExecutionLogEndEvent(
        String executionId,
        JobExecutionStatus status,
        int lastAttempt,
        long lastSeq
) {
}
