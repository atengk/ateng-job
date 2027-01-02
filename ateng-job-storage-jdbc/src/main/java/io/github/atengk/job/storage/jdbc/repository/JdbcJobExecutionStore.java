package io.github.atengk.job.storage.jdbc.repository;

import io.github.atengk.job.core.exception.AtengJobException;
import io.github.atengk.job.core.exception.ExecutionAlreadyRunningException;
import io.github.atengk.job.core.exception.JobConflictException;
import io.github.atengk.job.core.id.BizKeyHasher;
import io.github.atengk.job.core.id.UuidV7Generator;
import io.github.atengk.job.core.model.BizKeyConflictPolicy;
import io.github.atengk.job.core.model.BroadcastDispatchResult;
import io.github.atengk.job.core.model.CancelOutcome;
import io.github.atengk.job.core.model.CancelResult;
import io.github.atengk.job.core.model.DueWorkerGroupSummary;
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
import io.github.atengk.job.core.model.ShardExecutionQuery;
import io.github.atengk.job.core.model.ShardSummaryStats;
import io.github.atengk.job.core.model.ShardingDispatchResult;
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
import java.time.Clock;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Supplier;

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
    private static final int MAX_TRANSIENT_RETRIES = 5;
    private static final int MAX_IN_CLAUSE_CHUNK = 500;

    private static final String COLD_COLUMNS = """
            id, tenant_id, definition_id, definition_key, worker_group, handler_name,
            trigger_source, triggered_by, status, scheduled_at, started_at, finished_at,
            attempt, max_retries, failover_attempts, lease_owner, cancel_requested,
            biz_key, params_snapshot, result_summary, output_json, error_code, error_message, error_stack,
            trace_parent, target_node_id, parent_execution_id, root_execution_id,
            created_at, updated_at, execution_kind,
            shard_index, shard_total, shard_dedup_key, resumed_from_execution_id, workflow_node_id
            """;

    private static final String SELECT_COLD_BY_ID_SQL = "SELECT " + COLD_COLUMNS
            + " FROM ateng_job_execution WHERE id = ?";

    private static final String SELECT_COLD_BY_DEF_BASE_SQL = "SELECT " + COLD_COLUMNS
            + " FROM ateng_job_execution WHERE tenant_id = ? AND definition_key = ? "
            + "ORDER BY created_at ASC, id ASC ";

    private static final String SELECT_CHILDREN_BY_PARENT_SQL = "SELECT " + COLD_COLUMNS
            + " FROM ateng_job_execution WHERE parent_execution_id = ? "
            + "ORDER BY created_at ASC, id ASC";

    private static final String EXISTS_ACTIVE_SQL = "SELECT 1 FROM ateng_job_execution_active WHERE id = ?";

    private static final String SELECT_ACTIVE_BY_ID_SQL = """
            SELECT id, status
            FROM ateng_job_execution_active
            WHERE id = ?
            """;

    private static final String SELECT_ACTIVE_META_BY_ID_SQL = """
            SELECT a.id, a.definition_id, a.status, e.execution_kind, e.parent_execution_id
            FROM ateng_job_execution_active a
            INNER JOIN ateng_job_execution e ON e.id = a.id
            WHERE a.id = ?
            """;

    private static final String SELECT_ACTIVE_META_BY_HASH_SQL = """
            SELECT a.id, a.definition_id, a.status, e.execution_kind, e.parent_execution_id
            FROM ateng_job_execution_active a
            INNER JOIN ateng_job_execution e ON e.id = a.id
            WHERE a.active_biz_key_hash = ?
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

    private static final String SELECT_WORKFLOW_RUN_OWNER_SQL = """
            SELECT root_execution_id, workflow_node_id
            FROM ateng_job_execution
            WHERE id = ?
            """;

    private static final String SELECT_EXPIRED_LEASES_BASE_SQL = """
            SELECT a.id, a.tenant_id, a.definition_id, a.definition_key, a.worker_group, a.handler_name,
                   a.attempt, a.lease_owner, a.cancel_requested, a.version, a.target_node_id,
                   e.failover_attempts, e.execution_kind, e.parent_execution_id,
                   e.root_execution_id, e.workflow_node_id, d.failover_max_retries
            FROM ateng_job_execution_active a
            INNER JOIN ateng_job_execution e ON e.id = a.id
            LEFT JOIN ateng_job_definition d ON d.id = a.definition_id
            WHERE a.status = 'RUNNING' AND a.lease_until IS NOT NULL AND a.lease_until <= ?
            ORDER BY a.lease_until ASC, a.id ASC
            """;

    private static final String SELECT_OFFLINE_TARGET_PENDING_BASE_SQL = """
            SELECT a.id, a.tenant_id, a.definition_id, a.definition_key, a.worker_group, a.handler_name,
                   a.attempt, a.version, a.target_node_id, e.execution_kind, e.parent_execution_id,
                   e.root_execution_id, e.workflow_node_id
            FROM ateng_job_execution_active a
            INNER JOIN ateng_job_execution e ON e.id = a.id
            LEFT JOIN ateng_job_worker_node n ON n.node_id = a.target_node_id
            WHERE a.status = 'PENDING'
              AND a.target_node_id IS NOT NULL
              AND (n.node_id IS NULL OR n.status <> 'ONLINE' OR n.worker_group <> a.worker_group)
            ORDER BY a.created_at ASC, a.id ASC
            """;

    private static final String SELECT_SETTLABLE_PARENTS_BASE_SQL = """
            SELECT a.id, a.definition_id, a.execution_kind
            FROM ateng_job_execution_active a
            WHERE a.status = 'RUNNING'
              AND a.execution_kind IN ('BROADCAST_PARENT', 'SHARD_PARENT')
              AND NOT EXISTS (
                  SELECT 1 FROM ateng_job_execution_active c
                  WHERE c.parent_execution_id = a.id
              )
            ORDER BY a.created_at ASC, a.id ASC
            """;

    private static final String SELECT_DUE_PENDING_BROADCAST_PARENTS_BASE_SQL = """
            SELECT a.id, a.definition_id
            FROM ateng_job_execution_active a
            WHERE a.status = 'PENDING'
              AND a.scheduled_at <= ?
              AND a.execution_kind = 'BROADCAST_PARENT'
            ORDER BY a.scheduled_at ASC, a.id ASC
            """;

    private static final String SELECT_DUE_PENDING_SHARD_PARENTS_BASE_SQL = """
            SELECT a.id, a.definition_id
            FROM ateng_job_execution_active a
            WHERE a.status = 'PENDING'
              AND a.scheduled_at <= ?
              AND a.execution_kind = 'SHARD_PARENT'
            ORDER BY a.scheduled_at ASC, a.id ASC
            """;

    private static final String SELECT_DUE_CLAIMABLE_WORKER_GROUPS_BASE_SQL = """
            SELECT a.worker_group,
                   COUNT(*) AS pending_count,
                   MIN(a.id) AS min_id,
                   MAX(a.id) AS max_id,
                   MIN(a.scheduled_at) AS min_scheduled_at,
                   MAX(a.scheduled_at) AS max_scheduled_at,
                   SUM(a.version) AS version_sum
            FROM ateng_job_execution_active a
            WHERE a.status = 'PENDING'
              AND a.scheduled_at <= ?
              AND a.execution_kind NOT IN ('BROADCAST_PARENT', 'SHARD_PARENT')
            GROUP BY a.worker_group
            ORDER BY MIN(a.scheduled_at) ASC, a.worker_group ASC
            """;

    private static final String SWEEP_DELETE_EXPIRED_ACTIVE_SQL = """
            DELETE FROM ateng_job_execution_active
            WHERE id = ? AND status = 'RUNNING' AND version = ? AND lease_until <= ?
            """;

    private static final String SWEEP_DELETE_PENDING_ACTIVE_SQL = """
            DELETE FROM ateng_job_execution_active
            WHERE id = ? AND status = 'PENDING' AND version = ?
            """;

    private static final String SWEEP_CANCEL_COLD_SQL = """
            UPDATE ateng_job_execution
            SET status = 'CANCELLED', finished_at = ?, updated_at = ?
            WHERE id = ?
            """;

    private static final String SWEEP_FAIL_COLD_SQL = """
            UPDATE ateng_job_execution
            SET status = 'FAILED', finished_at = ?, error_code = ?,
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
    private final String selectOfflineTargetPendingSql;
    private final String selectSettlableParentsSql;
    private final String selectDuePendingBroadcastParentsSql;
    private final String selectDuePendingShardingParentsSql;
    private final String selectDueClaimableWorkerGroupsSql;
    private final String selectActiveByHashSql;
    private final JobJsonCodec jsonCodec;
    private final TriggerScheduleCalculator scheduleCalculator;
    private final UuidV7Generator idGenerator;

    public JdbcJobExecutionStore(ConnectionProvider connectionProvider) {
        this(connectionProvider, DialectDetector.detect(connectionProvider), new DefaultJobJsonCodec(), Clock.systemUTC());
    }

    public JdbcJobExecutionStore(ConnectionProvider connectionProvider, SqlDialect dialect) {
        this(connectionProvider, dialect, new DefaultJobJsonCodec(), Clock.systemUTC());
    }

    public JdbcJobExecutionStore(ConnectionProvider connectionProvider, SqlDialect dialect, JobJsonCodec jsonCodec) {
        this(connectionProvider, dialect, jsonCodec, Clock.systemUTC());
    }

    public JdbcJobExecutionStore(ConnectionProvider connectionProvider,
                                 SqlDialect dialect,
                                 JobJsonCodec jsonCodec,
                                 Clock clock) {
        this.connectionProvider = Objects.requireNonNull(connectionProvider, "connectionProvider 不能为空");
        this.dialect = Objects.requireNonNull(dialect, "dialect 不能为空");
        this.selectColdByDefSql = dialect.applyLimit(SELECT_COLD_BY_DEF_BASE_SQL);
        this.selectExpiredLeasesSql = dialect.applyLimit(SELECT_EXPIRED_LEASES_BASE_SQL);
        this.selectOfflineTargetPendingSql = dialect.applyLimit(SELECT_OFFLINE_TARGET_PENDING_BASE_SQL);
        this.selectSettlableParentsSql = dialect.applyLimit(SELECT_SETTLABLE_PARENTS_BASE_SQL);
        this.selectDuePendingBroadcastParentsSql = dialect.applyLimit(SELECT_DUE_PENDING_BROADCAST_PARENTS_BASE_SQL);
        this.selectDuePendingShardingParentsSql = dialect.applyLimit(SELECT_DUE_PENDING_SHARD_PARENTS_BASE_SQL);
        this.selectDueClaimableWorkerGroupsSql = dialect.applyLimit(SELECT_DUE_CLAIMABLE_WORKER_GROUPS_BASE_SQL);
        this.selectActiveByHashSql = dialect.supportsSelectForUpdate()
                ? SELECT_ACTIVE_BY_HASH_SQL + " FOR UPDATE"
                : SELECT_ACTIVE_BY_HASH_SQL;
        this.jsonCodec = Objects.requireNonNull(jsonCodec, "jsonCodec 不能为空");
        this.scheduleCalculator = new TriggerScheduleCalculator(this.jsonCodec);
        this.idGenerator = new UuidV7Generator(clock != null ? clock : Clock.systemUTC());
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
    public EnqueueOutcome enqueueBroadcast(JobExecution parentTemplate,
                                           BizKeyConflictPolicy conflictPolicy,
                                           long nowMs) {
        Objects.requireNonNull(parentTemplate, "parentTemplate 不能为空");
        BizKeyConflictPolicy effectivePolicy = conflictPolicy != null
                ? conflictPolicy
                : BizKeyConflictPolicy.IGNORE_EXISTING;
        String activeBizKeyHash = BizKeyHasher.hashOrNull(
                parentTemplate.tenantId(), parentTemplate.definitionKey(), parentTemplate.bizKey());

        Connection conn = null;
        try {
            conn = connectionProvider.getConnection();
            boolean prevAutoCommit = conn.getAutoCommit();
            if (connectionProvider.isTransactionActive() && prevAutoCommit) {
                throw new AtengJobException("外部事务标记为活跃但连接仍处于 autoCommit=true 状态，无法安全创建保存点");
            }
            boolean externalTx = connectionProvider.isTransactionActive() || !prevAutoCommit;
            if (!externalTx) {
                conn.setAutoCommit(false);
            }
            try {
                EnqueueOutcome outcome = doEnqueueBroadcast(
                        conn, parentTemplate, activeBizKeyHash, effectivePolicy, nowMs);
                if (!externalTx) {
                    conn.commit();
                }
                return outcome;
            } catch (SQLException e) {
                if (!externalTx) {
                    JdbcSupport.rollbackQuietly(conn);
                }
                throw new AtengJobException("广播入队 JobExecution 失败: " + parentTemplate.id(), e);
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
    public EnqueueOutcome enqueueSharding(JobExecution parentTemplate,
                                          BizKeyConflictPolicy conflictPolicy,
                                          long nowMs) {
        Objects.requireNonNull(parentTemplate, "parentTemplate 不能为空");
        BizKeyConflictPolicy effectivePolicy = conflictPolicy != null
                ? conflictPolicy
                : BizKeyConflictPolicy.IGNORE_EXISTING;
        String activeBizKeyHash = BizKeyHasher.hashOrNull(
                parentTemplate.tenantId(), parentTemplate.definitionKey(), parentTemplate.bizKey());

        Connection conn = null;
        try {
            conn = connectionProvider.getConnection();
            boolean prevAutoCommit = conn.getAutoCommit();
            if (connectionProvider.isTransactionActive() && prevAutoCommit) {
                throw new AtengJobException("外部事务标记为活跃但连接仍处于 autoCommit=true 状态，无法安全创建保存点");
            }
            boolean externalTx = connectionProvider.isTransactionActive() || !prevAutoCommit;
            if (!externalTx) {
                conn.setAutoCommit(false);
            }
            try {
                EnqueueOutcome outcome = doEnqueueSharding(
                        conn, parentTemplate, activeBizKeyHash, effectivePolicy, nowMs);
                if (!externalTx) {
                    conn.commit();
                }
                return outcome;
            } catch (SQLException e) {
                if (!externalTx) {
                    JdbcSupport.rollbackQuietly(conn);
                }
                throw new AtengJobException("动态切片入队 JobExecution 失败: " + parentTemplate.id(), e);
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
    public EnqueueOutcome resumeShardingExecution(String sourceParentExecutionId,
                                                  JobExecution newParentTemplate,
                                                  long nowMs) {
        Objects.requireNonNull(sourceParentExecutionId, "sourceParentExecutionId 不能为空");
        Objects.requireNonNull(newParentTemplate, "newParentTemplate 不能为空");
        String activeBizKeyHash = BizKeyHasher.hashOrNull(
                newParentTemplate.tenantId(), newParentTemplate.definitionKey(), newParentTemplate.bizKey());

        Connection conn = null;
        int prevIsolation = Connection.TRANSACTION_NONE;
        boolean switchedIsolation = false;
        try {
            conn = connectionProvider.getConnection();
            boolean prevAutoCommit = conn.getAutoCommit();
            if (connectionProvider.isTransactionActive() && prevAutoCommit) {
                throw new AtengJobException("外部事务标记为活跃但连接仍处于 autoCommit=true 状态，无法安全执行动态切片续跑");
            }
            boolean externalTx = connectionProvider.isTransactionActive() || !prevAutoCommit;
            if (!externalTx) {
                prevIsolation = conn.getTransactionIsolation();
                if (dialect.claimStrategy() == SqlDialect.ClaimStrategy.MYSQL_SKIP_LOCKED
                        && prevIsolation != Connection.TRANSACTION_READ_COMMITTED) {
                    conn.setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
                    switchedIsolation = true;
                }
                conn.setAutoCommit(false);
            }
            try {
                EnqueueOutcome outcome = doResumeSharding(
                        conn, sourceParentExecutionId, newParentTemplate, activeBizKeyHash, nowMs);
                if (!externalTx) {
                    conn.commit();
                }
                return outcome;
            } catch (SQLException e) {
                if (!externalTx) {
                    JdbcSupport.rollbackQuietly(conn);
                }
                throw new AtengJobException("动态切片续跑失败分片落库失败: sourceParentExecutionId=" + sourceParentExecutionId, e);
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
            if (switchedIsolation) {
                restoreTransactionIsolationQuietly(conn, prevIsolation);
            }
            connectionProvider.releaseConnection(conn);
        }
    }

    @Override
    public PageResult<JobExecution> queryShardExecutions(ShardExecutionQuery query) {
        Objects.requireNonNull(query, "query 不能为空");
        StringBuilder where = new StringBuilder(" WHERE parent_execution_id = ? AND execution_kind = 'SHARD_TASK'");
        List<Object> params = new ArrayList<>(2);
        params.add(query.parentExecutionId());
        if (query.status() != null) {
            where.append(" AND status = ?");
            params.add(query.status().name());
        }

        String countSql = "SELECT COUNT(*) FROM ateng_job_execution" + where;
        String selectSql = dialect.applyPage(
                "SELECT " + COLD_COLUMNS + " FROM ateng_job_execution" + where
                        + " ORDER BY shard_index ASC, id ASC");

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
            throw new AtengJobException("分页查询动态切片子分片失败: parentExecutionId=" + query.parentExecutionId(), e);
        } finally {
            connectionProvider.releaseConnection(conn);
        }
    }

    @Override
    public ShardSummaryStats getShardSummary(String parentExecutionId) {
        if (parentExecutionId == null || parentExecutionId.isBlank()) {
            return ShardSummaryStats.empty();
        }
        Connection conn = null;
        try {
            conn = connectionProvider.getConnection();
            return JdbcShardingSupport.getShardSummary(conn, parentExecutionId);
        } catch (SQLException e) {
            throw new AtengJobException("查询动态切片分片聚合统计失败: parentExecutionId=" + parentExecutionId, e);
        } finally {
            connectionProvider.releaseConnection(conn);
        }
    }

    @Override
    public CancelResult cancelByBizKey(String tenantId, String definitionKey, String bizKey, long nowMs) {
        return cancelByBizKeyWithEvents(tenantId, definitionKey, bizKey, nowMs).result();
    }

    @Override
    public CancelOutcome cancelByBizKeyWithEvents(String tenantId, String definitionKey, String bizKey, long nowMs) {
        if (definitionKey == null || definitionKey.isBlank()) {
            throw new IllegalArgumentException("cancelByBizKey 的 definitionKey 不能为空");
        }
        String effectiveTenantId = (tenantId == null || tenantId.isBlank())
                ? TenantScope.DEFAULT_ID
                : tenantId;
        String activeBizKeyHash = BizKeyHasher.hashOrNull(effectiveTenantId, definitionKey, bizKey);
        if (activeBizKeyHash == null) {
            return CancelOutcome.of(CancelResult.NOT_FOUND);
        }

        return executeCancelWithEvents(
                c -> findActiveMetaByHash(c, activeBizKeyHash),
                c -> findActiveByHash(c, activeBizKeyHash),
                "activeBizKeyHash=" + activeBizKeyHash,
                "按 bizKey 取消 JobExecution 失败: definitionKey=" + definitionKey + ", bizKey=" + bizKey,
                nowMs
        );
    }

    @Override
    public CancelResult cancelById(String executionId, long nowMs) {
        return cancelByIdWithEvents(executionId, nowMs).result();
    }

    @Override
    public CancelOutcome cancelByIdWithEvents(String executionId, long nowMs) {
        if (executionId == null || executionId.isBlank()) {
            return CancelOutcome.of(CancelResult.NOT_FOUND);
        }
        return executeCancelWithEvents(
                c -> findActiveMetaById(c, executionId),
                c -> findActiveById(c, executionId),
                "executionId=" + executionId,
                "按 ID 取消 JobExecution 失败: executionId=" + executionId,
                nowMs
        );
    }

    private CancelOutcome executeCancelWithEvents(ActiveMetaLookup metaLookup,
                                                  ActiveRowLookup rowLookup,
                                                  String label,
                                                  String errorMessage,
                                                  long nowMs) {
        if (connectionProvider.isTransactionActive()) {
            return executeCancelWithEventsOnce(metaLookup, rowLookup, label, errorMessage, nowMs);
        }
        // 非外部事务下对并发 SKIP LOCKED 认领碰撞导致的瞬时死锁自动做有界退避重试
        return executeWithTransientRetry(
                () -> executeCancelWithEventsOnce(metaLookup, rowLookup, label, errorMessage, nowMs));
    }

    private CancelOutcome executeCancelWithEventsOnce(ActiveMetaLookup metaLookup,
                                                      ActiveRowLookup rowLookup,
                                                      String label,
                                                      String errorMessage,
                                                      long nowMs) {
        Connection conn = null;
        int prevIsolation = Connection.TRANSACTION_NONE;
        boolean switchedIsolation = false;
        try {
            conn = connectionProvider.getConnection();
            boolean prevAutoCommit = conn.getAutoCommit();
            if (connectionProvider.isTransactionActive() && prevAutoCommit) {
                throw new AtengJobException("外部事务标记为活跃但连接仍处于 autoCommit=true 状态，无法安全执行原子取消");
            }
            boolean externalTx = connectionProvider.isTransactionActive() || !prevAutoCommit;
            // 非外部事务下先在自动提交态预查 ActiveMeta，并针对 MySQL/MariaDB 临时切至 READ COMMITTED，
            // 彻底规避 InnoDB REPEATABLE READ 下旧 Read View 漏看活跃子分片及二级索引间隙锁死锁
            Optional<ActiveMeta> prefetchedMeta = Optional.empty();
            if (!externalTx) {
                prefetchedMeta = metaLookup.find(conn);
                if (prefetchedMeta.isEmpty()) {
                    return CancelOutcome.of(CancelResult.NOT_FOUND);
                }
                prevIsolation = conn.getTransactionIsolation();
                if (dialect.claimStrategy() == SqlDialect.ClaimStrategy.MYSQL_SKIP_LOCKED
                        && prevIsolation != Connection.TRANSACTION_READ_COMMITTED) {
                    conn.setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
                    switchedIsolation = true;
                }
                conn.setAutoCommit(false);
            }
            try {
                ActiveMeta meta = prefetchedMeta.orElse(null);
                if (meta == null) {
                    Optional<ActiveMeta> metaOpt = metaLookup.find(conn);
                    if (metaOpt.isEmpty()) {
                        if (!externalTx) {
                            conn.commit();
                        }
                        return CancelOutcome.of(CancelResult.NOT_FOUND);
                    }
                    meta = metaOpt.get();
                }
                CancelOutcome outcome = doCancelWithBroadcastSupport(conn, meta, rowLookup, label, nowMs);
                if (!externalTx) {
                    conn.commit();
                }
                return outcome;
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
            if (switchedIsolation) {
                restoreTransactionIsolationQuietly(conn, prevIsolation);
            }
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
        if (query.executionKind() != null) {
            where.append(" AND execution_kind = ?");
            params.add(query.executionKind().name());
        }
        if (query.topLevelOnly()) {
            where.append(" AND parent_execution_id IS NULL");
        }
        if (query.leaseOwner() != null && !query.leaseOwner().isBlank()) {
            where.append(" AND lease_owner = ?");
            params.add(query.leaseOwner());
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
        List<String> distinctIds = new ArrayList<>(new LinkedHashSet<>(executionIds));
        Set<String> active = new LinkedHashSet<>();
        Connection conn = null;
        try {
            conn = connectionProvider.getConnection();
            // 按 500 项分块查询，彻底规避 Oracle IN 列表 1000 项上限（ORA-01795）
            for (int start = 0; start < distinctIds.size(); start += MAX_IN_CLAUSE_CHUNK) {
                List<String> chunk = distinctIds.subList(start, Math.min(distinctIds.size(), start + MAX_IN_CLAUSE_CHUNK));
                StringBuilder sql = new StringBuilder("SELECT id FROM ateng_job_execution_active WHERE 1 = 1");
                List<Object> params = new ArrayList<>(chunk.size());
                JdbcSupport.appendInClause(sql, "id", chunk, params);
                try (PreparedStatement ps = conn.prepareStatement(sql.toString())) {
                    JdbcSupport.bindParams(ps, params);
                    try (ResultSet rs = ps.executeQuery()) {
                        while (rs.next()) {
                            active.add(rs.getString(1));
                        }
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
    public List<JobExecution> findChildrenByParentId(String parentExecutionId) {
        if (parentExecutionId == null || parentExecutionId.isBlank()) {
            return List.of();
        }
        List<JobExecution> result = new ArrayList<>();
        Connection conn = null;
        try {
            conn = connectionProvider.getConnection();
            try (PreparedStatement ps = conn.prepareStatement(SELECT_CHILDREN_BY_PARENT_SQL)) {
                ps.setString(1, parentExecutionId);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        result.add(mapColdExecution(rs));
                    }
                }
            }
            return result;
        } catch (SQLException e) {
            throw new AtengJobException("按父执行 ID 查询子执行列表失败: " + parentExecutionId, e);
        } finally {
            connectionProvider.releaseConnection(conn);
        }
    }

    @Override
    public List<JobExecution> findActiveByLeaseOwner(String tenantId,
                                                     Set<String> allowedWorkerGroups,
                                                     String leaseOwner,
                                                     int limit) {
        if (leaseOwner == null || leaseOwner.isBlank() || limit <= 0) {
            return List.of();
        }
        int safeLimit = Math.min(limit, 200);
        Set<String> allowed = allowedWorkerGroups == null ? Set.of() : allowedWorkerGroups;
        StringBuilder activeSql = new StringBuilder("SELECT id FROM ateng_job_execution_active WHERE lease_owner = ?");
        List<Object> activeParams = new ArrayList<>();
        activeParams.add(leaseOwner);
        if (tenantId != null && !tenantId.isBlank()) {
            activeSql.append(" AND tenant_id = ?");
            activeParams.add(tenantId);
        }
        if (!allowed.isEmpty()) {
            JdbcSupport.appendInClause(activeSql, "worker_group", allowed, activeParams);
        }
        activeSql.append(" ORDER BY scheduled_at DESC, id DESC");
        String pagedActiveSql = dialect.applyPage(activeSql.toString());

        Connection conn = null;
        try {
            conn = connectionProvider.getConnection();
            List<String> activeIds = new ArrayList<>();
            try (PreparedStatement ps = conn.prepareStatement(pagedActiveSql)) {
                int nextIdx = JdbcSupport.bindParams(ps, activeParams);
                JdbcSupport.bindPageParams(ps, nextIdx, dialect, safeLimit, 0L);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        activeIds.add(rs.getString(1));
                    }
                }
            }
            if (activeIds.isEmpty()) {
                return List.of();
            }
            StringBuilder coldSql = new StringBuilder("SELECT " + COLD_COLUMNS + " FROM ateng_job_execution WHERE 1 = 1");
            List<Object> coldParams = new ArrayList<>(activeIds.size());
            JdbcSupport.appendInClause(coldSql, "id", activeIds, coldParams);
            coldSql.append(" ORDER BY created_at DESC, id DESC");
            List<JobExecution> result = new ArrayList<>(activeIds.size());
            try (PreparedStatement ps = conn.prepareStatement(coldSql.toString())) {
                JdbcSupport.bindParams(ps, coldParams);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        result.add(mapColdExecution(rs));
                    }
                }
            }
            return result;
        } catch (SQLException e) {
            throw new AtengJobException("按节点查询活跃在途执行失败: " + leaseOwner, e);
        } finally {
            connectionProvider.releaseConnection(conn);
        }
    }

    @Override
    public BroadcastDispatchResult dispatchDueBroadcastParents(long nowMs, int batchSize) {
        if (batchSize <= 0) {
            return BroadcastDispatchResult.empty();
        }
        List<SettlableParentCandidate> dueParents = fetchDuePendingBroadcastParents(nowMs, batchSize);
        if (dueParents.isEmpty()) {
            return BroadcastDispatchResult.empty();
        }
        int dispatched = 0;
        int failed = 0;
        Set<String> wakeupGroups = new LinkedHashSet<>();
        List<ExecutionEvent> events = new ArrayList<>();
        for (SettlableParentCandidate candidate : dueParents) {
            JdbcBroadcastSupport.ActivationOutcome outcome = executeWithTransientRetry(
                    () -> activatePendingBroadcastParentTx(candidate, nowMs));
            if (outcome.type() == JdbcBroadcastSupport.ActivationType.DISPATCHED) {
                dispatched++;
                if (outcome.wakeupWorkerGroup() != null) {
                    wakeupGroups.add(outcome.wakeupWorkerGroup());
                }
            } else if (outcome.type() == JdbcBroadcastSupport.ActivationType.FAILED_NO_WORKERS) {
                failed++;
                events.addAll(outcome.events());
            }
        }
        return new BroadcastDispatchResult(dispatched, failed, wakeupGroups, events);
    }

    @Override
    public ShardingDispatchResult dispatchDueShardingParents(long nowMs, int batchSize) {
        if (batchSize <= 0) {
            return ShardingDispatchResult.empty();
        }
        List<SettlableParentCandidate> dueParents = fetchDuePendingShardingParents(nowMs, batchSize);
        if (dueParents.isEmpty()) {
            return ShardingDispatchResult.empty();
        }
        int dispatched = 0;
        Set<String> wakeupGroups = new LinkedHashSet<>();
        for (SettlableParentCandidate candidate : dueParents) {
            JdbcShardingSupport.ActivationOutcome outcome = executeWithTransientRetry(
                    () -> activatePendingShardingParentTx(candidate, nowMs));
            if (outcome.type() == JdbcShardingSupport.ActivationType.DISPATCHED) {
                dispatched++;
                if (outcome.wakeupWorkerGroup() != null) {
                    wakeupGroups.add(outcome.wakeupWorkerGroup());
                }
            }
        }
        return new ShardingDispatchResult(dispatched, wakeupGroups, List.of());
    }

    @Override
    public List<DueWorkerGroupSummary> findDueClaimableWorkerGroups(long nowMs, int limit) {
        if (limit <= 0) {
            return List.of();
        }
        List<DueWorkerGroupSummary> summaries = new ArrayList<>();
        Connection conn = null;
        try {
            conn = connectionProvider.getConnection();
            try (PreparedStatement ps = conn.prepareStatement(selectDueClaimableWorkerGroupsSql)) {
                ps.setLong(1, nowMs);
                ps.setInt(2, limit);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        summaries.add(new DueWorkerGroupSummary(
                                rs.getString(1),
                                rs.getLong(2),
                                rs.getString(3),
                                rs.getString(4),
                                rs.getLong(5),
                                rs.getLong(6),
                                rs.getLong(7)
                        ));
                    }
                }
            }
            return summaries;
        } catch (SQLException e) {
            throw new AtengJobException("按工作组聚合扫描到期可认领热表执行失败", e);
        } finally {
            connectionProvider.releaseConnection(conn);
        }
    }

    @Override
    public LeaseSweepResult sweepExpiredLeases(long nowMs, int batchSize) {
        if (batchSize <= 0) {
            return LeaseSweepResult.empty();
        }
        int recovered = 0;
        int failed = 0;
        int cancelled = 0;
        Set<String> wakeupGroups = new LinkedHashSet<>();
        List<ExecutionEvent> events = new ArrayList<>();
        Set<String> affectedWorkflowRunIds = new LinkedHashSet<>();

        // 1. 扫描并裁决过期 RUNNING 租约（含定向/广播子执行离线防漂移判定与父汇总收口）
        List<ExpiredLeaseCandidate> candidates = fetchExpiredCandidates(nowMs, batchSize);
        for (ExpiredLeaseCandidate candidate : candidates) {
            SweepBatchOutcome outcome = executeWithTransientRetry(() -> processExpiredCandidate(candidate, nowMs));
            wakeupGroups.addAll(outcome.wakeupWorkerGroups());
            if (outcome.affectedWorkflowRunId() != null) {
                affectedWorkflowRunIds.add(outcome.affectedWorkflowRunId());
            }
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
                            outcome.errorCode(),
                            outcome.errorMessage()
                    ));
                    events.addAll(outcome.followUpEvents());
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
                    events.addAll(outcome.followUpEvents());
                }
                case SKIPPED -> {
                    // 并发续租或被其他巡检节点处理
                }
            }
        }

        // 2. 扫描定向 PENDING 且目标节点已离线/不存在/失格的执行（严禁漂移，直接转 FAILED(TARGET_NODE_OFFLINE) 并触发父汇总收口）
        List<OfflinePendingCandidate> offlinePending = fetchOfflineTargetPendingCandidates(batchSize);
        for (OfflinePendingCandidate candidate : offlinePending) {
            SweepBatchOutcome outcome = executeWithTransientRetry(
                    () -> processOfflineTargetPendingCandidate(candidate, nowMs));
            wakeupGroups.addAll(outcome.wakeupWorkerGroups());
            if (outcome.affectedWorkflowRunId() != null) {
                affectedWorkflowRunIds.add(outcome.affectedWorkflowRunId());
            }
            if (outcome.type() == SweepOutcome.FAILED) {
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
                        outcome.errorCode(),
                        outcome.errorMessage()
                ));
                events.addAll(outcome.followUpEvents());
            }
        }

        // 3. 兜底自愈：扫描所有子执行已全部终态但仍滞留热表的孤儿 RUNNING BROADCAST_PARENT / SHARD_PARENT 并原子推进/收口
        List<SettlableParentCandidate> orphanParents = fetchSettlableParentCandidates(batchSize);
        for (SettlableParentCandidate parent : orphanParents) {
            if (parent.executionKind() == ExecutionKind.SHARD_PARENT) {
                OrphanParentSettlement settlement = executeWithTransientRetry(
                        () -> settleOrphanShardingParent(parent, nowMs));
                events.addAll(settlement.events());
                wakeupGroups.addAll(settlement.wakeupWorkerGroups());
                if (settlement.affectedWorkflowRunId() != null) {
                    affectedWorkflowRunIds.add(settlement.affectedWorkflowRunId());
                }
            } else {
                OrphanParentSettlement settlement = executeWithTransientRetry(
                        () -> settleOrphanBroadcastParent(parent, nowMs));
                events.addAll(settlement.events());
                wakeupGroups.addAll(settlement.wakeupWorkerGroups());
                if (settlement.affectedWorkflowRunId() != null) {
                    affectedWorkflowRunIds.add(settlement.affectedWorkflowRunId());
                }
            }
        }

        // 4. 每轮巡检末尾按热表非子执行 RUNNING 实况自愈校准漂移的 running_count，防止崩溃泄露或负值
        JdbcDefinitionQuotaAndAlertSupport.reconcileRunningCounts(connectionProvider, dialect);
        return new LeaseSweepResult(
                recovered, failed, cancelled,
                Set.copyOf(wakeupGroups), List.copyOf(events), Set.copyOf(affectedWorkflowRunIds));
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
                                maxFailover,
                                rs.getString("target_node_id"),
                                JdbcSupport.parseEnumOrDefault(
                                        rs.getString("execution_kind"), ExecutionKind.class, ExecutionKind.STANDARD),
                                rs.getString("parent_execution_id"),
                                rs.getString("root_execution_id"),
                                rs.getString("workflow_node_id")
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

    private List<OfflinePendingCandidate> fetchOfflineTargetPendingCandidates(int batchSize) {
        List<OfflinePendingCandidate> result = new ArrayList<>();
        Connection conn = null;
        try {
            conn = connectionProvider.getConnection();
            try (PreparedStatement ps = conn.prepareStatement(selectOfflineTargetPendingSql)) {
                ps.setInt(1, batchSize);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        result.add(new OfflinePendingCandidate(
                                rs.getString("id"),
                                rs.getString("tenant_id"),
                                rs.getString("definition_id"),
                                rs.getString("definition_key"),
                                rs.getString("worker_group"),
                                rs.getString("handler_name"),
                                rs.getInt("attempt"),
                                rs.getLong("version"),
                                rs.getString("target_node_id"),
                                JdbcSupport.parseEnumOrDefault(
                                        rs.getString("execution_kind"), ExecutionKind.class, ExecutionKind.STANDARD),
                                rs.getString("parent_execution_id"),
                                rs.getString("root_execution_id"),
                                rs.getString("workflow_node_id")
                        ));
                    }
                }
            }
            return result;
        } catch (SQLException e) {
            throw new AtengJobException("扫描目标节点离线 PENDING 执行失败", e);
        } finally {
            connectionProvider.releaseConnection(conn);
        }
    }

    private List<SettlableParentCandidate> fetchSettlableParentCandidates(int batchSize) {
        List<SettlableParentCandidate> result = new ArrayList<>();
        Connection conn = null;
        try {
            conn = connectionProvider.getConnection();
            try (PreparedStatement ps = conn.prepareStatement(selectSettlableParentsSql)) {
                ps.setInt(1, batchSize);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        result.add(new SettlableParentCandidate(
                                rs.getString("id"),
                                rs.getString("definition_id"),
                                JdbcSupport.parseEnumOrDefault(
                                        rs.getString("execution_kind"), ExecutionKind.class, ExecutionKind.BROADCAST_PARENT)
                        ));
                    }
                }
            }
            return result;
        } catch (SQLException e) {
            throw new AtengJobException("扫描待收口父汇总执行失败", e);
        } finally {
            connectionProvider.releaseConnection(conn);
        }
    }

    private List<SettlableParentCandidate> fetchDuePendingBroadcastParents(long nowMs, int batchSize) {
        List<SettlableParentCandidate> result = new ArrayList<>();
        Connection conn = null;
        try {
            conn = connectionProvider.getConnection();
            try (PreparedStatement ps = conn.prepareStatement(selectDuePendingBroadcastParentsSql)) {
                ps.setLong(1, nowMs);
                ps.setInt(2, batchSize);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        result.add(new SettlableParentCandidate(
                                rs.getString("id"),
                                rs.getString("definition_id"),
                                ExecutionKind.BROADCAST_PARENT
                        ));
                    }
                }
            }
            return result;
        } catch (SQLException e) {
            throw new AtengJobException("扫描到期排队 BROADCAST_PARENT 失败", e);
        } finally {
            connectionProvider.releaseConnection(conn);
        }
    }

    private List<SettlableParentCandidate> fetchDuePendingShardingParents(long nowMs, int batchSize) {
        List<SettlableParentCandidate> result = new ArrayList<>();
        Connection conn = null;
        try {
            conn = connectionProvider.getConnection();
            try (PreparedStatement ps = conn.prepareStatement(selectDuePendingShardingParentsSql)) {
                ps.setLong(1, nowMs);
                ps.setInt(2, batchSize);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        result.add(new SettlableParentCandidate(
                                rs.getString("id"),
                                rs.getString("definition_id"),
                                ExecutionKind.SHARD_PARENT
                        ));
                    }
                }
            }
            return result;
        } catch (SQLException e) {
            throw new AtengJobException("扫描到期排队 SHARD_PARENT 失败", e);
        } finally {
            connectionProvider.releaseConnection(conn);
        }
    }

    private JdbcShardingSupport.ActivationOutcome activatePendingShardingParentTx(
            SettlableParentCandidate candidate, long nowMs) {
        Connection conn = null;
        int prevIsolation = Connection.TRANSACTION_NONE;
        boolean switchedIsolation = false;
        try {
            conn = connectionProvider.getConnection();
            prevIsolation = conn.getTransactionIsolation();
            if (dialect.claimStrategy() == SqlDialect.ClaimStrategy.MYSQL_SKIP_LOCKED
                    && prevIsolation != Connection.TRANSACTION_READ_COMMITTED) {
                conn.setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
                switchedIsolation = true;
            }
            boolean prevAutoCommit = conn.getAutoCommit();
            conn.setAutoCommit(false);
            try {
                JdbcDefinitionQuotaAndAlertSupport.lockDefinitionRow(conn, candidate.definitionId(), dialect);
                JdbcShardingSupport.ActivationOutcome outcome =
                        JdbcShardingSupport.tryActivatePendingShardingParent(
                                conn, candidate.id(), nowMs, idGenerator, dialect, jsonCodec, scheduleCalculator);
                conn.commit();
                return outcome;
            } catch (SQLException e) {
                JdbcSupport.rollbackQuietly(conn);
                throw new AtengJobException("激活到期 SHARD_PARENT 失败: " + candidate.id(), e);
            } catch (RuntimeException e) {
                JdbcSupport.rollbackQuietly(conn);
                throw e;
            } finally {
                JdbcSupport.restoreAutoCommit(conn, prevAutoCommit);
            }
        } catch (SQLException e) {
            throw new AtengJobException("获取数据库连接失败", e);
        } finally {
            if (switchedIsolation) {
                restoreTransactionIsolationQuietly(conn, prevIsolation);
            }
            connectionProvider.releaseConnection(conn);
        }
    }

    private JdbcBroadcastSupport.ActivationOutcome activatePendingBroadcastParentTx(
            SettlableParentCandidate candidate, long nowMs) {
        Connection conn = null;
        int prevIsolation = Connection.TRANSACTION_NONE;
        boolean switchedIsolation = false;
        try {
            conn = connectionProvider.getConnection();
            prevIsolation = conn.getTransactionIsolation();
            if (dialect.claimStrategy() == SqlDialect.ClaimStrategy.MYSQL_SKIP_LOCKED
                    && prevIsolation != Connection.TRANSACTION_READ_COMMITTED) {
                conn.setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
                switchedIsolation = true;
            }
            boolean prevAutoCommit = conn.getAutoCommit();
            conn.setAutoCommit(false);
            try {
                JdbcDefinitionQuotaAndAlertSupport.lockDefinitionRow(conn, candidate.definitionId(), dialect);
                JdbcBroadcastSupport.ActivationOutcome outcome =
                        JdbcBroadcastSupport.tryActivatePendingBroadcastParent(
                                conn, candidate.id(), nowMs, idGenerator, dialect, jsonCodec, scheduleCalculator);
                conn.commit();
                return outcome;
            } catch (SQLException e) {
                JdbcSupport.rollbackQuietly(conn);
                throw new AtengJobException("激活到期 BROADCAST_PARENT 失败: " + candidate.id(), e);
            } catch (RuntimeException e) {
                JdbcSupport.rollbackQuietly(conn);
                throw e;
            } finally {
                JdbcSupport.restoreAutoCommit(conn, prevAutoCommit);
            }
        } catch (SQLException e) {
            throw new AtengJobException("获取数据库连接失败", e);
        } finally {
            if (switchedIsolation) {
                restoreTransactionIsolationQuietly(conn, prevIsolation);
            }
            connectionProvider.releaseConnection(conn);
        }
    }

    private <T> T executeWithTransientRetry(Supplier<T> action) {
        for (int attempt = 1; ; attempt++) {
            try {
                return action.get();
            } catch (AtengJobException ex) {
                if (attempt >= MAX_TRANSIENT_RETRIES
                        || !(ex.getCause() instanceof SQLException sqlEx)
                        || !dialect.isTransientConcurrencyFailure(sqlEx)) {
                    throw ex;
                }
                LockSupport.parkNanos(attempt * 5_000_000L);
            }
        }
    }

    private SweepBatchOutcome processExpiredCandidate(ExpiredLeaseCandidate candidate, long nowMs) {
        Connection conn = null;
        int prevIsolation = Connection.TRANSACTION_NONE;
        boolean switchedIsolation = false;
        try {
            conn = connectionProvider.getConnection();
            prevIsolation = conn.getTransactionIsolation();
            if (dialect.claimStrategy() == SqlDialect.ClaimStrategy.MYSQL_SKIP_LOCKED
                    && prevIsolation != Connection.TRANSACTION_READ_COMMITTED) {
                conn.setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
                switchedIsolation = true;
            }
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

                boolean broadcastChild = candidate.isBroadcastChild();
                boolean shardingSub = candidate.isShardingSubExecution();
                boolean quotaExempt = candidate.isQuotaExemptChild();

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
                    List<ExecutionEvent> followUps = new ArrayList<>();
                    Set<String> wakeupGroups = new LinkedHashSet<>();
                    String affectedWfRunId = null;
                    if (broadcastChild) {
                        JdbcBroadcastSupport.SettlementOutcome settlement =
                                JdbcBroadcastSupport.trySettleParentIfAllChildrenTerminal(
                                        conn, candidate.parentExecutionId(), nowMs,
                                        idGenerator, dialect, jsonCodec, scheduleCalculator);
                        followUps.addAll(settlement.events());
                        wakeupGroups.addAll(settlement.wakeupWorkerGroups());
                        if (settlement.settled()) {
                            affectedWfRunId = resolveWorkflowRunIdIfOwned(conn, candidate.parentExecutionId());
                        }
                    } else if (shardingSub) {
                        JdbcShardingSupport.SettlementOutcome settlement =
                                JdbcShardingSupport.onSubExecutionTerminal(
                                        conn, candidate.executionKind(), candidate.parentExecutionId(),
                                        JobExecutionStatus.CANCELLED, null, nowMs,
                                        idGenerator, dialect, jsonCodec, scheduleCalculator);
                        followUps.addAll(settlement.events());
                        wakeupGroups.addAll(settlement.wakeupWorkerGroups());
                        if (settlement.settled()) {
                            affectedWfRunId = resolveWorkflowRunIdIfOwned(conn, candidate.parentExecutionId());
                        }
                    } else {
                        JdbcDefinitionQuotaAndAlertSupport.decrementRunningCount(conn, candidate.definitionId());
                        JdbcFixedDelaySupport.rearmIfNeeded(conn, scheduleCalculator, jsonCodec, candidate.id(), nowMs);
                        JdbcBroadcastSupport.ActivationBatch activated =
                                JdbcBroadcastSupport.activateDuePendingParentsForDefinition(
                                        conn, candidate.definitionId(), nowMs,
                                        idGenerator, dialect, jsonCodec, scheduleCalculator);
                        followUps.addAll(activated.events());
                        wakeupGroups.addAll(activated.wakeupWorkerGroups());
                        JdbcShardingSupport.ActivationBatch shardingActivated =
                                JdbcShardingSupport.activateDuePendingParentsForDefinition(
                                        conn, candidate.definitionId(), nowMs, idGenerator, dialect);
                        wakeupGroups.addAll(shardingActivated.wakeupWorkerGroups());
                        if (candidate.isWorkflowNode() && candidate.rootExecutionId() != null) {
                            affectedWfRunId = candidate.rootExecutionId();
                        }
                    }
                    conn.commit();
                    return new SweepBatchOutcome(
                            SweepOutcome.CANCELLED, null, null, followUps, wakeupGroups, affectedWfRunId);
                }

                // 定向执行（广播子执行 / 单子定向重跑）严禁跨节点漂移：目标节点离线、不存在或不再具备执行资格时直接收口 TARGET_NODE_OFFLINE
                boolean targetedNodeOffline = candidate.targetNodeId() != null
                        && !JdbcBroadcastSupport.isWorkerNodeEligible(
                                conn, candidate.targetNodeId(), candidate.workerGroup(), candidate.handlerName(), jsonCodec);
                if (!targetedNodeOffline && candidate.failoverAttempts() < candidate.failoverMaxRetries()) {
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
                    if (!quotaExempt) {
                        JdbcDefinitionQuotaAndAlertSupport.decrementRunningCount(conn, candidate.definitionId());
                    }
                    conn.commit();
                    return new SweepBatchOutcome(SweepOutcome.RECOVERED, null, null, List.of(), Set.of());
                }

                int deleted = deleteExpiredActive(conn, candidate, nowMs);
                if (deleted != 1) {
                    conn.rollback();
                    return SweepBatchOutcome.skipped();
                }
                String errorCode = targetedNodeOffline
                        ? JdbcBroadcastSupport.ERROR_CODE_TARGET_NODE_OFFLINE
                        : "LEASE_EXPIRED";
                String errorMessage = targetedNodeOffline
                        ? targetNodeOfflineMessage(candidate.targetNodeId(), "租约过期且目标节点已离线或失格，不跨节点漂移")
                        : expiredMessage(candidate);
                try (PreparedStatement ps = conn.prepareStatement(SWEEP_FAIL_COLD_SQL)) {
                    ps.setLong(1, nowMs);
                    ps.setString(2, errorCode);
                    ps.setString(3, errorMessage);
                    ps.setLong(4, nowMs);
                    ps.setString(5, candidate.id());
                    ps.executeUpdate();
                }
                List<ExecutionEvent> followUps = new ArrayList<>();
                Set<String> wakeupGroups = new LinkedHashSet<>();
                String affectedWfRunId = null;
                if (broadcastChild) {
                    // 广播子执行不减父级槽位、不发子级告警，触发父汇总收口检查
                    JdbcBroadcastSupport.SettlementOutcome settlement =
                            JdbcBroadcastSupport.trySettleParentIfAllChildrenTerminal(
                                    conn, candidate.parentExecutionId(), nowMs,
                                    idGenerator, dialect, jsonCodec, scheduleCalculator);
                    followUps.addAll(settlement.events());
                    wakeupGroups.addAll(settlement.wakeupWorkerGroups());
                    if (settlement.settled()) {
                        affectedWfRunId = resolveWorkflowRunIdIfOwned(conn, candidate.parentExecutionId());
                    }
                } else if (shardingSub) {
                    // 动态切片子执行不减父级槽位、不发子级告警，触发三阶段状态机推进或父汇总收口
                    JdbcShardingSupport.SettlementOutcome settlement =
                            JdbcShardingSupport.onSubExecutionTerminal(
                                    conn, candidate.executionKind(), candidate.parentExecutionId(),
                                    JobExecutionStatus.FAILED, null, nowMs,
                                    idGenerator, dialect, jsonCodec, scheduleCalculator);
                    followUps.addAll(settlement.events());
                    wakeupGroups.addAll(settlement.wakeupWorkerGroups());
                    if (settlement.settled()) {
                        affectedWfRunId = resolveWorkflowRunIdIfOwned(conn, candidate.parentExecutionId());
                    }
                } else {
                    JdbcDefinitionQuotaAndAlertSupport.decrementRunningCount(conn, candidate.definitionId());
                    if (!candidate.isWorkflowNode()) {
                        JdbcDefinitionQuotaAndAlertSupport.evaluateTerminalAlert(
                                conn,
                                new JdbcDefinitionQuotaAndAlertSupport.ExecutionAlertContext(
                                        candidate.definitionId(),
                                        candidate.id(),
                                        candidate.attempt(),
                                        JobExecutionStatus.FAILED,
                                        nowMs,
                                        errorCode,
                                        errorMessage
                                ),
                                dialect
                        ).ifPresent(followUps::add);
                    }
                    JdbcFixedDelaySupport.rearmIfNeeded(conn, scheduleCalculator, jsonCodec, candidate.id(), nowMs);
                    JdbcBroadcastSupport.ActivationBatch activated =
                            JdbcBroadcastSupport.activateDuePendingParentsForDefinition(
                                    conn, candidate.definitionId(), nowMs,
                                    idGenerator, dialect, jsonCodec, scheduleCalculator);
                    followUps.addAll(activated.events());
                    wakeupGroups.addAll(activated.wakeupWorkerGroups());
                    JdbcShardingSupport.ActivationBatch shardingActivated =
                            JdbcShardingSupport.activateDuePendingParentsForDefinition(
                                    conn, candidate.definitionId(), nowMs, idGenerator, dialect, jsonCodec, scheduleCalculator);
                    wakeupGroups.addAll(shardingActivated.wakeupWorkerGroups());
                    if (candidate.isWorkflowNode() && candidate.rootExecutionId() != null) {
                        affectedWfRunId = candidate.rootExecutionId();
                    }
                }
                conn.commit();
                return new SweepBatchOutcome(
                        SweepOutcome.FAILED, errorCode, errorMessage, followUps, wakeupGroups, affectedWfRunId);
            } catch (SQLException e) {
                JdbcSupport.rollbackQuietly(conn);
                throw new AtengJobException("处理过期租约失败: " + candidate.id(), e);
            } catch (RuntimeException e) {
                JdbcSupport.rollbackQuietly(conn);
                throw e;
            } finally {
                JdbcSupport.restoreAutoCommit(conn, prevAutoCommit);
            }
        } catch (SQLException e) {
            throw new AtengJobException("获取数据库连接失败", e);
        } finally {
            if (switchedIsolation) {
                restoreTransactionIsolationQuietly(conn, prevIsolation);
            }
            connectionProvider.releaseConnection(conn);
        }
    }

    private SweepBatchOutcome processOfflineTargetPendingCandidate(OfflinePendingCandidate candidate, long nowMs) {
        Connection conn = null;
        int prevIsolation = Connection.TRANSACTION_NONE;
        boolean switchedIsolation = false;
        try {
            conn = connectionProvider.getConnection();
            prevIsolation = conn.getTransactionIsolation();
            if (dialect.claimStrategy() == SqlDialect.ClaimStrategy.MYSQL_SKIP_LOCKED
                    && prevIsolation != Connection.TRANSACTION_READ_COMMITTED) {
                conn.setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
                switchedIsolation = true;
            }
            boolean prevAutoCommit = conn.getAutoCommit();
            conn.setAutoCommit(false);
            try {
                // 严格遵守锁序：definition -> active -> cold
                JdbcDefinitionQuotaAndAlertSupport.lockDefinitionRow(conn, candidate.definitionId(), dialect);

                // 二次复核目标节点仍非有效在线可执行节点，避免节点刚重连心跳恢复上线时误杀
                if (JdbcBroadcastSupport.isWorkerNodeEligible(
                        conn, candidate.targetNodeId(), candidate.workerGroup(), candidate.handlerName(), jsonCodec)) {
                    conn.rollback();
                    return SweepBatchOutcome.skipped();
                }

                int deleted;
                try (PreparedStatement ps = conn.prepareStatement(SWEEP_DELETE_PENDING_ACTIVE_SQL)) {
                    ps.setString(1, candidate.id());
                    ps.setLong(2, candidate.version());
                    deleted = ps.executeUpdate();
                }
                if (deleted != 1) {
                    conn.rollback();
                    return SweepBatchOutcome.skipped();
                }

                String errorCode = JdbcBroadcastSupport.ERROR_CODE_TARGET_NODE_OFFLINE;
                String errorMessage = targetNodeOfflineMessage(
                        candidate.targetNodeId(), "目标执行节点已离线或不再具备执行资格，广播/定向任务不跨节点漂移");
                try (PreparedStatement ps = conn.prepareStatement(SWEEP_FAIL_COLD_SQL)) {
                    ps.setLong(1, nowMs);
                    ps.setString(2, errorCode);
                    ps.setString(3, errorMessage);
                    ps.setLong(4, nowMs);
                    ps.setString(5, candidate.id());
                    ps.executeUpdate();
                }

                List<ExecutionEvent> followUps = new ArrayList<>();
                Set<String> wakeupGroups = new LinkedHashSet<>();
                String affectedWfRunId = null;
                if (candidate.isBroadcastChild()) {
                    JdbcBroadcastSupport.SettlementOutcome settlement =
                            JdbcBroadcastSupport.trySettleParentIfAllChildrenTerminal(
                                    conn, candidate.parentExecutionId(), nowMs,
                                    idGenerator, dialect, jsonCodec, scheduleCalculator);
                    followUps.addAll(settlement.events());
                    wakeupGroups.addAll(settlement.wakeupWorkerGroups());
                    if (settlement.settled()) {
                        affectedWfRunId = resolveWorkflowRunIdIfOwned(conn, candidate.parentExecutionId());
                    }
                } else {
                    if (!candidate.isWorkflowNode()) {
                        JdbcDefinitionQuotaAndAlertSupport.evaluateTerminalAlert(
                                conn,
                                new JdbcDefinitionQuotaAndAlertSupport.ExecutionAlertContext(
                                        candidate.definitionId(),
                                        candidate.id(),
                                        candidate.attempt(),
                                        JobExecutionStatus.FAILED,
                                        nowMs,
                                        errorCode,
                                        errorMessage
                                ),
                                dialect
                        ).ifPresent(followUps::add);
                    }
                    if (candidate.isWorkflowNode() && candidate.rootExecutionId() != null) {
                        affectedWfRunId = candidate.rootExecutionId();
                    }
                }
                conn.commit();
                return new SweepBatchOutcome(
                        SweepOutcome.FAILED, errorCode, errorMessage, followUps, wakeupGroups, affectedWfRunId);
            } catch (SQLException e) {
                JdbcSupport.rollbackQuietly(conn);
                throw new AtengJobException("收口离线节点 PENDING 执行失败: " + candidate.id(), e);
            } catch (RuntimeException e) {
                JdbcSupport.rollbackQuietly(conn);
                throw e;
            } finally {
                JdbcSupport.restoreAutoCommit(conn, prevAutoCommit);
            }
        } catch (SQLException e) {
            throw new AtengJobException("获取数据库连接失败", e);
        } finally {
            if (switchedIsolation) {
                restoreTransactionIsolationQuietly(conn, prevIsolation);
            }
            connectionProvider.releaseConnection(conn);
        }
    }

    private OrphanParentSettlement settleOrphanBroadcastParent(
            SettlableParentCandidate parent, long nowMs) {
        Connection conn = null;
        int prevIsolation = Connection.TRANSACTION_NONE;
        boolean switchedIsolation = false;
        try {
            conn = connectionProvider.getConnection();
            prevIsolation = conn.getTransactionIsolation();
            if (dialect.claimStrategy() == SqlDialect.ClaimStrategy.MYSQL_SKIP_LOCKED
                    && prevIsolation != Connection.TRANSACTION_READ_COMMITTED) {
                conn.setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
                switchedIsolation = true;
            }
            boolean prevAutoCommit = conn.getAutoCommit();
            conn.setAutoCommit(false);
            try {
                JdbcDefinitionQuotaAndAlertSupport.lockDefinitionRow(conn, parent.definitionId(), dialect);
                JdbcBroadcastSupport.SettlementOutcome settlement =
                        JdbcBroadcastSupport.trySettleParentIfAllChildrenTerminal(
                                conn, parent.id(), nowMs, idGenerator, dialect, jsonCodec, scheduleCalculator);
                String affectedWfRunId = settlement.settled()
                        ? resolveWorkflowRunIdIfOwned(conn, parent.id())
                        : null;
                conn.commit();
                return new OrphanParentSettlement(
                        settlement.events(), settlement.wakeupWorkerGroups(), affectedWfRunId);
            } catch (SQLException e) {
                JdbcSupport.rollbackQuietly(conn);
                throw new AtengJobException("兜底收口广播父执行失败: " + parent.id(), e);
            } catch (RuntimeException e) {
                JdbcSupport.rollbackQuietly(conn);
                throw e;
            } finally {
                JdbcSupport.restoreAutoCommit(conn, prevAutoCommit);
            }
        } catch (SQLException e) {
            throw new AtengJobException("获取数据库连接失败", e);
        } finally {
            if (switchedIsolation) {
                restoreTransactionIsolationQuietly(conn, prevIsolation);
            }
            connectionProvider.releaseConnection(conn);
        }
    }

    private OrphanParentSettlement settleOrphanShardingParent(
            SettlableParentCandidate parent, long nowMs) {
        Connection conn = null;
        int prevIsolation = Connection.TRANSACTION_NONE;
        boolean switchedIsolation = false;
        try {
            conn = connectionProvider.getConnection();
            prevIsolation = conn.getTransactionIsolation();
            if (dialect.claimStrategy() == SqlDialect.ClaimStrategy.MYSQL_SKIP_LOCKED
                    && prevIsolation != Connection.TRANSACTION_READ_COMMITTED) {
                conn.setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
                switchedIsolation = true;
            }
            boolean prevAutoCommit = conn.getAutoCommit();
            conn.setAutoCommit(false);
            try {
                JdbcDefinitionQuotaAndAlertSupport.lockDefinitionRow(conn, parent.definitionId(), dialect);
                JdbcShardingSupport.SettlementOutcome settlement =
                        JdbcShardingSupport.tryAdvanceOrSettleParent(
                                conn, parent.id(), nowMs, idGenerator, dialect, jsonCodec, scheduleCalculator);
                String affectedWfRunId = settlement.settled()
                        ? resolveWorkflowRunIdIfOwned(conn, parent.id())
                        : null;
                conn.commit();
                return new OrphanParentSettlement(
                        settlement.events(), settlement.wakeupWorkerGroups(), affectedWfRunId);
            } catch (SQLException e) {
                JdbcSupport.rollbackQuietly(conn);
                throw new AtengJobException("兜底收口动态切片父执行失败: " + parent.id(), e);
            } catch (RuntimeException e) {
                JdbcSupport.rollbackQuietly(conn);
                throw e;
            } finally {
                JdbcSupport.restoreAutoCommit(conn, prevAutoCommit);
            }
        } catch (SQLException e) {
            throw new AtengJobException("获取数据库连接失败", e);
        } finally {
            if (switchedIsolation) {
                restoreTransactionIsolationQuietly(conn, prevIsolation);
            }
            connectionProvider.releaseConnection(conn);
        }
    }

    private static String resolveWorkflowRunIdIfOwned(Connection conn, String executionId) throws SQLException {
        if (executionId == null || executionId.isBlank()) {
            return null;
        }
        try (PreparedStatement ps = conn.prepareStatement(SELECT_WORKFLOW_RUN_OWNER_SQL)) {
            ps.setString(1, executionId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return null;
                }
                String wfNodeId = rs.getString("workflow_node_id");
                String rootExecId = rs.getString("root_execution_id");
                return (wfNodeId != null && !wfNodeId.isBlank()
                        && rootExecId != null && !rootExecId.isBlank())
                        ? rootExecId
                        : null;
            }
        }
    }

    private static void restoreTransactionIsolationQuietly(Connection conn, int prevIsolation) {
        if (conn == null) {
            return;
        }
        try {
            conn.setTransactionIsolation(prevIsolation);
        } catch (SQLException ignored) {
            // 连接可能已断开，忽略隔离级别还原异常交由连接池驱逐
        }
    }

    private static String targetNodeOfflineMessage(String targetNodeId, String reason) {
        return reason + ": targetNodeId=" + targetNodeId;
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

    private EnqueueOutcome doEnqueueBroadcast(Connection conn,
                                              JobExecution parentTemplate,
                                              String activeBizKeyHash,
                                              BizKeyConflictPolicy conflictPolicy,
                                              long nowMs) throws SQLException {
        // 1. 严格遵守单向锁序：先行锁定父定义行
        JdbcDefinitionQuotaAndAlertSupport.lockDefinitionRow(conn, parentTemplate.definitionId(), dialect);

        // 2. 延迟广播（scheduledAt > nowMs）：先以 PENDING BROADCAST_PARENT 驻留热表，
        //    不提前占槽、不提前按旧快照扇出，且完整支持 RESCHEDULE_IF_PENDING 改期改参及立即取消
        if (parentTemplate.scheduledAt() > nowMs) {
            JobExecution pendingParent = JdbcBroadcastSupport.asPendingBroadcastParent(parentTemplate);
            EnqueueOutcome outcome = doEnqueue(conn, pendingParent, activeBizKeyHash, conflictPolicy);
            return new EnqueueOutcome(outcome.executionId(), false);
        }

        // 3. 立即广播：先核对活跃 bizKey 冲突，防止未获槽位或 0 节点前误扣槽位或误落盘失败记录
        if (activeBizKeyHash != null) {
            Optional<ActiveRow> existingOpt = findActiveByHash(conn, activeBizKeyHash);
            if (existingOpt.isPresent()) {
                ActiveRow existing = existingOpt.get();
                if (conflictPolicy == BizKeyConflictPolicy.IGNORE_EXISTING) {
                    return new EnqueueOutcome(existing.id(), false);
                }
                if (existing.status() == JobExecutionStatus.RUNNING) {
                    throw new ExecutionAlreadyRunningException(
                            existing.id(), parentTemplate.definitionKey(), parentTemplate.bizKey());
                }
                if (tryReschedulePending(conn, existing.id(), parentTemplate)) {
                    // 若原活跃实例是等待槽位/延期的 PENDING BROADCAST_PARENT，重排至当前时刻后尝试就地激活
                    JdbcBroadcastSupport.ExecutionKindRef kindRef =
                            JdbcBroadcastSupport.loadExecutionKindAndParent(conn, existing.id());
                    if (kindRef.isBroadcastParent()) {
                        JdbcBroadcastSupport.ActivationOutcome activated =
                                JdbcBroadcastSupport.tryActivatePendingBroadcastParent(
                                        conn, existing.id(), nowMs, idGenerator, dialect, jsonCodec, scheduleCalculator);
                        boolean wake = activated.type() == JdbcBroadcastSupport.ActivationType.DISPATCHED;
                        return new EnqueueOutcome(existing.id(), wake, activated.events());
                    }
                    return new EnqueueOutcome(existing.id(), true);
                }
                Optional<ActiveRow> recheckedOpt = findActiveByHash(conn, activeBizKeyHash);
                if (recheckedOpt.isPresent() && recheckedOpt.get().status() == JobExecutionStatus.RUNNING) {
                    throw new ExecutionAlreadyRunningException(
                            recheckedOpt.get().id(), parentTemplate.definitionKey(), parentTemplate.bizKey());
                }
            }
        }

        // 4. 严格经 tryAcquireSlot 裁决定义级配额：槽位满载时以 PENDING 排队等待前序释放，严禁突破配额重叠扇出
        if (!JdbcDefinitionQuotaAndAlertSupport.tryAcquireSlot(conn, parentTemplate.definitionId())) {
            JobExecution pendingParent = JdbcBroadcastSupport.asPendingBroadcastParent(parentTemplate);
            EnqueueOutcome outcome = doEnqueue(conn, pendingParent, activeBizKeyHash, conflictPolicy);
            return new EnqueueOutcome(outcome.executionId(), false);
        }

        // 5. 已持有父级槽位：采集当前在线可执行 WorkerNode 快照；0 节点释放槽位并直转 FAILED(NO_ONLINE_WORKERS) + 告警
        List<String> onlineNodes = JdbcBroadcastSupport.findOnlineEligibleNodeIds(
                conn, parentTemplate.workerGroup(), parentTemplate.handlerName(), jsonCodec);
        if (onlineNodes.isEmpty()) {
            JdbcDefinitionQuotaAndAlertSupport.decrementRunningCount(conn, parentTemplate.definitionId());
            List<ExecutionEvent> events = JdbcBroadcastSupport.persistNoOnlineWorkersAndAlert(
                    conn, parentTemplate, nowMs, dialect);
            return new EnqueueOutcome(parentTemplate.id(), false, events);
        }

        // 6. 写入活跃父汇总实例（RUNNING / lease=NULL）并扇出 N 条定向子执行（槽位已在步骤 4 原子 +1）
        JobExecution activeParent = JdbcBroadcastSupport.asActiveBroadcastParent(parentTemplate, nowMs);
        EnqueueOutcome parentOutcome;
        try {
            parentOutcome = doEnqueue(conn, activeParent, activeBizKeyHash, conflictPolicy);
        } catch (ExecutionAlreadyRunningException ex) {
            // 极罕见并发 bizKey 命中既有 RUNNING 实例：归还步骤 4 扣占槽位，保护外部事务不泄漏配额
            JdbcDefinitionQuotaAndAlertSupport.decrementRunningCount(conn, parentTemplate.definitionId());
            throw ex;
        }
        if (!parentOutcome.executionId().equals(activeParent.id())) {
            // 极罕见并发 bizKey 命中既有实例：立即回退步骤 4 占用的槽位，绝不重复扇出
            JdbcDefinitionQuotaAndAlertSupport.decrementRunningCount(conn, parentTemplate.definitionId());
            return parentOutcome;
        }
        JdbcBroadcastSupport.fanOutChildren(conn, activeParent, onlineNodes, idGenerator, dialect);
        return new EnqueueOutcome(activeParent.id(), true);
    }

    private EnqueueOutcome doEnqueueSharding(Connection conn,
                                             JobExecution parentTemplate,
                                             String activeBizKeyHash,
                                             BizKeyConflictPolicy conflictPolicy,
                                             long nowMs) throws SQLException {
        // 1. 严格遵守单向锁序：先行锁定父定义行
        JdbcDefinitionQuotaAndAlertSupport.lockDefinitionRow(conn, parentTemplate.definitionId(), dialect);

        // 2. 延迟触发（scheduledAt > nowMs）：先以 PENDING SHARD_PARENT 驻留热表，不占槽、待到期扫描器自动激活
        if (parentTemplate.scheduledAt() > nowMs) {
            JobExecution pendingParent = JdbcShardingSupport.asPendingShardingParent(parentTemplate);
            EnqueueOutcome outcome = doEnqueue(conn, pendingParent, activeBizKeyHash, conflictPolicy);
            return new EnqueueOutcome(outcome.executionId(), false);
        }

        // 3. 立即触发：先核对活跃 bizKey 冲突，防止未获槽位前误扣槽位
        if (activeBizKeyHash != null) {
            Optional<ActiveRow> existingOpt = findActiveByHash(conn, activeBizKeyHash);
            if (existingOpt.isPresent()) {
                ActiveRow existing = existingOpt.get();
                if (conflictPolicy == BizKeyConflictPolicy.IGNORE_EXISTING) {
                    return new EnqueueOutcome(existing.id(), false);
                }
                if (existing.status() == JobExecutionStatus.RUNNING) {
                    throw new ExecutionAlreadyRunningException(
                            existing.id(), parentTemplate.definitionKey(), parentTemplate.bizKey());
                }
                if (tryReschedulePending(conn, existing.id(), parentTemplate)) {
                    JdbcBroadcastSupport.ExecutionKindRef kindRef =
                            JdbcBroadcastSupport.loadExecutionKindAndParent(conn, existing.id());
                    if (kindRef.isShardingParent()) {
                        JdbcShardingSupport.ActivationOutcome activated =
                                JdbcShardingSupport.tryActivatePendingShardingParent(
                                        conn, existing.id(), nowMs, idGenerator, dialect, jsonCodec, scheduleCalculator);
                        boolean wake = activated.type() == JdbcShardingSupport.ActivationType.DISPATCHED;
                        return new EnqueueOutcome(existing.id(), wake);
                    }
                    return new EnqueueOutcome(existing.id(), true);
                }
                Optional<ActiveRow> recheckedOpt = findActiveByHash(conn, activeBizKeyHash);
                if (recheckedOpt.isPresent() && recheckedOpt.get().status() == JobExecutionStatus.RUNNING) {
                    throw new ExecutionAlreadyRunningException(
                            recheckedOpt.get().id(), parentTemplate.definitionKey(), parentTemplate.bizKey());
                }
            }
        }

        // 4. 严格经 tryAcquireSlot 裁决定义级配额：满载时转为 PENDING SHARD_PARENT 排队等待前序释放
        if (!JdbcDefinitionQuotaAndAlertSupport.tryAcquireSlot(conn, parentTemplate.definitionId())) {
            JobExecution pendingParent = JdbcShardingSupport.asPendingShardingParent(parentTemplate);
            EnqueueOutcome outcome = doEnqueue(conn, pendingParent, activeBizKeyHash, conflictPolicy);
            return new EnqueueOutcome(outcome.executionId(), false);
        }

        // 5. 写入 RUNNING SHARD_PARENT 并同事务派发 1 条 PENDING SHARD_MAP 子执行
        JobExecution activeParent = JdbcShardingSupport.asActiveShardingParent(parentTemplate, nowMs);
        EnqueueOutcome parentOutcome;
        try {
            parentOutcome = doEnqueue(conn, activeParent, activeBizKeyHash, conflictPolicy);
        } catch (ExecutionAlreadyRunningException ex) {
            JdbcDefinitionQuotaAndAlertSupport.decrementRunningCount(conn, parentTemplate.definitionId());
            throw ex;
        }
        if (!parentOutcome.executionId().equals(activeParent.id())) {
            JdbcDefinitionQuotaAndAlertSupport.decrementRunningCount(conn, parentTemplate.definitionId());
            return parentOutcome;
        }
        JdbcShardingSupport.insertShardMapChild(conn, activeParent, nowMs, idGenerator, dialect);
        return new EnqueueOutcome(activeParent.id(), true);
    }

    private EnqueueOutcome doResumeSharding(Connection conn,
                                            String sourceParentExecutionId,
                                            JobExecution newParentTemplate,
                                            String activeBizKeyHash,
                                            long nowMs) throws SQLException {
        // 1. 严格遵守单向锁序：先行锁定目标定义行
        JdbcDefinitionQuotaAndAlertSupport.lockDefinitionRow(conn, newParentTemplate.definitionId(), dialect);

        // 2. 校验来源动态切片父实例确属可续跑的终态 SHARD_PARENT
        JdbcShardingSupport.ResumableSource validated =
                JdbcShardingSupport.validateResumableSource(conn, sourceParentExecutionId, jsonCodec);

        // 3. 若显式指定 bizKey 且同定义下已有活跃执行，绝不静默复用，直接抛出 BIZ_KEY_CONFLICT
        if (activeBizKeyHash != null && findActiveByHash(conn, activeBizKeyHash).isPresent()) {
            throw new JobConflictException(
                    JobConflictException.CODE_BIZ_KEY_CONFLICT,
                    "续跑指定的 bizKey 与当前活跃执行冲突，未派生新父实例: " + newParentTemplate.bizKey()
            );
        }

        // 4. 若为未来延迟续跑，或当前定义并发槽位已满，以 PENDING SHARD_PARENT 驻留热表排队等待到期/槽位释放后自动物化分片
        boolean delayed = newParentTemplate.scheduledAt() > nowMs;
        if (delayed || !JdbcDefinitionQuotaAndAlertSupport.tryAcquireSlot(conn, newParentTemplate.definitionId())) {
            JobExecution pendingParent = withShardTotal(
                    JdbcShardingSupport.asPendingShardingParent(newParentTemplate), validated.shardTotal());
            EnqueueOutcome outcome = doEnqueue(conn, pendingParent, activeBizKeyHash, BizKeyConflictPolicy.IGNORE_EXISTING);
            if (!outcome.executionId().equals(pendingParent.id())) {
                throw new JobConflictException(
                        JobConflictException.CODE_BIZ_KEY_CONFLICT,
                        "续跑指定的 bizKey 与并发活跃执行冲突，未派生新父实例: " + newParentTemplate.bizKey()
                );
            }
            return new EnqueueOutcome(pendingParent.id(), false);
        }

        // 5. 立即激活为 RUNNING SHARD_PARENT（占 1 定义级槽位），落盘热冷双表后物化合成 SHARD_MAP、继承成功分片并重派失败分片
        JobExecution activeParent = withShardTotal(
                JdbcShardingSupport.asActiveShardingParent(newParentTemplate, nowMs), validated.shardTotal());
        EnqueueOutcome parentOutcome;
        try {
            parentOutcome = doEnqueue(conn, activeParent, activeBizKeyHash, BizKeyConflictPolicy.IGNORE_EXISTING);
        } catch (RuntimeException | SQLException ex) {
            JdbcDefinitionQuotaAndAlertSupport.decrementRunningCount(conn, newParentTemplate.definitionId());
            throw ex;
        }
        if (!parentOutcome.executionId().equals(activeParent.id())) {
            JdbcDefinitionQuotaAndAlertSupport.decrementRunningCount(conn, newParentTemplate.definitionId());
            throw new JobConflictException(
                    JobConflictException.CODE_BIZ_KEY_CONFLICT,
                    "续跑指定的 bizKey 与并发活跃执行冲突，未派生新父实例: " + newParentTemplate.bizKey()
            );
        }

        boolean dispatchedTasks = JdbcShardingSupport.materializeResumedShards(
                conn, sourceParentExecutionId, activeParent, nowMs, idGenerator, dialect, jsonCodec);
        if (!dispatchedTasks) {
            // 仅 SHARD_REDUCE 失败且全部分片均已继承：同事务立即推进派发新 SHARD_REDUCE
            JdbcShardingSupport.SettlementOutcome settlement = JdbcShardingSupport.tryAdvanceOrSettleParent(
                    conn, activeParent.id(), nowMs, idGenerator, dialect, jsonCodec, scheduleCalculator);
            return new EnqueueOutcome(
                    activeParent.id(),
                    !settlement.wakeupWorkerGroups().isEmpty(),
                    settlement.events()
            );
        }
        return new EnqueueOutcome(activeParent.id(), true);
    }

    private static JobExecution withShardTotal(JobExecution exec, int shardTotal) {
        return new JobExecution(
                exec.id(), exec.tenantId(), exec.definitionId(), exec.definitionKey(),
                exec.workerGroup(), exec.handlerName(), exec.triggerSource(), exec.triggeredBy(),
                exec.status(), exec.scheduledAt(), exec.startedAt(), exec.finishedAt(),
                exec.attempt(), exec.maxRetries(), exec.failoverAttempts(), exec.leaseOwner(),
                exec.cancelRequested(), exec.bizKey(), exec.paramsSnapshot(), exec.resultSummary(),
                exec.errorCode(), exec.errorMessage(), exec.errorStack(), exec.traceParent(),
                exec.targetNodeId(), exec.parentExecutionId(), exec.rootExecutionId(),
                exec.createdAt(), exec.updatedAt(), exec.executionKind(), exec.outputJson(),
                exec.shardIndex(), shardTotal, exec.shardDedupKey(), exec.resumedFromExecutionId(),
                exec.workflowNodeId()
        );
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

    private CancelOutcome doCancelWithBroadcastSupport(Connection conn,
                                                       ActiveMeta meta,
                                                       ActiveRowLookup rowLookup,
                                                       String label,
                                                       long nowMs) throws SQLException {
        if (meta.executionKind() == ExecutionKind.BROADCAST_PARENT) {
            JdbcDefinitionQuotaAndAlertSupport.lockDefinitionRow(conn, meta.definitionId(), dialect);
            return JdbcBroadcastSupport.cancelBroadcastParentCascade(
                    conn, meta.id(), nowMs, idGenerator, dialect, jsonCodec, scheduleCalculator);
        }
        if (meta.executionKind() == ExecutionKind.BROADCAST_CHILD) {
            JdbcDefinitionQuotaAndAlertSupport.lockDefinitionRow(conn, meta.definitionId(), dialect);
            CancelResult childResult = doCancelActiveLookup(
                    conn, c -> findActiveById(c, meta.id()), label, nowMs);
            if (childResult == CancelResult.CANCELLED_IMMEDIATELY) {
                JdbcBroadcastSupport.SettlementOutcome settlement =
                        JdbcBroadcastSupport.trySettleParentIfAllChildrenTerminal(
                                conn, meta.parentExecutionId(), nowMs,
                                idGenerator, dialect, jsonCodec, scheduleCalculator);
                return new CancelOutcome(childResult, settlement.events(), settlement.wakeupWorkerGroups());
            }
            return CancelOutcome.of(childResult);
        }
        if (meta.executionKind() == ExecutionKind.SHARD_PARENT) {
            JdbcDefinitionQuotaAndAlertSupport.lockDefinitionRow(conn, meta.definitionId(), dialect);
            return JdbcShardingSupport.cancelShardingParentCascade(
                    conn, meta.id(), nowMs, idGenerator, dialect, jsonCodec, scheduleCalculator);
        }
        if (meta.executionKind().isShardingSubExecution()) {
            JdbcDefinitionQuotaAndAlertSupport.lockDefinitionRow(conn, meta.definitionId(), dialect);
            CancelResult childResult = doCancelActiveLookup(
                    conn, c -> findActiveById(c, meta.id()), label, nowMs);
            if (childResult == CancelResult.CANCELLED_IMMEDIATELY) {
                JdbcShardingSupport.SettlementOutcome settlement =
                        JdbcShardingSupport.onSubExecutionTerminal(
                                conn, meta.executionKind(), meta.parentExecutionId(),
                                JobExecutionStatus.CANCELLED, null, nowMs,
                                idGenerator, dialect, jsonCodec, scheduleCalculator);
                return new CancelOutcome(childResult, settlement.events(), settlement.wakeupWorkerGroups());
            }
            return CancelOutcome.of(childResult);
        }
        return CancelOutcome.of(doCancelActiveLookup(conn, rowLookup, label, nowMs));
    }

    private Optional<ActiveMeta> findActiveMetaById(Connection conn, String executionId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(SELECT_ACTIVE_META_BY_ID_SQL)) {
            ps.setString(1, executionId);
            try (ResultSet rs = ps.executeQuery()) {
                return mapActiveMeta(rs);
            }
        }
    }

    private Optional<ActiveMeta> findActiveMetaByHash(Connection conn, String activeBizKeyHash) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(SELECT_ACTIVE_META_BY_HASH_SQL)) {
            ps.setString(1, activeBizKeyHash);
            try (ResultSet rs = ps.executeQuery()) {
                return mapActiveMeta(rs);
            }
        }
    }

    private static Optional<ActiveMeta> mapActiveMeta(ResultSet rs) throws SQLException {
        if (!rs.next()) {
            return Optional.empty();
        }
        return Optional.of(new ActiveMeta(
                rs.getString("id"),
                rs.getString("definition_id"),
                JobExecutionStatus.valueOf(rs.getString("status")),
                JdbcSupport.parseEnumOrDefault(
                        rs.getString("execution_kind"), ExecutionKind.class, ExecutionKind.STANDARD),
                rs.getString("parent_execution_id")
        ));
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

    @FunctionalInterface
    private interface ActiveMetaLookup {
        Optional<ActiveMeta> find(Connection conn) throws SQLException;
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
                JdbcSupport.parseEnumOrDefault(rs.getString("execution_kind"), ExecutionKind.class, ExecutionKind.STANDARD),
                rs.getString("output_json"),
                JdbcSupport.getNullableInt(rs, "shard_index"),
                JdbcSupport.getNullableInt(rs, "shard_total"),
                rs.getString("shard_dedup_key"),
                rs.getString("resumed_from_execution_id"),
                rs.getString("workflow_node_id")
        );
    }

    private record ActiveRow(String id, JobExecutionStatus status) {
    }

    private record ActiveMeta(
            String id,
            String definitionId,
            JobExecutionStatus status,
            ExecutionKind executionKind,
            String parentExecutionId
    ) {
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
            int failoverMaxRetries,
            String targetNodeId,
            ExecutionKind executionKind,
            String parentExecutionId,
            String rootExecutionId,
            String workflowNodeId
    ) {
        boolean isBroadcastChild() {
            return executionKind == ExecutionKind.BROADCAST_CHILD;
        }

        boolean isShardingSubExecution() {
            return executionKind != null && executionKind.isShardingSubExecution();
        }

        boolean isQuotaExemptChild() {
            return executionKind != null && executionKind.isQuotaExemptChild();
        }

        boolean isWorkflowNode() {
            return executionKind == ExecutionKind.WORKFLOW_NODE
                    || (workflowNodeId != null && !workflowNodeId.isBlank());
        }
    }

    private record OfflinePendingCandidate(
            String id,
            String tenantId,
            String definitionId,
            String definitionKey,
            String workerGroup,
            String handlerName,
            int attempt,
            long version,
            String targetNodeId,
            ExecutionKind executionKind,
            String parentExecutionId,
            String rootExecutionId,
            String workflowNodeId
    ) {
        boolean isBroadcastChild() {
            return executionKind == ExecutionKind.BROADCAST_CHILD;
        }

        boolean isShardingSubExecution() {
            return executionKind != null && executionKind.isShardingSubExecution();
        }

        boolean isQuotaExemptChild() {
            return executionKind != null && executionKind.isQuotaExemptChild();
        }

        boolean isWorkflowNode() {
            return executionKind == ExecutionKind.WORKFLOW_NODE
                    || (workflowNodeId != null && !workflowNodeId.isBlank());
        }
    }

    private record SettlableParentCandidate(String id, String definitionId, ExecutionKind executionKind) {
    }

    private record OrphanParentSettlement(
            List<ExecutionEvent> events,
            Set<String> wakeupWorkerGroups,
            String affectedWorkflowRunId
    ) {
    }

    private record SweepBatchOutcome(
            SweepOutcome type,
            String errorCode,
            String errorMessage,
            List<ExecutionEvent> followUpEvents,
            Set<String> wakeupWorkerGroups,
            String affectedWorkflowRunId
    ) {
        SweepBatchOutcome(SweepOutcome type,
                          String errorCode,
                          String errorMessage,
                          List<ExecutionEvent> followUpEvents,
                          Set<String> wakeupWorkerGroups) {
            this(type, errorCode, errorMessage, followUpEvents, wakeupWorkerGroups, null);
        }

        static SweepBatchOutcome skipped() {
            return new SweepBatchOutcome(SweepOutcome.SKIPPED, null, null, List.of(), Set.of(), null);
        }
    }

    private enum SweepOutcome {
        RECOVERED,
        FAILED,
        CANCELLED,
        SKIPPED
    }
}
