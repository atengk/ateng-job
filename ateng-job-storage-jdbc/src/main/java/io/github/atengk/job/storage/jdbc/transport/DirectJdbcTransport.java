package io.github.atengk.job.storage.jdbc.transport;

import io.github.atengk.job.core.exception.AtengJobException;
import io.github.atengk.job.core.id.UuidV7Generator;
import io.github.atengk.job.core.model.ClaimedExecution;
import io.github.atengk.job.core.model.CompleteResult;
import io.github.atengk.job.core.model.ExecutionCompletion;
import io.github.atengk.job.core.model.ExecutionEvent;
import io.github.atengk.job.core.model.ExecutionKind;
import io.github.atengk.job.core.model.ExecutionLogEntry;
import io.github.atengk.job.core.model.ExecutionRetryRequest;
import io.github.atengk.job.core.model.HeartbeatRequest;
import io.github.atengk.job.core.model.HeartbeatResponse;
import io.github.atengk.job.core.model.JobInputValidator;
import io.github.atengk.job.core.model.JobResult;
import io.github.atengk.job.core.model.ShardDispatchRequest;
import io.github.atengk.job.core.model.ShardDispatchResult;
import io.github.atengk.job.core.model.ShardResultPage;
import io.github.atengk.job.core.model.ShardSummaryStats;
import io.github.atengk.job.core.model.TriggerSource;
import io.github.atengk.job.core.model.WorkerNodeHeartbeat;
import io.github.atengk.job.core.schedule.TriggerScheduleCalculator;
import io.github.atengk.job.core.spi.ConnectionProvider;
import io.github.atengk.job.core.spi.ExecutionTransport;
import io.github.atengk.job.core.spi.JobJsonCodec;
import io.github.atengk.job.core.spi.JobLogStore;
import io.github.atengk.job.storage.jdbc.dialect.SqlDialect;
import io.github.atengk.job.storage.jdbc.repository.JdbcBroadcastSupport;
import io.github.atengk.job.storage.jdbc.repository.JdbcDefinitionQuotaAndAlertSupport;
import io.github.atengk.job.storage.jdbc.repository.JdbcFixedDelaySupport;
import io.github.atengk.job.storage.jdbc.repository.JdbcShardingSupport;
import io.github.atengk.job.storage.jdbc.repository.JdbcSupport;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Supplier;

/**
 * 接缝一默认实现：同库嵌入式直连 JDBC 的 {@link ExecutionTransport}。
 *
 * <p>双阶梯认领路径：</p>
 * <ol>
 *   <li>PostgreSQL 14+：单语句 CTE {@code FOR UPDATE OF a SKIP LOCKED ... RETURNING} 快路径；</li>
 *   <li>MySQL 8.0+ / MariaDB 10.6+：短事务单表 {@code FOR UPDATE SKIP LOCKED} 快路径（预过滤已满载定义防队头饥饿）；</li>
 *   <li>DM8 / KingbaseES / Oracle / H2 / SQLite：标准 ANSI SQL + 乐观锁 {@code version} CAS 降级路径。</li>
 * </ol>
 * <p>终态结算时同事务校验 {@code (lease_owner, attempt)} 后删除热表行并更新冷表。</p>
 *
 * @author Ateng
 * @since 2026-12-27
 */
public final class DirectJdbcTransport implements ExecutionTransport {

    private static final int MAX_TRANSIENT_RETRIES = 8;
    private static final int MAX_PREFILTER_IDS = 500;

    private static final String CLAIM_UPDATE_ACTIVE_SQL = """
            UPDATE ateng_job_execution_active
            SET status = 'RUNNING', lease_owner = ?, lease_until = ?, version = version + 1
            WHERE id = ? AND status = 'PENDING' AND version = ?
            """;

    private static final String REVERT_ACTIVE_TO_PENDING_SQL = """
            UPDATE ateng_job_execution_active
            SET status = 'PENDING', lease_owner = NULL, lease_until = NULL, version = version - 1
            WHERE id = ? AND lease_owner = ? AND status = 'RUNNING'
            """;

    private static final String FIND_SATURATED_DEFINITIONS_SQL = """
            SELECT id FROM ateng_job_definition
            WHERE (overlapping_policy = 'CONCURRENT' AND max_concurrency > 0 AND running_count >= max_concurrency)
               OR (overlapping_policy <> 'CONCURRENT' AND running_count >= 1)
            """;

    private static final String FIND_SATURATED_SHARD_PARENTS_SQL = """
            SELECT a.parent_execution_id
            FROM ateng_job_execution_active a
            INNER JOIN ateng_job_definition d ON d.id = a.definition_id
            WHERE a.status = 'RUNNING'
              AND a.execution_kind = 'SHARD_TASK'
              AND a.parent_execution_id IS NOT NULL
              AND d.shard_max_concurrency > 0
            GROUP BY a.parent_execution_id, d.shard_max_concurrency
            HAVING COUNT(*) >= d.shard_max_concurrency
            """;

    private static final String SELECT_SHARD_MAX_CONCURRENCY_SQL = """
            SELECT shard_max_concurrency FROM ateng_job_definition WHERE id = ?
            """;

    private static final String COUNT_RUNNING_SHARD_TASKS_BY_PARENT_SQL = """
            SELECT COUNT(*)
            FROM ateng_job_execution_active
            WHERE parent_execution_id = ?
              AND execution_kind = 'SHARD_TASK'
              AND status = 'RUNNING'
            """;

    private static final String CLAIM_UPDATE_COLD_SQL = """
            UPDATE ateng_job_execution
            SET status = 'RUNNING', started_at = ?, lease_owner = ?, updated_at = ?
            WHERE id = ?
            """;

    private static final String LOAD_CLAIM_DETAILS_SQL = """
            SELECT e.params_snapshot, e.max_retries, e.failover_attempts, e.trace_parent, e.trigger_source,
                   e.execution_kind, e.parent_execution_id, e.root_execution_id, e.shard_index, e.shard_total,
                   e.workflow_node_id, d.timeout_ms, d.retry_backoff_ms
            FROM ateng_job_execution e
            LEFT JOIN ateng_job_definition d ON d.id = e.definition_id
            WHERE e.id = ?
            """;

    private static final String SELECT_WORKFLOW_RUN_DAG_SNAPSHOT_SQL = """
            SELECT dag_snapshot_json FROM ateng_job_workflow_run WHERE id = ?
            """;

    private static final String SELECT_WORKFLOW_REF_BY_EXEC_ID_SQL = """
            SELECT root_execution_id, workflow_node_id FROM ateng_job_execution WHERE id = ?
            """;

    private static final String HEARTBEAT_RENEW_SQL = """
            UPDATE ateng_job_execution_active
            SET lease_until = ?, version = version + 1
            WHERE id = ? AND lease_owner = ? AND attempt = ? AND status = 'RUNNING'
            """;

    private static final String HEARTBEAT_RENEW_IF_UNEXPIRED_SQL = """
            UPDATE ateng_job_execution_active
            SET lease_until = ?, version = version + 1
            WHERE id = ? AND lease_owner = ? AND attempt = ? AND status = 'RUNNING' AND lease_until > ?
            """;

    private static final String HEARTBEAT_CHECK_CANCEL_SQL = """
            SELECT cancel_requested FROM ateng_job_execution_active
            WHERE id = ? AND lease_owner = ? AND attempt = ?
            """;

    private static final String SELECT_ACTIVE_DEF_ID_SQL = """
            SELECT definition_id FROM ateng_job_execution_active WHERE id = ?
            """;

    private static final String SELECT_ACTIVE_SHARD_MAP_DEF_ID_SQL = """
            SELECT definition_id
            FROM ateng_job_execution_active
            WHERE id = ? AND execution_kind = 'SHARD_MAP' AND parent_execution_id = ?
            """;

    private static final String COMPLETE_DELETE_ACTIVE_SQL = """
            DELETE FROM ateng_job_execution_active
            WHERE id = ? AND lease_owner = ? AND attempt = ? AND status = 'RUNNING'
            """;

    private static final String COMPLETE_UPDATE_COLD_SQL = """
            UPDATE ateng_job_execution
            SET status = ?, finished_at = ?, result_summary = ?, output_json = ?, error_code = ?,
                error_message = ?, error_stack = ?, updated_at = ?
            WHERE id = ?
            """;

    private static final String RETRY_UPDATE_ACTIVE_SQL = """
            UPDATE ateng_job_execution_active
            SET status = 'PENDING', scheduled_at = ?, attempt = attempt + 1,
                lease_owner = NULL, lease_until = NULL, version = version + 1
            WHERE id = ? AND lease_owner = ? AND attempt = ? AND status = 'RUNNING' AND cancel_requested = 0
            """;

    private static final String RETRY_UPDATE_COLD_SQL = """
            UPDATE ateng_job_execution
            SET status = 'PENDING', scheduled_at = ?, attempt = attempt + 1,
                lease_owner = NULL, error_code = ?, error_message = ?, error_stack = ?, updated_at = ?
            WHERE id = ?
            """;

