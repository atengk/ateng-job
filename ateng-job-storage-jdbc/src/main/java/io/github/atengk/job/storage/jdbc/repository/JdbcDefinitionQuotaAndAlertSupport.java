package io.github.atengk.job.storage.jdbc.repository;

import io.github.atengk.job.core.exception.AtengJobException;
import io.github.atengk.job.core.model.ExecutionEvent;
import io.github.atengk.job.core.model.ExecutionEventType;
import io.github.atengk.job.core.model.JobExecutionStatus;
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
 * 共享的定义级 {@code running_count} 原子配额、自愈校准与集群持久化三阶防风暴告警辅助类。
 *
 * <p>所有多表写事务统一严格遵守锁序 {@code ateng_job_definition -> ateng_job_execution_active -> ateng_job_execution}，
 * 并通过单语句原子 {@code UPDATE ... WHERE} 配额扣占与可选 {@code FOR UPDATE} current read 消除
 * MySQL/MariaDB {@code REPEATABLE READ} 旧快照并发超发与告警状态丢失。</p>
 *
 * @author Ateng
 * @since 2026-12-27
 */
public final class JdbcDefinitionQuotaAndAlertSupport {

    private static final Logger log = LoggerFactory.getLogger(JdbcDefinitionQuotaAndAlertSupport.class);

    private static final String LOCK_DEF_UPDATE_SQL = """
            UPDATE ateng_job_definition
            SET updated_at = updated_at
            WHERE id = ?
            """;

    private static final String LOCK_DEF_FOR_UPDATE_SQL = """
            SELECT id FROM ateng_job_definition WHERE id = ? FOR UPDATE
            """;

    private static final String EXISTS_DEF_SQL = """
            SELECT 1 FROM ateng_job_definition WHERE id = ?
            """;

