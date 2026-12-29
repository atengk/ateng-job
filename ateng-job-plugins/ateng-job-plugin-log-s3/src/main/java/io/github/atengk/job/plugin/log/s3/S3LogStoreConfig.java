package io.github.atengk.job.plugin.log.s3;

import io.github.atengk.job.core.model.TenantScope;
import io.github.atengk.job.core.spi.JobLogStore;

import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Locale;
import java.util.Objects;

/**
 * S3 / MinIO 纯 JDK 零 SDK 热缓冷归日志存储插件不可变配置模型。
 *
 * <p>核心工程约束：</p>
 * <ol>
 *   <li>同时支持 {@link AddressingStyle#PATH_STYLE}（MinIO / 自建对象存储）与
 *       {@link AddressingStyle#VIRTUAL_HOSTED_STYLE}（AWS S3 / 阿里云 OSS / 腾讯云 COS / 华为云 OBS）；</li>
 *   <li>统一归档对象键规范：{@code [keyPrefix/]tenants/{tenantId}/{yyyy}/{MM}/{dd}/{executionId}/attempt-{n}.jsonl.gz}，
 *       按 UTC 创建日期分目录并强制清洗租户段防止路径穿越；</li>
 *   <li>全部访问密钥（{@code accessKey}/{@code secretKey}/{@code sessionToken}）及端点在日志与 {@link #toString()} 中严格脱敏。</li>
 * </ol>
 *
 * @author Ateng
 * @since 2026-12-29
 */
public final class S3LogStoreConfig {

    // =========================================================================
    // 常量与默认值
    // =========================================================================

    public static final String DEFAULT_ENDPOINT = "http://127.0.0.1:9000";
    public static final String DEFAULT_REGION = "us-east-1";
    public static final Duration DEFAULT_CONNECT_TIMEOUT = Duration.ofSeconds(5);
    public static final Duration DEFAULT_REQUEST_TIMEOUT = Duration.ofSeconds(30);
    public static final int DEFAULT_MAX_RETRIES = 3;
    public static final Duration DEFAULT_RETRY_INITIAL_BACKOFF = Duration.ofMillis(100);
    public static final int DEFAULT_MAX_LINES_PER_EXECUTION = JobLogStore.DEFAULT_MAX_LINES_PER_EXECUTION;
    public static final Duration DEFAULT_TAIL_POLL_INTERVAL = Duration.ofMillis(500);
    public static final int DEFAULT_TAIL_BATCH_SIZE = 200;
    public static final int DEFAULT_SEGMENT_ARCHIVE_THRESHOLD = 10_000;
    public static final Duration DEFAULT_ARCHIVE_GRACE_PERIOD = Duration.ofSeconds(2);
    public static final int DEFAULT_ARCHIVE_BATCH_SIZE = 50;
    public static final int DEFAULT_ARCHIVE_WORKER_THREADS = 2;

    private static final DateTimeFormatter UTC_DATE_PATH_FORMATTER =
            DateTimeFormatter.ofPattern("yyyy/MM/dd").withZone(ZoneOffset.UTC);

    /**
     * S3 对象存储寻址模式。
     */
    public enum AddressingStyle {
        /** Path-Style 寻址（{@code http://host:port/<bucket>/<key>}），推荐用于 MinIO 与私有对象存储。 */
        PATH_STYLE,
        /** Virtual-Hosted-Style 寻址（{@code https://<bucket>.host/<key>}），推荐用于 AWS S3 / OSS / COS / OBS。 */
        VIRTUAL_HOSTED_STYLE
    }

    // =========================================================================
    // 配置字段
    // =========================================================================

    private final String endpoint;
    private final URI endpointUri;
    private final String region;
    private final String bucket;
    private final String keyPrefix;
    private final String accessKey;
    private final String secretKey;
    private final String sessionToken;
    private final AddressingStyle addressingStyle;
    private final Duration connectTimeout;
    private final Duration requestTimeout;
    private final int maxRetries;
    private final Duration retryInitialBackoff;
    private final int maxLinesPerExecution;
    private final Duration tailPollInterval;
    private final int tailBatchSize;
    private final boolean asyncArchiveEnabled;
    private final int segmentArchiveThreshold;
    private final Duration archiveGracePeriod;
    private final int archiveBatchSize;
    private final int archiveWorkerThreads;
    private final boolean autoCreateBucket;

