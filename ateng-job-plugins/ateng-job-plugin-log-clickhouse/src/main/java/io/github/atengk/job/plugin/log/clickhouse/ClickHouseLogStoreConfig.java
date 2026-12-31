package io.github.atengk.job.plugin.log.clickhouse;

import io.github.atengk.job.core.model.WorkerGroup;
import io.github.atengk.job.core.spi.JobLogStore;

import javax.net.ssl.SSLContext;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collection;
import java.util.List;
import java.util.Objects;
import java.util.regex.Pattern;

/**
 * ClickHouse 纯 JDK 17 零 SDK 日志存储与全文检索插件不可变配置模型。
 *
 * <p>核心约束：</p>
 * <ol>
 *   <li>支持单节点或多节点列表轮询容灾，支持 {@link AuthMode#NONE}、{@link AuthMode#BASIC} 与
 *       {@link AuthMode#CLICKHOUSE_KEY}（{@code X-ClickHouse-User}/{@code X-ClickHouse-Key}）鉴权
 *       及自定义 TLS {@link SSLContext}；</li>
 *   <li>支持启动期可选自动幂等创建按时间与租户分区的 {@code MergeTree} 表（以
 *       {@code (tenant_id, execution_id, attempt, seq)} 排序并带可配置表级 {@code TTL}），
 *       数据库名与表名强制安全标识符白名单校验彻底杜绝 DDL/SQL 注入；</li>
 *   <li>内置有界异步 {@code JSONEachRow} + GZIP 批刷缓冲、单次执行 50,000 行日志软上限裁剪护栏与
 *       原生参数化短轮询 {@code tail} 配置；全部凭据与带密 URL 在日志和 {@link #toString()} 中严格脱敏。</li>
 * </ol>
 *
 * @author Ateng
 * @since 2026-12-31
 */
public final class ClickHouseLogStoreConfig {

    // =========================================================================
    // 常量与默认值
    // =========================================================================

    public static final String DEFAULT_ENDPOINT = "http://127.0.0.1:8123";
    public static final String DEFAULT_DATABASE = "default";
    public static final String DEFAULT_TABLE = "ateng_job_execution_log";
    public static final String DEFAULT_WORKER_GROUP = WorkerGroup.DEFAULT_NAME;
    public static final int DEFAULT_TTL_DAYS = 30;
    public static final int DEFAULT_TENANT_PARTITION_BUCKETS = 16;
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

    private static final Pattern SAFE_IDENTIFIER_PATTERN = Pattern.compile("^[A-Za-z_][A-Za-z0-9_]{0,63}$");

    /**
     * ClickHouse HTTP 接口鉴权模式。
     */
    public enum AuthMode {
        /** 无认证头（仅限受信任内网或本地开发）。 */
        NONE,
        /** HTTP Basic 鉴权（{@code Authorization: Basic <base64(user:pass)>}）。 */
        BASIC,
        /** ClickHouse 原生 HTTP 头鉴权（{@code X-ClickHouse-User} + {@code X-ClickHouse-Key}）。 */
        CLICKHOUSE_KEY
    }

    // =========================================================================
    // 配置字段
    // =========================================================================

    private final List<String> endpoints;
    private final AuthMode authMode;
    private final String username;
    private final String password;
    private final String clickHouseKey;
    private final SSLContext sslContext;
    private final String database;
    private final String table;
    private final boolean autoCreateTable;
    private final int ttlDays;
    private final int tenantPartitionBuckets;
    private final String defaultWorkerGroup;
    private final boolean gzipEnabled;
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

