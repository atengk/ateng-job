package io.github.atengk.job.plugin.event.rabbitmq;

import com.rabbitmq.client.ConnectionFactory;
import io.github.atengk.job.core.event.AsyncEventDispatchConfig;

import java.net.URI;
import java.security.KeyManagementException;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 接缝四 RabbitMQ 旁路事件插件不可变配置。
 *
 * <p>基于官方纯 Java 客户端 {@code com.rabbitmq:amqp-client}（按 Apache-2.0 协议消费），
 * 支持标准 {@code amqp://} / {@code amqps://} URI 或独立 {@code host/port/virtualHost/username/password/sslEnabled}
 * 配置方式（同时配置 URI 与显式覆盖项时，先加载 URI 再应用显式覆盖项），支持可配 Exchange、Routing Key 模板
 * （按 {@code tenantId}/{@code workerGroup}/{@code eventType}/{@code definitionKey} 渲染）、消息持久化
 * （AMQP {@code deliveryMode=2}）与有界 Publisher Confirm 超时；{@link #toString()} 对密码与 URI 内嵌凭据严格脱敏。</p>
 *
 * @author Ateng
 * @since 2026-12-29
 */
public final class RabbitMqEventConfig {

    // ===== 1. 默认参数与协议常量 =====

    /** 默认 RabbitMQ 主机地址。 */
    public static final String DEFAULT_HOST = "localhost";
    /** 默认 RabbitMQ AMQP 端口。 */
    public static final int DEFAULT_PORT = ConnectionFactory.DEFAULT_AMQP_PORT;
    /** 默认虚拟主机。 */
    public static final String DEFAULT_VIRTUAL_HOST = ConnectionFactory.DEFAULT_VHOST;
    /** 默认用户名。 */
    public static final String DEFAULT_USERNAME = ConnectionFactory.DEFAULT_USER;
    /** 默认密码（仅本地开发体验占位，生产请通过环境变量覆盖）。 */
    public static final String DEFAULT_PASSWORD = ConnectionFactory.DEFAULT_PASS;
    /** 默认目标事件 Exchange（{@code ateng.job.events}）。 */
    public static final String DEFAULT_EXCHANGE = "ateng.job.events";
    /** 默认 Exchange 类型（{@code topic}）。 */
    public static final String DEFAULT_EXCHANGE_TYPE = "topic";
    /** 默认 Routing Key 模板（{@code ateng.job.{tenantId}.{workerGroup}.{eventType}}）。 */
    public static final String DEFAULT_ROUTING_KEY_TEMPLATE = "ateng.job.{tenantId}.{workerGroup}.{eventType}";
    /** 默认 TCP 建连超时（5s）。 */
    public static final Duration DEFAULT_CONNECT_TIMEOUT = Duration.ofSeconds(5);
    /** 默认 AMQP 握手超时（5s）。 */
    public static final Duration DEFAULT_HANDSHAKE_TIMEOUT = Duration.ofSeconds(5);
    /** 默认 Publisher Confirm 等待超时（5s）。 */
    public static final Duration DEFAULT_PUBLISH_CONFIRM_TIMEOUT = Duration.ofSeconds(5);
    /** 默认 AMQP 心跳间隔（30s）。 */
    public static final int DEFAULT_REQUESTED_HEARTBEAT_SECONDS = 30;

    private static final Duration MIN_TIMEOUT = Duration.ofMillis(1);
    private static final Set<String> ALLOWED_EXCHANGE_TYPES = Set.of("direct", "topic", "fanout", "headers");
    private static final AtomicInteger IO_THREAD_SEQ = new AtomicInteger(1);

    private final String uri;
    private final String host;
    private final int port;
    private final String virtualHost;
    private final String username;
    private final String password;
    private final boolean sslEnabled;
    private final boolean explicitPort;
    private final boolean explicitVirtualHost;
    private final boolean explicitUsername;
    private final boolean explicitPassword;
    private final boolean explicitSslEnabled;
    private final String exchange;
    private final String exchangeType;
    private final boolean declareExchange;
    private final RabbitMqRoutingKeyTemplate routingKeyTemplate;
    private final boolean persistent;
    private final boolean publisherConfirms;
    private final Duration connectTimeout;
    private final Duration handshakeTimeout;
    private final Duration publishConfirmTimeout;
    private final int requestedHeartbeatSeconds;
    private final AsyncEventDispatchConfig dispatchConfig;

    // ===== 2. 构造与输入红线校验 =====

    private RabbitMqEventConfig(Builder builder) {
        String rawUri = rejectControlChars(builder.uri, "uri");
        String normalizedUri = (rawUri == null || rawUri.isBlank()) ? null : rawUri.trim();
        if (normalizedUri != null) {
            validateAmqpUri(normalizedUri);
        }

        String rawHost = rejectControlChars(builder.host, "host");
        String normalizedHost = (rawHost == null || rawHost.isBlank()) ? DEFAULT_HOST : rawHost.trim();
        validateHost(normalizedHost);

        int resolvedPort = builder.port != null ? builder.port : DEFAULT_PORT;
        if (resolvedPort < 1 || resolvedPort > 65535) {
            throw new IllegalArgumentException("RabbitMQ port 必须在 1..65535 之间，实际: " + resolvedPort);
        }

        String rawVhost = rejectControlChars(builder.virtualHost, "virtualHost");
        String normalizedVhost = (rawVhost == null || rawVhost.isEmpty()) ? DEFAULT_VIRTUAL_HOST : rawVhost;

        String rawUsername = rejectControlChars(builder.username, "username");
        String normalizedUsername = rawUsername == null ? DEFAULT_USERNAME : rawUsername;

        String rawPassword = rejectControlChars(builder.password, "password");
        String normalizedPassword = rawPassword == null ? DEFAULT_PASSWORD : rawPassword;

        String rawExchange = rejectControlChars(builder.exchange, "exchange");
        // 允许显式空字符串 "" 指向 AMQP 默认交换机，仅 null 回退至默认事件交换机
        String normalizedExchange = rawExchange == null ? DEFAULT_EXCHANGE : rawExchange.trim();

        String rawExchangeType = rejectControlChars(builder.exchangeType, "exchangeType");
        String normalizedExchangeType = (rawExchangeType == null || rawExchangeType.isBlank())
                ? DEFAULT_EXCHANGE_TYPE
                : rawExchangeType.trim().toLowerCase(Locale.ROOT);
        if (!ALLOWED_EXCHANGE_TYPES.contains(normalizedExchangeType)) {
            throw new IllegalArgumentException(
                    "不支持的 RabbitMQ exchangeType 取值: " + normalizedExchangeType + "（允许 direct/topic/fanout/headers）");
        }

        RabbitMqRoutingKeyTemplate parsedTemplate = RabbitMqRoutingKeyTemplate.parse(
                builder.routingKeyTemplate == null ? DEFAULT_ROUTING_KEY_TEMPLATE : builder.routingKeyTemplate);

        validateMinTimeout(builder.connectTimeout, "connectTimeout");
        validateMinTimeout(builder.handshakeTimeout, "handshakeTimeout");
        validateMinTimeout(builder.publishConfirmTimeout, "publishConfirmTimeout");
        if (builder.requestedHeartbeatSeconds < 0 || builder.requestedHeartbeatSeconds > 3600) {
            throw new IllegalArgumentException(
                    "requestedHeartbeatSeconds 必须在 0..3600 之间，实际: " + builder.requestedHeartbeatSeconds);
        }

        this.uri = normalizedUri;
        this.host = normalizedHost;
        this.port = resolvedPort;
        this.virtualHost = normalizedVhost;
        this.username = normalizedUsername;
        this.password = normalizedPassword;
        this.sslEnabled = Boolean.TRUE.equals(builder.sslEnabled);
        this.explicitPort = builder.port != null;
        this.explicitVirtualHost = rawVhost != null && !rawVhost.isEmpty();
        this.explicitUsername = rawUsername != null;
        this.explicitPassword = rawPassword != null;
        this.explicitSslEnabled = builder.sslEnabled != null;
        this.exchange = normalizedExchange;
        this.exchangeType = normalizedExchangeType;
        this.declareExchange = builder.declareExchange;
        this.routingKeyTemplate = parsedTemplate;
        this.persistent = builder.persistent;
        this.publisherConfirms = builder.publisherConfirms;
        this.connectTimeout = builder.connectTimeout;
        this.handshakeTimeout = builder.handshakeTimeout;
        this.publishConfirmTimeout = builder.publishConfirmTimeout;
        this.requestedHeartbeatSeconds = builder.requestedHeartbeatSeconds;
        this.dispatchConfig = Objects.requireNonNull(builder.dispatchConfig, "dispatchConfig 不能为空");
    }

    // ===== 3. 工厂、访问器与 ConnectionFactory 组装 =====

    public static Builder builder() {
        return new Builder();
    }

    public String uri() {
        return uri;
    }

    public String host() {
        return host;
    }

    public int port() {
        return port;
    }

    public String virtualHost() {
        return virtualHost;
    }

    public String username() {
        return username;
    }

    public String password() {
        return password;
    }

    public boolean sslEnabled() {
        return sslEnabled;
    }

    public String exchange() {
        return exchange;
    }

    public String exchangeType() {
        return exchangeType;
    }

    public boolean declareExchange() {
        return declareExchange;
    }

    public RabbitMqRoutingKeyTemplate routingKeyTemplate() {
        return routingKeyTemplate;
    }

    public boolean persistent() {
        return persistent;
    }

    public boolean publisherConfirms() {
        return publisherConfirms;
    }

    public Duration connectTimeout() {
        return connectTimeout;
    }

    public Duration handshakeTimeout() {
        return handshakeTimeout;
    }

    public Duration publishConfirmTimeout() {
        return publishConfirmTimeout;
    }

    public int requestedHeartbeatSeconds() {
        return requestedHeartbeatSeconds;
    }

    public AsyncEventDispatchConfig dispatchConfig() {
        return dispatchConfig;
    }

    /**
     * 构造配置好有界超时、守护线程工厂且关闭隐式后台重连线程的 {@link ConnectionFactory}。
     *
     * <p>断线重连交由 {@link RabbitMqExecutionEventSink} 后台派发线程在 {@code ReentrantLock} 保护下按需懒重建，
     * 确保停机时零僵尸恢复线程且 Broker 失联时可立即触发降级指标；当配置了 {@code uri} 时，
     * 先加载 URI 基础连接信息，再叠加显式设置的端口、vhost、账号密码与 TLS 覆盖项。</p>
     *
     * @return 已配置的 AMQP 连接工厂
     */
    public ConnectionFactory toConnectionFactory() {
        ConnectionFactory factory = new ConnectionFactory();
        factory.setAutomaticRecoveryEnabled(false);
        factory.setTopologyRecoveryEnabled(false);
        factory.setConnectionTimeout(clampMillis(connectTimeout));
        factory.setHandshakeTimeout(clampMillis(handshakeTimeout));
        factory.setRequestedHeartbeat(requestedHeartbeatSeconds);
        factory.setThreadFactory(daemonThreadFactory());

        if (uri != null) {
            try {
                factory.setUri(uri);
            } catch (Exception ex) {
                throw new IllegalStateException("初始化 RabbitMQ URI 连接配置失败（目标: " + maskedEndpoint() + "）", ex);
            }
            if (explicitPort) {
                factory.setPort(port);
            }
            if (explicitVirtualHost) {
                factory.setVirtualHost(virtualHost);
            }
            if (explicitUsername) {
                factory.setUsername(username);
            }
            if (explicitPassword) {
                factory.setPassword(password);
            }
            if (explicitSslEnabled && sslEnabled) {
                enableDefaultSsl(factory);
            }
        } else {
            factory.setHost(host);
            factory.setPort(port);
            factory.setVirtualHost(virtualHost);
            factory.setUsername(username);
            factory.setPassword(password);
            if (sslEnabled) {
                enableDefaultSsl(factory);
            }
        }
        return factory;
    }

    /**
     * 返回脱敏后的连接端点描述（可用于启动与告警日志）。
     *
     * @return 脱敏端点描述
     */
    public String maskedEndpoint() {
        if (uri != null) {
            return maskUriCredentials(uri);
        }
        String scheme = sslEnabled ? "amqps" : "amqp";
        return scheme + "://" + host + ":" + port + (virtualHost.startsWith("/") ? virtualHost : "/" + virtualHost);
    }

    @Override
    public String toString() {
        return "RabbitMqEventConfig{"
                + "endpoint='" + maskedEndpoint() + '\''
                + ", username='" + (username.isEmpty() ? "" : "***") + '\''
                + ", password='***'"
                + ", exchange='" + exchange + '\''
                + ", exchangeType='" + exchangeType + '\''
                + ", declareExchange=" + declareExchange
                + ", routingKeyTemplate='" + routingKeyTemplate.pattern() + '\''
                + ", persistent=" + persistent
                + ", publisherConfirms=" + publisherConfirms
                + ", connectTimeout=" + connectTimeout
                + ", publishConfirmTimeout=" + publishConfirmTimeout
                + ", dispatchConfig=" + dispatchConfig
                + '}';
    }

    private static void enableDefaultSsl(ConnectionFactory factory) {
        try {
            factory.useSslProtocol();
        } catch (NoSuchAlgorithmException | KeyManagementException ex) {
            throw new IllegalStateException("启用 RabbitMQ TLS/SSL 协议失败: " + ex.getMessage(), ex);
        }
    }

    private static void validateHost(String host) {
        if (host.contains("://") || host.contains("@") || host.contains("/") || host.contains(",")) {
            // 不回显 host 原文，防止误传含 user:pass@ 的 URI 泄露凭据
            throw new IllegalArgumentException(
                    "RabbitMQ host 必须为纯主机名或 IP（不含协议前缀、凭据、路径或逗号）；如需连接 URI 请改用 uri 配置项");
        }
        for (int i = 0; i < host.length(); i++) {
            if (Character.isWhitespace(host.charAt(i))) {
                throw new IllegalArgumentException("RabbitMQ host 不允许包含空白字符");
            }
        }
    }

    private static void validateAmqpUri(String rawUri) {
        URI parsed;
        try {
            parsed = URI.create(rawUri);
        } catch (IllegalArgumentException ex) {
            // 不回显原始 URI，防止内嵌账号密码进入异常堆栈
            throw new IllegalArgumentException("RabbitMQ uri 格式不合法，必须为标准 amqp:// 或 amqps:// 地址");
        }
        String scheme = parsed.getScheme() == null ? "" : parsed.getScheme().toLowerCase(Locale.ROOT);
        if (!"amqp".equals(scheme) && !"amqps".equals(scheme)) {
            throw new IllegalArgumentException("RabbitMQ uri 仅支持 amqp:// 或 amqps:// 协议，实际: " + scheme);
        }
        if (parsed.getHost() == null || parsed.getHost().isBlank()) {
            throw new IllegalArgumentException("RabbitMQ uri 必须包含有效主机名");
        }
    }

    static String maskUriCredentials(String rawUri) {
        try {
            URI parsed = URI.create(rawUri);
            String scheme = parsed.getScheme() == null ? "amqp" : parsed.getScheme().toLowerCase(Locale.ROOT);
            String hostPort = parsed.getHost() + (parsed.getPort() > 0 ? ":" + parsed.getPort() : "");
            String path = parsed.getRawPath() == null ? "" : parsed.getRawPath();
            if (parsed.getRawUserInfo() == null) {
                return scheme + "://" + hostPort + path;
            }
            return scheme + "://***@" + hostPort + path;
        } catch (IllegalArgumentException ex) {
            return "amqp://***";
        }
    }

    private static void validateMinTimeout(Duration duration, String fieldName) {
        Objects.requireNonNull(duration, fieldName + " 不能为空");
        if (duration.compareTo(MIN_TIMEOUT) < 0) {
            throw new IllegalArgumentException(fieldName + " 必须至少为 1ms（避免触发底层零超时无限阻塞）");
        }
    }

    private static int clampMillis(Duration duration) {
        long ms = duration.toMillis();
        return ms >= Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) Math.max(1L, ms);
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

    private static ThreadFactory daemonThreadFactory() {
        return runnable -> {
            Thread thread = new Thread(runnable, "ateng-job-rabbitmq-io-" + IO_THREAD_SEQ.getAndIncrement());
            thread.setDaemon(true);
            return thread;
        };
    }

    /**
     * {@link RabbitMqEventConfig} 构建器。
     */
    public static final class Builder {
        private String uri;
        private String host;
        private Integer port;
        private String virtualHost;
        private String username;
        private String password;
        private Boolean sslEnabled;
        private String exchange = DEFAULT_EXCHANGE;
        private String exchangeType = DEFAULT_EXCHANGE_TYPE;
        private boolean declareExchange = true;
        private String routingKeyTemplate = DEFAULT_ROUTING_KEY_TEMPLATE;
        private boolean persistent = true;
        private boolean publisherConfirms = true;
        private Duration connectTimeout = DEFAULT_CONNECT_TIMEOUT;
        private Duration handshakeTimeout = DEFAULT_HANDSHAKE_TIMEOUT;
        private Duration publishConfirmTimeout = DEFAULT_PUBLISH_CONFIRM_TIMEOUT;
        private int requestedHeartbeatSeconds = DEFAULT_REQUESTED_HEARTBEAT_SECONDS;
        private AsyncEventDispatchConfig dispatchConfig = AsyncEventDispatchConfig.defaults();

        private Builder() {
        }

        public Builder uri(String uri) {
            this.uri = uri;
            return this;
        }

        public Builder host(String host) {
            this.host = host;
            return this;
        }

        public Builder port(int port) {
            this.port = port;
            return this;
        }

        public Builder virtualHost(String virtualHost) {
            this.virtualHost = virtualHost;
            return this;
        }

        public Builder username(String username) {
            this.username = username;
            return this;
        }

        public Builder password(String password) {
            this.password = password;
            return this;
        }

        public Builder sslEnabled(boolean sslEnabled) {
            this.sslEnabled = sslEnabled;
            return this;
        }

        public Builder exchange(String exchange) {
            this.exchange = exchange;
            return this;
        }

        public Builder exchangeType(String exchangeType) {
            this.exchangeType = exchangeType;
            return this;
        }

        public Builder declareExchange(boolean declareExchange) {
            this.declareExchange = declareExchange;
            return this;
        }

        public Builder routingKeyTemplate(String routingKeyTemplate) {
            this.routingKeyTemplate = routingKeyTemplate;
            return this;
        }

        public Builder persistent(boolean persistent) {
            this.persistent = persistent;
            return this;
        }

        public Builder publisherConfirms(boolean publisherConfirms) {
            this.publisherConfirms = publisherConfirms;
            return this;
        }

        public Builder connectTimeout(Duration connectTimeout) {
            this.connectTimeout = connectTimeout;
            return this;
        }

        public Builder handshakeTimeout(Duration handshakeTimeout) {
            this.handshakeTimeout = handshakeTimeout;
            return this;
        }

        public Builder publishConfirmTimeout(Duration publishConfirmTimeout) {
            this.publishConfirmTimeout = publishConfirmTimeout;
            return this;
        }

        public Builder requestedHeartbeatSeconds(int requestedHeartbeatSeconds) {
            this.requestedHeartbeatSeconds = requestedHeartbeatSeconds;
            return this;
        }

        public Builder dispatchConfig(AsyncEventDispatchConfig dispatchConfig) {
            this.dispatchConfig = dispatchConfig;
            return this;
        }

        public RabbitMqEventConfig build() {
            return new RabbitMqEventConfig(this);
        }
    }
}
