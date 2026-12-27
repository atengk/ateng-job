package io.github.atengk.job.core.model;

/**
 * 宿主隔离归属维度 {@code TenantScope} 值对象。
 *
 * @param id 租户标识；单租户缺省为 {@link #DEFAULT_ID}，平台级全局作用域为 {@link #GLOBAL_ID}
 * @author Ateng
 * @since 2026-12-27
 */
public record TenantScope(String id) {

    public static final String DEFAULT_ID = "default";
    public static final String GLOBAL_ID = "global";
    public static final TenantScope DEFAULT = new TenantScope(DEFAULT_ID);
    public static final TenantScope GLOBAL = new TenantScope(GLOBAL_ID);

    public TenantScope {
        if (id == null || id.isBlank()) {
            throw new IllegalArgumentException("TenantScope.id 不能为空");
        }
    }

    public static TenantScope of(String id) {
        return id == null || id.isBlank() ? DEFAULT : new TenantScope(id);
    }
}
