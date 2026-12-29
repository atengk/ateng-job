package io.github.atengk.job.core.event;

import io.github.atengk.job.core.model.ExecutionEvent;
import io.github.atengk.job.core.spi.ExecutionEventSink;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.IntSupplier;

/**
 * 接缝四旁路事件异步背压与故障隔离共享基座（纯 JDK 17、零 {@code synchronized}）。
 *
 * <p>主流程概览：</p>
 * <ol>
 *   <li><strong>非阻塞微秒级接入</strong>：{@link #onEvent(ExecutionEvent)} 仅执行白名单过滤与有界
 *       {@link ArrayBlockingQueue#offer(Object)} 入队（含关停二次校验杜绝并发滞留），队列满或通道关闭时立即安全降级丢弃、
 *       累计指标并输出限频 {@code WARN} 日志，绝不抛异常、绝不阻塞核心调度与终态结算路径；</li>
 *   <li><strong>独立守护派发与有界退避重试</strong>：后台派发线程（支持平台守护线程与 JDK 21+ 虚拟线程）逐条调用子类
 *       {@link #deliver(ExecutionEvent)}；遇到 {@link NonRetryableEventDeliveryException} 立即快速失败，
 *       遇到瞬时故障时按可被打断的指数退避执行有限次重试；</li>
 *   <li><strong>优雅停机排空与零线程泄漏</strong>：{@link #close()} 立即唤醒退避等待并按 {@code shutdownTimeout}
 *       尽力排空在途事件，超时后中断慢速阻塞 I/O、统计残余未投递事件，并保证在 {@code finally} 中回调
 *       {@link #closeResources()} 释放下游客户端资源。</li>
 * </ol>
 *
 * <p>子类必须在自身全部 {@code final} 依赖字段初始化完成后，在构造器末尾显式调用 {@link #startDispatchers()}
 * 以启动后台派发线程，避免父构造器提前发布未完全初始化对象引用。</p>
 *
 * @author Ateng
 * @since 2026-12-29
 */
