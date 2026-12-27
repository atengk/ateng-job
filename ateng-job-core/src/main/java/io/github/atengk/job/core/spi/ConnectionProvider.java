package io.github.atengk.job.core.spi;

import java.sql.Connection;
import java.sql.SQLException;

/**
 * 宿主 JDBC 连接与事务桥接 SPI，隔离纯内核与 Spring {@code DataSourceUtils}。
 *
 * @author Ateng
 * @since 2026-12-27
 */
@FunctionalInterface
public interface ConnectionProvider {

    /**
     * 获取当前操作可用的 JDBC 连接。
     *
     * @return 打开的数据库连接
     * @throws SQLException 获取连接失败时抛出
     */
    Connection getConnection() throws SQLException;

    /**
     * 释放通过 {@link #getConnection()} 获取的连接；宿主事务绑定连接可在此保持打开。
     *
     * @param connection 待释放连接
     */
    default void releaseConnection(Connection connection) {
        if (connection == null) {
            return;
        }
        try {
            connection.close();
        } catch (SQLException ignored) {
            // 释放连接时的次要异常交由调用方主流程结果主导
        }
    }
}
