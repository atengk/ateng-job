package io.github.atengk.job.admin.dto;

import java.util.List;

/**
 * 单个 {@code WorkerNode} 详尽运行快照响应（{@code GET /nodes/{nodeId}}），
 * 聚合节点元数据、当前租户可见的在途执行任务与近期执行历史。
 *
 * @param node             节点基础信息、离线归因与运行环境元数据
 * @param serverTimeMs     服务端权威时钟 UTC 毫秒时间戳
 * @param activeExecutions 当前由该节点持有租约正在执行的活跃实例列表（受租户与工作组数据域约束）
 * @param recentExecutions 该节点近期关联执行历史列表（按创建时间降序，最多 10 条）
 * @author Ateng
 * @since 2027-01-02
 */
public record WorkerNodeDetailResponse(
        WorkerNodeResponse node,
        long serverTimeMs,
        List<JobExecutionResponse> activeExecutions,
        List<JobExecutionResponse> recentExecutions
) {

    public WorkerNodeDetailResponse {
        activeExecutions = activeExecutions == null ? List.of() : List.copyOf(activeExecutions);
        recentExecutions = recentExecutions == null ? List.of() : List.copyOf(recentExecutions);
    }
}
