package io.github.atengk.job.storage.jdbc.repository;

import io.github.atengk.job.core.id.BizKeyHasher;
import io.github.atengk.job.core.model.JobExecution;
import io.github.atengk.job.storage.jdbc.dialect.SqlDialect;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Types;
import java.util.List;

/**
 * 统一的热冷双表执行实例写入辅助类，严格遵守 ADR-0008“先热表、影响 1 行再冷表”顺序，
 * 并支持 {@code SAVEPOINT} / {@code ON CONFLICT DO NOTHING} / {@code INSERT IGNORE} 三类无事务污染热表插入。
 *
 * @author Ateng
 * @since 2026-12-27
 */
final class JdbcExecutionWriter {

    private static final String INSERT_ACTIVE_VALUES_CLAUSE = """
            (
                id, tenant_id, definition_id, definition_key, worker_group, handler_name,
                status, scheduled_at, attempt, lease_owner, lease_until, cancel_requested,
                biz_key, active_biz_key_hash, target_node_id, parent_execution_id, execution_kind,
                version, created_at
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, NULL, ?, ?, ?, ?, ?, ?, 0, ?)
            """;

    private static final String INSERT_ACTIVE_SQL =
            "INSERT INTO ateng_job_execution_active " + INSERT_ACTIVE_VALUES_CLAUSE;

    private static final String INSERT_ACTIVE_ON_CONFLICT_SQL =
            "INSERT INTO ateng_job_execution_active " + INSERT_ACTIVE_VALUES_CLAUSE
                    + " ON CONFLICT (active_biz_key_hash) DO NOTHING";

    private static final String INSERT_ACTIVE_IGNORE_SQL =
            "INSERT IGNORE INTO ateng_job_execution_active " + INSERT_ACTIVE_VALUES_CLAUSE;

    private static final String INSERT_COLD_SQL = """
            INSERT INTO ateng_job_execution (
                id, tenant_id, definition_id, definition_key, worker_group, handler_name,
                trigger_source, triggered_by, status, scheduled_at, started_at, finished_at,
                attempt, max_retries, failover_attempts, lease_owner, cancel_requested,
                biz_key, params_snapshot, result_summary, output_json, error_code, error_message, error_stack,
                trace_parent, target_node_id, parent_execution_id, root_execution_id,
                created_at, updated_at, execution_kind,
                shard_index, shard_total, shard_dedup_key, resumed_from_execution_id, workflow_node_id
            ) VALUES (
                ?, ?, ?, ?, ?, ?,
                ?, ?, ?, ?, ?, ?,
                ?, ?, ?, ?, ?,
                ?, ?, ?, ?, ?, ?, ?,
                ?, ?, ?, ?,
                ?, ?, ?,
                ?, ?, ?, ?, ?
            )
            """;

    private JdbcExecutionWriter() {
    }

    static int insertActiveAndCold(Connection conn, JobExecution execution, SqlDialect dialect) throws SQLException {
        String activeBizKeyHash = BizKeyHasher.hashOrNull(
                execution.tenantId(), execution.definitionKey(), execution.bizKey());
        int activeRows = insertActiveOnly(conn, execution, activeBizKeyHash);
        if (activeRows == 1) {
            insertColdOnly(conn, execution, dialect);
        }
        return activeRows;
    }

    static int insertActiveOnly(Connection conn, JobExecution execution, String activeBizKeyHash) throws SQLException {
        return executeActiveInsert(conn, INSERT_ACTIVE_SQL, execution, activeBizKeyHash);
    }

    static int insertActiveOnConflictDoNothing(Connection conn, JobExecution execution, String activeBizKeyHash)
            throws SQLException {
        return executeActiveInsert(conn, INSERT_ACTIVE_ON_CONFLICT_SQL, execution, activeBizKeyHash);
    }

    static int insertActiveIgnore(Connection conn, JobExecution execution, String activeBizKeyHash) throws SQLException {
        return executeActiveInsert(conn, INSERT_ACTIVE_IGNORE_SQL, execution, activeBizKeyHash);
    }

    static void insertColdOnly(Connection conn, JobExecution execution) throws SQLException {
        insertColdOnly(conn, execution, null);
    }

    static void insertColdOnly(Connection conn, JobExecution execution, SqlDialect dialect) throws SQLException {
        int clobSqlType = dialect != null ? dialect.clobSqlType() : Types.VARCHAR;
        try (PreparedStatement coldPs = conn.prepareStatement(INSERT_COLD_SQL)) {
            bindColdExecution(coldPs, execution, clobSqlType);
            coldPs.executeUpdate();
        }
    }

    /**
     * 批量仅写入冷表 {@code ateng_job_execution}（用于不可变「续跑失败分片」继承原父实例已 {@code SUCCEEDED} 分片快照）。
     */
    static void insertColdOnlyBatch(Connection conn,
                                    List<JobExecution> executions,
                                    SqlDialect dialect) throws SQLException {
        if (executions == null || executions.isEmpty()) {
            return;
        }
        int clobSqlType = dialect != null ? dialect.clobSqlType() : Types.VARCHAR;
        try (PreparedStatement coldPs = conn.prepareStatement(INSERT_COLD_SQL)) {
            for (JobExecution exec : executions) {
                bindColdExecution(coldPs, exec, clobSqlType);
                coldPs.addBatch();
            }
            coldPs.executeBatch();
        }
    }

