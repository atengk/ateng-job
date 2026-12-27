package io.github.atengk.job.storage.jdbc.repository;

import io.github.atengk.job.core.id.BizKeyHasher;
import io.github.atengk.job.core.model.JobExecution;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;

/**
 * 统一的热冷双表执行实例写入辅助类，严格遵守 ADR-0008“先热表、影响 1 行再冷表”顺序。
 *
 * @author Ateng
 * @since 2026-12-27
 */
final class JdbcExecutionWriter {

    private static final String INSERT_ACTIVE_SQL = """
            INSERT INTO ateng_job_execution_active (
                id, tenant_id, definition_id, definition_key, worker_group, handler_name,
                status, scheduled_at, attempt, lease_owner, lease_until, cancel_requested,
                biz_key, active_biz_key_hash, target_node_id, version, created_at
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, NULL, ?, ?, ?, ?, 0, ?)
            """;

    private static final String INSERT_COLD_SQL = """
            INSERT INTO ateng_job_execution (
                id, tenant_id, definition_id, definition_key, worker_group, handler_name,
                trigger_source, triggered_by, status, scheduled_at, started_at, finished_at,
                attempt, max_retries, failover_attempts, lease_owner, cancel_requested,
                biz_key, params_snapshot, result_summary, error_code, error_message, error_stack,
                trace_parent, target_node_id, parent_execution_id, root_execution_id,
                created_at, updated_at
            ) VALUES (
                ?, ?, ?, ?, ?, ?,
                ?, ?, ?, ?, ?, ?,
                ?, ?, ?, ?, ?,
                ?, ?, ?, ?, ?, ?,
                ?, ?, ?, ?,
                ?, ?
            )
            """;

    private JdbcExecutionWriter() {
    }

    static int insertActiveAndCold(Connection conn, JobExecution execution) throws SQLException {
        String activeBizKeyHash = BizKeyHasher.hashOrNull(
                execution.tenantId(), execution.definitionKey(), execution.bizKey());
        int activeRows = insertActiveOnly(conn, execution, activeBizKeyHash);
        if (activeRows == 1) {
            insertColdOnly(conn, execution);
        }
        return activeRows;
    }

    static int insertActiveOnly(Connection conn, JobExecution execution, String activeBizKeyHash) throws SQLException {
        try (PreparedStatement activePs = conn.prepareStatement(INSERT_ACTIVE_SQL)) {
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
            activePs.setLong(15, execution.createdAt());
            return activePs.executeUpdate();
        }
    }

    static void insertColdOnly(Connection conn, JobExecution execution) throws SQLException {
        try (PreparedStatement coldPs = conn.prepareStatement(INSERT_COLD_SQL)) {
            bindColdExecution(coldPs, execution);
            coldPs.executeUpdate();
        }
    }

    private static void bindColdExecution(PreparedStatement ps, JobExecution exec) throws SQLException {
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
        JdbcSupport.setNullableString(ps, i++, exec.paramsSnapshot());
        JdbcSupport.setNullableString(ps, i++, exec.resultSummary());
        JdbcSupport.setNullableString(ps, i++, exec.errorCode());
        JdbcSupport.setNullableString(ps, i++, exec.errorMessage());
        JdbcSupport.setNullableString(ps, i++, exec.errorStack());
        JdbcSupport.setNullableString(ps, i++, exec.traceParent());
        JdbcSupport.setNullableString(ps, i++, exec.targetNodeId());
        JdbcSupport.setNullableString(ps, i++, exec.parentExecutionId());
        JdbcSupport.setNullableString(ps, i++, exec.rootExecutionId());
        ps.setLong(i++, exec.createdAt());
        ps.setLong(i, exec.updatedAt());
    }
}
