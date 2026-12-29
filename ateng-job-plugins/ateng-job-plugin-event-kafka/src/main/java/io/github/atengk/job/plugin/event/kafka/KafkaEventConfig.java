package io.github.atengk.job.plugin.event.kafka;

import io.github.atengk.job.core.event.AsyncEventDispatchConfig;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.common.serialization.StringSerializer;

import java.time.Duration;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Properties;
import java.util.Set;

/**
 * 接缝四 Apache Kafka 旁路事件插件不可变配置。
 *
 * <p>基于 Apache-2.0 {@code org.apache.kafka:kafka-clients}，默认限制 {@code max.block.ms=3000ms}
 * 与有界 {@code sendTimeout=5s}，自动协调 {@code kafka-clients} 3.x 默认幂等开关、{@code acks}、
 * {@code retries} 与 {@code delivery.timeout.ms} 约束以杜绝启动 {@code ConfigException}；
 * {@link #toString()} 对 SASL/SSL 凭据严格脱敏。</p>
 *
 * @author Ateng
 * @since 2026-12-29
 */
public final class KafkaEventConfig {

    // ===== 1. 默认参数与范围常量 =====

    /** 默认目标事件 Topic（{@code ateng.job.events}）。 */
    public static final String DEFAULT_TOPIC = "ateng.job.events";
    /** 默认 Kafka Producer {@code client.id}。 */
    public static final String DEFAULT_CLIENT_ID = "ateng-job-event-producer";
    /** 默认 Broker 确认策略（{@code 1}）。 */
    public static final String DEFAULT_ACKS = "1";
    /** 默认消息压缩算法（{@code none}）。 */
    public static final String DEFAULT_COMPRESSION_TYPE = "none";
    /** 默认单次消息发送等待 Broker 确认超时上限（5s）。 */
    public static final Duration DEFAULT_SEND_TIMEOUT = Duration.ofSeconds(5);
    /** 默认 Kafka {@code max.block.ms} 元数据获取阻塞上限（3000ms）。 */
    public static final long DEFAULT_MAX_BLOCK_MS = 3_000L;
    /** 允许配置的 {@code max.block.ms} 下限（100ms）。 */
    public static final long MIN_MAX_BLOCK_MS = 100L;
    /** 允许配置的 {@code max.block.ms} 上限（60000ms）。 */
    public static final long MAX_MAX_BLOCK_MS = 60_000L;

    private static final int MAX_TOPIC_LENGTH = 249;
    private static final Set<String> ALLOWED_ACKS = Set.of("0", "1", "all", "-1");
    private static final Set<String> ALLOWED_COMPRESSIONS = Set.of("none", "gzip", "snappy", "lz4", "zstd");

    private final String bootstrapServers;
    private final String topic;
    private final KafkaPartitionKeyStrategy partitionKeyStrategy;
    private final String clientId;
    private final String acks;
    private final String compressionType;
    private final Duration sendTimeout;
    private final long maxBlockMs;
    private final Map<String, String> producerProperties;
    private final AsyncEventDispatchConfig dispatchConfig;

    // ===== 2. 构造与参数校验 =====

