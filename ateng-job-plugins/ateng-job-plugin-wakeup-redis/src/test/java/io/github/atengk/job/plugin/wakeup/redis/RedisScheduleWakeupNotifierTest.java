package io.github.atengk.job.plugin.wakeup.redis;

import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@link RedisScheduleWakeupNotifier} 核心状态机、无状态 Pub/Sub 分发、防自回声、
 * 订阅引用计数、重订阅瞬态失败续试、并发断连/退订差量对账、限频桶、长轮询异步等待器与虚拟线程并发回归测试。
 *
 * @author Ateng
 * @since 2026-12-29
 */
class RedisScheduleWakeupNotifierTest {

    @Test
    void dispatchesLocalImmediatelyAndBroadcastsCrossNodeWithoutSelfEcho() throws Exception {
        InMemoryRedisBroker broker = new InMemoryRedisBroker();
        RedisWakeupConfig config = RedisWakeupConfig.builder()
                .channelPrefix("test:wakeup:")
                .shardedPubSub(false)
                .initialReconnectBackoff(Duration.ofMillis(20))
                .maxReconnectBackoff(Duration.ofMillis(80))
                .build();

        try (RedisScheduleWakeupNotifier nodeA = new RedisScheduleWakeupNotifier(config, new FakeTransport(broker));
             RedisScheduleWakeupNotifier nodeB = new RedisScheduleWakeupNotifier(config, new FakeTransport(broker))) {
            AtomicInteger nodeAOrdersHits = new AtomicInteger();
            AtomicInteger nodeBBillingHits = new AtomicInteger();

            nodeA.subscribe("orders", nodeAOrdersHits::incrementAndGet);
            nodeB.subscribe("orders", () -> {
            });
            nodeB.subscribe("billing", nodeBBillingHits::incrementAndGet);

            awaitState(nodeA, RedisScheduleWakeupNotifier.WakeupState.LISTENING, Duration.ofSeconds(3));
            awaitState(nodeB, RedisScheduleWakeupNotifier.WakeupState.LISTENING, Duration.ofSeconds(3));
            nodeAOrdersHits.set(0);
            nodeBBillingHits.set(0);
            CountDownLatch exactNodeB = new CountDownLatch(1);
            nodeB.subscribe("orders", exactNodeB::countDown);

            nodeA.notifyDue("orders");

            assertThat(exactNodeB.await(2, TimeUnit.SECONDS)).isTrue();
            Thread.sleep(60);
            assertThat(nodeAOrdersHits.get()).isEqualTo(1);
            assertThat(nodeBBillingHits.get()).isZero();
            assertThat(nodeA.publishedCount()).isEqualTo(1);
            assertThat(nodeB.receivedCount()).isEqualTo(1);
        }
    }

