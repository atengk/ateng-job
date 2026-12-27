package io.github.atengk.job.admin.dto;

import java.util.List;

/**
 * 已注册 {@code JobHandler} 元数据视图（汇总本地注册表与在线 {@code WorkerNode}）。
 *
 * @author Ateng
 * @since 2026-12-27
 */
public record HandlerSummaryResponse(
        String handlerName,
        String workerGroup,
        String displayName,
        String description,
        String paramsSchema,
        boolean registeredLocally,
        List<String> onlineNodeIds
) {
}
