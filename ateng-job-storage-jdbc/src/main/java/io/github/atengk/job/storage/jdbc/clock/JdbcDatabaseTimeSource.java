package io.github.atengk.job.storage.jdbc.clock;

import io.github.atengk.job.core.clock.DatabaseTimeSource;
import io.github.atengk.job.core.exception.AtengJobException;
import io.github.atengk.job.core.spi.ConnectionProvider;
import io.github.atengk.job.storage.jdbc.dialect.DialectDetector;
import io.github.atengk.job.storage.jdbc.dialect.SqlDialect;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.Calendar;
import java.util.Objects;
import java.util.TimeZone;

/**
 * 基于标准 JDBC 查询数据库服务端当前 UTC 毫秒时间戳的 {@link DatabaseTimeSource} 实现。
 *
 * <p>优先兼容数值纪元毫秒、{@link OffsetDateTime} 与 {@link Instant}，
 * 回退至显式 UTC {@link Calendar} 读取 {@link Timestamp}，规避 JVM 本地时区偏移干扰。</p>
 *
 * @author Ateng
 * @since 2026-12-27
 */
public final class JdbcDatabaseTimeSource implements DatabaseTimeSource {

    private final ConnectionProvider connectionProvider;
    private final SqlDialect dialect;

    public JdbcDatabaseTimeSource(ConnectionProvider connectionProvider) {
        this(connectionProvider, DialectDetector.detect(connectionProvider));
    }

    public JdbcDatabaseTimeSource(ConnectionProvider connectionProvider, SqlDialect dialect) {
        this.connectionProvider = Objects.requireNonNull(connectionProvider, "connectionProvider 不能为空");
        this.dialect = Objects.requireNonNull(dialect, "dialect 不能为空");
    }

    @Override
    public long currentTimeMillis() {
        Connection conn = null;
        try {
            conn = connectionProvider.getConnection();
            try (PreparedStatement ps = conn.prepareStatement(dialect.currentTimestampSql());
                 ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    throw new AtengJobException("数据库时间查询未返回结果行");
                }
                Object value = rs.getObject(1);
                if (value instanceof Number number) {
                    return number.longValue();
                }
                if (value instanceof OffsetDateTime offsetDateTime) {
                    return offsetDateTime.toInstant().toEpochMilli();
                }
                if (value instanceof Instant instant) {
                    return instant.toEpochMilli();
                }
                Timestamp timestamp = rs.getTimestamp(1, Calendar.getInstance(TimeZone.getTimeZone("UTC")));
                if (timestamp == null) {
                    throw new AtengJobException("数据库时间查询返回空值");
                }
                return timestamp.getTime();
            }
        } catch (SQLException e) {
            throw new AtengJobException("读取数据库服务端当前时间失败: dialect=" + dialect.name(), e);
        } finally {
            connectionProvider.releaseConnection(conn);
        }
    }
}
