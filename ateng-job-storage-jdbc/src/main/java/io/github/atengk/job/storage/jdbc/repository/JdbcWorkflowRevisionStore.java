package io.github.atengk.job.storage.jdbc.repository;

import io.github.atengk.job.core.exception.AtengJobException;
import io.github.atengk.job.core.model.PageResult;
import io.github.atengk.job.core.model.WorkflowDefinition;
import io.github.atengk.job.core.model.WorkflowRevision;
import io.github.atengk.job.core.model.WorkflowRevisionDraft;
import io.github.atengk.job.core.model.WorkflowRevisionQuery;
import io.github.atengk.job.core.spi.ConnectionProvider;
import io.github.atengk.job.core.store.WorkflowRevisionStore;
import io.github.atengk.job.storage.jdbc.dialect.DialectDetector;
import io.github.atengk.job.storage.jdbc.dialect.SqlDialect;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * 基于标准 JDBC 的 {@link WorkflowRevisionStore} 实现，兼容全部 9 套内置与 ANSI 方言。
 *
 * @author Ateng
 * @since 2026-12-30
 */
public final class JdbcWorkflowRevisionStore implements WorkflowRevisionStore {

    private static final String SELECT_BY_ID_SQL = "SELECT " + JdbcWorkflowRevisionSupport.SELECT_COLUMNS
            + " FROM ateng_job_workflow_revision WHERE id = ?";

    private static final String SELECT_BY_WF_AND_REV_NO_SQL = "SELECT " + JdbcWorkflowRevisionSupport.SELECT_COLUMNS
            + " FROM ateng_job_workflow_revision WHERE workflow_id = ? AND revision_no = ?";

    private static final String SELECT_LATEST_BASE_SQL = "SELECT " + JdbcWorkflowRevisionSupport.SELECT_COLUMNS
            + " FROM ateng_job_workflow_revision WHERE workflow_id = ? ORDER BY revision_no DESC";

    private static final String SELECT_ALL_BY_WF_SQL = "SELECT " + JdbcWorkflowRevisionSupport.SELECT_COLUMNS
            + " FROM ateng_job_workflow_revision WHERE workflow_id = ? ORDER BY revision_no ASC";

    private final ConnectionProvider connectionProvider;
    private final SqlDialect dialect;
    private final String selectLatestSql;

    public JdbcWorkflowRevisionStore(ConnectionProvider connectionProvider) {
        this(connectionProvider, DialectDetector.detect(connectionProvider));
    }

    public JdbcWorkflowRevisionStore(ConnectionProvider connectionProvider, SqlDialect dialect) {
        this.connectionProvider = Objects.requireNonNull(connectionProvider, "connectionProvider 不能为空");
        this.dialect = Objects.requireNonNull(dialect, "dialect 不能为空");
        this.selectLatestSql = this.dialect.applyLimit(SELECT_LATEST_BASE_SQL);
    }

