package io.github.atengk.job.server.worker;

import io.github.atengk.job.core.model.ClaimedExecution;
import io.github.atengk.job.core.spi.ScheduleWakeupNotifier;
import io.github.atengk.job.transport.http.protocol.ClaimBatchResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.context.request.async.DeferredResult;

import java.lang.reflect.Method;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;

/**
 * 基于 Spring WebMVC {@link DeferredResult} 与 {@link ScheduleWakeupNotifier} 的非阻塞长轮询认领协调器。
 *
 * <p>核心架构与并发约束：</p>
 * <ul>
 *   <li>每个 {@code WorkerGroup} 共享一条 {@link ScheduleWakeupNotifier} 订阅，避免高频连接反复订阅/退订；</li>
 *   <li>唤醒回调绝不在通知线程中阻塞执行 JDBC，而是以合并去重方式投递至独立异步执行器试领；</li>
 *   <li>通过每等待器独立的 {@link ReentrantLock} 互斥协调“唤醒认领”与“业务精确超时”，
 *       彻底消除超时刚回写空列表同时又认领走任务的黑洞竞态；</li>
 *   <li>优雅停机 {@link #close()} 瞬间释放全部挂起请求并返回空列表，不拖慢容器排空；</li>
 *   <li>全程零 {@code synchronized}，原生兼容 JDK 21/25 虚拟线程。</li>
 * </ul>
 *
 * @author Ateng
 * @since 2026-12-29
 */
