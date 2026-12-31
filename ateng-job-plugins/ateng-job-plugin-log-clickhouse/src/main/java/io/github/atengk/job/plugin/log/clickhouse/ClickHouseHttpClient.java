package io.github.atengk.job.plugin.log.clickhouse;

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
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

/**
 * 基于纯 JDK 17 {@link HttpClient} 的 ClickHouse 轻量零 SDK HTTP 客户端。
 *
 * <p>核心特性（全链路零 {@code synchronized}）：</p>
 * <ul>
 *   <li>支持多节点轮询与故障自动切换；</li>
 *   <li>统一注入 Basic Auth 或 {@code X-ClickHouse-User}/{@code X-ClickHouse-Key} 鉴权头，
 *       支持自定义 TLS {@link javax.net.ssl.SSLContext}；</li>
 *   <li>批量写入走 {@code INSERT ... FORMAT JSONEachRow} + 可选 {@code Content-Encoding: gzip}；</li>
 *   <li>查询与检索走 {@code POST} 参数化 SQL + URL {@code param_*} 绑定与 {@code Accept-Encoding: gzip}，
 *       所有响应体强制 16 MiB 上限防 OOM 并透明解压 GZIP；表尚未创建（HTTP 404 / {@code UNKNOWN_TABLE}）时优雅返空。</li>
 * </ul>
 *
 * @author Ateng
 * @since 2026-12-31
 */
