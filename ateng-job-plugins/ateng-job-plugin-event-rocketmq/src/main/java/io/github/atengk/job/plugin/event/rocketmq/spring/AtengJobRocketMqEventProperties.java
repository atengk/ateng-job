package io.github.atengk.job.plugin.event.rocketmq.spring;

import io.github.atengk.job.core.event.AsyncEventDispatchConfig;
import io.github.atengk.job.core.model.ExecutionEventType;
import io.github.atengk.job.plugin.event.rocketmq.RocketMqEventConfig;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.core.env.Environment;

import java.time.Duration;
import java.util.EnumMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

/**
 * 接缝四 Apache RocketMQ 5.x 旁路事件插件 Spring Boot 配置属性（前缀 {@code ateng.job.event.rocketmq}）。
 *
 * <p>默认关闭（{@code enabled=false}）。面向 Apache RocketMQ 5.x Proxy gRPC 协议
 * （使用官方 Shaded {@code rocketmq-client-java}，不直连 RocketMQ 4.x NameServer）；
 * 虚拟线程开关未显式设置时经由 {@link Binder} 自动继承全局 {@code ateng.job.virtual-threads}。</p>
 *
 * @author Ateng
 * @since 2026-12-29
 */
@ConfigurationProperties(prefix = "ateng.job.event.rocketmq")
public class AtengJobRocketMqEventProperties {

    /**
     * 是否启用 RocketMQ 5.x 旁路事件插件（默认关闭，按需显式开启）。
     */
    private boolean enabled = false;

    /**
     * RocketMQ 5.x Proxy gRPC 地址（启用时必填，如 {@code 127.0.0.1:8081} 或 {@code proxy1:8081;proxy2:8081}；
     * 仅面向 5.x Proxy，不直连 4.x NameServer）。
     */
    private String endpoints;

    /**
     * 目标事件 Topic 名称（默认 {@code ateng-job-events}，需预先在 RocketMQ 5.x 中建立为 NORMAL 类型主题）。
     */
    private String topic = RocketMqEventConfig.DEFAULT_TOPIC;

    /**
     * 可选 RocketMQ 5.x Namespace（留空表示默认命名空间）。
     */
    private String namespace = "";

    /**
     * 是否启用 gRPC TLS/SSL 加密通道（默认 {@code false}）。
     */
    private boolean sslEnabled = false;

    /**
     * 可选静态会话凭据 AccessKey（与 {@code secretKey} 成对配置）。
     */
    private String accessKey;

    /**
     * 可选静态会话凭据 SecretKey（与 {@code accessKey} 成对配置；日志与 {@code toString()} 自动脱敏）。
     */
    private String secretKey;

    /**
     * RocketMQ 5.x Proxy 单次 gRPC 请求超时上限（默认 5s）。
     */
    private Duration requestTimeout = RocketMqEventConfig.DEFAULT_REQUEST_TIMEOUT;

    /**
     * 单条消息异步发送确认等待超时上限（默认 5s）。
     */
    private Duration sendTimeout = RocketMqEventConfig.DEFAULT_SEND_TIMEOUT;

    /**
     * 可选消息 Tag 统一前缀（例如 {@code job_}，默认空字符串直接映射为 {@code ExecutionEventType.name()}）。
     */
    private String tagPrefix = "";

    /**
     * 可选按事件类型覆盖的自定义 Tag 映射（优先级高于 {@code tagPrefix}）。
     */
    private Map<ExecutionEventType, String> tagMappings = new EnumMap<>(ExecutionEventType.class);

    /**
     * 允许发布的事件类型白名单（默认包含全部执行与三阶告警事件）。
     */
    private Set<ExecutionEventType> includedEvents = new LinkedHashSet<>(AsyncEventDispatchConfig.ALL_EVENTS);

    /**
     * 异步有界内存队列容量上限（默认 1024，打满时非阻塞降级丢弃）。
     */
    private int queueCapacity = AsyncEventDispatchConfig.DEFAULT_QUEUE_CAPACITY;

    /**
     * 独立后台守护派发线程数（1..16，默认 1）。
     */
    private int workerThreads = AsyncEventDispatchConfig.DEFAULT_WORKER_THREADS;

    /**
     * 是否优先使用 JDK 21+ 虚拟线程派发（未显式设置时继承 {@code ateng.job.virtual-threads}）。
     */
    private Boolean virtualThreads;

    /**
     * 瞬时网络/Proxy 不可用时的最大指数退避重试次数（0..10，默认 3）。
     */
    private int maxRetries = AsyncEventDispatchConfig.DEFAULT_MAX_RETRIES;

    /**
     * 重试指数退避初始等待间隔（默认 200ms）。
     */
    private Duration retryInitialBackoff = AsyncEventDispatchConfig.DEFAULT_RETRY_INITIAL_BACKOFF;

    /**
     * 重试指数退避最大封顶间隔（默认 5s）。
     */
    private Duration retryMaxBackoff = AsyncEventDispatchConfig.DEFAULT_RETRY_MAX_BACKOFF;

    /**
     * 优雅停机排空等待上限（默认 5s）。
     */
    private Duration shutdownTimeout = AsyncEventDispatchConfig.DEFAULT_SHUTDOWN_TIMEOUT;

    /**
     * 队列满与投递失败告警日志的最小限频周期（默认 30s）。
     */
    private Duration errorLogInterval = AsyncEventDispatchConfig.DEFAULT_ERROR_LOG_INTERVAL;