public final class WorkerLongPollClaimService implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(WorkerLongPollClaimService.class);
    private static final long CONTAINER_TIMEOUT_BUFFER_MS = 5_000L;
    private static final int MAX_CACHED_GROUP_BUCKETS = 256;

    private final Clock clock;
    private final ScheduleWakeupNotifier wakeupNotifier;
    private final long defaultLongPollWaitMs;
    private final long maxLongPollWaitMs;
    private final int maxActiveLongPolls;
    private final ScheduledExecutorService timeoutScheduler;
    private final ExecutorService wakeupExecutor;

    private final ReentrantLock bucketLock = new ReentrantLock();
    private final ConcurrentHashMap<String, GroupBucket> groupBuckets = new ConcurrentHashMap<>();
    private final AtomicInteger activeLongPolls = new AtomicInteger(0);
    private final AtomicBoolean closed = new AtomicBoolean(false);

    public WorkerLongPollClaimService(Clock clock,
                                      ScheduleWakeupNotifier wakeupNotifier,
                                      Duration defaultLongPollWait,
                                      Duration maxLongPollWait,
                                      int maxActiveLongPolls,
                                      boolean virtualThreads) {
        this.clock = Objects.requireNonNull(clock, "clock 不能为空");
        this.wakeupNotifier = Objects.requireNonNull(wakeupNotifier, "wakeupNotifier 不能为空");
        this.defaultLongPollWaitMs = defaultLongPollWait == null ? 20_000L : Math.max(0L, defaultLongPollWait.toMillis());
        this.maxLongPollWaitMs = maxLongPollWait == null ? 30_000L : Math.max(0L, maxLongPollWait.toMillis());
        this.maxActiveLongPolls = Math.max(1, maxActiveLongPolls);
        this.timeoutScheduler = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread t = new Thread(runnable, "ateng-job-longpoll-timer");
            t.setDaemon(true);
            return t;
        });
        this.wakeupExecutor = createWakeupExecutor(virtualThreads);
    }

    /**
     * 发起一次支持非阻塞长轮询的批量任务认领。
     *
     * @param workerGroup     目标工作组
     * @param requestedWaitMs 客户端请求的挂起上限（毫秒；{@code null} 取默认值，{@code <= 0} 立即返回）
     * @param claimAction     实际执行一次认领的函数（应以服务端 {@code DatabaseSyncedClock} 计算时间戳）
     * @return 绑定即时返回或唤醒/超时回调的 {@link DeferredResult}
     */
    public DeferredResult<ClaimBatchResponse> claimAsync(String workerGroup,
                                                         Long requestedWaitMs,
                                                         Supplier<List<ClaimedExecution>> claimAction) {
        Objects.requireNonNull(workerGroup, "workerGroup 不能为空");
        Objects.requireNonNull(claimAction, "claimAction 不能为空");

        // 1. 首次快速尝试认领：有就绪任务立即返回，零异步挂起开销
        List<ClaimedExecution> immediate = safeClaim(claimAction);
        if (!immediate.isEmpty()) {
            return completedResult(new ClaimBatchResponse(immediate, clock.millis()));
        }

        long effectiveWaitMs = resolveEffectiveWaitMs(requestedWaitMs);
        if (effectiveWaitMs <= 0L || closed.get() || !tryAcquireSlot()) {
            return completedResult(ClaimBatchResponse.empty(clock.millis()));
        }

        // 2. 构造异步挂起句柄并先注册进组等待桶，避免注册前信号丢失；订阅异常时必须归还槽位防永久泄漏
        long containerTimeoutMs = effectiveWaitMs + CONTAINER_TIMEOUT_BUFFER_MS;
        DeferredResult<ClaimBatchResponse> deferred = new DeferredResult<>(
                containerTimeoutMs, () -> ClaimBatchResponse.empty(clock.millis()));
        GroupBucket bucket;
        try {
            bucket = getOrCreateBucket(workerGroup);
        } catch (RuntimeException | Error ex) {
            activeLongPolls.decrementAndGet();
            throw ex;
        }
        if (bucket == null) {
            activeLongPolls.decrementAndGet();
            return completedResult(ClaimBatchResponse.empty(clock.millis()));
        }
        PendingWaiter waiter = new PendingWaiter(workerGroup, bucket, claimAction, deferred);
        bucket.waiters.add(waiter);

        deferred.onCompletion(waiter::onContainerClosed);
        deferred.onTimeout(waiter::onContainerClosed);
        deferred.onError(ex -> waiter.onContainerClosed());

        // 3. Double-Check：注册订阅后再补领一次，吸收步骤 1 与步骤 2 之间到达的任务
        if (waiter.tryClaimNow()) {
            return deferred;
        }
        if (closed.get()) {
            waiter.completeEmpty();
            return deferred;
        }

        // 4. 挂载业务精确超时定时器（在独立执行器内与唤醒试领互斥完成，避免卡死单线程定时器与认领黑洞）
        try {
            ScheduledFuture<?> future = timeoutScheduler.schedule(
                    () -> submitTaskQuietly(waiter::completeEmpty),
                    effectiveWaitMs,
                    TimeUnit.MILLISECONDS);
            waiter.attachTimeoutFuture(future);
        } catch (RuntimeException ex) {
            waiter.completeEmpty();
        }
        return deferred;
    }

    /**
     * 返回当前处于挂起状态的长轮询连接数（用于观测与测试断言）。
     *
     * @return 活跃挂起数
     */
    public int activeLongPollCount() {
        return activeLongPolls.get();
    }

    /**
     * 返回当前缓存的工作组唤醒订阅桶数量（用于有界内存观测与测试断言）。
     */
    int groupBucketCount() {
        return groupBuckets.size();
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        List<GroupBucket> buckets;
        bucketLock.lock();
        try {
            buckets = new ArrayList<>(groupBuckets.values());
            groupBuckets.clear();
        } finally {
            bucketLock.unlock();
        }
        for (GroupBucket bucket : buckets) {
            closeQuietly(bucket.subscription);
            for (PendingWaiter waiter : new ArrayList<>(bucket.waiters)) {
                waiter.completeEmpty();
            }
        }
        timeoutScheduler.shutdownNow();
        wakeupExecutor.shutdownNow();
    }

    private long resolveEffectiveWaitMs(Long requestedWaitMs) {
        long raw = requestedWaitMs == null ? defaultLongPollWaitMs : requestedWaitMs;
        if (raw <= 0L) {
            return 0L;
        }
        return Math.min(raw, maxLongPollWaitMs);
    }

    private boolean tryAcquireSlot() {
        while (true) {
            int current = activeLongPolls.get();
            if (current >= maxActiveLongPolls) {
                return false;
            }
            if (activeLongPolls.compareAndSet(current, current + 1)) {
                return true;
            }
        }
    }

    private GroupBucket getOrCreateBucket(String workerGroup) {
        if (closed.get()) {
            return null;
        }
        GroupBucket existing = groupBuckets.get(workerGroup);
        if (existing != null) {
            return existing;
        }
        bucketLock.lock();
        try {
            if (closed.get()) {
                return null;
            }
            existing = groupBuckets.get(workerGroup);
            if (existing != null) {
                return existing;
            }
            if (groupBuckets.size() >= MAX_CACHED_GROUP_BUCKETS) {
                evictIdleBucketsLocked();
            }
            GroupBucket created = new GroupBucket();
            created.subscription = wakeupNotifier.subscribe(workerGroup, () -> onGroupWakeup(workerGroup));
            groupBuckets.put(workerGroup, created);
            return created;
        } finally {
            bucketLock.unlock();
        }
    }

    private void evictIdleBucketsLocked() {
        List<String> idleKeys = new ArrayList<>();
        for (var entry : groupBuckets.entrySet()) {
            if (entry.getValue().waiters.isEmpty()) {
                idleKeys.add(entry.getKey());
            }
        }
        for (String idleKey : idleKeys) {
            GroupBucket removed = groupBuckets.remove(idleKey);
            if (removed != null) {
                closeQuietly(removed.subscription);
            }
        }
    }

    private void onGroupWakeup(String workerGroup) {
        if (closed.get()) {
            return;
        }
        GroupBucket bucket = groupBuckets.get(workerGroup);
        if (bucket == null) {
            return;
        }
        List<PendingWaiter> snapshot = new ArrayList<>(bucket.waiters);
        int size = snapshot.size();
        if (size == 0) {
            return;
        }
        // 轮询偏移起点公平唤醒多个挂起 Worker，避免队首 Worker 长期垄断抢单
        int start = Math.floorMod(bucket.roundRobinCursor.getAndIncrement(), size);
        for (int i = 0; i < size; i++) {
            PendingWaiter waiter = snapshot.get((start + i) % size);
            waiter.scheduleWakeupClaim();
        }
    }

    private void submitTaskQuietly(Runnable task) {
        if (closed.get()) {
            return;
        }
        try {
            wakeupExecutor.execute(task);
        } catch (RuntimeException ignored) {
            // 停机阶段执行器已关闭，由 close() 统一释放全部挂起请求
        }
    }

    private List<ClaimedExecution> safeClaim(Supplier<List<ClaimedExecution>> claimAction) {
        List<ClaimedExecution> claimed = claimAction.get();
        return claimed == null ? List.of() : claimed;
    }

    private static DeferredResult<ClaimBatchResponse> completedResult(ClaimBatchResponse response) {
        DeferredResult<ClaimBatchResponse> deferred = new DeferredResult<>();
        deferred.setResult(response);
        return deferred;
    }

    private static ExecutorService createWakeupExecutor(boolean requestVirtualThreads) {
        if (requestVirtualThreads && Runtime.version().feature() >= 21) {
            try {
                Method method = Executors.class.getMethod("newVirtualThreadPerTaskExecutor");
                return (ExecutorService) method.invoke(null);
            } catch (ReflectiveOperationException ex) {
                log.warn("长轮询异步唤醒执行器启用虚拟线程失败，自动回退守护线程池", ex);
            }
        }
        AtomicInteger seq = new AtomicInteger();
        ThreadFactory factory = runnable -> {
            Thread thread = new Thread(runnable, "ateng-job-longpoll-wake-" + seq.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        };
        int threads = Math.max(4, Runtime.getRuntime().availableProcessors() * 2);
        return Executors.newFixedThreadPool(threads, factory);
    }

    private static void closeQuietly(AutoCloseable closeable) {
        if (closeable == null) {
            return;
        }
        try {
            closeable.close();
        } catch (Exception ignored) {
            // 停机清理阶段忽略取消订阅次要异常
        }
    }

    private static final class GroupBucket {
        private final CopyOnWriteArrayList<PendingWaiter> waiters = new CopyOnWriteArrayList<>();
        private final AtomicInteger roundRobinCursor = new AtomicInteger(0);
        private volatile AutoCloseable subscription;
    }

    private final class PendingWaiter {

        private final String workerGroup;
        private final GroupBucket bucket;
        private final Supplier<List<ClaimedExecution>> claimAction;
        private final DeferredResult<ClaimBatchResponse> deferred;
        private final ReentrantLock stateLock = new ReentrantLock();
        private final AtomicBoolean done = new AtomicBoolean(false);
        private final AtomicBoolean slotReleased = new AtomicBoolean(false);
        private final AtomicBoolean wakeScheduled = new AtomicBoolean(false);
        private final AtomicBoolean wakeAgain = new AtomicBoolean(false);
        private volatile ScheduledFuture<?> timeoutFuture;

        private PendingWaiter(String workerGroup,
                              GroupBucket bucket,
                              Supplier<List<ClaimedExecution>> claimAction,
                              DeferredResult<ClaimBatchResponse> deferred) {
            this.workerGroup = workerGroup;
            this.bucket = bucket;
            this.claimAction = claimAction;
            this.deferred = deferred;
        }

        private void attachTimeoutFuture(ScheduledFuture<?> future) {
            this.timeoutFuture = future;
            if (done.get() && future != null) {
                future.cancel(false);
            }
        }

        private void scheduleWakeupClaim() {
            if (done.get()) {
                return;
            }
            wakeAgain.set(true);
            if (!wakeScheduled.compareAndSet(false, true)) {
                return;
            }
            submitTaskQuietly(this::drainWakeupLoop);
        }

        private void drainWakeupLoop() {
            try {
                while (!done.get() && !closed.get()) {
                    wakeAgain.set(false);
                    if (tryClaimNow()) {
                        return;
                    }
                    if (!wakeAgain.get()) {
                        break;
                    }
                }
            } finally {
                wakeScheduled.set(false);
                if (!done.get() && !closed.get() && wakeAgain.get() && wakeScheduled.compareAndSet(false, true)) {
                    submitTaskQuietly(this::drainWakeupLoop);
                }
            }
        }

        private boolean tryClaimNow() {
            if (done.get()) {
                return true;
            }
            stateLock.lock();
            try {
                if (done.get() || deferred.isSetOrExpired()) {
                    cleanupLocked();
                    return true;
                }
                List<ClaimedExecution> claimed;
                try {
                    claimed = safeClaim(claimAction);
                } catch (RuntimeException ex) {
                    log.warn("长轮询唤醒后认领任务异常，释放本次挂起待下轮重试: workerGroup={}", workerGroup, ex);
                    done.set(true);
                    cleanupLocked();
                    deferred.setErrorResult(ex);
                    return true;
                }
                if (claimed.isEmpty()) {
                    return false;
                }
                done.set(true);
                cleanupLocked();
                boolean accepted = deferred.setResult(new ClaimBatchResponse(claimed, clock.millis()));
                if (!accepted) {
                    log.warn("长轮询认领结果写出时客户端连接已关闭，已认领实例将由租约到期自愈回收: workerGroup={}, count={}",
                            workerGroup, claimed.size());
                }
                return true;
            } finally {
                stateLock.unlock();
            }
        }

        private void completeEmpty() {
            if (done.get()) {
                return;
            }
            stateLock.lock();
            try {
                if (done.get()) {
                    return;
                }
                done.set(true);
                cleanupLocked();
                if (!deferred.isSetOrExpired()) {
                    deferred.setResult(ClaimBatchResponse.empty(clock.millis()));
                }
            } finally {
                stateLock.unlock();
            }
        }

        private void onContainerClosed() {
            if (done.get()) {
                cleanupResources();
                return;
            }
            stateLock.lock();
            try {
                done.set(true);
                cleanupLocked();
            } finally {
                stateLock.unlock();
            }
        }

        private void cleanupLocked() {
            cleanupResources();
        }

        private void cleanupResources() {
            bucket.waiters.remove(this);
            ScheduledFuture<?> future = this.timeoutFuture;
            if (future != null) {
                future.cancel(false);
            }
            if (slotReleased.compareAndSet(false, true)) {
                activeLongPolls.decrementAndGet();
            }
        }
    }
}
