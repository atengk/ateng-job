package io.github.atengk.job.plugin.wakeup.redis;

import io.lettuce.core.RedisCredentials;
import io.lettuce.core.RedisCredentialsProvider;
import io.lettuce.core.RedisURI;
import io.lettuce.core.SslVerifyMode;
import io.lettuce.core.StaticCredentialsProvider;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;

/**
 * Redis 无状态 Pub/Sub 唤醒插件不可变配置模型。
 *
 * <p>主流程与不变量：
 * <ol>
 *   <li>支持单机/主从（{@link TopologyMode#STANDALONE}）、哨兵（{@link TopologyMode#SENTINEL}）与集群
 *       （{@link TopologyMode#CLUSTER}）三种拓扑；</li>
 *   <li>支持自定义频道前缀与 Redis 7+ 分片广播（{@code SPUBLISH}/{@code SSUBSCRIBE}）开关；</li>
 *   <li>构造期即完成全部 URI 与节点地址校验，解析异常及 {@link #toString()}/{@link #sanitizedEndpointSummary()}
 *       严格脱敏所有凭据，严禁泄漏明文密码。</li>
 * </ol>
 * </p>
 *
 * @author Ateng
 * @since 2026-12-29
 */
public final class RedisWakeupConfig {

    // =========================================================================
    // 常量与默认值
    // =========================================================================

    public static final String DEFAULT_CHANNEL_PREFIX = "ateng:job:wakeup:";
    public static final String DEFAULT_URI = "redis://127.0.0.1:6379";
    public static final Duration DEFAULT_COMMAND_TIMEOUT = Duration.ofSeconds(2);
    public static final Duration DEFAULT_CONNECT_TIMEOUT = Duration.ofSeconds(2);
    public static final Duration DEFAULT_INITIAL_RECONNECT_BACKOFF = Duration.ofSeconds(1);
    public static final Duration DEFAULT_MAX_RECONNECT_BACKOFF = Duration.ofSeconds(30);
    public static final Duration DEFAULT_ERROR_LOG_INTERVAL = Duration.ofSeconds(30);
    public static final Duration DEFAULT_SHUTDOWN_QUIET_PERIOD = Duration.ofMillis(100);
    public static final Duration DEFAULT_SHUTDOWN_TIMEOUT = Duration.ofSeconds(2);

    private static final int MAX_CHANNEL_PREFIX_LENGTH = 128;

    /**
     * Redis 部署拓扑模式。
     */
    public enum TopologyMode {
        /** 单机或主从直连模式。 */
        STANDALONE,
        /** Redis Sentinel 高可用哨兵模式。 */
        SENTINEL,
        /** Redis Cluster 分片集群模式。 */
        CLUSTER
    }

    // =========================================================================
    // 配置字段
    // =========================================================================

    private final TopologyMode topologyMode;
    private final String uri;
    private final List<String> nodes;
    private final String sentinelMasterId;
    private final String username;
    private final String password;
    private final String sentinelUsername;
    private final String sentinelPassword;
    private final int database;
    private final boolean databaseExplicit;
    private final boolean ssl;
    private final boolean sslExplicit;
    private final boolean startTls;
    private final boolean startTlsExplicit;
    private final SslVerifyMode sslVerifyMode;
    private final boolean sslVerifyModeExplicit;
    private final String channelPrefix;
    private final boolean shardedPubSub;
    private final Duration commandTimeout;
    private final boolean commandTimeoutExplicit;
    private final Duration connectTimeout;
    private final Duration initialReconnectBackoff;
    private final Duration maxReconnectBackoff;
    private final Duration errorLogInterval;
    private final Duration shutdownQuietPeriod;
    private final Duration shutdownTimeout;

