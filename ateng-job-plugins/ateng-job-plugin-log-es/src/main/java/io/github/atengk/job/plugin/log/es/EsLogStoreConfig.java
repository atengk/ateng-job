package io.github.atengk.job.plugin.log.es;

import io.github.atengk.job.core.model.WorkerGroup;
import io.github.atengk.job.core.spi.JobLogStore;

import javax.net.ssl.SSLContext;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collection;
import java.util.List;
import java.util.Objects;
import java.util.regex.Pattern;

/**
 * Elasticsearch 8.x/9.x 与 OpenSearch 2.x/3.x 纯 JDK 17 零 SDK 日志存储插件不可变配置模型。
 *
 * <p>核心约束：</p>
 * <ol>
 *   <li>支持单节点或多节点列表轮询容灾，支持 {@link AuthMode#NONE}、{@link AuthMode#BASIC}、
 *       {@link AuthMode#API_KEY}、{@link AuthMode#BEARER} 鉴权与自定义 TLS {@link SSLContext}；</li>
 *   <li>支持按天（{@link IndexRolloverMode#DAILY}）或静态/别名（{@link IndexRolloverMode#NONE}）索引写入，
 *       并支持可选幂等索引模板初始化（兼容 ES 8/9 与 OpenSearch 2/3 的 {@code PUT /_index_template}）；</li>
 *   <li>内置有界异步 {@code _bulk} 批刷缓冲、单次执行 50,000 行日志软上限裁剪护栏与
 *       {@code search_after} 短轮询实时尾看配置；全部凭据与带密 URL 在日志和 {@link #toString()} 中严格脱敏。</li>
 * </ol>
 *
 * @author Ateng
 * @since 2026-12-31
 */
public final class EsLogStoreConfig {

    // =========================================================================
    // 常量与默认值
    // =========================================================================

    public static final String DEFAULT_ENDPOINT = "http://127.0.0.1:9200";
    public static final String DEFAULT_INDEX_PREFIX = "ateng-job-logs";
    public static final String DEFAULT_WORKER_GROUP = WorkerGroup.DEFAULT_NAME;
    public static final int DEFAULT_NUMBER_OF_SHARDS = 1;
    public static final int DEFAULT_NUMBER_OF_REPLICAS = 0;
    public static final int DEFAULT_QUEUE_CAPACITY = 10_000;
    public static final int DEFAULT_BULK_BATCH_SIZE = 500;
    public static final Duration DEFAULT_BULK_FLUSH_INTERVAL = Duration.ofMillis(500);
    public static final Duration DEFAULT_CONNECT_TIMEOUT = Duration.ofSeconds(5);
    public static final Duration DEFAULT_REQUEST_TIMEOUT = Duration.ofSeconds(10);
    public static final int DEFAULT_MAX_BULK_RETRIES = 3;
    public static final Duration DEFAULT_RETRY_INITIAL_BACKOFF = Duration.ofMillis(100);
    public static final Duration DEFAULT_SHUTDOWN_FLUSH_TIMEOUT = Duration.ofSeconds(5);
    public static final int DEFAULT_MAX_LINES_PER_EXECUTION = JobLogStore.DEFAULT_MAX_LINES_PER_EXECUTION;
    public static final int DEFAULT_MAX_QUERY_BATCH_SIZE = 1_000;
    public static final int DEFAULT_MAX_SEARCH_WINDOW = 10_000;
    public static final Duration DEFAULT_TAIL_POLL_INTERVAL = Duration.ofMillis(300);
    public static final int DEFAULT_TAIL_BATCH_SIZE = 200;
    public static final Duration DEFAULT_TERMINAL_DRAIN_DELAY = Duration.ofMillis(200);

    private static final Pattern INDEX_PREFIX_PATTERN = Pattern.compile("^[a-z0-9][a-z0-9_-]{0,63}$");
    private static final Pattern TEMPLATE_NAME_PATTERN = Pattern.compile("^[a-z0-9][a-z0-9._-]{0,127}$");
    private static final DateTimeFormatter UTC_DAY_FORMATTER =
            DateTimeFormatter.ofPattern("yyyy.MM.dd").withZone(ZoneOffset.UTC);

