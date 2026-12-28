package io.github.atengk.job.admin.sse;

import io.github.atengk.job.admin.exception.AdminServiceUnavailableException;
import io.github.atengk.job.core.model.ExecutionLogEntry;
import io.github.atengk.job.core.model.JobExecution;
import io.github.atengk.job.core.model.JobExecutionStatus;
import io.github.atengk.job.core.spi.JobLogStore;
import io.github.atengk.job.core.spi.LogTailListener;
import io.github.atengk.job.core.store.JobExecutionStore;
import io.github.atengk.job.engine.JobEngine;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.web.servlet.mvc.method.annotation.ResponseBodyEmitter;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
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
 * 执行日志原生 SSE 实时推流服务，协调 {@link JobLogStore#tail(String, int, long, LogTailListener)}、
 * {@code 15s} 保活心跳与终态排空收口。
 *
 * <p>并发与虚拟线程约束：</p>
 * <ul>
 *   <li>全程仅使用 {@link ReentrantLock} 与原子状态，零 {@code synchronized}，规避 JDK 21/25 虚拟线程 Carrier Pinning；</li>
 *   <li>{@link SseSession#close()} 严禁在持有 {@code sendLock} 时调用，防止与底层尾随线程 {@code join()} 发生锁反转死锁；</li>
 *   <li>单个慢连接心跳发送下沉至独立发送执行器并由 {@code heartbeatInFlight} 原子门闩防堆积，不阻塞全局定时器。</li>
 * </ul>
 *
 * @author Ateng
 * @since 2026-12-28
 */
public final class ExecutionLogStreamService implements AutoCloseable {

    /**
     * SSE 保活心跳默认间隔（15 秒）。
     */
    public static final Duration DEFAULT_HEARTBEAT_INTERVAL = Duration.ofSeconds(15);

    /**
     * 默认异步流超时时间（{@link Duration#ZERO} 表示不设强杀超时，由任务终态或客户端断连收口）。
     */
    public static final Duration DEFAULT_STREAM_TIMEOUT = Duration.ZERO;

    /**
     * 默认单节点最大同时活跃 SSE 实时日志流连接数上限（{@code 0} 表示不限制）。
     */
    public static final int DEFAULT_MAX_ACTIVE_STREAMS = 100;

    private static final Logger log = LoggerFactory.getLogger(ExecutionLogStreamService.class);
    // 使用 text/plain;charset=UTF-8 直传预编码 SSE 文本，规避 SseEmitter 默认 JSON 转换器二次序列化
    private static final MediaType TEXT_PLAIN_UTF8 = new MediaType("text", "plain", StandardCharsets.UTF_8);

    private final JobLogStore logStore;
    private final JobExecutionStore executionStore;
    private final Clock clock;
    private final SseLogFrameEncoder encoder;
    private final Duration heartbeatInterval;
    private final Duration streamTimeout;
    private final int maxActiveStreams;
    private final ScheduledExecutorService heartbeatScheduler;
    private final ExecutorService heartbeatSenderExecutor;
    private final ConcurrentHashMap<String, SseSession> activeSessions = new ConcurrentHashMap<>();
    private final AtomicInteger activeStreamSlots = new AtomicInteger(0);
    private final AtomicBoolean shutdown = new AtomicBoolean(false);

    public ExecutionLogStreamService(JobEngine jobEngine,
                                     Duration heartbeatInterval,
                                     Duration streamTimeout,
                                     boolean virtualThreads) {
        this(jobEngine, heartbeatInterval, streamTimeout, virtualThreads, DEFAULT_MAX_ACTIVE_STREAMS);
    }

    public ExecutionLogStreamService(JobEngine jobEngine,
                                     Duration heartbeatInterval,
                                     Duration streamTimeout,
                                     boolean virtualThreads,
                                     int maxActiveStreams) {
        Objects.requireNonNull(jobEngine, "jobEngine 不能为空");
        this.heartbeatInterval = heartbeatInterval == null ? DEFAULT_HEARTBEAT_INTERVAL : heartbeatInterval;
        if (this.heartbeatInterval.toMillis() < 10L) {
            throw new IllegalArgumentException("sseHeartbeatInterval 必须至少为 10ms");
        }
        this.streamTimeout = streamTimeout == null ? DEFAULT_STREAM_TIMEOUT : streamTimeout;
        if (this.streamTimeout.isNegative()) {
            throw new IllegalArgumentException("sseStreamTimeout 不能为负数");
        }
        if (maxActiveStreams < 0) {
            throw new IllegalArgumentException("sseMaxActiveStreams 不能为负数");
        }
        this.maxActiveStreams = maxActiveStreams;
        this.logStore = jobEngine.logStore();
        this.executionStore = jobEngine.executionStore();
        this.clock = jobEngine.clock();
        this.encoder = new SseLogFrameEncoder(jobEngine.jsonCodec());
        this.heartbeatScheduler = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "ateng-job-sse-heartbeat");
            thread.setDaemon(true);
            return thread;
        });
        this.heartbeatSenderExecutor = createHeartbeatSenderExecutor(virtualThreads);
    }

    /**
     * 为指定已鉴权 {@link JobExecution} 建立从 {@code cursor} 断点续推的 SSE 流。
     *
     * @param execution 已通过租户与工作组权限校验的目标执行实例
     * @param cursor    断点游标（缺省为 {@link ExecutionLogCursor#INITIAL}）
     * @return 已绑定实时尾随与心跳保活的 {@link SseEmitter}
     */
    public SseEmitter openStream(JobExecution execution, ExecutionLogCursor cursor) {
        Objects.requireNonNull(execution, "execution 不能为空");
        ExecutionLogCursor safeCursor = cursor == null ? ExecutionLogCursor.INITIAL : cursor;
        if (shutdown.get()) {
            throw new IllegalStateException("SSE 日志流服务已关闭");
        }
        if (!tryAcquireStreamSlot()) {
            throw new AdminServiceUnavailableException(
                    "SSE_CAPACITY_EXCEEDED",
                    "当前节点活跃 SSE 实时日志流已达上限 (" + maxActiveStreams + ")，请稍后重试",
                    Map.of("maxActiveStreams", maxActiveStreams));
        }

        long emitterTimeoutMs = streamTimeout.isZero() ? 0L : Math.max(1L, streamTimeout.toMillis());
        SseEmitter emitter;
        SseSession session;
        String sessionId = UUID.randomUUID().toString();
        try {
            emitter = new SseEmitter(emitterTimeoutMs);
            session = new SseSession(sessionId, execution.id(), safeCursor, emitter);
        } catch (RuntimeException | Error ex) {
            activeStreamSlots.decrementAndGet();
            throw ex;
        }
        activeSessions.put(sessionId, session);

        emitter.onCompletion(session::close);
        emitter.onTimeout(session::close);
        emitter.onError(ex -> session.close());

        // 预先入队空块以促使容器在初始化完成瞬间提交 HTTP 200 text/event-stream 响应头
        session.enqueueInitialFlush();

        AutoCloseable tailSubscription;
        try {
            tailSubscription = logStore.tail(
                    execution.id(), safeCursor.attempt(), safeCursor.seq(), session.tailListener());
        } catch (RuntimeException ex) {
            activeSessions.remove(sessionId);
            session.markClosedWithoutCompleting();
            throw ex;
        }

        long intervalMs = heartbeatInterval.toMillis();
        ScheduledFuture<?> heartbeatFuture;
        try {
            heartbeatFuture = heartbeatScheduler.scheduleAtFixedRate(
                    session::dispatchHeartbeat, intervalMs, intervalMs, TimeUnit.MILLISECONDS);
        } catch (RuntimeException ex) {
            // 关闭窗口竞态兜底：若调度器已关闭抛出 RejectedExecutionException，立即回收刚创建的 tail 订阅与会话
            session.markClosedWithoutCompleting();
            closeQuietly(tailSubscription, execution.id());
            throw ex;
        }
        session.attach(tailSubscription, heartbeatFuture);
        // 与 ExecutionLogStreamService.close() 并发竞态兜底：若刚完成 attach 期间服务已关闭，立即回收
        if (shutdown.get()) {
            session.close();
            throw new IllegalStateException("SSE 日志流服务已关闭");
        }
        return emitter;
    }

    /**
     * 返回当前仍处于活跃态的 SSE 日志流会话数（便于观测与断连释放验证）。
     */
    public int activeStreamCount() {
        return activeSessions.size();
    }

    /**
     * 返回当前配置的保活心跳间隔。
     */
    public Duration heartbeatInterval() {
        return heartbeatInterval;
    }

    /**
     * 返回当前配置的活跃 SSE 流最大并发上限（{@code 0} 表示不限制）。
     */
    public int maxActiveStreams() {
        return maxActiveStreams;
    }

    private boolean tryAcquireStreamSlot() {
        if (maxActiveStreams <= 0) {
            activeStreamSlots.incrementAndGet();
            return true;
        }
        while (true) {
            int current = activeStreamSlots.get();
            if (current >= maxActiveStreams) {
                return false;
            }
            if (activeStreamSlots.compareAndSet(current, current + 1)) {
                return true;
            }
        }
    }

    @Override
    public void close() {
        if (!shutdown.compareAndSet(false, true)) {
            return;
        }
        List<SseSession> snapshot = new ArrayList<>(activeSessions.values());
        for (SseSession session : snapshot) {
            session.close();
        }
        heartbeatScheduler.shutdownNow();
        heartbeatSenderExecutor.shutdownNow();
    }

    private static ExecutorService createHeartbeatSenderExecutor(boolean requestVirtualThreads) {
        // engine 内部 VirtualThreadExecutors 为包私有，此处按相同策略反射启用虚拟线程以免扩大内核公开 API 面
        if (requestVirtualThreads && Runtime.version().feature() >= 21) {
            try {
                Method method = Executors.class.getMethod("newVirtualThreadPerTaskExecutor");
                return (ExecutorService) method.invoke(null);
            } catch (ReflectiveOperationException ex) {
                log.warn("SSE 心跳发送器启用虚拟线程失败，自动回退守护平台线程池", ex);
            }
        }
        AtomicInteger seq = new AtomicInteger();
        ThreadFactory factory = runnable -> {
            Thread thread = new Thread(runnable, "ateng-job-sse-sender-" + seq.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        };
        return Executors.newCachedThreadPool(factory);
    }

    private final class SseSession {

        private final String sessionId;
        private final String executionId;
        private final SseEmitter emitter;
        private final ReentrantLock sendLock = new ReentrantLock();
        private final ReentrantLock resourceLock = new ReentrantLock();
        private final AtomicBoolean closed = new AtomicBoolean(false);
        private final AtomicBoolean slotReleased = new AtomicBoolean(false);
        private final AtomicBoolean heartbeatInFlight = new AtomicBoolean(false);

        private volatile int lastAttempt;
        private volatile long lastSeq;
        private boolean endSent = false;
        private AutoCloseable tailSubscription;
        private ScheduledFuture<?> heartbeatFuture;

        private SseSession(String sessionId,
                           String executionId,
                           ExecutionLogCursor cursor,
                           SseEmitter emitter) {
            this.sessionId = sessionId;
            this.executionId = executionId;
            this.lastAttempt = cursor.attempt();
            this.lastSeq = cursor.seq();
            this.emitter = emitter;
        }

        private void enqueueInitialFlush() {
            try {
                emitter.send(Set.of(new ResponseBodyEmitter.DataWithMediaType("", TEXT_PLAIN_UTF8)));
            } catch (IOException | IllegalStateException ignored) {
                // 初始化前写入仅用于触发响应头立即下发；失败时交由后续发送路径统一收口
            }
        }

        private void attach(AutoCloseable tailSub, ScheduledFuture<?> hbFuture) {
            boolean alreadyClosed;
            resourceLock.lock();
            try {
                alreadyClosed = closed.get();
                if (!alreadyClosed) {
                    this.tailSubscription = tailSub;
                    this.heartbeatFuture = hbFuture;
                }
            } finally {
                resourceLock.unlock();
            }
            if (alreadyClosed) {
                // 关闭竞态兜底：在锁外释放刚创建的订阅与心跳任务
                hbFuture.cancel(false);
                closeQuietly(tailSub, executionId);
            }
        }

        private LogTailListener tailListener() {
            return new LogTailListener() {
                @Override
                public void onLogs(List<ExecutionLogEntry> entries) {
                    sendLogs(entries);
                }

                @Override
                public void onComplete() {
                    sendEndAndClose();
                }

                @Override
                public void onError(Throwable error) {
                    if (!closed.get()) {
                        log.warn("SSE 日志尾随订阅异常，关闭流等待客户端按 Last-Event-ID 重连: executionId={}",
                                executionId, error);
                        close();
                    }
                }
            };
        }

        private void sendLogs(List<ExecutionLogEntry> entries) {
            if (closed.get() || entries == null || entries.isEmpty()) {
                return;
            }
            ExecutionLogEntry last = entries.get(entries.size() - 1);
            sendFrame(
                    () -> encoder.encodeLogBatch(entries),
                    false,
                    () -> {
                        this.lastAttempt = last.attempt();
                        this.lastSeq = last.seq();
                    },
                    "SSE 日志推送失败（可能客户端已断开）"
            );
        }

        private void sendEndAndClose() {
            if (closed.get()) {
                return;
            }
            JobExecutionStatus finalStatus = null;
            try {
                finalStatus = executionStore.findById(executionId)
                        .map(JobExecution::status)
                        .orElse(null);
            } catch (RuntimeException ex) {
                log.debug("查询 SSE 终态状态失败: executionId={}", executionId, ex);
            }
            JobExecutionStatus resolvedStatus = finalStatus;
            sendFrame(
                    () -> encoder.encodeEnd(executionId, resolvedStatus, lastAttempt, lastSeq),
                    true,
                    null,
                    "SSE 终态 end 事件发送失败（可能客户端已断开）"
            );
        }

        private void dispatchHeartbeat() {
            if (closed.get()) {
                return;
            }
            if (!heartbeatInFlight.compareAndSet(false, true)) {
                return;
            }
            try {
                heartbeatSenderExecutor.execute(() -> {
                    try {
                        sendHeartbeat();
                    } finally {
                        heartbeatInFlight.set(false);
                    }
                });
            } catch (RuntimeException ex) {
                heartbeatInFlight.set(false);
            }
        }

        private void sendHeartbeat() {
            if (closed.get()) {
                return;
            }
            sendFrame(
                    () -> encoder.encodeHeartbeat(clock.millis()),
                    false,
                    null,
                    "SSE 心跳发送失败，识别为客户端断开并释放资源"
            );
        }

        private void sendFrame(Supplier<String> payloadSupplier,
                               boolean terminal,
                               Runnable afterSent,
                               String failureMessage) {
            boolean shouldClose = terminal;
            sendLock.lock();
            try {
                if (closed.get() || endSent) {
                    return;
                }
                if (terminal) {
                    endSent = true;
                }
                emitter.send(Set.of(new ResponseBodyEmitter.DataWithMediaType(payloadSupplier.get(), TEXT_PLAIN_UTF8)));
                if (afterSent != null) {
                    afterSent.run();
                }
                if (terminal) {
                    emitter.complete();
                }
            } catch (IOException | RuntimeException ex) {
                log.debug("{}: executionId={}", failureMessage, executionId, ex);
                shouldClose = true;
            } finally {
                sendLock.unlock();
            }
            // 始终在 sendLock 之外关闭订阅并移除活跃会话，杜绝与 tailThread.join() 锁反转死锁
            if (shouldClose) {
                close();
            }
        }

        private void releaseSlotOnce() {
            if (slotReleased.compareAndSet(false, true)) {
                activeStreamSlots.decrementAndGet();
            }
        }

        private void markClosedWithoutCompleting() {
            closed.set(true);
            activeSessions.remove(sessionId);
            releaseSlotOnce();
        }

        private void close() {
            if (!closed.compareAndSet(false, true)) {
                return;
            }
            activeSessions.remove(sessionId);
            releaseSlotOnce();

            AutoCloseable tailToClose;
            ScheduledFuture<?> hbToCancel;
            resourceLock.lock();
            try {
                tailToClose = this.tailSubscription;
                hbToCancel = this.heartbeatFuture;
                this.tailSubscription = null;
                this.heartbeatFuture = null;
            } finally {
                resourceLock.unlock();
            }

            if (hbToCancel != null) {
                hbToCancel.cancel(false);
            }
            closeQuietly(tailToClose, executionId);
            try {
                emitter.complete();
            } catch (RuntimeException ignored) {
                // 客户端断连或异步上下文已完成时忽略收尾异常
            }
        }
    }

    private static void closeQuietly(AutoCloseable closeable, String executionId) {
        if (closeable == null) {
            return;
        }
        try {
            closeable.close();
        } catch (Exception ex) {
            log.debug("关闭日志尾随订阅异常: executionId={}", executionId, ex);
        }
    }
}