final class ClickHouseHttpClient implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(ClickHouseHttpClient.class);

    // =========================================================================
    // 常量与构造
    // =========================================================================

    private static final int MAX_RESPONSE_BODY_BYTES = 16 * 1024 * 1024;
    private static final int MAX_ERROR_PREVIEW_CHARS = 512;

    private final ClickHouseLogStoreConfig config;
    private final ExecutorService httpExecutor;
    private final HttpClient httpClient;
    private final AtomicInteger endpointCursor = new AtomicInteger(0);
    private final AtomicBoolean closed = new AtomicBoolean(false);

    ClickHouseHttpClient(ClickHouseLogStoreConfig config) {
        this.config = Objects.requireNonNull(config, "config 不能为空");
        AtomicInteger threadSeq = new AtomicInteger(1);
        this.httpExecutor = Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r, "ateng-job-clickhouse-http-" + threadSeq.getAndIncrement());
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
    // 1. 幂等建表 DDL 与 JSONEachRow 批量写入
    // =========================================================================

    /**
     * 幂等执行建表 DDL（{@code CREATE TABLE IF NOT EXISTS ... ENGINE = MergeTree()}）。
     *
     * @return 成功返回 {@code true}；遇到权限拒绝或瞬态耗尽记录告警后返回 {@code false}
     */
    boolean executeDdl(String ddl) {
        if (closed.get()) {
            return false;
        }
        byte[] body = ddl.getBytes(StandardCharsets.UTF_8);
        String querySuffix = "/?database=" + urlEncode(config.database());
        int attempts = Math.min(config.maxBulkRetries(), 2) + 1;
        long backoffMs = Math.max(1L, config.retryInitialBackoff().toMillis());

        for (int attempt = 1; attempt <= attempts; attempt++) {
            if (closed.get()) {
                return false;
            }
            String base = nextEndpoint();
            URI uri = URI.create(base + querySuffix);
            HttpRequest.Builder req = HttpRequest.newBuilder(uri)
                    .timeout(config.requestTimeout())
                    .header("Content-Type", "text/plain; charset=utf-8")
                    .header("Accept-Encoding", "gzip")
                    .POST(HttpRequest.BodyPublishers.ofByteArray(body));
            applyAuthHeaders(req);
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
                    log.warn("初始化 ClickHouse 日志表未成功 [endpoint={}, table={}, status={}]: {}",
                            ClickHouseLogStoreConfig.maskUrl(base), config.qualifiedTable(), status, preview);
                    return false;
                }
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                return false;
            } catch (IOException ex) {
                if (attempt >= attempts) {
                    log.warn("初始化 ClickHouse 日志表网络异常 [endpoint={}, table={}]: {}",
                            ClickHouseLogStoreConfig.maskUrl(base), config.qualifiedTable(), ex.getMessage());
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
     * 发送单次 {@code INSERT INTO ... FORMAT JSONEachRow} 批量写入请求（不含业务重试，由调用方编排）。
     */
    HttpCallResult postInsertJsonEachRow(String insertQuerySql, String jsonEachRowPayload)
            throws IOException, InterruptedException {
        if (closed.get()) {
            throw new IOException("ClickHouseJobLogStore 已关闭，取消 INSERT 批刷");
        }
        byte[] rawBytes = jsonEachRowPayload.getBytes(StandardCharsets.UTF_8);
        byte[] bodyBytes = config.gzipEnabled() ? gzip(rawBytes) : rawBytes;
        String pathAndQuery = "/?database=" + urlEncode(config.database())
                + "&query=" + urlEncode(insertQuerySql);
        String base = nextEndpoint();
        URI uri = URI.create(base + pathAndQuery);

        HttpRequest.Builder req = HttpRequest.newBuilder(uri)
                .timeout(config.requestTimeout())
                .header("Content-Type", "application/x-ndjson; charset=utf-8")
                .header("Accept-Encoding", "gzip")
                .POST(HttpRequest.BodyPublishers.ofByteArray(bodyBytes));
        if (config.gzipEnabled()) {
            req.header("Content-Encoding", "gzip");
        }
        applyAuthHeaders(req);

        HttpResponse<InputStream> response = httpClient.send(
                req.build(), HttpResponse.BodyHandlers.ofInputStream());
        int status = response.statusCode();
        String body;
        if (status >= 200 && status < 300) {
            discardBodyQuietly(response);
            body = "";
        } else {
            body = truncatePreview(readErrorPreview(response, MAX_ERROR_PREVIEW_CHARS * 4));
        }
        return new HttpCallResult(status, body, ClickHouseLogStoreConfig.maskUrl(base));
    }

    // =========================================================================
    // 2. 参数化 SELECT 查询（POST SQL + URL param_* + GZIP 响应透明解压）
    // =========================================================================

    /**
     * 执行 ClickHouse 原生参数化 {@code SELECT ... FORMAT JSONEachRow} 查询，
     * 遇 429 / 5xx / 瞬态网络错误自动切节点短指数退避重试；目标表尚未创建（404 / UNKNOWN_TABLE）时返回空串。
     */
    String selectJsonEachRow(ClickHouseSqlCodec.ParameterizedSql parameterizedSql) {
        byte[] sqlBytes = parameterizedSql.sql().getBytes(StandardCharsets.UTF_8);
        String querySuffix = buildParameterizedQuerySuffix(parameterizedSql.params());
        int maxAttempts = Math.min(config.maxBulkRetries(), 3) + 1;
        long backoffMs = Math.max(1L, config.retryInitialBackoff().toMillis());
        Throwable lastError = null;

        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            if (closed.get()) {
                throw new AtengJobException("ClickHouseJobLogStore 已关闭");
            }
            String base = nextEndpoint();
            URI uri = URI.create(base + querySuffix);
            HttpRequest.Builder req = HttpRequest.newBuilder(uri)
                    .timeout(config.requestTimeout())
                    .header("Content-Type", "text/plain; charset=utf-8")
                    .header("Accept-Encoding", "gzip")
                    .POST(HttpRequest.BodyPublishers.ofByteArray(sqlBytes));
            applyAuthHeaders(req);

            try {
                HttpResponse<InputStream> response = httpClient.send(
                        req.build(), HttpResponse.BodyHandlers.ofInputStream());
                int status = response.statusCode();
                if (status >= 200 && status < 300) {
                    return readBoundedText(response, MAX_RESPONSE_BODY_BYTES);
                }
                String preview = truncatePreview(readErrorPreview(response, MAX_ERROR_PREVIEW_CHARS * 4));
                if (isUnknownTableResponse(status, preview)) {
                    // 尚无日志表时优雅返回空结果，保证新集群首次检索零报错
                    return "";
                }
                boolean retryable = status == 429 || status >= 500;
                if (!retryable || attempt >= maxAttempts) {
                    throw new AtengJobException("ClickHouse SELECT 查询失败 [endpoint="
                            + ClickHouseLogStoreConfig.maskUrl(base) + ", status=" + status + "]: " + preview);
                }
                lastError = new IOException("HTTP " + status + ": " + preview);
                log.warn("ClickHouse SELECT 遭遇可重试响应 [endpoint={}, status={}, attempt={}/{}]，{}ms 后重试",
                        ClickHouseLogStoreConfig.maskUrl(base), status, attempt, maxAttempts, backoffMs);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                throw new AtengJobException("ClickHouse SELECT 被中断 [endpoint="
                        + ClickHouseLogStoreConfig.maskUrl(base) + "]", ex);
            } catch (IOException ex) {
                lastError = ex;
                if (attempt >= maxAttempts) {
                    throw new AtengJobException("ClickHouse SELECT 网络异常 [endpoint="
                            + ClickHouseLogStoreConfig.maskUrl(base) + ", attempts=" + attempt + "]: "
                            + ex.getMessage(), ex);
                }
                log.warn("ClickHouse SELECT 网络抖动 [endpoint={}, attempt={}/{}]，{}ms 后重试: {}",
                        ClickHouseLogStoreConfig.maskUrl(base), attempt, maxAttempts, backoffMs, ex.getMessage());
            }

            if (!sleepBackoff(backoffMs)) {
                throw new AtengJobException("ClickHouse SELECT 退避等待被中断", lastError);
            }
            backoffMs = Math.min(backoffMs * 2L, 3_000L);
        }
        throw new AtengJobException("ClickHouse SELECT 失败 [endpoints="
                + config.sanitizedEndpointsSummary() + "]", lastError);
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

        boolean isUnknownTable() {
            return isUnknownTableResponse(statusCode, body);
        }
    }

    private String buildParameterizedQuerySuffix(Map<String, String> params) {
        StringBuilder sb = new StringBuilder(128);
        sb.append("/?database=").append(urlEncode(config.database()))
                .append("&enable_http_compression=1");
        for (Map.Entry<String, String> entry : params.entrySet()) {
            sb.append("&param_").append(urlEncode(entry.getKey()))
                    .append('=')
                    .append(urlEncode(ClickHouseSqlCodec.escapeHttpParamValue(entry.getValue())));
        }
        return sb.toString();
    }

    private static boolean isUnknownTableResponse(int status, String preview) {
        if (status != 404 || preview == null) {
            return false;
        }
        return preview.contains("UNKNOWN_TABLE") || preview.contains("Code: 60");
    }

    private String nextEndpoint() {
        List<String> list = config.endpoints();
        if (list.size() == 1) {
            return list.get(0);
        }
        int idx = Math.floorMod(endpointCursor.getAndIncrement(), list.size());
        return list.get(idx);
    }

    private void applyAuthHeaders(HttpRequest.Builder reqBuilder) {
        String authHeader = config.authorizationHeaderValue();
        if (authHeader != null) {
            reqBuilder.header("Authorization", authHeader);
            return;
        }
        String chKey = config.clickHouseKeyHeaderValue();
        if (chKey != null) {
            String chUser = config.clickHouseUserHeaderValue();
            if (chUser != null) {
                reqBuilder.header("X-ClickHouse-User", chUser);
            }
            reqBuilder.header("X-ClickHouse-Key", chKey);
        }
    }

    private static String urlEncode(String value) {
        return URLEncoder.encode(value == null ? "" : value, StandardCharsets.UTF_8).replace("+", "%20");
    }

    private static byte[] gzip(byte[] raw) {
        ByteArrayOutputStream out = new ByteArrayOutputStream(Math.max(64, raw.length / 2));
        try (GZIPOutputStream gzipOut = new GZIPOutputStream(out)) {
            gzipOut.write(raw);
        } catch (IOException ex) {
            throw new AtengJobException("GZIP 压缩 ClickHouse 批写请求体失败", ex);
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
                        throw new IOException("ClickHouse 响应体超过安全上限 " + maxBytes + " 字节");
                    }
                    int toWrite = Math.min(read, remaining);
                    baos.write(buf, 0, toWrite);
                    total += toWrite;
                    if (read > remaining) {
                        throw new IOException("ClickHouse 响应体超过安全上限 " + maxBytes + " 字节");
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
