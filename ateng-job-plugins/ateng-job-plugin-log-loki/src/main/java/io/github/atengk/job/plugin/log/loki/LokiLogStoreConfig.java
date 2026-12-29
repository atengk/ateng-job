package io.github.atengk.job.plugin.log.loki;

import io.github.atengk.job.core.model.WorkerGroup;
import io.github.atengk.job.core.spi.JobLogStore;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.Objects;

/**
 * Grafana Loki 3.0+ 纯 JDK 零 SDK 日志存储插件不可变配置模型。
 *
 * <p>核心约束：
 * <ol>
 *   <li>Stream Labels 严格限定低基数（{@code service}、{@code tenant_id}、{@code worker_group}），
 *       高基数 {@code execution_id}/{@code attempt}/{@code seq}/{@code level} 一律写入 Loki 3.0+ Structured Metadata；</li>
 *   <li>支持 {@code X-Scope-OrgID} 多租户请求头、{@link AuthMode#BASIC}/{@link AuthMode#BEARER} 鉴权与可选 GZIP 压缩；</li>
 *   <li>全部密码、令牌及带密 URL 在 {@link #toString()}、{@link #sanitizedEndpoint()} 与解析异常中严格脱敏。</li>
 * </ol>
 * </p>
 *
 * @author Ateng
 * @since 2026-12-29
 */
public final class LokiLogStoreConfig {

    // =========================================================================
    // 常量与默认值
    // =========================================================================

    public static final String DEFAULT_ENDPOINT = "http://127.0.0.1:3100";
    public static final String DEFAULT_SERVICE_LABEL = "ateng-job";
    public static final String DEFAULT_WORKER_GROUP = WorkerGroup.DEFAULT_NAME;
    public static final Duration DEFAULT_CONNECT_TIMEOUT = Duration.ofSeconds(5);
    public static final Duration DEFAULT_REQUEST_TIMEOUT = Duration.ofSeconds(10);
    public static final int DEFAULT_MAX_PUSH_RETRIES = 3;
    public static final Duration DEFAULT_RETRY_INITIAL_BACKOFF = Duration.ofMillis(100);
    public static final int DEFAULT_MAX_LINES_PER_EXECUTION = JobLogStore.DEFAULT_MAX_LINES_PER_EXECUTION;
    public static final Duration DEFAULT_QUERY_LOOKBACK = Duration.ofDays(7);
    public static final int DEFAULT_MAX_QUERY_LIMIT = 5000;
    public static final Duration DEFAULT_TAIL_POLL_INTERVAL = Duration.ofMillis(500);
    public static final int DEFAULT_TAIL_BATCH_SIZE = 200;
    public static final Duration DEFAULT_TERMINAL_DRAIN_DELAY = Duration.ofMillis(150);

    private static final int MAX_LABEL_LENGTH = 128;

    /**
     * Loki HTTP/WebSocket 鉴权模式。
     */
    public enum AuthMode {
        /** 无鉴权头（仅限受信任内网或本地开发）。 */
        NONE,
        /** HTTP Basic 鉴权（{@code Authorization: Basic <base64>}）。 */
        BASIC,
        /** HTTP Bearer 令牌鉴权（{@code Authorization: Bearer <token>}）。 */
        BEARER
    }

    // =========================================================================
    // 配置字段
    // =========================================================================

    private final String endpoint;
    private final String scopeOrgId;
    private final AuthMode authMode;
    private final String username;
    private final String password;
    private final String bearerToken;
    private final String serviceLabel;
    private final String defaultWorkerGroup;
    private final boolean gzipEnabled;
    private final boolean websocketTailEnabled;
    private final Duration connectTimeout;
    private final Duration requestTimeout;
    private final int maxPushRetries;
    private final Duration retryInitialBackoff;
    private final int maxLinesPerExecution;
    private final Duration queryLookback;
    private final int maxQueryLimit;
    private final Duration tailPollInterval;
    private final int tailBatchSize;
    private final Duration terminalDrainDelay;

