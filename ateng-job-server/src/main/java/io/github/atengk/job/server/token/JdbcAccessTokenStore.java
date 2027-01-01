package io.github.atengk.job.server.token;

import io.github.atengk.job.admin.security.JobPermission;
import io.github.atengk.job.core.exception.AtengJobException;
import io.github.atengk.job.core.model.PageResult;
import io.github.atengk.job.core.spi.ConnectionProvider;
import io.github.atengk.job.core.spi.JobJsonCodec;
import io.github.atengk.job.storage.jdbc.dialect.SqlDialect;
import io.github.atengk.job.storage.jdbc.repository.JdbcSupport;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * 基于纯 JDBC 与 9 方言 {@link SqlDialect} 的独立服务端 {@code ateng_job_access_token} 持久化仓储（ADR-0014）。
 *
 * <p>零 ORM、零 {@code synchronized}，原生兼容 JDK 21/25 虚拟线程与全部内置/自定义数据库方言。</p>
 *
 * @author Ateng
 * @since 2027-01-01
 */
public final class JdbcAccessTokenStore implements AccessTokenStore {

    private static final String SELECT_COLUMNS = """
            id, principal_id, display_name, token_prefix, token_hash,
            permissions_json, allowed_worker_groups_json, can_manage_tokens,
            description, expires_at, revoked_at, revoked_by, last_used_at,
            created_by, created_at, updated_by, updated_at
            """;

    private final ConnectionProvider connectionProvider;
    private final SqlDialect dialect;
    private final JobJsonCodec jsonCodec;

    public JdbcAccessTokenStore(ConnectionProvider connectionProvider,
                                SqlDialect dialect,
                                JobJsonCodec jsonCodec) {
        this.connectionProvider = Objects.requireNonNull(connectionProvider, "connectionProvider 不能为空");
        this.dialect = Objects.requireNonNull(dialect, "dialect 不能为空");
        this.jsonCodec = Objects.requireNonNull(jsonCodec, "jsonCodec 不能为空");
    }

    @Override
    public Optional<AccessTokenRecord> findByTokenHash(String tokenHash) {
        return findSingle(
                "SELECT " + SELECT_COLUMNS + " FROM ateng_job_access_token WHERE token_hash = ?",
                tokenHash,
                "按哈希检索托管 AccessToken 失败"
        );
    }

    @Override
    public Optional<AccessTokenRecord> findById(String id) {
        return findSingle(
                "SELECT " + SELECT_COLUMNS + " FROM ateng_job_access_token WHERE id = ?",
                id,
                "按主键检索托管 AccessToken 失败: " + id
        );
    }

