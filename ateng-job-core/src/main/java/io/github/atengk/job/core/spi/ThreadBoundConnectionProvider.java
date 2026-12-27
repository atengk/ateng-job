package io.github.atengk.job.core.spi;

import io.github.atengk.job.core.exception.AtengJobException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * 基于轻量 {@link ThreadLocal} 绑定单条 JDBC 连接的纯 Java 事务桥接器。
 *
 * <p>用于零 Spring 场景下验证与运行 {@code TransactionalEnqueue}：
 * 业务 SQL 与 {@code ateng-job} 入队操作共享同一物理连接与事务边界，
 * 注册的 {@code afterCommit} 钩子仅在最外层事务成功提交并释放连接后按序执行，
 * 回滚时自动丢弃全部钩子且无条件清理 {@link ThreadLocal}。
 * {@link ThreadLocal} 仅保存连接引用与钩子列表，避免虚拟线程场景缓存大对象。</p>
 *
 * @author Ateng
 * @since 2026-12-27
 */
public final class ThreadBoundConnectionProvider implements ConnectionProvider {

    private static final Logger log = LoggerFactory.getLogger(ThreadBoundConnectionProvider.class);

    private final DataSource dataSource;
    private final ThreadLocal<ActiveTransaction> activeTransaction = new ThreadLocal<>();

    public ThreadBoundConnectionProvider(DataSource dataSource) {
        this.dataSource = Objects.requireNonNull(dataSource, "dataSource 不能为空");
    }

    /**
     * 在当前线程事务中执行带返回值的数据库操作；若已存在活跃事务则自动加入外层事务边界。
     *
     * @param callback 待执行逻辑，不可为空
     * @param <T>      返回值类型
     * @return 回调返回值
     */
    public <T> T executeInTransaction(SqlCallback<T> callback) {
        Objects.requireNonNull(callback, "callback 不能为空");
        ActiveTransaction existing = activeTransaction.get();
        if (existing != null) {
            try {
                return callback.execute();
            } catch (SQLException e) {
                existing.rollbackOnly = true;
                throw new AtengJobException("执行事务内 SQL 操作失败", e);
            } catch (RuntimeException | Error ex) {
                existing.rollbackOnly = true;
                throw ex;
            }
        }

        // 1. 开启最外层事务并将连接绑定至当前线程
        Connection conn = null;
        boolean previousAutoCommit = true;
        boolean manualTxStarted = false;
        ActiveTransaction tx = null;
        boolean committed = false;
        List<Runnable> hooksToRun = List.of();
        try {
            conn = dataSource.getConnection();
            previousAutoCommit = conn.getAutoCommit();
            if (previousAutoCommit) {
                conn.setAutoCommit(false);
            }
            manualTxStarted = true;
            tx = new ActiveTransaction(conn);
            activeTransaction.set(tx);

            T result = callback.execute();
            if (tx.rollbackOnly) {
                throw new AtengJobException("嵌套事务已标记为仅回滚，外层事务无法提交");
            }
            conn.commit();
            committed = true;
            hooksToRun = new ArrayList<>(tx.afterCommitHooks);
            tx.afterCommitHooks.clear();
            return result;
        } catch (Throwable ex) {
            // 2. 任意异常（含 AssertionError）统一回滚并丢弃全部 afterCommit 钩子
            if (tx != null) {
                tx.afterCommitHooks.clear();
            }
            if (manualTxStarted) {
                rollbackQuietly(conn);
            }
            if (ex instanceof SQLException sqlEx) {
                throw new AtengJobException("执行数据库事务失败", sqlEx);
            }
            if (ex instanceof RuntimeException runtimeEx) {
                throw runtimeEx;
            }
            if (ex instanceof Error err) {
                throw err;
            }
            throw new AtengJobException("执行数据库事务失败", ex);
        } finally {
            // 3. 在触发 afterCommit 回调前无条件清理 ThreadLocal 并释放连接，保证回调可见已提交数据
            if (tx != null) {
                activeTransaction.remove();
            }
            restoreAutoCommitQuietly(conn, previousAutoCommit);
            closeQuietly(conn);
            if (committed) {
                runAfterCommitHooks(hooksToRun);
            }
        }
    }

    /**
     * 在当前线程事务中执行无返回值的数据库操作。
     *
     * @param action 待执行逻辑，不可为空
     */
    public void runInTransaction(SqlAction action) {
        Objects.requireNonNull(action, "action 不能为空");
        executeInTransaction(() -> {
            action.execute();
            return null;
        });
    }

    @Override
    public Connection getConnection() throws SQLException {
        ActiveTransaction current = activeTransaction.get();
        if (current != null) {
            return current.connection;
        }
        return dataSource.getConnection();
    }

    @Override
    public void releaseConnection(Connection connection) {
        if (connection == null) {
            return;
        }
        ActiveTransaction current = activeTransaction.get();
        if (current != null && current.connection == connection) {
            // 事务内借用的连接由最外层 executeInTransaction 统一提交、回滚与关闭
            return;
        }
        closeQuietly(connection);
    }

    @Override
    public boolean isTransactionActive() {
        return activeTransaction.get() != null;
    }

    @Override
    public void afterCommit(Runnable action) {
        Objects.requireNonNull(action, "action 不能为空");
        ActiveTransaction current = activeTransaction.get();
        if (current != null) {
            current.afterCommitHooks.add(action);
        } else {
            action.run();
        }
    }

    private static void runAfterCommitHooks(List<Runnable> hooks) {
        for (Runnable hook : hooks) {
            try {
                hook.run();
            } catch (RuntimeException ex) {
                // 事务已提交成功，单个旁路回调异常不得掩盖提交结果或阻断其余回调
                log.warn("ateng-job 事务提交后回调执行异常", ex);
            }
        }
    }

    private static void rollbackQuietly(Connection conn) {
        if (conn == null) {
            return;
        }
        try {
            conn.rollback();
        } catch (SQLException ignored) {
            // 保留原始主流程异常
        }
    }

    private static void restoreAutoCommitQuietly(Connection conn, boolean autoCommit) {
        if (conn == null) {
            return;
        }
        try {
            if (conn.getAutoCommit() != autoCommit) {
                conn.setAutoCommit(autoCommit);
            }
        } catch (SQLException ignored) {
            // 连接已关闭或失效时忽略恢复异常
        }
    }

    private static void closeQuietly(Connection conn) {
        if (conn == null) {
            return;
        }
        try {
            conn.close();
        } catch (SQLException ignored) {
            // 释放连接时的次要异常不覆盖主流程结果
        }
    }

    /**
     * 事务内带返回值回调接口。
     *
     * @param <T> 返回值类型
     */
    @FunctionalInterface
    public interface SqlCallback<T> {
        T execute() throws SQLException;
    }

    /**
     * 事务内无返回值回调接口。
     */
    @FunctionalInterface
    public interface SqlAction {
        void execute() throws SQLException;
    }

    private static final class ActiveTransaction {
        private final Connection connection;
        private final List<Runnable> afterCommitHooks = new ArrayList<>();
        private boolean rollbackOnly = false;

        private ActiveTransaction(Connection connection) {
            this.connection = connection;
        }
    }
}
