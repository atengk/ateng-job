package io.github.atengk.job.storage.jdbc.repository;

import io.github.atengk.job.core.exception.AtengJobException;
import io.github.atengk.job.core.model.ExecutionEvent;
import io.github.atengk.job.core.model.ExecutionEventType;
import io.github.atengk.job.core.model.JobExecutionStatus;
import io.github.atengk.job.core.model.OverlappingPolicy;
import io.github.atengk.job.core.spi.ConnectionProvider;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * 共享的定义级 {@code running_count} 原子配额、自愈校准与集群持久化三阶防风暴告警辅助类。
 *
 * <p>所有多表写事务统一严格遵守锁序 {@code ateng_job_definition -> ateng_job_execution_active -> ateng_job_execution}，
 * 避免高并发认领、结算与租约回收之间出现 AB-BA 死锁。</p>
 *
 * @author Ateng
 * @since 2026-12-27
 */
public final class JdbcDefinitionQuotaAndAlertSupport {

    private static final String LOCK_DEF_SQL = """
            UPDATE ateng_job_definition
            SET updated_at = updated_at
            WHERE id = ?
            """;

    private static final String SELECT_DEF_QUOTA_SQL = """
            SELECT overlapping_policy, max_concurrency, running_count
            FROM ateng_job_definition
            WHERE id = ?
            """;

    private static final String INC_RUNNING_COUNT_SQL = """
            UPDATE ateng_job_definition
            SET running_count = running_count + 1
            WHERE id = ?
            """;

    private static final String DEC_RUNNING_COUNT_SQL = """
            UPDATE ateng_job_definition
            SET running_count = CASE WHEN running_count > 0 THEN running_count - 1 ELSE 0 END
            WHERE id = ?
            """;

    private static final String SELECT_ALERT_STATE_SQL = """
            SELECT tenant_id, definition_key, worker_group, handler_name,
                   consecutive_failures, alert_failure_threshold, alert_cooldown_ms,
                   last_alert_at, suppressed_alert_count
            FROM ateng_job_definition
            WHERE id = ?
            """;

    private static final String UPDATE_ALERT_STATE_SQL = """
            UPDATE ateng_job_definition
            SET consecutive_failures = ?, last_alert_at = ?, suppressed_alert_count = ?
            WHERE id = ?
            """;

    private static final String FIND_DRIFTED_DEFINITIONS_SQL = """
            SELECT d.id
            FROM ateng_job_definition d
            LEFT JOIN (
                SELECT definition_id, COUNT(*) AS actual_running
                FROM ateng_job_execution_active
                WHERE status = 'RUNNING'
                GROUP BY definition_id
            ) a ON a.definition_id = d.id
            WHERE d.running_count <> COALESCE(a.actual_running, 0)
            """;

    private static final String COUNT_ACTUAL_RUNNING_SQL = """
            SELECT COUNT(*) FROM ateng_job_execution_active
            WHERE definition_id = ? AND status = 'RUNNING'
            """;

    private static final String SET_RUNNING_COUNT_SQL = """
            UPDATE ateng_job_definition
            SET running_count = ?
            WHERE id = ?
            """;

    private JdbcDefinitionQuotaAndAlertSupport() {
    }

    /**
     * 先行锁定父定义行以固化锁序（{@code definition -> active -> cold}）。
     *
     * @param conn         当前事务连接
     * @param definitionId 目标定义 ID
     * @return 定义行存在返回 {@code true}
     */
    public static boolean lockDefinitionRow(Connection conn, String definitionId) throws SQLException {
        if (definitionId == null || definitionId.isBlank()) {
            return false;
        }
        try (PreparedStatement ps = conn.prepareStatement(LOCK_DEF_SQL)) {
            ps.setString(1, definitionId);
            return ps.executeUpdate() == 1;
        }
    }

