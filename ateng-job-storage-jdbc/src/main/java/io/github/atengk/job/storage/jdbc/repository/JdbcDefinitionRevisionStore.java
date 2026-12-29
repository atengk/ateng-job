package io.github.atengk.job.storage.jdbc.repository;

import io.github.atengk.job.core.exception.AtengJobException;
import io.github.atengk.job.core.model.DefinitionRevision;
import io.github.atengk.job.core.model.DefinitionRevisionDraft;
import io.github.atengk.job.core.model.DefinitionRevisionQuery;
import io.github.atengk.job.core.model.JobDefinition;
import io.github.atengk.job.core.model.PageResult;
import io.github.atengk.job.core.spi.ConnectionProvider;
import io.github.atengk.job.core.store.DefinitionRevisionStore;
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
 * 基于标准 JDBC 的 {@link DefinitionRevisionStore} 实现，兼容全部 9 套内置与 ANSI 方言。
 *
 * @author Ateng
 * @since 2026-12-29
 */
public final class JdbcDefinitionRevisionStore implements DefinitionRevisionStore {

    private static final String SELECT_BY_ID_SQL = "SELECT " + JdbcDefinitionRevisionSupport.SELECT_COLUMNS
            + " FROM ateng_job_definition_revision WHERE id = ?";

    private static final String SELECT_BY_DEF_AND_REV_NO_SQL = "SELECT " + JdbcDefinitionRevisionSupport.SELECT_COLUMNS
            + " FROM ateng_job_definition_revision WHERE definition_id = ? AND revision_no = ?";

    private static final String SELECT_LATEST_BASE_SQL = "SELECT " + JdbcDefinitionRevisionSupport.SELECT_COLUMNS
            + " FROM ateng_job_definition_revision WHERE definition_id = ? ORDER BY revision_no DESC";

    private static final String SELECT_ALL_BY_DEF_SQL = "SELECT " + JdbcDefinitionRevisionSupport.SELECT_COLUMNS
            + " FROM ateng_job_definition_revision WHERE definition_id = ? ORDER BY revision_no ASC";

    private final ConnectionProvider connectionProvider;
    private final SqlDialect dialect;
    private final String selectLatestSql;

    public JdbcDefinitionRevisionStore(ConnectionProvider connectionProvider) {
        this(connectionProvider, DialectDetector.detect(connectionProvider));
    }

    public JdbcDefinitionRevisionStore(ConnectionProvider connectionProvider, SqlDialect dialect) {
        this.connectionProvider = Objects.requireNonNull(connectionProvider, "connectionProvider 不能为空");
        this.dialect = Objects.requireNonNull(dialect, "dialect 不能为空");
        this.selectLatestSql = this.dialect.applyLimit(SELECT_LATEST_BASE_SQL);
    }

