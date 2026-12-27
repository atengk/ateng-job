package io.github.atengk.job.storage.jdbc.migration;

import io.github.atengk.job.core.exception.SchemaMigrationException;
import io.github.atengk.job.core.spi.ConnectionProvider;
import io.github.atengk.job.storage.jdbc.dialect.DialectDetector;
import io.github.atengk.job.storage.jdbc.dialect.SqlDialect;
import io.github.atengk.job.storage.jdbc.repository.JdbcSupport;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;

/**
 * 轻量幂等纯 JDBC 表结构迁移器，零 Flyway/Liquibase 依赖。
 *
 * <p>依托数据库 {@code ateng_job_schema_version} 主键原子占位行
 * （{@code success = 0 -> DDL -> success = 1}）保障多节点与多线程并发启动零冲突，
 * 并基于 SHA-256 校验和检测已应用脚本是否被篡改。全流程无 {@code synchronized}，原生兼容虚拟线程。</p>
 *
 * @author Ateng
 * @since 2026-12-27
 */
public final class JdbcSchemaMigrator {

    private static final Logger log = LoggerFactory.getLogger(JdbcSchemaMigrator.class);
    private static final HexFormat HEX = HexFormat.of();
    private static final long WAIT_TIMEOUT_MS = 30_000L;
    private static final long POLL_INTERVAL_MS = 50L;

    private static final String CREATE_VERSION_TABLE_SQL = """
            CREATE TABLE IF NOT EXISTS ateng_job_schema_version (
                version      VARCHAR(32)  NOT NULL,
                description  VARCHAR(255) NOT NULL,
                checksum     VARCHAR(64)  NOT NULL,
                installed_at BIGINT       NOT NULL,
                execution_ms BIGINT       NOT NULL,
                success      SMALLINT     NOT NULL,
                PRIMARY KEY (version)
            )
            """;

    private static final List<MigrationScript> SCRIPTS = List.of(
            new MigrationScript(
                    "V001",
                    "初始化 ateng-job M1 六张热冷核心表与预留列",
                    "io/github/atengk/job/storage/jdbc/migration/V001__init_ateng_job_schema.sql"
            )
    );

    private final ConnectionProvider connectionProvider;
    private final SqlDialect dialect;
    private final Clock clock;

    public JdbcSchemaMigrator(ConnectionProvider connectionProvider, Clock clock) {
        this(connectionProvider, DialectDetector.detect(connectionProvider), clock);
    }

    public JdbcSchemaMigrator(ConnectionProvider connectionProvider, SqlDialect dialect, Clock clock) {
        this.connectionProvider = Objects.requireNonNull(connectionProvider, "connectionProvider 不能为空");
        this.dialect = Objects.requireNonNull(dialect, "dialect 不能为空");
        this.clock = Objects.requireNonNull(clock, "clock 不能为空");
    }

    /**
     * 幂等执行全部待应用迁移脚本并校验已应用脚本 SHA-256 校验和。
     */
    public void migrate() {
        ensureVersionTable();
        for (MigrationScript script : SCRIPTS) {
            String sql = loadScript(script.resourcePath());
            String checksum = sha256(sql);
            applyScript(script, sql, checksum);
        }
    }

    // ===== 1. 版本账本初始化与脚本应用 =====

    private void ensureVersionTable() {
        Connection conn = null;
        try {
            conn = connectionProvider.getConnection();
            boolean prevAutoCommit = conn.getAutoCommit();
            conn.setAutoCommit(true);
            try (Statement stmt = conn.createStatement()) {
                stmt.execute(CREATE_VERSION_TABLE_SQL);
            } catch (SQLException e) {
                if (!dialect.isTableAlreadyExists(e)) {
                    throw new SchemaMigrationException("创建 ateng_job_schema_version 版本账本失败", e);
                }
            } finally {
                JdbcSupport.restoreAutoCommit(conn, prevAutoCommit);
            }
        } catch (SQLException e) {
            throw new SchemaMigrationException("获取数据库连接初始化版本账本失败", e);
        } finally {
            connectionProvider.releaseConnection(conn);
        }
    }

    private void applyScript(MigrationScript script, String sql, String checksum) {
        VersionRow existing = findVersionRow(script.version());
        if (existing != null) {
            if (existing.success() == 1) {
                verifyChecksum(script.version(), checksum, existing.checksum());
                return;
            }
            waitForConcurrentMigration(script.version(), checksum);
            return;
        }

        // 先独立提交占位行，依托主键唯一性在多节点/多线程并发启动时直接由数据库裁决唯一执行方
        if (!tryClaimMigration(script, checksum)) {
            waitForConcurrentMigration(script.version(), checksum);
            return;
        }

        long startMs = clock.millis();
        Connection conn = null;
        try {
            conn = connectionProvider.getConnection();
            boolean prevAutoCommit = conn.getAutoCommit();
            conn.setAutoCommit(true);
            try {
                for (String statement : splitStatements(sql)) {
                    try (Statement stmt = conn.createStatement()) {
                        stmt.execute(statement);
                    }
                }
                long elapsedMs = Math.max(0L, clock.millis() - startMs);
                markMigrationSucceeded(conn, script.version(), elapsedMs);
                log.info("ateng-job 数据库迁移完成: version={}, dialect={}, cost={}ms",
                        script.version(), dialect.name(), elapsedMs);
            } finally {
                JdbcSupport.restoreAutoCommit(conn, prevAutoCommit);
            }
        } catch (SQLException e) {
            deleteFailedPlaceholder(script.version());
            throw new SchemaMigrationException("执行迁移脚本失败: " + script.version(), e);
        } catch (RuntimeException | Error e) {
            // 防止非 SQL 异常或严重错误在账本中遗留 success=0 僵尸占位行
            deleteFailedPlaceholder(script.version());
            throw e;
        } finally {
            connectionProvider.releaseConnection(conn);
        }
    }

