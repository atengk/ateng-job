package io.github.atengk.job.plugin.log.es;

import io.github.atengk.job.core.exception.AtengJobException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

/**
 * 基于纯 JDK 17 {@link HttpClient} 的 Elasticsearch 8/9 与 OpenSearch 2/3 轻量零 SDK HTTP 客户端。
 *
 * <p>核心特性（全链路零 {@code synchronized}）：</p>
 * <ul>
 *   <li>支持多节点轮询与故障自动切换；</li>
 *   <li>统一注入 Basic / ApiKey / Bearer 鉴权头，支持自定义 TLS {@link javax.net.ssl.SSLContext}；</li>
 *   <li>{@code _bulk} 采用 {@code application/x-ndjson} + 可选 GZIP 压缩，所有响应体强制 16 MiB 上限防 OOM 并透明解压 GZIP；</li>
 *   <li>严格只使用 ES 8/9 与 OpenSearch 2/3 公共标准头（{@code Accept: application/json}），规避协议头排斥。</li>
 * </ul>
 *
 * @author Ateng
 * @since 2026-12-31
 */
final class EsHttpClient implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(EsHttpClient.class);

    // =========================================================================
    // 常量与构造
    // =========================================================================

    private static final int MAX_RESPONSE_BODY_BYTES = 16 * 1024 * 1024;
    private static final int MAX_ERROR_PREVIEW_CHARS = 512;

    private final EsLogStoreConfig config;
    private final ExecutorService httpExecutor;
    private final HttpClient httpClient;
    private final AtomicInteger endpointCursor = new AtomicInteger(0);
    private final AtomicBoolean closed = new AtomicBoolean(false);

    EsHttpClient(EsLogStoreConfig config) {
        this.config = Objects.requireNonNull(config, "config 不能为空");
        AtomicInteger threadSeq = new AtomicInteger(1);
        this.httpExecutor = Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r, "ateng-job-es-http-" + threadSeq.getAndIncrement());
            t.setDaemon(true);
            return t;
        });
        HttpClient.Builder clientBuilder = HttpClient.newBuilder()
                .connectTimeout(config.connectTimeout())
                .executor(httpExecutor);
        if (config.sslContext() != null) {
            clientBuilder.sslContext(config.sslContext());
        }
        this.httpClient = clientBuilder.build();
    }

    // =========================================================================
    // 1. 索引模板初始化、_bulk 写入与 _refresh 操作
    // =========================================================================

    /**
     * 幂等创建或更新 modern 索引模板（{@code PUT /_index_template/{name}}）。
     *
     * @return 成功返回 {@code true}；遇到权限拒绝（401/403）或冲突等非致命响应记录告警后返回 {@code false}
     */
    boolean putIndexTemplate(String templateName, String templateJson) {
        if (closed.get()) {
            return false;
        }
        byte[] body = templateJson.getBytes(StandardCharsets.UTF_8);
        String path = "/_index_template/" + templateName;
        int attempts = Math.min(config.maxBulkRetries(), 2) + 1;
        long backoffMs = Math.max(1L, config.retryInitialBackoff().toMillis());

        for (int attempt = 1; attempt <= attempts; attempt++) {
            String base = nextEndpoint();
            URI uri = URI.create(base + path);
            HttpRequest.Builder req = HttpRequest.newBuilder(uri)
                    .timeout(config.requestTimeout())
                    .header("Content-Type", "application/json; charset=utf-8")
                    .header("Accept", "application/json")
                    .header("Accept-Encoding", "gzip")
                    .PUT(HttpRequest.BodyPublishers.ofByteArray(body));
            applyAuthHeader(req);
            try {
                HttpResponse<InputStream> response = httpClient.send(
                        req.build(), HttpResponse.BodyHandlers.ofInputStream());
                int status = response.statusCode();
                if (status >= 200 && status < 300) {
                    discardBodyQuietly(response);
                    return true;
                }
                String preview = truncatePreview(readErrorPreview(response, MAX_ERROR_PREVIEW_CHARS * 4));
                boolean retryable = status == 429 || status >= 500;
                if (!retryable || attempt >= attempts) {
                    log.warn("初始化 ES/OpenSearch 索引模板未成功 [endpoint={}, template={}, status={}]: {}",
                            EsLogStoreConfig.maskUrl(base), templateName, status, preview);
                    return false;
                }
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                return false;
            } catch (IOException ex) {
                if (attempt >= attempts) {
                    log.warn("初始化 ES/OpenSearch 索引模板网络异常 [endpoint={}, template={}]: {}",
                            EsLogStoreConfig.maskUrl(base), templateName, ex.getMessage());
                    return false;
                }
            }
            if (!sleepBackoff(backoffMs)) {
                return false;
            }
            backoffMs = Math.min(backoffMs * 2L, 3_000L);
        }
        return false;
    }

    /**
     * 发送单次 {@code POST /_bulk} NDJSON 批量写入请求（不含业务重发，由调用方按条目级重试策略编排）。
     */
    HttpCallResult postBulk(String ndjsonPayload, boolean refreshWaitFor) throws IOException, InterruptedException {
        if (closed.get()) {
            throw new IOException("EsJobLogStore 已关闭，取消 _bulk 写入");
        }
        byte[] rawBytes = ndjsonPayload.getBytes(StandardCharsets.UTF_8);
        byte[] bodyBytes = config.gzipEnabled() ? gzip(rawBytes) : rawBytes;
        String path = refreshWaitFor ? "/_bulk?refresh=wait_for" : "/_bulk";
        String base = nextEndpoint();
        URI uri = URI.create(base + path);

        HttpRequest.Builder req = HttpRequest.newBuilder(uri)
                .timeout(config.requestTimeout())
                .header("Content-Type", "application/x-ndjson; charset=utf-8")
                .header("Accept", "application/json")
                .header("Accept-Encoding", "gzip")
                .POST(HttpRequest.BodyPublishers.ofByteArray(bodyBytes));
        if (config.gzipEnabled()) {
            req.header("Content-Encoding", "gzip");
        }
        applyAuthHeader(req);

        HttpResponse<InputStream> response = httpClient.send(
                req.build(), HttpResponse.BodyHandlers.ofInputStream());
        int status = response.statusCode();
        String body = (status >= 200 && status < 300)
                ? readBoundedText(response, MAX_RESPONSE_BODY_BYTES)
                : truncatePreview(readErrorPreview(response, MAX_ERROR_PREVIEW_CHARS * 4));
        return new HttpCallResult(status, body, EsLogStoreConfig.maskUrl(base));
    }

    // =========================================================================
    // 2. _search 检索与刷新辅助
    // =========================================================================

    /**
     * 执行 {@code POST /{indexPattern}/_search?ignore_unavailable=true&allow_no_indices=true} 检索请求，
     * 遇 429 / 5xx / 瞬态网络错误自动切节点短指数退避重试。
     */
    String search(String indexPattern, String queryJson) {
        byte[] bodyBytes = queryJson.getBytes(StandardCharsets.UTF_8);
        String path = "/" + indexPattern + "/_search?ignore_unavailable=true&allow_no_indices=true";
        int maxAttempts = Math.min(config.maxBulkRetries(), 3) + 1;
        long backoffMs = Math.max(1L, config.retryInitialBackoff().toMillis());
        Throwable lastError = null;

        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            if (closed.get()) {
                throw new AtengJobException("EsJobLogStore 已关闭");
            }
            String base = nextEndpoint();
            URI uri = URI.create(base + path);
            HttpRequest.Builder req = HttpRequest.newBuilder(uri)
                    .timeout(config.requestTimeout())
                    .header("Content-Type", "application/json; charset=utf-8")
                    .header("Accept", "application/json")
                    .header("Accept-Encoding", "gzip")
                    .POST(HttpRequest.BodyPublishers.ofByteArray(bodyBytes));
            applyAuthHeader(req);

            try {
                HttpResponse<InputStream> response = httpClient.send(
                        req.build(), HttpResponse.BodyHandlers.ofInputStream());
                int status = response.statusCode();
                if (status >= 200 && status < 300) {
                    return readBoundedText(response, MAX_RESPONSE_BODY_BYTES);
                }
                if (status == 404) {
                    // 尚无匹配日志索引时优雅返回空结果，保证新集群零报错
                    discardBodyQuietly(response);
                    return "";
                }
                String preview = truncatePreview(readErrorPreview(response, MAX_ERROR_PREVIEW_CHARS * 4));
                boolean retryable = status == 429 || status >= 500;
                if (!retryable || attempt >= maxAttempts) {
                    throw new AtengJobException("ES/OpenSearch _search 失败 [endpoint="
                            + EsLogStoreConfig.maskUrl(base) + ", status=" + status + "]: " + preview);
                }
                lastError = new IOException("HTTP " + status + ": " + preview);
                log.warn("ES/OpenSearch _search 遭遇可重试响应 [endpoint={}, status={}, attempt={}/{}]，{}ms 后重试",
                        EsLogStoreConfig.maskUrl(base), status, attempt, maxAttempts, backoffMs);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                throw new AtengJobException("ES/OpenSearch _search 被中断 [endpoint="
                        + EsLogStoreConfig.maskUrl(base) + "]", ex);
            } catch (IOException ex) {
                lastError = ex;
                if (attempt >= maxAttempts) {
                    throw new AtengJobException("ES/OpenSearch _search 网络异常 [endpoint="
                            + EsLogStoreConfig.maskUrl(base) + ", attempts=" + attempt + "]: " + ex.getMessage(), ex);
                }
                log.warn("ES/OpenSearch _search 网络抖动 [endpoint={}, attempt={}/{}]，{}ms 后重试: {}",
                        EsLogStoreConfig.maskUrl(base), attempt, maxAttempts, backoffMs, ex.getMessage());
            }

            if (!sleepBackoff(backoffMs)) {
                throw new AtengJobException("ES/OpenSearch _search 退避等待被中断", lastError);
            }
            backoffMs = Math.min(backoffMs * 2L, 3_000L);
        }
        throw new AtengJobException("ES/OpenSearch _search 失败 [endpoints="
                + config.sanitizedEndpointsSummary() + "]", lastError);
    }

    /**
     * 可选主动刷新索引（{@code POST /{indexPattern}/_refresh?ignore_unavailable=true&allow_no_indices=true}），
     * 用于终态排空确保刚提交但未带 {@code wait_for} 的分片立即可见。
     */
    void refreshQuietly(String indexPattern) {
        if (closed.get()) {
            return;
        }
        String base = nextEndpoint();
        URI uri = URI.create(base + "/" + indexPattern + "/_refresh?ignore_unavailable=true&allow_no_indices=true");
        HttpRequest.Builder req = HttpRequest.newBuilder(uri)
                .timeout(config.requestTimeout())
                .header("Accept", "application/json")
                .POST(HttpRequest.BodyPublishers.noBody());
        applyAuthHeader(req);
        try {
            HttpResponse<InputStream> response = httpClient.send(
                    req.build(), HttpResponse.BodyHandlers.ofInputStream());
            discardBodyQuietly(response);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        } catch (IOException ignored) {
            // 刷新仅作近实时加速，失败由后续正常 refresh_interval 兜底
        }
    }

    // =========================================================================
    // 3. 传输编解码、安全裁剪与资源释放
    // =========================================================================

    record HttpCallResult(int statusCode, String body, String sanitizedEndpoint) {
        boolean is2xx() {
            return statusCode >= 200 && statusCode < 300;
        }

        boolean isRetryableStatus() {
            return statusCode == 429 || statusCode >= 500;
        }
    }

    private String nextEndpoint() {
        List<String> list = config.endpoints();
        if (list.size() == 1) {
            return list.get(0);
        }
        int idx = Math.floorMod(endpointCursor.getAndIncrement(), list.size());
        return list.get(idx);
    }

    private void applyAuthHeader(HttpRequest.Builder reqBuilder) {
        String authHeader = config.authorizationHeaderValue();
        if (authHeader != null) {
            reqBuilder.header("Authorization", authHeader);
        }
    }

    private static byte[] gzip(byte[] raw) {
        ByteArrayOutputStream out = new ByteArrayOutputStream(Math.max(64, raw.length / 2));
        try (GZIPOutputStream gzipOut = new GZIPOutputStream(out)) {
            gzipOut.write(raw);
        } catch (IOException ex) {
            throw new AtengJobException("GZIP 压缩 ES/OpenSearch _bulk 请求体失败", ex);
        }
        return out.toByteArray();
    }

    private static void discardBodyQuietly(HttpResponse<InputStream> response) {
        try (InputStream in = response.body()) {
            if (in != null) {
                byte[] buf = new byte[4096];
                int discarded = 0;
                int read;
                while (discarded < 64 * 1024 && (read = in.read(buf)) != -1) {
                    discarded += read;
                }
            }
        } catch (IOException ignored) {
            // 忽略成功响应体清理异常
        }
    }

    private static String readErrorPreview(HttpResponse<InputStream> response, int maxBytes) {
        boolean isGzip = response.headers().firstValue("Content-Encoding")
                .map(v -> v.toLowerCase(Locale.ROOT).contains("gzip"))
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
                .map(v -> v.toLowerCase(Locale.ROOT).contains("gzip"))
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
                        throw new IOException("ES/OpenSearch 响应体超过安全上限 " + maxBytes + " 字节");
                    }
                    int toWrite = Math.min(read, remaining);
                    baos.write(buf, 0, toWrite);
                    total += toWrite;
                    if (read > remaining) {
                        throw new IOException("ES/OpenSearch 响应体超过安全上限 " + maxBytes + " 字节");
                    }
                }
                return baos.toString(StandardCharsets.UTF_8);
            }
        }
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