public abstract class AsyncExecutionEventSink implements ExecutionEventSink, AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(AsyncExecutionEventSink.class);

    private static final long IDLE_POLL_TIMEOUT_MS = 200L;
    private static final long INTERRUPT_JOIN_GRACE_MS = 1_000L;

    private final String channelName;
    private final AsyncEventDispatchConfig dispatchConfig;
    private final EventDeliveryMetrics metrics;
    private final ArrayBlockingQueue<ExecutionEvent> queue;
    // 强持有队列水位提供器，确保 Micrometer Gauge 弱引用在 Sink 存活期内绝不因 Minor GC 退化为 NaN
    private final IntSupplier queueSizeSupplier;

    private final AtomicBoolean started = new AtomicBoolean(false);
    private final AtomicBoolean shutdownRequested = new AtomicBoolean(false);
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final AtomicLong drainDeadlineNanos = new AtomicLong(0L);

    // 使用 ReentrantLock + Condition 替代 synchronized / Thread.sleep，兼顾虚拟线程零 Pinning 与停机即时唤醒
    private final ReentrantLock backoffLock = new ReentrantLock();
    private final Condition backoffCondition = backoffLock.newCondition();

    private final List<Thread> workerThreads = new ArrayList<>();
    private final ReentrantLock lifecycleLock = new ReentrantLock();

    // 运行态原子统计计数
    private final AtomicLong enqueuedCount = new AtomicLong(0L);
    private final AtomicLong deliveredCount = new AtomicLong(0L);
    private final AtomicLong droppedQueueFullCount = new AtomicLong(0L);
    private final AtomicLong droppedFilteredCount = new AtomicLong(0L);
    private final AtomicLong droppedClosedCount = new AtomicLong(0L);
    private final AtomicLong retryCount = new AtomicLong(0L);
    private final AtomicLong failedCount = new AtomicLong(0L);

    // 限频告警日志状态（队列满与投递失败两条日志流独立限频，单原子引用消除并发双打竞态）
    private final LogRateLimiter queueFullLogLimiter;
    private final LogRateLimiter failureLogLimiter;

    protected AsyncExecutionEventSink(String channelName,
                                      AsyncEventDispatchConfig dispatchConfig,
                                      EventDeliveryMetrics metrics) {
        if (channelName == null || channelName.isBlank()) {
            throw new IllegalArgumentException("channelName 不能为空");
        }
        this.channelName = channelName.trim();
        this.dispatchConfig = Objects.requireNonNull(dispatchConfig, "dispatchConfig 不能为空");
        this.metrics = metrics != null ? metrics : EventDeliveryMetrics.noop();
        this.queue = new ArrayBlockingQueue<>(dispatchConfig.queueCapacity());
        this.queueSizeSupplier = this.queue::size;
        long logIntervalNanos = dispatchConfig.errorLogInterval().toNanos();
        this.queueFullLogLimiter = new LogRateLimiter(logIntervalNanos);
        this.failureLogLimiter = new LogRateLimiter(logIntervalNanos);
        safeMetric(() -> this.metrics.registerQueueDepth(this.channelName, this.queueSizeSupplier));
    }

    // ===== 1. 生命周期管理 =====

    /**
     * 启动独立后台守护派发线程（幂等，应在子类构造器完成自身字段初始化后调用）。
     */
    protected final void startDispatchers() {
        lifecycleLock.lock();
        try {
            if (closed.get() || !started.compareAndSet(false, true)) {
                return;
            }
            ThreadFactory factory = createThreadFactory("ateng-job-event-" + channelName + "-", dispatchConfig.virtualThreads());
            try {
                for (int i = 0; i < dispatchConfig.workerThreads(); i++) {
                    Thread worker = factory.newThread(this::runWorkerLoop);
                    worker.start();
                    workerThreads.add(worker);
                }
            } catch (RuntimeException | Error ex) {
                // 部分线程启动失败时立即回滚已启动线程，防止后台守护线程泄漏
                shutdownRequested.set(true);
                for (Thread startedWorker : workerThreads) {
                    startedWorker.interrupt();
                }
                workerThreads.clear();
                started.set(false);
                throw ex;
            }
        } finally {
            lifecycleLock.unlock();
        }
    }

    /**
     * 优雅关闭异步事件通道：先按 {@code shutdownTimeout} 尽力排空队列，再中断慢速 I/O 并释放下游客户端资源。
     */
    @Override
    public final void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        long shutdownNanos = dispatchConfig.shutdownTimeout().toNanos();
        long deadline = System.nanoTime() + shutdownNanos;
        drainDeadlineNanos.set(deadline);
        shutdownRequested.set(true);

        // 立即唤醒正在指数退避睡眠的派发线程，避免停机卡满退避窗口
        signalBackoffWaiters();

        List<Thread> workersSnapshot;
        lifecycleLock.lock();
        try {
            workersSnapshot = List.copyOf(workerThreads);
        } finally {
            lifecycleLock.unlock();
        }

        boolean interrupted = false;
        try {
            // 1. 在 shutdownTimeout 预算内等待派发线程自然排空退出
            for (Thread worker : workersSnapshot) {
                long remainingNanos = deadline - System.nanoTime();
                if (remainingNanos <= 0L) {
                    break;
                }
                interrupted |= joinThread(worker, remainingNanos);
            }

            // 2. 对超时仍阻塞在下游慢速网络 I/O 的线程发出中断信号并给予短暂收尾窗口
            List<Thread> stillAlive = new ArrayList<>();
            for (Thread worker : workersSnapshot) {
                if (worker.isAlive()) {
                    worker.interrupt();
                    stillAlive.add(worker);
                }
            }
            if (!stillAlive.isEmpty()) {
                long graceDeadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(INTERRUPT_JOIN_GRACE_MS);
                for (Thread worker : stillAlive) {
                    long remainingNanos = graceDeadline - System.nanoTime();
                    if (remainingNanos <= 0L) {
                        break;
                    }
                    interrupted |= joinThread(worker, remainingNanos);
                }
            }

            // 3. 将排空超时后仍残留队列中的事件记入 closed 丢弃统计，确保指标账本守恒
            List<ExecutionEvent> remainingEvents = new ArrayList<>();
            queue.drainTo(remainingEvents);
            if (!remainingEvents.isEmpty()) {
                for (ExecutionEvent dropped : remainingEvents) {
                    safeMetric(() -> metrics.onDroppedClosed(channelName, dropped.type()));
                    droppedClosedCount.incrementAndGet();
                }
                log.warn("[AtengJob][Event:{}] 优雅停机排空超时，剩余 {} 条未投递事件已安全降级丢弃",
                        channelName, remainingEvents.size());
            }
        } finally {
            try {
                closeResources();
            } catch (Exception ex) {
                log.warn("[AtengJob][Event:{}] 释放底层事件客户端资源失败: {}", channelName, ex.getMessage(), ex);
            }
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    // ===== 2. 接缝四主入口（非阻塞热路径） =====

    /**
     * 非阻塞接入领域事件：过滤、有界入队、队列满立刻降级丢弃，严禁抛出异常或拖慢调用线程。
     *
     * @param event 领域事件
     */
    @Override
    public final void onEvent(ExecutionEvent event) {
        if (event == null || event.type() == null) {
            return;
        }
        try {
            if (!dispatchConfig.includes(event.type())) {
                safeMetric(() -> metrics.onDroppedFiltered(channelName, event.type()));
                droppedFilteredCount.incrementAndGet();
                return;
            }
            if (shutdownRequested.get()) {
                safeMetric(() -> metrics.onDroppedClosed(channelName, event.type()));
                droppedClosedCount.incrementAndGet();
                return;
            }
            if (queue.offer(event)) {
                // 并发关停二次检查：避免 onEvent 与 close() 竞态导致事件永久滞留在已关闭队列中
                if (shutdownRequested.get() && queue.remove(event)) {
                    safeMetric(() -> metrics.onDroppedClosed(channelName, event.type()));
                    droppedClosedCount.incrementAndGet();
                    return;
                }
                safeMetric(() -> metrics.onEnqueued(channelName, event.type()));
                enqueuedCount.incrementAndGet();
                return;
            }
            // 有界队列已打满：立即采取背压降级丢弃，保障主调度路径零阻塞
            safeMetric(() -> metrics.onDroppedQueueFull(channelName, event.type()));
            long totalDropped = droppedQueueFullCount.incrementAndGet();
            logRateLimitedQueueFull(event, totalDropped);
        } catch (RuntimeException ex) {
            // 绝对故障隔离：任何意外运行时异常均不得向外传播至 JobEngine
            logRateLimitedFailure(event, "onEvent 内部异常: " + ex.getMessage(), ex);
        }
    }

    // ===== 3. 后台派发与指数退避重试 =====

    private void runWorkerLoop() {
        while (true) {
            ExecutionEvent event;
            if (shutdownRequested.get()) {
                // 若当前线程已收到停机超时中断信号或排空预算耗尽，立即退出交由 close() 汇总剩余未投递条目
                if (Thread.currentThread().isInterrupted()
                        || System.nanoTime() - drainDeadlineNanos.get() >= 0L) {
                    return;
                }
                event = queue.poll();
                if (event == null) {
                    return;
                }
            } else {
                try {
                    event = queue.poll(IDLE_POLL_TIMEOUT_MS, TimeUnit.MILLISECONDS);
                } catch (InterruptedException ex) {
                    if (shutdownRequested.get()) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                    continue;
                }
                if (event == null) {
                    continue;
                }
            }
            deliverWithRetry(event);
        }
    }

    private void deliverWithRetry(ExecutionEvent event) {
        int maxAttempts = 1 + dispatchConfig.maxRetries();
        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            long startNanos = System.nanoTime();
            try {
                deliver(event);
                long durationMs = TimeUnit.NANOSECONDS.toMillis(Math.max(0L, System.nanoTime() - startNanos));
                // 先上报指标再更新计数，确保外部经 stats() 观测到投递完成时 Micrometer 指标已就绪
                safeMetric(() -> metrics.onDelivered(channelName, event.type(), durationMs));
                deliveredCount.incrementAndGet();
                return;
            } catch (NonRetryableEventDeliveryException ex) {
                safeMetric(() -> metrics.onFailed(channelName, event.type(), EventDeliveryMetrics.FAIL_REASON_NON_RETRYABLE));
                failedCount.incrementAndGet();
                logRateLimitedFailure(event, "不可重试失败: " + ex.getMessage(), null);
                return;
            } catch (InterruptedException ex) {
                if (shutdownRequested.get()) {
                    Thread.currentThread().interrupt();
                }
                safeMetric(() -> metrics.onFailed(channelName, event.type(), EventDeliveryMetrics.FAIL_REASON_INTERRUPTED));
                failedCount.incrementAndGet();
                logRateLimitedFailure(event, "派发线程被中断: " + ex.getMessage(), null);
                return;
            } catch (Exception ex) {
                boolean hasMoreAttempts = attempt < maxAttempts && !shutdownRequested.get();
                if (!hasMoreAttempts) {
                    safeMetric(() -> metrics.onFailed(channelName, event.type(), EventDeliveryMetrics.FAIL_REASON_EXHAUSTED));
                    failedCount.incrementAndGet();
                    logRateLimitedFailure(event, "已尝试 " + attempt + "/" + maxAttempts + " 次仍投递失败: " + ex.getMessage(), null);
                    return;
                }
                long backoffNanos = computeBackoffNanos(attempt);
                if (!awaitBackoff(backoffNanos)) {
                    // 退避期间收到停机信号：不再发起新一轮重试，也不虚报 retryCount
                    safeMetric(() -> metrics.onFailed(channelName, event.type(), EventDeliveryMetrics.FAIL_REASON_INTERRUPTED));
                    failedCount.incrementAndGet();
                    return;
                }
                int failedAttempt = attempt;
                safeMetric(() -> metrics.onRetry(channelName, event.type(), failedAttempt));
                retryCount.incrementAndGet();
            }
            // Error 类型（如 OutOfMemoryError）不静默吞噬，交由 UncaughtExceptionHandler 显式暴露
        }
    }

    private long computeBackoffNanos(int failedAttempt) {
        long initialNanos = dispatchConfig.retryInitialBackoff().toNanos();
        long maxNanos = dispatchConfig.retryMaxBackoff().toNanos();
        int shift = Math.min(failedAttempt - 1, 30);
        long multiplier = 1L << shift;
        long candidate = initialNanos > Long.MAX_VALUE / multiplier ? Long.MAX_VALUE : initialNanos * multiplier;
        return Math.min(candidate, maxNanos);
    }

    private boolean awaitBackoff(long backoffNanos) {
        if (backoffNanos <= 0L) {
            return !shutdownRequested.get();
        }
        long deadlineNanos = System.nanoTime() + backoffNanos;
        backoffLock.lock();
        try {
            while (!shutdownRequested.get()) {
                long remainingNanos = deadlineNanos - System.nanoTime();
                if (remainingNanos <= 0L) {
                    return true;
                }
                backoffCondition.awaitNanos(remainingNanos);
            }
            return false;
        } catch (InterruptedException ex) {
            if (shutdownRequested.get()) {
                Thread.currentThread().interrupt();
            }
            return false;
        } finally {
            backoffLock.unlock();
        }
    }

    private void signalBackoffWaiters() {
        backoffLock.lock();
        try {
            backoffCondition.signalAll();
        } finally {
            backoffLock.unlock();
        }
    }

    // ===== 4. 子类扩展钩子与状态查询 =====

    /**
     * 向具体下游协议（Webhook / Kafka / RabbitMQ / RocketMQ）执行单次事件投递。
     *
     * <p>子类抛出 {@link NonRetryableEventDeliveryException} 时基座将立即放弃重试；
     * 抛出其他 {@link Exception} 时基座将在剩余重试预算内按指数退避重试。</p>
     *
     * @param event 待投递事件
     * @throws NonRetryableEventDeliveryException 确定性不可重试失败
     * @throws Exception                          瞬时网络/下游异常
     */
    protected abstract void deliver(ExecutionEvent event) throws Exception;

    /**
     * 在优雅关闭所有派发线程之后释放底层客户端资源（默认空实现，子类按需覆写）。
     */
    protected void closeResources() {
    }

    /**
     * 返回通道名称标识（如 {@code webhook}、{@code kafka}）。
     *
     * @return 通道名称
     */
    public final String channelName() {
        return channelName;
    }

    /**
     * 返回当前异步背压配置快照。
     *
     * @return 异步派发配置
     */
    public final AsyncEventDispatchConfig dispatchConfig() {
        return dispatchConfig;
    }

    /**
     * 返回当前通道是否已触发关闭。
     *
     * @return 已关闭返回 {@code true}
     */
    public final boolean isClosed() {
        return closed.get();
    }

    /**
     * 采样并返回当前通道运行态统计快照。
     *
     * @return 不可变统计快照
     */
    public final EventDeliveryStats stats() {
        return new EventDeliveryStats(
                enqueuedCount.get(),
                deliveredCount.get(),
                droppedQueueFullCount.get(),
                droppedFilteredCount.get(),
                droppedClosedCount.get(),
                retryCount.get(),
                failedCount.get(),
                queue.size(),
                dispatchConfig.queueCapacity()
        );
    }

    /**
     * 返回队列满告警日志实际输出次数（包级可见，供限频确定性单测验证）。
     */
    final long queueFullWarnEmitCount() {
        return queueFullLogLimiter.emittedCount();
    }

    /**
     * 返回最近一次队列满告警日志上报的期间抑制条数（包级可见，供限频确定性单测验证）。
     */
    final long lastQueueFullWarnSuppressed() {
        return queueFullLogLimiter.lastSuppressedOnEmit();
    }

    /**
     * 返回投递失败告警日志实际输出次数（包级可见，供限频确定性单测验证）。
     */
    final long failureWarnEmitCount() {
        return failureLogLimiter.emittedCount();
    }

    /**
     * 返回最近一次投递失败告警日志上报的期间抑制条数（包级可见，供限频确定性单测验证）。
     */
    final long lastFailureWarnSuppressed() {
        return failureLogLimiter.lastSuppressedOnEmit();
    }

    // ===== 5. 限频日志与线程工厂辅助 =====

    private void logRateLimitedQueueFull(ExecutionEvent event, long totalDropped) {
        long suppressed = queueFullLogLimiter.tryAcquirePermit();
        if (suppressed >= 0L) {
            log.warn("[AtengJob][Event:{}] 异步事件有界队列已满(capacity={})，已安全降级丢弃事件 "
                            + "[type={}, definitionKey={}, executionId={}, totalDropped={}, suppressedSinceLastWarn={}]",
                    channelName, dispatchConfig.queueCapacity(), event.type(), event.definitionKey(),
                    event.executionId(), totalDropped, suppressed);
        }
    }

    private void logRateLimitedFailure(ExecutionEvent event, String detail, Throwable cause) {
        long suppressed = failureLogLimiter.tryAcquirePermit();
        if (suppressed >= 0L) {
            if (cause != null) {
                log.warn("[AtengJob][Event:{}] 旁路事件投递降级放弃 [type={}, definitionKey={}, executionId={}, "
                                + "totalFailed={}, suppressedSinceLastWarn={}]: {}",
                        channelName, event.type(), event.definitionKey(), event.executionId(),
                        failedCount.get(), suppressed, detail, cause);
            } else {
                log.warn("[AtengJob][Event:{}] 旁路事件投递降级放弃 [type={}, definitionKey={}, executionId={}, "
                                + "totalFailed={}, suppressedSinceLastWarn={}]: {}",
                        channelName, event.type(), event.definitionKey(), event.executionId(),
                        failedCount.get(), suppressed, detail);
            }
        }
    }

    private static void safeMetric(Runnable action) {
        try {
            action.run();
        } catch (RuntimeException ex) {
            log.debug("旁路事件指标回调执行失败（已隔离不影响主链路）: {}", ex.getMessage());
        }
    }

    private static boolean joinThread(Thread worker, long timeoutNanos) {
        if (!worker.isAlive() || timeoutNanos <= 0L) {
            return false;
        }
        long millis = timeoutNanos / 1_000_000L;
        int nanos = (int) (timeoutNanos % 1_000_000L);
        if (millis == 0L && nanos == 0) {
            return false;
        }
        try {
            worker.join(millis, nanos);
            return false;
        } catch (InterruptedException ex) {
            return true;
        }
    }

    private ThreadFactory createThreadFactory(String namePrefix, boolean preferVirtualThreads) {
        Thread.UncaughtExceptionHandler uncaughtHandler = (thread, throwable) ->
                log.error("[AtengJob][Event:{}] 旁路事件派发线程 {} 发生未捕获异常",
                        channelName, thread.getName(), throwable);

        if (preferVirtualThreads) {
            ThreadFactory virtualFactory = tryCreateVirtualThreadFactory(namePrefix, uncaughtHandler);
            if (virtualFactory != null) {
                return virtualFactory;
            }
            log.debug("[AtengJob][Event:{}] 当前 JVM 不支持虚拟线程，自动回退平台守护线程", channelName);
        }

        AtomicInteger seq = new AtomicInteger(1);
        return runnable -> {
            Thread thread = new Thread(runnable, namePrefix + seq.getAndIncrement());
            thread.setDaemon(true);
            thread.setUncaughtExceptionHandler(uncaughtHandler);
            return thread;
        };
    }

    private static ThreadFactory tryCreateVirtualThreadFactory(String namePrefix,
                                                               Thread.UncaughtExceptionHandler uncaughtHandler) {
        try {
            Method ofVirtual = Thread.class.getMethod("ofVirtual");
            Object builder = ofVirtual.invoke(null);
            Class<?> builderClass = builder.getClass();
            Method nameMethod = builderClass.getMethod("name", String.class, long.class);
            builder = nameMethod.invoke(builder, namePrefix, 1L);
            Method uncaughtMethod = builderClass.getMethod("uncaughtExceptionHandler", Thread.UncaughtExceptionHandler.class);
            builder = uncaughtMethod.invoke(builder, uncaughtHandler);
            Method factoryMethod = builderClass.getMethod("factory");
            return (ThreadFactory) factoryMethod.invoke(builder);
        } catch (ReflectiveOperationException | SecurityException ex) {
            return null;
        }
    }

    /**
     * 无锁单状态告警日志限频器：首次并发严格只放行 1 次，窗口内精准累计被抑制条数。
     */
    private static final class LogRateLimiter {

        private final long intervalNanos;
        private final AtomicReference<Long> lastEmitNanos = new AtomicReference<>(null);
        private final AtomicLong suppressedCount = new AtomicLong(0L);
        private final AtomicLong emittedCount = new AtomicLong(0L);
        private final AtomicLong lastSuppressedOnEmit = new AtomicLong(0L);

        private LogRateLimiter(long intervalNanos) {
            this.intervalNanos = intervalNanos;
        }

        /**
         * 尝试获取日志输出许可。
         *
         * @return 获准输出时返回自上次输出以来被抑制的条数（>=0）；被限频拦截时返回 {@code -1L}
         */
        long tryAcquirePermit() {
            long now = System.nanoTime();
            if (intervalNanos <= 0L) {
                lastEmitNanos.set(now);
                long suppressed = suppressedCount.getAndSet(0L);
                lastSuppressedOnEmit.set(suppressed);
                emittedCount.incrementAndGet();
                return suppressed;
            }
            while (true) {
                Long previous = lastEmitNanos.get();
                if (previous == null) {
                    if (lastEmitNanos.compareAndSet(null, now)) {
                        // 首次放行前不存在历史窗口抑制，不重置 suppressedCount，避免吞走同期落败线程刚累加的抑制计数
                        lastSuppressedOnEmit.set(0L);
                        emittedCount.incrementAndGet();
                        return 0L;
                    }
                    // 并发首次竞争落败，重新读取已写入的 previous 进入常规窗口判定
                    continue;
                }
                if (now - previous < intervalNanos) {
                    suppressedCount.incrementAndGet();
                    return -1L;
                }
                if (lastEmitNanos.compareAndSet(previous, now)) {
                    long suppressed = suppressedCount.getAndSet(0L);
                    lastSuppressedOnEmit.set(suppressed);
                    emittedCount.incrementAndGet();
                    return suppressed;
                }
            }
        }

        long emittedCount() {
            return emittedCount.get();
        }

        long lastSuppressedOnEmit() {
            return lastSuppressedOnEmit.get();
        }
    }
}
