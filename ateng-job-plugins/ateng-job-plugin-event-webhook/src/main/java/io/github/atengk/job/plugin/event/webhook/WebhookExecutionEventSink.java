package io.github.atengk.job.plugin.event.webhook;

import io.github.atengk.job.core.event.AsyncExecutionEventSink;
import io.github.atengk.job.core.event.EventDeliveryMetrics;
import io.github.atengk.job.core.event.ExecutionEventJsonSerializer;
import io.github.atengk.job.core.event.NonRetryableEventDeliveryException;
import io.github.atengk.job.core.model.ExecutionEvent;
import io.github.atengk.job.core.security.SsrfBlockedException;
import io.github.atengk.job.core.security.SsrfGuard;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.lang.reflect.Method;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * 接缝四纯 JDK 17 Webhook 旁路事件推送插件实现（零第三方 HTTP/JSON SDK，零 {@code synchronized}）。
 *
 * <p>核心投递链路：</p>
 * <ol>
 *   <li>继承 {@link AsyncExecutionEventSink}，享有界内存队列、白名单过滤、非阻塞背压降级、指数退避重试与优雅排空；</li>
 *   <li>每次出网建连及每一次受控重定向前均强制调用内置 {@link SsrfGuard} 实时 DNS 校验，阻断回环、私有内网与云元数据地址，
 *       命中阻断时立即按 {@link NonRetryableEventDeliveryException} 快速失败；</li>
 *   <li>使用 JDK 17 原生 {@link HttpClient}（{@link HttpClient.Redirect#NEVER}）配合有界 {@link BoundedBodySubscriber}
 *       单向发送标准 {@link ExecutionEvent} JSON 载荷：全阶段受 {@code requestTimeout} 异步超时约束防慢速 Body 挂死，
 *       2xx 响应在 16 KiB 内静默排空以复用 Keep-Alive 连接池，非 2xx 仅截取前 512 字节诊断摘要防 OOM；</li>
 *   <li>仅允许 {@code 307}/{@code 308} 保留方法与 JSON 载荷的受控重定向（拒绝 {@code 301}/{@code 302}/{@code 303}
 *       防止静默转 {@code GET} 丢失事件体），跨域重定向自动剥离敏感头与签名头，错误日志擦除查询串与密钥。</li>
 * </ol>
 *
 * @author Ateng
 * @since 2026-12-29
 */
public final class WebhookExecutionEventSink extends AsyncExecutionEventSink {

    /**
     * 指标与日志中的通道名称标识。
     */
    public static final String CHANNEL_NAME = "webhook";

    /**
     * 标准事件类型附加请求头。
     */
    public static final String EVENT_TYPE_HEADER = "X-Ateng-Job-Event";

    /**
     * 标准执行实例 ID 附加请求头。
     */
    public static final String EXECUTION_ID_HEADER = "X-Ateng-Job-Execution-Id";

    private static final String DEFAULT_CONTENT_TYPE = "application/json; charset=UTF-8";
    private static final String DEFAULT_USER_AGENT = "ateng-job-event-webhook";
    private static final Set<Integer> PAYLOAD_PRESERVING_REDIRECTS = Set.of(307, 308);
    private static final Set<Integer> ALL_REDIRECTS = Set.of(301, 302, 303, 307, 308);
    private static final int MAX_2XX_DRAIN_BYTES = 16 * 1024;
    private static final int MAX_ERROR_BODY_BYTES = 512;

    private final WebhookEventConfig config;
    private final SsrfGuard ssrfGuard;
    private final HttpClient httpClient;

    public WebhookExecutionEventSink(WebhookEventConfig config) {
        this(config, EventDeliveryMetrics.noop());
    }

    public WebhookExecutionEventSink(WebhookEventConfig config, EventDeliveryMetrics metrics) {
        super(CHANNEL_NAME, Objects.requireNonNull(config, "config 不能为空").dispatchConfig(), metrics);
        this.config = config;
        this.ssrfGuard = new SsrfGuard(config.ssrfPolicy(), config.dnsResolver());
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(config.connectTimeout())
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
        try {
            startDispatchers();
        } catch (RuntimeException | Error ex) {
            closeHttpClientIfSupported(this.httpClient);
            throw ex;
        }
    }

    public WebhookEventConfig config() {
        return config;
    }

    @Override
    protected void deliver(ExecutionEvent event) throws Exception {
        byte[] payload = ExecutionEventJsonSerializer.toUtf8Bytes(event);
        String signatureValue = config.hasSigningSecret()
                ? WebhookSignatureSigner.sign(payload, config.signingSecret())
                : null;

        URI currentUri = config.uri();
        String currentMethod = config.method();
        Map<String, String> currentHeaders = buildInitialHeaders(event, signatureValue);
        int redirectCount = 0;

        while (true) {
            // 1. 建连前与每一次重定向前强制执行实时 DNS + 防 SSRF 纵深校验
            try {
                ssrfGuard.validate(currentUri);
            } catch (SsrfBlockedException ex) {
                throw new NonRetryableEventDeliveryException(
                        "Webhook 请求被防 SSRF 护栏拦截: target=" + ex.getSanitizedTarget() + ", reason=" + ex.getReason(),
                        ex
                );
            }

            // 2. 构建并发送单向 HTTP 请求（使用有界 BodySubscriber 确保读体全程受 requestTimeout 管控且复用 Keep-Alive）
            HttpRequest request;
            try {
                request = buildHttpRequest(currentUri, currentMethod, currentHeaders, payload);
            } catch (IllegalArgumentException ex) {
                throw new NonRetryableEventDeliveryException(
                        "Webhook 请求构造非法: target=" + SsrfGuard.sanitizeUriForMessage(currentUri), ex);
            }

            HttpResponse<String> response;
            long requestTimeoutMs = Math.max(1L, config.requestTimeout().toMillis());
            CompletableFuture<HttpResponse<String>> future =
                    httpClient.sendAsync(request, WebhookExecutionEventSink::createBoundedBodySubscriber);
            try {
                // 使用 sendAsync + get(requestTimeout) 确保响应头到达后的慢速 Body 同样严格受 requestTimeout 约束
                response = future.get(requestTimeoutMs, TimeUnit.MILLISECONDS);
            } catch (TimeoutException ex) {
                future.cancel(true);
                throw new IOException("Webhook 响应超时(" + requestTimeoutMs + "ms): target="
                        + SsrfGuard.sanitizeUriForMessage(currentUri), ex);
            } catch (InterruptedException ex) {
                future.cancel(true);
                Thread.currentThread().interrupt();
                throw ex;
            } catch (ExecutionException ex) {
                Throwable cause = ex.getCause();
                if (cause instanceof IOException ioEx) {
                    throw new IOException(scrubSensitiveText(ioEx.getMessage(), currentUri), ioEx);
                }
                if (cause instanceof InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    throw ie;
                }
                if (cause instanceof RuntimeException re) {
                    throw re;
                }
                if (cause instanceof Error err) {
                    throw err;
                }
                throw new IOException(
                        scrubSensitiveText(cause == null ? ex.getMessage() : cause.getMessage(), currentUri),
                        cause
                );
            }

            int statusCode = response.statusCode();
            String bodySnippet = response.body() == null ? "" : response.body();

            // 3. 2xx 判定投递成功
            if (statusCode >= 200 && statusCode <= 299) {
                return;
            }

            // 4. 3xx 处理：仅 307/308 可保留原方法与 JSON 载荷进行受控重定向；301/302/303 拒绝防止静默丢载荷
            if (ALL_REDIRECTS.contains(statusCode)) {
                if (!PAYLOAD_PRESERVING_REDIRECTS.contains(statusCode)) {
                    throw new NonRetryableEventDeliveryException(
                            "Webhook 收到非保载荷重定向响应(仅允许 307/308): status=" + statusCode
                                    + ", target=" + SsrfGuard.sanitizeUriForMessage(currentUri));
                }
                String location = response.headers().firstValue("Location").orElse(null);
                if (config.maxRedirects() > 0 && redirectCount < config.maxRedirects()
                        && location != null && !location.isBlank()) {
                    URI nextUri;
                    try {
                        nextUri = currentUri.resolve(location.trim());
                    } catch (IllegalArgumentException ex) {
                        throw new NonRetryableEventDeliveryException(
                                "Webhook 重定向 Location 地址非法: status=" + statusCode);
                    }
                    if (nextUri.getRawUserInfo() != null) {
                        throw new NonRetryableEventDeliveryException(
                                "Webhook 重定向目标禁止内嵌用户信息: status=" + statusCode);
                    }
                    redirectCount++;
                    if (!isSameOrigin(currentUri, nextUri)) {
                        stripSensitiveHeaders(currentHeaders, config.signatureHeader());
                    }
                    currentUri = nextUri;
                    continue;
                }
                throw new NonRetryableEventDeliveryException(
                        "Webhook 收到重定向响应但未允许跟随或超过上限(maxRedirects=" + config.maxRedirects()
                                + "): status=" + statusCode + ", target=" + SsrfGuard.sanitizeUriForMessage(currentUri));
            }

            // 5. 408 / 429 / 5xx 视为瞬时故障交由基座指数退避重试；其他 4xx 快速失败
            String errorDetail = "Webhook 响应异常: status=" + statusCode
                    + ", target=" + SsrfGuard.sanitizeUriForMessage(currentUri)
                    + (bodySnippet.isEmpty() ? "" : ", body=" + bodySnippet);
            if (statusCode == 408 || statusCode == 429 || statusCode >= 500) {
                throw new IOException(errorDetail);
            }
            throw new NonRetryableEventDeliveryException(errorDetail);
        }
    }

    @Override
    protected void closeResources() {
        closeHttpClientIfSupported(httpClient);
    }

    private Map<String, String> buildInitialHeaders(ExecutionEvent event, String signatureValue) {
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("Content-Type", DEFAULT_CONTENT_TYPE);
        headers.put("User-Agent", DEFAULT_USER_AGENT);
        if (event.type() != null) {
            headers.put(EVENT_TYPE_HEADER, event.type().name());
        }
        String sanitizedExecutionId = sanitizeHeaderValue(event.executionId());
        if (!sanitizedExecutionId.isEmpty()) {
            headers.put(EXECUTION_ID_HEADER, sanitizedExecutionId);
        }
        // 合并用户自定义静态请求头（不区分大小写覆盖已有默认值，但签名开启时保护签名头不被静态值误盖）
        for (Map.Entry<String, String> entry : config.headers().entrySet()) {
            String key = entry.getKey();
            if (signatureValue != null && key.equalsIgnoreCase(config.signatureHeader())) {
                continue;
            }
            removeHeaderIgnoreCase(headers, key);
            headers.put(key, entry.getValue());
        }
        if (signatureValue != null) {
            removeHeaderIgnoreCase(headers, config.signatureHeader());
            headers.put(config.signatureHeader(), signatureValue);
        }
        return headers;
    }

    private HttpRequest buildHttpRequest(URI uri,
                                         String method,
                                         Map<String, String> headers,
                                         byte[] payload) {
        HttpRequest.Builder builder = HttpRequest.newBuilder(uri)
                .timeout(config.requestTimeout());
        for (Map.Entry<String, String> entry : headers.entrySet()) {
            builder.header(entry.getKey(), entry.getValue());
        }
        builder.method(method, HttpRequest.BodyPublishers.ofByteArray(payload));
        return builder.build();
    }

    private String scrubSensitiveText(String message, URI uri) {
        String safeTarget = SsrfGuard.sanitizeUriForMessage(uri);
        if (message == null || message.isBlank()) {
            return "Webhook I/O 失败: target=" + safeTarget;
        }
        String cleaned = message;
        if (uri != null && uri.getRawQuery() != null && !uri.getRawQuery().isEmpty()) {
            cleaned = cleaned.replace(uri.getRawQuery(), "***");
        }
        if (config.uri().getRawQuery() != null && !config.uri().getRawQuery().isEmpty()) {
            cleaned = cleaned.replace(config.uri().getRawQuery(), "***");
        }
        if (config.signingSecret() != null && !config.signingSecret().isEmpty()) {
            cleaned = cleaned.replace(config.signingSecret(), "***");
        }
        return sanitizeControlChars(cleaned);
    }

    private static HttpResponse.BodySubscriber<String> createBoundedBodySubscriber(HttpResponse.ResponseInfo info) {
        int status = info.statusCode();
        if (status >= 200 && status <= 299) {
            return new BoundedBodySubscriber(MAX_2XX_DRAIN_BYTES, false);
        }
        return new BoundedBodySubscriber(MAX_ERROR_BODY_BYTES, true);
    }

    private static String sanitizeHeaderValue(String value) {
        if (value == null || value.isBlank()) {
            return "";
        }
        StringBuilder sb = new StringBuilder(value.length());
        for (int i = 0; i < value.length(); i++) {
            char ch = value.charAt(i);
            if (ch >= 0x20 && ch != 0x7f) {
                sb.append(ch);
            }
        }
        return sb.toString().trim();
    }

    private static String sanitizeControlChars(String text) {
        if (text == null || text.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder(text.length());
        for (int i = 0; i < text.length(); i++) {
            char ch = text.charAt(i);
            if (ch < 0x20 || ch == 0x7f) {
                sb.append(' ');
            } else {
                sb.append(ch);
            }
        }
        return sb.toString().trim();
    }

    private static boolean isSameOrigin(URI a, URI b) {
        if (a == null || b == null) {
            return false;
        }
        String schemeA = a.getScheme() == null ? "" : a.getScheme().toLowerCase(Locale.ROOT);
        String schemeB = b.getScheme() == null ? "" : b.getScheme().toLowerCase(Locale.ROOT);
        String hostA = a.getHost() == null ? "" : a.getHost().toLowerCase(Locale.ROOT);
        String hostB = b.getHost() == null ? "" : b.getHost().toLowerCase(Locale.ROOT);
        return schemeA.equals(schemeB) && hostA.equals(hostB) && effectivePort(a) == effectivePort(b);
    }

    private static int effectivePort(URI uri) {
        if (uri.getPort() > 0) {
            return uri.getPort();
        }
        return "https".equalsIgnoreCase(uri.getScheme()) ? 443 : 80;
    }

    private static void stripSensitiveHeaders(Map<String, String> headers, String signatureHeader) {
        headers.entrySet().removeIf(entry ->
                WebhookEventConfig.isSensitiveHeader(entry.getKey())
                        || entry.getKey().equalsIgnoreCase(signatureHeader)
        );
    }

    private static void removeHeaderIgnoreCase(Map<String, String> headers, String targetKey) {
        headers.entrySet().removeIf(entry -> entry.getKey().equalsIgnoreCase(targetKey));
    }

    private static void closeHttpClientIfSupported(HttpClient client) {
        if (client == null) {
            return;
        }
        try {
            // JDK 21+ 优先使用有界 shutdownNow + awaitTermination，避免 close() 在异常连接上无限阻塞停机
            Method shutdownNow = HttpClient.class.getMethod("shutdownNow");
            shutdownNow.invoke(client);
            Method awaitTermination = HttpClient.class.getMethod("awaitTermination", Duration.class);
            awaitTermination.invoke(client, Duration.ofSeconds(1));
        } catch (NoSuchMethodException ignored) {
            // JDK 17 HttpClient 尚未提供 shutdownNow/close，属正常现象
        } catch (Exception ignored) {
            // 释放阶段兜底静默，避免打断停机链路
        }
    }

    /**
     * 有界 HTTP 响应体订阅器（全程受 {@code HttpRequest.timeout()} 异步管控，按需逐片背压防 OOM）。
     *
     * <p>2xx 模式在上限（16 KiB）内静默排空以保留 HTTP/1.1 Keep-Alive 与 HTTP/2 连接复用；
     * 非 2xx 模式仅保留前 512 字节并清洗全部控制字符作为排障摘要，触达上限立即取消订阅。</p>
     */
    private static final class BoundedBodySubscriber implements HttpResponse.BodySubscriber<String> {

        private final int maxBytes;
        private final boolean captureSnippet;
        private final ByteArrayOutputStream captured;
        private final CompletableFuture<String> result = new CompletableFuture<>();
        private Flow.Subscription subscription;
        private int totalRead;

        private BoundedBodySubscriber(int maxBytes, boolean captureSnippet) {
            this.maxBytes = maxBytes;
            this.captureSnippet = captureSnippet;
            this.captured = captureSnippet ? new ByteArrayOutputStream(Math.min(maxBytes, 512)) : null;
        }

        @Override
        public CompletionStage<String> getBody() {
            return result;
        }

        @Override
        public void onSubscribe(Flow.Subscription subscription) {
            this.subscription = subscription;
            subscription.request(1L);
        }

        @Override
        public void onNext(List<ByteBuffer> items) {
            if (result.isDone()) {
                return;
            }
            for (ByteBuffer buffer : items) {
                int remaining = buffer.remaining();
                if (remaining <= 0) {
                    continue;
                }
                int allowed = maxBytes - totalRead;
                if (allowed <= 0) {
                    cancelAndComplete();
                    return;
                }
                int toConsume = Math.min(remaining, allowed);
                if (captureSnippet) {
                    byte[] chunk = new byte[toConsume];
                    buffer.get(chunk);
                    captured.write(chunk, 0, chunk.length);
                } else {
                    buffer.position(buffer.position() + toConsume);
                }
                totalRead += toConsume;
                if (totalRead >= maxBytes) {
                    cancelAndComplete();
                    return;
                }
            }
            if (subscription != null) {
                subscription.request(1L);
            }
        }

        @Override
        public void onError(Throwable throwable) {
            if (!result.isDone()) {
                result.completeExceptionally(throwable);
            }
        }

        @Override
        public void onComplete() {
            if (!result.isDone()) {
                result.complete(formatCaptured());
            }
        }

        private void cancelAndComplete() {
            if (subscription != null) {
                subscription.cancel();
            }
            result.complete(formatCaptured());
        }

        private String formatCaptured() {
            if (!captureSnippet || captured == null || captured.size() == 0) {
                return "";
            }
            return sanitizeControlChars(captured.toString(StandardCharsets.UTF_8));
        }
    }
}