    private RedisWakeupConfig(Builder builder) {
        this.topologyMode = Objects.requireNonNull(builder.topologyMode, "topologyMode 不能为空");
        this.uri = normalizeNullable(builder.uri);
        this.nodes = Collections.unmodifiableList(sanitizeNodes(builder.nodes));
        this.sentinelMasterId = normalizeNullable(builder.sentinelMasterId);
        this.username = normalizeNullable(builder.username);
        this.password = builder.password == null || builder.password.isEmpty() ? null : builder.password;
        this.sentinelUsername = normalizeNullable(builder.sentinelUsername);
        this.sentinelPassword = builder.sentinelPassword == null || builder.sentinelPassword.isEmpty()
                ? null : builder.sentinelPassword;
        if (builder.database < 0) {
            throw new IllegalArgumentException("database 不能为负数: " + builder.database);
        }
        this.database = builder.database;
        this.databaseExplicit = builder.databaseExplicit;
        this.ssl = builder.ssl;
        this.sslExplicit = builder.sslExplicit;
        this.startTls = builder.startTls;
        this.startTlsExplicit = builder.startTlsExplicit;
        this.sslVerifyMode = Objects.requireNonNull(builder.sslVerifyMode, "sslVerifyMode 不能为空");
        this.sslVerifyModeExplicit = builder.sslVerifyModeExplicit;
        this.channelPrefix = validateChannelPrefix(builder.channelPrefix);
        this.shardedPubSub = builder.shardedPubSub;
        this.commandTimeout = requirePositiveDuration(builder.commandTimeout, "commandTimeout");
        this.commandTimeoutExplicit = builder.commandTimeoutExplicit;
        this.connectTimeout = requirePositiveDuration(builder.connectTimeout, "connectTimeout");
        this.initialReconnectBackoff = requirePositiveDuration(
                builder.initialReconnectBackoff, "initialReconnectBackoff");
        this.maxReconnectBackoff = requirePositiveDuration(builder.maxReconnectBackoff, "maxReconnectBackoff");
        if (this.maxReconnectBackoff.compareTo(this.initialReconnectBackoff) < 0) {
            throw new IllegalArgumentException("maxReconnectBackoff 必须大于或等于 initialReconnectBackoff");
        }
        this.errorLogInterval = requireNonNegativeDuration(builder.errorLogInterval, "errorLogInterval");
        this.shutdownQuietPeriod = requireNonNegativeDuration(builder.shutdownQuietPeriod, "shutdownQuietPeriod");
        this.shutdownTimeout = requirePositiveDuration(builder.shutdownTimeout, "shutdownTimeout");

        // 构造即校验全部拓扑与 URI 合法性，防止非法配置延迟到运行期暴露
        toRedisUris();
    }

    /**
     * 创建流式配置构造器。
     */
    public static Builder builder() {
        return new Builder();
    }

    // =========================================================================
    // 只读属性访问器
    // =========================================================================

    /** Redis 拓扑模式。 */
    public TopologyMode topologyMode() {
        return topologyMode;
    }

    /** 独立连接 URI，未配置时返回 {@code null}。 */
    public String uri() {
        return uri;
    }

    /** 节点地址列表（不可变），用于 Sentinel 或 Cluster 种子节点。 */
    public List<String> nodes() {
        return nodes;
    }

    /** Sentinel 主节点名称，非哨兵模式可为 {@code null}。 */
    public String sentinelMasterId() {
        return sentinelMasterId;
    }

    /** 数据节点 ACL 用户名，未设置返回 {@code null}。 */
    public String username() {
        return username;
    }

    /** 数据节点密码，未设置返回 {@code null}。 */
    public String password() {
        return password;
    }

    /** 哨兵节点独立认证用户名，未设置返回 {@code null}。 */
    public String sentinelUsername() {
        return sentinelUsername;
    }

    /** 哨兵节点独立认证密码，未设置返回 {@code null}。 */
    public String sentinelPassword() {
        return sentinelPassword;
    }

    /** 逻辑库编号（默认 0，Cluster 模式忽略）。 */
    public int database() {
        return database;
    }

    /** 是否启用 TLS/SSL。 */
    public boolean ssl() {
        return ssl;
    }

    /** 是否启用 STARTTLS 握手升级。 */
    public boolean startTls() {
        return startTls;
    }

    /** TLS 证书校验模式（默认 {@link SslVerifyMode#FULL}）。 */
    public SslVerifyMode sslVerifyMode() {
        return sslVerifyMode;
    }

    /** 是否校验证书（非 {@link SslVerifyMode#NONE} 时为 {@code true}）。 */
    public boolean verifyPeer() {
        return sslVerifyMode != SslVerifyMode.NONE;
    }

    /** 无状态 Pub/Sub 频道前缀（默认 {@code ateng:job:wakeup:}）。 */
    public String channelPrefix() {
        return channelPrefix;
    }

    /** 是否启用 Redis 7.0+ 分片广播（{@code SPUBLISH}/{@code SSUBSCRIBE}）。 */
    public boolean shardedPubSub() {
        return shardedPubSub;
    }