    /**
     * HTTP 鉴权模式（同时兼容 Elasticsearch 8/9 与 OpenSearch 2/3）。
     */
    public enum AuthMode {
        /** 无认证头（仅限受信任内网或本地开发）。 */
        NONE,
        /** HTTP Basic 鉴权（{@code Authorization: Basic <base64(user:pass)>}）。 */
        BASIC,
        /** Elasticsearch API Key 鉴权（{@code Authorization: ApiKey <encoded>}）。 */
        API_KEY,
        /** HTTP Bearer 令牌鉴权（{@code Authorization: Bearer <token>}）。 */
        BEARER
    }

    /**
     * 日志索引滚动切分策略。
     */
    public enum IndexRolloverMode {
        /** 按日志 UTC 日期每日切分索引（{@code <indexPrefix>-yyyy.MM.dd}），查询走 {@code <indexPrefix>-*}。 */
        DAILY,
        /** 固定写入 {@code <indexPrefix>}（适用于固定静态索引或普通 ILM/ISM 写入别名场景；不直接适配强制 {@code create} + {@code @timestamp} 的原生 Data Stream）。 */
        NONE
    }

    // =========================================================================
    // 配置字段
    // =========================================================================

    private final List<String> endpoints;
    private final AuthMode authMode;
    private final String username;
    private final String password;
    private final String apiKey;
    private final String apiKeyId;
    private final String apiKeySecret;
    private final String bearerToken;
    private final SSLContext sslContext;
    private final String indexPrefix;
    private final IndexRolloverMode indexRolloverMode;
    private final boolean autoCreateTemplate;
    private final String templateName;
    private final int numberOfShards;
    private final int numberOfReplicas;
    private final String defaultWorkerGroup;
    private final boolean gzipEnabled;
    private final boolean refreshOnFlush;
    private final int queueCapacity;
    private final int bulkBatchSize;
    private final Duration bulkFlushInterval;
    private final Duration connectTimeout;
    private final Duration requestTimeout;
    private final int maxBulkRetries;
    private final Duration retryInitialBackoff;
    private final Duration shutdownFlushTimeout;
    private final int maxLinesPerExecution;
    private final int maxQueryBatchSize;
    private final int maxSearchWindow;
    private final Duration tailPollInterval;
    private final int tailBatchSize;
    private final Duration terminalDrainDelay;
    private final boolean virtualThreads;

