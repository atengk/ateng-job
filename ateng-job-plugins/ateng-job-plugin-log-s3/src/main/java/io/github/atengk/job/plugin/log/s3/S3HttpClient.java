package io.github.atengk.job.plugin.log.s3;

import io.github.atengk.job.core.exception.AtengJobException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.w3c.dom.Document;
import org.w3c.dom.NodeList;

import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 纯 JDK 17 零 AWS/MinIO SDK 的轻量 S3 对象存储客户端（基于 {@link HttpClient} + {@link AwsSigV4Signer}）。
 *
 * <p>封装核心对象存储原语：</p>
 * <ul>
 *   <li>{@link #putObject} / {@link #getObjectStream} / {@link #headObject} / {@link #deleteObject} / {@link #listObjectKeys} / {@link #ensureBucketExists}；</li>
 *   <li>所有请求均经 {@link AwsSigV4Signer} 签名，支持 Path-Style 与 Virtual-Hosted-Style 寻址；</li>
 *   <li>对 HTTP {@code 408}/{@code 429}/{@code 5xx} 及网络瞬态故障自动执行短指数退避重试，{@code 4xx} 快速失败；</li>
 *   <li>{@code ListObjectsV2} XML 解析彻底禁用 DTD 与外部实体（防 XXE），全链路零 {@code synchronized}。</li>
 * </ul>
 *
 * @author Ateng
 * @since 2026-12-29
 */
final class S3HttpClient implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(S3HttpClient.class);
    private static final int MAX_DISCARD_BODY_BYTES = 64 * 1024;
    private static final int MAX_XML_BODY_BYTES = 4 * 1024 * 1024;
    private static final int MAX_ERROR_PREVIEW_CHARS = 512;
    private static final int MAX_LIST_PAGES = 100;

    private final S3LogStoreConfig config;
    private final Clock clock;
    private final ExecutorService httpExecutor;
    private final HttpClient httpClient;
    private final AtomicBoolean closed = new AtomicBoolean(false);

    S3HttpClient(S3LogStoreConfig config, Clock clock) {
        this.config = Objects.requireNonNull(config, "config 不能为空");
        this.clock = Objects.requireNonNull(clock, "clock 不能为空");
        AtomicInteger seq = new AtomicInteger(1);
        this.httpExecutor = Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r, "ateng-job-s3-http-" + seq.getAndIncrement());
            t.setDaemon(true);
            return t;
        });
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(config.connectTimeout())
                .executor(httpExecutor)
                .build();
    }

    /**
     * 幂等确保目标桶存在（先 {@code HEAD} 探测，404 时再 {@code PUT} 建桶并容忍并发 {@code BucketAlreadyOwnedByYou}）。
     */
    void ensureBucketExists() {
        URI bucketUri = config.resolveUri("", null);
        HttpResponse<InputStream> headResp = sendWithRetry("HEAD", bucketUri, Map.of(), null, false);
        int code = headResp.statusCode();
        discardBodyQuietly(headResp);
        if (code >= 200 && code < 300) {
            return;
        }
        if (code != 404) {
            throw new AtengJobException("探测 S3 存储桶失败 [endpoint=" + config.sanitizedEndpoint()
                    + ", bucket=" + config.bucket() + ", status=" + code + "]");
        }

        byte[] createBody = buildCreateBucketXml(config.region());
        Map<String, String> headers = createBody.length > 0
                ? Map.of("content-type", "application/xml")
                : Map.of();
        HttpResponse<InputStream> putResp = sendWithRetry("PUT", bucketUri, headers, createBody, false);
        int putStatus = putResp.statusCode();
        if (putStatus >= 200 && putStatus < 300) {
            discardBodyQuietly(putResp);
            return;
        }
        String errBody = readErrorPreview(putResp, MAX_ERROR_PREVIEW_CHARS * 4);
        if (putStatus == 409 && errBody.contains("BucketAlreadyOwnedByYou")) {
            return;
        }
        // 兼容部分对象存储对己方并发建桶返回 BucketAlreadyExists：二次 HEAD 确认当前凭据确实具备访问权限后方放行
        if (putStatus == 409 && errBody.contains("BucketAlreadyExists")) {
            HttpResponse<InputStream> verifyHead = sendWithRetry("HEAD", bucketUri, Map.of(), null, false);
            int verifyCode = verifyHead.statusCode();
            discardBodyQuietly(verifyHead);
            if (verifyCode >= 200 && verifyCode < 300) {
                return;
            }
        }
        throw new AtengJobException("创建 S3 存储桶失败 [endpoint=" + config.sanitizedEndpoint()
                + ", bucket=" + config.bucket() + ", status=" + putStatus + "]: " + truncatePreview(errBody));
    }

    /**
     * 幂等上传对象至 S3（仅确认 2xx 后正常返回）。
     */
    void putObject(String objectKey, byte[] body, String contentType) {
        URI uri = config.resolveUri(objectKey, null);
        Map<String, String> headers = contentType != null && !contentType.isBlank()
                ? Map.of("content-type", contentType)
                : Map.of();
        HttpResponse<InputStream> resp = sendWithRetry("PUT", uri, headers, body == null ? new byte[0] : body, true);
        int status = resp.statusCode();
        if (status >= 200 && status < 300) {
            discardBodyQuietly(resp);
            return;
        }
        String errBody = readErrorPreview(resp, MAX_ERROR_PREVIEW_CHARS * 4);
        throw new AtengJobException("S3 PutObject 失败 [bucket=" + config.bucket()
                + ", key=" + objectKey + ", status=" + status + "]: " + truncatePreview(errBody));
    }

    /**
     * 探测对象是否存在（{@code 200} 返回 {@code true}，{@code 404} 返回 {@code false}）。
     */
    boolean headObject(String objectKey) {
        URI uri = config.resolveUri(objectKey, null);
        HttpResponse<InputStream> resp = sendWithRetry("HEAD", uri, Map.of(), null, false);
        int status = resp.statusCode();
        if (status >= 200 && status < 300) {
            discardBodyQuietly(resp);
            return true;
        }
        if (status == 404) {
            discardBodyQuietly(resp);
            return false;
        }
        String errBody = readErrorPreview(resp, MAX_ERROR_PREVIEW_CHARS * 4);
        throw new AtengJobException("S3 HeadObject 失败 [bucket=" + config.bucket()
                + ", key=" + objectKey + ", status=" + status + "]: " + truncatePreview(errBody));
    }

    /**
     * 打开对象原始字节流（{@code 404} 返回空；调用方须负责关闭返回的 {@link InputStream}）。
     */
    Optional<InputStream> getObjectStream(String objectKey) {
        URI uri = config.resolveUri(objectKey, null);
        HttpResponse<InputStream> resp = sendWithRetry("GET", uri, Map.of(), null, false);
        int status = resp.statusCode();
        if (status >= 200 && status < 300) {
            return Optional.ofNullable(resp.body());
        }
        if (status == 404) {
            discardBodyQuietly(resp);
            return Optional.empty();
        }
        String errBody = readErrorPreview(resp, MAX_ERROR_PREVIEW_CHARS * 4);
        throw new AtengJobException("S3 GetObject 失败 [bucket=" + config.bucket()
                + ", key=" + objectKey + ", status=" + status + "]: " + truncatePreview(errBody));
    }

    /**
     * 幂等删除对象（{@code 200}/{@code 204}/{@code 404} 均视为成功）。
     */
    void deleteObject(String objectKey) {
        URI uri = config.resolveUri(objectKey, null);
        HttpResponse<InputStream> resp = sendWithRetry("DELETE", uri, Map.of(), null, false);
        int status = resp.statusCode();
        if ((status >= 200 && status < 300) || status == 404) {
            discardBodyQuietly(resp);
            return;
        }
        String errBody = readErrorPreview(resp, MAX_ERROR_PREVIEW_CHARS * 4);
        throw new AtengJobException("S3 DeleteObject 失败 [bucket=" + config.bucket()
                + ", key=" + objectKey + ", status=" + status + "]: " + truncatePreview(errBody));
    }

    /**
     * 通过 S3 {@code ListObjectsV2} 列举指定前缀下的全部对象键（按 S3 字典序升序返回）。
     */
    List<String> listObjectKeys(String prefix) {
        List<String> keys = new ArrayList<>();
        String continuationToken = null;
        for (int page = 0; page < MAX_LIST_PAGES; page++) {
            StringBuilder query = new StringBuilder("list-type=2");
            if (continuationToken != null && !continuationToken.isEmpty()) {
                query.append("&continuation-token=").append(AwsSigV4Signer.uriEncode(continuationToken, true));
            }
            if (prefix != null && !prefix.isEmpty()) {
                query.append("&prefix=").append(AwsSigV4Signer.uriEncode(prefix, true));
            }
            URI uri = config.resolveUri("", query.toString());
            HttpResponse<InputStream> resp = sendWithRetry("GET", uri, Map.of(), null, false);
            int status = resp.statusCode();
            if (status == 404) {
                discardBodyQuietly(resp);
                return List.of();
            }
            if (status < 200 || status >= 300) {
                String errBody = readErrorPreview(resp, MAX_ERROR_PREVIEW_CHARS * 4);
                throw new AtengJobException("S3 ListObjectsV2 失败 [bucket=" + config.bucket()
                        + ", prefix=" + prefix + ", status=" + status + "]: " + truncatePreview(errBody));
            }
            byte[] xmlBytes = readBoundedBytes(resp, MAX_XML_BODY_BYTES);
            ListPage parsed = parseListObjectsV2Xml(xmlBytes);
            keys.addAll(parsed.keys());
            if (!parsed.truncated() || parsed.nextContinuationToken() == null || parsed.nextContinuationToken().isBlank()) {
                return keys;
            }
            continuationToken = parsed.nextContinuationToken();
        }
        throw new AtengJobException("S3 ListObjectsV2 超过最大翻页上限 " + MAX_LIST_PAGES
                + " 仍有截断数据，拒绝静默遗漏 [bucket=" + config.bucket() + ", prefix=" + prefix + "]");
    }

    private HttpResponse<InputStream> sendWithRetry(String method,
                                                    URI uri,
                                                    Map<String, String> extraHeaders,
                                                    byte[] payload,
                                                    boolean isWrite) {
        int maxAttempts = config.maxRetries() + 1;
        long backoffMs = Math.min(Math.max(1L, config.retryInitialBackoff().toMillis()), 5_000L);
        Throwable lastError = null;

        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            if (closed.get()) {
                throw new AtengJobException("S3JobLogStore 已关闭，取消 S3 请求");
            }
            AwsSigV4Signer.SignedResult signed = AwsSigV4Signer.sign(new AwsSigV4Signer.SignRequest(
                    method,
                    uri,
                    config.region(),
                    config.accessKey(),
                    config.secretKey(),
                    config.sessionToken(),
                    extraHeaders,
                    payload,
                    clock.instant()
            ));

            HttpRequest.Builder reqBuilder = HttpRequest.newBuilder(uri)
                    .timeout(config.requestTimeout());
            for (Map.Entry<String, String> h : signed.requestHeaders().entrySet()) {
                reqBuilder.header(h.getKey(), h.getValue());
            }
            HttpRequest.BodyPublisher bodyPublisher = (payload == null || payload.length == 0)
                    ? HttpRequest.BodyPublishers.noBody()
                    : HttpRequest.BodyPublishers.ofByteArray(payload);
            reqBuilder.method(method, bodyPublisher);

            try {
                HttpResponse<InputStream> response = httpClient.send(
                        reqBuilder.build(), HttpResponse.BodyHandlers.ofInputStream());
                int status = response.statusCode();
                boolean retryable = status == 408 || status == 429 || status >= 500;
                if (!retryable || attempt >= maxAttempts) {
                    return response;
                }
                String preview = truncatePreview(readErrorPreview(response, MAX_ERROR_PREVIEW_CHARS * 4));
                lastError = new IOException("HTTP " + status + ": " + preview);
                log.warn("S3 {} 遭遇可重试响应 [endpoint={}, bucket={}, status={}, attempt={}/{}]，{}ms 后重试",
                        method, config.sanitizedEndpoint(), config.bucket(), status, attempt, maxAttempts, backoffMs);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                throw new AtengJobException("S3 " + method + " 请求被中断 [endpoint=" + config.sanitizedEndpoint() + "]", ex);
            } catch (IOException ex) {
                lastError = ex;
                if (attempt >= maxAttempts) {
                    throw new AtengJobException("S3 " + method + " 网络异常 [endpoint=" + config.sanitizedEndpoint()
                            + ", bucket=" + config.bucket() + ", attempts=" + attempt + "]: " + ex.getMessage(), ex);
                }
                log.warn("S3 {} 网络抖动 [endpoint={}, bucket={}, attempt={}/{}]，{}ms 后重试: {}",
                        method, config.sanitizedEndpoint(), config.bucket(), attempt, maxAttempts, backoffMs, ex.getMessage());
            }

            if (!sleepBackoff(backoffMs)) {
                throw new AtengJobException("S3 " + (isWrite ? "写入" : "读取")
                        + "退避等待被中断 [endpoint=" + config.sanitizedEndpoint() + "]", lastError);
            }
            backoffMs = Math.min(backoffMs * 2L, 5_000L);
        }
        throw new AtengJobException("S3 " + method + " 失败 [endpoint=" + config.sanitizedEndpoint() + "]", lastError);
    }

    private record ListPage(List<String> keys, boolean truncated, String nextContinuationToken) {
    }

    private static ListPage parseListObjectsV2Xml(byte[] xmlBytes) {
        try {
            DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
            // 彻底禁用 DTD、外部实体与外部访问通道，纵深防范 XXE 注入攻击
            factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            factory.setFeature("http://xml.org/sax/features/external-general-entities", false);
            factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
            factory.setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false);
            factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
            factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
            factory.setXIncludeAware(false);
            factory.setExpandEntityReferences(false);
            Document doc = factory.newDocumentBuilder().parse(new ByteArrayInputStream(xmlBytes));

            List<String> keys = new ArrayList<>();
            NodeList keyNodes = doc.getElementsByTagName("Key");
            for (int i = 0; i < keyNodes.getLength(); i++) {
                String k = keyNodes.item(i).getTextContent();
                if (k != null && !k.isBlank()) {
                    keys.add(k);
                }
            }
            boolean truncated = false;
            NodeList truncNodes = doc.getElementsByTagName("IsTruncated");
            if (truncNodes.getLength() > 0) {
                truncated = "true".equalsIgnoreCase(truncNodes.item(0).getTextContent().trim());
            }
            String nextToken = null;
            NodeList tokenNodes = doc.getElementsByTagName("NextContinuationToken");
            if (tokenNodes.getLength() > 0) {
                nextToken = tokenNodes.item(0).getTextContent().trim();
            }
            return new ListPage(keys, truncated, nextToken);
        } catch (Exception ex) {
            throw new AtengJobException("解析 S3 ListObjectsV2 XML 响应失败", ex);
        }
    }

    private static byte[] buildCreateBucketXml(String region) {
        if ("us-east-1".equalsIgnoreCase(region)) {
            return new byte[0];
        }
        String escapedRegion = region
                .replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;");
        String xml = "<CreateBucketConfiguration xmlns=\"http://s3.amazonaws.com/doc/2006-03-01/\">"
                + "<LocationConstraint>" + escapedRegion + "</LocationConstraint>"
                + "</CreateBucketConfiguration>";
        return xml.getBytes(StandardCharsets.UTF_8);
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
            // 忽略响应体清理异常
        }
    }

    private static byte[] readBoundedBytes(HttpResponse<InputStream> response, int maxBytes) {
        try (InputStream in = response.body()) {
            if (in == null) {
                return new byte[0];
            }
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int total = 0;
            int read;
            while ((read = in.read(buf)) != -1) {
                int remaining = maxBytes - total;
                if (remaining <= 0 || read > remaining) {
                    throw new AtengJobException("S3 响应体超过安全上限 " + maxBytes + " 字节");
                }
                baos.write(buf, 0, read);
                total += read;
            }
            return baos.toByteArray();
        } catch (IOException ex) {
            throw new AtengJobException("读取 S3 响应体失败: " + ex.getMessage(), ex);
        }
    }

    private static String readErrorPreview(HttpResponse<InputStream> response, int maxBytes) {
        try (InputStream in = response.body()) {
            if (in == null) {
                return "";
            }
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            byte[] buf = new byte[1024];
            int total = 0;
            int read;
            while (total < maxBytes && (read = in.read(buf, 0, Math.min(buf.length, maxBytes - total))) != -1) {
                baos.write(buf, 0, read);
                total += read;
            }
            return baos.toString(StandardCharsets.UTF_8);
        } catch (IOException ex) {
            return "<failed to read error body: " + ex.getMessage() + ">";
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
            // JDK 17 降级尝试 AutoCloseable
        }
        if (client instanceof AutoCloseable closeable) {
            try {
                closeable.close();
            } catch (Exception ignored) {
                // 忽略清理异常
            }
        }
    }
}
