package io.github.atengk.job.storage.jdbc.dialect;

import io.github.atengk.job.core.exception.AtengJobException;
import io.github.atengk.job.core.spi.ConnectionProvider;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.SQLException;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

/**
 * 基于 JDBC 产品名自动探测目标数据库方言的工厂类，完整覆盖双阶梯 8 套目标数据库。
 *
 * <p>检测顺序严格确保子串更具体的产品优先（{@code mariadb} 优先于 {@code mysql}，
 * {@code kingbase} 优先于 {@code postgresql}）。</p>
 *
 * @author Ateng
 * @since 2026-12-27
 */
public final class DialectDetector {

    private static final List<SqlDialect> ALL_DIALECTS = List.of(
            new PostgresDialect(),
            new MySqlDialect(),
            new MariaDbDialect(),
            new Dm8Dialect(),
            new KingbaseDialect(),
            new OracleDialect(),
            new H2Dialect(),
            new SqliteDialect()
    );

    private DialectDetector() {
    }

    /**
     * 通过 JDBC {@link DatabaseMetaData#getDatabaseProductName()} 探测目标方言。
     *
     * @param connectionProvider 连接提供器
     * @return 匹配的方言适配器
     */
    public static SqlDialect detect(ConnectionProvider connectionProvider) {
        Objects.requireNonNull(connectionProvider, "connectionProvider 不能为空");
        Connection connection = null;
        try {
            connection = connectionProvider.getConnection();
            DatabaseMetaData meta = connection.getMetaData();
            return detectByProductName(meta.getDatabaseProductName());
        } catch (SQLException e) {
            throw new AtengJobException("探测数据库方言失败", e);
        } finally {
            connectionProvider.releaseConnection(connection);
        }
    }

    /**
     * 按 JDBC 产品名称匹配 8 套目标数据库方言（严格保持高优先级前缀匹配顺序）。
     *
     * @param productName 数据库产品名
     * @return 匹配的方言适配器
     */
    public static SqlDialect detectByProductName(String productName) {
        String normalized = productName == null ? "" : productName.trim().toLowerCase(Locale.ROOT);
        if (normalized.contains("mariadb")) {
            return new MariaDbDialect();
        }
        if (normalized.contains("kingbase")) {
            return new KingbaseDialect();
        }
        if (normalized.contains("postgresql") || normalized.contains("postgres")) {
            return new PostgresDialect();
        }
        if (normalized.contains("mysql")) {
            return new MySqlDialect();
        }
        if (normalized.contains("dm dbms") || normalized.contains("dameng") || normalized.equals("dm")
                || normalized.startsWith("dm ") || normalized.contains("dm8")) {
            return new Dm8Dialect();
        }
        if (normalized.contains("oracle")) {
            return new OracleDialect();
        }
        if (normalized.contains("sqlite")) {
            return new SqliteDialect();
        }
        if (normalized.contains("h2")) {
            return new H2Dialect();
        }
        throw new AtengJobException("暂不支持的数据库方言: " + productName);
    }

    /**
     * 按方言规范名或常见别名解析方言实例（供 CLI 与 DDL 导出器使用）。
     *
     * @param dialectName 方言名称或别名
     * @return 对应的方言适配器
     */
    public static SqlDialect forName(String dialectName) {
        if (dialectName == null || dialectName.isBlank()) {
            throw new IllegalArgumentException("方言名称不能为空");
        }
        String normalized = dialectName.trim().toLowerCase(Locale.ROOT);
        return switch (normalized) {
            case "postgresql", "postgres", "pg" -> new PostgresDialect();
            case "mysql", "mysql8" -> new MySqlDialect();
            case "mariadb" -> new MariaDbDialect();
            case "dm8", "dm", "dameng" -> new Dm8Dialect();
            case "kingbase", "kingbasees" -> new KingbaseDialect();
            case "oracle" -> new OracleDialect();
            case "h2" -> new H2Dialect();
            case "sqlite", "sqlite3" -> new SqliteDialect();
            default -> throw new IllegalArgumentException("未知的数据库方言名称: " + dialectName
                    + "（可选值: postgresql, mysql, mariadb, dm8, kingbase, oracle, h2, sqlite）");
        };
    }

    /**
     * 返回全部 8 套受支持数据库方言的固定顺序不可变列表。
     *
     * @return 方言列表
     */
    public static List<SqlDialect> allDialects() {
        return ALL_DIALECTS;
    }
}
