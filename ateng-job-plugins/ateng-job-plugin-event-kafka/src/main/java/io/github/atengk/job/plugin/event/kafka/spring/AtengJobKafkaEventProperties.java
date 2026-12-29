package io.github.atengk.job.plugin.event.kafka.spring;

import io.github.atengk.job.core.event.AsyncEventDispatchConfig;
import io.github.atengk.job.core.model.ExecutionEventType;
import io.github.atengk.job.plugin.event.kafka.KafkaEventConfig;
import io.github.atengk.job.plugin.event.kafka.KafkaPartitionKeyStrategy;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.core.env.Environment;
import org.springframework.util.ResourceUtils;

import java.io.FileNotFoundException;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 接缝四 Apache Kafka 旁路事件插件 Spring Boot 配置属性（前缀 {@code ateng.job.event.kafka}）。
 *
 * <p>默认关闭（{@code enabled=false}）。启用后默认开启 {@code reuseHostProperties=true}：
 * 当未显式配置 {@code ateng.job.event.kafka.bootstrap-servers} 时自动经由 Spring Boot {@link Binder}
 * （全量兼容环境变量 Relaxed Binding）复用宿主 {@code spring.kafka.producer.bootstrap-servers} /
 * {@code spring.kafka.bootstrap-servers}，并按优先级由低到高合并顶层与生产者级
 * {@code security.protocol}、{@code ssl.*}（含 PEM 证书链与 {@code file:} 本地路径解析）及
 * {@code properties.*}，插件显式配置的同名项始终享有最高优先级。</p>
 *
 * @author Ateng
 * @since 2026-12-29
 */
@ConfigurationProperties(prefix = "ateng.job.event.kafka")
public class AtengJobKafkaEventProperties {

    /**
     * 是否启用 Kafka 旁路事件插件（默认关闭，按需显式开启）。
     */
    private boolean enabled = false;

    /**
     * 是否允许复用宿主 Spring {@code spring.kafka.*} 集群地址与安全属性（默认 {@code true}）。
     */
    private boolean reuseHostProperties = true;

    /**
     * Kafka Broker 地址列表（逗号分隔；留空且 {@code reuseHostProperties=true} 时回退复用宿主配置）。
     */
    private String bootstrapServers;

    /**
     * 目标事件 Topic 名称（默认 {@code ateng.job.events}）。
     */
    private String topic = KafkaEventConfig.DEFAULT_TOPIC;

    /**
     * Kafka 消息分区键策略（默认 {@code DEFINITION_KEY}，同定义事件保序消费）。
     */
    private KafkaPartitionKeyStrategy partitionKeyStrategy = KafkaPartitionKeyStrategy.DEFINITION_KEY;

    /**
     * Kafka Producer {@code client.id}（默认 {@code ateng-job-event-producer}）。
     */
    private String clientId = KafkaEventConfig.DEFAULT_CLIENT_ID;

    /**
     * Kafka Producer {@code acks} 确认策略（{@code 0} / {@code 1} / {@code all} / {@code -1}，默认 {@code 1}）。
     */
    private String acks = KafkaEventConfig.DEFAULT_ACKS;

    /**
     * Kafka 消息压缩算法（{@code none} / {@code gzip} / {@code snappy} / {@code lz4} / {@code zstd}，默认 {@code none}）。
     */
    private String compressionType = KafkaEventConfig.DEFAULT_COMPRESSION_TYPE;

    /**
     * 单次消息发送等待 Broker 确认的超时上限（默认 5s）。
     */
    private Duration sendTimeout = KafkaEventConfig.DEFAULT_SEND_TIMEOUT;

    /**
     * Kafka 客户端 {@code max.block.ms} 元数据获取阻塞上限（100..60000ms，默认 3000ms，避免 Broker 宕机长阻塞）。
     */
    private long maxBlockMs = KafkaEventConfig.DEFAULT_MAX_BLOCK_MS;

    /**
     * 透传给 {@code KafkaProducer} 的额外原生属性（如 SASL/SSL 认证参数、批次与压缩细调项）。
     */
    private Map<String, String> producerProperties = new LinkedHashMap<>();

    /**
     * 允许发布的事件类型白名单（默认包含全部执行与三阶告警事件）。
     */
    private Set<ExecutionEventType> includedEvents = new LinkedHashSet<>(AsyncEventDispatchConfig.ALL_EVENTS);

    /**
     * 异步有界内存队列容量上限（默认 1024，打满时非阻塞降级丢弃）。
     */
    private int queueCapacity = AsyncEventDispatchConfig.DEFAULT_QUEUE_CAPACITY;

    /**
     * 独立后台守护派发线程数（1..16，默认 1 保序派发）。
     */
    private int workerThreads = AsyncEventDispatchConfig.DEFAULT_WORKER_THREADS;

