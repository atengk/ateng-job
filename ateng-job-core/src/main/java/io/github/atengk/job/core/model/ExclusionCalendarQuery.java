package io.github.atengk.job.core.model;

/**
 * {@link ExclusionCalendar} 多条件分页查询参数。
 *
 * @param tenantId      当前租户域标识（必填）
 * @param includeGlobal 是否一并包含平台级 {@link TenantScope#GLOBAL_ID} 公共日历
 * @param keyword       可选模糊匹配关键字（匹配 {@code calendar_key} / {@code display_name}）
 * @param page          1-based 页码（最小为 1）
 * @param size          单页条数（默认 20，最大 200）
 * @author Ateng
 * @since 2026-12-29
 */
public record ExclusionCalendarQuery(
        String tenantId,
        boolean includeGlobal,
        String keyword,
        int page,
        int size
) {

    public ExclusionCalendarQuery {
        tenantId = JobInputValidator.defaultOrWithinLength(
                tenantId, TenantScope.DEFAULT_ID, "tenantId", JobInputValidator.MAX_TENANT_ID_LENGTH);
        keyword = JobInputValidator.trimToNull(keyword);
        page = Math.max(1, page);
        size = size <= 0 ? 20 : Math.min(size, 200);
    }

    public long offset() {
        return (long) (page - 1) * size;
    }
}
