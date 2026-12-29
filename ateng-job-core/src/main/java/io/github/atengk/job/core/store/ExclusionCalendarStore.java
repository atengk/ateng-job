package io.github.atengk.job.core.store;

import io.github.atengk.job.core.model.ExclusionCalendar;
import io.github.atengk.job.core.model.ExclusionCalendarQuery;
import io.github.atengk.job.core.model.PageResult;
import io.github.atengk.job.core.model.TenantScope;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * {@link ExclusionCalendar} 业务排除日历持久化存储接口，对应物理表 {@code ateng_job_calendar}。
 *
 * <p>遵循 {@link TenantScope} 复用契约：解析指定租户引用的 {@code calendarKey} 时优先命中当前租户域，
 * 未命中时自动回落至平台级 {@link TenantScope#GLOBAL_ID} 域。</p>
 *
 * @author Ateng
 * @since 2026-12-29
 */
public interface ExclusionCalendarStore {

    /**
     * 仅在 {@code (tenantId, calendarKey)} 尚不存在时插入新排除日历。
     *
     * @param calendar 待建档日历快照
     * @return 插入成功返回 {@code true}；已存在冲突返回 {@code false}
     */
    boolean insertIfAbsent(ExclusionCalendar calendar);

    /**
     * 精确按租户域与日历键查询单条排除日历（不回落 {@code global}）。
     *
     * @param tenantId    租户隔离域标识
     * @param calendarKey 日历业务键
     * @return 命中时返回日历快照
     */
    Optional<ExclusionCalendar> findByKey(String tenantId, String calendarKey);

    /**
     * 按租户优先、{@link TenantScope#GLOBAL_ID} 回落的规则解析生效排除日历。
     *
     * @param tenantId    调用定义所属租户域
     * @param calendarKey 日历业务键
     * @return 生效的排除日历快照
     */
    default Optional<ExclusionCalendar> resolveForTenant(String tenantId, String calendarKey) {
        if (calendarKey == null || calendarKey.isBlank()) {
            return Optional.empty();
        }
        String effectiveTenant = (tenantId == null || tenantId.isBlank()) ? TenantScope.DEFAULT_ID : tenantId;
        Optional<ExclusionCalendar> own = findByKey(effectiveTenant, calendarKey);
        if (own.isPresent() || TenantScope.GLOBAL_ID.equals(effectiveTenant)) {
            return own;
        }
        return findByKey(TenantScope.GLOBAL_ID, calendarKey);
    }

    /**
     * 分页查询排除日历（支持按当前租户及可选 {@code global} 公共域合并列出）。
     *
     * @param query 查询与分页参数
     * @return 标准分页结果
     */
    PageResult<ExclusionCalendar> query(ExclusionCalendarQuery query);

    /**
     * 列出指定租户（及可选 {@code global} 域）的全部排除日历（供年度节假日批量导出使用）。
     *
     * @param tenantId      租户隔离域标识
     * @param includeGlobal 是否包含 {@code global} 域日历
     * @return 按 {@code tenant_id ASC, calendar_key ASC} 排序的日历列表
     */
    List<ExclusionCalendar> findAllByTenant(String tenantId, boolean includeGlobal);

    /**
     * 使用乐观锁版本更新排除日历配置。
     *
     * @param updated         更新后的日历快照
     * @param expectedVersion 预期乐观锁版本
     * @return 更新成功返回 {@code true}；记录不存在或版本冲突返回 {@code false}
     */
    boolean update(ExclusionCalendar updated, long expectedVersion);

    /**
     * 统计当前有效引用该日历的 {@code JobDefinition} 数量。
     *
     * <p>对于普通租户日历统计同租户下引用数；对于 {@code global} 日历统计直接属于 {@code global}
     * 以及跨租户未以同名租户日历覆盖的有效引用定义数。</p>
     *
     * @param tenantId    日历所属租户域
     * @param calendarKey 日历业务键
     * @return 有效引用定义数
     */
    long countReferencingDefinitions(String tenantId, String calendarKey);

    /**
     * 批量统计一组排除日历各自的有效引用 {@code JobDefinition} 数量（消除列表页 N+1 查询）。
     *
     * @param calendars 待统计日历列表
     * @return 按 {@link ExclusionCalendar#id()} 索引的有效引用定义数映射
     */
    default Map<String, Long> countReferencingDefinitionsBatch(List<ExclusionCalendar> calendars) {
        if (calendars == null || calendars.isEmpty()) {
            return Map.of();
        }
        Map<String, Long> counts = new LinkedHashMap<>(calendars.size() * 2);
        for (ExclusionCalendar cal : calendars) {
            counts.put(cal.id(), countReferencingDefinitions(cal.tenantId(), cal.calendarKey()));
        }
        return counts;
    }

    /**
     * 原子校验无有效 {@code JobDefinition} 引用并删除排除日历。
     *
     * @param tenantId    日历所属租户域
     * @param calendarKey 日历业务键
     * @return 删除成功返回 {@code true}；记录不存在或仍被定义引用返回 {@code false}
     */
    boolean deleteByKeyIfUnused(String tenantId, String calendarKey);

    /**
     * 返回空实现（供纯远程 Worker 模式与无需日历存储的精简单元测试使用）。
     */
    static ExclusionCalendarStore noop() {
        return NoopExclusionCalendarStore.INSTANCE;
    }

    /**
     * 判断当前实例是否为 {@link #noop()} 占位实现。
     */
    default boolean isNoop() {
        return this == NoopExclusionCalendarStore.INSTANCE;
    }

    enum NoopExclusionCalendarStore implements ExclusionCalendarStore {
        INSTANCE;

        @Override
        public boolean insertIfAbsent(ExclusionCalendar calendar) {
            throw new UnsupportedOperationException("当前运行模式未装配 ExclusionCalendarStore");
        }

        @Override
        public Optional<ExclusionCalendar> findByKey(String tenantId, String calendarKey) {
            return Optional.empty();
        }

        @Override
        public PageResult<ExclusionCalendar> query(ExclusionCalendarQuery query) {
            return PageResult.empty(query.page(), query.size());
        }

        @Override
        public List<ExclusionCalendar> findAllByTenant(String tenantId, boolean includeGlobal) {
            return List.of();
        }

        @Override
        public boolean update(ExclusionCalendar updated, long expectedVersion) {
            throw new UnsupportedOperationException("当前运行模式未装配 ExclusionCalendarStore");
        }

        @Override
        public long countReferencingDefinitions(String tenantId, String calendarKey) {
            return 0L;
        }

        @Override
        public boolean deleteByKeyIfUnused(String tenantId, String calendarKey) {
            throw new UnsupportedOperationException("当前运行模式未装配 ExclusionCalendarStore");
        }
    }
}