    /**
     * 是否优先使用 JDK 21+ 虚拟线程派发（未显式设置时自动经 {@link Binder} 继承 {@code ateng.job.virtual-threads}）。
     */
    private Boolean virtualThreads;

    /**
     * 单事件遭遇瞬时网络或 Broker 不可用时的最大退避重试次数（0..10，默认 3）。
     */
    private int maxRetries = AsyncEventDispatchConfig.DEFAULT_MAX_RETRIES;

    /**
     * 重试指数退避初始等待时间（默认 200ms）。
     */
    private Duration retryInitialBackoff = AsyncEventDispatchConfig.DEFAULT_RETRY_INITIAL_BACKOFF;

    /**
     * 重试指数退避最大封顶时间（默认 5s）。
     */
    private Duration retryMaxBackoff = AsyncEventDispatchConfig.DEFAULT_RETRY_MAX_BACKOFF;

    /**
     * 优雅停机最大排空等待时间（默认 5s）。
     */
    private Duration shutdownTimeout = AsyncEventDispatchConfig.DEFAULT_SHUTDOWN_TIMEOUT;

    /**
     * 队列满丢弃与投递失败告警日志的最小限频周期（默认 30s）。
     */
    private Duration errorLogInterval = AsyncEventDispatchConfig.DEFAULT_ERROR_LOG_INTERVAL;

    /**
     * 解析并合并宿主 {@code spring.kafka.*}（若开启复用）与插件自身显式配置，构造不可变 {@link KafkaEventConfig}。
     *
     * @param environment Spring 环境（可为空，为空时仅使用插件自身显式配置）
     * @return 不可变 Kafka 事件配置
     */
    public KafkaEventConfig toConfig(Environment environment) {
        Binder binder = environment != null ? Binder.get(environment) : null;
        boolean globalVirtualThreads = binder != null
                && binder.bind("ateng.job.virtual-threads", Boolean.class).orElse(false);
        boolean effectiveVirtualThreads = virtualThreads != null ? virtualThreads : globalVirtualThreads;

        String effectiveBootstrapServers = resolveBootstrapServers(binder);
        Map<String, String> mergedProducerProps = resolveMergedProducerProperties(binder);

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

        return KafkaEventConfig.builder(effectiveBootstrapServers)
                .topic(topic)
                .partitionKeyStrategy(partitionKeyStrategy)
                .clientId(clientId)
                .acks(acks)
                .compressionType(compressionType)
                .sendTimeout(sendTimeout)
                .maxBlockMs(maxBlockMs)
                .producerProperties(mergedProducerProps)
                .dispatchConfig(dispatchConfig)
                .build();
    }

    private String resolveBootstrapServers(Binder binder) {
        if (bootstrapServers != null && !bootstrapServers.isBlank()) {
            return bootstrapServers;
        }
        if (!reuseHostProperties || binder == null) {
            return bootstrapServers;
        }
        String producerBootstrap = bindBootstrapServers(binder, "spring.kafka.producer.bootstrap-servers");
        if (producerBootstrap != null) {
            return producerBootstrap;
        }
        return bindBootstrapServers(binder, "spring.kafka.bootstrap-servers");
    }

    private static String bindBootstrapServers(Binder binder, String propertyName) {
        List<String> servers = binder.bind(propertyName, Bindable.listOf(String.class)).orElse(null);
        if (servers == null || servers.isEmpty()) {
            return null;
        }
        String joined = servers.stream()
                .filter(s -> s != null && !s.isBlank())
                .map(String::trim)
                .reduce((a, b) -> a + "," + b)
                .orElse("");
        return joined.isBlank() ? null : joined;
    }

    private Map<String, String> resolveMergedProducerProperties(Binder binder) {
        Map<String, String> merged = new LinkedHashMap<>();
        if (reuseHostProperties && binder != null) {
            // 优先级（低 -> 高）：顶层 security/ssl -> 顶层 properties -> producer 级 security/ssl -> producer.properties -> 插件显式项
            bindSecurityAndSsl(merged, binder, "spring.kafka");
            putMapIfPresent(merged, binder, "spring.kafka.properties");
            bindSecurityAndSsl(merged, binder, "spring.kafka.producer");
            putMapIfPresent(merged, binder, "spring.kafka.producer.properties");
        }
        // 插件自身显式配置优先级最高
        merged.putAll(producerProperties);
        return merged;
    }

