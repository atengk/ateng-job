package io.github.atengk.job.storage.jdbc.repository;

import io.github.atengk.job.core.exception.AtengJobException;
import io.github.atengk.job.core.model.WorkerNodeInfo;
import io.github.atengk.job.core.model.WorkerNodeOfflineReason;
import io.github.atengk.job.core.model.WorkerNodeStatus;
import io.github.atengk.job.core.model.WorkerTransportMode;
import io.github.atengk.job.core.spi.ConnectionProvider;
import io.github.atengk.job.core.spi.DefaultJobJsonCodec;
import io.github.atengk.job.core.spi.JobJsonCodec;
import io.github.atengk.job.core.store.WorkerNodeStore;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * 基于标准 JDBC 的 {@link WorkerNodeStore} 实现。
 *
 * @author Ateng
 * @since 2026-12-27
 */
public final class JdbcWorkerNodeStore implements WorkerNodeStore {

    private static final String MARK_OFFLINE_SQL = """
            UPDATE ateng_job_worker_node
            SET status = 'OFFLINE', offline_reason = 'HEARTBEAT_TIMEOUT', active_count = 0
            WHERE status = 'ONLINE' AND last_heartbeat_at < ?
            """;

    private static final String SELECT_BY_ID_SQL = """
            SELECT node_id, worker_group, host_name, ip_address, roles_mask,
                   registered_handlers, max_concurrency, active_count, status, started_at, last_heartbeat_at,
                   transport_mode, offline_reason, runtime_metadata
            FROM ateng_job_worker_node
            WHERE node_id = ?
            """;

    private static final String SELECT_ALL_SQL = """
            SELECT node_id, worker_group, host_name, ip_address, roles_mask,
                   registered_handlers, max_concurrency, active_count, status, started_at, last_heartbeat_at,
                   transport_mode, offline_reason, runtime_metadata
            FROM ateng_job_worker_node
            ORDER BY CASE WHEN status = 'ONLINE' THEN 0 ELSE 1 END ASC, last_heartbeat_at DESC, node_id ASC
            """;

    private static final String DELETE_OFFLINE_BY_ID_SQL = """
            DELETE FROM ateng_job_worker_node
            WHERE node_id = ? AND status = 'OFFLINE'
            """;

    private final ConnectionProvider connectionProvider;
    private final JobJsonCodec jsonCodec;

    public JdbcWorkerNodeStore(ConnectionProvider connectionProvider) {
        this(connectionProvider, new DefaultJobJsonCodec());
    }

    public JdbcWorkerNodeStore(ConnectionProvider connectionProvider, JobJsonCodec jsonCodec) {
        this.connectionProvider = Objects.requireNonNull(connectionProvider, "connectionProvider 不能为空");
        this.jsonCodec = Objects.requireNonNull(jsonCodec, "jsonCodec 不能为空");
    }

    @Override
    public int markOfflineBefore(long cutoffTimestampMs) {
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
            try (PreparedStatement ps = conn.prepareStatement(MARK_OFFLINE_SQL)) {
                ps.setLong(1, cutoffTimestampMs);
                int updated = ps.executeUpdate();
                if (!externalTx) {
                    conn.commit();
                }
                return updated;
            } catch (SQLException e) {
                if (!externalTx) {
                    JdbcSupport.rollbackQuietly(conn);
                }
                throw new AtengJobException("标记离线 WorkerNode 失败: cutoff=" + cutoffTimestampMs, e);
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
    public Optional<WorkerNodeInfo> findByNodeId(String nodeId) {
        if (nodeId == null || nodeId.isBlank()) {
            return Optional.empty();
        }
        Connection conn = null;
        try {
            conn = connectionProvider.getConnection();
            try (PreparedStatement ps = conn.prepareStatement(SELECT_BY_ID_SQL)) {
                ps.setString(1, nodeId);
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) {
                        return Optional.empty();
                    }
                    return Optional.of(mapNode(rs));
                }
            }
        } catch (SQLException e) {
            throw new AtengJobException("查询 WorkerNode 失败: " + nodeId, e);
        } finally {
            connectionProvider.releaseConnection(conn);
        }
    }

