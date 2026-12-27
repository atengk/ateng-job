package io.github.atengk.job.storage.jdbc.wakeup;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;

import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@link PostgresListenWakeupNotifier} 跨节点唤醒与连接中断 / PgBouncer 事务池自动降级测试。
 *
 * @author Ateng
 * @since 2026-12-27
 */
class PostgresListenWakeupNotifierTest {

    @Test
    void deliversCrossNodeNotificationsOverListenChannel() throws Exception {
        BlockingQueue<String> broker = new LinkedBlockingQueue<>();
        PostgresListenSessionFactory factory = new FakeBrokerSessionFactory(broker, new AtomicBoolean(false), null);

        try (PostgresListenWakeupNotifier nodeA = PostgresListenWakeupNotifier.builder(factory)
                .pollTimeout(Duration.ofMillis(30))
                .build();
             PostgresListenWakeupNotifier nodeB = PostgresListenWakeupNotifier.builder(factory)
                     .pollTimeout(Duration.ofMillis(30))
                     .build()) {

            CountDownLatch remoteWoken = new CountDownLatch(1);
            CountDownLatch otherGroupWoken = new CountDownLatch(1);
            nodeB.subscribe("orders", remoteWoken::countDown);
            nodeB.subscribe("billing", otherGroupWoken::countDown);

            awaitMode(nodeB, PostgresListenWakeupNotifier.ListenerMode.LISTENING, Duration.ofSeconds(3));
            // 等待订阅就绪后忽略初始补偿唤醒，重新绑定精确验证远程 NOTIFY 唤醒
            CountDownLatch exactRemote = new CountDownLatch(1);
            nodeB.subscribe("orders", exactRemote::countDown);

            nodeA.notifyDue("orders");

            assertThat(exactRemote.await(3, TimeUnit.SECONDS)).isTrue();
            assertThat(otherGroupWoken.await(150, TimeUnit.MILLISECONDS)).isFalse();
        }
    }

    @Test
    void degradesGracefullyOnConnectionDropAndRecoversAutomatically() throws Exception {
        BlockingQueue<String> broker = new LinkedBlockingQueue<>();
        AtomicBoolean failConnection = new AtomicBoolean(false);
        AtomicInteger openCount = new AtomicInteger(0);
        FakeBrokerSessionFactory factory = new FakeBrokerSessionFactory(broker, failConnection, openCount);

        try (PostgresListenWakeupNotifier notifier = PostgresListenWakeupNotifier.builder(factory)
                .pollTimeout(Duration.ofMillis(30))
                .initialReconnectBackoff(Duration.ofMillis(40))
                .maxReconnectBackoff(Duration.ofMillis(120))
                .build()) {

            AtomicInteger wakeupHits = new AtomicInteger(0);
            notifier.subscribe("default", wakeupHits::incrementAndGet);
            awaitMode(notifier, PostgresListenWakeupNotifier.ListenerMode.LISTENING, Duration.ofSeconds(3));

            int hitsBeforeDrop = wakeupHits.get();
            // 模拟网络断连：活跃监听连接立即抛出 08006 异常
            failConnection.set(true);
            factory.breakActiveSessions();

            awaitMode(notifier, PostgresListenWakeupNotifier.ListenerMode.DEGRADED_RETRYING, Duration.ofSeconds(3));
            // 降级瞬间必须触发补偿唤醒，且本地 notifyDue 绝不抛异常并照常唤醒本地订阅者
            assertThat(wakeupHits.get()).isGreaterThan(hitsBeforeDrop);
            int hitsAfterDrop = wakeupHits.get();
            notifier.notifyDue("default");
            assertThat(wakeupHits.get()).isGreaterThan(hitsAfterDrop);

            // 模拟网络恢复：自动重连回归 LISTENING 并恢复远程 NOTIFY 唤醒
            failConnection.set(false);
            awaitMode(notifier, PostgresListenWakeupNotifier.ListenerMode.LISTENING, Duration.ofSeconds(3));
            assertThat(openCount.get()).isGreaterThanOrEqualTo(2);

            CountDownLatch recoveredRemote = new CountDownLatch(1);
            notifier.subscribe("recovered-group", recoveredRemote::countDown);
            broker.offer("recovered-group");
            assertThat(recoveredRemote.await(3, TimeUnit.SECONDS)).isTrue();
        }
    }