    private static void bindSecurityAndSsl(Map<String, String> target, Binder binder, String prefix) {
        putSingleIfPresent(target, binder, prefix + ".security.protocol", "security.protocol", false);
        putSingleIfPresent(target, binder, prefix + ".ssl.protocol", "ssl.protocol", false);
        putSingleIfPresent(target, binder, prefix + ".ssl.key-password", "ssl.key.password", false);
        putSingleIfPresent(target, binder, prefix + ".ssl.key-store-location", "ssl.keystore.location", true);
        putSingleIfPresent(target, binder, prefix + ".ssl.key-store-password", "ssl.keystore.password", false);
        putSingleIfPresent(target, binder, prefix + ".ssl.key-store-type", "ssl.keystore.type", false);
        putSingleIfPresent(target, binder, prefix + ".ssl.key-store-certificate-chain", "ssl.keystore.certificate.chain", false);
        putSingleIfPresent(target, binder, prefix + ".ssl.key-store-key", "ssl.keystore.key", false);
        putSingleIfPresent(target, binder, prefix + ".ssl.trust-store-location", "ssl.truststore.location", true);
        putSingleIfPresent(target, binder, prefix + ".ssl.trust-store-password", "ssl.truststore.password", false);
        putSingleIfPresent(target, binder, prefix + ".ssl.trust-store-type", "ssl.truststore.type", false);
        putSingleIfPresent(target, binder, prefix + ".ssl.trust-store-certificates", "ssl.truststore.certificates", false);
    }

    private static void putMapIfPresent(Map<String, String> target, Binder binder, String prefix) {
        Map<String, String> bound = binder.bind(prefix, Bindable.mapOf(String.class, String.class)).orElse(null);
        if (bound != null) {
            for (Map.Entry<String, String> entry : bound.entrySet()) {
                if (entry.getKey() != null && entry.getValue() != null) {
                    target.put(entry.getKey(), entry.getValue());
                }
            }
        }
    }

    private static void putSingleIfPresent(Map<String, String> target,
                                           Binder binder,
                                           String springKey,
                                           String kafkaKey,
                                           boolean resolveFileLocation) {
        String value = binder.bind(springKey, String.class).orElse(null);
        if (value != null && !value.isBlank()) {
            target.put(kafkaKey, resolveFileLocation ? normalizeStoreLocation(springKey, value.trim()) : value);
        }
    }

    private static String normalizeStoreLocation(String springKey, String rawLocation) {
        if (rawLocation.startsWith("file:")) {
            try {
                return ResourceUtils.getFile(rawLocation).getAbsolutePath();
            } catch (FileNotFoundException ex) {
                throw new IllegalArgumentException(
                        "无法解析 Kafka SSL 路径 " + springKey + "（file: 资源路径非法）", ex);
            }
        }
        if (rawLocation.startsWith("classpath:")) {
            try {
                return ResourceUtils.getFile(rawLocation).getAbsolutePath();
            } catch (FileNotFoundException ex) {
                throw new IllegalArgumentException(
                        "Kafka 原生客户端要求本地文件系统路径，无法直接复用位于 JAR 内的 " + springKey
                                + "；请改为绝对文件路径或使用 PEM 内联属性", ex);
            }
        }
        return rawLocation;
    }

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public boolean isReuseHostProperties() {
        return reuseHostProperties;
    }

    public void setReuseHostProperties(boolean reuseHostProperties) {
        this.reuseHostProperties = reuseHostProperties;
    }

    public String getBootstrapServers() {
        return bootstrapServers;
    }

    public void setBootstrapServers(String bootstrapServers) {
        this.bootstrapServers = bootstrapServers;
    }

    public String getTopic() {
        return topic;
    }

    public void setTopic(String topic) {
        this.topic = topic;
    }

    public KafkaPartitionKeyStrategy getPartitionKeyStrategy() {
        return partitionKeyStrategy;
    }

    public void setPartitionKeyStrategy(KafkaPartitionKeyStrategy partitionKeyStrategy) {
        this.partitionKeyStrategy = partitionKeyStrategy;
    }

    public String getClientId() {
        return clientId;
    }

    public void setClientId(String clientId) {
        this.clientId = clientId;
    }

    public String getAcks() {
        return acks;
    }

    public void setAcks(String acks) {
        this.acks = acks;
    }

    public String getCompressionType() {
        return compressionType;
    }

    public void setCompressionType(String compressionType) {
        this.compressionType = compressionType;
    }

    public Duration getSendTimeout() {
        return sendTimeout;
    }

    public void setSendTimeout(Duration sendTimeout) {
        this.sendTimeout = sendTimeout;
    }

    public long getMaxBlockMs() {
        return maxBlockMs;
    }

    public void setMaxBlockMs(long maxBlockMs) {
        this.maxBlockMs = maxBlockMs;
    }

    public Map<String, String> getProducerProperties() {
        return producerProperties;
    }

    public void setProducerProperties(Map<String, String> producerProperties) {
        this.producerProperties = producerProperties == null ? new LinkedHashMap<>() : new LinkedHashMap<>(producerProperties);
    }

    public Set<ExecutionEventType> getIncludedEvents() {
        return includedEvents;
    }

    public void setIncludedEvents(Set<ExecutionEventType> includedEvents) {
        this.includedEvents = includedEvents == null ? new LinkedHashSet<>() : new LinkedHashSet<>(includedEvents);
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
}