    private Optional<AccessTokenRecord> findSingle(String sql, String param, String errorMessage) {
        if (param == null || param.isBlank()) {
            return Optional.empty();
        }
        Connection conn = null;
        try {
            conn = connectionProvider.getConnection();
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, param);
                try (ResultSet rs = ps.executeQuery()) {
                    return rs.next() ? Optional.of(mapRow(rs)) : Optional.empty();
                }
            }
        } catch (SQLException ex) {
            throw new AtengJobException(errorMessage, ex);
        } finally {
            connectionProvider.releaseConnection(conn);
        }
    }

    @Override
    public PageResult<AccessTokenRecord> findPage(AccessTokenQuery query) {
        Objects.requireNonNull(query, "query 不能为空");
        StringBuilder where = new StringBuilder(" WHERE 1=1");
        List<Object> params = new ArrayList<>();

        if (query.status() != null) {
            switch (query.status()) {
                case ACTIVE -> {
                    where.append(" AND revoked_at IS NULL AND (expires_at IS NULL OR expires_at > ?)");
                    params.add(query.nowMs());
                }
                case EXPIRED -> {
                    where.append(" AND revoked_at IS NULL AND expires_at IS NOT NULL AND expires_at <= ?");
                    params.add(query.nowMs());
                }
                case REVOKED -> where.append(" AND revoked_at IS NOT NULL");
            }
        }

        if (query.keyword() != null) {
            // 统一使用非反斜杠 ANSI 转义符 '!'，规避 MySQL/MariaDB 默认关闭 NO_BACKSLASH_ESCAPES 时的语法错误
            String escaped = "%" + escapeLike(query.keyword().toLowerCase(Locale.ROOT)) + "%";
            where.append(" AND (LOWER(principal_id) LIKE ? ESCAPE '!' ")
                    .append("OR LOWER(display_name) LIKE ? ESCAPE '!' ")
                    .append("OR LOWER(token_prefix) LIKE ? ESCAPE '!' ")
                    .append("OR LOWER(COALESCE(description, '')) LIKE ? ESCAPE '!')");
            params.add(escaped);
            params.add(escaped);
            params.add(escaped);
            params.add(escaped);
        }

        String countSql = "SELECT COUNT(*) FROM ateng_job_access_token" + where;
        String pageBaseSql = "SELECT " + SELECT_COLUMNS + " FROM ateng_job_access_token"
                + where + " ORDER BY created_at DESC, id DESC";
        String pageSql = dialect.applyPage(pageBaseSql);
        long offset = (long) (query.page() - 1) * query.size();

        Connection conn = null;
        try {
            conn = connectionProvider.getConnection();
            long total;
            try (PreparedStatement countPs = conn.prepareStatement(countSql)) {
                JdbcSupport.bindParams(countPs, params);
                try (ResultSet rs = countPs.executeQuery()) {
                    total = rs.next() ? rs.getLong(1) : 0L;
                }
            }
            if (total == 0L || offset >= total) {
                return new PageResult<>(query.page(), query.size(), total, List.of());
            }
            List<AccessTokenRecord> items = new ArrayList<>();
            try (PreparedStatement pagePs = conn.prepareStatement(pageSql)) {
                int nextIdx = JdbcSupport.bindParams(pagePs, params);
                JdbcSupport.bindPageParams(pagePs, nextIdx, dialect, query.size(), offset);
                try (ResultSet rs = pagePs.executeQuery()) {
                    while (rs.next()) {
                        items.add(mapRow(rs));
                    }
                }
            }
            return new PageResult<>(query.page(), query.size(), total, items);
        } catch (SQLException ex) {
            throw new AtengJobException("分页查询托管 AccessToken 失败", ex);
        } finally {
            connectionProvider.releaseConnection(conn);
        }
    }

    @Override
    public void insert(AccessTokenRecord record) {
        Objects.requireNonNull(record, "record 不能为空");
        String sql = """
                INSERT INTO ateng_job_access_token (
                    id, principal_id, display_name, token_prefix, token_hash,
                    permissions_json, allowed_worker_groups_json, can_manage_tokens,
                    description, expires_at, revoked_at, revoked_by, last_used_at,
                    created_by, created_at, updated_by, updated_at
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """;
        Connection conn = null;
        try {
            conn = connectionProvider.getConnection();
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, record.id());
                ps.setString(2, record.principalId());
                ps.setString(3, record.displayName());
                ps.setString(4, record.tokenPrefix());
                ps.setString(5, record.tokenHash());
                JdbcSupport.setNullableClob(ps, 6, serializePermissions(record.permissions()), dialect.clobSqlType());
                JdbcSupport.setNullableClob(ps, 7, serializeWorkerGroups(record.allowedWorkerGroups()), dialect.clobSqlType());
                ps.setInt(8, record.canManageTokens() ? 1 : 0);
                JdbcSupport.setNullableString(ps, 9, record.description());
                JdbcSupport.setNullableLong(ps, 10, record.expiresAt());
                JdbcSupport.setNullableLong(ps, 11, record.revokedAt());
                JdbcSupport.setNullableString(ps, 12, record.revokedBy());
                JdbcSupport.setNullableLong(ps, 13, record.lastUsedAt());
                ps.setString(14, record.createdBy());
                ps.setLong(15, record.createdAt());
                ps.setString(16, record.updatedBy());
                ps.setLong(17, record.updatedAt());
                ps.executeUpdate();
            }
        } catch (SQLException ex) {
            throw new AtengJobException("写入托管 AccessToken 失败: principalId=" + record.principalId(), ex);
        } finally {
            connectionProvider.releaseConnection(conn);
        }
    }

    @Override
    public boolean updateMetadata(AccessTokenMetadataUpdate update) {
        Objects.requireNonNull(update, "update 不能为空");
        String sql = """
                UPDATE ateng_job_access_token
                SET display_name = ?,
                    permissions_json = ?,
                    allowed_worker_groups_json = ?,
                    can_manage_tokens = ?,
                    description = ?,
                    expires_at = ?,
                    updated_by = ?,
                    updated_at = ?
                WHERE id = ? AND revoked_at IS NULL
                """;
        Connection conn = null;
        try {
            conn = connectionProvider.getConnection();
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, update.displayName());
                JdbcSupport.setNullableClob(ps, 2, serializePermissions(update.permissions()), dialect.clobSqlType());
                JdbcSupport.setNullableClob(ps, 3, serializeWorkerGroups(update.allowedWorkerGroups()), dialect.clobSqlType());
                ps.setInt(4, update.canManageTokens() ? 1 : 0);
                JdbcSupport.setNullableString(ps, 5, update.description());
                JdbcSupport.setNullableLong(ps, 6, update.expiresAt());
                ps.setString(7, update.updatedBy());
                ps.setLong(8, update.updatedAt());
                ps.setString(9, update.id());
                return ps.executeUpdate() > 0;
            }
        } catch (SQLException ex) {
            throw new AtengJobException("更新托管 AccessToken 失败: " + update.id(), ex);
        } finally {
            connectionProvider.releaseConnection(conn);
        }
    }

    @Override
    public boolean revoke(String id, String revokedBy, long revokedAt) {
        String sql = """
                UPDATE ateng_job_access_token
                SET revoked_at = ?,
                    revoked_by = ?,
                    updated_by = ?,
                    updated_at = ?
                WHERE id = ? AND revoked_at IS NULL
                """;
        Connection conn = null;
        try {
            conn = connectionProvider.getConnection();
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setLong(1, revokedAt);
                ps.setString(2, revokedBy);
                ps.setString(3, revokedBy);
                ps.setLong(4, revokedAt);
                ps.setString(5, id);
                return ps.executeUpdate() > 0;
            }
        } catch (SQLException ex) {
            throw new AtengJobException("吊销托管 AccessToken 失败: " + id, ex);
        } finally {
            connectionProvider.releaseConnection(conn);
        }
    }

    @Override
    public boolean touchLastUsedAt(String id, long nowMs, long staleBeforeMs) {
        String sql = """
                UPDATE ateng_job_access_token
                SET last_used_at = ?
                WHERE id = ?
                  AND revoked_at IS NULL
                  AND (last_used_at IS NULL OR last_used_at <= ?)
                """;
        Connection conn = null;
        try {
            conn = connectionProvider.getConnection();
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setLong(1, nowMs);
                ps.setString(2, id);
                ps.setLong(3, staleBeforeMs);
                return ps.executeUpdate() > 0;
            }
        } catch (SQLException ex) {
            throw new AtengJobException("刷新托管 AccessToken 最近使用时间失败: " + id, ex);
        } finally {
            connectionProvider.releaseConnection(conn);
        }
    }

    private AccessTokenRecord mapRow(ResultSet rs) throws SQLException {
        return new AccessTokenRecord(
                rs.getString("id"),
                rs.getString("principal_id"),
                rs.getString("display_name"),
                rs.getString("token_prefix"),
                rs.getString("token_hash"),
                deserializePermissions(rs.getString("permissions_json")),
                deserializeWorkerGroups(rs.getString("allowed_worker_groups_json")),
                rs.getInt("can_manage_tokens") != 0,
                rs.getString("description"),
                JdbcSupport.getNullableLong(rs, "expires_at"),
                JdbcSupport.getNullableLong(rs, "revoked_at"),
                rs.getString("revoked_by"),
                JdbcSupport.getNullableLong(rs, "last_used_at"),
                rs.getString("created_by"),
                rs.getLong("created_at"),
                rs.getString("updated_by"),
                rs.getLong("updated_at")
        );
    }

    private String serializePermissions(Set<JobPermission> permissions) {
        List<String> codes = permissions == null
                ? List.of()
                : permissions.stream().map(JobPermission::code).sorted().toList();
        return jsonCodec.toJson(codes);
    }

    private Set<JobPermission> deserializePermissions(String rawJson) {
        if (rawJson == null || rawJson.isBlank()) {
            return Set.of();
        }
        List<?> codes = jsonCodec.fromJson(rawJson, List.class);
        if (codes == null || codes.isEmpty()) {
            return Set.of();
        }
        Set<JobPermission> result = EnumSet.noneOf(JobPermission.class);
        for (Object item : codes) {
            if (item != null) {
                JobPermission.fromCode(String.valueOf(item)).ifPresent(result::add);
            }
        }
        return result.isEmpty() ? Set.of() : Set.copyOf(result);
    }

    private String serializeWorkerGroups(Set<String> allowedWorkerGroups) {
        List<String> sorted = allowedWorkerGroups == null
                ? List.of()
                : allowedWorkerGroups.stream().sorted().toList();
        return jsonCodec.toJson(sorted);
    }

    private Set<String> deserializeWorkerGroups(String rawJson) {
        if (rawJson == null || rawJson.isBlank()) {
            return Set.of();
        }
        List<?> groups = jsonCodec.fromJson(rawJson, List.class);
        if (groups == null || groups.isEmpty()) {
            return Set.of();
        }
        Set<String> result = new LinkedHashSet<>();
        for (Object item : groups) {
            if (item != null) {
                String text = String.valueOf(item).trim();
                if (!text.isEmpty()) {
                    result.add(text);
                }
            }
        }
        return result.isEmpty() ? Set.of() : Set.copyOf(result);
    }

    private static String escapeLike(String raw) {
        return raw.replace("!", "!!")
                .replace("%", "!%")
                .replace("_", "!_");
    }
}
