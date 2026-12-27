package io.github.atengk.job.admin.security;

import java.util.Collections;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * 控制面 6 项固定语义权限原子（ADR-0008：零自建用户/RBAC 表，统一委派宿主授权系统裁决）。
 *
 * @author Ateng
 * @since 2026-12-27
 */
public enum JobPermission {

    READ("ateng-job:read"),
    LOG_READ("ateng-job:log:read"),
    DEFINITION_WRITE("ateng-job:definition:write"),
    EXECUTION_TRIGGER("ateng-job:execution:trigger"),
    EXECUTION_CANCEL("ateng-job:execution:cancel"),
    TENANT_ADMIN("ateng-job:tenant:admin");

    private static final Map<String, JobPermission> BY_CODE;
    private static final Set<JobPermission> ALL = Collections.unmodifiableSet(EnumSet.allOf(JobPermission.class));

    static {
        Map<String, JobPermission> map = new HashMap<>();
        for (JobPermission permission : values()) {
            map.put(permission.code, permission);
        }
        BY_CODE = Collections.unmodifiableMap(map);
    }

    private final String code;

    JobPermission(String code) {
        this.code = code;
    }

    public String code() {
        return code;
    }

    public static Optional<JobPermission> fromCode(String code) {
        if (code == null || code.isBlank()) {
            return Optional.empty();
        }
        return Optional.ofNullable(BY_CODE.get(code.trim()));
    }

    public static Set<JobPermission> all() {
        return ALL;
    }
}