    private KafkaEventConfig(Builder builder) {
        String rawBootstrap = validateNoControlChars(builder.bootstrapServers, "bootstrapServers");
        if (rawBootstrap == null || rawBootstrap.isBlank()) {
            throw new IllegalArgumentException("Kafka bootstrapServers 不能为空");
        }
        String validatedTopic = validateTopic(builder.topic);
        String rawClientId = validateNoControlChars(builder.clientId, "clientId");
        String normalizedClientId = (rawClientId == null || rawClientId.isBlank())
                ? DEFAULT_CLIENT_ID
                : rawClientId.trim();

        String rawAcks = validateNoControlChars(builder.acks, "acks");
        String normalizedAcks = (rawAcks == null || rawAcks.isBlank())
                ? DEFAULT_ACKS
                : rawAcks.trim().toLowerCase(Locale.ROOT);
        if (!ALLOWED_ACKS.contains(normalizedAcks)) {
            throw new IllegalArgumentException("不支持的 Kafka acks 取值: " + normalizedAcks + "（允许 0/1/all/-1）");
        }

        String rawCompression = validateNoControlChars(builder.compressionType, "compressionType");
        String normalizedCompression = (rawCompression == null || rawCompression.isBlank())
                ? DEFAULT_COMPRESSION_TYPE
                : rawCompression.trim().toLowerCase(Locale.ROOT);
        if (!ALLOWED_COMPRESSIONS.contains(normalizedCompression)) {
            throw new IllegalArgumentException(
                    "不支持的 Kafka compressionType 取值: " + normalizedCompression + "（允许 none/gzip/snappy/lz4/zstd）");
        }

        Objects.requireNonNull(builder.sendTimeout, "sendTimeout 不能为空");
        if (builder.sendTimeout.isZero() || builder.sendTimeout.isNegative()) {
            throw new IllegalArgumentException("sendTimeout 必须大于 0");
        }
        if (builder.maxBlockMs < MIN_MAX_BLOCK_MS || builder.maxBlockMs > MAX_MAX_BLOCK_MS) {
            throw new IllegalArgumentException(
                    "maxBlockMs 必须在 " + MIN_MAX_BLOCK_MS + ".." + MAX_MAX_BLOCK_MS + " 之间，实际: " + builder.maxBlockMs);
        }

        Map<String, String> validatedExtra = new LinkedHashMap<>();
        for (Map.Entry<String, String> entry : builder.producerProperties.entrySet()) {
            String key = validateNoControlChars(entry.getKey(), "producerProperties 键");
            if (key == null || key.isBlank()) {
                throw new IllegalArgumentException("producerProperties 键不能为空");
            }
            String value = validateNoControlChars(entry.getValue(), "producerProperties[" + key + "]");
            if (value == null) {
                throw new IllegalArgumentException("producerProperties[" + key + "] 的值不能为空");
            }
            validatedExtra.put(key.trim(), value);
        }

        this.bootstrapServers = rawBootstrap.trim();
        this.topic = validatedTopic;
        this.partitionKeyStrategy = Objects.requireNonNull(builder.partitionKeyStrategy, "partitionKeyStrategy 不能为空");
        this.clientId = normalizedClientId;
        this.acks = normalizedAcks;
        this.compressionType = normalizedCompression;
        this.sendTimeout = builder.sendTimeout;
        this.maxBlockMs = builder.maxBlockMs;
        this.producerProperties = Collections.unmodifiableMap(validatedExtra);
        this.dispatchConfig = Objects.requireNonNull(builder.dispatchConfig, "dispatchConfig 不能为空");
    }

    // ===== 3. 工厂、访问器与 Producer 属性安全组装 =====

    /**
     * 创建新的 Kafka 事件配置构建器。
     *
     * @param bootstrapServers Broker 地址列表（逗号分隔）
     * @return 构建器实例
     */
    public static Builder builder(String bootstrapServers) {
        return new Builder(bootstrapServers);
    }

    public String bootstrapServers() {
        return bootstrapServers;
    }

    public String topic() {
        return topic;
    }

    public KafkaPartitionKeyStrategy partitionKeyStrategy() {
        return partitionKeyStrategy;
    }

    public String clientId() {
        return clientId;
    }

    public String acks() {
        return acks;
    }

    public String compressionType() {
        return compressionType;
    }

    public Duration sendTimeout() {
        return sendTimeout;
    }

    public long maxBlockMs() {
        return maxBlockMs;
    }

    public Map<String, String> producerProperties() {
        return producerProperties;
    }

    public AsyncEventDispatchConfig dispatchConfig() {
        return dispatchConfig;
    }

