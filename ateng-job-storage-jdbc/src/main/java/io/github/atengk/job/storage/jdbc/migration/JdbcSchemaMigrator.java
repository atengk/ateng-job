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
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * 轻量幂等纯 JDBC 表结构迁移器，零 Flyway/Liquibase 依赖。
 *
 * <p>按 {@link SqlDialect} 自动加载对应方言版本化 DDL，依托数据库 {@code ateng_job_schema_version}
 * 主键原子占位行（{@code success = 0 -> DDL -> success = 1}）保障多节点并发启动零冲突，
 * 并基于 SHA-256 校验和检测已应用脚本是否被篡改。支持 {@code ateng.job.schema.auto-migrate=false}
 * 彻底关闭启动期自动 DDL（配合 {@link SchemaDdlExporter} 交付 DBA 审批执行）。</p>
 *
 * @author Ateng
 * @since 2026-12-27
 */
public final class JdbcSchemaMigrator {

    static final String V001_VERSION = "V001";
    static final String V001_DESCRIPTION = "初始化 ateng-job M1 六张热冷核心表与预留列";
    static final String V002_VERSION = "V002";
    static final String V002_DESCRIPTION = "扩展 M2 广播、排除日历、变更审计与远程节点接入表结构";
    static final String V003_VERSION = "V003";
    static final String V003_DESCRIPTION = "扩展 M3 动态切片、受控结构化输出与工作流编排表结构";
    static final String V004_VERSION = "V004";
    static final String V004_DESCRIPTION = "扩展 WorkerNode 离线归因、运行环境观测元数据与按节点检索索引";
    static final String LATEST_VERSION = V004_VERSION;

    private static final Logger log = LoggerFactory.getLogger(JdbcSchemaMigrator.class);
    private static final HexFormat HEX = HexFormat.of();
    private static final long WAIT_TIMEOUT_MS = 30_000L;
    private static final long POLL_INTERVAL_MS = 50L;

    private static final List<MigrationMeta> MIGRATIONS = List.of(
            new MigrationMeta(V001_VERSION, V001_DESCRIPTION),
            new MigrationMeta(V002_VERSION, V002_DESCRIPTION),
            new MigrationMeta(V003_VERSION, V003_DESCRIPTION),
            new MigrationMeta(V004_VERSION, V004_DESCRIPTION)
    );

    private final ConnectionProvider connectionProvider;
    private final SqlDialect explicitDialect;
    private final Clock clock;
    private final SchemaMigrationConfig config;

    public JdbcSchemaMigrator(ConnectionProvider connectionProvider, Clock clock) {
        this(connectionProvider, null, clock, SchemaMigrationConfig.fromSystemProperties());
    }

    public JdbcSchemaMigrator(ConnectionProvider connectionProvider, SqlDialect dialect, Clock clock) {
        this(connectionProvider, Objects.requireNonNull(dialect, "dialect 不能为空"),
                clock, SchemaMigrationConfig.fromSystemProperties());
    }

    public JdbcSchemaMigrator(ConnectionProvider connectionProvider,
                              Clock clock,
                              SchemaMigrationConfig config) {
        this(connectionProvider, null, clock, config);
    }

    public JdbcSchemaMigrator(ConnectionProvider connectionProvider,
                              SqlDialect dialect,
                              Clock clock,
                              SchemaMigrationConfig config) {
        this.connectionProvider = Objects.requireNonNull(connectionProvider, "connectionProvider 不能为空");
        this.explicitDialect = dialect;
        this.clock = Objects.requireNonNull(clock, "clock 不能为空");
        this.config = Objects.requireNonNull(config, "config 不能为空");
    }

    /**
     * 幂等执行全部待应用迁移脚本并校验已应用脚本 SHA-256 校验和。
     *
     * <p>当 {@link SchemaMigrationConfig#autoMigrate()} 为 {@code false} 时直接跳过并返回，
     * 绝不获取数据库连接或执行任何 DDL 语句。</p>
     */
    public void migrate() {
        migrateUpTo(LATEST_VERSION);
    }

