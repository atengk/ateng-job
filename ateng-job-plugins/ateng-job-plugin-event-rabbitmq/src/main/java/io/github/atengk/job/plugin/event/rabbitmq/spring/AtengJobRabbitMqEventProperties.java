package io.github.atengk.job.plugin.event.rabbitmq.spring;

import io.github.atengk.job.core.event.AsyncEventDispatchConfig;
import io.github.atengk.job.core.model.ExecutionEventType;
import io.github.atengk.job.plugin.event.rabbitmq.RabbitMqEventConfig;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.core.env.Environment;

import java.time.Duration;
import java.util.LinkedHashSet;
import java.util.Set;

/**
 * 接缝四 RabbitMQ 旁路事件插件 Spring Boot 配置属性（前缀 {@code ateng.job.event.rabbitmq}）。
 *
 * <p>默认关闭（{@code enabled=false}）。启用后默认开启 {@code reuseHostProperties=true}：
 * 当未显式配置插件连接参数时，自动经由 Spring Boot {@link Binder}（全量兼容环境变量 Relaxed Binding）
 * 复用宿主 {@code spring.rabbitmq.*}（含 {@code addresses} / {@code host} / {@code port} /
 * {@code virtual-host} / {@code username} / {@code password} / {@code ssl.enabled}），
 * 插件显式配置的同名项始终享有最高优先级。</p>
 *
 * @author Ateng
 * @since 2026-12-29
 */
@ConfigurationProperties(prefix = "ateng.job.event.rabbitmq")
public class AtengJobRabbitMqEventProperties {

    /**
     * 是否启用 RabbitMQ 旁路事件插件（默认关闭，按需显式开启）。
     */
    private boolean enabled = false;

    /**
     * 是否允许复用宿主 Spring {@code spring.rabbitmq.*} 连接与鉴权属性（默认 {@code true}）。
     */
    private boolean reuseHostProperties = true;

    /**
     * 可选 AMQP 连接 URI（{@code amqp://} 或 {@code amqps://}；非空时优先于独立 host/port 配置）。
     */
    private String uri;

    /**
     * RabbitMQ 主机名（留空且开启宿主复用时回退 {@code spring.rabbitmq.host}，默认 {@code localhost}）。
     */
    private String host;

    /**
     * RabbitMQ 端口（留空且开启宿主复用时回退 {@code spring.rabbitmq.port}，默认 {@code 5672}）。
     */
    private Integer port;

    /**
     * RabbitMQ Virtual Host（留空且开启宿主复用时回退 {@code spring.rabbitmq.virtual-host}，默认 {@code /}）。
     */
    private String virtualHost;

    /**
     * RabbitMQ 用户名（留空且开启宿主复用时回退 {@code spring.rabbitmq.username}，默认 {@code guest}）。
     */
    private String username;

    /**
     * RabbitMQ 密码（留空且开启宿主复用时回退 {@code spring.rabbitmq.password}，默认 {@code guest}）。
     */
    private String password;

    /**
     * 是否启用 TLS/SSL（留空且开启宿主复用时回退 {@code spring.rabbitmq.ssl.enabled}，默认 {@code false}）。
     */
    private Boolean sslEnabled;

    /**
     * 目标交换机名称（默认 {@code ateng.job.events}；允许显式空字符串指向 AMQP 默认交换机）。
     */
    private String exchange = RabbitMqEventConfig.DEFAULT_EXCHANGE;

    /**
     * 目标交换机类型（{@code topic} / {@code direct} / {@code fanout} / {@code headers}，默认 {@code topic}）。
     */
    private String exchangeType = RabbitMqEventConfig.DEFAULT_EXCHANGE_TYPE;

    /**
     * 首次连接时是否幂等声明持久化交换机（默认 {@code true}；只读发布受限账号可设为 {@code false}）。
     */
    private boolean declareExchange = true;

    /**
     * Routing Key 渲染模板（支持 {@code {tenantId}} / {@code {workerGroup}} / {@code {eventType}} / {@code {definitionKey}}）。
     */
    private String routingKeyTemplate = RabbitMqEventConfig.DEFAULT_ROUTING_KEY_TEMPLATE;

    /**
     * 是否持久化消息（{@code true} 对应 AMQP {@code deliveryMode=2}，{@code false} 为 {@code 1}，默认 {@code true}）。
     */
    private boolean persistent = true;

    /**
     * 是否启用 Publisher Confirm 等待 Broker 落盘/路由确认（默认 {@code true}）。
     */
    private boolean publisherConfirms = true;

    /**
     * TCP 建连超时（默认 5s）。
     */
    private Duration connectTimeout = RabbitMqEventConfig.DEFAULT_CONNECT_TIMEOUT;

    /**
     * AMQP 协议握手超时（默认 5s）。
     */
    private Duration handshakeTimeout = RabbitMqEventConfig.DEFAULT_HANDSHAKE_TIMEOUT;