    private LokiLogStoreConfig(Builder builder) {
        this.endpoint = normalizeEndpoint(builder.endpoint);
        this.scopeOrgId = validateOptionalHeaderValue(builder.scopeOrgId, "scopeOrgId");
        this.authMode = Objects.requireNonNull(builder.authMode, "authMode 不能为空");
        this.username = validateOptionalHeaderValue(builder.username, "username");
        this.password = validateOptionalSecretValue(builder.password, "password");
        this.bearerToken = validateOptionalHeaderValue(builder.bearerToken, "bearerToken");
        validateAuth(this.authMode, this.username, this.password, this.bearerToken);

        this.serviceLabel = validateLabelValue(builder.serviceLabel, "serviceLabel");
        this.defaultWorkerGroup = validateLabelValue(builder.defaultWorkerGroup, "defaultWorkerGroup");
        this.gzipEnabled = builder.gzipEnabled;
        this.websocketTailEnabled = builder.websocketTailEnabled;
        this.connectTimeout = requirePositiveDuration(builder.connectTimeout, "connectTimeout");
        this.requestTimeout = requirePositiveDuration(builder.requestTimeout, "requestTimeout");
        if (builder.maxPushRetries < 0 || builder.maxPushRetries > 10) {
            throw new IllegalArgumentException("maxPushRetries 必须在 0..10 范围内: " + builder.maxPushRetries);
        }
        this.maxPushRetries = builder.maxPushRetries;
        this.retryInitialBackoff = requireMinMillisDuration(builder.retryInitialBackoff, 1L, "retryInitialBackoff");
        if (builder.maxLinesPerExecution <= 0) {
            throw new IllegalArgumentException("maxLinesPerExecution 必须大于 0: " + builder.maxLinesPerExecution);
        }
        this.maxLinesPerExecution = builder.maxLinesPerExecution;
        this.queryLookback = requirePositiveDuration(builder.queryLookback, "queryLookback");
        if (builder.maxQueryLimit <= 0 || builder.maxQueryLimit > 50_000) {
            throw new IllegalArgumentException("maxQueryLimit 必须在 1..50000 范围内: " + builder.maxQueryLimit);
        }
        this.maxQueryLimit = builder.maxQueryLimit;
        this.tailPollInterval = requireMinMillisDuration(builder.tailPollInterval, 10L, "tailPollInterval");
        if (builder.tailBatchSize <= 0 || builder.tailBatchSize > 5000) {
            throw new IllegalArgumentException("tailBatchSize 必须在 1..5000 范围内: " + builder.tailBatchSize);
        }
        this.tailBatchSize = builder.tailBatchSize;
        this.terminalDrainDelay = requireNonNegativeDuration(builder.terminalDrainDelay, "terminalDrainDelay");
    }

    /**
     * 创建流式配置构造器。
     */
    public static Builder builder() {
        return new Builder();
    }

    // =========================================================================
    // 只读属性与端点派生方法
    // =========================================================================

    /** 归一化后的 Loki 基础地址（无尾斜杠，如 {@code http://127.0.0.1:3100}）。 */
    public String endpoint() {
        return endpoint;
    }

    /** 可选 Loki 多租户请求头 {@code X-Scope-OrgID} 值，未配置返回 {@code null}。 */
    public String scopeOrgId() {
        return scopeOrgId;
    }

    /** 鉴权模式（{@code NONE}/{@code BASIC}/{@code BEARER}）。 */
    public AuthMode authMode() {
        return authMode;
    }

    /** 低基数 {@code service} Stream Label 值（默认 {@code ateng-job}）。 */
    public String serviceLabel() {
        return serviceLabel;
    }

    /** 无法解析执行元数据时回退使用的低基数 {@code worker_group} 标签值。 */
    public String defaultWorkerGroup() {
        return defaultWorkerGroup;
    }

    /** 推送 {@code /loki/api/v1/push} 时是否启用 GZIP 压缩请求体。 */
    public boolean gzipEnabled() {
        return gzipEnabled;
    }

    /** 实时 {@code tail} 是否优先启用纯 JDK {@code WebSocket} 订阅（失败自动降级短轮询）。 */
    public boolean websocketTailEnabled() {
        return websocketTailEnabled;
    }

    /** HTTP / WebSocket 建连超时。 */
    public Duration connectTimeout() {
        return connectTimeout;
    }

