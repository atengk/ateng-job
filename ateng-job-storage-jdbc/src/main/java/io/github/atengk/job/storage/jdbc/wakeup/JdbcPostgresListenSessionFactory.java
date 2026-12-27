package io.github.atengk.job.storage.jdbc.wakeup;

import io.github.atengk.job.core.spi.ConnectionProvider;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 零编译期驱动依赖的 PostgreSQL JDBC {@code LISTEN/NOTIFY} 会话工厂。
 *
 * <p>严格遵守内核层依赖白名单（仅 JDK 17 标准库 + {@code slf4j-api}），运行时通过反射解包
 * {@code org.postgresql.PGConnection} 读取异步通知；当运行在非 PostgreSQL 数据库或类路径缺少
 * pgjdbc 驱动时抛出 {@link SQLFeatureNotSupportedException}，交由上层无感降级回自适应轮询。</p>
 *
 * @author Ateng
 * @since 2026-12-27
 */
public final class JdbcPostgresListenSessionFactory implements PostgresListenSessionFactory {

    private static final String PG_CONNECTION_CLASS = "org.postgresql.PGConnection";
    private static final String PG_NOTIFY_SQL = "SELECT pg_notify(?, ?)";

    private final ConnectionProvider listenConnectionProvider;
    private final ConnectionProvider notifyConnectionProvider;

    public JdbcPostgresListenSessionFactory(ConnectionProvider connectionProvider) {
        this(connectionProvider, connectionProvider);
    }

    public JdbcPostgresListenSessionFactory(ConnectionProvider listenConnectionProvider,
                                            ConnectionProvider notifyConnectionProvider) {
        this.listenConnectionProvider = Objects.requireNonNull(
                listenConnectionProvider, "listenConnectionProvider 不能为空");
        this.notifyConnectionProvider = Objects.requireNonNull(
                notifyConnectionProvider, "notifyConnectionProvider 不能为空");
    }

    @Override
    public PostgresListenSession openListenSession() throws SQLException {
        Connection conn = listenConnectionProvider.getConnection();
        boolean originalAutoCommit = true;
        boolean handedOff = false;
        try {
            originalAutoCommit = conn.getAutoCommit();
            // LISTEN 必须运行在自动提交会话上，防止空闲长事务阻塞 PostgreSQL VACUUM
            if (!originalAutoCommit) {
                conn.setAutoCommit(true);
            }
            Class<?> pgConnClass = loadPgConnectionClass(conn);
            if (!conn.isWrapperFor(pgConnClass)) {
                throw new SQLFeatureNotSupportedException("当前 JDBC 连接不支持 org.postgresql.PGConnection，自动降级轮询");
            }
            Object pgConn = conn.unwrap(pgConnClass);
            Method getNotificationsTimeout = findMethodOrNull(pgConnClass, "getNotifications", int.class);
            Method getNotificationsNoArg = findMethodOrNull(pgConnClass, "getNotifications");
            if (getNotificationsTimeout == null && getNotificationsNoArg == null) {
                throw new SQLFeatureNotSupportedException("当前 PGConnection 缺少 getNotifications 方法，自动降级轮询");
            }
            handedOff = true;
            return new ReflectiveJdbcListenSession(
                    listenConnectionProvider,
                    conn,
                    originalAutoCommit,
                    pgConn,
                    getNotificationsTimeout,
                    getNotificationsNoArg
            );
        } finally {
            if (!handedOff) {
                restoreAutoCommitQuietly(conn, originalAutoCommit);
                listenConnectionProvider.releaseConnection(conn);
            }
        }
    }

    @Override
    public void sendNotify(String channel, String payload) throws SQLException {
        Connection conn = null;
        try {
            conn = notifyConnectionProvider.getConnection();
            try (PreparedStatement ps = conn.prepareStatement(PG_NOTIFY_SQL)) {
                ps.setString(1, channel);
                ps.setString(2, payload);
                ps.execute();
            }
        } finally {
            notifyConnectionProvider.releaseConnection(conn);
        }
    }

    private static Class<?> loadPgConnectionClass(Connection conn) throws SQLFeatureNotSupportedException {
        ClassLoader connLoader = conn.getClass().getClassLoader();
        try {
            return Class.forName(PG_CONNECTION_CLASS, false, connLoader);
        } catch (ClassNotFoundException ignored) {
            try {
                return Class.forName(PG_CONNECTION_CLASS);
            } catch (ClassNotFoundException e) {
                throw new SQLFeatureNotSupportedException("类路径未检测到 PostgreSQL JDBC 驱动，自动降级轮询", e);
            }
        }
    }

    private static Method findMethodOrNull(Class<?> type, String name, Class<?>... parameterTypes) {
        try {
            return type.getMethod(name, parameterTypes);
        } catch (NoSuchMethodException e) {
            return null;
        }
    }

    private static void restoreAutoCommitQuietly(Connection conn, boolean autoCommit) {
        try {
            if (!conn.isClosed() && conn.getAutoCommit() != autoCommit) {
                conn.setAutoCommit(autoCommit);
            }
        } catch (SQLException ignored) {
            // 连接失效时跳过恢复
        }
    }

