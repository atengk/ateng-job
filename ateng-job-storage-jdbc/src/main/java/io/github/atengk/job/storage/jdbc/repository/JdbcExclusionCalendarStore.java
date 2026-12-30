package io.github.atengk.job.storage.jdbc.repository;

import io.github.atengk.job.core.exception.AtengJobException;
import io.github.atengk.job.core.model.ExclusionCalendar;
import io.github.atengk.job.core.model.ExclusionCalendarQuery;
import io.github.atengk.job.core.model.PageResult;
import io.github.atengk.job.core.model.TenantScope;
import io.github.atengk.job.core.spi.ConnectionProvider;
import io.github.atengk.job.core.store.ExclusionCalendarStore;
import io.github.atengk.job.storage.jdbc.dialect.DialectDetector;
import io.github.atengk.job.storage.jdbc.dialect.SqlDialect;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Savepoint;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * 基于标准 JDBC 的 {@link ExclusionCalendarStore} 实现，兼容全部 9 种内置与 ANSI 方言。
 *
 * <p>删除保护策略：</p>
 * <ul>
 *   <li>普通租户日历：在事务内校验同租户下无任意 {@code JobDefinition.calendar_key} 与 {@code WorkflowDefinition.calendar_key} 引用后原子删除；</li>
 *   <li>{@code global} 公共日历：先在事务内锁行（支持 {@code FOR UPDATE} 方言）并核验跨租户有效引用计数
 *       （直接属于 {@code global} 或租户无同名覆盖日历的作业与工作流定义）为 0 后删除，规避 MySQL/MariaDB 1093 同表子查询限制。</li>
 * </ul>
 *
 * @author Ateng
 * @since 2026-12-29
 */
public final class JdbcExclusionCalendarStore implements ExclusionCalendarStore {

    private static final String SELECT_COLUMNS = """
            id, tenant_id, calendar_key, display_name, description, zone_id, rules_json,
            updated_by, version, created_at, updated_at
            """;

    private static final String INSERT_SQL = """
            INSERT INTO ateng_job_calendar (
                id, tenant_id, calendar_key, display_name, description, zone_id, rules_json,
                updated_by, version, created_at, updated_at
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            """;

    private static final String UPDATE_CAS_SQL = """
            UPDATE ateng_job_calendar
            SET display_name = ?, description = ?, zone_id = ?, rules_json = ?,
                updated_by = ?, version = version + 1, updated_at = ?
            WHERE tenant_id = ? AND calendar_key = ? AND version = ?
            """;

    private static final String LOCK_BY_KEY_SQL = """
            SELECT id FROM ateng_job_calendar WHERE tenant_id = ? AND calendar_key = ?
            """;

    private static final String COUNT_TENANT_REFS_SQL = """
            SELECT COUNT(*) FROM ateng_job_definition
            WHERE tenant_id = ? AND calendar_key = ?
            """;

    private static final String COUNT_TENANT_WORKFLOW_REFS_SQL = """
            SELECT COUNT(*) FROM ateng_job_workflow
            WHERE tenant_id = ? AND calendar_key = ?
            """;

    private static final String COUNT_GLOBAL_EFFECTIVE_REFS_SQL = """
            SELECT COUNT(*) FROM ateng_job_definition d
            WHERE d.calendar_key = ?
              AND (d.tenant_id = 'global'
                   OR NOT EXISTS (
                       SELECT 1 FROM ateng_job_calendar tc
                       WHERE tc.tenant_id = d.tenant_id AND tc.calendar_key = d.calendar_key
                   ))
            """;

    private static final String COUNT_GLOBAL_EFFECTIVE_WORKFLOW_REFS_SQL = """
            SELECT COUNT(*) FROM ateng_job_workflow w
            WHERE w.calendar_key = ?
              AND (w.tenant_id = 'global'
                   OR NOT EXISTS (
                       SELECT 1 FROM ateng_job_calendar tc
                       WHERE tc.tenant_id = w.tenant_id AND tc.calendar_key = w.calendar_key
                   ))
            """;