    @Test
    void permanentlyDegradesWithoutRetryStormWhenPgBouncerTransactionPoolRejectsListen() throws Exception {
        AtomicInteger openAttempts = new AtomicInteger(0);
        AtomicInteger notifyAttempts = new AtomicInteger(0);

        PostgresListenSessionFactory pgBouncerFactory = new PostgresListenSessionFactory() {
            @Override
            public PostgresListenSession openListenSession() {
                openAttempts.incrementAndGet();
                return new PostgresListenSession() {
                    @Override
                    public void listen(String channel) throws SQLException {
                        throw new SQLException("LISTEN is not supported in transaction pooling mode", "0A000");
                    }

                    @Override
                    public List<String> pollPayloads(int timeoutMillis) {
                        return List.of();
                    }

                    @Override
                    public void ping() {
                    }

                    @Override
                    public void close() {
                    }
                };
            }

            @Override
            public void sendNotify(String channel, String payload) {
                notifyAttempts.incrementAndGet();
            }
        };

        try (PostgresListenWakeupNotifier notifier = PostgresListenWakeupNotifier.builder(pgBouncerFactory)
                .initialReconnectBackoff(Duration.ofMillis(20))
                .maxReconnectBackoff(Duration.ofMillis(40))
                .build()) {

            AtomicInteger localHits = new AtomicInteger(0);
            notifier.subscribe("default", localHits::incrementAndGet);

            awaitMode(notifier, PostgresListenWakeupNotifier.ListenerMode.DEGRADED_FALLBACK_ONLY, Duration.ofSeconds(3));
            Thread.sleep(150);

            // 确认不会发生无效重连风暴
            assertThat(openAttempts.get()).isEqualTo(1);

            // 永久降级后，notifyDue 跳过远程 pg_notify，但仍立即触发本地订阅者且不抛异常
            int before = localHits.get();
            notifier.notifyDue("default");
            assertThat(localHits.get()).isEqualTo(before + 1);
            assertThat(notifyAttempts.get()).isZero();
        }
    }

    @Test
    void smoothlyDegradesToPollingFallbackWhenBackedByNonPostgresH2DataSource() throws Exception {
        JdbcDataSource h2 = new JdbcDataSource();
        h2.setURL("jdbc:h2:mem:ateng_job_pg_fallback_" + UUID.randomUUID().toString().replace("-", "")
                + ";DB_CLOSE_DELAY=-1");
        h2.setUser("sa");
        h2.setPassword("");

        // 1. 订阅端在 H2 上自动无感降级
        try (PostgresListenWakeupNotifier notifier = new PostgresListenWakeupNotifier(h2)) {
            CountDownLatch localWoken = new CountDownLatch(1);
            notifier.subscribe("default", localWoken::countDown);

            awaitMode(notifier, PostgresListenWakeupNotifier.ListenerMode.DEGRADED_FALLBACK_ONLY, Duration.ofSeconds(3));

            notifier.notifyDue("default");
            assertThat(localWoken.await(1, TimeUnit.SECONDS)).isTrue();
        }

        // 2. 纯生产节点（不调用 subscribe）在 H2 上首次 notifyDue 即识别非 PG 函数错误并进入永久降级
        try (PostgresListenWakeupNotifier producerOnly = new PostgresListenWakeupNotifier(h2)) {
            producerOnly.notifyDue("default");
            assertThat(producerOnly.mode())
                    .isEqualTo(PostgresListenWakeupNotifier.ListenerMode.DEGRADED_FALLBACK_ONLY);
        }
    }

    @Test
    void rejectsInvalidUppercaseChannelSubMillisecondTimeoutAndPreservesClosedMode() throws Exception {
        JdbcDataSource h2 = new JdbcDataSource();
        h2.setURL("jdbc:h2:mem:ateng_job_pg_invalid_" + UUID.randomUUID().toString().replace("-", ""));
        assertThatThrownBy(() -> PostgresListenWakeupNotifier.builder(h2)
                .channel("bad_channel; DROP TABLE ateng_job_execution")
                .build())
                .isInstanceOf(IllegalArgumentException.class);
        // 拒绝大写通道名，规避 PG LISTEN 折小写与 pg_notify 区分大小写失配
        assertThatThrownBy(() -> PostgresListenWakeupNotifier.builder(h2)
                .channel("AtengJobWakeup")
                .build())
                .isInstanceOf(IllegalArgumentException.class);
        // 拒绝亚毫秒 pollTimeout，规避 pgjdbc getNotifications(0) 永久阻塞
        assertThatThrownBy(() -> PostgresListenWakeupNotifier.builder(h2)
                .pollTimeout(Duration.ofNanos(500_000))
                .build())
                .isInstanceOf(IllegalArgumentException.class);

        BlockingQueue<String> broker = new LinkedBlockingQueue<>();
        PostgresListenSessionFactory factory = new FakeBrokerSessionFactory(broker, new AtomicBoolean(false), null);
        PostgresListenWakeupNotifier notifier = PostgresListenWakeupNotifier.builder(factory)
                .pollTimeout(Duration.ofMillis(30))
                .build();
        notifier.subscribe("default", () -> {
        });
        awaitMode(notifier, PostgresListenWakeupNotifier.ListenerMode.LISTENING, Duration.ofSeconds(3));
        notifier.close();
        assertThat(notifier.mode()).isEqualTo(PostgresListenWakeupNotifier.ListenerMode.CLOSED);
    }