    /**
     * Publisher Confirm 单次确认等待超时上限（默认 5s）。
     */
    private Duration publishConfirmTimeout = RabbitMqEventConfig.DEFAULT_PUBLISH_CONFIRM_TIMEOUT;

    /**
     * AMQP 心跳秒数（0..3600，默认 30s）。
     */
    private int requestedHeartbeatSeconds = RabbitMqEventConfig.DEFAULT_REQUESTED_HEARTBEAT_SECONDS;

    /**
     * 允许发布的事件类型白名单（默认包含全部执行与三阶告警事件）。
     */
    private Set<ExecutionEventType> includedEvents = new LinkedHashSet<>(AsyncEventDispatchConfig.ALL_EVENTS);

    /**
     * 异步有界内存队列容量上限（默认 1024）。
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
     * 瞬时网络/Broker 故障最大指数退避重试次数（0..10，默认 3）。
     */
    private int maxRetries = AsyncEventDispatchConfig.DEFAULT_MAX_RETRIES;

    /**
     * 重试指数退避初始间隔（默认 200ms）。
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
     * 解析并合并宿主 {@code spring.rabbitmq.*} 与插件显式配置，构造不可变 {@link RabbitMqEventConfig}。
     *
     * @param environment Spring 环境（可为空）
     * @return 不可变 RabbitMQ 事件配置
     */
    public RabbitMqEventConfig toConfig(Environment environment) {
        Binder binder = environment != null ? Binder.get(environment) : null;
        boolean globalVirtualThreads = binder != null
                && binder.bind("ateng.job.virtual-threads", Boolean.class).orElse(false);
        boolean effectiveVirtualThreads = virtualThreads != null ? virtualThreads : globalVirtualThreads;

        String effectiveUri = blankToNull(uri);
        String effectiveHost = blankToNull(host);
        Integer effectivePort = port;
        String effectiveVhost = virtualHost;
        String effectiveUsername = username;
        String effectivePassword = password;
        Boolean effectiveSsl = sslEnabled;

        if (reuseHostProperties && binder != null) {
            if (effectiveUri == null && effectiveHost == null) {
                String addresses = blankToNull(binder.bind("spring.rabbitmq.addresses", String.class).orElse(null));
                if (addresses != null) {
                    String firstAddr = firstCommaEntry(addresses);
                    if (firstAddr != null) {
                        String lower = firstAddr.toLowerCase(java.util.Locale.ROOT);
                        if (lower.startsWith("amqp://") || lower.startsWith("amqps://")) {
                            effectiveUri = firstAddr;
                        } else {
                            HostPort parsed = parseHostPort(firstAddr);
                            effectiveHost = parsed.host();
                            if (effectivePort == null && parsed.port() != null) {
                                effectivePort = parsed.port();
                            }
                        }
                    }
                }
            }
            if (effectiveUri == null && effectiveHost == null) {
                effectiveHost = blankToNull(binder.bind("spring.rabbitmq.host", String.class).orElse(null));
            }
            if (effectivePort == null) {
                effectivePort = binder.bind("spring.rabbitmq.port", Integer.class).orElse(null);
            }
            if (effectiveVhost == null) {
                effectiveVhost = binder.bind("spring.rabbitmq.virtual-host", String.class).orElse(null);
            }
            if (effectiveUsername == null) {
                effectiveUsername = binder.bind("spring.rabbitmq.username", String.class).orElse(null);
            }
            if (effectivePassword == null) {
                effectivePassword = binder.bind("spring.rabbitmq.password", String.class).orElse(null);
            }
            if (effectiveSsl == null) {
                effectiveSsl = binder.bind("spring.rabbitmq.ssl.enabled", Boolean.class).orElse(null);
            }
        }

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

        RabbitMqEventConfig.Builder builder = RabbitMqEventConfig.builder()
                .uri(effectiveUri)
                .exchange(exchange)
                .exchangeType(exchangeType)
                .declareExchange(declareExchange)
                .routingKeyTemplate(routingKeyTemplate)
                .persistent(persistent)
                .publisherConfirms(publisherConfirms)
                .connectTimeout(connectTimeout)
                .handshakeTimeout(handshakeTimeout)
                .publishConfirmTimeout(publishConfirmTimeout)
                .requestedHeartbeatSeconds(requestedHeartbeatSeconds)
                .dispatchConfig(dispatchConfig);
        if (effectiveHost != null) {
            builder.host(effectiveHost);
        }
        if (effectivePort != null) {
            builder.port(effectivePort);
        }
        if (effectiveVhost != null) {
            builder.virtualHost(effectiveVhost);
        }
        if (effectiveUsername != null) {
            builder.username(effectiveUsername);
        }
        if (effectivePassword != null) {
            builder.password(effectivePassword);
        }
        if (effectiveSsl != null) {
            builder.sslEnabled(effectiveSsl);
        }
        return builder.build();
    }

