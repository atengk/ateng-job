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
        this(requiredPermission, "缺少所需权限: " + requiredPermission.code());
    }

    public AdminPermissionDeniedException(JobPermission requiredPermission, String message) {
        super(403, "Forbidden", "PERMISSION_DENIED",
                message == null || message.isBlank() ? "缺少所需权限: " + requiredPermission.code() : message,
                Map.of("requiredPermission", requiredPermission.code()));
        this.requiredPermission = requiredPermission;
    }

    public JobPermission requiredPermission() {
        return requiredPermission;
    }
}