    private S3LogStoreConfig(Builder builder) {
        this.endpoint = normalizeEndpoint(builder.endpoint);
        this.endpointUri = URI.create(this.endpoint);
        this.region = validateRegion(builder.region);
        this.bucket = validateBucketName(builder.bucket);
        this.keyPrefix = normalizeKeyPrefix(builder.keyPrefix);
        this.accessKey = requireCleanToken(builder.accessKey, "accessKey", 256);
        this.secretKey = requireCleanSecret(builder.secretKey, "secretKey");
        this.sessionToken = validateOptionalCleanToken(builder.sessionToken, "sessionToken");
        this.addressingStyle = Objects.requireNonNull(builder.addressingStyle, "addressingStyle 不能为空");
        validateAddressingCompatibility(this.endpointUri, this.addressingStyle);

        this.connectTimeout = requirePositiveDuration(builder.connectTimeout, "connectTimeout");
        this.requestTimeout = requirePositiveDuration(builder.requestTimeout, "requestTimeout");
        if (builder.maxRetries < 0 || builder.maxRetries > 10) {
            throw new IllegalArgumentException("maxRetries 必须在 0..10 范围内: " + builder.maxRetries);
        }
        this.maxRetries = builder.maxRetries;
        this.retryInitialBackoff = requireMinMillisDuration(builder.retryInitialBackoff, 1L, "retryInitialBackoff");
        if (builder.maxLinesPerExecution <= 0) {
            throw new IllegalArgumentException("maxLinesPerExecution 必须大于 0: " + builder.maxLinesPerExecution);
        }
        this.maxLinesPerExecution = builder.maxLinesPerExecution;
        this.tailPollInterval = requireMinMillisDuration(builder.tailPollInterval, 10L, "tailPollInterval");
        if (builder.tailBatchSize <= 0 || builder.tailBatchSize > 5_000) {
            throw new IllegalArgumentException("tailBatchSize 必须在 1..5000 范围内: " + builder.tailBatchSize);
        }
        this.tailBatchSize = builder.tailBatchSize;
        this.asyncArchiveEnabled = builder.asyncArchiveEnabled;
        if (builder.segmentArchiveThreshold < 0) {
            throw new IllegalArgumentException("segmentArchiveThreshold 不能小于 0: " + builder.segmentArchiveThreshold);
        }
        this.segmentArchiveThreshold = builder.segmentArchiveThreshold;
        this.archiveGracePeriod = requireNonNegativeDuration(builder.archiveGracePeriod, "archiveGracePeriod");
        if (builder.archiveBatchSize <= 0 || builder.archiveBatchSize > 500) {
            throw new IllegalArgumentException("archiveBatchSize 必须在 1..500 范围内: " + builder.archiveBatchSize);
        }
        this.archiveBatchSize = builder.archiveBatchSize;
        if (builder.archiveWorkerThreads <= 0 || builder.archiveWorkerThreads > 16) {
            throw new IllegalArgumentException("archiveWorkerThreads 必须在 1..16 范围内: " + builder.archiveWorkerThreads);
        }
        this.archiveWorkerThreads = builder.archiveWorkerThreads;
        this.autoCreateBucket = builder.autoCreateBucket;
    }

    /**
     * 创建流式配置构造器。
     */
    public static Builder builder() {
        return new Builder();
    }

    // =========================================================================
    // 只读属性与对象键/URI 派生方法
    // =========================================================================

    public String endpoint() {
        return endpoint;
    }

    public String region() {
        return region;
    }

    public String bucket() {
        return bucket;
    }

    public String keyPrefix() {
        return keyPrefix;
    }

    public String accessKey() {
        return accessKey;
    }

    public String secretKey() {
        return secretKey;
    }

    public String sessionToken() {
        return sessionToken;
    }

    public AddressingStyle addressingStyle() {
        return addressingStyle;
    }

    public Duration connectTimeout() {
        return connectTimeout;
    }

    public Duration requestTimeout() {
        return requestTimeout;
    }

    public int maxRetries() {
        return maxRetries;
    }

    public Duration retryInitialBackoff() {
        return retryInitialBackoff;
    }

    public int maxLinesPerExecution() {
        return maxLinesPerExecution;
    }

    public Duration tailPollInterval() {
        return tailPollInterval;
    }

