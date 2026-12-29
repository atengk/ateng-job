package io.github.atengk.job.transport.http;

import io.github.atengk.job.core.model.WorkerGroup;
import io.github.atengk.job.core.spi.DefaultJobJsonCodec;
import io.github.atengk.job.core.spi.JobJsonCodec;

import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;

/**
 * {@link HttpPullTransport} 不可变运行参数配置对象。
 *
 * @author Ateng
 * @since 2026-12-29
 */
public final class HttpPullTransportConfig {

    private final List<URI> serverUrls;
    private final String defaultWorkerGroup;
    private final WorkerAuthConfig authConfig;
    private final Duration connectTimeout;
    private final Duration requestTimeout;
    private final int maxRetries;
    private final Duration retryInitialBackoff;
    private final Duration retryMaxBackoff;
    private final int circuitBreakerFailureThreshold;
    private final Duration circuitBreakerOpenDuration;
    private final boolean gzipLogsEnabled;
    private final int gzipMinBytes;
    private final Clock authClock;
    private final JobJsonCodec jsonCodec;

    private HttpPullTransportConfig(Builder builder) {
        if (builder.serverUrls == null || builder.serverUrls.isEmpty()) {
            throw new IllegalArgumentException("serverUrls 至少需要配置一个合法的 http/https 中心地址");
        }
        this.serverUrls = List.copyOf(builder.serverUrls);
        rejectControlChars(builder.defaultWorkerGroup, "defaultWorkerGroup");
        this.defaultWorkerGroup = (builder.defaultWorkerGroup == null || builder.defaultWorkerGroup.isBlank())
                ? WorkerGroup.DEFAULT_NAME
                : builder.defaultWorkerGroup.trim();
        this.authConfig = builder.authConfig != null ? builder.authConfig : WorkerAuthConfig.none();
        this.connectTimeout = requirePositive(builder.connectTimeout, "connectTimeout");
        this.requestTimeout = requirePositive(builder.requestTimeout, "requestTimeout");
        if (builder.maxRetries < 0 || builder.maxRetries > 3) {
            throw new IllegalArgumentException("maxRetries 必须在 [0, 3] 之间（ADR-0010 有上限短退避约束）: " + builder.maxRetries);
        }
        this.maxRetries = builder.maxRetries;
        this.retryInitialBackoff = requirePositive(builder.retryInitialBackoff, "retryInitialBackoff");
        this.retryMaxBackoff = requirePositive(builder.retryMaxBackoff, "retryMaxBackoff");
        if (this.retryMaxBackoff.compareTo(this.retryInitialBackoff) < 0) {
            throw new IllegalArgumentException("retryMaxBackoff 不能小于 retryInitialBackoff");
        }
        if (builder.circuitBreakerFailureThreshold <= 0) {
            throw new IllegalArgumentException("circuitBreakerFailureThreshold 必须 > 0");
        }
        this.circuitBreakerFailureThreshold = builder.circuitBreakerFailureThreshold;
        this.circuitBreakerOpenDuration = requirePositive(
                builder.circuitBreakerOpenDuration, "circuitBreakerOpenDuration");
        this.gzipLogsEnabled = builder.gzipLogsEnabled;
        if (builder.gzipMinBytes < 0) {
            throw new IllegalArgumentException("gzipMinBytes 不能为负数");
        }
        this.gzipMinBytes = builder.gzipMinBytes;
        this.authClock = builder.authClock != null ? builder.authClock : Clock.systemUTC();
        this.jsonCodec = builder.jsonCodec != null ? builder.jsonCodec : new DefaultJobJsonCodec();
    }

    public static Builder builder(String commaSeparatedServerUrls) {
        return new Builder(parseServerUrls(commaSeparatedServerUrls));
    }

    public static Builder builder(List<URI> serverUrls) {
        List<URI> normalized = new ArrayList<>();
        if (serverUrls != null) {
            for (URI uri : serverUrls) {
                normalized.add(normalizeServerUri(uri));
            }
        }
        return new Builder(normalized);
    }

