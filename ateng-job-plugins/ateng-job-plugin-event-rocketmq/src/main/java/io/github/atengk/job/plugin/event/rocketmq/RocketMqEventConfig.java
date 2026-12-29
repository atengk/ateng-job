package io.github.atengk.job.plugin.event.rocketmq;

import io.github.atengk.job.core.event.AsyncEventDispatchConfig;
import io.github.atengk.job.core.model.ExecutionEventType;
import org.apache.rocketmq.client.apis.ClientConfiguration;
import org.apache.rocketmq.client.apis.ClientConfigurationBuilder;
import org.apache.rocketmq.client.apis.StaticSessionCredentialsProvider;

import java.time.Duration;
import java.util.Collections;
import java.util.EnumMap;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Pattern;

/**
 * 接缝四 Apache RocketMQ 5.x 旁路事件插件不可变配置。
 *
 * <p>基于官方 Shaded 客户端 {@code org.apache.rocketmq:rocketmq-client-java}（Apache-2.0，
 * 面向 RocketMQ 5.x Proxy gRPC 协议，不直连 RocketMQ 4.x NameServer），
 * 支持自定义 Proxy Endpoints、目标 Topic、事件类型到 Tag 的前缀/显式映射、可选 Namespace、
 * TLS 开关与静态会话凭据（AccessKey/SecretKey）；{@link #toString()} 对全部鉴权凭据严格脱敏。</p>
 *
 * @author Ateng
 * @since 2026-12-29
 */
public final class RocketMqEventConfig {

    // ===== 1. 默认参数与协议校验规则 =====

    /** 默认目标事件 Topic（{@code ateng-job-events}，严格遵循 RocketMQ Topic 命名规范不含点号）。 */
    public static final String DEFAULT_TOPIC = "ateng-job-events";
    /** 默认 RocketMQ 5.x Proxy gRPC 请求超时上限（5s）。 */
    public static final Duration DEFAULT_REQUEST_TIMEOUT = Duration.ofSeconds(5);
    /** 默认单次消息发送异步确认等待超时上限（5s）。 */
    public static final Duration DEFAULT_SEND_TIMEOUT = Duration.ofSeconds(5);

    private static final Duration MIN_TIMEOUT = Duration.ofMillis(1);
    private static final Pattern TOPIC_PATTERN = Pattern.compile("^[%|a-zA-Z0-9_-]{1,127}$");
    private static final int MAX_TAG_LENGTH = 128;

    private final String endpoints;
    private final String topic;
    private final String namespace;
    private final boolean sslEnabled;
    private final String accessKey;
    private final String secretKey;
    private final Duration requestTimeout;
    private final Duration sendTimeout;
    private final String tagPrefix;
    private final Map<ExecutionEventType, String> tagMappings;
    private final AsyncEventDispatchConfig dispatchConfig;

    // ===== 2. 构造与输入红线校验 =====