    /**
     * 单语句原子配额扣占：所有 8 库均强制 current read，彻底杜绝 REPEATABLE READ 快照读导致并发超发。
     */
    private static final String ATOMIC_ACQUIRE_SLOT_SQL = """
            UPDATE ateng_job_definition
            SET running_count = running_count + 1
            WHERE id = ?
              AND (
                  (overlapping_policy = 'CONCURRENT' AND (max_concurrency <= 0 OR running_count < max_concurrency))
                  OR (overlapping_policy <> 'CONCURRENT' AND running_count < 1)
              )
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

    private static final String SELECT_ALERT_STATE_BASE_SQL = """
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
                SELECT a.definition_id, COUNT(*) AS actual_running
                FROM ateng_job_execution_active a
                INNER JOIN ateng_job_execution e ON e.id = a.id
                WHERE a.status = 'RUNNING'
                  AND e.execution_kind NOT IN ('BROADCAST_CHILD', 'SHARD_MAP', 'SHARD_TASK', 'SHARD_REDUCE')
                GROUP BY a.definition_id
            ) r ON r.definition_id = d.id
            WHERE d.running_count <> COALESCE(r.actual_running, 0)
            """;

    private static final String COUNT_ACTUAL_RUNNING_SQL = """
            SELECT COUNT(*)
            FROM ateng_job_execution_active a
            INNER JOIN ateng_job_execution e ON e.id = a.id
            WHERE a.definition_id = ?
              AND a.status = 'RUNNING'
              AND e.execution_kind NOT IN ('BROADCAST_CHILD', 'SHARD_MAP', 'SHARD_TASK', 'SHARD_REDUCE')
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
        return lockDefinitionRow(conn, definitionId, null);
    }

    /**
     * 按目标方言先行锁定父定义行（支持行锁的数据库优先使用 {@code SELECT ... FOR UPDATE} 强制 current read）。
     *
     * @param conn         当前事务连接
     * @param definitionId 目标定义 ID
     * @param dialect      数据库方言，为 {@code null} 时使用通用 {@code UPDATE} 锁语句
     * @return 定义行存在返回 {@code true}
     */
    public static boolean lockDefinitionRow(Connection conn, String definitionId, SqlDialect dialect)
            throws SQLException {
        if (definitionId == null || definitionId.isBlank()) {
            return false;
        }
        if (dialect != null && dialect.supportsSelectForUpdate()) {
            try (PreparedStatement ps = conn.prepareStatement(LOCK_DEF_FOR_UPDATE_SQL)) {
                ps.setString(1, definitionId);
                try (ResultSet rs = ps.executeQuery()) {
                    return rs.next();
                }
            }
        }
        try (PreparedStatement ps = conn.prepareStatement(LOCK_DEF_UPDATE_SQL)) {
            ps.setString(1, definitionId);
            return ps.executeUpdate() == 1;
        }
    }

    /**
     * 在当前事务内以单语句原子条件更新尝试获取 1 个运行槽位。定义不存在（孤儿执行）时放行返回 {@code true}。
     *
     * @param conn         当前事务连接
     * @param definitionId 目标定义 ID
     * @return 获得槽位返回 {@code true}；已满配额返回 {@code false}
     */
    public static boolean tryAcquireSlot(Connection conn, String definitionId) throws SQLException {
        if (definitionId == null || definitionId.isBlank()) {
            return true;
        }
        int updated;
        try (PreparedStatement ps = conn.prepareStatement(ATOMIC_ACQUIRE_SLOT_SQL)) {
            ps.setString(1, definitionId);
            updated = ps.executeUpdate();
        }
        if (updated == 1) {
            return true;
        }
        // 仅在原子更新返回 0 行时区分“配额已满”与“父定义已被删除”
        try (PreparedStatement ps = conn.prepareStatement(EXISTS_DEF_SQL)) {
            ps.setString(1, definitionId);
            try (ResultSet rs = ps.executeQuery()) {
                return !rs.next();
            }
        }
    }

    /**
     * 递增父定义运行计数（专供已持父定义锁的 {@code BROADCAST_PARENT} 扇出时占用 1 槽位使用）。
     *
     * @param conn         当前事务连接
     * @param definitionId 目标定义 ID
     */
    public static void incrementRunningCount(Connection conn, String definitionId) throws SQLException {
        if (definitionId == null || definitionId.isBlank()) {
            return;
        }
        try (PreparedStatement ps = conn.prepareStatement(INC_RUNNING_COUNT_SQL)) {
            ps.setString(1, definitionId);
            ps.executeUpdate();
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
     * @param conn 当前事务连接（必须已通过 {@link #lockDefinitionRow} 锁定义行）
     * @param ctx  终态告警评估上下文
     * @return 需旁路发布的告警或恢复事件
     */
    public static Optional<ExecutionEvent> evaluateTerminalAlert(Connection conn, ExecutionAlertContext ctx)
            throws SQLException {
        return evaluateTerminalAlert(conn, ctx, null);
    }

    /**
     * 在已锁定父定义行的事务内更新三阶防风暴告警状态并生成 {@code ALERT_TRIGGERED} / {@code ALERT_RECOVERED} 事件。
     *
     * @param conn    当前事务连接（必须已通过 {@link #lockDefinitionRow} 锁定义行）
     * @param ctx     终态告警评估上下文
     * @param dialect 数据库方言，支持 {@code FOR UPDATE} 时确保读取最新已提交告警计数
     * @return 需旁路发布的告警或恢复事件
     */
    public static Optional<ExecutionEvent> evaluateTerminalAlert(Connection conn,
                                                                 ExecutionAlertContext ctx,
                                                                 SqlDialect dialect) throws SQLException {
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

        String selectSql = (dialect != null && dialect.supportsSelectForUpdate())
                ? SELECT_ALERT_STATE_BASE_SQL + " FOR UPDATE"
                : SELECT_ALERT_STATE_BASE_SQL;

        try (PreparedStatement ps = conn.prepareStatement(selectSql)) {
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

        // 2. 冷却窗口判定：窗内仅累计抑制次数，不重复发送告警，同时保留结构化抑制日志便于观测
        boolean inCooldown = lastAlertAt != null
                && cooldownMs > 0L
                && (ctx.occurredAt() - lastAlertAt) < cooldownMs;
        if (inCooldown) {
            int nextSuppressed = suppressedCount + 1;
            updateAlertState(conn, ctx.definitionId(), nextFailures, lastAlertAt, nextSuppressed);
            log.info("[AtengJob][ALERT_SUPPRESSED] tenantId={}, definitionKey={}, workerGroup={}, executionId={}, "
                            + "attempt={}, consecutiveFailures={}, suppressedAlertCount={}, cooldownMs={}",
                    tenantId, definitionKey, workerGroup, ctx.executionId(),
                    ctx.attempt(), nextFailures, nextSuppressed, cooldownMs);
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
        return reconcileRunningCounts(connectionProvider, null);
    }

    /**
     * 按热表 {@code RUNNING} 实况自愈校准全部漂移定义的 {@code running_count}（消除崩溃泄露或负值）。
     *
     * @param connectionProvider 连接提供器
     * @param dialect            数据库方言
     * @return 实际校准修正的定义数量
     */
    public static int reconcileRunningCounts(ConnectionProvider connectionProvider, SqlDialect dialect) {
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
            if (reconcileSingleDefinition(connectionProvider, definitionId, dialect)) {
                reconciled++;
            }
        }
        return reconciled;
    }

    private static boolean reconcileSingleDefinition(ConnectionProvider connectionProvider,
                                                     String definitionId,
                                                     SqlDialect dialect) {
        Connection conn = null;
        try {
            conn = connectionProvider.getConnection();
            boolean prevAutoCommit = conn.getAutoCommit();
            conn.setAutoCommit(false);
            try {
                // 先锁定父定义行，再重数热表 RUNNING 行数，保证校准值与并发认领/结算线性一致
                if (!lockDefinitionRow(conn, definitionId, dialect)) {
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