    /**
     * 组装供 {@link org.apache.kafka.clients.producer.KafkaProducer} 使用的完整属性集。
     *
     * <p>优先填充透传的 {@code producerProperties}（如 SASL/SSL 鉴权项），再覆盖强约束的核心连接、
     * 序列化器与有界超时参数；并自动协调 {@code kafka-clients} 3.x 的 {@code enable.idempotence}、
     * {@code acks}、{@code retries} 及 {@code delivery.timeout.ms >= request.timeout.ms + linger.ms}
     * 不变量，避免宿主透传属性引发启动期 {@code ConfigException}。</p>
     *
     * @return Kafka Producer 配置属性
     */
    public Properties toKafkaProducerProperties() {
        Properties props = new Properties();
        props.putAll(producerProperties);

        props.put(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrapServers);
        props.put(ProducerConfig.CLIENT_ID_CONFIG, clientId);
        props.put(ProducerConfig.ACKS_CONFIG, acks);
        props.put(ProducerConfig.COMPRESSION_TYPE_CONFIG, compressionType);
        props.put(ProducerConfig.MAX_BLOCK_MS_CONFIG, String.valueOf(maxBlockMs));
        props.put(ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class.getName());
        props.put(ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, StringSerializer.class.getName());

        // 1. 协调 kafka-clients 3.x 幂等开关（默认 true）与 acks / retries 的互斥约束
        boolean acksSupportsIdempotence = "all".equals(acks) || "-1".equals(acks);
        String explicitIdempotence = props.getProperty(ProducerConfig.ENABLE_IDEMPOTENCE_CONFIG);
        boolean explicitlyIdempotent = explicitIdempotence != null
                && Boolean.parseBoolean(explicitIdempotence.trim());

        if (explicitlyIdempotent) {
            if (!acksSupportsIdempotence) {
                // 显式要求幂等但 acks 非 all/-1：当该值可能源自宿主复用属性且与默认 acks=1 冲突时，降级关闭幂等防启动崩溃
                props.put(ProducerConfig.ENABLE_IDEMPOTENCE_CONFIG, "false");
                if (!props.containsKey(ProducerConfig.RETRIES_CONFIG)) {
                    props.put(ProducerConfig.RETRIES_CONFIG, "0");
                }
            } else if (!props.containsKey(ProducerConfig.RETRIES_CONFIG)) {
                // acks=all 且显式开启幂等时，保持有效重试次数避免与 enable.idempotence=true 冲突
                props.put(ProducerConfig.RETRIES_CONFIG, String.valueOf(Integer.MAX_VALUE));
            } else if (parseLongOrDefault(props.getProperty(ProducerConfig.RETRIES_CONFIG), 0L) <= 0L) {
                props.put(ProducerConfig.ENABLE_IDEMPOTENCE_CONFIG, "false");
            }
        } else {
            if (!props.containsKey(ProducerConfig.RETRIES_CONFIG)) {
                // 默认关闭客户端内置无限重试，交由共享 AsyncExecutionEventSink 统一管控指数退避与指标
                props.put(ProducerConfig.RETRIES_CONFIG, "0");
            }
            long effectiveRetries = parseLongOrDefault(props.getProperty(ProducerConfig.RETRIES_CONFIG), 0L);
            if (!props.containsKey(ProducerConfig.ENABLE_IDEMPOTENCE_CONFIG)
                    && (!acksSupportsIdempotence || effectiveRetries <= 0L)) {
                props.put(ProducerConfig.ENABLE_IDEMPOTENCE_CONFIG, "false");
            }
        }

        // 2. 使用 long 安全协调 request.timeout.ms、linger.ms 与 delivery.timeout.ms，杜绝整数溢出与反向冲突
        long defaultRequestTimeoutMs = clampToIntRange(Math.max(500L, sendTimeout.toMillis()));
        if (!props.containsKey(ProducerConfig.LINGER_MS_CONFIG)) {
            props.put(ProducerConfig.LINGER_MS_CONFIG, "0");
        }
        long effectiveLingerMs = Math.max(0L, parseLongOrDefault(props.getProperty(ProducerConfig.LINGER_MS_CONFIG), 0L));

        if (props.containsKey(ProducerConfig.DELIVERY_TIMEOUT_MS_CONFIG)) {
            long explicitDeliveryMs = parseLongOrDefault(
                    props.getProperty(ProducerConfig.DELIVERY_TIMEOUT_MS_CONFIG), defaultRequestTimeoutMs);
            if (!props.containsKey(ProducerConfig.REQUEST_TIMEOUT_MS_CONFIG)) {
                long boundedReqMs = explicitDeliveryMs > effectiveLingerMs
                        ? Math.min(defaultRequestTimeoutMs, explicitDeliveryMs - effectiveLingerMs)
                        : defaultRequestTimeoutMs;
                props.put(ProducerConfig.REQUEST_TIMEOUT_MS_CONFIG, String.valueOf(clampToIntRange(Math.max(1L, boundedReqMs))));
            }
            long effectiveReqMs = Math.max(1L, parseLongOrDefault(
                    props.getProperty(ProducerConfig.REQUEST_TIMEOUT_MS_CONFIG), defaultRequestTimeoutMs));
            long minRequiredDelivery = safeAddClampedToInt(effectiveReqMs, effectiveLingerMs);
            if (explicitDeliveryMs < minRequiredDelivery) {
                props.put(ProducerConfig.DELIVERY_TIMEOUT_MS_CONFIG, String.valueOf(minRequiredDelivery));
            }
        } else {
            if (!props.containsKey(ProducerConfig.REQUEST_TIMEOUT_MS_CONFIG)) {
                props.put(ProducerConfig.REQUEST_TIMEOUT_MS_CONFIG, String.valueOf(defaultRequestTimeoutMs));
            }
            long effectiveReqMs = Math.max(1L, parseLongOrDefault(
                    props.getProperty(ProducerConfig.REQUEST_TIMEOUT_MS_CONFIG), defaultRequestTimeoutMs));
            long deliveryTimeoutMs = Math.max(
                    safeAddClampedToInt(effectiveReqMs, effectiveLingerMs),
                    defaultRequestTimeoutMs
            );
            props.put(ProducerConfig.DELIVERY_TIMEOUT_MS_CONFIG, String.valueOf(clampToIntRange(deliveryTimeoutMs)));
        }
        return props;
    }

