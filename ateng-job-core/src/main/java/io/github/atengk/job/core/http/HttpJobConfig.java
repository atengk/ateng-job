package io.github.atengk.job.core.http;

import io.github.atengk.job.core.security.SsrfGuard;

import java.time.Duration;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Objects;
import java.util.function.Function;

/**
 * 内置 {@link HttpJobHandler} 运行期安全与资源上限配置（不可变对象）。
 *
 * @author Ateng
 * @since 2026-12-29
 */
public final class HttpJobConfig {

    public static final Duration DEFAULT_CONNECT_TIMEOUT = Duration.ofSeconds(5);
    public static final Duration DEFAULT_MAX_CONNECT_TIMEOUT = Duration.ofSeconds(60);
    public static final Duration DEFAULT_READ_TIMEOUT = Duration.ofSeconds(30);
    public static final Duration DEFAULT_MAX_READ_TIMEOUT = Duration.ofMinutes(5);
    public static final int DEFAULT_MAX_REDIRECTS = 5;
    public static final int DEFAULT_MAX_RESPONSE_BODY_BYTES = 1024 * 1024;
    public static final int DEFAULT_LOG_BODY_PREVIEW_CHARS = 512;

    private final String workerGroup;
    private final SsrfGuard ssrfGuard;
    private final Duration defaultConnectTimeout;
    private final Duration maxConnectTimeout;
    private final Duration defaultReadTimeout;
    private final Duration maxReadTimeout;
    private final int maxRedirects;
    private final int maxResponseBodyBytes;
    private final int logBodyPreviewChars;
    private final Function<String, String> envLookup;
    private final List<String> allowedEnvPrefixes;

    private HttpJobConfig(Builder builder) {
        this.workerGroup = builder.workerGroup == null ? "" : builder.workerGroup.trim();
        this.ssrfGuard = Objects.requireNonNull(builder.ssrfGuard, "ssrfGuard 不能为空");
        this.defaultConnectTimeout = requirePositive(builder.defaultConnectTimeout, "defaultConnectTimeout");
        this.maxConnectTimeout = requirePositive(builder.maxConnectTimeout, "maxConnectTimeout");
        if (this.defaultConnectTimeout.compareTo(this.maxConnectTimeout) > 0) {
            throw new IllegalArgumentException("defaultConnectTimeout 不能大于 maxConnectTimeout");
        }
        this.defaultReadTimeout = requirePositive(builder.defaultReadTimeout, "defaultReadTimeout");
        this.maxReadTimeout = requirePositive(builder.maxReadTimeout, "maxReadTimeout");
        if (this.defaultReadTimeout.compareTo(this.maxReadTimeout) > 0) {
            throw new IllegalArgumentException("defaultReadTimeout 不能大于 maxReadTimeout");
        }
        if (builder.maxRedirects < 0 || builder.maxRedirects > 20) {
            throw new IllegalArgumentException("maxRedirects 必须在 0..20 之间");
        }
        if (builder.maxResponseBodyBytes < 1024) {
            throw new IllegalArgumentException("maxResponseBodyBytes 不能小于 1024 字节");
        }
        if (builder.logBodyPreviewChars < 0) {
            throw new IllegalArgumentException("logBodyPreviewChars 不能为负数");
        }
        this.maxRedirects = builder.maxRedirects;
        this.maxResponseBodyBytes = builder.maxResponseBodyBytes;
        this.logBodyPreviewChars = builder.logBodyPreviewChars;
        this.envLookup = Objects.requireNonNull(builder.envLookup, "envLookup 不能为空");
        this.allowedEnvPrefixes = HttpSecretProtector.normalizeAllowedEnvPrefixes(builder.allowedEnvPrefixes);
    }

    public static HttpJobConfig defaults() {
        return builder().build();
    }

    public static Builder builder() {
        return new Builder();
    }

    /**
     * 显式隔离的出口 {@code WorkerGroup}；为空字符串时自动继承所在 {@code JobEngineConfig.workerGroup()}。
     *
     * @return 工作组名称或空字符串
     */
    public String workerGroup() {
        return workerGroup;
    }

    public SsrfGuard ssrfGuard() {
        return ssrfGuard;
    }

    public Duration defaultConnectTimeout() {
        return defaultConnectTimeout;
    }

    public Duration maxConnectTimeout() {
        return maxConnectTimeout;
    }

    public Duration defaultReadTimeout() {
        return defaultReadTimeout;
    }

    public Duration maxReadTimeout() {
        return maxReadTimeout;
    }

    public int maxRedirects() {
        return maxRedirects;
    }

