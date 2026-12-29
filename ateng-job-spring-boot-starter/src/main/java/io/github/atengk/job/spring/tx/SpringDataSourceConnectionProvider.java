package io.github.atengk.job.spring.tx;

import io.github.atengk.job.core.spi.ConnectionProvider;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.datasource.ConnectionHolder;
import org.springframework.jdbc.datasource.DataSourceUtils;
import org.springframework.jdbc.datasource.DelegatingDataSource;
import org.springframework.jdbc.datasource.TransactionAwareDataSourceProxy;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * 基于 Spring {@link DataSourceUtils} 与 {@link TransactionSynchronizationManager} 的
 * {@link ConnectionProvider} 桥接实现。
 *
 * <p>在多数据源宿主中严格区分“当前 {@code dataSource} 参与的本源活跃事务”与“线程上其他数据源的活跃事务”：
 * <ul>
 *   <li>当本源数据源处于活跃 Spring 事务（兼容 {@link DelegatingDataSource} / {@link TransactionAwareDataSourceProxy}
 *       / {@code LazyConnectionDataSourceProxy} 双向代理包装）时，复用宿主事务绑定连接，并将
 *       {@code ScheduleWakeupNotifier} 唤醒严格推迟到 {@link TransactionSynchronization#afterCommit()} 阶段；</li>
 *   <li>当仅存在异库事务或非事务同步（如 {@code Propagation.SUPPORTS}/{@code NOT_SUPPORTED}）时，
 *       绕过 {@link DataSourceUtils} 直接获取并及时归还独立连接，避免将专用调度库连接误绑至异库事务同步，
 *       并立即执行 {@link #afterCommit(Runnable)} 回调。</li>
 * </ul>
 * M1 聚焦标准 Spring JDBC / JPA 本地事务管理器，不承诺跨库 JTA/XA 分布式事务语义。</p>
 *
 * @author Ateng
 * @since 2026-12-27
 */
public final class SpringDataSourceConnectionProvider implements ConnectionProvider {

    private static final Logger log = LoggerFactory.getLogger(SpringDataSourceConnectionProvider.class);

    private final DataSource dataSource;
    private final DataSource directConnectionSource;

    public SpringDataSourceConnectionProvider(DataSource dataSource) {
        this.dataSource = Objects.requireNonNull(dataSource, "dataSource 不能为空");
        this.directConnectionSource = unwrapTransactionAwareProxy(dataSource);
    }

    @Override
    public Connection getConnection() throws SQLException {
        ActiveTransactionBinding binding = findActiveTransactionBinding();
        if (binding != null) {
            return DataSourceUtils.doGetConnection(binding.resourceKey());
        }
        if (TransactionSynchronizationManager.isActualTransactionActive() && log.isDebugEnabled()) {
            log.debug("检测到当前线程存在其他数据源的活跃事务，当前 ateng-job 数据源未参与其中，将使用独立短事务连接执行");
        }
        // 非本源活跃事务时绕过 DataSourceUtils，防止异库 isSynchronizationActive()==true 误将本库连接滞留绑定在线程上
        return directConnectionSource.getConnection();
    }

    @Override
    public void releaseConnection(Connection connection) {
        if (connection == null) {
            return;
        }
        ActiveTransactionBinding binding = findActiveTransactionBinding();
        if (binding != null && DataSourceUtils.isConnectionTransactional(connection, binding.resourceKey())) {
            DataSourceUtils.releaseConnection(connection, binding.resourceKey());
            return;
        }
        try {
            DataSourceUtils.doCloseConnection(connection, directConnectionSource);
        } catch (SQLException ex) {
            log.debug("关闭非事务独立 JDBC 连接失败，已忽略", ex);
        }
    }

    @Override
    public boolean isTransactionActive() {
        return findActiveTransactionBinding() != null;
    }

    @Override
    public void afterCommit(Runnable action) {
        Objects.requireNonNull(action, "action 不能为空");
        if (isTransactionActive() && TransactionSynchronizationManager.isSynchronizationActive()) {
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

    /**
     * 定位当前线程上绑定至 {@link #dataSource}（含代理包装链）且真正处于事务激活态的 {@link ConnectionHolder}。
     */
    private ActiveTransactionBinding findActiveTransactionBinding() {
        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            return null;
        }

        // 1. 正向快路径：沿 dataSource 自身及 DelegatingDataSource 目标链查找直接绑定的 ConnectionHolder
        List<DataSource> selfChain = collectDelegatingChain(dataSource);
        for (DataSource candidate : selfChain) {
            Object resource = TransactionSynchronizationManager.getResource(candidate);
            if (resource instanceof ConnectionHolder holder && isHolderTransactionActive(holder)) {
                return new ActiveTransactionBinding(candidate, holder);
            }
        }

        // 2. 反向代理兜底：兼容事务管理器绑定在 DelegatingDataSource 代理上、而引擎持有底层目标数据源的装配形态
        Map<Object, Object> resourceMap = TransactionSynchronizationManager.getResourceMap();
        if (resourceMap.isEmpty()) {
            return null;
        }
        Set<DataSource> selfSet = Collections.newSetFromMap(new IdentityHashMap<>(selfChain.size()));
        selfSet.addAll(selfChain);
        for (Map.Entry<Object, Object> entry : resourceMap.entrySet()) {
            if (entry.getKey() instanceof DelegatingDataSource boundDelegating
                    && entry.getValue() instanceof ConnectionHolder holder
                    && sharesAnyDataSource(boundDelegating, selfSet)
                    && isHolderTransactionActive(holder)) {
                return new ActiveTransactionBinding(boundDelegating, holder);
            }
        }
        return null;
    }

    /**
     * 通过公开 Spring/JDBC API 判定 {@link ConnectionHolder} 是否真正处于事务态（{@code autoCommit == false}）。
     *
     * <p>由于 Spring {@code ConnectionHolder#isTransactionActive()} 为 {@code protected}，且外部
     * {@code JdbcTemplate} 在异库同步下可能绑定 {@code autoCommit == true} 的非事务 {@code ConnectionHolder}，
     * 因此结合 {@code !isVoid()}、句柄非空与 {@code !conn.getAutoCommit()} 做无反射精准甄别。</p>
     */
    private static boolean isHolderTransactionActive(ConnectionHolder holder) {
        if (holder == null || holder.isVoid() || holder.getConnectionHandle() == null) {
            return false;
        }
        try {
            Connection connection = holder.getConnection();
            return connection != null && !connection.getAutoCommit();
        } catch (SQLException ex) {
            log.debug("检测 Spring ConnectionHolder 连接事务状态失败，按非本源活跃事务处理", ex);
            return false;
        }
    }

    private static List<DataSource> collectDelegatingChain(DataSource root) {
        List<DataSource> chain = new ArrayList<>(2);
        Set<DataSource> visited = Collections.newSetFromMap(new IdentityHashMap<>(4));
        DataSource current = root;
        while (current != null && visited.add(current)) {
            chain.add(current);
            if (current instanceof DelegatingDataSource delegating) {
                current = delegating.getTargetDataSource();
            } else {
                break;
            }
        }
        return chain;
    }

    private static boolean sharesAnyDataSource(DelegatingDataSource root, Set<DataSource> targets) {
        Set<DataSource> visited = Collections.newSetFromMap(new IdentityHashMap<>(4));
        DataSource current = root;
        while (current != null && visited.add(current)) {
            if (targets.contains(current)) {
                return true;
            }
            if (current instanceof DelegatingDataSource delegating) {
                current = delegating.getTargetDataSource();
            } else {
                break;
            }
        }
        return false;
    }

    /**
     * 解包 {@link TransactionAwareDataSourceProxy}，避免非本源事务路径调用 {@code getConnection()} 时
     * 再次绕回 {@link DataSourceUtils} 误绑定异库事务同步。
     */
    private static DataSource unwrapTransactionAwareProxy(DataSource source) {
        Set<DataSource> visited = Collections.newSetFromMap(new IdentityHashMap<>(4));
        DataSource current = source;
        while (current instanceof TransactionAwareDataSourceProxy proxy && visited.add(current)) {
            DataSource target = proxy.getTargetDataSource();
            if (target == null) {
                break;
            }
            current = target;
        }
        return current;
    }

    private record ActiveTransactionBinding(DataSource resourceKey, ConnectionHolder holder) {
    }
}