    private static final String UPDATE_NODE_SQL = """
            UPDATE ateng_job_worker_node
            SET worker_group = ?, host_name = ?, ip_address = ?, roles_mask = ?,
                registered_handlers = ?, max_concurrency = ?, active_count = ?,
                started_at = CASE WHEN ? > 0 THEN ? WHEN status = 'OFFLINE' THEN ? ELSE started_at END,
                status = 'ONLINE', offline_reason = NULL,
                last_heartbeat_at = ?, transport_mode = ?, runtime_metadata = ?
            WHERE node_id = ?
            """;

    private static final String INSERT_NODE_SQL = """
            INSERT INTO ateng_job_worker_node (
                node_id, worker_group, host_name, ip_address, roles_mask,
                registered_handlers, max_concurrency, active_count, status, started_at, last_heartbeat_at,
                transport_mode, offline_reason, runtime_metadata
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, 'ONLINE', ?, ?, ?, NULL, ?)
            """;

    private static final String DEREGISTER_NODE_SQL = """
            UPDATE ateng_job_worker_node
            SET status = 'OFFLINE', offline_reason = 'GRACEFUL_SHUTDOWN', active_count = 0, last_heartbeat_at = ?
            WHERE node_id = ? AND last_heartbeat_at <= ?
            """;

    private static final String DELETE_NODE_ON_DEREGISTER_SQL = """
            DELETE FROM ateng_job_worker_node
            WHERE node_id = ? AND last_heartbeat_at <= ?
            """;

    private final ConnectionProvider connectionProvider;
    private final SqlDialect dialect;
    private final JobLogStore logStore;
    private final JobJsonCodec jsonCodec;
    private final TriggerScheduleCalculator scheduleCalculator;
    private final UuidV7Generator idGenerator;
    private final int maxOutputBytes;

    public DirectJdbcTransport(ConnectionProvider connectionProvider,
                               SqlDialect dialect,
                               JobLogStore logStore,
                               JobJsonCodec jsonCodec) {
        this(connectionProvider, dialect, logStore, jsonCodec, Clock.systemUTC(), JobResult.DEFAULT_MAX_OUTPUT_BYTES);
    }

    public DirectJdbcTransport(ConnectionProvider connectionProvider,
                               SqlDialect dialect,
                               JobLogStore logStore,
                               JobJsonCodec jsonCodec,
                               Clock clock) {
        this(connectionProvider, dialect, logStore, jsonCodec, clock, JobResult.DEFAULT_MAX_OUTPUT_BYTES);
    }

    public DirectJdbcTransport(ConnectionProvider connectionProvider,
                               SqlDialect dialect,
                               JobLogStore logStore,
                               JobJsonCodec jsonCodec,
                               Clock clock,
                               int maxOutputBytes) {
        if (maxOutputBytes <= 0) {
            throw new IllegalArgumentException("maxOutputBytes 必须大于 0");
        }
        this.connectionProvider = Objects.requireNonNull(connectionProvider, "connectionProvider 不能为空");
        this.dialect = Objects.requireNonNull(dialect, "dialect 不能为空");
        this.logStore = Objects.requireNonNull(logStore, "logStore 不能为空");
        this.jsonCodec = Objects.requireNonNull(jsonCodec, "jsonCodec 不能为空");
        this.scheduleCalculator = new TriggerScheduleCalculator(jsonCodec);
        this.idGenerator = new UuidV7Generator(clock != null ? clock : Clock.systemUTC());
        this.maxOutputBytes = maxOutputBytes;
    }