    @Override
    public DefinitionRevision appendNext(JobDefinition definition, DefinitionRevisionDraft draft) {
        Objects.requireNonNull(definition, "definition 不能为空");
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
                DefinitionRevision inserted = JdbcDefinitionRevisionSupport.insertNextRevision(
                        conn, definition.tenantId(), definition.id(), definition.definitionKey(), draft, dialect);
                if (!externalTx) {
                    conn.commit();
                }
                return inserted;
            } catch (SQLException e) {
                if (!externalTx) {
                    JdbcSupport.rollbackQuietly(conn);
                }
                throw new AtengJobException("写入 DefinitionRevision 失败: " + definition.definitionKey(), e);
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
    public PageResult<DefinitionRevision> query(DefinitionRevisionQuery query) {
        Objects.requireNonNull(query, "query 不能为空");
        StringBuilder where = new StringBuilder(
                " WHERE tenant_id = ? AND definition_id = ? AND definition_key = ?");
        List<Object> params = new ArrayList<>(4);
        params.add(query.tenantId());
        params.add(query.definitionId());
        params.add(query.definitionKey());
        if (query.action() != null) {
            where.append(" AND action = ?");
            params.add(query.action().name());
        }

        String countSql = "SELECT COUNT(*) FROM ateng_job_definition_revision" + where;
        String selectSql = dialect.applyPage(
                "SELECT " + JdbcDefinitionRevisionSupport.SELECT_COLUMNS
                        + " FROM ateng_job_definition_revision" + where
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
            List<DefinitionRevision> items = new ArrayList<>();
            try (PreparedStatement ps = conn.prepareStatement(selectSql)) {
                int nextIdx = JdbcSupport.bindParams(ps, params);
                JdbcSupport.bindPageParams(ps, nextIdx, dialect, query.size(), query.offset());
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        items.add(JdbcDefinitionRevisionSupport.mapRevision(rs));
                    }
                }
            }
            return new PageResult<>(query.page(), query.size(), total, items);
        } catch (SQLException e) {
            throw new AtengJobException("分页查询 DefinitionRevision 失败: " + query.definitionKey(), e);
        } finally {
            connectionProvider.releaseConnection(conn);
        }
    }

    @Override
    public Optional<DefinitionRevision> findById(String id) {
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
                    return Optional.of(JdbcDefinitionRevisionSupport.mapRevision(rs));
                }
            }
        } catch (SQLException e) {
            throw new AtengJobException("按 ID 查询 DefinitionRevision 失败: id=" + id, e);
        } finally {
            connectionProvider.releaseConnection(conn);
        }
    }

    @Override
    public Optional<DefinitionRevision> findByRevisionNo(String definitionId, long revisionNo) {
        if (definitionId == null || definitionId.isBlank() || revisionNo < 1L) {
            return Optional.empty();
        }
        Connection conn = null;
        try {
            conn = connectionProvider.getConnection();
            try (PreparedStatement ps = conn.prepareStatement(SELECT_BY_DEF_AND_REV_NO_SQL)) {
                ps.setString(1, definitionId);
                ps.setLong(2, revisionNo);
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) {
                        return Optional.empty();
                    }
                    return Optional.of(JdbcDefinitionRevisionSupport.mapRevision(rs));
                }
            }
        } catch (SQLException e) {
            throw new AtengJobException("查询 DefinitionRevision 失败: definitionId=" + definitionId
                    + ", revisionNo=" + revisionNo, e);
        } finally {
            connectionProvider.releaseConnection(conn);
        }
    }

    @Override
    public Optional<DefinitionRevision> findLatest(String definitionId) {
        if (definitionId == null || definitionId.isBlank()) {
            return Optional.empty();
        }
        Connection conn = null;
        try {
            conn = connectionProvider.getConnection();
            try (PreparedStatement ps = conn.prepareStatement(selectLatestSql)) {
                ps.setString(1, definitionId);
                ps.setInt(2, 1);
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) {
                        return Optional.empty();
                    }
                    return Optional.of(JdbcDefinitionRevisionSupport.mapRevision(rs));
                }
            }
        } catch (SQLException e) {
            throw new AtengJobException("查询最新 DefinitionRevision 失败: definitionId=" + definitionId, e);
        } finally {
            connectionProvider.releaseConnection(conn);
        }
    }

    @Override
    public List<DefinitionRevision> findAllByDefinitionId(String definitionId) {
        if (definitionId == null || definitionId.isBlank()) {
            return List.of();
        }
        List<DefinitionRevision> result = new ArrayList<>();
        Connection conn = null;
        try {
            conn = connectionProvider.getConnection();
            try (PreparedStatement ps = conn.prepareStatement(SELECT_ALL_BY_DEF_SQL)) {
                ps.setString(1, definitionId);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        result.add(JdbcDefinitionRevisionSupport.mapRevision(rs));
                    }
                }
            }
            return result;
        } catch (SQLException e) {
            throw new AtengJobException("查询定义全部 DefinitionRevision 失败: definitionId=" + definitionId, e);
        } finally {
            connectionProvider.releaseConnection(conn);
        }
    }
}