    private EsLogStoreConfig(Builder builder) {
        this.endpoints = normalizeEndpoints(builder.endpoints);
        this.authMode = Objects.requireNonNull(builder.authMode, "authMode 不能为空");
        this.username = validateOptionalHeaderValue(builder.username, "username");
        this.password = validateOptionalSecretValue(builder.password, "password");
        this.apiKey = validateOptionalHeaderValue(builder.apiKey, "apiKey");
        this.apiKeyId = validateOptionalHeaderValue(builder.apiKeyId, "apiKeyId");
        this.apiKeySecret = validateOptionalSecretValue(builder.apiKeySecret, "apiKeySecret");
        this.bearerToken = validateOptionalHeaderValue(builder.bearerToken, "bearerToken");
        validateAuth(this.authMode, this.username, this.password, this.apiKey,
                this.apiKeyId, this.apiKeySecret, this.bearerToken);

        this.sslContext = builder.sslContext;
        this.indexPrefix = validateIndexPrefix(builder.indexPrefix);
        this.indexRolloverMode = Objects.requireNonNull(builder.indexRolloverMode, "indexRolloverMode 不能为空");
        this.autoCreateTemplate = builder.autoCreateTemplate;
        String rawTemplateName = (builder.templateName == null || builder.templateName.isBlank())
                ? (this.indexPrefix + "-template")
                : builder.templateName.trim();
        if (!TEMPLATE_NAME_PATTERN.matcher(rawTemplateName).matches()) {
            throw new IllegalArgumentException(
                    "templateName 仅允许小写字母、数字、点、下划线或连字符（1..128 位）: " + rawTemplateName);
        }
        this.templateName = rawTemplateName;
        this.numberOfShards = requireRange(builder.numberOfShards, 1, 1024, "numberOfShards");
        this.numberOfReplicas = requireRange(builder.numberOfReplicas, 0, 16, "numberOfReplicas");
        this.defaultWorkerGroup = validateLabel(builder.defaultWorkerGroup, "defaultWorkerGroup");
        this.gzipEnabled = builder.gzipEnabled;
        this.refreshOnFlush = builder.refreshOnFlush;
        this.queueCapacity = requireRange(builder.queueCapacity, 16, 1_000_000, "queueCapacity");
        this.bulkBatchSize = requireRange(builder.bulkBatchSize, 1, 10_000, "bulkBatchSize");
        this.bulkFlushInterval = requireMinMillis(builder.bulkFlushInterval, 10L, "bulkFlushInterval");
        this.connectTimeout = requirePositive(builder.connectTimeout, "connectTimeout");
        this.requestTimeout = requirePositive(builder.requestTimeout, "requestTimeout");
        this.maxBulkRetries = requireRange(builder.maxBulkRetries, 0, 10, "maxBulkRetries");
        this.retryInitialBackoff = requireMinMillis(builder.retryInitialBackoff, 1L, "retryInitialBackoff");
        this.shutdownFlushTimeout = requireMinMillis(builder.shutdownFlushTimeout, 100L, "shutdownFlushTimeout");
        this.maxLinesPerExecution = requireRange(builder.maxLinesPerExecution, 1, 10_000_000, "maxLinesPerExecution");
        this.maxQueryBatchSize = requireRange(builder.maxQueryBatchSize, 1, 10_000, "maxQueryBatchSize");
        this.maxSearchWindow = requireRange(builder.maxSearchWindow, 1, 100_000, "maxSearchWindow");
        this.tailPollInterval = requireMinMillis(builder.tailPollInterval, 10L, "tailPollInterval");
        this.tailBatchSize = requireRange(builder.tailBatchSize, 1, 5_000, "tailBatchSize");
        this.terminalDrainDelay = requireNonNegative(builder.terminalDrainDelay, "terminalDrainDelay");
        this.virtualThreads = builder.virtualThreads;
    }

    public static Builder builder() {
        return new Builder();
    }

    // =========================================================================
    // 只读属性与索引名派生
    // =========================================================================

    /** 归一化后的集群节点根地址列表（无尾斜杠，不可变，至少 1 个节点）。 */
    public List<String> endpoints() {
        return endpoints;
    }

    /** 主节点地址（列表首个元素）。 */
    public String primaryEndpoint() {
        return endpoints.get(0);
    }

    public AuthMode authMode() {
        return authMode;
    }

    public SSLContext sslContext() {
        return sslContext;
    }

    public String indexPrefix() {
        return indexPrefix;
    }

    public IndexRolloverMode indexRolloverMode() {
        return indexRolloverMode;
    }

    public boolean autoCreateTemplate() {
        return autoCreateTemplate;
    }

    public String templateName() {
        return templateName;
    }

    public int numberOfShards() {
        return numberOfShards;
    }

    public int numberOfReplicas() {
        return numberOfReplicas;
    }

    public String defaultWorkerGroup() {
        return defaultWorkerGroup;
    }

    public boolean gzipEnabled() {
        return gzipEnabled;
    }

    public boolean refreshOnFlush() {
        return refreshOnFlush;
    }

    public int queueCapacity() {
        return queueCapacity;
    }

    public int bulkBatchSize() {
        return bulkBatchSize;
    }

    public Duration bulkFlushInterval() {
        return bulkFlushInterval;
    }

    public Duration connectTimeout() {
        return connectTimeout;
    }

    public Duration requestTimeout() {
        return requestTimeout;
    }

    public int maxBulkRetries() {
        return maxBulkRetries;
    }

