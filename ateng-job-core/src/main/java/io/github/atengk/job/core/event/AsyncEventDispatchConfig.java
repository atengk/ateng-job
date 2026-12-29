package io.github.atengk.job.core.event;

import io.github.atengk.job.core.model.ExecutionEventType;

import java.time.Duration;
import java.util.Collection;
import java.util.Collections;
import java.util.EnumSet;
import java.util.Objects;
import java.util.Set;

/**
 * 接缝四旁路事件异步背压与故障隔离统一配置（不可变对象）。
 *
 * <p>供 Webhook、Kafka、RabbitMQ、RocketMQ 等全部只读旁路事件插件共享，
 * 统一管控有界内存队列容量、事件类型白名单、后台守护派发线程并发与虚拟线程模式、
 * 有限次指数退避重试、优雅停机排空超时及限频告警日志周期，并对所有时间上限做防溢出校验。</p>
 *
 * @author Ateng
 * @since 2026-12-29
 */
public final class AsyncEventDispatchConfig {

    // ===== 1. 预置事件白名单与参数边界常量 =====

    /**
     * 预置：全部执行与告警事件类型。
     */
    public static final Set<ExecutionEventType> ALL_EVENTS =
            Collections.unmodifiableSet(EnumSet.allOf(ExecutionEventType.class));

    /**
     * 预置：全部终态与三阶告警事件（不含高频 {@code EXECUTION_STARTED}）。
     */
    public static final Set<ExecutionEventType> TERMINAL_AND_ALERT_EVENTS =
            Collections.unmodifiableSet(EnumSet.of(
                    ExecutionEventType.EXECUTION_SUCCEEDED,
                    ExecutionEventType.EXECUTION_FAILED,
                    ExecutionEventType.EXECUTION_CANCELLED,
                    ExecutionEventType.EXECUTION_DISCARDED,
                    ExecutionEventType.ALERT_TRIGGERED,
                    ExecutionEventType.ALERT_RECOVERED
            ));

    /**
     * 预置：仅三阶防风暴告警触发与恢复事件。
     */
    public static final Set<ExecutionEventType> ALERT_ONLY_EVENTS =
            Collections.unmodifiableSet(EnumSet.of(
                    ExecutionEventType.ALERT_TRIGGERED,
                    ExecutionEventType.ALERT_RECOVERED
            ));

    /** 默认有界内存队列容量（1024 条）。 */
    public static final int DEFAULT_QUEUE_CAPACITY = 1024;
    /** 允许配置的最大队列容量（1,000,000 条）。 */
    public static final int MAX_QUEUE_CAPACITY = 1_000_000;
    /** 默认后台派发线程数（1，保障事件保序投递）。 */
    public static final int DEFAULT_WORKER_THREADS = 1;
    /** 允许配置的最大后台派发线程数（16）。 */
    public static final int MAX_WORKER_THREADS = 16;
    /** 默认单事件最大重试次数（3 次，不含首次投递）。 */
    public static final int DEFAULT_MAX_RETRIES = 3;
    /** 允许配置的最大重试次数上限（10 次）。 */
    public static final int MAX_ALLOWED_RETRIES = 10;
    /** 默认首次重试指数退避等待时间（200ms）。 */
    public static final Duration DEFAULT_RETRY_INITIAL_BACKOFF = Duration.ofMillis(200);
    /** 首次重试退避允许配置的最大上限（1 分钟，防 {@code toNanos} 溢出与长阻塞）。 */
    public static final Duration MAX_RETRY_INITIAL_BACKOFF = Duration.ofMinutes(1);
    /** 默认重试指数退避封顶时间（5s）。 */
    public static final Duration DEFAULT_RETRY_MAX_BACKOFF = Duration.ofSeconds(5);
    /** 重试退避封顶允许配置的最大上限（10 分钟）。 */
    public static final Duration MAX_RETRY_MAX_BACKOFF = Duration.ofMinutes(10);
    /** 默认优雅停机排空等待上限（5s）。 */
    public static final Duration DEFAULT_SHUTDOWN_TIMEOUT = Duration.ofSeconds(5);
    /** 优雅停机排空超时允许配置的最大上限（5 分钟）。 */
    public static final Duration MAX_SHUTDOWN_TIMEOUT = Duration.ofMinutes(5);
    /** 默认限频告警日志最小间隔（30s）。 */
    public static final Duration DEFAULT_ERROR_LOG_INTERVAL = Duration.ofSeconds(30);
    /** 限频告警日志间隔允许配置的最大上限（1 小时）。 */
    public static final Duration MAX_ERROR_LOG_INTERVAL = Duration.ofHours(1);

