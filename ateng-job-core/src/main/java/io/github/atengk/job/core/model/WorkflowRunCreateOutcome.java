package io.github.atengk.job.core.model;

import java.util.Objects;

/**
 * 创建 {@link WorkflowRun}（含活跃 {@code bizKey} 幂等判定）的存储层落盘结果。
 *
 * @param runId       实际新建或幂等命中的 {@link WorkflowRun} 主键 ID
 * @param created     是否为本次新建（{@code false} 表示命中既有活跃实例）
 * @param rescheduled 是否按 {@link BizKeyConflictPolicy#RESCHEDULE_IF_PENDING} 更新了排队触发时间与入参
 * @param dueNow      是否已到期可立即尝试激活推进
 * @author Ateng
 * @since 2026-12-30
 */
public record WorkflowRunCreateOutcome(
        String runId,
        boolean created,
        boolean rescheduled,
        boolean dueNow
) {

    public WorkflowRunCreateOutcome {
        Objects.requireNonNull(runId, "runId 不能为空");
    }
}