    private static String blankToNull(String value) {
        return (value == null || value.isBlank()) ? null : value.trim();
    }

    private static String firstCommaEntry(String raw) {
        for (String part : raw.split(",")) {
            String trimmed = part.trim();
            if (!trimmed.isEmpty()) {
                return trimmed;
            }
        }
        return null;
    }

    private static HostPort parseHostPort(String entry) {
        // 支持 IPv6 [::1]:5672 与普通 host:5672 / host 格式
        if (entry.startsWith("[")) {
            int endBracket = entry.indexOf(']');
            if (endBracket > 1) {
                String h = entry.substring(1, endBracket);
                if (endBracket + 2 <= entry.length() && entry.charAt(endBracket + 1) == ':') {
                    return new HostPort(h, parsePortOrNull(entry.substring(endBracket + 2)));
                }
                return new HostPort(h, null);
            }
        }
        int colon = entry.lastIndexOf(':');
        if (colon > 0 && colon < entry.length() - 1) {
            Integer parsedPort = parsePortOrNull(entry.substring(colon + 1));
            if (parsedPort != null) {
                return new HostPort(entry.substring(0, colon), parsedPort);
            }
        }
        return new HostPort(entry, null);
    }

    private static Integer parsePortOrNull(String rawPort) {
        try {
            return Integer.parseInt(rawPort.trim());
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    private record HostPort(String host, Integer port) {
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

    public String getUri() {
        return uri;
    }

    public void setUri(String uri) {
        this.uri = uri;
    }

    public String getHost() {
        return host;
    }

    public void setHost(String host) {
        this.host = host;
    }

    public Integer getPort() {
        return port;
    }

    public void setPort(Integer port) {
        this.port = port;
    }

    public String getVirtualHost() {
        return virtualHost;
    }

    public void setVirtualHost(String virtualHost) {
        this.virtualHost = virtualHost;
    }

    public String getUsername() {
        return username;
    }

    public void setUsername(String username) {
        this.username = username;
    }

    public String getPassword() {
        return password;
    }

    public void setPassword(String password) {
        this.password = password;
    }

    public Boolean getSslEnabled() {
        return sslEnabled;
    }

    public void setSslEnabled(Boolean sslEnabled) {
        this.sslEnabled = sslEnabled;
    }

    public String getExchange() {
        return exchange;
    }

    public void setExchange(String exchange) {
        this.exchange = exchange;
    }

    public String getExchangeType() {
        return exchangeType;
    }

    public void setExchangeType(String exchangeType) {
        this.exchangeType = exchangeType;
    }

    public boolean isDeclareExchange() {
        return declareExchange;
    }

    public void setDeclareExchange(boolean declareExchange) {
        this.declareExchange = declareExchange;
    }

    public String getRoutingKeyTemplate() {
        return routingKeyTemplate;
    }

    public void setRoutingKeyTemplate(String routingKeyTemplate) {
        this.routingKeyTemplate = routingKeyTemplate;
    }

    public boolean isPersistent() {
        return persistent;
    }

    public void setPersistent(boolean persistent) {
        this.persistent = persistent;
    }

    public boolean isPublisherConfirms() {
        return publisherConfirms;
    }

    public void setPublisherConfirms(boolean publisherConfirms) {
        this.publisherConfirms = publisherConfirms;
    }

    public Duration getConnectTimeout() {
        return connectTimeout;
    }

    public void setConnectTimeout(Duration connectTimeout) {
        this.connectTimeout = connectTimeout;
    }

    public Duration getHandshakeTimeout() {
        return handshakeTimeout;
    }

    public void setHandshakeTimeout(Duration handshakeTimeout) {
        this.handshakeTimeout = handshakeTimeout;
    }

    public Duration getPublishConfirmTimeout() {
        return publishConfirmTimeout;
    }

    public void setPublishConfirmTimeout(Duration publishConfirmTimeout) {
        this.publishConfirmTimeout = publishConfirmTimeout;
    }

    public int getRequestedHeartbeatSeconds() {
        return requestedHeartbeatSeconds;
    }

    public void setRequestedHeartbeatSeconds(int requestedHeartbeatSeconds) {
        this.requestedHeartbeatSeconds = requestedHeartbeatSeconds;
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
        return "AtengJobRabbitMqEventProperties{"
                + "enabled=" + enabled
                + ", reuseHostProperties=" + reuseHostProperties
                + ", uri='" + (uri == null ? "" : "***") + '\''
                + ", host='" + host + '\''
                + ", port=" + port
                + ", virtualHost='" + virtualHost + '\''
                + ", username='" + (username == null ? "" : "***") + '\''
                + ", password='***'"
                + ", exchange='" + exchange + '\''
                + ", routingKeyTemplate='" + routingKeyTemplate + '\''
                + '}';
    }
}