    @Override
    public String toString() {
        Map<String, String> maskedProps = new LinkedHashMap<>();
        for (Map.Entry<String, String> entry : producerProperties.entrySet()) {
            maskedProps.put(entry.getKey(), isSensitiveProperty(entry.getKey()) ? "***" : entry.getValue());
        }
        return "KafkaEventConfig{"
                + "bootstrapServers='" + bootstrapServers + '\''
                + ", topic='" + topic + '\''
                + ", partitionKeyStrategy=" + partitionKeyStrategy
                + ", clientId='" + clientId + '\''
                + ", acks='" + acks + '\''
                + ", compressionType='" + compressionType + '\''
                + ", sendTimeout=" + sendTimeout
                + ", maxBlockMs=" + maxBlockMs
                + ", producerProperties=" + maskedProps
                + ", dispatchConfig=" + dispatchConfig
                + '}';
    }

    private static boolean isSensitiveProperty(String key) {
        String lower = key.toLowerCase(Locale.ROOT);
        return lower.contains("password")
                || lower.contains("secret")
                || lower.contains("token")
                || lower.contains("jaas")
                || lower.contains("credential")
                || lower.contains("user.info")
                || lower.contains("private.key")
                || lower.contains("private_key")
                || lower.contains("apikey")
                || lower.contains("api.key")
                || lower.contains("keystore")
                || lower.contains("truststore");
    }

