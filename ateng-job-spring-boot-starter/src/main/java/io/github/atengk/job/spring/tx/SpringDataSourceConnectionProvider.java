package io.github.atengk.job.spring.tx;

import io.github.atengk.job.core.spi.ConnectionProvider;
import org.springframework.jdbc.datasource.DataSourceUtils;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import javax.sql.DataSource;
import java.sql.Connection;
import java.util.Objects;

/**
 * 基于 Spring {@link DataSourceUtils} 与 {@link TransactionSynchronizationManager} 的
 * {@link ConnectionProvider} 桥接实现。
 *
 * <p>在宿主 {@code @Transactional} 方法内复用同一个 JDBC 连接，并将 {@code ScheduleWakeupNotifier}
 * 唤醒严格推迟到 {@link TransactionSynchronization#afterCommit()} 阶段，确保业务回滚时零误唤醒。</p>
 *
 * @author Ateng
 * @since 2026-12-27
 */
public final class SpringDataSourceConnectionProvider implements ConnectionProvider {

    private final DataSource dataSource;

    public SpringDataSourceConnectionProvider(DataSource dataSource) {
        this.dataSource = Objects.requireNonNull(dataSource, "dataSource 不能为空");
    }

    @Override
    public Connection getConnection() {
        return DataSourceUtils.getConnection(dataSource);
    }

    @Override
    public void releaseConnection(Connection connection) {
        if (connection != null) {
            DataSourceUtils.releaseConnection(connection, dataSource);
        }
    }

    @Override
    public boolean isTransactionActive() {
        return TransactionSynchronizationManager.isActualTransactionActive();
    }

    @Override
    public void afterCommit(Runnable action) {
        Objects.requireNonNull(action, "action 不能为空");
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    action.run();
                }
            });
            return;
        }
        action.run();
    }
}