    public int tailBatchSize() {
        return tailBatchSize;
    }

    public boolean asyncArchiveEnabled() {
        return asyncArchiveEnabled;
    }

    public int segmentArchiveThreshold() {
        return segmentArchiveThreshold;
    }

    public Duration archiveGracePeriod() {
        return archiveGracePeriod;
    }

    public int archiveBatchSize() {
        return archiveBatchSize;
    }

    public int archiveWorkerThreads() {
        return archiveWorkerThreads;
    }

    public boolean autoCreateBucket() {
        return autoCreateBucket;
    }

    /**
     * 返回脱敏后的端点地址，用于日志与异常消息。
     */
    public String sanitizedEndpoint() {
        return maskUrl(endpoint);
    }

    /**
     * 构造终态权威冷归档对象键：
     * {@code [keyPrefix/]tenants/{tenantId}/{yyyy}/{MM}/{dd}/{executionId}/attempt-{n}.jsonl.gz}。
     */
    public String buildArchiveObjectKey(String tenantId, long createdAtMs, String executionId, int attempt) {
        return buildExecutionDirectoryPrefix(tenantId, createdAtMs, executionId) + "attempt-" + attempt + ".jsonl.gz";
    }

    /**
     * 构造运行期热表分段归档对象键（10 位零填充保持字典序即 {@code seq} 升序）：
     * {@code [keyPrefix/]tenants/{tenantId}/{yyyy}/{MM}/{dd}/{executionId}/attempt-{n}.part-{startSeq}-{endSeq}.jsonl.gz}。
     */
    public String buildSegmentObjectKey(String tenantId,
                                        long createdAtMs,
                                        String executionId,
                                        int attempt,
                                        long startSeq,
                                        long endSeq) {
        return buildExecutionDirectoryPrefix(tenantId, createdAtMs, executionId)
                + String.format(Locale.ROOT, "attempt-%d.part-%010d-%010d.jsonl.gz", attempt, startSeq, endSeq);
    }

    /**
     * 构造指定 {@code (executionId, attempt)} 的分段对象列举前缀。
     */
    public String buildSegmentPrefix(String tenantId, long createdAtMs, String executionId, int attempt) {
        return buildExecutionDirectoryPrefix(tenantId, createdAtMs, executionId) + "attempt-" + attempt + ".part-";
    }

    private String buildExecutionDirectoryPrefix(String tenantId, long createdAtMs, String executionId) {
        String safeTenant = sanitizePathSegment(tenantId, TenantScope.DEFAULT_ID);
        String safeExecId = sanitizePathSegment(executionId, "unknown");
        String datePath = UTC_DATE_PATH_FORMATTER.format(Instant.ofEpochMilli(Math.max(0L, createdAtMs)));
        String base = "tenants/" + safeTenant + "/" + datePath + "/" + safeExecId + "/";
        return keyPrefix.isEmpty() ? base : keyPrefix + "/" + base;
    }

    /**
     * 根据寻址模式（Path-Style 或 Virtual-Hosted-Style）构造桶级或对象级请求 URI。
     *
     * @param objectKey 对象键（为空串或 {@code null} 时表示桶级操作如 {@code HEAD/PUT} 桶或 {@code ListObjectsV2}）
     * @param rawQuery  已编码的查询串（不含 {@code ?}），可为空
     * @return 规范请求 URI
     */
    public URI resolveUri(String objectKey, String rawQuery) {
        String cleanKey = objectKey == null ? "" : stripLeadingSlashes(objectKey);
        String encodedKey = cleanKey.isEmpty() ? "" : AwsSigV4Signer.uriEncode(cleanKey, false);
        String scheme = endpointUri.getScheme().toLowerCase(Locale.ROOT);
        String host = endpointUri.getHost();
        int port = endpointUri.getPort();
        String portSuffix = (port > 0 && !isDefaultPort(scheme, port)) ? ":" + port : "";

        StringBuilder url = new StringBuilder(128);
        if (addressingStyle == AddressingStyle.VIRTUAL_HOSTED_STYLE) {
            url.append(scheme).append("://").append(bucket).append('.').append(host).append(portSuffix);
            url.append('/');
            if (!encodedKey.isEmpty()) {
                url.append(encodedKey);
            }
        } else {
            String basePath = endpointUri.getRawPath() == null ? "" : stripTrailingSlashes(endpointUri.getRawPath());
            url.append(scheme).append("://").append(host).append(portSuffix).append(basePath);
            url.append('/').append(AwsSigV4Signer.uriEncode(bucket, true));
            if (!encodedKey.isEmpty()) {
                url.append('/').append(encodedKey);
            }
        }
        if (rawQuery != null && !rawQuery.isEmpty()) {
            url.append('?').append(rawQuery);
        }
        return URI.create(url.toString());
    }