    /** 单条 Redis 命令超时时长。 */
    public Duration commandTimeout() {
        return commandTimeout;
    }

    /** TCP 建连超时时长。 */
    public Duration connectTimeout() {
        return connectTimeout;
    }

    /** 初始重连退避间隔。 */
    public Duration initialReconnectBackoff() {
        return initialReconnectBackoff;
    }

    /** 最大重连退避间隔上限。 */
    public Duration maxReconnectBackoff() {
        return maxReconnectBackoff;
    }

    /** 故障降级期同类告警限频窗口（{@link Duration#ZERO} 表示不限频）。 */
    public Duration errorLogInterval() {
        return errorLogInterval;
    }

    /** 客户端关闭静默期。 */
    public Duration shutdownQuietPeriod() {
        return shutdownQuietPeriod;
    }

    /** 客户端关闭总超时。 */
    public Duration shutdownTimeout() {
        return shutdownTimeout;
    }

    // =========================================================================
    // 频道编解码与 Lettuce URI 构造
    // =========================================================================

    /**
     * 拼装指定 {@code WorkerGroup} 对应的无状态 Redis Pub/Sub 频道名。
     */
    public String channelFor(String workerGroup) {
        if (workerGroup == null || workerGroup.isBlank()) {
            throw new IllegalArgumentException("workerGroup 不能为空白");
        }
        return channelPrefix + workerGroup.trim();
    }

    /**
     * 从收到的 Redis Pub/Sub 频道名中反向解析 {@code WorkerGroup}；前缀不匹配时返回空。
     */
    public Optional<String> extractWorkerGroup(String channel) {
        if (channel == null || !channel.startsWith(channelPrefix)) {
            return Optional.empty();
        }
        String group = channel.substring(channelPrefix.length());
        return group.isBlank() ? Optional.empty() : Optional.of(group);
    }

    /**
     * 按当前拓扑模式构造 Lettuce {@link RedisURI} 列表。
     *
     * <p>{@link TopologyMode#STANDALONE} 与 {@link TopologyMode#SENTINEL} 返回单元素列表；
     * {@link TopologyMode#CLUSTER} 返回全部种子节点 URI 列表。</p>
     */
    public List<RedisURI> toRedisUris() {
        return switch (topologyMode) {
            case STANDALONE -> List.of(buildStandaloneUri());
            case SENTINEL -> List.of(buildSentinelUri());
            case CLUSTER -> buildClusterUris();
        };
    }

    private RedisURI buildStandaloneUri() {
        if (uri != null) {
            RedisURI parsed = parseRedisUriSafely(uri);
            applyCommonOverrides(parsed, true);
            // 兼容用户在默认 STANDALONE 模式下直接填 redis-sentinel:// URI
            applySentinelOverrides(parsed);
            return parsed;
        }
        HostPort hp = nodes.isEmpty()
                ? new HostPort("127.0.0.1", RedisURI.DEFAULT_REDIS_PORT)
                : parseHostPort(nodes.get(0), RedisURI.DEFAULT_REDIS_PORT);
        RedisURI.Builder builder = RedisURI.Builder.redis(hp.host(), hp.port())
                .withDatabase(database)
                .withTimeout(commandTimeout);
        applyTls(builder);
        applyAuth(builder, username, password);
        return builder.build();
    }

    private RedisURI buildSentinelUri() {
        if (uri != null && isSentinelScheme(uri)) {
            RedisURI parsed = parseRedisUriSafely(uri);
            applyCommonOverrides(parsed, true);
            applySentinelOverrides(parsed);
            return parsed;
        }
        if (sentinelMasterId == null) {
            throw new IllegalArgumentException("SENTINEL 模式必须配置 sentinelMasterId");
        }
        if (nodes.isEmpty()) {
            throw new IllegalArgumentException("SENTINEL 模式必须配置至少一个哨兵节点（nodes）");
        }
        RedisURI.Builder builder = null;
        for (String node : nodes) {
            HostPort hp = parseHostPort(node, RedisURI.DEFAULT_SENTINEL_PORT);
            if (builder == null) {
                builder = RedisURI.Builder.sentinel(hp.host(), hp.port(), sentinelMasterId);
            } else {
                builder.withSentinel(hp.host(), hp.port());
            }
        }
        builder.withDatabase(database).withTimeout(commandTimeout);
        applyTls(builder);
        applyAuth(builder, username, password);
        RedisURI result = builder.build();
        applySentinelOverrides(result);
        return result;
    }

