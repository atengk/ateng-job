package io.github.atengk.job.plugin.event.webhook;

import io.github.atengk.job.core.event.AsyncEventDispatchConfig;
import io.github.atengk.job.core.security.DnsResolver;
import io.github.atengk.job.core.security.SsrfGuard;
import io.github.atengk.job.core.security.SsrfPolicy;

import java.net.URI;
import java.time.Duration;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * 接缝四纯 JDK Webhook 旁路事件插件不可变配置。
 *
 * <p>默认开启严格防 SSRF 策略（{@link SsrfPolicy#defaultStrict()}）并禁止自动重定向（{@code maxRedirects = 0}）；
 * 所有 URL、自定义静态请求头与签名密钥均在 {@code trim} 前严检控制字符，禁止在 URL 中嵌入 {@code userinfo}，
 * 且异常消息与 {@link #toString()} 对查询串、签名密钥及敏感请求头执行脱敏，严防凭据泄漏至日志。</p>
 *
 * @author Ateng
 * @since 2026-12-29
 */
public final class WebhookEventConfig {

    // ===== 1. 默认参数与受限协议头常量 =====

    /** 默认 HTTP 推送方法（{@code POST}）。 */
    public static final String DEFAULT_METHOD = "POST";
    /** 默认 HTTP TCP 建连超时（5s）。 */
    public static final Duration DEFAULT_CONNECT_TIMEOUT = Duration.ofSeconds(5);
    /** 默认单次 HTTP 推送请求超时（10s，涵盖响应头与有界响应体）。 */
    public static final Duration DEFAULT_REQUEST_TIMEOUT = Duration.ofSeconds(10);
    /** 默认允许跟随的 HTTP 重定向最大跳数（0，禁止自动重定向）。 */
    public static final int DEFAULT_MAX_REDIRECTS = 0;
    /** 允许配置的重定向跳数上限（5）。 */
    public static final int MAX_ALLOWED_REDIRECTS = 5;

    private static final Set<String> ALLOWED_METHODS = Set.of("POST", "PUT");

    /**
     * JDK {@code java.net.http.HttpRequest} 禁止用户覆盖的受限协议头名称集合（小写）。
     */
    private static final Set<String> RESTRICTED_HEADERS = Set.of(
            "connection", "content-length", "expect", "host", "upgrade", "transfer-encoding"
    );

    private final URI uri;
    private final String method;
    private final Map<String, String> headers;
    private final String signingSecret;
    private final String signatureHeader;
    private final Duration connectTimeout;
    private final Duration requestTimeout;
    private final int maxRedirects;
    private final SsrfPolicy ssrfPolicy;
    private final DnsResolver dnsResolver;
    private final AsyncEventDispatchConfig dispatchConfig;

    // ===== 2. 构造与安全校验 =====

    private WebhookEventConfig(Builder builder) {
        String rawUrl = validateNoControlChars(builder.url, "url");
        if (rawUrl == null || rawUrl.isBlank()) {
            throw new IllegalArgumentException("Webhook 目标 url 不能为空");
        }
        URI parsedUri;
        try {
            parsedUri = URI.create(rawUrl.trim());
        } catch (IllegalArgumentException ex) {
            // 不回显原始 URL 文本，防止含 ?token=... 的非法 URL 将凭据泄入异常日志
            throw new IllegalArgumentException("Webhook 目标 url 格式非法（请检查协议、主机名与转义字符）");
        }
        String scheme = parsedUri.getScheme();
        if (scheme == null || (!scheme.equalsIgnoreCase("http") && !scheme.equalsIgnoreCase("https"))) {
            throw new IllegalArgumentException("Webhook 目标 url 仅支持 http/https 协议，实际: " + scheme);
        }
        if (parsedUri.getRawUserInfo() != null) {
            throw new IllegalArgumentException("Webhook 目标 url 禁止内嵌用户信息（user:pass@），请改用自定义 Authorization 请求头");
        }
        if (parsedUri.getHost() == null || parsedUri.getHost().isBlank()) {
            throw new IllegalArgumentException("Webhook 目标 url 缺少有效主机名");
        }

        String rawMethod = validateNoControlChars(builder.method, "method");
        String normalizedMethod = (rawMethod == null || rawMethod.isBlank())
                ? DEFAULT_METHOD
                : rawMethod.trim().toUpperCase(Locale.ROOT);
        if (!ALLOWED_METHODS.contains(normalizedMethod)) {
            throw new IllegalArgumentException("Webhook 仅支持 POST/PUT 方法，实际: " + normalizedMethod);
        }

        Map<String, String> validatedHeaders = new LinkedHashMap<>();
        for (Map.Entry<String, String> entry : builder.headers.entrySet()) {
            String headerName = validateHeaderName(entry.getKey(), "headers 键");
            String headerValue = validateNoControlChars(entry.getValue(), "headers[" + headerName + "]");
            if (headerValue == null) {
                throw new IllegalArgumentException("headers[" + headerName + "] 的值不能为空");
            }
            validatedHeaders.put(headerName, headerValue);
        }

        String secret = builder.signingSecret;
        if (secret != null && !secret.isEmpty()) {
            WebhookSignatureSigner.validateSecret(secret);
        } else {
            secret = null;
        }

        String validatedSigHeader = validateHeaderName(
                builder.signatureHeader == null || builder.signatureHeader.isBlank()
                        ? WebhookSignatureSigner.DEFAULT_SIGNATURE_HEADER
                        : builder.signatureHeader,
                "signatureHeader"
        );

        Objects.requireNonNull(builder.connectTimeout, "connectTimeout 不能为空");
        Objects.requireNonNull(builder.requestTimeout, "requestTimeout 不能为空");
        if (builder.connectTimeout.isZero() || builder.connectTimeout.isNegative()) {
            throw new IllegalArgumentException("connectTimeout 必须大于 0");
        }
        if (builder.requestTimeout.isZero() || builder.requestTimeout.isNegative()) {
            throw new IllegalArgumentException("requestTimeout 必须大于 0");
        }
        if (builder.maxRedirects < 0 || builder.maxRedirects > MAX_ALLOWED_REDIRECTS) {
            throw new IllegalArgumentException(
                    "maxRedirects 必须在 0.." + MAX_ALLOWED_REDIRECTS + " 之间，实际: " + builder.maxRedirects);
        }

        this.uri = parsedUri;
        this.method = normalizedMethod;
        this.headers = Collections.unmodifiableMap(validatedHeaders);
        this.signingSecret = secret;
        this.signatureHeader = validatedSigHeader;
        this.connectTimeout = builder.connectTimeout;
        this.requestTimeout = builder.requestTimeout;
        this.maxRedirects = builder.maxRedirects;
        this.ssrfPolicy = Objects.requireNonNull(builder.ssrfPolicy, "ssrfPolicy 不能为空");
        this.dnsResolver = Objects.requireNonNull(builder.dnsResolver, "dnsResolver 不能为空");
        this.dispatchConfig = Objects.requireNonNull(builder.dispatchConfig, "dispatchConfig 不能为空");
    }

    // ===== 3. 工厂、访问器与脱敏辅助 =====

    /**
     * 创建新的 Webhook 事件配置构建器。
     *
     * @param url 目标 HTTP/HTTPS 地址
     * @return 构建器实例
     */
    public static Builder builder(String url) {
        return new Builder(url);
    }

    public URI uri() {
        return uri;
    }

    /**
     * 返回剥离用户信息与查询串的脱敏目标地址，安全用于启动与告警日志。
     *
     * @return 脱敏后的 {@code scheme://host[:port]/path}
     */
    public String sanitizedUrl() {
        return SsrfGuard.sanitizeUriForMessage(uri);
    }

    public String method() {
        return method;
    }

    public Map<String, String> headers() {
        return headers;
    }

    public String signingSecret() {
        return signingSecret;
    }

    public boolean hasSigningSecret() {
        return signingSecret != null;
    }

    public String signatureHeader() {
        return signatureHeader;
    }

    public Duration connectTimeout() {
        return connectTimeout;
    }

    public Duration requestTimeout() {
        return requestTimeout;
    }

    public int maxRedirects() {
        return maxRedirects;
    }

    public SsrfPolicy ssrfPolicy() {
        return ssrfPolicy;
    }

    public DnsResolver dnsResolver() {
        return dnsResolver;
    }

    public AsyncEventDispatchConfig dispatchConfig() {
        return dispatchConfig;
    }

    /**
     * 判断请求头名称是否属于敏感头（用于日志脱敏与跨域重定向剥离）。
     *
     * @param headerName 请求头名称
     * @return 敏感头返回 {@code true}
     */
    static boolean isSensitiveHeader(String headerName) {
        if (headerName == null) {
            return false;
        }
        String lower = headerName.toLowerCase(Locale.ROOT);
        return lower.equals("authorization")
                || lower.equals("proxy-authorization")
                || lower.equals("cookie")
                || lower.contains("x-auth")
                || lower.contains("token")
                || lower.contains("secret")
                || lower.contains("password")
                || lower.contains("api-key")
                || lower.contains("apikey")
                || lower.contains("access-key")
                || lower.contains("accesskey")
                || lower.contains("private-key")
                || lower.contains("credential")
                || lower.contains("signature");
    }

    @Override
    public String toString() {
        Map<String, String> maskedHeaders = new LinkedHashMap<>();
        for (Map.Entry<String, String> entry : headers.entrySet()) {
            maskedHeaders.put(entry.getKey(), isSensitiveHeader(entry.getKey()) ? "***" : entry.getValue());
        }
        return "WebhookEventConfig{"
                + "url='" + sanitizedUrl() + '\''
                + ", method='" + method + '\''
                + ", headers=" + maskedHeaders
                + ", signingSecret=" + (signingSecret != null ? "<configured>" : "<none>")
                + ", signatureHeader='" + signatureHeader + '\''
                + ", connectTimeout=" + connectTimeout
                + ", requestTimeout=" + requestTimeout
                + ", maxRedirects=" + maxRedirects
                + ", blockCloudMetadata=" + ssrfPolicy.blockCloudMetadata()
                + ", dispatchConfig=" + dispatchConfig
                + '}';
    }

    private static String validateNoControlChars(String raw, String fieldName) {
        if (raw == null) {
            return null;
        }
        for (int i = 0; i < raw.length(); i++) {
            char ch = raw.charAt(i);
            if (ch < 0x20 || ch == 0x7f) {
                throw new IllegalArgumentException(fieldName + " 严禁包含换行符或控制字符");
            }
        }
        return raw;
    }

    private static String validateHeaderName(String rawName, String fieldName) {
        validateNoControlChars(rawName, fieldName);
        if (rawName == null || rawName.isBlank()) {
            throw new IllegalArgumentException(fieldName + " 不能为空");
        }
        String trimmed = rawName.trim();
        for (int i = 0; i < trimmed.length(); i++) {
            char ch = trimmed.charAt(i);
            if (!isTokenChar(ch)) {
                throw new IllegalArgumentException(fieldName + " 包含非法 HTTP Token 字符: " + trimmed);
            }
        }
        if (RESTRICTED_HEADERS.contains(trimmed.toLowerCase(Locale.ROOT))) {
            throw new IllegalArgumentException(fieldName + " 不允许覆盖受限 HTTP 头: " + trimmed);
        }
        return trimmed;
    }

    private static boolean isTokenChar(char ch) {
        if (ch >= 'a' && ch <= 'z') {
            return true;
        }
        if (ch >= 'A' && ch <= 'Z') {
            return true;
        }
        if (ch >= '0' && ch <= '9') {
            return true;
        }
        return ch == '!' || ch == '#' || ch == '$' || ch == '%' || ch == '&'
                || ch == '\'' || ch == '*' || ch == '+' || ch == '-' || ch == '.'
                || ch == '^' || ch == '_' || ch == '`' || ch == '|' || ch == '~';
    }

    // ===== 4. 构建器 =====

    public static final class Builder {

        private final String url;
        private String method = DEFAULT_METHOD;
        private final Map<String, String> headers = new LinkedHashMap<>();
        private String signingSecret;
        private String signatureHeader = WebhookSignatureSigner.DEFAULT_SIGNATURE_HEADER;
        private Duration connectTimeout = DEFAULT_CONNECT_TIMEOUT;
        private Duration requestTimeout = DEFAULT_REQUEST_TIMEOUT;
        private int maxRedirects = DEFAULT_MAX_REDIRECTS;
        private SsrfPolicy ssrfPolicy = SsrfPolicy.defaultStrict();
        private DnsResolver dnsResolver = DnsResolver.systemDefault();
        private AsyncEventDispatchConfig dispatchConfig = AsyncEventDispatchConfig.defaults();

        private Builder(String url) {
            this.url = url;
        }

        public Builder method(String method) {
            this.method = method;
            return this;
        }

        public Builder header(String name, String value) {
            this.headers.put(name, value);
            return this;
        }

        public Builder headers(Map<String, String> headers) {
            if (headers != null) {
                this.headers.putAll(headers);
            }
            return this;
        }

        public Builder signingSecret(String signingSecret) {
            this.signingSecret = signingSecret;
            return this;
        }

        public Builder signatureHeader(String signatureHeader) {
            this.signatureHeader = signatureHeader;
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

        public Builder maxRedirects(int maxRedirects) {
            this.maxRedirects = maxRedirects;
            return this;
        }

        public Builder ssrfPolicy(SsrfPolicy ssrfPolicy) {
            this.ssrfPolicy = ssrfPolicy;
            return this;
        }

        public Builder dnsResolver(DnsResolver dnsResolver) {
            this.dnsResolver = dnsResolver;
            return this;
        }

        public Builder dispatchConfig(AsyncEventDispatchConfig dispatchConfig) {
            this.dispatchConfig = dispatchConfig;
            return this;
        }

        public WebhookEventConfig build() {
            return new WebhookEventConfig(this);
        }
    }
}
