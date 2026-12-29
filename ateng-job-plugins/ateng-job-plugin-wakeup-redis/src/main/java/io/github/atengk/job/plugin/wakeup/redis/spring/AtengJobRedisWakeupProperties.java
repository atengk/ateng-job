package io.github.atengk.job.plugin.wakeup.redis.spring;

import io.github.atengk.job.plugin.wakeup.redis.RedisWakeupConfig;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

/**
 * Redis 无状态 Pub/Sub 唤醒插件 Spring Boot 配置属性（前缀 {@code ateng.job.wakeup.redis}）。
 *
 * <p>默认关闭（{@code enabled=false}），须显式开启后才接管 {@code ScheduleWakeupNotifier} Bean。
 * 当宿主应用已注册 {@code LettuceConnectionFactory} 且未显式指定独立 {@code uri}/{@code nodes} 时，
 * 默认（{@code reuse-host-connection=true}）自动复用宿主 Redis 拓扑、凭据、TLS 与 {@code ClientResources}。</p>
 *
 * @author Ateng
 * @since 2026-12-29
 */
@ConfigurationProperties(prefix = "ateng.job.wakeup.redis")
public class AtengJobRedisWakeupProperties {

    /**
     * 是否启用 Redis 无状态 Pub/Sub 唤醒插件（默认关闭，按需显式开启）。
     */
    private boolean enabled = false;

    /**
     * 是否优先复用宿主应用已装配的 {@code LettuceConnectionFactory} 连接拓扑与 {@code ClientResources}。
     * 若用户显式设置了 {@code uri} 或 {@code nodes}，或将本项设为 {@code false}，则使用插件独立配置。
     */
    private boolean reuseHostConnection = true;

    /**
     * 无状态 Pub/Sub 频道前缀（最终频道名为 {@code <channel-prefix><workerGroup>}）。
     */
    private String channelPrefix = RedisWakeupConfig.DEFAULT_CHANNEL_PREFIX;

    /**
     * 是否启用 Redis 7.0+ 分片广播模式（{@code SPUBLISH}/{@code SSUBSCRIBE}），避免 Redis Cluster 全节点广播风暴。
     */
    private boolean shardedPubSub = false;

    /**
     * 独立连接拓扑模式：{@code STANDALONE} / {@code SENTINEL} / {@code CLUSTER}。
     */
    private RedisWakeupConfig.TopologyMode mode = RedisWakeupConfig.TopologyMode.STANDALONE;

    /**
     * 独立 Redis URI（如 {@code redis://127.0.0.1:6379/0}、{@code rediss://...} 或 {@code redis-sentinel://...}）。
     */
    private String uri;

    /**
     * 独立 Redis 节点列表（{@code host:port} 或 IPv6 {@code [::1]:6379}），用于 Sentinel 哨兵或 Cluster 种子节点。
     */
    private List<String> nodes = new ArrayList<>();

    /**
     * Sentinel 模式主节点名称（{@code sentinel-master}）。
     */
    private String sentinelMaster;

    /**
     * 数据节点 ACL 用户名（可选）。
     */
    private String username;

    /**
     * 数据节点密码（可选）。
     */
    private String password;

    /**
     * Sentinel 哨兵认证用户名（可选）。
     */
    private String sentinelUsername;

    /**
     * Sentinel 哨兵认证密码（可选）。
     */
    private String sentinelPassword;

    /**
     * 逻辑数据库编号（独立模式未显式设置时遵循 URI 或默认 {@code 0}；Cluster 模式忽略）。
     */
    private Integer database;

    /**
     * 是否启用 TLS/SSL（未显式设置时遵循 URI scheme 或宿主配置）。
     */
    private Boolean ssl;

    /**
     * 启用 TLS 时是否校验证书主机名与签名（未显式设置时默认 {@code true}）。
     */
    private Boolean verifyPeer;

    /**
     * 单条 Redis 命令超时时间（未显式设置时沿用 URI 自带 {@code timeout} 或默认 2s）。
     */
    private Duration commandTimeout;

    /**
     * TCP 建连超时时间（默认 2s）。
     */
    private Duration connectTimeout = RedisWakeupConfig.DEFAULT_CONNECT_TIMEOUT;

    /**
     * 启动期或断连重订阅失败的初始退避间隔（默认 1s）。
     */
    private Duration initialReconnectBackoff = RedisWakeupConfig.DEFAULT_INITIAL_RECONNECT_BACKOFF;

    /**
     * 退避重连最大间隔上限（默认 30s）。
     */
    private Duration maxReconnectBackoff = RedisWakeupConfig.DEFAULT_MAX_RECONNECT_BACKOFF;

    /**
     * Redis 故障降级期间的限频 WARN 告警间隔（默认 30s，设为 {@code 0s} 表示不限频）。
     */
    private Duration errorLogInterval = RedisWakeupConfig.DEFAULT_ERROR_LOG_INTERVAL;

    /**
     * 优雅关闭 Lettuce 客户端的静默期（默认 100ms）。
     */
    private Duration shutdownQuietPeriod = RedisWakeupConfig.DEFAULT_SHUTDOWN_QUIET_PERIOD;

    /**
     * 优雅关闭 Lettuce 客户端的总超时时间（默认 2s）。
     */
    private Duration shutdownTimeout = RedisWakeupConfig.DEFAULT_SHUTDOWN_TIMEOUT;

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public boolean isReuseHostConnection() {
        return reuseHostConnection;
    }