    public int maxResponseBodyBytes() {
        return maxResponseBodyBytes;
    }

    public int logBodyPreviewChars() {
        return logBodyPreviewChars;
    }

    public Function<String, String> envLookup() {
        return envLookup;
    }

    /**
     * 允许 {@code HttpJob} 占位符解析的环境变量白名单前缀（大小写敏感，默认 {@code ["ATENG_JOB_HTTP_SECRET_"]}；
     * 空列表表示彻底禁用所有环境变量占位符）。
     *
     * @return 不可变白名单前缀列表
     */
    public List<String> allowedEnvPrefixes() {
        return allowedEnvPrefixes;
    }

    private static Duration requirePositive(Duration duration, String name) {
        if (duration == null || duration.isZero() || duration.isNegative()) {
            throw new IllegalArgumentException(name + " 必须大于 0");
        }
        return duration;
    }

    public static final class Builder {

        private String workerGroup = "";
        private SsrfGuard ssrfGuard = SsrfGuard.defaultStrict();
        private Duration defaultConnectTimeout = DEFAULT_CONNECT_TIMEOUT;
        private Duration maxConnectTimeout = DEFAULT_MAX_CONNECT_TIMEOUT;
        private Duration defaultReadTimeout = DEFAULT_READ_TIMEOUT;
        private Duration maxReadTimeout = DEFAULT_MAX_READ_TIMEOUT;
        private int maxRedirects = DEFAULT_MAX_REDIRECTS;
        private int maxResponseBodyBytes = DEFAULT_MAX_RESPONSE_BODY_BYTES;
        private int logBodyPreviewChars = DEFAULT_LOG_BODY_PREVIEW_CHARS;
        private Function<String, String> envLookup = System::getenv;
        private List<String> allowedEnvPrefixes = HttpSecretProtector.DEFAULT_ALLOWED_ENV_PREFIXES;

        private Builder() {
        }

        public Builder workerGroup(String workerGroup) {
            this.workerGroup = workerGroup == null ? "" : workerGroup.trim();
            return this;
        }

        public Builder ssrfGuard(SsrfGuard ssrfGuard) {
            this.ssrfGuard = Objects.requireNonNull(ssrfGuard, "ssrfGuard 不能为空");
            return this;
        }

        public Builder defaultConnectTimeout(Duration defaultConnectTimeout) {
            this.defaultConnectTimeout = defaultConnectTimeout;
            return this;
        }

        public Builder maxConnectTimeout(Duration maxConnectTimeout) {
            this.maxConnectTimeout = maxConnectTimeout;
            return this;
        }

        public Builder defaultReadTimeout(Duration defaultReadTimeout) {
            this.defaultReadTimeout = defaultReadTimeout;
            return this;
        }

        public Builder maxReadTimeout(Duration maxReadTimeout) {
            this.maxReadTimeout = maxReadTimeout;
            return this;
        }

        public Builder maxRedirects(int maxRedirects) {
            this.maxRedirects = maxRedirects;
            return this;
        }

        public Builder maxResponseBodyBytes(int maxResponseBodyBytes) {
            this.maxResponseBodyBytes = maxResponseBodyBytes;
            return this;
        }

        public Builder logBodyPreviewChars(int logBodyPreviewChars) {
            this.logBodyPreviewChars = logBodyPreviewChars;
            return this;
        }

        public Builder envLookup(Function<String, String> envLookup) {
            this.envLookup = Objects.requireNonNull(envLookup, "envLookup 不能为空");
            return this;
        }

        /**
         * 配置允许解析的环境变量白名单前缀集合（大小写敏感，禁止空白与通配符 {@code *}；传空集合表示禁用全部占位符）。
         *
         * @param allowedEnvPrefixes 白名单前缀集合（不可为 {@code null}）
         * @return 当前构建器
         */
        public Builder allowedEnvPrefixes(Collection<String> allowedEnvPrefixes) {
            this.allowedEnvPrefixes = HttpSecretProtector.normalizeAllowedEnvPrefixes(allowedEnvPrefixes);
            return this;
        }

        /**
         * 便捷可变参重载：配置允许解析的环境变量白名单前缀（不传参数表示空集合即禁用全部占位符）。
         *
         * @param allowedEnvPrefixes 白名单前缀数组
         * @return 当前构建器
         */
        public Builder allowedEnvPrefixes(String... allowedEnvPrefixes) {
            return allowedEnvPrefixes(allowedEnvPrefixes == null ? null : Arrays.asList(allowedEnvPrefixes));
        }

        public HttpJobConfig build() {
            return new HttpJobConfig(this);
        }
    }
}