    /**
     * 解析单域名或逗号分隔的多 {@code ateng-job-server} 地址列表并执行严格协议与归一化校验。
     *
     * @param raw 原始地址串（如 {@code http://hub1:8080,http://hub2:8080}）
     * @return 去重且保留声明顺序的归一化 URI 列表
     */
    public static List<URI> parseServerUrls(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException("serverUrls 不能为空白");
        }
        rejectControlChars(raw, "serverUrls");
        Set<URI> unique = new LinkedHashSet<>();
        for (String part : raw.split(",")) {
            String trimmed = part.trim();
            if (trimmed.isEmpty()) {
                continue;
            }
            URI parsed;
            try {
                parsed = URI.create(trimmed);
            } catch (IllegalArgumentException ex) {
                // 严禁把 URI.create 原始异常作为 cause 透出，防止内嵌 userinfo 或查询串凭据随异常堆栈泄露
                throw new IllegalArgumentException("serverUrl 格式非法，请检查协议、主机与端口配置");
            }
            unique.add(normalizeServerUri(parsed));
        }
        if (unique.isEmpty()) {
            throw new IllegalArgumentException("serverUrls 至少需要配置一个合法地址");
        }
        return List.copyOf(unique);
    }

    /**
     * 校验输入值在 {@code trim()} 之前不含 ASCII 控制字符（{@code < 0x20} 或 {@code 0x7F}），
     * 防止请求头注入与隐藏换行符绕过边界检查。
     */
    public static void rejectControlChars(String value, String fieldName) {
        if (value == null) {
            return;
        }
        for (int i = 0; i < value.length(); i++) {
            char ch = value.charAt(i);
            if (ch < 0x20 || ch == 0x7F) {
                throw new IllegalArgumentException(fieldName + " 不允许包含控制字符或换行符");
            }
        }
    }

    private static URI normalizeServerUri(URI uri) {
        Objects.requireNonNull(uri, "serverUrl 不能为空");
        String rawText = uri.toString();
        rejectControlChars(rawText, "serverUrl");
        String scheme = uri.getScheme();
        if (scheme == null || (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme))) {
            throw new IllegalArgumentException("serverUrl 仅支持 http/https 协议: " + safeUriSummary(uri));
        }
        if (uri.getRawUserInfo() != null) {
            throw new IllegalArgumentException("serverUrl 不允许内嵌 userinfo 凭据: " + safeUriSummary(uri));
        }
        if (uri.getHost() == null || uri.getHost().isBlank()) {
            throw new IllegalArgumentException("serverUrl 缺少合法主机名: " + safeUriSummary(uri));
        }
        if (uri.getRawQuery() != null || uri.getRawFragment() != null) {
            throw new IllegalArgumentException("serverUrl 不允许携带查询串或片段: " + safeUriSummary(uri));
        }
        String text = rawText;
        while (text.endsWith("/")) {
            text = text.substring(0, text.length() - 1);
        }
        return URI.create(text.substring(0, scheme.length()).toLowerCase(Locale.ROOT) + text.substring(scheme.length()));
    }

    private static String safeUriSummary(URI uri) {
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT) + "://";
        String host = uri.getHost() == null ? "<missing-host>" : uri.getHost();
        String port = uri.getPort() > 0 ? ":" + uri.getPort() : "";
        String path = uri.getRawPath() == null ? "" : uri.getRawPath();
        return scheme + host + port + path;
    }

    private static Duration requirePositive(Duration value, String name) {
        Objects.requireNonNull(value, name + " 不能为空");
        if (value.isZero() || value.isNegative()) {
            throw new IllegalArgumentException(name + " 必须为正数");
        }
        return value;
    }

    public List<URI> serverUrls() {
        return serverUrls;
    }

    public String defaultWorkerGroup() {
        return defaultWorkerGroup;
    }

    public WorkerAuthConfig authConfig() {
        return authConfig;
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

    public Duration retryMaxBackoff() {
        return retryMaxBackoff;
    }

    public int circuitBreakerFailureThreshold() {
        return circuitBreakerFailureThreshold;
    }

    public Duration circuitBreakerOpenDuration() {
        return circuitBreakerOpenDuration;
    }

    public boolean gzipLogsEnabled() {
        return gzipLogsEnabled;
    }

    public int gzipMinBytes() {
        return gzipMinBytes;
    }

    public Clock authClock() {
        return authClock;
    }

    public JobJsonCodec jsonCodec() {
        return jsonCodec;
    }

    public static final class Builder {
        private final List<URI> serverUrls;
        private String defaultWorkerGroup = WorkerGroup.DEFAULT_NAME;
        private WorkerAuthConfig authConfig = WorkerAuthConfig.none();
        private Duration connectTimeout = Duration.ofSeconds(5);
        private Duration requestTimeout = Duration.ofSeconds(10);
        private int maxRetries = 3;
        private Duration retryInitialBackoff = Duration.ofMillis(100);
        private Duration retryMaxBackoff = Duration.ofSeconds(2);
        private int circuitBreakerFailureThreshold = 2;
        private Duration circuitBreakerOpenDuration = Duration.ofSeconds(10);
        private boolean gzipLogsEnabled = true;
        private int gzipMinBytes = 512;
        private Clock authClock = Clock.systemUTC();
        private JobJsonCodec jsonCodec = new DefaultJobJsonCodec();

        private Builder(List<URI> serverUrls) {
            this.serverUrls = serverUrls;
        }

        public Builder defaultWorkerGroup(String defaultWorkerGroup) {
            this.defaultWorkerGroup = defaultWorkerGroup;
            return this;
        }

        public Builder authConfig(WorkerAuthConfig authConfig) {
            this.authConfig = authConfig;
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

        public Builder retryMaxBackoff(Duration retryMaxBackoff) {
            this.retryMaxBackoff = retryMaxBackoff;
            return this;
        }

        public Builder circuitBreakerFailureThreshold(int threshold) {
            this.circuitBreakerFailureThreshold = threshold;
            return this;
        }

        public Builder circuitBreakerOpenDuration(Duration duration) {
            this.circuitBreakerOpenDuration = duration;
            return this;
        }

        public Builder gzipLogsEnabled(boolean enabled) {
            this.gzipLogsEnabled = enabled;
            return this;
        }

        public Builder gzipMinBytes(int minBytes) {
            this.gzipMinBytes = minBytes;
            return this;
        }

        public Builder authClock(Clock authClock) {
            this.authClock = authClock;
            return this;
        }

        public Builder jsonCodec(JobJsonCodec jsonCodec) {
            this.jsonCodec = jsonCodec;
            return this;
        }

        public HttpPullTransportConfig build() {
            return new HttpPullTransportConfig(this);
        }
    }
}