    private static final AsyncEventDispatchConfig DEFAULTS = builder().build();

    private final int queueCapacity;
    private final Set<ExecutionEventType> includedEvents;
    private final int workerThreads;
    private final boolean virtualThreads;
    private final int maxRetries;
    private final Duration retryInitialBackoff;
    private final Duration retryMaxBackoff;
    private final Duration shutdownTimeout;
    private final Duration errorLogInterval;

    // ===== 2. 构造与参数校验 =====

    private AsyncEventDispatchConfig(Builder builder) {
        if (builder.queueCapacity < 1 || builder.queueCapacity > MAX_QUEUE_CAPACITY) {
            throw new IllegalArgumentException(
                    "queueCapacity 必须在 1.." + MAX_QUEUE_CAPACITY + " 之间，实际: " + builder.queueCapacity);
        }
        if (builder.includedEvents == null || builder.includedEvents.isEmpty()) {
            throw new IllegalArgumentException("includedEvents 不能为空，至少需包含一种事件类型");
        }
        if (builder.workerThreads < 1 || builder.workerThreads > MAX_WORKER_THREADS) {
            throw new IllegalArgumentException(
                    "workerThreads 必须在 1.." + MAX_WORKER_THREADS + " 之间，实际: " + builder.workerThreads);
        }
        if (builder.maxRetries < 0 || builder.maxRetries > MAX_ALLOWED_RETRIES) {
            throw new IllegalArgumentException(
                    "maxRetries 必须在 0.." + MAX_ALLOWED_RETRIES + " 之间，实际: " + builder.maxRetries);
        }
        Objects.requireNonNull(builder.retryInitialBackoff, "retryInitialBackoff 不能为空");
        Objects.requireNonNull(builder.retryMaxBackoff, "retryMaxBackoff 不能为空");
        Objects.requireNonNull(builder.shutdownTimeout, "shutdownTimeout 不能为空");
        Objects.requireNonNull(builder.errorLogInterval, "errorLogInterval 不能为空");

        if (builder.retryInitialBackoff.isZero() || builder.retryInitialBackoff.isNegative()
                || builder.retryInitialBackoff.compareTo(MAX_RETRY_INITIAL_BACKOFF) > 0) {
            throw new IllegalArgumentException(
                    "retryInitialBackoff 必须大于 0 且不超过 " + MAX_RETRY_INITIAL_BACKOFF);
        }
        if (builder.retryMaxBackoff.compareTo(builder.retryInitialBackoff) < 0
                || builder.retryMaxBackoff.compareTo(MAX_RETRY_MAX_BACKOFF) > 0) {
            throw new IllegalArgumentException(
                    "retryMaxBackoff 不能小于 retryInitialBackoff 且不超过 " + MAX_RETRY_MAX_BACKOFF);
        }
        if (builder.shutdownTimeout.isNegative() || builder.shutdownTimeout.compareTo(MAX_SHUTDOWN_TIMEOUT) > 0) {
            throw new IllegalArgumentException(
                    "shutdownTimeout 必须在 0.." + MAX_SHUTDOWN_TIMEOUT + " 之间");
        }
        if (builder.errorLogInterval.isNegative() || builder.errorLogInterval.compareTo(MAX_ERROR_LOG_INTERVAL) > 0) {
            throw new IllegalArgumentException(
                    "errorLogInterval 必须在 0.." + MAX_ERROR_LOG_INTERVAL + " 之间");
        }

        EnumSet<ExecutionEventType> copied = EnumSet.noneOf(ExecutionEventType.class);
        for (ExecutionEventType type : builder.includedEvents) {
            if (type == null) {
                throw new IllegalArgumentException("includedEvents 不能包含 null 元素");
            }
            copied.add(type);
        }

        this.queueCapacity = builder.queueCapacity;
        this.includedEvents = Collections.unmodifiableSet(copied);
        this.workerThreads = builder.workerThreads;
        this.virtualThreads = builder.virtualThreads;
        this.maxRetries = builder.maxRetries;
        this.retryInitialBackoff = builder.retryInitialBackoff;
        this.retryMaxBackoff = builder.retryMaxBackoff;
        this.shutdownTimeout = builder.shutdownTimeout;
        this.errorLogInterval = builder.errorLogInterval;
    }