    private static final String DELETE_BY_KEY_SQL = """
            DELETE FROM ateng_job_calendar WHERE tenant_id = ? AND calendar_key = ?
            """;

    private static final String DELETE_TENANT_IF_UNUSED_SQL = """
            DELETE FROM ateng_job_calendar
            WHERE tenant_id = ? AND calendar_key = ?
              AND NOT EXISTS (
                  SELECT 1 FROM ateng_job_definition d
                  WHERE d.tenant_id = ateng_job_calendar.tenant_id
                    AND d.calendar_key = ateng_job_calendar.calendar_key
              )
              AND NOT EXISTS (
                  SELECT 1 FROM ateng_job_workflow w
                  WHERE w.tenant_id = ateng_job_calendar.tenant_id
                    AND w.calendar_key = ateng_job_calendar.calendar_key
              )
            """;

    private final ConnectionProvider connectionProvider;
    private final SqlDialect dialect;
    private final String lockByKeySql;

    public JdbcExclusionCalendarStore(ConnectionProvider connectionProvider) {
        this(connectionProvider, DialectDetector.detect(connectionProvider));
    }

    public JdbcExclusionCalendarStore(ConnectionProvider connectionProvider, SqlDialect dialect) {
        this.connectionProvider = Objects.requireNonNull(connectionProvider, "connectionProvider 不能为空");
        this.dialect = Objects.requireNonNull(dialect, "dialect 不能为空");
        this.lockByKeySql = dialect.supportsSelectForUpdate()
                ? LOCK_BY_KEY_SQL + " FOR UPDATE"
                : LOCK_BY_KEY_SQL;
    }

    @Override
    public boolean insertIfAbsent(ExclusionCalendar calendar) {
        Objects.requireNonNull(calendar, "calendar 不能为空");
        return executeInTransaction("写入 ExclusionCalendar 失败: " + calendar.calendarKey(), (conn, externalTx) -> {
            if (JdbcCalendarSupport.findByKey(conn, calendar.tenantId(), calendar.calendarKey()).isPresent()) {
                return false;
            }
            // 参与外部事务（如 PostgreSQL/KingbaseES）时使用 Savepoint 隔离唯一键冲突，避免外层事务进入 25P02 aborted
            Savepoint sp = externalTx ? conn.setSavepoint() : null;
            try (PreparedStatement ps = conn.prepareStatement(INSERT_SQL)) {
                int i = 1;
                ps.setString(i++, calendar.id());
                ps.setString(i++, calendar.tenantId());
                ps.setString(i++, calendar.calendarKey());
                ps.setString(i++, calendar.displayName());
                JdbcSupport.setNullableString(ps, i++, calendar.description());
                ps.setString(i++, calendar.zoneId());
                JdbcSupport.setNullableClob(ps, i++, calendar.rulesJson(), dialect.clobSqlType());
                JdbcSupport.setNullableString(ps, i++, calendar.updatedBy());
                ps.setLong(i++, calendar.version());
                ps.setLong(i++, calendar.createdAt());
                ps.setLong(i, calendar.updatedAt());
                ps.executeUpdate();
            } catch (SQLException e) {
                if (dialect.isUniqueConstraintViolation(e)) {
                    if (sp != null) {
                        rollbackToSavepointQuietly(conn, sp);
                    }
                    return false;
                }
                if (sp != null) {
                    rollbackToSavepointQuietly(conn, sp);
                }
                throw e;
            }
            if (sp != null) {
                releaseSavepointQuietly(conn, sp);
            }
            return true;
        });
    }

    @Override
    public Optional<ExclusionCalendar> findByKey(String tenantId, String calendarKey) {
        if (calendarKey == null || calendarKey.isBlank()) {
            return Optional.empty();
        }
        String effectiveTenant = (tenantId == null || tenantId.isBlank()) ? TenantScope.DEFAULT_ID : tenantId;
        Connection conn = null;
        try {
            conn = connectionProvider.getConnection();
            return JdbcCalendarSupport.findByKey(conn, effectiveTenant, calendarKey);
        } catch (SQLException e) {
            throw new AtengJobException("查询 ExclusionCalendar 失败: " + calendarKey, e);
        } finally {
            connectionProvider.releaseConnection(conn);
        }
    }