    /** 单次 HTTP Push / QueryRange 请求超时。 */
    public Duration requestTimeout() {
        return requestTimeout;
    }

    /** Push 遇瞬态网络故障、429 或 5xx 时的最大重试次数（不含首次尝试）。 */
    public int maxPushRetries() {
        return maxPushRetries;
    }

    /** Push 指数退避重试初始间隔。 */
    public Duration retryInitialBackoff() {
        return retryInitialBackoff;
    }

    /** 单次 {@code JobExecution} 允许持久化日志行数软上限（默认 50,000）。 */
    public int maxLinesPerExecution() {
        return maxLinesPerExecution;
    }

    /** 无执行创建时间元数据时向后回溯查询的历史时间窗口。 */
    public Duration queryLookback() {
        return queryLookback;
    }

    /** 单次 {@code /loki/api/v1/query_range} 向 Loki 申请的最大条目数上限。 */
    public int maxQueryLimit() {
        return maxQueryLimit;
    }

    /** 终态探测及 WebSocket 降级为短轮询 {@code query_range} 时的轮询间隔。 */
    public Duration tailPollInterval() {
        return tailPollInterval;
    }

    /** 尾随订阅单次回调给监听器的最大批大小。 */
    public int tailBatchSize() {
        return tailBatchSize;
    }

    /** 探测到执行终态后，等待 Loki Ingester 内存索引可见并最终排空尾批日志的宽限时长。 */
    public Duration terminalDrainDelay() {
        return terminalDrainDelay;
    }

    /** 构造 {@code /loki/api/v1/push} 完整 URI。 */
    public URI pushUri() {
        return URI.create(endpoint + "/loki/api/v1/push");
    }

    /** 构造 {@code /loki/api/v1/query_range} 完整 URI（含查询串）。 */
    public URI queryRangeUri(String encodedQueryString) {
        return URI.create(endpoint + "/loki/api/v1/query_range?" + encodedQueryString);
    }

    /** 构造 {@code /loki/api/v1/tail} 完整 WebSocket URI（自动将 {@code http/https} 转换为 {@code ws/wss}）。 */
    public URI tailWebSocketUri(String encodedQueryString) {
        String wsBase;
        if (endpoint.regionMatches(true, 0, "https://", 0, 8)) {
            wsBase = "wss://" + endpoint.substring(8);
        } else if (endpoint.regionMatches(true, 0, "http://", 0, 7)) {
            wsBase = "ws://" + endpoint.substring(7);
        } else {
            throw new IllegalStateException("不支持的 Loki 协议前缀: " + sanitizedEndpoint());
        }
        return URI.create(wsBase + "/loki/api/v1/tail?" + encodedQueryString);
    }

    /**
     * 构造 {@code Authorization} 请求头值；{@link AuthMode#NONE} 返回 {@code null}。
     */
    String authorizationHeaderValue() {
        return switch (authMode) {
            case NONE -> null;
            case BEARER -> "Bearer " + bearerToken;
            case BASIC -> {
                String raw = username + ":" + (password == null ? "" : password);
                yield "Basic " + Base64.getEncoder().encodeToString(raw.getBytes(StandardCharsets.UTF_8));
            }
        };
    }

    /**
     * 返回脱敏后的端点地址，用于日志与异常消息，严禁暴露内嵌凭据。
     */
    public String sanitizedEndpoint() {
        return maskUrl(endpoint);
    }

    @Override
    public String toString() {
        return "LokiLogStoreConfig{"
                + "endpoint='" + sanitizedEndpoint() + '\''
                + ", scopeOrgId='" + (scopeOrgId == null ? "" : scopeOrgId) + '\''
                + ", authMode=" + authMode
                + ", serviceLabel='" + serviceLabel + '\''
                + ", defaultWorkerGroup='" + defaultWorkerGroup + '\''
                + ", gzipEnabled=" + gzipEnabled
                + ", websocketTailEnabled=" + websocketTailEnabled
                + ", connectTimeout=" + connectTimeout
                + ", requestTimeout=" + requestTimeout
                + ", maxPushRetries=" + maxPushRetries
                + ", maxLinesPerExecution=" + maxLinesPerExecution
                + ", tailPollInterval=" + tailPollInterval
                + '}';
    }

