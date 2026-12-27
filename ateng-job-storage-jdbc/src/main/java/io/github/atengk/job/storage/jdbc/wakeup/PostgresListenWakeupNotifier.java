package io.github.atengk.job.storage.jdbc.wakeup;

import io.github.atengk.job.core.spi.ConnectionProvider;
import io.github.atengk.job.core.spi.DataSourceConnectionProvider;
import io.github.atengk.job.core.spi.ScheduleWakeupNotifier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.sql.DataSource;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import java.util.regex.Pattern;

/**
 * 接缝二可选 PostgreSQL {@code LISTEN/NOTIFY} 跨节点唤醒适配器，内置连接中断重连与
 * PgBouncer 事务池受限自动无感降级护栏。
 *
 * <p><strong>部署前置说明（ADR-0006）</strong>：启用 PostgreSQL 原生 {@code LISTEN/NOTIFY} 跨节点实时唤醒
 * 需使用直连数据库会话或连接池的 Session Pooling 模式；若位于 PgBouncer 事务池（Transaction Pooling）
 * 或非 PostgreSQL 数据源下，本适配器会自动无感降级回本地通知 + 引擎自适应退避轮询，确保零丢任务。</p>
 *
 * <p>核心架构与韧性不变量：</p>
 * <ol>
 *   <li>{@link #notifyDue(String)} 永远先触发本 JVM 内订阅者（零网络延迟），再尽力发送
 *       {@code SELECT pg_notify(channel, workerGroup)}；发送异常绝不向上抛出污染业务入队事务；</li>
 *   <li>通道标识符强制全小写 {@code [a-z_][a-z0-9_]{0,62}}，避免未加引号 {@code LISTEN} 被 PostgreSQL 折小写
 *       而 {@code pg_notify} 区分大小写导致的静默失效；</li>
 *   <li>监听长连接按需在首次 {@link #subscribe(String, Runnable)} 时启动，全链路使用
 *       {@link ReentrantLock} + {@link Condition}（零 {@code synchronized}），原生兼容虚拟线程；</li>
 *   <li>遇网络断连时自动切入 {@link ListenerMode#DEGRADED_RETRYING}，先触发补偿唤醒再按指数退避重连；
 *       遇 PgBouncer 事务池拒绝或非 PG 数据源时切入 {@link ListenerMode#DEGRADED_FALLBACK_ONLY}，停止无效重连。</li>
 * </ol>
 *
 * @author Ateng
 * @since 2026-12-27
 */
public final class PostgresListenWakeupNotifier implements ScheduleWakeupNotifier, AutoCloseable {

    /**
     * 默认 PostgreSQL 唤醒通道名称（全小写合法标识符）。
     */
    public static final String DEFAULT_CHANNEL = "ateng_job_wakeup";

    private static final Logger log = LoggerFactory.getLogger(PostgresListenWakeupNotifier.class);
    /**
     * 强制全小写，确保无引号 {@code LISTEN} 与区分大小写的 {@code pg_notify(channel, payload)} 严格一致。
     */
    private static final Pattern VALID_CHANNEL_PATTERN = Pattern.compile("^[a-z_][a-z0-9_]{0,62}$");

    private final PostgresListenSessionFactory sessionFactory;
    private final String channel;
    private final Duration pollTimeout;
    private final Duration pingInterval;
    private final Duration initialReconnectBackoff;
    private final Duration maxReconnectBackoff;

    private final ConcurrentHashMap<String, CopyOnWriteArrayList<Runnable>> listenersByGroup = new ConcurrentHashMap<>();
    private final AtomicReference<ListenerMode> mode = new AtomicReference<>(ListenerMode.IDLE);
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final AtomicBoolean permanentFallbackLogged = new AtomicBoolean(false);

    private final ReentrantLock lifecycleLock = new ReentrantLock();
    private final Condition stopCondition = lifecycleLock.newCondition();

    private volatile Thread listenThread;
    private volatile PostgresListenSession activeSession;

    public PostgresListenWakeupNotifier(DataSource dataSource) {
        this(builder(dataSource));
    }

    public PostgresListenWakeupNotifier(ConnectionProvider connectionProvider) {
        this(builder(connectionProvider));
    }