    @Override
    public WorkflowRevision appendNext(WorkflowDefinition workflow, WorkflowRevisionDraft draft) {
        Objects.requireNonNull(workflow, "workflow 不能为空");
        Objects.requireNonNull(draft, "draft 不能为空");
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
            try {
                WorkflowRevision inserted = JdbcWorkflowRevisionSupport.insertNextRevision(
                        conn, workflow.tenantId(), workflow.id(), workflow.workflowKey(), draft, dialect);
                if (!externalTx) {
                    conn.commit();
                }
                return inserted;
            } catch (SQLException e) {
                if (!externalTx) {
                    JdbcSupport.rollbackQuietly(conn);
                }
                throw new AtengJobException("写入 WorkflowRevision 失败: " + workflow.workflowKey(), e);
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
    public PageResult<WorkflowRevision> query(WorkflowRevisionQuery query) {
        Objects.requireNonNull(query, "query 不能为空");
        StringBuilder where = new StringBuilder(
                " WHERE tenant_id = ? AND workflow_id = ? AND workflow_key = ?");
        List<Object> params = new ArrayList<>(4);
        params.add(query.tenantId());
        params.add(query.workflowId());
        params.add(query.workflowKey());
        if (query.action() != null) {
            where.append(" AND action = ?");
            params.add(query.action().name());
        }

        String countSql = "SELECT COUNT(*) FROM ateng_job_workflow_revision" + where;
        String selectSql = dialect.applyPage(
                "SELECT " + JdbcWorkflowRevisionSupport.SELECT_COLUMNS
                        + " FROM ateng_job_workflow_revision" + where
                        + " ORDER BY revision_no DESC");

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
            List<WorkflowRevision> items = new ArrayList<>();
            try (PreparedStatement ps = conn.prepareStatement(selectSql)) {
                int nextIdx = JdbcSupport.bindParams(ps, params);
                JdbcSupport.bindPageParams(ps, nextIdx, dialect, query.size(), query.offset());
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        items.add(JdbcWorkflowRevisionSupport.mapRevision(rs));
                    }
                }
            }
            return new PageResult<>(query.page(), query.size(), total, items);
        } catch (SQLException e) {
            throw new AtengJobException("分页查询 WorkflowRevision 失败: " + query.workflowKey(), e);
        } finally {
            connectionProvider.releaseConnection(conn);
        }
    }

    @Override
    public Optional<WorkflowRevision> findById(String id) {
        if (id == null || id.isBlank()) {
            return Optional.empty();
        }
        Connection conn = null;
        try {
            conn = connectionProvider.getConnection();
            try (PreparedStatement ps = conn.prepareStatement(SELECT_BY_ID_SQL)) {
                ps.setString(1, id);
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) {
                        return Optional.empty();
                    }
                    return Optional.of(JdbcWorkflowRevisionSupport.mapRevision(rs));
                }
            }
        } catch (SQLException e) {
            throw new AtengJobException("按 ID 查询 WorkflowRevision 失败: id=" + id, e);
        } finally {
            connectionProvider.releaseConnection(conn);
        }
    }

    @Override
    public Optional<WorkflowRevision> findByRevisionNo(String workflowId, long revisionNo) {
        if (workflowId == null || workflowId.isBlank() || revisionNo < 1L) {
            return Optional.empty();
        }
        Connection conn = null;
        try {
            conn = connectionProvider.getConnection();
            try (PreparedStatement ps = conn.prepareStatement(SELECT_BY_WF_AND_REV_NO_SQL)) {
                ps.setString(1, workflowId);
                ps.setLong(2, revisionNo);
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) {
                        return Optional.empty();
                    }
                    return Optional.of(JdbcWorkflowRevisionSupport.mapRevision(rs));
                }
            }
        } catch (SQLException e) {
            throw new AtengJobException("查询 WorkflowRevision 失败: workflowId=" + workflowId
                    + ", revisionNo=" + revisionNo, e);
        } finally {
            connectionProvider.releaseConnection(conn);
        }
    }

    @Override
    public Optional<WorkflowRevision> findLatest(String workflowId) {
        if (workflowId == null || workflowId.isBlank()) {
            return Optional.empty();
        }
        Connection conn = null;
        try {
            conn = connectionProvider.getConnection();
            try (PreparedStatement ps = conn.prepareStatement(selectLatestSql)) {
                ps.setString(1, workflowId);
                ps.setInt(2, 1);
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) {
                        return Optional.empty();
                    }
                    return Optional.of(JdbcWorkflowRevisionSupport.mapRevision(rs));
                }
            }
        } catch (SQLException e) {
            throw new AtengJobException("查询最新 WorkflowRevision 失败: workflowId=" + workflowId, e);
        } finally {
            connectionProvider.releaseConnection(conn);
        }
    }

    @Override
    public List<WorkflowRevision> findAllByWorkflowId(String workflowId) {
        if (workflowId == null || workflowId.isBlank()) {
            return List.of();
        }
        List<WorkflowRevision> result = new ArrayList<>();
        Connection conn = null;
        try {
            conn = connectionProvider.getConnection();
            try (PreparedStatement ps = conn.prepareStatement(SELECT_ALL_BY_WF_SQL)) {
                ps.setString(1, workflowId);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        result.add(JdbcWorkflowRevisionSupport.mapRevision(rs));
                    }
                }
            }
            return result;
        } catch (SQLException e) {
            throw new AtengJobException("查询工作流全部 WorkflowRevision 失败: workflowId=" + workflowId, e);
        } finally {
            connectionProvider.releaseConnection(conn);
        }
    }
}