    private RocketMqEventConfig(Builder builder) {
        String rawEndpoints = rejectControlChars(builder.endpoints, "endpoints");
        if (rawEndpoints == null || rawEndpoints.isBlank()) {
            throw new IllegalArgumentException(
                    "RocketMQ 5.x Proxy endpoints 不能为空（格式如 127.0.0.1:8081 或 proxy1:8081;proxy2:8081）");
        }
        String normalizedEndpoints = rawEndpoints.trim();
        validateEndpoints(normalizedEndpoints);

        String validatedTopic = validateTopic(builder.topic);

        String rawNamespace = rejectControlChars(builder.namespace, "namespace");
        String normalizedNamespace = rawNamespace == null ? "" : rawNamespace.trim();

        String rawAccessKey = rejectControlChars(builder.accessKey, "accessKey");
        String rawSecretKey = rejectControlChars(builder.secretKey, "secretKey");
        String normalizedAccessKey = blankToNull(rawAccessKey);
        String normalizedSecretKey = blankToNull(rawSecretKey);
        if ((normalizedAccessKey == null) != (normalizedSecretKey == null)) {
            throw new IllegalArgumentException("RocketMQ accessKey 与 secretKey 必须同时配置或同时留空");
        }

        validatePositiveDuration(builder.requestTimeout, "requestTimeout");
        validatePositiveDuration(builder.sendTimeout, "sendTimeout");

        String rawTagPrefix = rejectControlChars(builder.tagPrefix, "tagPrefix");
        String normalizedTagPrefix = rawTagPrefix == null ? "" : rawTagPrefix.trim();
        if (!normalizedTagPrefix.isEmpty()) {
            validateTag(normalizedTagPrefix, "tagPrefix");
        }

        Map<ExecutionEventType, String> validatedMappings = new EnumMap<>(ExecutionEventType.class);
        for (Map.Entry<ExecutionEventType, String> entry : builder.tagMappings.entrySet()) {
            ExecutionEventType type = Objects.requireNonNull(entry.getKey(), "tagMappings 事件类型键不能为空");
            String rawTag = rejectControlChars(entry.getValue(), "tagMappings[" + type + "]");
            if (rawTag == null || rawTag.isBlank()) {
                throw new IllegalArgumentException("tagMappings[" + type + "] 的 Tag 取值不能为空");
            }
            String trimmedTag = rawTag.trim();
            validateTag(trimmedTag, "tagMappings[" + type + "]");
            validatedMappings.put(type, trimmedTag);
        }

        // 校验全部事件类型在叠加 tagPrefix 后均不超过 RocketMQ Tag 长度上限
        for (ExecutionEventType type : ExecutionEventType.values()) {
            String resolved = validatedMappings.getOrDefault(type, normalizedTagPrefix + type.name());
            validateTag(resolved, "事件 [" + type + "] 映射 Tag");
        }

        this.endpoints = normalizedEndpoints;
        this.topic = validatedTopic;
        this.namespace = normalizedNamespace;
        this.sslEnabled = builder.sslEnabled;
        this.accessKey = normalizedAccessKey;
        this.secretKey = normalizedSecretKey;
        this.requestTimeout = builder.requestTimeout;
        this.sendTimeout = builder.sendTimeout;
        this.tagPrefix = normalizedTagPrefix;
        this.tagMappings = Collections.unmodifiableMap(validatedMappings);
        this.dispatchConfig = Objects.requireNonNull(builder.dispatchConfig, "dispatchConfig 不能为空");
    }

    // ===== 3. 工厂、访问器与 ClientConfiguration 组装 =====

    /**
     * 创建 RocketMQ 5.x 事件插件配置构建器。
     *
     * @param endpoints RocketMQ 5.x Proxy gRPC 地址（例如 {@code 127.0.0.1:8081}，多节点以分号 {@code ;} 分隔）
     * @return 构建器实例
     */
    public static Builder builder(String endpoints) {
        return new Builder(endpoints);
    }

    public String endpoints() {
        return endpoints;
    }

    public String topic() {
        return topic;
    }

    public String namespace() {
        return namespace;
    }

    public boolean sslEnabled() {
        return sslEnabled;
    }

    public String accessKey() {
        return accessKey;
    }

    public String secretKey() {
        return secretKey;
    }

    public Duration requestTimeout() {
        return requestTimeout;
    }

    public Duration sendTimeout() {
        return sendTimeout;
    }

    public String tagPrefix() {
        return tagPrefix;
    }

    public Map<ExecutionEventType, String> tagMappings() {
        return tagMappings;
    }

    public AsyncEventDispatchConfig dispatchConfig() {
        return dispatchConfig;
    }

    /**
     * 解析指定领域事件类型对应的 RocketMQ 消息 Tag。
     *
     * @param eventType 领域事件类型
     * @return 规范化 Tag 字符串
     */
    public String resolveTag(ExecutionEventType eventType) {
        Objects.requireNonNull(eventType, "eventType 不能为空");
        String mapped = tagMappings.get(eventType);
        if (mapped != null) {
            return mapped;
        }
        return tagPrefix + eventType.name();
    }

    /**
     * 组装供 RocketMQ 5.x 官方 Shaded 客户端使用的 {@link ClientConfiguration}。
     *
     * <p>显式设置 {@code maxStartupAttempts=1} 以确保 Proxy 不可达时后台懒建连快速失败并回退至
     * 共享异步基座的退避重试与降级指标体系；在 JDK 21+ 且启用虚拟线程时自动联动开启客户端虚拟线程支持。</p>
     *
     * @return RocketMQ 5.x 客户端配置对象
     */
    public ClientConfiguration toClientConfiguration() {
        ClientConfigurationBuilder builder = ClientConfiguration.newBuilder()
                .setEndpoints(endpoints)
                .enableSsl(sslEnabled)
                .setRequestTimeout(requestTimeout)
                .setMaxStartupAttempts(1);
        if (!namespace.isEmpty()) {
            builder.setNamespace(namespace);
        }
        if (accessKey != null && secretKey != null) {
            builder.setCredentialProvider(new StaticSessionCredentialsProvider(accessKey, secretKey));
        }
        if (dispatchConfig.virtualThreads() && Runtime.version().feature() >= 21) {
            builder.enableVirtualThreads(true);
        }
        return builder.build();
    }