    /**
     * 在当前事务内先锁父定义行，再按最新持久化 {@link OverlappingPolicy} 与 {@code max_concurrency}
     * 尝试获取 1 个运行槽位。定义不存在时放行返回 {@code true}。
     *
     * @param conn         当前事务连接
     * @param definitionId 目标定义 ID
     * @return 获得槽位返回 {@code true}；已满配额返回 {@code false}
     */
    public static boolean tryAcquireSlot(Connection conn, String definitionId) throws SQLException {
        if (!lockDefinitionRow(conn, definitionId)) {
            return true;
        }
        OverlappingPolicy policy;
        int maxConcurrency;
        int runningCount;
        try (PreparedStatement ps = conn.prepareStatement(SELECT_DEF_QUOTA_SQL)) {
            ps.setString(1, definitionId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return true;
                }
                policy = OverlappingPolicy.valueOf(rs.getString("overlapping_policy"));
                maxConcurrency = rs.getInt("max_concurrency");
                runningCount = rs.getInt("running_count");
            }
        }
        int limit = policy.effectiveConcurrencyLimit(maxConcurrency);
        if (limit > 0 && runningCount >= limit) {
            return false;
        }
        try (PreparedStatement ps = conn.prepareStatement(INC_RUNNING_COUNT_SQL)) {
            ps.setString(1, definitionId);
            return ps.executeUpdate() == 1;
        }
    }

    /**
     * 递减父定义运行计数（保底归零，永不出现负值）。
     *
     * @param conn         当前事务连接
     * @param definitionId 目标定义 ID
     */
    public static void decrementRunningCount(Connection conn, String definitionId) throws SQLException {
        if (definitionId == null || definitionId.isBlank()) {
            return;
        }
        try (PreparedStatement ps = conn.prepareStatement(DEC_RUNNING_COUNT_SQL)) {
            ps.setString(1, definitionId);
            ps.executeUpdate();
        }
    }

    /**
     * 在已锁定父定义行的事务内更新三阶防风暴告警状态并生成 {@code ALERT_TRIGGERED} / {@code ALERT_RECOVERED} 事件。
     *
     * <p>{@code CANCELLED} 与 {@code DISCARDED} 绝不修改失败计数或触发告警；
     * 冷却窗口内重复失败仅累加 {@code suppressed_alert_count}，窗口结束后首次失败携带该抑制计数触发告警；
     * 告警态后的首次 {@code SUCCEEDED} 原子清零并发送 {@code ALERT_RECOVERED}。</p>
     *
     * @param conn 当前事务连接（必须已通过 {@link #lockDefinitionRow} 锁定义行）
     * @param ctx  终态告警评估上下文
     * @return 需旁路发布的告警或恢复事件
     */
    public static Optional<ExecutionEvent> evaluateTerminalAlert(Connection conn, ExecutionAlertContext ctx)
            throws SQLException {
        if (ctx.terminalStatus() != JobExecutionStatus.FAILED
                && ctx.terminalStatus() != JobExecutionStatus.SUCCEEDED) {
            return Optional.empty();
        }
        if (ctx.definitionId() == null || ctx.definitionId().isBlank()) {
            return Optional.empty();
        }

        String tenantId;
        String definitionKey;
        String workerGroup;
        String handlerName;
        int consecutiveFailures;
        int threshold;
        long cooldownMs;
        Long lastAlertAt;
        int suppressedCount;

        try (PreparedStatement ps = conn.prepareStatement(SELECT_ALERT_STATE_SQL)) {
            ps.setString(1, ctx.definitionId());
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return Optional.empty();
                }
                tenantId = rs.getString("tenant_id");
                definitionKey = rs.getString("definition_key");
                workerGroup = rs.getString("worker_group");
                handlerName = rs.getString("handler_name");
                consecutiveFailures = rs.getInt("consecutive_failures");
                threshold = rs.getInt("alert_failure_threshold");
                cooldownMs = rs.getLong("alert_cooldown_ms");
                lastAlertAt = JdbcSupport.getNullableLong(rs, "last_alert_at");
                suppressedCount = rs.getInt("suppressed_alert_count");
            }
        }

        if (ctx.terminalStatus() == JobExecutionStatus.SUCCEEDED) {
            if (consecutiveFailures == 0 && lastAlertAt == null && suppressedCount == 0) {
                return Optional.empty();
            }
            updateAlertState(conn, ctx.definitionId(), 0, null, 0);
            if (lastAlertAt == null) {
                return Optional.empty();
            }
            String summary = "任务已恢复成功（恢复前连续失败 " + consecutiveFailures
                    + " 次，期间抑制告警 " + suppressedCount + " 次）";
            return Optional.of(new ExecutionEvent(
                    ExecutionEventType.ALERT_RECOVERED,
                    ctx.executionId(),
                    tenantId,
                    definitionKey,
                    workerGroup,
                    handlerName,
                    ctx.attempt(),
                    ctx.occurredAt(),
                    summary,
                    null,
                    null,
                    consecutiveFailures,
                    suppressedCount
            ));
        }

        // FAILED 分支：1. 连续失败计数 +1
        int nextFailures = consecutiveFailures + 1;
        if (threshold <= 0 || nextFailures < threshold) {
            updateAlertState(conn, ctx.definitionId(), nextFailures, lastAlertAt, suppressedCount);
            return Optional.empty();
        }

        // 2. 冷却窗口判定：窗内仅累计抑制次数，不重复发送告警
        boolean inCooldown = lastAlertAt != null
                && cooldownMs > 0L
                && (ctx.occurredAt() - lastAlertAt) < cooldownMs;
        if (inCooldown) {
            updateAlertState(conn, ctx.definitionId(), nextFailures, lastAlertAt, suppressedCount + 1);
            return Optional.empty();
        }

        // 3. 首次达阈值或冷却窗口已过：清零抑制计数、更新 last_alert_at 并发送 ALERT_TRIGGERED
        updateAlertState(conn, ctx.definitionId(), nextFailures, ctx.occurredAt(), 0);
        String summary = suppressedCount > 0
                ? "连续失败 " + nextFailures + " 次触发告警（上一冷却窗口抑制 " + suppressedCount + " 次）"
                : "连续失败 " + nextFailures + " 次触发告警";
        return Optional.of(new ExecutionEvent(
                ExecutionEventType.ALERT_TRIGGERED,
                ctx.executionId(),
                tenantId,
                definitionKey,
                workerGroup,
                handlerName,
                ctx.attempt(),
                ctx.occurredAt(),
                summary,
                ctx.errorCode(),
                ctx.errorMessage(),
                nextFailures,
                suppressedCount
        ));
    }

    /**
     * 按热表 {@code RUNNING} 实况自愈校准全部漂移定义的 {@code running_count}（消除崩溃泄露或负值）。
     *
     * @param connectionProvider 连接提供器
     * @return 实际校准修正的定义数量
     */
    public static int reconcileRunningCounts(ConnectionProvider connectionProvider) {
        List<String> driftedIds = new ArrayList<>();
        Connection conn = null;
        try {
            conn = connectionProvider.getConnection();
            try (PreparedStatement ps = conn.prepareStatement(FIND_DRIFTED_DEFINITIONS_SQL);
                 ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    driftedIds.add(rs.getString("id"));
                }
            }
        } catch (SQLException e) {
            throw new AtengJobException("扫描漂移 running_count 定义失败", e);
        } finally {
            connectionProvider.releaseConnection(conn);
        }

        int reconciled = 0;
        for (String definitionId : driftedIds) {
            if (reconcileSingleDefinition(connectionProvider, definitionId)) {
                reconciled++;
            }
        }
        return reconciled;
    }

    private static boolean reconcileSingleDefinition(ConnectionProvider connectionProvider, String definitionId) {
        Connection conn = null;
        try {
            conn = connectionProvider.getConnection();
            boolean prevAutoCommit = conn.getAutoCommit();
            conn.setAutoCommit(false);
            try {
                // 先锁定父定义行，再重数热表 RUNNING 行数，保证校准值与并发认领/结算线性一致
                if (!lockDefinitionRow(conn, definitionId)) {
                    conn.rollback();
                    return false;
                }
                int actualRunning;
                try (PreparedStatement countPs = conn.prepareStatement(COUNT_ACTUAL_RUNNING_SQL)) {
                    countPs.setString(1, definitionId);
                    try (ResultSet rs = countPs.executeQuery()) {
                        rs.next();
                        actualRunning = rs.getInt(1);
                    }
                }
                try (PreparedStatement updatePs = conn.prepareStatement(SET_RUNNING_COUNT_SQL)) {
                    updatePs.setInt(1, actualRunning);
                    updatePs.setString(2, definitionId);
                    updatePs.executeUpdate();
                }
                conn.commit();
                return true;
            } catch (SQLException e) {
                JdbcSupport.rollbackQuietly(conn);
                throw new AtengJobException("校准定义 running_count 失败: " + definitionId, e);
            } finally {
                JdbcSupport.restoreAutoCommit(conn, prevAutoCommit);
            }
        } catch (SQLException e) {
            throw new AtengJobException("获取数据库连接失败", e);
        } finally {
            connectionProvider.releaseConnection(conn);
        }
    }

    private static void updateAlertState(Connection conn,
                                         String definitionId,
                                         int consecutiveFailures,
                                         Long lastAlertAt,
                                         int suppressedCount) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(UPDATE_ALERT_STATE_SQL)) {
            ps.setInt(1, consecutiveFailures);
            JdbcSupport.setNullableLong(ps, 2, lastAlertAt);
            ps.setInt(3, suppressedCount);
            ps.setString(4, definitionId);
            ps.executeUpdate();
        }
    }

    public record ExecutionAlertContext(
            String definitionId,
            String executionId,
            int attempt,
            JobExecutionStatus terminalStatus,
            long occurredAt,
            String errorCode,
            String errorMessage
    ) {
    }
}
