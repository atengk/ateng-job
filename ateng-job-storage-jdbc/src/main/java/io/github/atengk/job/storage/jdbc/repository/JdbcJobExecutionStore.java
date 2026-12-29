package io.github.atengk.job.storage.jdbc.repository;

import io.github.atengk.job.core.exception.AtengJobException;
import io.github.atengk.job.core.exception.ExecutionAlreadyRunningException;
import io.github.atengk.job.core.id.BizKeyHasher;
import io.github.atengk.job.core.model.BizKeyConflictPolicy;
import io.github.atengk.job.core.model.CancelResult;
import io.github.atengk.job.core.model.EnqueueOutcome;
import io.github.atengk.job.core.model.ExecutionEvent;
import io.github.atengk.job.core.model.ExecutionEventType;
import io.github.atengk.job.core.model.ExecutionKind;
import io.github.atengk.job.core.model.ExecutionMetricBucket;
import io.github.atengk.job.core.model.ExecutionMetricsSummary;
import io.github.atengk.job.core.model.ExecutionQuery;
import io.github.atengk.job.core.model.JobExecution;
import io.github.atengk.job.core.model.JobExecutionStatus;
import io.github.atengk.job.core.model.LeaseSweepResult;
import io.github.atengk.job.core.model.PageResult;
import io.github.atengk.job.core.model.TenantScope;
import io.github.atengk.job.core.model.TriggerSource;
import io.github.atengk.job.core.schedule.TriggerScheduleCalculator;
import io.github.atengk.job.core.spi.ConnectionProvider;
import io.github.atengk.job.core.spi.DefaultJobJsonCodec;
import io.github.atengk.job.core.spi.JobJsonCodec;
import io.github.atengk.job.core.store.JobExecutionStore;
import io.github.atengk.job.storage.jdbc.dialect.DialectDetector;
import io.github.atengk.job.storage.jdbc.dialect.SqlDialect;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Savepoint;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * 基于标准 JDBC 的热冷双表 {@link JobExecutionStore} 实现。
 *
 * <p>入队逻辑严格遵守 ADR-0008“先热表、影响 1 行再冷表”顺序，并通过方言冲突恢复策略
 * （默认 JDBC {@link Savepoint} 局部回滚）保护调用方外层业务事务不被活跃 {@code bizKey} 唯一键冲突中止。</p>
 *
 * @author Ateng
 * @since 2026-12-27
 */
public final class JdbcJobExecutionStore implements JobExecutionStore {

    private static final int MAX_CONFLICT_ROUNDS = 5;

    private static final String COLD_COLUMNS = """
            id, tenant_id, definition_id, definition_key, worker_group, handler_name,
            trigger_source, triggered_by, status, scheduled_at, started_at, finished_at,
            attempt, max_retries, failover_attempts, lease_owner, cancel_requested,
            biz_key, params_snapshot, result_summary, error_code, error_message, error_stack,
            trace_parent, target_node_id, parent_execution_id, root_execution_id,
            created_at, updated_at, execution_kind
            """;

    private static final String SELECT_COLD_BY_ID_SQL = "SELECT " + COLD_COLUMNS
            + " FROM ateng_job_execution WHERE id = ?";

    private static final String SELECT_COLD_BY_DEF_BASE_SQL = "SELECT " + COLD_COLUMNS
            + " FROM ateng_job_execution WHERE tenant_id = ? AND definition_key = ? "
            + "ORDER BY created_at ASC, id ASC ";

    private static final String EXISTS_ACTIVE_SQL = "SELECT 1 FROM ateng_job_execution_active WHERE id = ?";

    private static final String SELECT_ACTIVE_BY_ID_SQL = """
            SELECT id, status
            FROM ateng_job_execution_active
            WHERE id = ?
            """;

    private static final String SELECT_ACTIVE_BY_HASH_SQL = """
            SELECT id, status
            FROM ateng_job_execution_active
            WHERE active_biz_key_hash = ?
            """;

    private static final String RESCHEDULE_ACTIVE_SQL = """
            UPDATE ateng_job_execution_active
            SET scheduled_at = ?, version = version + 1
            WHERE id = ? AND status = 'PENDING'
            """;

    private static final String RESCHEDULE_COLD_SQL = """
            UPDATE ateng_job_execution
            SET scheduled_at = ?, params_snapshot = ?, updated_at = ?
            WHERE id = ? AND status = 'PENDING'
            """;

    private static final String CANCEL_DELETE_PENDING_ACTIVE_SQL = """
            DELETE FROM ateng_job_execution_active
            WHERE id = ? AND status = 'PENDING'
            """;

    private static final String CANCEL_UPDATE_PENDING_COLD_SQL = """
            UPDATE ateng_job_execution
            SET status = 'CANCELLED', cancel_requested = 1, finished_at = ?, updated_at = ?
            WHERE id = ? AND status = 'PENDING'
            """;

    private static final String CANCEL_REQUEST_RUNNING_ACTIVE_SQL = """
            UPDATE ateng_job_execution_active
            SET cancel_requested = 1, version = version + 1
            WHERE id = ? AND status = 'RUNNING'
            """;

    private static final String CANCEL_REQUEST_RUNNING_COLD_SQL = """
            UPDATE ateng_job_execution
            SET cancel_requested = 1, updated_at = ?
            WHERE id = ? AND status = 'RUNNING'
            """;

    private static final String SELECT_EXPIRED_LEASES_BASE_SQL = """
            SELECT a.id, a.tenant_id, a.definition_id, a.definition_key, a.worker_group, a.handler_name,
                   a.attempt, a.lease_owner, a.cancel_requested, a.version,
                   e.failover_attempts, d.failover_max_retries
            FROM ateng_job_execution_active a
            INNER JOIN ateng_job_execution e ON e.id = a.id
            LEFT JOIN ateng_job_definition d ON d.id = a.definition_id
            WHERE a.status = 'RUNNING' AND a.lease_until IS NOT NULL AND a.lease_until <= ?
            ORDER BY a.lease_until ASC, a.id ASC
            """;