    @Override
    public String toString() {
        return "RocketMqEventConfig{"
                + "endpoints='" + endpoints + '\''
                + ", topic='" + topic + '\''
                + ", namespace='" + namespace + '\''
                + ", sslEnabled=" + sslEnabled
                + ", credentialsConfigured=" + (accessKey != null)
                + ", accessKey='" + (accessKey == null ? "" : "***") + '\''
                + ", secretKey='" + (secretKey == null ? "" : "***") + '\''
                + ", requestTimeout=" + requestTimeout
                + ", sendTimeout=" + sendTimeout
                + ", tagPrefix='" + tagPrefix + '\''
                + ", tagMappings=" + tagMappings
                + ", dispatchConfig=" + dispatchConfig
                + '}';
    }

    private static void validateEndpoints(String endpoints) {
        if (endpoints.contains("://")) {
            throw new IllegalArgumentException(
                    "RocketMQ 5.x Proxy endpoints 无需协议前缀，请直接填写 host:port 或以分号分隔的多地址（如 127.0.0.1:8081），不支持直连 4.x NameServer");
        }
        // 使用 limit=-1 保留尾部空段，避免 127.0.0.1:8081; 绕过校验
        String[] parts = endpoints.split(";", -1);
        int validCount = 0;
        for (String rawPart : parts) {
            String part = rawPart.trim();
            if (part.isEmpty()) {
                throw new IllegalArgumentException("RocketMQ 5.x Proxy endpoints 包含空地址项: " + endpoints);
            }
            if (part.contains(",")) {
                throw new IllegalArgumentException(
                        "RocketMQ 5.x Proxy 多地址请使用分号 ';' 分隔而非逗号 ','，实际: " + part);
            }
            int colon = part.lastIndexOf(':');
            if (colon <= 0 || colon >= part.length() - 1) {
                throw new IllegalArgumentException(
                        "RocketMQ 5.x Proxy endpoints 必须包含有效端口（格式 host:port），实际: " + part);
            }
            String hostPart = part.substring(0, colon).trim();
            validateEndpointHost(hostPart);
            try {
                int port = Integer.parseInt(part.substring(colon + 1));
                if (port < 1 || port > 65535) {
                    throw new IllegalArgumentException("RocketMQ 5.x Proxy 端口必须在 1..65535 之间，实际: " + port);
                }
            } catch (NumberFormatException ex) {
                throw new IllegalArgumentException("RocketMQ 5.x Proxy 端口不合法: " + part);
            }
            validCount++;
        }
        if (validCount == 0) {
            throw new IllegalArgumentException("RocketMQ 5.x Proxy endpoints 不能为空");
        }
    }

    private static void validateEndpointHost(String hostPart) {
        if (hostPart.isEmpty()) {
            throw new IllegalArgumentException("RocketMQ 5.x Proxy endpoints 主机名不能为空");
        }
        if (hostPart.contains("/") || hostPart.contains("@")) {
            throw new IllegalArgumentException("RocketMQ 5.x Proxy endpoints 主机部分不能包含路径或凭据字符: " + hostPart);
        }
        for (int i = 0; i < hostPart.length(); i++) {
            if (Character.isWhitespace(hostPart.charAt(i))) {
                throw new IllegalArgumentException("RocketMQ 5.x Proxy endpoints 主机部分不能包含空白字符: " + hostPart);
            }
        }
        if (hostPart.startsWith("[")) {
            if (!hostPart.endsWith("]") || hostPart.length() <= 2) {
                throw new IllegalArgumentException("RocketMQ 5.x Proxy endpoints IPv6 地址格式不合法: " + hostPart);
            }
        } else if (hostPart.contains("[") || hostPart.contains("]")) {
            throw new IllegalArgumentException("RocketMQ 5.x Proxy endpoints 主机名包含非法括号: " + hostPart);
        }
    }