    public void setReuseHostConnection(boolean reuseHostConnection) {
        this.reuseHostConnection = reuseHostConnection;
    }

    public String getChannelPrefix() {
        return channelPrefix;
    }

    public void setChannelPrefix(String channelPrefix) {
        this.channelPrefix = channelPrefix;
    }

    public boolean isShardedPubSub() {
        return shardedPubSub;
    }

    public void setShardedPubSub(boolean shardedPubSub) {
        this.shardedPubSub = shardedPubSub;
    }

    public RedisWakeupConfig.TopologyMode getMode() {
        return mode;
    }

    public void setMode(RedisWakeupConfig.TopologyMode mode) {
        this.mode = mode;
    }

    public String getUri() {
        return uri;
    }

    public void setUri(String uri) {
        this.uri = uri;
    }

    public List<String> getNodes() {
        return nodes;
    }

    public void setNodes(List<String> nodes) {
        this.nodes = nodes == null ? new ArrayList<>() : new ArrayList<>(nodes);
    }

    public String getSentinelMaster() {
        return sentinelMaster;
    }

    public void setSentinelMaster(String sentinelMaster) {
        this.sentinelMaster = sentinelMaster;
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

    public String getSentinelUsername() {
        return sentinelUsername;
    }

    public void setSentinelUsername(String sentinelUsername) {
        this.sentinelUsername = sentinelUsername;
    }

    public String getSentinelPassword() {
        return sentinelPassword;
    }

    public void setSentinelPassword(String sentinelPassword) {
        this.sentinelPassword = sentinelPassword;
    }

    public Integer getDatabase() {
        return database;
    }

    public void setDatabase(Integer database) {
        this.database = database;
    }

    public Boolean getSsl() {
        return ssl;
    }

    public void setSsl(Boolean ssl) {
        this.ssl = ssl;
    }

    public Boolean getVerifyPeer() {
        return verifyPeer;
    }

    public void setVerifyPeer(Boolean verifyPeer) {
        this.verifyPeer = verifyPeer;
    }

    public Duration getCommandTimeout() {
        return commandTimeout == null ? RedisWakeupConfig.DEFAULT_COMMAND_TIMEOUT : commandTimeout;
    }

    public void setCommandTimeout(Duration commandTimeout) {
        this.commandTimeout = commandTimeout;
    }

    public Duration getConnectTimeout() {
        return connectTimeout;
    }

    public void setConnectTimeout(Duration connectTimeout) {
        this.connectTimeout = connectTimeout;
    }

    public Duration getInitialReconnectBackoff() {
        return initialReconnectBackoff;
    }

    public void setInitialReconnectBackoff(Duration initialReconnectBackoff) {
        this.initialReconnectBackoff = initialReconnectBackoff;
    }

    public Duration getMaxReconnectBackoff() {
        return maxReconnectBackoff;
    }

    public void setMaxReconnectBackoff(Duration maxReconnectBackoff) {
        this.maxReconnectBackoff = maxReconnectBackoff;
    }

    public Duration getErrorLogInterval() {
        return errorLogInterval;
    }

    public void setErrorLogInterval(Duration errorLogInterval) {
        this.errorLogInterval = errorLogInterval;
    }

    public Duration getShutdownQuietPeriod() {
        return shutdownQuietPeriod;
    }

    public void setShutdownQuietPeriod(Duration shutdownQuietPeriod) {
        this.shutdownQuietPeriod = shutdownQuietPeriod;
    }

    public Duration getShutdownTimeout() {
        return shutdownTimeout;
    }

    public void setShutdownTimeout(Duration shutdownTimeout) {
        this.shutdownTimeout = shutdownTimeout;
    }

    /**
     * 判断用户是否显式配置了独立连接端点（{@code uri} 或 {@code nodes}）。
     */
    public boolean hasExplicitEndpoint() {
        if (uri != null && !uri.isBlank()) {
            return true;
        }
        return nodes != null && nodes.stream().anyMatch(n -> n != null && !n.isBlank());
    }

    /**
     * 基于插件独立属性构建 {@link RedisWakeupConfig}。
     */
    public RedisWakeupConfig toIndependentConfig() {
        RedisWakeupConfig.Builder builder = RedisWakeupConfig.builder()
                .topologyMode(mode)
                .uri(uri)
                .nodes(nodes)
                .sentinelMasterId(sentinelMaster)
                .username(username)
                .password(password)
                .sentinelUsername(sentinelUsername)
                .sentinelPassword(sentinelPassword);
        if (database != null) {
            builder.database(database);
        }
        if (ssl != null) {
            builder.ssl(ssl);
        }
        if (verifyPeer != null) {
            builder.verifyPeer(verifyPeer);
        }
        applyCommonBehavior(builder);
        return builder.build();
    }

    /**
     * 将与连接拓扑无关的插件行为参数（频道前缀、分片模式、超时与退避策略）应用至构造器。
     */
    void applyCommonBehavior(RedisWakeupConfig.Builder builder) {
        builder.channelPrefix(channelPrefix)
                .shardedPubSub(shardedPubSub)
                .connectTimeout(connectTimeout)
                .initialReconnectBackoff(initialReconnectBackoff)
                .maxReconnectBackoff(maxReconnectBackoff)
                .errorLogInterval(errorLogInterval)
                .shutdownQuietPeriod(shutdownQuietPeriod)
                .shutdownTimeout(shutdownTimeout);
        if (commandTimeout != null) {
            builder.commandTimeout(commandTimeout);
        }
    }
}