    private static final String SWEEP_DELETE_EXPIRED_ACTIVE_SQL = """
            DELETE FROM ateng_job_execution_active
            WHERE id = ? AND status = 'RUNNING' AND version = ? AND lease_until <= ?
            """;

    private static final String SWEEP_CANCEL_COLD_SQL = """
            UPDATE ateng_job_execution
            SET status = 'CANCELLED', finished_at = ?, updated_at = ?
            WHERE id = ?
            """;

    private static final String SWEEP_FAIL_COLD_SQL = """
            UPDATE ateng_job_execution
            SET status = 'FAILED', finished_at = ?, error_code = 'LEASE_EXPIRED',
                error_message = ?, updated_at = ?
            WHERE id = ?
            """;

    private static final String SELECT_ACTIVE_CANCEL_FLAG_SQL = """
            SELECT cancel_requested FROM ateng_job_execution_active
            WHERE id = ? AND status = 'RUNNING' AND version = ? AND lease_until <= ?
            """;

    private static final String SWEEP_RECOVER_ACTIVE_SQL = """
            UPDATE ateng_job_execution_active
            SET status = 'PENDING', scheduled_at = ?, attempt = attempt + 1,
                lease_owner = NULL, lease_until = NULL, version = version + 1
            WHERE id = ? AND status = 'RUNNING' AND version = ? AND lease_until <= ? AND cancel_requested = 0
            """;

    private static final String SWEEP_RECOVER_COLD_SQL = """
            UPDATE ateng_job_execution
            SET status = 'PENDING', scheduled_at = ?, attempt = attempt + 1,
                failover_attempts = failover_attempts + 1, lease_owner = NULL,
                error_code = 'LEASE_EXPIRED', error_message = ?, updated_at = ?
            WHERE id = ?
            """;

    private final ConnectionProvider connectionProvider;
    private final SqlDialect dialect;
    private final String selectColdByDefSql;
    private final String selectExpiredLeasesSql;
    private final String selectActiveByHashSql;
    private final TriggerScheduleCalculator scheduleCalculator;

    public JdbcJobExecutionStore(ConnectionProvider connectionProvider) {
        this(connectionProvider, DialectDetector.detect(connectionProvider), new DefaultJobJsonCodec());
    }

    public JdbcJobExecutionStore(ConnectionProvider connectionProvider, SqlDialect dialect) {
        this(connectionProvider, dialect, new DefaultJobJsonCodec());
    }

    public JdbcJobExecutionStore(ConnectionProvider connectionProvider, SqlDialect dialect, JobJsonCodec jsonCodec) {
        this.connectionProvider = Objects.requireNonNull(connectionProvider, "connectionProvider 不能为空");
        this.dialect = Objects.requireNonNull(dialect, "dialect 不能为空");
        this.selectColdByDefSql = dialect.applyLimit(SELECT_COLD_BY_DEF_BASE_SQL);
        this.selectExpiredLeasesSql = dialect.applyLimit(SELECT_EXPIRED_LEASES_BASE_SQL);
        this.selectActiveByHashSql = dialect.supportsSelectForUpdate()
                ? SELECT_ACTIVE_BY_HASH_SQL + " FOR UPDATE"
                : SELECT_ACTIVE_BY_HASH_SQL;
        this.scheduleCalculator = new TriggerScheduleCalculator(
                Objects.requireNonNull(jsonCodec, "jsonCodec 不能为空"));
    }

