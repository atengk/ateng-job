package io.github.atengk.job.storage.jdbc.repository;

import io.github.atengk.job.core.exception.AtengJobException;
import io.github.atengk.job.core.model.DefinitionSource;
import io.github.atengk.job.core.model.JobDefinition;
import io.github.atengk.job.core.model.MisfirePolicy;
import io.github.atengk.job.core.model.OverlappingPolicy;
import io.github.atengk.job.core.model.TriggerType;
import io.github.atengk.job.core.spi.ConnectionProvider;
import io.github.atengk.job.core.store.JobDefinitionStore;
import io.github.atengk.job.storage.jdbc.dialect.SqlDialect;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.util.Objects;
import java.util.Optional;

/**
 * 基于标准 JDBC 的 {@link JobDefinitionStore} 实现，严格守护 DB-Wins 首次建档语义。
 *
 * @author Ateng
 * @since 2026-12-27
 */
public final class JdbcJobDefinitionStore implements JobDefinitionStore {

    private static final String INSERT_SQL = """
            INSERT INTO ateng_job_definition (
                id, tenant_id, definition_key, worker_group, handler_name, display_name, description,
                trigger_type, trigger_config, default_params, params_schema,
                overlapping_policy, misfire_policy, misfire_threshold_ms,
                max_concurrency, max_queue_size, running_count,
                max_retries, retry_backoff_ms, failover_max_retries, timeout_ms,
                enabled, next_fire_at, last_fire_at,
                consecutive_failures, alert_failure_threshold, alert_cooldown_ms, last_alert_at, suppressed_alert_count,
                calendar_key, source, updated_by, version, created_at, updated_at
            ) VALUES (
                ?, ?, ?, ?, ?, ?, ?,
                ?, ?, ?, ?,
                ?, ?, ?,
                ?, ?, ?,
                ?, ?, ?, ?,
                ?, ?, ?,
                ?, ?, ?, ?, ?,
                ?, ?, ?, ?, ?, ?
            )
            """;

    private static final String SELECT_BY_KEY_SQL = """
            SELECT id, tenant_id, definition_key, worker_group, handler_name, display_name, description,
                   trigger_type, trigger_config, default_params, params_schema,
                   overlapping_policy, misfire_policy, misfire_threshold_ms,
                   max_concurrency, max_queue_size, running_count,
                   max_retries, retry_backoff_ms, failover_max_retries, timeout_ms,
                   enabled, next_fire_at, last_fire_at,
                   consecutive_failures, alert_failure_threshold, alert_cooldown_ms, last_alert_at, suppressed_alert_count,
                   calendar_key, source, updated_by, version, created_at, updated_at
            FROM ateng_job_definition
            WHERE tenant_id = ? AND definition_key = ?
            """;

    private final ConnectionProvider connectionProvider;
    private final SqlDialect dialect;

    public JdbcJobDefinitionStore(ConnectionProvider connectionProvider, SqlDialect dialect) {
        this.connectionProvider = Objects.requireNonNull(connectionProvider, "connectionProvider 不能为空");
        this.dialect = Objects.requireNonNull(dialect, "dialect 不能为空");
    }

    @Override
    public boolean insertIfAbsent(JobDefinition definition) {
        Objects.requireNonNull(definition, "definition 不能为空");
        Connection conn = null;
        try {
            conn = connectionProvider.getConnection();
            boolean prevAutoCommit = conn.getAutoCommit();
            conn.setAutoCommit(false);
            try (PreparedStatement ps = conn.prepareStatement(INSERT_SQL)) {
                bindDefinition(ps, definition);
                ps.executeUpdate();
                conn.commit();
                return true;
            } catch (SQLException e) {
                JdbcSupport.rollbackQuietly(conn);
                if (dialect.isUniqueConstraintViolation(e)) {
                    // DB-Wins：已存在定义绝不被启动期代码元数据覆盖
                    return false;
                }
                throw new AtengJobException("插入 JobDefinition 失败: " + definition.definitionKey(), e);
            } finally {
                JdbcSupport.restoreAutoCommit(conn, prevAutoCommit);
            }
        } catch (SQLException e) {
            throw new AtengJobException("获取数据库连接失败", e);
        } finally {
            connectionProvider.releaseConnection(conn);
        }
    }