    // ===== 2. 账本抢占与并发等待 =====

    private VersionRow findVersionRow(String version) {
        Connection conn = null;
        try {
            conn = connectionProvider.getConnection();
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT checksum, success FROM ateng_job_schema_version WHERE version = ?")) {
                ps.setString(1, version);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        return new VersionRow(rs.getString("checksum"), rs.getInt("success"));
                    }
                    return null;
                }
            }
        } catch (SQLException e) {
            throw new SchemaMigrationException("查询迁移版本账本失败: " + version, e);
        } finally {
            connectionProvider.releaseConnection(conn);
        }
    }

    private boolean tryClaimMigration(MigrationScript script, String checksum) {
        Connection conn = null;
        try {
            conn = connectionProvider.getConnection();
            boolean prevAutoCommit = conn.getAutoCommit();
            conn.setAutoCommit(false);
            try (PreparedStatement ps = conn.prepareStatement(
                    "INSERT INTO ateng_job_schema_version (version, description, checksum, installed_at, execution_ms, success) "
                            + "VALUES (?, ?, ?, ?, 0, 0)")) {
                ps.setString(1, script.version());
                ps.setString(2, script.description());
                ps.setString(3, checksum);
                ps.setLong(4, clock.millis());
                ps.executeUpdate();
                conn.commit();
                return true;
            } catch (SQLException e) {
                JdbcSupport.rollbackQuietly(conn);
                if (dialect.isUniqueConstraintViolation(e)) {
                    return false;
                }
                throw new SchemaMigrationException("写入迁移占位记录失败: " + script.version(), e);
            } finally {
                JdbcSupport.restoreAutoCommit(conn, prevAutoCommit);
            }
        } catch (SQLException e) {
            throw new SchemaMigrationException("获取数据库连接抢占迁移锁失败: " + script.version(), e);
        } finally {
            connectionProvider.releaseConnection(conn);
        }
    }

    private void markMigrationSucceeded(Connection conn, String version, long elapsedMs) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "UPDATE ateng_job_schema_version SET execution_ms = ?, success = 1 WHERE version = ?")) {
            ps.setLong(1, elapsedMs);
            ps.setString(2, version);
            ps.executeUpdate();
        }
    }

    private void deleteFailedPlaceholder(String version) {
        Connection conn = null;
        try {
            conn = connectionProvider.getConnection();
            boolean prevAutoCommit = conn.getAutoCommit();
            conn.setAutoCommit(true);
            try (PreparedStatement ps = conn.prepareStatement(
                    "DELETE FROM ateng_job_schema_version WHERE version = ? AND success = 0")) {
                ps.setString(1, version);
                ps.executeUpdate();
            } finally {
                JdbcSupport.restoreAutoCommit(conn, prevAutoCommit);
            }
        } catch (SQLException ignored) {
            // 清理占位失败时保留原主异常上报
        } finally {
            connectionProvider.releaseConnection(conn);
        }
    }

    // ===== 3. 校验和与脚本解析 =====

    private void waitForConcurrentMigration(String version, String expectedChecksum) {
        long deadline = System.nanoTime() + WAIT_TIMEOUT_MS * 1_000_000L;
        while (System.nanoTime() < deadline) {
            VersionRow row = findVersionRow(version);
            if (row == null) {
                throw new SchemaMigrationException("并发迁移占位记录已回滚消失，请重试: " + version);
            }
            if (row.success() == 1) {
                verifyChecksum(version, expectedChecksum, row.checksum());
                return;
            }
            try {
                Thread.sleep(POLL_INTERVAL_MS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new SchemaMigrationException("等待并发数据库迁移时线程被中断: " + version, e);
            }
        }
        throw new SchemaMigrationException("等待并发数据库迁移超时: " + version);
    }

    private static void verifyChecksum(String version, String expected, String actual) {
        if (!Objects.equals(expected, actual)) {
            throw new SchemaMigrationException(
                    "迁移脚本 " + version + " 校验和不匹配: expected=" + expected + ", actual=" + actual);
        }
    }

    private static String loadScript(String resourcePath) {
        ClassLoader cl = JdbcSchemaMigrator.class.getClassLoader();
        try (InputStream in = cl.getResourceAsStream(resourcePath)) {
            if (in == null) {
                throw new SchemaMigrationException("未找到迁移脚本资源: " + resourcePath);
            }
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new SchemaMigrationException("读取迁移脚本失败: " + resourcePath, e);
        }
    }

    private static List<String> splitStatements(String sql) {
        List<String> statements = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        for (String line : sql.split("\\R")) {
            String trimmed = line.trim();
            if (trimmed.isEmpty() || trimmed.startsWith("--")) {
                continue;
            }
            current.append(line).append('\n');
            if (trimmed.endsWith(";")) {
                String stmt = current.toString().trim();
                statements.add(stmt.substring(0, stmt.length() - 1).trim());
                current.setLength(0);
            }
        }
        String tail = current.toString().trim();
        if (!tail.isEmpty()) {
            statements.add(tail);
        }
        return statements;
    }

    private static String sha256(String content) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HEX.formatHex(digest.digest(content.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("JDK 缺失标准 SHA-256 算法实现", e);
        }
    }

    private record MigrationScript(String version, String description, String resourcePath) {
    }

    private record VersionRow(String checksum, int success) {
    }
}
