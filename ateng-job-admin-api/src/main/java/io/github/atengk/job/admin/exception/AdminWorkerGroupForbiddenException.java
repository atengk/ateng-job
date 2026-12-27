package io.github.atengk.job.admin.exception;

import java.util.Map;

/**
 * 403 Forbidden：目标资源所属 {@code WorkerGroup} 不在当前主体 {@code allowedWorkerGroups} 授权范围内。
 *
 * @author Ateng
 * @since 2026-12-27
 */
public final class AdminWorkerGroupForbiddenException extends AdminApiException {

    public AdminWorkerGroupForbiddenException(String workerGroup) {
        super(403, "Forbidden", "WORKER_GROUP_FORBIDDEN",
                "无权访问工作组: " + workerGroup,
                Map.of("workerGroup", workerGroup == null ? "" : workerGroup));
    }
}