    /**
     * 批量按“先热表、再冷表”顺序写入无 {@code bizKey} 子执行（专供 {@code SHARD_TASK} 批量派发高吞吐落盘）。
     */
    static void insertActiveAndColdBatch(Connection conn,
                                         List<JobExecution> executions,
                                         SqlDialect dialect) throws SQLException {
        if (executions == null || executions.isEmpty()) {
            return;
        }
        int clobSqlType = dialect != null ? dialect.clobSqlType() : Types.VARCHAR;
        try (PreparedStatement activePs = conn.prepareStatement(INSERT_ACTIVE_SQL)) {
            for (JobExecution exec : executions) {
                String activeBizKeyHash = BizKeyHasher.hashOrNull(
                        exec.tenantId(), exec.definitionKey(), exec.bizKey());
                bindActiveExecution(activePs, exec, activeBizKeyHash);
                activePs.addBatch();
            }
            activePs.executeBatch();
        }
        try (PreparedStatement coldPs = conn.prepareStatement(INSERT_COLD_SQL)) {
            for (JobExecution exec : executions) {
                bindColdExecution(coldPs, exec, clobSqlType);
                coldPs.addBatch();
            }
            coldPs.executeBatch();
        }
    }

    private static int executeActiveInsert(Connection conn,
                                           String sql,
                                           JobExecution execution,
                                           String activeBizKeyHash) throws SQLException {
        try (PreparedStatement activePs = conn.prepareStatement(sql)) {
            bindActiveExecution(activePs, execution, activeBizKeyHash);
            return activePs.executeUpdate();
        }
    }

    private static void bindActiveExecution(PreparedStatement activePs,
                                            JobExecution execution,
                                            String activeBizKeyHash) throws SQLException {
        activePs.setString(1, execution.id());
        activePs.setString(2, execution.tenantId());
        activePs.setString(3, execution.definitionId());
        activePs.setString(4, execution.definitionKey());
        activePs.setString(5, execution.workerGroup());
        activePs.setString(6, execution.handlerName());
        activePs.setString(7, execution.status().name());
        activePs.setLong(8, execution.scheduledAt());
        activePs.setInt(9, execution.attempt());
        JdbcSupport.setNullableString(activePs, 10, execution.leaseOwner());
        activePs.setInt(11, execution.cancelRequested() ? 1 : 0);
        JdbcSupport.setNullableString(activePs, 12, execution.bizKey());
        JdbcSupport.setNullableString(activePs, 13, activeBizKeyHash);
        JdbcSupport.setNullableString(activePs, 14, execution.targetNodeId());
        JdbcSupport.setNullableString(activePs, 15, execution.parentExecutionId());
        activePs.setString(16, execution.executionKind().name());
        activePs.setLong(17, execution.createdAt());
    }

    private static void bindColdExecution(PreparedStatement ps, JobExecution exec, int clobSqlType) throws SQLException {
        int i = 1;
        ps.setString(i++, exec.id());
        ps.setString(i++, exec.tenantId());
        ps.setString(i++, exec.definitionId());
        ps.setString(i++, exec.definitionKey());
        ps.setString(i++, exec.workerGroup());
        ps.setString(i++, exec.handlerName());
        ps.setString(i++, exec.triggerSource().name());
        JdbcSupport.setNullableString(ps, i++, exec.triggeredBy());
        ps.setString(i++, exec.status().name());
        ps.setLong(i++, exec.scheduledAt());
        JdbcSupport.setNullableLong(ps, i++, exec.startedAt());
        JdbcSupport.setNullableLong(ps, i++, exec.finishedAt());
        ps.setInt(i++, exec.attempt());
        ps.setInt(i++, exec.maxRetries());
        ps.setInt(i++, exec.failoverAttempts());
        JdbcSupport.setNullableString(ps, i++, exec.leaseOwner());
        ps.setInt(i++, exec.cancelRequested() ? 1 : 0);
        JdbcSupport.setNullableString(ps, i++, exec.bizKey());
        JdbcSupport.setNullableClob(ps, i++, exec.paramsSnapshot(), clobSqlType);
        JdbcSupport.setNullableString(ps, i++, exec.resultSummary());
        JdbcSupport.setNullableClob(ps, i++, exec.outputJson(), clobSqlType);
        JdbcSupport.setNullableString(ps, i++, exec.errorCode());
        JdbcSupport.setNullableString(ps, i++, exec.errorMessage());
        JdbcSupport.setNullableClob(ps, i++, exec.errorStack(), clobSqlType);
        JdbcSupport.setNullableString(ps, i++, exec.traceParent());
        JdbcSupport.setNullableString(ps, i++, exec.targetNodeId());
        JdbcSupport.setNullableString(ps, i++, exec.parentExecutionId());
        JdbcSupport.setNullableString(ps, i++, exec.rootExecutionId());
        ps.setLong(i++, exec.createdAt());
        ps.setLong(i++, exec.updatedAt());
        ps.setString(i++, exec.executionKind().name());
        JdbcSupport.setNullableInt(ps, i++, exec.shardIndex());
        JdbcSupport.setNullableInt(ps, i++, exec.shardTotal());
        JdbcSupport.setNullableString(ps, i++, exec.shardDedupKey());
        JdbcSupport.setNullableString(ps, i++, exec.resumedFromExecutionId());
        JdbcSupport.setNullableString(ps, i, exec.workflowNodeId());
    }
}