    /**
     * 组装不可变 {@link RocketMqEventConfig}。
     *
     * @param environment Spring 环境（可为空）
     * @return 不可变 RocketMQ 5.x 事件配置
     */
    public RocketMqEventConfig toConfig(Environment environment) {
        Binder binder = environment != null ? Binder.get(environment) : null;
        boolean globalVirtualThreads = binder != null
                && binder.bind("ateng.job.virtual-threads", Boolean.class).orElse(false);
        boolean effectiveVirtualThreads = virtualThreads != null ? virtualThreads : globalVirtualThreads;

        AsyncEventDispatchConfig dispatchConfig = AsyncEventDispatchConfig.builder()
                .queueCapacity(queueCapacity)
                .includedEvents(includedEvents)
                .workerThreads(workerThreads)
                .virtualThreads(effectiveVirtualThreads)
                .maxRetries(maxRetries)
                .retryInitialBackoff(retryInitialBackoff)
                .retryMaxBackoff(retryMaxBackoff)
                .shutdownTimeout(shutdownTimeout)
                .errorLogInterval(errorLogInterval)
                .build();

        return RocketMqEventConfig.builder(endpoints)
                .topic(topic)
                .namespace(namespace)
                .sslEnabled(sslEnabled)
                .credentials(accessKey, secretKey)
                .requestTimeout(requestTimeout)
                .sendTimeout(sendTimeout)
                .tagPrefix(tagPrefix)
                .tagMappings(tagMappings)
                .dispatchConfig(dispatchConfig)
                .build();
    }

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public String getEndpoints() {
        return endpoints;
    }

    public void setEndpoints(String endpoints) {
        this.endpoints = endpoints;
    }

    public String getTopic() {
        return topic;
    }

    public void setTopic(String topic) {
        this.topic = topic;
    }

    public String getNamespace() {
        return namespace;
    }

    public void setNamespace(String namespace) {
        this.namespace = namespace;
    }

    public boolean isSslEnabled() {
        return sslEnabled;
    }

    public void setSslEnabled(boolean sslEnabled) {
        this.sslEnabled = sslEnabled;
    }

    public String getAccessKey() {
        return accessKey;
    }

    public void setAccessKey(String accessKey) {
        this.accessKey = accessKey;
    }

    public String getSecretKey() {
        return secretKey;
    }

    public void setSecretKey(String secretKey) {
        this.secretKey = secretKey;
    }

    public Duration getRequestTimeout() {
        return requestTimeout;
    }

    public void setRequestTimeout(Duration requestTimeout) {
        this.requestTimeout = requestTimeout;
    }

    public Duration getSendTimeout() {
        return sendTimeout;
    }

    public void setSendTimeout(Duration sendTimeout) {
        this.sendTimeout = sendTimeout;
    }

    public String getTagPrefix() {
        return tagPrefix;
    }

    public void setTagPrefix(String tagPrefix) {
        this.tagPrefix = tagPrefix;
    }

    public Map<ExecutionEventType, String> getTagMappings() {
        return tagMappings;
    }

    public void setTagMappings(Map<ExecutionEventType, String> tagMappings) {
        EnumMap<ExecutionEventType, String> copy = new EnumMap<>(ExecutionEventType.class);
        if (tagMappings != null) {
            copy.putAll(tagMappings);
        }
        this.tagMappings = copy;
    }

    public Set<ExecutionEventType> getIncludedEvents() {
        return includedEvents;
    }

    public void setIncludedEvents(Set<ExecutionEventType> includedEvents) {
        this.includedEvents = includedEvents;
    }

    public int getQueueCapacity() {
        return queueCapacity;
    }

    public void setQueueCapacity(int queueCapacity) {
        this.queueCapacity = queueCapacity;
    }

    public int getWorkerThreads() {
        return workerThreads;
    }

    public void setWorkerThreads(int workerThreads) {
        this.workerThreads = workerThreads;
    }

    public Boolean getVirtualThreads() {
        return virtualThreads;
    }

    public void setVirtualThreads(Boolean virtualThreads) {
        this.virtualThreads = virtualThreads;
    }

    public int getMaxRetries() {
        return maxRetries;
    }

    public void setMaxRetries(int maxRetries) {
        this.maxRetries = maxRetries;
    }

    public Duration getRetryInitialBackoff() {
        return retryInitialBackoff;
    }

    public void setRetryInitialBackoff(Duration retryInitialBackoff) {
        this.retryInitialBackoff = retryInitialBackoff;
    }

    public Duration getRetryMaxBackoff() {
        return retryMaxBackoff;
    }

    public void setRetryMaxBackoff(Duration retryMaxBackoff) {
        this.retryMaxBackoff = retryMaxBackoff;
    }

    public Duration getShutdownTimeout() {
        return shutdownTimeout;
    }

    public void setShutdownTimeout(Duration shutdownTimeout) {
        this.shutdownTimeout = shutdownTimeout;
    }

    public Duration getErrorLogInterval() {
        return errorLogInterval;
    }

    public void setErrorLogInterval(Duration errorLogInterval) {
        this.errorLogInterval = errorLogInterval;
    }

    @Override
    public String toString() {
        return "AtengJobRocketMqEventProperties{"
                + "enabled=" + enabled
                + ", endpoints='" + endpoints + '\''
                + ", topic='" + topic + '\''
                + ", namespace='" + namespace + '\''
                + ", sslEnabled=" + sslEnabled
                + ", accessKey='" + (accessKey == null ? "" : "***") + '\''
                + ", secretKey='***'"
                + ", tagPrefix='" + tagPrefix + '\''
                + '}';
    }
}