    @Override
    public EnqueueOutcome enqueue(JobExecution execution, BizKeyConflictPolicy conflictPolicy) {
        Objects.requireNonNull(execution, "execution 不能为空");
        BizKeyConflictPolicy effectivePolicy = conflictPolicy != null
                ? conflictPolicy
                : BizKeyConflictPolicy.IGNORE_EXISTING;
        String activeBizKeyHash = BizKeyHasher.hashOrNull(
                execution.tenantId(), execution.definitionKey(), execution.bizKey());

        Connection conn = null;
        try {
            conn = connectionProvider.getConnection();
            boolean prevAutoCommit = conn.getAutoCommit();
            if (connectionProvider.isTransactionActive() && prevAutoCommit) {
                throw new AtengJobException("外部事务标记为活跃但连接仍处于 autoCommit=true 状态，无法安全创建保存点");
            }
            // 只要存在线程绑定事务或调用方已关闭 autoCommit，就严格视为外部事务，绝不越权提交/回滚/改 autoCommit
            boolean externalTx = connectionProvider.isTransactionActive() || !prevAutoCommit;
            if (!externalTx) {
                conn.setAutoCommit(false);
            }
            try {
                EnqueueOutcome outcome = doEnqueue(conn, execution, activeBizKeyHash, effectivePolicy);
                if (!externalTx) {
                    conn.commit();
                }
                return outcome;
            } catch (SQLException e) {
                if (!externalTx) {
                    JdbcSupport.rollbackQuietly(conn);
                }
                throw new AtengJobException("入队 JobExecution 失败: " + execution.id(), e);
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

    @Override
    public CancelResult cancelByBizKey(String tenantId, String definitionKey, String bizKey, long nowMs) {
        if (definitionKey == null || definitionKey.isBlank()) {
            throw new IllegalArgumentException("cancelByBizKey 的 definitionKey 不能为空");
        }
        String effectiveTenantId = (tenantId == null || tenantId.isBlank())
                ? TenantScope.DEFAULT_ID
                : tenantId;
        String activeBizKeyHash = BizKeyHasher.hashOrNull(effectiveTenantId, definitionKey, bizKey);
        if (activeBizKeyHash == null) {
            return CancelResult.NOT_FOUND;
        }

        Connection conn = null;
        try {
            conn = connectionProvider.getConnection();
            boolean prevAutoCommit = conn.getAutoCommit();
            if (connectionProvider.isTransactionActive() && prevAutoCommit) {
                throw new AtengJobException("外部事务标记为活跃但连接仍处于 autoCommit=true 状态，无法安全执行原子取消");
            }
            boolean externalTx = connectionProvider.isTransactionActive() || !prevAutoCommit;
            if (!externalTx) {
                conn.setAutoCommit(false);
            }
            try {
                CancelResult result = doCancelByHash(conn, activeBizKeyHash, nowMs);
                if (!externalTx) {
                    conn.commit();
                }
                return result;
            } catch (SQLException e) {
                if (!externalTx) {
                    JdbcSupport.rollbackQuietly(conn);
                }
                throw new AtengJobException("按 bizKey 取消 JobExecution 失败: definitionKey="
                        + definitionKey + ", bizKey=" + bizKey, e);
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

    @Override
    public CancelResult cancelById(String executionId, long nowMs) {
        if (executionId == null || executionId.isBlank()) {
            return CancelResult.NOT_FOUND;
        }
        Connection conn = null;
        try {
            conn = connectionProvider.getConnection();
            boolean prevAutoCommit = conn.getAutoCommit();
            if (connectionProvider.isTransactionActive() && prevAutoCommit) {
                throw new AtengJobException("外部事务标记为活跃但连接仍处于 autoCommit=true 状态，无法安全执行原子取消");
            }
            boolean externalTx = connectionProvider.isTransactionActive() || !prevAutoCommit;
            if (!externalTx) {
                conn.setAutoCommit(false);
            }
            try {
                CancelResult result = doCancelActiveLookup(
                        conn,
                        c -> findActiveById(c, executionId),
                        "executionId=" + executionId,
                        nowMs
                );
                if (!externalTx) {
                    conn.commit();
                }
                return result;
            } catch (SQLException e) {
                if (!externalTx) {
                    JdbcSupport.rollbackQuietly(conn);
                }
                throw new AtengJobException("按 ID 取消 JobExecution 失败: executionId=" + executionId, e);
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

    @Override
    public PageResult<JobExecution> query(ExecutionQuery query) {
        Objects.requireNonNull(query, "query 不能为空");
        StringBuilder where = new StringBuilder(" WHERE 1 = 1");
        List<Object> params = new ArrayList<>();
        if (query.tenantId() != null && !query.tenantId().isBlank()) {
            where.append(" AND tenant_id = ?");
            params.add(query.tenantId());
        }
        if (!query.allowedWorkerGroups().isEmpty()) {
            JdbcSupport.appendInClause(where, "worker_group", query.allowedWorkerGroups(), params);
        }
        if (query.definitionKey() != null && !query.definitionKey().isBlank()) {
            where.append(" AND definition_key = ?");
            params.add(query.definitionKey());
        }
        if (query.workerGroup() != null && !query.workerGroup().isBlank()) {
            where.append(" AND worker_group = ?");
            params.add(query.workerGroup());
        }
        if (query.status() != null) {
            where.append(" AND status = ?");
            params.add(query.status().name());
        }
        if (query.triggerSource() != null) {
            where.append(" AND trigger_source = ?");
            params.add(query.triggerSource().name());
        }
        if (query.bizKey() != null && !query.bizKey().isBlank()) {
            where.append(" AND biz_key = ?");
            params.add(query.bizKey());
        }
        if (query.traceParent() != null && !query.traceParent().isBlank()) {
            where.append(" AND trace_parent = ?");
            params.add(query.traceParent());
        }
        if (query.fromCreatedAtMs() != null) {
            where.append(" AND created_at >= ?");
            params.add(query.fromCreatedAtMs());
        }
        if (query.toCreatedAtMs() != null) {
            where.append(" AND created_at <= ?");
            params.add(query.toCreatedAtMs());
        }

        String countSql = "SELECT COUNT(*) FROM ateng_job_execution" + where;
        String selectSql = dialect.applyPage(
                "SELECT " + COLD_COLUMNS + " FROM ateng_job_execution" + where
                        + " ORDER BY created_at DESC, id DESC");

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
            List<JobExecution> items = new ArrayList<>();
            try (PreparedStatement ps = conn.prepareStatement(selectSql)) {
                int nextIdx = JdbcSupport.bindParams(ps, params);
                JdbcSupport.bindPageParams(ps, nextIdx, dialect, query.size(), query.offset());
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        items.add(mapColdExecution(rs));
                    }
                }
            }
            return new PageResult<>(query.page(), query.size(), total, items);
        } catch (SQLException e) {
            throw new AtengJobException("分页查询 JobExecution 失败", e);
        } finally {
            connectionProvider.releaseConnection(conn);
        }
    }

    @Override
    public ExecutionMetricsSummary aggregateMetrics(String tenantId,
                                                    Set<String> allowedWorkerGroups,
                                                    long fromMs,
                                                    long toMs,
                                                    int bucketCount) {
        int safeBuckets = Math.max(1, Math.min(bucketCount, 60));
        long safeToMs = Math.max(fromMs, toMs);
        Set<String> groups = allowedWorkerGroups == null ? Set.of() : allowedWorkerGroups;

        StringBuilder activeSql = new StringBuilder("SELECT status, COUNT(*) FROM ateng_job_execution_active WHERE 1 = 1");
        List<Object> activeParams = new ArrayList<>();
        if (tenantId != null && !tenantId.isBlank()) {
            activeSql.append(" AND tenant_id = ?");
            activeParams.add(tenantId);
        }
        if (!groups.isEmpty()) {
            JdbcSupport.appendInClause(activeSql, "worker_group", groups, activeParams);
        }
        activeSql.append(" GROUP BY status");

        StringBuilder coldSql = new StringBuilder(
                "SELECT created_at, status, started_at, finished_at FROM ateng_job_execution WHERE created_at >= ? AND created_at <= ?");
        List<Object> coldParams = new ArrayList<>();
        coldParams.add(fromMs);
        coldParams.add(safeToMs);
        if (tenantId != null && !tenantId.isBlank()) {
            coldSql.append(" AND tenant_id = ?");
            coldParams.add(tenantId);
        }
        if (!groups.isEmpty()) {
            JdbcSupport.appendInClause(coldSql, "worker_group", groups, coldParams);
        }

        long spanMs = safeToMs == fromMs ? 1L : (safeToMs - fromMs > 0 ? safeToMs - fromMs : Long.MAX_VALUE);
        long bucketWidthMs = spanMs <= safeBuckets ? 1L : ((spanMs - 1L) / safeBuckets) + 1L;
        long[] bTotal = new long[safeBuckets];
        long[] bSucceeded = new long[safeBuckets];
        long[] bFailed = new long[safeBuckets];
        long[] bCancelled = new long[safeBuckets];
        long[] bDiscarded = new long[safeBuckets];

        long pendingActive = 0L;
        long runningActive = 0L;
        long totalInWindow = 0L;
        long succeeded = 0L;
        long failed = 0L;
        long cancelled = 0L;
        long discarded = 0L;
        long durationSumMs = 0L;
        long durationCount = 0L;

        Connection conn = null;
        try {
            conn = connectionProvider.getConnection();
            try (PreparedStatement ps = conn.prepareStatement(activeSql.toString())) {
                JdbcSupport.bindParams(ps, activeParams);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        String st = rs.getString(1);
                        long cnt = rs.getLong(2);
                        if (JobExecutionStatus.PENDING.name().equals(st)) {
                            pendingActive = cnt;
                        } else if (JobExecutionStatus.RUNNING.name().equals(st)) {
                            runningActive = cnt;
                        }
                    }
                }
            }
            try (PreparedStatement ps = conn.prepareStatement(coldSql.toString())) {
                JdbcSupport.bindParams(ps, coldParams);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        long createdAt = rs.getLong(1);
                        String st = rs.getString(2);
                        long startedAt = rs.getLong(3);
                        boolean startedPresent = !rs.wasNull();
                        long finishedAt = rs.getLong(4);
                        boolean finishedPresent = !rs.wasNull();

                        totalInWindow++;
                        int idx = (int) Math.min(safeBuckets - 1L, Math.max(0L, (createdAt - fromMs) / bucketWidthMs));
                        bTotal[idx]++;

                        if (JobExecutionStatus.SUCCEEDED.name().equals(st)) {
                            succeeded++;
                            bSucceeded[idx]++;
                        } else if (JobExecutionStatus.FAILED.name().equals(st)) {
                            failed++;
                            bFailed[idx]++;
                        } else if (JobExecutionStatus.CANCELLED.name().equals(st)) {
                            cancelled++;
                            bCancelled[idx]++;
                        } else if (JobExecutionStatus.DISCARDED.name().equals(st)) {
                            discarded++;
                            bDiscarded[idx]++;
                        }
                        if (startedPresent && finishedPresent && finishedAt >= startedAt) {
                            durationSumMs += (finishedAt - startedAt);
                            durationCount++;
                        }
                    }
                }
            }
            List<ExecutionMetricBucket> buckets = new ArrayList<>(safeBuckets);
            for (int i = 0; i < safeBuckets; i++) {
                long start = Math.min(safeToMs, fromMs + i * bucketWidthMs);
                long end = (i == safeBuckets - 1) ? safeToMs : Math.min(safeToMs, start + bucketWidthMs);
                buckets.add(new ExecutionMetricBucket(
                        start, end, bTotal[i], bSucceeded[i], bFailed[i], bCancelled[i], bDiscarded[i]));
            }
            return new ExecutionMetricsSummary(
                    pendingActive, runningActive, totalInWindow,
                    succeeded, failed, cancelled, discarded,
                    durationSumMs, durationCount, buckets
            );
        } catch (SQLException e) {
            throw new AtengJobException("聚合执行监控指标失败", e);
        } finally {
            connectionProvider.releaseConnection(conn);
        }
    }

    @Override
    public Optional<JobExecution> findById(String executionId) {
        Connection conn = null;
        try {
            conn = connectionProvider.getConnection();
            try (PreparedStatement ps = conn.prepareStatement(SELECT_COLD_BY_ID_SQL)) {
                ps.setString(1, executionId);
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) {
                        return Optional.empty();
                    }
                    return Optional.of(mapColdExecution(rs));
                }
            }
        } catch (SQLException e) {
            throw new AtengJobException("查询 JobExecution 失败: " + executionId, e);
        } finally {
            connectionProvider.releaseConnection(conn);
        }
    }