    private static String validateTopic(String rawTopic) {
        String checked = validateNoControlChars(rawTopic, "topic");
        if (checked == null || checked.isBlank()) {
            throw new IllegalArgumentException("Kafka topic 不能为空");
        }
        String trimmed = checked.trim();
        if (trimmed.length() > MAX_TOPIC_LENGTH) {
            throw new IllegalArgumentException("Kafka topic 长度不能超过 " + MAX_TOPIC_LENGTH);
        }
        if (".".equals(trimmed) || "..".equals(trimmed)) {
            throw new IllegalArgumentException("Kafka topic 不能为 '.' 或 '..'");
        }
        for (int i = 0; i < trimmed.length(); i++) {
            char ch = trimmed.charAt(i);
            boolean valid = (ch >= 'a' && ch <= 'z')
                    || (ch >= 'A' && ch <= 'Z')
                    || (ch >= '0' && ch <= '9')
                    || ch == '.' || ch == '_' || ch == '-';
            if (!valid) {
                throw new IllegalArgumentException("Kafka topic 包含非法字符（仅允许 [a-zA-Z0-9._-]）: " + trimmed);
            }
        }
        return trimmed;
    }

    private static String validateNoControlChars(String raw, String fieldName) {
        if (raw == null) {
            return null;
        }
        for (int i = 0; i < raw.length(); i++) {
            char ch = raw.charAt(i);
            if (ch < 0x20 || ch == 0x7f) {
                throw new IllegalArgumentException(fieldName + " 严禁包含换行符或控制字符");
            }
        }
        return raw;
    }

    private static long parseLongOrDefault(String text, long fallback) {
        if (text == null || text.isBlank()) {
            return fallback;
        }
        try {
            return Long.parseLong(text.trim());
        } catch (NumberFormatException ex) {
            return fallback;
        }
    }

    private static long safeAddClampedToInt(long a, long b) {
        if (a >= Integer.MAX_VALUE || b >= Integer.MAX_VALUE || a > Integer.MAX_VALUE - b) {
            return Integer.MAX_VALUE;
        }
        return a + b;
    }

    private static long clampToIntRange(long value) {
        return Math.min(Math.max(1L, value), Integer.MAX_VALUE);
    }

    // ===== 4. 构建器 =====

    public static final class Builder {

        private final String bootstrapServers;
        private String topic = DEFAULT_TOPIC;
        private KafkaPartitionKeyStrategy partitionKeyStrategy = KafkaPartitionKeyStrategy.DEFINITION_KEY;
        private String clientId = DEFAULT_CLIENT_ID;
        private String acks = DEFAULT_ACKS;
        private String compressionType = DEFAULT_COMPRESSION_TYPE;
        private Duration sendTimeout = DEFAULT_SEND_TIMEOUT;
        private long maxBlockMs = DEFAULT_MAX_BLOCK_MS;
        private final Map<String, String> producerProperties = new LinkedHashMap<>();
        private AsyncEventDispatchConfig dispatchConfig = AsyncEventDispatchConfig.defaults();

        private Builder(String bootstrapServers) {
            this.bootstrapServers = bootstrapServers;
        }

        public Builder topic(String topic) {
            this.topic = topic;
            return this;
        }

        public Builder partitionKeyStrategy(KafkaPartitionKeyStrategy partitionKeyStrategy) {
            this.partitionKeyStrategy = partitionKeyStrategy;
            return this;
        }

        public Builder clientId(String clientId) {
            this.clientId = clientId;
            return this;
        }

        public Builder acks(String acks) {
            this.acks = acks;
            return this;
        }

        public Builder compressionType(String compressionType) {
            this.compressionType = compressionType;
            return this;
        }

        public Builder sendTimeout(Duration sendTimeout) {
            this.sendTimeout = sendTimeout;
            return this;
        }

        public Builder maxBlockMs(long maxBlockMs) {
            this.maxBlockMs = maxBlockMs;
            return this;
        }

        public Builder producerProperty(String key, String value) {
            this.producerProperties.put(key, value);
            return this;
        }

        public Builder producerProperties(Map<String, String> properties) {
            if (properties != null) {
                this.producerProperties.putAll(properties);
            }
            return this;
        }

        public Builder dispatchConfig(AsyncEventDispatchConfig dispatchConfig) {
            this.dispatchConfig = dispatchConfig;
            return this;
        }

        public KafkaEventConfig build() {
            return new KafkaEventConfig(this);
        }
    }
}