    private static final class ReflectiveJdbcListenSession implements PostgresListenSession {

        private final ConnectionProvider provider;
        private final Connection connection;
        private final boolean originalAutoCommit;
        private final Object pgConnection;
        private final Method getNotificationsTimeout;
        private final Method getNotificationsNoArg;
        private final AtomicBoolean closed = new AtomicBoolean(false);

        private volatile String listenedChannel;
        private volatile Method getNameMethod;
        private volatile Method getParameterMethod;

        private ReflectiveJdbcListenSession(ConnectionProvider provider,
                                            Connection connection,
                                            boolean originalAutoCommit,
                                            Object pgConnection,
                                            Method getNotificationsTimeout,
                                            Method getNotificationsNoArg) {
            this.provider = provider;
            this.connection = connection;
            this.originalAutoCommit = originalAutoCommit;
            this.pgConnection = pgConnection;
            this.getNotificationsTimeout = getNotificationsTimeout;
            this.getNotificationsNoArg = getNotificationsNoArg;
        }

        @Override
        public void listen(String channel) throws SQLException {
            this.listenedChannel = channel;
            try (Statement stmt = connection.createStatement()) {
                stmt.execute("LISTEN " + channel);
            }
        }

        @Override
        public List<String> pollPayloads(int timeoutMillis) throws SQLException {
            if (closed.get() || connection.isClosed()) {
                throw new SQLException("PostgreSQL LISTEN 连接已关闭", "08003");
            }
            // 严禁传入 0 给 pgjdbc getNotifications(0) 以防永久阻塞无法响应关闭
            int effectiveTimeoutMs = Math.max(1, timeoutMillis);
            Object rawArray;
            try {
                if (getNotificationsTimeout != null) {
                    rawArray = getNotificationsTimeout.invoke(pgConnection, effectiveTimeoutMs);
                } else {
                    // 无带参版本驱动需通过轻量查询触发底层套接字排空；空结果时短暂休眠避免 CPU 忙等
                    ping();
                    rawArray = getNotificationsNoArg.invoke(pgConnection);
                    if (!(rawArray instanceof Object[] arr) || arr.length == 0) {
                        try {
                            Thread.sleep(effectiveTimeoutMs);
                        } catch (InterruptedException ie) {
                            Thread.currentThread().interrupt();
                        }
                        return List.of();
                    }
                }
            } catch (InvocationTargetException e) {
                Throwable target = e.getTargetException();
                if (target instanceof SQLException sqlEx) {
                    throw sqlEx;
                }
                throw new SQLException("读取 PostgreSQL LISTEN 通知失败", target);
            } catch (IllegalAccessException e) {
                throw new SQLFeatureNotSupportedException("无法反射访问 PGConnection.getNotifications", e);
            }

            if (!(rawArray instanceof Object[] notifications) || notifications.length == 0) {
                return List.of();
            }

            List<String> payloads = new ArrayList<>(notifications.length);
            for (Object notification : notifications) {
                if (notification == null) {
                    continue;
                }
                try {
                    Method nameM = resolveNameMethod(notification.getClass());
                    Method paramM = resolveParameterMethod(notification.getClass());
                    String name = (String) nameM.invoke(notification);
                    String parameter = (String) paramM.invoke(notification);
                    if (listenedChannel == null || listenedChannel.equals(name)) {
                        if (parameter != null && !parameter.isBlank()) {
                            payloads.add(parameter);
                        }
                    }
                } catch (Exception e) {
                    throw new SQLException("解析 PGNotification 负载失败", e);
                }
            }
            return payloads;
        }

        @Override
        public void ping() throws SQLException {
            try (Statement stmt = connection.createStatement()) {
                stmt.execute("SELECT 1");
            }
        }

        @Override
        public void close() {
            if (!closed.compareAndSet(false, true)) {
                return;
            }
            String ch = this.listenedChannel;
            try {
                if (ch != null && !connection.isClosed()) {
                    try (Statement stmt = connection.createStatement()) {
                        stmt.execute("UNLISTEN " + ch);
                    } catch (SQLException ignored) {
                        // 连接已损坏时忽略 UNLISTEN 异常
                    }
                }
            } catch (SQLException ignored) {
                // 忽略连接状态探测异常
            } finally {
                restoreAutoCommitQuietly(connection, originalAutoCommit);
                provider.releaseConnection(connection);
            }
        }

        private Method resolveNameMethod(Class<?> notificationType) throws NoSuchMethodException {
            Method cached = this.getNameMethod;
            if (cached == null) {
                cached = notificationType.getMethod("getName");
                this.getNameMethod = cached;
            }
            return cached;
        }

        private Method resolveParameterMethod(Class<?> notificationType) throws NoSuchMethodException {
            Method cached = this.getParameterMethod;
            if (cached == null) {
                cached = notificationType.getMethod("getParameter");
                this.getParameterMethod = cached;
            }
            return cached;
        }
    }
}