    @Test
    void wakesMultipleSuspendedLongPollWaitersConcurrentlyViaRemoteSignal() throws Exception {
        InMemoryRedisBroker broker = new InMemoryRedisBroker();
        RedisWakeupConfig config = RedisWakeupConfig.builder()
                .channelPrefix("longpoll:wakeup:")
                .build();

        try (RedisScheduleWakeupNotifier producer = new RedisScheduleWakeupNotifier(config, new FakeTransport(broker));
             RedisScheduleWakeupNotifier hub = new RedisScheduleWakeupNotifier(config, new FakeTransport(broker))) {
            producer.start();
            hub.subscribe("remote-workers", () -> {
            });
            awaitState(producer, RedisScheduleWakeupNotifier.WakeupState.CONNECTED, Duration.ofSeconds(3));
            awaitState(hub, RedisScheduleWakeupNotifier.WakeupState.LISTENING, Duration.ofSeconds(3));

            // 模拟 8 个挂起中的 HTTP 长轮询 CompletableFuture 等待器注册到同一 WorkerGroup
            List<CompletableFuture<String>> waiters = new ArrayList<>();
            List<AutoCloseable> handles = new ArrayList<>();
            for (int i = 0; i < 8; i++) {
                CompletableFuture<String> waiter = new CompletableFuture<>();
                waiters.add(waiter);
                handles.add(hub.subscribe("remote-workers", () -> waiter.complete("WOKEN")));
            }
            try {
                long t0 = System.nanoTime();
                producer.notifyDue("remote-workers");
                CompletableFuture.allOf(waiters.toArray(CompletableFuture[]::new)).get(1, TimeUnit.SECONDS);
                long costMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0);
                assertThat(costMs).isLessThan(200L);
                assertThat(waiters).allMatch(f -> "WOKEN".equals(f.join()));
            } finally {
                for (AutoCloseable handle : handles) {
                    handle.close();
                }
            }
        }
    }

    @Test
    void supportsShardedPubSubToggleAndReferenceCountedUnsubscribe() throws Exception {
        InMemoryRedisBroker broker = new InMemoryRedisBroker();
        RedisWakeupConfig shardedConfig = RedisWakeupConfig.builder()
                .channelPrefix("sharded:wakeup:")
                .shardedPubSub(true)
                .build();
        FakeTransport transport = new FakeTransport(broker);

        try (RedisScheduleWakeupNotifier notifier = new RedisScheduleWakeupNotifier(shardedConfig, transport)) {
            AutoCloseable sub1 = notifier.subscribe("orders", () -> {
            });
            AutoCloseable sub2 = notifier.subscribe("orders", () -> {
            });
            awaitState(notifier, RedisScheduleWakeupNotifier.WakeupState.LISTENING, Duration.ofSeconds(3));

            assertThat(transport.subscribedChannels).containsExactly("sharded:wakeup:orders");
            assertThat(transport.lastSubscribeSharded.get()).isTrue();

            sub1.close();
            assertThat(transport.subscribedChannels).containsExactly("sharded:wakeup:orders");
            sub1.close();
            assertThat(transport.subscribedChannels).containsExactly("sharded:wakeup:orders");

            sub2.close();
            assertThat(transport.subscribedChannels).isEmpty();
            assertThat(transport.lastUnsubscribeSharded.get()).isTrue();

            notifier.notifyDue("orders");
            assertThat(transport.lastPublishSharded.get()).isTrue();
        }
    }

    @Test
    void retriesUntilListeningWhenSubscribeFailsTransientlyAfterInitialConnectOrReconnect() throws Exception {
        InMemoryRedisBroker broker = new InMemoryRedisBroker();
        FakeTransport transport = new FakeTransport(broker);
        // 模拟首次建连成功后前 2 次 SUBSCRIBE 触发 Redis LOADING 瞬态报错，第 3 次成功
        transport.remainingSubscribeFailures.set(2);

        RedisWakeupConfig config = RedisWakeupConfig.builder()
                .initialReconnectBackoff(Duration.ofMillis(20))
                .maxReconnectBackoff(Duration.ofMillis(60))
                .errorLogInterval(Duration.ofMillis(10))
                .build();

        try (RedisScheduleWakeupNotifier notifier = new RedisScheduleWakeupNotifier(config, transport)) {
            notifier.subscribe("orders", () -> {
            });
            // 绝不能因首次订阅瞬态失败而永久卡死在 DEGRADED_RETRYING，必须持续退避重试并恢复 LISTENING
            awaitState(notifier, RedisScheduleWakeupNotifier.WakeupState.LISTENING, Duration.ofSeconds(3));
            assertThat(transport.subscribeAttempts.get()).isGreaterThanOrEqualTo(3);
            assertThat(transport.subscribedChannels).containsExactly("ateng:job:wakeup:orders");

            // 再验证运行期断连重连后，重订阅再次遭遇瞬态失败依然持续退避自愈
            transport.remainingSubscribeFailures.set(2);
            transport.simulateDisconnect(new IllegalStateException("redis restarted"));
            awaitState(notifier, RedisScheduleWakeupNotifier.WakeupState.DEGRADED_RETRYING, Duration.ofSeconds(3));

            transport.simulateReconnect();
            awaitState(notifier, RedisScheduleWakeupNotifier.WakeupState.LISTENING, Duration.ofSeconds(3));
            assertThat(transport.subscribedChannels).containsExactly("ateng:job:wakeup:orders");
        }
    }

    @Test
    void preventsStaleReadyOverwriteOnConcurrentDisconnectAndCleansUpConcurrentUnsubscribe() throws Exception {
        InMemoryRedisBroker broker = new InMemoryRedisBroker();
        FakeTransport transport = new FakeTransport(broker);
        CountDownLatch enteredSubscribe = new CountDownLatch(1);
        CountDownLatch releaseSubscribe = new CountDownLatch(1);
        transport.subscribeHook.set(() -> {
            enteredSubscribe.countDown();
            try {
                releaseSubscribe.await(3, TimeUnit.SECONDS);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            }
        });

        RedisWakeupConfig config = RedisWakeupConfig.builder()
                .initialReconnectBackoff(Duration.ofMillis(25))
                .maxReconnectBackoff(Duration.ofMillis(80))
                .build();

        try (RedisScheduleWakeupNotifier notifier = new RedisScheduleWakeupNotifier(config, transport)) {
            AutoCloseable handle = notifier.subscribe("ephemeral", () -> {
            });
            assertThat(enteredSubscribe.await(2, TimeUnit.SECONDS)).isTrue();

            // 在异步 subscribe 尚未返回期间并发发生：退订该分组 + 底层断连
            handle.close();
            transport.simulateDisconnect(new IllegalStateException("mid-subscribe disconnect"));
            releaseSubscribe.countDown();

            // 异步订阅返回后绝不能将 DEGRADED_RETRYING 误覆写为 LISTENING
            Thread.sleep(100);
            assertThat(notifier.state()).isEqualTo(RedisScheduleWakeupNotifier.WakeupState.DEGRADED_RETRYING);

            // 底层恢复后由于 ephemeral 已被退订，状态应进入 CONNECTED 且不残留任何幽灵订阅
            transport.subscribeHook.set(null);
            transport.simulateReconnect();
            awaitState(notifier, RedisScheduleWakeupNotifier.WakeupState.CONNECTED, Duration.ofSeconds(3));
            assertThat(transport.subscribedChannels).isEmpty();
        }
    }

    @Test
    void degradesSilentlyWhenRedisUnavailableAtStartupAndRecoversWithCatchupWakeup() throws Exception {
        InMemoryRedisBroker broker = new InMemoryRedisBroker();
        broker.online.set(false);
        RedisWakeupConfig config = RedisWakeupConfig.builder()
                .initialReconnectBackoff(Duration.ofMillis(25))
                .maxReconnectBackoff(Duration.ofMillis(80))
                .errorLogInterval(Duration.ofSeconds(10))
                .build();

        try (RedisScheduleWakeupNotifier notifier = new RedisScheduleWakeupNotifier(config, new FakeTransport(broker))) {
            AtomicInteger localHits = new AtomicInteger();
            notifier.subscribe("orders", localHits::incrementAndGet);

            awaitState(notifier, RedisScheduleWakeupNotifier.WakeupState.DEGRADED_RETRYING, Duration.ofSeconds(3));
            for (int i = 0; i < 5; i++) {
                notifier.notifyDue("orders");
            }
            assertThat(localHits.get()).isGreaterThanOrEqualTo(5);
            assertThat(notifier.droppedPublishCount()).isEqualTo(5);
            // 高频失败命中发布独立限频桶：首条输出后其余 4 条被抑制，不制造日志风暴
            assertThat(notifier.suppressedPublishWarnings()).isEqualTo(4);

            int hitsBeforeRecovery = localHits.get();
            broker.online.set(true);
            awaitState(notifier, RedisScheduleWakeupNotifier.WakeupState.LISTENING, Duration.ofSeconds(3));
            assertThat(localHits.get()).isGreaterThan(hitsBeforeRecovery);

            CountDownLatch recovered = new CountDownLatch(1);
            notifier.subscribe("orders", recovered::countDown);
            broker.publish("ateng:job:wakeup:orders", "remote-node-99");
            assertThat(recovered.await(2, TimeUnit.SECONDS)).isTrue();
        }
    }

    @Test
    void degradesOnRuntimeDisconnectAndAutoResubscribesOnReconnect() throws Exception {
        InMemoryRedisBroker broker = new InMemoryRedisBroker();
        RedisWakeupConfig config = RedisWakeupConfig.builder()
                .initialReconnectBackoff(Duration.ofMillis(25))
                .maxReconnectBackoff(Duration.ofMillis(80))
                .errorLogInterval(Duration.ofMillis(50))
                .build();
        FakeTransport transport = new FakeTransport(broker);

        try (RedisScheduleWakeupNotifier notifier = new RedisScheduleWakeupNotifier(config, transport)) {
            AtomicInteger hits = new AtomicInteger();
            notifier.subscribe("payments", hits::incrementAndGet);
            awaitState(notifier, RedisScheduleWakeupNotifier.WakeupState.LISTENING, Duration.ofSeconds(3));

            int hitsBeforeDrop = hits.get();
            broker.online.set(false);
            transport.simulateDisconnect(new TimeoutException());

            awaitState(notifier, RedisScheduleWakeupNotifier.WakeupState.DEGRADED_RETRYING, Duration.ofSeconds(3));
            assertThat(hits.get()).isGreaterThan(hitsBeforeDrop);
            notifier.notifyDue("payments");
            assertThat(notifier.droppedPublishCount()).isGreaterThanOrEqualTo(1);

            int hitsBeforeRestore = hits.get();
            broker.online.set(true);
            transport.simulateReconnect();

            awaitState(notifier, RedisScheduleWakeupNotifier.WakeupState.LISTENING, Duration.ofSeconds(3));
            assertThat(notifier.reconnectCount()).isGreaterThanOrEqualTo(1);
            assertThat(hits.get()).isGreaterThan(hitsBeforeRestore);
            assertThat(transport.subscribedChannels).containsExactly("ateng:job:wakeup:payments");

            CountDownLatch postRestore = new CountDownLatch(1);
            notifier.subscribe("payments", postRestore::countDown);
            broker.publish("ateng:job:wakeup:payments", "other-instance");
            assertThat(postRestore.await(2, TimeUnit.SECONDS)).isTrue();
        }
    }

    @Test
    void handlesHighConcurrencyUnderVirtualThreadsWithoutDeadlockOrClosedStateReversion() throws Exception {
        InMemoryRedisBroker broker = new InMemoryRedisBroker();
        RedisWakeupConfig config = RedisWakeupConfig.builder()
                .initialReconnectBackoff(Duration.ofMillis(10))
                .maxReconnectBackoff(Duration.ofMillis(40))
                .build();
        RedisScheduleWakeupNotifier notifier = new RedisScheduleWakeupNotifier(config, new FakeTransport(broker));
        notifier.start();
        awaitState(notifier, RedisScheduleWakeupNotifier.WakeupState.CONNECTED, Duration.ofSeconds(3));

        ExecutorService executor = newVirtualOrFixedExecutor(16);
        try {
            int workers = 32;
            CountDownLatch done = new CountDownLatch(workers);
            AtomicReference<Throwable> failure = new AtomicReference<>();
            for (int i = 0; i < workers; i++) {
                final int idx = i;
                executor.submit(() -> {
                    try {
                        String group = "group-" + (idx % 4);
                        AutoCloseable sub = notifier.subscribe(group, () -> {
                        });
                        for (int j = 0; j < 20; j++) {
                            notifier.notifyDue(group);
                        }
                        sub.close();
                    } catch (Throwable ex) {
                        failure.compareAndSet(null, ex);
                    } finally {
                        done.countDown();
                    }
                });
            }
            assertThat(done.await(10, TimeUnit.SECONDS)).isTrue();
            assertThat(failure.get()).isNull();
        } finally {
            executor.shutdownNow();
            notifier.close();
        }
        assertThat(notifier.state()).isEqualTo(RedisScheduleWakeupNotifier.WakeupState.CLOSED);
    }

    private static ExecutorService newVirtualOrFixedExecutor(int fallbackThreads) {
        try {
            Method factory = Executors.class.getMethod("newVirtualThreadPerTaskExecutor");
            return (ExecutorService) factory.invoke(null);
        } catch (ReflectiveOperationException ignored) {
            return Executors.newFixedThreadPool(fallbackThreads);
        }
    }

    @Test
    void validatesArgumentsFormatsNullMessageReasonAndEnforcesIdempotentClose() {
        assertThat(RedisScheduleWakeupNotifier.formatReason(new TimeoutException())).isEqualTo("TimeoutException");
        assertThat(RedisScheduleWakeupNotifier.formatReason(null)).isEqualTo("connection unavailable");

        InMemoryRedisBroker broker = new InMemoryRedisBroker();
        RedisScheduleWakeupNotifier notifier = new RedisScheduleWakeupNotifier(
                RedisWakeupConfig.builder().build(), new FakeTransport(broker));

        assertThatThrownBy(() -> notifier.notifyDue("  "))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> notifier.subscribe("", () -> {
        }))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> notifier.subscribe("default", null))
                .isInstanceOf(NullPointerException.class);

        notifier.close();
        notifier.close();
        assertThat(notifier.state()).isEqualTo(RedisScheduleWakeupNotifier.WakeupState.CLOSED);
        notifier.notifyDue("default");
    }

    private static void awaitState(RedisScheduleWakeupNotifier notifier,
                                   RedisScheduleWakeupNotifier.WakeupState expected,
                                   Duration timeout) throws InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            if (notifier.state() == expected) {
                return;
            }
            Thread.sleep(10);
        }
        assertThat(notifier.state()).isEqualTo(expected);
    }

    private static final class InMemoryRedisBroker {
        private final AtomicBoolean online = new AtomicBoolean(true);
        private final CopyOnWriteArrayList<FakeTransport> transports = new CopyOnWriteArrayList<>();

        void register(FakeTransport transport) {
            transports.addIfAbsent(transport);
        }

        void publish(String channel, String payload) {
            for (FakeTransport transport : transports) {
                if (transport.connected.get()
                        && transport.subscribedChannels.contains(channel)
                        && transport.listener != null) {
                    transport.listener.onMessage(channel, payload);
                }
            }
        }
    }

    private static final class FakeTransport implements RedisWakeupTransport {
        private final InMemoryRedisBroker broker;
        private final AtomicBoolean connected = new AtomicBoolean(false);
        private final AtomicBoolean closed = new AtomicBoolean(false);
        private final Set<String> subscribedChannels = ConcurrentHashMap.newKeySet();
        private final AtomicBoolean lastPublishSharded = new AtomicBoolean(false);
        private final AtomicBoolean lastSubscribeSharded = new AtomicBoolean(false);
        private final AtomicBoolean lastUnsubscribeSharded = new AtomicBoolean(false);
        private final AtomicInteger remainingSubscribeFailures = new AtomicInteger(0);
        private final AtomicInteger subscribeAttempts = new AtomicInteger(0);
        private final AtomicReference<Runnable> subscribeHook = new AtomicReference<>();
        private volatile Listener listener;

        private FakeTransport(InMemoryRedisBroker broker) {
            this.broker = broker;
        }

        @Override
        public void connect(Listener listener) {
            this.listener = listener;
            if (!broker.online.get()) {
                throw new IllegalStateException("simulated redis unreachable");
            }
            connected.set(true);
            broker.register(this);
        }

        @Override
        public CompletionStage<Void> publishAsync(String channel, String payload, boolean sharded) {
            lastPublishSharded.set(sharded);
            if (!connected.get() || !broker.online.get()) {
                return CompletableFuture.failedFuture(new IllegalStateException("simulated redis disconnected"));
            }
            broker.publish(channel, payload);
            return CompletableFuture.completedFuture(null);
        }

        @Override
        public CompletionStage<Void> subscribeAsync(Collection<String> channels, boolean sharded) {
            lastSubscribeSharded.set(sharded);
            subscribeAttempts.incrementAndGet();
            Runnable hook = subscribeHook.get();
            if (hook != null) {
                hook.run();
            }
            if (remainingSubscribeFailures.getAndUpdate(v -> v > 0 ? v - 1 : 0) > 0) {
                return CompletableFuture.failedFuture(
                        new IllegalStateException("LOADING Redis is loading the dataset in memory"));
            }
            if (!connected.get() || !broker.online.get()) {
                return CompletableFuture.failedFuture(new IllegalStateException("simulated subscribe failed"));
            }
            subscribedChannels.addAll(channels);
            return CompletableFuture.completedFuture(null);
        }

        @Override
        public CompletionStage<Void> unsubscribeAsync(Collection<String> channels, boolean sharded) {
            lastUnsubscribeSharded.set(sharded);
            if (!connected.get() || !broker.online.get()) {
                return CompletableFuture.failedFuture(new IllegalStateException("simulated unsubscribe failed"));
            }
            subscribedChannels.removeAll(channels);
            return CompletableFuture.completedFuture(null);
        }

        @Override
        public boolean isConnected() {
            return connected.get() && !closed.get();
        }

        void simulateDisconnect(Throwable cause) {
            connected.set(false);
            subscribedChannels.clear();
            Listener current = this.listener;
            if (current != null) {
                current.onDisconnected(cause);
            }
        }

        void simulateReconnect() {
            connected.set(true);
            Listener current = this.listener;
            if (current != null) {
                current.onConnected();
            }
        }

        @Override
        public void close() {
            closed.set(true);
            connected.set(false);
            subscribedChannels.clear();
        }
    }
}