    @Override
    public Optional<JobDefinition> findByKey(String tenantId, String definitionKey) {
        Connection conn = null;
        try {
            conn = connectionProvider.getConnection();
            try (PreparedStatement ps = conn.prepareStatement(SELECT_BY_KEY_SQL)) {
                ps.setString(1, tenantId);
                ps.setString(2, definitionKey);
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) {
                        return Optional.empty();
                    }
                    return Optional.of(mapDefinition(rs));
                }
            }
        } catch (SQLException e) {
            throw new AtengJobException("查询 JobDefinition 失败: " + definitionKey, e);
        } finally {
            connectionProvider.releaseConnection(conn);
        }
    }

    private static void bindDefinition(PreparedStatement ps, JobDefinition def) throws SQLException {
        int i = 1;
        ps.setString(i++, def.id());
        ps.setString(i++, def.tenantId());
        ps.setString(i++, def.definitionKey());
        ps.setString(i++, def.workerGroup());
        ps.setString(i++, def.handlerName());
        ps.setString(i++, def.displayName());
        setNullableString(ps, i++, def.description());
        ps.setString(i++, def.triggerType().name());
        ps.setString(i++, def.triggerConfig());
        setNullableString(ps, i++, def.defaultParams());
        setNullableString(ps, i++, def.paramsSchema());
        ps.setString(i++, def.overlappingPolicy().name());
        ps.setString(i++, def.misfirePolicy().name());
        ps.setLong(i++, def.misfireThresholdMs());
        ps.setInt(i++, def.maxConcurrency());
        ps.setInt(i++, def.maxQueueSize());
        ps.setInt(i++, def.runningCount());
        ps.setInt(i++, def.maxRetries());
        ps.setLong(i++, def.retryBackoffMs());
        ps.setInt(i++, def.failoverMaxRetries());
        ps.setLong(i++, def.timeoutMs());
        ps.setInt(i++, def.enabled() ? 1 : 0);
        setNullableLong(ps, i++, def.nextFireAt());
        setNullableLong(ps, i++, def.lastFireAt());
        ps.setInt(i++, def.consecutiveFailures());
        ps.setInt(i++, def.alertFailureThreshold());
        ps.setLong(i++, def.alertCooldownMs());
        setNullableLong(ps, i++, def.lastAlertAt());
        ps.setInt(i++, def.suppressedAlertCount());
        setNullableString(ps, i++, def.calendarKey());
        ps.setString(i++, def.source().name());
        setNullableString(ps, i++, def.updatedBy());
        ps.setLong(i++, def.version());
        ps.setLong(i++, def.createdAt());
        ps.setLong(i, def.updatedAt());
    }

    private static JobDefinition mapDefinition(ResultSet rs) throws SQLException {
        return new JobDefinition(
                rs.getString("id"),
                rs.getString("tenant_id"),
                rs.getString("definition_key"),
                rs.getString("worker_group"),
                rs.getString("handler_name"),
                rs.getString("display_name"),
                rs.getString("description"),
                TriggerType.valueOf(rs.getString("trigger_type")),
                rs.getString("trigger_config"),
                rs.getString("default_params"),
                rs.getString("params_schema"),
                OverlappingPolicy.valueOf(rs.getString("overlapping_policy")),
                MisfirePolicy.valueOf(rs.getString("misfire_policy")),
                rs.getLong("misfire_threshold_ms"),
                rs.getInt("max_concurrency"),
                rs.getInt("max_queue_size"),
                rs.getInt("running_count"),
                rs.getInt("max_retries"),
                rs.getLong("retry_backoff_ms"),
                rs.getInt("failover_max_retries"),
                rs.getLong("timeout_ms"),
                rs.getInt("enabled") == 1,
                JdbcSupport.getNullableLong(rs, "next_fire_at"),
                JdbcSupport.getNullableLong(rs, "last_fire_at"),
                rs.getInt("consecutive_failures"),
                rs.getInt("alert_failure_threshold"),
                rs.getLong("alert_cooldown_ms"),
                JdbcSupport.getNullableLong(rs, "last_alert_at"),
                rs.getInt("suppressed_alert_count"),
                rs.getString("calendar_key"),
                DefinitionSource.valueOf(rs.getString("source")),
                rs.getString("updated_by"),
                rs.getLong("version"),
                rs.getLong("created_at"),
                rs.getLong("updated_at")
        );
    }

    private static void setNullableString(PreparedStatement ps, int index, String value) throws SQLException {
        if (value == null) {
            ps.setNull(index, Types.VARCHAR);
        } else {
            ps.setString(index, value);
        }
    }

    private static void setNullableLong(PreparedStatement ps, int index, Long value) throws SQLException {
        if (value == null) {
            ps.setNull(index, Types.BIGINT);
        } else {
            ps.setLong(index, value);
        }
    }
}