    private List<RedisURI> buildClusterUris() {
        if (nodes.isEmpty()) {
            if (uri != null) {
                RedisURI parsed = parseRedisUriSafely(uri);
                applyCommonOverrides(parsed, false);
                return List.of(parsed);
            }
            throw new IllegalArgumentException("CLUSTER 模式必须配置至少一个集群种子节点（nodes）或 uri");
        }
        List<RedisURI> result = new ArrayList<>(nodes.size());
        for (String node : nodes) {
            HostPort hp = parseHostPort(node, RedisURI.DEFAULT_REDIS_PORT);
            RedisURI.Builder builder = RedisURI.Builder.redis(hp.host(), hp.port())
                    .withTimeout(commandTimeout);
            applyTls(builder);
            applyAuth(builder, username, password);
            result.add(builder.build());
        }
        return Collections.unmodifiableList(result);
    }

    private void applyTls(RedisURI.Builder builder) {
        if (ssl) {
            builder.withSsl(true);
            builder.withVerifyPeer(sslVerifyMode);
            if (startTls) {
                builder.withStartTls(true);
            }
        }
    }

    private void applyCommonOverrides(RedisURI target, boolean applyDatabase) {
        // 仅当调用方显式指定 commandTimeout 时才覆盖 URI 自带的 ?timeout= 参数
        if (commandTimeoutExplicit) {
            target.setTimeout(commandTimeout);
        }
        if (applyDatabase && databaseExplicit) {
            target.setDatabase(database);
        }
        if (sslExplicit) {
            target.setSsl(ssl);
        }
        if (startTlsExplicit) {
            target.setStartTls(startTls);
        }
        if (sslVerifyModeExplicit) {
            target.setVerifyPeer(sslVerifyMode);
        }
        if (username != null || password != null) {
            mergeCredentials(target, username, password);
        }
    }

    private void applySentinelOverrides(RedisURI target) {
        if (target.getSentinels().isEmpty()) {
            return;
        }
        if (sentinelMasterId != null
                && (target.getSentinelMasterId() == null || target.getSentinelMasterId().isBlank())) {
            target.setSentinelMasterId(sentinelMasterId);
        }
        if (sentinelUsername != null || sentinelPassword != null) {
            for (RedisURI sentinel : target.getSentinels()) {
                mergeCredentials(sentinel, sentinelUsername, sentinelPassword);
            }
        }
    }

    /**
     * 合并覆盖单侧或双侧认证凭据，避免仅覆写密码时意外清空 URI 原有用户名，且无密码时传 {@code null} 而非空串。
     */
    private static void mergeCredentials(RedisURI target, String overrideUser, String overridePass) {
        String existingUser = null;
        char[] existingPass = null;
        RedisCredentialsProvider provider = target.getCredentialsProvider();
        if (provider instanceof RedisCredentialsProvider.ImmediateRedisCredentialsProvider immediate) {
            RedisCredentials existing = immediate.resolveCredentialsNow();
            if (existing != null) {
                existingUser = existing.hasUsername() ? existing.getUsername() : null;
                existingPass = existing.hasPassword() ? existing.getPassword() : null;
            }
        }
        String finalUser = overrideUser != null ? overrideUser : existingUser;
        char[] finalPass = overridePass != null ? overridePass.toCharArray() : existingPass;
        target.setCredentialsProvider(new StaticCredentialsProvider(finalUser, finalPass));
    }

    private static void applyAuth(RedisURI.Builder builder, String user, String pass) {
        if (user != null || pass != null) {
            char[] passChars = pass == null ? null : pass.toCharArray();
            builder.withAuthentication(new StaticCredentialsProvider(user, passChars));
        }
    }

    private static boolean isSentinelScheme(String rawUri) {
        String lower = rawUri.toLowerCase(Locale.ROOT);
        return lower.startsWith("redis-sentinel://") || lower.startsWith("rediss-sentinel://");
    }