    // =========================================================================
    // 校验与脱敏辅助
    // =========================================================================

    private static String normalizeEndpoint(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException("Loki endpoint 不能为空白");
        }
        String trimmed = raw.trim();
        while (trimmed.endsWith("/")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        URI parsed;
        try {
            parsed = URI.create(trimmed);
        } catch (IllegalArgumentException ex) {
            throw new IllegalArgumentException("非法的 Loki endpoint 地址: " + maskUrl(trimmed));
        }
        String scheme = parsed.getScheme();
        if (scheme == null || (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme))) {
            throw new IllegalArgumentException("Loki endpoint 仅支持 http 或 https 协议: " + maskUrl(trimmed));
        }
        if (parsed.getHost() == null || parsed.getHost().isBlank()) {
            throw new IllegalArgumentException("Loki endpoint 缺少有效主机名: " + maskUrl(trimmed));
        }
        if (parsed.getRawUserInfo() != null) {
            throw new IllegalArgumentException("Loki endpoint 禁止内嵌凭据，请改用 authMode=BASIC/BEARER 配置: " + maskUrl(trimmed));
        }
        if (parsed.getRawQuery() != null || parsed.getRawFragment() != null) {
            throw new IllegalArgumentException("Loki endpoint 不能包含查询参数或片段: " + maskUrl(trimmed));
        }
        return trimmed;
    }

    private static void validateAuth(AuthMode mode, String username, String password, String bearerToken) {
        switch (mode) {
            case NONE -> {
                // 无需校验
            }
            case BASIC -> {
                if (username == null) {
                    throw new IllegalArgumentException("BASIC 鉴权模式必须配置 username");
                }
                if (username.indexOf(':') >= 0) {
                    throw new IllegalArgumentException("BASIC 鉴权 username 不能包含冒号 ':'");
                }
                if (password == null) {
                    throw new IllegalArgumentException("BASIC 鉴权模式必须配置 password");
                }
            }
            case BEARER -> {
                if (bearerToken == null) {
                    throw new IllegalArgumentException("BEARER 鉴权模式必须配置 bearerToken");
                }
            }
        }
    }

    private static String validateLabelValue(String value, String name) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(name + " 不能为空白");
        }
        String trimmed = value.trim();
        if (trimmed.length() > MAX_LABEL_LENGTH) {
            throw new IllegalArgumentException(name + " 长度不能超过 " + MAX_LABEL_LENGTH);
        }
        for (int i = 0; i < trimmed.length(); i++) {
            char c = trimmed.charAt(i);
            if (Character.isISOControl(c)) {
                throw new IllegalArgumentException(name + " 禁止包含控制字符");
            }
        }
        return trimmed;
    }

    private static Duration requirePositiveDuration(Duration duration, String name) {
        if (duration == null || duration.isNegative() || duration.isZero()) {
            throw new IllegalArgumentException(name + " 必须为正时长");
        }
        return duration;
    }

    private static Duration requireMinMillisDuration(Duration duration, long minMillis, String name) {
        if (duration == null || duration.toMillis() < minMillis) {
            throw new IllegalArgumentException(name + " 不能小于 " + minMillis + "ms");
        }
        return duration;
    }

    private static Duration requireNonNegativeDuration(Duration duration, String name) {
        if (duration == null || duration.isNegative()) {
            throw new IllegalArgumentException(name + " 不能为负时长");
        }
        return duration;
    }

    private static String validateOptionalHeaderValue(String value, String name) {
        if (value == null || value.isBlank()) {
            return null;
        }
        String trimmed = value.trim();
        for (int i = 0; i < trimmed.length(); i++) {
            if (Character.isISOControl(trimmed.charAt(i))) {
                throw new IllegalArgumentException(name + " 禁止包含控制字符或换行符");
            }
        }
        return trimmed;
    }

    private static String validateOptionalSecretValue(String value, String name) {
        if (value == null || value.isEmpty()) {
            return null;
        }
        for (int i = 0; i < value.length(); i++) {
            if (Character.isISOControl(value.charAt(i))) {
                throw new IllegalArgumentException(name + " 禁止包含控制字符或换行符");
            }
        }
        return value;
    }

    /**
     * 对任意 URL 中的 userinfo 凭据段及查询串/片段执行结构化脱敏（大小写不敏感、兼容含 {@code @} 密码）。
     */
    static String maskUrl(String rawUrl) {
        if (rawUrl == null) {
            return null;
        }
        String sanitized = rawUrl;
        int sep = sanitized.indexOf("://");
        if (sep >= 0) {
            int authorityStart = sep + 3;
            int authorityEnd = sanitized.length();
            for (char stop : new char[]{'/', '?', '#'}) {
                int idx = sanitized.indexOf(stop, authorityStart);
                if (idx >= 0) {
                    authorityEnd = Math.min(authorityEnd, idx);
                }
            }
            int lastAt = sanitized.lastIndexOf('@', authorityEnd - 1);
            if (lastAt >= authorityStart) {
                sanitized = sanitized.substring(0, authorityStart) + "***@" + sanitized.substring(lastAt + 1);
            }
        }
        int queryIdx = sanitized.indexOf('?');
        int fragIdx = sanitized.indexOf('#');
        if (queryIdx >= 0 && (fragIdx < 0 || queryIdx < fragIdx)) {
            return sanitized.substring(0, queryIdx) + "?<redacted>";
        }
        if (fragIdx >= 0) {
            return sanitized.substring(0, fragIdx) + "#<redacted>";
        }
        return sanitized;
    }

    /**
     * 规范化 Loki 低基数标签值，防止空值或控制字符污染查询。
     */
    static String sanitizeRuntimeLabelValue(String raw, String fallback) {
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        String trimmed = raw.trim();
        StringBuilder clean = new StringBuilder(trimmed.length());
        for (int i = 0; i < trimmed.length(); i++) {
            char c = trimmed.charAt(i);
            if (!Character.isISOControl(c)) {
                clean.append(c);
            }
        }
        String result = clean.toString().trim();
        return result.isEmpty() ? fallback : result;
    }

    // =========================================================================
    // 链式构造器
    // =========================================================================

    /**
     * {@link LokiLogStoreConfig} 链式构造器。
     */
    public static final class Builder {

        private String endpoint = DEFAULT_ENDPOINT;
        private String scopeOrgId;
        private AuthMode authMode = AuthMode.NONE;
        private String username;
        private String password;
        private String bearerToken;
        private String serviceLabel = DEFAULT_SERVICE_LABEL;
        private String defaultWorkerGroup = DEFAULT_WORKER_GROUP;
        private boolean gzipEnabled = true;
        private boolean websocketTailEnabled = true;
        private Duration connectTimeout = DEFAULT_CONNECT_TIMEOUT;
        private Duration requestTimeout = DEFAULT_REQUEST_TIMEOUT;
        private int maxPushRetries = DEFAULT_MAX_PUSH_RETRIES;
        private Duration retryInitialBackoff = DEFAULT_RETRY_INITIAL_BACKOFF;
        private int maxLinesPerExecution = DEFAULT_MAX_LINES_PER_EXECUTION;
        private Duration queryLookback = DEFAULT_QUERY_LOOKBACK;
        private int maxQueryLimit = DEFAULT_MAX_QUERY_LIMIT;
        private Duration tailPollInterval = DEFAULT_TAIL_POLL_INTERVAL;
        private int tailBatchSize = DEFAULT_TAIL_BATCH_SIZE;
        private Duration terminalDrainDelay = DEFAULT_TERMINAL_DRAIN_DELAY;

        private Builder() {
        }

        /** 设置 Loki 服务根地址（如 {@code http://loki.monitoring.svc:3100}）。 */
        public Builder endpoint(String endpoint) {
            this.endpoint = endpoint;
            return this;
        }

        /** 设置 Loki 多租户请求头 {@code X-Scope-OrgID}（可选）。 */
        public Builder scopeOrgId(String scopeOrgId) {
            this.scopeOrgId = scopeOrgId;
            return this;
        }

        /** 设置鉴权模式。 */
        public Builder authMode(AuthMode authMode) {
            this.authMode = authMode;
            return this;
        }

        /** 快捷配置 HTTP Basic 鉴权。 */
        public Builder basicAuth(String username, String password) {
            this.authMode = AuthMode.BASIC;
            this.username = username;
            this.password = password;
            return this;
        }

        /** 快捷配置 HTTP Bearer 令牌鉴权。 */
        public Builder bearerAuth(String bearerToken) {
            this.authMode = AuthMode.BEARER;
            this.bearerToken = bearerToken;
            return this;
        }

        /** 设置 Basic 用户名。 */
        public Builder username(String username) {
            this.username = username;
            return this;
        }

        /** 设置 Basic 密码。 */
        public Builder password(String password) {
            this.password = password;
            return this;
        }

        /** 设置 Bearer 令牌。 */
        public Builder bearerToken(String bearerToken) {
            this.bearerToken = bearerToken;
            return this;
        }

        /** 设置低基数 {@code service} Stream Label 值。 */
        public Builder serviceLabel(String serviceLabel) {
            this.serviceLabel = serviceLabel;
            return this;
        }

        /** 设置兜底 {@code worker_group} Stream Label 值。 */
        public Builder defaultWorkerGroup(String defaultWorkerGroup) {
            this.defaultWorkerGroup = defaultWorkerGroup;
            return this;
        }

        /** 设置 Push 请求体是否启用 GZIP 压缩（默认开启）。 */
        public Builder gzipEnabled(boolean gzipEnabled) {
            this.gzipEnabled = gzipEnabled;
            return this;
        }

        /** 设置实时尾随订阅是否优先使用 WebSocket（默认开启，失败自动降级短轮询）。 */
        public Builder websocketTailEnabled(boolean websocketTailEnabled) {
            this.websocketTailEnabled = websocketTailEnabled;
            return this;
        }

        /** 设置建连超时。 */
        public Builder connectTimeout(Duration connectTimeout) {
            this.connectTimeout = connectTimeout;
            return this;
        }

        /** 设置单次 HTTP 请求超时。 */
        public Builder requestTimeout(Duration requestTimeout) {
            this.requestTimeout = requestTimeout;
            return this;
        }

        /** 设置 Push 瞬态异常最大重试次数（0..10）。 */
        public Builder maxPushRetries(int maxPushRetries) {
            this.maxPushRetries = maxPushRetries;
            return this;
        }

        /** 设置 Push 重试初始指数退避时长。 */
        public Builder retryInitialBackoff(Duration retryInitialBackoff) {
            this.retryInitialBackoff = retryInitialBackoff;
            return this;
        }

        /** 设置单次执行日志行数软上限（默认 50,000）。 */
        public Builder maxLinesPerExecution(int maxLinesPerExecution) {
            this.maxLinesPerExecution = maxLinesPerExecution;
            return this;
        }

        /** 设置无创建时间元数据时历史回溯查询窗口。 */
        public Builder queryLookback(Duration queryLookback) {
            this.queryLookback = queryLookback;
            return this;
        }

        /** 设置单次 {@code query_range} 条数上限（默认 5000）。 */
        public Builder maxQueryLimit(int maxQueryLimit) {
            this.maxQueryLimit = maxQueryLimit;
            return this;
        }

        /** 设置尾随终态探测与降级短轮询间隔。 */
        public Builder tailPollInterval(Duration tailPollInterval) {
            this.tailPollInterval = tailPollInterval;
            return this;
        }

        /** 设置尾随单批回调条目数上限。 */
        public Builder tailBatchSize(int tailBatchSize) {
            this.tailBatchSize = tailBatchSize;
            return this;
        }

        /** 设置终态后等待 Loki 索引可见的排空宽限时长。 */
        public Builder terminalDrainDelay(Duration terminalDrainDelay) {
            this.terminalDrainDelay = terminalDrainDelay;
            return this;
        }

        /** 校验并构造不可变 {@link LokiLogStoreConfig} 实例。 */
        public LokiLogStoreConfig build() {
            return new LokiLogStoreConfig(this);
        }
    }
}