    public Duration retryInitialBackoff() {
        return retryInitialBackoff;
    }

    public Duration shutdownFlushTimeout() {
        return shutdownFlushTimeout;
    }

    public int maxLinesPerExecution() {
        return maxLinesPerExecution;
    }

    public int maxQueryBatchSize() {
        return maxQueryBatchSize;
    }

    public int maxSearchWindow() {
        return maxSearchWindow;
    }

    public Duration tailPollInterval() {
        return tailPollInterval;
    }

    public int tailBatchSize() {
        return tailBatchSize;
    }

    public Duration terminalDrainDelay() {
        return terminalDrainDelay;
    }

    public boolean virtualThreads() {
        return virtualThreads;
    }

    /**
     * 按日志 UTC 毫秒时间戳解析写入目标索引名。
     */
    public String resolveWriteIndex(long loggedAtMs) {
        if (indexRolloverMode == IndexRolloverMode.NONE) {
            return indexPrefix;
        }
        long safeMs = Math.max(0L, loggedAtMs);
        return indexPrefix + "-" + UTC_DAY_FORMATTER.format(Instant.ofEpochMilli(safeMs));
    }

    /**
     * 返回查询与全文检索使用的目标索引路径模式。
     */
    public String queryIndexPattern() {
        return indexRolloverMode == IndexRolloverMode.DAILY ? (indexPrefix + "-*") : indexPrefix;
    }

    /**
     * 返回模板匹配的索引模式列表。
     */
    public List<String> templateIndexPatterns() {
        return indexRolloverMode == IndexRolloverMode.DAILY
                ? List.of(indexPrefix + "-*")
                : List.of(indexPrefix);
    }

    /**
     * 构造 {@code Authorization} 请求头值；{@link AuthMode#NONE} 返回 {@code null}。
     */
    String authorizationHeaderValue() {
        return switch (authMode) {
            case NONE -> null;
            case BASIC -> {
                String raw = username + ":" + (password == null ? "" : password);
                yield "Basic " + Base64.getEncoder().encodeToString(raw.getBytes(StandardCharsets.UTF_8));
            }
            case API_KEY -> {
                if (apiKey != null) {
                    yield "ApiKey " + apiKey;
                }
                String raw = apiKeyId + ":" + apiKeySecret;
                yield "ApiKey " + Base64.getEncoder().encodeToString(raw.getBytes(StandardCharsets.UTF_8));
            }
            case BEARER -> "Bearer " + bearerToken;
        };
    }

    /**
     * 返回脱敏后的节点列表摘要，严禁暴露凭据或查询参数。
     */
    public String sanitizedEndpointsSummary() {
        List<String> masked = new ArrayList<>(endpoints.size());
        for (String ep : endpoints) {
            masked.add(maskUrl(ep));
        }
        return String.join(",", masked);
    }

    @Override
    public String toString() {
        return "EsLogStoreConfig{"
                + "endpoints=[" + sanitizedEndpointsSummary() + "]"
                + ", authMode=" + authMode
                + ", customTls=" + (sslContext != null)
                + ", indexPrefix='" + indexPrefix + '\''
                + ", indexRolloverMode=" + indexRolloverMode
                + ", autoCreateTemplate=" + autoCreateTemplate
                + ", queueCapacity=" + queueCapacity
                + ", bulkBatchSize=" + bulkBatchSize
                + ", bulkFlushInterval=" + bulkFlushInterval
                + ", gzipEnabled=" + gzipEnabled
                + ", maxLinesPerExecution=" + maxLinesPerExecution
                + '}';
    }

    // =========================================================================
    // 校验与脱敏辅助
    // =========================================================================