    private static RedisURI parseRedisUriSafely(String rawUri) {
        try {
            RedisURI parsed = RedisURI.create(rawUri);
            if ((parsed.getHost() == null || parsed.getHost().isBlank())
                    && parsed.getSentinels().isEmpty()
                    && (parsed.getSocket() == null || parsed.getSocket().isBlank())) {
                throw new IllegalArgumentException("Redis URI 缺少合法主机名");
            }
            return parsed;
        } catch (IllegalArgumentException ex) {
            throw new IllegalArgumentException("非法的 Redis URI 配置: " + maskUri(rawUri));
        }
    }

    // =========================================================================
    // 地址解析、校验与凭据脱敏
    // =========================================================================

    /**
     * 解析 {@code host:port}、IPv6 {@code [::1]:6379} 或纯 {@code host} 地址（拒绝误带 URI Scheme）。
     */
    static HostPort parseHostPort(String raw, int defaultPort) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException("Redis 节点地址不能为空白");
        }
        String value = raw.trim();
        if (value.contains("://") || value.indexOf('/') >= 0) {
            throw new IllegalArgumentException("nodes 仅接受 host:port 格式，请使用 uri 配置完整连接串: " + maskUri(value));
        }
        String host;
        int port = defaultPort;
        if (value.startsWith("[")) {
            int closing = value.indexOf(']');
            if (closing <= 1) {
                throw new IllegalArgumentException("非法的 IPv6 Redis 节点地址: " + raw);
            }
            host = value.substring(1, closing);
            if (closing + 1 < value.length()) {
                if (value.charAt(closing + 1) != ':') {
                    throw new IllegalArgumentException("非法的 IPv6 Redis 节点地址: " + raw);
                }
                port = parsePort(value.substring(closing + 2), raw);
            }
        } else {
            int colon = value.lastIndexOf(':');
            if (colon > 0) {
                host = value.substring(0, colon);
                port = parsePort(value.substring(colon + 1), raw);
            } else {
                host = value;
            }
        }
        if (host.isBlank()) {
            throw new IllegalArgumentException("Redis 节点主机名不能为空: " + raw);
        }
        return new HostPort(host, port);
    }

    private static int parsePort(String portText, String raw) {
        try {
            int port = Integer.parseInt(portText);
            if (port < 1 || port > 65535) {
                throw new IllegalArgumentException("Redis 端口超出有效范围 1..65535: " + raw);
            }
            return port;
        } catch (NumberFormatException ex) {
            throw new IllegalArgumentException("Redis 端口格式非法: " + raw, ex);
        }
    }

    private static List<String> sanitizeNodes(List<String> input) {
        if (input == null || input.isEmpty()) {
            return List.of();
        }
        List<String> cleaned = new ArrayList<>(input.size());
        for (String item : input) {
            if (item != null && !item.isBlank()) {
                cleaned.add(item.trim());
            }
        }
        return cleaned;
    }

    private static String validateChannelPrefix(String prefix) {
        if (prefix == null || prefix.isBlank()) {
            throw new IllegalArgumentException("channelPrefix 不能为空白");
        }
        if (prefix.length() > MAX_CHANNEL_PREFIX_LENGTH) {
            throw new IllegalArgumentException("channelPrefix 长度不能超过 " + MAX_CHANNEL_PREFIX_LENGTH);
        }
        for (int i = 0; i < prefix.length(); i++) {
            char ch = prefix.charAt(i);
            if (Character.isWhitespace(ch) || Character.isISOControl(ch)) {
                throw new IllegalArgumentException("channelPrefix 禁止包含空白或控制字符: " + prefix);
            }
        }
        return prefix;
    }

    private static Duration requirePositiveDuration(Duration duration, String name) {
        if (duration == null || duration.isNegative() || duration.isZero()) {
            throw new IllegalArgumentException(name + " 必须为正时长");
        }
        return duration;
    }

    private static Duration requireNonNegativeDuration(Duration duration, String name) {
        if (duration == null || duration.isNegative()) {
            throw new IllegalArgumentException(name + " 不能为负时长");
        }
        return duration;
    }

    private static String normalizeNullable(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        return value.trim();
    }

    /**
     * 结构化 URI 凭据脱敏：大小写不敏感匹配任意 {@code <scheme>://}，
     * 将 authority 段中最后一个 {@code @} 之前的 userinfo 整体替换为 {@code ***@}，
     * 完整覆盖大写 scheme、{@code redis-tls://}/{@code redis-socket://} 及含 {@code @} 或特殊字符的密码。
     */
    static String maskUri(String rawUri) {
        if (rawUri == null) {
            return null;
        }
        int schemeSep = rawUri.indexOf("://");
        if (schemeSep < 0) {
            return rawUri;
        }
        int authorityStart = schemeSep + 3;
        int authorityEnd = rawUri.length();
        // 对 redis-socket:// 等路径式 URI，密码后直接跟 @/path；定位首个 ?/# 作为边界并取最后一个 @
        int queryIdx = rawUri.indexOf('?', authorityStart);
        if (queryIdx >= 0) {
            authorityEnd = Math.min(authorityEnd, queryIdx);
        }
        int fragIdx = rawUri.indexOf('#', authorityStart);
        if (fragIdx >= 0) {
            authorityEnd = Math.min(authorityEnd, fragIdx);
        }
        int lastAt = rawUri.lastIndexOf('@', authorityEnd - 1);
        if (lastAt >= authorityStart) {
            return rawUri.substring(0, authorityStart) + "***@" + rawUri.substring(lastAt + 1);
        }
        return rawUri;
    }

    /**
     * 输出用于日志与诊断的脱敏目标摘要（严禁泄漏任何密码）。
     */
    public String sanitizedEndpointSummary() {
        if (uri != null) {
            return topologyMode + "(" + maskUri(uri) + ")";
        }
        if (!nodes.isEmpty()) {
            return topologyMode + "(nodes=" + nodes
                    + (sentinelMasterId != null ? ", master=" + sentinelMasterId : "") + ")";
        }
        return topologyMode + "(" + DEFAULT_URI + ")";
    }

    @Override
    public String toString() {
        return "RedisWakeupConfig{"
                + "topologyMode=" + topologyMode
                + ", endpoint=" + sanitizedEndpointSummary()
                + ", database=" + database
                + ", ssl=" + ssl
                + ", sslVerifyMode=" + sslVerifyMode
                + ", channelPrefix='" + channelPrefix + '\''
                + ", shardedPubSub=" + shardedPubSub
                + ", commandTimeout=" + commandTimeout
                + ", connectTimeout=" + connectTimeout
                + ", initialReconnectBackoff=" + initialReconnectBackoff
                + ", maxReconnectBackoff=" + maxReconnectBackoff
                + ", errorLogInterval=" + errorLogInterval
                + '}';
    }

    record HostPort(String host, int port) {
    }

    // =========================================================================
    // 链式构造器
    // =========================================================================

    /**
     * {@link RedisWakeupConfig} 链式构造器。
     */
    public static final class Builder {

        private TopologyMode topologyMode = TopologyMode.STANDALONE;
        private String uri;
        private List<String> nodes = List.of();
        private String sentinelMasterId;
        private String username;
        private String password;
        private String sentinelUsername;
        private String sentinelPassword;
        private int database = 0;
        private boolean databaseExplicit = false;
        private boolean ssl = false;
        private boolean sslExplicit = false;
        private boolean startTls = false;
        private boolean startTlsExplicit = false;
        private SslVerifyMode sslVerifyMode = SslVerifyMode.FULL;
        private boolean sslVerifyModeExplicit = false;
        private String channelPrefix = DEFAULT_CHANNEL_PREFIX;
        private boolean shardedPubSub = false;
        private Duration commandTimeout = DEFAULT_COMMAND_TIMEOUT;
        private boolean commandTimeoutExplicit = false;
        private Duration connectTimeout = DEFAULT_CONNECT_TIMEOUT;
        private Duration initialReconnectBackoff = DEFAULT_INITIAL_RECONNECT_BACKOFF;
        private Duration maxReconnectBackoff = DEFAULT_MAX_RECONNECT_BACKOFF;
        private Duration errorLogInterval = DEFAULT_ERROR_LOG_INTERVAL;
        private Duration shutdownQuietPeriod = DEFAULT_SHUTDOWN_QUIET_PERIOD;
        private Duration shutdownTimeout = DEFAULT_SHUTDOWN_TIMEOUT;

        private Builder() {
        }

        /** 设置 Redis 拓扑模式。 */
        public Builder topologyMode(TopologyMode topologyMode) {
            this.topologyMode = topologyMode;
            return this;
        }

        /** 设置完整 Redis URI。 */
        public Builder uri(String uri) {
            this.uri = uri;
            return this;
        }

        /** 设置节点列表（{@code host:port}）。 */
        public Builder nodes(List<String> nodes) {
            this.nodes = nodes == null ? List.of() : new ArrayList<>(nodes);
            return this;
        }

        /** 设置 Sentinel 主节点名。 */
        public Builder sentinelMasterId(String sentinelMasterId) {
            this.sentinelMasterId = sentinelMasterId;
            return this;
        }

        /** 设置数据节点 ACL 用户名。 */
        public Builder username(String username) {
            this.username = username;
            return this;
        }

        /** 设置数据节点密码。 */
        public Builder password(String password) {
            this.password = password;
            return this;
        }

        /** 设置哨兵节点独立认证用户名。 */
        public Builder sentinelUsername(String sentinelUsername) {
            this.sentinelUsername = sentinelUsername;
            return this;
        }

        /** 设置哨兵节点独立认证密码。 */
        public Builder sentinelPassword(String sentinelPassword) {
            this.sentinelPassword = sentinelPassword;
            return this;
        }

        /** 设置逻辑数据库编号。 */
        public Builder database(int database) {
            this.database = database;
            this.databaseExplicit = true;
            return this;
        }

        /** 设置是否启用 TLS/SSL。 */
        public Builder ssl(boolean ssl) {
            this.ssl = ssl;
            this.sslExplicit = true;
            return this;
        }

        /** 设置是否启用 STARTTLS。 */
        public Builder startTls(boolean startTls) {
            this.startTls = startTls;
            this.startTlsExplicit = true;
            return this;
        }

        /** 设置 TLS 证书校验开关（{@code true} 对应 {@link SslVerifyMode#FULL}，{@code false} 对应 {@link SslVerifyMode#NONE}）。 */
        public Builder verifyPeer(boolean verifyPeer) {
            return sslVerifyMode(verifyPeer ? SslVerifyMode.FULL : SslVerifyMode.NONE);
        }

        /** 设置精细化 TLS 证书校验模式（支持 {@code FULL}/{@code CA}/{@code NONE}）。 */
        public Builder sslVerifyMode(SslVerifyMode sslVerifyMode) {
            this.sslVerifyMode = Objects.requireNonNull(sslVerifyMode, "sslVerifyMode 不能为空");
            this.sslVerifyModeExplicit = true;
            return this;
        }

        /** 设置频道前缀。 */
        public Builder channelPrefix(String channelPrefix) {
            this.channelPrefix = channelPrefix;
            return this;
        }

        /** 设置是否开启 Redis 7+ 分片广播（{@code SPUBLISH}/{@code SSUBSCRIBE}）。 */
        public Builder shardedPubSub(boolean shardedPubSub) {
            this.shardedPubSub = shardedPubSub;
            return this;
        }

        /** 设置单条命令超时（显式调用时会覆盖 URI 内自带的 {@code timeout} 参数）。 */
        public Builder commandTimeout(Duration commandTimeout) {
            this.commandTimeout = commandTimeout;
            this.commandTimeoutExplicit = true;
            return this;
        }

        /** 设置 TCP 建连超时。 */
        public Builder connectTimeout(Duration connectTimeout) {
            this.connectTimeout = connectTimeout;
            return this;
        }

        /** 设置重连初始退避间隔。 */
        public Builder initialReconnectBackoff(Duration initialReconnectBackoff) {
            this.initialReconnectBackoff = initialReconnectBackoff;
            return this;
        }

        /** 设置重连最大退避间隔。 */
        public Builder maxReconnectBackoff(Duration maxReconnectBackoff) {
            this.maxReconnectBackoff = maxReconnectBackoff;
            return this;
        }

        /** 设置故障降级限频日志窗口。 */
        public Builder errorLogInterval(Duration errorLogInterval) {
            this.errorLogInterval = errorLogInterval;
            return this;
        }

        /** 设置停机静默期。 */
        public Builder shutdownQuietPeriod(Duration shutdownQuietPeriod) {
            this.shutdownQuietPeriod = shutdownQuietPeriod;
            return this;
        }

        /** 设置停机总超时。 */
        public Builder shutdownTimeout(Duration shutdownTimeout) {
            this.shutdownTimeout = shutdownTimeout;
            return this;
        }

        /** 校验并构建不可变 {@link RedisWakeupConfig} 实例。 */
        public RedisWakeupConfig build() {
            return new RedisWakeupConfig(this);
        }
    }
}