    /**
     * 幂等执行至指定目标版本号（含）的迁移脚本并校验已应用脚本 SHA-256 校验和。
     *
     * <p>供灰度升级演练与存量版本升级验证使用；当 {@link SchemaMigrationConfig#autoMigrate()} 为
     * {@code false} 时直接跳过并返回，绝不获取数据库连接或执行任何 DDL 语句。</p>
     *
     * @param targetVersion 目标迁移版本号，如 {@code V001} 或 {@code V002}
     */
    public void migrateUpTo(String targetVersion) {
        MigrationMeta target = findMigration(targetVersion)
                .orElseThrow(() -> new IllegalArgumentException("不支持的目标迁移版本: " + targetVersion));
        if (!config.autoMigrate()) {
            log.info("ateng-job 已禁用自动建表迁移（{}=false），跳过启动期 DDL 执行",
                    SchemaMigrationConfig.PROPERTY_AUTO_MIGRATE);
            return;
        }
        SqlDialect dialect = this.explicitDialect != null
                ? this.explicitDialect
                : DialectDetector.detect(connectionProvider);
        ensureVersionTable(dialect);
        for (MigrationMeta meta : MIGRATIONS) {
            String sql = loadScript(dialect, meta.version());
            String checksum = sha256(sql);
            applyScript(dialect, meta, sql, checksum);
            if (meta.version().equals(target.version())) {
                break;
            }
        }
    }

    /**
     * 幂等执行单条可选附加迁移脚本（例如独立 {@code ateng-job-server} 的 {@code SERVER_AUTH_V001}），
     * 复用与核心迁移完全一致的版本账本、并发占位锁与 SHA-256 校验和核验。
     *
     * <p>当 {@link SchemaMigrationConfig#autoMigrate()} 为 {@code false} 时直接跳过，不获取数据库连接。</p>
     *
     * @param provider 可选迁移提供者
     */
    public void applyAdditionalMigration(OptionalSchemaMigrationProvider provider) {
        Objects.requireNonNull(provider, "provider 不能为空");
        String version = provider.version();
        String description = provider.description();
        if (version == null || version.isBlank()) {
            throw new IllegalArgumentException("provider.version() 不能为空");
        }
        if (description == null || description.isBlank()) {
            throw new IllegalArgumentException("provider.description() 不能为空");
        }
        if (!config.autoMigrate()) {
            log.info("ateng-job 已禁用自动建表迁移（{}=false），跳过附加迁移 {}",
                    SchemaMigrationConfig.PROPERTY_AUTO_MIGRATE, version.trim());
            return;
        }
        SqlDialect dialect = this.explicitDialect != null
                ? this.explicitDialect
                : DialectDetector.detect(connectionProvider);
        String sql = provider.loadScript(dialect);
        if (sql == null || sql.isBlank()) {
            throw new IllegalArgumentException("附加迁移脚本不能为空: " + version.trim());
        }
        ensureVersionTable(dialect);
        String checksum = sha256(sql);
        applyScript(dialect, new MigrationMeta(version.trim(), description.trim()), sql, checksum);
    }

    /**
     * 返回当前全部内置迁移版本清单（供 {@link SchemaDdlExporter} 复用）。
     *
     * @return 不可变迁移元信息列表
     */
    static List<MigrationMeta> migrations() {
        return MIGRATIONS;
    }

    /**
     * 按版本号查找内置迁移元信息（忽略大小写与首尾空白）。
     *
     * @param version 版本号，如 {@code V001} / {@code V002}
     * @return 匹配到的迁移元信息
     */
    static Optional<MigrationMeta> findMigration(String version) {
        if (version == null || version.isBlank()) {
            return Optional.empty();
        }
        String normalized = version.trim();
        for (MigrationMeta meta : MIGRATIONS) {
            if (meta.version().equalsIgnoreCase(normalized)) {
                return Optional.of(meta);
            }
        }
        return Optional.empty();
    }

    /**
     * 读取指定方言与版本号对应的原始 DDL 脚本文本（UTF-8）。
     *
     * <p>加载优先级：{@link SqlDialect#loadDdlScript(String)} 内联口子 → 方言实现类 {@link ClassLoader}
     * → 线程上下文 {@link ClassLoader} → 迁移器 {@link ClassLoader}，兼容外部驱动 JAR 打包脚本。</p>
     *
     * @param dialect 数据库方言
     * @param version 版本号，如 {@code V001}
     * @return DDL 脚本全文
     */
    public static String loadScript(SqlDialect dialect, String version) {
        Objects.requireNonNull(dialect, "dialect 不能为空");
        Optional<String> inlineScript = dialect.loadDdlScript(version);
        if (inlineScript != null && inlineScript.isPresent() && !inlineScript.get().isBlank()) {
            return inlineScript.get();
        }
        String resourcePath = dialect.ddlResourcePath(version);
        try (InputStream in = openScriptStream(dialect, resourcePath)) {
            if (in == null) {
                throw new SchemaMigrationException("未找到方言迁移脚本资源: " + resourcePath);
            }
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new SchemaMigrationException("读取迁移脚本失败: " + resourcePath, e);
        }
    }