    @Override
    public String toString() {
        return "S3LogStoreConfig{"
                + "endpoint='" + sanitizedEndpoint() + '\''
                + ", region='" + region + '\''
                + ", bucket='" + bucket + '\''
                + ", keyPrefix='" + keyPrefix + '\''
                + ", addressingStyle=" + addressingStyle
                + ", asyncArchiveEnabled=" + asyncArchiveEnabled
                + ", segmentArchiveThreshold=" + segmentArchiveThreshold
                + ", archiveGracePeriod=" + archiveGracePeriod
                + ", archiveBatchSize=" + archiveBatchSize
                + ", maxLinesPerExecution=" + maxLinesPerExecution
                + '}';
    }

    // =========================================================================
    // 校验与脱敏辅助
    // =========================================================================

    private static String normalizeEndpoint(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException("S3 endpoint 不能为空白");
        }
        String trimmed = stripTrailingSlashes(raw.trim());
        URI parsed;
        try {
            parsed = URI.create(trimmed);
        } catch (IllegalArgumentException ex) {
            throw new IllegalArgumentException("非法的 S3 endpoint 地址: " + maskUrl(trimmed));
        }
        String scheme = parsed.getScheme();
        if (scheme == null || (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme))) {
            throw new IllegalArgumentException("S3 endpoint 仅支持 http 或 https 协议: " + maskUrl(trimmed));
        }
        if (parsed.getHost() == null || parsed.getHost().isBlank()) {
            throw new IllegalArgumentException("S3 endpoint 缺少有效主机名: " + maskUrl(trimmed));
        }
        if (parsed.getRawUserInfo() != null) {
            throw new IllegalArgumentException("S3 endpoint 禁止内嵌凭据，请改用 accessKey/secretKey 配置: " + maskUrl(trimmed));
        }
        if (parsed.getRawQuery() != null || parsed.getRawFragment() != null) {
            throw new IllegalArgumentException("S3 endpoint 不能包含查询参数或片段: " + maskUrl(trimmed));
        }
        return trimmed;
    }

    private static void validateAddressingCompatibility(URI endpointUri, AddressingStyle style) {
        if (style != AddressingStyle.VIRTUAL_HOSTED_STYLE) {
            return;
        }
        String host = endpointUri.getHost();
        if (isIpLiteral(host)) {
            throw new IllegalArgumentException(
                    "VIRTUAL_HOSTED_STYLE 不支持纯 IP 端点（" + host + "），请改用 PATH_STYLE 或配置域名");
        }
        String path = endpointUri.getRawPath();
        if (path != null && !path.isEmpty() && !"/".equals(path)) {
            throw new IllegalArgumentException(
                    "VIRTUAL_HOSTED_STYLE 不支持带子路径的端点，请改用 PATH_STYLE: " + maskUrl(endpointUri.toString()));
        }
    }

    private static boolean isIpLiteral(String host) {
        if (host == null || host.isEmpty()) {
            return false;
        }
        if (host.startsWith("[") || host.indexOf(':') >= 0) {
            return true;
        }
        boolean allDigitsAndDots = true;
        for (int i = 0; i < host.length(); i++) {
            char c = host.charAt(i);
            if ((c < '0' || c > '9') && c != '.') {
                allDigitsAndDots = false;
                break;
            }
        }
        return allDigitsAndDots;
    }

    private static String validateBucketName(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException("S3 bucket 不能为空白");
        }
        String trimmed = raw.trim();
        if (trimmed.length() < 3 || trimmed.length() > 63) {
            throw new IllegalArgumentException("S3 bucket 名称长度必须在 3..63 之间: " + trimmed);
        }
        for (int i = 0; i < trimmed.length(); i++) {
            char c = trimmed.charAt(i);
            boolean allowed = (c >= 'a' && c <= 'z')
                    || (c >= '0' && c <= '9')
                    || c == '-'
                    || c == '.';
            if (!allowed) {
                throw new IllegalArgumentException("S3 bucket 仅允许小写字母、数字、连字符与点号: " + trimmed);
            }
        }
        char first = trimmed.charAt(0);
        char last = trimmed.charAt(trimmed.length() - 1);
        if (!isAlphaNumLower(first) || !isAlphaNumLower(last) || trimmed.contains("..")) {
            throw new IllegalArgumentException("S3 bucket 首尾必须为小写字母或数字且不能包含连续点号: " + trimmed);
        }
        return trimmed;
    }

    private static boolean isAlphaNumLower(char c) {
        return (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9');
    }

    private static String validateRegion(String raw) {
        String trimmed = requireCleanToken(raw, "region", 64);
        for (int i = 0; i < trimmed.length(); i++) {
            char c = trimmed.charAt(i);
            boolean valid = (c >= 'a' && c <= 'z')
                    || (c >= 'A' && c <= 'Z')
                    || (c >= '0' && c <= '9')
                    || c == '-';
            if (!valid) {
                throw new IllegalArgumentException("region 仅允许 ASCII 字母、数字与连字符 '-': " + trimmed);
            }
        }
        return trimmed;
    }

    private static String normalizeKeyPrefix(String raw) {
        if (raw == null || raw.isBlank()) {
            return "";
        }
        rejectControlChars(raw, "keyPrefix");
        String trimmed = stripTrailingSlashes(stripLeadingSlashes(raw.trim()));
        if (trimmed.isEmpty()) {
            return "";
        }
        if (trimmed.indexOf('\\') >= 0 || trimmed.contains("//")) {
            throw new IllegalArgumentException("keyPrefix 禁止包含反斜杠 '\\' 或连续斜杠 '//'");
        }
        for (String segment : trimmed.split("/", -1)) {
            if (segment.isEmpty() || ".".equals(segment) || "..".equals(segment)) {
                throw new IllegalArgumentException("keyPrefix 禁止包含空段或相对路径段 '.' / '..'");
            }
        }
        return trimmed;
    }

    private static String requireCleanToken(String value, String name, int maxLen) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(name + " 不能为空白");
        }
        rejectControlChars(value, name);
        String trimmed = value.trim();
        if (trimmed.length() > maxLen) {
            throw new IllegalArgumentException(name + " 长度不能超过 " + maxLen);
        }
        return trimmed;
    }

    private static String requireCleanSecret(String value, String name) {
        if (value == null || value.isEmpty()) {
            throw new IllegalArgumentException(name + " 不能为空");
        }
        rejectControlChars(value, name);
        return value;
    }

    private static String validateOptionalCleanToken(String value, String name) {
        if (value == null || value.isBlank()) {
            return null;
        }
        rejectControlChars(value, name);
        return value.trim();
    }

    private static void rejectControlChars(String value, String name) {
        for (int i = 0; i < value.length(); i++) {
            if (Character.isISOControl(value.charAt(i))) {
                throw new IllegalArgumentException(name + " 禁止包含控制字符或换行符");
            }
        }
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

    private static boolean isDefaultPort(String scheme, int port) {
        return ("http".equalsIgnoreCase(scheme) && port == 80)
                || ("https".equalsIgnoreCase(scheme) && port == 443);
    }

    private static String stripLeadingSlashes(String value) {
        int i = 0;
        while (i < value.length() && value.charAt(i) == '/') {
            i++;
        }
        return value.substring(i);
    }

    private static String stripTrailingSlashes(String value) {
        int end = value.length();
        while (end > 0 && value.charAt(end - 1) == '/') {
            end--;
        }
        return value.substring(0, end);
    }

    /**
     * 清洗对象路径段（如 {@code tenantId}/{@code executionId}），杜绝路径穿越与非法控制字符。
     */
    static String sanitizePathSegment(String raw, String fallback) {
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        String trimmed = raw.trim();
        StringBuilder sb = new StringBuilder(trimmed.length());
        for (int i = 0; i < trimmed.length(); i++) {
            char c = trimmed.charAt(i);
            if (c == '/' || c == '\\' || Character.isISOControl(c)) {
                sb.append('_');
            } else {
                sb.append(c);
            }
        }
        String cleaned = sb.toString().replace("..", "_");
        return cleaned.isBlank() || ".".equals(cleaned) ? fallback : cleaned;
    }

    /**
     * 对任意 URL 中的 userinfo 凭据段及查询串/片段执行结构化脱敏。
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

    // =========================================================================
    // 链式构造器
    // =========================================================================

    /**
     * {@link S3LogStoreConfig} 链式构造器。
     */
    public static final class Builder {

        private String endpoint = DEFAULT_ENDPOINT;
        private String region = DEFAULT_REGION;
        private String bucket;
        private String keyPrefix = "";
        private String accessKey;
        private String secretKey;
        private String sessionToken;
        private AddressingStyle addressingStyle = AddressingStyle.PATH_STYLE;
        private Duration connectTimeout = DEFAULT_CONNECT_TIMEOUT;
        private Duration requestTimeout = DEFAULT_REQUEST_TIMEOUT;
        private int maxRetries = DEFAULT_MAX_RETRIES;
        private Duration retryInitialBackoff = DEFAULT_RETRY_INITIAL_BACKOFF;
        private int maxLinesPerExecution = DEFAULT_MAX_LINES_PER_EXECUTION;
        private Duration tailPollInterval = DEFAULT_TAIL_POLL_INTERVAL;
        private int tailBatchSize = DEFAULT_TAIL_BATCH_SIZE;
        private boolean asyncArchiveEnabled = true;
        private int segmentArchiveThreshold = DEFAULT_SEGMENT_ARCHIVE_THRESHOLD;
        private Duration archiveGracePeriod = DEFAULT_ARCHIVE_GRACE_PERIOD;
        private int archiveBatchSize = DEFAULT_ARCHIVE_BATCH_SIZE;
        private int archiveWorkerThreads = DEFAULT_ARCHIVE_WORKER_THREADS;
        private boolean autoCreateBucket = false;

        private Builder() {
        }

        public Builder endpoint(String endpoint) {
            this.endpoint = endpoint;
            return this;
        }

        public Builder region(String region) {
            this.region = region;
            return this;
        }

        public Builder bucket(String bucket) {
            this.bucket = bucket;
            return this;
        }

        public Builder keyPrefix(String keyPrefix) {
            this.keyPrefix = keyPrefix;
            return this;
        }

        public Builder accessKey(String accessKey) {
            this.accessKey = accessKey;
            return this;
        }

        public Builder secretKey(String secretKey) {
            this.secretKey = secretKey;
            return this;
        }

        public Builder sessionToken(String sessionToken) {
            this.sessionToken = sessionToken;
            return this;
        }

        public Builder addressingStyle(AddressingStyle addressingStyle) {
            this.addressingStyle = addressingStyle;
            return this;
        }

        public Builder pathStyleAccess(boolean pathStyleAccess) {
            this.addressingStyle = pathStyleAccess
                    ? AddressingStyle.PATH_STYLE
                    : AddressingStyle.VIRTUAL_HOSTED_STYLE;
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

        public Builder maxRetries(int maxRetries) {
            this.maxRetries = maxRetries;
            return this;
        }

        public Builder retryInitialBackoff(Duration retryInitialBackoff) {
            this.retryInitialBackoff = retryInitialBackoff;
            return this;
        }

        public Builder maxLinesPerExecution(int maxLinesPerExecution) {
            this.maxLinesPerExecution = maxLinesPerExecution;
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

        public Builder asyncArchiveEnabled(boolean asyncArchiveEnabled) {
            this.asyncArchiveEnabled = asyncArchiveEnabled;
            return this;
        }

        public Builder segmentArchiveThreshold(int segmentArchiveThreshold) {
            this.segmentArchiveThreshold = segmentArchiveThreshold;
            return this;
        }

        public Builder archiveGracePeriod(Duration archiveGracePeriod) {
            this.archiveGracePeriod = archiveGracePeriod;
            return this;
        }

        public Builder archiveBatchSize(int archiveBatchSize) {
            this.archiveBatchSize = archiveBatchSize;
            return this;
        }

        public Builder archiveWorkerThreads(int archiveWorkerThreads) {
            this.archiveWorkerThreads = archiveWorkerThreads;
            return this;
        }

        public Builder autoCreateBucket(boolean autoCreateBucket) {
            this.autoCreateBucket = autoCreateBucket;
            return this;
        }

        public S3LogStoreConfig build() {
            return new S3LogStoreConfig(this);
        }
    }
}
