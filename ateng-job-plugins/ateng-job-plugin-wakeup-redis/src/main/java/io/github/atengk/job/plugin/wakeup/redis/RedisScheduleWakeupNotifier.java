package io.github.atengk.job.plugin.wakeup.redis;

import io.github.atengk.job.core.spi.ScheduleWakeupNotifier;
import io.lettuce.core.resource.ClientResources;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

/**
 * 接缝二官方无状态 Redis Pub/Sub {@link ScheduleWakeupNotifier} 实现。
 *
 * <p>核心契约与稳定性保证：
 * <ol>
 *   <li><strong>RDBMS 唯一事实源</strong>：Redis 仅承载极简无状态广播信号，不存储任何任务数据或延迟队列；</li>
 *   <li><strong>本地零延迟 + 跨节点亚 10ms</strong>：{@link #notifyDue(String)} 优先立即唤醒同 JVM 订阅者，
 *       再通过 Lettuce 纯异步非阻塞管道发布至 {@code WorkerGroup} 频道，并通过随机实例 ID 过滤自身回声；</li>
 *   <li><strong>故障零损静默降级</strong>：启动期不可达、认证失败或运行期重启均捕获异常并独立分桶限频告警，
 *       绝不中断业务 {@code TransactionalEnqueue} 或调度扫描，节点自动依赖既有数据库自适应轮询零丢任务运行；</li>
 *   <li><strong>自动重连、差量对账与补偿唤醒</strong>：Redis 恢复后后台协调线程基于连接代际号（{@code connectionEpoch}）
 *       执行差量补订与僵尸退订，并在发布就绪态前执行本地补偿唤醒，重订失败自动保持退避续试绝不永久挂起；</li>
 *   <li><strong>虚拟线程一等兼容</strong>：全链路零 {@code synchronized}，基于 {@link ReentrantLock} 与异步回调避免 Carrier Pinning。</li>
 * </ol>
 * </p>
 *
 * @author Ateng
 * @since 2026-12-29
 */