    @Test
    void classifiesPermanentDatabaseRestrictionsVsTransientNetworkFailures() {
        assertThat(PostgresListenWakeupNotifier.isPermanentRestriction(
                new SQLException("Function \"PG_NOTIFY\" not found", "90022")))
                .isTrue();
        assertThat(PostgresListenWakeupNotifier.isPermanentRestriction(
                new SQLException("FUNCTION demo.pg_notify does not exist", "42000")))
                .isTrue();
        assertThat(PostgresListenWakeupNotifier.isPermanentRestriction(
                new SQLException("Connection reset by peer", "08006")))
                .isFalse();
    }

    private static void awaitMode(PostgresListenWakeupNotifier notifier,
                                  PostgresListenWakeupNotifier.ListenerMode expected,
                                  Duration timeout) throws InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            if (notifier.mode() == expected) {
                return;
            }
            Thread.sleep(15);
        }
        assertThat(notifier.mode()).isEqualTo(expected);
    }

    private static final class FakeBrokerSessionFactory implements PostgresListenSessionFactory {

        private final BlockingQueue<String> broker;
        private final AtomicBoolean failConnection;
        private final AtomicInteger openCount;
        private final CopyOnWriteArrayList<FakeSession> sessions = new CopyOnWriteArrayList<>();

        private FakeBrokerSessionFactory(BlockingQueue<String> broker,
                                         AtomicBoolean failConnection,
                                         AtomicInteger openCount) {
            this.broker = broker;
            this.failConnection = failConnection;
            this.openCount = openCount;
        }

        void breakActiveSessions() {
            for (FakeSession session : sessions) {
                session.broken.set(true);
            }
        }

        @Override
        public PostgresListenSession openListenSession() throws SQLException {
            if (failConnection.get()) {
                throw new SQLException("Simulated connection refused", "08001");
            }
            if (openCount != null) {
                openCount.incrementAndGet();
            }
            FakeSession session = new FakeSession(broker);
            sessions.add(session);
            return session;
        }

        @Override
        public void sendNotify(String channel, String payload) throws SQLException {
            if (failConnection.get()) {
                throw new SQLException("Simulated notify failure", "08006");
            }
            broker.offer(payload);
        }

        private static final class FakeSession implements PostgresListenSession {
            private final BlockingQueue<String> broker;
            private final AtomicBoolean broken = new AtomicBoolean(false);
            private final AtomicBoolean closed = new AtomicBoolean(false);

            private FakeSession(BlockingQueue<String> broker) {
                this.broker = broker;
            }

            @Override
            public void listen(String channel) throws SQLException {
                if (broken.get() || closed.get()) {
                    throw new SQLException("Connection closed", "08006");
                }
            }

            @Override
            public List<String> pollPayloads(int timeoutMillis) throws SQLException {
                if (broken.get() || closed.get()) {
                    throw new SQLException("Connection reset by peer", "08006");
                }
                try {
                    String first = broker.poll(timeoutMillis, TimeUnit.MILLISECONDS);
                    if (broken.get()) {
                        throw new SQLException("Connection reset while polling", "08006");
                    }
                    if (first == null) {
                        return List.of();
                    }
                    List<String> payloads = new ArrayList<>();
                    payloads.add(first);
                    broker.drainTo(payloads);
                    return payloads;
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return List.of();
                }
            }

            @Override
            public void ping() throws SQLException {
                if (broken.get() || closed.get()) {
                    throw new SQLException("Ping failed", "08006");
                }
            }

            @Override
            public void close() {
                closed.set(true);
            }
        }
    }
}