    private ClickHouseLogStoreConfig(Builder builder) {
        this.endpoints = normalizeEndpoints(builder.endpoints);
        this.authMode = Objects.requireNonNull(builder.authMode, "authMode 不能为空");
        this.username = validateOptionalHeaderValue(builder.username, "username");
        this.password = validateOptionalSecretValue(builder.password, "password");
        this.clickHouseKey = validateOptionalSecretValue(builder.clickHouseKey, "clickHouseKey");
        validateAuth(this.authMode, this.username, this.password, this.clickHouseKey);

        this.sslContext = builder.sslContext;
        this.database = validateSqlIdentifier(builder.database, "database");
        this.table = validateSqlIdentifier(builder.table, "table");
        this.autoCreateTable = builder.autoCreateTable;
        this.ttlDays = requireRange(builder.ttlDays, 0, 3650, "ttlDays");
        this.tenantPartitionBuckets = requireRange(
                builder.tenantPartitionBuckets, 1, 256, "tenantPartitionBuckets");
        this.defaultWorkerGroup = validateLabel(builder.defaultWorkerGroup, "defaultWorkerGroup");
        this.gzipEnabled = builder.gzipEnabled;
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
    // 只读属性与安全表引用
    // =========================================================================

    /** 归一化后的 ClickHouse HTTP 节点根地址列表（无尾斜杠，不可变，至少 1 个节点）。 */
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

    public String database() {
        return database;
    }

    public String table() {
        return table;
    }

    /** 返回经白名单校验并用反引号包裹的限定表名（如 {@code `default`.`ateng_job_execution_log`}）。 */
    public String qualifiedTable() {
        return "`" + database + "`.`" + table + "`";
    }

    public boolean autoCreateTable() {
        return autoCreateTable;
    }

    /** 表级 TTL 留存天数；{@code 0} 表示不配置自动 TTL 删除。 */
    public int ttlDays() {
        return ttlDays;
    }

    /** 按租户哈希分区的桶数（默认 {@code 16}；设为 {@code 1} 时退化为纯按月分区）。 */
    public int tenantPartitionBuckets() {
        return tenantPartitionBuckets;
    }

    public String defaultWorkerGroup() {
        return defaultWorkerGroup;
    }

    public boolean gzipEnabled() {
        return gzipEnabled;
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
     * 构造 {@code Authorization} 请求头值（仅 {@link AuthMode#BASIC} 返回非空）。
     */
    String authorizationHeaderValue() {
        if (authMode != AuthMode.BASIC) {
            return null;
        }
        String raw = username + ":" + (password == null ? "" : password);
        return "Basic " + Base64.getEncoder().encodeToString(raw.getBytes(StandardCharsets.UTF_8));
    }

    /**
     * 返回 {@code X-ClickHouse-User} 请求头值（仅 {@link AuthMode#CLICKHOUSE_KEY} 且配置了用户名时返回非空）。
     */
    String clickHouseUserHeaderValue() {
        return authMode == AuthMode.CLICKHOUSE_KEY ? username : null;
    }

    /**
     * 返回 {@code X-ClickHouse-Key} 请求头值（仅 {@link AuthMode#CLICKHOUSE_KEY} 返回非空）。
     */
    String clickHouseKeyHeaderValue() {
        return authMode == AuthMode.CLICKHOUSE_KEY ? clickHouseKey : null;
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
        return "ClickHouseLogStoreConfig{"
                + "endpoints=[" + sanitizedEndpointsSummary() + "]"
                + ", authMode=" + authMode
                + ", customTls=" + (sslContext != null)
                + ", database='" + database + '\''
                + ", table='" + table + '\''
                + ", autoCreateTable=" + autoCreateTable
                + ", ttlDays=" + ttlDays
                + ", tenantPartitionBuckets=" + tenantPartitionBuckets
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
            throw new IllegalArgumentException("ClickHouse endpoints 不能为空");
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
            throw new IllegalArgumentException("ClickHouse endpoints 不能为空白");
        }
        return List.copyOf(normalized);
    }

    private static String normalizeSingleEndpoint(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException("ClickHouse endpoint 不能为空白");
        }
        String trimmed = raw.trim();
        while (trimmed.endsWith("/")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        URI parsed;
        try {
            parsed = URI.create(trimmed);
        } catch (IllegalArgumentException ex) {
            throw new IllegalArgumentException("非法的 ClickHouse endpoint 地址: " + maskUrl(trimmed));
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
                    "endpoint 禁止内嵌凭据，请改用 authMode=BASIC/CLICKHOUSE_KEY 配置: " + maskUrl(trimmed));
        }
        if (parsed.getRawQuery() != null || parsed.getRawFragment() != null) {
            throw new IllegalArgumentException("endpoint 不能包含查询参数或片段: " + maskUrl(trimmed));
        }
        return trimmed;
    }

    private static void validateAuth(AuthMode mode,
                                     String username,
                                     String password,
                                     String clickHouseKey) {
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
            case CLICKHOUSE_KEY -> {
                if (clickHouseKey == null) {
                    throw new IllegalArgumentException("CLICKHOUSE_KEY 鉴权模式必须配置 clickHouseKey");
                }
            }
        }
    }

    private static String validateSqlIdentifier(String value, String name) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(name + " 不能为空白");
        }
        String trimmed = value.trim();
        if (!SAFE_IDENTIFIER_PATTERN.matcher(trimmed).matches()) {
            throw new IllegalArgumentException(
                    name + " 仅允许字母、数字与下划线（1..64 位，且以字母或下划线开头）: " + trimmed);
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
        private String clickHouseKey;
        private SSLContext sslContext;
        private String database = DEFAULT_DATABASE;
        private String table = DEFAULT_TABLE;
        private boolean autoCreateTable = true;
        private int ttlDays = DEFAULT_TTL_DAYS;
        private int tenantPartitionBuckets = DEFAULT_TENANT_PARTITION_BUCKETS;
        private String defaultWorkerGroup = DEFAULT_WORKER_GROUP;
        private boolean gzipEnabled = true;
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

        public Builder clickHouseKeyAuth(String username, String clickHouseKey) {
            this.authMode = AuthMode.CLICKHOUSE_KEY;
            this.username = username;
            this.clickHouseKey = clickHouseKey;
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

        public Builder clickHouseKey(String clickHouseKey) {
            this.clickHouseKey = clickHouseKey;
            return this;
        }

        public Builder sslContext(SSLContext sslContext) {
            this.sslContext = sslContext;
            return this;
        }

        public Builder database(String database) {
            this.database = database;
            return this;
        }

        public Builder table(String table) {
            this.table = table;
            return this;
        }

        public Builder autoCreateTable(boolean autoCreateTable) {
            this.autoCreateTable = autoCreateTable;
            return this;
        }

        public Builder ttlDays(int ttlDays) {
            this.ttlDays = ttlDays;
            return this;
        }

        public Builder tenantPartitionBuckets(int tenantPartitionBuckets) {
            this.tenantPartitionBuckets = tenantPartitionBuckets;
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

        public ClickHouseLogStoreConfig build() {
            return new ClickHouseLogStoreConfig(this);
        }
    }
}
