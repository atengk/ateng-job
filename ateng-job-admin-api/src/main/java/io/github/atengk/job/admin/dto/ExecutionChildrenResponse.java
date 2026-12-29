package io.github.atengk.job.admin.dto;

import io.github.atengk.job.core.model.ExecutionKind;
import io.github.atengk.job.core.model.JobExecutionStatus;

import java.util.List;

/**
 * 广播父执行实例下子执行明细与聚合进度统计响应（{@code GET /executions/{id}/children}）。
 *
 * @param parentExecutionId   父执行实例 ID
 * @param parentStatus        父执行实例当前状态
 * @param parentExecutionKind 父执行实例结构分类
 * @param total               子执行总数
 * @param pending             处于 {@code PENDING} 态的子执行数
 * @param running             处于 {@code RUNNING} 态的子执行数
 * @param succeeded           处于 {@code SUCCEEDED} 态的子执行数
 * @param failed              处于 {@code FAILED} 态的子执行数
 * @param cancelled           处于 {@code CANCELLED} 态的子执行数
 * @param discarded           处于 {@code DISCARDED} 态的子执行数
 * @param items               按创建时间升序排列的子执行明细列表
 * @author Ateng
 * @since 2026-12-29
 */
public record ExecutionChildrenResponse(
        String parentExecutionId,
        JobExecutionStatus parentStatus,
        ExecutionKind parentExecutionKind,
        int total,
        int pending,
        int running,
        int succeeded,
        int failed,
        int cancelled,
        int discarded,
        List<JobExecutionResponse> items
) {

    public ExecutionChildrenResponse {
        items = items == null ? List.of() : List.copyOf(items);
    }
}