    @Override
    public boolean isActive(String executionId) {
        Connection conn = null;
        try {
            conn = connectionProvider.getConnection();
            try (PreparedStatement ps = conn.prepareStatement(EXISTS_ACTIVE_SQL)) {
                ps.setString(1, executionId);
                try (ResultSet rs = ps.executeQuery()) {
                    return rs.next();
                }
            }
        } catch (SQLException e) {
            throw new AtengJobException("查询活跃热表状态失败: " + executionId, e);
        } finally {
            connectionProvider.releaseConnection(conn);
        }
    }

    @Override
    public Set<String> findActiveIds(Collection<String> executionIds) {
        if (executionIds == null || executionIds.isEmpty()) {
            return Set.of();
        }
        StringBuilder sql = new StringBuilder("SELECT id FROM ateng_job_execution_active WHERE 1 = 1");
        List<Object> params = new ArrayList<>(executionIds.size());
        JdbcSupport.appendInClause(sql, "id", executionIds, params);
        Set<String> active = new LinkedHashSet<>();
        Connection conn = null;
        try {
            conn = connectionProvider.getConnection();
            try (PreparedStatement ps = conn.prepareStatement(sql.toString())) {
                JdbcSupport.bindParams(ps, params);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        active.add(rs.getString(1));
                    }
                }
            }
            return active;
        } catch (SQLException e) {
            throw new AtengJobException("批量查询活跃热表状态失败", e);
        } finally {
            connectionProvider.releaseConnection(conn);
        }
    }

    @Override
    public List<JobExecution> findByDefinition(String tenantId, String definitionKey, int limit) {
        if (limit <= 0) {
            return List.of();
        }
        List<JobExecution> result = new ArrayList<>();
        Connection conn = null;
        try {
            conn = connectionProvider.getConnection();
            try (PreparedStatement ps = conn.prepareStatement(selectColdByDefSql)) {
                ps.setString(1, tenantId);
                ps.setString(2, definitionKey);
                ps.setInt(3, limit);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        result.add(mapColdExecution(rs));
                    }
                }
            }
            return result;
        } catch (SQLException e) {
            throw new AtengJobException("按定义查询 JobExecution 列表失败: " + definitionKey, e);
        } finally {
            connectionProvider.releaseConnection(conn);
        }
    }

    @Override
    public LeaseSweepResult sweepExpiredLeases(long nowMs, int batchSize) {
        if (batchSize <= 0) {
            return LeaseSweepResult.empty();
        }
        List<ExpiredLeaseCandidate> candidates = fetchExpiredCandidates(nowMs, batchSize);

        int recovered = 0;
        int failed = 0;
        int cancelled = 0;
        Set<String> wakeupGroups = new LinkedHashSet<>();
        List<ExecutionEvent> events = new ArrayList<>();

        for (ExpiredLeaseCandidate candidate : candidates) {
            SweepBatchOutcome outcome = processExpiredCandidate(candidate, nowMs);
            switch (outcome.type()) {
                case RECOVERED -> {
                    recovered++;
                    wakeupGroups.add(candidate.workerGroup());
                }
                case FAILED -> {
                    failed++;
                    events.add(new ExecutionEvent(
                            ExecutionEventType.EXECUTION_FAILED,
                            candidate.id(),
                            candidate.tenantId(),
                            candidate.definitionKey(),
                            candidate.workerGroup(),
                            candidate.handlerName(),
                            candidate.attempt(),
                            nowMs,
                            null,
                            "LEASE_EXPIRED",
                            expiredMessage(candidate)
                    ));
                    if (outcome.alertEvent() != null) {
                        events.add(outcome.alertEvent());
                    }
                }
                case CANCELLED -> {
                    cancelled++;
                    events.add(new ExecutionEvent(
                            ExecutionEventType.EXECUTION_CANCELLED,
                            candidate.id(),
                            candidate.tenantId(),
                            candidate.definitionKey(),
                            candidate.workerGroup(),
                            candidate.handlerName(),
                            candidate.attempt(),
                            nowMs,
                            null,
                            "CANCELLED",
                            "租约过期且已存在取消请求"
                    ));
                }
                case SKIPPED -> {
                    // 并发续租或被其他巡检节点处理
                }
            }
        }
        // 每轮巡检末尾按热表 RUNNING 实况自愈校准漂移的 running_count，防止崩溃泄露或负值
        JdbcDefinitionQuotaAndAlertSupport.reconcileRunningCounts(connectionProvider, dialect);
        return new LeaseSweepResult(recovered, failed, cancelled, Set.copyOf(wakeupGroups), List.copyOf(events));
    }

    private List<ExpiredLeaseCandidate> fetchExpiredCandidates(long nowMs, int batchSize) {
        List<ExpiredLeaseCandidate> result = new ArrayList<>();
        Connection conn = null;
        try {
            conn = connectionProvider.getConnection();
            try (PreparedStatement ps = conn.prepareStatement(selectExpiredLeasesSql)) {
                ps.setLong(1, nowMs);
                ps.setInt(2, batchSize);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        int maxFailover = rs.getObject("failover_max_retries") != null
                                ? rs.getInt("failover_max_retries")
                                : 0;
                        result.add(new ExpiredLeaseCandidate(
                                rs.getString("id"),
                                rs.getString("tenant_id"),
                                rs.getString("definition_id"),
                                rs.getString("definition_key"),
                                rs.getString("worker_group"),
                                rs.getString("handler_name"),
                                rs.getInt("attempt"),
                                rs.getString("lease_owner"),
                                rs.getInt("cancel_requested") == 1,
                                rs.getLong("version"),
                                rs.getInt("failover_attempts"),
                                maxFailover
                        ));
                    }
                }
            }
            return result;
        } catch (SQLException e) {
            throw new AtengJobException("扫描过期 ExecutionLease 失败", e);
        } finally {
            connectionProvider.releaseConnection(conn);
        }
    }

    private SweepBatchOutcome processExpiredCandidate(ExpiredLeaseCandidate candidate, long nowMs) {
        Connection conn = null;
        try {
            conn = connectionProvider.getConnection();
            boolean prevAutoCommit = conn.getAutoCommit();
            conn.setAutoCommit(false);
            try {
                // 严格遵守锁序：definition -> active -> cold
                JdbcDefinitionQuotaAndAlertSupport.lockDefinitionRow(conn, candidate.definitionId(), dialect);

                // 在父定义锁保护下复核最新 cancel_requested，防止并发 CANCEL_PREVIOUS 置位后被误回拨重跑
                Boolean latestCancelFlag = loadCancelFlagUnderLock(conn, candidate, nowMs);
                if (latestCancelFlag == null) {
                    conn.rollback();
                    return SweepBatchOutcome.skipped();
                }

                if (latestCancelFlag) {
                    int deleted = deleteExpiredActive(conn, candidate, nowMs);
                    if (deleted != 1) {
                        conn.rollback();
                        return SweepBatchOutcome.skipped();
                    }
                    try (PreparedStatement ps = conn.prepareStatement(SWEEP_CANCEL_COLD_SQL)) {
                        ps.setLong(1, nowMs);
                        ps.setLong(2, nowMs);
                        ps.setString(3, candidate.id());
                        ps.executeUpdate();
                    }
                    JdbcDefinitionQuotaAndAlertSupport.decrementRunningCount(conn, candidate.definitionId());
                    JdbcFixedDelaySupport.rearmIfNeeded(conn, scheduleCalculator, candidate.id(), nowMs);
                    conn.commit();
                    return new SweepBatchOutcome(SweepOutcome.CANCELLED, null);
                }

                if (candidate.failoverAttempts() < candidate.failoverMaxRetries()) {
                    int recoveredRows;
                    try (PreparedStatement ps = conn.prepareStatement(SWEEP_RECOVER_ACTIVE_SQL)) {
                        ps.setLong(1, nowMs);
                        ps.setString(2, candidate.id());
                        ps.setLong(3, candidate.version());
                        ps.setLong(4, nowMs);
                        recoveredRows = ps.executeUpdate();
                    }
                    if (recoveredRows != 1) {
                        conn.rollback();
                        return SweepBatchOutcome.skipped();
                    }
                    try (PreparedStatement ps = conn.prepareStatement(SWEEP_RECOVER_COLD_SQL)) {
                        ps.setLong(1, nowMs);
                        ps.setString(2, expiredMessage(candidate));
                        ps.setLong(3, nowMs);
                        ps.setString(4, candidate.id());
                        ps.executeUpdate();
                    }
                    JdbcDefinitionQuotaAndAlertSupport.decrementRunningCount(conn, candidate.definitionId());
                    conn.commit();
                    return new SweepBatchOutcome(SweepOutcome.RECOVERED, null);
                }

                int deleted = deleteExpiredActive(conn, candidate, nowMs);
                if (deleted != 1) {
                    conn.rollback();
                    return SweepBatchOutcome.skipped();
                }
                String expiredMsg = expiredMessage(candidate);
                try (PreparedStatement ps = conn.prepareStatement(SWEEP_FAIL_COLD_SQL)) {
                    ps.setLong(1, nowMs);
                    ps.setString(2, expiredMsg);
                    ps.setLong(3, nowMs);
                    ps.setString(4, candidate.id());
                    ps.executeUpdate();
                }
                JdbcDefinitionQuotaAndAlertSupport.decrementRunningCount(conn, candidate.definitionId());
                ExecutionEvent alertEvent = JdbcDefinitionQuotaAndAlertSupport.evaluateTerminalAlert(
                        conn,
                        new JdbcDefinitionQuotaAndAlertSupport.ExecutionAlertContext(
                                candidate.definitionId(),
                                candidate.id(),
                                candidate.attempt(),
                                JobExecutionStatus.FAILED,
                                nowMs,
                                "LEASE_EXPIRED",
                                expiredMsg
                        ),
                        dialect
                ).orElse(null);
                JdbcFixedDelaySupport.rearmIfNeeded(conn, scheduleCalculator, candidate.id(), nowMs);
                conn.commit();
                return new SweepBatchOutcome(SweepOutcome.FAILED, alertEvent);
            } catch (SQLException e) {
                JdbcSupport.rollbackQuietly(conn);
                throw new AtengJobException("处理过期租约失败: " + candidate.id(), e);
            } finally {
                JdbcSupport.restoreAutoCommit(conn, prevAutoCommit);
            }
        } catch (SQLException e) {
            throw new AtengJobException("获取数据库连接失败", e);
        } finally {
            connectionProvider.releaseConnection(conn);
        }
    }

    private Boolean loadCancelFlagUnderLock(Connection conn, ExpiredLeaseCandidate candidate, long nowMs)
            throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(SELECT_ACTIVE_CANCEL_FLAG_SQL)) {
            ps.setString(1, candidate.id());
            ps.setLong(2, candidate.version());
            ps.setLong(3, nowMs);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return null;
                }
                return rs.getInt("cancel_requested") == 1;
            }
        }
    }

    private int deleteExpiredActive(Connection conn, ExpiredLeaseCandidate candidate, long nowMs) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(SWEEP_DELETE_EXPIRED_ACTIVE_SQL)) {
            ps.setString(1, candidate.id());
            ps.setLong(2, candidate.version());
            ps.setLong(3, nowMs);
            return ps.executeUpdate();
        }
    }

    private static String expiredMessage(ExpiredLeaseCandidate candidate) {
        return "租约已过期并触发回收: leaseOwner=" + candidate.leaseOwner()
                + ", attempt=" + candidate.attempt()
                + ", failoverAttempts=" + candidate.failoverAttempts()
                + "/" + candidate.failoverMaxRetries();
    }

    private EnqueueOutcome doEnqueue(Connection conn,
                                     JobExecution execution,
                                     String activeBizKeyHash,
                                     BizKeyConflictPolicy conflictPolicy) throws SQLException {
        // 无活跃 bizKey 时无需保存点与冲突回查，直接按“先热后冷”写入
        if (activeBizKeyHash == null) {
            JdbcExecutionWriter.insertActiveOnly(conn, execution, null);
            JdbcExecutionWriter.insertColdOnly(conn, execution, dialect);
            return new EnqueueOutcome(execution.id(), true);
        }

        SqlDialect.ActiveInsertConflictStrategy strategy = dialect.activeInsertConflictStrategy();

        SQLException lastConflict = null;
        // 最多重试 5 轮，吸收“插入命中唯一冲突后、回查前原活跃行刚被终态删除”的高并发竞态
        for (int round = 0; round < MAX_CONFLICT_ROUNDS; round++) {
            boolean inserted = false;
            if (strategy == SqlDialect.ActiveInsertConflictStrategy.ON_CONFLICT_DO_NOTHING) {
                inserted = JdbcExecutionWriter.insertActiveOnConflictDoNothing(
                        conn, execution, activeBizKeyHash) == 1;
                if (inserted) {
                    JdbcExecutionWriter.insertColdOnly(conn, execution, dialect);
                    return new EnqueueOutcome(execution.id(), true);
                }
            } else if (strategy == SqlDialect.ActiveInsertConflictStrategy.INSERT_IGNORE) {
                inserted = JdbcExecutionWriter.insertActiveIgnore(conn, execution, activeBizKeyHash) == 1;
                if (inserted) {
                    JdbcExecutionWriter.insertColdOnly(conn, execution, dialect);
                    return new EnqueueOutcome(execution.id(), true);
                }
                // INSERT IGNORE 可能降级非唯一键错误（如 NOT NULL 1048 / 超长 1406）；须在回查清空告警前即时捕获
                SQLException nonDuplicateWarning = readNonDuplicateInsertIgnoreWarning(conn);
                if (nonDuplicateWarning != null) {
                    throw nonDuplicateWarning;
                }
            } else {
                Savepoint sp = conn.setSavepoint();
                try {
                    int activeRows = JdbcExecutionWriter.insertActiveOnly(conn, execution, activeBizKeyHash);
                    inserted = (activeRows == 1);
                } catch (SQLException ex) {
                    if (!dialect.isUniqueConstraintViolation(ex)) {
                        rollbackToSavepointQuietly(conn, sp);
                        throw ex;
                    }
                    // 仅回滚至当前保存点，确保外层业务 SQL 不受污染且冷表零孤儿写入
                    conn.rollback(sp);
                    lastConflict = ex;
                }

                if (inserted) {
                    try {
                        // 冷表写入成功后再释放保存点；若写冷表失败则回滚保存点，防止外层吞异常后遗留热表孤儿
                        JdbcExecutionWriter.insertColdOnly(conn, execution, dialect);
                    } catch (SQLException | RuntimeException ex) {
                        rollbackToSavepointQuietly(conn, sp);
                        throw ex;
                    }
                    releaseSavepointQuietly(conn, sp);
                    return new EnqueueOutcome(execution.id(), true);
                }
            }

            Optional<ActiveRow> existingOpt = findActiveByHash(conn, activeBizKeyHash);
            if (existingOpt.isEmpty()) {
                continue;
            }

            ActiveRow existing = existingOpt.get();
            if (conflictPolicy == BizKeyConflictPolicy.IGNORE_EXISTING) {
                return new EnqueueOutcome(existing.id(), false);
            }

            if (existing.status() == JobExecutionStatus.RUNNING) {
                throw new ExecutionAlreadyRunningException(
                        existing.id(), execution.definitionKey(), execution.bizKey());
            }

            if (tryReschedulePending(conn, existing.id(), execution)) {
                return new EnqueueOutcome(existing.id(), true);
            }

            // 热表 CAS 未命中：若已被认领为 RUNNING 立即抛冲突异常；若已删则进入下一轮重插
            Optional<ActiveRow> recheckedOpt = findActiveByHash(conn, activeBizKeyHash);
            if (recheckedOpt.isPresent() && recheckedOpt.get().status() == JobExecutionStatus.RUNNING) {
                throw new ExecutionAlreadyRunningException(
                        recheckedOpt.get().id(), execution.definitionKey(), execution.bizKey());
            }
        }

        throw new AtengJobException("活跃 bizKey 并发冲突未收敛: definitionKey="
                + execution.definitionKey() + ", bizKey=" + execution.bizKey(), lastConflict);
    }

    private boolean tryReschedulePending(Connection conn,
                                         String existingId,
                                         JobExecution replacement) throws SQLException {
        int activeUpdated;
        try (PreparedStatement ps = conn.prepareStatement(RESCHEDULE_ACTIVE_SQL)) {
            ps.setLong(1, replacement.scheduledAt());
            ps.setString(2, existingId);
            activeUpdated = ps.executeUpdate();
        }
        if (activeUpdated != 1) {
            return false;
        }
        int coldUpdated;
        try (PreparedStatement ps = conn.prepareStatement(RESCHEDULE_COLD_SQL)) {
            ps.setLong(1, replacement.scheduledAt());
            JdbcSupport.setNullableClob(ps, 2, replacement.paramsSnapshot(), dialect.clobSqlType());
            ps.setLong(3, replacement.updatedAt());
            ps.setString(4, existingId);
            coldUpdated = ps.executeUpdate();
        }
        if (coldUpdated != 1) {
            throw new AtengJobException("重排 PENDING 执行实例时冷表未同步更新: " + existingId);
        }
        return true;
    }

    /**
     * 读取 MySQL/MariaDB {@code INSERT IGNORE} 产生的告警；若命中非唯一键冲突（如 1048/1406/1364）则立即返回异常，
     * 避免错误被静默吞掉后空转 5 轮误报为并发冲突未收敛。
     */
    private static SQLException readNonDuplicateInsertIgnoreWarning(Connection conn) throws SQLException {
        try (Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("SHOW WARNINGS")) {
            while (rs.next()) {
                String level = rs.getString(1);
                int code = rs.getInt(2);
                String message = rs.getString(3);
                if (code == 1062 || code == 1022 || "Note".equalsIgnoreCase(level)) {
                    continue;
                }
                return new SQLException("INSERT IGNORE 执行被数据库拒绝（code=" + code + "）: " + message, null, code);
            }
            return null;
        }
    }

    private CancelResult doCancelByHash(Connection conn, String activeBizKeyHash, long nowMs) throws SQLException {
        return doCancelActiveLookup(
                conn,
                c -> findActiveByHash(c, activeBizKeyHash),
                "activeBizKeyHash=" + activeBizKeyHash,
                nowMs
        );
    }

    private CancelResult doCancelActiveLookup(Connection conn,
                                              ActiveRowLookup lookup,
                                              String label,
                                              long nowMs) throws SQLException {
        for (int round = 0; round < MAX_CONFLICT_ROUNDS; round++) {
            Optional<ActiveRow> existingOpt = lookup.find(conn);
            if (existingOpt.isEmpty()) {
                return CancelResult.NOT_FOUND;
            }
            ActiveRow existing = existingOpt.get();
            if (existing.status() == JobExecutionStatus.PENDING) {
                int deleted;
                try (PreparedStatement ps = conn.prepareStatement(CANCEL_DELETE_PENDING_ACTIVE_SQL)) {
                    ps.setString(1, existing.id());
                    deleted = ps.executeUpdate();
                }
                if (deleted == 1) {
                    int coldUpdated;
                    try (PreparedStatement ps = conn.prepareStatement(CANCEL_UPDATE_PENDING_COLD_SQL)) {
                        ps.setLong(1, nowMs);
                        ps.setLong(2, nowMs);
                        ps.setString(3, existing.id());
                        coldUpdated = ps.executeUpdate();
                    }
                    if (coldUpdated != 1) {
                        throw new AtengJobException("取消 PENDING 执行实例时冷表未同步更新: " + existing.id());
                    }
                    return CancelResult.CANCELLED_IMMEDIATELY;
                }
                // 并发瞬间被认领为 RUNNING 或终态移除，重查当前真实状态
                continue;
            }

            if (existing.status() == JobExecutionStatus.RUNNING) {
                int activeUpdated;
                try (PreparedStatement ps = conn.prepareStatement(CANCEL_REQUEST_RUNNING_ACTIVE_SQL)) {
                    ps.setString(1, existing.id());
                    activeUpdated = ps.executeUpdate();
                }
                if (activeUpdated == 1) {
                    int coldUpdated;
                    try (PreparedStatement ps = conn.prepareStatement(CANCEL_REQUEST_RUNNING_COLD_SQL)) {
                        ps.setLong(1, nowMs);
                        ps.setString(2, existing.id());
                        coldUpdated = ps.executeUpdate();
                    }
                    if (coldUpdated != 1) {
                        throw new AtengJobException("标记 RUNNING 执行实例取消请求时冷表未同步更新: " + existing.id());
                    }
                    return CancelResult.CANCEL_REQUESTED;
                }
                // 并发瞬间已执行完毕并离开热表，重查后返回 NOT_FOUND
            }
        }
        throw new AtengJobException("取消执行并发冲突未收敛: " + label);
    }

    private Optional<ActiveRow> findActiveById(Connection conn, String executionId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(SELECT_ACTIVE_BY_ID_SQL)) {
            ps.setString(1, executionId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return Optional.empty();
                }
                return Optional.of(new ActiveRow(
                        rs.getString("id"),
                        JobExecutionStatus.valueOf(rs.getString("status"))
                ));
            }
        }
    }

    @FunctionalInterface
    private interface ActiveRowLookup {
        Optional<ActiveRow> find(Connection conn) throws SQLException;
    }

    private static void rollbackToSavepointQuietly(Connection conn, Savepoint sp) {
        try {
            conn.rollback(sp);
        } catch (SQLException ignored) {
            // 保留触发回滚的原始异常
        }
    }

    private Optional<ActiveRow> findActiveByHash(Connection conn, String activeBizKeyHash) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(selectActiveByHashSql)) {
            ps.setString(1, activeBizKeyHash);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return Optional.empty();
                }
                return Optional.of(new ActiveRow(
                        rs.getString("id"),
                        JobExecutionStatus.valueOf(rs.getString("status"))
                ));
            }
        }
    }

    private static void releaseSavepointQuietly(Connection conn, Savepoint sp) {
        try {
            conn.releaseSavepoint(sp);
        } catch (SQLException ignored) {
            // 部分方言（如 Oracle）不支持显式释放 Savepoint，忽略以免干扰主流程
        }
    }

    private static JobExecution mapColdExecution(ResultSet rs) throws SQLException {
        return new JobExecution(
                rs.getString("id"),
                rs.getString("tenant_id"),
                rs.getString("definition_id"),
                rs.getString("definition_key"),
                rs.getString("worker_group"),
                rs.getString("handler_name"),
                TriggerSource.valueOf(rs.getString("trigger_source")),
                rs.getString("triggered_by"),
                JobExecutionStatus.valueOf(rs.getString("status")),
                rs.getLong("scheduled_at"),
                JdbcSupport.getNullableLong(rs, "started_at"),
                JdbcSupport.getNullableLong(rs, "finished_at"),
                rs.getInt("attempt"),
                rs.getInt("max_retries"),
                rs.getInt("failover_attempts"),
                rs.getString("lease_owner"),
                rs.getInt("cancel_requested") == 1,
                rs.getString("biz_key"),
                rs.getString("params_snapshot"),
                rs.getString("result_summary"),
                rs.getString("error_code"),
                rs.getString("error_message"),
                rs.getString("error_stack"),
                rs.getString("trace_parent"),
                rs.getString("target_node_id"),
                rs.getString("parent_execution_id"),
                rs.getString("root_execution_id"),
                rs.getLong("created_at"),
                rs.getLong("updated_at"),
                JdbcSupport.parseEnumOrDefault(rs.getString("execution_kind"), ExecutionKind.class, ExecutionKind.STANDARD)
        );
    }

    private record ActiveRow(String id, JobExecutionStatus status) {
    }

    private record ExpiredLeaseCandidate(
            String id,
            String tenantId,
            String definitionId,
            String definitionKey,
            String workerGroup,
            String handlerName,
            int attempt,
            String leaseOwner,
            boolean cancelRequested,
            long version,
            int failoverAttempts,
            int failoverMaxRetries
    ) {
    }

    private record SweepBatchOutcome(SweepOutcome type, ExecutionEvent alertEvent) {
        static SweepBatchOutcome skipped() {
            return new SweepBatchOutcome(SweepOutcome.SKIPPED, null);
        }
    }

    private enum SweepOutcome {
        RECOVERED,
        FAILED,
        CANCELLED,
        SKIPPED
    }
}