public final class RedisScheduleWakeupNotifier implements ScheduleWakeupNotifier, AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(RedisScheduleWakeupNotifier.class);

    // =========================================================================
    // 状态定义与内部字段
    // =========================================================================

    /**
     * 唤醒通知器可观测运行状态。
     */
    public enum WakeupState {
        /** 初始静止态（尚未触发首次建连）。 */
        IDLE,
        /** 后台协调器正在建立首次连接。 */
        CONNECTING,
        /** 发布连接已就绪（当前无活跃本地订阅者，如纯调度/纯入队节点）。 */
        CONNECTED,
        /** 订阅连接已就绪并正在实时监听活跃 {@code WorkerGroup} 频道。 */
        LISTENING,
        /** Redis 不可达、认证失败或断连降级中（节点自动走数据库轮询兜底，后台退避重连）。 */
        DEGRADED_RETRYING,
        /** 已优雅关闭（终态不可逆）。 */
        CLOSED
    }

    private final RedisWakeupConfig config;
    private final RedisWakeupTransport transport;
    private final String instanceId;
    private final ConcurrentHashMap<String, CopyOnWriteArrayList<Runnable>> localListeners = new ConcurrentHashMap<>();

    private final ReentrantLock stateLock = new ReentrantLock();
    private final Condition coordinatorWakeup = stateLock.newCondition();
    private final Set<String> desiredGroups = new LinkedHashSet<>();
    private final Set<String> subscribedGroups = new LinkedHashSet<>();
    private boolean hasConnectedOnce = false;
    private boolean resubscribeRequested = false;
    private long connectionEpoch = 0L;

    private final AtomicBoolean started = new AtomicBoolean(false);
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private volatile WakeupState state = WakeupState.IDLE;
    private volatile Thread coordinatorThread;

    private final AtomicLong publishedCount = new AtomicLong(0L);
    private final AtomicLong droppedPublishCount = new AtomicLong(0L);
    private final AtomicLong receivedCount = new AtomicLong(0L);
    private final AtomicLong reconnectCount = new AtomicLong(0L);

    // 发布失败与连接生命周期异常采用独立限频桶，防止高频入队失败压制断连/重订等关键运维告警
    private final WarnRateLimiter publishWarnLimiter;
    private final WarnRateLimiter lifecycleWarnLimiter;

    // =========================================================================
    // 构造器与生命周期入口
    // =========================================================================

    /**
     * 使用指定配置和独立 Lettuce 传输层构造通知器。
     */
    public RedisScheduleWakeupNotifier(RedisWakeupConfig config) {
        this(config, new LettuceRedisWakeupTransport(config));
    }

    /**
     * 使用指定配置并复用宿主共享 {@link ClientResources} 构造通知器。
     */
    public RedisScheduleWakeupNotifier(RedisWakeupConfig config, ClientResources sharedClientResources) {
        this(config, new LettuceRedisWakeupTransport(config, sharedClientResources));
    }

    /**
     * 使用自定义 {@link RedisWakeupTransport} 构造通知器（主要用于离线单测或深度定制）。
     */
    public RedisScheduleWakeupNotifier(RedisWakeupConfig config, RedisWakeupTransport transport) {
        this.config = Objects.requireNonNull(config, "config 不能为空");
        this.transport = Objects.requireNonNull(transport, "transport 不能为空");
        this.instanceId = UUID.randomUUID().toString().replace("-", "").substring(0, 16);
        long intervalNanos = config.errorLogInterval().toNanos();
        this.publishWarnLimiter = new WarnRateLimiter(intervalNanos);
        this.lifecycleWarnLimiter = new WarnRateLimiter(intervalNanos);
    }

    /**
     * 幂等启动后台连接与重订阅协调线程（非阻塞，Redis 不可达亦不会导致启动失败）。
     */
    public void start() {
        if (closed.get() || !started.compareAndSet(false, true)) {
            return;
        }
        stateLock.lock();
        try {
            if (closed.get()) {
                return;
            }
            if (state == WakeupState.IDLE) {
                state = WakeupState.CONNECTING;
            }
            Thread worker = new Thread(this::coordinatorLoop, "ateng-job-redis-wakeup");
            worker.setDaemon(true);
            this.coordinatorThread = worker;
            worker.start();
        } finally {
            stateLock.unlock();
        }
    }

    // =========================================================================
    // 可观测诊断访问器
    // =========================================================================

    /** 当前生效的配置快照。 */
    public RedisWakeupConfig config() {
        return config;
    }

    /** 当前唤醒通道可观测运行态。 */
    public WakeupState state() {
        return state;
    }

    /** 累计成功异步发布的唤醒信号次数。 */
    public long publishedCount() {
        return publishedCount.get();
    }

    /** Redis 断连或失败期间静默降级丢弃的发布信号次数（任务已安全落库，由 DB 轮询兜底）。 */
    public long droppedPublishCount() {
        return droppedPublishCount.get();
    }

    /** 累计从远端 Redis 接收并分发到本地监听器的有效唤醒次数（不含自身回声）。 */
    public long receivedCount() {
        return receivedCount.get();
    }

    /** 累计触发运行期断连重连恢复的次数。 */
    public long reconnectCount() {
        return reconnectCount.get();
    }

    // =========================================================================
    // ScheduleWakeupNotifier 契约实现
    // =========================================================================

    @Override
    public void notifyDue(String workerGroup) {
        String normalizedGroup = normalizeWorkerGroup(workerGroup);
        // 1. 优先零延迟唤醒同 JVM 本地监听器，确保本地节点不受任何网络抖动影响
        dispatchLocal(normalizedGroup);

        if (closed.get()) {
            return;
        }
        // 2. 懒启动后台建连，确保纯生产者节点首次发信号即自动初始化传输层
        ensureStarted();

        // 3. 尽力异步发布至 Redis Pub/Sub；任何同步或异步失败均捕获并限频降级，绝不中断业务事务
        if (!transport.isConnected()) {
            handlePublishFailure(normalizedGroup, null);
            return;
        }
        String channel = config.channelFor(normalizedGroup);
        try {
            CompletionStage<Void> future = transport.publishAsync(channel, instanceId, config.shardedPubSub());
            future.whenComplete((ignored, ex) -> {
                if (ex == null) {
                    publishedCount.incrementAndGet();
                } else {
                    handlePublishFailure(normalizedGroup, ex);
                }
            });
        } catch (Throwable ex) {
            handlePublishFailure(normalizedGroup, ex);
        }
    }

    @Override
    public AutoCloseable subscribe(String workerGroup, Runnable listener) {
        String normalizedGroup = normalizeWorkerGroup(workerGroup);
        Objects.requireNonNull(listener, "listener 不能为空");
        if (closed.get()) {
            return () -> {
            };
        }

        stateLock.lock();
        try {
            if (closed.get()) {
                return () -> {
                };
            }
            localListeners.computeIfAbsent(normalizedGroup, k -> new CopyOnWriteArrayList<>()).add(listener);
            boolean newlyDesired = desiredGroups.add(normalizedGroup);
            if (newlyDesired && hasConnectedOnce && transport.isConnected()) {
                subscribeGroupIncrementallyUnderLock(normalizedGroup);
            }
        } finally {
            stateLock.unlock();
        }

        ensureStarted();

        AtomicBoolean handleClosed = new AtomicBoolean(false);
        return () -> {
            if (!handleClosed.compareAndSet(false, true)) {
                return;
            }
            unsubscribeListener(normalizedGroup, listener);
        };
    }

    private void unsubscribeListener(String workerGroup, Runnable listener) {
        stateLock.lock();
        try {
            CopyOnWriteArrayList<Runnable> list = localListeners.get(workerGroup);
            if (list == null) {
                return;
            }
            list.remove(listener);
            if (list.isEmpty()) {
                localListeners.remove(workerGroup, list);
                if (desiredGroups.remove(workerGroup) && hasConnectedOnce && transport.isConnected()) {
                    unsubscribeGroupIncrementallyUnderLock(workerGroup);
                }
            }
        } finally {
            stateLock.unlock();
        }
    }

    private void subscribeGroupIncrementallyUnderLock(String workerGroup) {
        String channel = config.channelFor(workerGroup);
        subscribedGroups.add(workerGroup);
        if (!closed.get() && state == WakeupState.CONNECTED) {
            state = WakeupState.LISTENING;
        }
        try {
            transport.subscribeAsync(List.of(channel), config.shardedPubSub()).whenComplete((ignored, ex) -> {
                if (ex != null && !closed.get()) {
                    logLifecycleWarn("增量订阅 Redis 唤醒频道 [{}] 失败，已转入后台对账重订阅", channel, null, ex);
                    requestResubscribe();
                }
            });
        } catch (Throwable ex) {
            logLifecycleWarn("增量订阅 Redis 唤醒频道 [{}] 触发同步异常，已转入后台对账重订阅", channel, null, ex);
            requestResubscribe();
        }
    }

    private void unsubscribeGroupIncrementallyUnderLock(String workerGroup) {
        String channel = config.channelFor(workerGroup);
        subscribedGroups.remove(workerGroup);
        if (!closed.get() && desiredGroups.isEmpty() && state == WakeupState.LISTENING) {
            state = WakeupState.CONNECTED;
        }
        try {
            transport.unsubscribeAsync(List.of(channel), config.shardedPubSub()).whenComplete((ignored, ex) -> {
                if (ex != null && !closed.get()) {
                    log.debug("退订 Redis 唤醒频道 [{}] 异常，已忽略: {}", channel, formatReason(ex));
                }
            });
        } catch (Throwable ex) {
            log.debug("退订 Redis 唤醒频道 [{}] 异常，已忽略: {}", channel, formatReason(ex));
        }
    }

    private void ensureStarted() {
        if (!started.get() && !closed.get()) {
            start();
        }
    }

    private void requestResubscribe() {
        stateLock.lock();
        try {
            if (!closed.get()) {
                resubscribeRequested = true;
                coordinatorWakeup.signalAll();
            }
        } finally {
            stateLock.unlock();
        }
    }

    // =========================================================================
    // 后台协调循环与差量对账（零永久挂起、防并发状态覆写）
    // =========================================================================

    /**
     * 后台协调器主循环：负责首次连接、失败指数退避重试与断连恢复后的差量频道对账。
     */
    private void coordinatorLoop() {
        RedisWakeupTransport.Listener bridge = new TransportEventBridge();
        long backoffMillis = config.initialReconnectBackoff().toMillis();
        long maxBackoffMillis = config.maxReconnectBackoff().toMillis();

        while (!closed.get()) {
            boolean needInitialConnect;
            boolean needResubscribe;
            stateLock.lock();
            try {
                needInitialConnect = !hasConnectedOnce;
                needResubscribe = hasConnectedOnce && resubscribeRequested;
            } finally {
                stateLock.unlock();
            }

            if (needInitialConnect) {
                try {
                    boolean hadDegraded = (state == WakeupState.DEGRADED_RETRYING);
                    transport.connect(bridge);
                    markInitialConnectSucceeded();
                    syncSubscriptionsAndPublishReadyState(hadDegraded || hasLocalListeners());
                    backoffMillis = config.initialReconnectBackoff().toMillis();
                } catch (Throwable ex) {
                    if (closed.get()) {
                        return;
                    }
                    // 若底层已建连但首次同步订阅失败，显式保留 resubscribeRequested=true 以防下一轮永久挂起
                    markDegradedUnderLock(true);
                    logLifecycleWarn(
                            "连接或初始化 Redis 唤醒通道 [{}] 失败，已自动降级为数据库自适应轮询（{}ms 后重试）",
                            config.sanitizedEndpointSummary(), backoffMillis, ex);
                    awaitBackoffMillis(backoffMillis);
                    backoffMillis = Math.min(maxBackoffMillis, Math.max(backoffMillis * 2L, backoffMillis + 1L));
                }
                continue;
            }

            if (needResubscribe) {
                try {
                    if (!transport.isConnected()) {
                        awaitBackoffMillis(backoffMillis);
                        backoffMillis = Math.min(maxBackoffMillis, Math.max(backoffMillis * 2L, backoffMillis + 1L));
                        continue;
                    }
                    syncSubscriptionsAndPublishReadyState(true);
                    backoffMillis = config.initialReconnectBackoff().toMillis();
                } catch (Throwable ex) {
                    if (closed.get()) {
                        return;
                    }
                    // 重订阅瞬态失败（如 Redis LOADING / CLUSTERDOWN / 超时）必须重新置位，持续退避自愈
                    markDegradedUnderLock(true);
                    logLifecycleWarn(
                            "Redis 唤醒通道 [{}] 恢复重订阅失败，继续维持轮询兜底（{}ms 后重试）",
                            config.sanitizedEndpointSummary(), backoffMillis, ex);
                    awaitBackoffMillis(backoffMillis);
                    backoffMillis = Math.min(maxBackoffMillis, Math.max(backoffMillis * 2L, backoffMillis + 1L));
                }
                continue;
            }

            // 空闲等待重订阅信号或关闭信号，零忙等零 CPU 占用
            stateLock.lock();
            try {
                while (!closed.get() && hasConnectedOnce && !resubscribeRequested) {
                    coordinatorWakeup.await();
                }
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                return;
            } finally {
                stateLock.unlock();
            }
        }
    }

    private void markInitialConnectSucceeded() {
        stateLock.lock();
        try {
            if (!closed.get()) {
                hasConnectedOnce = true;
            }
        } finally {
            stateLock.unlock();
        }
    }

    private void markDegradedUnderLock(boolean keepResubscribeFlag) {
        stateLock.lock();
        try {
            if (!closed.get()) {
                state = WakeupState.DEGRADED_RETRYING;
                if (keepResubscribeFlag && hasConnectedOnce) {
                    resubscribeRequested = true;
                }
            }
        } finally {
            stateLock.unlock();
        }
    }

    /**
     * 按连接代际号 {@code connectionEpoch} 与差量集合同步全部期望订阅，
     * 同步补齐漏订并清理僵尸退订，在确认未发生并发断连后再发布就绪态。
     */
    private void syncSubscriptionsAndPublishReadyState(boolean runCatchupDispatch) throws Exception {
        long epochBefore;
        Set<String> desiredSnapshot;
        Set<String> toSubscribe;
        Set<String> toUnsubscribe;

        stateLock.lock();
        try {
            if (closed.get()) {
                return;
            }
            epochBefore = this.connectionEpoch;
            resubscribeRequested = false;
            desiredSnapshot = new LinkedHashSet<>(desiredGroups);
            toSubscribe = new LinkedHashSet<>(desiredSnapshot);
            toSubscribe.removeAll(subscribedGroups);
            toUnsubscribe = new LinkedHashSet<>(subscribedGroups);
            toUnsubscribe.removeAll(desiredSnapshot);
        } finally {
            stateLock.unlock();
        }

        long timeoutMs = Math.max(1000L, config.commandTimeout().toMillis() * 2L);
        if (!toSubscribe.isEmpty()) {
            List<String> channels = toChannels(toSubscribe);
            transport.subscribeAsync(channels, config.shardedPubSub())
                    .toCompletableFuture()
                    .get(timeoutMs, TimeUnit.MILLISECONDS);
        }
        if (!toUnsubscribe.isEmpty()) {
            List<String> channels = toChannels(toUnsubscribe);
            transport.unsubscribeAsync(channels, config.shardedPubSub())
                    .toCompletableFuture()
                    .get(timeoutMs, TimeUnit.MILLISECONDS);
        }

        if (closed.get()) {
            return;
        }

        // 先执行本地补偿唤醒，再向外发布就绪态，避免恢复瞬间错失在途信号
        if (runCatchupDispatch && transport.isConnected()) {
            dispatchAllLocal();
        }

        boolean publishedReady;
        int activeGroupCount;
        stateLock.lock();
        try {
            if (closed.get()) {
                return;
            }
            // 若异步订阅期间底层发生过断连或当前已不可用，严禁覆写 DEGRADED_RETRYING
            if (this.connectionEpoch != epochBefore || !transport.isConnected()) {
                if (transport.isConnected()) {
                    resubscribeRequested = true;
                }
                return;
            }
            subscribedGroups.clear();
            subscribedGroups.addAll(desiredSnapshot);
            // 若订阅等待期间发生并发增删，置位下一轮立即差量补订/退订
            if (!subscribedGroups.equals(desiredGroups)) {
                resubscribeRequested = true;
            }
            state = desiredGroups.isEmpty() ? WakeupState.CONNECTED : WakeupState.LISTENING;
            publishedReady = true;
            activeGroupCount = desiredGroups.size();
        } finally {
            stateLock.unlock();
        }

        if (publishedReady) {
            log.info("Redis 无状态唤醒通道已就绪 [{}]，模式={}，活跃工作组数={}",
                    config.sanitizedEndpointSummary(),
                    config.shardedPubSub() ? "SHARDED(SPUBLISH/SSUBSCRIBE)" : "STANDARD(PUBLISH/SUBSCRIBE)",
                    activeGroupCount);
        }
    }

    private List<String> toChannels(Set<String> groups) {
        List<String> channels = new ArrayList<>(groups.size());
        for (String group : groups) {
            channels.add(config.channelFor(group));
        }
        return channels;
    }

    private void awaitBackoffMillis(long millis) {
        stateLock.lock();
        try {
            if (closed.get()) {
                return;
            }
            coordinatorWakeup.await(millis, TimeUnit.MILLISECONDS);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        } finally {
            stateLock.unlock();
        }
    }

    private boolean hasLocalListeners() {
        return !localListeners.isEmpty();
    }

    private void dispatchLocal(String workerGroup) {
        CopyOnWriteArrayList<Runnable> listeners = localListeners.get(workerGroup);
        if (listeners == null || listeners.isEmpty()) {
            return;
        }
        for (Runnable listener : listeners) {
            try {
                listener.run();
            } catch (Throwable ex) {
                log.warn("执行本地 ScheduleWakeupNotifier 监听器异常 [workerGroup={}]，已忽略", workerGroup, ex);
            }
        }
    }

    private void dispatchAllLocal() {
        for (String group : localListeners.keySet()) {
            dispatchLocal(group);
        }
    }

    // =========================================================================
    // 故障限频告警与优雅停机
    // =========================================================================

    private void handlePublishFailure(String workerGroup, Throwable ex) {
        droppedPublishCount.incrementAndGet();
        if (closed.get()) {
            return;
        }
        long suppressed = publishWarnLimiter.tryAcquire();
        if (suppressed < 0L) {
            return;
        }
        String suffix = suppressed > 0L ? "（期间已抑制同类告警 " + suppressed + " 次）" : "";
        log.warn("发布 Redis 唤醒信号失败 [workerGroup={}, endpoint={}]，业务任务已安全落库并由轮询兜底；原因={} {}",
                workerGroup, config.sanitizedEndpointSummary(), formatReason(ex), suffix);
    }

    private void logLifecycleWarn(String template, Object arg1, Object arg2, Throwable ex) {
        long suppressed = lifecycleWarnLimiter.tryAcquire();
        if (suppressed < 0L) {
            return;
        }
        String suffix = suppressed > 0L ? "（期间已抑制同类告警 " + suppressed + " 次）" : "";
        String reason = formatReason(ex);
        if (arg2 == null) {
            log.warn(template + "；原因={} {}", arg1, reason, suffix);
        } else {
            log.warn(template + "；原因={} {}", arg1, arg2, reason, suffix);
        }
    }

    /**
     * 解包异步包装异常并提取可读根因；若 {@code message} 为空则回退异常类名，避免日志出现 {@code 原因=null}。
     */
    static String formatReason(Throwable ex) {
        if (ex == null) {
            return "connection unavailable";
        }
        Throwable root = ex;
        while ((root instanceof CompletionException || root instanceof ExecutionException)
                && root.getCause() != null) {
            root = root.getCause();
        }
        String msg = root.getMessage();
        return (msg == null || msg.isBlank()) ? root.getClass().getSimpleName() : msg;
    }

    private static String normalizeWorkerGroup(String workerGroup) {
        if (workerGroup == null || workerGroup.isBlank()) {
            throw new IllegalArgumentException("workerGroup 不能为空白");
        }
        return workerGroup.trim();
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        Thread worker;
        stateLock.lock();
        try {
            // 持锁写入终态 CLOSED，确保不可被任何并发线程覆写
            state = WakeupState.CLOSED;
            desiredGroups.clear();
            subscribedGroups.clear();
            resubscribeRequested = false;
            connectionEpoch++;
            coordinatorWakeup.signalAll();
            worker = this.coordinatorThread;
        } finally {
            stateLock.unlock();
        }
        localListeners.clear();
        if (worker != null) {
            worker.interrupt();
        }
        try {
            transport.close();
        } catch (Exception ex) {
            log.debug("关闭 RedisWakeupTransport 异常，已忽略", ex);
        }
        if (worker != null && worker != Thread.currentThread()) {
            try {
                worker.join(Math.min(1000L, config.shutdownTimeout().toMillis()));
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /**
     * 供单测核验限频桶抑制统计（包内可见）。
     */
    long suppressedPublishWarnings() {
        return publishWarnLimiter.currentSuppressed();
    }

    /**
     * 无锁独立告警限频器（免疫 {@code System.nanoTime() == 0L} 边界）。
     */
    static final class WarnRateLimiter {
        private final long intervalNanos;
        private final AtomicBoolean hasLoggedOnce = new AtomicBoolean(false);
        private final AtomicLong lastLoggedNanos = new AtomicLong(0L);
        private final AtomicLong suppressedCount = new AtomicLong(0L);

        WarnRateLimiter(long intervalNanos) {
            this.intervalNanos = Math.max(0L, intervalNanos);
        }

        /**
         * 尝试获取本次日志输出配额；允许打印时返回期间累计被抑制次数（{@code >= 0}），被抑制时返回 {@code -1}。
         */
        long tryAcquire() {
            if (intervalNanos == 0L) {
                return suppressedCount.getAndSet(0L);
            }
            long now = System.nanoTime();
            if (!hasLoggedOnce.get() && hasLoggedOnce.compareAndSet(false, true)) {
                lastLoggedNanos.set(now);
                return suppressedCount.getAndSet(0L);
            }
            long prev = lastLoggedNanos.get();
            if ((now - prev) < intervalNanos) {
                suppressedCount.incrementAndGet();
                return -1L;
            }
            if (lastLoggedNanos.compareAndSet(prev, now)) {
                return suppressedCount.getAndSet(0L);
            }
            suppressedCount.incrementAndGet();
            return -1L;
        }

        long currentSuppressed() {
            return suppressedCount.get();
        }
    }

    /**
     * 传输层异步事件桥接：所有回调严格非阻塞，可直接运行于 Netty EventLoop 线程。
     */
    private final class TransportEventBridge implements RedisWakeupTransport.Listener {

        @Override
        public void onMessage(String channel, String payload) {
            if (closed.get()) {
                return;
            }
            // 过滤本实例自身广播产生的回声（本地已在 notifyDue 同步唤醒一次，避免重复抖动）
            if (instanceId.equals(payload)) {
                return;
            }
            Optional<String> workerGroup = config.extractWorkerGroup(channel);
            if (workerGroup.isEmpty()) {
                return;
            }
            receivedCount.incrementAndGet();
            dispatchLocal(workerGroup.get());
        }

        @Override
        public void onConnected() {
            if (closed.get()) {
                return;
            }
            reconnectCount.incrementAndGet();
            stateLock.lock();
            try {
                if (closed.get()) {
                    return;
                }
                // 断连重连或分片拓扑迁移后清空旧订阅记录，确保全量重订
                subscribedGroups.clear();
                resubscribeRequested = true;
                coordinatorWakeup.signalAll();
            } finally {
                stateLock.unlock();
            }
        }

        @Override
        public void onDisconnected(Throwable cause) {
            if (closed.get()) {
                return;
            }
            stateLock.lock();
            try {
                if (closed.get()) {
                    return;
                }
                connectionEpoch++;
                subscribedGroups.clear();
                state = WakeupState.DEGRADED_RETRYING;
            } finally {
                stateLock.unlock();
            }
            logLifecycleWarn("Redis 唤醒订阅连接断开 [{}]，已静默降级为数据库轮询兜底，等待自动重连",
                    config.sanitizedEndpointSummary(), null, cause);
            // 断连瞬间触发本地补偿唤醒，避免断连边界遗漏刚刚提交的待执行任务
            dispatchAllLocal();
        }
    }
}
