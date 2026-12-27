package io.github.atengk.job.admin.exception;

import io.github.atengk.job.admin.security.JobPermission;

import java.util.Map;

/**
 * 403 Forbidden：当前主体缺少执行操作所需的 {@link JobPermission} 原子。
 *
 * @author Ateng
 * @since 2026-12-27
 */
public final class AdminPermissionDeniedException extends AdminApiException {

    private final JobPermission requiredPermission;

    public AdminPermissionDeniedException(JobPermission requiredPermission) {
        super(403, "Forbidden", "PERMISSION_DENIED",
                "缺少所需权限: " + requiredPermission.code(),
                Map.of("requiredPermission", requiredPermission.code()));
        this.requiredPermission = requiredPermission;
    }

    public JobPermission requiredPermission() {
        return requiredPermission;
    }
}
