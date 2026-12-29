package io.github.atengk.job.storage.jdbc.repository;

import io.github.atengk.job.core.calendar.ExclusionCalendarEvaluator;
import io.github.atengk.job.core.model.ExclusionCalendar;
import io.github.atengk.job.core.model.TenantScope;
import io.github.atengk.job.core.spi.DefaultJobJsonCodec;
import io.github.atengk.job.core.spi.JobJsonCodec;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Optional;

/**
 * 同事务连接内的 {@link ExclusionCalendar} 轻量查询与求值器编译辅助类。
 *
 * <p>供 {@link JdbcFixedDelaySupport} 与 {@link JdbcJobDefinitionStore} 在既有写事务连接上
 * 按“当前租户优先、{@code global} 回落”解析排除日历，避免额外借用连接池连接引起连接枯竭或死锁。</p>
 *
 * @author Ateng
 * @since 2026-12-29
 */
public final class JdbcCalendarSupport {

    private static final JobJsonCodec FALLBACK_CODEC = new DefaultJobJsonCodec();

    private static final String SELECT_BY_TENANT_AND_KEY_SQL = """
            SELECT id, tenant_id, calendar_key, display_name, description, zone_id, rules_json,
                   updated_by, version, created_at, updated_at
            FROM ateng_job_calendar
            WHERE tenant_id = ? AND calendar_key = ?
            """;

    private JdbcCalendarSupport() {
    }

    /**
     * 在既有 JDBC 连接上按租户优先、{@code global} 回落解析并编译 {@link ExclusionCalendarEvaluator}。
     */
    public static Optional<ExclusionCalendarEvaluator> resolveEvaluator(Connection conn,
                                                                        String tenantId,
                                                                        String calendarKey,
                                                                        JobJsonCodec jsonCodec) throws SQLException {
        if (calendarKey == null || calendarKey.isBlank()) {
            return Optional.empty();
        }
        String effectiveTenant = (tenantId == null || tenantId.isBlank()) ? TenantScope.DEFAULT_ID : tenantId;
        Optional<ExclusionCalendar> found = findByKey(conn, effectiveTenant, calendarKey);
        if (found.isEmpty() && !TenantScope.GLOBAL_ID.equals(effectiveTenant)) {
            found = findByKey(conn, TenantScope.GLOBAL_ID, calendarKey);
        }
        JobJsonCodec codec = jsonCodec != null ? jsonCodec : FALLBACK_CODEC;
        return found.map(cal -> ExclusionCalendarEvaluator.fromCalendar(cal, codec));
    }

    static Optional<ExclusionCalendar> findByKey(Connection conn, String tenantId, String calendarKey)
            throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(SELECT_BY_TENANT_AND_KEY_SQL)) {
            ps.setString(1, tenantId);
            ps.setString(2, calendarKey);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(mapCalendar(rs)) : Optional.empty();
            }
        }
    }

    static ExclusionCalendar mapCalendar(ResultSet rs) throws SQLException {
        return new ExclusionCalendar(
                rs.getString("id"),
                rs.getString("tenant_id"),
                rs.getString("calendar_key"),
                rs.getString("display_name"),
                rs.getString("description"),
                rs.getString("zone_id"),
                rs.getString("rules_json"),
                rs.getString("updated_by"),
                rs.getLong("version"),
                rs.getLong("created_at"),
                rs.getLong("updated_at")
        );
    }
}
