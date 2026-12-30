package io.github.atengk.job.storage.jdbc.repository;

import io.github.atengk.job.core.exception.AtengJobException;
import io.github.atengk.job.core.model.ExecutionEvent;
import io.github.atengk.job.core.model.ExecutionEventType;
import io.github.atengk.job.core.model.WorkflowRunStatus;
import io.github.atengk.job.core.spi.ConnectionProvider;
import io.github.atengk.job.storage.jdbc.dialect.SqlDialect;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * 工作流级（{@code ateng_job_workflow}）持久化三阶防风暴聚合告警状态机与 {@code running_count} 漂移自愈辅助类。
 *
 * <p>严格镜像 {@link JdbcDefinitionQuotaAndAlertSupport} 的三阶防风暴算法（阈值滤波 → 冷却窗口抑制计数 →
 * 冷却恢复/再告警附带抑制汇总），在已持有 {@code ateng_job_workflow} 行锁的事务内原子更新连续失败计数、
 * 冷却窗口时间戳与抑制次数，并产出 {@link ExecutionEventType#WORKFLOW_ALERT_TRIGGERED} /
 * {@link ExecutionEventType#WORKFLOW_ALERT_RECOVERED} 旁路领域事件。</p>
 *
 * @author Ateng
 * @since 2026-12-30
 */
public final class JdbcWorkflowQuotaAndAlertSupport {

    private static final Logger log = LoggerFactory.getLogger(JdbcWorkflowQuotaAndAlertSupport.class);

    private static final String LOCK_WORKFLOW_FOR_UPDATE_SQL = """
            SELECT id FROM ateng_job_workflow WHERE id = ? FOR UPDATE
            """;

    private static final String LOCK_WORKFLOW_UPDATE_SQL = """
            UPDATE ateng_job_workflow SET updated_at = updated_at WHERE id = ?
            """;

    private static final String SELECT_WORKFLOW_ALERT_STATE_BASE_SQL = """
            SELECT tenant_id, workflow_key, consecutive_failures,
                   alert_failure_threshold, alert_cooldown_ms,
                   last_alert_at, suppressed_alert_count
            FROM ateng_job_workflow
            WHERE id = ?
            """;

    private static final String UPDATE_WORKFLOW_ALERT_STATE_SQL = """
            UPDATE ateng_job_workflow
            SET consecutive_failures = ?, last_alert_at = ?, suppressed_alert_count = ?
            WHERE id = ?
            """;

    private static final String FIND_DRIFTED_WORKFLOWS_SQL = """
            SELECT w.id
            FROM ateng_job_workflow w
            LEFT JOIN (
                SELECT r.workflow_id, COUNT(*) AS actual_running
                FROM ateng_job_workflow_run r
                WHERE r.status = 'RUNNING'
                GROUP BY r.workflow_id
            ) c ON c.workflow_id = w.id
            WHERE w.running_count <> COALESCE(c.actual_running, 0)
            """;

    private static final String COUNT_ACTUAL_RUNNING_RUNS_SQL = """
            SELECT COUNT(*)
            FROM ateng_job_workflow_run
            WHERE workflow_id = ? AND status = 'RUNNING'
            """;

    private static final String SET_WORKFLOW_RUNNING_COUNT_SQL = """
            UPDATE ateng_job_workflow
            SET running_count = ?
            WHERE id = ?
            """;

    private JdbcWorkflowQuotaAndAlertSupport() {
    }

    /**
     * 在已锁定 {@code ateng_job_workflow} 行的事务内评估工作流终态三阶防风暴聚合告警，
     * 仅对 {@link WorkflowRunStatus#FAILED} 与 {@link WorkflowRunStatus#SUCCEEDED} 生效（{@code CANCELLED}/{@code DISCARDED} 跳过）。
     *
     * @param conn    当前事务连接（必须已先锁定目标工作流行）
     * @param ctx     工作流终态告警评估上下文
     * @param dialect 数据库方言（支持行锁时采用 {@code FOR UPDATE} 强制 current read）
     * @return 需旁路广播的 {@code WORKFLOW_ALERT_TRIGGERED} 或 {@code WORKFLOW_ALERT_RECOVERED} 事件
     */
    public static Optional<ExecutionEvent> evaluateWorkflowTerminalAlert(Connection conn,
                                                                         WorkflowAlertContext ctx,
                                                                         SqlDialect dialect) throws SQLException {
        if (ctx.terminalStatus() != WorkflowRunStatus.FAILED
                && ctx.terminalStatus() != WorkflowRunStatus.SUCCEEDED) {
            return Optional.empty();
        }
        if (ctx.workflowId() == null || ctx.workflowId().isBlank()) {
            return Optional.empty();
        }

        String tenantId;
        String workflowKey;
        int consecutiveFailures;
        int threshold;
        long cooldownMs;
        Long lastAlertAt;
        int suppressedCount;

        String selectSql = (dialect != null && dialect.supportsSelectForUpdate())
                ? SELECT_WORKFLOW_ALERT_STATE_BASE_SQL + " FOR UPDATE"
                : SELECT_WORKFLOW_ALERT_STATE_BASE_SQL;

        try (PreparedStatement ps = conn.prepareStatement(selectSql)) {
            ps.setString(1, ctx.workflowId());
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return Optional.empty();
                }
                tenantId = rs.getString("tenant_id");
                workflowKey = rs.getString("workflow_key");
                consecutiveFailures = rs.getInt("consecutive_failures");
                threshold = rs.getInt("alert_failure_threshold");
                cooldownMs = rs.getLong("alert_cooldown_ms");
                lastAlertAt = JdbcSupport.getNullableLong(rs, "last_alert_at");
                suppressedCount = rs.getInt("suppressed_alert_count");
            }
        }

        if (ctx.terminalStatus() == WorkflowRunStatus.SUCCEEDED) {
            if (consecutiveFailures == 0 && lastAlertAt == null && suppressedCount == 0) {
                return Optional.empty();
            }
            updateAlertState(conn, ctx.workflowId(), 0, null, 0);
            if (lastAlertAt == null) {
                return Optional.empty();
            }
            String summary = "工作流已恢复成功（恢复前连续失败 " + consecutiveFailures
                    + " 次，期间抑制告警 " + suppressedCount + " 次）";
            return Optional.of(new ExecutionEvent(
                    ExecutionEventType.WORKFLOW_ALERT_RECOVERED,
                    ctx.runId(),
                    tenantId,
                    workflowKey,
                    "workflow",
                    workflowKey,
                    1,
                    ctx.occurredAt(),
                    summary,
                    null,
                    null,
                    consecutiveFailures,
                    suppressedCount
            ));
        }

        // FAILED 分支：1. 连续失败计数 +1 并判定一阶阈值
        int nextFailures = consecutiveFailures + 1;
        if (threshold <= 0 || nextFailures < threshold) {
            updateAlertState(conn, ctx.workflowId(), nextFailures, lastAlertAt, suppressedCount);
            return Optional.empty();
        }

        // 2. 二阶冷却窗口抑制：窗内不重复发告警，仅累加抑制计数并记录观测日志
        boolean inCooldown = lastAlertAt != null
                && cooldownMs > 0L
                && (ctx.occurredAt() - lastAlertAt) < cooldownMs;
        if (inCooldown) {
            int nextSuppressed = suppressedCount + 1;
            updateAlertState(conn, ctx.workflowId(), nextFailures, lastAlertAt, nextSuppressed);
            log.info("[AtengJob][WORKFLOW_ALERT_SUPPRESSED] tenantId={}, workflowKey={}, runId={}, "
                            + "consecutiveFailures={}, suppressedAlertCount={}, cooldownMs={}",
                    tenantId, workflowKey, ctx.runId(), nextFailures, nextSuppressed, cooldownMs);
            return Optional.empty();
        }

        // 3. 三阶触发告警：更新 last_alert_at、清零抑制计数并携带上一窗口抑制汇总
        updateAlertState(conn, ctx.workflowId(), nextFailures, ctx.occurredAt(), 0);
        String summary = suppressedCount > 0
                ? "工作流连续失败 " + nextFailures + " 次触发告警（上一冷却窗口抑制 " + suppressedCount + " 次）"
                : "工作流连续失败 " + nextFailures + " 次触发告警";
        return Optional.of(new ExecutionEvent(
                ExecutionEventType.WORKFLOW_ALERT_TRIGGERED,
                ctx.runId(),
                tenantId,
                workflowKey,
                "workflow",
                workflowKey,
                1,
                ctx.occurredAt(),
                summary,
                ctx.errorCode(),
                ctx.errorMessage(),
                nextFailures,
                suppressedCount
        ));
    }

    /**
     * 按 {@code ateng_job_workflow_run} 实际 {@code RUNNING} 行数自愈校准漂移的 {@code running_count}。
     *
     * @param connectionProvider 连接提供器
     * @param dialect            数据库方言
     * @return 实际校准修正的工作流定义数量
     */
    public static int reconcileWorkflowRunningCounts(ConnectionProvider connectionProvider, SqlDialect dialect) {
        List<String> driftedIds = new ArrayList<>();
        Connection conn = null;
        try {
            conn = connectionProvider.getConnection();
            try (PreparedStatement ps = conn.prepareStatement(FIND_DRIFTED_WORKFLOWS_SQL);
                 ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    driftedIds.add(rs.getString("id"));
                }
            }
        } catch (SQLException e) {
            throw new AtengJobException("扫描漂移工作流 running_count 失败", e);
        } finally {
            connectionProvider.releaseConnection(conn);
        }

        int reconciled = 0;
        for (String workflowId : driftedIds) {
            if (reconcileSingleWorkflow(connectionProvider, workflowId, dialect)) {
                reconciled++;
            }
        }
        return reconciled;
    }

    private static boolean reconcileSingleWorkflow(ConnectionProvider connectionProvider,
                                                   String workflowId,
                                                   SqlDialect dialect) {
        Connection conn = null;
        try {
            conn = connectionProvider.getConnection();
            boolean prevAutoCommit = conn.getAutoCommit();
            conn.setAutoCommit(false);
            try {
                if (!lockWorkflowRow(conn, workflowId, dialect)) {
                    conn.rollback();
                    return false;
                }
                int actualRunning;
                try (PreparedStatement countPs = conn.prepareStatement(COUNT_ACTUAL_RUNNING_RUNS_SQL)) {
                    countPs.setString(1, workflowId);
                    try (ResultSet rs = countPs.executeQuery()) {
                        rs.next();
                        actualRunning = rs.getInt(1);
                    }
                }
                try (PreparedStatement updatePs = conn.prepareStatement(SET_WORKFLOW_RUNNING_COUNT_SQL)) {
                    updatePs.setInt(1, actualRunning);
                    updatePs.setString(2, workflowId);
                    updatePs.executeUpdate();
                }
                conn.commit();
                return true;
            } catch (SQLException e) {
                JdbcSupport.rollbackQuietly(conn);
                throw new AtengJobException("校准工作流 running_count 失败: " + workflowId, e);
            } finally {
                JdbcSupport.restoreAutoCommit(conn, prevAutoCommit);
            }
        } catch (SQLException e) {
            throw new AtengJobException("获取数据库连接失败", e);
        } finally {
            connectionProvider.releaseConnection(conn);
        }
    }

    private static boolean lockWorkflowRow(Connection conn, String workflowId, SqlDialect dialect) throws SQLException {
        if (dialect != null && dialect.supportsSelectForUpdate()) {
            try (PreparedStatement ps = conn.prepareStatement(LOCK_WORKFLOW_FOR_UPDATE_SQL)) {
                ps.setString(1, workflowId);
                try (ResultSet rs = ps.executeQuery()) {
                    return rs.next();
                }
            }
        }
        try (PreparedStatement ps = conn.prepareStatement(LOCK_WORKFLOW_UPDATE_SQL)) {
            ps.setString(1, workflowId);
            return ps.executeUpdate() == 1;
        }
    }

    private static void updateAlertState(Connection conn,
                                         String workflowId,
                                         int consecutiveFailures,
                                         Long lastAlertAt,
                                         int suppressedCount) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(UPDATE_WORKFLOW_ALERT_STATE_SQL)) {
            ps.setInt(1, consecutiveFailures);
            JdbcSupport.setNullableLong(ps, 2, lastAlertAt);
            ps.setInt(3, suppressedCount);
            ps.setString(4, workflowId);
            ps.executeUpdate();
        }
    }

    /**
     * 工作流终态告警评估上下文。
     */
    public record WorkflowAlertContext(
            String workflowId,
            String runId,
            WorkflowRunStatus terminalStatus,
            long occurredAt,
            String errorCode,
            String errorMessage
    ) {
    }
}
