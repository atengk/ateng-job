package io.github.atengk.job.admin.dto;

import io.github.atengk.job.core.model.JobExecutionStatus;

import java.util.List;

/**
 * 执行日志游标分页查询响应（{@code GET /executions/{id}/logs}）。
 *
 * @param executionId     执行实例 ID
 * @param attempt         本次查询的目标尝试序号（1-based）
 * @param latestAttempt   执行实例当前最新尝试序号（1-based）
 * @param executionStatus 执行实例当前状态
 * @param afterSeq        请求传入的游标序号
 * @param limit           实际生效的单页条数上限
 * @param nextAfterSeq    下一页游标序号（本页为空时保持 {@code afterSeq}）
 * @param hasMore         当前 {@code attempt} 之后是否仍有更多日志
 * @param truncated       本页是否包含超限截断 {@code SYSTEM} 提示行
 * @param items           按 {@code seq} 升序排列的日志条目
 * @author Ateng
 * @since 2026-12-28
 */
public record ExecutionLogPageResponse(
        String executionId,
        int attempt,
        int latestAttempt,
        JobExecutionStatus executionStatus,
        long afterSeq,
        int limit,
        long nextAfterSeq,
        boolean hasMore,
        boolean truncated,
        List<ExecutionLogItemResponse> items
) {
}