    // ===== 3. 工厂与只读访问器 =====

    /**
     * 返回采用默认背压参数的共享配置实例。
     *
     * @return 默认配置
     */
    public static AsyncEventDispatchConfig defaults() {
        return DEFAULTS;
    }

    /**
     * 创建新的配置构建器。
     *
     * @return 构建器实例
     */
    public static Builder builder() {
        return new Builder();
    }

    public int queueCapacity() {
        return queueCapacity;
    }

    public Set<ExecutionEventType> includedEvents() {
        return includedEvents;
    }

    /**
     * 判断指定事件类型是否命中白名单允许投递。
     *
     * @param type 事件类型
     * @return 允许投递返回 {@code true}
     */
    public boolean includes(ExecutionEventType type) {
        return type != null && includedEvents.contains(type);
    }

    public int workerThreads() {
        return workerThreads;
    }

    public boolean virtualThreads() {
        return virtualThreads;
    }

    public int maxRetries() {
        return maxRetries;
    }

    public Duration retryInitialBackoff() {
        return retryInitialBackoff;
    }

    public Duration retryMaxBackoff() {
        return retryMaxBackoff;
    }

    public Duration shutdownTimeout() {
        return shutdownTimeout;
    }

    public Duration errorLogInterval() {
        return errorLogInterval;
    }

    @Override
    public String toString() {
        return "AsyncEventDispatchConfig{"
                + "queueCapacity=" + queueCapacity
                + ", includedEvents=" + includedEvents
                + ", workerThreads=" + workerThreads
                + ", virtualThreads=" + virtualThreads
                + ", maxRetries=" + maxRetries
                + ", retryInitialBackoff=" + retryInitialBackoff
                + ", retryMaxBackoff=" + retryMaxBackoff
                + ", shutdownTimeout=" + shutdownTimeout
                + ", errorLogInterval=" + errorLogInterval
                + '}';
    }

    // ===== 4. 构建器 =====

    public static final class Builder {

        private int queueCapacity = DEFAULT_QUEUE_CAPACITY;
        private Set<ExecutionEventType> includedEvents = ALL_EVENTS;
        private int workerThreads = DEFAULT_WORKER_THREADS;
        private boolean virtualThreads = false;
        private int maxRetries = DEFAULT_MAX_RETRIES;
        private Duration retryInitialBackoff = DEFAULT_RETRY_INITIAL_BACKOFF;
        private Duration retryMaxBackoff = DEFAULT_RETRY_MAX_BACKOFF;
        private Duration shutdownTimeout = DEFAULT_SHUTDOWN_TIMEOUT;
        private Duration errorLogInterval = DEFAULT_ERROR_LOG_INTERVAL;

        private Builder() {
        }

        public Builder queueCapacity(int queueCapacity) {
            this.queueCapacity = queueCapacity;
            return this;
        }

        public Builder includedEvents(Collection<ExecutionEventType> includedEvents) {
            if (includedEvents == null) {
                this.includedEvents = null;
            } else {
                EnumSet<ExecutionEventType> copy = EnumSet.noneOf(ExecutionEventType.class);
                for (ExecutionEventType type : includedEvents) {
                    if (type == null) {
                        throw new IllegalArgumentException("includedEvents 不能包含 null 元素");
                    }
                    copy.add(type);
                }
                this.includedEvents = copy;
            }
            return this;
        }

        public Builder workerThreads(int workerThreads) {
            this.workerThreads = workerThreads;
            return this;
        }

        public Builder virtualThreads(boolean virtualThreads) {
            this.virtualThreads = virtualThreads;
            return this;
        }

        public Builder maxRetries(int maxRetries) {
            this.maxRetries = maxRetries;
            return this;
        }

        public Builder retryInitialBackoff(Duration retryInitialBackoff) {
            this.retryInitialBackoff = retryInitialBackoff;
            return this;
        }

        public Builder retryMaxBackoff(Duration retryMaxBackoff) {
            this.retryMaxBackoff = retryMaxBackoff;
            return this;
        }

        public Builder shutdownTimeout(Duration shutdownTimeout) {
            this.shutdownTimeout = shutdownTimeout;
            return this;
        }

        public Builder errorLogInterval(Duration errorLogInterval) {
            this.errorLogInterval = errorLogInterval;
            return this;
        }

        public AsyncEventDispatchConfig build() {
            return new AsyncEventDispatchConfig(this);
        }
    }
}
