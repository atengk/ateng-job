package io.github.atengk.job.storage.jdbc.dialect;

import java.sql.DatabaseMetaData;
import java.sql.SQLException;

/**
 * 数据库方言自动探测上下文，封装 JDBC {@link DatabaseMetaData} 的产品名、版本与连接地址，
 * 供 {@link SqlDialectProvider} 按精细化维度识别目标数据库。
 *
 * @param databaseProductName    JDBC 数据库产品名称，非空（为空时归一化为空串）
 * @param databaseProductVersion JDBC 数据库版本描述文本，非空（为空时归一化为空串）
 * @param databaseMajorVersion   数据库主版本号（不可获取时为 {@code -1}）
 * @param databaseMinorVersion   数据库次版本号（不可获取时为 {@code -1}）
 * @param jdbcUrl                JDBC 连接 URL（不可获取时为空串）
 * @author Ateng
 * @since 2026-12-28
 */
public record DialectDetectionContext(
        String databaseProductName,
        String databaseProductVersion,
        int databaseMajorVersion,
        int databaseMinorVersion,
        String jdbcUrl
) {

    public DialectDetectionContext {
        databaseProductName = databaseProductName == null ? "" : databaseProductName.trim();
        databaseProductVersion = databaseProductVersion == null ? "" : databaseProductVersion.trim();
        jdbcUrl = jdbcUrl == null ? "" : jdbcUrl.trim();
    }

    /**
     * 仅依据数据库产品名称构造探测上下文。
     *
     * @param productName JDBC 产品名称
     * @return 探测上下文
     */
    public static DialectDetectionContext ofProductName(String productName) {
        return new DialectDetectionContext(productName, "", -1, -1, "");
    }

    /**
     * 从 JDBC {@link DatabaseMetaData} 安全提取完整探测上下文；部分驱动未实现可选元信息方法时自动降级忽略。
     *
     * @param meta JDBC 数据库元数据
     * @return 探测上下文
     * @throws SQLException 读取核心产品名失败时抛出
     */
    public static DialectDetectionContext fromMetaData(DatabaseMetaData meta) throws SQLException {
        String productName = meta.getDatabaseProductName();
        String productVersion = safeString(meta::getDatabaseProductVersion);
        int majorVersion = safeInt(meta::getDatabaseMajorVersion);
        int minorVersion = safeInt(meta::getDatabaseMinorVersion);
        String url = safeString(meta::getURL);
        return new DialectDetectionContext(productName, productVersion, majorVersion, minorVersion, url);
    }

    private static String safeString(SqlStringSupplier supplier) {
        try {
            String value = supplier.get();
            return value == null ? "" : value;
        } catch (SQLException | AbstractMethodError | UnsupportedOperationException ignored) {
            return "";
        }
    }

    private static int safeInt(SqlIntSupplier supplier) {
        try {
            return supplier.get();
        } catch (SQLException | AbstractMethodError | UnsupportedOperationException ignored) {
            return -1;
        }
    }

    @FunctionalInterface
    private interface SqlStringSupplier {
        String get() throws SQLException;
    }

    @FunctionalInterface
    private interface SqlIntSupplier {
        int get() throws SQLException;
    }
}