    private static InputStream openScriptStream(SqlDialect dialect, String resourcePath) {
        Set<ClassLoader> candidates = new LinkedHashSet<>();
        ClassLoader dialectCl = dialect.getClass().getClassLoader();
        if (dialectCl != null) {
            candidates.add(dialectCl);
        }
        ClassLoader tccl = Thread.currentThread().getContextClassLoader();
        if (tccl != null) {
            candidates.add(tccl);
        }
        ClassLoader migratorCl = JdbcSchemaMigrator.class.getClassLoader();
        if (migratorCl != null) {
            candidates.add(migratorCl);
        }
        for (ClassLoader cl : candidates) {
            InputStream in = cl.getResourceAsStream(resourcePath);
            if (in != null) {
                return in;
            }
        }
        return null;
    }

    /**
     * 计算指定方言版本脚本的 SHA-256 十六进制校验和（与运行期账本校验完全一致）。
     *
     * @param dialect 数据库方言
     * @param version 版本号，如 {@code V001}
     * @return 64 位小写十六进制 SHA-256
     */
    public static String computeChecksum(SqlDialect dialect, String version) {
        return sha256(loadScript(dialect, version));
    }

    /**
     * 将 DDL 脚本拆分为独立的单条 SQL 语句（跳过空行与 {@code --} 注释行）。
     *
     * @param sql DDL 脚本全文
     * @return 去除了尾部分号的单条 SQL 列表
     */
    static List<String> splitStatements(String sql) {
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

    // ===== 1. 版本账本初始化与脚本应用 =====

    private void ensureVersionTable(SqlDialect dialect) {
        Connection conn = null;
        try {
            conn = connectionProvider.getConnection();
            boolean prevAutoCommit = conn.getAutoCommit();
            conn.setAutoCommit(true);
            try (Statement stmt = conn.createStatement()) {
                stmt.execute(dialect.createSchemaVersionTableSql());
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

    private void applyScript(SqlDialect dialect, MigrationMeta meta, String sql, String checksum) {
        VersionRow existing = findVersionRow(meta.version());
        if (existing != null) {
            if (existing.success() == 1) {
                verifyChecksum(meta.version(), checksum, existing.checksum());
                return;
            }
            waitForConcurrentMigration(meta.version(), checksum);
            return;
        }

        // 先独立提交占位行，依托主键唯一性在多节点/多线程并发启动时直接由数据库裁决唯一执行方
        if (!tryClaimMigration(dialect, meta, checksum)) {
            waitForConcurrentMigration(meta.version(), checksum);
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
                    } catch (SQLException e) {
                        if (dialect.isTableAlreadyExists(e)
                                || dialect.isIndexAlreadyExists(e)
                                || dialect.isColumnAlreadyExists(e)) {
                            continue;
                        }
                        throw e;
                    }
                }
                long elapsedMs = Math.max(0L, clock.millis() - startMs);
                markMigrationSucceeded(conn, meta.version(), elapsedMs);
                log.info("ateng-job 数据库迁移完成: version={}, dialect={}, cost={}ms",
                        meta.version(), dialect.name(), elapsedMs);
            } finally {
                JdbcSupport.restoreAutoCommit(conn, prevAutoCommit);
            }
        } catch (SQLException e) {
            deleteFailedPlaceholder(meta.version());
            throw new SchemaMigrationException("执行迁移脚本失败: " + meta.version(), e);
        } catch (RuntimeException | Error e) {
            // 防止非 SQL 异常或严重错误在账本中遗留 success=0 僵尸占位行
            deleteFailedPlaceholder(meta.version());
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

    private boolean tryClaimMigration(SqlDialect dialect, MigrationMeta meta, String checksum) {
        Connection conn = null;
        try {
            conn = connectionProvider.getConnection();
            boolean prevAutoCommit = conn.getAutoCommit();
            conn.setAutoCommit(false);
            try (PreparedStatement ps = conn.prepareStatement(
                    "INSERT INTO ateng_job_schema_version (version, description, checksum, installed_at, execution_ms, success) "
                            + "VALUES (?, ?, ?, ?, 0, 0)")) {
                ps.setString(1, meta.version());
                ps.setString(2, meta.description());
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
                throw new SchemaMigrationException("写入迁移占位记录失败: " + meta.version(), e);
            } finally {
                JdbcSupport.restoreAutoCommit(conn, prevAutoCommit);
            }
        } catch (SQLException e) {
            throw new SchemaMigrationException("获取数据库连接抢占迁移锁失败: " + meta.version(), e);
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

    // ===== 3. 校验和与等待 =====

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

    static String sha256(String content) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HEX.formatHex(digest.digest(content.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("JDK 缺失标准 SHA-256 算法实现", e);
        }
    }

    record MigrationMeta(String version, String description) {
    }

    private record VersionRow(String checksum, int success) {
    }
}