    @Override
    public List<ClaimedExecution> claimBatch(String nodeId,
                                             String workerGroup,
                                             Collection<String> handlerNames,
                                             long nowMs,
                                             long leaseUntilMs,
                                             int maxBatch) {
        if (handlerNames == null || handlerNames.isEmpty() || maxBatch <= 0) {
            return List.of();
        }
        SqlDialect.ClaimStrategy strategy = dialect.claimStrategy();
        return executeWithTransientRetry(() -> switch (strategy) {
            case POSTGRES_CTE_SKIP_LOCKED -> claimBatchPostgresSkipLocked(
                    nodeId, workerGroup, handlerNames, nowMs, leaseUntilMs, maxBatch);
            case MYSQL_SKIP_LOCKED -> claimBatchMysqlSkipLocked(
                    nodeId, workerGroup, handlerNames, nowMs, leaseUntilMs, maxBatch);
            case OPTIMISTIC_CAS -> claimBatchOptimisticCas(
                    nodeId, workerGroup, handlerNames, nowMs, leaseUntilMs, maxBatch);
        });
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
                // 使用 LockSupport 轻量退避 + 抖动吸收瞬时死锁/锁等待，兼容虚拟线程且防同相位共振
                long jitterNanos = ThreadLocalRandom.current().nextLong(3_000_000L);
                LockSupport.parkNanos(attempt * 8_000_000L + jitterNanos);
            }
        }
    }

    @FunctionalInterface
    private interface AntiStarvationPass {
        List<ClaimedExecution> run(Set<String> excludedShardParents, int remaining, Set<String> newlySaturated);
    }

    /**
     * 共享两趟防饥饿认领框架：先预过滤已满配额分片父作业；若首趟仍命中新满载 SHARD_TASK 导致配额拒绝且尚有批量余量，
     * 第二趟将其父 ID 排除后补领，确保同工作组普通 CLUSTER 任务零饥饿。
     */
    private List<ClaimedExecution> claimWithAntiStarvation(int maxBatch, AntiStarvationPass passAction) {
        Set<String> excludedShardParents = new LinkedHashSet<>(findSaturatedShardParentIds());
        List<ClaimedExecution> claimed = new ArrayList<>(maxBatch);
        for (int pass = 0; pass < 2 && claimed.size() < maxBatch; pass++) {
            int remaining = maxBatch - claimed.size();
            Set<String> newlySaturated = new HashSet<>();
            List<ClaimedExecution> batch = passAction.run(excludedShardParents, remaining, newlySaturated);
            claimed.addAll(batch);
            if (newlySaturated.isEmpty()) {
                break;
            }
            excludedShardParents.addAll(newlySaturated);
        }
        return claimed;
    }

    private List<ClaimedExecution> claimBatchOptimisticCas(String nodeId,
                                                           String workerGroup,
                                                           Collection<String> handlerNames,
                                                           long nowMs,
                                                           long leaseUntilMs,
                                                           int maxBatch) {
        return claimWithAntiStarvation(maxBatch, (excludedShardParents, remaining, newlySaturated) -> {
            List<CandidateRow> candidates = fetchCandidates(
                    nodeId, workerGroup, handlerNames, excludedShardParents, nowMs, remaining * 2);
            if (candidates.isEmpty()) {
                return List.of();
            }
            List<ClaimedExecution> passClaimed = new ArrayList<>(remaining);
            for (CandidateRow candidate : candidates) {
                if (passClaimed.size() >= remaining) {
                    break;
                }
                if (candidate.isShardTask()
                        && candidate.parentExecutionId() != null
                        && newlySaturated.contains(candidate.parentExecutionId())) {
                    continue;
                }
                ClaimedExecution item = tryClaimCandidate(candidate, nodeId, nowMs, leaseUntilMs, newlySaturated);
                if (item != null) {
                    passClaimed.add(item);
                }
            }
            return passClaimed;
        });
    }

    private List<ClaimedExecution> claimBatchPostgresSkipLocked(String nodeId,
                                                                String workerGroup,
                                                                Collection<String> handlerNames,
                                                                long nowMs,
                                                                long leaseUntilMs,
                                                                int maxBatch) {
        return claimWithAntiStarvation(maxBatch, (excludedShardParents, remaining, newlySaturated) ->
                claimBatchPostgresSkipLockedOnce(
                        nodeId, workerGroup, handlerNames, excludedShardParents, nowMs, leaseUntilMs,
                        remaining, newlySaturated));
    }

    private List<ClaimedExecution> claimBatchPostgresSkipLockedOnce(String nodeId,
                                                                    String workerGroup,
                                                                    Collection<String> handlerNames,
                                                                    Set<String> excludedShardParents,
                                                                    long nowMs,
                                                                    long leaseUntilMs,
                                                                    int maxBatch,
                                                                    Set<String> newlySaturatedOut) {
        String placeholders = String.join(",", handlerNames.stream().map(ignored -> "?").toList());
        List<String> excludedParentList = capPrefilterIds(excludedShardParents);
        StringBuilder sqlBuilder = new StringBuilder();
        // PostgreSQL 必须将 LIMIT 置于 FOR UPDATE OF a SKIP LOCKED 之前，且仅锁定热表 a；
        // BROADCAST_CHILD 与 SHARD_MAP/SHARD_TASK/SHARD_REDUCE 的定义槽位已由父汇总代为占用，此处豁免 running_count 检查
        sqlBuilder.append("WITH candidate AS (")
                .append("SELECT a.id, a.execution_kind, a.parent_execution_id FROM ateng_job_execution_active a ")
                .append("LEFT JOIN ateng_job_definition d ON d.id = a.definition_id ")
                .append("WHERE a.status = 'PENDING' AND a.worker_group = ? AND a.scheduled_at <= ? ")
                .append("AND (a.target_node_id IS NULL OR a.target_node_id = ?) ")
                .append("AND a.handler_name IN (").append(placeholders).append(") ")
                .append("AND a.execution_kind NOT IN ('BROADCAST_PARENT', 'SHARD_PARENT') ")
                .append("AND (a.execution_kind IN ('BROADCAST_CHILD', 'SHARD_MAP', 'SHARD_TASK', 'SHARD_REDUCE') OR d.id IS NULL ")
                .append("OR (d.overlapping_policy = 'CONCURRENT' AND (d.max_concurrency <= 0 OR d.running_count < d.max_concurrency)) ")
                .append("OR (d.overlapping_policy <> 'CONCURRENT' AND d.running_count < 1)) ");
        if (!excludedParentList.isEmpty()) {
            String pPlaceholders = String.join(",", excludedParentList.stream().map(ignored -> "?").toList());
            sqlBuilder.append("AND (a.execution_kind <> 'SHARD_TASK' OR a.parent_execution_id IS NULL OR a.parent_execution_id NOT IN (")
                    .append(pPlaceholders).append(")) ");
        }
        sqlBuilder.append("ORDER BY a.scheduled_at ASC, a.id ASC ")
                .append("LIMIT ? ")
                .append("FOR UPDATE OF a SKIP LOCKED")
                .append(") ")
                .append("UPDATE ateng_job_execution_active a ")
                .append("SET status = 'RUNNING', lease_owner = ?, lease_until = ?, version = a.version + 1 ")
                .append("FROM candidate c WHERE a.id = c.id ")
                .append("RETURNING a.id, a.tenant_id, a.definition_id, a.definition_key, a.worker_group, ")
                .append("a.handler_name, a.scheduled_at, a.attempt, a.version, c.execution_kind, c.parent_execution_id");

        Connection conn = null;
        try {
            conn = connectionProvider.getConnection();
            boolean prevAutoCommit = conn.getAutoCommit();
            conn.setAutoCommit(false);
            try {
                List<CandidateRow> lockedRows = new ArrayList<>();
                try (PreparedStatement ps = conn.prepareStatement(sqlBuilder.toString())) {
                    int i = 1;
                    ps.setString(i++, workerGroup);
                    ps.setLong(i++, nowMs);
                    ps.setString(i++, nodeId);
                    for (String handlerName : handlerNames) {
                        ps.setString(i++, handlerName);
                    }
                    for (String parentId : excludedParentList) {
                        ps.setString(i++, parentId);
                    }
                    ps.setInt(i++, maxBatch);
                    ps.setString(i++, nodeId);
                    ps.setLong(i, leaseUntilMs);
                    try (ResultSet rs = ps.executeQuery()) {
                        while (rs.next()) {
                            lockedRows.add(new CandidateRow(
                                    rs.getString("id"),
                                    rs.getString("tenant_id"),
                                    rs.getString("definition_id"),
                                    rs.getString("definition_key"),
                                    rs.getString("worker_group"),
                                    rs.getString("handler_name"),
                                    rs.getLong("scheduled_at"),
                                    rs.getInt("attempt"),
                                    rs.getLong("version"),
                                    JdbcSupport.parseEnumOrDefault(
                                            rs.getString("execution_kind"), ExecutionKind.class, ExecutionKind.STANDARD),
                                    rs.getString("parent_execution_id")
                            ));
                        }
                    }
                }
                if (lockedRows.isEmpty()) {
                    conn.rollback();
                    return List.of();
                }

                // 统计本事务 CTE 暂转为 RUNNING 的各父分片数量，用于精确扣除本事务增量计算强一致分片并发配额
                Map<String, Integer> lockedShardCountByParent = new HashMap<>();
                for (CandidateRow row : lockedRows) {
                    if (row.isShardTask() && row.parentExecutionId() != null) {
                        lockedShardCountByParent.merge(row.parentExecutionId(), 1, Integer::sum);
                    }
                }

                // 按 definitionId ASC 排序获取配额锁，消除跨定义批量认领时的 AB-BA 死锁
                lockedRows.sort(Comparator.comparing(CandidateRow::definitionId).thenComparing(CandidateRow::id));
                Set<String> lockedDefIds = new HashSet<>();
                Map<String, Integer> shardLimitByDef = new HashMap<>();
                Map<String, Integer> externalRunningByParent = new HashMap<>();
                Map<String, Integer> keptByParent = new HashMap<>();

                List<ClaimedExecution> claimed = new ArrayList<>(lockedRows.size());
                for (CandidateRow row : lockedRows) {
                    boolean skipQuota = row.isQuotaExemptChild();
                    if (!skipQuota) {
                        if (!JdbcDefinitionQuotaAndAlertSupport.tryAcquireSlot(conn, row.definitionId())) {
                            revertActiveToPending(conn, row.id(), nodeId);
                            continue;
                        }
                        lockedDefIds.add(row.definitionId());
                    } else if (row.isShardTask() && row.parentExecutionId() != null) {
                        String parentId = row.parentExecutionId();
                        Integer limit = shardLimitByDef.get(row.definitionId());
                        if (limit == null) {
                            int initialLimit = queryShardMaxConcurrency(conn, row.definitionId());
                            if (initialLimit > 0 && lockedDefIds.add(row.definitionId())) {
                                // 仅在显式启用 shardMaxConcurrency 时串行化定义行，避免默认不限并发时引发额外锁竞争
                                JdbcDefinitionQuotaAndAlertSupport.lockDefinitionRow(conn, row.definitionId(), dialect);
                                initialLimit = queryShardMaxConcurrency(conn, row.definitionId());
                            }
                            limit = initialLimit;
                            shardLimitByDef.put(row.definitionId(), limit);
                        }
                        if (limit > 0) {
                            Integer otherRunning = externalRunningByParent.get(parentId);
                            if (otherRunning == null) {
                                int totalIncludingSelf = queryRunningShardTasks(conn, parentId);
                                otherRunning = Math.max(0, totalIncludingSelf - lockedShardCountByParent.getOrDefault(parentId, 0));
                                externalRunningByParent.put(parentId, otherRunning);
                            }
                            int kept = keptByParent.getOrDefault(parentId, 0);
                            if (otherRunning + kept >= limit) {
                                revertActiveToPending(conn, row.id(), nodeId);
                                newlySaturatedOut.add(parentId);
                                continue;
                            }
                            keptByParent.put(parentId, kept + 1);
                        }
                    }

                    ClaimedExecution item = finalizeClaimAndLoadDetails(conn, row, nodeId, nowMs, leaseUntilMs);
                    if (item != null) {
                        claimed.add(item);
                    } else {
                        revertActiveToPending(conn, row.id(), nodeId);
                        if (!skipQuota) {
                            JdbcDefinitionQuotaAndAlertSupport.decrementRunningCount(conn, row.definitionId());
                        } else if (row.isShardTask() && row.parentExecutionId() != null) {
                            keptByParent.computeIfPresent(row.parentExecutionId(), (k, v) -> Math.max(0, v - 1));
                        }
                    }
                }
                conn.commit();
                return claimed;
            } catch (SQLException e) {
                JdbcSupport.rollbackQuietly(conn);
                throw new AtengJobException("PostgreSQL CTE SKIP LOCKED 认领执行实例失败", e);
            } catch (RuntimeException e) {
                JdbcSupport.rollbackQuietly(conn);
                throw e;
            } finally {
                JdbcSupport.restoreAutoCommit(conn, prevAutoCommit);
            }
        } catch (SQLException e) {
            throw new AtengJobException("获取数据库连接失败", e);
        } finally {
            connectionProvider.releaseConnection(conn);
        }
    }

    private List<ClaimedExecution> claimBatchMysqlSkipLocked(String nodeId,
                                                             String workerGroup,
                                                             Collection<String> handlerNames,
                                                             long nowMs,
                                                             long leaseUntilMs,
                                                             int maxBatch) {
        return claimWithAntiStarvation(maxBatch, (excludedShardParents, remaining, newlySaturated) ->
                claimBatchMysqlSkipLockedOnce(
                        nodeId, workerGroup, handlerNames, excludedShardParents, nowMs, leaseUntilMs,
                        remaining, newlySaturated));
    }

    private List<ClaimedExecution> claimBatchMysqlSkipLockedOnce(String nodeId,
                                                                 String workerGroup,
                                                                 Collection<String> handlerNames,
                                                                 Set<String> excludedShardParents,
                                                                 long nowMs,
                                                                 long leaseUntilMs,
                                                                 int maxBatch,
                                                                 Set<String> newlySaturatedOut) {
        // 先无锁预过滤已满配额定义与已满并发分片父作业，避免满载队列占据队头饿死其他定义
        List<String> saturatedDefList = capPrefilterIds(findSaturatedDefinitionIds());
        List<String> excludedParentList = capPrefilterIds(excludedShardParents);
        String handlerPlaceholders = String.join(",", handlerNames.stream().map(ignored -> "?").toList());
        StringBuilder sqlBuilder = new StringBuilder(
                "SELECT a.id, a.tenant_id, a.definition_id, a.definition_key, a.worker_group, a.handler_name, "
                        + "a.scheduled_at, a.attempt, a.version, a.execution_kind, a.parent_execution_id "
                        + "FROM ateng_job_execution_active a "
                        + "WHERE a.status = 'PENDING' AND a.worker_group = ? AND a.scheduled_at <= ? "
                        + "AND (a.target_node_id IS NULL OR a.target_node_id = ?) "
                        + "AND a.handler_name IN (" + handlerPlaceholders + ") "
                        + "AND a.execution_kind NOT IN ('BROADCAST_PARENT', 'SHARD_PARENT') ");
        if (!saturatedDefList.isEmpty()) {
            String defPlaceholders = String.join(",", saturatedDefList.stream().map(ignored -> "?").toList());
            // 保留单表 SKIP LOCKED 兼容 MySQL 8 与 MariaDB 10.6+；子执行由父槽位托管，豁免定义级 running_count 预过滤
            sqlBuilder.append("AND (a.execution_kind IN ('BROADCAST_CHILD', 'SHARD_MAP', 'SHARD_TASK', 'SHARD_REDUCE') OR a.definition_id NOT IN (")
                    .append(defPlaceholders).append(")) ");
        }
        if (!excludedParentList.isEmpty()) {
            String parentPlaceholders = String.join(",", excludedParentList.stream().map(ignored -> "?").toList());
            sqlBuilder.append("AND (a.execution_kind <> 'SHARD_TASK' OR a.parent_execution_id IS NULL OR a.parent_execution_id NOT IN (")
                    .append(parentPlaceholders).append(")) ");
        }
        // 单表 SKIP LOCKED 同时兼容 MySQL 8.0+ 与 MariaDB 10.6+（不依赖 FOR UPDATE OF 表别名）
        sqlBuilder.append("ORDER BY a.scheduled_at ASC, a.id ASC LIMIT ? FOR UPDATE SKIP LOCKED");

        Connection conn = null;
        int prevIsolation = Connection.TRANSACTION_NONE;
        boolean switchedIsolation = false;
        try {
            conn = connectionProvider.getConnection();
            // InnoDB 在 REPEATABLE READ 下会保留非匹配行锁与间隙锁，易与终态 DELETE 形成 AB-BA 死锁；
            // 短事务临时切换 READ COMMITTED 使 SKIP LOCKED 仅锁定命中的 PENDING 行，外层 finally 必还原连接隔离级别
            prevIsolation = conn.getTransactionIsolation();
            if (prevIsolation != Connection.TRANSACTION_READ_COMMITTED) {
                conn.setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
                switchedIsolation = true;
            }
            boolean prevAutoCommit = conn.getAutoCommit();
            conn.setAutoCommit(false);
            try {
                List<CandidateRow> lockedRows = new ArrayList<>();
                try (PreparedStatement ps = conn.prepareStatement(sqlBuilder.toString())) {
                    int i = 1;
                    ps.setString(i++, workerGroup);
                    ps.setLong(i++, nowMs);
                    ps.setString(i++, nodeId);
                    for (String handlerName : handlerNames) {
                        ps.setString(i++, handlerName);
                    }
                    for (String defId : saturatedDefList) {
                        ps.setString(i++, defId);
                    }
                    for (String parentId : excludedParentList) {
                        ps.setString(i++, parentId);
                    }
                    ps.setInt(i, maxBatch);
                    try (ResultSet rs = ps.executeQuery()) {
                        while (rs.next()) {
                            lockedRows.add(new CandidateRow(
                                    rs.getString("id"),
                                    rs.getString("tenant_id"),
                                    rs.getString("definition_id"),
                                    rs.getString("definition_key"),
                                    rs.getString("worker_group"),
                                    rs.getString("handler_name"),
                                    rs.getLong("scheduled_at"),
                                    rs.getInt("attempt"),
                                    rs.getLong("version"),
                                    JdbcSupport.parseEnumOrDefault(
                                            rs.getString("execution_kind"), ExecutionKind.class, ExecutionKind.STANDARD),
                                    rs.getString("parent_execution_id")
                            ));
                        }
                    }
                }
                if (lockedRows.isEmpty()) {
                    conn.rollback();
                    return List.of();
                }

                // 按 definitionId ASC 排序获取原子配额，消除跨定义死锁风险
                lockedRows.sort(Comparator.comparing(CandidateRow::definitionId).thenComparing(CandidateRow::id));
                Set<String> lockedDefIds = new HashSet<>();
                Map<String, Integer> shardLimitByDef = new HashMap<>();
                Map<String, Integer> runningByParent = new HashMap<>();
                List<ClaimedExecution> claimed = new ArrayList<>(lockedRows.size());
                for (CandidateRow row : lockedRows) {
                    ExecutionKind kind = row.executionKind();
                    if (kind.isAggregateParent()) {
                        continue;
                    }
                    boolean skipQuota = kind.isQuotaExemptChild();
                    if (!skipQuota) {
                        if (!JdbcDefinitionQuotaAndAlertSupport.tryAcquireSlot(conn, row.definitionId())) {
                            continue;
                        }
                        lockedDefIds.add(row.definitionId());
                    } else if (kind == ExecutionKind.SHARD_TASK && row.parentExecutionId() != null) {
                        String parentId = row.parentExecutionId();
                        Integer limit = shardLimitByDef.get(row.definitionId());
                        if (limit == null) {
                            int initialLimit = queryShardMaxConcurrency(conn, row.definitionId());
                            if (initialLimit > 0 && lockedDefIds.add(row.definitionId())) {
                                // 仅在显式启用 shardMaxConcurrency 时锁定定义行串行化并发计数
                                JdbcDefinitionQuotaAndAlertSupport.lockDefinitionRow(conn, row.definitionId(), dialect);
                                initialLimit = queryShardMaxConcurrency(conn, row.definitionId());
                            }
                            limit = initialLimit;
                            shardLimitByDef.put(row.definitionId(), limit);
                        }
                        if (limit > 0) {
                            Integer currentRunning = runningByParent.get(parentId);
                            if (currentRunning == null) {
                                currentRunning = queryRunningShardTasks(conn, parentId);
                                runningByParent.put(parentId, currentRunning);
                            }
                            if (currentRunning >= limit) {
                                newlySaturatedOut.add(parentId);
                                continue;
                            }
                            runningByParent.put(parentId, currentRunning + 1);
                        }
                    }
                    int updated;
                    try (PreparedStatement ps = conn.prepareStatement(CLAIM_UPDATE_ACTIVE_SQL)) {
                        ps.setString(1, nodeId);
                        ps.setLong(2, leaseUntilMs);
                        ps.setString(3, row.id());
                        ps.setLong(4, row.version());
                        updated = ps.executeUpdate();
                    }
                    if (updated != 1) {
                        if (!skipQuota) {
                            JdbcDefinitionQuotaAndAlertSupport.decrementRunningCount(conn, row.definitionId());
                        } else if (kind == ExecutionKind.SHARD_TASK && row.parentExecutionId() != null) {
                            runningByParent.computeIfPresent(row.parentExecutionId(), (k, v) -> Math.max(0, v - 1));
                        }
                        continue;
                    }
                    ClaimedExecution item = finalizeClaimAndLoadDetails(conn, row, nodeId, nowMs, leaseUntilMs);
                    if (item != null) {
                        claimed.add(item);
                    } else {
                        revertActiveToPending(conn, row.id(), nodeId);
                        if (!skipQuota) {
                            JdbcDefinitionQuotaAndAlertSupport.decrementRunningCount(conn, row.definitionId());
                        } else if (kind == ExecutionKind.SHARD_TASK && row.parentExecutionId() != null) {
                            runningByParent.computeIfPresent(row.parentExecutionId(), (k, v) -> Math.max(0, v - 1));
                        }
                    }
                }
                conn.commit();
                return claimed;
            } catch (SQLException e) {
                JdbcSupport.rollbackQuietly(conn);
                throw new AtengJobException("MySQL/MariaDB SKIP LOCKED 认领执行实例失败", e);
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

    private Set<String> findSaturatedDefinitionIds() {
        Set<String> result = new HashSet<>();
        Connection conn = null;
        try {
            conn = connectionProvider.getConnection();
            try (PreparedStatement ps = conn.prepareStatement(FIND_SATURATED_DEFINITIONS_SQL);
                 ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    result.add(rs.getString("id"));
                }
            }
            return result;
        } catch (SQLException e) {
            throw new AtengJobException("查询满载配额定义失败", e);
        } finally {
            connectionProvider.releaseConnection(conn);
        }
    }

    private Set<String> findSaturatedShardParentIds() {
        Set<String> result = new LinkedHashSet<>();
        Connection conn = null;
        try {
            conn = connectionProvider.getConnection();
            try (PreparedStatement ps = conn.prepareStatement(FIND_SATURATED_SHARD_PARENTS_SQL);
                 ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String parentId = rs.getString(1);
                    if (parentId != null && !parentId.isBlank()) {
                        result.add(parentId);
                    }
                }
            }
            return result;
        } catch (SQLException e) {
            throw new AtengJobException("查询满载分片并发父汇总失败", e);
        } finally {
            connectionProvider.releaseConnection(conn);
        }
    }

    private int queryShardMaxConcurrency(Connection conn, String definitionId) throws SQLException {
        if (definitionId == null || definitionId.isBlank()) {
            return 0;
        }
        try (PreparedStatement ps = conn.prepareStatement(SELECT_SHARD_MAX_CONCURRENCY_SQL)) {
            ps.setString(1, definitionId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Math.max(0, rs.getInt(1)) : 0;
            }
        }
    }

    private int queryRunningShardTasks(Connection conn, String parentExecutionId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(COUNT_RUNNING_SHARD_TASKS_BY_PARENT_SQL)) {
            ps.setString(1, parentExecutionId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getInt(1) : 0;
            }
        }
    }

    private static List<String> capPrefilterIds(Set<String> ids) {
        if (ids == null || ids.isEmpty()) {
            return List.of();
        }
        if (ids.size() <= MAX_PREFILTER_IDS) {
            return new ArrayList<>(ids);
        }
        List<String> capped = new ArrayList<>(MAX_PREFILTER_IDS);
        for (String id : ids) {
            capped.add(id);
            if (capped.size() >= MAX_PREFILTER_IDS) {
                break;
            }
        }
        return capped;
    }

    private void revertActiveToPending(Connection conn, String executionId, String nodeId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(REVERT_ACTIVE_TO_PENDING_SQL)) {
            ps.setString(1, executionId);
            ps.setString(2, nodeId);
            ps.executeUpdate();
        }
    }

    private ClaimedExecution finalizeClaimAndLoadDetails(Connection conn,
                                                         CandidateRow candidate,
                                                         String nodeId,
                                                         long nowMs,
                                                         long leaseUntilMs) throws SQLException {
        try (PreparedStatement coldPs = conn.prepareStatement(CLAIM_UPDATE_COLD_SQL)) {
            coldPs.setLong(1, nowMs);
            coldPs.setString(2, nodeId);
            coldPs.setLong(3, nowMs);
            coldPs.setString(4, candidate.id());
            coldPs.executeUpdate();
        }
        try (PreparedStatement detailPs = conn.prepareStatement(LOAD_CLAIM_DETAILS_SQL)) {
            detailPs.setString(1, candidate.id());
            try (ResultSet rs = detailPs.executeQuery()) {
                if (!rs.next()) {
                    return null;
                }
                String rootExecutionId = rs.getString("root_execution_id");
                String workflowNodeId = rs.getString("workflow_node_id");
                long effectiveTimeoutMs = resolveWorkflowNodeTimeoutMs(
                        conn, rs.getLong("timeout_ms"), rootExecutionId, workflowNodeId);
                return new ClaimedExecution(
                        candidate.id(),
                        candidate.tenantId(),
                        candidate.definitionId(),
                        candidate.definitionKey(),
                        candidate.workerGroup(),
                        candidate.handlerName(),
                        candidate.attempt(),
                        nodeId,
                        leaseUntilMs,
                        rs.getString("params_snapshot"),
                        effectiveTimeoutMs,
                        rs.getInt("max_retries"),
                        rs.getLong("retry_backoff_ms"),
                        rs.getInt("failover_attempts"),
                        rs.getString("trace_parent"),
                        candidate.scheduledAt(),
                        nowMs,
                        parseTriggerSource(rs.getString("trigger_source")),
                        JdbcSupport.parseEnumOrDefault(
                                rs.getString("execution_kind"), ExecutionKind.class, candidate.executionKind()),
                        rs.getString("parent_execution_id"),
                        rootExecutionId,
                        JdbcSupport.getNullableInt(rs, "shard_index"),
                        JdbcSupport.getNullableInt(rs, "shard_total")
                );
            }
        }
    }

    private List<CandidateRow> fetchCandidates(String nodeId,
                                               String workerGroup,
                                               Collection<String> handlerNames,
                                               Set<String> excludedShardParents,
                                               long nowMs,
                                               int limit) {
        String placeholders = String.join(",", handlerNames.stream().map(ignored -> "?").toList());
        List<String> excludedParentList = capPrefilterIds(excludedShardParents);
        StringBuilder baseSql = new StringBuilder(
                "SELECT a.id, a.tenant_id, a.definition_id, a.definition_key, a.worker_group, a.handler_name, "
                        + "a.scheduled_at, a.attempt, a.version, a.execution_kind, a.parent_execution_id "
                        + "FROM ateng_job_execution_active a "
                        + "LEFT JOIN ateng_job_definition d ON d.id = a.definition_id "
                        + "WHERE a.status = 'PENDING' AND a.worker_group = ? AND a.scheduled_at <= ? "
                        + "AND (a.target_node_id IS NULL OR a.target_node_id = ?) "
                        + "AND a.handler_name IN (" + placeholders + ") "
                        + "AND a.execution_kind NOT IN ('BROADCAST_PARENT', 'SHARD_PARENT') "
                        + "AND (a.execution_kind IN ('BROADCAST_CHILD', 'SHARD_MAP', 'SHARD_TASK', 'SHARD_REDUCE') OR d.id IS NULL "
                        + "OR (d.overlapping_policy = 'CONCURRENT' AND (d.max_concurrency <= 0 OR d.running_count < d.max_concurrency)) "
                        + "OR (d.overlapping_policy <> 'CONCURRENT' AND d.running_count < 1)) ");
        if (!excludedParentList.isEmpty()) {
            String pPlaceholders = String.join(",", excludedParentList.stream().map(ignored -> "?").toList());
            baseSql.append("AND (a.execution_kind <> 'SHARD_TASK' OR a.parent_execution_id IS NULL OR a.parent_execution_id NOT IN (")
                    .append(pPlaceholders).append(")) ");
        }
        baseSql.append("ORDER BY a.scheduled_at ASC, a.id ASC");
        String sql = dialect.applyLimit(baseSql.toString());

        List<CandidateRow> result = new ArrayList<>();
        Connection conn = null;
        try {
            conn = connectionProvider.getConnection();
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                int i = 1;
                ps.setString(i++, workerGroup);
                ps.setLong(i++, nowMs);
                ps.setString(i++, nodeId);
                for (String handlerName : handlerNames) {
                    ps.setString(i++, handlerName);
                }
                for (String parentId : excludedParentList) {
                    ps.setString(i++, parentId);
                }
                ps.setInt(i, limit);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        result.add(new CandidateRow(
                                rs.getString("id"),
                                rs.getString("tenant_id"),
                                rs.getString("definition_id"),
                                rs.getString("definition_key"),
                                rs.getString("worker_group"),
                                rs.getString("handler_name"),
                                rs.getLong("scheduled_at"),
                                rs.getInt("attempt"),
                                rs.getLong("version"),
                                JdbcSupport.parseEnumOrDefault(
                                        rs.getString("execution_kind"), ExecutionKind.class, ExecutionKind.STANDARD),
                                rs.getString("parent_execution_id")
                        ));
                    }
                }
            }
            return result;
        } catch (SQLException e) {
            throw new AtengJobException("扫描待认领执行实例失败", e);
        } finally {
            connectionProvider.releaseConnection(conn);
        }
    }

    private ClaimedExecution tryClaimCandidate(CandidateRow candidate,
                                               String nodeId,
                                               long nowMs,
                                               long leaseUntilMs,
                                               Set<String> newlySaturatedOut) {
        Connection conn = null;
        try {
            conn = connectionProvider.getConnection();
            boolean prevAutoCommit = conn.getAutoCommit();
            conn.setAutoCommit(false);
            try {
                // 严格遵守父先子后锁序：非子执行先原子获取定义级 running_count 配额；SHARD_TASK 强校验 shard_max_concurrency
                if (!candidate.isQuotaExemptChild()) {
                    if (!JdbcDefinitionQuotaAndAlertSupport.tryAcquireSlot(conn, candidate.definitionId())) {
                        conn.rollback();
                        return null;
                    }
                } else if (candidate.isShardTask() && candidate.parentExecutionId() != null) {
                    int shardLimit = queryShardMaxConcurrency(conn, candidate.definitionId());
                    if (shardLimit > 0) {
                        JdbcDefinitionQuotaAndAlertSupport.lockDefinitionRow(conn, candidate.definitionId(), dialect);
                        shardLimit = queryShardMaxConcurrency(conn, candidate.definitionId());
                        if (shardLimit > 0) {
                            int running = queryRunningShardTasks(conn, candidate.parentExecutionId());
                            if (running >= shardLimit) {
                                newlySaturatedOut.add(candidate.parentExecutionId());
                                conn.rollback();
                                return null;
                            }
                        }
                    }
                }
                int updated;
                try (PreparedStatement ps = conn.prepareStatement(CLAIM_UPDATE_ACTIVE_SQL)) {
                    ps.setString(1, nodeId);
                    ps.setLong(2, leaseUntilMs);
                    ps.setString(3, candidate.id());
                    ps.setLong(4, candidate.version());
                    updated = ps.executeUpdate();
                }
                if (updated != 1) {
                    conn.rollback();
                    return null;
                }

                try (PreparedStatement coldPs = conn.prepareStatement(CLAIM_UPDATE_COLD_SQL)) {
                    coldPs.setLong(1, nowMs);
                    coldPs.setString(2, nodeId);
                    coldPs.setLong(3, nowMs);
                    coldPs.setString(4, candidate.id());
                    coldPs.executeUpdate();
                }

                ClaimedExecution claimed;
                try (PreparedStatement detailPs = conn.prepareStatement(LOAD_CLAIM_DETAILS_SQL)) {
                    detailPs.setString(1, candidate.id());
                    try (ResultSet rs = detailPs.executeQuery()) {
                        if (!rs.next()) {
                            conn.rollback();
                            return null;
                        }
                        String rootExecutionId = rs.getString("root_execution_id");
                        String workflowNodeId = rs.getString("workflow_node_id");
                        long effectiveTimeoutMs = resolveWorkflowNodeTimeoutMs(
                                conn, rs.getLong("timeout_ms"), rootExecutionId, workflowNodeId);
                        claimed = new ClaimedExecution(
                                candidate.id(),
                                candidate.tenantId(),
                                candidate.definitionId(),
                                candidate.definitionKey(),
                                candidate.workerGroup(),
                                candidate.handlerName(),
                                candidate.attempt(),
                                nodeId,
                                leaseUntilMs,
                                rs.getString("params_snapshot"),
                                effectiveTimeoutMs,
                                rs.getInt("max_retries"),
                                rs.getLong("retry_backoff_ms"),
                                rs.getInt("failover_attempts"),
                                rs.getString("trace_parent"),
                                candidate.scheduledAt(),
                                nowMs,
                                parseTriggerSource(rs.getString("trigger_source")),
                                JdbcSupport.parseEnumOrDefault(
                                        rs.getString("execution_kind"), ExecutionKind.class, candidate.executionKind()),
                                rs.getString("parent_execution_id"),
                                rootExecutionId,
                                JdbcSupport.getNullableInt(rs, "shard_index"),
                                JdbcSupport.getNullableInt(rs, "shard_total")
                        );
                    }
                }
                conn.commit();
                return claimed;
            } catch (SQLException e) {
                JdbcSupport.rollbackQuietly(conn);
                throw new AtengJobException("认领执行实例失败: " + candidate.id(), e);
            } catch (RuntimeException e) {
                JdbcSupport.rollbackQuietly(conn);
                throw e;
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
    public HeartbeatResponse heartbeat(HeartbeatRequest request) {
        if (request == null || request.activeLeases() == null || request.activeLeases().isEmpty()) {
            return HeartbeatResponse.empty();
        }
        // 按 executionId 固定加锁顺序，消除多节点/多线程并发批量心跳时的 AB-BA 死锁风险
        List<HeartbeatRequest.ExecutionLeaseRef> orderedLeases = new ArrayList<>(request.activeLeases());
        orderedLeases.sort((a, b) -> {
            String left = a.executionId() == null ? "" : a.executionId();
            String right = b.executionId() == null ? "" : b.executionId();
            return left.compareTo(right);
        });
        Set<String> cancelledIds = new HashSet<>();
        Set<String> lostLeaseIds = new HashSet<>();
        Connection conn = null;
        try {
            conn = connectionProvider.getConnection();
            boolean prevAutoCommit = conn.getAutoCommit();
            conn.setAutoCommit(false);
            try {
                for (HeartbeatRequest.ExecutionLeaseRef ref : orderedLeases) {
                    int renewed;
                    boolean enforceUnexpired = request.heartbeatAt() > 0L;
                    String renewSql = enforceUnexpired ? HEARTBEAT_RENEW_IF_UNEXPIRED_SQL : HEARTBEAT_RENEW_SQL;
                    try (PreparedStatement ps = conn.prepareStatement(renewSql)) {
                        ps.setLong(1, request.renewUntil());
                        ps.setString(2, ref.executionId());
                        ps.setString(3, request.nodeId());
                        ps.setInt(4, ref.attempt());
                        if (enforceUnexpired) {
                            ps.setLong(5, request.heartbeatAt());
                        }
                        renewed = ps.executeUpdate();
                    }
                    if (renewed != 1) {
                        lostLeaseIds.add(ref.executionId());
                        continue;
                    }
                    try (PreparedStatement ps = conn.prepareStatement(HEARTBEAT_CHECK_CANCEL_SQL)) {
                        ps.setString(1, ref.executionId());
                        ps.setString(2, request.nodeId());
                        ps.setInt(3, ref.attempt());
                        try (ResultSet rs = ps.executeQuery()) {
                            if (rs.next() && rs.getInt("cancel_requested") == 1) {
                                cancelledIds.add(ref.executionId());
                            }
                        }
                    }
                }
                conn.commit();
                return new HeartbeatResponse(cancelledIds, lostLeaseIds);
            } catch (SQLException e) {
                JdbcSupport.rollbackQuietly(conn);
                throw new AtengJobException("续期租约心跳失败", e);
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
    public void appendLogs(List<ExecutionLogEntry> entries) {
        logStore.appendBatch(entries);
    }

    @Override
    public boolean complete(ExecutionCompletion completion) {
        return completeWithEvents(completion).settled();
    }

    @Override
    public CompleteResult completeWithEvents(ExecutionCompletion completion) {
        Objects.requireNonNull(completion, "completion 不能为空");
        return executeWithTransientRetry(() -> doCompleteWithEvents(completion));
    }

    private CompleteResult doCompleteWithEvents(ExecutionCompletion completion) {
        // 落盘前校验受控结构化输出上限与 JSON 合法性（零锁前快失败，绝不写入超限或截断残缺 JSON）
        String normalizedOutput = JobInputValidator.validateOutputJson(
                jsonCodec, completion.outputJson(), maxOutputBytes);
        String definitionId = findActiveDefinitionId(completion.executionId());
        if (definitionId == null) {
            return CompleteResult.notSettled();
        }
        Connection conn = null;
        int prevIsolation = Connection.TRANSACTION_NONE;
        boolean switchedIsolation = false;
        try {
            conn = connectionProvider.getConnection();
            prevIsolation = conn.getTransactionIsolation();
            if (dialect.claimStrategy() == SqlDialect.ClaimStrategy.MYSQL_SKIP_LOCKED
                    && prevIsolation != Connection.TRANSACTION_READ_COMMITTED) {
                // MySQL/MariaDB 终态结算短事务切至 READ COMMITTED，消除 InnoDB 二级索引间隙锁与并发 SKIP LOCKED 的死锁
                conn.setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
                switchedIsolation = true;
            }
            boolean prevAutoCommit = conn.getAutoCommit();
            conn.setAutoCommit(false);
            try {
                // 严格遵守锁序：definition -> active -> cold
                JdbcDefinitionQuotaAndAlertSupport.lockDefinitionRow(conn, definitionId, dialect);

                // 先以 (id, lease_owner, attempt) 条件删除热表，确保失权僵尸节点无法覆写冷表或扣减槽位
                int deleted;
                try (PreparedStatement deletePs = conn.prepareStatement(COMPLETE_DELETE_ACTIVE_SQL)) {
                    deletePs.setString(1, completion.executionId());
                    deletePs.setString(2, completion.leaseOwner());
                    deletePs.setInt(3, completion.attempt());
                    deleted = deletePs.executeUpdate();
                }
                if (deleted != 1) {
                    conn.rollback();
                    return CompleteResult.notSettled();
                }

                try (PreparedStatement coldPs = conn.prepareStatement(COMPLETE_UPDATE_COLD_SQL)) {
                    coldPs.setString(1, completion.terminalStatus().name());
                    coldPs.setLong(2, completion.finishedAt());
                    JdbcSupport.setNullableString(coldPs, 3, completion.resultSummary());
                    JdbcSupport.setNullableClob(coldPs, 4, normalizedOutput, dialect.clobSqlType());
                    JdbcSupport.setNullableString(coldPs, 5, completion.errorCode());
                    JdbcSupport.setNullableString(coldPs, 6, completion.errorMessage());
                    JdbcSupport.setNullableClob(coldPs, 7, completion.errorStack(), dialect.clobSqlType());
                    coldPs.setLong(8, completion.finishedAt());
                    coldPs.setString(9, completion.executionId());
                    coldPs.executeUpdate();
                }

                JdbcBroadcastSupport.ExecutionKindRef kindRef = JdbcBroadcastSupport.loadExecutionKindAndParent(
                        conn, completion.executionId());
                List<ExecutionEvent> followUpEvents = new ArrayList<>(2);
                Set<String> wakeupGroups = new LinkedHashSet<>();
                String affectedWorkflowRunId = null;
                if (kindRef.isBroadcastChild()) {
                    // 广播子执行不扣减父级槽位且绝不单独触发告警；全部子终态后原子收口父实例、聚合告警并激活排队广播
                    JdbcBroadcastSupport.SettlementOutcome settlement =
                            JdbcBroadcastSupport.trySettleParentIfAllChildrenTerminal(
                                    conn, kindRef.parentExecutionId(), completion.finishedAt(),
                                    idGenerator, dialect, jsonCodec, scheduleCalculator);
                    followUpEvents.addAll(settlement.events());
                    wakeupGroups.addAll(settlement.wakeupWorkerGroups());
                    if (settlement.settled()) {
                        affectedWorkflowRunId = resolveWorkflowRunIdForExecution(conn, kindRef.parentExecutionId());
                    }
                } else if (kindRef.isShardingSubExecution()) {
                    // 动态切片三阶段子执行不扣减父级槽位、不发子级告警；由状态机推进 SHARD_REDUCE、快速止损或收口父汇总
                    JdbcShardingSupport.SettlementOutcome settlement =
                            JdbcShardingSupport.onSubExecutionTerminal(
                                    conn, kindRef.executionKind(), kindRef.parentExecutionId(),
                                    completion.terminalStatus(), normalizedOutput, completion.finishedAt(),
                                    idGenerator, dialect, jsonCodec, scheduleCalculator);
                    followUpEvents.addAll(settlement.events());
                    wakeupGroups.addAll(settlement.wakeupWorkerGroups());
                    if (settlement.settled()) {
                        affectedWorkflowRunId = resolveWorkflowRunIdForExecution(conn, kindRef.parentExecutionId());
                    }
                } else {
                    JdbcDefinitionQuotaAndAlertSupport.decrementRunningCount(conn, definitionId);
                    // 作为工作流节点（WORKFLOW_NODE）派发的子执行默认不累加底层 JobDefinition 告警，改由所属 WorkflowDefinition 统一聚合告警
                    if (!kindRef.isWorkflowNode()) {
                        JdbcDefinitionQuotaAndAlertSupport.evaluateTerminalAlert(
                                conn,
                                new JdbcDefinitionQuotaAndAlertSupport.ExecutionAlertContext(
                                        definitionId,
                                        completion.executionId(),
                                        completion.attempt(),
                                        completion.terminalStatus(),
                                        completion.finishedAt(),
                                        completion.errorCode(),
                                        completion.errorMessage()
                                ),
                                dialect
                        ).ifPresent(followUpEvents::add);
                    }

                    // 仅对 SCHEDULED 来源且 next_fire_at 为空的 FIXED_DELAY 定义按 finishedAt + delayMs 原子回填
                    JdbcFixedDelaySupport.rearmIfNeeded(
                            conn, scheduleCalculator, jsonCodec, completion.executionId(), completion.finishedAt());

                    // 释放槽位后若同定义存在排队等待的到期 BROADCAST_PARENT / SHARD_PARENT，同事务立即接力激活
                    JdbcBroadcastSupport.ActivationBatch activated =
                            JdbcBroadcastSupport.activateDuePendingParentsForDefinition(
                                    conn, definitionId, completion.finishedAt(),
                                    idGenerator, dialect, jsonCodec, scheduleCalculator);
                    followUpEvents.addAll(activated.events());
                    wakeupGroups.addAll(activated.wakeupWorkerGroups());
                    JdbcShardingSupport.ActivationBatch shardingActivated =
                            JdbcShardingSupport.activateDuePendingParentsForDefinition(
                                    conn, definitionId, completion.finishedAt(), idGenerator, dialect, jsonCodec, scheduleCalculator);
                    wakeupGroups.addAll(shardingActivated.wakeupWorkerGroups());
                    if (kindRef.isWorkflowNode() && kindRef.rootExecutionId() != null) {
                        affectedWorkflowRunId = kindRef.rootExecutionId();
                    }
                }
                conn.commit();
                return CompleteResult.accepted(followUpEvents, wakeupGroups, affectedWorkflowRunId);
            } catch (SQLException e) {
                JdbcSupport.rollbackQuietly(conn);
                throw new AtengJobException("结算执行终态失败: " + completion.executionId(), e);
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

    @Override
    public boolean retry(ExecutionRetryRequest request) {
        Objects.requireNonNull(request, "request 不能为空");
        return executeWithTransientRetry(() -> doRetry(request));
    }

    private boolean doRetry(ExecutionRetryRequest request) {
        String definitionId = findActiveDefinitionId(request.executionId());
        if (definitionId == null) {
            return false;
        }
        Connection conn = null;
        try {
            conn = connectionProvider.getConnection();
            boolean prevAutoCommit = conn.getAutoCommit();
            conn.setAutoCommit(false);
            try {
                // 严格遵守锁序：definition -> active -> cold，中间重试绝不触发告警
                JdbcDefinitionQuotaAndAlertSupport.lockDefinitionRow(conn, definitionId, dialect);

                int updated;
                try (PreparedStatement activePs = conn.prepareStatement(RETRY_UPDATE_ACTIVE_SQL)) {
                    activePs.setLong(1, request.nextScheduledAt());
                    activePs.setString(2, request.executionId());
                    activePs.setString(3, request.leaseOwner());
                    activePs.setInt(4, request.attempt());
                    updated = activePs.executeUpdate();
                }
                if (updated != 1) {
                    conn.rollback();
                    return false;
                }
                try (PreparedStatement coldPs = conn.prepareStatement(RETRY_UPDATE_COLD_SQL)) {
                    coldPs.setLong(1, request.nextScheduledAt());
                    JdbcSupport.setNullableString(coldPs, 2, request.errorCode());
                    JdbcSupport.setNullableString(coldPs, 3, request.errorMessage());
                    JdbcSupport.setNullableClob(coldPs, 4, request.errorStack(), dialect.clobSqlType());
                    coldPs.setLong(5, request.failedAt());
                    coldPs.setString(6, request.executionId());
                    coldPs.executeUpdate();
                }
                JdbcBroadcastSupport.ExecutionKindRef kindRef = JdbcBroadcastSupport.loadExecutionKindAndParent(
                        conn, request.executionId());
                if (!kindRef.isQuotaExemptChild()) {
                    JdbcDefinitionQuotaAndAlertSupport.decrementRunningCount(conn, definitionId);
                }
                conn.commit();
                return true;
            } catch (SQLException e) {
                JdbcSupport.rollbackQuietly(conn);
                throw new AtengJobException("回拨执行重试状态失败: " + request.executionId(), e);
            } catch (RuntimeException e) {
                JdbcSupport.rollbackQuietly(conn);
                throw e;
            } finally {
                JdbcSupport.restoreAutoCommit(conn, prevAutoCommit);
            }
        } catch (SQLException e) {
            throw new AtengJobException("获取数据库连接失败", e);
        } finally {
            connectionProvider.releaseConnection(conn);
        }
    }

    private String findActiveDefinitionId(String executionId) {
        Connection conn = null;
        try {
            conn = connectionProvider.getConnection();
            try (PreparedStatement ps = conn.prepareStatement(SELECT_ACTIVE_DEF_ID_SQL)) {
                ps.setString(1, executionId);
                try (ResultSet rs = ps.executeQuery()) {
                    return rs.next() ? rs.getString("definition_id") : null;
                }
            }
        } catch (SQLException e) {
            throw new AtengJobException("查询活跃任务所属定义失败: " + executionId, e);
        } finally {
            connectionProvider.releaseConnection(conn);
        }
    }

    @Override
    public void registerNodeHeartbeat(WorkerNodeHeartbeat heartbeat) {
        Objects.requireNonNull(heartbeat, "heartbeat 不能为空");
        String handlersJson = jsonCodec.toJson(heartbeat.registeredHandlers());
        Connection conn = null;
        try {
            conn = connectionProvider.getConnection();
            boolean prevAutoCommit = conn.getAutoCommit();
            conn.setAutoCommit(false);
            try {
                if (updateNode(conn, heartbeat, handlersJson) == 0) {
                    try (PreparedStatement insertPs = conn.prepareStatement(INSERT_NODE_SQL)) {
                        long effectiveStartedAt = heartbeat.startedAt() > 0
                                ? heartbeat.startedAt()
                                : heartbeat.lastHeartbeatAt();
                        insertPs.setString(1, heartbeat.nodeId());
                        insertPs.setString(2, heartbeat.workerGroup());
                        JdbcSupport.setNullableString(insertPs, 3, heartbeat.hostName());
                        JdbcSupport.setNullableString(insertPs, 4, heartbeat.ipAddress());
                        insertPs.setInt(5, heartbeat.rolesMask());
                        JdbcSupport.setNullableClob(insertPs, 6, handlersJson, dialect.clobSqlType());
                        insertPs.setInt(7, heartbeat.maxConcurrency());
                        insertPs.setInt(8, heartbeat.activeCount());
                        insertPs.setLong(9, effectiveStartedAt);
                        insertPs.setLong(10, heartbeat.lastHeartbeatAt());
                        insertPs.setString(11, heartbeat.transportMode().name());
                        JdbcSupport.setNullableClob(insertPs, 12, heartbeat.runtimeMetadata(), dialect.clobSqlType());
                        insertPs.executeUpdate();
                    } catch (SQLException e) {
                        if (!dialect.isUniqueConstraintViolation(e)) {
                            throw e;
                        }
                        conn.rollback();
                        updateNode(conn, heartbeat, handlersJson);
                    }
                }
                conn.commit();
            } catch (SQLException e) {
                JdbcSupport.rollbackQuietly(conn);
                throw new AtengJobException("登记 WorkerNode 心跳失败: " + heartbeat.nodeId(), e);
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
    public void deregisterNode(String nodeId, long offlineAtMs) {
        deregisterNode(nodeId, offlineAtMs, false);
    }

    @Override
    public void deregisterNode(String nodeId, long offlineAtMs, boolean removeRecord) {
        if (nodeId == null || nodeId.isBlank()) {
            return;
        }
        Connection conn = null;
        try {
            conn = connectionProvider.getConnection();
            boolean prevAutoCommit = conn.getAutoCommit();
            conn.setAutoCommit(false);
            try {
                if (removeRecord) {
                    try (PreparedStatement ps = conn.prepareStatement(DELETE_NODE_ON_DEREGISTER_SQL)) {
                        ps.setString(1, nodeId);
                        ps.setLong(2, offlineAtMs);
                        ps.executeUpdate();
                    }
                } else {
                    try (PreparedStatement ps = conn.prepareStatement(DEREGISTER_NODE_SQL)) {
                        ps.setLong(1, offlineAtMs);
                        ps.setString(2, nodeId);
                        ps.setLong(3, offlineAtMs);
                        ps.executeUpdate();
                    }
                }
                conn.commit();
            } catch (SQLException e) {
                JdbcSupport.rollbackQuietly(conn);
                throw new AtengJobException("主动注销 WorkerNode 离线状态失败: " + nodeId, e);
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
    public ShardDispatchResult dispatchShards(ShardDispatchRequest request) {
        Objects.requireNonNull(request, "request 不能为空");
        return executeWithTransientRetry(() -> doDispatchShards(request));
    }

    private String findActiveShardMapDefinitionId(String mapExecutionId, String parentExecutionId) {
        Connection conn = null;
        try {
            conn = connectionProvider.getConnection();
            try (PreparedStatement ps = conn.prepareStatement(SELECT_ACTIVE_SHARD_MAP_DEF_ID_SQL)) {
                ps.setString(1, mapExecutionId);
                ps.setString(2, parentExecutionId);
                try (ResultSet rs = ps.executeQuery()) {
                    return rs.next() ? rs.getString("definition_id") : null;
                }
            }
        } catch (SQLException e) {
            throw new AtengJobException("查询活跃 SHARD_MAP 所属定义失败: " + mapExecutionId, e);
        } finally {
            connectionProvider.releaseConnection(conn);
        }
    }

    private ShardDispatchResult doDispatchShards(ShardDispatchRequest request) {
        String definitionId = findActiveShardMapDefinitionId(request.mapExecutionId(), request.parentExecutionId());
        if (definitionId == null) {
            return ShardDispatchResult.rejected();
        }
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
                // 严格遵守单向锁序：definition -> active -> cold
                JdbcDefinitionQuotaAndAlertSupport.lockDefinitionRow(conn, definitionId, dialect);
                ShardDispatchResult result = JdbcShardingSupport.dispatchShards(conn, request, idGenerator, dialect);
                conn.commit();
                return result;
            } catch (SQLException e) {
                JdbcSupport.rollbackQuietly(conn);
                throw new AtengJobException("批量幂等落盘动态分片失败: parentExecutionId=" + request.parentExecutionId(), e);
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

    @Override
    public ShardResultPage queryShardResults(String parentExecutionId, int afterShardIndex, int limit) {
        Connection conn = null;
        try {
            conn = connectionProvider.getConnection();
            return JdbcShardingSupport.queryShardResults(conn, parentExecutionId, afterShardIndex, limit, dialect);
        } catch (SQLException e) {
            throw new AtengJobException("游标分页查询分片结果失败: parentExecutionId=" + parentExecutionId, e);
        } finally {
            connectionProvider.releaseConnection(conn);
        }
    }

    @Override
    public ShardSummaryStats getShardSummary(String parentExecutionId) {
        Connection conn = null;
        try {
            conn = connectionProvider.getConnection();
            return JdbcShardingSupport.getShardSummary(conn, parentExecutionId);
        } catch (SQLException e) {
            throw new AtengJobException("查询分片状态聚合统计失败: parentExecutionId=" + parentExecutionId, e);
        } finally {
            connectionProvider.releaseConnection(conn);
        }
    }

    private int updateNode(Connection conn, WorkerNodeHeartbeat heartbeat, String handlersJson) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(UPDATE_NODE_SQL)) {
            ps.setString(1, heartbeat.workerGroup());
            JdbcSupport.setNullableString(ps, 2, heartbeat.hostName());
            JdbcSupport.setNullableString(ps, 3, heartbeat.ipAddress());
            ps.setInt(4, heartbeat.rolesMask());
            JdbcSupport.setNullableClob(ps, 5, handlersJson, dialect.clobSqlType());
            ps.setInt(6, heartbeat.maxConcurrency());
            ps.setInt(7, heartbeat.activeCount());
            ps.setLong(8, heartbeat.startedAt());
            ps.setLong(9, heartbeat.startedAt());
            ps.setLong(10, heartbeat.lastHeartbeatAt());
            ps.setLong(11, heartbeat.lastHeartbeatAt());
            ps.setString(12, heartbeat.transportMode().name());
            JdbcSupport.setNullableClob(ps, 13, heartbeat.runtimeMetadata(), dialect.clobSqlType());
            ps.setString(14, heartbeat.nodeId());
            return ps.executeUpdate();
        }
    }

    private long resolveWorkflowNodeTimeoutMs(Connection conn,
                                              long definitionTimeoutMs,
                                              String rootExecutionId,
                                              String workflowNodeId) throws SQLException {
        if (workflowNodeId == null || workflowNodeId.isBlank()
                || rootExecutionId == null || rootExecutionId.isBlank()) {
            return definitionTimeoutMs;
        }
        String dagJson = null;
        try (PreparedStatement ps = conn.prepareStatement(SELECT_WORKFLOW_RUN_DAG_SNAPSHOT_SQL)) {
            ps.setString(1, rootExecutionId);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    dagJson = rs.getString(1);
                }
            }
        }
        if (dagJson == null || dagJson.isBlank()) {
            return definitionTimeoutMs;
        }
        try {
            Object parsed = jsonCodec.fromJson(dagJson, Object.class);
            if (!(parsed instanceof Map<?, ?> root) || !(root.get("nodes") instanceof List<?> rawNodes)) {
                return definitionTimeoutMs;
            }
            for (Object item : rawNodes) {
                if (!(item instanceof Map<?, ?> nodeMap)) {
                    continue;
                }
                if (workflowNodeId.equals(nodeMap.get("id"))) {
                    Object rawTimeout = nodeMap.get("timeoutMs");
                    if (rawTimeout instanceof Number num) {
                        return Math.max(0L, num.longValue());
                    }
                    return definitionTimeoutMs;
                }
            }
        } catch (RuntimeException ignored) {
            // 快照解析异常时安全回退定义级超时，绝不阻断任务认领
        }
        return definitionTimeoutMs;
    }

    private static String resolveWorkflowRunIdForExecution(Connection conn, String executionId) throws SQLException {
        if (executionId == null || executionId.isBlank()) {
            return null;
        }
        try (PreparedStatement ps = conn.prepareStatement(SELECT_WORKFLOW_REF_BY_EXEC_ID_SQL)) {
            ps.setString(1, executionId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return null;
                }
                String workflowNodeId = rs.getString("workflow_node_id");
                if (workflowNodeId == null || workflowNodeId.isBlank()) {
                    return null;
                }
                return rs.getString("root_execution_id");
            }
        }
    }

    private static TriggerSource parseTriggerSource(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return TriggerSource.valueOf(raw.trim());
        } catch (IllegalArgumentException ignored) {
            return null;
        }
    }

    private record CandidateRow(
            String id,
            String tenantId,
            String definitionId,
            String definitionKey,
            String workerGroup,
            String handlerName,
            long scheduledAt,
            int attempt,
            long version,
            ExecutionKind executionKind,
            String parentExecutionId
    ) {
        boolean isQuotaExemptChild() {
            return executionKind != null && executionKind.isQuotaExemptChild();
        }

        boolean isShardTask() {
            return executionKind == ExecutionKind.SHARD_TASK;
        }
    }
}