    @Override
    public PageResult<ExclusionCalendar> query(ExclusionCalendarQuery query) {
        Objects.requireNonNull(query, "query 不能为空");
        StringBuilder where = new StringBuilder(" WHERE 1 = 1");
        List<Object> params = new ArrayList<>();
        appendTenantScopeFilter(where, query.tenantId(), query.includeGlobal(), params);

        if (query.keyword() != null && !query.keyword().isBlank()) {
            String escaped = "%" + escapeLike(query.keyword().trim().toLowerCase(Locale.ROOT)) + "%";
            where.append(" AND (LOWER(calendar_key) LIKE ? ESCAPE '!' ")
                    .append("OR LOWER(display_name) LIKE ? ESCAPE '!')");
            params.add(escaped);
            params.add(escaped);
        }

        String countSql = "SELECT COUNT(*) FROM ateng_job_calendar" + where;
        String selectSql = dialect.applyPage(
                "SELECT " + SELECT_COLUMNS + " FROM ateng_job_calendar" + where
                        + " ORDER BY tenant_id ASC, calendar_key ASC");

        Connection conn = null;
        try {
            conn = connectionProvider.getConnection();
            long total;
            try (PreparedStatement ps = conn.prepareStatement(countSql)) {
                JdbcSupport.bindParams(ps, params);
                try (ResultSet rs = ps.executeQuery()) {
                    total = rs.next() ? rs.getLong(1) : 0L;
                }
            }
            if (total == 0L || query.offset() >= total) {
                return new PageResult<>(query.page(), query.size(), total, List.of());
            }
            List<ExclusionCalendar> items = new ArrayList<>();
            try (PreparedStatement ps = conn.prepareStatement(selectSql)) {
                int nextIdx = JdbcSupport.bindParams(ps, params);
                JdbcSupport.bindPageParams(ps, nextIdx, dialect, query.size(), query.offset());
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        items.add(JdbcCalendarSupport.mapCalendar(rs));
                    }
                }
            }
            return new PageResult<>(query.page(), query.size(), total, items);
        } catch (SQLException e) {
            throw new AtengJobException("分页查询 ExclusionCalendar 失败", e);
        } finally {
            connectionProvider.releaseConnection(conn);
        }
    }

    @Override
    public List<ExclusionCalendar> findAllByTenant(String tenantId, boolean includeGlobal) {
        String effectiveTenant = (tenantId == null || tenantId.isBlank()) ? TenantScope.DEFAULT_ID : tenantId;
        StringBuilder where = new StringBuilder(" WHERE 1 = 1");
        List<Object> params = new ArrayList<>();
        appendTenantScopeFilter(where, effectiveTenant, includeGlobal, params);
        String sql = "SELECT " + SELECT_COLUMNS + " FROM ateng_job_calendar" + where
                + " ORDER BY tenant_id ASC, calendar_key ASC";
        List<ExclusionCalendar> result = new ArrayList<>();
        Connection conn = null;
        try {
            conn = connectionProvider.getConnection();
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                JdbcSupport.bindParams(ps, params);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        result.add(JdbcCalendarSupport.mapCalendar(rs));
                    }
                }
            }
            return result;
        } catch (SQLException e) {
            throw new AtengJobException("按租户查询 ExclusionCalendar 列表失败: " + effectiveTenant, e);
        } finally {
            connectionProvider.releaseConnection(conn);
        }
    }

    @Override
    public boolean update(ExclusionCalendar updated, long expectedVersion) {
        Objects.requireNonNull(updated, "updated 不能为空");
        return executeInTransaction("更新 ExclusionCalendar 失败: " + updated.calendarKey(), (conn, externalTx) -> {
            try (PreparedStatement ps = conn.prepareStatement(UPDATE_CAS_SQL)) {
                int i = 1;
                ps.setString(i++, updated.displayName());
                JdbcSupport.setNullableString(ps, i++, updated.description());
                ps.setString(i++, updated.zoneId());
                JdbcSupport.setNullableClob(ps, i++, updated.rulesJson(), dialect.clobSqlType());
                JdbcSupport.setNullableString(ps, i++, updated.updatedBy());
                ps.setLong(i++, updated.updatedAt());
                ps.setString(i++, updated.tenantId());
                ps.setString(i++, updated.calendarKey());
                ps.setLong(i, expectedVersion);
                return ps.executeUpdate() == 1;
            }
        });
    }

    @Override
    public long countReferencingDefinitions(String tenantId, String calendarKey) {
        String effectiveTenant = (tenantId == null || tenantId.isBlank()) ? TenantScope.DEFAULT_ID : tenantId;
        Connection conn = null;
        try {
            conn = connectionProvider.getConnection();
            return countRefsInConnection(conn, effectiveTenant, calendarKey);
        } catch (SQLException e) {
            throw new AtengJobException("统计 ExclusionCalendar 引用数失败: " + calendarKey, e);
        } finally {
            connectionProvider.releaseConnection(conn);
        }
    }

    @Override
    public Map<String, Long> countReferencingDefinitionsBatch(List<ExclusionCalendar> calendars) {
        if (calendars == null || calendars.isEmpty()) {
            return Map.of();
        }
        Map<String, Long> counts = new LinkedHashMap<>(calendars.size() * 2);
        Map<String, List<ExclusionCalendar>> tenantGroups = new LinkedHashMap<>();
        List<ExclusionCalendar> globalCalendars = new ArrayList<>();
        for (ExclusionCalendar cal : calendars) {
            counts.put(cal.id(), 0L);
            if (cal.isGlobal()) {
                globalCalendars.add(cal);
            } else {
                tenantGroups.computeIfAbsent(cal.tenantId(), k -> new ArrayList<>()).add(cal);
            }
        }
        Connection conn = null;
        try {
            conn = connectionProvider.getConnection();
            // 1. 按租户域批量 GROUP BY 统计普通租户日历引用数
            for (Map.Entry<String, List<ExclusionCalendar>> entry : tenantGroups.entrySet()) {
                String tenantId = entry.getKey();
                List<ExclusionCalendar> group = entry.getValue();
                List<String> keys = group.stream().map(ExclusionCalendar::calendarKey).toList();
                StringBuilder sql = new StringBuilder(
                        "SELECT calendar_key, COUNT(*) FROM ateng_job_definition WHERE tenant_id = ?");
                List<Object> params = new ArrayList<>(keys.size() + 1);
                params.add(tenantId);
                JdbcSupport.appendInClause(sql, "calendar_key", keys, params);
                sql.append(" GROUP BY calendar_key");
                Map<String, Long> byKey = queryGroupedCounts(conn, sql.toString(), params);
                StringBuilder wfSql = new StringBuilder(
                        "SELECT calendar_key, COUNT(*) FROM ateng_job_workflow WHERE tenant_id = ?");
                List<Object> wfParams = new ArrayList<>(keys.size() + 1);
                wfParams.add(tenantId);
                JdbcSupport.appendInClause(wfSql, "calendar_key", keys, wfParams);
                wfSql.append(" GROUP BY calendar_key");
                Map<String, Long> wfByKey = queryGroupedCounts(conn, wfSql.toString(), wfParams);
                for (ExclusionCalendar cal : group) {
                    counts.put(cal.id(),
                            byKey.getOrDefault(cal.calendarKey(), 0L) + wfByKey.getOrDefault(cal.calendarKey(), 0L));
                }
            }
            // 2. 单次 GROUP BY 统计 global 公共日历的跨租户有效引用数（叠加 JobDefinition 与 WorkflowDefinition）
            if (!globalCalendars.isEmpty()) {
                List<String> keys = globalCalendars.stream().map(ExclusionCalendar::calendarKey).toList();
                StringBuilder sql = new StringBuilder(
                        "SELECT d.calendar_key, COUNT(*) FROM ateng_job_definition d WHERE 1 = 1");
                List<Object> params = new ArrayList<>(keys.size());
                JdbcSupport.appendInClause(sql, "d.calendar_key", keys, params);
                sql.append(" AND (d.tenant_id = 'global' OR NOT EXISTS (")
                        .append("SELECT 1 FROM ateng_job_calendar tc ")
                        .append("WHERE tc.tenant_id = d.tenant_id AND tc.calendar_key = d.calendar_key)) ")
                        .append("GROUP BY d.calendar_key");
                Map<String, Long> byKey = queryGroupedCounts(conn, sql.toString(), params);

                StringBuilder wfSql = new StringBuilder(
                        "SELECT w.calendar_key, COUNT(*) FROM ateng_job_workflow w WHERE 1 = 1");
                List<Object> wfParams = new ArrayList<>(keys.size());
                JdbcSupport.appendInClause(wfSql, "w.calendar_key", keys, wfParams);
                wfSql.append(" AND (w.tenant_id = 'global' OR NOT EXISTS (")
                        .append("SELECT 1 FROM ateng_job_calendar tc ")
                        .append("WHERE tc.tenant_id = w.tenant_id AND tc.calendar_key = w.calendar_key)) ")
                        .append("GROUP BY w.calendar_key");
                Map<String, Long> wfByKey = queryGroupedCounts(conn, wfSql.toString(), wfParams);
                for (ExclusionCalendar cal : globalCalendars) {
                    counts.put(cal.id(),
                            byKey.getOrDefault(cal.calendarKey(), 0L) + wfByKey.getOrDefault(cal.calendarKey(), 0L));
                }
            }
            return counts;
        } catch (SQLException e) {
            throw new AtengJobException("批量统计 ExclusionCalendar 引用数失败", e);
        } finally {
            connectionProvider.releaseConnection(conn);
        }
    }

    @Override
    public boolean deleteByKeyIfUnused(String tenantId, String calendarKey) {
        String effectiveTenant = (tenantId == null || tenantId.isBlank()) ? TenantScope.DEFAULT_ID : tenantId;
        return executeInTransaction("删除 ExclusionCalendar 失败: " + calendarKey, (conn, externalTx) -> {
            if (TenantScope.GLOBAL_ID.equals(effectiveTenant)) {
                // 先锁日历行，再核验跨租户有效引用数为 0 后删除，避免 MySQL/MariaDB 同表子查询 Error 1093
                if (!lockCalendarRow(conn, effectiveTenant, calendarKey)) {
                    return false;
                }
                if (countRefsInConnection(conn, effectiveTenant, calendarKey) > 0L) {
                    return false;
                }
                try (PreparedStatement ps = conn.prepareStatement(DELETE_BY_KEY_SQL)) {
                    ps.setString(1, effectiveTenant);
                    ps.setString(2, calendarKey);
                    return ps.executeUpdate() == 1;
                }
            }
            try (PreparedStatement ps = conn.prepareStatement(DELETE_TENANT_IF_UNUSED_SQL)) {
                ps.setString(1, effectiveTenant);
                ps.setString(2, calendarKey);
                return ps.executeUpdate() == 1;
            }
        });
    }

    private <T> T executeInTransaction(String errorMessage, SqlTransactionAction<T> action) {
        Connection conn = null;
        try {
            conn = connectionProvider.getConnection();
            boolean prevAutoCommit = conn.getAutoCommit();
            if (connectionProvider.isTransactionActive() && prevAutoCommit) {
                throw new AtengJobException("外部事务标记为活跃但连接仍处于 autoCommit=true 状态");
            }
            boolean externalTx = connectionProvider.isTransactionActive() || !prevAutoCommit;
            if (!externalTx) {
                conn.setAutoCommit(false);
            }
            try {
                T result = action.execute(conn, externalTx);
                if (!externalTx) {
                    conn.commit();
                }
                return result;
            } catch (SQLException e) {
                if (!externalTx) {
                    JdbcSupport.rollbackQuietly(conn);
                }
                throw new AtengJobException(errorMessage, e);
            } catch (RuntimeException e) {
                if (!externalTx) {
                    JdbcSupport.rollbackQuietly(conn);
                }
                throw e;
            } finally {
                if (!externalTx) {
                    JdbcSupport.restoreAutoCommit(conn, prevAutoCommit);
                }
            }
        } catch (SQLException e) {
            throw new AtengJobException("获取数据库连接失败", e);
        } finally {
            connectionProvider.releaseConnection(conn);
        }
    }

    private static Map<String, Long> queryGroupedCounts(Connection conn, String sql, List<Object> params)
            throws SQLException {
        Map<String, Long> result = new LinkedHashMap<>();
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            JdbcSupport.bindParams(ps, params);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    result.put(rs.getString(1), rs.getLong(2));
                }
            }
        }
        return result;
    }

    private static void rollbackToSavepointQuietly(Connection conn, Savepoint sp) {
        if (conn == null || sp == null) {
            return;
        }
        try {
            conn.rollback(sp);
        } catch (SQLException ignored) {
            // 静默忽略保存点回滚失败，避免掩盖原始异常
        }
    }

    private static void releaseSavepointQuietly(Connection conn, Savepoint sp) {
        if (conn == null || sp == null) {
            return;
        }
        try {
            conn.releaseSavepoint(sp);
        } catch (SQLException ignored) {
            // 部分方言（如 Oracle）不支持显式释放 Savepoint，忽略以免干扰主流程
        }
    }

    @FunctionalInterface
    private interface SqlTransactionAction<T> {
        T execute(Connection conn, boolean externalTx) throws SQLException;
    }

    private boolean lockCalendarRow(Connection conn, String tenantId, String calendarKey) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(lockByKeySql)) {
            ps.setString(1, tenantId);
            ps.setString(2, calendarKey);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        }
    }

    private static long countRefsInConnection(Connection conn, String tenantId, String calendarKey) throws SQLException {
        long total = 0L;
        if (TenantScope.GLOBAL_ID.equals(tenantId)) {
            try (PreparedStatement ps = conn.prepareStatement(COUNT_GLOBAL_EFFECTIVE_REFS_SQL)) {
                ps.setString(1, calendarKey);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        total += rs.getLong(1);
                    }
                }
            }
            try (PreparedStatement ps = conn.prepareStatement(COUNT_GLOBAL_EFFECTIVE_WORKFLOW_REFS_SQL)) {
                ps.setString(1, calendarKey);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        total += rs.getLong(1);
                    }
                }
            }
            return total;
        }
        try (PreparedStatement ps = conn.prepareStatement(COUNT_TENANT_REFS_SQL)) {
            ps.setString(1, tenantId);
            ps.setString(2, calendarKey);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    total += rs.getLong(1);
                }
            }
        }
        try (PreparedStatement ps = conn.prepareStatement(COUNT_TENANT_WORKFLOW_REFS_SQL)) {
            ps.setString(1, tenantId);
            ps.setString(2, calendarKey);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    total += rs.getLong(1);
                }
            }
        }
        return total;
    }

    private static void appendTenantScopeFilter(StringBuilder where,
                                                String tenantId,
                                                boolean includeGlobal,
                                                List<Object> params) {
        if (includeGlobal && !TenantScope.GLOBAL_ID.equals(tenantId)) {
            where.append(" AND tenant_id IN (?, ?)");
            params.add(tenantId);
            params.add(TenantScope.GLOBAL_ID);
        } else {
            where.append(" AND tenant_id = ?");
            params.add(tenantId);
        }
    }

    private static String escapeLike(String raw) {
        return raw.replace("!", "!!").replace("%", "!%").replace("_", "!_");
    }
}