    @Override
    public List<WorkerNodeInfo> findAll() {
        List<WorkerNodeInfo> result = new ArrayList<>();
        Connection conn = null;
        try {
            conn = connectionProvider.getConnection();
            try (PreparedStatement ps = conn.prepareStatement(SELECT_ALL_SQL);
                 ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    result.add(mapNode(rs));
                }
            }
            return result;
        } catch (SQLException e) {
            throw new AtengJobException("查询全部 WorkerNode 失败", e);
        } finally {
            connectionProvider.releaseConnection(conn);
        }
    }

    @Override
    public boolean deleteOfflineByNodeId(String nodeId) {
        if (nodeId == null || nodeId.isBlank()) {
            return false;
        }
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
            try (PreparedStatement ps = conn.prepareStatement(DELETE_OFFLINE_BY_ID_SQL)) {
                ps.setString(1, nodeId);
                int deleted = ps.executeUpdate();
                if (!externalTx) {
                    conn.commit();
                }
                return deleted > 0;
            } catch (SQLException e) {
                if (!externalTx) {
                    JdbcSupport.rollbackQuietly(conn);
                }
                throw new AtengJobException("删除离线 WorkerNode 失败: " + nodeId, e);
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
    public int deleteOfflineNodes(String workerGroup, Set<String> allowedWorkerGroups) {
        Set<String> allowed = allowedWorkerGroups == null ? Set.of() : allowedWorkerGroups;
        StringBuilder sql = new StringBuilder("DELETE FROM ateng_job_worker_node WHERE status = 'OFFLINE'");
        List<Object> params = new ArrayList<>();
        if (workerGroup != null && !workerGroup.isBlank()) {
            sql.append(" AND worker_group = ?");
            params.add(workerGroup);
        }
        if (!allowed.isEmpty()) {
            JdbcSupport.appendInClause(sql, "worker_group", allowed, params);
        }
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
            try (PreparedStatement ps = conn.prepareStatement(sql.toString())) {
                JdbcSupport.bindParams(ps, params);
                int deleted = ps.executeUpdate();
                if (!externalTx) {
                    conn.commit();
                }
                return deleted;
            } catch (SQLException e) {
                if (!externalTx) {
                    JdbcSupport.rollbackQuietly(conn);
                }
                throw new AtengJobException("批量清理离线 WorkerNode 失败", e);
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

    private WorkerNodeInfo mapNode(ResultSet rs) throws SQLException {
        return new WorkerNodeInfo(
                rs.getString("node_id"),
                rs.getString("worker_group"),
                rs.getString("host_name"),
                rs.getString("ip_address"),
                rs.getInt("roles_mask"),
                parseHandlers(rs.getString("registered_handlers")),
                rs.getInt("max_concurrency"),
                rs.getInt("active_count"),
                WorkerNodeStatus.valueOf(rs.getString("status")),
                rs.getLong("started_at"),
                rs.getLong("last_heartbeat_at"),
                JdbcSupport.parseEnumOrDefault(
                        rs.getString("transport_mode"), WorkerTransportMode.class, WorkerTransportMode.DIRECT_JDBC),
                parseOfflineReason(rs.getString("offline_reason")),
                rs.getString("runtime_metadata")
        );
    }

    private static WorkerNodeOfflineReason parseOfflineReason(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return WorkerNodeOfflineReason.valueOf(raw.trim());
        } catch (IllegalArgumentException ignored) {
            return null;
        }
    }

    private List<String> parseHandlers(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        List<?> raw = jsonCodec.fromJson(json, List.class);
        if (raw == null || raw.isEmpty()) {
            return List.of();
        }
        List<String> handlers = new ArrayList<>(raw.size());
        for (Object item : raw) {
            if (item != null) {
                handlers.add(String.valueOf(item));
            }
        }
        return List.copyOf(handlers);
    }
}