    private static List<String> normalizeEndpoints(List<String> rawEndpoints) {
        if (rawEndpoints == null || rawEndpoints.isEmpty()) {
            throw new IllegalArgumentException("Elasticsearch/OpenSearch endpoints 不能为空");
        }
        List<String> normalized = new ArrayList<>(rawEndpoints.size());
        for (String item : rawEndpoints) {
            if (item == null || item.isBlank()) {
                continue;
            }
            for (String segment : item.split(",")) {
                String ep = normalizeSingleEndpoint(segment);
                if (!normalized.contains(ep)) {
                    normalized.add(ep);
                }
            }
        }
        if (normalized.isEmpty()) {
            throw new IllegalArgumentException("Elasticsearch/OpenSearch endpoints 不能为空白");
        }
        return List.copyOf(normalized);
    }

    private static String normalizeSingleEndpoint(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException("Elasticsearch/OpenSearch endpoint 不能为空白");
        }
        String trimmed = raw.trim();
        while (trimmed.endsWith("/")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        URI parsed;
        try {
            parsed = URI.create(trimmed);
        } catch (IllegalArgumentException ex) {
            throw new IllegalArgumentException("非法的 Elasticsearch/OpenSearch endpoint 地址: " + maskUrl(trimmed));
        }
        String scheme = parsed.getScheme();
        if (scheme == null || (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme))) {
            throw new IllegalArgumentException("endpoint 仅支持 http 或 https 协议: " + maskUrl(trimmed));
        }
        if (parsed.getHost() == null || parsed.getHost().isBlank()) {
            throw new IllegalArgumentException("endpoint 缺少有效主机名: " + maskUrl(trimmed));
        }
        if (parsed.getRawUserInfo() != null) {
            throw new IllegalArgumentException(
                    "endpoint 禁止内嵌凭据，请改用 authMode=BASIC/API_KEY/BEARER 配置: " + maskUrl(trimmed));
        }
        if (parsed.getRawQuery() != null || parsed.getRawFragment() != null) {
            throw new IllegalArgumentException("endpoint 不能包含查询参数或片段: " + maskUrl(trimmed));
        }
        return trimmed;
    }

    private static void validateAuth(AuthMode mode,
                                     String username,
                                     String password,
                                     String apiKey,
                                     String apiKeyId,
                                     String apiKeySecret,
                                     String bearerToken) {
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
            case API_KEY -> {
                boolean hasEncoded = apiKey != null;
                boolean hasPair = apiKeyId != null && apiKeySecret != null;
                if (!hasEncoded && !hasPair) {
                    throw new IllegalArgumentException("API_KEY 鉴权模式必须配置 apiKey 或成对配置 apiKeyId/apiKeySecret");
                }
                if (apiKeyId != null && apiKeyId.indexOf(':') >= 0) {
                    throw new IllegalArgumentException("apiKeyId 不能包含冒号 ':'");
                }
            }
            case BEARER -> {
                if (bearerToken == null) {
                    throw new IllegalArgumentException("BEARER 鉴权模式必须配置 bearerToken");
                }
            }
        }
    }

    private static String validateIndexPrefix(String value) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("indexPrefix 不能为空白");
        }
        String trimmed = value.trim();
        if (!INDEX_PREFIX_PATTERN.matcher(trimmed).matches()) {
            throw new IllegalArgumentException(
                    "indexPrefix 仅允许小写字母、数字、下划线或连字符（1..64 位，且以字母或数字开头）: " + trimmed);
        }
        return trimmed;
    }

    private static String validateLabel(String value, String name) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(name + " 不能为空白");
        }
        String trimmed = value.trim();
        if (trimmed.length() > 128) {
            throw new IllegalArgumentException(name + " 长度不能超过 128");
        }
        for (int i = 0; i < trimmed.length(); i++) {
            if (Character.isISOControl(trimmed.charAt(i))) {
                throw new IllegalArgumentException(name + " 禁止包含控制字符");
            }
        }
        return trimmed;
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

    private static int requireRange(int value, int min, int max, String field) {
        if (value < min || value > max) {
            throw new IllegalArgumentException(field + " 必须在 [" + min + ", " + max + "] 范围内，当前值: " + value);
        }
        return value;
    }

    private static Duration requirePositive(Duration duration, String name) {
        if (duration == null || duration.isNegative() || duration.isZero()) {
            throw new IllegalArgumentException(name + " 必须为正时长");
        }
        return duration;
    }

    private static Duration requireMinMillis(Duration duration, long minMs, String name) {
        if (duration == null || duration.toMillis() < minMs) {
            throw new IllegalArgumentException(name + " 不能小于 " + minMs + "ms");
        }
        return duration;
    }

    private static Duration requireNonNegative(Duration duration, String name) {
        if (duration == null || duration.isNegative()) {
            throw new IllegalArgumentException(name + " 不能为负时长");
        }
        return duration;
    }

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

    // =========================================================================
    // 链式构造器
    // =========================================================================

    public static final class Builder {

        private List<String> endpoints = List.of(DEFAULT_ENDPOINT);
        private AuthMode authMode = AuthMode.NONE;
        private String username;
        private String password;
        private String apiKey;
        private String apiKeyId;
        private String apiKeySecret;
        private String bearerToken;
        private SSLContext sslContext;
        private String indexPrefix = DEFAULT_INDEX_PREFIX;
        private IndexRolloverMode indexRolloverMode = IndexRolloverMode.DAILY;
        private boolean autoCreateTemplate = true;
        private String templateName;
        private int numberOfShards = DEFAULT_NUMBER_OF_SHARDS;
        private int numberOfReplicas = DEFAULT_NUMBER_OF_REPLICAS;
        private String defaultWorkerGroup = DEFAULT_WORKER_GROUP;
        private boolean gzipEnabled = true;
        private boolean refreshOnFlush = true;
        private int queueCapacity = DEFAULT_QUEUE_CAPACITY;
        private int bulkBatchSize = DEFAULT_BULK_BATCH_SIZE;
        private Duration bulkFlushInterval = DEFAULT_BULK_FLUSH_INTERVAL;
        private Duration connectTimeout = DEFAULT_CONNECT_TIMEOUT;
        private Duration requestTimeout = DEFAULT_REQUEST_TIMEOUT;
        private int maxBulkRetries = DEFAULT_MAX_BULK_RETRIES;
        private Duration retryInitialBackoff = DEFAULT_RETRY_INITIAL_BACKOFF;
        private Duration shutdownFlushTimeout = DEFAULT_SHUTDOWN_FLUSH_TIMEOUT;
        private int maxLinesPerExecution = DEFAULT_MAX_LINES_PER_EXECUTION;
        private int maxQueryBatchSize = DEFAULT_MAX_QUERY_BATCH_SIZE;
        private int maxSearchWindow = DEFAULT_MAX_SEARCH_WINDOW;
        private Duration tailPollInterval = DEFAULT_TAIL_POLL_INTERVAL;
        private int tailBatchSize = DEFAULT_TAIL_BATCH_SIZE;
        private Duration terminalDrainDelay = DEFAULT_TERMINAL_DRAIN_DELAY;
        private boolean virtualThreads = false;

        private Builder() {
        }

        public Builder endpoint(String endpoint) {
            this.endpoints = endpoint == null ? List.of() : List.of(endpoint);
            return this;
        }

        public Builder endpoints(Collection<String> endpoints) {
            this.endpoints = endpoints == null ? List.of() : new ArrayList<>(endpoints);
            return this;
        }

        public Builder authMode(AuthMode authMode) {
            this.authMode = authMode;
            return this;
        }

        public Builder basicAuth(String username, String password) {
            this.authMode = AuthMode.BASIC;
            this.username = username;
            this.password = password;
            return this;
        }

        public Builder apiKeyAuth(String encodedApiKey) {
            this.authMode = AuthMode.API_KEY;
            this.apiKey = encodedApiKey;
            return this;
        }

        public Builder apiKeyAuth(String apiKeyId, String apiKeySecret) {
            this.authMode = AuthMode.API_KEY;
            this.apiKeyId = apiKeyId;
            this.apiKeySecret = apiKeySecret;
            return this;
        }

        public Builder bearerAuth(String bearerToken) {
            this.authMode = AuthMode.BEARER;
            this.bearerToken = bearerToken;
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

        public Builder apiKey(String apiKey) {
            this.apiKey = apiKey;
            return this;
        }

        public Builder apiKeyId(String apiKeyId) {
            this.apiKeyId = apiKeyId;
            return this;
        }

        public Builder apiKeySecret(String apiKeySecret) {
            this.apiKeySecret = apiKeySecret;
            return this;
        }

        public Builder bearerToken(String bearerToken) {
            this.bearerToken = bearerToken;
            return this;
        }

        public Builder sslContext(SSLContext sslContext) {
            this.sslContext = sslContext;
            return this;
        }

        public Builder indexPrefix(String indexPrefix) {
            this.indexPrefix = indexPrefix;
            return this;
        }

        public Builder indexRolloverMode(IndexRolloverMode indexRolloverMode) {
            this.indexRolloverMode = indexRolloverMode;
            return this;
        }

        public Builder autoCreateTemplate(boolean autoCreateTemplate) {
            this.autoCreateTemplate = autoCreateTemplate;
            return this;
        }

        public Builder templateName(String templateName) {
            this.templateName = templateName;
            return this;
        }

        public Builder numberOfShards(int numberOfShards) {
            this.numberOfShards = numberOfShards;
            return this;
        }

        public Builder numberOfReplicas(int numberOfReplicas) {
            this.numberOfReplicas = numberOfReplicas;
            return this;
        }

        public Builder defaultWorkerGroup(String defaultWorkerGroup) {
            this.defaultWorkerGroup = defaultWorkerGroup;
            return this;
        }

        public Builder gzipEnabled(boolean gzipEnabled) {
            this.gzipEnabled = gzipEnabled;
            return this;
        }

        public Builder refreshOnFlush(boolean refreshOnFlush) {
            this.refreshOnFlush = refreshOnFlush;
            return this;
        }

        public Builder queueCapacity(int queueCapacity) {
            this.queueCapacity = queueCapacity;
            return this;
        }

        public Builder bulkBatchSize(int bulkBatchSize) {
            this.bulkBatchSize = bulkBatchSize;
            return this;
        }

        public Builder bulkFlushInterval(Duration bulkFlushInterval) {
            this.bulkFlushInterval = bulkFlushInterval;
            return this;
        }

        public Builder connectTimeout(Duration connectTimeout) {
            this.connectTimeout = connectTimeout;
            return this;
        }

        public Builder requestTimeout(Duration requestTimeout) {
            this.requestTimeout = requestTimeout;
            return this;
        }

        public Builder maxBulkRetries(int maxBulkRetries) {
            this.maxBulkRetries = maxBulkRetries;
            return this;
        }

        public Builder retryInitialBackoff(Duration retryInitialBackoff) {
            this.retryInitialBackoff = retryInitialBackoff;
            return this;
        }

        public Builder shutdownFlushTimeout(Duration shutdownFlushTimeout) {
            this.shutdownFlushTimeout = shutdownFlushTimeout;
            return this;
        }

        public Builder maxLinesPerExecution(int maxLinesPerExecution) {
            this.maxLinesPerExecution = maxLinesPerExecution;
            return this;
        }

        public Builder maxQueryBatchSize(int maxQueryBatchSize) {
            this.maxQueryBatchSize = maxQueryBatchSize;
            return this;
        }

        public Builder maxSearchWindow(int maxSearchWindow) {
            this.maxSearchWindow = maxSearchWindow;
            return this;
        }

        public Builder tailPollInterval(Duration tailPollInterval) {
            this.tailPollInterval = tailPollInterval;
            return this;
        }

        public Builder tailBatchSize(int tailBatchSize) {
            this.tailBatchSize = tailBatchSize;
            return this;
        }

        public Builder terminalDrainDelay(Duration terminalDrainDelay) {
            this.terminalDrainDelay = terminalDrainDelay;
            return this;
        }

        public Builder virtualThreads(boolean virtualThreads) {
            this.virtualThreads = virtualThreads;
            return this;
        }

        public EsLogStoreConfig build() {
            return new EsLogStoreConfig(this);
        }
    }
}
