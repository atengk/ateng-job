package io.github.atengk.job.plugin.log.loki;

import io.github.atengk.job.core.exception.AtengJobException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.nio.charset.StandardCharsets;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

/**
 * 基于纯 JDK 17 {@link HttpClient} 与 {@link WebSocket} 的 Grafana Loki 3.0+ 轻量网络客户端。
 *
 * <p>零第三方 HTTP/WebSocket SDK 依赖、零 {@code synchronized}：
 * <ul>
 *   <li>统一注入 {@code Authorization}（Basic/Bearer）与 {@code X-Scope-OrgID} 多租户头；</li>
 *   <li>{@code /loki/api/v1/push} 支持可选 GZIP 压缩，以及 429/5xx/瞬态网络错误短指数退避重试；</li>
 *   <li>{@code /loki/api/v1/query_range} 限制单响应体上限防大响应 OOM，并透明解压 GZIP 响应；</li>
 *   <li>{@code /loki/api/v1/tail} 走 JDK 17 原生非阻塞 {@link WebSocket} 握手建连，交由上层在握手受阻时无缝降级轮询。</li>
 * </ul>
 * </p>
 *
 * @author Ateng
 * @since 2026-12-29
 */
final class LokiHttpClient implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(LokiHttpClient.class);
    private static final int MAX_RESPONSE_BODY_BYTES = 16 * 1024 * 1024;
    private static final int MAX_DISCARD_BODY_BYTES = 64 * 1024;
    private static final int MAX_ERROR_PREVIEW_CHARS = 512;

    private final LokiLogStoreConfig config;
    private final ExecutorService httpExecutor;
    private final HttpClient httpClient;
    private final AtomicBoolean closed = new AtomicBoolean(false);

    LokiHttpClient(LokiLogStoreConfig config) {
        this.config = Objects.requireNonNull(config, "config 不能为空");
        AtomicInteger seq = new AtomicInteger(1);
        this.httpExecutor = Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r, "ateng-job-loki-http-" + seq.getAndIncrement());
            t.setDaemon(true);
            return t;
        });
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(config.connectTimeout())
                .executor(httpExecutor)
                .build();
    }

    /**
     * 推送结构化日志载荷至 {@code /loki/api/v1/push}，遇网络瞬态故障、429 或 5xx 自动短指数退避重试。
     */
    void push(String jsonPayload) {
        byte[] rawBytes = jsonPayload.getBytes(StandardCharsets.UTF_8);
        byte[] bodyBytes = config.gzipEnabled() ? gzip(rawBytes) : rawBytes;
        URI uri = config.pushUri();

        int maxAttempts = config.maxPushRetries() + 1;
        long backoffMs = Math.max(1L, config.retryInitialBackoff().toMillis());
        Throwable lastError = null;

        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            if (closed.get()) {
                throw new AtengJobException("LokiJobLogStore 已关闭，取消推送");
            }
            HttpRequest.Builder reqBuilder = HttpRequest.newBuilder(uri)
                    .timeout(config.requestTimeout())
                    .header("Content-Type", "application/json; charset=utf-8")
                    .POST(HttpRequest.BodyPublishers.ofByteArray(bodyBytes));
            if (config.gzipEnabled()) {
                reqBuilder.header("Content-Encoding", "gzip");
            }
            applyAuthAndTenantHeaders(reqBuilder);

            try {
                HttpResponse<InputStream> response = httpClient.send(
                        reqBuilder.build(), HttpResponse.BodyHandlers.ofInputStream());
                int status = response.statusCode();
                if (status >= 200 && status < 300) {
                    discardBodyQuietly(response);
                    return;
                }
                String respText = readErrorPreview(response, MAX_ERROR_PREVIEW_CHARS * 4);
                boolean retryable = status == 429 || status >= 500;
                String preview = truncatePreview(respText);
                if (!retryable || attempt >= maxAttempts) {
                    throw new AtengJobException("Loki Push 失败 [endpoint=" + config.sanitizedEndpoint()
                            + ", status=" + status + "]: " + preview);
                }
                lastError = new IOException("HTTP " + status + ": " + preview);
                log.warn("Loki Push 遭遇可重试响应 [endpoint={}, status={}, attempt={}/{}]，{}ms 后重试",
                        config.sanitizedEndpoint(), status, attempt, maxAttempts, backoffMs);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                throw new AtengJobException("Loki Push 被中断 [endpoint=" + config.sanitizedEndpoint() + "]", ex);
            } catch (IOException ex) {
                lastError = ex;
                if (attempt >= maxAttempts) {
                    throw new AtengJobException("Loki Push 网络异常 [endpoint=" + config.sanitizedEndpoint()
                            + ", attempts=" + attempt + "]: " + ex.getMessage(), ex);
                }
                log.warn("Loki Push 网络抖动 [endpoint={}, attempt={}/{}]，{}ms 后重试: {}",
                        config.sanitizedEndpoint(), attempt, maxAttempts, backoffMs, ex.getMessage());
            }

            if (!sleepBackoff(backoffMs)) {
                throw new AtengJobException("Loki Push 退避等待被中断 [endpoint=" + config.sanitizedEndpoint() + "]", lastError);
            }
            backoffMs = Math.min(backoffMs * 2L, 5000L);
        }
    }

    /**
     * 调用 {@code /loki/api/v1/query_range} 拉取指定时间窗内的升序日志 JSON，
     * 遇 429 限流、5xx 瞬态不可用或网络抖动自动短指数退避重试。
     */
    String queryRange(String logQl, long startNs, long endNs, int limit) {
        String queryString = "query=" + urlEncode(logQl)
                + "&start=" + startNs
                + "&end=" + endNs
                + "&limit=" + limit
                + "&direction=FORWARD";
        URI uri = config.queryRangeUri(queryString);

        int maxAttempts = Math.min(config.maxPushRetries(), 3) + 1;
        long backoffMs = Math.max(1L, config.retryInitialBackoff().toMillis());
        Throwable lastError = null;

        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            if (closed.get()) {
                throw new AtengJobException("LokiJobLogStore 已关闭");
            }
            HttpRequest.Builder reqBuilder = HttpRequest.newBuilder(uri)
                    .timeout(config.requestTimeout())
                    .header("Accept", "application/json")
                    .header("Accept-Encoding", "gzip")
                    .GET();
            applyAuthAndTenantHeaders(reqBuilder);

            try {
                HttpResponse<InputStream> response = httpClient.send(
                        reqBuilder.build(), HttpResponse.BodyHandlers.ofInputStream());
                int status = response.statusCode();
                if (status >= 200 && status < 300) {
                    return readBoundedText(response, MAX_RESPONSE_BODY_BYTES);
                }
                String errBody = readErrorPreview(response, MAX_ERROR_PREVIEW_CHARS * 4);
                boolean retryable = status == 429 || status >= 500;
                String preview = truncatePreview(errBody);
                if (!retryable || attempt >= maxAttempts) {
                    throw new AtengJobException("Loki QueryRange 失败 [endpoint=" + config.sanitizedEndpoint()
                            + ", status=" + status + "]: " + preview);
                }
                lastError = new IOException("HTTP " + status + ": " + preview);
                log.warn("Loki QueryRange 遭遇可重试响应 [endpoint={}, status={}, attempt={}/{}]，{}ms 后重试",
                        config.sanitizedEndpoint(), status, attempt, maxAttempts, backoffMs);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                throw new AtengJobException("Loki QueryRange 被中断 [endpoint=" + config.sanitizedEndpoint() + "]", ex);
            } catch (IOException ex) {
                lastError = ex;
                if (attempt >= maxAttempts) {
                    throw new AtengJobException("Loki QueryRange 网络异常 [endpoint=" + config.sanitizedEndpoint()
                            + ", attempts=" + attempt + "]: " + ex.getMessage(), ex);
                }
                log.warn("Loki QueryRange 网络抖动 [endpoint={}, attempt={}/{}]，{}ms 后重试: {}",
                        config.sanitizedEndpoint(), attempt, maxAttempts, backoffMs, ex.getMessage());
            }

            if (!sleepBackoff(backoffMs)) {
                throw new AtengJobException("Loki QueryRange 退避等待被中断 [endpoint=" + config.sanitizedEndpoint() + "]", lastError);
            }
            backoffMs = Math.min(backoffMs * 2L, 3000L);
        }
        throw new AtengJobException("Loki QueryRange 失败 [endpoint=" + config.sanitizedEndpoint() + "]", lastError);
    }

    /**
     * 发起纯 JDK 17 {@link WebSocket} 异步握手连接至 {@code /loki/api/v1/tail}。
     */
    CompletableFuture<WebSocket> openTailWebSocket(String logQl,
                                                   long startNs,
                                                   int limit,
                                                   WebSocket.Listener listener) {
        if (closed.get()) {
            return CompletableFuture.failedFuture(new AtengJobException("LokiJobLogStore 已关闭"));
        }
        String queryString = "query=" + urlEncode(logQl)
                + "&start=" + startNs
                + "&limit=" + limit
                + "&delay_for=0";
        URI wsUri = config.tailWebSocketUri(queryString);
        WebSocket.Builder builder = httpClient.newWebSocketBuilder()
                .connectTimeout(config.connectTimeout());
        String authHeader = config.authorizationHeaderValue();
        if (authHeader != null) {
            builder.header("Authorization", authHeader);
        }
        if (config.scopeOrgId() != null) {
            builder.header("X-Scope-OrgID", config.scopeOrgId());
        }
        return builder.buildAsync(wsUri, listener);
    }

    private void applyAuthAndTenantHeaders(HttpRequest.Builder reqBuilder) {
        String authHeader = config.authorizationHeaderValue();
        if (authHeader != null) {
            reqBuilder.header("Authorization", authHeader);
        }
        if (config.scopeOrgId() != null) {
            reqBuilder.header("X-Scope-OrgID", config.scopeOrgId());
        }
    }

    private static byte[] gzip(byte[] raw) {
        ByteArrayOutputStream out = new ByteArrayOutputStream(Math.max(64, raw.length / 2));
        try (GZIPOutputStream gzipOut = new GZIPOutputStream(out)) {
            gzipOut.write(raw);
        } catch (IOException ex) {
            throw new AtengJobException("GZIP 压缩 Loki Push 请求体失败", ex);
        }
        return out.toByteArray();
    }

    private static void discardBodyQuietly(HttpResponse<InputStream> response) {
        try (InputStream in = response.body()) {
            if (in != null) {
                byte[] buf = new byte[4096];
                int discarded = 0;
                int read;
                while (discarded < MAX_DISCARD_BODY_BYTES && (read = in.read(buf)) != -1) {
                    discarded += read;
                }
            }
        } catch (IOException ignored) {
            // 忽略成功响应体清理异常
        }
    }

    private static String readErrorPreview(HttpResponse<InputStream> response, int maxBytes) {
        boolean isGzip = response.headers().firstValue("Content-Encoding")
                .map(v -> v.toLowerCase(java.util.Locale.ROOT).contains("gzip"))
                .orElse(false);
        try (InputStream rawIn = response.body()) {
            if (rawIn == null) {
                return "";
            }
            try (InputStream effectiveIn = isGzip ? new GZIPInputStream(rawIn) : rawIn) {
                ByteArrayOutputStream baos = new ByteArrayOutputStream();
                byte[] buf = new byte[1024];
                int total = 0;
                int read;
                while (total < maxBytes
                        && (read = effectiveIn.read(buf, 0, Math.min(buf.length, maxBytes - total))) != -1) {
                    baos.write(buf, 0, read);
                    total += read;
                }
                return baos.toString(StandardCharsets.UTF_8);
            }
        } catch (IOException ex) {
            return "<failed to read error body: " + ex.getMessage() + ">";
        }
    }

    private static String readBoundedText(HttpResponse<InputStream> response, int maxBytes) throws IOException {
        boolean isGzip = response.headers().firstValue("Content-Encoding")
                .map(v -> v.toLowerCase(java.util.Locale.ROOT).contains("gzip"))
                .orElse(false);
        try (InputStream rawIn = response.body()) {
            if (rawIn == null) {
                return "";
            }
            try (InputStream effectiveIn = isGzip ? new GZIPInputStream(rawIn) : rawIn) {
                ByteArrayOutputStream baos = new ByteArrayOutputStream();
                byte[] buf = new byte[4096];
                int total = 0;
                int read;
                while ((read = effectiveIn.read(buf)) != -1) {
                    int remaining = maxBytes - total;
                    if (remaining <= 0) {
                        throw new IOException("Loki 响应体超过安全上限 " + maxBytes + " 字节");
                    }
                    int toWrite = Math.min(read, remaining);
                    baos.write(buf, 0, toWrite);
                    total += toWrite;
                    if (read > remaining) {
                        throw new IOException("Loki 响应体超过安全上限 " + maxBytes + " 字节");
                    }
                }
                return baos.toString(StandardCharsets.UTF_8);
            }
        }
    }

    private static String urlEncode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
    }

    private static String truncatePreview(String text) {
        if (text == null || text.isBlank()) {
            return "<empty>";
        }
        String trimmed = text.trim();
        return trimmed.length() <= MAX_ERROR_PREVIEW_CHARS
                ? trimmed
                : trimmed.substring(0, MAX_ERROR_PREVIEW_CHARS) + "...";
    }

    private static boolean sleepBackoff(long millis) {
        try {
            Thread.sleep(millis);
            return true;
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    @Override
    public void close() {
        if (closed.compareAndSet(false, true)) {
            closeHttpClientQuietly(httpClient);
            httpExecutor.shutdownNow();
        }
    }

    /**
     * 兼容 JDK 17 与 JDK 21+：在 JDK 21+ 上主动调用 {@code HttpClient.shutdownNow()} / {@code close()}
     * 即时释放内部 SelectorManager 线程与连接池，避免等待 GC。
     */
    private static void closeHttpClientQuietly(HttpClient client) {
        if (client == null) {
            return;
        }
        try {
            HttpClient.class.getMethod("shutdownNow").invoke(client);
            return;
        } catch (ReflectiveOperationException ignored) {
            // JDK 17 不具备 shutdownNow()，降级尝试 AutoCloseable
        }
        if (client instanceof AutoCloseable closeable) {
            try {
                closeable.close();
            } catch (Exception ignored) {
                // 忽略停机清理异常
            }
        }
    }
}