    private PostgresListenWakeupNotifier(Builder builder) {
        this.sessionFactory = Objects.requireNonNull(builder.sessionFactory, "sessionFactory 不能为空");
        this.channel = validateChannel(builder.channel);
        this.pollTimeout = requireAtLeastOneMillis(builder.pollTimeout, "pollTimeout");
        this.pingInterval = requireAtLeastOneMillis(builder.pingInterval, "pingInterval");
        this.initialReconnectBackoff = requireAtLeastOneMillis(
                builder.initialReconnectBackoff, "initialReconnectBackoff");
        this.maxReconnectBackoff = requireAtLeastOneMillis(builder.maxReconnectBackoff, "maxReconnectBackoff");
        if (this.maxReconnectBackoff.compareTo(this.initialReconnectBackoff) < 0) {
            throw new IllegalArgumentException("maxReconnectBackoff 不能小于 initialReconnectBackoff");
        }
    }

    public static Builder builder(DataSource dataSource) {
        Objects.requireNonNull(dataSource, "dataSource 不能为空");
        return new Builder(new JdbcPostgresListenSessionFactory(new DataSourceConnectionProvider(dataSource)));
    }

    public static Builder builder(ConnectionProvider connectionProvider) {
        Objects.requireNonNull(connectionProvider, "connectionProvider 不能为空");
        return new Builder(new JdbcPostgresListenSessionFactory(connectionProvider));
    }

    public static Builder builder(PostgresListenSessionFactory sessionFactory) {
        return new Builder(sessionFactory);
    }

    /**
     * 获取当前监听通道的运行与降级状态。
     *
     * @return 当前监听模式
     */
    public ListenerMode mode() {
        return mode.get();
    }

    public String channel() {
        return channel;
    }

    @Override
    public void notifyDue(String workerGroup) {
        if (workerGroup == null || workerGroup.isBlank() || closed.get()) {
            return;
        }
        // 1. 始终先唤醒本 JVM 内监听者，确保同节点零网络延迟且降级时不受影响
        dispatchLocal(workerGroup);

        // 2. 非永久降级模式下尽力广播 pg_notify；唤醒信号丢失绝不影响正确性，异常严禁外泄
        ListenerMode currentMode = mode.get();
        if (currentMode == ListenerMode.DEGRADED_FALLBACK_ONLY || currentMode == ListenerMode.CLOSED) {
            return;
        }
        try {
            sessionFactory.sendNotify(channel, workerGroup);
        } catch (SQLException ex) {
            if (isPermanentRestriction(ex)) {
                enterPermanentFallback("发送 pg_notify 检测到受限或非 PostgreSQL 环境", ex);
            } else {
                log.debug("ateng-job PostgreSQL pg_notify 临时发送失败，将由自适应轮询兜底: channel={}, group={}",
                        channel, workerGroup, ex);
            }
        } catch (Exception ex) {
            log.debug("ateng-job PostgreSQL pg_notify 发生非预期异常，将由自适应轮询兜底: channel={}, group={}",
                    channel, workerGroup, ex);
        }
    }