    private static String validateTopic(String rawTopic) {
        String checked = rejectControlChars(rawTopic, "topic");
        String normalized = (checked == null || checked.isBlank()) ? DEFAULT_TOPIC : checked.trim();
        if (!TOPIC_PATTERN.matcher(normalized).matches()) {
            throw new IllegalArgumentException(
                    "RocketMQ Topic 名称不合法（仅允许 1..127 位字母、数字、%、|、_、-，不支持点号 '.'），实际: " + normalized);
        }
        return normalized;
    }

    private static void validateTag(String tag, String fieldName) {
        if (tag.length() > MAX_TAG_LENGTH) {
            throw new IllegalArgumentException(fieldName + " 长度不能超过 " + MAX_TAG_LENGTH + " 字符");
        }
        if (tag.contains("||") || tag.contains("*")) {
            throw new IllegalArgumentException(fieldName + " 不允许包含 RocketMQ 过滤保留字符 '||' 或 '*'");
        }
        for (int i = 0; i < tag.length(); i++) {
            char ch = tag.charAt(i);
            if (Character.isWhitespace(ch) || ch < 0x20 || ch == 0x7F) {
                throw new IllegalArgumentException(fieldName + " 不允许包含空白或控制字符");
            }
        }
    }

    private static void validatePositiveDuration(Duration duration, String fieldName) {
        Objects.requireNonNull(duration, fieldName + " 不能为空");
        if (duration.compareTo(MIN_TIMEOUT) < 0) {
            throw new IllegalArgumentException(fieldName + " 必须至少为 1ms");
        }
    }

    private static String blankToNull(String value) {
        return (value == null || value.isBlank()) ? null : value.trim();
    }

    private static String rejectControlChars(String value, String fieldName) {
        if (value == null) {
            return null;
        }
        for (int i = 0; i < value.length(); i++) {
            char ch = value.charAt(i);
            if (ch < 0x20 || ch == 0x7F) {
                throw new IllegalArgumentException(fieldName + " 不允许包含控制字符");
            }
        }
        return value;
    }

    /**
     * {@link RocketMqEventConfig} 构建器。
     */
    public static final class Builder {
        private final String endpoints;
        private String topic = DEFAULT_TOPIC;
        private String namespace = "";
        private boolean sslEnabled = false;
        private String accessKey;
        private String secretKey;
        private Duration requestTimeout = DEFAULT_REQUEST_TIMEOUT;
        private Duration sendTimeout = DEFAULT_SEND_TIMEOUT;
        private String tagPrefix = "";
        private Map<ExecutionEventType, String> tagMappings = new EnumMap<>(ExecutionEventType.class);
        private AsyncEventDispatchConfig dispatchConfig = AsyncEventDispatchConfig.defaults();

        private Builder(String endpoints) {
            this.endpoints = endpoints;
        }

        public Builder topic(String topic) {
            this.topic = topic;
            return this;
        }

        public Builder namespace(String namespace) {
            this.namespace = namespace;
            return this;
        }

        public Builder sslEnabled(boolean sslEnabled) {
            this.sslEnabled = sslEnabled;
            return this;
        }

        public Builder credentials(String accessKey, String secretKey) {
            this.accessKey = accessKey;
            this.secretKey = secretKey;
            return this;
        }

        public Builder requestTimeout(Duration requestTimeout) {
            this.requestTimeout = requestTimeout;
            return this;
        }

        public Builder sendTimeout(Duration sendTimeout) {
            this.sendTimeout = sendTimeout;
            return this;
        }

        public Builder tagPrefix(String tagPrefix) {
            this.tagPrefix = tagPrefix;
            return this;
        }

        public Builder tagMappings(Map<ExecutionEventType, String> tagMappings) {
            EnumMap<ExecutionEventType, String> copy = new EnumMap<>(ExecutionEventType.class);
            if (tagMappings != null) {
                copy.putAll(tagMappings);
            }
            this.tagMappings = copy;
            return this;
        }

        public Builder tagMapping(ExecutionEventType type, String tag) {
            this.tagMappings.put(type, tag);
            return this;
        }

        public Builder dispatchConfig(AsyncEventDispatchConfig dispatchConfig) {
            this.dispatchConfig = dispatchConfig;
            return this;
        }

        public RocketMqEventConfig build() {
            return new RocketMqEventConfig(this);
        }
    }
}
