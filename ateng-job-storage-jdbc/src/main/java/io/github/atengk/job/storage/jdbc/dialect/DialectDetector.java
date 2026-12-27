package io.github.atengk.job.storage.jdbc.dialect;

import io.github.atengk.job.core.exception.AtengJobException;
import io.github.atengk.job.core.spi.ConnectionProvider;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.SQLException;
import java.util.Locale;
import java.util.Objects;

/**
 * 基于 JDBC 元数据自动探测目标数据库方言的工厂类。
 *
 * <p>M1-01 骨架仅内置 {@link H2Dialect}，后续双阶梯 8 库方言切片按同一接口平滑扩展。</p>
 *
 * @author Ateng
 * @since 2026-12-27
 */
public final class DialectDetector {

    private DialectDetector() {
    }

    public static SqlDialect detect(ConnectionProvider connectionProvider) {
        Objects.requireNonNull(connectionProvider, "connectionProvider 不能为空");
        Connection connection = null;
        try {
            connection = connectionProvider.getConnection();
            DatabaseMetaData meta = connection.getMetaData();
            String product = meta.getDatabaseProductName();
            String normalized = product == null ? "" : product.toLowerCase(Locale.ROOT);
            if (normalized.contains("h2")) {
                return new H2Dialect();
            }
            throw new AtengJobException("当前骨架版本暂未注册数据库方言适配器: " + product);
        } catch (SQLException e) {
            throw new AtengJobException("探测数据库方言失败", e);
        } finally {
            connectionProvider.releaseConnection(connection);
        }
    }
}