    @Override
    public AutoCloseable subscribe(String workerGroup, Runnable listener) {
        Objects.requireNonNull(workerGroup, "workerGroup 不能为空");
        Objects.requireNonNull(listener, "listener 不能为空");
        CopyOnWriteArrayList<Runnable> listeners = listenersByGroup.computeIfAbsent(
                workerGroup, key -> new CopyOnWriteArrayList<>());
        listeners.add(listener);
        ensureListenThreadStarted();
        return () -> listeners.remove(listener);
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        mode.set(ListenerMode.CLOSED);

        lifecycleLock.lock();
        try {
            stopCondition.signalAll();
        } finally {
            lifecycleLock.unlock();
        }

        Thread thread = this.listenThread;
        if (thread != null && thread != Thread.currentThread()) {
            thread.interrupt();
            long gracefulJoinMs = Math.min(3000L, Math.max(1000L, pollTimeout.toMillis() + 500L));
            try {
                thread.join(gracefulJoinMs);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            // 优先由监听线程退出 finally 安全执行 UNLISTEN 与归还连接；仅当底层驱动硬阻塞不响应中断时兜底强关
            if (thread.isAlive()) {
                PostgresListenSession lingering = this.activeSession;
                this.activeSession = null;
                closeSessionQuietly(lingering);
                try {
                    thread.join(500L);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        } else {
            PostgresListenSession session = this.activeSession;
            this.activeSession = null;
            closeSessionQuietly(session);
        }
    }

    private void ensureListenThreadStarted() {
        if (closed.get() || listenThread != null || mode.get() == ListenerMode.DEGRADED_FALLBACK_ONLY) {
            return;
        }
        lifecycleLock.lock();
        try {
            if (closed.get() || listenThread != null || mode.get() == ListenerMode.DEGRADED_FALLBACK_ONLY) {
                return;
            }
            Thread thread = new Thread(this::runListenLoop, "ateng-job-pg-listen-" + channel);
            thread.setDaemon(true);
            this.listenThread = thread;
            thread.start();
        } finally {
            lifecycleLock.unlock();
        }
    }

    private void runListenLoop() {
        long backoffMs = initialReconnectBackoff.toMillis();
        long maxBackoffMs = maxReconnectBackoff.toMillis();
        long pingIntervalNanos = pingInterval.toNanos();
        int pollTimeoutMs = (int) Math.min(Integer.MAX_VALUE, Math.max(1L, pollTimeout.toMillis()));
        boolean wasDegraded = false;

        while (!closed.get()) {
            PostgresListenSession session = null;
            try {
                session = sessionFactory.openListenSession();
                this.activeSession = session;
                session.listen(channel);

                backoffMs = initialReconnectBackoff.toMillis();
                if (wasDegraded) {
                    // 断线恢复后先完成补偿唤醒再公布 LISTENING 状态，保证外部观测与补偿唤醒的 happens-before 顺序
                    wasDegraded = false;
                    dispatchAllLocal();
                }
                transitionMode(ListenerMode.LISTENING);

                long nextPingNano = System.nanoTime() + pingIntervalNanos;
                while (!closed.get()) {
                    List<String> payloads = session.pollPayloads(pollTimeoutMs);
                    if (closed.get()) {
                        return;
                    }
                    if (!payloads.isEmpty()) {
                        nextPingNano = System.nanoTime() + pingIntervalNanos;
                        for (String group : payloads) {
                            dispatchLocal(group);
                        }
                    } else if (System.nanoTime() - nextPingNano >= 0L) {
                        session.ping();
                        nextPingNano = System.nanoTime() + pingIntervalNanos;
                    }
                }
            } catch (SQLException ex) {
                if (closed.get()) {
                    return;
                }
                if (isPermanentRestriction(ex)) {
                    dispatchAllLocal();
                    enterPermanentFallback("PostgreSQL LISTEN 受限（如 PgBouncer 事务池或非 PG 数据源）", ex);
                    return;
                }
                wasDegraded = true;
                backoffMs = handleTransientFailure("连接中断", ex, backoffMs, maxBackoffMs);
            } catch (Throwable ex) {
                if (closed.get()) {
                    return;
                }
                wasDegraded = true;
                backoffMs = handleTransientFailure("发生未预期异常", ex, backoffMs, maxBackoffMs);
            } finally {
                this.activeSession = null;
                closeSessionQuietly(session);
            }
        }
    }

    private long handleTransientFailure(String reason, Throwable ex, long backoffMs, long maxBackoffMs) {
        log.warn("ateng-job PostgreSQL LISTEN {}，已无感降级为自适应轮询并将于 {}ms 后重试: channel={}",
                reason, backoffMs, channel, ex);
        // 断连降级瞬间先触发补偿唤醒再公布降级状态，避免断线边界丢失通知
        dispatchAllLocal();
        transitionMode(ListenerMode.DEGRADED_RETRYING);
        awaitReconnectBackoff(backoffMs);
        return Math.min(maxBackoffMs, backoffMs * 2L);
    }

    private void enterPermanentFallback(String reason, Throwable cause) {
        transitionMode(ListenerMode.DEGRADED_FALLBACK_ONLY);
        if (permanentFallbackLogged.compareAndSet(false, true)) {
            log.warn("ateng-job {}，已自动无感降级为自适应轮询唤醒（零丢任务；如需启用原生唤醒请直连或使用 Session Pooling）: channel={}, detail={}",
                    reason, channel, cause.getMessage());
        }
    }

    private void transitionMode(ListenerMode next) {
        mode.updateAndGet(current -> current == ListenerMode.CLOSED ? ListenerMode.CLOSED : next);
    }

    private void dispatchLocal(String workerGroup) {
        if (workerGroup == null || workerGroup.isBlank()) {
            return;
        }
        CopyOnWriteArrayList<Runnable> listeners = listenersByGroup.get(workerGroup);
        if (listeners == null) {
            return;
        }
        for (Runnable listener : listeners) {
            try {
                listener.run();
            } catch (Throwable ex) {
                log.warn("ateng-job 唤醒订阅回调执行异常: group={}", workerGroup, ex);
            }
        }
    }

    private void dispatchAllLocal() {
        for (String group : listenersByGroup.keySet()) {
            dispatchLocal(group);
        }
    }

    private void awaitReconnectBackoff(long backoffMs) {
        lifecycleLock.lock();
        try {
            if (!closed.get()) {
                stopCondition.await(backoffMs, TimeUnit.MILLISECONDS);
            }
        } catch (InterruptedException e) {
            if (closed.get()) {
                Thread.currentThread().interrupt();
            }
        } finally {
            lifecycleLock.unlock();
        }
    }

    private static void closeSessionQuietly(PostgresListenSession session) {
        if (session == null) {
            return;
        }
        try {
            session.close();
        } catch (Exception ignored) {
            // 关闭坏连接阶段忽略次要异常
        }
    }

    static boolean isPermanentRestriction(SQLException ex) {
        Throwable current = ex;
        int depth = 0;
        while (current != null && depth < 16) {
            depth++;
            if (current instanceof SQLFeatureNotSupportedException) {
                return true;
            }
            String message = current.getMessage();
            String lower = message == null ? "" : message.toLowerCase(Locale.ROOT);
            if (current instanceof SQLException sqlEx) {
                String state = sqlEx.getSQLState();
                // 0A000: PgBouncer 事务池 feature_not_supported; 42883/90022: pg_notify 不存在(PG/H2); 42601: 语法不支持
                if ("0A000".equals(state) || "42883".equals(state) || "42601".equals(state) || "90022".equals(state)) {
                    return true;
                }
                // MySQL / MariaDB 找不到 pg_notify 函数或不支持 LISTEN 时常见 SQLState 42000
                if ("42000".equals(state)
                        && (lower.contains("pg_notify") || lower.contains("listen") || lower.contains("does not exist"))) {
                    return true;
                }
            }
            if (lower.contains("transaction pooling")
                    || lower.contains("pool_mode")
                    || lower.contains("listen is not supported")
                    || lower.contains("does not support listen")
                    || lower.contains("function \"pg_notify\"")
                    || lower.contains("pg_notify does not exist")
                    || (lower.contains("pgbouncer")
                    && (lower.contains("listen") || lower.contains("unsupported") || lower.contains("transaction")))) {
                return true;
            }
            if (current instanceof SQLException sqlEx && sqlEx.getNextException() != null
                    && sqlEx.getNextException() != current) {
                current = sqlEx.getNextException();
            } else {
                current = current.getCause();
            }
        }
        return false;
    }

    private static String validateChannel(String channel) {
        if (channel == null || !VALID_CHANNEL_PATTERN.matcher(channel).matches()) {
            throw new IllegalArgumentException(
                    "PostgreSQL LISTEN 通道名非法，仅允许全小写字母/数字/下划线且以小写字母或下划线开头（<=63字符）: " + channel);
        }
        return channel;
    }

    private static Duration requireAtLeastOneMillis(Duration duration, String name) {
        Objects.requireNonNull(duration, name + " 不能为空");
        if (duration.toMillis() <= 0L) {
            throw new IllegalArgumentException(name + " 必须至少为 1ms");
        }
        return duration;
    }

    /**
     * PostgreSQL 监听通道可观测运行模式。
     */
    public enum ListenerMode {
        /** 尚未有订阅者启动监听线程 */
        IDLE,
        /** 已建立独占 PostgreSQL LISTEN 会话并实时接收跨节点通知 */
        LISTENING,
        /** 临时连接中断，已无感降级回轮询并按退避周期后台重连 */
        DEGRADED_RETRYING,
        /** 检测到 PgBouncer 事务池受限或非 PostgreSQL 环境，永久无感降级回本地通知 + 自适应轮询 */
        DEGRADED_FALLBACK_ONLY,
        /** 适配器已关闭 */
        CLOSED
    }

    public static final class Builder {

        private final PostgresListenSessionFactory sessionFactory;
        private String channel = DEFAULT_CHANNEL;
        private Duration pollTimeout = Duration.ofMillis(500);
        private Duration pingInterval = Duration.ofSeconds(30);
        private Duration initialReconnectBackoff = Duration.ofSeconds(1);
        private Duration maxReconnectBackoff = Duration.ofSeconds(30);

        private Builder(PostgresListenSessionFactory sessionFactory) {
            this.sessionFactory = Objects.requireNonNull(sessionFactory, "sessionFactory 不能为空");
        }

        public Builder channel(String channel) {
            this.channel = channel;
            return this;
        }

        public Builder pollTimeout(Duration pollTimeout) {
            this.pollTimeout = pollTimeout;
            return this;
        }

        public Builder pingInterval(Duration pingInterval) {
            this.pingInterval = pingInterval;
            return this;
        }

        public Builder initialReconnectBackoff(Duration initialReconnectBackoff) {
            this.initialReconnectBackoff = initialReconnectBackoff;
            return this;
        }

        public Builder maxReconnectBackoff(Duration maxReconnectBackoff) {
            this.maxReconnectBackoff = maxReconnectBackoff;
            return this;
        }

        public PostgresListenWakeupNotifier build() {
            return new PostgresListenWakeupNotifier(this);
        }
    }
}
